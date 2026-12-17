/*
 * Copyright 2021 IBM Corporation
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.ibm.streams.controller.instance;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_PE_LABEL_KEY;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.ibm.streams.controller.crds.jobs.EJobSubmissionStatus;
import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.crds.pes.ProcessingElement;
import com.ibm.streams.controller.crds.prs.ParallelRegion;
import com.ibm.streams.controller.executor.DefaultExecutor;
import com.ibm.streams.controller.executor.EExecutionCommand;
import com.ibm.streams.controller.instance.utils.JobUtils;
import com.ibm.streams.instance.sam.SAMXmlHelper;
import com.ibm.streams.mock.instance.MockResource;
import com.ibm.streams.mock.instance.PausingExecutor;
import com.ibm.streams.utils.LogCapture;
import com.ibm.streams.utils.Probe;
import io.fabric8.kubernetes.api.model.DeletionPropagation;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;

/*
 * A restart of the controller in every phase of a job: the new controller (new stores, state
 * machines and client over the same API server) must finish or redo what the previous one left,
 * without losing the job, without duplicate PEs, pods, services or config maps, and without
 * restarting the PEs that run.
 *
 * PausingExecutor stops the previous controller at a step of a submission, as a deletion of its pod
 * would.
 */
public class ControllerRestartTest {

  static final int TIMEOUT = 120;
  static final String R1 = "Result.Region1";
  static final String R2 = "Result.Region2";
  static final String R3 = "Result.Region3";
  /*
   * The source and the sink of apps.parallel.Parallel: with legacy fusion, every operator and
   * every channel has its own PE.
   */
  static final int OTHER_PES = 2;

  private final MockResource mock = new MockResource();
  private final LogCapture logs = new LogCapture();

  @Rule public TestRule rules = RuleChain.outerRule(logs).around(mock);

  private static Map<String, BigInteger> widths(int r1, int r2, int r3) {
    var widths = new HashMap<String, BigInteger>();
    widths.put(R1, BigInteger.valueOf(r1));
    widths.put(R2, BigInteger.valueOf(r2));
    widths.put(R3, BigInteger.valueOf(r3));
    return widths;
  }

  private static int pes(int r1, int r2, int r3) {
    return r1 + r2 + r3 + OTHER_PES;
  }

  private void createLegacy(String jobName, int r1, int r2, int r3) {
    Job job = JobUtils.makeJobLegacy(jobName, JobUtils.parallelSab, widths(r1, r2, r3));
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
  }

  private void submitLegacy(String jobName, int r1, int r2, int r3) {
    createLegacy(jobName, r1, r2, r3);
    mock.assertJobSubmitted(jobName, BigInteger.ZERO, TIMEOUT);
    assertJobRuns(jobName, pes(r1, r2, r3));
  }

  private Job job(String jobName) {
    var job = mock.getJobClient().withName(jobName).get();
    assertNotNull("job " + jobName, job);
    return job;
  }

