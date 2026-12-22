/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance.rest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.regex.Pattern;

/**
 * A token of the REST APIs: the controller's ({@code streams-api.<namespace>:10000}) and the
 * consistent region operators'. Every request must carry one as {@code Authorization: Bearer
 * <token>}. The instance's token (the admin token) is the key {@link #SECRET_KEY} of a secret,
 * which the chart generates; the servers get it in {@link #ENV}. Each job has a token of its own
 * (JobTokens), which its processing elements get in {@link #ENV} and its consistent region operator
 * in {@link #JOB_ENV}.
 *
 * <p>Only the token's SHA-256 digest is kept, and presented tokens are compared by their digests in
 * constant time: neither the content nor the length of the token shows in how long a refusal takes.
 * The token is never logged, and no message quotes it.
 */
public final class ApiToken {

  /**
   * The token: the instance's in the controller and the consistent region operators, the job's in
   * the processing elements (with job tokens off, the instance's).
   */
  public static final String ENV = "STREAMS_API_TOKEN";

  /** The token of the operator's job, in a consistent region operator (with job tokens on). */
  public static final String JOB_ENV = "STREAMS_JOB_API_TOKEN";

  /** The secret of the token, in the controller: the PE pods get {@link #ENV} from it. */
  public static final String SECRET_ENV = "STREAMS_API_SECRET";

  /** The key of the token in its secret. */
  public static final String SECRET_KEY = "token";

  /*
   * A bearer token as RFC 6750 writes it (b64token): what fits in an HTTP header as is. White
   * space around it is ignored (a secret made from a file often ends with a newline).
   */
  private static final Pattern SYNTAX = Pattern.compile("[A-Za-z0-9._~+/-]+=*");

  private final byte[] digest;

  private ApiToken(String token) {
    this.digest = sha256(token);
  }

  static byte[] sha256(String value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }

  /**
   * @param token the token, white space around it ignored
   * @return the token
   * @throws IllegalArgumentException if the token is empty or is not a bearer token (letters,
   *     digits and {@code -._~+/}, then {@code =} signs); the message does not quote it
   */
  public static ApiToken of(String token) {
    var t = token == null ? "" : token.strip();
    if (t.isEmpty()) {
      throw new IllegalArgumentException("the token of the REST API is empty");
    }
    if (!SYNTAX.matcher(t).matches()) {
      throw new IllegalArgumentException(
          "the token of the REST API may only have letters, digits and -._~+/ (then = signs)");
    }
    return new ApiToken(t);
  }

  /**
   * The token in {@link #ENV}.
   *
   * @throws IllegalStateException if it is not set, or is not a valid token
   */
  public static ApiToken fromEnvironment() {
    var value = System.getenv(ENV);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException(
          ENV
              + " is not set: the REST API wants the token of its secret (key "
              + SECRET_KEY
              + "), which the chart sets");
    }
    try {
      return of(value);
    } catch (IllegalArgumentException e) {
      throw new IllegalStateException(ENV + ": " + e.getMessage(), e);
    }
  }

  /**
   * The token of the variable {@code name}, if it is set.
   *
   * @throws IllegalStateException if it is set and is not a valid token (the message does not quote
   *     it)
   */
  public static java.util.Optional<ApiToken> fromEnvironment(String name) {
    var value = System.getenv(name);
    if (value == null || value.isBlank()) {
      return java.util.Optional.empty();
    }
    try {
      return java.util.Optional.of(of(value));
    } catch (IllegalArgumentException e) {
      throw new IllegalStateException(name + ": " + e.getMessage(), e);
    }
  }

  /**
   * @param authorization the value of a request's {@code Authorization} header, or null
   * @return the token of {@code Bearer <token>} (the scheme in any case, white space around the
   *     token ignored), or null if the header is not that
   */
  public static String bearer(String authorization) {
    if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
      return null;
    }
    return authorization.substring(7).strip();
  }

  /**
   * @param authorization the value of a request's {@code Authorization} header, or null
   * @return whether it is {@code Bearer <this token>} (the scheme in any case)
   */
  public boolean authorizes(String authorization) {
    var presented = bearer(authorization);
    return presented != null && matches(presented);
  }

  /**
   * @param token a presented token, or null
   * @return whether it is this token; compared by their digests, in constant time
   */
  public boolean matches(String token) {
    return token != null && MessageDigest.isEqual(digest, sha256(token.strip()));
  }

  /** Never the token. */
  @Override
  public String toString() {
    return "ApiToken[hidden]";
  }
}
