/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.tls;

import java.io.IOException;
import java.io.StringWriter;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.X500NameBuilder;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.CRLNumber;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.CertIOException;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CRLConverter;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v2CRLBuilder;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.openssl.jcajce.JcaPKCS8Generator;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

/**
 * The certificates of the data plane (the connections between PEs, see {@link DataPlaneTls}): the
 * installation's CA, and the certificate of each job, which its PEs present to each other and to
 * the PEs of other jobs (imports and exports).
 *
 * <p>ECDSA P-256 keys (short TLS handshakes), SHA-256 signatures. A job's certificate names the job
 * by a URI in its subject alternative names, which the runtime checks (TlsContext):
 *
 * <pre>
 * urn:osstreams:&lt;namespace&gt;:job:&lt;job ID&gt;:&lt;job name&gt;:&lt;job UID&gt;
 * </pre>
 *
 * The job ID is the one of the transport's port labels and connection handshakes (job IDs never
 * repeat in a namespace); the name and UID are for people. Its key usage is digital signatures
 * only, for TLS servers and clients; the CA's, certificates only, with no CA below it (path length
 * 0).
 */
public final class DataPlaneCertificates {

  public static final String URI_PREFIX = "urn:osstreams:";

  /* A certificate is valid from a little earlier: the clocks of the nodes differ a little. */
  static final Duration BACKDATE = Duration.ofMinutes(5);

  private static final SecureRandom RANDOM = new SecureRandom();

  private DataPlaneCertificates() {}

  /** A certificate and its key. */
  public static final class Issued {
    private final X509Certificate certificate;
    private final PrivateKey key;

    public Issued(X509Certificate certificate, PrivateKey key) {
      this.certificate = certificate;
      this.key = key;
    }

    public X509Certificate getCertificate() {
      return certificate;
    }

    public PrivateKey getKey() {
      return key;
    }
  }

  /** The URI that names a job of the namespace. */
  public static String jobUri(String namespace, BigInteger jobId, String jobName, String jobUid) {
    return URI_PREFIX + namespace + ":job:" + jobId + ":" + jobName + ":" + jobUid;
  }

  /** The job ID that a certificate names for the namespace, if it names one. */
  public static Optional<BigInteger> jobIdOf(X509Certificate certificate, String namespace) {
    var prefix = URI_PREFIX + namespace + ":job:";
    try {
      Collection<List<?>> names = certificate.getSubjectAlternativeNames();
      if (names == null) {
        return Optional.empty();
      }
      for (var name : names) {
        if (name.size() == 2
            && Integer.valueOf(6).equals(name.get(0))
            && name.get(1) instanceof String
            && ((String) name.get(1)).startsWith(prefix)) {
          var rest = ((String) name.get(1)).substring(prefix.length());
          var end = rest.indexOf(':');
          var digits = end < 0 ? rest : rest.substring(0, end);
          if (digits.matches("[1-9][0-9]{0,18}|0")) {
            return Optional.of(new BigInteger(digits));
          }
        }
      }
    } catch (java.security.cert.CertificateParsingException e) {
      return Optional.empty();
    }
    return Optional.empty();
  }

  /** The URIs of a certificate's subject alternative names. */
  public static List<String> urisOf(X509Certificate certificate) {
    var result = new ArrayList<String>();
    try {
      var names = certificate.getSubjectAlternativeNames();
      if (names != null) {
        for (var name : names) {
          if (name.size() == 2 && Integer.valueOf(6).equals(name.get(0))) {
            result.add(String.valueOf(name.get(1)));
          }
        }
      }
    } catch (java.security.cert.CertificateParsingException e) {
      /* None. */
    }
    return result;
  }

  private static KeyPair newKeyPair() throws GeneralSecurityException {
    var generator = KeyPairGenerator.getInstance("EC");
    generator.initialize(new ECGenParameterSpec("secp256r1"), RANDOM);
    return generator.generateKeyPair();
  }

  private static BigInteger newSerial() {
    /* 127 random bits: positive, unique. */
    return new BigInteger(127, RANDOM).setBit(126);
  }

  private static X500Name name(String namespace, String commonName) {
    var cn = commonName.length() > 64 ? commonName.substring(0, 64) : commonName;
    return new X500NameBuilder(BCStyle.INSTANCE)
        .addRDN(BCStyle.O, "osstreams data plane")
        .addRDN(BCStyle.OU, namespace.length() > 64 ? namespace.substring(0, 64) : namespace)
        .addRDN(BCStyle.CN, cn)
        .build();
  }

