/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.tls;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertificateException;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * TLS of the services inside the cluster: the REST APIs of the controller ({@code
 * streams-api.<namespace>:10000}) and of the consistent region operators, and the bundle repository
 * ({@code streams-api.<namespace>:6379}). Their server certificate and its key are the {@code
 * tls.crt} and {@code tls.key} of a Kubernetes TLS secret, and the certificates of its CA the
 * {@code ca.crt}; each process gets the files it needs mounted, and their paths in:
 *
 * <ul>
 *   <li>{@link #CERT_FILE_ENV}, {@link #KEY_FILE_ENV}: the servers (the controller's and the
 *       operators' APIs);
 *   <li>{@link #CA_FILE_ENV}: the clients (the controller of the bundle repository, the processing
 *       elements' fetch of their bundle); they trust these certificates only, not the JVM's trust
 *       store, and check that the server's certificate names the host they dial.
 * </ul>
 *
 * <p>Without these variables (TLS turned off in the chart, or a chart without TLS) the servers
 * serve plain HTTP and the clients connect without TLS. The files are read again when they change
 * (a renewed certificate, a new CA), at most every {@link #RELOAD_INTERVAL}: neither the servers
 * nor the clients need to restart. No message has the content of a key.
 */
public final class ClusterTls {

  /** The secret of the certificate, in the controller: the pods it creates mount it. */
  public static final String SECRET_ENV = "STREAMS_TLS_SECRET";

  /** The server's certificate (PEM; the chain to the CA may follow it). */
  public static final String CERT_FILE_ENV = "STREAMS_TLS_CERT_FILE";

  /** The server certificate's private key (PEM). */
  public static final String KEY_FILE_ENV = "STREAMS_TLS_KEY_FILE";

  /** The certificates of the CA that clients trust (PEM). */
  public static final String CA_FILE_ENV = "STREAMS_TLS_CA_FILE";

  /** The keys of a Kubernetes TLS secret, and the CA's that cert-manager adds. */
  public static final String CERT_KEY = "tls.crt";

  public static final String KEY_KEY = "tls.key";
  public static final String CA_KEY = "ca.crt";

  /** How often the files are read again, at most. */
  public static final Duration RELOAD_INTERVAL = Duration.ofSeconds(10);

  /**
   * How long a server keeps its certificate when the files have one of another CA (a CA's
   * rotation), in seconds: the clients learn the new CA in the meantime (the controller publishes
   * it, see {@link CaBundle}). The default is {@link #CA_SWITCH_DELAY}.
   */
  public static final String CA_SWITCH_DELAY_ENV = "STREAMS_TLS_CA_SWITCH_DELAY";

  public static final Duration CA_SWITCH_DELAY = Duration.ofMinutes(5);

  /** The delay of {@link #CA_SWITCH_DELAY_ENV}, or the default. */
  public static Duration caSwitchDelay(Map<String, String> env) {
    var value = env.get(CA_SWITCH_DELAY_ENV);
    if (value == null || value.isBlank()) {
      return CA_SWITCH_DELAY;
    }
    try {
      return Duration.ofSeconds(Long.parseLong(value.trim()));
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(CA_SWITCH_DELAY_ENV + " must be a number of seconds");
    }
  }

  private ClusterTls() {}

  private static Optional<Path> file(Map<String, String> env, String name) {
    return Optional.ofNullable(env.get(name))
        .map(String::trim)
        .filter(v -> !v.isEmpty())
        .map(Path::of);
  }

  /** True if the variables ask for TLS: one of the files is set. */
  public static boolean enabled(Map<String, String> env) {
    return file(env, CERT_FILE_ENV).isPresent()
        || file(env, KEY_FILE_ENV).isPresent()
        || file(env, CA_FILE_ENV).isPresent();
  }

  /**
   * The TLS context of a server, if the variables give its certificate and key.
   *
   * @throws IllegalArgumentException if only one of the two is set, or they cannot be read or do
   *     not match
   */
  public static Optional<SSLContext> server(Map<String, String> env) {
    var cert = file(env, CERT_FILE_ENV);
    var key = file(env, KEY_FILE_ENV);
    if (cert.isEmpty() && key.isEmpty()) {
      return Optional.empty();
    }
    if (cert.isEmpty() || key.isEmpty()) {
      throw new IllegalArgumentException(
          CERT_FILE_ENV + " and " + KEY_FILE_ENV + " go together: set both, or neither");
    }
    return Optional.of(server(cert.get(), key.get(), RELOAD_INTERVAL, caSwitchDelay(env)));
  }

  /**
   * The TLS context of a client, if the variables give the CA's certificates.
   *
   * @throws IllegalArgumentException if they cannot be read
   */
  public static Optional<SSLContext> client(Map<String, String> env) {
    return file(env, CA_FILE_ENV).map(ca -> client(ca, RELOAD_INTERVAL));
  }

  /** A server's TLS context: the certificate (and chain) and key of the files. */
  public static SSLContext server(Path certificate, Path key, Duration reload) {
    return server(certificate, key, reload, Duration.ZERO);
  }

  /**
   * A server's TLS context: the certificate (and chain) and key of the files. A new certificate of
   * the same CA (a renewal) is served at once; one of another CA, {@code caSwitchDelay} after the
   * files changed.
   */
  public static SSLContext server(
      Path certificate, Path key, Duration reload, Duration caSwitchDelay) {
    try {
      var context = SSLContext.getInstance("TLS");
      context.init(
          new KeyManager[] {serverKeyManager(certificate, key, reload, caSwitchDelay)}, null, null);
      return context;
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("TLS is not available: " + e.getMessage(), e);
    }
  }

  /* The key manager of a server's context: the files, read again as they change. */
  static X509ExtendedKeyManager serverKeyManager(
      Path certificate, Path key, Duration reload, Duration caSwitchDelay) {
    var files =
        new TlsFiles<>(
            List.of(certificate, key),
            contents -> keyManager(contents.get(0), contents.get(1)),
            reload.toNanos(),
            m -> describe(m.getCertificateChain(ALIAS)[0]),
            (current, next) ->
                !sameIssuer(
                    current.getCertificateChain(ALIAS)[0], next.getCertificateChain(ALIAS)[0]),
            caSwitchDelay.toNanos());
    return new ReloadingKeyManager(files);
  }

  /** A client's TLS context: it trusts the certificates of the file, and those only. */
  public static SSLContext client(Path ca, Duration reload) {
    var files =
        new TlsFiles<>(
            List.of(ca),
            contents -> trustManager(contents.get(0)),
            reload.toNanos(),
            m ->
                Arrays.stream(m.getAcceptedIssuers())
                    .map(ClusterTls::describe)
                    .collect(Collectors.joining("; ")));
    try {
      var context = SSLContext.getInstance("TLS");
      context.init(null, new TrustManager[] {new ReloadingTrustManager(files::get)}, null);
      return context;
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("TLS is not available: " + e.getMessage(), e);
    }
  }

  /**
   * The parameters of a client's connections: the server's certificate must name the host dialed
   * (HTTPS rules, RFC 2818 and 6125: a DNS name of the subject alternative names, a wildcard for
   * the leftmost label only).
   */
  public static SSLParameters clientParameters(SSLContext context) {
    var parameters = context.getDefaultSSLParameters();
    parameters.setEndpointIdentificationAlgorithm("HTTPS");
    return parameters;
  }

  /**
   * A factory of client sockets that check the server's name ({@link #clientParameters}) and
   * complete the handshake when they are created: a server that is not trusted, or does not speak
   * TLS, fails the connection at once, with an {@link SSLException}.
   */
  public static SSLSocketFactory socketFactory(SSLContext context) {
    return new VerifyingSocketFactory(context.getSocketFactory(), clientParameters(context));
  }

  /*
   * A TLS failure that trying again does not mend: the server's certificate is not trusted (it does
   * not chain to the CA, has expired, or does not name the host), or the server does not speak TLS
   * (it answered in clear). A connection reset or a timeout during the handshake is not one.
   */
  private static Throwable verification(Throwable failure) {
    for (var t = failure; t != null; t = t.getCause()) {
      if (t instanceof CertificateException) {
        return t;
      }
      if (t instanceof SSLException
          && t.getMessage() != null
          && t.getMessage().contains("Unsupported or unrecognized SSL message")) {
        return t;
      }
    }
    return null;
  }

  /**
   * True if the failure, or one of its causes, is a TLS verification failure: the server's
   * certificate is not trusted (not of the CA, expired, or not of the host dialed), or the server
   * does not speak TLS. Trying again does not help.
   */
  public static boolean isVerificationFailure(Throwable failure) {
    return verification(failure) != null;
  }

  /** The message of the verification failure among the failure's causes, else the failure's. */
  public static String verificationFailure(Throwable failure) {
    var t = verification(failure);
    if (t == null) {
      t = failure;
    }
    if (t instanceof SSLException
        && t.getMessage() != null
        && t.getMessage().contains("unrecognized SSL message")) {
      return "the server does not speak TLS (" + t.getMessage() + ")";
    }
    return t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
  }

  /** The subject, names and end of validity of a certificate, for logs. */
  public static String describe(X509Certificate certificate) {
    var names = new ArrayList<String>();
    try {
      Collection<List<?>> sans = certificate.getSubjectAlternativeNames();
      if (sans != null) {
        for (var san : sans) {
          if (san.size() == 2 && (Integer) san.get(0) == 2) {
            names.add(String.valueOf(san.get(1)));
          }
        }
      }
    } catch (CertificateParsingException e) {
      names.add("?");
    }
    return certificate.getSubjectX500Principal().getName()
        + (names.isEmpty() ? "" : " " + names)
        + ", valid until "
        + certificate.getNotAfter().toInstant();
  }

  /**
   * The host names of the list that the certificate does not have: neither as a DNS name of its
   * subject alternative names, nor under a wildcard of them (one label, the leftmost: {@code
   * *.ns.svc} has {@code x.ns.svc}, not {@code ns.svc} or {@code a.b.ns.svc}). Case is ignored.
   */
  public static List<String> missingNames(X509Certificate certificate, List<String> hosts) {
    var names = new ArrayList<String>();
    try {
      Collection<List<?>> sans = certificate.getSubjectAlternativeNames();
      if (sans != null) {
        for (var san : sans) {
          if (san.size() == 2 && (Integer) san.get(0) == 2) {
            names.add(String.valueOf(san.get(1)).toLowerCase(Locale.ROOT));
          }
        }
      }
    } catch (CertificateParsingException e) {
      return List.copyOf(hosts);
    }
    var missing = new ArrayList<String>();
    for (var host : hosts) {
      var h = host.toLowerCase(Locale.ROOT);
      var dot = h.indexOf('.');
      var covered =
          names.stream()
              .anyMatch(
                  n ->
                      n.equals(h)
                          || (n.startsWith("*.")
                              && dot > 0
                              && n.substring(1).equals(h.substring(dot))));
      if (!covered) {
        missing.add(host);
      }
    }
    return missing;
  }

  /**
   * True if the two certificates have the same issuer: the same name and, if they have one, the
   * same authority key identifier (two CAs of the same name, a rotation, differ there).
   */
  public static boolean sameIssuer(X509Certificate a, X509Certificate b) {
    return a.getIssuerX500Principal().equals(b.getIssuerX500Principal())
        && Arrays.equals(
            a.getExtensionValue(AUTHORITY_KEY_IDENTIFIER),
            b.getExtensionValue(AUTHORITY_KEY_IDENTIFIER));
  }

  private static final String AUTHORITY_KEY_IDENTIFIER = "2.5.29.35";

  /**
   * A factory of client sockets that trust any certificate and check no name: for the controller
   * and the bundle repository of its own pod only, over the pod's loopback interface, which no
   * other pod reaches (see {@link com.ibm.streams.controller.bundle.RedisBundleRepository}): a
   * repository that still serves a certificate of a CA that the clients no longer trust is reached
   * there, and told to read its files again.
   */
  public static SSLSocketFactory loopbackSocketFactory() {
    try {
      var context = SSLContext.getInstance("TLS");
      context.init(null, new TrustManager[] {new TrustAll()}, null);
      var parameters = context.getDefaultSSLParameters();
      return new VerifyingSocketFactory(context.getSocketFactory(), parameters);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("TLS is not available: " + e.getMessage(), e);
    }
  }

  /* Trusts any certificate: the loopback connections only. */
  private static final class TrustAll extends X509ExtendedTrustManager {
    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) {}

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) {}

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {}

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {}

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {}

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {}

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      return new X509Certificate[0];
    }
  }

  /** The time the certificate expires. */
  public static Instant notAfter(X509Certificate certificate) {
    return certificate.getNotAfter().toInstant();
  }

  /* The alias of the key and chain in the key managers. */
  private static final String ALIAS = "server";
  private static final char[] NO_PASSWORD = new char[0];

  private static X509ExtendedKeyManager keyManager(byte[] certificatePem, byte[] keyPem)
      throws GeneralSecurityException, IOException {
    var chain = Pem.certificates(certificatePem);
    var key = Pem.privateKey(keyPem);
    if (!matches(key, chain.get(0).getPublicKey())) {
      throw new GeneralSecurityException("the private key is not the certificate's");
    }
    var store = KeyStore.getInstance("PKCS12");
    store.load(null, null);
    store.setKeyEntry(ALIAS, key, NO_PASSWORD, chain.toArray(new X509Certificate[0]));
    var factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    factory.init(store, NO_PASSWORD);
    for (var manager : factory.getKeyManagers()) {
      if (manager instanceof X509ExtendedKeyManager) {
        return (X509ExtendedKeyManager) manager;
      }
    }
    throw new GeneralSecurityException("no X.509 key manager");
  }

  /* The key signs what the public key verifies. */
  private static boolean matches(PrivateKey key, PublicKey publicKey)
      throws GeneralSecurityException {
    if (!key.getAlgorithm().equals(publicKey.getAlgorithm())) {
      return false;
    }
    String algorithm;
    switch (key.getAlgorithm()) {
      case "RSA":
        algorithm = "SHA256withRSA";
        break;
      case "EC":
        algorithm = "SHA256withECDSA";
        break;
      default:
        algorithm = key.getAlgorithm(); // Ed25519, Ed448
    }
    var data = "osstreams".getBytes(StandardCharsets.US_ASCII);
    var signer = Signature.getInstance(algorithm);
    signer.initSign(key);
    signer.update(data);
    var signature = signer.sign();
    var verifier = Signature.getInstance(algorithm);
    verifier.initVerify(publicKey);
    verifier.update(data);
    return verifier.verify(signature);
  }

  private static X509ExtendedTrustManager trustManager(byte[] caPem)
      throws GeneralSecurityException, IOException {
    return trustManager(Pem.certificates(caPem));
  }

  /* A trust manager of these CA certificates, and those only. */
  static X509ExtendedTrustManager trustManager(List<X509Certificate> cas)
      throws GeneralSecurityException, IOException {
    var store = KeyStore.getInstance(KeyStore.getDefaultType());
    store.load(null, null);
    int i = 0;
    for (var certificate : cas) {
      store.setCertificateEntry("ca-" + i++, certificate);
    }
    var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    factory.init(store);
    for (var manager : factory.getTrustManagers()) {
      if (manager instanceof X509ExtendedTrustManager) {
        return (X509ExtendedTrustManager) manager;
      }
    }
    throw new GeneralSecurityException("no X.509 trust manager");
  }

  /*
   * The key manager of the files as they are now. A handshake asks for the alias, then for the
   * chain and the key of that alias: the alias carries the generation of the files it was chosen
   * from, and the chain and the key come from that generation, even if the files were read again
   * in between (a key never goes with the chain of another certificate).
   */
  private static final class ReloadingKeyManager extends X509ExtendedKeyManager {
    private static final int GENERATIONS = 4;
    private final TlsFiles<X509ExtendedKeyManager> files;
    /* The last generations that were chosen from, by generation. */
    private final Map<Long, X509ExtendedKeyManager> recent =
        Collections.synchronizedMap(
            new LinkedHashMap<>() {
              private static final long serialVersionUID = 1L;

              @Override
              protected boolean removeEldestEntry(Map.Entry<Long, X509ExtendedKeyManager> e) {
                return size() > GENERATIONS;
              }
            });

    ReloadingKeyManager(TlsFiles<X509ExtendedKeyManager> files) {
      this.files = files;
    }

    private String tagged(String alias, TlsFiles.Snapshot<X509ExtendedKeyManager> snapshot) {
      if (alias == null) {
        return null;
      }
      recent.put(snapshot.generation, snapshot.value);
      return alias + "#" + snapshot.generation;
    }

    /* The manager of the alias's generation, and the alias it knows. */
    private Map.Entry<X509ExtendedKeyManager, String> of(String alias) {
      var hash = alias == null ? -1 : alias.lastIndexOf('#');
      if (hash > 0) {
        try {
          var manager = recent.get(Long.parseLong(alias.substring(hash + 1)));
          if (manager != null) {
            return Map.entry(manager, alias.substring(0, hash));
          }
        } catch (NumberFormatException e) {
          /* not one of ours */
        }
      }
      return Map.entry(files.get(), alias == null ? "" : alias);
    }

    @Override
    public String[] getClientAliases(String keyType, Principal[] issuers) {
      return null;
    }

    @Override
    public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
      return null;
    }

    @Override
    public String chooseEngineClientAlias(String[] keyType, Principal[] issuers, SSLEngine engine) {
      return null;
    }

    @Override
    public String[] getServerAliases(String keyType, Principal[] issuers) {
      var snapshot = files.snapshot();
      var aliases = snapshot.value.getServerAliases(keyType, issuers);
      if (aliases == null) {
        return null;
      }
      return Arrays.stream(aliases).map(a -> tagged(a, snapshot)).toArray(String[]::new);
    }

    @Override
    public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
      var snapshot = files.snapshot();
      return tagged(snapshot.value.chooseServerAlias(keyType, issuers, socket), snapshot);
    }

    @Override
    public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine engine) {
      var snapshot = files.snapshot();
      return tagged(snapshot.value.chooseEngineServerAlias(keyType, issuers, engine), snapshot);
    }

    @Override
    public X509Certificate[] getCertificateChain(String alias) {
      var of = of(alias);
      return of.getKey().getCertificateChain(of.getValue());
    }

    @Override
    public PrivateKey getPrivateKey(String alias) {
      var of = of(alias);
      return of.getKey().getPrivateKey(of.getValue());
    }
  }

  /* The trust manager of the file (or of the bundle) as it is now. */
  static final class ReloadingTrustManager extends X509ExtendedTrustManager {
    private final Supplier<X509ExtendedTrustManager> files;

    ReloadingTrustManager(Supplier<X509ExtendedTrustManager> files) {
      this.files = files;
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      files.get().checkClientTrusted(chain, authType);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      files.get().checkServerTrusted(chain, authType);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      files.get().checkClientTrusted(chain, authType, socket);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      files.get().checkServerTrusted(chain, authType, socket);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      files.get().checkClientTrusted(chain, authType, engine);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      files.get().checkServerTrusted(chain, authType, engine);
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      return files.get().getAcceptedIssuers();
    }
  }

  /* Client sockets that check the server's name and shake hands at once. */
  private static final class VerifyingSocketFactory extends SSLSocketFactory {
    private final SSLSocketFactory delegate;
    private final SSLParameters parameters;

    VerifyingSocketFactory(SSLSocketFactory delegate, SSLParameters parameters) {
      this.delegate = delegate;
      this.parameters = parameters;
    }

    private Socket verified(Socket socket) throws IOException {
      var ssl = (SSLSocket) socket;
      ssl.setSSLParameters(parameters);
      try {
        ssl.startHandshake();
      } catch (IOException e) {
        ssl.close();
        throw e;
      }
      return ssl;
    }

    @Override
    public String[] getDefaultCipherSuites() {
      return delegate.getDefaultCipherSuites();
    }

    @Override
    public String[] getSupportedCipherSuites() {
      return delegate.getSupportedCipherSuites();
    }

    @Override
    public Socket createSocket(Socket s, String host, int port, boolean autoClose)
        throws IOException {
      return verified(delegate.createSocket(s, host, port, autoClose));
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
      return verified(delegate.createSocket(host, port));
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort)
        throws IOException {
      return verified(delegate.createSocket(host, port, localHost, localPort));
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
      return verified(delegate.createSocket(host, port));
    }

    @Override
    public Socket createSocket(
        InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
      return verified(delegate.createSocket(address, port, localAddress, localPort));
    }
  }
}
