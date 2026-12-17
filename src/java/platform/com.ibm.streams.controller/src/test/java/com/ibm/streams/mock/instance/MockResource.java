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

package com.ibm.streams.mock.instance;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.fail;

import com.ibm.streams.controller.bundle.IBundleLoader;
import com.ibm.streams.controller.crds.cros.ConsistentRegionOperator;
import com.ibm.streams.controller.crds.cros.ConsistentRegionOperatorList;
import com.ibm.streams.controller.crds.crs.ConsistentRegion;
import com.ibm.streams.controller.crds.crs.ConsistentRegionList;
import com.ibm.streams.controller.crds.exports.Export;
import com.ibm.streams.controller.crds.exports.ExportController;
import com.ibm.streams.controller.crds.exports.ExportCoordinator;
import com.ibm.streams.controller.crds.exports.ExportList;
import com.ibm.streams.controller.crds.hostpools.HostPool;
import com.ibm.streams.controller.crds.hostpools.HostPoolList;
import com.ibm.streams.controller.crds.hostpools.HostPoolStore;
import com.ibm.streams.controller.crds.imports.Import;
import com.ibm.streams.controller.crds.imports.ImportController;
import com.ibm.streams.controller.crds.imports.ImportCoordinator;
import com.ibm.streams.controller.crds.imports.ImportList;
import com.ibm.streams.controller.crds.jobs.EJobSubmissionStatus;
import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.crds.jobs.JobController;
import com.ibm.streams.controller.crds.jobs.JobList;
import com.ibm.streams.controller.crds.jobs.JobStore;
import com.ibm.streams.controller.crds.jobs.fsm.JobStateMachine;
import com.ibm.streams.controller.crds.pes.ProcessingElement;
import com.ibm.streams.controller.crds.pes.ProcessingElementList;
import com.ibm.streams.controller.crds.pes.ProcessingElementStore;
import com.ibm.streams.controller.crds.pes.instance.ProcessingElementController;
import com.ibm.streams.controller.crds.pes.instance.ProcessingElementCoordinator;
import com.ibm.streams.controller.crds.prs.IParallelRegionCoordinator;
import com.ibm.streams.controller.crds.prs.ParallelRegion;
import com.ibm.streams.controller.crds.prs.ParallelRegionController;
import com.ibm.streams.controller.crds.prs.ParallelRegionCoordinator;
import com.ibm.streams.controller.crds.prs.ParallelRegionList;
import com.ibm.streams.controller.crds.prs.ParallelRegionStore;
import com.ibm.streams.controller.events.GenericEventQueueConsumer;
import com.ibm.streams.controller.executor.DefaultExecutor;
import com.ibm.streams.controller.executor.IExecutor;
import com.ibm.streams.controller.instance.StreamsInstance;
import com.ibm.streams.controller.instance.jobs.CheckpointCleanup;
import com.ibm.streams.controller.instance.jobs.JobLauncher;
import com.ibm.streams.controller.instance.jobs.JobRecovery;
import com.ibm.streams.controller.k8s.configmaps.ConfigMapController;
import com.ibm.streams.controller.k8s.configmaps.ConfigMapFactory;
import com.ibm.streams.controller.k8s.pods.PodStore;
import com.ibm.streams.controller.k8s.pods.pes.PodController;
import com.ibm.streams.controller.k8s.pods.pes.ProcessingElementRelauncher;
import com.ibm.streams.controller.k8s.pods.pes.RelaunchBackoff;
import com.ibm.streams.controller.k8s.pods.pes.fsm.PodStateMachine;
import com.ibm.streams.controller.k8s.services.ServiceController;
import com.ibm.streams.controller.k8s.services.ServiceCoordinator;
import com.ibm.streams.controller.k8s.services.ServiceFactory;
import com.ibm.streams.controller.state.capture.CaptureConverter;
import com.ibm.streams.controller.state.subscription.SubscriptionBoard;
import com.ibm.streams.mock.MockEnvironment;
import com.ibm.streams.mock.MockResourceBase;
import com.ibm.streams.mock.server.KubernetesServer;
import com.ibm.streams.utils.Probe;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ConfigMapList;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaimList;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServiceList;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.PodResource;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.ScalableResource;
import io.fabric8.kubernetes.client.dsl.ServiceResource;
import io.fabric8.kubernetes.client.dsl.internal.VersionUsageUtils;
import io.fabric8.kubernetes.client.dsl.internal.WatchHTTPManager;
import java.io.IOException;
import java.math.BigInteger;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.apache.log4j.Level;
import org.apache.log4j.LogManager;
import org.microbean.kubernetes.controller.Controller;
import org.slf4j.bridge.SLF4JBridgeHandler;

