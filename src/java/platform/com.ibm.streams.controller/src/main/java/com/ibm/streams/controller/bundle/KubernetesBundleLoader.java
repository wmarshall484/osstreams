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

package com.ibm.streams.controller.bundle;

import com.ibm.streams.controller.bundle.oci.BundlePin;
import com.ibm.streams.controller.bundle.oci.OciBundleLoader;
import com.ibm.streams.controller.bundle.oci.OciReference;
import com.ibm.streams.controller.bundle.oci.PinResolution;
import com.ibm.streams.controller.bundle.oci.RegistryCredentials;
import com.ibm.streams.controller.crds.jobs.BundleSpec;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.util.Base64;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class KubernetesBundleLoader implements IBundleLoader {

  private static final Logger LOGGER = LoggerFactory.getLogger(KubernetesBundleLoader.class);
  /* The key of the Docker configuration in a secret of type kubernetes.io/dockerconfigjson. */
  static final String DOCKER_CONFIG_JSON = ".dockerconfigjson";

  private final KubernetesClient client;
  private final OciBundleLoader oci;
  private final Function<String, IBundleRepository> repositories;
  /* The PE pods pull the bundles of pinned jobs: the registry must still have them. */
  private final boolean pesPull;
  /*
   * Why a job may not name a secret (a secret of the installation: ProtectedSecrets), if it may
   * not: its credentials would go to the job's URL.
   */
  private final BiFunction<String, String, Optional<String>> refusal;

  /**
   * @param client to read secrets
   * @param oci the loader of bundles from OCI registries
   * @param repositories the bundle repository of a namespace
   */
  public KubernetesBundleLoader(
      KubernetesClient client,
      OciBundleLoader oci,
      Function<String, IBundleRepository> repositories) {
    this(client, oci, repositories, true);
  }

  /** @param pesPull true if the PE pods of pinned jobs pull their bundle from the registry */
  public KubernetesBundleLoader(
      KubernetesClient client,
      OciBundleLoader oci,
      Function<String, IBundleRepository> repositories,
      boolean pesPull) {
    this(client, oci, repositories, pesPull, (ns, secret) -> Optional.empty());
  }

  /** @param refusal why a job may not name a secret (namespace, secret), if it may not */
  public KubernetesBundleLoader(
      KubernetesClient client,
      OciBundleLoader oci,
      Function<String, IBundleRepository> repositories,
      boolean pesPull,
      BiFunction<String, String, Optional<String>> refusal) {
    this.client = client;
    this.oci = oci;
    this.repositories = repositories;
    this.pesPull = pesPull;
    this.refusal = refusal;
  }

  /* Refuses a secret of the installation: its credentials would go to the job's URL. */
  private void checkSecret(String namespace, String secret) {
    var why = refusal.apply(namespace, secret);
    if (why.isPresent()) {
      throw new BundleLoadException(
          "spec.bundle.secret names the secret "
              + secret
              + ", which a job may not use: "
              + why.get());
    }
  }

  private static OciReference parseUrl(BundleSpec spec) {
    try {
      return OciReference.parse(spec.getUrl());
    } catch (IllegalArgumentException e) {
      throw new BundleLoadException("spec.bundle.url: " + e.getMessage());
    }
  }

  /* The credentials of the job's secret for the reference's registry, if the job names a secret. */
  private Optional<RegistryCredentials> credentials(
      BundleSpec spec, String namespace, OciReference ref) {
    return spec.getSecret() == null || spec.getSecret().isEmpty()
        ? Optional.empty()
        : registryCredentials(spec.getSecret(), namespace, ref);
  }

  /*
   * The bundle of an oci:// URL, stored in the repository under the job's bundle name (or one
   * derived from the reference), and its pin.
   */
  private Bundle loadFromRegistry(BundleSpec spec, String namespace) {
    var ref = parseUrl(spec);
    var name = spec.effectiveName();
    var loaded =
        oci.load(
            name,
            ref,
            spec.getPullPolicy(),
            credentials(spec, namespace, ref),
            repositories.apply(namespace));
    return new Bundle(name, loaded.content(), loaded.pin());
  }

  /*
   * The pinned bundle of a job: from its registry, by digest, whatever the job's URL names now. The
   * credentials are those of the job's secret for the pin's registry.
   */
  private Bundle loadPinned(BundleSpec spec, String namespace, BundlePin pin) {
    var name = pinnedName(spec, pin);
    var content =
        oci.loadPinned(
            name,
            pin,
            credentials(spec, namespace, pin.reference()),
            repositories.apply(namespace),
            pesPull);
    return new Bundle(name, content, pin);
  }

  /* The name of a pinned bundle: the job's bundle name, else the one its reference gives. */
  static String pinnedName(BundleSpec spec, BundlePin pin) {
    var name = spec.effectiveName();
    return name == null || name.isEmpty() ? pin.reference().defaultBundleName() : name;
  }

  @Override
  public PinResolution resolvePin(
      BundleSpec spec, String namespace, PinResolution.Evidence evidence) {
    if (!OciReference.isOci(spec.getUrl())) {
      return PinResolution.notPinned("the bundle does not come from an OCI registry");
    }
    var ref = parseUrl(spec);
    return oci.resolvePin(
        spec.effectiveName(),
        ref,
        credentials(spec, namespace, ref),
        repositories.apply(namespace),
        evidence);
  }

  /* The credentials for the reference's registry in a kubernetes.io/dockerconfigjson secret. */
  private Optional<RegistryCredentials> registryCredentials(
      String secretName, String namespace, OciReference ref) {
    checkSecret(namespace, secretName);
    var secret = client.secrets().inNamespace(namespace).withName(secretName).get();
    return registryCredentials(secret, secretName, ref);
  }

  /*
   * The credentials for the reference's registry in the secret (null if it does not exist), which
   * must hold a Docker configuration (.dockerconfigjson). None if the configuration has no entry
   * for the registry.
   */
  static Optional<RegistryCredentials> registryCredentials(
      Secret secret, String secretName, OciReference ref) {
    if (secret == null) {
      throw new BundleLoadException(
          "cannot find the secret " + secretName + " (spec.bundle.secret)");
    }
    var data = secret.getData();
    if (data == null || !data.containsKey(DOCKER_CONFIG_JSON)) {
      throw new BundleLoadException(
          "the secret "
              + secretName
              + " has no "
              + DOCKER_CONFIG_JSON
              + ": registry credentials need a secret of type kubernetes.io/dockerconfigjson");
    }
    Optional<RegistryCredentials> result;
    try {
      var json = Base64.getDecoder().decode(data.get(DOCKER_CONFIG_JSON));
      result = RegistryCredentials.fromDockerConfig(json, ref);
    } catch (IllegalArgumentException e) {
      throw new BundleLoadException("the secret " + secretName + ": " + e.getMessage());
    }
    if (result.isEmpty()) {
      LOGGER.warn(
          "Secret {} has no credentials for {}; pulling {} anonymously",
          secretName,
          ref.registry(),
          ref);
    }
    return result;
  }

  /* The bundle stored in the repository under the job's bundle name. */
  private Bundle loadFromRepository(BundleSpec spec, String namespace) {
    var repository = repositories.apply(namespace);
    var content =
        repository
            .get(spec.getName())
            .orElseThrow(
                () ->
                    new BundleLoadException(
                        "the bundle "
                            + spec.getName()
                            + " is not in the bundle repository (Redis hash apps)"));
    return new Bundle(spec.getName(), content);
  }

  @Override
  public Optional<Bundle> load(BundleSpec spec, String namespace, Optional<BundlePin> pin) {
    /*
     * A job pinned to a bundle of a registry when it was submitted.
     */
    if (pin.isPresent()) {
      return Optional.of(loadPinned(spec, namespace, pin.get()));
    }
    /*
     * An OCI registry.
     */
    if (OciReference.isOci(spec.getUrl())) {
      return Optional.of(loadFromRegistry(spec, namespace));
    }
    /*
     * The repository.
     */
    if (spec.getUrl() == null) {
      return Optional.of(loadFromRepository(spec, namespace));
    }
    /*
     * GitHub, with the token of the secret if the job names one.
     */
    String token = null;
    if (spec.getSecret() != null) {
      checkSecret(namespace, spec.getSecret());
      var secret = client.secrets().inNamespace(namespace).withName(spec.getSecret()).get();
      if (secret == null) {
        LOGGER.error("Cannot find secret {}", spec.getSecret());
        return Optional.empty();
      } else if (secret.getData() != null && secret.getData().containsKey("token")) {
        token = new String(Base64.getDecoder().decode(secret.getData().get("token")));
      } else {
        LOGGER.error("Secret {} does not contain a token", spec.getSecret());
        return Optional.empty();
      }
    }
    var content =
        BundleUtils.loadBundleFromGithub(
            spec.getName(),
            spec.getUrl(),
            token,
            spec.getPullPolicy(),
            repositories.apply(namespace));
    return content.map(c -> new Bundle(spec.getName(), c));
  }
}
