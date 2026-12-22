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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.ibm.streams.controller.crds.jobs.EJobSubmissionStatus;
import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.crds.prs.ParallelRegion;
import com.ibm.streams.controller.crds.prs.ParallelRegionStatus;
import com.ibm.streams.controller.instance.utils.JobUtils;
import com.ibm.streams.controller.instance.utils.ParallelRegionUtils;
import com.ibm.streams.mock.instance.MockResource;
import com.ibm.streams.utils.Probe;
import io.fabric8.kubernetes.api.model.autoscaling.v1.ScaleBuilder;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.Rule;
import org.junit.Test;

/*
 * Width changes of parallel regions as Kubernetes users and autoscalers make them: spec.width
 * edited or set through the scale subresource, the status the controller reports, width changes
 * asked for while the job is being submitted, and the ones it refuses.
 */
public class ParallelRegionScalingTest {

  static final int TIMEOUT = 120;
  static final String R1 = "Result.Region1";
  static final String R2 = "Result.Region2";
  static final String R3 = "Result.Region3";
  /*
   * The source and the sink of apps.parallel.Parallel: with legacy fusion, every operator and
   * every channel has its own PE.
   */
  static final int OTHER_PES = 2;

  @Rule public MockResource mock = new MockResource();

  private static Map<String, BigInteger> widths(int r1, int r2, int r3) {
    var widths = new HashMap<String, BigInteger>();
    widths.put(R1, BigInteger.valueOf(r1));
    widths.put(R2, BigInteger.valueOf(r2));
    widths.put(R3, BigInteger.valueOf(r3));
    return widths;
  }

  private void submitLegacy(String jobName, int r1, int r2, int r3) {
    Job job = JobUtils.makeJobLegacy(jobName, JobUtils.parallelSab, widths(r1, r2, r3));
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted(jobName, BigInteger.ZERO, TIMEOUT);
    mock.assertParallelRegionSize(3);
  }

  private Optional<ParallelRegion> region(String jobName, String alias) {
    return mock.getParallelRegionStore().getParallelRegionWithAlias(jobName, alias);
  }

  private Optional<ParallelRegionStatus> status(String jobName, String alias) {
    return region(jobName, alias).map(ParallelRegion::getStatus);
  }

  private void assertStatusWidth(String jobName, String alias, int width) {
    Probe.watchUntil(
        "StatusWidth",
        TIMEOUT,
        () ->
            status(jobName, alias)
                .map(ParallelRegionStatus::getWidth)
                .map(BigInteger::intValue)
                .orElse(-1),
        width);
  }

  private void assertStatusMessage(String jobName, String alias, String part) {
    Probe.watchUntil(
        "StatusMessage",
        TIMEOUT,
        () ->
            status(jobName, alias)
                .map(ParallelRegionStatus::getMessage)
                .map(m -> m.contains(part))
                .orElse(false),
        true);
  }

  /*
   * Ask for a width the way kubectl edit or patch does: a patch of spec.width.
   */
  private void setWidth(String jobName, String alias, int width) {
    var name = region(jobName, alias).get().getMetadata().getName();
    mock.getParallelRegionClient()
        .withName(name)
        .edit(
            pr -> {
              pr.getSpec().setWidth(BigInteger.valueOf(width));
              return pr;
            });
  }

  private BigInteger jobGeneration(String jobName) {
    return mock.getJobStore().getJobWithName(jobName).get().getSpec().getGenerationId();
  }

  /*
   * The PE IDs of a selector "... streams.ibm.com/pe in (1,2,3)".
   */
  private static Set<BigInteger> selectedPes(String selector) {
    var start = selector.indexOf("streams.ibm.com/pe in (");
    assertTrue(selector, start >= 0);
    var list = selector.substring(selector.indexOf('(', start) + 1, selector.indexOf(')', start));
    return Arrays.stream(list.split(","))
        .map(String::trim)
        .map(BigInteger::new)
        .collect(Collectors.toCollection(TreeSet::new));
  }