public class MockResource extends MockResourceBase {

  static {
    /*
     * Send JUL log events to SLF4J.
     */
    SLF4JBridgeHandler.removeHandlersForRootLogger();
    SLF4JBridgeHandler.install();
    /*
     * Set the JUL loggers' to the minimum verbosity.
     */
    var loggers = java.util.logging.LogManager.getLogManager().getLoggerNames();
    while (loggers.hasMoreElements()) {
      var logger = java.util.logging.Logger.getLogger(loggers.nextElement());
      logger.setLevel(java.util.logging.Level.OFF);
    }
    /*
     * Set the logging preferences.
     */
    LogManager.getLogger(CheckpointCleanup.class).setLevel(Level.DEBUG);
    LogManager.getLogger(ConfigMapController.class).setLevel(Level.DEBUG);
    LogManager.getLogger(ConfigMapFactory.class).setLevel(Level.DEBUG);
    LogManager.getLogger(Controller.class).setLevel(Level.OFF);
    LogManager.getLogger(DefaultExecutor.class).setLevel(Level.DEBUG);
    LogManager.getLogger(ExportController.class).setLevel(Level.DEBUG);
    LogManager.getLogger(ExportCoordinator.class).setLevel(Level.DEBUG);
    LogManager.getLogger(GenericEventQueueConsumer.class).setLevel(Level.OFF);
    LogManager.getLogger(ImportController.class).setLevel(Level.DEBUG);
    LogManager.getLogger(ImportCoordinator.class).setLevel(Level.DEBUG);
    LogManager.getLogger(JobController.class).setLevel(Level.DEBUG);
    LogManager.getLogger(JobLauncher.class).setLevel(Level.DEBUG);
    LogManager.getLogger(JobRecovery.class).setLevel(Level.DEBUG);
    LogManager.getLogger(JobStateMachine.class).setLevel(Level.DEBUG);
    LogManager.getLogger(KubernetesServer.class).setLevel(Level.INFO);
    LogManager.getLogger(ParallelRegionController.class).setLevel(Level.DEBUG);
    LogManager.getLogger(ParallelRegionCoordinator.class).setLevel(Level.DEBUG);
    LogManager.getLogger(PodController.class).setLevel(Level.DEBUG);
    LogManager.getLogger(PodStateMachine.class).setLevel(Level.DEBUG);
    LogManager.getLogger(Probe.class).setLevel(Level.DEBUG);
    LogManager.getLogger(ProcessingElementController.class).setLevel(Level.DEBUG);
    LogManager.getLogger(ProcessingElementCoordinator.class).setLevel(Level.DEBUG);
    LogManager.getLogger(ProcessingElementRelauncher.class).setLevel(Level.DEBUG);
    LogManager.getLogger(ServiceController.class).setLevel(Level.DEBUG);
    LogManager.getLogger(ServiceCoordinator.class).setLevel(Level.DEBUG);
    LogManager.getLogger(ServiceFactory.class).setLevel(Level.DEBUG);
    LogManager.getLogger(VersionUsageUtils.class).setLevel(Level.OFF);
    LogManager.getLogger(WatchHTTPManager.class).setLevel(Level.OFF);
  }

  private KubernetesServer server;
  private KubernetesClient client;

  private StreamsInstance instance;
  private KubernetesClient controllerClient;
  private IExecutor executor;
  private MockEnvironment env;
  private volatile String checkpointPath;
  private volatile RelaunchBackoff relaunchBackoff = RelaunchBackoff.DEFAULT;
  /* The bundle loader of the controllers, given the controller's client: the mock one if null. */
  private volatile Function<KubernetesClient, IBundleLoader> bundleLoader;

  public MockResource() {}

  /*
   * A controller that launches again PEs whose launches fail after the given backoff.
   */
  public MockResource(RelaunchBackoff backoff) {
    this.relaunchBackoff = backoff;
  }

  private void loadAndCreateCustomResourceDefinition(String fn) {
    client.apiextensions().v1().customResourceDefinitions().load(CRDS_PATH + fn).create();
  }

