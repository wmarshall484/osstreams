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
 * Loads a job's bundle from an OCI registry, for the controller (the application's ADL).
 *
 * <p>When a job is submitted, its reference is resolved and the job is pinned to what it names then
 * ({@link BundlePin}: manifest and bundle digests); every later load of the job's bundle uses the
 * pin ({@link #loadPinned}), and so do the job's PE pods, which pull the bundle by its digest. The
 * bundle repository is the controller's cache: a submission stores the bundle there, under the
 * job's bundle name, and records where it came from (JSON: reference, manifest digest, bundle
 * digest).
 *
 * <p>Pull policies, as for container images, at submission:
 *
 * <ul>
 *   <li>{@code IfNotPresent}: the bundle in the repository is used without asking the registry if
 *       the controller pulled it from the same reference (for a digest reference: the same manifest
 *       digest) and it is unchanged since (its digest is the one recorded). Otherwise as {@code
 *       Always}.
 *   <li>{@code Always}: the manifest is pulled each time a job is submitted; the bundle itself only
 *       if the repository does not hold that content already.
 * </ul>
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

  /** A bundle loaded from a registry, and what pins it. */
  public static final class Loaded {
    private final byte[] content;
    private final BundlePin pin;

    Loaded(byte[] content, BundlePin pin) {
      this.content = content;
      this.pin = pin;
    }

    public byte[] content() {
      return content;
    }

    public BundlePin pin() {
      return pin;
    }
  }

  /**
   * The bundle of the reference, from the repository or the registry, stored in the repository
   * under {@code name}, and its pin: what the reference names now (with {@code IfNotPresent}, what
   * it named when the repository's bundle was pulled).
   *
   * @throws BundleLoadException with the reason if it cannot be loaded
   */
  public Loaded load(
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
        return new Loaded(
            cached.get(),
            new BundlePin(ref, source.get().manifest, source.get().blob, cached.get().length));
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
    return new Loaded(content, new BundlePin(ref, manifest.digest(), layer.digest(), layer.size()));
  }

  /**
   * The pinned bundle: the content the repository holds under {@code name} if it is the pinned one,
   * else the blob of the pin from the registry, by its digest (no manifest is asked for, so a tag
   * that moved does not matter). What the registry gives is not stored in the repository, whose
   * entry for the name follows the submissions.
   *
   * @throws BundleLoadException with the reason if it cannot be loaded
   */
  public byte[] loadPinned(
      String name,
      BundlePin pin,
      Optional<RegistryCredentials> credentials,
      IBundleRepository repository) {
    try {
      var cached = repository.get(name);
      if (cached.isPresent() && pin.matches(cached.get())) {
        LOGGER.info("Bundle {} in the repository is the pinned {}", name, pin.blob());
        return cached.get();
      }
    } catch (BundleLoadException e) {
      /*
       * The repository is only a cache here.
       */
      LOGGER.warn("Bundle {}: {}; pulling {} from its registry", name, e.getMessage(), pin);
    }
    var ref = pin.pinnedReference();
    if (insecureRegistries.contains(ref.registry())) {
      LOGGER.warn("Pulling {} over plain HTTP (insecure registry)", ref);
    }
    var client =
        new OciRegistryClient(http, ref, credentials, insecureRegistries, timeout, blobTimeout);
    var content = client.getBlob(pin.descriptor());
    LOGGER.info("Bundle {} pulled as pinned: {}", name, pin);
    return content;
  }

  /**
   * What the reference of a job that was not pinned yet (submitted by an earlier controller) is
   * pinned to: the bundle that the repository holds under {@code name} if the controller pulled it
   * from that reference and it is unchanged since (what the job's PEs fetched), else what the
   * reference names in the registry now (its manifest; the bundle is not pulled).
   *
   * @throws BundleLoadException with the reason if the registry cannot be asked
   */
  public BundlePin resolvePin(
      String name,
      OciReference ref,
      Optional<RegistryCredentials> credentials,
      IBundleRepository repository) {
    try {
      var cached = repository.get(name);
      if (cached.isPresent()) {
        var source = repository.getSource(name).flatMap(OciBundleLoader::parseSource);
        if (source.isPresent() && source.get().isUnchangedPull(ref, cached.get())) {
          LOGGER.info("Bundle {} of {} in the repository pins it", name, ref);
          return new BundlePin(ref, source.get().manifest, source.get().blob, cached.get().length);
        }
      }
    } catch (BundleLoadException e) {
      LOGGER.warn("Bundle {}: {}; asking the registry of {}", name, e.getMessage(), ref);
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
    if (layer.size() > OciRegistryClient.MAX_BLOB_SIZE) {
      throw new BundleLoadException(
          "the bundle of " + ref + " is too large: " + layer.size() + " bytes");
    }
    LOGGER.info("Bundle {} is {}, manifest {}", ref, layer, manifest.digest());
    return new BundlePin(ref, manifest.digest(), layer.digest(), layer.size());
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
