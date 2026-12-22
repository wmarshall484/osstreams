/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle.oci;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * The HTTP client of the registries of bundles, for the controller and for the init containers of
 * the PE pods (which get the same settings, by the same variables):
 *
 * <ul>
 *   <li>{@code STREAMS_REGISTRY_CA_FILE}: PEM certificates of certificate authorities that the
 *       registries' TLS certificates may chain to, trusted besides the JVM's trust store (which
 *       {@code javax.net.ssl.trustStore} may name);
 *   <li>{@code STREAMS_REGISTRY_HTTPS_PROXY}: an HTTP proxy ({@code http://host:port}) for the
 *       requests to the registries (HTTPS through CONNECT), and {@code STREAMS_REGISTRY_NO_PROXY}
 *       the hosts reached without it: comma-separated {@code host}, {@code host:port}, {@code
 *       .domain} or {@code *.domain}, {@code *} for all. Without a proxy, the JVM's default proxy
 *       selector (the {@code https.proxyHost} system properties).
 * </ul>
 *
 * <p>The client follows no redirect itself ({@link OciRegistryClient} does, with its rules).
 */
public final class RegistryHttp {

  public static final String CA_FILE_ENV = "STREAMS_REGISTRY_CA_FILE";
  public static final String HTTPS_PROXY_ENV = "STREAMS_REGISTRY_HTTPS_PROXY";
  public static final String NO_PROXY_ENV = "STREAMS_REGISTRY_NO_PROXY";

  static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

  private RegistryHttp() {}

  private static String value(Map<String, String> env, String name) {
    var value = env.get(name);
    return value == null ? "" : value.trim();
  }

  /**
   * The client the variables describe.
   *
   * @throws IllegalArgumentException if a variable is invalid (the CA file cannot be read or has no
   *     certificate, the proxy is not an http:// URL)
   */
  public static HttpClient client(Map<String, String> env) {
    var builder =
        HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER);
    var ca = value(env, CA_FILE_ENV);
    if (!ca.isEmpty()) {
      builder.sslContext(sslContext(Path.of(ca)));
    }
    var proxy = value(env, HTTPS_PROXY_ENV);
    if (!proxy.isEmpty()) {
      builder.proxy(proxySelector(proxy, value(env, NO_PROXY_ENV)));
    }
    return builder.build();
  }

  /** The certificates of a PEM file. */
  static List<X509Certificate> certificates(Path pem) {
    try (InputStream in = Files.newInputStream(pem)) {
      var certificates =
          CertificateFactory.getInstance("X.509").generateCertificates(in).stream()
              .map(c -> (X509Certificate) c)
              .collect(Collectors.toList());
      if (certificates.isEmpty()) {
        throw new IllegalArgumentException(CA_FILE_ENV + ": no certificate in " + pem);
      }
      return certificates;
    } catch (IOException e) {
      throw new IllegalArgumentException(
          CA_FILE_ENV + ": cannot read " + pem + ": " + e.getMessage(), e);
    } catch (CertificateException e) {
      throw new IllegalArgumentException(
          CA_FILE_ENV + ": invalid certificates in " + pem + ": " + e.getMessage(), e);
    }
  }

  /** A TLS context that trusts the JVM's trust store and the certificates of the PEM file. */
  public static SSLContext sslContext(Path pem) {
    try {
      var keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
      keyStore.load(null, null);
      int i = 0;
      for (var certificate : certificates(pem)) {
        keyStore.setCertificateEntry("registry-ca-" + i++, certificate);
      }
      var managers = new ArrayList<X509ExtendedTrustManager>();
      managers.addAll(trustManagers(null));
      managers.addAll(trustManagers(keyStore));
      var context = SSLContext.getInstance("TLS");
      context.init(null, new TrustManager[] {new AnyOf(managers)}, null);
      return context;
    } catch (GeneralSecurityException | IOException e) {
      throw new IllegalArgumentException(CA_FILE_ENV + ": " + e.getMessage(), e);
    }
  }

  /* The trust managers of a key store (null: the JVM's default trust store). */
  private static List<X509ExtendedTrustManager> trustManagers(KeyStore keyStore)
      throws GeneralSecurityException {
    var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    factory.init(keyStore);
    return Arrays.stream(factory.getTrustManagers())
        .filter(m -> m instanceof X509ExtendedTrustManager)
        .map(m -> (X509ExtendedTrustManager) m)
        .collect(Collectors.toList());
  }

  /* Trusts what one of the trust managers trusts (each one checks the host name too). */
  private static final class AnyOf extends X509ExtendedTrustManager {
    private final List<X509ExtendedTrustManager> managers;

    AnyOf(List<X509ExtendedTrustManager> managers) {
      this.managers = managers;
    }

    private interface Check {
      void check(X509ExtendedTrustManager manager) throws CertificateException;
    }

    private void any(Check check) throws CertificateException {
      CertificateException first = null;
      for (var manager : managers) {
        try {
          check.check(manager);
          return;
        } catch (CertificateException e) {
          if (first == null) {
            first = e;
          }
        }
      }
      throw first != null ? first : new CertificateException("no trust manager");
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      any(m -> m.checkClientTrusted(chain, authType));
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType)
        throws CertificateException {
      any(m -> m.checkServerTrusted(chain, authType));
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      any(m -> m.checkClientTrusted(chain, authType, socket));
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
        throws CertificateException {
      any(m -> m.checkServerTrusted(chain, authType, socket));
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      any(m -> m.checkClientTrusted(chain, authType, engine));
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
        throws CertificateException {
      any(m -> m.checkServerTrusted(chain, authType, engine));
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      return managers.stream()
          .flatMap(m -> Arrays.stream(m.getAcceptedIssuers()))
          .toArray(X509Certificate[]::new);
    }
  }

  /**
   * The proxy for every host but those of {@code noProxy}.
   *
   * @throws IllegalArgumentException if the proxy is not {@code http://host[:port]} (or {@code
   *     host[:port]}), or has credentials
   */
  public static ProxySelector proxySelector(String proxy, String noProxy) {
    URI uri;
    try {
      uri = URI.create(proxy.contains("://") ? proxy : "http://" + proxy);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException(HTTPS_PROXY_ENV + ": invalid proxy " + proxy);
    }
    if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) {
      throw new IllegalArgumentException(
          HTTPS_PROXY_ENV + ": expected http://host[:port], not " + proxy);
    }
    if (uri.getUserInfo() != null) {
      throw new IllegalArgumentException(HTTPS_PROXY_ENV + ": proxy credentials are not supported");
    }
    var address =
        InetSocketAddress.createUnresolved(uri.getHost(), uri.getPort() < 0 ? 80 : uri.getPort());
    var exclusions =
        Arrays.stream(noProxy == null ? new String[0] : noProxy.split(","))
            .map(s -> s.trim().toLowerCase(Locale.ROOT))
            .filter(s -> !s.isEmpty())
            .collect(Collectors.toUnmodifiableList());
    return new ProxySelector() {
      @Override
      public List<Proxy> select(URI target) {
        return excluded(target, exclusions)
            ? List.of(Proxy.NO_PROXY)
            : List.of(new Proxy(Proxy.Type.HTTP, address));
      }

      @Override
      public void connectFailed(URI target, SocketAddress sa, IOException e) {}
    };
  }

  /* True if the URI's host is one of the hosts reached without the proxy. */
  static boolean excluded(URI target, List<String> exclusions) {
    var host = target.getHost() == null ? "" : target.getHost().toLowerCase(Locale.ROOT);
    if (host.startsWith("[") && host.endsWith("]")) {
      host = host.substring(1, host.length() - 1);
    }
    var port =
        target.getPort() >= 0 ? target.getPort() : "https".equals(target.getScheme()) ? 443 : 80;
    for (var exclusion : exclusions) {
      if (exclusion.equals("*")) {
        return true;
      }
      var name = exclusion;
      var colon = exclusion.lastIndexOf(':');
      if (colon > 0 && exclusion.indexOf(':') == colon) {
        if (!exclusion.substring(colon + 1).equals(Integer.toString(port))) {
          continue;
        }
        name = exclusion.substring(0, colon);
      }
      if (name.startsWith("*.")) {
        name = name.substring(1);
      }
      if (name.startsWith(".")
          ? host.endsWith(name) || host.equals(name.substring(1))
          : host.equals(name)) {
        return true;
      }
    }
    return false;
  }
}