  @Override
  protected void before() throws IOException {
    /*
     * Create the mock client and server.
     */
    var forkNumber = Integer.parseInt(System.getProperty("surefire.fork.number", "0"));
    server = new KubernetesServer(30000 + forkNumber);
    server.start();
    client = server.createClient();
    /*
     * Add the CRDs.
     */
    loadAndCreateCustomResourceDefinition("streams-cr.yaml");
    loadAndCreateCustomResourceDefinition("streams-cro.yaml");
    loadAndCreateCustomResourceDefinition("streams-export.yaml");
    loadAndCreateCustomResourceDefinition("streams-hostpool.yaml");
    loadAndCreateCustomResourceDefinition("streams-import.yaml");
    loadAndCreateCustomResourceDefinition("streams-job.yaml");
    loadAndCreateCustomResourceDefinition("streams-pe.yaml");
    loadAndCreateCustomResourceDefinition("streams-pr.yaml");
    /*
     * Create and start the instance.
     */
    startController(new DefaultExecutor());
  }

  @Override
  protected void after() {
    /*
     * Close the instance and stop the server.
     */
    stopController();
    server.stop();
    /*
     * Hint the JVM to start a garbage collection.
     */
    System.gc();
  }

  /*
   * Start a controller (a Streams instance with its own client, stores and state machines) over
   * the resources of the mock server, as a new controller pod would.
   */
  public void startController(IExecutor executor) {
    if (instance != null) {
      fail("A controller runs already");
    }
    /*
     * Create the mock environment.
     */
    var cTime = Instant.now();
    controllerClient = server.createClient();
    env = new MockEnvironment(APPS_PATH);
    env.setCheckpointPath(checkpointPath);
    env.setRelaunchBackoff(relaunchBackoff);
    env.setTlsSecret(tlsSecret);
    env.setTelemetry(telemetry);
    env.setJobApiTokens(jobApiTokens);
    env.setDataPlaneTls(dataPlaneTls);
    if (dataTlsDurations != null) {
      env.setDataTlsDurations(
          dataTlsDurations[0],
          dataTlsDurations[1],
          dataTlsDurations[2],
          dataTlsDurations[3],
          dataTlsDurations[4]);
    }
    env.setDataTlsCrlDuration(dataTlsCrlDuration);
    env.setDataTlsCaRotation(dataTlsCaRotation);
    if (bundleLoader != null) {
      env.setBundleLoader(bundleLoader.apply(controllerClient));
    }
    /*
     * Create the instance.
     */
    this.executor = executor;
    instance = new StreamsInstance(controllerClient, executor, KUBE_NAMESPACE, env, cTime);
    /*
     * Start the controllers. They may throw an exception.
     */
    try {
      instance.start();
    } catch (IOException e) {
      fail("Exception on instance start: " + e);
    }
    /* As Main once the REST API serves (this one has none: tests start their own). */
    instance.serving();
    /*
     * We sleep for one second because sometimes the JobController creation time ends up being the same.
     * The jobs that exist are resumed once the controllers have their first list.
     */
    try {
      TimeUnit.SECONDS.sleep(1);
      if (!instance.getJobRecovery().awaitReady(60, TimeUnit.SECONDS)) {
        fail("The controllers did not get their first list");
      }
    } catch (InterruptedException ignored) {
    }
  }

  /*
   * Stop the controller, as when its pod is deleted: its watches and state machines stop, and what
   * it has not done yet is never done. The steps a PausingExecutor holds fail.
   */
  public void stopController() {
    if (instance == null) {
      return;
    }
    try {
      instance.close();
    } catch (IOException e) {
      fail("Exception on instance stop: " + e);
    }
    if (executor instanceof PausingExecutor) {
      ((PausingExecutor) executor).stop();
    }
    controllerClient.close();
    instance = null;
  }

  /*
   * Replace the controller by a new one, after a second: what a restart of the controller pod
   * does. The new controller finds the resources the previous one left.
   */
  public void restartController(IExecutor executor) {
    stopController();
    try {
      TimeUnit.SECONDS.sleep(1);
    } catch (InterruptedException ignored) {
    }
    startController(executor);
  }

  public void restartController() {
    restartController(new DefaultExecutor());
  }