  /*
   * The selector of a parallel region selects the PEs of its channels: one per channel with
   * legacy fusion, each running a replica of the region's operator.
   */
  private void assertSelectorSelectsChannels(String jobName, String alias, int width) {
    var selector = status(jobName, alias).map(ParallelRegionStatus::getSelector).orElse(null);
    assertNotNull(selector);
    assertTrue(
        selector, selector.startsWith("app=streams,svc=pe,streams.ibm.com/job=" + jobName + ","));
    var pes = selectedPes(selector);
    assertEquals(width, pes.size());
    for (var id : pes) {
      var pe = mock.getProcessingElementStore().getPeWithName(jobName + "-" + id);
      assertTrue("PE " + id, pe.isPresent());
      assertTrue(
          "PE " + id + " runs " + pe.get().getSpec().getOperators(),
          pe.get().getSpec().getOperators().stream().allMatch(op -> op.startsWith(alias)));
    }
  }

  @Test
  public void statusReportsWidthAndSelector() {
    final String jobName = "status";
    submitLegacy(jobName, 2, 3, 1);
    assertStatusWidth(jobName, R1, 2);
    assertStatusWidth(jobName, R2, 3);
    assertStatusWidth(jobName, R3, 1);
    assertSelectorSelectsChannels(jobName, R1, 2);
    assertSelectorSelectsChannels(jobName, R2, 3);
    assertSelectorSelectsChannels(jobName, R3, 1);
    /*
     * The status answers the first generation of the spec.
     */
    var pr = region(jobName, R2).get();
    assertEquals(Long.valueOf(1), pr.getMetadata().getGeneration());
    assertEquals(Long.valueOf(1), pr.getStatus().getObservedGeneration());
    assertNull(pr.getStatus().getMessage());
  }

  @Test
  public void scaleSubresourceChangesWidth() {
    final String jobName = "scale";
    submitLegacy(jobName, 2, 1, 1);
    assertStatusWidth(jobName, R1, 2);
    var name = region(jobName, R1).get().getMetadata().getName();
    var resource = mock.getParallelRegionClient().withName(name);
    /*
     * What `kubectl get --subresource=scale` and autoscalers read.
     */
    var scale = resource.scale();
    assertEquals(Integer.valueOf(2), scale.getSpec().getReplicas());
    assertEquals(Integer.valueOf(2), scale.getStatus().getReplicas());
    assertEquals(2, selectedPes(scale.getStatus().getSelector()).size());
    /*
     * What `kubectl scale --replicas=4` and autoscalers write.
     */
    resource.scale(new ScaleBuilder(scale).editSpec().withReplicas(4).endSpec().build());
    mock.assertJobSubmitted(jobName, BigInteger.ONE, TIMEOUT);
    assertStatusWidth(jobName, R1, 4);
    mock.assertParallelRegionWidth(jobName, R1, 4);
    mock.assertPeSize(4 + 1 + 1 + OTHER_PES);
    mock.assertPodSize(4 + 1 + 1 + OTHER_PES);
    scale = resource.scale();
    assertEquals(Integer.valueOf(4), scale.getSpec().getReplicas());
    assertEquals(Integer.valueOf(4), scale.getStatus().getReplicas());
    assertSelectorSelectsChannels(jobName, R1, 4);
    var pr = region(jobName, R1).get();
    assertEquals(Long.valueOf(2), pr.getMetadata().getGeneration());
    assertEquals(Long.valueOf(2), pr.getStatus().getObservedGeneration());
    /*
     * The other regions kept their width.
     */
    assertStatusWidth(jobName, R2, 1);
    assertStatusWidth(jobName, R3, 1);
  }

  @Test
  public void widthsAskedDuringAWidthChangeWaitForIt() throws InterruptedException {
    final String jobName = "successive";
    submitLegacy(jobName, 2, 1, 1);
    assertStatusWidth(jobName, R1, 2);
    /*
     * Two widths in a row, as an autoscaler may ask for them: the second one waits until the job
     * is submitted with the first, then the job is submitted with it.
     */
    setWidth(jobName, R1, 3);
    setWidth(jobName, R1, 5);
    mock.assertJobSubmitted(jobName, BigInteger.TWO, TIMEOUT);
    assertStatusWidth(jobName, R1, 5);
    mock.assertPeSize(5 + 1 + 1 + OTHER_PES);
    mock.assertPodSize(5 + 1 + 1 + OTHER_PES);
    assertSelectorSelectsChannels(jobName, R1, 5);
    TimeUnit.SECONDS.sleep(3);
    assertEquals(BigInteger.TWO, jobGeneration(jobName));
    /*
     * The job state machine still runs: another width change completes.
     */
    setWidth(jobName, R1, 1);
    mock.assertJobSubmitted(jobName, BigInteger.valueOf(3), TIMEOUT);
    assertStatusWidth(jobName, R1, 1);
    mock.assertPeSize(1 + 1 + 1 + OTHER_PES);
    mock.assertPodSize(1 + 1 + 1 + OTHER_PES);
  }

