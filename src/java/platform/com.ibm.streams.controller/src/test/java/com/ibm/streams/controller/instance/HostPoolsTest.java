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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.instance.utils.JobUtils;
import com.ibm.streams.controller.k8s.pods.NodeAffinityMaker;
import com.ibm.streams.instance.sam.model.topology.Hostpool;
import com.ibm.streams.mock.instance.MockResource;
import io.fabric8.kubernetes.api.model.NodeAffinity;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.Rule;
import org.junit.Test;

public class HostPoolsTest {

  @Rule public MockResource mock = new MockResource();

  private final int defaultHostPool = 1;

  @Test
  public void addHostPoolsForJob() {
    String jobName = "hostpoolsTest";
    Job job = JobUtils.makeJob(jobName, "apps.hostpools.HostPools.sab", 3);
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted(jobName, 60);
    /*
     * The sab has 2 explicit hostpools, and we always also have the 1 default hostpool.
     */
    assertEquals(2 + defaultHostPool, mock.getHostPoolClient().list().getItems().size());
    assertEquals(2 + defaultHostPool, mock.getHostPoolStore().size());
    /*
     * Make sure that the pods have the affinity expressions associated with a
     * hostpool.
     */
    mock.assertPeSize(3);
    mock.assertPodSize(3);
    job = mock.getJobStore().getJobWithName(jobName).get();
    var pes = mock.getProcessingElementStore().getPesWithJob(job);
    List<String> tags =
        pes.values().stream()
            .map(
                pe ->
                    mock.getPodStore().getPodForProcessingElement(pe).get().getSpec().getAffinity())
            .filter(affinity -> affinity != null)
            .map(affinity -> affinity.getNodeAffinity())
            .filter(nodeAffinity -> nodeAffinity != null)
            .map(
                nodeAffinity ->
                    nodeAffinity
                        .getRequiredDuringSchedulingIgnoredDuringExecution()
                        .getNodeSelectorTerms())
            .flatMap(List::stream)
            .map(term -> term.getMatchExpressions())
            .flatMap(List::stream)
            .filter(exp -> exp.getKey().equals("streams.ibm.com/hostpool"))
            .map(exp -> exp.getValues())
            .flatMap(List::stream)
            .collect(Collectors.toList());

    assertTrue(tags.contains("sink_hosts"));
    assertTrue(tags.contains("source_hosts"));
    /*
     * The pods also accept nodes labelled tags.streams.ibm.com/<tag>.
     */
    List<String> tagLabels =
        pes.values().stream()
            .map(pe -> mock.getPodStore().getPodForProcessingElement(pe).get().getSpec())
            .filter(spec -> spec.getAffinity() != null)
            .map(spec -> spec.getAffinity().getNodeAffinity())
            .filter(nodeAffinity -> nodeAffinity != null)
            .flatMap(
                nodeAffinity ->
                    nodeAffinity.getRequiredDuringSchedulingIgnoredDuringExecution()
                        .getNodeSelectorTerms().stream())
            .flatMap(term -> term.getMatchExpressions().stream())
            .filter(exp -> exp.getOperator().equals("Exists"))
            .map(exp -> exp.getKey())
            .collect(Collectors.toList());
    assertTrue(tagLabels.contains("tags.streams.ibm.com/sink_hosts"));
    assertTrue(tagLabels.contains("tags.streams.ibm.com/source_hosts"));
  }

  /*
   * Whether a node with the given labels satisfies the affinity: terms are ORed, the expressions
   * of a term ANDed.
   */
  private static boolean schedulable(NodeAffinity affinity, Map<String, String> labels) {
    return affinity.getRequiredDuringSchedulingIgnoredDuringExecution().getNodeSelectorTerms()
        .stream()
        .anyMatch(
            term ->
                term.getMatchExpressions().stream()
                    .allMatch(
                        exp -> {
                          switch (exp.getOperator()) {
                            case "Exists":
                              return labels.containsKey(exp.getKey());
                            case "In":
                              return exp.getValues().contains(labels.get(exp.getKey()));
                            default:
                              throw new AssertionError("operator " + exp.getOperator());
                          }
                        }));
  }

  @Test
  public void tagsAreConjunctive() {
    var affinity = new NodeAffinityMaker().add("ib").add("blue").build();
    /*
     * Both tags, as tag labels, or one of them through the hostpool label.
     */
    assertTrue(
        schedulable(
            affinity,
            Map.of("tags.streams.ibm.com/ib", "", "tags.streams.ibm.com/blue", "true")));
    assertTrue(
        schedulable(
            affinity, Map.of("streams.ibm.com/hostpool", "ib", "tags.streams.ibm.com/blue", "")));
    assertTrue(
        schedulable(
            affinity, Map.of("streams.ibm.com/hostpool", "blue", "tags.streams.ibm.com/ib", "")));
    /*
     * One of the tags is not enough.
     */
    assertFalse(schedulable(affinity, Map.of("tags.streams.ibm.com/ib", "")));
    assertFalse(schedulable(affinity, Map.of("streams.ibm.com/hostpool", "blue")));
    assertFalse(
        schedulable(
            affinity, Map.of("streams.ibm.com/hostpool", "blue", "tags.streams.ibm.com/blue", "")));
    assertFalse(schedulable(affinity, Map.of("tags.streams.ibm.com/red", "")));
  }

  @Test
  public void singleTagMatchesBothLabels() {
    var affinity = new NodeAffinityMaker().add("ingest").build();
    assertTrue(schedulable(affinity, Map.of("tags.streams.ibm.com/ingest", "")));
    assertTrue(schedulable(affinity, Map.of("streams.ibm.com/hostpool", "ingest")));
    assertFalse(schedulable(affinity, Map.of("streams.ibm.com/hostpool", "other")));
    assertFalse(schedulable(affinity, Map.of()));
  }

  @Test
  public void tagsMustBeLabelNames() {
    assertTrue(NodeAffinityMaker.isValidTag("a"));
    assertTrue(NodeAffinityMaker.isValidTag("source_hosts"));
    assertTrue(NodeAffinityMaker.isValidTag("gpu.v100-2"));
    assertTrue(NodeAffinityMaker.isValidTag("x".repeat(63)));
    assertFalse(NodeAffinityMaker.isValidTag("x".repeat(64)));
    assertFalse(NodeAffinityMaker.isValidTag(""));
    assertFalse(NodeAffinityMaker.isValidTag("has space"));
    assertFalse(NodeAffinityMaker.isValidTag("-leading"));
    assertFalse(NodeAffinityMaker.isValidTag("trailing."));
    assertFalse(NodeAffinityMaker.isValidTag("a/b"));

    var pool = new Hostpool();
    pool.setName("ComputingPool");
    pool.getTags().add("ib");
    pool.getTags().add("not valid");
    var error =
        assertThrows(
            IllegalArgumentException.class,
            () -> NodeAffinityMaker.validateTags(Map.of(BigInteger.ZERO, pool)));
    assertTrue(error.getMessage().contains("ComputingPool"));
    assertTrue(error.getMessage().contains("'not valid'"));
    assertThrows(IllegalArgumentException.class, () -> new NodeAffinityMaker().add("not valid"));
  }
}
