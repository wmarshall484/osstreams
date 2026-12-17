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

package com.ibm.streams.controller.crds.jobs;

import static com.ibm.streams.controller.crds.ICustomResourceEvents.JOB_SUBMISSION_FAILURE;
import static com.ibm.streams.controller.crds.ICustomResourceEvents.JOB_SUBMISSION_SUCCESS;

import com.ibm.streams.controller.crds.prs.ParallelRegionReconciler;
import com.ibm.streams.controller.events.GenericEventQueueConsumer;
import com.ibm.streams.controller.instance.jobs.CheckpointCleanup;
import com.ibm.streams.controller.instance.jobs.JobIds;
import com.ibm.streams.controller.instance.jobs.JobLauncher;
import com.ibm.streams.controller.instance.jobs.JobRecovery;
import com.ibm.streams.controller.instance.jobs.JobTokens;
import com.ibm.streams.controller.k8s.utils.EventUtils;
import com.ibm.streams.controller.telemetry.JobTraces;
import com.ibm.streams.controller.telemetry.Telemetry;
import com.ibm.streams.controller.tls.DataPlaneTls;
import com.ibm.streams.controller.utils.CommonEnvironment;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.io.IOException;
import java.math.BigInteger;
import java.text.MessageFormat;
import java.time.Instant;
import org.microbean.kubernetes.controller.AbstractEvent;
import org.microbean.kubernetes.controller.Controller;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class JobController extends GenericEventQueueConsumer<Job> {

  private static final Logger LOGGER = LoggerFactory.getLogger(JobController.class);
  private static final String COMPONENT_NAME = "streams-job-controller";

  private final Instant creationTime;
  private final KubernetesClient client;
  private final JobFactory jobFactory;
  private final JobLauncher jobLauncher;
  private final JobRecovery jobRecovery;
  private final CheckpointCleanup checkpointCleanup;
  private final JobIds jobIds;
  private final JobTokens jobTokens;
  private final DataPlaneTls dataPlaneTls;
  private final ParallelRegionReconciler prReconciler;
  private final String ns;
  private final CommonEnvironment env;
  private final Controller<Job> controller;

  private BigInteger currentJobId;

  public JobController(
      Instant creationTime,
      KubernetesClient client,
      JobFactory jobFactory,
      JobStore jobStore,
      JobLauncher jobLauncher,
      JobRecovery jobRecovery,
      CheckpointCleanup checkpointCleanup,
      JobIds jobIds,
      JobTokens jobTokens,
      DataPlaneTls dataPlaneTls,
      ParallelRegionReconciler prReconciler,
      String ns,
      CommonEnvironment env) {
    /*
     * Super constructor.
     */
    super(jobStore);
    /*
     * Save the parameters.
     */
    this.creationTime = creationTime;
    this.client = client;
    this.jobFactory = jobFactory;
    this.jobLauncher = jobLauncher;
    this.jobRecovery = jobRecovery;
    this.checkpointCleanup = checkpointCleanup;
    this.jobIds = jobIds;
    this.jobTokens = jobTokens;
    this.dataPlaneTls = dataPlaneTls;
    this.prReconciler = prReconciler;
    this.ns = ns;
    this.env = env;
    /*
     * Create the controller.
     */
    this.controller =
        fedBy(new Controller<>(client.resources(Job.class, JobList.class).inNamespace(ns), this));
    this.currentJobId = BigInteger.ZERO;
  }

  @Override
  public void onAddition(AbstractEvent<? extends Job> event) {
    var job = event.getResource();
    /*
     * A job of the first list that has an ID was launched by an earlier controller. Catch up with
     * the job ID, and resume the job once the controllers have their first list of the resources:
     * it may be running, being submitted or being deleted. A job created since then is launched,
     * with an ID of this controller's.
     */
    var id = job.getSpec().getId();
    if (id != null && !hasInitialList()) {
      currentJobId = currentJobId.compareTo(id) <= 0 ? id.add(BigInteger.ONE) : currentJobId;
      jobRecovery.recover(job.getMetadata().getName());
      return;
    }
    /*
     * Process the new job. Its ID is past those of the jobs and of the checkpoint records, and past
     * every ID given in the namespace (JobIds, written before the job gets it): a job never gets
     * the checkpoint directory of another.
     */
    /*
     * The span of the job's submission (telemetry on): until its status is Submitted; the work done
     * meanwhile on its behalf is its child.
     */
    var traces = Telemetry.get().jobs();
    var jobName = job.getMetadata().getName();
    var jobUid = job.getMetadata().getUid();
    traces.start(JobTraces.SUBMIT, jobName, jobUid, ns, null, 0);
    try (var scope = traces.makeCurrent(jobName)) {
      var jobId = jobIds.reserve(currentJobId.max(checkpointCleanup.nextJobId()));
      currentJobId = jobId.add(BigInteger.ONE);
      traces.jobId(jobName, jobId);
      jobLauncher.launch(job, jobId);
    } catch (Exception e) {
      traces.failed(jobName, jobUid, e);
      /*
       * Print the stack trace.
       */
      e.printStackTrace();
      /*
       * Send a resource event.
       */
      EventUtils.sendEvent(
          client, COMPONENT_NAME, ns, job, JOB_SUBMISSION_FAILURE, "Normal", e.getMessage());
    }
  }

  @Override
  public void onModification(AbstractEvent<? extends Job> event) {
    /*
     * Grab the resources.
     */
    var pre = event.getPriorResource();
    var cur = event.getResource();
    /*
     * Only add the resources if we observe a new job (gained an ID) or some of the
     * job resources may have changed (reverted to `Submitting` status).
     */
    if (JobStatusTransitions.gainedId(pre, cur)
        || JobStatusTransitions.revertedToSubmitting(pre, cur)) {
      try (var scope = Telemetry.get().jobs().makeCurrent(cur.getMetadata().getName())) {
        jobLauncher.addResources(cur);
      }
    }
    /*
     * With its ID, the job has a checkpoint directory: record it, to delete it once the job is
     * deleted.
     */
    if (JobStatusTransitions.gainedId(pre, cur)) {
      checkpointCleanup.record(cur);
    }
    /*
     * Send a notification if the status of the job has become subnitted.
     */
    if (JobStatusTransitions.becameSubmitted(pre, cur)) {
      Telemetry.get().jobs().submitted(cur.getMetadata().getName(), cur.getMetadata().getUid());
      var context = jobLauncher.removeJobFromTransitionalContext(cur.getMetadata().getName());
      /*
       * Report the widths of the parallel regions, and apply those asked for meanwhile.
       */
      try {
        prReconciler.jobSubmitted(cur, context);
      } catch (RuntimeException e) {
        LOGGER.error(
            "Cannot update the parallel regions of job {}", cur.getMetadata().getName(), e);
      }
      /*
       * The PEs that a submission resumed at start kept from an earlier controller, with another
       * TLS or token: launched again now that the submission is done.
       */
      try {
        jobRecovery.relaunchPesOfOtherSettings(cur);
      } catch (RuntimeException e) {
        LOGGER.error(
            "Cannot check the settings of the PEs of job {}", cur.getMetadata().getName(), e);
      }
      if (env.enableNotifications()) {
        var message = MessageFormat.format("Running job {0}", cur.getMetadata().getName());
        EventUtils.sendEvent(
            client, COMPONENT_NAME, ns, cur, JOB_SUBMISSION_SUCCESS, "Normal", message);
      }
    }
  }

  @Override
  public void onDeletion(AbstractEvent<? extends Job> event) {
    /*
     * The job's resources are owned by it and garbage-collected; delete them all the same, then
     * forget the job. Its checkpoints are deleted once its pods are gone.
     */
    Job job = event.getResource();
    Telemetry.get().jobs().deleted(job.getMetadata().getName(), job.getMetadata().getUid());
    jobLauncher.deleteResources(job);
    jobLauncher.forget(job.getMetadata().getName());
    prReconciler.forget(job.getMetadata().getName());
    checkpointCleanup.jobDeleted(job);
    /*
     * Its token goes with it (its secret is owned by the job): the REST API refuses it from now on.
     */
    jobTokens.forget(job);
    dataPlaneTls.forget(job);
  }

  public void start() throws IOException {
    controller.start();
  }

  public void close() throws IOException {
    controller.close();
  }
}
