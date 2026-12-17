/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.k8s.pods.pes;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.crds.jobs.JobSpec;
import com.ibm.streams.controller.crds.pes.ProcessingElement;
import com.ibm.streams.controller.crds.pes.ProcessingElementSpec;
import com.ibm.streams.mock.MockEnvironment;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceRequirements;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.Test;

/**
 * The heap allocator of the PEs (the chart's processingElements.allocator, STREAMS_PE_ALLOCATOR of
 * the controller): the PE container gets it as STREAMS_ALLOCATOR, which its bootstrap passes to
 * streams-allocator; without, nothing, and the image's default applies.
 */
public class PodSpecBuilderAllocatorTest {

  private static Map<String, EnvVar> peEnvironment(MockEnvironment env) {
    var job = new Job();
    job.setMetadata(
        new ObjectMetaBuilder()
            .withName("app")
            .withNamespace("streams")
            .withUid("6c0f9a8e-1b2d-4e3f-8a9b-0c1d2e3f4a5b")
            .withAnnotations(new HashMap<>())
            .build());
    var jobSpec = new JobSpec();
    jobSpec.getBundle().setName("app.sab");
    job.setSpec(jobSpec);
    var pe = new ProcessingElement();
    pe.setMetadata(
        new ObjectMetaBuilder()
            .withName("app-0")
            .withNamespace("streams")
            .withLabels(new HashMap<>(Map.of(STREAMS_JOB_LABEL_KEY, "app")))
            .build());
    var spec = new ProcessingElementSpec();
    spec.setId(BigInteger.ZERO);
    spec.setLaunchCount(1);
    spec.setBundleName("app.sab");
    spec.setResources(
        new ResourceRequirements(
            List.of(), Map.of("memory", new Quantity("1Gi")), Map.of("cpu", new Quantity("1"))));
    pe.setSpec(spec);
    var cm = new ConfigMapBuilder().withNewMetadata().withName("app-0").endMetadata().build();
    var pod = new PodSpecBuilder(null, job, pe, cm, null, env).build();
    return pod.getContainers().get(0).getEnv().stream()
        .collect(Collectors.toMap(EnvVar::getName, e -> e));
  }

  @Test
  public void allocatorOfTheChart() {
    for (var allocator : List.of("mimalloc", "glibc")) {
      var env = new MockEnvironment("/tmp/");
      env.setPeAllocator(allocator);
      assertEquals(allocator, peEnvironment(env).get(PodSpecBuilder.ALLOCATOR_ENV).getValue());
    }
  }

  @Test
  public void noAllocatorWithoutOne() {
    assertFalse(
        peEnvironment(new MockEnvironment("/tmp/")).containsKey(PodSpecBuilder.ALLOCATOR_ENV));
  }
}
