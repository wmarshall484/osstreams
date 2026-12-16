/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.instance.utils.JobUtils;
import com.ibm.streams.controller.k8s.utils.ProtectedSecrets;
import com.ibm.streams.controller.tls.CaBundle;
import com.ibm.streams.controller.tls.DataPlaneCertificates;
import com.ibm.streams.controller.tls.DataPlaneTls;
import com.ibm.streams.controller.tls.Pem;
import com.ibm.streams.mock.MockResourceBase;
import com.ibm.streams.mock.instance.MockResource;
import com.ibm.streams.utils.LogCapture;
import com.ibm.streams.utils.Probe;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;

/*
 * The data plane's TLS (DataPlaneTls): each job's certificate in a secret of its own, which its PE
 * pods alone mount; the installation's CA, which no pod mounts; renewal and CA rotation in place;
 * PEs that wait while a job's certificate cannot be had (fail closed); jobs that ask for the
 * transport's security without it. The upgrade that turns it on or off: ControllerRestartTest.
 */
public class DataPlaneTlsTest {

  private static final int TIMEOUT = 120;
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final String NS = MockResourceBase.KUBE_NAMESPACE;
  private static final String CA_SECRET = "streams-data-plane-ca";
  private static final String CRL_CONFIG_MAP = "streams-data-plane-crl";
  /* The CA's secret after a rotation: the previous CA's certificate and last CRL, never its key. */
  private static final Set<String> ROTATED_CA_KEYS =
      Set.of("ca.crt", "ca.key", "previous.crt", "previous.crl", "rotation.json", "ledger.json.gz");

  private final MockResource mock = new MockResource();
  private final LogCapture logs = new LogCapture();

  @Rule public TestRule rules = RuleChain.outerRule(logs).around(mock);

  /* A controller with data-plane TLS on. */
  private DataPlaneTls start() {
    mock.setDataPlaneTls(true);
    mock.restartController();
    return mock.getInstance().getDataPlaneTls();
  }

  private void submit(String name, int pes) {
    submit(JobUtils.makeJob(name, JobUtils.parallelSab, pes), pes);
  }

  private void submit(Job job, int pes) {
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted(job.getMetadata().getName(), TIMEOUT);
    Probe.watchUntil("Pods", TIMEOUT, () -> pods(job.getMetadata().getName()).size(), pes);
  }

