/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.tls;

import java.io.IOException;
import java.io.StringWriter;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.openssl.jcajce.JcaPKCS8Generator;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

/**
 * Certificates for the tests, made when they run (no key is checked in): a CA, and server
 * certificates it signs for DNS names, as PEM files like those of a Kubernetes TLS secret (tls.crt,
 * tls.key, ca.crt). Keys are PKCS#1 RSA, as Helm writes them, unless asked otherwise.
 */
public final class TestCertificates {

  private static final AtomicLong SERIAL = new AtomicLong(System.currentTimeMillis());

  /** A CA: its certificate and keys. */
  public static final class Ca {
    public final X509Certificate certificate;
    final KeyPair keys;

    Ca(X509Certificate certificate, KeyPair keys) {
      this.certificate = certificate;
      this.keys = keys;
    }

    /** Writes the CA's certificate to the file (PEM). */
    public Path write(Path file) throws IOException {
      Files.writeString(file, pem(certificate));
      return file;
    }
  }

  /** A server certificate and its keys. */
  public static final class Server {
    public final X509Certificate certificate;
    final KeyPair keys;

    Server(X509Certificate certificate, KeyPair keys) {
      this.certificate = certificate;
      this.keys = keys;
    }

    /** Writes the certificate and the key (PKCS#1, or PKCS#8) to the files. */
    public void write(Path certificateFile, Path keyFile, boolean pkcs8) throws IOException {
      Files.writeString(certificateFile, pem(certificate));
      Files.writeString(keyFile, pkcs8 ? pkcs8(keys) : pem(keys.getPrivate()));
    }

    public void write(Path certificateFile, Path keyFile) throws IOException {
      write(certificateFile, keyFile, false);
    }
  }

  private TestCertificates() {}

  private static KeyPair rsa() throws GeneralSecurityException {
    var generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    return generator.generateKeyPair();
  }

  /** A CA valid for a day. */
  public static Ca ca(String name) throws Exception {
    var keys = rsa();
    var now = System.currentTimeMillis();
    var builder =
        new JcaX509v3CertificateBuilder(
            new X500Name("CN=" + name),
            BigInteger.valueOf(SERIAL.incrementAndGet()),
            new Date(now - 60_000),
            new Date(now + 86_400_000),
            new X500Name("CN=" + name),
            keys.getPublic());
    builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
    builder.addExtension(
        Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
    builder.addExtension(
        Extension.subjectKeyIdentifier,
        false,
        new JcaX509ExtensionUtils().createSubjectKeyIdentifier(keys.getPublic()));
    return new Ca(sign(builder, keys), keys);
  }

  /** A server certificate of the CA for the DNS names, valid for a day (or expired). */
  public static Server server(Ca ca, List<String> dnsNames, boolean expired) throws Exception {
    var keys = rsa();
    var now = System.currentTimeMillis();
    var builder =
        new JcaX509v3CertificateBuilder(
            ca.certificate,
            BigInteger.valueOf(SERIAL.incrementAndGet()),
            new Date(now - (expired ? 2 : 1) * 86_400_000L),
            new Date(expired ? now - 60_000 : now + 86_400_000),
            new X500Name("CN=" + dnsNames.get(0)),
            keys.getPublic());
    builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
    builder.addExtension(
        Extension.keyUsage,
        true,
        new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyEncipherment));
    builder.addExtension(
        Extension.extendedKeyUsage, false, new ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth));
    builder.addExtension(
        Extension.authorityKeyIdentifier,
        false,
        new JcaX509ExtensionUtils().createAuthorityKeyIdentifier(ca.certificate));
    builder.addExtension(
        Extension.subjectAlternativeName,
        false,
        new GeneralNames(
            dnsNames.stream()
                .map(n -> new GeneralName(GeneralName.dNSName, n))
                .toArray(GeneralName[]::new)));
    return new Server(sign(builder, ca.keys), keys);
  }

  public static Server server(Ca ca, String... dnsNames) throws Exception {
    return server(ca, List.of(dnsNames), false);
  }

  private static X509Certificate sign(JcaX509v3CertificateBuilder builder, KeyPair issuer)
      throws Exception {
    var signer = new JcaContentSignerBuilder("SHA256withRSA").build(issuer.getPrivate());
    return new JcaX509CertificateConverter().getCertificate(builder.build(signer));
  }

  static String pem(Object o) throws IOException {
    var text = new StringWriter();
    try (var writer = new JcaPEMWriter(text)) {
      writer.writeObject(o);
    }
    return text.toString();
  }

  static String pkcs8(KeyPair keys) throws IOException {
    var text = new StringWriter();
    try (var writer = new JcaPEMWriter(text)) {
      writer.writeObject(new JcaPKCS8Generator(keys.getPrivate(), null));
    }
    return text.toString();
  }

  /** The bytes of a PEM text. */
  static byte[] bytes(String pem) {
    return pem.getBytes(StandardCharsets.US_ASCII);
  }
}
