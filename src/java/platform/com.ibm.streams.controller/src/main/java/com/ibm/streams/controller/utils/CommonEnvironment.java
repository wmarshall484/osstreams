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

package com.ibm.streams.controller.utils;

import com.ibm.streams.controller.bundle.Bundle;
import com.ibm.streams.controller.bundle.IBundleLoader;
import com.ibm.streams.controller.bundle.oci.OciBundleLoader;
import com.ibm.streams.controller.bundle.oci.RegistryHttp;
import com.ibm.streams.controller.instance.rest.ApiToken;
import com.ibm.streams.controller.k8s.pods.pes.RelaunchBackoff;
import com.ibm.streams.controller.telemetry.TelemetryPodConfig;
import com.ibm.streams.controller.tls.ClusterTls;
import java.util.Optional;

public abstract class CommonEnvironment {

  /* The secret of the bundle repository's password, and the password's key in it. */
  public static final String REPOSITORY_SECRET_ENV = "STREAMS_REPOSITORY_SECRET";

  public static final String REPOSITORY_SECRET_KEY = "password";

  /*
   * The controller's telemetry settings that its consistent region operators get (read from its
   * pod when telemetry is on); none otherwise.
   */
  private volatile TelemetryPodConfig telemetry = TelemetryPodConfig.none();

  public TelemetryPodConfig getTelemetry() {
    return telemetry;
  }

  public void setTelemetry(TelemetryPodConfig telemetry) {
    this.telemetry = telemetry;
  }

  public String getRegistry() {
    return Optional.ofNullable(System.getenv("DOCKER_REGISTRY")).orElse("docker.io");
  }

  public String getRegistryNameSpace() {
    return Optional.ofNullable(System.getenv("DOCKER_NAMESPACE")).orElse("openstreams");
  }

  public String getBuildType() {
    return Optional.ofNullable(System.getenv("STREAMS_BUILD_TYPE")).orElse("release");
  }

  public String getStreamsInstall() {
    return "/usr/local/streams";
  }

  public String getStreamsLogLevel() {
    return Optional.ofNullable(System.getenv("STREAMS_LOG_LEVEL")).orElse("INFO");
  }

  private static Optional<String> getNonEmptyEnv(String name) {
    return Optional.ofNullable(System.getenv(name)).filter(v -> !v.isEmpty());
  }

  /*
   * Image of the processing element and consistent region operator pods for a build type, unless
   * a job names its own. STREAMS_RUNTIME_IMAGE names it in full; otherwise it is
   * DOCKER_REGISTRY/DOCKER_NAMESPACE/streams-runtime:7.<build type>, the runtime image of the
   * modern toolchain (docker/images/runtime-modern).
   */
  public String getRuntimeImage(String buildType) {
    return getNonEmptyEnv("STREAMS_RUNTIME_IMAGE")
        .orElseGet(
            () ->
                String.format(
                    "%s/%s/streams-runtime:7.%s",
                    getRegistry(), getRegistryNameSpace(), buildType.toLowerCase()));
  }

  /*
   * Pull policy of the processing element and consistent region operator pods when the job sets
   * none: STREAMS_IMAGE_PULL_POLICY, by default IfNotPresent.
   */
  public String getImagePullPolicy() {
    return getNonEmptyEnv("STREAMS_IMAGE_PULL_POLICY").orElse("IfNotPresent");
  }

  /*
   * Service account of the consistent region operator pods, which use the Kubernetes API:
   * STREAMS_SERVICE_ACCOUNT, usually the controller's own. Unset, they run as the namespace's
   * default service account.
   */
  public Optional<String> getServiceAccountName() {
    return getNonEmptyEnv("STREAMS_SERVICE_ACCOUNT");
  }

  /*
   * The secret in the controller's namespace that holds the password of the bundle repository,
   * under the key REPOSITORY_SECRET_KEY: STREAMS_REPOSITORY_SECRET. The PE pods get the password
   * from it (REDISCLI_AUTH, for the redis-cli of their bootstrap). Unset: the repository has no
   * password.
   */
  public Optional<String> getRepositorySecret() {
    return getNonEmptyEnv(REPOSITORY_SECRET_ENV);
  }

