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

package com.ibm.streams.controller.k8s.pods.pes.fsm;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_GENERATION_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_LAUNCH_COUNT_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_PE_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_SVC_LABEL_KEY;

import com.ibm.streams.controller.crds.ICustomResourceEvents;
import com.ibm.streams.controller.crds.hostpools.HostPool;
import com.ibm.streams.controller.crds.hostpools.HostPoolStore;
import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.crds.jobs.JobStore;
import com.ibm.streams.controller.crds.pes.LivePeState;
import com.ibm.streams.controller.crds.pes.ProcessingElement;
import com.ibm.streams.controller.crds.pes.ProcessingElementStore;
import com.ibm.streams.controller.events.IEventConsumerDelegate;
import com.ibm.streams.controller.executor.EExecutionCommand;
import com.ibm.streams.controller.executor.IExecutor;
import com.ibm.streams.controller.instance.jobs.JobTokens;
import com.ibm.streams.controller.instance.jobs.JobUtils;
import com.ibm.streams.controller.k8s.configmaps.ConfigMapStore;
import com.ibm.streams.controller.k8s.pods.EPodPhase;
import com.ibm.streams.controller.k8s.pods.PodFactory;
import com.ibm.streams.controller.k8s.pods.PodStore;
import com.ibm.streams.controller.k8s.pods.pes.PodSpecBuilder;
import com.ibm.streams.controller.k8s.pods.pes.ProcessingElementRelauncher;
import com.ibm.streams.controller.k8s.utils.EventUtils;
import com.ibm.streams.controller.telemetry.PeTraces;
import com.ibm.streams.controller.telemetry.Telemetry;
import com.ibm.streams.controller.tls.DataPlaneTls;
import com.ibm.streams.controller.utils.CommonEnvironment;
import com.ibm.streams.controller.utils.OperationInProgressException;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.io.InterruptedIOException;
import java.text.MessageFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import lombok.Getter;
import lombok.Setter;
import org.microbean.kubernetes.controller.AbstractEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class PodStateMachine implements Runnable, IEventConsumerDelegate<HasMetadata> {
  private static final Logger LOGGER = LoggerFactory.getLogger(PodStateMachine.class);

  private static final class PodDependencies {
    private final String jobName;
    private final String peId;
    @Getter private boolean configMapReady;
    @Getter private boolean peReady;
    @Getter private PodProgress progress;

    PodDependencies(String jobName, String peId) {
      this.jobName = jobName;
      this.peId = peId;
      this.configMapReady = false;
      this.peReady = false;
      this.progress = new PodProgress();
    }

    void setConfigMapReady(boolean value) {
      LOGGER.debug(
          "ConfigMap for ProcessingElement {}-{} {} ready", jobName, peId, value ? "is" : "is not");
      configMapReady = value;
    }

    void setPeReady(boolean value) {
      LOGGER.debug("ProcessingElement {}-{} {} ready", jobName, peId, value ? "is" : "is not");
      peReady = value;
    }
  }

  private static final class JobDependencies {
    private final String name;
    @Getter private final String generationId;
    @Getter @Setter private long hostPoolCount;
    private final Set<String> hostPools;
    @Getter private Map<String, PodDependencies> podDependencies;
    /*
     * PE ID -> the launch of the PE (see launchOf) whose pod was created.
     */
    private final Map<String, String> launched;

    JobDependencies(String name, String generationId) {
      this.name = name;
      this.generationId = generationId;
      this.hostPoolCount = -1;
      this.hostPools = ConcurrentHashMap.newKeySet();
      this.podDependencies = new ConcurrentHashMap<>();
      this.launched = new ConcurrentHashMap<>();
    }

    /*
     * A HostPool can be reported more than once: modifications, and the synchronization events
     * of a re-list after a watch restart, are reported like additions. Count HostPools by name,
     * not events.
     */
    void addHostPool(String hpName) {
      hostPools.add(hpName);
    }

    void removeHostPool(String hpName) {
      hostPools.remove(hpName);
    }

    boolean hasAllHostPools() {
      return hostPools.size() == hostPoolCount;
    }

    PodDependencies getPodDependenciesForPeWithId(String peId) {
      return podDependencies.computeIfAbsent(peId, k -> new PodDependencies(name, peId));
    }
  }

  private Map<String, JobDependencies> states;
  /*
   * Resources to handle, and tasks (Runnable) to run on the state machine's thread.
   */
  private LinkedBlockingQueue<Object> eventQueue;
  private AtomicBoolean keepRunning;

  private final KubernetesClient client;
  private final ProcessingElementStore peStore;
  private final JobStore jobStore;
  private final ConfigMapStore cmStore;
  private final HostPoolStore hpStore;
  private final PodStore podStore;
  private final PodFactory podFactory;
  private final IExecutor executor;
  private final CommonEnvironment env;
  private final JobTokens jobTokens;
  private final DataPlaneTls dataPlaneTls;
  /* The secret refusals reported on a job (job UID/reason): once each. */
  private final Set<String> reportedRefusals = ConcurrentHashMap.newKeySet();
  private static final String COMPONENT_NAME = "streams-pe-controller";

  public PodStateMachine(
      KubernetesClient client,
      ProcessingElementStore peStore,
      JobStore jobStore,
      HostPoolStore hpStore,
      ConfigMapStore cmStore,
      PodStore podStore,
      PodFactory podFactory,
      IExecutor executor,
      CommonEnvironment env,
      JobTokens jobTokens,
      DataPlaneTls dataPlaneTls) {
    states = new ConcurrentHashMap<>();
    eventQueue = new LinkedBlockingQueue<>();
    keepRunning = new AtomicBoolean(true);
    this.client = client;
    this.peStore = peStore;
    this.jobStore = jobStore;
    this.cmStore = cmStore;
    this.hpStore = hpStore;
    this.podStore = podStore;
    this.podFactory = podFactory;
    this.executor = executor;
    this.env = env;
    this.jobTokens = jobTokens;
    this.dataPlaneTls = dataPlaneTls;
  }

  @Override
  public void run() {
    while (keepRunning.get()) {
      try {
        var resource = eventQueue.poll(500, TimeUnit.MILLISECONDS);
        if (resource == null) {
          continue;
        }
        if (resource instanceof Runnable) {
          ((Runnable) resource).run();
        } else if (resource instanceof Job) {
          handle((Job) resource);
        } else if (resource instanceof HostPool) {
          handle((HostPool) resource);
        } else if (resource instanceof ProcessingElement) {
          handle((ProcessingElement) resource);
        } else if (resource instanceof ConfigMap) {
          handle((ConfigMap) resource);
        }
      } catch (InterruptedException | OperationInProgressException ignored) {
      } catch (RuntimeException e) {
        if (!keepRunning.get() || isInterruption(e)) {
          /*
           * The controller stops: a request to the API server was interrupted.
           */
          LOGGER.debug("Pod state machine stopped: {}", e.toString());
          continue;
        }
        /*
         * As in the job state machine: an error must not end the thread, or no pod would be
         * created anymore.
         */
        LOGGER.error("Pod state machine error", e);
      }
    }
  }

  public void terminate() {
    keepRunning.set(false);
  }

  private static boolean isInterruption(Throwable e) {
    for (var cause = e; cause != null; cause = cause.getCause()) {
      if (cause instanceof InterruptedException || cause instanceof InterruptedIOException) {
        return true;
      }
    }
    return false;
  }

  private static String getGenerationId(HasMetadata resource) {
    var labels = resource.getMetadata().getLabels();
    return labels == null ? null : labels.get(STREAMS_GENERATION_LABEL_KEY);
  }

  /*
   * The state of a job's pods, made from the job if the state machine does not know it yet: after
   * a restart, the config maps, host pools and PEs of a job can be reported before the job itself.
   * Null if the job is not known.
   */
  private JobDependencies getJobDependencies(String jobName) {
    var state = states.get(jobName);
    if (state != null) {
      return state;
    }
    var job = jobStore.getJobWithName(jobName);
    if (!job.isPresent() || job.get().getSpec().getId() == null) {
      LOGGER.debug("Job {} is not known", jobName);
      return null;
    }
    return register(job.get());
  }

  /*
   * Register a job, or its new generation. The state of a generation already known is kept: the
   * resources reported so far count.
   */
  private JobDependencies register(Job job) {
    var jobName = job.getMetadata().getName();
    var jobGenerationId = getGenerationId(job);
    var state = states.get(jobName);
    if (state == null || !Objects.equals(state.getGenerationId(), jobGenerationId)) {
      state = new JobDependencies(jobName, jobGenerationId);
      states.put(jobName, state);
      LOGGER.debug("Job {} has generation ID {}", jobName, jobGenerationId);
      addStoredResources(state);
    }
    /*
     * Set the HostPool count for the job. We compare this count against the number of
     * HostPool events we see.
     */
    state.setHostPoolCount(job.getSpec().getStatistics().getHostPoolCount());
    return state;
  }

  /*
   * The host pools and PE config maps of the job's generation that the stores hold. Their events
   * may have come before the state machine knew the job, and were ignored then: after a restart,
   * the controllers process their first lists in any order.
   */
  private void addStoredResources(JobDependencies state) {
    var jobName = state.name;
    var jobGenerationId = state.getGenerationId();
    hpStore.values().stream()
        .filter(hp -> jobName.equals(hp.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY)))
        .filter(hp -> Objects.equals(jobGenerationId, getGenerationId(hp)))
        .forEach(hp -> state.addHostPool(hp.getMetadata().getName()));
    cmStore.values().stream()
        .filter(cm -> jobName.equals(cm.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY)))
        .filter(cm -> Objects.equals(jobGenerationId, getGenerationId(cm)))
        .map(cm -> cm.getMetadata().getLabels().get(STREAMS_PE_LABEL_KEY))
        .filter(Objects::nonNull)
        .forEach(peId -> state.getPodDependenciesForPeWithId(peId).setConfigMapReady(true));
  }

  private void handle(Job job) throws OperationInProgressException {
    /*
     * Create a new entry for the Job when we see a new job or a new generation of it.
     */
    register(job);
    process(job.getMetadata().getName(), getGenerationId(job));
  }

  private void handle(HostPool hp) throws OperationInProgressException {
    var jobName = hp.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY);
    var jobGenerationId = hp.getMetadata().getLabels().get(STREAMS_GENERATION_LABEL_KEY);
    var state = getJobDependencies(jobName);
    if (state == null) {
      return;
    }
    /*
     * Handle a HostPool, which adds it to the job's set of HostPools. The size of this set
     * must eventually equal the hostPoolCount set in the Job case.
     */
    state.addHostPool(hp.getMetadata().getName());
    process(jobName, jobGenerationId);
  }

  private void handle(ConfigMap cm) throws OperationInProgressException {
    var jobName = cm.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY);
    var jobGenerationId = cm.getMetadata().getLabels().get(STREAMS_GENERATION_LABEL_KEY);
    var peId = cm.getMetadata().getLabels().get(STREAMS_PE_LABEL_KEY);
    var state = getJobDependencies(jobName);
    if (state == null) {
      return;
    }
    /*
     * Handle the ProcessingElement and sets its state to ready.
     */
    LOGGER.debug("ProcessingElement {} sets that it has its ConfigMap", peId);
    state.getPodDependenciesForPeWithId(peId).setConfigMapReady(true);
    process(jobName, jobGenerationId, peId);
  }

  private void handle(ProcessingElement pe) throws OperationInProgressException {
    var jobName = pe.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY);
    var jobGenerationId = pe.getMetadata().getLabels().get(STREAMS_GENERATION_LABEL_KEY);
    var peId = pe.getMetadata().getLabels().get(STREAMS_PE_LABEL_KEY);
    var state = getJobDependencies(jobName);
    if (state == null) {
      return;
    }
    /*
     * Handle the ProcessingElement and sets its state to ready.
     */
    LOGGER.debug("ProcessingElement {} is set to ready", peId);
    state.getPodDependenciesForPeWithId(peId).setPeReady(true);
    process(jobName, jobGenerationId, peId);
  }

  /*
   * A launch of a PE: its pod is created once.
   */
  private static String launchOf(ProcessingElement pe) {
    return pe.getMetadata().getUid()
        + "/"
        + pe.getSpec().getLaunchCount()
        + "/"
        + pe.getSpec().getContentId();
  }

  private boolean hasPod(JobDependencies state, String peId, ProcessingElement pe) {
    if (launchOf(pe).equals(state.launched.get(peId))) {
      return true;
    }
    return podStore
        .getPodWithJobNameAndId(
            state.name,
            pe.getSpec().getId(),
            pe.getSpec().getLaunchCount(),
            pe.getMetadata().getUid())
        .isPresent();
  }

  /*
   * Create the pods that the PEs of the job wait for: those held while the job had no token
   * (JobTokens calls it once the job has one).
   */
  public void retryPods(String jobName) {
    enqueue(
        (Runnable)
            () -> {
              var job = jobStore.getJobWithName(jobName);
              if (job.isPresent() && states.containsKey(jobName)) {
                process(jobName, getGenerationId(job.get()));
              }
            });
  }

  /*
   * Learn a job that the controller found when it started, from the stores, which hold the first
   * list of every resource, and create the pods that its PEs miss: those whose pod was not created
   * yet when the previous controller stopped. A PE whose pod exists keeps it. A PE that was never
   * launched (launch count 0) is launched by the PE controller.
   */
  public void recover(String jobName) {
    enqueue((Runnable) () -> recoverJob(jobName));
  }

  private void recoverJob(String jobName) {
    var job = jobStore.getJobWithName(jobName);
    if (!job.isPresent() || job.get().getSpec().getId() == null) {
      LOGGER.debug("Job {} not found", jobName);
      return;
    }
    var state = register(job.get());
    var jobGenerationId = getGenerationId(job.get());
    addStoredResources(state);
    for (var pe : peStore.getPesWithJob(job.get()).values()) {
      var peId = pe.getSpec().getId().toString();
      var podState = state.getPodDependenciesForPeWithId(peId);
      if (pe.getSpec().getLaunchCount() == 0 || launchOf(pe).equals(state.launched.get(peId))) {
        continue;
      }
      var pods = podStore.getPodsWithJobNameAndPeId(jobName, peId);
      var current = pods.stream().filter(pod -> isPodOfLaunch(pod, pe)).findFirst();
      if (current.isPresent()) {
        state.launched.put(peId, launchOf(pe));
        /*
         * A pod whose PE moved to the job's generation before the previous controller stopped,
         * and that was not moved with it.
         */
        if (!Objects.equals(jobGenerationId, getGenerationId(current.get()))) {
          LOGGER.info(
              "Moving pod {} to generation {}",
              current.get().getMetadata().getName(),
              jobGenerationId);
          podFactory.updatePodGenerationId(pe, current.get());
        }
        continue;
      }
      /*
       * A PE that waits to be launched again (its pod failed, and was deleted since) gets its pod
       * when it is launched again (ProcessingElementRelauncher).
       */
      if (ProcessingElementRelauncher.isWaiting(pe)) {
        LOGGER.info(
            "PE {} waits to be launched again at {}",
            pe.getMetadata().getName(),
            pe.getSpec().getRelaunchTime());
        continue;
      }
      /*
       * The pods of earlier launches go, as when the PE is launched again (see
       * onModification).
       */
      pods.forEach(pod -> deletePod(pe, pod));
      LOGGER.info(
          "PE {} has no pod for its launch {}",
          pe.getMetadata().getName(),
          pe.getSpec().getLaunchCount());
      podState.setPeReady(true);
    }
    process(jobName, jobGenerationId);
  }

  private static boolean isPodOfLaunch(Pod pod, ProcessingElement pe) {
    var refs = pod.getMetadata().getOwnerReferences();
    return refs != null
        && !refs.isEmpty()
        && pe.getMetadata().getUid().equals(refs.get(0).getUid())
        && Integer.toString(pe.getSpec().getLaunchCount())
            .equals(pod.getMetadata().getLabels().get(STREAMS_LAUNCH_COUNT_LABEL_KEY));
  }

  private void deletePod(ProcessingElement pe, Pod pod) {
    var phase = pod.getStatus() == null ? null : pod.getStatus().getPhase();
    if (phase != null
        && EPodPhase.valueOf(phase) == EPodPhase.Failed
        && !pe.getSpec().isDeleteFailedPod()) {
      podFactory.markFailedPodAsZombie(pe, pod);
    } else {
      client.pods().delete(pod);
    }
  }

  /*
   * State operation methods.
   */

  private void waitForCondition(PodDependencies podState, String header, Supplier<Boolean> fun)
      throws OperationInProgressException {
    if (!fun.get()) {
      throw new OperationInProgressException();
    }
    var next = podState.getProgress().next();
    LOGGER.debug("{} - Done, switching to {}", header, next.name());
  }

  private void process(String jobName, String jobGenerationId) {
    var state = states.get(jobName);
    if (state == null) {
      return;
    }
    /*
     * Evaluate every pod: one that still waits must not keep the others from progressing.
     */
    for (String peId : state.getPodDependencies().keySet()) {
      try {
        process(jobName, jobGenerationId, peId);
      } catch (OperationInProgressException ignored) {
      }
    }
  }

  private void process(String jobName, String jobGenerationId, String peId)
      throws OperationInProgressException {
    var jobState = states.get(jobName);
    if (jobState == null || !jobState.getPodDependencies().containsKey(peId)) {
      return;
    }
    var podState = jobState.getPodDependencies().get(peId);
    var state = podState.getProgress().getState();
    var header = MessageFormat.format("({0}, {1}, {2})", jobName, peId, jobGenerationId);
    LOGGER.debug("{} - Pod in state: {}", header, state);
    /*
     * Process the current machine state.
     */
    switch (state) {
      case WAITING_FOR_HOSTPOOLS:
        waitForCondition(podState, header, jobState::hasAllHostPools);
        /*
         * NOTE(xrg) the fall-through is intended.
         */
      case WAITING_FOR_CONFIGMAP:
        waitForCondition(podState, header, podState::isConfigMapReady);
        /*
         * NOTE(xrg) the fall-through is intended.
         */
      case WAITING_FOR_PROCESSINGELEMENT:
        waitForCondition(podState, header, podState::isPeReady);
        /*
         * NOTE(xrg) the fall-through is intended.
         */
      case CREATED:
        String peName = JobUtils.getProcessingElementName(jobName, peId);
        var pe = peStore.getPeWithNameAndGenerationId(peName, jobGenerationId);
        if (!pe.isPresent()) {
          break;
        }
        /*
         * One pod per launch of the PE: an event that comes once its pod is created (a HostPool
         * or a ConfigMap reported again) must not create another.
         */
        if (hasPod(jobState, peId, pe.get())) {
          LOGGER.debug("{} - Pod of launch {} exists", header, pe.get().getSpec().getLaunchCount());
          break;
        }
        /*
         * The pod of the launch failed, and the PE waits to be launched again: its next launch gets
         * a pod.
         */
        if (ProcessingElementRelauncher.isWaiting(pe.get())) {
          LOGGER.debug("{} - Waits to be launched again", header);
          break;
        }
        /*
         * Check that the job exists.
         */
        var job = jobStore.getJobWithNameAndGenerationId(jobName, jobGenerationId);
        if (!job.isPresent()) {
          LOGGER.error("Job {} not found", jobName);
          return;
        }
        /*
         * Check that the config map exists.
         */
        var cm = cmStore.getConfigMapForProcessingElement(pe.get());
        if (!cm.isPresent()) {
          LOGGER.error("Cannot find current ConfigMap for PE " + pe.get().getMetadata().getName());
          return;
        }
        /*
         * Grab the host pool.
         */
        HostPool hp = null;
        if (pe.get().getSpec().getPlacement().getHostPoolLocation() != null) {
          var poolIndex = pe.get().getSpec().getPlacement().getHostPoolLocation().getPoolIndex();
          var opt = hpStore.getHostPoolWithIdAndGenerationId(poolIndex, jobGenerationId);
          if (opt.isPresent()) {
            hp = opt.get();
          } else {
            LOGGER.error("Cannot find current HostPool for PE " + pe.get().getMetadata().getName());
            break;
          }
        }
        /*
         * Build the pod.
         */
        /*
         * The job's token: a PE of a job whose token cannot be had yet waits for its pod (never
         * the instance's token instead: fail closed); JobTokens reports it, tries again, and has
         * the pods created once it can (retryPods).
         */
        /*
         * A job that asks for the transport's security (transportSecurityType) while the
         * connections between PEs do not use TLS here: its PE gets no pod rather than run in
         * clear, and the job says why (a Warning event, once).
         */
        if (dataPlaneTls.heldForTransportSecurity(job.get())) {
          LOGGER.error(
              "{} - Gets no pod: its job asks for the transport's security, and data-plane TLS is"
                  + " off",
              header);
          dataPlaneTls.reportHeld(job.get());
          break;
        }
        Optional<String> tokenSecret = Optional.empty();
        var stamp = JobTokens.INSTANCE_STAMP;
        if (jobTokens.enabled()) {
          var token = jobTokens.current(job.get());
          if (token.isEmpty()) {
            LOGGER.info("{} - Waits for the token of job {}", header, jobName);
            break;
          }
          tokenSecret = Optional.ofNullable(token.get().getSecretName());
          stamp = token.get().getStamp();
        }
        /*
         * The job's data-plane TLS certificate: with data-plane TLS on, a PE whose job has none
         * yet waits for its pod (never a pod that would talk in clear: fail closed); DataPlaneTls
         * reports it, tries again, and has the pods created once it can (retryPods).
         */
        Optional<String> dataTlsSecret = Optional.empty();
        var dataTlsStamp = DataPlaneTls.OFF_STAMP;
        if (dataPlaneTls.enabled()) {
          var tls = dataPlaneTls.forPod(job.get());
          if (tls.isEmpty()) {
            LOGGER.info("{} - Waits for the data-plane TLS certificate of job {}", header, jobName);
            break;
          }
          dataTlsSecret = Optional.of(tls.get().getSecretName());
          dataTlsStamp = tls.get().getStamp();
        }
        var builder =
            new PodSpecBuilder(client, job.get(), pe.get(), cm.get(), hp, env)
                .withApiTokenSecret(tokenSecret)
                .withDataTlsSecret(dataTlsSecret);
        /*
         * A job accepted earlier that names a secret no job may use (ProtectedSecrets): its PE
         * waits for its pod rather than run without the secret, and the job says why (a Warning
         * event, once per job and reason).
         */
        if (!builder.getRefusals().isEmpty()) {
          var why = String.join("; ", builder.getRefusals());
          LOGGER.error("{} - Gets no pod: {}", header, why);
          if (reportedRefusals.add(job.get().getMetadata().getUid() + "/" + why)) {
            try {
              EventUtils.sendEvent(
                  client,
                  COMPONENT_NAME,
                  job.get().getMetadata().getNamespace(),
                  job.get(),
                  ICustomResourceEvents.PE_SECRET_REFUSED,
                  "Warning",
                  "PE "
                      + peId
                      + " gets no pod: "
                      + why
                      + ". Submit the job again with another secret.");
            } catch (RuntimeException e) {
              LOGGER.warn("{} - Cannot report it: {}", header, e.getMessage());
            }
          }
          break;
        }
        var apiTokenStamp = stamp;
        var podDataTlsStamp = dataTlsStamp;
        /*
         * The span of the launch (telemetry on): its trace context goes to the PE, and the pod's
         * creation is its child.
         */
        var traces = Telemetry.get().pes();
        var launch =
            traces.startLaunch(
                new PeTraces.Pe(
                    jobName,
                    Objects.toString(job.get().getSpec().getId(), null),
                    pe.get().getMetadata().getNamespace(),
                    peId,
                    pe.get().getMetadata().getUid(),
                    pe.get().getSpec().getLaunchCount()));
        builder.withTraceContext(PeTraces.env(launch));
        /*
         * The pod's spec first: a PE whose spec cannot be built (data-plane TLS turned on meanwhile)
         * is not recorded as launched, and gets its pod at a later event.
         */
        io.fabric8.kubernetes.api.model.PodSpec podSpec;
        try {
          podSpec = builder.build();
        } catch (RuntimeException e) {
          traces.failed(launch, e);
          LOGGER.error("{} - Gets no pod yet: {}", header, e.getMessage());
          break;
        }
        try (var scope = launch.span().makeCurrent()) {
          executor.execute(
              EExecutionCommand.ADD_POD,
              () ->
                  traces.launched(
                      launch,
                      podFactory.addPod(pe.get(), podSpec, apiTokenStamp, podDataTlsStamp)));
        } catch (RuntimeException e) {
          traces.failed(launch, e);
          throw e;
        }
        jobState.launched.put(peId, launchOf(pe.get()));
        break;
    }
  }

  /*
   * Helper methods.
   */

  private boolean jobIsUnknown(String name) {
    return !states.containsKey(name);
  }

  private boolean jobOrPeIsUnknown(String jobName, String peId) {
    return !states.containsKey(jobName)
        || !states.get(jobName).getPodDependencies().containsKey(peId);
  }

  private void enqueue(Object resource) {
    try {
      eventQueue.put(resource);
    } catch (InterruptedException e) {
      e.printStackTrace();
    }
  }

  /*
   * Addition methods.
   */

  @Override
  public void onAddition(AbstractEvent<? extends HasMetadata> event) {
    var resource = event.getResource();
    if (resource instanceof ConfigMap) {
      onAddition((ConfigMap) resource);
    } else if (resource instanceof HostPool) {
      onAddition((HostPool) resource);
    } else if (resource instanceof Job) {
      onAddition((Job) resource);
    }
  }

  /*
   * A job is added with an ID when the controller starts and finds it: register it.
   */
  private void onAddition(Job job) {
    if (job.getSpec().getId() != null && getGenerationId(job) != null) {
      enqueue(job);
    }
  }

  private void onAddition(ConfigMap cm) {
    enqueue(cm);
  }

  private void onAddition(HostPool hp) {
    enqueue(hp);
  }

  /*
   * Modification methods.
   */

  @Override
  public void onModification(AbstractEvent<? extends HasMetadata> event) {
    var pre = event.getPriorResource();
    var cur = event.getResource();
    if (pre instanceof Job) {
      onModification((Job) pre, (Job) cur);
    } else if (pre instanceof ProcessingElement) {
      onModification((ProcessingElement) pre, (ProcessingElement) cur);
    } else if (pre instanceof ConfigMap) {
      onModification((ConfigMap) pre, (ConfigMap) cur);
    } else if (pre instanceof HostPool) {
      onModification((HostPool) pre, (HostPool) cur);
    }
  }

  private void onModification(Job pre, Job cur) {
    var preId = pre.getSpec().getId();
    var curId = cur.getSpec().getId();
    var preGenerationId = pre.getSpec().getGenerationId();
    var curGenerationId = cur.getSpec().getGenerationId();
    /*
     * We only enqueue a Job event when it has either transitioned from NOT having
     * an ID to HAVING an ID, or when the generation ID has changed.
     */
    if ((preId == null && curId != null)
        || (preGenerationId != null && !preGenerationId.equals(curGenerationId))) {
      enqueue(cur);
    }
  }

  private void onModification(ProcessingElement pre, ProcessingElement cur) {
    /*
     * A PE being deleted (one of the previous generation, or of a job being deleted) needs no pod.
     */
    if (cur.getMetadata().getDeletionTimestamp() != null) {
      return;
    }
    /*
     * Grab the job name and check that it still exists.
     */
    var jobName = cur.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY);
    var jobGenerationId = cur.getMetadata().getLabels().get(STREAMS_GENERATION_LABEL_KEY);
    var job = jobStore.getJobWithNameAndGenerationId(jobName, jobGenerationId);
    if (!job.isPresent()) {
      /*
       * If the current PE does NOT contain the service label, then we are
       * deleting it, and we expect that we cannot find a job with a matching
       * generation ID. Only if it does have the service label do we report
       * an error.
       */
      if (cur.getMetadata().getLabels().containsKey(STREAMS_SVC_LABEL_KEY)) {
        LOGGER.error("Job {} with generation ID {} not found", jobName, jobGenerationId);
      }
      return;
    }
    /*
     * Check the launch count, the content ID and the generation ID. If all are the same, then we have nothing
     * to do. If only the generation ID differs, we update the generation ID of the owned pod.
     */
    int preLaunchCount = pre.getSpec().getLaunchCount();
    int curLaunchCount = cur.getSpec().getLaunchCount();
    var preContentId = pre.getSpec().getContentId();
    var curContentId = cur.getSpec().getContentId();
    var preGenerationId = pre.getMetadata().getLabels().get(STREAMS_GENERATION_LABEL_KEY);
    var curGenerationId = cur.getMetadata().getLabels().get(STREAMS_GENERATION_LABEL_KEY);
    /*
     * A PE that keeps running through a live width change (LivePeState) changes its content, or
     * changes it back, in the same launch: its pod stays, and moves to the PE's generation.
     */
    var live = LivePeState.of(cur).isPresent();
    if (preLaunchCount == curLaunchCount && (preContentId.equals(curContentId) || live)) {
      if (!preGenerationId.equals(curGenerationId)) {
        podStore
            .getPodForProcessingElement(pre)
            .ifPresent(pod -> podFactory.updatePodGenerationId(cur, pod));
      }
      return;
    }
    /*
     * Check if the previous pod needs to be deleted. We also check here if the pod needs
     * to be marked as zombie.
     */
    podStore.getPodForProcessingElement(pre).ifPresent(pod -> deletePod(pre, pod));
    /*
     * Request to create new pod.
     */
    enqueue(cur);
  }

  private void onModification(ConfigMap pre, ConfigMap cur) {
    var preGenerationId = pre.getMetadata().getLabels().get(STREAMS_GENERATION_LABEL_KEY);
    var curGenerationId = cur.getMetadata().getLabels().get(STREAMS_GENERATION_LABEL_KEY);
    /*
     * If the generation ID has changed, add the ConfigMap modification to the event queue.
     */
    if (!preGenerationId.equals(curGenerationId)) {
      enqueue(cur);
    }
  }

  private void onModification(HostPool pre, HostPool cur) {
    enqueue(cur);
  }

  /*
   * Deletion methods.
   */

  @Override
  public void onDeletion(AbstractEvent<? extends HasMetadata> event) {
    var resource = event.getResource();
    if (resource instanceof Job) {
      onDeletion((Job) resource);
    } else if (resource instanceof HostPool) {
      onDeletion((HostPool) resource);
    } else if (resource instanceof ConfigMap) {
      onDeletion((ConfigMap) resource);
    } else if (resource instanceof ProcessingElement) {
      onDeletion((ProcessingElement) resource);
    }
  }

  private void onDeletion(Job job) {
    states.remove(job.getMetadata().getName());
  }

  private void onDeletion(HostPool hp) {
    var name = hp.getMetadata().getName();
    var jobName = hp.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY);
    if (jobIsUnknown(jobName)) {
      LOGGER.debug("No such Job {}", jobName);
      return;
    }
    /*
     * The deletion of a HostPool _always_ triggers a reset as there is no control
     * path in the controller where such a deletion is acceptable.
     */
    var state = states.get(jobName);
    if (state == null) {
      return;
    }
    LOGGER.debug(
        "Reset progress for {} Job because of HostPool {} has been deleted", jobName, name);
    state.removeHostPool(name);
    state.getPodDependencies().values().forEach(v -> v.getProgress().reset());
  }

  private void onDeletion(ConfigMap cm) {
    var name = cm.getMetadata().getName();
    var jobName = cm.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY);
    var peId = cm.getMetadata().getLabels().get(STREAMS_PE_LABEL_KEY);
    if (jobOrPeIsUnknown(jobName, peId)) {
      LOGGER.debug("No such Job {} or ProcessingElement {}", jobName, peId);
      return;
    }
    /*
     * The deletion of a ConfigMap triggers a reset only if its generation ID is the same
     * as the owning job. Otherwise, it can be safely ignored as PE delete their old CMs.
     */
    var cmGenerationId = cm.getMetadata().getLabels().get(STREAMS_GENERATION_LABEL_KEY);
    jobStore
        .getJobWithNameAndGenerationId(jobName, cmGenerationId)
        .ifPresent(
            job -> {
              var state = states.get(jobName);
              var podState = state == null ? null : state.getPodDependencies().get(peId);
              if (podState == null) {
                return;
              }
              LOGGER.debug(
                  "Reset progress for PE {}-{} because of a deleted ConfigMap {}",
                  jobName,
                  peId,
                  name);
              podState.setConfigMapReady(false);
              podState.getProgress().reset();
            });
  }

  private void onDeletion(ProcessingElement pe) {
    var jobName = pe.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY);
    var peId = pe.getMetadata().getLabels().get(STREAMS_PE_LABEL_KEY);
    if (jobOrPeIsUnknown(jobName, peId)) {
      LOGGER.debug("No such ProcessingElement {}-{}", jobName, peId);
      podStore.getPodForProcessingElement(pe).ifPresent(client.pods()::delete);
      return;
    }
    /*
     * Check that the job exists.
     */
    var state = states.get(jobName);
    var podState = state == null ? null : state.getPodDependencies().get(peId);
    if (podState == null) {
      return;
    }
    LOGGER.debug("Reset progress for PE {}-{} because it has been deleted", jobName, peId);
    podState.setPeReady(false);
    podState.getProgress().reset();
    state.launched.remove(peId);
  }
}
