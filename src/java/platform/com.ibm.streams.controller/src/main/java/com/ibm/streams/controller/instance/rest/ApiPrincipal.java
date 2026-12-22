/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance.rest;

import java.util.Objects;
import java.util.Optional;

/**
 * Whose token a request of the REST APIs carries: the instance's (the admin token of the chart's
 * secret: users, tools, the end-to-end tests), which may do anything, or a job's (its processing
 * elements and its consistent region operator), which may act on its own job only ({@link
 * JobScope}). {@link ApiTokenFilter} puts it in the request's property {@link #PROPERTY}.
 */
public final class ApiPrincipal {

  /** The request property that holds the principal of an authenticated request. */
  public static final String PROPERTY = ApiPrincipal.class.getName();

  /** The holder of the instance's token. */
  public static final ApiPrincipal ADMIN = new ApiPrincipal(null, null);

  private final String jobName;
  private final String jobUid;

  private ApiPrincipal(String jobName, String jobUid) {
    this.jobName = jobName;
    this.jobUid = jobUid;
  }

  /**
   * @param jobName the name of the job whose token it is
   * @param jobUid its UID, if known
   */
  public static ApiPrincipal job(String jobName, String jobUid) {
    return new ApiPrincipal(Objects.requireNonNull(jobName), jobUid);
  }

  public boolean isAdmin() {
    return jobName == null;
  }

  /** The job of a job's token; empty for the instance's. */
  public Optional<String> getJobName() {
    return Optional.ofNullable(jobName);
  }

  public Optional<String> getJobUid() {
    return Optional.ofNullable(jobUid);
  }

  @Override
  public boolean equals(Object o) {
    if (!(o instanceof ApiPrincipal)) {
      return false;
    }
    var other = (ApiPrincipal) o;
    return Objects.equals(jobName, other.jobName) && Objects.equals(jobUid, other.jobUid);
  }

  @Override
  public int hashCode() {
    return Objects.hash(jobName, jobUid);
  }

  /** What the logs say: never a token. */
  @Override
  public String toString() {
    return isAdmin() ? "the instance's token" : "the token of job " + jobName;
  }
}
