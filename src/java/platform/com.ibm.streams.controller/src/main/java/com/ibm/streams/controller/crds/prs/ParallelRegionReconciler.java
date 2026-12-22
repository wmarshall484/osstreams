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

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_APP_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_APP_LABEL_VALUE;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_GENERATION_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_PE_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_SVC_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_SVC_PE_LABEL_VALUE;
import static com.ibm.streams.controller.crds.ICustomResourceEvents.PARALLEL_REGION_WIDTH_CHANGE_FAILURE;
import static com.ibm.streams.controller.crds.ICustomResourceEvents.PARALLEL_REGION_WIDTH_CHANGE_SUCCESS;
import static com.ibm.streams.controller.crds.jobs.EJobSubmissionStatus.Submitted;

import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.crds.jobs.JobStore;
import com.ibm.streams.controller.instance.jobs.JobLauncher;
import com.ibm.streams.controller.instance.jobs.JobModelContext;
import com.ibm.streams.controller.instance.sam.Pipeline;
import com.ibm.streams.controller.k8s.configmaps.ConfigMapCache;
import com.ibm.streams.controller.k8s.configmaps.ConfigMapStore;
import com.ibm.streams.controller.k8s.utils.EventUtils;
import com.ibm.streams.controller.telemetry.JobTraces;
import com.ibm.streams.controller.telemetry.Telemetry;
import com.ibm.streams.controller.utils.CommonEnvironment;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.math.BigInteger;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/*
 * Applies the widths asked for in the parallel regions of a job (spec.width, written by users,
 * kubectl scale or an autoscaler through the scale subresource) to the running job, and reports
 * the width the job runs with in their status.
 *
 * A width change resubmits the job with a new generation (JobLauncher.updateParallelWidth). Only
 * one generation of a job is submitted at a time: a width asked for while the job is being
 * submitted (first submission or another width change) waits until the job is Submitted, then the
 * widths that differ from the running ones are applied, one parallel region at a time. Widths are
 * compared with the widths of the last generation launched, so the latest width asked for wins
 * whatever happened in between.
 */
public class ParallelRegionReconciler {

  private static final Logger LOGGER = LoggerFactory.getLogger(ParallelRegionReconciler.class);
  private static final String COMPONENT_NAME = "streams-parallelregion-controller";

  private final KubernetesClient client;
  private final String ns;
  private final JobStore jobStore;
  private final JobLauncher jobLauncher;
  private final ParallelRegionStore prStore;
  private final ParallelRegionFactory prFactory;
  private final ConfigMapCache cmCache;
  private final ConfigMapStore cmStore;
  private final CommonEnvironment env;
  /*
   * Parallel region name -> the width asked for that could not be applied. It is not tried again
   * until another width is asked for.
   */
  private final Map<String, BigInteger> failedWidths;

  public ParallelRegionReconciler(
      KubernetesClient client,
      String ns,
      JobStore jobStore,
      JobLauncher jobLauncher,
      ParallelRegionStore prStore,
      ParallelRegionFactory prFactory,
      ConfigMapCache cmCache,
      ConfigMapStore cmStore,
      CommonEnvironment env) {
    this.client = client;
    this.ns = ns;
    this.jobStore = jobStore;
    this.jobLauncher = jobLauncher;
    this.prStore = prStore;
    this.prFactory = prFactory;
    this.cmCache = cmCache;
    this.cmStore = cmStore;
    this.env = env;
    this.failedWidths = new ConcurrentHashMap<>();
  }

  /*
   * Label selector of the pods of the PEs that run the channels of a parallel region.
   */
  static String selector(String jobName, Collection<BigInteger> peIds) {
    if (peIds == null || peIds.isEmpty()) {
      return null;
    }
    var ids = peIds.stream().sorted().map(BigInteger::toString).collect(Collectors.joining(","));
    return STREAMS_APP_LABEL_KEY
        + "="
        + STREAMS_APP_LABEL_VALUE
        + ","
        + STREAMS_SVC_LABEL_KEY
        + "="
        + STREAMS_SVC_PE_LABEL_VALUE
        + ","
        + STREAMS_JOB_LABEL_KEY
        + "="
        + jobName
        + ","
        + STREAMS_PE_LABEL_KEY
        + " in ("
        + ids
        + ")";
  }