  /*
   * The controller's host path for the checkpoints of the jobs that name no checkpoint store
   * (STREAMS_CHECKPOINT_PATH): none unless set, here or before the controller starts.
   */
  public void setCheckpointPath(String path) {
    checkpointPath = path;
    if (env != null) {
      env.setCheckpointPath(path);
    }
  }

  /*
   * The bundle loader of the controller that runs and of those that start later, made with the
   * controller's client: the mock loader (the bundle's name gives its ADL) unless set.
   */
  public void setBundleLoader(Function<KubernetesClient, IBundleLoader> loader) {
    bundleLoader = loader;
    if (env != null && controllerClient != null) {
      env.setBundleLoader(loader.apply(controllerClient));
    }
  }

  /*
   * STREAMS_TLS_SECRET of the controller that runs and of those that start later: none (no TLS)
   * unless set.
   */
  public void setTlsSecret(String secret) {
    tlsSecret = secret;
    if (env != null) {
      env.setTlsSecret(secret);
    }
  }

  /*
   * The telemetry settings that the consistent region operators get (TelemetryPodConfig) of the
   * controller that runs and of those that start later: none unless set.
   */
  public void setTelemetry(com.ibm.streams.controller.telemetry.TelemetryPodConfig config) {
    telemetry = config;
    if (env != null) {
      env.setTelemetry(config);
    }
  }

  /* Tests: secrets of the installation by name, for the controller that runs. */
  public void setProtectedSecrets(java.util.Set<String> names) {
    env.setProtectedSecrets(names);
  }

  private volatile String tlsSecret;
  private volatile com.ibm.streams.controller.telemetry.TelemetryPodConfig telemetry =
      com.ibm.streams.controller.telemetry.TelemetryPodConfig.none();

  /*
   * STREAMS_API_JOB_TOKENS of the controller that runs and of those that start later: on unless
   * set.
   */
  public void setJobApiTokens(boolean value) {
    jobApiTokens = value;
    if (env != null) {
      env.setJobApiTokens(value);
    }
  }

  private volatile boolean jobApiTokens = true;

  /*
   * STREAMS_DATA_TLS of the controller that runs and of those that start later: off unless set.
   */
  public void setDataPlaneTls(boolean value) {
    dataPlaneTls = value;
    if (env != null) {
      env.setDataPlaneTls(value);
    }
  }

  private volatile boolean dataPlaneTls;

  /*
   * The data-plane certificates' validity, renewal, the CA's validity, the switch delay and the
   * overlap, of the controller that runs and of those that start later.
   */
  public void setDataTlsDurations(java.time.Duration... durations) {
    dataTlsDurations = durations.clone();
    if (env != null) {
      env.setDataTlsDurations(durations[0], durations[1], durations[2], durations[3], durations[4]);
    }
  }

  private volatile java.time.Duration[] dataTlsDurations;

  /* The CRLs' validity, of the controller that runs and of those that start later. */
  public void setDataTlsCrlDuration(java.time.Duration duration) {
    dataTlsCrlDuration = duration;
    if (env != null) {
      env.setDataTlsCrlDuration(duration);
    }
  }

  private volatile java.time.Duration dataTlsCrlDuration;

  /* tls.dataPlane.caRotation of the controller that runs and of those that start later. */
  public void setDataTlsCaRotation(String value) {
    dataTlsCaRotation = value;
    if (env != null) {
      env.setDataTlsCaRotation(value);
    }
  }

  private volatile String dataTlsCaRotation;

  /* STREAMS_INSECURE_REGISTRIES of the controller that runs. */
  public void setInsecureRegistries(String registries) {
    if (env != null) {
      env.setInsecureRegistries(registries);
    }
  }

  /* The client of the tests (not the controller's). */
  public KubernetesClient getClient() {
    assertNotNull(client);
    return client;
  }

  /*
   * When the controller launches again PEs whose launches fail: RelaunchBackoff.DEFAULT unless set
   * before the controller starts (it keeps the value across restarts).
   */
  public void setRelaunchBackoff(RelaunchBackoff backoff) {
    relaunchBackoff = backoff;
  }

  public NonNamespaceOperation<
          io.fabric8.kubernetes.api.model.Event,
          io.fabric8.kubernetes.api.model.EventList,
          Resource<io.fabric8.kubernetes.api.model.Event>>
      getEventClient() {
    assertNotNull(client);
    return client.v1().events().inNamespace(KUBE_NAMESPACE);
  }

