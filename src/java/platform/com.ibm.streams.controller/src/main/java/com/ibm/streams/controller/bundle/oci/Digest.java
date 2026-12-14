/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle.oci;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.regex.Pattern;

/** A content digest of the OCI image specification, {@code <algorithm>:<hex>}. */
public final class Digest {

  /* The registered algorithms of the OCI image specification, with their encoded length. */
  private static final Map<String, Integer> ALGORITHMS = Map.of("sha256", 64, "sha512", 128);
  private static final Pattern HEX = Pattern.compile("[a-f0-9]+");

  private final String algorithm;
  private final String hex;

  private Digest(String algorithm, String hex) {
    this.algorithm = algorithm;
    this.hex = hex;
  }

  /** Parses {@code sha256:<64 hex digits>} or {@code sha512:<128 hex digits>}. */
  public static Digest parse(String value) {
    if (value == null) {
      throw new IllegalArgumentException("missing digest");
    }
    var colon = value.indexOf(':');
    if (colon < 0) {
      throw new IllegalArgumentException("invalid digest: " + value);
    }
    var algorithm = value.substring(0, colon);
    var hex = value.substring(colon + 1);
    var length = ALGORITHMS.get(algorithm);
    if (length == null) {
      throw new IllegalArgumentException("unsupported digest algorithm: " + value);
    }
    if (hex.length() != length || !HEX.matcher(hex).matches()) {
      throw new IllegalArgumentException("invalid digest: " + value);
    }
    return new Digest(algorithm, hex);
  }

  /** The digest of the content with the given algorithm. */
  public static Digest of(String algorithm, byte[] content) {
    if (!ALGORITHMS.containsKey(algorithm)) {
      throw new IllegalArgumentException("unsupported digest algorithm: " + algorithm);
    }
    return new Digest(
        algorithm, HexFormat.of().formatHex(messageDigest(algorithm).digest(content)));
  }

  /** The digest of the content of a file with the given algorithm, read in chunks. */
  public static Digest of(String algorithm, Path file) throws IOException {
    if (!ALGORITHMS.containsKey(algorithm)) {
      throw new IllegalArgumentException("unsupported digest algorithm: " + algorithm);
    }
    var digest = messageDigest(algorithm);
    var buffer = new byte[1 << 16];
    try (InputStream in = Files.newInputStream(file)) {
      for (int n; (n = in.read(buffer)) > 0; ) {
        digest.update(buffer, 0, n);
      }
    }
    return new Digest(algorithm, HexFormat.of().formatHex(digest.digest()));
  }

  public static Digest sha256(byte[] content) {
    return of("sha256", content);
  }

  private static MessageDigest messageDigest(String algorithm) {
    try {
      return MessageDigest.getInstance(algorithm.equals("sha256") ? "SHA-256" : "SHA-512");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** True if the content has this digest. */
  public boolean matches(byte[] content) {
    return content != null && equals(of(algorithm, content));
  }

  public String algorithm() {
    return algorithm;
  }

  public String hex() {
    return hex;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof Digest
        && ((Digest) o).algorithm.equals(algorithm)
        && ((Digest) o).hex.equals(hex);
  }

  @Override
  public int hashCode() {
    return algorithm.hashCode() * 31 + hex.hashCode();
  }

  @Override
  public String toString() {
    return algorithm + ":" + hex;
  }
}