  /*
   * The secret in the controller's namespace that holds the instance's token of the REST API (the
   * admin token), under the key ApiToken.SECRET_KEY: STREAMS_API_SECRET. The consistent region
   * operators get the token from it (STREAMS_API_TOKEN), and the PE pods too with job tokens off.
   */
  public Optional<String> getApiSecret() {
    return getNonEmptyEnv(ApiToken.SECRET_ENV);
  }

  /*
   * Whether each job gets a token of its own for the REST APIs, which its PEs get instead of the
   * instance's (JobTokens): STREAMS_API_JOB_TOKENS, true unless "false" (the chart's
   * api.auth.jobTokens).
   */
  public boolean jobApiTokens() {
    return !getNonEmptyEnv(JOB_API_TOKENS_ENV).map(v -> v.equalsIgnoreCase("false")).orElse(false);
  }

  public static final String JOB_API_TOKENS_ENV = "STREAMS_API_JOB_TOKENS";

  /*
   * The TLS secret in the controller's namespace of its REST API and the bundle repository
   * (STREAMS_TLS_SECRET). Unset: TLS is off, and the pods the controller creates mount nothing.
   * With TLS, the PE pods mount the CA bundle that the controller publishes (CaBundle), not a
   * secret.
   */
  public Optional<String> getTlsSecret() {
    return getNonEmptyEnv(ClusterTls.SECRET_ENV);
  }

  /*
   * The TLS secret of the consistent region operators' APIs, which their pods mount (tls.crt and
   * tls.key): STREAMS_TLS_OPERATOR_SECRET, a certificate for *.<namespace>.svc only, or else the
   * controller's (which then has the operators' names too). Empty when TLS is off.
   */
  public Optional<String> getTlsOperatorSecret() {
    return getTlsSecret().map(s -> getNonEmptyEnv(TLS_OPERATOR_SECRET_ENV).orElse(s));
  }

  public static final String TLS_OPERATOR_SECRET_ENV = "STREAMS_TLS_OPERATOR_SECRET";

  /*
   * How long the operators keep their certificate when their secret has one of another CA
   * (STREAMS_TLS_CA_SWITCH_DELAY, seconds): passed on to their deployments as the controller has
   * it.
   */
  public Optional<String> getTlsCaSwitchDelay() {
    return getNonEmptyEnv(ClusterTls.CA_SWITCH_DELAY_ENV);
  }

  /*
   * What the TLS of the pods the controller creates is, as their annotation TLS_STAMP_ANNOTATION
   * records it: "off", or "on" for the PE pods (they trust the CA bundle), "on:<secret>" for the
   * consistent region operators (they serve the certificate of the secret). The controller
   * launches again the PEs, and replaces the operators, whose stamp is not the one of its
   * settings (an upgrade that turned TLS on or off, or changed the operators' secret).
   */
  public static final String TLS_STAMP_ANNOTATION = "streams.ibm.com/tls";

  public String getPeTlsStamp() {
    return getTlsSecret().isPresent() ? "on" : "off";
  }

  public String getOperatorTlsStamp() {
    return getTlsOperatorSecret().map(s -> "on:" + s).orElse("off");
  }

  /*
   * Whether the connections between PEs use mutual TLS (DataPlaneTls): STREAMS_DATA_TLS, the
   * chart's tls.dataPlane.enabled; off unless "true".
   */
  public boolean dataPlaneTls() {
    return getNonEmptyEnv(DATA_TLS_ENV).map(v -> v.equalsIgnoreCase("true")).orElse(false);
  }

  public static final String DATA_TLS_ENV = "STREAMS_DATA_TLS";

