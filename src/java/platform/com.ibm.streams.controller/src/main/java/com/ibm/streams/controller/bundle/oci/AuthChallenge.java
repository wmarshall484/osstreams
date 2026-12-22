/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.bundle.oci;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * A challenge of a {@code WWW-Authenticate} response header (RFC 9110, section 11), such as the
 * {@code Bearer realm="https://auth.docker.io/token",service="registry.docker.io",scope="..."} of
 * the token authentication of the OCI distribution specification.
 */
public final class AuthChallenge {

  private final String scheme;
  private final Map<String, String> params = new LinkedHashMap<>();

  private AuthChallenge(String scheme) {
    this.scheme = scheme.toLowerCase(Locale.ROOT);
  }

  /** The authentication scheme, lower case ("basic", "bearer"). */
  public String scheme() {
    return scheme;
  }

  /** The parameter of that name (case-insensitive), unquoted. */
  public Optional<String> param(String name) {
    return Optional.ofNullable(params.get(name.toLowerCase(Locale.ROOT)));
  }

  public Map<String, String> params() {
    return Collections.unmodifiableMap(params);
  }

  /** The challenges of all the given header values, in order. Malformed parts are skipped. */
  public static List<AuthChallenge> parse(List<String> headerValues) {
    var result = new ArrayList<AuthChallenge>();
    for (var value : headerValues) {
      result.addAll(parse(value));
    }
    return result;
  }

  /** The challenges of one header value, in order. Malformed parts are skipped. */
  public static List<AuthChallenge> parse(String header) {
    var result = new ArrayList<AuthChallenge>();
    AuthChallenge current = null;
    var n = header.length();
    var i = 0;
    while (true) {
      while (i < n && (header.charAt(i) == ',' || Character.isWhitespace(header.charAt(i)))) {
        i += 1;
      }
      if (i >= n) {
        break;
      }
      var start = i;
      while (i < n && isTokenChar(header.charAt(i))) {
        i += 1;
      }
      if (i == start) {
        /* Not a token (e.g. a stray quote): skip the character. */
        i += 1;
        continue;
      }
      var token = header.substring(start, i);
      var j = i;
      while (j < n && Character.isWhitespace(header.charAt(j))) {
        j += 1;
      }
      if (current != null && j < n && header.charAt(j) == '=') {
        /* An auth-param of the current challenge: token BWS "=" BWS (token / quoted-string). */
        i = j + 1;
        while (i < n && Character.isWhitespace(header.charAt(i))) {
          i += 1;
        }
        var sb = new StringBuilder();
        if (i < n && header.charAt(i) == '"') {
          i += 1;
          while (i < n && header.charAt(i) != '"') {
            if (header.charAt(i) == '\\' && i + 1 < n) {
              i += 1;
            }
            sb.append(header.charAt(i));
            i += 1;
          }
          i += 1;
        } else {
          while (i < n && header.charAt(i) != ',' && !Character.isWhitespace(header.charAt(i))) {
            sb.append(header.charAt(i));
            i += 1;
          }
        }
        current.params.put(token.toLowerCase(Locale.ROOT), sb.toString());
      } else if (j < n && header.charAt(j) == '=') {
        /* A parameter before any scheme, or a token68: skip it. */
        i = j + 1;
        while (i < n && header.charAt(i) != ',') {
          i += 1;
        }
      } else {
        current = new AuthChallenge(token);
        result.add(current);
      }
    }
    return result;
  }

  private static boolean isTokenChar(char c) {
    return c > ' ' && c < 127 && "\"(),/:;<=>?@[\\]{}".indexOf(c) < 0;
  }

  @Override
  public String toString() {
    return scheme + " " + params;
  }
}
