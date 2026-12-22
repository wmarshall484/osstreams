/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.telemetry;

import io.opentelemetry.api.common.AttributeKey;

/*
 * The attributes of the spans and metrics of the controller and of the consistent region
 * operators: those of the OpenTelemetry semantic conventions (HTTP, URL, server, error), and the
 * streams.* ones. Identifiers only: never a value of a job (submission-time values, properties,
 * secrets), never a header.
 */
public final class TelemetryAttributes {

  private TelemetryAttributes() {}

  /* Semantic conventions. */
  public static final AttributeKey<String> HTTP_REQUEST_METHOD =
      AttributeKey.stringKey("http.request.method");
  public static final AttributeKey<Long> HTTP_RESPONSE_STATUS_CODE =
      AttributeKey.longKey("http.response.status_code");
  public static final AttributeKey<String> HTTP_ROUTE = AttributeKey.stringKey("http.route");
  public static final AttributeKey<String> URL_FULL = AttributeKey.stringKey("url.full");
  public static final AttributeKey<String> URL_PATH = AttributeKey.stringKey("url.path");
  public static final AttributeKey<String> URL_SCHEME = AttributeKey.stringKey("url.scheme");
  public static final AttributeKey<String> SERVER_ADDRESS =
      AttributeKey.stringKey("server.address");
  public static final AttributeKey<Long> SERVER_PORT = AttributeKey.longKey("server.port");
  public static final AttributeKey<String> ERROR_TYPE = AttributeKey.stringKey("error.type");
  public static final AttributeKey<String> K8S_NAMESPACE_NAME =
      AttributeKey.stringKey("k8s.namespace.name");
  public static final AttributeKey<String> K8S_POD_NAME = AttributeKey.stringKey("k8s.pod.name");

  /* Streams. */
  public static final AttributeKey<String> JOB_NAME = AttributeKey.stringKey("streams.job.name");
  public static final AttributeKey<String> JOB_ID = AttributeKey.stringKey("streams.job.id");
  /* The UID of the Job resource: what a consistent region operator knows of its job. */
  public static final AttributeKey<String> JOB_UID = AttributeKey.stringKey("streams.job.uid");
  public static final AttributeKey<Long> JOB_GENERATION =
      AttributeKey.longKey("streams.job.generation");
  public static final AttributeKey<String> JOB_OUTCOME =
      AttributeKey.stringKey("streams.job.submission.outcome");
  public static final AttributeKey<String> JOB_SUBMISSION_KIND =
      AttributeKey.stringKey("streams.job.submission.kind");
  public static final AttributeKey<String> PE_ID = AttributeKey.stringKey("streams.pe.id");
  public static final AttributeKey<Long> PE_LAUNCH_COUNT =
      AttributeKey.longKey("streams.pe.launch_count");
  public static final AttributeKey<String> PE_LAUNCH_KIND =
      AttributeKey.stringKey("streams.pe.launch.kind");
  public static final AttributeKey<String> PE_RELAUNCH_REASON =
      AttributeKey.stringKey("streams.pe.relaunch.reason");
  public static final AttributeKey<Long> PE_CONSECUTIVE_FAILURES =
      AttributeKey.longKey("streams.pe.consecutive_failures");
  public static final AttributeKey<Double> PE_RELAUNCH_DELAY =
      AttributeKey.doubleKey("streams.pe.relaunch.delay");
  public static final AttributeKey<Double> PE_RUN_TIME =
      AttributeKey.doubleKey("streams.pe.run_time");
  public static final AttributeKey<Long> REGION_INDEX =
      AttributeKey.longKey("streams.consistent_region.index");
  public static final AttributeKey<String> REGION_STATE_FROM =
      AttributeKey.stringKey("streams.consistent_region.state.from");
  public static final AttributeKey<String> REGION_STATE_TO =
      AttributeKey.stringKey("streams.consistent_region.state.to");
  public static final AttributeKey<String> REGION_NOTIFICATION =
      AttributeKey.stringKey("streams.consistent_region.notification");
  public static final AttributeKey<Long> REGION_SEQUENCE_ID =
      AttributeKey.longKey("streams.consistent_region.sequence_id");
  public static final AttributeKey<Long> REGION_RESET_ATTEMPT =
      AttributeKey.longKey("streams.consistent_region.reset_attempt");
  public static final AttributeKey<String> REGION_TRIGGER =
      AttributeKey.stringKey("streams.consistent_region.trigger");
  public static final AttributeKey<String> K8S_VERB = AttributeKey.stringKey("streams.k8s.verb");
  public static final AttributeKey<String> K8S_RESOURCE =
      AttributeKey.stringKey("streams.k8s.resource");
  public static final AttributeKey<String> K8S_SUBRESOURCE =
      AttributeKey.stringKey("streams.k8s.subresource");
  public static final AttributeKey<String> K8S_NAME = AttributeKey.stringKey("streams.k8s.name");
  public static final AttributeKey<String> API_CALLER =
      AttributeKey.stringKey("streams.api.caller");
}