  public NonNamespaceOperation<Export, ExportList, Resource<Export>> getExportClient() {
    assertNotNull(client);
    return client.resources(Export.class, ExportList.class).inNamespace(KUBE_NAMESPACE);
  }

  public NonNamespaceOperation<Import, ImportList, Resource<Import>> getImportClient() {
    assertNotNull(client);
    return client.resources(Import.class, ImportList.class).inNamespace(KUBE_NAMESPACE);
  }

  public NonNamespaceOperation<HostPool, HostPoolList, Resource<HostPool>> getHostPoolClient() {
    assertNotNull(client);
    return client.resources(HostPool.class, HostPoolList.class).inNamespace(KUBE_NAMESPACE);
  }

  public NonNamespaceOperation<ParallelRegion, ParallelRegionList, Resource<ParallelRegion>>
      getParallelRegionClient() {
    assertNotNull(client);
    return client
        .resources(ParallelRegion.class, ParallelRegionList.class)
        .inNamespace(KUBE_NAMESPACE);
  }

  public NonNamespaceOperation<Job, JobList, Resource<Job>> getJobClient() {
    assertNotNull(client);
    return client.resources(Job.class, JobList.class).inNamespace(KUBE_NAMESPACE);
  }

  public NonNamespaceOperation<
          ProcessingElement, ProcessingElementList, Resource<ProcessingElement>>
      getPeClient() {
    assertNotNull(client);
    return client
        .resources(ProcessingElement.class, ProcessingElementList.class)
        .inNamespace(KUBE_NAMESPACE);
  }

  public NonNamespaceOperation<ConsistentRegion, ConsistentRegionList, Resource<ConsistentRegion>>
      getCRClient() {
    assertNotNull(client);
    return client
        .resources(ConsistentRegion.class, ConsistentRegionList.class)
        .inNamespace(KUBE_NAMESPACE);
  }

  public NonNamespaceOperation<
          ConsistentRegionOperator,
          ConsistentRegionOperatorList,
          Resource<ConsistentRegionOperator>>
      getCROClient() {
    assertNotNull(client);
    return client
        .resources(ConsistentRegionOperator.class, ConsistentRegionOperatorList.class)
        .inNamespace(KUBE_NAMESPACE);
  }

  public NonNamespaceOperation<Pod, PodList, PodResource> getPodClient() {
    assertNotNull(client);
    return client.pods().inNamespace(KUBE_NAMESPACE);
  }

  public NonNamespaceOperation<
          io.fabric8.kubernetes.api.model.batch.v1.Job,
          io.fabric8.kubernetes.api.model.batch.v1.JobList,
          ScalableResource<io.fabric8.kubernetes.api.model.batch.v1.Job>>
      getBatchJobClient() {
    assertNotNull(client);
    return client.batch().v1().jobs().inNamespace(KUBE_NAMESPACE);
  }

  public NonNamespaceOperation<
          PersistentVolumeClaim, PersistentVolumeClaimList, Resource<PersistentVolumeClaim>>
      getClaimClient() {
    assertNotNull(client);
    return client.persistentVolumeClaims().inNamespace(KUBE_NAMESPACE);
  }

  public NonNamespaceOperation<ConfigMap, ConfigMapList, Resource<ConfigMap>> getConfigMapClient() {
    assertNotNull(client);
    return client.configMaps().inNamespace(KUBE_NAMESPACE);
  }

  public NonNamespaceOperation<Service, ServiceList, ServiceResource<Service>> getServiceClient() {
    assertNotNull(client);
    return client.services().inNamespace(KUBE_NAMESPACE);
  }

  public Deployment getDeployment(String name) {
    assertNotNull(client);
    return client.apps().deployments().inNamespace(KUBE_NAMESPACE).withName(name).get();
  }

  public void deleteDeployment(String name) {
    assertNotNull(client);
    client.apps().deployments().inNamespace(KUBE_NAMESPACE).withName(name).delete();
  }

  public void assertParallelRegionWidth(String jobName, String alias, int width) {
    Probe.watchUntil(
        "ParallelRegionWidth",
        60,
        () ->
            getParallelRegionStore()
                .getParallelRegionWithAlias(jobName, alias)
                .map(p -> p.getSpec().getWidth().intValueExact())
                .orElse(-1),
        width);
  }

