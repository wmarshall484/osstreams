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

package com.ibm.streams.controller.k8s.pods.pes;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_CHECKPOINT_MOUNT_PATH;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_DOMAIN_ID;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_REDIS_CONFIG_ANNOTATION_KEY;

import com.ibm.streams.controller.bundle.oci.BundlePin;
import com.ibm.streams.controller.bundle.oci.OciBundleLoader;
import com.ibm.streams.controller.bundle.oci.OciReference;
import com.ibm.streams.controller.bundle.oci.RegistryHttp;
import com.ibm.streams.controller.crds.hostpools.HostPool;
import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.crds.pes.CheckpointDataStoreSpec;
import com.ibm.streams.controller.crds.pes.ProcessingElement;
import com.ibm.streams.controller.crds.pes.ProcessingElementSpec;
import com.ibm.streams.controller.instance.jobs.JobLauncher;
import com.ibm.streams.controller.instance.jobs.JobTokens;
import com.ibm.streams.controller.k8s.pods.ConfigMapVolumeBinder;
import com.ibm.streams.controller.k8s.pods.HostPathVolumeBinder;
import com.ibm.streams.controller.k8s.pods.KubernetesLabels;
import com.ibm.streams.controller.k8s.pods.NodeAffinityMaker;
import com.ibm.streams.controller.k8s.pods.PersistentVolumeClaimBinder;
import com.ibm.streams.controller.k8s.pods.PodAffinityLabels;
import com.ibm.streams.controller.k8s.pods.PodAntiAffinityLabels;
import com.ibm.streams.controller.k8s.pods.SecretVolumeBinder;
import com.ibm.streams.controller.k8s.pods.VolumeMountBinder;
import com.ibm.streams.controller.k8s.utils.SecretEnvVars;
import com.ibm.streams.controller.k8s.utils.SecurityContexts;
import com.ibm.streams.controller.tls.DataPlaneTls;
import com.ibm.streams.controller.tls.TlsVolumes;
import com.ibm.streams.controller.utils.CommonEnvironment;
import io.fabric8.kubernetes.api.model.Affinity;
import io.fabric8.kubernetes.api.model.Capabilities;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.ExecAction;
import io.fabric8.kubernetes.api.model.LocalObjectReference;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.PodDNSConfig;
import io.fabric8.kubernetes.api.model.PodDNSConfigOptionBuilder;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.Probe;
import io.fabric8.kubernetes.api.model.SecurityContext;
import io.fabric8.kubernetes.api.model.SecurityContextBuilder;
import io.fabric8.kubernetes.api.model.Volume;
import io.fabric8.kubernetes.api.model.VolumeBuilder;
import io.fabric8.kubernetes.api.model.VolumeMount;
import io.fabric8.kubernetes.api.model.VolumeMountBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.apache.commons.validator.routines.InetAddressValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class PodSpecBuilder {

  private static final Logger logger = LoggerFactory.getLogger(PodSpecBuilder.class);

  /*
   * The PE pods of a job whose bundle comes from an OCI registry pull it in an init container, by
   * the digest the job is pinned to, into an emptyDir volume that the PE container reads.
   */
  /* The PE container's heap allocator (streams-allocator): mimalloc or glibc. */
  public static final String ALLOCATOR_ENV = "STREAMS_ALLOCATOR";

  public static final String BUNDLE_INIT_CONTAINER = "bundle";
  public static final String BUNDLE_VOLUME = "bundle-volume";
  public static final String BUNDLE_DIRECTORY = "/bundle";
  public static final String BUNDLE_FILE = BUNDLE_DIRECTORY + "/bundle.sab";
  public static final String BUNDLE_PULL_PROGRAM = "/system/impl/bin/streams-k8s-bundle-pull";
  /*
   * The job's registry credentials (spec.bundle.secret, kubernetes.io/dockerconfigjson): a volume
   * that the init container alone mounts.
   */
  public static final String REGISTRY_CREDENTIALS_VOLUME = "registry-credentials-volume";
  public static final String REGISTRY_CREDENTIALS_DIRECTORY = "/etc/streams/registry";
  public static final String REGISTRY_CREDENTIALS_FILE =
      REGISTRY_CREDENTIALS_DIRECTORY + "/config.json";
  private static final String DOCKER_CONFIG_JSON = ".dockerconfigjson";
  /*
   * The CA certificates of registries (the controller's config map or secret): a volume that the
   * init container alone mounts.
   */
  public static final String REGISTRY_CA_VOLUME = "registry-ca-volume";
  public static final String REGISTRY_CA_DIRECTORY = "/etc/streams/registry-ca";
  public static final String REGISTRY_CA_FILE = REGISTRY_CA_DIRECTORY + "/ca.crt";

  private final KubernetesClient client;
  private final ProcessingElementSpec peSpec;
  private final ObjectMeta peMeta;
  private final CommonEnvironment env;
  private final String jobName;
  private final String jobUid;
  /* The secret of the job's token for the REST APIs (JobTokens), with job tokens on. */
  private Optional<String> apiTokenSecret = Optional.empty();
  /* The secret of the job's data-plane TLS certificate (DataPlaneTls), with data-plane TLS on. */
  private Optional<String> dataTlsSecret = Optional.empty();
  /* The trace context of the PE's launch (PeTraces.env): none with telemetry off. */
  private Map<String, String> traceContext = Map.of();
  /* Why a secret that the job names is not mounted (ProtectedSecrets): the pod is not created. */
  private final List<String> refusals = new ArrayList<>();
  private final VolumeMountBinder peConfigVolume;
  private final VolumeMountBinder jobConfigVolume;
  private final String redisConfig;
  private final Optional<VolumeMountBinder> dataVolume;
  private final Optional<VolumeMountBinder> checkpointVolume;
  private final Optional<VolumeMountBinder> appPropertiesSecretVolume;
  private final Optional<VolumeMountBinder> restrictedPropertiesSecretVolume;
  private final PodAffinityLabels podAffinities;
  private final PodAntiAffinityLabels podAntiAffinities;
  private final KubernetesLabels isolationLabels;
  private final Optional<NodeAffinityMaker> nodeAffinities;
  /* What the job's bundle is pinned to, if it comes from a registry, and its registry secret. */
  private final Optional<BundlePin> bundlePin;
  private final Optional<String> registrySecret;

  public PodSpecBuilder(
      KubernetesClient client,
      Job job,
      ProcessingElement pe,
      ConfigMap cm,
      HostPool hp,
      CommonEnvironment env) {
    this.client = client;
    this.peSpec = pe.getSpec();
    this.peMeta = pe.getMetadata();
    this.env = env;
    this.jobName = peMeta.getLabels().get(STREAMS_JOB_LABEL_KEY);
    this.jobUid = job.getMetadata().getUid();
    this.peConfigVolume =
        new ConfigMapVolumeBinder("pe-config-volume", cm.getMetadata().getName())
            .addMount("/etc/config/pe");
    this.jobConfigVolume =
        new ConfigMapVolumeBinder("job-config-volume", jobName).addMount("/etc/config/job");
    this.podAffinities = new PodAffinityLabels();
    this.podAntiAffinities = new PodAntiAffinityLabels();
    this.isolationLabels = new KubernetesLabels("hostisolation");
    /*
     * The bundle of a job pinned to a bundle of a registry: pulled by the pod, by digest.
     */
    this.bundlePin =
        env.pesPullBundles() ? JobLauncher.getBundlePin(job) : Optional.<BundlePin>empty();
    this.registrySecret =
        Optional.ofNullable(job.getSpec().getBundle())
            .map(b -> b.getSecret())
            .filter(s -> !s.isEmpty())
            .filter(s -> allowed("spec.bundle.secret", s));
    /*
     * Redis configuration. Can be null.
     */
    this.redisConfig = job.getMetadata().getAnnotations().get(STREAMS_REDIS_CONFIG_ANNOTATION_KEY);
    /*
     * Data volume.
     */
    if (peSpec.getDataVolumeClaim() != null && peSpec.getDataVolumeClaim().getName() != null) {
      var c = peSpec.getDataVolumeClaim();
      var v =
          new PersistentVolumeClaimBinder("data-volume", c.getName())
              .addMount("/data", c.getSubPath());
      this.dataVolume = Optional.of(v);
    } else if (peSpec.getDataPath() != null) {
      var v = new HostPathVolumeBinder("data-volume", peSpec.getDataPath()).addMount("/data");
      this.dataVolume = Optional.of(v);
    } else if (env.getDataPath().isPresent()) {
      var v = new HostPathVolumeBinder("data-volume", env.getDataPath().get()).addMount("/data");
      this.dataVolume = Optional.of(v);
    } else {
      this.dataVolume = Optional.empty();
    }
    /*
     * Checkpoint volume.
     */
    var ckptStore = peSpec.getCheckpointDataStore();
    if (ckptStore != null && ckptStore.getFileSystem() != null) {
      if (ckptStore.getFileSystem().getVolumeClaim() != null) {
        var c = ckptStore.getFileSystem().getVolumeClaim();
        var b = new PersistentVolumeClaimBinder("checkpoint-volume", c.getName());
        var v = b.addMount(STREAMS_CHECKPOINT_MOUNT_PATH, c.getSubPath());
        this.checkpointVolume = Optional.of(v);
      } else if (ckptStore.getFileSystem().getPath() != null) {
        var b = new HostPathVolumeBinder("checkpoint-volume", ckptStore.getFileSystem().getPath());
        var v = b.addMount(STREAMS_CHECKPOINT_MOUNT_PATH);
        this.checkpointVolume = Optional.of(v);
      } else if (env.getCheckpointPath().isPresent()) {
        var b = new HostPathVolumeBinder("checkpoint-volume", env.getCheckpointPath().get());
        var v = b.addMount(STREAMS_CHECKPOINT_MOUNT_PATH);
        this.checkpointVolume = Optional.of(v);
      } else {
        this.checkpointVolume = Optional.empty();
      }
    } else if (usesDefaultCheckpointPath(ckptStore)) {
      /*
       * A job that names no checkpoint store checkpoints to the controller's host path, if any.
       */
      var b = new HostPathVolumeBinder("checkpoint-volume", env.getCheckpointPath().get());
      var v = b.addMount(STREAMS_CHECKPOINT_MOUNT_PATH);
      this.checkpointVolume = Optional.of(v);
    } else {
      this.checkpointVolume = Optional.empty();
    }
    /*
     * App Restricted properties secret volume.
     */
    if (peSpec.getAppPropertiesSecret() != null
        && allowed("appPropertiesSecret", peSpec.getAppPropertiesSecret())) {
      var v =
          new SecretVolumeBinder("app-properties-secret-volume", peSpec.getAppPropertiesSecret());
      v.addMount("/etc/config/app");
      this.appPropertiesSecretVolume = Optional.of(v);
    } else {
      this.appPropertiesSecretVolume = Optional.empty();
    }
    /*
     * Restricted properties secret volume.
     */
    if (peSpec.getRestrictedPropertiesSecret() != null
        && allowed("restrictedPropertiesSecret", peSpec.getRestrictedPropertiesSecret())) {
      var v =
          new SecretVolumeBinder(
                  "restricted-properties-secret-volume", peSpec.getRestrictedPropertiesSecret())
              .addMount("/etc/config/restricted");
      this.restrictedPropertiesSecretVolume = Optional.of(v);
    } else {
      this.restrictedPropertiesSecretVolume = Optional.empty();
    }
    /*
     * Host colocations.
     */
    if (!peSpec.getPlacement().getCoLocations().isEmpty()) {
      podAffinities.addSymmetric("hostcolocation");
      peSpec
          .getPlacement()
          .getCoLocations()
          .forEach(co -> podAffinities.addSymmetricLabel("hostcolocation", co));
    }
    /*
     * Host exlocations.
     */
    if (!peSpec.getPlacement().getExLocations().isEmpty()) {
      podAntiAffinities.addSymmetric("hostexlocation");
      peSpec
          .getPlacement()
          .getExLocations()
          .forEach(ex -> podAntiAffinities.addSymmetricLabel("hostexlocation", ex));
    }
    /*
     * Host isolation labels and anti-affinities. Isolation labels are so that PEs which have an
     * anti-affinity spec due to their isolation request will not execute with us. And if this PE
     * has an isolations request, we add our own anti-affinity spec.
     */
    if (!peSpec.getPlacement().getIsolationLabels().isEmpty()) {
      peSpec.getPlacement().getIsolationLabels().forEach(isolationLabels::add);
    }
    if (peSpec.getPlacement().getIsolation() != null) {
      podAntiAffinities
          .addAsymmetric("hostisolation")
          .addAsymmetricLabel("hostisolation", peSpec.getPlacement().getIsolation());
    }
    /*
     * Hostpools.
     */
    if (peSpec.getPlacement().getHostPoolLocation() != null) {
      var inPoolIndex = peSpec.getPlacement().getHostPoolLocation().getInpoolIndex();
      /*
       * Hostpools with explicit hosts are not tagged, and tagged hostpools do not specify
       * explicit hosts. Hence, we can safely consider both cases separately.
       */
      if (!hp.getSpec().getHostpool().getHosts().isEmpty()) {
        // TODO: handle explicitly named hostpools
        nodeAffinities = Optional.empty();
      } else if (!hp.getSpec().getHostpool().getTags().isEmpty()) {
        if (inPoolIndex == null) {
          nodeAffinities = Optional.of(new NodeAffinityMaker());
          hp.getSpec().getHostpool().getTags().forEach(tag -> nodeAffinities.get().add(tag));
        } else {
          // TODO: handle when a user requested a specific host in a tagged pool, for
          // example `host(myHostPool[2])`.
          nodeAffinities = Optional.empty();
        }
      } else {
        nodeAffinities = Optional.empty();
      }
    } else {
      nodeAffinities = Optional.empty();
    }
  }

  /*
   * A secret of the installation (ProtectedSecrets) is never mounted into a PE: the submission
   * refuses jobs that name one; for a job accepted earlier, the spec gets no such volume, and
   * getRefusals() says why (the pod state machine then creates no pod, and says so on the job).
   */
  public List<String> getRefusals() {
    return List.copyOf(refusals);
  }

  /*
   * The secret of the job's token (JobTokens): with job tokens on, the PE gets its token from it,
   * and none without it (never the instance's: the pod state machine holds a PE whose job has no
   * token yet).
   */
  public PodSpecBuilder withApiTokenSecret(Optional<String> secret) {
    this.apiTokenSecret = secret;
    return this;
  }

  /*
   * The secret of the job's data-plane TLS certificate (DataPlaneTls): with data-plane TLS on, the
   * PE container mounts it and its connections to other PEs use TLS; without it, they do not
   * (the pod state machine holds a PE whose job has no certificate yet).
   */
  public PodSpecBuilder withDataTlsSecret(Optional<String> secret) {
    this.dataTlsSecret = secret;
    return this;
  }

  /*
   * The trace context of the PE's launch (TRACEPARENT, TRACESTATE: PeTraces.env), which the PE sends
   * with its requests to the controller's REST API; none when telemetry is off.
   */
  public PodSpecBuilder withTraceContext(Map<String, String> context) {
    this.traceContext = Map.copyOf(context);
    return this;
  }

  private boolean allowed(String field, String secret) {
    var why = env.secretRefusal(peMeta.getNamespace(), secret);
    if (why.isPresent()) {
      refusals.add(
          field + " names the secret " + secret + ", which a job may not use: " + why.get());
      return false;
    }
    return true;
  }

  private List<VolumeMount> buildVolumeMounts() {
    List<VolumeMount> mounts = new ArrayList<>();
    if (bundlePin.isPresent()) {
      mounts.add(
          new VolumeMountBuilder()
              .withName(BUNDLE_VOLUME)
              .withMountPath(BUNDLE_DIRECTORY)
              .withReadOnly(true)
              .build());
    }
    /*
     * The CA bundle of the REST APIs and of the bundle repository, which the PE (libcurl) and its
     * bootstrap trust: certificates alone, from the controller's config map, no secret.
     */
    if (env.getTlsSecret().isPresent()) {
      mounts.add(TlsVolumes.caMount());
    }
    /*
     * The job's data-plane certificate, its key and the CAs to trust, and the CRLs of the data
     * plane (a config map): the PE container only (not the init container).
     */
    if (dataTlsSecret.isPresent()) {
      mounts.add(DataPlaneTls.mount());
      mounts.add(DataPlaneTls.crlMount());
    }
    mounts.addAll(peConfigVolume.getMounts());
    mounts.addAll(jobConfigVolume.getMounts());
    dataVolume.ifPresent(v -> mounts.addAll(v.getMounts()));
    checkpointVolume.ifPresent(v -> mounts.addAll(v.getMounts()));
    appPropertiesSecretVolume.ifPresent(v -> mounts.addAll(v.getMounts()));
    restrictedPropertiesSecretVolume.ifPresent(v -> mounts.addAll(v.getMounts()));
    return mounts;
  }

  private List<Volume> buildVolumes() {
    List<Volume> volumes = new ArrayList<>();
    if (bundlePin.isPresent()) {
      volumes.add(
          new VolumeBuilder().withName(BUNDLE_VOLUME).withNewEmptyDir().endEmptyDir().build());
      /*
       * Optional: without the secret (deleted since the submission), the init container says so
       * and fails, instead of the pod waiting for the volume.
       */
      registrySecret.ifPresent(
          secret ->
              volumes.add(
                  new VolumeBuilder()
                      .withName(REGISTRY_CREDENTIALS_VOLUME)
                      .withNewSecret()
                      .withSecretName(secret)
                      .withOptional(true)
                      .addNewItem()
                      .withKey(DOCKER_CONFIG_JSON)
                      .withPath("config.json")
                      .endItem()
                      .endSecret()
                      .build()));
      registryCaVolume().ifPresent(volumes::add);
    }
    if (env.getTlsSecret().isPresent()) {
      volumes.add(TlsVolumes.caVolume());
    }
    dataTlsSecret.ifPresent(secret -> volumes.add(DataPlaneTls.volume(secret)));
    dataTlsSecret.ifPresent(
        secret -> volumes.add(DataPlaneTls.crlVolume(env.getDataTlsCrlConfigMap())));
    volumes.add(peConfigVolume.build());
    volumes.add(jobConfigVolume.build());
    dataVolume.ifPresent(v -> volumes.add(v.build()));
    checkpointVolume.ifPresent(v -> volumes.add(v.build()));
    appPropertiesSecretVolume.ifPresent(v -> volumes.add(v.build()));
    restrictedPropertiesSecretVolume.ifPresent(v -> volumes.add(v.build()));
    return volumes;
  }

  private List<EnvVar> buildContainerEnvironment() {
    /*
     * Build the default environment.
     */
    var result =
        Arrays.stream(
                new String[][] {
                  {"STREAMS_DOMAIN_ID", STREAMS_DOMAIN_ID},
                  {"STREAMS_INITIAL_TRACE_LEVEL", peSpec.getRuntimeTraceLevel()},
                  {"STREAMS_INSTALL", env.getStreamsInstall()},
                  {"STREAMS_INSTANCE_ID", peMeta.getNamespace()},
                  {"STREAMS_JOB_NAME", jobName},
                  {"STREAMS_NS", "K8S:"},
                  {"STREAMS_PE_ID", peSpec.getId().toString()},
                  {"STREAMS_PE_LAUNCH_COUNT", Integer.toString(peSpec.getLaunchCount())},
                  {"STREAMS_PE_NAME", peMeta.getName()},
                  {"STREAMS_PE_USE_VALGRIND", Boolean.toString(peSpec.isRunWithValgrind())},
                  {"STREAMS_SAB_NAME", peSpec.getBundleName()}
                })
            .map(e -> new EnvVar(e[0], e[1], null))
            .collect(Collectors.toCollection(LinkedList::new));
    /*
     * The security of the connections to other PEs: mutual TLS 1.3 with the job's certificate
     * (DataPlaneTls), or none. The installation's setting, not the job's transportSecurityType
     * (whose key the controller put in the job's config map): a job that asks for it is refused
     * when data-plane TLS is off, and the PEs of one accepted earlier get no pod.
     */
    result.addAll(DataPlaneTls.env(dataTlsSecret.isPresent()));
    if (bundlePin.isPresent()) {
      /*
       * The bundle that the init container pulled: the bootstrap needs neither the bundle
       * repository nor its password.
       */
      result.add(new EnvVar("STREAMS_SAB_FILE", BUNDLE_FILE, null));
    } else {
      /*
       * The password of the bundle repository, for the redis-cli of the bootstrap: a reference to
       * its secret, never the value (the bootstrap removes it from the PE's environment).
       */
      env.getRepositorySecret()
          .ifPresent(
              secret ->
                  result.add(
                      SecretEnvVars.of(
                          "REDISCLI_AUTH", secret, CommonEnvironment.REPOSITORY_SECRET_KEY)));
    }
    /*
     * The token of the REST API, which the PE sends with every request to the controller and to
     * the consistent region operator, from the start to the end: its job's (JobTokens), which
     * reaches its own job only, or with job tokens off the instance's. A reference to the secret,
     * never the value. The bootstrap keeps it, so the application can read it too.
     */
    JobTokens.peEnv(env, apiTokenSecret).ifPresent(result::add);
    /*
     * The heap allocator of the PE, when the chart names one (processingElements.allocator); the
     * bootstrap preloads it (streams-allocator). Without, the image's default.
     */
    env.getPeAllocator()
        .ifPresent(allocator -> result.add(new EnvVar(ALLOCATOR_ENV, allocator, null)));
    /*
     * TLS: the PE calls the REST APIs with HTTPS, and its bootstrap fetches the bundle with TLS,
     * trusting this CA only. Without it, plain HTTP and Redis.
     */
    if (env.getTlsSecret().isPresent()) {
      result.add(TlsVolumes.caEnv());
    }
    /*
     * The trace context of the launch (telemetry on): the W3C environment carrier, which the PE's
     * requests to the controller carry (traceparent), so that they join the launch's trace.
     */
    traceContext.forEach((name, value) -> result.add(new EnvVar(name, value, null)));
    /*
     * Check if we need to append the trace level override. By default, the runtime:
     * 1. Uses the trace update in the AADL. If not present,
     * 2. Uses the trace value from the environment variable below. If not present,
     * 3. Uses L_ERROR.
     */
    if (peSpec.getAppTraceLevel() != null) {
      result.add(new EnvVar("STREAMS_APP_TRACE_LEVEL", peSpec.getAppTraceLevel(), null));
    }
    /*
     * Append the checkpoint configuration.
     */
    var ckptStore = peSpec.getCheckpointDataStore();
    if (usesDefaultCheckpointPath(ckptStore)) {
      var configuration = "{ \"Dir\" : \"" + STREAMS_CHECKPOINT_MOUNT_PATH + "\" }";
      result.add(new EnvVar("STREAMS_CHECKPOINT_REPOSITORY", "fileSystem", null));
      result.add(new EnvVar("STREAMS_CHECKPOINT_REPOSITORY_CONFIGURATION", configuration, null));
    } else if (ckptStore != null) {
      if (ckptStore.getFileSystem() != null) {
        var configuration = "{ \"Dir\" : \"" + STREAMS_CHECKPOINT_MOUNT_PATH + "\" }";
        result.add(new EnvVar("STREAMS_CHECKPOINT_REPOSITORY", "fileSystem", null));
        result.add(new EnvVar("STREAMS_CHECKPOINT_REPOSITORY_CONFIGURATION", configuration, null));
      } else if (ckptStore.getRedis() != null && this.redisConfig != null) {
        result.add(new EnvVar("STREAMS_CHECKPOINT_REPOSITORY", "redis", null));
        result.add(new EnvVar("STREAMS_CHECKPOINT_REPOSITORY_CONFIGURATION", redisConfig, null));
      } else if (env.getCheckpointPath().isPresent()) {
        var configuration = "{ \"Dir\" : \"" + STREAMS_CHECKPOINT_MOUNT_PATH + "\" }";
        result.add(new EnvVar("STREAMS_CHECKPOINT_REPOSITORY", "fileSystem", null));
        result.add(new EnvVar("STREAMS_CHECKPOINT_REPOSITORY_CONFIGURATION", configuration, null));
      }
    }
    return result;
  }

  /*
   * True if the PE has no checkpoint store of its own (neither a file system nor Redis) and the
   * controller has a host path for the checkpoints (STREAMS_CHECKPOINT_PATH).
   */
  private boolean usesDefaultCheckpointPath(CheckpointDataStoreSpec ckptStore) {
    return (ckptStore == null
            || (ckptStore.getFileSystem() == null && ckptStore.getRedis() == null))
        && env.getCheckpointPath().isPresent();
  }

  private Probe buildLivenessProbe() {
    ExecAction a = new ExecAction();
    a.setCommand(Arrays.asList("cat", "/tmp/live"));
    Probe p = new Probe();
    p.setExec(a);
    p.setInitialDelaySeconds(peSpec.getInitialProbeDelayInSeconds());
    p.setPeriodSeconds(peSpec.getProbeIntervalInSeconds());
    p.setFailureThreshold(peSpec.getProbeFailureThreshold());
    return p;
  }

  private String getBuildType() {
    /*
     * Grab the build type from the environment.
     */
    String buildType = env.getBuildType();
    /*
     * Check if the user has overriden it.
     */
    if (peSpec.buildType().isPresent()) {
      buildType = peSpec.buildType().get();
    }
    /*
     * If valgrind is requested, enforce "debug".
     */
    if (peSpec.isRunWithValgrind()) {
      if (!buildType.equals("debug")) {
        logger.warn("PEs are set to run with Valgrind, forcing the PE build type to \"debug\"");
        buildType = "debug";
      }
    }
    return buildType.toLowerCase();
  }

  private boolean isDebug() {
    return peSpec.isAllowPtrace() || peSpec.isRunWithValgrind();
  }

  private String getContainerImage() {
    return peSpec.getImage() != null ? peSpec.getImage() : env.getRuntimeImage(getBuildType());
  }

  private String getImagePullPolicy() {
    return peSpec.getImagePullPolicy() != null
        ? peSpec.getImagePullPolicy()
        : env.getImagePullPolicy();
  }

  private List<Container> buildContainers() {
    Container c = new Container();
    c.setName("pe");
    c.setImage(getContainerImage());
    c.setImagePullPolicy(getImagePullPolicy());
    c.setEnv(buildContainerEnvironment());
    c.setArgs(
        Collections.singletonList(
            env.getStreamsInstall() + "/system/impl/bin/streams-k8s-bootstrap"));
    c.setVolumeMounts(buildVolumeMounts());
    c.setLivenessProbe(buildLivenessProbe());
    c.setResources(peSpec.getResources());
    /*
     * Enable SYS_PTRACE if requested. Otherwise, no capabilities at all.
     */
    if (isDebug()) {
      var caps = new Capabilities();
      caps.setAdd(Arrays.asList("SYS_ADMIN", "SYS_PTRACE"));
      var sc = new SecurityContext();
      sc.setCapabilities(caps);
      c.setSecurityContext(sc);
    } else {
      c.setSecurityContext(SecurityContexts.container());
    }
    return Collections.singletonList(c);
  }

  /*
   * The volume of the registries' CA certificates, if the controller has some: optional, so that
   * an init container without them says why it cannot pull.
   */
  private Optional<Volume> registryCaVolume() {
    var key = env.getRegistryCaKey();
    var configMap = env.getRegistryCaConfigMap();
    if (configMap.isPresent()) {
      return Optional.of(
          new VolumeBuilder()
              .withName(REGISTRY_CA_VOLUME)
              .withNewConfigMap()
              .withName(configMap.get())
              .withOptional(true)
              .addNewItem()
              .withKey(key)
              .withPath("ca.crt")
              .endItem()
              .endConfigMap()
              .build());
    }
    return env.getRegistryCaSecret()
        .map(
            secret ->
                new VolumeBuilder()
                    .withName(REGISTRY_CA_VOLUME)
                    .withNewSecret()
                    .withSecretName(secret)
                    .withOptional(true)
                    .addNewItem()
                    .withKey(key)
                    .withPath("ca.crt")
                    .endItem()
                    .endSecret()
                    .build());
  }

  /*
   * The init container of a PE pod of a job pinned to a bundle of a registry: it pulls the bundle by
   * its digest into the bundle volume, checks it against the digest and size of the pin, and fails,
   * saying why, otherwise (the pod fails, and the PE is launched again as after any failure). The
   * controller's image and Java client of the registry, with the job's registry
   * credentials as a file of a secret volume that only this container mounts: neither the PE
   * container nor the application sees them, and they are in no argument or variable. It runs as
   * the PE, with the restricted security context and a read-only root file system.
   */
  private List<Container> buildInitContainers() {
    var pin = bundlePin.get();
    var args = new ArrayList<String>();
    args.add(env.getStreamsInstall() + BUNDLE_PULL_PROGRAM);
    args.addAll(
        Arrays.asList(
            "--reference",
            OciReference.SCHEME + pin.pinnedReference(),
            "--blob",
            pin.blob().toString(),
            "--size",
            Long.toString(pin.size()),
            "--output",
            BUNDLE_FILE));
    var mounts = new ArrayList<VolumeMount>();
    mounts.add(
        new VolumeMountBuilder().withName(BUNDLE_VOLUME).withMountPath(BUNDLE_DIRECTORY).build());
    if (registrySecret.isPresent()) {
      args.add("--docker-config");
      args.add(REGISTRY_CREDENTIALS_FILE);
      mounts.add(
          new VolumeMountBuilder()
              .withName(REGISTRY_CREDENTIALS_VOLUME)
              .withMountPath(REGISTRY_CREDENTIALS_DIRECTORY)
              .withReadOnly(true)
              .build());
    }
    /*
     * The controller's settings of the registries: insecure registries, CA certificates, proxy.
     */
    var vars = new ArrayList<EnvVar>();
    env.getInsecureRegistries()
        .ifPresent(r -> vars.add(new EnvVar(OciBundleLoader.INSECURE_REGISTRIES_ENV, r, null)));
    if (registryCaVolume().isPresent()) {
      vars.add(new EnvVar(RegistryHttp.CA_FILE_ENV, REGISTRY_CA_FILE, null));
      mounts.add(
          new VolumeMountBuilder()
              .withName(REGISTRY_CA_VOLUME)
              .withMountPath(REGISTRY_CA_DIRECTORY)
              .withReadOnly(true)
              .build());
    }
    env.getRegistryHttpsProxy()
        .ifPresent(p -> vars.add(new EnvVar(RegistryHttp.HTTPS_PROXY_ENV, p, null)));
    env.getRegistryNoProxy()
        .ifPresent(p -> vars.add(new EnvVar(RegistryHttp.NO_PROXY_ENV, p, null)));
    var c = new Container();
    c.setName(BUNDLE_INIT_CONTAINER);
    /*
     * The controller's image, whose bundle puller is the controller's version: never a job's own PE
     * image, which may be older.
     */
    c.setImage(env.getControllerImage());
    c.setImagePullPolicy(env.getImagePullPolicy());
    c.setArgs(args);
    if (!vars.isEmpty()) {
      c.setEnv(vars);
    }
    c.setVolumeMounts(mounts);
    c.setResources(peSpec.getResources());
    c.setTerminationMessagePolicy("FallbackToLogsOnError");
    c.setSecurityContext(
        new SecurityContextBuilder(SecurityContexts.container())
            .withReadOnlyRootFilesystem(true)
            .build());
    return Collections.singletonList(c);
  }

  /*
   * See: https://blog.quentin-machu.fr/2018/06/24/5-15s-dns-lookups-on-kubernetes/
   */
  private PodDNSConfig buildPodDnsConfig() {
    var singleRequestReopen =
        new PodDNSConfigOptionBuilder().withName("single-request-reopen").build();
    var dnsConfig = new PodDNSConfig();
    dnsConfig.setOptions(Collections.singletonList(singleRequestReopen));
    return dnsConfig;
  }

  private List<LocalObjectReference> buildImagePullSecrets() {
    LocalObjectReference s = new LocalObjectReference();
    s.setName(peSpec.getImagePullSecret());
    return Collections.singletonList(s);
  }

  /*
   * If host is a valid IP address, returns name for that node. Otherwise,
   * returns input string. If host is a valid IP address, but that IP
   * address is not in any node, throws exception.
   */
  private String mapIpAddressToNodeName(String host) {
    var validator = InetAddressValidator.getInstance();
    if (validator.isValidInet4Address(host) || validator.isValidInet6Address(host)) {
      return client.nodes().list().getItems().stream()
          .filter(
              n -> n.getStatus().getAddresses().stream().anyMatch(a -> a.getAddress().equals(host)))
          .findFirst()
          .orElseThrow(IllegalArgumentException::new)
          .getMetadata()
          .getName();
    }
    return host;
  }

  public PodSpec build() {
    /*
     * With data-plane TLS on, never a PE pod without its job's secret: it would talk in clear
     * (the pod state machine holds a PE whose job has none yet).
     */
    if (env.dataPlaneTls() && dataTlsSecret.isEmpty()) {
      throw new IllegalStateException(
          "PE "
              + peMeta.getName()
              + ": data-plane TLS is on and its job has no data-plane TLS secret");
    }
    /*
     * Define the Pod's security context.
     */
    var sc = SecurityContexts.pod(isDebug());
    /*
     * Build the pod spec. We use a restart policy of "Never" as the pod controller
     * takes care of that itself to track the restart count in the AADL.
     */
    PodSpec ps = new PodSpec();
    ps.setSecurityContext(sc);
    ps.setContainers(buildContainers());
    if (bundlePin.isPresent()) {
      ps.setInitContainers(buildInitContainers());
    }
    ps.setDnsConfig(buildPodDnsConfig());
    ps.setRestartPolicy("Never");
    ps.setVolumes(buildVolumes());
    /*
     * The PE talks to the instance's REST API, never to the Kubernetes API.
     */
    ps.setAutomountServiceAccountToken(false);
    /*
     * Set the image pull secret if it has been defined.
     */
    if (peSpec.getImagePullSecret() != null) {
      ps.setImagePullSecrets(buildImagePullSecrets());
    }
    /*
     * Handle all placement concerns. This includes setting a node name, pod affinities
     * and pod anti-affinities and any necessary new labels.
     */
    peSpec.getPlacement().host().ifPresent(h -> ps.setNodeName(mapIpAddressToNodeName(h)));
    if (!podAffinities.isEmpty()
        || !podAntiAffinities.isEmpty()
        || !isolationLabels.getLabels().isEmpty()
        || nodeAffinities.isPresent()) {
      var affinities = new Affinity();
      var labels = peMeta.getLabels();
      labels.putAll(isolationLabels.getLabels());
      if (!podAffinities.isEmpty()) {
        labels.putAll(podAffinities.getLabels());
        affinities.setPodAffinity(podAffinities.build());
      }
      if (!podAntiAffinities.isEmpty()) {
        labels.putAll(podAntiAffinities.getLabels());
        affinities.setPodAntiAffinity(podAntiAffinities.build());
      }
      nodeAffinities.ifPresent(na -> affinities.setNodeAffinity(na.build()));
      ps.setAffinity(affinities);
      peMeta.setLabels(labels);
    }
    return ps;
  }
}
