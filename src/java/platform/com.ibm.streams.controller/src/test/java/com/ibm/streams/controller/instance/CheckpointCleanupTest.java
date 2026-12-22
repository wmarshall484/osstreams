/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.executor.DefaultExecutor;
import com.ibm.streams.controller.instance.jobs.JobIds;
import com.ibm.streams.controller.instance.utils.JobUtils;
import com.ibm.streams.mock.instance.MockResource;
import com.ibm.streams.utils.LogCapture;
import com.ibm.streams.utils.Probe;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaimBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobConditionBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobStatusBuilder;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import java.math.BigInteger;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;

/*
 * The checkpoints of a job on a claim are deleted once the job is deleted, and only then: the
 * controller records them when the job gets its ID, and once the job and its pods are gone it
 * creates a Kubernetes Job that deletes the job's directory. Pod deletions, relaunches and restarts
 * of the controller keep them; a restart of the controller loses no cleanup.
 *
 * The mock API server runs no Kubernetes Job: the tests set the status of the cleanup Jobs.
 */
public class CheckpointCleanupTest {

  static final int TIMEOUT = 60;
  static final String CLAIM = "ckpt-claim";
  static final String APP = "apps.consistent.ConsistentRegion.sab";
  static final String CLEANUP = "checkpoint-cleanup";

  private final MockResource mock = new MockResource();
  private final LogCapture logs = new LogCapture();

  @Rule public TestRule rules = RuleChain.outerRule(logs).around(mock);

  private static Job claimJob(String name) {
    var job = JobUtils.withCheckpointVolumeClaim(JobUtils.makeJob(name, APP, 1), CLAIM);
    job.getSpec().getProcessingElement().setRestartDeletedPod(true);
    return job;
  }

  private void createClaim() {
    mock.getClaimClient()
        .resource(
            new PersistentVolumeClaimBuilder()
                .withNewMetadata()
                .withName(CLAIM)
                .endMetadata()
                .withNewSpec()
                .withAccessModes("ReadWriteOnce")
                .endSpec()
                .build())
        .create();
  }

  private Job submit(Job job) {
    var name = job.getMetadata().getName();
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted(name, TIMEOUT);
    Probe.watchUntil("Pods", TIMEOUT, () -> pods(name).size() > 0, true);
    var result = mock.getJobClient().withName(name).get();
    assertNotNull(result.getSpec().getId());
    return result;
  }

