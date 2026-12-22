/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance;

import static com.ibm.streams.controller.bundle.oci.OciManifest.SAB_MEDIA_TYPE;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_BUNDLE_ANNOTATION_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.ibm.streams.controller.bundle.KubernetesBundleLoader;
import com.ibm.streams.controller.bundle.MemoryBundleRepository;
import com.ibm.streams.controller.bundle.oci.BundlePin;
import com.ibm.streams.controller.bundle.oci.Digest;
import com.ibm.streams.controller.bundle.oci.FakeRegistry;
import com.ibm.streams.controller.bundle.oci.OciBundleLoader;
import com.ibm.streams.controller.bundle.oci.OciReference;
import com.ibm.streams.controller.crds.ICustomResourceEvents;
import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.crds.jobs.JobFactory;
import com.ibm.streams.controller.crds.prs.ParallelRegion;
import com.ibm.streams.controller.executor.EExecutionCommand;
import com.ibm.streams.controller.instance.jobs.JobLauncher;
import com.ibm.streams.controller.instance.utils.JobUtils;
import com.ibm.streams.controller.k8s.pods.pes.PodSpecBuilder;
import com.ibm.streams.mock.MockResourceBase;
import com.ibm.streams.mock.instance.MockResource;
import com.ibm.streams.mock.instance.PausingExecutor;
import com.ibm.streams.utils.LogCapture;
import com.ibm.streams.utils.Probe;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;

/*
 * Jobs whose bundle comes from an OCI registry are pinned when they are submitted: their width
 * changes and resumed submissions load the pinned bundle, and their PE pods pull it by digest,
 * whatever the tag names later and whatever the bundle repository holds. Jobs that an earlier
 * controller submitted are pinned when this one finds them, or at their next load.
 *
 * The controller loads bundles from a fake registry (FakeRegistry) into a bundle repository in
 * memory. V1 is the parallel region application; V2 is the same application with one more file,
 * another bundle (another digest) that the tag names once it moved.
 */
public class BundlePinningTest {

  static final int TIMEOUT = 120;
  static final String R1 = "Result.Region1";
  static final String R2 = "Result.Region2";
  static final String R3 = "Result.Region3";
  /* The source and the sink of apps.parallel.Parallel, besides the channels. */
  static final int OTHER_PES = 2;
  static final String REPOSITORY = "apps/parallel";

  private final MockResource mock = new MockResource();
  private final LogCapture logs = new LogCapture();

  @Rule public TestRule rules = RuleChain.outerRule(logs).around(mock);

  private FakeRegistry registry;
  private MemoryBundleRepository repository;
  private byte[] v1;
  private byte[] v2;
  private String manifest1;
  /* The build ID of V2. */
  static final String BUILD_2 = "0123456789abcdef0123456789abcdef0123456789abcdef01234567";

  /*
   * The bundle built again with other code: another build ID (bundleInfo.xml, the SHA-224 of its
   * bundle.tar), and one more file.
   */
  private static byte[] rebuilt(byte[] sab) throws IOException {
    var out = new ByteArrayOutputStream();
    try (var in = new ZipInputStream(new ByteArrayInputStream(sab));
        var zip = new ZipOutputStream(out)) {
      for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
        zip.putNextEntry(new ZipEntry(e.getName()));
        if (e.getName().equals("bundleInfo.xml")) {
          var xml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
          zip.write(
              xml.replaceFirst("buildId=\"[0-9a-f]+\"", "buildId=\"" + BUILD_2 + "\"")
                  .getBytes(StandardCharsets.UTF_8));
        } else {
          in.transferTo(zip);
        }
        zip.closeEntry();
      }
      zip.putNextEntry(new ZipEntry("extra.txt"));
      zip.write("v2".getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
    }
    return out.toByteArray();
  }

  @Before
  public void setUp() throws IOException {
    registry = new FakeRegistry();
    repository = new MemoryBundleRepository();
    v1 = Files.readAllBytes(Path.of(MockResourceBase.APPS_PATH, JobUtils.parallelSab));
    v2 = rebuilt(v1);
    manifest1 = registry.push(REPOSITORY, "1.0", v1, SAB_MEDIA_TYPE);
    var http =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    var oci =
        new OciBundleLoader(
            http, Set.of(registry.authority()), Duration.ofSeconds(10), Duration.ofSeconds(30));
    mock.setBundleLoader(client -> new KubernetesBundleLoader(client, oci, ns -> repository));
  }

  @After
  public void tearDown() {
    registry.close();
  }

