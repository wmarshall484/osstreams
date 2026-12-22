/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance.rest;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * What a job's token may do with a resource method of the REST APIs ({@link JobScopeFilter}). The
 * instance's token may call every method; a job's token only the methods with this annotation, as
 * its {@link Access} says. A method without it is the instance's alone: a job's token gets {@code
 * 403 Forbidden}.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface JobScope {

  /** The path parameter that names the job, on the controller's API. */
  String JOB_PARAMETER = "jobName";

  Access value();

  enum Access {
    /**
     * Its own job only: the job that the path names ({@link #JOB_PARAMETER}) on the controller's
     * API; on a consistent region operator's, the operator's job.
     */
    OWN_JOB,
    /** Any job: a read that the runtime needs across jobs (the job of a PE it connects to). */
    ANY_JOB
  }
}