  @Test
  public void widthAskedDuringSubmissionIsApplied() {
    final String jobName = "early";
    Job job = JobUtils.makeJobLegacy(jobName, JobUtils.parallelSab, widths(1, 1, 1));
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    /*
     * Ask for a width as soon as the parallel region exists, before or while the job is being
     * submitted.
     */
    Probe.watchUntil("RegionExists", TIMEOUT, () -> region(jobName, R2).isPresent(), true);
    setWidth(jobName, R2, 3);
    mock.assertJobSubmitted(jobName, BigInteger.ONE, TIMEOUT);
    assertStatusWidth(jobName, R2, 3);
    mock.assertPeSize(1 + 3 + 1 + OTHER_PES);
    mock.assertPodSize(1 + 3 + 1 + OTHER_PES);
    assertEquals(
        EJobSubmissionStatus.Submitted,
        mock.getJobStore().getJobWithName(jobName).get().getSpec().getStatus());
  }

  @Test
  public void invalidWidthIsRefused() {
    final String jobName = "invalid";
    submitLegacy(jobName, 2, 1, 1);
    assertStatusWidth(jobName, R1, 2);
    /*
     * The CRD's schema refuses it on an API server; the controller refuses it too.
     */
    setWidth(jobName, R1, 0);
    assertStatusMessage(jobName, R1, "the minimum is 1");
    assertEquals(BigInteger.ZERO, jobGeneration(jobName));
    assertStatusWidth(jobName, R1, 2);
    mock.assertPeSize(2 + 1 + 1 + OTHER_PES);
    /*
     * The next valid width is applied.
     */
    setWidth(jobName, R1, 3);
    mock.assertJobSubmitted(jobName, BigInteger.ONE, TIMEOUT);
    assertStatusWidth(jobName, R1, 3);
    Probe.watchUntil(
        "MessageCleared",
        TIMEOUT,
        () -> status(jobName, R1).map(ParallelRegionStatus::getMessage).isEmpty(),
        true);
    mock.assertPeSize(3 + 1 + 1 + OTHER_PES);
  }

  @Test
  public void widthOfJobWithConsistentRegionsDoesNotChange() {
    final String jobName = "consistent";
    Job job =
        JobUtils.withCheckpointVolumeClaim(
            JobUtils.makeJob(jobName, "apps.consistent.ConsistentRegion.sab", 1), "checkpoints");
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted(jobName, BigInteger.ZERO, 600);
    /*
     * The application has no parallel region: add one for the test.
     */
    job = mock.getJobStore().getJobWithName(jobName).get();
    var pr = ParallelRegionUtils.makeParallelRegion(job, jobName + "-0", "Fake", BigInteger.ONE);
    mock.getParallelRegionClient().resource(pr).create();
    Probe.watchUntil("RegionExists", TIMEOUT, () -> region(jobName, "Fake").isPresent(), true);
    setWidth(jobName, "Fake", 2);
    assertStatusMessage(jobName, "Fake", "consistent regions");
    assertEquals(BigInteger.ZERO, jobGeneration(jobName));
    assertEquals(
        EJobSubmissionStatus.Submitted,
        mock.getJobStore().getJobWithName(jobName).get().getSpec().getStatus());
  }

  @Test
  public void deletedParallelRegionIsRestoredWithItsStatus() {
    final String jobName = "restore";
    submitLegacy(jobName, 2, 1, 1);
    assertStatusWidth(jobName, R1, 2);
    var deleted = region(jobName, R1).get();
    mock.getParallelRegionClient().resource(deleted).delete();
    Probe.watchUntil(
        "Restored",
        TIMEOUT,
        () ->
            region(jobName, R1)
                .map(pr -> !pr.getMetadata().getUid().equals(deleted.getMetadata().getUid()))
                .orElse(false),
        true);
    assertStatusWidth(jobName, R1, 2);
    mock.assertParallelRegionWidth(jobName, R1, 2);
    assertEquals(deleted.getStatus().getSelector(), status(jobName, R1).get().getSelector());
  }
}
