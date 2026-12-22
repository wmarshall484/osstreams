/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.tls;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The CA certificates that the clients of the REST APIs and of the bundle repository trust: those
 * of the CA files that the controller mounts (the {@code ca.crt} of the TLS secrets), and those
 * that left them less than {@link #GRACE} ago and have not expired. The controller trusts them for
 * its connections to the repository, and publishes them to the PE pods in the config map {@link
 * #CONFIG_MAP}, which they mount instead of the secret (the nodes that run PEs then cannot read the
 * secret, and its key, through their pods).
 *
 * <p>So, when a CA changes (a rotation of the chart's CA, of the CA of an existing secret, every
 * renewal of a cert-manager self-signed certificate), the clients trust the new CA as soon as the
 * controller sees it, and the old one for a while still: the servers, which keep their certificate
 * of the old CA for {@link ClusterTls#CA_SWITCH_DELAY} before they serve the new one, are trusted
 * all along. The config map records when each CA left the files ({@link #RETIRED_ANNOTATION}), so
 * that a new controller goes on from there.
 */
public final class CaBundle {

  private static final Logger LOGGER = LoggerFactory.getLogger(CaBundle.class);

  /** The config map of the CA certificates, in the controller's namespace. */
  public static final String CONFIG_MAP = "streams-tls-ca-bundle";

  /** Its key: PEM certificates. */
  public static final String KEY = "ca.crt";

  /** When each CA of the bundle left the files: JSON, SHA-256 fingerprint -> seconds. */
  public static final String RETIRED_ANNOTATION = "streams.ibm.com/tls-retired";

  /** How long a CA that left the files is trusted still. */
  public static final Duration GRACE = Duration.ofHours(24);

  private final List<Path> files;
  /* Fingerprint -> certificate, of the files as last read. */
  private Map<String, X509Certificate> current = new LinkedHashMap<>();
  /* Fingerprint -> certificate and when it left the files. */
  private final Map<String, Map.Entry<X509Certificate, Instant>> retired = new LinkedHashMap<>();
  private X509ExtendedTrustManager trustManager;
  private String failure;

  /**
   * @param files the CA files (PEM); read at once
   * @throws IllegalArgumentException if one cannot be read or has no certificate
   */
  public CaBundle(List<Path> files) {
    this.files = List.copyOf(files);
    try {
      this.current = read();
    } catch (IOException | GeneralSecurityException e) {
      throw new IllegalArgumentException(files + ": " + e.getMessage(), e);
    }
    rebuild();
  }

  /** The SHA-256 fingerprint of a certificate, in hex. */
  public static String fingerprint(X509Certificate certificate) {
    try {
      return HexFormat.of()
          .formatHex(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  private Map<String, X509Certificate> read() throws IOException, GeneralSecurityException {
    var result = new LinkedHashMap<String, X509Certificate>();
    for (var file : files) {
      for (var certificate : Pem.certificates(Files.readAllBytes(file))) {
        result.put(fingerprint(certificate), certificate);
      }
    }
    return result;
  }

  private void rebuild() {
    try {
      trustManager = ClusterTls.trustManager(certificates());
    } catch (GeneralSecurityException | IOException e) {
      throw new IllegalStateException("TLS is not available: " + e.getMessage(), e);
    }
  }

  /**
   * Takes what a config map of the bundle had (written by an earlier controller): its certificates
   * that are not in the files are kept as retired, since the time the config map gives, or now.
   */
  public synchronized void restore(String pem, Map<String, Long> retiredSeconds, Instant now) {
    if (pem == null || pem.isBlank()) {
      return;
    }
    List<X509Certificate> certificates;
    try {
      certificates = Pem.certificates(pem.getBytes(StandardCharsets.US_ASCII));
    } catch (GeneralSecurityException e) {
      LOGGER.warn("The config map {} has no valid certificate: {}", CONFIG_MAP, e.getMessage());
      return;
    }
    for (var certificate : certificates) {
      var fingerprint = fingerprint(certificate);
      if (current.containsKey(fingerprint) || retired.containsKey(fingerprint)) {
        continue;
      }
      var seconds = retiredSeconds == null ? null : retiredSeconds.get(fingerprint);
      var when = seconds == null ? now : Instant.ofEpochSecond(seconds);
      retired.put(fingerprint, Map.entry(certificate, when));
    }
    expire(now);
    rebuild();
  }

  /*
   * Forget the retired CAs past their grace or their validity.
   */
  private boolean expire(Instant now) {
    var before = retired.size();
    retired
        .entrySet()
        .removeIf(
            e ->
                !e.getValue().getValue().plus(GRACE).isAfter(now)
                    || !e.getValue().getKey().getNotAfter().toInstant().isAfter(now));
    return retired.size() != before;
  }

  /**
   * Reads the files again; a CA that left them is retired (trusted for {@link #GRACE} still), one
   * that came back is current again.
   *
   * @return true if the bundle changed
   */
  public synchronized boolean refresh(Instant now) {
    Map<String, X509Certificate> latest;
    try {
      latest = read();
    } catch (IOException | GeneralSecurityException e) {
      var message = "Cannot read the CA certificates " + files + ": " + e.getMessage();
      if (!message.equals(failure)) {
        failure = message;
        LOGGER.warn("{}; the last ones stay", message);
      }
      if (expire(now)) {
        rebuild();
        return true;
      }
      return false;
    }
    failure = null;
    var changed = !latest.keySet().equals(current.keySet());
    for (var e : current.entrySet()) {
      if (!latest.containsKey(e.getKey())) {
        LOGGER.info(
            "CA {} left {}: trusted for {} h still",
            ClusterTls.describe(e.getValue()),
            files,
            GRACE.toHours());
        retired.put(e.getKey(), Map.entry(e.getValue(), now));
      }
    }
    for (var e : latest.entrySet()) {
      if (!current.containsKey(e.getKey())) {
        LOGGER.info("CA {} is trusted", ClusterTls.describe(e.getValue()));
      }
      retired.remove(e.getKey());
    }
    current = latest;
    changed |= expire(now);
    if (changed) {
      rebuild();
    }
    return changed;
  }

  /** The certificates of the bundle: those of the files, then the retired ones. */
  public synchronized List<X509Certificate> certificates() {
    var result = new ArrayList<X509Certificate>(current.values());
    retired.values().forEach(e -> result.add(e.getKey()));
    return result;
  }

  /** The bundle as PEM, for the config map. */
  public synchronized String pem() {
    var text = new StringBuilder();
    for (var certificate : certificates()) {
      try {
        text.append("-----BEGIN CERTIFICATE-----\n")
            .append(
                Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                    .encodeToString(certificate.getEncoded()))
            .append("\n-----END CERTIFICATE-----\n");
      } catch (CertificateEncodingException e) {
        throw new IllegalStateException(e);
      }
    }
    return text.toString();
  }

  /** When the retired CAs left the files, for the config map's annotation. */
  public synchronized Map<String, Long> retiredSeconds() {
    var result = new TreeMap<String, Long>();
    retired.forEach((k, v) -> result.put(k, v.getValue().getEpochSecond()));
    return result;
  }

  /** The annotation's JSON of {@link #retiredSeconds}. */
  public synchronized String retiredJson() {
    return retiredSeconds().entrySet().stream()
        .map(e -> "\"" + e.getKey() + "\":" + e.getValue())
        .collect(Collectors.joining(",", "{", "}"));
  }

  /** Parses the annotation's JSON (fingerprint -> seconds); empty if it is not that. */
  public static Map<String, Long> parseRetired(String json) {
    var result = new TreeMap<String, Long>();
    if (json == null) {
      return result;
    }
    var body = json.trim();
    if (!body.startsWith("{") || !body.endsWith("}")) {
      return result;
    }
    body = body.substring(1, body.length() - 1).trim();
    if (body.isEmpty()) {
      return result;
    }
    for (var pair : body.split(",")) {
      var parts = pair.split(":");
      if (parts.length != 2) {
        return new TreeMap<>();
      }
      var key = parts[0].trim().replace("\"", "");
      try {
        result.put(key, Long.parseLong(parts[1].trim()));
      } catch (NumberFormatException e) {
        return new TreeMap<>();
      }
    }
    return result;
  }

  /** A trust manager of the bundle as it is when it checks a server. */
  public X509ExtendedTrustManager trustManager() {
    return new ClusterTls.ReloadingTrustManager(this::currentTrustManager);
  }

  private synchronized X509ExtendedTrustManager currentTrustManager() {
    return trustManager;
  }

  /** A client's TLS context that trusts the bundle. */
  public SSLContext clientContext() {
    try {
      var context = SSLContext.getInstance("TLS");
      context.init(null, new TrustManager[] {trustManager()}, null);
      return context;
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("TLS is not available: " + e.getMessage(), e);
    }
  }
}
