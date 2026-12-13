/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance.jobs;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.ibm.streams.controller.crds.pes.CheckpointDataStoreSpec;
import com.ibm.streams.controller.crds.pes.FilesystemDataStoreSpec;
import com.ibm.streams.controller.crds.pes.RedisDataStoreSpec;
import com.ibm.streams.controller.instance.utils.JobUtils;
import com.ibm.streams.mock.MockEnvironment;
import com.ibm.streams.mock.MockResourceBase;
import io.fabric8.kubernetes.api.model.ConfigMap;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import org.junit.Test;

/*
 * The directory a checkpoint cleanup deletes is computed from the namespace and the job ID only,
 * and every part is checked: no record can name the root of the store or a directory outside the
 * job's.
 */
public class CheckpointRecordTest {

  private static final String UID = "0123abcd-4567-89ef-0123-456789abcdef";

  private static CheckpointRecord record(String subPath) {
    return new CheckpointRecord(
        "streams", "my-job", UID, BigInteger.valueOf(7), "claim", subPath, null);
  }

  @Test
  public void directoryOfAJob() {
    assertEquals(
        "/checkpoint/kubernetes/streams/0", CheckpointRecord.directory("streams", BigInteger.ZERO));
    assertEquals(
        "/checkpoint/kubernetes/a-b/12345678901234567890",
        CheckpointRecord.directory("a-b", new BigInteger("12345678901234567890")));
  }

  @Test
  public void directoryRefusesAnythingElse() {
    for (var ns : new String[] {null, "", ".", "..", "a/b", "../x", "A", "-a", "a.b", "a\0b"}) {
      assertThrows(
          "namespace " + ns,
          IllegalArgumentException.class,
          () -> CheckpointRecord.directory(ns, BigInteger.ONE));
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> CheckpointRecord.directory("x".repeat(64), BigInteger.ONE));
    assertThrows(IllegalArgumentException.class, () -> CheckpointRecord.directory("ns", null));
    assertThrows(
        IllegalArgumentException.class,
        () -> CheckpointRecord.directory("ns", BigInteger.valueOf(-1)));
  }

  @Test
  public void subPathAsKubernetesChecksIt() {
    assertNull(CheckpointRecord.checkSubPath(null));
    assertNull(CheckpointRecord.checkSubPath(""));
    assertEquals("a/b", CheckpointRecord.checkSubPath("a/b"));
    assertEquals("a/..b", CheckpointRecord.checkSubPath("a/..b"));
    for (var p : new String[] {"..", "../x", "a/../b", "a/..", "/abs", "a\\b", "a\0b"}) {
      assertThrows(
          "sub-path " + p, IllegalArgumentException.class, () -> CheckpointRecord.checkSubPath(p));
    }
  }

  @Test
  public void namesAreJobNames() {
    assertEquals("my-job-checkpoints-0123abcd", CheckpointRecord.name("my-job", UID));
    var name = CheckpointRecord.name("j".repeat(100), UID);
    assertTrue(name, name.length() <= 63);
    assertTrue(name, name.endsWith("-checkpoints-0123abcd"));
    assertEquals("a-b-checkpoints-0123abcd", CheckpointRecord.name("a.b", UID));
    assertEquals("job-checkpoints-0123abcd", CheckpointRecord.name("...", UID));
  }

  @Test
  public void recordOfAJobWithAClaim() {
    var job =
        JobUtils.withCheckpointVolumeClaim(
            JobUtils.makeJob("cr", "apps.consistent.ConsistentRegion.sab", 1), "store");
    job.getMetadata().setUid(UID);
    assertTrue(CheckpointRecord.of(job, "streams").isEmpty()); // no ID yet
    job.getSpec().setId(BigInteger.valueOf(3));
    job.getSpec().setImagePullSecret("pull");
    job.getSpec()
        .getProcessingElement()
        .getCheckpointDataStore()
        .getFileSystem()
        .getVolumeClaim()
        .setSubPath("sub");
    var record = CheckpointRecord.of(job, "streams").orElseThrow();
    assertEquals("cr-checkpoints-0123abcd", record.getName());
    assertEquals("/checkpoint/kubernetes/streams/3", record.getDirectory());
    assertEquals("store", record.getClaim());
    assertEquals("sub", record.getSubPath());
    assertEquals("pull", record.getImagePullSecret());
    /*
     * Read back from its config map.
     */
    var back = CheckpointRecord.fromConfigMap(record.toConfigMap(), "streams");
    assertEquals(record.getName(), back.getName());
    assertEquals(record.getDirectory(), back.getDirectory());
    assertEquals(record.getJobUid(), back.getJobUid());
    assertEquals("sub", back.getSubPath());
    assertEquals("pull", back.getImagePullSecret());
  }

  @Test
  public void noRecordWithoutAClaim() {
    var job = JobUtils.makeJob("cr", "apps.consistent.ConsistentRegion.sab", 1);
    job.getMetadata().setUid(UID);
    job.getSpec().setId(BigInteger.ONE);
    assertTrue(CheckpointRecord.of(job, "streams").isEmpty());
    var hostPath = new CheckpointDataStoreSpec();
    hostPath.setFileSystem(new FilesystemDataStoreSpec());
    job.getSpec().getProcessingElement().setCheckpointDataStore(hostPath);
    assertTrue(CheckpointRecord.of(job, "streams").isEmpty());
    var redis = new CheckpointDataStoreSpec();
    redis.setRedis(new RedisDataStoreSpec());
    job.getSpec().getProcessingElement().setCheckpointDataStore(redis);
    assertTrue(CheckpointRecord.of(job, "streams").isEmpty());
  }

