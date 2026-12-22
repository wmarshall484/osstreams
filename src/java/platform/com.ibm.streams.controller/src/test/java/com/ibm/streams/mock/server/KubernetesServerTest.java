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

package com.ibm.streams.mock.server;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_GENERATION_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_SVC_LABEL_KEY;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.ibm.streams.controller.crds.pes.ProcessingElement;
import com.ibm.streams.controller.crds.prs.ParallelRegion;
import com.ibm.streams.controller.crds.prs.ParallelRegionStatus;
import com.ibm.streams.controller.instance.utils.JobUtils;
import com.ibm.streams.controller.instance.utils.ParallelRegionUtils;
import com.ibm.streams.controller.utils.ObjectUtils;
import com.ibm.streams.mock.instance.MockResource;
import io.fabric8.kubernetes.api.model.autoscaling.v1.ScaleBuilder;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import java.math.BigInteger;
import org.junit.Rule;
import org.junit.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class KubernetesServerTest {

  private static final int DELAY_IN_SEC = 60;
  private static final Logger LOGGER = LoggerFactory.getLogger(KubernetesServerTest.class);

  @Rule public MockResource mock = new MockResource();

  @Test
  public void newServerAndClientListPods() {
    assertEquals(0, mock.getPodClient().list().getItems().size());
  }

  @Test
  public void labelPatch() {
    /*
     * Create the new job.
     */
    var job = JobUtils.makeJob("job", JobUtils.parallelSab, 1);
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted("job", DELAY_IN_SEC);
    mock.assertPeSize(1);
    mock.assertPodSize(1);
    /*
     * Get the one PE for the job.
     */
    var pe = mock.getPeClient().withName("job-0").get();
    assertNotNull(pe);
    assertTrue(pe.getMetadata().getLabels().containsKey(STREAMS_GENERATION_LABEL_KEY));
    /*
     * Patch the SVC label.
     */
    var opt = ObjectUtils.deepCopy(pe, ProcessingElement.class);
    assertTrue(opt.isPresent());
    opt.ifPresent(
        cp -> {
          cp.setSpec(null);
          cp.getMetadata().getLabels().put(STREAMS_GENERATION_LABEL_KEY, "1");
          mock.getPeClient().withName("job-0").patch(cp);
        });
    /*
     * Check if the resource has been correctly updated.
     */
    pe = mock.getPeClient().withName("job-0").get();
    assertNotNull(pe);
    assertEquals("1", pe.getMetadata().getLabels().get(STREAMS_GENERATION_LABEL_KEY));
  }

  @Test
  public void labelRemoval() {
    /*
     * Create the new job.
     */
    var job = JobUtils.makeJob("job", JobUtils.parallelSab, 1);
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted("job", DELAY_IN_SEC);
    mock.assertPeSize(1);
    mock.assertPodSize(1);
    /*
     * Get the one PE for the job.
     */
    var pe = mock.getPeClient().withName("job-0").get();
    assertNotNull(pe);
    assertTrue(pe.getMetadata().getLabels().containsKey(STREAMS_SVC_LABEL_KEY));
    /*
     * Remove the SVC label.
     */
    var opt = ObjectUtils.deepCopy(pe, ProcessingElement.class);
    assertTrue(opt.isPresent());
    opt.ifPresent(
        cp -> {
          cp.getMetadata().getLabels().remove(STREAMS_SVC_LABEL_KEY);
          mock.getPeClient().resource(cp).createOr(NonDeletingOperation::update);
        });
    /*
     * Check if the resource has been correctly updated.
     */
    pe = mock.getPeClient().withName("job-0").get();
    assertNotNull(pe);
    assertFalse(pe.getMetadata().getLabels().containsKey(STREAMS_SVC_LABEL_KEY));
  }

  private static ParallelRegionStatus status(int width, String selector) {
    var status = new ParallelRegionStatus();
    status.setWidth(BigInteger.valueOf(width));
    status.setSelector(selector);
    return status;
  }

  /*
   * The CRD of ParallelRegion declares the status and scale subresources: the server serves them
   * as an API server does.
   */
  @Test
  public void statusAndScaleSubresources() {
    var job = JobUtils.makeJob("job", JobUtils.parallelSab, 1);
    job.getSpec().setGenerationId(BigInteger.ZERO);
    var pr = ParallelRegionUtils.makeParallelRegion(job, "job-0", "Region", BigInteger.TWO);
    pr.setStatus(status(5, "a=b"));
    var client = mock.getParallelRegionClient();
    client.resource(pr).create();
    /*
     * Created without its status, as generation 1.
     */
    ParallelRegion got = client.withName("job-0").get();
    assertNull(got.getStatus());
    assertEquals(Long.valueOf(1), got.getMetadata().getGeneration());
    /*
     * A write of the status changes nothing else.
     */
    got.setStatus(status(2, "a=b"));
    got.getSpec().setWidth(BigInteger.valueOf(9));
    client.resource(got).updateStatus();
    got = client.withName("job-0").get();
    assertEquals(BigInteger.TWO, got.getStatus().getWidth());
    assertEquals(BigInteger.TWO, got.getSpec().getWidth());
    assertEquals(Long.valueOf(1), got.getMetadata().getGeneration());
    /*
     * A write of the resource keeps its status; a change of its spec is a new generation, a change
     * of its metadata is not.
     */
    got.getSpec().setWidth(BigInteger.valueOf(3));
    got.setStatus(null);
    client.resource(got).update();
    got = client.withName("job-0").get();
    assertEquals(BigInteger.valueOf(3), got.getSpec().getWidth());
    assertEquals(BigInteger.TWO, got.getStatus().getWidth());
    assertEquals(Long.valueOf(2), got.getMetadata().getGeneration());
    got.getMetadata().getLabels().put("test", "label");
    client.resource(got).update();
    got = client.withName("job-0").get();
    assertEquals("label", got.getMetadata().getLabels().get("test"));
    assertEquals(Long.valueOf(2), got.getMetadata().getGeneration());
    /*
     * The scale subresource: spec.width and status.width, status.selector.
     */
    var scale = client.withName("job-0").scale();
    assertEquals(Integer.valueOf(3), scale.getSpec().getReplicas());
    assertEquals(Integer.valueOf(2), scale.getStatus().getReplicas());
    assertEquals("a=b", scale.getStatus().getSelector());
    client
        .withName("job-0")
        .scale(new ScaleBuilder(scale).editSpec().withReplicas(4).endSpec().build());
    got = client.withName("job-0").get();
    assertEquals(BigInteger.valueOf(4), got.getSpec().getWidth());
    assertEquals(BigInteger.TWO, got.getStatus().getWidth());
    assertEquals(Long.valueOf(3), got.getMetadata().getGeneration());
  }
}
