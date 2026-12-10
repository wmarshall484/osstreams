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
import java.util.Optional;

public abstract class CommonEnvironment {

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
