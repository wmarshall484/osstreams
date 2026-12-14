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
import java.util.Optional;

public abstract class CommonEnvironment {

  /* The secret of the bundle repository's password, and the password's key in it. */
  public static final String REPOSITORY_SECRET_ENV = "STREAMS_REPOSITORY_SECRET";

  public static final String REPOSITORY_SECRET_KEY = "password";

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
   * The secret in the controller's namespace that holds the token of the REST API, under the key
   * ApiToken.SECRET_KEY: STREAMS_API_SECRET. The PE pods and the consistent region operators get
   * the token from it (STREAMS_API_TOKEN).
   */
  public Optional<String> getApiSecret() {
    return getNonEmptyEnv(ApiToken.SECRET_ENV);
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