  private List<Pod> pods(String jobName) {
    return mock.getPodClient().list().getItems().stream()
        .filter(p -> p.getMetadata().getDeletionTimestamp() == null)
        .filter(p -> jobName.equals(p.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY)))
        .collect(Collectors.toList());
  }

  private List<io.fabric8.kubernetes.api.model.batch.v1.Job> cleanupJobs() {
    return mock.getBatchJobClient().withLabel("svc", CLEANUP).list().getItems();
  }

  private List<ConfigMap> records() {
    return mock.getConfigMapClient().withLabel("svc", CLEANUP).list().getItems();
  }

  private static String recordName(Job job) {
    return job.getMetadata().getName()
        + "-checkpoints-"
        + job.getMetadata().getUid().substring(0, 8);
  }

  private boolean hasRecord(Job job) {
    return records().stream().anyMatch(r -> r.getMetadata().getName().equals(recordName(job)));
  }

  private io.fabric8.kubernetes.api.model.batch.v1.Job awaitCleanupJob(Job job) {
    var name = recordName(job);
    Probe.watchUntil(
        "CleanupJob " + name,
        TIMEOUT,
        () -> cleanupJobs().stream().anyMatch(j -> j.getMetadata().getName().equals(name)),
        true);
    return mock.getBatchJobClient().withName(name).get();
  }

  private boolean hasEvent(Job job, String reason, String text) {
    return mock.getEventClient().list().getItems().stream()
        .anyMatch(
            e ->
                job.getMetadata().getName().equals(e.getInvolvedObject().getName())
                    && job.getMetadata().getUid().equals(e.getInvolvedObject().getUid())
                    && reason.equals(e.getReason())
                    && e.getMessage().contains(text));
  }

  private void awaitEvent(Job job, String reason, String text) {
    Probe.watchUntil(
        reason + " " + job.getMetadata().getName(),
        TIMEOUT,
        () -> hasEvent(job, reason, text),
        true);
  }

  /*
   * Finish the cleanup Job as the Job controller would: Complete or Failed.
   */
  private void finish(String name, String type, String reason) {
    var job = mock.getBatchJobClient().withName(name).get();
    job.setStatus(
        new JobStatusBuilder()
            .withConditions(
                new JobConditionBuilder()
                    .withType(type)
                    .withStatus("True")
                    .withReason(reason)
                    .withMessage(reason + " for the test")
                    .build())
            .build());
    mock.getBatchJobClient().resource(job).update();
  }

  private void deleteJob(Job job) {
    mock.getJobClient().withName(job.getMetadata().getName()).delete();
  }

  private void awaitGone(Job job) {
    var name = job.getMetadata().getName();
    Probe.watchUntil(
        "JobGone", TIMEOUT, () -> mock.getJobClient().withName(name).get() == null, true);
    Probe.watchUntil(
        "PesGone",
        TIMEOUT,
        () ->
            mock.getPeClient().list().getItems().stream()
                .noneMatch(
                    pe -> name.equals(pe.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY))),
        true);
    Probe.watchUntil(
        "PodsGone",
        TIMEOUT,
        () ->
            mock.getPodClient().list().getItems().stream()
                .noneMatch(
                    p -> name.equals(p.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY))),
        true);
  }

  /*
   * Let the controller check its cleanups a few times (every 2 seconds).
   */
  private static void settle() {
    try {
      TimeUnit.SECONDS.sleep(6);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /*
   * A job with a claim: recorded when it gets its ID; once deleted, one cleanup Job that mounts the
   * claim as the PEs do and deletes /checkpoint/kubernetes/<namespace>/<job ID>; reported, and its
   * record deleted, once the Job completes.
   */
  @Test
  public void deletedJobGetsOneCleanupJob() {
    createClaim();
    var job = claimJob("ckpt");
    job.getSpec()
        .getProcessingElement()
        .getCheckpointDataStore()
        .getFileSystem()
        .getVolumeClaim()
        .setSubPath("streams");
    job = submit(job);
    var id = job.getSpec().getId();
    var created = job;
    Probe.watchUntil("Record", TIMEOUT, () -> hasRecord(created), true);
    var record = mock.getConfigMapClient().withName(recordName(job)).get();
    assertEquals(CLAIM, record.getData().get("claim"));
    assertEquals("streams", record.getData().get("subPath"));
    assertEquals(id.toString(), record.getData().get("id"));
    assertEquals("/checkpoint/kubernetes/test/" + id, record.getData().get("directory"));
    assertTrue(record.getMetadata().getOwnerReferences().isEmpty());
    assertFalse(record.getMetadata().getLabels().containsKey(STREAMS_JOB_LABEL_KEY));
    settle();
    assertTrue(cleanupJobs().isEmpty());

    deleteJob(job);
    var cleanup = awaitCleanupJob(job);
    var pod = cleanup.getSpec().getTemplate().getSpec();
    assertEquals(CLAIM, pod.getVolumes().get(0).getPersistentVolumeClaim().getClaimName());
    var mount = pod.getContainers().get(0).getVolumeMounts().get(0);
    assertEquals("/checkpoint", mount.getMountPath());
    assertEquals("streams", mount.getSubPath());
    var command = pod.getContainers().get(0).getCommand();
    assertEquals("/checkpoint/kubernetes/test/" + id, command.get(command.size() - 1));
    assertEquals(id.toString(), cleanup.getMetadata().getLabels().get("streams.ibm.com/job-id"));
    awaitEvent(job, "CheckpointCleanup", "/checkpoint/kubernetes/test/" + id);
    /*
     * No PE or pod of the job was left when it was created.
     */
    assertTrue(pods("ckpt").isEmpty());
    /*
     * The record stays until the Job finished.
     */
    assertTrue(hasRecord(job));
    finish(cleanup.getMetadata().getName(), "Complete", "Completed");
    awaitEvent(job, "CheckpointsDeleted", "/checkpoint/kubernetes/test/" + id);
    Probe.watchUntil("RecordDeleted", TIMEOUT, () -> hasRecord(created), false);
    assertEquals(1, cleanupJobs().size());
    logs.assertNoNullPointerException();
  }

  /*
   * A failed cleanup is reported (a warning event) and not tried again.
   */
  @Test
  public void failedCleanupIsReported() {
    createClaim();
    var job = submit(claimJob("failing"));
    deleteJob(job);
    var cleanup = awaitCleanupJob(job);
    finish(cleanup.getMetadata().getName(), "Failed", "BackoffLimitExceeded");
    awaitEvent(job, "CheckpointCleanupFailed", "BackoffLimitExceeded");
    Probe.watchUntil("RecordDeleted", TIMEOUT, () -> hasRecord(job), false);
    assertEquals(1, cleanupJobs().size());
    /*
     * Its checkpoints are still there: after a restart of the controller, with no job and no
     * record left, the next job does not get its ID.
     */
    mock.getBatchJobClient().withName(cleanup.getMetadata().getName()).delete();
    Probe.watchUntil("CleanupJobDeleted", TIMEOUT, () -> cleanupJobs().size(), 0);
    mock.restartController();
    var next = submit(claimJob("next"));
    assertTrue(
        next.getSpec().getId() + " > " + job.getSpec().getId(),
        next.getSpec().getId().compareTo(job.getSpec().getId()) > 0);
    assertEquals(
        next.getSpec().getId().add(BigInteger.ONE).toString(),
        mock.getConfigMapClient().withName(JobIds.NAME).get().getData().get("next"));
  }

  /*
   * A namespace without the config map of the next job ID (an upgrade): the next job's ID is past
   * those of the jobs, and the config map is created.
   */
  @Test
  public void jobIdsWithoutTheirConfigMap() {
    var first = submit(JobUtils.makeJob("first", JobUtils.parallelSab, 1));
    mock.stopController();
    mock.getConfigMapClient().withName(JobIds.NAME).delete();
    Probe.watchUntil(
        "IdsDeleted",
        TIMEOUT,
        () -> mock.getConfigMapClient().withName(JobIds.NAME).get() == null,
        true);
    mock.startController(new DefaultExecutor());
    var second = submit(JobUtils.makeJob("second", JobUtils.parallelSab, 1));
    assertEquals(first.getSpec().getId().add(BigInteger.ONE), second.getSpec().getId());
    var ids = mock.getConfigMapClient().withName(JobIds.NAME).get();
    assertEquals("job-ids", ids.getMetadata().getLabels().get("svc"));
    assertEquals(
        second.getSpec().getId().add(BigInteger.ONE).toString(), ids.getData().get("next"));
    /*
     * The job name of that config map is not for a job.
     */
    mock.getJobClient()
        .resource(JobUtils.makeJob(JobIds.NAME, JobUtils.parallelSab, 1))
        .createOr(NonDeletingOperation::update);
    Probe.watchUntil(
        "Reserved",
        TIMEOUT,
        () ->
            mock.getEventClient().list().getItems().stream()
                .anyMatch(
                    e ->
                        JobIds.NAME.equals(e.getInvolvedObject().getName())
                            && "SubmissionFailed".equals(e.getReason())
                            && e.getMessage().contains("is reserved")),
        true);
    assertEquals(
        "job-ids",
        mock.getConfigMapClient().withName(JobIds.NAME).get().getMetadata().getLabels().get("svc"));
  }

  /*
   * A config map and a Job of the name of a job's record and cleanup Job that are not theirs (here
   * made by hand): the controller does not take them for its own, and deletes neither.
   */
  @Test
  public void namesTakenByOthersAreLeftAlone() {
    createClaim();
    mock.stopController();
    mock.getJobClient().resource(claimJob("taken")).createOr(NonDeletingOperation::update);
    var created = mock.getJobClient().withName("taken").get();
    var name = recordName(created);
    mock.getConfigMapClient()
        .resource(
            new ConfigMapBuilder()
                .withNewMetadata()
                .withName(name)
                .addToLabels("app", "other")
                .endMetadata()
                .addToData("owner", "someone else")
                .build())
        .create();
    mock.getBatchJobClient()
        .resource(
            new io.fabric8.kubernetes.api.model.batch.v1.JobBuilder()
                .withNewMetadata()
                .withName(name)
                .endMetadata()
                .withNewSpec()
                .withNewTemplate()
                .withNewSpec()
                .addNewContainer()
                .withName("other")
                .withImage("other")
                .endContainer()
                .withRestartPolicy("Never")
                .endSpec()
                .endTemplate()
                .endSpec()
                .build())
        .create();
    mock.startController(new DefaultExecutor());
    mock.assertJobSubmitted("taken", TIMEOUT);
    var job = mock.getJobClient().withName("taken").get();
    deleteJob(job);
    awaitEvent(job, "CheckpointCleanupFailed", "a Job named " + name + " exists");
    settle();
    var cm = mock.getConfigMapClient().withName(name).get();
    assertNotNull(cm);
    assertEquals("someone else", cm.getData().get("owner"));
    var other = mock.getBatchJobClient().withName(name).get();
    assertNotNull(other);
    assertEquals("other", other.getSpec().getTemplate().getSpec().getContainers().get(0).getName());
  }

  /*
   * Jobs without a claim get no record and no cleanup Job: none at all, or the controller's host
   * path (on the nodes the PEs ran on).
   */
  @Test
  public void jobsWithoutAClaimGetNone() {
    var plain = submit(JobUtils.makeJob("plain", JobUtils.parallelSab, 1));
    mock.setCheckpointPath("/var/streams/checkpoints");
    var hostPath = submit(JobUtils.makeJob("hostpath", APP, 1));
    settle();
    assertTrue(records().isEmpty());
    deleteJob(plain);
    deleteJob(hostPath);
    awaitGone(plain);
    awaitGone(hostPath);
    settle();
    assertTrue(records().isEmpty());
    assertTrue(cleanupJobs().isEmpty());
  }

  /*
   * A deleted pod, the PE launched again, a restart of the controller: the job runs, its
   * checkpoints stay.
   */
  @Test
  public void podDeletionsRelaunchesAndRestartsKeepTheCheckpoints() {
    createClaim();
    var job = submit(claimJob("keep"));
    Probe.watchUntil("Record", TIMEOUT, () -> hasRecord(job), true);
    var pe = mock.getPeClient().list().getItems().get(0);
    var launches = pe.getSpec().getLaunchCount();
    var pod = pods("keep").get(0);
    mock.getPodClient().withName(pod.getMetadata().getName()).delete();
    mock.assertPeLaunchCount(pe.getMetadata().getName(), launches + 1, TIMEOUT);
    Probe.watchUntil("Relaunched", TIMEOUT, () -> pods("keep").size(), 1);
    mock.restartController();
    mock.assertJobSubmitted("keep", TIMEOUT);
    settle();
    assertTrue(cleanupJobs().isEmpty());
    assertEquals(1, records().size());
    assertTrue(hasRecord(job));
  }

  /*
   * The job is deleted while no controller runs: the next controller deletes its checkpoints, and
   * a new job does not get its ID while they may still be there.
   */
  @Test
  public void controllerRestartAfterTheDeletionLosesNoCleanup() {
    createClaim();
    var job = submit(claimJob("restart"));
    Probe.watchUntil("Record", TIMEOUT, () -> hasRecord(job), true);
    mock.stopController();
    deleteJob(job);
    awaitGone(job);
    mock.startController(new DefaultExecutor());
    var cleanup = awaitCleanupJob(job);
    var command = cleanup.getSpec().getTemplate().getSpec().getContainers().get(0).getCommand();
    assertEquals(
        "/checkpoint/kubernetes/test/" + job.getSpec().getId(), command.get(command.size() - 1));
    /*
     * The next job's ID is past the deleted job's.
     */
    var next = submit(claimJob("next"));
    assertTrue(
        next.getSpec().getId() + " > " + job.getSpec().getId(),
        next.getSpec().getId().compareTo(job.getSpec().getId()) > 0);
    /*
     * The controller stops while the cleanup Job runs: the next one reports it.
     */
    mock.restartController();
    finish(cleanup.getMetadata().getName(), "Complete", "Completed");
    awaitEvent(job, "CheckpointsDeleted", "/checkpoint/kubernetes/test/" + job.getSpec().getId());
    Probe.watchUntil("RecordDeleted", TIMEOUT, () -> hasRecord(job), false);
    assertTrue(hasRecord(next));
    assertEquals(1, cleanupJobs().size());
  }

  /*
   * The claim is gone: there is nothing to delete, and nothing waits for it.
   */
  @Test
  public void noClaimNoCleanupJob() {
    var job = submit(claimJob("noclaim"));
    Probe.watchUntil("Record", TIMEOUT, () -> hasRecord(job), true);
    deleteJob(job);
    awaitEvent(job, "CheckpointCleanup", "the claim " + CLAIM + " of");
    Probe.watchUntil("RecordDeleted", TIMEOUT, () -> hasRecord(job), false);
    assertTrue(cleanupJobs().isEmpty());
  }

  /*
   * A pod of a job that is being terminated (here, one that no PE owns and that does not end) may
   * still write: the job's cleanup waits for it. So does the cleanup of a record whose ID is that of
   * the job (a record created or changed by hand): it waits until the job is deleted and its pods
   * are gone, as they share their checkpoint directory.
   */
  @Test
  public void cleanupsWaitForTheJobsOfTheirDirectoryAndTheirPods() {
    createClaim();
    var job = submit(claimJob("live"));
    var id = job.getSpec().getId();
    Probe.watchUntil("Record", TIMEOUT, () -> hasRecord(job), true);
    var uid = "deadbeef-0000-0000-0000-000000000000";
    var ghost = "ghost-checkpoints-deadbeef";
    mock.stopController();
    mock.getConfigMapClient()
        .resource(
            new ConfigMapBuilder()
                .withNewMetadata()
                .withName(ghost)
                .addToLabels("app", "streams")
                .addToLabels("svc", CLEANUP)
                .endMetadata()
                .addToData("job", "ghost")
                .addToData("uid", uid)
                .addToData("id", id.toString())
                .addToData("claim", CLAIM)
                .build())
        .create();
    mock.startController(new DefaultExecutor());
    settle();
    assertTrue(cleanupJobs().isEmpty());
    /*
     * A pod of the job that runs on (of a generation and PE the job does not have, so that the
     * controller leaves it alone).
     */
    var stuck =
        new PodBuilder()
            .withNewMetadata()
            .withName("live-stuck")
            .addToLabels("app", "streams")
            .addToLabels("svc", "pe")
            .addToLabels(STREAMS_JOB_LABEL_KEY, "live")
            .addToLabels("streams.ibm.com/generation", "99")
            .addToLabels("streams.ibm.com/pe", "99")
            .addToLabels("streams.ibm.com/launch-count", "1")
            .addToAnnotations("streams.ibm.com/contentId", "stuck")
            .addNewOwnerReference()
            .withApiVersion("streams.ibm.com/v1")
            .withKind("ProcessingElement")
            .withName("live-99")
            .withUid("0ddba11-0000-0000-0000-000000000000")
            .endOwnerReference()
            .endMetadata()
            .withNewSpec()
            .addNewContainer()
            .withName("pe")
            .withImage("streams-runtime")
            .endContainer()
            .endSpec()
            .build();
    mock.getPodClient().resource(stuck).create();
    Probe.watchUntil(
        "StuckPod",
        TIMEOUT,
        () ->
            mock.getPodStore().values().stream()
                .anyMatch(p -> p.getMetadata().getName().equals("live-stuck")),
        true);
    deleteJob(job);
    Probe.watchUntil(
        "JobGone", TIMEOUT, () -> mock.getJobClient().withName("live").get() == null, true);
    Probe.watchUntil(
        "PodsGone",
        TIMEOUT,
        () ->
            pods("live").stream()
                .map(p -> p.getMetadata().getName())
                .collect(Collectors.toList())
                .toString(),
        "[live-stuck]");
    settle();
    assertTrue(cleanupJobs().isEmpty());
    /*
     * Once the pod ends, both delete the directory.
     */
    mock.getPodClient().withName("live-stuck").delete();
    awaitCleanupJob(job);
    Probe.watchUntil(
        "GhostCleanup",
        TIMEOUT,
        () -> cleanupJobs().stream().anyMatch(j -> j.getMetadata().getName().equals(ghost)),
        true);
    assertEquals(2, cleanupJobs().size());
  }
}
