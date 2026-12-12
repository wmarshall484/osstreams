/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle.oci;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ibm.streams.controller.bundle.BundleLoadException;
import com.ibm.streams.controller.bundle.EBundlePullPolicy;
import com.ibm.streams.controller.bundle.IBundleRepository;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Loads a job's bundle from an OCI registry into the bundle repository, which the processing
 * elements fetch it from.
 *
 * <p>Pull policies, as for container images:
 *
 * <ul>
 *   <li>{@code IfNotPresent}: the bundle in the repository is used without asking the registry if
 *       the controller pulled it from the same reference (for a digest reference: the same manifest
 *       digest) and it is unchanged since (its digest is the one recorded). Otherwise as {@code
 *       Always}.
 *   <li>{@code Always}: the manifest is pulled each time the controller loads the bundle (job
 *       submission, change of a parallel width); the bundle itself only if the repository does not
 *       hold that content already.
 * </ul>
 *
 * <p>Where each bundle came from is recorded in the repository as JSON: reference, manifest digest,
 * bundle (layer) digest.
 */
public class OciBundleLoader {

  private static final Logger LOGGER = LoggerFactory.getLogger(OciBundleLoader.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** The variable with the registries reached with plain HTTP: host[:port], comma-separated. */
  public static final String INSECURE_REGISTRIES_ENV = "STREAMS_INSECURE_REGISTRIES";

  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration TIMEOUT = Duration.ofSeconds(60);
  private static final Duration BLOB_TIMEOUT = Duration.ofMinutes(10);

  private static final class Shared {
    static final HttpClient HTTP =
        HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
  }

  private final HttpClient http;
  private final Set<String> insecureRegistries;
  private final Duration timeout;
  private final Duration blobTimeout;

  /** A loader with the shared HTTP client and the insecure registries of the environment. */
  public static OciBundleLoader fromEnvironment() {
    return new OciBundleLoader(
        Shared.HTTP,
        parseRegistries(System.getenv(INSECURE_REGISTRIES_ENV)),
        TIMEOUT,
        BLOB_TIMEOUT);
  }

  public OciBundleLoader(
      HttpClient http, Set<String> insecureRegistries, Duration timeout, Duration blobTimeout) {
    this.http = http;
    this.insecureRegistries = insecureRegistries;
    this.timeout = timeout;
    this.blobTimeout = blobTimeout;
  }

  /** "a:5000, b" (commas or blanks; an http:// prefix and a trailing slash are dropped). */
  public static Set<String> parseRegistries(String value) {
    if (value == null) {
      return Set.of();
    }
    return Arrays.stream(value.split("[,\\s]+"))
        .map(s -> s.trim().toLowerCase(Locale.ROOT))
        .map(s -> s.startsWith("http://") ? s.substring(7) : s)
        .map(s -> s.endsWith("/") ? s.substring(0, s.length() - 1) : s)
        .filter(s -> !s.isEmpty())
        .collect(Collectors.toUnmodifiableSet());
  }

  public Set<String> insecureRegistries() {
    return insecureRegistries;
  }

  /**
   * The bundle of the reference, from the repository or the registry, stored in the repository
   * under {@code name}.
   *
   * @throws BundleLoadException with the reason if it cannot be loaded
   */
  public byte[] load(
      String name,
      OciReference ref,
      EBundlePullPolicy pullPolicy,
      Optional<RegistryCredentials> credentials,
      IBundleRepository repository) {
    var cached = repository.get(name);
    if (pullPolicy != EBundlePullPolicy.Always && cached.isPresent()) {
      var source = repository.getSource(name).flatMap(OciBundleLoader::parseSource);
      if (source.isPresent() && source.get().isUnchangedPull(ref, cached.get())) {
        LOGGER.info("Bundle {} of {} already present in the repository", name, ref);
        return cached.get();
      }
    }
    if (insecureRegistries.contains(ref.registry())) {
      LOGGER.warn("Pulling {} over plain HTTP (insecure registry)", ref);
    }
    var client =
        new OciRegistryClient(http, ref, credentials, insecureRegistries, timeout, blobTimeout);
    var manifest = client.getManifest();
    OciManifest.Descriptor layer;
    try {
      layer = manifest.bundleLayer();
    } catch (IllegalArgumentException e) {
      throw new BundleLoadException(ref + " is not a bundle: " + e.getMessage());
    }
    LOGGER.info("Bundle {} is {}, manifest {}", ref, layer, manifest.digest());
    byte[] content;
    if (cached.isPresent() && layer.digest().matches(cached.get())) {
      LOGGER.info("Bundle {} in the repository is already {}", name, layer.digest());
      content = cached.get();
    } else {
      content = client.getBlob(layer);
      LOGGER.info("Bundle {} pulled from {} ({} bytes)", name, ref, content.length);
      repository.put(name, content);
    }
    repository.putSource(name, new Source(ref, manifest.digest(), layer.digest()).toJson());
    return content;
  }

  /** Where a bundle came from. */
  static final class Source {
    final String reference;
    final Digest manifest;
    final Digest blob;

    Source(OciReference reference, Digest manifest, Digest blob) {
      this(reference.toString(), manifest, blob);
    }

    Source(String reference, Digest manifest, Digest blob) {
      this.reference = reference;
      this.manifest = manifest;
      this.blob = blob;
    }

    /**
     * True if the content is what was pulled from this reference: the same reference (a digest
     * reference: the same manifest), and the content has the recorded digest.
     */
    boolean isUnchangedPull(OciReference ref, byte[] content) {
      var same =
          ref.digest() != null ? ref.digest().equals(manifest) : ref.toString().equals(reference);
      return same && blob.matches(content);
    }

    String toJson() {
      ObjectNode node = MAPPER.createObjectNode();
      node.put("type", "oci");
      node.put("reference", reference);
      node.put("manifest", manifest.toString());
      node.put("blob", blob.toString());
      return node.toString();
    }
  }

  static Optional<Source> parseSource(String json) {
    try {
      var node = MAPPER.readTree(json);
      if (node == null || !"oci".equals(node.path("type").asText(""))) {
        return Optional.empty();
      }
      return Optional.of(
          new Source(
              node.path("reference").asText(""),
              Digest.parse(node.path("manifest").asText("")),
              Digest.parse(node.path("blob").asText(""))));
    } catch (IOException | IllegalArgumentException e) {
      return Optional.empty();
    }
  }
}