  private static X509Certificate sign(X509v3CertificateBuilder builder, PrivateKey key)
      throws GeneralSecurityException {
    try {
      var signer = new JcaContentSignerBuilder("SHA256withECDSA").build(key);
      return new JcaX509CertificateConverter().getCertificate(builder.build(signer));
    } catch (OperatorCreationException e) {
      throw new GeneralSecurityException("cannot sign: " + e.getMessage(), e);
    }
  }

  /** A new CA of the namespace's data plane, valid for the duration from now. */
  public static Issued newCa(String namespace, Duration validity, Instant now)
      throws GeneralSecurityException {
    var keys = newKeyPair();
    var subject = name(namespace, "osstreams data-plane CA " + now.getEpochSecond());
    var builder =
        new JcaX509v3CertificateBuilder(
            subject,
            newSerial(),
            Date.from(now.minus(BACKDATE)),
            Date.from(now.plus(validity)),
            subject,
            keys.getPublic());
    try {
      var utils = new JcaX509ExtensionUtils();
      builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(0));
      builder.addExtension(
          Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
      builder.addExtension(
          Extension.subjectKeyIdentifier,
          false,
          utils.createSubjectKeyIdentifier(keys.getPublic()));
    } catch (CertIOException e) {
      throw new GeneralSecurityException(e.getMessage(), e);
    }
    return new Issued(sign(builder, keys.getPrivate()), keys.getPrivate());
  }