  private List<Pod> pods(String name) {
    return mock.getPodClient().list().getItems().stream()
        .filter(p -> name.equals(p.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY)))
        .filter(p -> p.getMetadata().getDeletionTimestamp() == null)
        .collect(Collectors.toList());
  }

  private Job job(String name) {
    var job = mock.getJobClient().withName(name).get();
    assertNotNull(name, job);
    return job;
  }

  private static String secretNameOf(Job job) {
    var annotations = job.getMetadata().getAnnotations();
    return annotations == null ? null : annotations.get(DataPlaneTls.SECRET_ANNOTATION);
  }

  private Secret secret(String name) {
    return name == null ? null : mock.getClient().secrets().inNamespace(NS).withName(name).get();
  }

  private static byte[] data(Secret secret, String key) {
    return Base64.getDecoder().decode(secret.getData().get(key));
  }

  private static X509Certificate certificate(Secret secret) throws Exception {
    return Pem.certificates(data(secret, DataPlaneTls.CERT_KEY)).get(0);
  }

  private static List<String> trusted(Secret secret) throws Exception {
    return Pem.certificates(data(secret, DataPlaneTls.CA_KEY)).stream()
        .map(CaBundle::fingerprint)
        .collect(Collectors.toList());
  }

  private static X509Certificate caOf(Secret caSecret) throws Exception {
    return Pem.certificates(data(caSecret, DataPlaneTls.CA_KEY)).get(0);
  }

  private long events(String reason, String involved) {
    return mock.getEventClient().list().getItems().stream()
        .filter(e -> reason.equals(e.getReason()))
        .filter(e -> involved.equals(e.getInvolvedObject().getName()))
        .count();
  }

  /* Everything of the namespace but the secrets, as JSON. */
  private String resources() throws Exception {
    var client = mock.getClient();
    return MAPPER.writeValueAsString(
        List.of(
            mock.getJobClient().list(),
            mock.getPeClient().list(),
            mock.getPodClient().list(),
            mock.getConfigMapClient().list(),
            mock.getServiceClient().list(),
            mock.getEventClient().list(),
            client.apps().deployments().inNamespace(NS).list()));
  }

  /*
   * A job gets its certificate when it is submitted: in a secret of its own (owned by the job, of
   * an unguessable name, which no job may name), signed by the installation's CA (whose secret no
   * pod mounts), naming the job; its PE containers, and they alone, mount it and use TLS. No key
   * is in another resource or a log.
   */
  @Test
  public void jobGetsItsCertificate() throws Exception {
    start();
    submit("dtls", 2);
    var job = job("dtls");
    var uid = job.getMetadata().getUid();
    var name = secretNameOf(job);
    assertNotNull("annotation", name);
    assertTrue(name, name.matches("dtls-data-tls-[a-z0-9]{10}"));
    var secret = secret(name);
    assertNotNull(secret);
    assertEquals(DataPlaneTls.SECRET_TYPE, secret.getType());
    var labels = secret.getMetadata().getLabels();
    assertEquals("data-tls", labels.get("svc"));
    assertEquals("dtls", labels.get(STREAMS_JOB_LABEL_KEY));
    assertEquals(uid, labels.get("streams.ibm.com/job-uid"));
    assertEquals("osstreams", labels.get(ProtectedSecrets.PART_OF_LABEL));
    var owner = secret.getMetadata().getOwnerReferences();
    assertEquals(1, owner.size());
    assertEquals("Job", owner.get(0).getKind());
    assertEquals(uid, owner.get(0).getUid());
    assertEquals(Boolean.TRUE, owner.get(0).getController());
    /* The certificate: the job's URI, of the CA, for TLS clients and servers, its key's. */
    var caSecret = secret(CA_SECRET);
    assertNotNull("the CA's secret", caSecret);
    assertEquals(DataPlaneTls.CA_SECRET_TYPE, caSecret.getType());
    assertEquals(Set.of("ca.crt", "ca.key", "ledger.json.gz"), caSecret.getData().keySet());
    var ca = caOf(caSecret);
    var cert = certificate(secret);
    var jobId = job.getSpec().getId();
    assertEquals(
        List.of(DataPlaneCertificates.jobUri(NS, jobId, "dtls", uid)),
        DataPlaneCertificates.urisOf(cert));
    assertEquals(java.util.Optional.of(jobId), DataPlaneCertificates.jobIdOf(cert, NS));
    assertTrue(DataPlaneCertificates.issuedBy(cert, ca));
    assertTrue(
        cert.getExtendedKeyUsage().containsAll(List.of("1.3.6.1.5.5.7.3.1", "1.3.6.1.5.5.7.3.2")));
    assertEquals(-1, cert.getBasicConstraints());
    assertTrue(ca.getBasicConstraints() >= 0);
    assertTrue(
        DataPlaneCertificates.matches(cert, Pem.privateKey(data(secret, DataPlaneTls.KEY_KEY))));
    assertEquals(List.of(CaBundle.fingerprint(ca)), trusted(secret));
    var validity = Duration.between(Instant.now(), cert.getNotAfter().toInstant());
    assertTrue(validity.toString(), validity.compareTo(Duration.ofHours(719)) > 0);
    assertTrue(validity.toString(), validity.compareTo(Duration.ofHours(721)) < 0);
    /* The PE pods: the PE container mounts the three files, TLS on, stamped with the secret. */
    for (var pod : pods("dtls")) {
      var volumes =
          pod.getSpec().getVolumes().stream()
              .filter(v -> v.getSecret() != null)
              .collect(Collectors.toList());
      assertEquals(1, volumes.size());
      var volume = volumes.get(0);
      assertEquals(name, volume.getSecret().getSecretName());
      assertEquals(
          Set.of("tls.crt", "tls.key", "ca.crt"),
          volume.getSecret().getItems().stream().map(i -> i.getKey()).collect(Collectors.toSet()));
      assertEquals(Integer.valueOf(0444), volume.getSecret().getDefaultMode());
      var pe = pod.getSpec().getContainers().get(0);
      assertTrue(
          pe.getVolumeMounts().stream()
              .anyMatch(
                  m ->
                      m.getName().equals(volume.getName())
                          && m.getMountPath().equals(DataPlaneTls.DIRECTORY)
                          && Boolean.TRUE.equals(m.getReadOnly())));
      if (pod.getSpec().getInitContainers() != null) {
        for (var c : pod.getSpec().getInitContainers()) {
          assertTrue(
              c.getVolumeMounts().stream().noneMatch(m -> m.getName().equals(volume.getName())));
        }
      }
      var env =
          pe.getEnv().stream()
              .filter(e -> e.getValue() != null)
              .collect(Collectors.toMap(e -> e.getName(), e -> e.getValue()));
      assertEquals("TLSv1.3", env.get("STREAMS_TRANSPORT_SECURITY_TYPE"));
      assertEquals(DataPlaneTls.DIRECTORY, env.get("STREAMS_DATA_TLS_DIR"));
      assertEquals(
          "on:" + name, pod.getMetadata().getAnnotations().get(DataPlaneTls.STAMP_ANNOTATION));
      /* The stamp is the spec's, whatever the annotation says. */
      assertEquals("on:" + name, DataPlaneTls.stampOf(pod));
      pod.getMetadata().getAnnotations().put(DataPlaneTls.STAMP_ANNOTATION, "off");
      assertEquals("on:" + name, DataPlaneTls.stampOf(pod));
      /* No pod mounts the CA's secret. */
      assertTrue(
          pod.getSpec().getVolumes().stream()
              .noneMatch(
                  v -> v.getSecret() != null && CA_SECRET.equals(v.getSecret().getSecretName())));
    }
    /* No key elsewhere: no resource but the secrets, no log. */
    var all = resources();
    assertFalse("a resource has a private key", all.contains("PRIVATE KEY"));
    for (var s : List.of(secret, caSecret)) {
      for (var key : List.of(DataPlaneTls.KEY_KEY, DataPlaneTls.CA_PRIVATE_KEY)) {
        var encoded = s.getData().get(key);
        if (encoded == null) {
          continue;
        }
        var pem = new String(Base64.getDecoder().decode(encoded), StandardCharsets.US_ASCII);
        assertFalse("a resource has a key in base64", all.contains(encoded));
        var body = pem.lines().filter(l -> !l.startsWith("-----")).collect(Collectors.joining());
        assertFalse("a resource has a key", all.contains(body.substring(0, 40)));
        logs.assertNotLogged("a key", body.substring(0, 40));
        logs.assertNotLogged("a key in base64", encoded);
      }
    }
    logs.assertNotLogged("a private key", "PRIVATE KEY");
    /* The job's config map has no key either (Streams put the transport's key there). */
    var cm = mock.getConfigMapClient().withName("dtls").get();
    assertNotNull(cm);
    assertFalse(cm.getData().containsKey("transport.key"));
    /* No job may name the secrets. */
    for (var s : List.of(name, CA_SECRET)) {
      assertTrue(s, ProtectedSecrets.refusal(mock.getClient(), NS, Set.of(), s).isPresent());
    }
    assertTrue(ProtectedSecrets.refusal(null, NS, Set.of(), "x-data-tls-abcdefghij").isPresent());
    assertFalse(ProtectedSecrets.refusal(null, NS, Set.of(), "my-data-tls-certs").isPresent());
  }

  /* Two jobs, two certificates of the one CA. */
  @Test
  public void eachJobItsCertificate() throws Exception {
    start();
    submit("one", 1);
    submit("two", 1);
    var a = certificate(secret(secretNameOf(job("one"))));
    var b = certificate(secret(secretNameOf(job("two"))));
    assertNotEquals(
        DataPlaneCertificates.jobIdOf(a, NS).get(), DataPlaneCertificates.jobIdOf(b, NS).get());
    var ca = caOf(secret(CA_SECRET));
    assertTrue(DataPlaneCertificates.issuedBy(a, ca));
    assertTrue(DataPlaneCertificates.issuedBy(b, ca));
  }

  /* Off (the default): no secret, no CA, the PEs talk in clear, stamped "off". */
  @Test
  public void offByDefault() {
    submit("plain", 1);
    assertNull(secretNameOf(job("plain")));
    assertNull(secret(CA_SECRET));
    for (var pod : pods("plain")) {
      assertTrue(pod.getSpec().getVolumes().stream().noneMatch(v -> v.getSecret() != null));
      var env =
          pod.getSpec().getContainers().get(0).getEnv().stream()
              .filter(e -> e.getValue() != null)
              .collect(Collectors.toMap(e -> e.getName(), e -> e.getValue()));
      assertEquals("none", env.get("STREAMS_TRANSPORT_SECURITY_TYPE"));
      assertFalse(env.containsKey("STREAMS_DATA_TLS_DIR"));
      assertEquals("off", pod.getMetadata().getAnnotations().get(DataPlaneTls.STAMP_ANNOTATION));
    }
  }

  /*
   * A job that asks for the transport's security (Streams' transportSecurityType) without
   * data-plane TLS is refused, rather than run in clear; with it, it runs with TLS.
   */
  @Test
  public void transportSecurityNeedsDataPlaneTls() {
    var job = JobUtils.makeJob("asks", JobUtils.parallelSab, 1);
    job.getSpec().getProcessingElement().setTransportSecurityType("TLSv1.2");
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    Probe.watchUntil(
        "SubmissionFailed", TIMEOUT, () -> events("SubmissionFailed", "asks") > 0, true);
    assertTrue(pods("asks").isEmpty());
    mock.getJobClient().withName("asks").delete();
    Probe.watchUntil(
        "Deleted", TIMEOUT, () -> mock.getJobClient().withName("asks").get() == null, true);
    start();
    var again = JobUtils.makeJob("asks2", JobUtils.parallelSab, 1);
    again.getSpec().getProcessingElement().setTransportSecurityType("TLSv1.2");
    submit(again, 1);
    assertNotNull(secretNameOf(job("asks2")));
  }

  /*
   * Renewal in place: a certificate that expires within renewBefore is issued again in the same
   * secret (same UID): the kubelet updates the PEs' files, no PE is launched again.
   */
  @Test
  public void renewalInPlace() throws Exception {
    mock.setDataTlsDurations(
        Duration.ofHours(10),
        Duration.ofHours(4),
        Duration.ofDays(3650),
        Duration.ofSeconds(300),
        Duration.ofHours(24));
    var tls = start();
    submit("renew", 2);
    var name = secretNameOf(job("renew"));
    var before = secret(name);
    var cert = certificate(before);
    var launches =
        mock.getPeClient().list().getItems().stream()
            .map(pe -> pe.getSpec().getLaunchCount())
            .collect(Collectors.toList());
    /* Nothing to do yet. */
    tls.maintain();
    assertEquals(cert, certificate(secret(name)));
    /* Seven hours later: within renewBefore. */
    var later = Instant.now().plus(Duration.ofHours(7));
    tls.setClock(() -> later);
    tls.maintain();
    var after = secret(name);
    assertEquals(before.getMetadata().getUid(), after.getMetadata().getUid());
    var renewed = certificate(after);
    assertNotEquals(cert, renewed);
    assertTrue(renewed.getNotAfter().toInstant().isAfter(later.plus(Duration.ofHours(9))));
    assertEquals(
        DataPlaneCertificates.jobIdOf(cert, NS), DataPlaneCertificates.jobIdOf(renewed, NS));
    assertEquals(
        launches,
        mock.getPeClient().list().getItems().stream()
            .map(pe -> pe.getSpec().getLaunchCount())
            .collect(Collectors.toList()));
    for (var pod : pods("renew")) {
      assertEquals("on:" + name, DataPlaneTls.stampOf(pod));
    }
  }

  /*
   * A rotation of the CA (its secret deleted): a new CA, trusted at once with the previous one in
   * every job's secret; the jobs' certificates issued by the new CA once the switch delay has
   * passed; the previous CA dropped once the overlap has passed too. In place: no PE relaunched.
   */
  @Test
  public void caRotation() throws Exception {
    var tls = start();
    submit("rotate", 1);
    var name = secretNameOf(job("rotate"));
    var oldCa = caOf(secret(CA_SECRET));
    var oldCert = certificate(secret(name));
    var uid = secret(name).getMetadata().getUid();
    var now = Instant.now();
    var newCa = deleteCa(tls, now);
    assertNotEquals(CaBundle.fingerprint(oldCa), CaBundle.fingerprint(newCa));
    assertEquals(
        List.of(CaBundle.fingerprint(newCa), CaBundle.fingerprint(oldCa)), trusted(secret(name)));
    assertEquals(oldCert, certificate(secret(name)));
    /* After the switch delay: the certificate of the new CA. */
    var switched = now.plus(Duration.ofSeconds(301));
    tls.setClock(() -> switched);
    tls.maintain();
    var cert = certificate(secret(name));
    assertTrue(DataPlaneCertificates.issuedBy(cert, newCa));
    assertEquals(
        List.of(CaBundle.fingerprint(newCa), CaBundle.fingerprint(oldCa)), trusted(secret(name)));
    /* After the overlap: the new CA alone. */
    var done = now.plus(Duration.ofSeconds(300)).plus(Duration.ofHours(24)).plusSeconds(1);
    tls.setClock(() -> done);
    tls.maintain();
    assertEquals(List.of(CaBundle.fingerprint(newCa)), trusted(secret(name)));
    assertEquals(uid, secret(name).getMetadata().getUid());
    assertEquals(
        1,
        mock.getPeClient().list().getItems().stream()
            .filter(pe -> pe.getMetadata().getName().startsWith("rotate-"))
            .mapToInt(pe -> pe.getSpec().getLaunchCount())
            .max()
            .getAsInt());
  }

  /*
   * During the switch delay, a certificate of the previous CA, which every PE trusts already,
   * stays even if it is due; it is issued again by the new CA once the delay has passed. The
   * previous CA's key is never kept: nothing is issued by it again. A new job gets a certificate
   * of the new CA.
   */
  @Test
  public void renewalWaitsForTheSwitch() throws Exception {
    mock.setDataTlsDurations(
        Duration.ofHours(10),
        Duration.ofHours(4),
        Duration.ofDays(3650),
        Duration.ofSeconds(300),
        Duration.ofHours(24));
    var tls = start();
    submit("switch", 1);
    var name = secretNameOf(job("switch"));
    var oldCa = caOf(secret(CA_SECRET));
    var first = certificate(secret(name));
    /*
     * A new CA a minute before the certificate is due (renewBefore 4 h of 10 h); two minutes
     * later, within the switch delay, it is due, and stays.
     */
    var later = Instant.now().plus(Duration.ofHours(6)).minus(Duration.ofMinutes(1));
    var newCa = deleteCa(tls, later);
    var caSecret = secret(CA_SECRET);
    assertNotEquals(oldCa, newCa);
    assertEquals(ROTATED_CA_KEYS, caSecret.getData().keySet());
    assertEquals(first, certificate(secret(name)));
    var due = later.plus(Duration.ofMinutes(2));
    tls.setClock(() -> due);
    tls.maintain();
    assertEquals(first, certificate(secret(name)));
    assertEquals(
        List.of(CaBundle.fingerprint(newCa), CaBundle.fingerprint(oldCa)), trusted(secret(name)));
    /* A new job: of the new CA. */
    submit("newjob", 1);
    assertTrue(
        DataPlaneCertificates.issuedBy(certificate(secret(secretNameOf(job("newjob")))), newCa));
    /* After the switch delay: of the new CA. */
    var switched = later.plus(Duration.ofSeconds(301));
    tls.setClock(() -> switched);
    tls.maintain();
    var renewed = certificate(secret(name));
    assertNotEquals(first, renewed);
    assertTrue(DataPlaneCertificates.issuedBy(renewed, newCa));
    assertEquals(ROTATED_CA_KEYS, secret(CA_SECRET).getData().keySet());
  }

  /*
   * A rotation (the CA's secret deleted) keeps as previous CAs only those trusted still: the current
   * one, and the previous ones within their overlap. A secret of an earlier version that has the
   * previous CA's key loses it when the controller starts.
   */
  @Test
  public void rotationKeepsOnlyCasTrustedStill() throws Exception {
    var tls = start();
    submit("rot", 1);
    var name = secretNameOf(job("rot"));
    var ca1 = caOf(secret(CA_SECRET));
    var t0 = Instant.now();
    var ca2 = rotate(tls, t0);
    assertEquals(List.of(fp(ca2), fp(ca1)), trusted(secret(name)));
    /* Again within the overlap: both previous ones stay trusted. */
    var t1 = t0.plus(Duration.ofHours(1));
    var ca3 = rotate(tls, t1);
    assertEquals(List.of(fp(ca3), fp(ca2), fp(ca1)), trusted(secret(name)));
    var switched = t1.plus(Duration.ofSeconds(301));
    tls.setClock(() -> switched);
    tls.maintain();
    assertTrue(DataPlaneCertificates.issuedBy(certificate(secret(name)), ca3));
    /* Again after the overlap: the current one alone. */
    var t2 = t1.plus(Duration.ofHours(25));
    var ca4 = rotate(tls, t2);
    assertEquals(List.of(fp(ca4), fp(ca3)), trusted(secret(name)));
    assertTrue(DataPlaneCertificates.issuedBy(certificate(secret(name)), ca3));
    assertEquals(
        List.of(fp(ca3)),
        Pem.certificates(data(secret(CA_SECRET), DataPlaneTls.PREVIOUS_KEY)).stream()
            .map(CaBundle::fingerprint)
            .collect(Collectors.toList()));
    /* An earlier version's previous.key: removed at start. */
    mock.stopController();
    var caSecret = secret(CA_SECRET);
    caSecret.getData().put(DataPlaneTls.PREVIOUS_PRIVATE_KEY, caSecret.getData().get("ca.key"));
    mock.getClient().secrets().inNamespace(NS).resource(caSecret).update();
    mock.restartController();
    Probe.watchUntil(
        "previous.key removed",
        TIMEOUT,
        () -> secret(CA_SECRET).getData().containsKey(DataPlaneTls.PREVIOUS_PRIVATE_KEY),
        false);
    assertEquals(ca4, caOf(secret(CA_SECRET)));
  }

  private static String fp(X509Certificate c) {
    return CaBundle.fingerprint(c);
  }

  /*
   * Delete the CA's secret at `when` (the controller's clock): the new CA, which the controller
   * makes at once (it watches the secrets), or at the round the test runs.
   */
  private X509Certificate deleteCa(DataPlaneTls tls, Instant when) throws Exception {
    var old = fp(caOf(secret(CA_SECRET)));
    tls.setClock(() -> when);
    mock.getClient().secrets().inNamespace(NS).withName(CA_SECRET).delete();
    /* Gone (or already made again by the controller, which saw it go): no round before. */
    Probe.watchUntil(
        "The CA's secret gone",
        TIMEOUT,
        () -> {
          var secret = secret(CA_SECRET);
          try {
            return secret == null || !old.equals(fp(caOf(secret)));
          } catch (Exception e) {
            return false;
          }
        },
        true);
    Probe.watchUntil(
        "A new CA",
        TIMEOUT,
        () -> {
          tls.maintain();
          var secret = secret(CA_SECRET);
          try {
            return secret != null && !old.equals(fp(caOf(secret)));
          } catch (Exception e) {
            return false;
          }
        },
        true);
    tls.maintain();
    return caOf(secret(CA_SECRET));
  }

  /* Delete the CA's secret at `when`: the new CA. */
  private X509Certificate rotate(DataPlaneTls tls, Instant when) throws Exception {
    deleteCa(tls, when);
    var caSecret = secret(CA_SECRET);
    assertNotNull(caSecret);
    assertFalse(caSecret.getData().containsKey(DataPlaneTls.PREVIOUS_PRIVATE_KEY));
    return caOf(caSecret);
  }

  /*
   * A caDuration too short for a certificate's validity, renewBefore and the switch delay (every
   * round would make a new CA): twice their sum is used.
   */
  @Test
  public void shortCaDurationIsClamped() throws Exception {
    mock.setDataTlsDurations(
        Duration.ofHours(10),
        Duration.ofHours(4),
        Duration.ofHours(12),
        Duration.ofSeconds(300),
        Duration.ofHours(24));
    var tls = start();
    submit("clamp", 1);
    var ca = caOf(secret(CA_SECRET));
    var validity = Duration.between(Instant.now(), ca.getNotAfter().toInstant());
    assertTrue(validity.toString(), validity.compareTo(Duration.ofHours(28)) > 0);
    var later = Instant.now().plus(Duration.ofHours(1));
    tls.setClock(() -> later);
    tls.maintain();
    tls.maintain();
    assertEquals(ca, caOf(secret(CA_SECRET)));
  }

  /* A CA that would expire before a certificate it issues now is replaced the same way. */
  @Test
  public void caRenewedBeforeItExpires() throws Exception {
    mock.setDataTlsDurations(
        Duration.ofHours(10),
        Duration.ofHours(4),
        Duration.ofDays(2),
        Duration.ofSeconds(300),
        Duration.ofHours(24));
    var tls = start();
    submit("caexp", 1);
    var oldCa = caOf(secret(CA_SECRET));
    tls.maintain();
    assertEquals(oldCa, caOf(secret(CA_SECRET)));
    var later = Instant.now().plus(Duration.ofHours(36));
    tls.setClock(() -> later);
    tls.maintain();
    var newCa = caOf(secret(CA_SECRET));
    assertNotEquals(oldCa, newCa);
    var trusted = trusted(secret(secretNameOf(job("caexp"))));
    assertTrue(trusted.contains(CaBundle.fingerprint(newCa)));
    assertTrue(trusted.contains(CaBundle.fingerprint(oldCa)));
  }

  /*
   * Fail closed: a secret of the CA's name that is not a CA's (another type) is never used: the
   * job's PEs get no pod, the job says why (DataTlsFailed); once the secret is gone, the CA is
   * made, the job gets its certificate (DataTlsIssued) and its PEs their pods.
   */
  @Test
  public void failClosedThenRecovers() throws Exception {
    mock.getClient()
        .secrets()
        .inNamespace(NS)
        .resource(
            new SecretBuilder()
                .withNewMetadata()
                .withName(CA_SECRET)
                .endMetadata()
                .withType("Opaque")
                .addToData("ca.crt", Base64.getEncoder().encodeToString("x".getBytes()))
                .build())
        .create();
    var tls = start();
    tls.setRetryDelay(Duration.ofSeconds(1));
    var job = JobUtils.makeJob("closed", JobUtils.parallelSab, 2);
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    /* The job is not submitted until its PEs run: they wait. */
    Probe.watchUntil("DataTlsFailed", TIMEOUT, () -> events("DataTlsFailed", "closed") > 0, true);
    tls.maintain();
    assertTrue(pods("closed").isEmpty());
    assertNull(secretNameOf(job("closed")));
    mock.getClient().secrets().inNamespace(NS).withName(CA_SECRET).delete();
    Probe.watchUntil(
        "CA secret deleted, or made by the controller",
        TIMEOUT,
        () -> {
          var secret = secret(CA_SECRET);
          return secret == null || DataPlaneTls.CA_SECRET_TYPE.equals(secret.getType());
        },
        true);
    Probe.watchUntil(
        "Pods",
        TIMEOUT,
        () -> {
          tls.maintain();
          return pods("closed").size();
        },
        2);
    mock.assertJobSubmitted("closed", TIMEOUT);
    assertEquals(DataPlaneTls.CA_SECRET_TYPE, secret(CA_SECRET).getType());
    assertNotNull(secretNameOf(job("closed")));
    Probe.watchUntil("DataTlsIssued", TIMEOUT, () -> events("DataTlsIssued", "closed") > 0, true);
    for (var pod : pods("closed")) {
      assertTrue(
          pod.getMetadata().getAnnotations().get(DataPlaneTls.STAMP_ANNOTATION).startsWith("on:"));
    }
  }

  /*
   * A job's annotation that names a secret that is not its own (another job's) gets it nothing: a
   * secret of its own instead, at the next controller start.
   */
  @Test
  public void annotationOfAnotherJobIgnored() throws Exception {
    start();
    submit("first", 1);
    submit("second", 1);
    var firstSecret = secretNameOf(job("first"));
    var second = job("second");
    second.getMetadata().getAnnotations().put(DataPlaneTls.SECRET_ANNOTATION, firstSecret);
    mock.getJobClient().resource(second).update();
    mock.restartController();
    Probe.watchUntil(
        "Another secret",
        TIMEOUT,
        () -> {
          var n = secretNameOf(job("second"));
          return n != null && !n.equals(firstSecret);
        },
        true);
    var cert = certificate(secret(secretNameOf(job("second"))));
    assertEquals(
        java.util.Optional.of(job("second").getSpec().getId()),
        DataPlaneCertificates.jobIdOf(cert, NS));
  }

  private static String b64(String pem) {
    return Base64.getEncoder().encodeToString(pem.getBytes(StandardCharsets.US_ASCII));
  }

  private Secret caSecretOf(DataPlaneCertificates.Issued ca) {
    return new SecretBuilder()
        .withNewMetadata()
        .withName(CA_SECRET)
        .withNamespace(NS)
        .endMetadata()
        .withType(DataPlaneTls.CA_SECRET_TYPE)
        .addToData("ca.crt", b64(DataPlaneCertificates.pem(List.of(ca.getCertificate()))))
        .addToData("ca.key", b64(DataPlaneCertificates.pem(ca.getKey())))
        .build();
  }

  /* Write a CA into the CA's secret (someone who may write the namespace's secrets). */
  private void plant(DataPlaneCertificates.Issued ca) {
    var secret = secret(CA_SECRET);
    if (secret == null) {
      mock.getClient().secrets().inNamespace(NS).resource(caSecretOf(ca)).create();
      return;
    }
    secret.setData(caSecretOf(ca).getData());
    mock.getClient().secrets().inNamespace(NS).resource(secret).update();
  }

  /*
   * The controller keeps a CA only if it can tell it is its own: a CA's secret there before it,
   * which no job trusts, is replaced (DataTlsCaReplaced); one that the jobs trust is kept; a CA
   * written into it while the controller runs is refused (DataTlsCaRefused), never given to the
   * jobs, and the controller's written back; at a start with jobs, a CA that none of them trusts
   * is replaced, and the jobs' CA stays trusted for the overlap.
   */
  @Test
  public void caOfAnotherIsNeverUsed() throws Exception {
    var planted = DataPlaneCertificates.newCa(NS, Duration.ofDays(10), Instant.now());
    plant(planted);
    start();
    var ca = caOf(secret(CA_SECRET));
    assertNotEquals(fp(planted.getCertificate()), fp(ca));
    Probe.watchUntil(
        "DataTlsCaReplaced", TIMEOUT, () -> events("DataTlsCaReplaced", CA_SECRET) > 0, true);
    submit("trusting", 1);
    var name = secretNameOf(job("trusting"));
    assertTrue(DataPlaneCertificates.issuedBy(certificate(secret(name)), ca));
    assertEquals(List.of(fp(ca)), trusted(secret(name)));
    /* A controller that starts again keeps it: the job trusts it. */
    mock.restartController();
    assertEquals(ca, caOf(secret(CA_SECRET)));
    /* While the controller runs: refused, written back. */
    plant(planted);
    var tls = mock.getInstance().getDataPlaneTls();
    tls.maintain();
    assertEquals(ca, caOf(secret(CA_SECRET)));
    Probe.watchUntil(
        "DataTlsCaRefused", TIMEOUT, () -> events("DataTlsCaRefused", CA_SECRET) > 0, true);
    tls.maintain();
    assertEquals(List.of(fp(ca)), trusted(secret(name)));
    assertTrue(DataPlaneCertificates.issuedBy(certificate(secret(name)), ca));
    /* At a start, a CA that no job trusts: replaced; the jobs' CA trusted for the overlap. */
    mock.stopController();
    plant(planted);
    mock.restartController();
    var replaced = caOf(secret(CA_SECRET));
    assertNotEquals(fp(planted.getCertificate()), fp(replaced));
    assertNotEquals(fp(ca), fp(replaced));
    var wanted = List.of(fp(replaced), fp(ca));
    Probe.watchUntil(
        "Trusted",
        TIMEOUT,
        () -> {
          try {
            return wanted.equals(trusted(secret(name)));
          } catch (Exception e) {
            return false;
          }
        },
        true);
    assertTrue(
        events("DataTlsCaReplaced", CA_SECRET) >= 2
            || mock.getEventClient().list().getItems().stream()
                .anyMatch(
                    e ->
                        "DataTlsCaReplaced".equals(e.getReason())
                            && "Warning".equals(e.getType())));
    logs.assertNotLogged("a private key", "PRIVATE KEY");
  }

  /*
   * A job's secret deleted while the controller runs: the job gets another at the next round, and
   * its PEs are launched again with it.
   */
  @Test
  public void deletedSecretIsReplacedAtOnce() throws Exception {
    shortDurations();
    var tls = start();
    submit("gone", 2);
    var name = secretNameOf(job("gone"));
    var old = certificate(secret(name));
    var ca = caOf(secret(CA_SECRET));
    var deleted = Instant.now();
    mock.getClient().secrets().inNamespace(NS).withName(name).delete();
    Probe.watchUntil("Deleted", TIMEOUT, () -> secret(name) == null, true);
    tls.maintain();
    var other = secretNameOf(job("gone"));
    assertNotNull(other);
    assertNotEquals(name, other);
    var replacement = certificate(secret(other));
    assertTrue(DataPlaneCertificates.issuedBy(replacement, ca));
    /* Its certificate: revoked once the switch delay has passed (the job lives on). */
    assertFalse("listed during the switch delay", listed(ca, old));
    var switched = deleted.plus(Duration.ofSeconds(310));
    tls.setClock(() -> switched);
    tls.maintain();
    assertTrue("listed after the switch delay", listed(ca, old));
    assertEquals(java.security.cert.CRLReason.SUPERSEDED, reasonListed(ca, old));
    assertFalse(listed(ca, replacement));
    tls.setClock(Instant::now);
    Probe.watchUntil(
        "Relaunched with the other secret",
        TIMEOUT,
        () -> {
          var pods = pods("gone");
          return pods.size() == 2
              && pods.stream().allMatch(p -> ("on:" + other).equals(DataPlaneTls.stampOf(p)));
        },
        true);
  }

  /*
   * Contents of a job's secret that the controller did not write (a certificate of another CA and
   * that CA to trust, a key that is not the certificate's), or a secret of its name made again by
   * someone else: repaired in place (DataTlsRepaired), never given to the PEs as they were.
   */
  @Test
  public void forgedSecretIsRepaired() throws Exception {
    var tls = start();
    submit("forged", 1);
    var job = job("forged");
    var name = secretNameOf(job);
    var ca = caOf(secret(CA_SECRET));
    var other = DataPlaneCertificates.newCa(NS, Duration.ofDays(1), Instant.now());
    var forged =
        DataPlaneCertificates.newJobCertificate(
            other,
            NS,
            job.getSpec().getId(),
            "forged",
            job.getMetadata().getUid(),
            Duration.ofHours(10),
            Instant.now());
    var secret = secret(name);
    secret
        .getData()
        .put("tls.crt", b64(DataPlaneCertificates.pem(List.of(forged.getCertificate()))));
    secret.getData().put("tls.key", b64(DataPlaneCertificates.pem(forged.getKey())));
    secret
        .getData()
        .put("ca.crt", b64(DataPlaneCertificates.pem(List.of(ca, other.getCertificate()))));
    mock.getClient().secrets().inNamespace(NS).resource(secret).update();
    tls.maintain();
    var repaired = secret(name);
    assertEquals(secret.getMetadata().getUid(), repaired.getMetadata().getUid());
    assertTrue(DataPlaneCertificates.issuedBy(certificate(repaired), ca));
    assertEquals(List.of(fp(ca)), trusted(repaired));
    Probe.watchUntil("DataTlsRepaired", TIMEOUT, () -> events("DataTlsRepaired", "forged"), 1L);
    /* A key that is not the certificate's. */
    repaired.getData().put("tls.key", b64(DataPlaneCertificates.pem(other.getKey())));
    mock.getClient().secrets().inNamespace(NS).resource(repaired).update();
    tls.maintain();
    assertTrue(
        DataPlaneCertificates.matches(
            certificate(secret(name)), Pem.privateKey(data(secret(name), "tls.key"))));
    /* Made again by someone else, of the same name: another UID. */
    mock.getClient().secrets().inNamespace(NS).withName(name).delete();
    Probe.watchUntil("Deleted", TIMEOUT, () -> secret(name) == null, true);
    var again = new SecretBuilder(secret).editMetadata().withUid(null).withResourceVersion(null);
    mock.getClient().secrets().inNamespace(NS).resource(again.endMetadata().build()).create();
    tls.maintain();
    /* (Another secret if a round ran while the secret was gone.) */
    var now = secretNameOf(job("forged"));
    assertTrue(DataPlaneCertificates.issuedBy(certificate(secret(now)), ca));
    assertEquals(List.of(fp(ca)), trusted(secret(now)));
    if (now.equals(name)) {
      Probe.watchUntil("DataTlsRepaired", TIMEOUT, () -> events("DataTlsRepaired", "forged"), 3L);
    }
  }

  /*
   * A job that asks for the transport's security, after an upgrade that turns data-plane TLS off:
   * its PEs are not launched again in clear (their pods keep running), a PE without a pod gets
   * none, and the job says why (DataTlsRequired). Once data-plane TLS is on again, they get their
   * pods.
   */
  @Test
  public void transportSecurityHeldWhenTurnedOff() throws Exception {
    start();
    var job = JobUtils.makeJob("held", JobUtils.parallelSab, 2);
    job.getSpec().getProcessingElement().setTransportSecurityType("TLSv1.2");
    submit(job, 2);
    var uids = pods("held").stream().map(p -> p.getMetadata().getUid()).collect(Collectors.toSet());
    mock.setDataPlaneTls(false);
    mock.restartController();
    Probe.watchUntil("DataTlsRequired", TIMEOUT, () -> events("DataTlsRequired", "held") > 0, true);
    assertEquals(
        uids, pods("held").stream().map(p -> p.getMetadata().getUid()).collect(Collectors.toSet()));
    for (var pod : pods("held")) {
      assertTrue(DataPlaneTls.stampOf(pod).startsWith("on:"));
    }
    /* Pods gone while no controller ran: none in clear. */
    mock.stopController();
    for (var pod : pods("held")) {
      mock.getPodClient().withName(pod.getMetadata().getName()).delete();
    }
    Probe.watchUntil("Pods deleted", TIMEOUT, () -> pods("held").size(), 0);
    mock.restartController();
    Probe.watchUntil(
        "DataTlsRequired", TIMEOUT, () -> events("DataTlsRequired", "held") >= 2, true);
    Thread.sleep(3000);
    assertTrue(pods("held").isEmpty());
    /* On again. */
    start();
    Probe.watchUntil("Pods", TIMEOUT, () -> pods("held").size(), 2);
    for (var pod : pods("held")) {
      assertTrue(DataPlaneTls.stampOf(pod).startsWith("on:"));
    }
  }

  /* The transport key of Streams that an earlier controller put in a job's config map: removed. */
  @Test
  public void legacyTransportKeyRemoved() {
    submit("legacykey", 1);
    mock.stopController();
    var cm = mock.getConfigMapClient().withName("legacykey").get();
    cm.getData().put("transport.key", "x");
    cm.getData().put("transport.cert", "y");
    mock.getConfigMapClient().resource(cm).update();
    mock.restartController();
    Probe.watchUntil(
        "Removed",
        TIMEOUT,
        () -> {
          var data = mock.getConfigMapClient().withName("legacykey").get().getData();
          return data.containsKey("transport.key") || data.containsKey("transport.cert");
        },
        false);
  }

  private long warnings(String reason, String involved) {
    return mock.getEventClient().list().getItems().stream()
        .filter(e -> reason.equals(e.getReason()) && "Warning".equals(e.getType()))
        .filter(e -> involved.equals(e.getInvolvedObject().getName()))
        .count();
  }

  /* Forge a job's secret: a certificate of another CA for the job, and that CA trusted too. */
  private void forge(String jobName) throws Exception {
    var job = job(jobName);
    var name = secretNameOf(job);
    var other = DataPlaneCertificates.newCa(NS, Duration.ofDays(1), Instant.now());
    var forged =
        DataPlaneCertificates.newJobCertificate(
            other,
            NS,
            job.getSpec().getId(),
            jobName,
            job.getMetadata().getUid(),
            Duration.ofHours(10),
            Instant.now());
    var secret = secret(name);
    secret
        .getData()
        .put("tls.crt", b64(DataPlaneCertificates.pem(List.of(forged.getCertificate()))));
    secret.getData().put("tls.key", b64(DataPlaneCertificates.pem(forged.getKey())));
    secret
        .getData()
        .put(
            "ca.crt",
            b64(
                DataPlaneCertificates.pem(
                    List.of(caOf(secret(CA_SECRET)), other.getCertificate()))));
    mock.getClient().secrets().inNamespace(NS).resource(secret).update();
  }

  private boolean good(String name, X509Certificate ca) {
    try {
      var secret = secret(name);
      return secret != null
          && DataPlaneCertificates.issuedBy(certificate(secret), ca)
          && List.of(fp(ca)).equals(trusted(secret));
    } catch (Exception e) {
      return false;
    }
  }

  /*
   * The API server fails to answer for the CA's secret when the controller starts: it asks again,
   * and keeps the CA; if it still fails, the CA is decided later with the jobs' secrets read at
   * start, never as if no job had one: the same CA, the jobs' secrets untouched.
   */
  @Test
  public void caKeptThroughAReadFailureAtStart() throws Exception {
    start();
    submit("blip", 1);
    var name = secretNameOf(job("blip"));
    var ca = caOf(secret(CA_SECRET));
    var cert = certificate(secret(name));
    var replaced = events("DataTlsCaReplaced", CA_SECRET);
    try {
      DataPlaneTls.failCaReads(1);
      mock.restartController();
      assertEquals(ca, caOf(secret(CA_SECRET)));
      DataPlaneTls.failCaReads(5);
      mock.restartController();
    } finally {
      DataPlaneTls.failCaReads(0);
    }
    var tls = mock.getInstance().getDataPlaneTls();
    Probe.watchUntil(
        "The job's secret",
        TIMEOUT,
        () -> {
          tls.maintain();
          return tls.current(job("blip")).isPresent();
        },
        true);
    assertEquals(ca, caOf(secret(CA_SECRET)));
    assertEquals(cert, certificate(secret(name)));
    assertEquals(List.of(fp(ca)), trusted(secret(name)));
    assertEquals(0, events("DataTlsRepaired", "blip"));
    assertEquals(replaced, events("DataTlsCaReplaced", CA_SECRET));
  }

  /*
   * At start, a CA is kept only if every job's secret trusts it: one that only a job's secret
   * (forged) trusts is replaced, with the CA that every job trusts as the previous one, and the
   * job's secret repaired.
   */
  @Test
  public void caKeptOnlyIfEveryJobTrustsIt() throws Exception {
    start();
    submit("everyone", 1);
    submit("someone", 1);
    var ca = caOf(secret(CA_SECRET));
    var planted = DataPlaneCertificates.newCa(NS, Duration.ofDays(10), Instant.now());
    mock.stopController();
    plant(planted);
    var secret = secret(secretNameOf(job("someone")));
    secret
        .getData()
        .put("ca.crt", b64(DataPlaneCertificates.pem(List.of(ca, planted.getCertificate()))));
    mock.getClient().secrets().inNamespace(NS).resource(secret).update();
    mock.restartController();
    var now = caOf(secret(CA_SECRET));
    assertNotEquals(fp(planted.getCertificate()), fp(now));
    assertNotEquals(fp(ca), fp(now));
    assertTrue(warnings("DataTlsCaReplaced", CA_SECRET) > 0);
    assertEquals(
        List.of(fp(ca)),
        Pem.certificates(data(secret(CA_SECRET), DataPlaneTls.PREVIOUS_KEY)).stream()
            .map(CaBundle::fingerprint)
            .collect(Collectors.toList()));
    for (var job : List.of("everyone", "someone")) {
      var name = secretNameOf(job(job));
      Probe.watchUntil(
          "The CAs " + job + " trusts",
          TIMEOUT,
          () -> {
            try {
              return List.of(fp(now), fp(ca)).equals(trusted(secret(name)));
            } catch (Exception e) {
              return false;
            }
          },
          true);
      /* Its certificate, of the previous CA, stays during the switch delay. */
      assertTrue(DataPlaneCertificates.issuedBy(certificate(secret(name)), ca));
    }
  }

  /*
   * The annotations of the CA's secret count only as far as they can be true: previous CAs
   * trusted no longer than the switch delay and the overlap after the CA was made, whatever the
   * annotation says; they leave the secret once their overlap ended.
   */
  @Test
  public void annotationsExtendNoTrust() throws Exception {
    var tls = start();
    submit("patched", 1);
    var name = secretNameOf(job("patched"));
    var ca1 = caOf(secret(CA_SECRET));
    var ca2 = rotate(tls, Instant.now());
    assertEquals(List.of(fp(ca2), fp(ca1)), trusted(secret(name)));
    mock.stopController();
    var caSecret = secret(CA_SECRET);
    var twoDaysAgo = Instant.now().minus(Duration.ofDays(2)).getEpochSecond();
    var later = Instant.now().plus(Duration.ofDays(100)).getEpochSecond();
    caSecret
        .getMetadata()
        .getAnnotations()
        .put(DataPlaneTls.CA_SINCE_ANNOTATION, Long.toString(twoDaysAgo));
    caSecret
        .getMetadata()
        .getAnnotations()
        .put(DataPlaneTls.PREVIOUS_UNTIL_ANNOTATION, Long.toString(later));
    mock.getClient().secrets().inNamespace(NS).resource(caSecret).update();
    mock.restartController();
    assertEquals(ca2, caOf(secret(CA_SECRET)));
    assertFalse(secret(CA_SECRET).getData().containsKey(DataPlaneTls.PREVIOUS_KEY));
    Probe.watchUntil("ca1 no longer trusted", TIMEOUT, () -> good(name, ca2), true);
  }

  /* Previous CAs leave the CA's secret once their overlap ended. */
  @Test
  public void previousCasLeaveTheSecret() throws Exception {
    var tls = start();
    submit("pruned", 1);
    var t0 = Instant.now();
    rotate(tls, t0);
    assertTrue(secret(CA_SECRET).getData().containsKey(DataPlaneTls.PREVIOUS_KEY));
    var after = t0.plus(Duration.ofHours(25));
    tls.setClock(() -> after);
    tls.maintain();
    assertFalse(secret(CA_SECRET).getData().containsKey(DataPlaneTls.PREVIOUS_KEY));
  }

  /*
   * The controller watches the secrets: a job's secret forged or deleted is repaired or replaced
   * at once, not at the next round (30 s); a new pod gets the job's secret only once it is
   * checked against what the secret holds now.
   */
  @Test
  public void secretChangesSeenAtOnce() throws Exception {
    shortDurations();
    start();
    submit("watched", 2);
    mock.restartController();
    var tls = mock.getInstance().getDataPlaneTls();
    var ca = caOf(secret(CA_SECRET));
    var name = secretNameOf(job("watched"));
    var issued = certificate(secret(name));
    var before = Instant.now();
    forge("watched");
    Probe.watchUntil("Repaired", 10, () -> good(name, ca), true);
    assertTrue(Duration.between(before, Instant.now()).compareTo(Duration.ofSeconds(10)) < 0);
    var repaired = certificate(secret(name));
    assertNotEquals(issued, repaired);
    /* A pod: the secret is checked as it is now (forged again, not reported yet or not). */
    forge("watched");
    var entry = tls.forPod(job("watched"));
    assertTrue(entry.isPresent());
    assertTrue(good(name, ca));
    var repairedAgain = certificate(secret(name));
    /* Deleted: another at once, and the PEs launched again with it. */
    mock.getClient().secrets().inNamespace(NS).withName(name).delete();
    Probe.watchUntil(
        "Another secret",
        10,
        () -> {
          var other = secretNameOf(job("watched"));
          return other != null && !other.equals(name) && good(other, ca);
        },
        true);
    var other = secretNameOf(job("watched"));
    Probe.watchUntil(
        "Relaunched",
        TIMEOUT,
        () -> {
          var pods = pods("watched");
          return pods.size() == 2
              && pods.stream().allMatch(p -> ("on:" + other).equals(DataPlaneTls.stampOf(p)));
        },
        true);
    /*
     * The certificates the controller issued and replaced (overwritten, repaired, deleted): none
     * listed during the switch delay, each listed after it; the job's last one not.
     */
    var last = certificate(secret(other));
    for (var c : List.of(issued, repaired, repairedAgain)) {
      assertFalse("listed during the switch delay", listed(ca, c));
    }
    var switched = Instant.now().plus(Duration.ofSeconds(310));
    tls.setClock(() -> switched);
    tls.maintain();
    for (var c : List.of(issued, repaired, repairedAgain)) {
      assertTrue("listed after the switch delay: " + c.getSerialNumber(), listed(ca, c));
      assertEquals(java.security.cert.CRLReason.SUPERSEDED, reasonListed(ca, c));
    }
    assertFalse(listed(ca, last));
    tls.setClock(Instant::now);
  }

  /*
   * Only the job's tls.crt overwritten (with a certificate of another CA): the controller repairs
   * it, and the certificate it issued, which the PEs may present still, is revoked after the
   * switch delay as any replaced one.
   */
  @Test
  public void overwrittenCertificateIsRevoked() throws Exception {
    shortDurations();
    var tls = start();
    submit("overwritten", 1);
    var ca = caOf(secret(CA_SECRET));
    var name = secretNameOf(job("overwritten"));
    var issued = certificate(secret(name));
    var job = job("overwritten");
    var other = DataPlaneCertificates.newCa(NS, Duration.ofDays(1), Instant.now());
    var foreign =
        DataPlaneCertificates.newJobCertificate(
            other,
            NS,
            job.getSpec().getId(),
            "overwritten",
            job.getMetadata().getUid(),
            Duration.ofHours(10),
            Instant.now());
    var secret = secret(name);
    secret
        .getData()
        .put("tls.crt", b64(DataPlaneCertificates.pem(List.of(foreign.getCertificate()))));
    var overwritten = Instant.now();
    mock.getClient().secrets().inNamespace(NS).resource(secret).update();
    Probe.watchUntil(
        "Repaired",
        TIMEOUT,
        () -> {
          try {
            var c = certificate(secret(name));
            return DataPlaneCertificates.issuedBy(c, ca) && !c.equals(issued);
          } catch (Exception e) {
            return false;
          }
        },
        true);
    var repaired = certificate(secret(name));
    assertFalse(listed(ca, issued));
    var switched = overwritten.plus(Duration.ofSeconds(310));
    tls.setClock(() -> switched);
    tls.maintain();
    assertTrue("the certificate the controller issued, listed", listed(ca, issued));
    assertFalse(listed(ca, repaired));
    tls.setClock(Instant::now);
  }

  /*
   * A job deleted in the foreground: the garbage collector deletes its secret while the job is
   * being deleted (a finalizer holds it). Its certificate is listed at once, not after the switch
   * delay; and so is a certificate of a job deleted within the switch delay after a renewal.
   */
  @Test
  public void jobBeingDeletedIsRevokedAtOnce() throws Exception {
    shortDurations();
    var tls = start();
    submit("foreground", 1);
    var ca = caOf(secret(CA_SECRET));
    var name = secretNameOf(job("foreground"));
    var cert = certificate(secret(name));
    var job = job("foreground");
    job.getMetadata().setFinalizers(List.of("foregroundDeletion"));
    job.getMetadata().setDeletionTimestamp(Instant.now().toString());
    mock.getJobClient().resource(job).update();
    mock.getClient().secrets().inNamespace(NS).withName(name).delete();
    Probe.watchUntil("Listed at once", 5, () -> listed(ca, cert), true);
    assertEquals(java.security.cert.CRLReason.CESSATION_OF_OPERATION, reasonListed(ca, cert));
    /* By the check of its secret, not by a round of maintenance that found the job gone. */
    assertEquals(
        1,
        logs.countLogged(
            "Job foreground is gone or being deleted (its data-plane TLS secret went first)"));
    /* A renewal, then the job deleted within the switch delay: both certificates at once. */
    submit("renewed", 1);
    var renewedName = secretNameOf(job("renewed"));
    var old = certificate(secret(renewedName));
    var later = Instant.now().plus(Duration.ofHours(7));
    tls.setClock(() -> later);
    tls.maintain();
    var renewed = certificate(secret(renewedName));
    assertNotEquals(old, renewed);
    assertFalse("listed during the switch delay", listed(ca, old));
    mock.getJobClient().withName("renewed").delete();
    Probe.watchUntil(
        "Both listed at once", TIMEOUT, () -> listed(ca, old) && listed(ca, renewed), true);
    assertEquals(java.security.cert.CRLReason.CESSATION_OF_OPERATION, reasonListed(ca, old));
  }

  /*
   * The ledger cannot be written into the CA's secret (refused): the controller publishes no CRL
   * that it has not kept (the CRL published stays as it was), and says so (a Warning); a
   * controller that starts then revokes what the ledger missed, with a greater CRL number than any
   * published before.
   */
  @Test
  public void crlPublishedOnlyOnceKept() throws Exception {
    start();
    submit("kept", 1);
    submit("stays", 1);
    var ca = caOf(secret(CA_SECRET));
    var gone = certificate(secret(secretNameOf(job("kept"))));
    var before = DataPlaneCertificates.crlNumber(publishedCrl(ca));
    mock.setApiRefusal(
        (method, path) ->
            "PUT".equals(method) && path.contains("/secrets/" + CA_SECRET) ? 403 : null);
    mock.getJobClient().withName("kept").delete();
    Probe.watchUntil(
        "Reported", TIMEOUT, () -> warnings("DataTlsRevocationsNotKept", CA_SECRET) > 0, true);
    mock.getInstance().getDataPlaneTls().maintain();
    assertFalse("published before it is kept", listed(ca, gone));
    assertEquals(before, DataPlaneCertificates.crlNumber(publishedCrl(ca)));
    assertTrue(
        DataPlaneCertificates.crlNumber(mock.getInstance().getDataPlaneTls().currentCrl().get())
                .compareTo(before)
            > 0);
    mock.stopController();
    mock.setApiRefusal(null);
    mock.restartController();
    Probe.watchUntil("Listed by the next controller", TIMEOUT, () -> listed(ca, gone), true);
    assertTrue(DataPlaneCertificates.crlNumber(publishedCrl(ca)).compareTo(before) > 0);
  }

  /*
   * The CA's secret restored from an older copy (its ledger without the revocations since, a CRL
   * number out of range): the controller that starts takes from the CRL published what it lists
   * and its number, and goes on from there: never back on what the PEs read.
   */
  @Test
  public void ledgerRestoredFromAnOlderCopy() throws Exception {
    start();
    submit("deleted", 1);
    submit("stays", 1);
    var ca = caOf(secret(CA_SECRET));
    var gone = certificate(secret(secretNameOf(job("deleted"))));
    mock.getJobClient().withName("deleted").delete();
    Probe.watchUntil("Listed", TIMEOUT, () -> listed(ca, gone), true);
    var published = DataPlaneCertificates.crlNumber(publishedCrl(ca));
    mock.stopController();
    var old = secret(CA_SECRET);
    var json =
        "{\"v\":2,\"crlNumber\":\""
            + BigInteger.ONE.shiftLeft(200)
            + "\",\"held\":[],\"revoked\":[]}";
    var out = new java.io.ByteArrayOutputStream();
    try (var gzip = new GZIPOutputStream(out)) {
      gzip.write(json.getBytes(StandardCharsets.UTF_8));
    }
    old.getData()
        .put(DataPlaneTls.LEDGER_KEY, Base64.getEncoder().encodeToString(out.toByteArray()));
    mock.getClient().secrets().inNamespace(NS).resource(old).update();
    mock.restartController();
    assertEquals(ca, caOf(secret(CA_SECRET)));
    Probe.watchUntil(
        "A newer CRL",
        TIMEOUT,
        () -> {
          try {
            return DataPlaneCertificates.crlNumber(publishedCrl(ca)).compareTo(published) > 0;
          } catch (Exception e) {
            return false;
          }
        },
        true);
    var number = DataPlaneCertificates.crlNumber(publishedCrl(ca));
    assertTrue(number.toString(), number.bitLength() < 64);
    assertTrue("still listed", listed(ca, gone));
    Probe.watchUntil(
        "The ledger has it again",
        TIMEOUT,
        () -> ledger().contains(gone.getSerialNumber().toString(16)),
        true);
  }

  /*
   * Revocation.
   */

  /* The CRL of the CA in the config map that the PEs mount (null if there is none). */
  private X509CRL publishedCrl(X509Certificate ca) throws Exception {
    var cm = mock.getConfigMapClient().withName(CRL_CONFIG_MAP).get();
    if (cm == null || cm.getData() == null || cm.getData().get("ca.crl") == null) {
      return null;
    }
    return Pem.crls(cm.getData().get("ca.crl").getBytes(StandardCharsets.US_ASCII)).stream()
        .filter(c -> DataPlaneCertificates.crlOf(c, ca))
        .findFirst()
        .orElse(null);
  }

  private boolean listed(X509Certificate ca, X509Certificate cert) {
    try {
      var crl = publishedCrl(ca);
      return crl != null && crl.getRevokedCertificate(cert.getSerialNumber()) != null;
    } catch (Exception e) {
      return false;
    }
  }

  private java.security.cert.CRLReason reasonListed(X509Certificate ca, X509Certificate cert)
      throws Exception {
    return publishedCrl(ca).getRevokedCertificate(cert.getSerialNumber()).getRevocationReason();
  }

  /* The ledger of the revocations in the CA's secret, as JSON ("" if it cannot be read). */
  private String ledger() {
    try (var in =
        new GZIPInputStream(
            new java.io.ByteArrayInputStream(data(secret(CA_SECRET), DataPlaneTls.LEDGER_KEY)))) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (java.io.IOException | RuntimeException e) {
      return "";
    }
  }

  /* A switch delay of 300 s, certificates of 10 h renewed 4 h before they expire. */
  private void shortDurations() {
    mock.setDataTlsDurations(
        Duration.ofHours(10),
        Duration.ofHours(4),
        Duration.ofDays(3650),
        Duration.ofSeconds(300),
        Duration.ofHours(24));
  }

  /*
   * The controller publishes the CA's CRL (signed by the CA, valid crlDuration) in a config map,
   * with a label of its own, before any PE needs it. A deleted job's certificate is listed at once
   * (cessation of operation); the other jobs' are not; the ledger in the CA's secret has it; and
   * the entry leaves the CRL once the certificate has expired.
   */
  @Test
  public void deletedJobIsRevoked() throws Exception {
    var tls = start();
    submit("gone", 1);
    submit("stays", 1);
    var gone = certificate(secret(secretNameOf(job("gone"))));
    var stays = certificate(secret(secretNameOf(job("stays"))));
    var ca = caOf(secret(CA_SECRET));
    var cm = mock.getConfigMapClient().withName(CRL_CONFIG_MAP).get();
    assertNotNull("the config map of the CRLs", cm);
    assertEquals("data-tls-crl", cm.getMetadata().getLabels().get("svc"));
    assertEquals(Set.of("ca.crl"), cm.getData().keySet());
    var crl = publishedCrl(ca);
    assertNotNull("the CA's CRL", crl);
    assertNull(crl.getRevokedCertificate(gone.getSerialNumber()));
    var validity = Duration.between(Instant.now(), crl.getNextUpdate().toInstant());
    assertTrue(validity.toString(), validity.compareTo(Duration.ofHours(167)) > 0);
    assertTrue(validity.toString(), validity.compareTo(Duration.ofHours(169)) < 0);
    var before = DataPlaneCertificates.crlNumber(crl);
    mock.getJobClient().withName("gone").delete();
    Probe.watchUntil("The deleted job's certificate listed", TIMEOUT, () -> listed(ca, gone), true);
    crl = publishedCrl(ca);
    assertTrue(DataPlaneCertificates.crlNumber(crl).compareTo(before) > 0);
    assertEquals(
        java.security.cert.CRLReason.CESSATION_OF_OPERATION,
        crl.getRevokedCertificate(gone.getSerialNumber()).getRevocationReason());
    assertNull(crl.getRevokedCertificate(stays.getSerialNumber()));
    Probe.watchUntil(
        "The ledger has it",
        TIMEOUT,
        () -> ledger().contains(gone.getSerialNumber().toString(16)),
        true);
    /* Once the certificate has expired (and the margin of the clocks): no longer listed. */
    var later = gone.getNotAfter().toInstant().plus(Duration.ofMinutes(6));
    tls.setClock(() -> later);
    tls.maintain();
    assertFalse(listed(ca, gone));
    assertFalse(ledger().contains(gone.getSerialNumber().toString(16)));
  }

  /*
   * A job deleted while no controller runs (its secret goes with it): the next controller finds
   * its certificate in the ledger of the CA's secret and revokes it.
   */
  @Test
  public void jobDeletedWhileStoppedIsRevoked() throws Exception {
    start();
    submit("offline", 1);
    submit("online", 1);
    var name = secretNameOf(job("offline"));
    var gone = certificate(secret(name));
    var stays = certificate(secret(secretNameOf(job("online"))));
    var ca = caOf(secret(CA_SECRET));
    mock.stopController();
    mock.getJobClient().withName("offline").delete();
    Probe.watchUntil("Its secret gone", TIMEOUT, () -> secret(name) == null, true);
    mock.restartController();
    Probe.watchUntil("Listed", TIMEOUT, () -> listed(ca, gone), true);
    assertFalse(listed(ca, stays));
  }

  /*
   * A certificate that the controller replaces (a renewal) is revoked once the switch delay has
   * passed (until then the PEs may present it: the kubelet gives them the new one meanwhile), as
   * superseded, and leaves the CRL once it has expired.
   */
  @Test
  public void replacedCertificateRevokedAfterTheSwitchDelay() throws Exception {
    mock.setDataTlsDurations(
        Duration.ofHours(10),
        Duration.ofHours(4),
        Duration.ofDays(3650),
        Duration.ofSeconds(300),
        Duration.ofHours(24));
    var tls = start();
    submit("renewed", 1);
    var name = secretNameOf(job("renewed"));
    var old = certificate(secret(name));
    var ca = caOf(secret(CA_SECRET));
    var later = Instant.now().plus(Duration.ofHours(7));
    tls.setClock(() -> later);
    tls.maintain();
    var renewed = certificate(secret(name));
    assertNotEquals(old, renewed);
    assertFalse("listed during the switch delay", listed(ca, old));
    var switched = later.plus(Duration.ofSeconds(301));
    tls.setClock(() -> switched);
    tls.maintain();
    assertTrue("listed after the switch delay", listed(ca, old));
    assertEquals(
        java.security.cert.CRLReason.SUPERSEDED,
        publishedCrl(ca).getRevokedCertificate(old.getSerialNumber()).getRevocationReason());
    assertFalse(listed(ca, renewed));
    var expired = old.getNotAfter().toInstant().plus(Duration.ofMinutes(6));
    tls.setClock(() -> expired);
    tls.maintain();
    assertFalse("listed once expired", listed(ca, old));
  }

  /*
   * The CRL is signed again once a quarter of its validity has passed (a PE makes no connection
   * with a CRL past its nextUpdate), with a greater number; not before.
   */
  @Test
  public void crlRefreshedBeforeItExpires() throws Exception {
    mock.setDataTlsCrlDuration(Duration.ofHours(4));
    var tls = start();
    submit("fresh", 1);
    var ca = caOf(secret(CA_SECRET));
    var first = publishedCrl(ca);
    assertNotNull(first);
    var soon = Instant.now().plus(Duration.ofMinutes(30));
    tls.setClock(() -> soon);
    tls.maintain();
    assertEquals(first, publishedCrl(ca));
    var later = Instant.now().plus(Duration.ofMinutes(61));
    tls.setClock(() -> later);
    tls.maintain();
    var second = publishedCrl(ca);
    assertNotEquals(first, second);
    assertTrue(
        DataPlaneCertificates.crlNumber(second).compareTo(DataPlaneCertificates.crlNumber(first))
            > 0);
    assertTrue(second.getNextUpdate().after(first.getNextUpdate()));
    /* The config map changed by someone else: written back. */
    var cm = mock.getConfigMapClient().withName(CRL_CONFIG_MAP).get();
    cm.getData().put("ca.crl", DataPlaneCertificates.crlPem(List.of(first)));
    mock.getConfigMapClient().resource(cm).update();
    tls.maintain();
    assertEquals(second, publishedCrl(ca));
  }

  /*
   * A rotation publishes the previous CA's last CRL (signed while the controller had its key)
   * with the new CA's, and keeps it in the CA's secret; both CRLs stay published until the
   * previous CA leaves.
   */
  @Test
  public void rotationPublishesThePreviousCasLastCrl() throws Exception {
    var tls = start();
    submit("crls", 1);
    var ca1 = caOf(secret(CA_SECRET));
    var t0 = Instant.now();
    var ca2 = rotate(tls, t0);
    assertNotNull(publishedCrl(ca1));
    assertNotNull(publishedCrl(ca2));
    assertEquals(
        List.of(publishedCrl(ca1)),
        Pem.crls(data(secret(CA_SECRET), DataPlaneTls.PREVIOUS_CRL_KEY)));
    /* Valid as long as the previous CA is trusted: the switch delay and the overlap. */
    assertTrue(
        publishedCrl(ca1)
            .getNextUpdate()
            .toInstant()
            .isAfter(t0.plus(Duration.ofSeconds(300)).plus(Duration.ofHours(24))));
    var done = t0.plus(Duration.ofHours(25));
    tls.setClock(() -> done);
    tls.maintain();
    assertNull(publishedCrl(ca1));
    assertNotNull(publishedCrl(ca2));
  }

  /*
   * A controller that stops in the middle of a rotation (a job's secret not given the new CA yet)
   * goes on with it when it starts: the new CA, which the previous one vouched for, is kept
   * (a Normal event DataTlsCaRotationResumed, no DataTlsCaReplaced), and the job's secret gets
   * it, without a Warning.
   */
  @Test
  public void rotationResumedAfterARestartInItsFirstRound() throws Exception {
    var tls = start();
    submit("first", 1);
    submit("second", 1);
    var ca1 = caOf(secret(CA_SECRET));
    var ca2 = rotate(tls, Instant.now());
    var replaced = events("DataTlsCaReplaced", CA_SECRET);
    mock.stopController();
    /* The second job's secret as the first round had not written it yet: the previous CA alone. */
    var name = secretNameOf(job("second"));
    var secret = secret(name);
    secret.getData().put("ca.crt", b64(DataPlaneCertificates.pem(List.of(ca1))));
    mock.getClient().secrets().inNamespace(NS).resource(secret).update();
    mock.restartController();
    assertEquals(ca2, caOf(secret(CA_SECRET)));
    assertEquals(replaced, events("DataTlsCaReplaced", CA_SECRET));
    assertTrue(events("DataTlsCaRotationResumed", CA_SECRET) > 0);
    Probe.watchUntil(
        "The second job trusts the new CA",
        TIMEOUT,
        () -> {
          try {
            return List.of(fp(ca2), fp(ca1)).equals(trusted(secret(name)));
          } catch (Exception e) {
            return false;
          }
        },
        true);
    assertEquals(0, warnings("DataTlsRepaired", "second"));
  }

  /*
   * One job's secret that could not be written through a whole rotation (it still has the previous
   * CA and its certificate, after the switch delay): a controller that starts goes on with the
   * rotation, and gives that job the new CA's certificate.
   */
  @Test
  public void rotationResumedWhenOneJobsSecretLagged() throws Exception {
    var tls = start();
    submit("ok", 1);
    submit("lagging", 1);
    var name = secretNameOf(job("lagging"));
    var stale = secret(name);
    var ca1 = caOf(secret(CA_SECRET));
    var t0 = Instant.now();
    var ca2 = rotate(tls, t0);
    var switched = t0.plus(Duration.ofSeconds(301));
    tls.setClock(() -> switched);
    tls.maintain();
    assertTrue(DataPlaneCertificates.issuedBy(certificate(secret(secretNameOf(job("ok")))), ca2));
    var replaced = events("DataTlsCaReplaced", CA_SECRET);
    mock.stopController();
    var secret = secret(name);
    secret.setData(stale.getData());
    mock.getClient().secrets().inNamespace(NS).resource(secret).update();
    mock.restartController();
    assertEquals(ca2, caOf(secret(CA_SECRET)));
    assertEquals(replaced, events("DataTlsCaReplaced", CA_SECRET));
    var restarted = mock.getInstance().getDataPlaneTls();
    restarted.setClock(() -> switched.plusSeconds(1));
    Probe.watchUntil(
        "The lagging job has the new CA's certificate",
        TIMEOUT,
        () -> {
          restarted.maintain();
          try {
            return DataPlaneCertificates.issuedBy(certificate(secret(name)), ca2)
                && trusted(secret(name)).contains(fp(ca2));
          } catch (Exception e) {
            return false;
          }
        },
        true);
    assertFalse(trusted(secret(name)).isEmpty());
    assertTrue(trusted(secret(name)).contains(fp(ca1)));
  }

  /*
   * A CA's secret with a rotation statement that the previous CA did not sign is not a rotation:
   * at start, the CA that not every job trusts is replaced, as any other.
   */
  @Test
  public void forgedRotationIsNotResumed() throws Exception {
    start();
    submit("victim", 1);
    var ca = caOf(secret(CA_SECRET));
    var planted = DataPlaneCertificates.newCa(NS, Duration.ofDays(10), Instant.now());
    var stranger = DataPlaneCertificates.newCa(NS, Duration.ofDays(10), Instant.now());
    mock.stopController();
    plant(planted);
    var caSecret = secret(CA_SECRET);
    caSecret.getData().put("previous.crt", b64(DataPlaneCertificates.pem(List.of(ca))));
    var statement =
        "{\"signer\":\""
            + fp(ca)
            + "\",\"statement\":\""
            + Base64.getEncoder()
                .encodeToString(DataPlaneCertificates.vouch(stranger, planted.getCertificate()))
            + "\"}";
    caSecret.getData().put("rotation.json", b64(statement));
    mock.getClient().secrets().inNamespace(NS).resource(caSecret).update();
    mock.restartController();
    var now = caOf(secret(CA_SECRET));
    assertNotEquals(fp(planted.getCertificate()), fp(now));
    assertTrue(warnings("DataTlsCaReplaced", CA_SECRET) > 0);
    assertEquals(0, events("DataTlsCaRotationResumed", CA_SECRET));
  }

  /* The ledger as the CA's secret has it: gzipped JSON (the text given). */
  private void plantLedger(byte[] json) throws Exception {
    var out = new java.io.ByteArrayOutputStream();
    try (var gzip = new GZIPOutputStream(out)) {
      gzip.write(json);
    }
    var caSecret = secret(CA_SECRET);
    caSecret
        .getData()
        .put(DataPlaneTls.LEDGER_KEY, Base64.getEncoder().encodeToString(out.toByteArray()));
    mock.getClient().secrets().inNamespace(NS).resource(caSecret).update();
  }

  /*
   * A ledger that inflates to more than the controller takes (a gzip bomb: 64 MiB of blanks
   * around valid JSON, made here): an invalid ledger, as any other. The controller starts, takes
   * what the CRLs published list, and writes a good ledger.
   */
  @Test
  public void ledgerThatInflatesTooMuchIsRefused() throws Exception {
    start();
    submit("deleted", 1);
    submit("stays", 1);
    var ca = caOf(secret(CA_SECRET));
    var gone = certificate(secret(secretNameOf(job("deleted"))));
    mock.getJobClient().withName("deleted").delete();
    Probe.watchUntil("Listed", TIMEOUT, () -> listed(ca, gone), true);
    mock.stopController();
    var out = new java.io.ByteArrayOutputStream();
    try (var gzip = new GZIPOutputStream(out)) {
      var blanks = new byte[1024 * 1024];
      java.util.Arrays.fill(blanks, (byte) ' ');
      for (int i = 0; i < 64; i++) {
        gzip.write(blanks);
      }
      gzip.write("{\"v\":2,\"crlNumber\":\"1\",\"held\":[],\"revoked\":[]}".getBytes());
    }
    assertTrue(out.size() < 1024 * 1024);
    var caSecret = secret(CA_SECRET);
    caSecret
        .getData()
        .put(DataPlaneTls.LEDGER_KEY, Base64.getEncoder().encodeToString(out.toByteArray()));
    mock.getClient().secrets().inNamespace(NS).resource(caSecret).update();
    mock.restartController();
    assertEquals(ca, caOf(secret(CA_SECRET)));
    assertTrue(logs.countLogged("larger than 8 MiB once inflated") > 0);
    assertTrue("still listed", listed(ca, gone));
    Probe.watchUntil(
        "A good ledger again",
        TIMEOUT,
        () -> ledger().length() < 100000 && ledger().contains(gone.getSerialNumber().toString(16)),
        true);
  }

  /*
   * The CRLs published that a controller takes at start: only those whose nextUpdate has not
   * passed (an old CRL put back revives nothing; its number counts), and each certificate they
   * list until its revocation date plus certDuration and the switch delay (and an hour), never the
   * CA's expiry; one past that already is not taken.
   */
  @Test
  public void publishedCrlsTakenFreshAndBounded() throws Exception {
    shortDurations();
    start();
    submit("stays", 1);
    var caSecret = secret(CA_SECRET);
    var ca = caOf(caSecret);
    var issued =
        new DataPlaneCertificates.Issued(
            ca, Pem.privateKey(data(caSecret, DataPlaneTls.CA_PRIVATE_KEY)));
    mock.stopController();
    var now = Instant.now();
    var recent = new BigInteger("1000001");
    var old = new BigInteger("1000002");
    var revived = new BigInteger("1000003");
    var recentSince = now.minus(Duration.ofHours(1));
    var fresh =
        DataPlaneCertificates.newCrl(
            issued,
            List.of(
                new DataPlaneCertificates.Revocation(recent, recentSince, 5),
                new DataPlaneCertificates.Revocation(old, now.minus(Duration.ofHours(14)), 5)),
            BigInteger.valueOf(1000),
            now.minus(Duration.ofHours(2)),
            now.plus(Duration.ofDays(1)));
    var stale =
        DataPlaneCertificates.newCrl(
            issued,
            List.of(
                new DataPlaneCertificates.Revocation(revived, now.minus(Duration.ofHours(3)), 5)),
            BigInteger.valueOf(2000),
            now.minus(Duration.ofDays(2)),
            now.minus(Duration.ofHours(1)));
    var cm = mock.getConfigMapClient().withName(CRL_CONFIG_MAP).get();
    cm.setData(
        new java.util.HashMap<>(
            Map.of("ca.crl", DataPlaneCertificates.crlPem(List.of(fresh, stale)))));
    mock.getConfigMapClient().resource(cm).update();
    plantLedger("{\"v\":2,\"crlNumber\":\"1\",\"held\":[],\"revoked\":[]}".getBytes());
    mock.restartController();
    var tls = mock.getInstance().getDataPlaneTls();
    Probe.watchUntil(
        "Published",
        TIMEOUT,
        () -> {
          try {
            var crl = publishedCrl(ca);
            return crl != null
                && DataPlaneCertificates.crlNumber(crl).compareTo(BigInteger.valueOf(2000)) > 0;
          } catch (Exception e) {
            return false;
          }
        },
        true);
    var crl = publishedCrl(ca);
    assertNotNull("the recent one, taken", crl.getRevokedCertificate(recent));
    assertNull("one past its bound already", crl.getRevokedCertificate(old));
    assertNull("one of an expired CRL", crl.getRevokedCertificate(revived));
    /* 10 h + 300 s + 1 h after its revocation date (and the clocks' 5 min): gone. */
    var before = recentSince.plus(Duration.ofHours(10));
    tls.setClock(() -> before);
    tls.maintain();
    assertNotNull(publishedCrl(ca).getRevokedCertificate(recent));
    var after = recentSince.plus(Duration.ofHours(11)).plus(Duration.ofSeconds(300 + 360));
    tls.setClock(() -> after);
    tls.maintain();
    assertNull("its bound passed", publishedCrl(ca).getRevokedCertificate(recent));
  }

  /*
   * The CA's secret held in its deletion by a finalizer: a Warning (once), and the controller goes
   * on renewing with the CA it has; it writes only its ledger into the secret (its finalizers
   * kept), and publishes the revocations.
   */
  @Test
  public void caHeldInDeletionKeepsRenewing() throws Exception {
    shortDurations();
    var tls = start();
    submit("held", 1);
    var name = secretNameOf(job("held"));
    var ca = caOf(secret(CA_SECRET));
    var cert = certificate(secret(name));
    var caSecret = secret(CA_SECRET);
    caSecret.getMetadata().setFinalizers(List.of("example.com/hold"));
    caSecret.getMetadata().setDeletionTimestamp(Instant.now().toString());
    mock.getClient().secrets().inNamespace(NS).resource(caSecret).update();
    var version = secret(CA_SECRET).getMetadata().getResourceVersion();
    var later = Instant.now().plus(Duration.ofHours(7));
    tls.setClock(() -> later);
    tls.maintain();
    tls.maintain();
    var renewed = certificate(secret(name));
    assertNotEquals(cert, renewed);
    assertTrue(DataPlaneCertificates.issuedBy(renewed, ca));
    assertEquals(1, warnings("DataTlsCaDeletionHeld", CA_SECRET));
    var held = secret(CA_SECRET);
    assertNotEquals(version, held.getMetadata().getResourceVersion());
    assertEquals(List.of("example.com/hold"), held.getMetadata().getFinalizers());
    assertNotNull(held.getMetadata().getDeletionTimestamp());
    assertEquals(ca, caOf(held));
    assertTrue(ledger().contains(cert.getSerialNumber().toString(16)));
    var switched = later.plus(Duration.ofSeconds(310));
    tls.setClock(() -> switched);
    tls.maintain();
    assertTrue("the replaced certificate listed", listed(ca, cert));
    assertEquals(0, warnings("DataTlsRevocationsNotKept", CA_SECRET));
  }

  /*
   * tls.dataPlane.caRotation: each new value rotates the CA once, as deleting its secret does (the
   * way to rotate where only the controller may write the data plane's secrets); the same value
   * again, or a controller that starts with it, does not.
   */
  @Test
  public void rotationByTheChartsValue() throws Exception {
    var tls = start();
    submit("valued", 1);
    var name = secretNameOf(job("valued"));
    var ca1 = caOf(secret(CA_SECRET));
    mock.setDataTlsCaRotation("2026-12-16");
    tls.maintain();
    var ca2 = caOf(secret(CA_SECRET));
    assertNotEquals(fp(ca1), fp(ca2));
    assertEquals(
        "2026-12-16",
        secret(CA_SECRET).getMetadata().getAnnotations().get(DataPlaneTls.ROTATION_ANNOTATION));
    Probe.watchUntil(
        "Both CAs trusted",
        TIMEOUT,
        () -> {
          try {
            return List.of(fp(ca2), fp(ca1)).equals(trusted(secret(name)));
          } catch (Exception e) {
            return false;
          }
        },
        true);
    tls.maintain();
    assertEquals(ca2, caOf(secret(CA_SECRET)));
    mock.restartController();
    assertEquals(ca2, caOf(secret(CA_SECRET)));
    mock.getInstance().getDataPlaneTls().maintain();
    assertEquals(ca2, caOf(secret(CA_SECRET)));
    mock.setDataTlsCaRotation("2026-12-17");
    mock.getInstance().getDataPlaneTls().maintain();
    assertNotEquals(fp(ca2), fp(caOf(secret(CA_SECRET))));
  }

  /*
   * The controller watches the data plane's secrets only: a change of another secret of the
   * namespace checks nothing.
   */
  @Test
  public void otherSecretsAreNotWatched() throws Exception {
    var watches = new ConcurrentLinkedQueue<String>();
    mock.setApiRefusal(
        (method, path) -> {
          if ("GET".equals(method) && path.contains("/secrets?") && path.contains("watch=true")) {
            watches.add(java.net.URLDecoder.decode(path, StandardCharsets.UTF_8));
          }
          return null;
        });
    start();
    submit("quiet", 1);
    /* Each watch of the secrets selects the jobs' type, or the CA's secret by its name. */
    Probe.watchUntil(
        "Both watches",
        TIMEOUT,
        () ->
            watches.stream()
                    .anyMatch(w -> w.contains("fieldSelector=type=" + DataPlaneTls.SECRET_TYPE))
                && watches.stream()
                    .anyMatch(w -> w.contains("fieldSelector=metadata.name=" + CA_SECRET)),
        true);
    for (var w : watches) {
      assertTrue(
          w,
          w.contains("fieldSelector=type=" + DataPlaneTls.SECRET_TYPE + "&")
              || w.endsWith("fieldSelector=type=" + DataPlaneTls.SECRET_TYPE)
              || w.contains("fieldSelector=metadata.name=" + CA_SECRET + "&")
              || w.endsWith("fieldSelector=metadata.name=" + CA_SECRET));
    }
    mock.setApiRefusal(null);
    var ca = caOf(secret(CA_SECRET));
    var checks = logs.countLogged("checking it");
    var other =
        new SecretBuilder()
            .withNewMetadata()
            .withName("sh.helm.release.v1.other.v1")
            .withNamespace(NS)
            .endMetadata()
            .withType("helm.sh/release.v1")
            .addToData("release", b64("x"))
            .build();
    mock.getClient().secrets().inNamespace(NS).resource(other).create();
    for (int i = 0; i < 5; i++) {
      other = secret("sh.helm.release.v1.other.v1");
      other.getData().put("release", b64("x" + i));
      mock.getClient().secrets().inNamespace(NS).resource(other).update();
    }
    /* The job's secret, forged: checked and repaired at once. */
    var name = secretNameOf(job("quiet"));
    forge("quiet");
    Probe.watchUntil("Repaired", 10, () -> good(name, ca), true);
    assertTrue(logs.countLogged("checking it") > checks);
    assertEquals(0, logs.countLogged("sh.helm.release"));
  }

  /* The certificates themselves. */
  @Test
  public void certificates() throws Exception {
    var now = Instant.now();
    var ca = DataPlaneCertificates.newCa("ns", Duration.ofHours(5), now);
    var issued =
        DataPlaneCertificates.newJobCertificate(
            ca, "ns", BigInteger.valueOf(12), "job", "uid-1", Duration.ofHours(10), now);
    var cert = issued.getCertificate();
    /* Never longer than the CA. */
    assertEquals(ca.getCertificate().getNotAfter(), cert.getNotAfter());
    assertEquals(
        java.util.Optional.of(BigInteger.valueOf(12)), DataPlaneCertificates.jobIdOf(cert, "ns"));
    assertTrue(DataPlaneCertificates.jobIdOf(cert, "other").isEmpty());
    assertTrue(DataPlaneCertificates.jobIdOf(cert, "n").isEmpty());
    assertTrue(DataPlaneCertificates.issuedBy(cert, ca.getCertificate()));
    var other = DataPlaneCertificates.newCa("ns", Duration.ofHours(5), now);
    assertFalse(DataPlaneCertificates.issuedBy(cert, other.getCertificate()));
    assertTrue(DataPlaneCertificates.matches(cert, issued.getKey()));
    assertFalse(DataPlaneCertificates.matches(cert, other.getKey()));
    var pem = DataPlaneCertificates.pem(issued.getKey());
    assertTrue(pem.startsWith("-----BEGIN PRIVATE KEY-----"));
    assertEquals(issued.getKey(), Pem.privateKey(pem.getBytes(StandardCharsets.US_ASCII)));
    /* urn:osstreams:<namespace>:job:<ID>:<name>:<UID> */
    assertEquals(List.of("urn:osstreams:ns:job:12:job:uid-1"), DataPlaneCertificates.urisOf(cert));
    /* A CRL of the CA: its name, its signature, its number, its entries, its validity. */
    var crl =
        DataPlaneCertificates.newCrl(
            ca,
            List.of(new DataPlaneCertificates.Revocation(cert.getSerialNumber(), now, 5)),
            BigInteger.valueOf(7),
            now,
            now.plus(Duration.ofHours(2)));
    assertTrue(DataPlaneCertificates.crlOf(crl, ca.getCertificate()));
    assertFalse(DataPlaneCertificates.crlOf(crl, other.getCertificate()));
    assertEquals(BigInteger.valueOf(7), DataPlaneCertificates.crlNumber(crl));
    assertTrue(crl.isRevoked(cert));
    assertTrue(crl.getThisUpdate().toInstant().isBefore(now));
    assertEquals(
        now.plus(Duration.ofHours(2)).getEpochSecond(),
        crl.getNextUpdate().toInstant().getEpochSecond());
    var crlPem = DataPlaneCertificates.crlPem(List.of(crl));
    assertTrue(crlPem.startsWith("-----BEGIN X509 CRL-----"));
    assertEquals(List.of(crl), Pem.crls(crlPem.getBytes(StandardCharsets.US_ASCII)));
    /* A rotation: the previous CA vouches for the next one; no one else can. */
    var statement = DataPlaneCertificates.vouch(ca, other.getCertificate());
    assertTrue(
        DataPlaneCertificates.vouches(ca.getCertificate(), other.getCertificate(), statement));
    assertFalse(
        DataPlaneCertificates.vouches(other.getCertificate(), other.getCertificate(), statement));
    assertFalse(DataPlaneCertificates.vouches(ca.getCertificate(), cert, statement));
  }
}
