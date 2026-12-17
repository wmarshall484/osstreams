/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.tls;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The CA bundle that the controller trusts and publishes to the PEs: the CAs of its files, and
 * those that left them less than a day ago, so that a rotation of the CA never leaves a client
 * without the CA of the certificate a server still serves; the config map's record of when a CA
 * left, for the next controller.
 */
public class CaBundleTest {

  @Rule public TemporaryFolder folder = new TemporaryFolder();

  private TestCertificates.Ca first;
  private TestCertificates.Ca second;
  private Path file;

  @Before
  public void setUp() throws Exception {
    first = TestCertificates.ca("test CA");
    second = TestCertificates.ca("test CA");
    file = first.write(folder.getRoot().toPath().resolve("ca.crt"));
  }

  private static void assertTrusts(CaBundle bundle, TestCertificates.Ca ca) throws Exception {
    var server = TestCertificates.server(ca, "localhost").certificate;
    bundle
        .trustManager()
        .checkServerTrusted(new java.security.cert.X509Certificate[] {server}, "RSA");
  }

  private static void assertDistrusts(CaBundle bundle, TestCertificates.Ca ca) throws Exception {
    var server = TestCertificates.server(ca, "localhost").certificate;
    assertThrows(
        CertificateException.class,
        () ->
            bundle
                .trustManager()
                .checkServerTrusted(new java.security.cert.X509Certificate[] {server}, "RSA"));
  }

  @Test
  public void rotation() throws Exception {
    var bundle = new CaBundle(List.of(file));
    var now = Instant.now();
    assertEquals(List.of(first.certificate), bundle.certificates());
    assertTrusts(bundle, first);
    assertDistrusts(bundle, second);
    assertFalse(bundle.refresh(now));
    /* The CA changes: both are trusted, the old one as retired since now. */
    second.write(file);
    assertTrue(bundle.refresh(now));
    assertEquals(List.of(second.certificate, first.certificate), bundle.certificates());
    assertEquals(
        Map.of(CaBundle.fingerprint(first.certificate), now.getEpochSecond()),
        bundle.retiredSeconds());
    assertTrusts(bundle, first);
    assertTrusts(bundle, second);
    assertTrue(bundle.pem().startsWith("-----BEGIN CERTIFICATE-----\n"));
    assertEquals(2, Pem.certificates(TestCertificates.bytes(bundle.pem())).size());
    /* Past the grace, the old one goes. */
    assertFalse(bundle.refresh(now.plus(Duration.ofHours(23))));
    assertTrue(bundle.refresh(now.plus(CaBundle.GRACE).plusSeconds(1)));
    assertEquals(List.of(second.certificate), bundle.certificates());
    assertDistrusts(bundle, first);
  }

  /* A CA that comes back to the files is current again. */
  @Test
  public void comeBack() throws Exception {
    var bundle = new CaBundle(List.of(file));
    var now = Instant.now();
    second.write(file);
    bundle.refresh(now);
    first.write(file);
    assertTrue(bundle.refresh(now));
    assertEquals(List.of(first.certificate, second.certificate), bundle.certificates());
    assertEquals(
        Map.of(CaBundle.fingerprint(second.certificate), now.getEpochSecond()),
        bundle.retiredSeconds());
  }

  /* A new controller takes the retired CAs of the config map, with their times. */
  @Test
  public void restore() throws Exception {
    second.write(file);
    var bundle = new CaBundle(List.of(file));
    var now = Instant.now();
    var pem = TestCertificates.pem(second.certificate) + TestCertificates.pem(first.certificate);
    var retiredAt = now.minus(Duration.ofHours(2)).getEpochSecond();
    var json = "{\"" + CaBundle.fingerprint(first.certificate) + "\":" + retiredAt + "}";
    bundle.restore(pem, CaBundle.parseRetired(json), now);
    assertEquals(List.of(second.certificate, first.certificate), bundle.certificates());
    assertEquals(json, bundle.retiredJson());
    assertTrusts(bundle, first);
    /* One retired longer ago than the grace is not taken. */
    var old = new CaBundle(List.of(file));
    old.restore(
        pem,
        Map.of(
            CaBundle.fingerprint(first.certificate),
            now.minus(CaBundle.GRACE).minusSeconds(1).getEpochSecond()),
        now);
    assertEquals(List.of(second.certificate), old.certificates());
  }

  @Test
  public void parseRetired() {
    assertEquals(Map.of("ab", 12L, "cd", 3L), CaBundle.parseRetired("{\"ab\":12, \"cd\": 3}"));
    assertEquals(Map.of(), CaBundle.parseRetired("{}"));
    assertEquals(Map.of(), CaBundle.parseRetired(null));
    assertEquals(Map.of(), CaBundle.parseRetired("{\"ab\":x}"));
    assertEquals(Map.of(), CaBundle.parseRetired("not json"));
  }

  /* Unreadable files leave the bundle as it was. */
  @Test
  public void unreadable() throws Exception {
    var bundle = new CaBundle(List.of(file));
    Files.writeString(file, "not a certificate");
    assertFalse(bundle.refresh(Instant.now()));
    assertEquals(List.of(first.certificate), bundle.certificates());
    assertThrows(
        IllegalArgumentException.class,
        () -> new CaBundle(List.of(folder.getRoot().toPath().resolve("missing.crt"))));
  }
}
