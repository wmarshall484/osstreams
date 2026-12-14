/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle.oci;

import static com.ibm.streams.controller.bundle.oci.OciManifest.SAB_MEDIA_TYPE;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.ibm.streams.controller.bundle.BundleLoadException;
import com.ibm.streams.controller.bundle.EBundlePullPolicy;
import com.ibm.streams.controller.bundle.MemoryBundleRepository;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The registry client's settings, for the controller and the init containers of PE pods: a registry
 * whose TLS certificate chains to a private CA (STREAMS_REGISTRY_CA_FILE), and an HTTP proxy
 * (STREAMS_REGISTRY_HTTPS_PROXY, STREAMS_REGISTRY_NO_PROXY).
 */
public class RegistryHttpTest {

  private static final byte[] SAB = "PK\u0003\u0004 bundle".getBytes(StandardCharsets.UTF_8);

  private static final char[] PASSWORD = "changeit".toCharArray();

  @Rule public TemporaryFolder folder = new TemporaryFolder();

  private static X509Certificate certificate(
      String subject, PublicKey key, String issuer, PrivateKey issuerKey, boolean ca)
      throws Exception {
    var now = System.currentTimeMillis();
    var builder =
        new JcaX509v3CertificateBuilder(
            new X500Name(issuer),
            BigInteger.valueOf(now),
            new Date(now - 60_000),
            new Date(now + 86_400_000),
            new X500Name(subject),
            key);
    builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(ca));
    if (ca) {
      builder.addExtension(
          Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
    } else {
      builder.addExtension(
          Extension.subjectAlternativeName,
          false,
          new GeneralNames(new GeneralName(GeneralName.iPAddress, "127.0.0.1")));
    }
    var signer = new JcaContentSignerBuilder("SHA256withRSA").build(issuerKey);
    return new JcaX509CertificateConverter().getCertificate(builder.build(signer));
  }

  private static String pem(X509Certificate certificate) throws Exception {
    return "-----BEGIN CERTIFICATE-----\n"
        + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
            .encodeToString(certificate.getEncoded())
        + "\n-----END CERTIFICATE-----\n";
  }

  /* A CA, and the TLS context of a server (127.0.0.1) whose certificate it signed. */
  private static final class Tls {
    final X509Certificate ca;
    final SSLContext server;

    Tls() throws Exception {
      var generator = KeyPairGenerator.getInstance("RSA");
      generator.initialize(2048);
      KeyPair caKeys = generator.generateKeyPair();
      KeyPair serverKeys = generator.generateKeyPair();
      ca = certificate("CN=e2e CA", caKeys.getPublic(), "CN=e2e CA", caKeys.getPrivate(), true);
      var cert =
          certificate(
              "CN=127.0.0.1", serverKeys.getPublic(), "CN=e2e CA", caKeys.getPrivate(), false);
      var keyStore = KeyStore.getInstance("PKCS12");
      keyStore.load(null, null);
      keyStore.setKeyEntry(
          "server", serverKeys.getPrivate(), PASSWORD, new Certificate[] {cert, ca});
      var keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      keyManagers.init(keyStore, PASSWORD);
      server = SSLContext.getInstance("TLS");
      server.init(keyManagers.getKeyManagers(), null, null);
    }
  }

  private static OciBundleLoader loader(HttpClient http, Set<String> insecure) {
    return new OciBundleLoader(http, insecure, Duration.ofSeconds(10), Duration.ofSeconds(10));
  }

  private static byte[] load(OciBundleLoader loader, String url) {
    return loader
        .load(
            "app.sab",
            OciReference.parse(url),
            EBundlePullPolicy.Always,
            Optional.empty(),
            new MemoryBundleRepository())
        .content();
  }

