/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle.oci;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * A user name and password for a registry, from a Docker configuration file: the {@code
 * .dockerconfigjson} of a Kubernetes secret of type {@code kubernetes.io/dockerconfigjson}, as
 * {@code kubectl create secret docker-registry} makes it.
 */
public final class RegistryCredentials {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final Set<String> DOCKER_HUB =
      Set.of("docker.io", "index.docker.io", "registry-1.docker.io");

  private final String username;
  private final String password;

  public RegistryCredentials(String username, String password) {
    this.username = username;
    this.password = password;
  }

  public String username() {
    return username;
  }

  /** The value of an {@code Authorization} header for HTTP basic authentication. */
  public String basicAuthorization() {
    var pair = username + ":" + password;
    return "Basic " + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8));
  }

  /**
   * The credentials of the Docker configuration ({@code {"auths": {"<registry>": {"auth": ...}}}})
   * for the registry and repository of the reference, if it has an entry for them.
   *
   * <p>A key matches when its host[:port] is the reference's registry (Docker Hub's names are
   * interchangeable) and its path, if any, is a prefix of the repository; {@code http(s)://} and
   * the {@code /v1/} or {@code /v2/} of keys such as {@code https://index.docker.io/v1/} are
   * ignored. The longest match wins. An entry gives {@code username} and {@code password}, or
   * {@code auth}, base64 of {@code username:password}.
   *
   * @throws IllegalArgumentException if the configuration is not valid JSON or the matching entry
   *     has no usable credentials.
   */
  public static Optional<RegistryCredentials> fromDockerConfig(
      byte[] dockerConfigJson, OciReference ref) {
    JsonNode root;
    try {
      root = MAPPER.readTree(dockerConfigJson);
    } catch (IOException e) {
      throw new IllegalArgumentException("invalid Docker configuration: " + e.getMessage());
    }
    var auths = root == null ? null : root.get("auths");
    if (auths == null || !auths.isObject()) {
      throw new IllegalArgumentException("invalid Docker configuration: no \"auths\" object");
    }
    var registry = normalizeHost(ref.registry());
    JsonNode best = null;
    String bestKey = null;
    var bestLength = -1;
    for (var entry : auths.properties()) {
      var key = entry.getKey().trim();
      var lower = key.toLowerCase(Locale.ROOT);
      if (lower.startsWith("https://")) {
        key = key.substring(8);
      } else if (lower.startsWith("http://")) {
        key = key.substring(7);
      }
      var slash = key.indexOf('/');
      var host = normalizeHost(slash < 0 ? key : key.substring(0, slash));
      var path = slash < 0 ? "" : key.substring(slash + 1);
      if (path.matches("v[12]/?|/*")) {
        path = "";
      }
      path = path.replaceAll("/+$", "");
      if (!host.equals(registry)) {
        continue;
      }
      if (!path.isEmpty()
          && !ref.repository().equals(path)
          && !ref.repository().startsWith(path + "/")) {
        continue;
      }
      if (path.length() > bestLength) {
        best = entry.getValue();
        bestKey = entry.getKey();
        bestLength = path.length();
      }
    }
    if (best == null) {
      return Optional.empty();
    }
    var username = text(best, "username");
    var password = text(best, "password");
    if (!username.isEmpty() && !password.isEmpty()) {
      return Optional.of(new RegistryCredentials(username, password));
    }
    var auth = text(best, "auth");
    if (!auth.isEmpty()) {
      String pair;
      try {
        pair = new String(Base64.getDecoder().decode(auth.trim()), StandardCharsets.UTF_8);
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("the \"auth\" of " + bestKey + " is not base64");
      }
      var colon = pair.indexOf(':');
      if (colon <= 0) {
        throw new IllegalArgumentException(
            "the \"auth\" of " + bestKey + " is not base64 of <username>:<password>");
      }
      return Optional.of(
          new RegistryCredentials(pair.substring(0, colon), pair.substring(colon + 1)));
    }
    throw new IllegalArgumentException(
        "the entry "
            + bestKey
            + " has no username and password or auth"
            + (best.has("identitytoken") ? " (identity tokens are not supported)" : ""));
  }

  private static String normalizeHost(String host) {
    var lower = host.toLowerCase(Locale.ROOT);
    return DOCKER_HUB.contains(lower) ? "docker.io" : lower;
  }

  private static String text(JsonNode node, String field) {
    var value = node.get(field);
    return value == null || !value.isTextual() ? "" : value.asText();
  }

  @Override
  public String toString() {
    return "RegistryCredentials[" + username + "]";
  }
}