  /*
   * The secret of the data-plane CA, which the controller makes and keeps there (no pod mounts
   * it): STREAMS_DATA_TLS_CA_SECRET, by default streams-data-plane-ca.
   */
  public String getDataTlsCaSecret() {
    return getNonEmptyEnv(DATA_TLS_CA_SECRET_ENV).orElse("streams-data-plane-ca");
  }

  public static final String DATA_TLS_CA_SECRET_ENV = "STREAMS_DATA_TLS_CA_SECRET";

  /*
   * How long a job's data-plane certificate is valid (STREAMS_DATA_TLS_CERT_DURATION, 720h), and
   * how long before it expires it is issued again (STREAMS_DATA_TLS_RENEW_BEFORE, 240h); how long
   * the CA is valid (STREAMS_DATA_TLS_CA_DURATION, 87600h), and how long the previous CA stays
   * trusted after a new one is made, beyond the switch delay (STREAMS_DATA_TLS_CA_OVERLAP, 24h; 0s
   * for an emergency rotation). Durations as 720h, 90m, 3600s, or ISO-8601 (PT720H).
   */
  public java.time.Duration getDataTlsCertDuration() {
    return duration("STREAMS_DATA_TLS_CERT_DURATION", java.time.Duration.ofHours(720));
  }

  public java.time.Duration getDataTlsRenewBefore() {
    return duration("STREAMS_DATA_TLS_RENEW_BEFORE", java.time.Duration.ofHours(240));
  }

  public java.time.Duration getDataTlsCaDuration() {
    return duration("STREAMS_DATA_TLS_CA_DURATION", java.time.Duration.ofHours(87600));
  }

  public java.time.Duration getDataTlsCaOverlap() {
    return duration("STREAMS_DATA_TLS_CA_OVERLAP", java.time.Duration.ofHours(24), true);
  }

  /*
   * How long after a new data-plane CA the jobs' certificates are issued by it: the kubelet
   * updates every PE's ca.crt meanwhile. STREAMS_DATA_TLS_SWITCH_DELAY (the chart's
   * tls.dataPlane.caSwitchDelaySeconds), or else the REST APIs' (STREAMS_TLS_CA_SWITCH_DELAY),
   * seconds; 300 s by default.
   */
  public java.time.Duration getDataTlsSwitchDelay() {
    return getNonEmptyEnv(DATA_TLS_SWITCH_DELAY_ENV)
        .or(this::getTlsCaSwitchDelay)
        .flatMap(
            v -> {
              try {
                var seconds = Long.parseLong(v.trim());
                return seconds < 0
                    ? Optional.<java.time.Duration>empty()
                    : Optional.of(java.time.Duration.ofSeconds(seconds));
              } catch (NumberFormatException e) {
                return Optional.empty();
              }
            })
        .orElse(java.time.Duration.ofSeconds(300));
  }

  public static final String DATA_TLS_SWITCH_DELAY_ENV = "STREAMS_DATA_TLS_SWITCH_DELAY";

  /*
   * How long a CRL of the data plane is valid (STREAMS_DATA_TLS_CRL_DURATION, 168h): the
   * controller signs a new one whenever a certificate is revoked or an entry expires, and once a
   * quarter of its validity has passed; a PE makes no new connection with a CRL past its
   * nextUpdate (a controller stopped for three quarters of it).
   */
  public java.time.Duration getDataTlsCrlDuration() {
    return duration("STREAMS_DATA_TLS_CRL_DURATION", java.time.Duration.ofHours(168));
  }

  /*
   * The config map where the controller publishes the data plane's CRLs, which every PE pod
   * mounts (STREAMS_DATA_TLS_CRL_CONFIG_MAP, by default streams-data-plane-crl): a CRL is public.
   */
  public String getDataTlsCrlConfigMap() {
    return getNonEmptyEnv(DATA_TLS_CRL_CONFIG_MAP_ENV).orElse("streams-data-plane-crl");
  }

  public static final String DATA_TLS_CRL_CONFIG_MAP_ENV = "STREAMS_DATA_TLS_CRL_CONFIG_MAP";

