/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle.oci;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * A bundle in an OCI registry, written {@code oci://<registry>/<repository>:<tag>} or {@code
 * oci://<registry>/<repository>@<digest>} (or both, {@code :<tag>@<digest>}; the digest wins).
 *
 * <p>The registry is a host name or address with an optional port; there is no default registry.
 * The repository and the tag follow the OCI distribution specification. A tag or a digest is
 * required.
 */
public final class OciReference {

  public static final String SCHEME = "oci://";

  /* Registry: a host name, an IPv4 address or a bracketed IPv6 address, then an optional port. */
  private static final String LABEL = "[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?";
  private static final Pattern REGISTRY =
      Pattern.compile(
          "(?:" + LABEL + "(?:\\." + LABEL + ")*|\\[[0-9A-Fa-f:.]+\\])(?::[0-9]{1,5})?");
  /* The OCI distribution specification's repository name and tag. */
  private static final Pattern REPOSITORY =
      Pattern.compile(
          "[a-z0-9]+(?:(?:\\.|_|__|-+)[a-z0-9]+)*(?:/[a-z0-9]+(?:(?:\\.|_|__|-+)[a-z0-9]+)*)*");
  private static final Pattern TAG = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9._-]{0,127}");
  private static final int MAX_NAME_LENGTH = 255;

  private final String registry;
  private final String repository;
  private final String tag;
  private final Digest digest;

  private OciReference(String registry, String repository, String tag, Digest digest) {
    this.registry = registry;
    this.repository = repository;
    this.tag = tag;
    this.digest = digest;
  }

  /** True if the URL uses the {@code oci://} scheme (case-insensitive). */
  public static boolean isOci(String url) {
    return url != null && url.regionMatches(true, 0, SCHEME, 0, SCHEME.length());
  }

  /** Parses an {@code oci://} URL; throws IllegalArgumentException with the reason if invalid. */
  public static OciReference parse(String url) {
    if (!isOci(url)) {
      throw new IllegalArgumentException("not an " + SCHEME + " URL: " + url);
    }
    var rest = url.substring(SCHEME.length());
    var slash = rest.indexOf('/');
    if (slash <= 0) {
      throw new IllegalArgumentException(
          "invalid OCI reference "
              + url
              + ": expected "
              + SCHEME
              + "<registry>/<repository>:<tag>");
    }
    var registry = rest.substring(0, slash).toLowerCase(Locale.ROOT);
    var name = rest.substring(slash + 1);
    if (!REGISTRY.matcher(registry).matches()) {
      throw new IllegalArgumentException("invalid registry in " + url + ": " + registry);
    }
    Digest digest = null;
    var at = name.indexOf('@');
    if (at >= 0) {
      try {
        digest = Digest.parse(name.substring(at + 1));
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("invalid OCI reference " + url + ": " + e.getMessage());
      }
      name = name.substring(0, at);
    }
    String tag = null;
    var colon = name.lastIndexOf(':');
    if (colon > name.lastIndexOf('/')) {
      tag = name.substring(colon + 1);
      name = name.substring(0, colon);
      if (!TAG.matcher(tag).matches()) {
        throw new IllegalArgumentException("invalid tag in " + url + ": " + tag);
      }
    }
    if (!REPOSITORY.matcher(name).matches()
        || registry.length() + name.length() >= MAX_NAME_LENGTH) {
      throw new IllegalArgumentException(
          "invalid repository in "
              + url
              + ": "
              + name
              + " (lower-case letters, digits and separators, see the OCI distribution"
              + " specification)");
    }
    if (tag == null && digest == null) {
      throw new IllegalArgumentException(
          "no tag or digest in " + url + ": add :<tag> or @sha256:<digest>");
    }
    return new OciReference(registry, name, tag, digest);
  }

  /** The registry as written in the reference, lower case: host[:port]. */
  public String registry() {
    return registry;
  }

  /**
   * The host[:port] to send requests to: the registry, except for Docker Hub, whose API is served
   * by registry-1.docker.io.
   */
  public String apiHost() {
    return registry.equals("docker.io") || registry.equals("index.docker.io")
        ? "registry-1.docker.io"
        : registry;
  }

  public String repository() {
    return repository;
  }

  /** The tag, or null. */
  public String tag() {
    return tag;
  }

  /** The digest, or null. */
  public Digest digest() {
    return digest;
  }

  /** What to ask the manifests endpoint for: the digest if there is one, else the tag. */
  public String manifestReference() {
    return digest != null ? digest.toString() : tag;
  }

  /**
   * The name under which the bundle is kept in the bundle repository when the job does not name it:
   * the last component of the repository and the tag (or the digest's first 16 digits), with a hash
   * of registry and repository for tags, so that tags of different repositories never share a name,
   * e.g. {@code myapp-1.2.0-3f1c9a0b.sab} or {@code myapp-sha256-0123456789abcdef.sab}.
   */
  public String defaultBundleName() {
    var last = repository.substring(repository.lastIndexOf('/') + 1);
    if (digest != null) {
      return last + "-" + digest.algorithm() + "-" + digest.hex().substring(0, 16) + ".sab";
    }
    var where = Digest.sha256((registry + "/" + repository).getBytes(StandardCharsets.UTF_8));
    return last + "-" + tag + "-" + where.hex().substring(0, 8) + ".sab";
  }

  /** {@code <registry>/<repository>[:<tag>][@<digest>]}. */
  @Override
  public String toString() {
    var sb = new StringBuilder(registry).append('/').append(repository);
    if (tag != null) {
      sb.append(':').append(tag);
    }
    if (digest != null) {
      sb.append('@').append(digest);
    }
    return sb.toString();
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof OciReference && o.toString().equals(toString());
  }

  @Override
  public int hashCode() {
    return toString().hashCode();
  }
}
