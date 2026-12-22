/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.tls;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.stream.Collectors;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.openssl.PEMEncryptedKeyPair;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import org.bouncycastle.pkcs.PKCS8EncryptedPrivateKeyInfo;

/**
 * Certificates and private keys in PEM files, as Kubernetes TLS secrets hold them: the chart's
 * (Helm writes PKCS#1 RSA keys), cert-manager's (PKCS#1 or PKCS#8, RSA, ECDSA or Ed25519), or the
 * user's. Messages never quote a key.
 */
public final class Pem {

  private Pem() {}

  /**
   * The certificates of a PEM file, in their order.
   *
   * @throws GeneralSecurityException if there is none, or one is invalid
   */
  public static List<X509Certificate> certificates(byte[] pem) throws GeneralSecurityException {
    List<X509Certificate> certificates;
    try {
      certificates =
          CertificateFactory.getInstance("X.509")
              .generateCertificates(new ByteArrayInputStream(pem)).stream()
              .map(c -> (X509Certificate) c)
              .collect(Collectors.toList());
    } catch (CertificateException e) {
      throw new CertificateException("invalid certificate: " + e.getMessage(), e);
    }
    if (certificates.isEmpty()) {
      throw new CertificateException("no certificate");
    }
    return certificates;
  }

  /**
   * The CRLs of a PEM file, in their order (none if it has none).
   *
   * @throws GeneralSecurityException if one is invalid
   */
  public static List<X509CRL> crls(byte[] pem) throws GeneralSecurityException {
    try {
      return CertificateFactory.getInstance("X.509").generateCRLs(new ByteArrayInputStream(pem))
          .stream()
          .map(c -> (X509CRL) c)
          .collect(Collectors.toList());
    } catch (java.security.cert.CRLException e) {
      throw new java.security.cert.CRLException("invalid CRL: " + e.getMessage(), e);
    }
  }

  /**
   * The private key of a PEM file: the first one, unencrypted (PKCS#1 RSA or SEC 1 EC key pair, or
   * PKCS#8).
   *
   * @throws GeneralSecurityException if there is none, or it is encrypted or invalid
   */
  public static PrivateKey privateKey(byte[] pem) throws GeneralSecurityException {
    var converter = new JcaPEMKeyConverter();
    try (var parser = new PEMParser(new StringReader(new String(pem, StandardCharsets.US_ASCII)))) {
      for (Object o = parser.readObject(); o != null; o = parser.readObject()) {
        if (o instanceof PEMKeyPair) {
          return converter.getPrivateKey(((PEMKeyPair) o).getPrivateKeyInfo());
        }
        if (o instanceof PrivateKeyInfo) {
          return converter.getPrivateKey((PrivateKeyInfo) o);
        }
        if (o instanceof PEMEncryptedKeyPair || o instanceof PKCS8EncryptedPrivateKeyInfo) {
          throw new GeneralSecurityException("the private key is encrypted");
        }
        /* Certificates or EC parameters before the key: skipped. */
      }
    } catch (IOException e) {
      /* Not the parser's message, nor its cause: neither may quote the key. */
      throw new GeneralSecurityException(
          "invalid private key (" + e.getClass().getSimpleName() + ")");
    }
    throw new GeneralSecurityException("no private key");
  }
}