  /*
   * A value of the chart (tls.dataPlane.caRotation): each new value rotates the data-plane CA
   * once, as deleting its secret does (STREAMS_DATA_TLS_CA_ROTATION; none if unset).
   */
  public Optional<String> getDataTlsCaRotation() {
    return getNonEmptyEnv(DATA_TLS_CA_ROTATION_ENV).map(String::trim).filter(v -> !v.isEmpty());
  }

  public static final String DATA_TLS_CA_ROTATION_ENV = "STREAMS_DATA_TLS_CA_ROTATION";

  /* A duration: 720h, 90m, 30s, 2d, or ISO-8601; the default if unset or invalid. */
  public static java.time.Duration parseDuration(String value) {
    var v = value.trim();
    var m = java.util.regex.Pattern.compile("([0-9]+)([dhms])").matcher(v);
    if (m.matches()) {
      var n = Long.parseLong(m.group(1));
      switch (m.group(2)) {
        case "d":
          return java.time.Duration.ofDays(n);
        case "h":
          return java.time.Duration.ofHours(n);
        case "m":
          return java.time.Duration.ofMinutes(n);
        default:
          return java.time.Duration.ofSeconds(n);
      }
    }
    return java.time.Duration.parse(v);
  }

  private static java.time.Duration duration(String name, java.time.Duration defaultValue) {
    return duration(name, defaultValue, false);
  }

  private static java.time.Duration duration(
      String name, java.time.Duration defaultValue, boolean zero) {
    return getNonEmptyEnv(name)
        .flatMap(
            v -> {
              try {
                var d = parseDuration(v);
                return d.isNegative() || (d.isZero() && !zero) ? Optional.empty() : Optional.of(d);
              } catch (RuntimeException e) {
                return Optional.empty();
              }
            })
        .orElse(defaultValue);
  }

  /*
   * The service account of the consistent region operators (STREAMS_OPERATOR_SERVICE_ACCOUNT):
   * the chart's has only what they use (no secrets). Without it, the controller's, as before.
   */
  public Optional<String> getOperatorServiceAccountName() {
    return getNonEmptyEnv(OPERATOR_SERVICE_ACCOUNT_ENV).or(this::getServiceAccountName);
  }

  public static final String OPERATOR_SERVICE_ACCOUNT_ENV = "STREAMS_OPERATOR_SERVICE_ACCOUNT";

  /*
   * The secrets of the installation, which no job may name (its PEs would mount them, or the
   * controller would send them to the job's URL): the repository's password, the API's token,
   * the TLS secrets, the data-plane CA's, and STREAMS_PROTECTED_SECRETS (comma-separated: the CA's
   * secret, those of cert-manager). The secrets of the jobs' tokens are refused by their type and label
   * (ProtectedSecrets).
   */
  public java.util.Set<String> getProtectedSecrets() {
    var names = new java.util.TreeSet<String>();
    getRepositorySecret().ifPresent(names::add);
    getApiSecret().ifPresent(names::add);
    getTlsSecret().ifPresent(names::add);
    getTlsOperatorSecret().ifPresent(names::add);
    names.add(getDataTlsCaSecret());
    getNonEmptyEnv(PROTECTED_SECRETS_ENV)
        .ifPresent(
            v -> {
              for (var name : v.split(",")) {
                if (!name.isBlank()) {
                  names.add(name.trim());
                }
              }
            });
    return names;
  }

  public static final String PROTECTED_SECRETS_ENV = "STREAMS_PROTECTED_SECRETS";

  /*
   * Why a job may not name the secret, if it may not (ProtectedSecrets): here by its name; the
   * Kubernetes environment also refuses the secrets with the chart's label.
   */
  public Optional<String> secretRefusal(String namespace, String secret) {
    return com.ibm.streams.controller.k8s.utils.ProtectedSecrets.refusal(
        null, namespace, getProtectedSecrets(), secret);
  }

