/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance.rest;

import java.util.Optional;
import java.util.function.Function;
import javax.ws.rs.container.ContainerRequestContext;
import javax.ws.rs.container.ContainerRequestFilter;
import javax.ws.rs.container.PreMatching;
import javax.ws.rs.core.HttpHeaders;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Authenticates every request: it must carry {@code Authorization: Bearer <token>} with the
 * instance's token or a job's. The filter puts whose token it is in the request ({@link
 * ApiPrincipal#PROPERTY}), which {@link JobScopeFilter} authorizes once the resource is matched.
 * Anything else is refused, with {@code 401 Unauthorized} and {@code WWW-Authenticate: Bearer},
 * before resources are matched: a request without a token learns nothing, not even whether a path
 * exists.
 *
 * <p>Each refusal is logged at debug level (method, path, and why: no token, another scheme, a
 * wrong token), and at most one warning a minute sums them up. Neither shows a presented token.
 */
@PreMatching
public class ApiTokenFilter implements ContainerRequestFilter {

  private static final Logger LOGGER = LoggerFactory.getLogger(ApiTokenFilter.class);
  private static final String REALM = "streams";

  private final ApiToken token;
  private final Function<String, Optional<ApiPrincipal>> jobTokens;
  private final Refusals refusals;

  /** Only the instance's token. */
  public ApiTokenFilter(ApiToken token) {
    this(token, t -> Optional.empty());
  }

  /**
   * @param token the instance's token
   * @param jobTokens the job whose token a presented token is, if it is one's
   */
  public ApiTokenFilter(ApiToken token, Function<String, Optional<ApiPrincipal>> jobTokens) {
    this.token = token;
    this.jobTokens = jobTokens;
    this.refusals = new Refusals(LOGGER, "without the API token");
  }

  @Override
  public void filter(ContainerRequestContext request) {
    var authorization = request.getHeaderString(HttpHeaders.AUTHORIZATION);
    if (token.authorizes(authorization)) {
      request.setProperty(ApiPrincipal.PROPERTY, ApiPrincipal.ADMIN);
      return;
    }
    var presented = ApiToken.bearer(authorization);
    if (presented != null && !presented.isEmpty()) {
      var job = jobTokens.apply(presented);
      if (job.isPresent()) {
        request.setProperty(ApiPrincipal.PROPERTY, job.get());
        return;
      }
    }
    String reason;
    String challenge;
    if (authorization == null) {
      reason = "no token";
      challenge = "Bearer realm=\"" + REALM + "\"";
    } else if (presented == null) {
      reason = "not a bearer token";
      challenge = "Bearer realm=\"" + REALM + "\"";
    } else {
      reason = "a wrong token";
      challenge = "Bearer realm=\"" + REALM + "\", error=\"invalid_token\"";
    }
    refusals.record(request.getMethod(), request.getUriInfo().getRequestUri().getRawPath(), reason);
    request.abortWith(
        Response.status(Response.Status.UNAUTHORIZED)
            .header(HttpHeaders.WWW_AUTHENTICATE, challenge)
            .type(MediaType.TEXT_PLAIN_TYPE)
            .entity("This API wants the header Authorization: Bearer <the token of its secret>\n")
            .build());
  }
}
