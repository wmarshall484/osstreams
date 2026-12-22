/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle.oci;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;

/**
 * The bundle of a job from an OCI registry, pinned when the job is submitted: the job's reference
 * (registry, repository, and the tag or digest it named), the digest of the manifest that the
 * reference named then, and the digest and size of the bundle, the manifest's layer.
 *
 * <p>Everything that loads the job's bundle after its submission uses the pin, never the tag again:
 * the controller for a width change or a resumed submission, and the init container of every PE
 * pod, which pulls the blob by its digest. So every PE of the job runs the bundle the job was
 * submitted with, whatever the tag names later. The pin is kept on the job, as the JSON of the
 * annotation {@code streams.ibm.com/bundle}:
 *
 * <pre>
 * {"reference":"oci://registry.example.com/team/app:1.0","manifest":"sha256:...",
 *  "blob":"sha256:...","size":123456}
 * </pre>
 */
public final class BundlePin {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final OciReference reference;
  private final Digest manifest;
  private final Digest blob;
  private final long size;

  public BundlePin(OciReference reference, Digest manifest, Digest blob, long size) {
    if (reference == null || manifest == null || blob == null) {
      throw new IllegalArgumentException("a bundle pin needs a reference and two digests");
    }
    if (size < 0 || size > OciRegistryClient.MAX_BLOB_SIZE) {
      throw new IllegalArgumentException("invalid bundle size " + size);
    }
    this.reference = reference;
    this.manifest = manifest;
    this.blob = blob;
    this.size = size;
  }

  /** The reference the job named its bundle by, as it was when the job was pinned. */
  public OciReference reference() {
    return reference;
  }

  /** The digest of the manifest that the reference named when the job was pinned. */
  public Digest manifest() {
    return manifest;
  }

  /** The digest of the bundle, the layer of the manifest. */
  public Digest blob() {
    return blob;
  }

  /** The size of the bundle in bytes. */
  public long size() {
    return size;
  }

  /** The reference of the pinned manifest: {@code <registry>/<repository>@<manifest digest>}. */
  public OciReference pinnedReference() {
    return OciReference.parse(
        OciReference.SCHEME + reference.registry() + "/" + reference.repository() + "@" + manifest);
  }

  /** The descriptor of the bundle, to pull it as a blob of the repository. */
  OciManifest.Descriptor descriptor() {
    return new OciManifest.Descriptor(OciManifest.SAB_MEDIA_TYPE, blob, size, null);
  }

  /** True if the content is the pinned bundle: its size and its digest. */
  public boolean matches(byte[] content) {
    return content != null && content.length == size && blob.matches(content);
  }

  public String toJson() {
    ObjectNode node = MAPPER.createObjectNode();
    node.put("reference", OciReference.SCHEME + reference);
    node.put("manifest", manifest.toString());
    node.put("blob", blob.toString());
    node.put("size", size);
    return node.toString();
  }

  /**
   * Parses the JSON of {@link #toJson()}.
   *
   * @throws IllegalArgumentException with the reason if it is not a valid pin
   */
  public static BundlePin parse(String json) {
    JsonNode node;
    try {
      node = MAPPER.readTree(json);
    } catch (JsonProcessingException e) {
      throw new IllegalArgumentException("not JSON: " + e.getOriginalMessage());
    } catch (IOException e) {
      throw new IllegalArgumentException("not JSON: " + e.getMessage());
    }
    if (node == null || !node.isObject()) {
      throw new IllegalArgumentException("not a JSON object");
    }
    var size = node.path("size");
    if (!size.canConvertToLong()) {
      throw new IllegalArgumentException("no size");
    }
    return new BundlePin(
        OciReference.parse(node.path("reference").asText("")),
        Digest.parse(node.path("manifest").asText(null)),
        Digest.parse(node.path("blob").asText(null)),
        size.asLong());
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof BundlePin && ((BundlePin) o).toJson().equals(toJson());
  }

  @Override
  public int hashCode() {
    return toJson().hashCode();
  }

  @Override
  public String toString() {
    return reference + " pinned to " + blob + " (" + size + " bytes, manifest " + manifest + ")";
  }
}
