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
import com.ibm.streams.controller.k8s.utils.ProtectedSecrets;
import com.ibm.streams.controller.tls.CaBundle;
import com.ibm.streams.controller.tls.ClusterTls;
import com.ibm.streams.controller.tls.Pem;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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
  /*
   * With TLS, the CA certificates that the clients trust (the files' and those that left them less
   * than a day ago), which the controller publishes to the PEs, and the TLS context of the
   * connections to the repository, which trusts them.
   */
  private final Optional<CaBundle> caBundle;

  private final Optional<SSLContext> repositoryTls;
  /* Whether the bundle was restored from its config map (once, at the first publication). */
  private boolean bundleRestored;
  /*
   * The certificate of the files that the repository does not serve yet, of another CA than the
   * one it serves, and since when: it is served CA_SWITCH_DELAY after (the clients learn the CA).
   */
  private String switchingTo;
  private Instant switchingSince;
  /* One per namespace, for the life of the controller: the first use waits for the repository. */
  private final Map<String, RedisBundleRepository> repositories = new ConcurrentHashMap<>();
  /* The last warning of each kind (publish, reload), and when the expiry was last told. */
  private final Map<String, String> warnings = new ConcurrentHashMap<>();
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
    this.caBundle = caBundle(System.getenv());
    this.repositoryTls = caBundle.map(CaBundle::clientContext);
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
        this::repository,
        pesPullBundles(),
        this::secretRefusal);
  }

  /*
   * The CA files of the bundle: the controller's ca.crt and, with a secret of their own, the
   * consistent region operators'.
   */
  private static Optional<CaBundle> caBundle(Map<String, String> env) {
    var files = new ArrayList<Path>();
    for (var name : List.of(ClusterTls.CA_FILE_ENV, OPERATOR_CA_FILE_ENV)) {
      var file = env.get(name);
      if (file != null && !file.isBlank()) {
        files.add(Path.of(file.trim()));
      }
    }
    return files.isEmpty() ? Optional.empty() : Optional.of(new CaBundle(files));
  }

  /* The ca.crt of the consistent region operators' secret, if they have their own. */
  public static final String OPERATOR_CA_FILE_ENV = "STREAMS_TLS_OPERATOR_CA_FILE";

  /**
   * With TLS: publishes the CA bundle in its config map (CaBundle.CONFIG_MAP), which the PE pods
   * mount, if it changed (a new CA in the files, a retired one past its grace). The first call
   * takes what the config map has (an earlier controller's retired CAs). Without TLS: deletes the
   * config map, if there is one. Failures are logged, once while they last; call again later.
   */
  public synchronized void publishCaBundle() {
    var configMaps = client.configMaps().inNamespace(namespace);
    try {
      if (caBundle.isEmpty()) {
        if (!bundleRestored) {
          bundleRestored = true;
          if (configMaps.withName(CaBundle.CONFIG_MAP).get() != null) {
            configMaps.withName(CaBundle.CONFIG_MAP).delete();
            LOGGER.info("TLS is off: deleted the config map {}", CaBundle.CONFIG_MAP);
          }
        }
        return;
      }
      var bundle = caBundle.get();
      var now = Instant.now();
      var existing = configMaps.withName(CaBundle.CONFIG_MAP).get();
      if (!bundleRestored && existing != null) {
        var annotations = existing.getMetadata().getAnnotations();
        bundle.restore(
            existing.getData() == null ? null : existing.getData().get(CaBundle.KEY),
            CaBundle.parseRetired(
                annotations == null ? null : annotations.get(CaBundle.RETIRED_ANNOTATION)),
            now);
      }
      bundleRestored = true;
      bundle.refresh(now);
      var pem = bundle.pem();
      var retired = bundle.retiredJson();
      if (existing != null
          && existing.getData() != null
          && pem.equals(existing.getData().get(CaBundle.KEY))
          && existing.getMetadata().getAnnotations() != null
          && retired.equals(
              existing.getMetadata().getAnnotations().get(CaBundle.RETIRED_ANNOTATION))) {
        warnings.remove("publish");
        return;
      }
      var map =
          new ConfigMapBuilder()
              .withNewMetadata()
              .withName(CaBundle.CONFIG_MAP)
              .withNamespace(namespace)
              .withLabels(Map.of("app.kubernetes.io/part-of", "osstreams"))
              .withAnnotations(Map.of(CaBundle.RETIRED_ANNOTATION, retired))
              .endMetadata()
              .withData(Map.of(CaBundle.KEY, pem))
              .build();
      configMaps.resource(map).createOr(NonDeletingOperation::update);
      LOGGER.info(
          "Published {} CA certificates in the config map {} ({} retired)",
          bundle.certificates().size(),
          CaBundle.CONFIG_MAP,
          bundle.retiredSeconds().size());
      warnings.remove("publish");
    } catch (RuntimeException e) {
      warnOnce(
          "publish",
          "Cannot publish the CA certificates in the config map "
              + CaBundle.CONFIG_MAP
              + ": "
              + Objects.toString(e.getMessage(), e.getClass().getSimpleName()));
    }
  }

  @Override
  public Optional<String> secretRefusal(String ns, String secret) {
    return ProtectedSecrets.refusal(client, ns, getProtectedSecrets(), secret);
  }

  private RedisBundleRepository repository(String ns) {
    return repositories.computeIfAbsent(
        ns, n -> new RedisBundleRepository(n, repositoryPassword, repositoryTls));
  }

  /* Warns once while a failure of the same kind and message lasts. */
  private void warnOnce(String kind, String message) {
    if (!message.equals(warnings.put(kind, message))) {
      LOGGER.warn("{}", message);
    }
  }

  /**
   * With TLS: if the bundle repository of the controller's pod does not serve the certificate of
   * the files that the controller and the repository mount (the secret changed: a renewal, a new
   * CA), has it read them again; a certificate of another CA, {@link ClusterTls#caSwitchDelay}
   * after the controller first saw it, as the API's server does, so that the clients trust its CA
   * first. Both over the pod's loopback interface, whatever CA the clients trust. Warns, once a
   * day, when the certificate expires within 30 days. Failures are logged, once while they last;
   * call again later.
   */
  public synchronized void reloadRepositoryTls() {
    var file = System.getenv(ClusterTls.CERT_FILE_ENV);
    if (repositoryTls.isEmpty() || file == null || file.isBlank()) {
      return;
    }
    try {
      var certificate = Pem.certificates(Files.readAllBytes(Path.of(file.trim()))).get(0);
      var now = Instant.now();
      var expires = ClusterTls.notAfter(certificate);
      if (now.plus(Duration.ofDays(30)).isAfter(expires)
          && now.isAfter(expiryWarned.plus(Duration.ofDays(1)))) {
        expiryWarned = now;
        LOGGER.warn(
            "The TLS certificate of the REST API and the bundle repository expires at {}: renew"
                + " it (a helm upgrade renews the chart's own; see tls in the chart's values)",
            expires);
      }
      var repository = repository(namespace);
      var served = repository.served();
      if (served.equals(certificate)) {
        switchingTo = null;
        warnings.remove("reload");
        return;
      }
      if (!ClusterTls.sameIssuer(served, certificate)) {
        var fingerprint = CaBundle.fingerprint(certificate);
        if (!fingerprint.equals(switchingTo)) {
          switchingTo = fingerprint;
          switchingSince = now;
          LOGGER.info(
              "The TLS certificate of the bundle repository is now {}, of another CA: it is"
                  + " served in {} s, once the clients trust the CA",
              ClusterTls.describe(certificate),
              ClusterTls.caSwitchDelay(System.getenv()).toSeconds());
        }
        if (now.isBefore(switchingSince.plus(ClusterTls.caSwitchDelay(System.getenv())))) {
          return;
        }
      }
      repository.reloadTls();
      switchingTo = null;
      warnings.remove("reload");
    } catch (Exception e) {
      warnOnce(
          "reload",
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
