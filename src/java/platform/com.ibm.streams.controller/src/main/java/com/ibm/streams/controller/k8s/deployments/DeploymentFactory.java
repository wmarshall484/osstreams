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

package com.ibm.streams.controller.k8s.deployments;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_APP_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_APP_LABEL_VALUE;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_CRD_GROUP;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_CRD_VERSION;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_DOCKER_GID;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_GENERATION_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_SVC_CR_LABEL_VALUE;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_SVC_LABEL_KEY;
import static com.ibm.streams.controller.utils.CommonEnvironment.TLS_STAMP_ANNOTATION;

import com.ibm.streams.controller.crds.cros.ConsistentRegionOperator;
import com.ibm.streams.controller.instance.jobs.JobTokens;
import com.ibm.streams.controller.instance.rest.ApiToken;
import com.ibm.streams.controller.k8s.utils.SecretEnvVars;
import com.ibm.streams.controller.k8s.utils.SecurityContexts;
import com.ibm.streams.controller.telemetry.TelemetryPodConfig;
import com.ibm.streams.controller.tls.ClusterTls;
import com.ibm.streams.controller.tls.TlsVolumes;
import com.ibm.streams.controller.utils.CommonEnvironment;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.LabelSelector;
import io.fabric8.kubernetes.api.model.LocalObjectReference;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.PodTemplateSpec;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentSpec;
import io.fabric8.kubernetes.api.model.apps.DeploymentStrategyBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

public class DeploymentFactory {

  /* The operator's container. */
  public static final String OPERATOR_CONTAINER = "consistent-region-operator";
  /*
   * The telemetry settings an operator's deployment has (TelemetryPodConfig.stamp): a controller
   * with other settings replaces it, as for TLS.
   */
  public static final String TELEMETRY_STAMP_ANNOTATION = "streams.ibm.com/telemetry";

  private final KubernetesClient client;
  private final CommonEnvironment env;
  private final JobTokens jobTokens;

  /** @param jobTokens the tokens of the jobs: an operator gets its job's (with job tokens on) */
  public DeploymentFactory(KubernetesClient client, CommonEnvironment env, JobTokens jobTokens) {
    this.client = client;
    this.env = env;
    this.jobTokens = jobTokens;
  }

