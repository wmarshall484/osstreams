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

package com.ibm.streams.controller.crds.prs;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_GENERATION_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;

import com.ibm.streams.controller.crds.jobs.JobStore;
import com.ibm.streams.controller.events.GenericEventQueueConsumer;
import com.ibm.streams.controller.k8s.utils.ResourceUtils;
import com.ibm.streams.controller.k8s.utils.TimeUtils;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.io.IOException;
import java.math.BigInteger;
import java.time.Instant;
import java.util.HashMap;
import java.util.Objects;
import org.microbean.kubernetes.controller.AbstractEvent;
import org.microbean.kubernetes.controller.Controller;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ParallelRegionController extends GenericEventQueueConsumer<ParallelRegion> {

  private static final Logger LOGGER = LoggerFactory.getLogger(ParallelRegionController.class);

  private final Instant creationTime;
  private final JobStore jobStore;
  private final ParallelRegionFactory prFactory;
  private final ParallelRegionReconciler reconciler;
  private final Controller<ParallelRegion> controller;

  public ParallelRegionController(
      Instant creationTime,
      KubernetesClient client,
      JobStore jobStore,
      ParallelRegionStore prStore,
      ParallelRegionFactory prFactory,
      ParallelRegionReconciler reconciler,
      String ns) {
    /*
     * Super constructor.
     */
    super(prStore);

    this.creationTime = creationTime;
    this.jobStore = jobStore;
    this.prFactory = prFactory;
    this.reconciler = reconciler;
    /*
     * Create the controller.
     */
    controller =
        new Controller<>(
            client.resources(ParallelRegion.class, ParallelRegionList.class).inNamespace(ns), this);
  }

  @Override
  public void onAddition(AbstractEvent<? extends ParallelRegion> event) {
    var pr = event.getResource();
    /*
     * A parallel region from before our creation: a width may have been asked for while no
     * controller ran.
     */
    if (TimeUtils.happenedBefore(pr, this.creationTime)) {
      var jobName = pr.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY);
      if (jobName != null) {
        reconciler.reconcileLater(jobName);
      }
      return;
    }
    /*
     * Print some information.
     */
    LOGGER.debug("ADD {}", pr.getMetadata().getName());
  }

  @Override
  public void onModification(AbstractEvent<? extends ParallelRegion> event) {
    /*
     * Get the resources.
     */
    var curr = event.getResource();
    var prior = event.getPriorResource();
    /*
     * Ignore events if there is no width change.
     */
    if (Objects.equals(curr.getSpec().getWidth(), prior.getSpec().getWidth())) {
      return;
    }
    LOGGER.info(
        "Width of {} ({}) set to {}, was {}",
        curr.getMetadata().getName(),
        curr.getSpec().getAlias(),
        curr.getSpec().getWidth(),
        prior.getSpec().getWidth());
    /*
     * Apply it, now or once the job is submitted.
     */
    var jobName = curr.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY);
    var priorWidths = new HashMap<String, BigInteger>();
    if (prior.getSpec().getWidth() != null) {
      priorWidths.put(prior.getSpec().getAlias(), prior.getSpec().getWidth());
    }
    reconciler.reconcile(jobName, priorWidths);
  }

  @Override
  public void onDeletion(AbstractEvent<? extends ParallelRegion> event) {
    /*
     * Grab the resource.
     */
    var pr = event.getResource();
    /*
     * Log the event.
     */
    var name = pr.getMetadata().getName();
    LOGGER.debug("DEL: {})", name);
    /*
     * Check if the job is present.
     */
    var jobName = pr.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY);
    var jobGenerationId = pr.getMetadata().getLabels().get(STREAMS_GENERATION_LABEL_KEY);
    var job = jobStore.getJobWithNameAndGenerationId(jobName, jobGenerationId);
    if (!job.isPresent()) {
      LOGGER.debug("Job ({}, {}) for ParallelRegion {} not found", jobName, jobGenerationId, name);
      return;
    }
    /*
     * Reload the parallel region if necessary.
     */
    if (ResourceUtils.resourceIsBeingGarbageCollected(job.get())) {
      LOGGER.debug(
          "Job {} is beging garbage collected, allowing deletion of ParallelRegion {}",
          job.get().getMetadata().getName(),
          name);
      return;
    }
    LOGGER.debug("Restoring ParallelRegion {}", name);
    prFactory.restoreParallelRegion(job.get(), pr);
  }

  public void start() throws IOException {
    controller.start();
  }

  public void close() throws IOException {
    controller.close();
  }
}
