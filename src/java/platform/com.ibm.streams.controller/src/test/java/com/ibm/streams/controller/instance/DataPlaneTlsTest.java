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
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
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
          "on:" + secret.getMetadata().getUid(),
          pod.getMetadata().getAnnotations().get(DataPlaneTls.STAMP_ANNOTATION));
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
      assertEquals(
          "on:" + after.getMetadata().getUid(),
          pod.getMetadata().getAnnotations().get(DataPlaneTls.STAMP_ANNOTATION));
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
    mock.getClient().secrets().inNamespace(NS).withName(CA_SECRET).delete();
    Probe.watchUntil("CA deleted", TIMEOUT, () -> secret(CA_SECRET) == null, true);
    var now = Instant.now();
    tls.setClock(() -> now);
    tls.maintain();
    var newCa = caOf(secret(CA_SECRET));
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
   * A certificate issued during the switch delay (a renewal, a new job) is of the previous CA,
   * which every PE trusts already; the previous CA's key leaves its secret once the delay has
   * passed.
   */
  @Test
  public void renewalDuringTheSwitchIsOfThePreviousCa() throws Exception {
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
    mock.getClient().secrets().inNamespace(NS).withName(CA_SECRET).delete();
    Probe.watchUntil("CA deleted", TIMEOUT, () -> secret(CA_SECRET) == null, true);
    /* Seven hours later, the certificate is due, and the CA is made then. */
    var later = Instant.now().plus(Duration.ofHours(7));
    tls.setClock(() -> later);
    tls.maintain();
    var caSecret = secret(CA_SECRET);
    var newCa = caOf(caSecret);
    assertNotEquals(oldCa, newCa);
    assertTrue(caSecret.getData().containsKey(DataPlaneTls.PREVIOUS_PRIVATE_KEY));
    var renewed = certificate(secret(name));
    assertNotEquals(first, renewed);
    assertTrue(DataPlaneCertificates.issuedBy(renewed, oldCa));
    assertEquals(
        List.of(CaBundle.fingerprint(newCa), CaBundle.fingerprint(oldCa)), trusted(secret(name)));
    /* After the switch delay: of the new CA, and the previous CA's key is gone. */
    var switched = later.plus(Duration.ofSeconds(301));
    tls.setClock(() -> switched);
    tls.maintain();
    assertTrue(DataPlaneCertificates.issuedBy(certificate(secret(name)), newCa));
    assertFalse(secret(CA_SECRET).getData().containsKey(DataPlaneTls.PREVIOUS_PRIVATE_KEY));
    assertTrue(secret(CA_SECRET).getData().containsKey(DataPlaneTls.PREVIOUS_KEY));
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
    Probe.watchUntil("CA secret deleted", TIMEOUT, () -> secret(CA_SECRET) == null, true);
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
  }
}