  /*
   * Called when a job has been submitted with the generation of the context: report the widths it
   * runs with, then apply the widths asked for meanwhile.
   */
  public void jobSubmitted(Job job, Optional<JobModelContext> context) {
    var jobName = job.getMetadata().getName();
    context.ifPresent(ctx -> updateStatuses(jobName, ctx));
    reconcile(jobName, Map.of());
  }

  private void updateStatuses(String jobName, JobModelContext ctx) {
    for (var pr : prStore.getParallelRegionsWithJobName(jobName)) {
      var alias = pr.getSpec().getAlias();
      var width = ctx.getParallelRegionWidths().get(alias);
      if (width == null) {
        continue;
      }
      var prior = Optional.ofNullable(pr.getStatus());
      var status = new ParallelRegionStatus();
      status.setWidth(width);
      status.setSelector(selector(jobName, ctx.getParallelRegionPes().get(alias)));
      /*
       * The spec of the store's copy is the spec this status answers: if it asks for this width,
       * the status reflects its generation.
       */
      if (width.equals(pr.getSpec().getWidth())) {
        status.setObservedGeneration(pr.getMetadata().getGeneration());
      } else {
        status.setObservedGeneration(
            prior.map(ParallelRegionStatus::getObservedGeneration).orElse(null));
        prior.map(ParallelRegionStatus::getMessage).ifPresent(status::setMessage);
      }
      try {
        prFactory.updateParallelRegionStatus(pr, status);
      } catch (RuntimeException e) {
        LOGGER.warn("Cannot update the status of ParallelRegion {}", pr.getMetadata().getName(), e);
        continue;
      }
      var priorWidth = prior.map(ParallelRegionStatus::getWidth).orElse(null);
      if (priorWidth != null && !priorWidth.equals(width)) {
        LOGGER.info(
            "ParallelRegion {} ({}) runs with width {}", pr.getMetadata().getName(), alias, width);
        if (env.enableNotifications()) {
          EventUtils.sendEvent(
              client,
              COMPONENT_NAME,
              ns,
              pr,
              PARALLEL_REGION_WIDTH_CHANGE_SUCCESS,
              "Normal",
              "Width changed from " + priorWidth + " to " + width);
        }
      }
    }
  }

  /*
   * Apply the width asked for in one parallel region of the job that does not run with it, if the
   * job is not being submitted. priorWidths: alias -> width the job runs with, for the parallel
   * regions whose width this controller does not know otherwise (the previous spec.width of a
   * parallel region whose width changed).
   */
  public synchronized void reconcile(String jobName, Map<String, BigInteger> priorWidths) {
    var job = jobStore.getJobWithName(jobName);
    if (!job.isPresent()) {
      LOGGER.debug("Job {} not found", jobName);
      return;
    }
    if (job.get().getMetadata().getDeletionTimestamp() != null) {
      LOGGER.debug("Job {} is being deleted", jobName);
      return;
    }
    if (job.get().getSpec().getStatus() != Submitted || jobLauncher.isSubmitting(jobName)) {
      LOGGER.info(
          "Job {} is being submitted or resumed: width changes wait for its submission", jobName);
      return;
    }
    var prs = prStore.getParallelRegionsWithJobName(jobName);
    /*
     * The widths the job runs with.
     */
    var known = jobLauncher.getAppliedWidths(jobName).orElse(Map.of());
    var running = new HashMap<String, BigInteger>();
    for (var pr : prs) {
      var alias = pr.getSpec().getAlias();
      var width = known.get(alias);
      if (width == null && pr.getStatus() != null) {
        width = pr.getStatus().getWidth();
      }
      if (width == null) {
        width = priorWidths.get(alias);
      }
      if (width == null) {
        width = pr.getSpec().getWidth();
      }
      running.put(alias, width);
    }
    /*
     * Apply the first width that differs.
     */
    for (var pr : prs) {
      var name = pr.getMetadata().getName();
      var alias = pr.getSpec().getAlias();
      var width = pr.getSpec().getWidth();
      if (width == null || width.equals(running.get(alias))) {
        failedWidths.remove(name);
        continue;
      }
      if (width.equals(failedWidths.get(name))) {
        continue;
      }
      var widths = new HashMap<>(running);
      widths.put(alias, width);
      LOGGER.info(
          "Starting width change for {} ({}): {} -> {}", name, alias, running.get(alias), width);
      /*
       * The span of the resubmission (telemetry on), until the job is Submitted again.
       */
      var traces = Telemetry.get().jobs();
      var meta = job.get().getMetadata();
      var generation = job.get().getSpec().getGenerationId();
      traces.start(
          JobTraces.WIDTH_CHANGE,
          meta.getName(),
          meta.getUid(),
          meta.getNamespace(),
          job.get().getSpec().getId(),
          generation == null ? 0 : generation.longValue() + 1);
      traces.event(meta.getName(), alias + ": width " + running.get(alias) + " -> " + width);
      try (var scope = traces.makeCurrent(meta.getName())) {
        jobLauncher.updateParallelWidth(
            job.get(), alias, getPeIdToOperatorNames(job.get()), running, widths);
        failedWidths.remove(name);
        return;
      } catch (Exception e) {
        traces.failed(meta.getName(), meta.getUid(), e);
        LOGGER.error("Width change for {} ({}) to {} failed", name, alias, width, e);
        failedWidths.put(name, width);
        reportFailure(job.get(), pr, running.get(alias), width, e);
      }
    }
  }

