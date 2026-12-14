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
import com.ibm.streams.controller.bundle.KubernetesBundleLoader;
import com.ibm.streams.controller.bundle.RedisBundleRepository;
import com.ibm.streams.controller.bundle.oci.OciBundleLoader;
import com.ibm.streams.controller.instance.sam.ADLUtils;
import com.ibm.streams.controller.tls.ClusterTls;
import com.ibm.streams.controller.tls.Pem;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import javax.net.ssl.SSLContext;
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
  /* The TLS context of the connections to the repository; empty: no TLS. */
  private final Optional<SSLContext> repositoryTls;
  /* One per namespace, for the life of the controller: the first use waits for the repository. */
  private final Map<String, RedisBundleRepository> repositories = new ConcurrentHashMap<>();
  /* The last warning of reloadRepositoryTls, and when the certificate's expiry was last told. */
  private String tlsWarning;
  private Instant expiryWarned = Instant.EPOCH;

  /**
   * @throws IllegalArgumentException if the CA of the bundle repository's certificate ({@link
   *     ClusterTls#CA_FILE_ENV}) cannot be read
   */
  public KubernetesEnvironment(KubernetesClient client) {
    this.client = client;
    this.name =
        Optional.ofNullable(System.getenv("MY_POD_NAME")).orElseThrow(RuntimeException::new);
    this.namespace =
        Optional.ofNullable(System.getenv("MY_POD_NAMESPACE")).orElseThrow(RuntimeException::new);
    this.repositoryPassword =
        Optional.ofNullable(System.getenv(REPOSITORY_PASSWORD_ENV)).filter(p -> !p.isEmpty());
    this.repositoryTls = ClusterTls.client(System.getenv());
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
        client, OciBundleLoader.fromEnvironment(), this::repository, pesPullBundles());
  }

  private RedisBundleRepository repository(String ns) {
    return repositories.computeIfAbsent(
        ns, n -> new RedisBundleRepository(n, repositoryPassword, repositoryTls));
  }

  private void warnOnce(String message) {
    if (!message.equals(tlsWarning)) {
      tlsWarning = message;
      LOGGER.warn("{}", message);
    }
  }

  /**
   * With TLS: if the bundle repository does not serve the certificate of the files that the
   * controller and the repository mount (the secret changed: a renewal), has it read them again.
   * Warns, once a day, when the certificate expires within 30 days. Failures are logged, once while
   * they last; call again later.
   */
  public synchronized void reloadRepositoryTls() {
    var file = System.getenv(ClusterTls.CERT_FILE_ENV);
    if (repositoryTls.isEmpty() || file == null || file.isBlank()) {
      return;
    }
    try {
      var certificate = Pem.certificates(Files.readAllBytes(Path.of(file.trim()))).get(0);
      var expires = ClusterTls.notAfter(certificate);
      if (Instant.now().plus(Duration.ofDays(30)).isAfter(expires)
          && Instant.now().isAfter(expiryWarned.plus(Duration.ofDays(1)))) {
        expiryWarned = Instant.now();
        LOGGER.warn(
            "The TLS certificate of the REST API and the bundle repository expires at {}: renew"
                + " it (a helm upgrade renews the chart's own; see tls in the chart's values)",
            expires);
      }
      var repository = repository(namespace);
      if (!repository.serves(certificate)) {
        repository.reloadTls();
      }
      tlsWarning = null;
    } catch (Exception e) {
      warnOnce(
          "Cannot check the TLS certificate of the bundle repository: "
              + Objects.toString(e.getMessage(), e.getClass().getSimpleName()));
    }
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