  /*
   * A registry with a private CA: refused with the JVM's trust store alone, pulled from with the CA
   * file, by the controller and by streams-k8s-bundle-pull.
   */
  @Test
  public void registryOfAPrivateCa() throws Exception {
    var tls = new Tls();
    var caFile = folder.newFile("ca.crt").toPath();
    Files.writeString(caFile, pem(tls.ca));
    try (var registry = new FakeRegistry(tls.server)) {
      var manifest = registry.push("team/app", "1.0", SAB, SAB_MEDIA_TYPE);
      var url = registry.url("team/app:1.0");
      var e =
          assertThrows(
              BundleLoadException.class,
              () -> load(loader(RegistryHttp.client(Map.of()), Set.of()), url));
      assertTrue(e.getMessage(), e.getMessage().contains("GET https://" + registry.authority()));
      var withCa = RegistryHttp.client(Map.of(RegistryHttp.CA_FILE_ENV, caFile.toString()));
      assertArrayEquals(SAB, load(loader(withCa, Set.of()), url));
      /* The init container's program. */
      var output = folder.getRoot().toPath().resolve("bundle.sab");
      var out = new ByteArrayOutputStream();
      var status =
          BundlePull.run(
              new String[] {
                "--reference",
                registry.url("team/app@" + manifest),
                "--blob",
                Digest.sha256(SAB).toString(),
                "--size",
                Integer.toString(SAB.length),
                "--output",
                output.toString()
              },
              Set.of(),
              withCa,
              Duration.ofSeconds(10),
              Duration.ofSeconds(10),
              new PrintStream(out, true, StandardCharsets.UTF_8),
              new PrintStream(out, true, StandardCharsets.UTF_8));
      assertEquals(out.toString(StandardCharsets.UTF_8), 0, status);
      assertArrayEquals(SAB, Files.readAllBytes(output));
    }
  }

  @Test
  public void invalidCaFile() throws IOException {
    var missing = folder.getRoot().toPath().resolve("missing.crt").toString();
    var e =
        assertThrows(
            IllegalArgumentException.class,
            () -> RegistryHttp.client(Map.of(RegistryHttp.CA_FILE_ENV, missing)));
    assertTrue(e.getMessage(), e.getMessage().startsWith("STREAMS_REGISTRY_CA_FILE: cannot read"));
    Path empty = folder.newFile("empty.crt").toPath();
    e =
        assertThrows(
            IllegalArgumentException.class,
            () -> RegistryHttp.client(Map.of(RegistryHttp.CA_FILE_ENV, empty.toString())));
    assertTrue(e.getMessage(), e.getMessage().contains("no certificate"));
  }

  /*
   * Through a proxy: the requests to a registry that the proxy alone can reach go to it (here the
   * fake registry acts as the proxy of plain-HTTP requests). The hosts of NO_PROXY are reached
   * without it.
   */
  @Test
  public void throughAProxy() throws Exception {
    try (var proxy = new FakeRegistry()) {
      proxy.push("team/app", "1.0", SAB, SAB_MEDIA_TYPE);
      var http =
          RegistryHttp.client(
              Map.of(
                  RegistryHttp.HTTPS_PROXY_ENV,
                  "http://" + proxy.authority(),
                  RegistryHttp.NO_PROXY_ENV,
                  "localhost"));
      var url = "oci://registry.invalid:5000/team/app:1.0";
      assertArrayEquals(SAB, load(loader(http, Set.of("registry.invalid:5000")), url));
      assertEquals(1, proxy.manifestRequests.get());
      assertEquals(1, proxy.blobRequests.get());
    }
    var selector = RegistryHttp.proxySelector("proxy.example.com:3128", "");
    assertEquals(
        "proxy.example.com:3128",
        selector
            .select(URI.create("https://registry.example.com/v2/"))
            .get(0)
            .address()
            .toString()
            .replace("/<unresolved>", ""));
    assertThrows(
        IllegalArgumentException.class,
        () -> RegistryHttp.proxySelector("https://proxy.example.com", ""));
    assertThrows(
        IllegalArgumentException.class,
        () -> RegistryHttp.proxySelector("http://user:pw@proxy.example.com", ""));
  }

  @Test
  public void hostsWithoutTheProxy() {
    var exclusions =
        List.of("localhost", ".cluster.local", "*.example.com", "10.0.0.1", "reg:5000");
    for (var url :
        List.of(
            "https://localhost/v2/",
            "https://kind-registry.default.svc.cluster.local/v2/",
            "https://cluster.local/v2/",
            "https://a.b.example.com/v2/",
            "https://10.0.0.1:5000/v2/",
            "http://reg:5000/v2/")) {
      assertTrue(url, RegistryHttp.excluded(URI.create(url), exclusions));
    }
    for (var url :
        List.of(
            "https://registry.example.org/v2/",
            "https://notcluster.local.org/v2/",
            "https://reg:5001/v2/",
            "https://reg/v2/")) {
      assertFalse(url, RegistryHttp.excluded(URI.create(url), exclusions));
    }
    assertTrue(RegistryHttp.excluded(URI.create("https://any/"), List.of("*")));
  }
}