  /*
   * A record changed by hand cannot name another directory: the directory is computed again from
   * the namespace of the controller and a job ID that must be a number.
   */
  @Test
  public void changedRecordsAreRefused() {
    var cm = record(null).toConfigMap();
    var tampered =
        List.of(
            CheckpointRecord.ID_KEY + "=../7",
            CheckpointRecord.ID_KEY + "=7/..",
            CheckpointRecord.ID_KEY + "=-7",
            CheckpointRecord.ID_KEY + "=",
            CheckpointRecord.ID_KEY + "=7 ",
            CheckpointRecord.CLAIM_KEY + "=../claim",
            CheckpointRecord.SUB_PATH_KEY + "=../..",
            CheckpointRecord.UID_KEY + "=../../x",
            CheckpointRecord.JOB_KEY + "=");
    for (var change : tampered) {
      var kv = change.split("=", 2);
      var copy = new ConfigMap();
      copy.setMetadata(cm.getMetadata());
      copy.setData(new HashMap<>(cm.getData()));
      copy.getData().put(kv[0], kv[1]);
      assertThrows(
          change,
          IllegalArgumentException.class,
          () -> CheckpointRecord.fromConfigMap(copy, "streams"));
    }
    /*
     * The directory in the data is informational: the record's is computed.
     */
    var copy = new ConfigMap();
    copy.setMetadata(cm.getMetadata());
    copy.setData(new HashMap<>(cm.getData()));
    copy.getData().put(CheckpointRecord.DIRECTORY_KEY, "/checkpoint");
    assertEquals(
        "/checkpoint/kubernetes/other/7",
        CheckpointRecord.fromConfigMap(copy, "other").getDirectory());
    /*
     * A record named for another job.
     */
    var renamed = record(null).toConfigMap();
    renamed.getMetadata().setName("other-checkpoints-0123abcd");
    assertThrows(
        IllegalArgumentException.class, () -> CheckpointRecord.fromConfigMap(renamed, "streams"));
  }

  /*
   * The cleanup Job: the claim mounted as the PEs mount it, the restricted pod security of the PEs,
   * a read-only root file system, no service account token, bounded retries and time.
   */
  @Test
  public void cleanupJob() {
    var env = new MockEnvironment(MockResourceBase.APPS_PATH);
    var job = record("streams").toJob(env);
    assertEquals("my-job-checkpoints-0123abcd", job.getMetadata().getName());
    assertEquals("checkpoint-cleanup", job.getMetadata().getLabels().get("svc"));
    assertEquals("7", job.getMetadata().getLabels().get("streams.ibm.com/job-id"));
    assertEquals(UID, job.getMetadata().getLabels().get("streams.ibm.com/job-uid"));
    assertFalse(job.getMetadata().getLabels().containsKey("streams.ibm.com/job"));
    var spec = job.getSpec();
    assertEquals(Integer.valueOf(CheckpointRecord.BACKOFF_LIMIT), spec.getBackoffLimit());
    assertEquals(
        Long.valueOf(CheckpointRecord.ACTIVE_DEADLINE_SECONDS), spec.getActiveDeadlineSeconds());
    assertEquals(
        Integer.valueOf(CheckpointRecord.TTL_SECONDS_AFTER_FINISHED),
        spec.getTtlSecondsAfterFinished());
    assertNull(spec.getSuspend());
    /*
     * Its pod is none of the job's: what selects the job's pods by its name does not select it.
     */
    var podLabels = spec.getTemplate().getMetadata().getLabels();
    assertEquals("checkpoint-cleanup", podLabels.get("svc"));
    assertFalse(podLabels.containsKey("streams.ibm.com/job"));
    var pod = spec.getTemplate().getSpec();
    assertEquals("Never", pod.getRestartPolicy());
    assertEquals(Boolean.FALSE, pod.getAutomountServiceAccountToken());
    assertEquals(Boolean.TRUE, pod.getSecurityContext().getRunAsNonRoot());
    assertEquals(Long.valueOf(2098), pod.getSecurityContext().getRunAsUser());
    assertEquals("RuntimeDefault", pod.getSecurityContext().getSeccompProfile().getType());
    assertEquals(1, pod.getVolumes().size());
    assertEquals("claim", pod.getVolumes().get(0).getPersistentVolumeClaim().getClaimName());
    assertEquals(1, pod.getContainers().size());
    var c = pod.getContainers().get(0);
    assertEquals(env.getRuntimeImage(env.getBuildType()), c.getImage());
    assertEquals(Boolean.FALSE, c.getSecurityContext().getAllowPrivilegeEscalation());
    assertEquals(List.of("ALL"), c.getSecurityContext().getCapabilities().getDrop());
    assertEquals(Boolean.TRUE, c.getSecurityContext().getReadOnlyRootFilesystem());
    assertEquals(1, c.getVolumeMounts().size());
    assertEquals("/checkpoint", c.getVolumeMounts().get(0).getMountPath());
    assertEquals("streams", c.getVolumeMounts().get(0).getSubPath());
    var command = c.getCommand();
    assertEquals("/bin/sh", command.get(0));
    assertEquals("/checkpoint/kubernetes/streams/7", command.get(command.size() - 1));
    /*
     * The directory is an argument of the script, not part of it.
     */
    assertTrue(command.get(2), command.get(2).contains("rm -rf -- \"$dir\""));
    assertFalse(command.get(2), command.get(2).contains("/checkpoint/"));
  }
}