  /* The job of the operator: its name, and its UID (spec.jobId). */
  private static String jobNameOf(ConsistentRegionOperator cro) {
    return cro.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY);
  }

  private String apiTokenStamp(ConsistentRegionOperator cro) {
    return jobTokens.stamp(jobNameOf(cro), cro.getSpec().getJobId());
  }

  private static String getDeploymentName(ConsistentRegionOperator cro) {
    return cro.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY) + "-consistent-region-operator";
  }

  /*
   * True if the deployment of the consistent region operator exists.
   */
  public boolean hasDeployment(ConsistentRegionOperator cro) {
    return client
            .apps()
            .deployments()
            .inNamespace(cro.getMetadata().getNamespace())
            .withName(getDeploymentName(cro))
            .get()
        != null;
  }

  public void addDeployment(ConsistentRegionOperator cro) {
    client
        .apps()
        .deployments()
        .inNamespace(cro.getMetadata().getNamespace())
        .resource(build(cro))
        .create();
  }

  /*
   * Why the deployment of the operator is not what the controller's settings make, if it is not:
   * its TLS (an upgrade turned TLS on or off, or changed the operators' secret), its telemetry
   * (an upgrade changed telemetry.*: its references to the old settings' secrets go), its service
   * account, or the token of its job (an upgrade to job tokens, a job given a new token: the PEs
   * launched again with it would be refused). Empty if it is, or if it does not exist.
   */
  public Optional<String> mismatch(ConsistentRegionOperator cro) {
    var dep =
        client
            .apps()
            .deployments()
            .inNamespace(cro.getMetadata().getNamespace())
            .withName(getDeploymentName(cro))
            .get();
    if (dep == null) {
      return Optional.empty();
    }
    var stamp = tlsStamp(dep);
    if (!stamp.equals(env.getOperatorTlsStamp())) {
      return Optional.of("its TLS is " + stamp + ", the controller's " + env.getOperatorTlsStamp());
    }
    var telemetry = telemetryStamp(dep);
    if (!telemetry.equals(env.getTelemetry().stamp())) {
      return Optional.of(
          "its telemetry is " + telemetry + ", the controller's " + env.getTelemetry().stamp());
    }
    var account = dep.getSpec().getTemplate().getSpec().getServiceAccountName();
    var wanted = env.getOperatorServiceAccountName().orElse(null);
    if (!Objects.equals(account, wanted)) {
      return Optional.of("it runs as the service account " + account + ", not " + wanted);
    }
    var token =
        JobTokens.stampOf(
            dep.getMetadata().getAnnotations(),
            dep.getSpec().getTemplate().getSpec(),
            env.getApiSecret());
    var wantedToken = apiTokenStamp(cro);
    if (JobTokens.mismatch(token, wantedToken)) {
      return Optional.of("its token of the REST API is " + token + ", the job's " + wantedToken);
    }
    return Optional.empty();
  }

  /*
   * The telemetry settings of an operator's deployment (TelemetryPodConfig.stamp): its annotation,
   * or else (a deployment of an earlier controller) none.
   */
  static String telemetryStamp(Deployment dep) {
    var annotations = dep.getMetadata().getAnnotations();
    var stamp = annotations == null ? null : annotations.get(TELEMETRY_STAMP_ANNOTATION);
    return stamp != null ? stamp : TelemetryPodConfig.OFF;
  }

  /*
   * The TLS of an operator's deployment: its annotation, or else (a deployment of an earlier
   * controller) "on:<secret>" if it mounts a TLS secret, "off" otherwise.
   */
  static String tlsStamp(Deployment dep) {
    var annotations = dep.getMetadata().getAnnotations();
    var stamp = annotations == null ? null : annotations.get(TLS_STAMP_ANNOTATION);
    if (stamp != null) {
      return stamp;
    }
    var volumes = dep.getSpec().getTemplate().getSpec().getVolumes();
    return volumes == null
        ? "off"
        : volumes.stream()
            .filter(v -> TlsVolumes.SERVER_VOLUME.equals(v.getName()) && v.getSecret() != null)
            .map(v -> "on:" + v.getSecret().getSecretName())
            .findFirst()
            .orElse("off");
  }

  /*
   * Replace the deployment of the operator by the one the controller's settings make (Recreate:
   * the operator stops, then starts again with them, and resets the regions of its job, as at any
   * restart of the operator).
   */
  public void replaceDeployment(ConsistentRegionOperator cro) {
    var dep = build(cro);
    client
        .apps()
        .deployments()
        .inNamespace(cro.getMetadata().getNamespace())
        .withName(getDeploymentName(cro))
        .edit(
            d -> {
              d.getMetadata().setAnnotations(dep.getMetadata().getAnnotations());
              d.getSpec().setStrategy(dep.getSpec().getStrategy());
              d.getSpec().setTemplate(dep.getSpec().getTemplate());
              return d;
            });
  }

  private Deployment build(ConsistentRegionOperator cro) {
    /*
     * Grab the namespace;
     */
    var ns = cro.getMetadata().getNamespace();
    /*
     * Build the container environment.
     */
    var containerEnv =
        Arrays.stream(
                new String[][] {
                  {"STREAMS_JOB_NAME", cro.getSpec().getJobName()},
                  {"STREAMS_LOG_LEVEL", cro.getSpec().getLogLevel()},
                  {"MY_POD_NAMESPACE", ns},
                  {"NUM_CONSISTENT_REGIONS", cro.getSpec().getNumRegions().toString()},
                  {"STREAMS_JOB_ID", cro.getSpec().getJobId()},
                  {
                    "STREAMS_GENERATION_ID",
                    cro.getMetadata().getLabels().get(STREAMS_GENERATION_LABEL_KEY)
                  }
                })
            .map(
                e -> {
                  EnvVar var = new EnvVar();
                  var.setName(e[0]);
                  var.setValue(e[1]);
                  return var;
                })
            .collect(Collectors.toCollection(ArrayList::new));
    /*
     * The tokens of the operator's API: the instance's, which may do anything, and its job's (job
     * tokens on), which the job's processing elements send. References to their secrets, never
     * the values.
     */
    env.getApiSecret()
        .ifPresent(
            secret ->
                containerEnv.add(SecretEnvVars.of(ApiToken.ENV, secret, ApiToken.SECRET_KEY)));
    /*
     * The job's token, if it can be had: the operator, platform code, runs with the instance's
     * only until then, and is replaced once the job has it (stamp "instance" meanwhile).
     */
    var token = jobTokens.current(jobNameOf(cro), cro.getSpec().getJobId());
    var tokenStamp = token.map(t -> t.getStamp()).orElse(JobTokens.INSTANCE_STAMP);
    JobTokens.operatorEnv(env, token.map(t -> t.getSecretName())).ifPresent(containerEnv::add);
    /*
     * TLS: the operator serves its API with HTTPS, with the certificate and key of the operators'
     * TLS secret (the PEs dial streams-<job>-consistentregion-api.<namespace>.svc, which its
     * wildcard name covers), and keeps it for the CA switch delay when the secret gets a
     * certificate of another CA, as the controller does.
     */
    var tlsSecret = env.getTlsOperatorSecret();
    if (tlsSecret.isPresent()) {
      containerEnv.addAll(TlsVolumes.serverEnv());
      env.getTlsCaSwitchDelay()
          .ifPresent(d -> containerEnv.add(new EnvVar(ClusterTls.CA_SWITCH_DELAY_ENV, d, null)));
    }
    /*
     * Telemetry: the controller's settings (a header from a secret stays a reference to the secret),
     * and the operator's service and resource (its pod, its job). None when telemetry is off.
     */
    var telemetry = env.getTelemetry();
    var taken = containerEnv.stream().map(EnvVar::getName).collect(Collectors.toSet());
    containerEnv.addAll(
        telemetry.operatorEnv(
            ns,
            getDeploymentName(cro),
            OPERATOR_CONTAINER,
            cro.getSpec().getJobName(),
            cro.getSpec().getJobId(),
            taken));
    /*
     * Build the container definition.
     */
    var c0 = new Container();
    c0.setName(OPERATOR_CONTAINER);
    c0.setImage(env.getRuntimeImage(env.getBuildType()));
    c0.setImagePullPolicy(
        Optional.ofNullable(cro.getSpec().getImagePullPolicy()).orElseGet(env::getImagePullPolicy));
    c0.setEnv(containerEnv);
    c0.setSecurityContext(SecurityContexts.container());
    var mounts = new ArrayList<io.fabric8.kubernetes.api.model.VolumeMount>();
    tlsSecret.ifPresent(s -> mounts.add(TlsVolumes.serverMount()));
    mounts.addAll(telemetry.mounts());
    if (!mounts.isEmpty()) {
      c0.setVolumeMounts(mounts);
    }
    c0.setArgs(
        Arrays.asList(
            "java",
            "-cp",
            "/usr/local/streams/system/impl/lib/com.ibm.streams.controller.jar",
            "com.ibm.streams.controller.consistent.Main"));
    /*
     * Build the cr operator pod spec.
     */
    var spec = new PodSpec();
    spec.setContainers(Collections.singletonList(c0));
    spec.setSecurityContext(SecurityContexts.pod(false));
    var volumes = new ArrayList<io.fabric8.kubernetes.api.model.Volume>();
    if (tlsSecret.isPresent()) {
      volumes.add(TlsVolumes.serverVolume(tlsSecret.get()));
      /* The key is readable by the pod's group only: the operator's. */
      spec.getSecurityContext().setFsGroup(STREAMS_DOCKER_GID);
    }
    volumes.addAll(telemetry.volumes());
    if (!volumes.isEmpty()) {
      spec.setVolumes(volumes);
    }
    /*
     * The operator watches the job's resources and writes its consistent regions: it runs as the
     * operators' service account, which may do that and no more (no secrets), or else as the
     * controller's.
     */
    env.getOperatorServiceAccountName().ifPresent(spec::setServiceAccountName);
    /*
     * Image pull secret.
     */
    if (cro.getSpec().getImagePullSecret() != null) {
      LocalObjectReference s0 = new LocalObjectReference();
      s0.setName(cro.getSpec().getImagePullSecret());
      spec.setImagePullSecrets(Collections.singletonList(s0));
    }
    /*
     * Grab the job name and a unique pod name.
     */
    var jobName = cro.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY);
    var jobGenerationId = cro.getMetadata().getLabels().get(STREAMS_GENERATION_LABEL_KEY);
    var deploymentName = getDeploymentName(cro);
    /*
     * Build the labels.
     */
    var labels = new HashMap<String, String>();
    labels.put(STREAMS_APP_LABEL_KEY, STREAMS_APP_LABEL_VALUE);
    labels.put(STREAMS_JOB_LABEL_KEY, jobName);
    labels.put(STREAMS_GENERATION_LABEL_KEY, jobGenerationId);
    labels.put(STREAMS_SVC_LABEL_KEY, STREAMS_SVC_CR_LABEL_VALUE);
    /*
     * Build the pod template metadata.
     */
    var podTemplateMeta = new ObjectMeta();
    podTemplateMeta.setName(deploymentName);
    podTemplateMeta.setNamespace(cro.getMetadata().getNamespace());
    podTemplateMeta.setLabels(labels);
    /*
     * Build the pod template spec.
     */
    var podTemplateSpec = new PodTemplateSpec();
    podTemplateSpec.setSpec(spec);
    podTemplateSpec.setMetadata(podTemplateMeta);
    /*
     * Build the label selector.
     */
    var selector = new HashMap<String, String>();
    selector.put(STREAMS_APP_LABEL_KEY, STREAMS_APP_LABEL_VALUE);
    selector.put(STREAMS_JOB_LABEL_KEY, jobName);
    selector.put(STREAMS_GENERATION_LABEL_KEY, jobGenerationId);
    selector.put(STREAMS_SVC_LABEL_KEY, STREAMS_SVC_CR_LABEL_VALUE);
    var labelSelector = new LabelSelector();
    labelSelector.setMatchLabels(selector);
    /*
     * Build the deployment spec.
     */
    var depSpec = new DeploymentSpec();
    depSpec.setReplicas(1);
    /* One operator at a time: a new pod after the old one stopped. */
    depSpec.setStrategy(new DeploymentStrategyBuilder().withType("Recreate").build());
    depSpec.setSelector(labelSelector);
    depSpec.setTemplate(podTemplateSpec);
    /*
     * Build owner reference.
     */
    var or = new OwnerReference();
    or.setApiVersion(STREAMS_CRD_GROUP + '/' + STREAMS_CRD_VERSION);
    or.setKind("ConsistentRegionOperator");
    or.setName(cro.getMetadata().getName());
    or.setUid(cro.getMetadata().getUid());
    or.setController(true);
    or.setBlockOwnerDeletion(true);
    /*
     * Build the deployment metadata.
     */
    var meta = new ObjectMeta();
    meta.setName(deploymentName);
    meta.setNamespace(cro.getMetadata().getNamespace());
    meta.setOwnerReferences(Collections.singletonList(or));
    meta.setLabels(labels);
    var stamps =
        Map.of(
            TLS_STAMP_ANNOTATION,
            env.getOperatorTlsStamp(),
            JobTokens.STAMP_ANNOTATION,
            tokenStamp,
            TELEMETRY_STAMP_ANNOTATION,
            telemetry.stamp());
    meta.setAnnotations(stamps);
    podTemplateMeta.setAnnotations(stamps);
    /*
     * Build the deployment.
     */
    var dep = new Deployment();
    dep.setMetadata(meta);
    dep.setSpec(depSpec);
    return dep;
  }
}
