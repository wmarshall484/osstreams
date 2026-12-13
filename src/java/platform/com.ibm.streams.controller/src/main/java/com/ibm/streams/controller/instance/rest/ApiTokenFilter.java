/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance.rest;

import java.util.concurrent.TimeUnit;
import javax.ws.rs.container.ContainerRequestContext;
import javax.ws.rs.container.ContainerRequestFilter;
import javax.ws.rs.container.PreMatching;
import javax.ws.rs.core.HttpHeaders;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Refuses, with {@code 401 Unauthorized} and {@code WWW-Authenticate: Bearer}, every request that
 * does not carry {@code Authorization: Bearer <token>} with the API's token. Before resources are
 * matched: a request without the token learns nothing, not even whether a path exists.
 *
 * <p>Each refusal is logged at debug level (method, path, and why: no token, another scheme, a
 * wrong token), and at most one warning a minute sums them up. Neither shows a presented token.
 */
@PreMatching
public class ApiTokenFilter implements ContainerRequestFilter {

  private static final Logger LOGGER = LoggerFactory.getLogger(ApiTokenFilter.class);
  private static final String REALM = "streams";
  private static final long WARNING_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);
  private static final int MAX_PATH_LENGTH = 200;

  private final ApiToken token;

  /* Refusals since the last warning, and when that was; guarded by this. */
  private long refused;
  private long lastWarning;
  private boolean warned;

  public ApiTokenFilter(ApiToken token) {
    this.token = token;
  }

  @Override
  public void filter(ContainerRequestContext request) {
    var authorization = request.getHeaderString(HttpHeaders.AUTHORIZATION);
    if (token.authorizes(authorization)) {
      return;
    }
    String reason;
    String challenge;
    if (authorization == null) {
      reason = "no token";
      challenge = "Bearer realm=\"" + REALM + "\"";
    } else if (!authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
      reason = "not a bearer token";
      challenge = "Bearer realm=\"" + REALM + "\"";
    } else {
      reason = "a wrong token";
      challenge = "Bearer realm=\"" + REALM + "\", error=\"invalid_token\"";
    }
    record(request.getMethod(), request.getUriInfo().getRequestUri().getRawPath(), reason);
    request.abortWith(
        Response.status(Response.Status.UNAUTHORIZED)
            .header(HttpHeaders.WWW_AUTHENTICATE, challenge)
            .type(MediaType.TEXT_PLAIN_TYPE)
            .entity("This API wants the header Authorization: Bearer <the token of its secret>\n")
            .build());
  }

  private void record(String method, String rawPath, String reason) {
    /*
     * The raw path is percent-encoded: no line breaks reach the log.
     */
    var path =
        rawPath == null
            ? ""
            : rawPath.length() > MAX_PATH_LENGTH
                ? rawPath.substring(0, MAX_PATH_LENGTH) + "..."
                : rawPath;
    LOGGER.debug("Refused {} {}: {}", method, path, reason);
    long count;
    synchronized (this) {
      refused += 1;
      var now = System.nanoTime();
      if (warned && now - lastWarning < WARNING_INTERVAL_NANOS) {
        return;
      }
      count = refused;
      refused = 0;
      lastWarning = now;
      warned = true;
    }
    LOGGER.warn(
        "Refused {} request(s) without the API token (the last: {} {}, {}); at most one such"
            + " warning a minute, each refusal at debug level",
        count,
        method,
        path,
        reason);
  }
}