  /*
   * The OCI registries reached with plain HTTP (host[:port], comma-separated):
   * STREAMS_INSECURE_REGISTRIES. The controller pulls bundles from them, and so do the init
   * containers of the PE pods, which get the same value.
   */
  public Optional<String> getInsecureRegistries() {
    return getNonEmptyEnv(OciBundleLoader.INSECURE_REGISTRIES_ENV);
  }

  /*
   * Whether the PE pods of jobs pinned to a bundle of a registry pull it themselves, in an init
   * container: STREAMS_PE_PULL_BUNDLES, true unless "false". Without, they fetch it from the bundle
   * repository, as the PEs of other bundles do (the jobs are pinned all the same).
   */
  public boolean pesPullBundles() {
    return !getNonEmptyEnv(PE_PULL_BUNDLES_ENV).map(v -> v.equalsIgnoreCase("false")).orElse(false);
  }

  public static final String PE_PULL_BUNDLES_ENV = "STREAMS_PE_PULL_BUNDLES";

  /*
   * The heap allocator of the PEs (the chart's processingElements.allocator): STREAMS_PE_ALLOCATOR,
   * mimalloc or glibc. The PE containers get it as STREAMS_ALLOCATOR, which the bootstrap passes to
   * system/impl/bin/streams-allocator; without, the runtime image's default (mimalloc where the
   * image has it).
   */
  public Optional<String> getPeAllocator() {
    return getNonEmptyEnv(PE_ALLOCATOR_ENV);
  }

  public static final String PE_ALLOCATOR_ENV = "STREAMS_PE_ALLOCATOR";

  /*
   * The image the controller runs, which the init containers that pull bundles run too (its
   * streams-k8s-bundle-pull is the controller's version): STREAMS_CONTROLLER_IMAGE, or else the
   * default runtime image of the controller's build type. Never a job's own PE image, which may be
   * older.
   */
  public String getControllerImage() {
    return getNonEmptyEnv("STREAMS_CONTROLLER_IMAGE")
        .orElseGet(() -> getRuntimeImage(getBuildType()));
  }

  /*
   * The CA certificates of registries (RegistryHttp): the config map, or the secret, of the
   * controller's namespace that holds them (PEM) under the key getRegistryCaKey(). The controller
   * mounts it itself (STREAMS_REGISTRY_CA_FILE), and into the init containers of PE pods.
   */
  public Optional<String> getRegistryCaConfigMap() {
    return getNonEmptyEnv("STREAMS_REGISTRY_CA_CONFIG_MAP");
  }

  public Optional<String> getRegistryCaSecret() {
    return getNonEmptyEnv("STREAMS_REGISTRY_CA_SECRET");
  }

  public String getRegistryCaKey() {
    return getNonEmptyEnv("STREAMS_REGISTRY_CA_KEY").orElse("ca.crt");
  }

  /*
   * The HTTP proxy for requests to registries, and the hosts reached without it (RegistryHttp):
   * the controller uses them, and passes them to the init containers of PE pods.
   */
  public Optional<String> getRegistryHttpsProxy() {
    return getNonEmptyEnv(RegistryHttp.HTTPS_PROXY_ENV);
  }

  public Optional<String> getRegistryNoProxy() {
    return getNonEmptyEnv(RegistryHttp.NO_PROXY_ENV);
  }

  /*
   * When PEs whose launches fail are launched again: the kubelet's CrashLoopBackOff
   * (RelaunchBackoff.DEFAULT). Not configurable; the tests use shorter delays.
   */
  public RelaunchBackoff getRelaunchBackoff() {
    return RelaunchBackoff.DEFAULT;
  }

  public abstract Optional<String> getCheckpointPath();

  public abstract Optional<String> getDataPath();

  public abstract String getHarnessDataPath();

  public abstract String getTestRoot();

  public abstract String getTestVolumeServer();

  public abstract String getTestVolumeRemoteDir();

  public abstract IBundleLoader getBundleLoader();

  public abstract Optional<String> getADL(Bundle bundle);

  public abstract int getDefaultNumberOfPEs();

  public abstract boolean enableNotifications();
}