  public void assertParallelRegionSize(int size) {
    Probe.watchUntil(
        "ParallelRegionSize", 60, () -> getParallelRegionClient().list().getItems().size(), size);
    Probe.watchUntil("ParallelRegionSize", 60, () -> getParallelRegionStore().size(), size);
  }

  public void assertJobSubmitted(String name, int delayInSec) {
    Probe.watchUntil(
        "JobSubmitted",
        delayInSec,
        () ->
            getJobStore()
                .getJobWithName(name)
                .map(e -> e.getSpec().getStatus())
                .orElse(EJobSubmissionStatus.Unknown),
        EJobSubmissionStatus.Submitted);
  }

  public void assertJobSubmitted(String name, BigInteger generationId, int delayInSec) {
    Probe.watchUntil(
        "JobSubmitted",
        delayInSec,
        () ->
            getJobStore()
                .getJobWithNameAndGenerationId(name, generationId)
                .map(e -> e.getSpec().getStatus())
                .orElse(EJobSubmissionStatus.Unknown),
        EJobSubmissionStatus.Submitted);
  }

  public void assertJobSize(int size) {
    Probe.watchUntil("JobSize", 60, () -> getJobClient().list().getItems().size(), size);
  }

  public void assertPeLaunchCount(String name, int launchCount, int delayInSec) {
    Probe.watchUntil(
        "PeLaunchCount",
        delayInSec,
        () ->
            getPeClient().list().getItems().stream()
                .filter(e -> e.getMetadata().getName().equals(name))
                .findFirst()
                .map(e -> e.getSpec().getLaunchCount())
                .orElse(-1),
        launchCount);
  }

  public void assertPeSize(int size) {
    Probe.watchUntil("PeSize", 60, () -> getPeClient().list().getItems().size(), size);
  }

  public void assertPodSize(int size) {
    Probe.watchUntil("PodSize", 60, () -> getPodClient().list().getItems().size(), size);
  }

  /*
   * The config maps of the jobs: not those the controller keeps for itself (the next job ID, the
   * records of the checkpoints to delete).
   */
  public void assertConfigMapSize(int size) {
    Probe.watchUntil(
        "ConfigMapSize",
        60,
        () ->
            (int)
                getConfigMapClient().list().getItems().stream()
                    .filter(
                        cm -> {
                          var labels = cm.getMetadata().getLabels();
                          var svc = labels == null ? null : labels.get("svc");
                          return !"job-ids".equals(svc) && !"checkpoint-cleanup".equals(svc);
                        })
                    .count(),
        size);
  }

  public void assertServiceSize(int size) {
    Probe.watchUntil("ServiceSize", 60, () -> getServiceClient().list().getItems().size(), size);
  }

  public void assertImportSize(int size) {
    Probe.watchUntil("ImportSize", 60, () -> getImportClient().list().getItems().size(), size);
  }

  public void assertExportSize(int size) {
    Probe.watchUntil("ExportSize", 60, () -> getExportClient().list().getItems().size(), size);
  }

  public IParallelRegionCoordinator getParallelRegionCoordinator() {
    assertNotNull(this.instance.getParallelRegionCoordinator());
    return this.instance.getParallelRegionCoordinator();
  }

  public SubscriptionBoard getSubscriptionBoard() {
    return this.instance.getSubscriptionBoard();
  }

  public HostPoolStore getHostPoolStore() {
    return this.instance.getHostPoolStore();
  }

  public CaptureConverter getCaptureConverter() {
    return this.instance.getCaptureConverter();
  }

  public ParallelRegionStore getParallelRegionStore() {
    assertNotNull(this.instance.getParallelRegionStore());
    return this.instance.getParallelRegionStore();
  }

  public JobStore getJobStore() {
    assertNotNull(this.instance.getJobStore());
    return this.instance.getJobStore();
  }

  public ProcessingElementStore getProcessingElementStore() {
    assertNotNull(this.instance.getProcessingElementStore());
    return this.instance.getProcessingElementStore();
  }

  /* Requests that the API server refuses (method, path) -> status, or null: none. */
  public void setApiRefusal(java.util.function.BiFunction<String, String, Integer> refusal) {
    server.setRefusal(refusal);
  }

  /* The controller that runs. */
  public StreamsInstance getInstance() {
    assertNotNull(this.instance);
    return this.instance;
  }

  public PodStore getPodStore() {
    assertNotNull(this.instance.getPodStore());
    return this.instance.getPodStore();
  }
}