  private void reportFailure(
      Job job, ParallelRegion pr, BigInteger running, BigInteger width, Exception e) {
    var message = "Cannot change the width to " + width + ": " + e.getMessage();
    EventUtils.sendEvent(
        client, COMPONENT_NAME, ns, job, PARALLEL_REGION_WIDTH_CHANGE_FAILURE, "Warning", message);
    var status =
        Optional.ofNullable(pr.getStatus())
            .map(ParallelRegionStatus::new)
            .orElseGet(ParallelRegionStatus::new);
    if (status.getWidth() == null) {
      status.setWidth(running);
    }
    status.setMessage(message);
    try {
      prFactory.updateParallelRegionStatus(pr, status);
    } catch (RuntimeException ex) {
      LOGGER.warn("Cannot update the status of ParallelRegion {}", pr.getMetadata().getName(), ex);
    }
  }

  /*
   * PE ID -> operator names of the running generation, so that the width change keeps the IDs of
   * the PEs.
   */
  private Map<BigInteger, Set<String>> getPeIdToOperatorNames(Job job) {
    return getPeIdToOperatorNames(
        job.getMetadata().getName(), List.of(job.getSpec().getGenerationId().toString()));
  }

  /*
   * PE ID -> operator names, from the config maps of the job's generations: those of the first
   * generation in the list first. A PE that has a config map in two generations runs the same
   * operators in both: its ID was kept because it does.
   */
  public Map<BigInteger, Set<String>> getPeIdToOperatorNames(
      String jobName, List<String> generationIds) {
    var result = new HashMap<BigInteger, Set<String>>();
    for (var generationId : generationIds) {
      for (var cm : cmStore.values()) {
        var labels = cm.getMetadata().getLabels();
        if (!jobName.equals(labels.get(STREAMS_JOB_LABEL_KEY))
            || !generationId.equals(labels.get(STREAMS_GENERATION_LABEL_KEY))
            || !labels.containsKey(STREAMS_PE_LABEL_KEY)) {
          continue;
        }
        var aadl = cmCache.get(cm.getMetadata().getUid());
        if (aadl != null) {
          result.putIfAbsent(
              new BigInteger(labels.get(STREAMS_PE_LABEL_KEY)), Pipeline.getOperatorNames(aadl));
        }
      }
    }
    return result;
  }

  /*
   * Called when a job is deleted.
   */
  public void forget(String jobName) {
    failedWidths
        .keySet()
        .removeIf(
            name ->
                prStore
                    .getParallelRegionWithName(name)
                    .map(
                        pr ->
                            jobName.equals(pr.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY)))
                    .orElse(true));
  }
}
