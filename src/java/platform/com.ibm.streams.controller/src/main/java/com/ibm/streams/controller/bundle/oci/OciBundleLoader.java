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
import java.util.ArrayList;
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

  private static final Duration TIMEOUT = Duration.ofSeconds(60);
  private static final Duration BLOB_TIMEOUT = Duration.ofMinutes(10);

  /* The client of the registries: CA certificates and proxy of the environment (RegistryHttp). */
  private static final class Shared {
    static final HttpClient HTTP = RegistryHttp.client(System.getenv());
  }

  private final HttpClient http;
  private final Set<String> insecureRegistries;
  private final Duration timeout;
  private final Duration blobTimeout;

  /**
   * A loader with the shared HTTP client (the registries' CA certificates and proxy of the
   * environment, see {@link RegistryHttp}) and the insecure registries of the environment.
   */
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
    var client = client(ref, credentials);
    if (pullPolicy != EBundlePullPolicy.Always && cached.isPresent()) {
      var source = repository.getSource(name).flatMap(OciBundleLoader::parseSource);
      if (source.isPresent() && source.get().isUnchangedPull(ref, cached.get())) {
        /*
         * The job is pinned to it, and its PEs pull it: only if the registry still has it (a
         * registry may garbage-collect what no tag names any more).
         */
        var pin = new BundlePin(ref, source.get().manifest, source.get().blob, cached.get().length);
        if (inRegistry(client, pin)) {
          LOGGER.info("Bundle {} of {} already present in the repository", name, ref);
          return new Loaded(cached.get(), pin);
        }
        LOGGER.warn(
            "Bundle {} in the repository is {}, which the registry no longer has: pulling {}",
            name,
            pin,
            ref);
      }
    }
    if (insecureRegistries.contains(ref.registry())) {
      LOGGER.warn("Pulling {} over plain HTTP (insecure registry)", ref);
    }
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
   * entry for the name follows the submissions. With {@code checkRegistry} (the PEs pull the
   * bundle), a bundle of the repository is used only if the registry still has it.
   *
   * @throws BundleLoadException with the reason if it cannot be loaded
   */
  public byte[] loadPinned(
      String name,
      BundlePin pin,
      Optional<RegistryCredentials> credentials,
      IBundleRepository repository,
      boolean checkRegistry) {
    var ref = pin.pinnedReference();
    var client = client(ref, credentials);
    Optional<byte[]> cached = Optional.empty();
    try {
      cached = repository.get(name);
    } catch (BundleLoadException e) {
      /*
       * The repository is only a cache here.
       */
      LOGGER.warn("Bundle {}: {}; pulling {} from its registry", name, e.getMessage(), pin);
    }
    if (cached.isPresent() && pin.matches(cached.get())) {
      /*
       * The PEs that this load is for pull the bundle from the registry: it must still be there.
       */
      if (checkRegistry && !client.hasBlob(pin.blob())) {
        throw new BundleLoadException(
            "the registry no longer has the bundle the job is pinned to ("
                + pin
                + "), which its processing elements pull: submit the job again");
      }
      LOGGER.info("Bundle {} in the repository is the pinned {}", name, pin.blob());
      return cached.get();
    }
    if (insecureRegistries.contains(ref.registry())) {
      LOGGER.warn("Pulling {} over plain HTTP (insecure registry)", ref);
    }
    var content = client.getBlob(pin.descriptor());
    LOGGER.info("Bundle {} pulled as pinned: {}", name, pin);
    return content;
  }

  private OciRegistryClient client(OciReference ref, Optional<RegistryCredentials> credentials) {
    return new OciRegistryClient(http, ref, credentials, insecureRegistries, timeout, blobTimeout);
  }

  /* True if the registry still has the pinned manifest and bundle. */
  private static boolean inRegistry(OciRegistryClient client, BundlePin pin) {
    return client.hasManifest(pin.manifest()) && client.hasBlob(pin.blob());
  }

  /**
   * What a job that has no pin (an earlier controller submitted it) is pinned to, if there is
   * positive evidence that it is the bundle its PEs run (the evidence decides on the content: the
   * build ID of the job's AADLs). The candidates, in order: the bundle that the repository holds
   * under {@code name} if the controller pulled it from that reference and the registry still has
   * it; then what the reference names in the registry now (its bundle is pulled, not stored).
   * Without evidence the job is not pinned, and the resolution says why.
   *
   * @throws BundleLoadException if the registry cannot be asked: try again later
   */
  public PinResolution resolvePin(
      String name,
      OciReference ref,
      Optional<RegistryCredentials> credentials,
      IBundleRepository repository,
      PinResolution.Evidence evidence) {
    var client = client(ref, credentials);
    var reasons = new ArrayList<String>();
    Optional<byte[]> cached = Optional.empty();
    try {
      cached = repository.get(name);
    } catch (BundleLoadException e) {
      LOGGER.warn("Bundle {}: {}; asking the registry of {}", name, e.getMessage(), ref);
    }
    if (cached.isPresent()) {
      var source = repository.getSource(name).flatMap(OciBundleLoader::parseSource);
      if (source.isPresent() && source.get().isUnchangedPull(ref, cached.get())) {
        var pin = new BundlePin(ref, source.get().manifest, source.get().blob, cached.get().length);
        var mismatch = evidence.mismatch(cached.get());
        if (mismatch.isPresent()) {
          reasons.add("the bundle repository's " + pin.blob() + " " + mismatch.get());
        } else if (!inRegistry(client, pin)) {
          reasons.add("the bundle repository's " + pin.blob() + " is no longer in the registry");
        } else {
          LOGGER.info("Bundle {} of {} in the repository pins it", name, ref);
          return PinResolution.pinned(pin);
        }
      } else {
        reasons.add("the bundle repository's " + name + " was not pulled from " + ref);
      }
    } else {
      reasons.add("the bundle repository has no " + name);
    }
    var manifest = client.getManifest();
    OciManifest.Descriptor layer;
    try {
      layer = manifest.bundleLayer();
    } catch (IllegalArgumentException e) {
      throw new BundleLoadException(ref + " is not a bundle: " + e.getMessage());
    }
    var content = client.getBlob(layer);
    var mismatch = evidence.mismatch(content);
    if (mismatch.isPresent()) {
      reasons.add("what " + ref + " names now, " + layer.digest() + ", " + mismatch.get());
      return PinResolution.notPinned(String.join("; ", reasons));
    }
    LOGGER.info("Bundle {} is {}, manifest {}: the job runs it", ref, layer, manifest.digest());
    return PinResolution.pinned(
        new BundlePin(ref, manifest.digest(), layer.digest(), layer.size()));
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
