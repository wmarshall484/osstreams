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
import com.ibm.streams.controller.bundle.IBundleRepository;
import com.ibm.streams.controller.bundle.KubernetesBundleLoader;
import com.ibm.streams.controller.bundle.RedisBundleRepository;
import com.ibm.streams.controller.bundle.oci.OciBundleLoader;
import com.ibm.streams.controller.instance.sam.ADLUtils;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class KubernetesEnvironment extends CommonEnvironment {

  private static final Logger LOGGER = LoggerFactory.getLogger(KubernetesEnvironment.class);
  /* The password of the bundle repository (the chart sets it from the repository's secret). */
  private static final String REPOSITORY_PASSWORD_ENV = "STREAMS_REPOSITORY_PASSWORD";

  private final KubernetesClient client;
  private final String name;
  private final String namespace;
  private final Optional<String> repositoryPassword;
  /* One per namespace, for the life of the controller: the first use waits for the repository. */
  private final Map<String, IBundleRepository> repositories = new ConcurrentHashMap<>();

  public KubernetesEnvironment(KubernetesClient client) {
    this.client = client;
    this.name =
        Optional.ofNullable(System.getenv("MY_POD_NAME")).orElseThrow(RuntimeException::new);
    this.namespace =
        Optional.ofNullable(System.getenv("MY_POD_NAMESPACE")).orElseThrow(RuntimeException::new);
    this.repositoryPassword =
        Optional.ofNullable(System.getenv(REPOSITORY_PASSWORD_ENV)).filter(p -> !p.isEmpty());
    /*
     * The controller and the PEs authenticate with the same password: from the environment here,
     * from the secret in the PE pods.
     */
    if (repositoryPassword.isPresent() != getRepositorySecret().isPresent()) {
      LOGGER.warn(
          "{} is {}set but {} is {}set: the controller and the processing elements will not both"
              + " authenticate to the bundle repository",
          REPOSITORY_PASSWORD_ENV,
          repositoryPassword.isPresent() ? "" : "not ",
          REPOSITORY_SECRET_ENV,
          getRepositorySecret().isPresent() ? "" : "not ");
    }
  }

  @Override
  public Optional<String> getCheckpointPath() {
    return Optional.ofNullable(System.getenv("STREAMS_CHECKPOINT_PATH"));
  }

  @Override
  public Optional<String> getDataPath() {
    return Optional.ofNullable(System.getenv("STREAMS_DATA_PATH"));
  }

  @Override
  public String getHarnessDataPath() {
    return Optional.ofNullable(System.getenv("HARNESS_DATA_PATH")).orElse("/tmp");
  }

  @Override
  public String getTestRoot() {
    return Optional.ofNullable(System.getenv("STREAMS_TEST_DIR")).orElse("/test");
  }

  @Override
  public String getTestVolumeServer() {
    return "localhost";
  }

  @Override
  public String getTestVolumeRemoteDir() {
    return "/tmp";
  }

  @Override
  public IBundleLoader getBundleLoader() {
    return new KubernetesBundleLoader(
        client,
        OciBundleLoader.fromEnvironment(),
        ns ->
            repositories.computeIfAbsent(ns, n -> new RedisBundleRepository(n, repositoryPassword)),
        pesPullBundles());
  }

  @Override
  public Optional<String> getADL(Bundle bundle) {
    return ADLUtils.getADLFromBundle(bundle);
  }

  @Override
  public int getDefaultNumberOfPEs() {
    return client.nodes().list().getItems().size();
  }

  @Override
  public boolean enableNotifications() {
    return true;
  }
}
