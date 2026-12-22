/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance.jobs;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Optional;
import java.util.Set;
import org.junit.Test;

/*
 * The evidence that a bundle is the one a job's PEs run (JobLauncher.buildMismatch): its build ID
 * is the one of every AADL of the job.
 */
public class BuildEvidenceTest {

  private static JobLauncher.RunningBuilds running(boolean unknown, String... ids) {
    return new JobLauncher.RunningBuilds(Set.of(ids), unknown);
  }

  @Test
  public void aJobWithoutAadlsTakesAnyBundle() {
    assertFalse(JobLauncher.buildMismatch(running(false), Optional.of("b1")).isPresent());
    assertFalse(JobLauncher.buildMismatch(running(false), Optional.empty()).isPresent());
  }

  @Test
  public void theSameBuildIsEvidence() {
    assertFalse(JobLauncher.buildMismatch(running(false, "b1"), Optional.of("b1")).isPresent());
  }

  @Test
  public void anotherBuildIsNot() {
    var mismatch = JobLauncher.buildMismatch(running(false, "b1"), Optional.of("b2"));
    assertEquals(Optional.of("is build b2, the job's PEs run build b1"), mismatch);
  }

  @Test
  public void aBundleWithoutBuildIdIsNot() {
    assertTrue(JobLauncher.buildMismatch(running(false, "b1"), Optional.empty()).isPresent());
  }

  @Test
  public void pesOfTwoBuildsVouchForNeither() {
    assertTrue(
        JobLauncher.buildMismatch(running(false, "b1", "b2"), Optional.of("b1")).isPresent());
  }

  @Test
  public void anAadlWithoutBuildIdGivesNoEvidence() {
    var mismatch = JobLauncher.buildMismatch(running(true), Optional.of("b1"));
    assertEquals(
        Optional.of("cannot be checked: an AADL of the job's PEs has no build ID"), mismatch);
    assertTrue(JobLauncher.buildMismatch(running(true, "b1"), Optional.of("b1")).isPresent());
  }

  @Test
  public void aadlBuildId() {
    assertEquals(
        Optional.of("abc"),
        JobLauncher.aadlBuildId("<splApplication name=\"a\" buildId=\"abc\" x=\"1\"/>"));
    assertEquals(Optional.empty(), JobLauncher.aadlBuildId("<splApplication buildId=\"\"/>"));
    assertEquals(Optional.empty(), JobLauncher.aadlBuildId("<splApplication name=\"a\"/>"));
  }
}