  /**
   * A new certificate of the job, by the CA, valid for the duration from now (no longer than the
   * CA).
   */
  public static Issued newJobCertificate(
      Issued ca,
      String namespace,
      BigInteger jobId,
      String jobName,
      String jobUid,
      Duration validity,
      Instant now)
      throws GeneralSecurityException {
    var keys = newKeyPair();
    var caCert = ca.getCertificate();
    var notAfter = now.plus(validity);
    if (notAfter.isAfter(caCert.getNotAfter().toInstant())) {
      notAfter = caCert.getNotAfter().toInstant();
    }
    var builder =
        new JcaX509v3CertificateBuilder(
            caCert,
            newSerial(),
            Date.from(now.minus(BACKDATE)),
            Date.from(notAfter),
            name(namespace, jobName),
            keys.getPublic());
    try {
      var utils = new JcaX509ExtensionUtils();
      builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
      builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature));
      builder.addExtension(
          Extension.extendedKeyUsage,
          false,
          new ExtendedKeyUsage(
              new KeyPurposeId[] {KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth}));
      builder.addExtension(
          Extension.subjectAlternativeName,
          false,
          new GeneralNames(
              new GeneralName(
                  GeneralName.uniformResourceIdentifier,
                  jobUri(namespace, jobId, jobName, jobUid))));
      builder.addExtension(
          Extension.subjectKeyIdentifier,
          false,
          utils.createSubjectKeyIdentifier(keys.getPublic()));
      builder.addExtension(
          Extension.authorityKeyIdentifier, false, utils.createAuthorityKeyIdentifier(caCert));
    } catch (CertIOException e) {
      throw new GeneralSecurityException(e.getMessage(), e);
    }
    return new Issued(sign(builder, ca.getKey()), keys.getPrivate());
  }

  /** Whether the certificate was signed by the CA's key. */
  public static boolean issuedBy(X509Certificate certificate, X509Certificate ca) {
    if (!certificate.getIssuerX500Principal().equals(ca.getSubjectX500Principal())) {
      return false;
    }
    try {
      certificate.verify(ca.getPublicKey());
      return true;
    } catch (GeneralSecurityException e) {
      return false;
    }
  }

  /** Whether the key is the certificate's. */
  public static boolean matches(X509Certificate certificate, PrivateKey key) {
    try {
      var signature = java.security.Signature.getInstance("SHA256withECDSA");
      signature.initSign(key);
      var data = "osstreams-data-tls-key-check".getBytes(StandardCharsets.US_ASCII);
      signature.update(data);
      var signed = signature.sign();
      signature.initVerify(certificate.getPublicKey());
      signature.update(data);
      return signature.verify(signed);
    } catch (GeneralSecurityException e) {
      return false;
    }
  }

  /** A certificate revoked, as a CRL lists it: its serial, since when, and why (RFC 5280). */
  public static final class Revocation {
    private final BigInteger serial;
    private final Instant since;
    private final int reason;

    public Revocation(BigInteger serial, Instant since, int reason) {
      this.serial = serial;
      this.since = since;
      this.reason = reason;
    }

    public BigInteger getSerial() {
      return serial;
    }

    public Instant getSince() {
      return since;
    }

    public int getReason() {
      return reason;
    }
  }

  /**
   * A CRL of the CA (X.509 v2): the certificates revoked, valid from a little before now (the
   * clocks of the nodes differ a little) until nextUpdate, numbered (the CRL number extension: a
   * later CRL of the CA has a greater one). The runtime refuses a peer whose certificate it lists,
   * and makes no connection with a CRL past its nextUpdate.
   */
  public static X509CRL newCrl(
      Issued ca, List<Revocation> revoked, BigInteger number, Instant now, Instant nextUpdate)
      throws GeneralSecurityException {
    var caCert = ca.getCertificate();
    var builder =
        new JcaX509v2CRLBuilder(caCert.getSubjectX500Principal(), Date.from(now.minus(BACKDATE)));
    builder.setNextUpdate(Date.from(nextUpdate));
    for (var r : revoked) {
      builder.addCRLEntry(r.getSerial(), Date.from(r.getSince()), r.getReason());
    }
    try {
      var utils = new JcaX509ExtensionUtils();
      builder.addExtension(Extension.cRLNumber, false, new CRLNumber(number));
      builder.addExtension(
          Extension.authorityKeyIdentifier, false, utils.createAuthorityKeyIdentifier(caCert));
      var signer = new JcaContentSignerBuilder("SHA256withECDSA").build(ca.getKey());
      return new JcaX509CRLConverter().getCRL(builder.build(signer));
    } catch (CertIOException | OperatorCreationException e) {
      throw new GeneralSecurityException("cannot sign a CRL: " + e.getMessage(), e);
    }
  }

  /** The CRL number of a CRL (0 if it has none). */
  public static BigInteger crlNumber(X509CRL crl) {
    var value = crl.getExtensionValue(Extension.cRLNumber.getId());
    if (value == null) {
      return BigInteger.ZERO;
    }
    try {
      return ASN1Integer.getInstance(JcaX509ExtensionUtils.parseExtensionValue(value)).getValue();
    } catch (IOException | IllegalArgumentException e) {
      return BigInteger.ZERO;
    }
  }

  /** Whether the CRL is the CA's: of its name, and signed by its key. */
  public static boolean crlOf(X509CRL crl, X509Certificate ca) {
    if (!crl.getIssuerX500Principal().equals(ca.getSubjectX500Principal())) {
      return false;
    }
    try {
      crl.verify(ca.getPublicKey());
      return true;
    } catch (GeneralSecurityException e) {
      return false;
    }
  }

  private static final byte[] ROTATION_CONTEXT =
      "osstreams data-plane CA rotation\0".getBytes(StandardCharsets.US_ASCII);

  /**
   * The statement that a CA makes when the controller replaces it with the next one (a rotation):
   * its signature of the next CA's certificate. A controller that starts trusts a CA that not every
   * job trusts yet if a CA that they trust signed it so: the controller that made both, during a
   * rotation (only it had the previous CA's key).
   */
  public static byte[] vouch(Issued previous, X509Certificate next)
      throws GeneralSecurityException {
    var signature = java.security.Signature.getInstance("SHA256withECDSA");
    signature.initSign(previous.getKey(), RANDOM);
    signature.update(ROTATION_CONTEXT);
    signature.update(next.getEncoded());
    return signature.sign();
  }

  /** Whether the previous CA signed the next one's certificate ({@link #vouch}). */
  public static boolean vouches(X509Certificate previous, X509Certificate next, byte[] statement) {
    try {
      var signature = java.security.Signature.getInstance("SHA256withECDSA");
      signature.initVerify(previous.getPublicKey());
      signature.update(ROTATION_CONTEXT);
      signature.update(next.getEncoded());
      return signature.verify(statement);
    } catch (GeneralSecurityException | IllegalArgumentException e) {
      return false;
    }
  }

  /** CRLs in PEM. */
  public static String crlPem(List<X509CRL> crls) {
    var out = new StringWriter();
    try (var writer = new JcaPEMWriter(out)) {
      for (var crl : crls) {
        writer.writeObject(crl);
      }
    } catch (IOException e) {
      throw new IllegalStateException("cannot write a CRL: " + e.getMessage(), e);
    }
    return out.toString();
  }

  /** Certificates in PEM. */
  public static String pem(List<X509Certificate> certificates) {
    var out = new StringWriter();
    try (var writer = new JcaPEMWriter(out)) {
      for (var certificate : certificates) {
        writer.writeObject(certificate);
      }
    } catch (IOException e) {
      throw new IllegalStateException("cannot write a certificate: " + e.getMessage(), e);
    }
    return out.toString();
  }

  /** A private key in PEM (PKCS#8). */
  public static String pem(PrivateKey key) {
    var out = new StringWriter();
    try (var writer = new JcaPEMWriter(out)) {
      writer.writeObject(new JcaPKCS8Generator(key, null));
    } catch (IOException e) {
      /* Never the key, nor a message that could quote it. */
      throw new IllegalStateException("cannot write a private key");
    }
    return out.toString();
  }
}
