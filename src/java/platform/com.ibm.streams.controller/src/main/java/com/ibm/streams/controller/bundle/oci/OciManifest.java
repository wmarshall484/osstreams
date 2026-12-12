/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle.oci;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * An image or artifact manifest of an OCI registry, reduced to what a bundle needs: its digest and
 * its layers (blobs).
 */
public final class OciManifest {

  /** The media type of a bundle (a .sab file, a zip archive) in a registry. */
  public static final String SAB_MEDIA_TYPE = "application/vnd.osstreams.sab.v1+zip";

  public static final String OCI_MANIFEST = "application/vnd.oci.image.manifest.v1+json";
  public static final String OCI_ARTIFACT_MANIFEST =
      "application/vnd.oci.artifact.manifest.v1+json";
  public static final String DOCKER_MANIFEST =
      "application/vnd.docker.distribution.manifest.v2+json";
  public static final String OCI_INDEX = "application/vnd.oci.image.index.v1+json";
  public static final String DOCKER_MANIFEST_LIST =
      "application/vnd.docker.distribution.manifest.list.v2+json";

  /** What to accept from the manifests endpoint. Indexes only to say that they are not bundles. */
  public static final List<String> ACCEPT =
      List.of(
          OCI_MANIFEST, OCI_ARTIFACT_MANIFEST, DOCKER_MANIFEST, OCI_INDEX, DOCKER_MANIFEST_LIST);

  private static final Set<String> INDEXES = Set.of(OCI_INDEX, DOCKER_MANIFEST_LIST);
  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** A content descriptor: media type, digest, size and the title annotation. */
  public static final class Descriptor {
    private final String mediaType;
    private final Digest digest;
    private final long size;
    private final String title;

    Descriptor(String mediaType, Digest digest, long size, String title) {
      this.mediaType = mediaType;
      this.digest = digest;
      this.size = size;
      this.title = title;
    }

    public String mediaType() {
      return mediaType;
    }

    public Digest digest() {
      return digest;
    }

    public long size() {
      return size;
    }

    /** The org.opencontainers.image.title annotation (oras sets the file name), or null. */
    public String title() {
      return title;
    }

    @Override
    public String toString() {
      return (title != null ? title + " " : "") + mediaType + " " + digest + " (" + size + " B)";
    }
  }

  private final Digest digest;
  private final String mediaType;
  private final List<Descriptor> layers;

  private OciManifest(Digest digest, String mediaType, List<Descriptor> layers) {
    this.digest = digest;
    this.mediaType = mediaType;
    this.layers = layers;
  }

  /**
   * Parses a manifest.
   *
   * @param content the manifest as the registry sent it
   * @param digest its digest
   * @param contentType the Content-Type of the response, used when the manifest has no mediaType
   * @throws IllegalArgumentException if it is not a manifest of a single artifact or image
   */
  public static OciManifest parse(byte[] content, Digest digest, String contentType) {
    JsonNode root;
    try {
      root = MAPPER.readTree(content);
    } catch (IOException e) {
      throw new IllegalArgumentException("invalid manifest: " + e.getMessage());
    }
    if (root == null || !root.isObject()) {
      throw new IllegalArgumentException("invalid manifest: not a JSON object");
    }
    var mediaType = root.path("mediaType").asText("");
    if (mediaType.isEmpty() && contentType != null) {
      mediaType = contentType.split(";", 2)[0].trim();
    }
    if (INDEXES.contains(mediaType) || root.has("manifests")) {
      throw new IllegalArgumentException(
          "it is an image index (several manifests, e.g. for several platforms), not a bundle"
              + " artifact");
    }
    /* Image manifests have layers, the artifact manifest of OCI 1.1 release candidates blobs. */
    var list = root.has("layers") ? root.get("layers") : root.path("blobs");
    var layers = new ArrayList<Descriptor>();
    for (var node : list) {
      var title = node.path("annotations").path("org.opencontainers.image.title");
      var size = node.path("size");
      if (!size.canConvertToLong() || size.asLong() < 0) {
        throw new IllegalArgumentException("invalid manifest: a layer has no valid size");
      }
      layers.add(
          new Descriptor(
              node.path("mediaType").asText(""),
              Digest.parse(node.path("digest").asText(null)),
              size.asLong(),
              title.isTextual() ? title.asText() : null));
    }
    return new OciManifest(digest, mediaType, Collections.unmodifiableList(layers));
  }

  public Digest digest() {
    return digest;
  }

  public String mediaType() {
    return mediaType;
  }

  public List<Descriptor> layers() {
    return layers;
  }

  /**
   * The layer that holds the bundle: the one layer of media type {@link #SAB_MEDIA_TYPE}, or else
   * the only layer, whatever its media type.
   *
   * @throws IllegalArgumentException if there is no such layer or more than one
   */
  public Descriptor bundleLayer() {
    var sabs =
        layers.stream()
            .filter(l -> l.mediaType().equals(SAB_MEDIA_TYPE))
            .collect(Collectors.toList());
    if (sabs.size() == 1) {
      return sabs.get(0);
    }
    if (sabs.size() > 1) {
      throw new IllegalArgumentException(
          "it has " + sabs.size() + " layers of media type " + SAB_MEDIA_TYPE + ": " + sabs);
    }
    if (layers.size() == 1) {
      return layers.get(0);
    }
    if (layers.isEmpty()) {
      throw new IllegalArgumentException("it has no layers");
    }
    throw new IllegalArgumentException(
        "it has "
            + layers.size()
            + " layers and none of media type "
            + SAB_MEDIA_TYPE
            + ": "
            + (layers.size() <= 3 ? layers : layers.subList(0, 3) + "..."));
  }
}