  private static Map<String, BigInteger> widths(int r1, int r2, int r3) {
    return Map.of(
        R1, BigInteger.valueOf(r1), R2, BigInteger.valueOf(r2), R3, BigInteger.valueOf(r3));
  }

  private static int pes(int r1, int r2, int r3) {
    return r1 + r2 + r3 + OTHER_PES;
  }

  /* The bundle's name in the repository: derived from the reference. */
  private String bundleName() {
    return OciReference.parse(registry.url(REPOSITORY + ":1.0")).defaultBundleName();
  }

  private void submit(String jobName, int r1, int r2, int r3) {
    Job job = JobUtils.makeJobLegacy(jobName, null, widths(r1, r2, r3));
    job.getSpec().getBundle().setUrl(registry.url(REPOSITORY + ":1.0"));
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted(jobName, BigInteger.ZERO, TIMEOUT);
    assertPods(jobName, pes(r1, r2, r3));
  }

  private Job job(String jobName) {
    var job = mock.getJobClient().withName(jobName).get();
    assertNotNull("job " + jobName, job);
    return job;
  }

  private BundlePin pin(String jobName) {
    return JobLauncher.getBundlePin(job(jobName)).orElseThrow();
  }

  private List<Pod> podsOf(String jobName) {
    return mock.getPodClient().list().getItems().stream()
        .filter(p -> p.getMetadata().getDeletionTimestamp() == null)
        .filter(p -> jobName.equals(p.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY)))
        .collect(Collectors.toList());
  }

  /* The blob that the init container of each pod of the job pulls ("none" without one). */
  private Set<String> pulledBlobs(String jobName) {
    return podsOf(jobName).stream()
        .map(
            p -> {
              var init = p.getSpec().getInitContainers();
              if (init == null || init.isEmpty()) {
                return "none";
              }
              var args = init.get(0).getArgs();
              return args.get(args.indexOf("--blob") + 1);
            })
        .collect(Collectors.toCollection(TreeSet::new));
  }

  private void assertPods(String jobName, int pes) {
    Probe.watchUntil("Pods", TIMEOUT, () -> podsOf(jobName).size(), pes);
  }

  /* Every pod of the job pulls the blob. */
  private void assertPodsPull(String jobName, byte[] blob) {
    Probe.watchUntil(
        "PulledBlobs",
        TIMEOUT,
        () -> String.join(",", pulledBlobs(jobName)),
        Digest.sha256(blob).toString());
  }

  private void assertPinned(String jobName, byte[] blob) {
    var pin = pin(jobName);
    assertEquals(Digest.sha256(blob), pin.blob());
    assertEquals(blob.length, pin.size());
    assertEquals(registry.url(REPOSITORY + ":1.0"), "oci://" + pin.reference());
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

  /* The tag names V2 now, and the repository holds V2 under the job's bundle name. */
  private void moveTheTag() {
    registry.push(REPOSITORY, "1.0", v2, SAB_MEDIA_TYPE);
    repository.bundles.put(bundleName(), v2);
    repository.sources.remove(bundleName());
  }

  /* A job that an earlier controller submitted: it has no pin. */
  private void forgetThePin(String jobName) {
    mock.getJobClient()
        .withName(jobName)
        .edit(
            j -> {
              j.getMetadata().getAnnotations().remove(STREAMS_BUNDLE_ANNOTATION_KEY);
              return j;
            });
    assertFalse(JobLauncher.getBundlePin(job(jobName)).isPresent());
  }

  private void relaunch(String jobName, String peName) {
    var before = mock.getPeClient().withName(peName).get().getSpec().getLaunchCount();
    mock.getPeClient()
        .withName(peName)
        .edit(
            pe -> {
              pe.getSpec().setLaunchCount(pe.getSpec().getLaunchCount() + 1);
              return pe;
            });
    mock.assertPeLaunchCount(peName, before + 1, TIMEOUT);
  }

  private boolean reported(String jobName, String reason) {
    return mock.getEventClient().list().getItems().stream()
        .anyMatch(
            e -> jobName.equals(e.getInvolvedObject().getName()) && reason.equals(e.getReason()));
  }

  private String message(String jobName, String reason) {
    return mock.getEventClient().list().getItems().stream()
        .filter(
            e -> jobName.equals(e.getInvolvedObject().getName()) && reason.equals(e.getReason()))
        .map(e -> e.getMessage())
        .findFirst()
        .orElse("");
  }

  @Test
  public void submissionPinsTheBundle() {
    final String jobName = "pinned";
    submit(jobName, 1, 1, 1);
    assertPinned(jobName, v1);
    assertEquals(manifest1, pin(jobName).manifest().toString());
    assertPodsPull(jobName, v1);
    /* The PE containers read the bundle the init container pulled. */
    for (var pod : podsOf(jobName)) {
      var pe = pod.getSpec().getContainers().get(0);
      assertTrue(
          pe.getEnv().stream()
              .anyMatch(
                  e ->
                      e.getName().equals("STREAMS_SAB_FILE")
                          && e.getValue().equals(PodSpecBuilder.BUNDLE_FILE)));
      assertTrue(pe.getEnv().stream().noneMatch(e -> e.getName().equals("REDISCLI_AUTH")));
    }
    /* The controller stored it in the repository at the submission, as before. */
    assertTrue(Digest.sha256(v1).matches(repository.bundles.get(bundleName())));
    logs.assertNoNullPointerException();
  }

  /*
   * The tag moved, and another job pulled what it names now into the repository under the same
   * name: a width change builds the model from the pinned bundle, pulled by digest (no manifest),
   * and the PE pods of the new generation pull it too.
   */
  @Test
  public void widthChangeUsesThePinAfterTheTagMoved() {
    final String jobName = "width";
    submit(jobName, 1, 1, 1);
    var pin = pin(jobName);
    moveTheTag();
    var manifests = registry.manifestRequests.get();
    var blobs = registry.blobRequests.get();
    setWidth(jobName, R1, 2);
    mock.assertJobSubmitted(jobName, BigInteger.ONE, TIMEOUT);
    assertPods(jobName, pes(2, 1, 1));
    assertEquals(pin, pin(jobName));
    assertPodsPull(jobName, v1);
    assertEquals("no manifest", manifests, registry.manifestRequests.get());
    assertEquals("one blob", blobs + 1, registry.blobRequests.get());
    /* What the other job pulled stays in the repository. */
    assertArrayEquals(v2, repository.bundles.get(bundleName()));
    logs.assertNoNullPointerException();
  }

  /*
   * A controller that stops during a width change, after the tag moved and with the repository
   * emptied (a new controller pod without persistence): the next one resumes the submission with
   * the pinned bundle.
   */
  @Test
  public void resumedSubmissionUsesThePin() {
    final String jobName = "resumed";
    submit(jobName, 1, 1, 1);
    var pin = pin(jobName);
    moveTheTag();
    var paused = new PausingExecutor(EExecutionCommand.ADD_PES);
    mock.restartController(paused);
    setWidth(jobName, R1, 2);
    paused.awaitPause(TIMEOUT);
    repository.bundles.clear();
    repository.sources.clear();
    var manifests = registry.manifestRequests.get();
    mock.restartController();
    mock.assertJobSubmitted(jobName, BigInteger.ONE, TIMEOUT);
    assertPods(jobName, pes(2, 1, 1));
    assertEquals(pin, pin(jobName));
    assertPodsPull(jobName, v1);
    assertEquals("no manifest", manifests, registry.manifestRequests.get());
    logs.assertNoNullPointerException();
    logs.assertNoError(
        LogCapture.thrownBy(PausingExecutor.ControllerStopped.class)
            .or(LogCapture.watchReconnectRejected()));
  }

  /*
   * A running job that an earlier controller submitted without a pin: this controller pins it to
   * what the repository holds for it, pulled from its reference (what its PEs fetched), even though
   * the tag moved; its PEs launched from then on pull that bundle.
   */
  @Test
  public void jobOfAnEarlierControllerIsPinnedToWhatItRuns() {
    final String jobName = "earlier";
    submit(jobName, 1, 1, 1);
    mock.stopController();
    forgetThePin(jobName);
    registry.push(REPOSITORY, "1.0", v2, SAB_MEDIA_TYPE);
    var blobs = registry.blobRequests.get();
    mock.restartController();
    Probe.watchUntil(
        "Pinned", TIMEOUT, () -> JobLauncher.getBundlePin(job(jobName)).isPresent(), true);
    assertPinned(jobName, v1);
    assertEquals(manifest1, pin(jobName).manifest().toString());
    assertEquals("no blob", blobs, registry.blobRequests.get());
    relaunch(jobName, jobName + "-1");
    Probe.watchUntil(
        "Relaunched",
        TIMEOUT,
        () -> pulledBlobs(jobName).contains(Digest.sha256(v1).toString()),
        true);
    assertPods(jobName, pes(1, 1, 1));
    logs.assertNoNullPointerException();
  }

  /*
   * The upgrade with a moved tag: the repository is empty (a new controller pod without
   * persistence) and the tag names another build. Nothing shows which bundle the job runs: it is not
   * pinned, a warning event says what to do, and its PEs fetch the bundle from the repository as
   * before; a width change, which loads what the tag names, does not pin it either.
   */
  @Test
  public void jobOfAnEarlierControllerIsNotPinnedToAnotherBuild() {
    final String jobName = "moved";
    submit(jobName, 1, 1, 1);
    mock.stopController();
    forgetThePin(jobName);
    registry.push(REPOSITORY, "1.0", v2, SAB_MEDIA_TYPE);
    repository.bundles.clear();
    repository.sources.clear();
    mock.restartController();
    Probe.watchUntil(
        "NotPinned",
        TIMEOUT,
        () -> reported(jobName, ICustomResourceEvents.BUNDLE_NOT_PINNED),
        true);
    var message = message(jobName, ICustomResourceEvents.BUNDLE_NOT_PINNED);
    assertTrue(message, message.contains("is build " + BUILD_2));
    assertTrue(message, message.contains("submit it again, or name its bundle by digest"));
    assertFalse(JobLauncher.getBundlePin(job(jobName)).isPresent());
    /* A PE launched again: no init container, it reads the repository. */
    relaunch(jobName, jobName + "-1");
    assertPods(jobName, pes(1, 1, 1));
    assertTrue(pulledBlobs(jobName).contains("none"));
    assertFalse(pulledBlobs(jobName).contains(Digest.sha256(v2).toString()));
    /* A width change loads V2 (another build): not pinned. */
    setWidth(jobName, R3, 2);
    mock.assertJobSubmitted(jobName, BigInteger.ONE, TIMEOUT);
    assertPods(jobName, pes(1, 1, 2));
    assertFalse(JobLauncher.getBundlePin(job(jobName)).isPresent());
    Probe.watchUntil("PulledBlobs", TIMEOUT, () -> String.join(",", pulledBlobs(jobName)), "none");
    logs.assertNoNullPointerException();
  }

  /*
   * The registry cannot be reached when the controller starts (and the repository is empty): the
   * job runs on unpinned, a warning event says so, and the pin is tried again until the registry
   * answers; the tag names the build the job runs: pinned, and PEs launched then pull it.
   */
  @Test
  public void jobOfAnEarlierControllerIsPinnedByARetry() {
    final String jobName = "retried";
    submit(jobName, 1, 1, 1);
    mock.stopController();
    forgetThePin(jobName);
    repository.bundles.clear();
    repository.sources.clear();
    registry.down = true;
    mock.restartController();
    Probe.watchUntil(
        "PinFailed",
        TIMEOUT,
        () -> reported(jobName, ICustomResourceEvents.BUNDLE_PIN_FAILURE),
        true);
    assertFalse(JobLauncher.getBundlePin(job(jobName)).isPresent());
    mock.assertJobSubmitted(jobName, BigInteger.ZERO, TIMEOUT);
    registry.down = false;
    Probe.watchUntil(
        "Pinned", TIMEOUT, () -> JobLauncher.getBundlePin(job(jobName)).isPresent(), true);
    assertPinned(jobName, v1);
    relaunch(jobName, jobName + "-0");
    Probe.watchUntil(
        "Relaunched",
        TIMEOUT,
        () -> pulledBlobs(jobName).contains(Digest.sha256(v1).toString()),
        true);
    logs.assertNoNullPointerException();
  }

  /*
   * The annotation of a pin is one key of a JSON patch: the job's other annotations stay, and a job
   * without annotations gets the map.
   */
  @Test
  public void annotationPatchKeepsTheOtherAnnotations() {
    mock.stopController();
    var job = JobUtils.makeJobLegacy("annotated", null, widths(1, 1, 1));
    job.getSpec().setGenerationId(BigInteger.ZERO);
    job.getMetadata().setAnnotations(null);
    mock.getJobClient().resource(job).create();
    var factory = new JobFactory(mock.getClient());
    assertTrue(factory.annotate(job, "streams.ibm.com/one", "1"));
    assertEquals(
        Map.of("streams.ibm.com/one", "1"), job("annotated").getMetadata().getAnnotations());
    assertTrue(factory.annotate(job, "streams.ibm.com/two", "2"));
    assertEquals(
        Map.of("streams.ibm.com/one", "1", "streams.ibm.com/two", "2"),
        job("annotated").getMetadata().getAnnotations());
    /* Another generation: not patched. */
    job.getSpec().setGenerationId(BigInteger.ONE);
    assertFalse(factory.annotate(job, "streams.ibm.com/three", "3"));
    assertEquals(2, job("annotated").getMetadata().getAnnotations().size());
  }
}
