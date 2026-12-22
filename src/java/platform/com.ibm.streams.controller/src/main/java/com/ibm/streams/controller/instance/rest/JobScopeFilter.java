/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance.rest;

import java.util.Optional;
import java.util.function.Function;
import javax.ws.rs.container.ContainerRequestContext;
import javax.ws.rs.container.ContainerRequestFilter;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import org.glassfish.jersey.server.ExtendedUriInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Authorizes the requests that {@link ApiTokenFilter} authenticated, once their resource method is
 * matched: the instance's token may call every method; a job's token only those that {@link
 * JobScope} opens to it, for its own job ({@link JobScope.Access#OWN_JOB}: the job the path names,
 * as the method gets it, decoded) or for any job ({@link JobScope.Access#ANY_JOB}). Anything else
 * is refused with {@code 403 Forbidden}: methods without the annotation (the instance's state,
 * width changes, the operators' kill), another job's resources, and what Jersey adds by itself
 * (OPTIONS, WADL). A path that matches no resource is {@code 404 Not Found} for every token, as
 * before.
 *
 * <p>Each refusal is logged at debug level (method, path, whose token and why), and at most one
 * warning a minute sums them up.
 */
public class JobScopeFilter implements ContainerRequestFilter {

  private static final Logger LOGGER = LoggerFactory.getLogger(JobScopeFilter.class);

  private final Optional<String> operatorJob;
  private final Function<String, Optional<String>> jobUids;
  private final Refusals refusals;

  /**
   * @param operatorJob the job of a consistent region operator, whose API serves that job only:
   *     {@link JobScope.Access#OWN_JOB} means that job; empty for the controller's API, where it
   *     means the job of the path
   * @param jobUids the UID of the job of a name, if the controller knows it: the token of a deleted
   *     job (its PEs still stop) does not reach a later job of the same name
   */
  public JobScopeFilter(Optional<String> operatorJob, Function<String, Optional<String>> jobUids) {
    this.operatorJob = operatorJob;
    this.jobUids = jobUids;
    this.refusals = new Refusals(LOGGER, "out of the scope of their token");
  }

  /** A consistent region operator's API: its job's. */
  public JobScopeFilter(String operatorJob) {
    this(Optional.of(operatorJob), name -> Optional.empty());
  }

  /** The controller's API. */
  public JobScopeFilter(Function<String, Optional<String>> jobUids) {
    this(Optional.empty(), jobUids);
  }

  @Override
  public void filter(ContainerRequestContext request) {
    var principal = request.getProperty(ApiPrincipal.PROPERTY);
    if (principal == ApiPrincipal.ADMIN) {
      return;
    }
    if (!(principal instanceof ApiPrincipal)) {
      /* ApiTokenFilter lets no request through without a principal: never here. */
      refuse(request, "an unauthenticated request");
      return;
    }
    var job = ((ApiPrincipal) principal).getJobName().orElseThrow();
    var jobUid = ((ApiPrincipal) principal).getJobUid();
    var scope = scopeOf(request);
    if (scope.isEmpty()) {
      refuse(request, principal + ", on a path of the instance's token only");
      return;
    }
    if (scope.get() == JobScope.Access.ANY_JOB) {
      return;
    }
    var target =
        operatorJob.or(
            () ->
                Optional.ofNullable(
                    request.getUriInfo().getPathParameters().getFirst(JobScope.JOB_PARAMETER)));
    if (target.isPresent() && target.get().equals(job)) {
      var current = jobUids.apply(job);
      if (current.isEmpty() || jobUid.isEmpty() || current.equals(jobUid)) {
        return;
      }
      refuse(request, principal + " (an earlier job of that name), on a path of job " + job);
      return;
    }
    refuse(request, principal + ", on a path of " + target.map(t -> "job " + t).orElse("no job"));
  }

  /* The access the matched resource method opens to a job's token, if any. */
  private static Optional<JobScope.Access> scopeOf(ContainerRequestContext request) {
    if (!(request.getUriInfo() instanceof ExtendedUriInfo)) {
      return Optional.empty();
    }
    var method = ((ExtendedUriInfo) request.getUriInfo()).getMatchedResourceMethod();
    if (method == null || method.getInvocable() == null) {
      return Optional.empty();
    }
    var definition = method.getInvocable().getDefinitionMethod();
    var scope = definition == null ? null : definition.getAnnotation(JobScope.class);
    return Optional.ofNullable(scope).map(JobScope::value);
  }

  private void refuse(ContainerRequestContext request, String reason) {
    refusals.record(request.getMethod(), request.getUriInfo().getRequestUri().getRawPath(), reason);
    request.abortWith(
        Response.status(Response.Status.FORBIDDEN)
            .type(MediaType.TEXT_PLAIN_TYPE)
            .entity("The token of a job may act on its own job only\n")
            .build());
  }
}