  private <T extends HasMetadata> List<T> ofJob(String jobName, List<T> items) {
    return items.stream()
        .filter(r -> r.getMetadata().getDeletionTimestamp() == null)
        .filter(r -> jobName.equals(r.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY)))
        .collect(Collectors.toList());
  }

  private List<ProcessingElement> pesOf(String jobName) {
    return ofJob(jobName, mock.getPeClient().list().getItems());
  }

  private List<Pod> podsOf(String jobName) {
    return ofJob(jobName, mock.getPodClient().list().getItems());
  }

  /*
   * PE name -> launch count.
   */
  private Map<String, Integer> launchCounts(String jobName) {
    return pesOf(jobName).stream()
        .collect(
            Collectors.toMap(
                pe -> pe.getMetadata().getName(),
                pe -> pe.getSpec().getLaunchCount(),
                (a, b) -> a,
                TreeMap::new));
  }

  /*
   * PE ID -> UID of its pod; fails if a PE has more than one.
   */
  private Map<String, String> podUids(String jobName) {
    var result = new TreeMap<String, String>();
    for (var pod : podsOf(jobName)) {
      var pe = pod.getMetadata().getLabels().get(STREAMS_PE_LABEL_KEY);
      var prior = result.put(pe, pod.getMetadata().getUid());
      assertTrue("PE " + pe + " of job " + jobName + " has two pods", prior == null);
    }
    return result;
  }

  /*
   * The job runs its PEs: one pod each, one service each, one config map each and the job's.
   */
  private void assertJobRuns(String jobName, int pes) {
    Probe.watchUntil("PEs", TIMEOUT, () -> pesOf(jobName).size(), pes);
    Probe.watchUntil("Pods", TIMEOUT, () -> podsOf(jobName).size(), pes);
    Probe.watchUntil(
        "Services",
        TIMEOUT,
        () -> ofJob(jobName, mock.getServiceClient().list().getItems()).size(),
        pes);
    Probe.watchUntil(
        "ConfigMaps",
        TIMEOUT,
        () -> ofJob(jobName, mock.getConfigMapClient().list().getItems()).size(),
        pes + 1);
    assertEquals(pes, podUids(jobName).size());
    Probe.watchUntil(
        "LaunchCounts",
        TIMEOUT,
        () -> launchCounts(jobName).values().stream().allMatch(c -> c > 0),
        true);
  }

  /*
   * What a PE runs, how many times it was launched and the pod it runs in.
   */
  private static final class PeState {
    final String contentId;
    final int launchCount;
    final String podUid;

    PeState(String contentId, int launchCount, String podUid) {
      this.contentId = contentId;
      this.launchCount = launchCount;
      this.podUid = podUid;
    }
  }

  private Map<String, PeState> peStates(String jobName) {
    var pods = podUids(jobName);
    return pesOf(jobName).stream()
        .collect(
            Collectors.toMap(
                pe -> pe.getSpec().getId().toString(),
                pe ->
                    new PeState(
                        pe.getSpec().getContentId(),
                        pe.getSpec().getLaunchCount(),
                        pods.get(pe.getSpec().getId().toString()))));
  }

  /*
   * A PE whose AADL did not change kept its pod and its launch count; one whose AADL changed was
   * launched once more, in a new pod; a new PE was launched once. Returns how many PEs kept
   * running.
   */
  private int assertRestartedOnlyIfChanged(
      Map<String, PeState> before, Map<String, PeState> after) {
    int kept = 0;
    for (var e : after.entrySet()) {
      var pe = e.getKey();
      var cur = e.getValue();
      var pre = before.get(pe);
      if (pre == null) {
        assertEquals("launch count of the new PE " + pe, 1, cur.launchCount);
      } else if (pre.contentId.equals(cur.contentId)) {
        assertEquals("launch count of PE " + pe, pre.launchCount, cur.launchCount);
        assertEquals("pod of PE " + pe, pre.podUid, cur.podUid);
        kept += 1;
      } else {
        assertEquals("launch count of the changed PE " + pe, pre.launchCount + 1, cur.launchCount);
        assertTrue("pod of the changed PE " + pe, !pre.podUid.equals(cur.podUid));
      }
    }
    return kept;
  }

  private void assertSubmitted(String jobName, int generation) {
    mock.assertJobSubmitted(jobName, BigInteger.valueOf(generation), TIMEOUT);
  }

  private ParallelRegion region(String jobName, String alias) {
    return mock.getParallelRegionClient().list().getItems().stream()
        .filter(pr -> alias.equals(pr.getSpec().getAlias()))
        .filter(pr -> jobName.equals(pr.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY)))
        .findFirst()
        .orElseThrow();
  }

  private void setWidth(String jobName, String alias, int width) {
    mock.getParallelRegionClient()
        .withName(region(jobName, alias).getMetadata().getName())
        .edit(
            pr -> {
              pr.getSpec().setWidth(BigInteger.valueOf(width));
              return pr;
            });
  }

  private void assertStatusWidth(String jobName, String alias, int width) {
    Probe.watchUntil(
        "StatusWidth",
        TIMEOUT,
        () -> {
          var status = region(jobName, alias).getStatus();
          return status == null || status.getWidth() == null ? -1 : status.getWidth().intValue();
        },
        width);
  }

  /*
   * Nothing changes for a while: no PE restarts, no pod is added or removed.
   */
  private void assertSteady(
      String jobName, Map<String, Integer> launchCounts, Map<String, String> podUids)
      throws InterruptedException {
    TimeUnit.SECONDS.sleep(5);
    assertEquals(launchCounts, launchCounts(jobName));
    assertEquals(podUids, podUids(jobName));
  }

  private void assertNoErrorLogged() {
    logs.assertNoNullPointerException();
    logs.assertNoError(
        LogCapture.thrownBy(PausingExecutor.ControllerStopped.class)
            .or(LogCapture.watchReconnectRejected()));
  }

  /*
   * Stop the controller at a step of the submission of a new job, then start another.
   */
  private void restartDuringSubmission(EExecutionCommand step) {
    final String jobName = "submit-" + step.getName().toLowerCase();
    var paused = new PausingExecutor(step);
    mock.restartController(paused);
    createLegacy(jobName, 2, 1, 1);
    paused.awaitPause(TIMEOUT);
    var uid = job(jobName).getMetadata().getUid();
    assertEquals(EJobSubmissionStatus.Submitting, job(jobName).getSpec().getStatus());
    mock.restartController();
    /*
     * The job is the same: neither deleted nor created again.
     */
    assertSubmitted(jobName, 0);
    assertEquals(uid, job(jobName).getMetadata().getUid());
    assertJobRuns(jobName, pes(2, 1, 1));
    launchCounts(jobName)
        .forEach((pe, count) -> assertEquals("launch count of " + pe, 1, (int) count));
    assertStatusWidth(jobName, R1, 2);
    assertNoErrorLogged();
  }

  /*
   * An AADL is the same text in every controller, since its SHA-256 is the content ID of its PE:
   * fixed namespace prefixes, declared in a fixed order. The JAXB runtime numbers the prefixes, and
   * declares them, in an order that can change from one JVM to the next.
   */
  @Test
  public void aadlsDeclareFixedNamespacesInAFixedOrder() {
    var shuffled =
        "<?xml version=\"1.0\"?>\n<ns2:augmentedPE xmlns=\"urn:a\" xmlns:ns4=\"urn:d\""
            + " xmlns:ns2=\"urn:b\" xmlns:ns10=\"urn:e\" xmlns:ns3=\"urn:c\" id=\"0\""
            + " name='x>y'><ns2:a xmlns:ns9=\"urn:f\" xmlns:ns8=\"urn:g\"/></ns2:augmentedPE>";
    var sorted =
        "<?xml version=\"1.0\"?>\n<ns2:augmentedPE xmlns=\"urn:a\" xmlns:ns2=\"urn:b\""
            + " xmlns:ns3=\"urn:c\" xmlns:ns4=\"urn:d\" xmlns:ns10=\"urn:e\" id=\"0\""
            + " name='x>y'><ns2:a xmlns:ns9=\"urn:f\" xmlns:ns8=\"urn:g\"/></ns2:augmentedPE>";
    assertEquals(sorted, SAMXmlHelper.sortRootNamespaceDeclarations(shuffled));
    assertEquals(sorted, SAMXmlHelper.sortRootNamespaceDeclarations(sorted));

    submitLegacy("prefixes", 1, 1, 1);
    var streams = "http://www.ibm.com/xmlns/prod/streams/";
    var root =
        "<ns4:augmentedPE xmlns=\""
            + streams
            + "application\" xmlns:ns2=\""
            + streams
            + "spl/tupleType\" xmlns:ns3=\""
            + streams
            + "application/physical\" xmlns:ns4=\""
            + streams
            + "application/augmented\" xmlns:ns5=\""
            + streams
            + "runtime/utils\" xmlns:ns6=\""
            + streams
            + "runtime/sam\" xmlns:ns7=\""
            + streams
            + "runtime/utils/mr\" id=";
    var aadls =
        ofJob("prefixes", mock.getConfigMapClient().list().getItems()).stream()
            .map(cm -> cm.getData() == null ? null : cm.getData().get("aadl.xml"))
            .filter(Objects::nonNull)
            .collect(Collectors.toList());
    assertEquals(pes(1, 1, 1), aadls.size());
    aadls.forEach(aadl -> assertTrue(aadl, aadl.contains(root)));
  }

  @Test
  public void submissionStoppedBeforeServices() {
    restartDuringSubmission(EExecutionCommand.ADD_SERVICES);
  }

  @Test
  public void submissionStoppedBeforePes() {
    restartDuringSubmission(EExecutionCommand.ADD_PES);
  }

  @Test
  public void submissionStoppedBeforePods() {
    restartDuringSubmission(EExecutionCommand.ADD_POD);
  }

  @Test
  public void submittedJobKeepsRunning() throws InterruptedException {
    final String jobName = "running";
    submitLegacy(jobName, 2, 1, 1);
    assertStatusWidth(jobName, R1, 2);
    var counts = launchCounts(jobName);
    var pods = podUids(jobName);
    mock.restartController();
    /*
     * The PEs keep running: no new pod, no launch.
     */
    assertSteady(jobName, counts, pods);
    assertSubmitted(jobName, 0);
    /*
     * The new controller relaunches a PE: its pod is replaced, and only its pod.
     */
    var relaunched = jobName + "-1";
    mock.getPeClient()
        .withName(relaunched)
        .edit(
            pe -> {
              pe.getSpec().setLaunchCount(pe.getSpec().getLaunchCount() + 1);
              return pe;
            });
    Probe.watchUntil(
        "Relaunched",
        TIMEOUT,
        () -> !pods.get("1").equals(podUids(jobName).getOrDefault("1", pods.get("1"))),
        true);
    assertJobRuns(jobName, pes(2, 1, 1));
    var after = podUids(jobName);
    after.remove("1");
    var before = new TreeMap<>(pods);
    before.remove("1");
    assertEquals(before, after);
    /*
     * It changes widths.
     */
    setWidth(jobName, R2, 2);
    assertSubmitted(jobName, 1);
    assertStatusWidth(jobName, R2, 2);
    assertJobRuns(jobName, pes(2, 2, 1));
    assertNoErrorLogged();
  }

  /*
   * Stop the controller at a step of a width change of R1 from 2 to the given width, then start
   * another.
   */
  private void restartDuringWidthChange(EExecutionCommand step, int width)
      throws InterruptedException {
    final String jobName = "width-" + step.getName().toLowerCase();
    submitLegacy(jobName, 2, 1, 1);
    assertStatusWidth(jobName, R1, 2);
    var before = peStates(jobName);
    var paused = new PausingExecutor(step);
    mock.restartController(paused);
    setWidth(jobName, R1, width);
    paused.awaitPause(TIMEOUT);
    mock.restartController();
    assertSubmitted(jobName, 1);
    assertStatusWidth(jobName, R1, width);
    assertJobRuns(jobName, pes(width, 1, 1));
    var after = peStates(jobName);
    /*
     * The PEs of the regions that do not connect to R1 keep running.
     */
    assertTrue(assertRestartedOnlyIfChanged(before, after) > 0);
    assertSteady(jobName, launchCounts(jobName), podUids(jobName));
    assertSubmitted(jobName, 1);
    assertNoErrorLogged();
  }

  @Test
  public void widthChangeStoppedBeforePes() throws InterruptedException {
    restartDuringWidthChange(EExecutionCommand.ADD_PES, 3);
  }

  @Test
  public void widthChangeStoppedBeforePods() throws InterruptedException {
    restartDuringWidthChange(EExecutionCommand.ADD_POD, 3);
  }

  @Test
  public void widthChangeStoppedBeforeOldPesAreDeleted() throws InterruptedException {
    restartDuringWidthChange(EExecutionCommand.DELETE_PES, 1);
  }

  @Test
  public void widthAskedForWhileNoControllerRuns() {
    final String jobName = "stopped";
    submitLegacy(jobName, 2, 1, 1);
    assertStatusWidth(jobName, R3, 1);
    mock.stopController();
    setWidth(jobName, R3, 3);
    mock.restartController();
    assertSubmitted(jobName, 1);
    assertStatusWidth(jobName, R3, 3);
    assertJobRuns(jobName, pes(2, 1, 3));
    assertNoErrorLogged();
  }

  @Test
  public void podEndedWhileNoControllerRuns() throws InterruptedException {
    final String jobName = "ended";
    submitLegacy(jobName, 2, 1, 1);
    var pods = podUids(jobName);
    var pe = mock.getPeClient().withName(jobName + "-0").get();
    assertTrue(pe.getSpec().getRestartFailedPod());
    assertEquals(1, pe.getSpec().getLaunchCount());
    mock.stopController();
    /*
     * The PE fails while no controller runs.
     */
    var pod =
        podsOf(jobName).stream()
            .filter(p -> "0".equals(p.getMetadata().getLabels().get(STREAMS_PE_LABEL_KEY)))
            .findFirst()
            .orElseThrow();
    pod.getStatus().setPhase("Failed");
    mock.getPodClient().resource(pod).updateStatus();
    mock.restartController();
    /*
     * The new controller launches it again, in a new pod, and only it.
     */
    mock.assertPeLaunchCount(jobName + "-0", 2, TIMEOUT);
    Probe.watchUntil(
        "Relaunched",
        TIMEOUT,
        () -> !pods.get("0").equals(podUids(jobName).getOrDefault("0", pods.get("0"))),
        true);
    assertJobRuns(jobName, pes(2, 1, 1));
    var after = podUids(jobName);
    after.remove("0");
    var before = new TreeMap<>(pods);
    before.remove("0");
    assertEquals(before, after);
    /*
     * Launched again once: the launch count stays at 2.
     */
    assertSteady(jobName, launchCounts(jobName), podUids(jobName));
    assertEquals(2, (int) launchCounts(jobName).get(jobName + "-0"));
    assertNoErrorLogged();
  }

  @Test
  public void jobDeletedDuringRestart() throws InterruptedException {
    final String jobName = "deleted";
    submitLegacy(jobName, 2, 1, 1);
    mock.stopController();
    mock.getJobClient()
        .withName(jobName)
        .withPropagationPolicy(DeletionPropagation.FOREGROUND)
        .delete();
    mock.startController(new DefaultExecutor());
    mock.assertJobSize(0);
    Probe.watchUntil("PEs", TIMEOUT, () -> pesOf(jobName).size(), 0);
    Probe.watchUntil("Pods", TIMEOUT, () -> podsOf(jobName).size(), 0);
    /*
     * The job does not come back.
     */
    TimeUnit.SECONDS.sleep(5);
    mock.assertJobSize(0);
    assertNoErrorLogged();
  }

  /* PE name -> the TLS stamp of its pod. */
  private Map<String, String> tlsStamps(String jobName) {
    var result = new TreeMap<String, String>();
    for (var pod : podsOf(jobName)) {
      result.put(
          pod.getMetadata().getLabels().get(STREAMS_PE_LABEL_KEY),
          com.ibm.streams.controller.k8s.pods.PodFactory.tlsStamp(pod));
    }
    return result;
  }

  /*
   * An upgrade that turns TLS on, then one that turns it off: the new controller launches again
   * every PE whose pod has the other TLS, whatever its restart policy (restartDeletedPod is false
   * here) and without a failure, and the job runs on, the same job.
   */
  @Test
  public void tlsChangeRelaunchesPes() throws InterruptedException {
    final String jobName = "tls";
    submitLegacy(jobName, 2, 1, 1);
    var uid = job(jobName).getMetadata().getUid();
    assertTrue(tlsStamps(jobName).values().stream().allMatch("off"::equals));
    var counts = launchCounts(jobName);
    mock.setTlsSecret("osstreams-tls");
    try {
      mock.restartController();
      Probe.watchUntil(
          "Relaunched with TLS",
          TIMEOUT,
          () ->
              tlsStamps(jobName).size() == counts.size()
                  && tlsStamps(jobName).values().stream().allMatch("on"::equals),
          true);
      assertJobRuns(jobName, pes(2, 1, 1));
      var after = launchCounts(jobName);
      counts.forEach((pe, count) -> assertEquals(pe, Integer.valueOf(count + 1), after.get(pe)));
      pesOf(jobName).forEach(pe -> assertEquals(0, (int) pe.getSpec().getConsecutiveFailures()));
      /* A controller with the same settings leaves them alone. */
      mock.restartController();
      assertSteady(jobName, launchCounts(jobName), podUids(jobName));
    } finally {
      mock.setTlsSecret(null);
    }
    mock.restartController();
    Probe.watchUntil(
        "Relaunched without TLS",
        TIMEOUT,
        () ->
            tlsStamps(jobName).size() == counts.size()
                && tlsStamps(jobName).values().stream().allMatch("off"::equals),
        true);
    assertJobRuns(jobName, pes(2, 1, 1));
    assertEquals(uid, job(jobName).getMetadata().getUid());
    assertNoErrorLogged();
  }

  /* PE name -> the data-plane TLS stamp of its pod. */
  private Map<String, String> dataTlsStamps(String jobName) {
    var result = new TreeMap<String, String>();
    for (var pod : podsOf(jobName)) {
      result.put(
          pod.getMetadata().getLabels().get(STREAMS_PE_LABEL_KEY),
          pod.getMetadata().getAnnotations().get("streams.ibm.com/data-tls"));
    }
    return result;
  }

  /*
   * An upgrade that turns data-plane TLS on, then one that turns it off: the new controller gives
   * the running job its certificate and launches again every PE whose pod has the other setting,
   * whatever its restart policy and without a failure (DataTlsRelaunch); the job runs on, the same
   * job. A controller with the same settings changes nothing.
   */
  @Test
  public void dataTlsChangeRelaunchesPes() throws InterruptedException {
    final String jobName = "datatls";
    submitLegacy(jobName, 2, 1, 1);
    var uid = job(jobName).getMetadata().getUid();
    assertTrue(dataTlsStamps(jobName).values().stream().allMatch("off"::equals));
    var counts = launchCounts(jobName);
    mock.setDataPlaneTls(true);
    try {
      mock.restartController();
      Probe.watchUntil(
          "Relaunched with data-plane TLS",
          TIMEOUT,
          () ->
              dataTlsStamps(jobName).size() == counts.size()
                  && dataTlsStamps(jobName).values().stream()
                      .allMatch(s -> s != null && s.startsWith("on:") && !s.equals("on:unknown")),
          true);
      assertJobRuns(jobName, pes(2, 1, 1));
      assertEquals(1, new java.util.HashSet<>(dataTlsStamps(jobName).values()).size());
      var after = launchCounts(jobName);
      counts.forEach((pe, count) -> assertEquals(pe, Integer.valueOf(count + 1), after.get(pe)));
      pesOf(jobName).forEach(pe -> assertEquals(0, (int) pe.getSpec().getConsecutiveFailures()));
      Probe.watchUntil(
          "DataTlsRelaunch events",
          TIMEOUT,
          () -> events("DataTlsRelaunch", jobName) >= counts.size(),
          true);
      assertEquals(0, events("TlsRelaunch", jobName));
      assertEquals(0, events("ApiTokenRelaunch", jobName));
      /* A controller with the same settings leaves them alone. */
      mock.restartController();
      assertSteady(jobName, launchCounts(jobName), podUids(jobName));
    } finally {
      mock.setDataPlaneTls(false);
    }
    var on = launchCounts(jobName);
    mock.restartController();
    Probe.watchUntil(
        "Relaunched without data-plane TLS",
        TIMEOUT,
        () ->
            dataTlsStamps(jobName).size() == counts.size()
                && dataTlsStamps(jobName).values().stream().allMatch("off"::equals),
        true);
    assertJobRuns(jobName, pes(2, 1, 1));
    var off = launchCounts(jobName);
    on.forEach((pe, count) -> assertEquals(pe, Integer.valueOf(count + 1), off.get(pe)));
    assertEquals(uid, job(jobName).getMetadata().getUid());
    assertNoErrorLogged();
  }

  /* The secret of the job's token, as its annotation names it (null: none). */
  private String secretNameOf(String jobName) {
    var annotations = job(jobName).getMetadata().getAnnotations();
    return annotations == null
        ? null
        : annotations.get(
            com.ibm.streams.controller.instance.jobs.JobTokens.TOKEN_SECRET_ANNOTATION);
  }

  private io.fabric8.kubernetes.api.model.Secret tokenSecret(String jobName) {
    if (secretNameOf(jobName) == null) {
      return null;
    }
    return mock.getClient()
        .secrets()
        .inNamespace(com.ibm.streams.mock.MockResourceBase.KUBE_NAMESPACE)
        .withName(secretNameOf(jobName))
        .get();
  }

  private static String tokenOf(io.fabric8.kubernetes.api.model.Secret secret) {
    return new String(
        java.util.Base64.getDecoder().decode(secret.getData().get("token")),
        java.nio.charset.StandardCharsets.UTF_8);
  }

  /* PE name -> the stamp of its pod's token of the REST APIs. */
  private Map<String, String> tokenStamps(String jobName) {
    var result = new TreeMap<String, String>();
    for (var pod : podsOf(jobName)) {
      result.put(
          pod.getMetadata().getLabels().get(STREAMS_PE_LABEL_KEY),
          pod.getMetadata().getAnnotations().get("streams.ibm.com/api-token"));
    }
    return result;
  }

  /* PE name -> the secret its pod's STREAMS_API_TOKEN refers to. */
  private Map<String, String> tokenRefs(String jobName) {
    var result = new TreeMap<String, String>();
    for (var pod : podsOf(jobName)) {
      pod.getSpec().getContainers().get(0).getEnv().stream()
          .filter(e -> e.getName().equals("STREAMS_API_TOKEN"))
          .forEach(
              e ->
                  result.put(
                      pod.getMetadata().getLabels().get(STREAMS_PE_LABEL_KEY),
                      e.getValueFrom().getSecretKeyRef().getName()));
    }
    return result;
  }

  private long events(String reason, String jobName) {
    return mock.getEventClient().list().getItems().stream()
        .filter(e -> reason.equals(e.getReason()))
        .filter(e -> e.getInvolvedObject().getName().startsWith(jobName + "-"))
        .count();
  }

  /*
   * A restart keeps the jobs' tokens: the new controller reads each from its secret before it
   * serves its API (the PEs are accepted from its first request), and launches no PE again.
   */
  @Test
  public void jobTokenSurvivesRestart() throws InterruptedException {
    final String jobName = "token";
    submitLegacy(jobName, 2, 1, 1);
    var secret = tokenSecret(jobName);
    var token = tokenOf(secret);
    var stamp = stampOf(secret);
    assertTrue(tokenStamps(jobName).values().stream().allMatch(stamp::equals));
    var counts = launchCounts(jobName);
    var pods = podUids(jobName);
    mock.restartController();
    var principal = mock.getInstance().getJobTokenRegistry().authenticate(token);
    assertEquals(java.util.Optional.of(jobName), principal.flatMap(p -> p.getJobName()));
    assertSteady(jobName, counts, pods);
    assertEquals(secret.getMetadata().getUid(), tokenSecret(jobName).getMetadata().getUid());
    logs.assertNotLogged("the token", token);
    assertNoErrorLogged();
  }

  /*
   * An upgrade to job tokens (api.auth.jobTokens on, from a controller that gave the PEs the
   * instance's token): the new controller gives the running job a token and launches every PE
   * again with it, whatever its restart policy and without a failure; the job runs on, the same
   * job. A controller with the same settings changes nothing; back without job tokens, the PEs get
   * the instance's token again.
   */
  @Test
  public void upgradeToJobTokensRelaunchesPes() throws InterruptedException {
    final String jobName = "upgrade";
    mock.setJobApiTokens(false);
    try {
      submitLegacy(jobName, 2, 1, 1);
      assertTrue(tokenStamps(jobName).values().stream().allMatch("instance"::equals));
      assertTrue(
          tokenRefs(jobName).values().stream()
              .allMatch(com.ibm.streams.mock.MockEnvironment.API_SECRET::equals));
      assertEquals(null, tokenSecret(jobName));
    } finally {
      mock.setJobApiTokens(true);
    }
    var uid = job(jobName).getMetadata().getUid();
    var counts = launchCounts(jobName);
    mock.restartController();
    Probe.watchUntil("Secret", TIMEOUT, () -> tokenSecret(jobName) != null, true);
    var secret = tokenSecret(jobName);
    var stamp = stampOf(secret);
    Probe.watchUntil(
        "Relaunched with the job's token",
        TIMEOUT,
        () ->
            tokenStamps(jobName).size() == counts.size()
                && tokenStamps(jobName).values().stream().allMatch(stamp::equals),
        true);
    assertJobRuns(jobName, pes(2, 1, 1));
    assertTrue(
        tokenRefs(jobName).values().stream().allMatch(secret.getMetadata().getName()::equals));
    var after = launchCounts(jobName);
    counts.forEach((pe, count) -> assertEquals(pe, Integer.valueOf(count + 1), after.get(pe)));
    pesOf(jobName).forEach(pe -> assertEquals(0, (int) pe.getSpec().getConsecutiveFailures()));
    Probe.watchUntil(
        "ApiTokenRelaunch events",
        TIMEOUT,
        () -> events("ApiTokenRelaunch", jobName) >= counts.size(),
        true);
    assertEquals(0, events("TlsRelaunch", jobName));
    assertEquals(uid, job(jobName).getMetadata().getUid());
    assertTrue(mock.getInstance().getJobTokenRegistry().authenticate(tokenOf(secret)).isPresent());
    /* A controller with the same settings leaves them alone. */
    mock.restartController();
    assertSteady(jobName, launchCounts(jobName), podUids(jobName));
    /* Back without job tokens. */
    mock.setJobApiTokens(false);
    try {
      mock.restartController();
      Probe.watchUntil(
          "Relaunched with the instance's token",
          TIMEOUT,
          () ->
              tokenStamps(jobName).size() == counts.size()
                  && tokenStamps(jobName).values().stream().allMatch("instance"::equals),
          true);
      assertJobRuns(jobName, pes(2, 1, 1));
      /* Until then the PEs with the job's token were accepted: the controller read it. */
      assertTrue(
          mock.getInstance().getJobTokenRegistry().authenticate(tokenOf(secret)).isPresent());
    } finally {
      mock.setJobApiTokens(true);
    }
    logs.assertNotLogged("the token", tokenOf(secret));
    assertNoErrorLogged();
  }

  /*
   * A job whose token secret was deleted while no controller ran: the new controller gives it a new
   * token, in a new secret, and launches its PEs again with it; the old token is refused.
   */
  @Test
  public void lostTokenSecretIsReissued() throws InterruptedException {
    final String jobName = "lost";
    submitLegacy(jobName, 1, 1, 1);
    var before = tokenSecret(jobName);
    var oldToken = tokenOf(before);
    var counts = launchCounts(jobName);
    mock.stopController();
    mock.getClient()
        .secrets()
        .inNamespace(com.ibm.streams.mock.MockResourceBase.KUBE_NAMESPACE)
        .withName(before.getMetadata().getName())
        .delete();
    mock.startController(new DefaultExecutor());
    /* At once, or once the secret being deleted is gone (tried again). */
    Probe.watchUntil(
        "A new secret",
        TIMEOUT,
        () -> {
          var s = tokenSecret(jobName);
          return s != null && !before.getMetadata().getUid().equals(s.getMetadata().getUid());
        },
        true);
    var after = tokenSecret(jobName);
    var stamp = stampOf(after);
    Probe.watchUntil(
        "Relaunched with the new token",
        TIMEOUT,
        () ->
            tokenStamps(jobName).size() == counts.size()
                && tokenStamps(jobName).values().stream().allMatch(stamp::equals),
        true);
    assertJobRuns(jobName, pes(1, 1, 1));
    var registry = mock.getInstance().getJobTokenRegistry();
    assertTrue(registry.authenticate(oldToken).isEmpty());
    assertTrue(registry.authenticate(tokenOf(after)).isPresent());
    assertNoErrorLogged();
  }

  /*
   * An upgrade to job tokens while a job is being submitted: the submission is resumed, and its
   * PEs whose pods the previous controller created with the instance's token are launched again
   * with the job's once the job is submitted.
   */
  @Test
  public void upgradeToJobTokensDuringSubmission() {
    final String jobName = "midway";
    mock.setJobApiTokens(false);
    PausingExecutor paused;
    try {
      paused = new PausingExecutor(EExecutionCommand.ADD_POD, 3);
      mock.restartController(paused);
      createLegacy(jobName, 2, 1, 1);
      paused.awaitPause(TIMEOUT);
      assertEquals(2, podsOf(jobName).size());
      assertTrue(tokenStamps(jobName).values().stream().allMatch("instance"::equals));
    } finally {
      mock.setJobApiTokens(true);
    }
    mock.restartController();
    assertSubmitted(jobName, 0);
    var secret = tokenSecret(jobName);
    assertNotNull(secret);
    var stamp = stampOf(secret);
    Probe.watchUntil(
        "Every PE with the job's token",
        TIMEOUT,
        () ->
            tokenStamps(jobName).size() == pes(2, 1, 1)
                && tokenStamps(jobName).values().stream().allMatch(stamp::equals),
        true);
    assertJobRuns(jobName, pes(2, 1, 1));
    /* The two PEs of the previous controller once more, the others once. */
    var counts = launchCounts(jobName).values();
    assertEquals(2, counts.stream().filter(c -> c == 2).count());
    assertEquals(pes(2, 1, 1) - 2, counts.stream().filter(c -> c == 1).count());
    assertNoErrorLogged();
  }

  private long jobEvents(String reason, String jobName) {
    return mock.getEventClient().list().getItems().stream()
        .filter(e -> reason.equals(e.getReason()))
        .filter(e -> jobName.equals(e.getInvolvedObject().getName()))
        .count();
  }

  private static String stampOf(io.fabric8.kubernetes.api.model.Secret secret) {
    return com.ibm.streams.controller.instance.jobs.JobTokens.stampFor(
        secret.getMetadata().getUid(), tokenOf(secret));
  }

  /*
   * An upgrade to job tokens where the API server refuses the job's token secret (a webhook, a
   * role without create on secrets: 400 here): the controller starts all the same (no job's token
   * keeps it from serving), reports it on the job (ApiTokenFailed), leaves the PEs as they are (they
   * have the instance's token: launching them again would revoke nothing) and tries again; once the
   * secret can be created, the PEs are launched again with the job's token (ApiTokenIssued).
   */
  @Test
  public void tokenRefusedByTheApiServer() throws InterruptedException {
    final String jobName = "refused";
    mock.setJobApiTokens(false);
    try {
      submitLegacy(jobName, 1, 1, 1);
    } finally {
      mock.setJobApiTokens(true);
    }
    var counts = launchCounts(jobName);
    var pods = podUids(jobName);
    mock.setApiRefusal(
        (method, path) -> "POST".equals(method) && path.contains("/secrets") ? 400 : null);
    try {
      mock.restartController();
      Probe.watchUntil(
          "ApiTokenFailed", TIMEOUT, () -> jobEvents("ApiTokenFailed", jobName) > 0, true);
      assertSteady(jobName, counts, pods);
      assertTrue(tokenStamps(jobName).values().stream().allMatch("instance"::equals));
      assertEquals(null, tokenSecret(jobName));
    } finally {
      mock.setApiRefusal(null);
    }
    Probe.watchUntil("Secret", TIMEOUT, () -> tokenSecret(jobName) != null, true);
    var stamp = stampOf(tokenSecret(jobName));
    Probe.watchUntil(
        "Relaunched with the job's token",
        TIMEOUT,
        () ->
            tokenStamps(jobName).size() == counts.size()
                && tokenStamps(jobName).values().stream().allMatch(stamp::equals),
        true);
    assertJobRuns(jobName, pes(1, 1, 1));
    var after = launchCounts(jobName);
    counts.forEach((pe, count) -> assertEquals(pe, Integer.valueOf(count + 1), after.get(pe)));
    Probe.watchUntil(
        "ApiTokenIssued", TIMEOUT, () -> jobEvents("ApiTokenIssued", jobName) > 0, true);
    logs.assertNoNullPointerException();
    logs.assertNoError(
        LogCapture.thrownBy(PausingExecutor.ControllerStopped.class)
            .or(LogCapture.watchReconnectRejected())
            .or(e -> e.getLoggerName().endsWith("JobTokens")));
  }

  /*
   * A token secret edited by hand while no controller ran (its value changed): the new controller
   * reads the new value, and launches again the PEs that had the old one (the stamp has the
   * secret's resource version); the old value is refused.
   */
  @Test
  public void editedTokenSecretRelaunchesPes() throws InterruptedException {
    final String jobName = "edited";
    submitLegacy(jobName, 1, 1, 1);
    var before = tokenSecret(jobName);
    var oldToken = tokenOf(before);
    var counts = launchCounts(jobName);
    var newToken = "edited-by-hand-0123456789abcdefghijklmnopqr";
    mock.stopController();
    mock.getClient()
        .secrets()
        .inNamespace(com.ibm.streams.mock.MockResourceBase.KUBE_NAMESPACE)
        .withName(before.getMetadata().getName())
        .edit(
            x -> {
              x.getData()
                  .put(
                      "token",
                      java.util.Base64.getEncoder()
                          .encodeToString(
                              newToken.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
              return x;
            });
    mock.startController(new DefaultExecutor());
    var after = tokenSecret(jobName);
    assertEquals(before.getMetadata().getUid(), after.getMetadata().getUid());
    assertTrue(
        !before
            .getMetadata()
            .getResourceVersion()
            .equals(after.getMetadata().getResourceVersion()));
    var stamp = stampOf(after);
    Probe.watchUntil(
        "Relaunched with the edited token",
        TIMEOUT,
        () ->
            tokenStamps(jobName).size() == counts.size()
                && tokenStamps(jobName).values().stream().allMatch(stamp::equals),
        true);
    assertJobRuns(jobName, pes(1, 1, 1));
    var registry = mock.getInstance().getJobTokenRegistry();
    assertTrue(registry.authenticate(newToken).isPresent());
    assertTrue(registry.authenticate(oldToken).isEmpty());
    assertNoErrorLogged();
  }

  /*
   * The PEs of a job whose token cannot be had wait for their pod (fail closed): no pod gets the
   * instance's token in place of the job's. A width change asked meanwhile launches its changed
   * PEs, whose pods wait; once the token is issued, they get their pods, with the job's token, and
   * the job is submitted.
   */
  @Test
  public void pesWaitForTheirJobsToken() throws InterruptedException {
    final String jobName = "waiting";
    mock.setJobApiTokens(false);
    try {
      submitLegacy(jobName, 1, 1, 1);
    } finally {
      mock.setJobApiTokens(true);
    }
    var before = podUids(jobName);
    mock.setApiRefusal(
        (method, path) -> "POST".equals(method) && path.contains("/secrets") ? 400 : null);
    try {
      mock.restartController();
      Probe.watchUntil(
          "ApiTokenFailed", TIMEOUT, () -> jobEvents("ApiTokenFailed", jobName) > 0, true);
      setWidth(jobName, R1, 2);
      Probe.watchUntil(
          "Generation 1",
          TIMEOUT,
          () -> BigInteger.ONE.equals(job(jobName).getSpec().getGenerationId()),
          true);
      TimeUnit.SECONDS.sleep(10);
      /* No new pod: the changed PEs wait. */
      assertTrue(before.values().containsAll(podUids(jobName).values()));
      assertEquals(EJobSubmissionStatus.Submitting, job(jobName).getSpec().getStatus());
      assertTrue(
          tokenRefs(jobName).values().stream()
              .allMatch(com.ibm.streams.mock.MockEnvironment.API_SECRET::equals));
    } finally {
      mock.setApiRefusal(null);
    }
    assertSubmitted(jobName, 1);
    var stamp = stampOf(tokenSecret(jobName));
    Probe.watchUntil(
        "Every PE with the job's token",
        TIMEOUT,
        () ->
            tokenStamps(jobName).size() == pes(2, 1, 1)
                && tokenStamps(jobName).values().stream().allMatch(stamp::equals),
        true);
    assertJobRuns(jobName, pes(2, 1, 1));
    assertTrue(tokenRefs(jobName).values().stream().allMatch(secretNameOf(jobName)::equals));
    logs.assertNoNullPointerException();
    logs.assertNoError(
        LogCapture.thrownBy(PausingExecutor.ControllerStopped.class)
            .or(LogCapture.watchReconnectRejected())
            .or(e -> e.getLoggerName().endsWith("JobTokens")));
  }

  /*
   * A write to a token secret that keeps its value (a label, a re-encryption): its resource version
   * changes, not its stamp; a controller that starts launches no PE again.
   */
  @Test
  public void noOpWriteOfTheSecretRelaunchesNothing() throws InterruptedException {
    final String jobName = "touched";
    submitLegacy(jobName, 1, 1, 1);
    var before = tokenSecret(jobName);
    var counts = launchCounts(jobName);
    var pods = podUids(jobName);
    mock.stopController();
    mock.getClient()
        .secrets()
        .inNamespace(com.ibm.streams.mock.MockResourceBase.KUBE_NAMESPACE)
        .withName(before.getMetadata().getName())
        .edit(
            x -> {
              x.getMetadata().getLabels().put("touched", "yes");
              return x;
            });
    var after = tokenSecret(jobName);
    assertTrue(
        !before
            .getMetadata()
            .getResourceVersion()
            .equals(after.getMetadata().getResourceVersion()));
    assertEquals(stampOf(before), stampOf(after));
    mock.startController(new DefaultExecutor());
    assertSteady(jobName, counts, pods);
    assertTrue(tokenStamps(jobName).values().stream().allMatch(stampOf(after)::equals));
    assertNoErrorLogged();
  }

  /*
   * An upgrade to job tokens where the API server is slow to create the job's token secret (an
   * admission webhook): the controller creates none before it serves, so it starts, and its REST
   * API answers, while the creation hangs; the PEs keep the instance's token meanwhile. Once the
   * secret is created, they are launched again with the job's token.
   */
  @Test
  public void slowSecretCreationKeepsNoApiClosed() throws Exception {
    final String jobName = "slow";
    mock.setJobApiTokens(false);
    try {
      submitLegacy(jobName, 1, 1, 1);
    } finally {
      mock.setJobApiTokens(true);
    }
    var counts = launchCounts(jobName);
    var jobId = job(jobName).getSpec().getId();
    var release = new java.util.concurrent.CountDownLatch(1);
    var held = new java.util.concurrent.atomic.AtomicInteger();
    mock.setApiRefusal(
        (method, path) -> {
          if ("POST".equals(method) && path.contains("/secrets") && held.getAndIncrement() == 0) {
            try {
              release.await(TIMEOUT, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
          return null;
        });
    com.sun.net.httpserver.HttpServer server = null;
    try {
      mock.restartController();
      server =
          org.glassfish.jersey.jdkhttp.JdkHttpServerFactory.createHttpServer(
              java.net.URI.create("http://127.0.0.1:0/"),
              new com.ibm.streams.controller.instance.rest.StreamsResourceConfig(
                  mock.getInstance(),
                  com.ibm.streams.mock.MockResourceBase.KUBE_NAMESPACE,
                  com.ibm.streams.controller.instance.rest.TestApiToken.TOKEN));
      Probe.watchUntil("The creation of the secret hangs", TIMEOUT, () -> held.get() > 0, true);
      var response =
          java.net.http.HttpClient.newHttpClient()
              .send(
                  java.net.http.HttpRequest.newBuilder(
                          java.net.URI.create(
                              "http://127.0.0.1:"
                                  + server.getAddress().getPort()
                                  + "/api/state/job/by-id/"
                                  + jobId
                                  + "/name"))
                      .header(
                          "Authorization",
                          "Bearer " + com.ibm.streams.controller.instance.rest.TestApiToken.VALUE)
                      .build(),
                  java.net.http.HttpResponse.BodyHandlers.ofString());
      assertEquals(200, response.statusCode());
      assertTrue(response.body(), response.body().contains(jobName));
      assertEquals(null, tokenSecret(jobName));
      assertTrue(tokenStamps(jobName).values().stream().allMatch("instance"::equals));
    } finally {
      release.countDown();
      mock.setApiRefusal(null);
      if (server != null) {
        server.stop(0);
      }
    }
    Probe.watchUntil("Secret", TIMEOUT, () -> tokenSecret(jobName) != null, true);
    var stamp = stampOf(tokenSecret(jobName));
    Probe.watchUntil(
        "Relaunched with the job's token",
        TIMEOUT,
        () ->
            tokenStamps(jobName).size() == counts.size()
                && tokenStamps(jobName).values().stream().allMatch(stamp::equals),
        true);
    assertJobRuns(jobName, pes(1, 1, 1));
    logs.assertNoNullPointerException();
  }
}
