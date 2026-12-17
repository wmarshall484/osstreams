/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.telemetry;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;
import io.opentelemetry.sdk.resources.Resource;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/*
 * The OpenTelemetry of the controller and of the consistent region operators: off unless
 * STREAMS_TELEMETRY is true (the chart's telemetry.enabled), and then the SDK as the standard
 * OTEL_* variables configure it (autoconfigure: exporters, endpoint, headers, TLS, sampler,
 * resource, intervals...). Off, every instrument is the API's no-op and nothing is instrumented:
 * the Kubernetes client gets the plain JDK HTTP client, the REST APIs no listener, the pods no
 * trace context.
 *
 * What is exported never holds a secret: no header (the Authorization of the REST APIs and of the
 * Kubernetes API), no request or response body, no query string, no environment, no submission-time
 * value and nothing of a job's secrets; see docs/modernization/KUBERNETES.md, Telemetry.
 */
public final class Telemetry {

  private static final Logger LOGGER = LoggerFactory.getLogger(Telemetry.class);

  /* true: the SDK, configured by the OTEL_* variables; anything else: off. */
  public static final String ENABLED_ENV = "STREAMS_TELEMETRY";
  /* Spans of the Kubernetes API calls: parented (default), all or none. */
  public static final String K8S_SPANS_ENV = "STREAMS_TELEMETRY_K8S_SPANS";

  public static final String CONTROLLER_SERVICE = "osstreams-controller";
  public static final String OPERATOR_SERVICE = "osstreams-consistent-region-operator";

  static final String SCOPE = "com.ibm.streams.controller";
  static final AttributeKey<String> SERVICE_NAME = AttributeKey.stringKey("service.name");
  static final AttributeKey<String> SERVICE_VERSION = AttributeKey.stringKey("service.version");

  /* The bucket boundaries of the HTTP duration histograms, in seconds, as the conventions advise. */
  static final List<Double> HTTP_BUCKETS =
      List.of(0.005, 0.01, 0.025, 0.05, 0.075, 0.1, 0.25, 0.5, 0.75, 1.0, 2.5, 5.0, 7.5, 10.0);
  /* Of the durations of the operations of the controller, in seconds: up to 10 minutes. */
  static final List<Double> OPERATION_BUCKETS =
      List.of(0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0, 30.0, 60.0, 120.0, 300.0, 600.0);

  /* Which Kubernetes API calls get a span. Their duration is measured whatever this says. */
  public enum K8sSpans {
    /* Only the calls made within a span of the controller (a submission, a launch...). */
    PARENTED,
    /* Every call: the informers' lists and watches, the periodic work too. */
    ALL,
    /* None. */
    NONE
  }

  private static volatile Telemetry current = disabled();

  private final OpenTelemetry otel;
  private final boolean enabled;
  private final K8sSpans k8sSpans;
  private final Tracer tracer;
  private final Meter meter;
  private final TextMapPropagator propagator;
  private final JobTraces jobs;
  private final PeTraces pes;
  private final ConsistentRegionTraces regions;

  final DoubleHistogram serverDuration;
  final DoubleHistogram clientDuration;
  final DoubleHistogram jobSubmissionDuration;
  final LongCounter peLaunches;
  final DoubleHistogram peRelaunchDelay;
  final LongCounter regionTransitions;
  final DoubleHistogram regionCheckpointDuration;
  final DoubleHistogram regionResetDuration;

  Telemetry(OpenTelemetry otel, boolean enabled, K8sSpans k8sSpans) {
    this.otel = otel;
    this.enabled = enabled;
    this.k8sSpans = k8sSpans;
    var version = version().orElse(null);
    this.tracer = otel.tracerBuilder(SCOPE).setInstrumentationVersion(orEmpty(version)).build();
    this.meter = otel.meterBuilder(SCOPE).setInstrumentationVersion(orEmpty(version)).build();
    /*
     * The PEs propagate W3C trace context: the REST APIs extract it whatever OTEL_PROPAGATORS
     * says, then what the propagators configured find (they win).
     */
    this.propagator =
        TextMapPropagator.composite(
            W3CTraceContextPropagator.getInstance(), otel.getPropagators().getTextMapPropagator());
    this.serverDuration =
        meter
            .histogramBuilder("http.server.request.duration")
            .setUnit("s")
            .setDescription("Duration of the requests to the REST API")
            .setExplicitBucketBoundariesAdvice(HTTP_BUCKETS)
            .build();
    this.clientDuration =
        meter
            .histogramBuilder("http.client.request.duration")
            .setUnit("s")
            .setDescription("Duration of the requests to the Kubernetes API")
            .setExplicitBucketBoundariesAdvice(HTTP_BUCKETS)
            .build();
    this.jobSubmissionDuration =
        meter
            .histogramBuilder("streams.job.submission.duration")
            .setUnit("s")
            .setDescription(
                "Duration of the submissions of jobs (and of their width changes), from the job's"
                    + " creation to its status Submitted")
            .setExplicitBucketBoundariesAdvice(OPERATION_BUCKETS)
            .build();
    this.peLaunches =
        meter
            .counterBuilder("streams.pe.launches")
            .setUnit("{launch}")
            .setDescription("Launches of processing elements (pods created)")
            .build();
    this.peRelaunchDelay =
        meter
            .histogramBuilder("streams.pe.relaunch.delay")
            .setUnit("s")
            .setDescription(
                "How long a processing element whose pod ended waits before it is launched again"
                    + " (the relaunch backoff)")
            .setExplicitBucketBoundariesAdvice(OPERATION_BUCKETS)
            .build();
    this.regionTransitions =
        meter
            .counterBuilder("streams.consistent_region.transitions")
            .setUnit("{transition}")
            .setDescription("Transitions of the states of consistent regions")
            .build();
    this.regionCheckpointDuration =
        meter
            .histogramBuilder("streams.consistent_region.checkpoint.duration")
            .setUnit("s")
            .setDescription(
                "Duration of the checkpoints of consistent regions, from the drain to processing")
            .setExplicitBucketBoundariesAdvice(OPERATION_BUCKETS)
            .build();
    this.regionResetDuration =
        meter
            .histogramBuilder("streams.consistent_region.reset.duration")
            .setUnit("s")
            .setDescription("Duration of the resets of consistent regions")
            .setExplicitBucketBoundariesAdvice(OPERATION_BUCKETS)
            .build();
    this.jobs = new JobTraces(this);
    this.pes = new PeTraces(this);
    this.regions = new ConsistentRegionTraces(this);
  }

  private static String orEmpty(String s) {
    return s == null ? "" : s;
  }

  private static Telemetry disabled() {
    return new Telemetry(OpenTelemetry.noop(), false, K8sSpans.NONE);
  }

  /* The telemetry of the process: off until init() turns it on. */
  public static Telemetry get() {
    return current;
  }

  /*
   * Set up the telemetry of the process from its environment, once, before anything is
   * instrumented (the Kubernetes client is built with the factory of KubernetesApiTelemetry).
   * defaultService: the service.name unless OTEL_SERVICE_NAME or OTEL_RESOURCE_ATTRIBUTES gives
   * one. A configuration the SDK refuses turns telemetry off, with an error: the controller still
   * runs the jobs.
   */
  public static Telemetry init(String defaultService) {
    return init(defaultService, System.getenv());
  }

  static Telemetry init(String defaultService, Map<String, String> env) {
    if (!"true".equalsIgnoreCase(trim(env.get(ENABLED_ENV)))) {
      LOGGER.info("Telemetry is off ({} is not true)", ENABLED_ENV);
      current = disabled();
      return current;
    }
    if ("true".equalsIgnoreCase(trim(env.get("OTEL_SDK_DISABLED")))) {
      LOGGER.info("Telemetry is off (OTEL_SDK_DISABLED)");
      current = disabled();
      return current;
    }
    K8sSpans k8sSpans;
    try {
      var value = trim(env.get(K8S_SPANS_ENV));
      k8sSpans =
          value == null || value.isEmpty() ? K8sSpans.PARENTED : K8sSpans.valueOf(upper(value));
    } catch (IllegalArgumentException e) {
      LOGGER.error(
          "{} is {}, not parented, all or none: parented", K8S_SPANS_ENV, env.get(K8S_SPANS_ENV));
      k8sSpans = K8sSpans.PARENTED;
    }
    try {
      var version = version();
      var sdk =
          AutoConfiguredOpenTelemetrySdk.builder()
              .addPropertiesSupplier(() -> properties(env))
              .addResourceCustomizer(
                  (resource, config) -> resource(resource, defaultService, version))
              .build()
              .getOpenTelemetrySdk();
      current = new Telemetry(sdk, true, k8sSpans);
      LOGGER.info(
          "Telemetry is on: OpenTelemetry SDK, exporters (traces, metrics) {}, {}; endpoint {};"
              + " spans of the Kubernetes API calls: {}",
          orDefault(env.get("OTEL_TRACES_EXPORTER"), "otlp"),
          orDefault(env.get("OTEL_METRICS_EXPORTER"), "otlp"),
          endpoint(env.get("OTEL_EXPORTER_OTLP_ENDPOINT")),
          k8sSpans.name().toLowerCase());
    } catch (RuntimeException e) {
      /*
       * Never the variables' values in the message: OTEL_EXPORTER_OTLP_HEADERS may hold a key.
       */
      LOGGER.error(
          "Telemetry is off: the OpenTelemetry SDK refuses its configuration ({})",
          e.getClass().getSimpleName());
      current = disabled();
    }
    return current;
  }

  /*
   * The OTEL_* variables of env as the SDK's properties (OTEL_EXPORTER_OTLP_ENDPOINT:
   * otel.exporter.otlp.endpoint): what autoconfigure reads from the process's environment, from env
   * (the same in the controller, another in tests).
   */
  static Map<String, String> properties(Map<String, String> env) {
    var properties = new java.util.HashMap<String, String>();
    env.forEach(
        (name, value) -> {
          if (name.startsWith("OTEL_") && value != null) {
            properties.put(name.toLowerCase(java.util.Locale.ROOT).replace('_', '.'), value);
          }
        });
    return properties;
  }

  /*
   * The resource: the service's name unless the configuration gives one, and the version of the
   * controller's jar.
   */
  static Resource resource(Resource resource, String defaultService, Optional<String> version) {
    var builder = resource.toBuilder();
    var name = resource.getAttribute(SERVICE_NAME);
    if (name == null || name.startsWith("unknown_service")) {
      builder.put(SERVICE_NAME, defaultService);
    }
    if (resource.getAttribute(SERVICE_VERSION) == null && version.isPresent()) {
      builder.put(SERVICE_VERSION, version.get());
    }
    return builder.build();
  }

  /* The endpoint, for the log: without user information, a query or a fragment. */
  static String endpoint(String value) {
    if (value == null || value.isBlank()) {
      return "the default";
    }
    try {
      var uri = java.net.URI.create(value.trim());
      return uri.getScheme()
          + "://"
          + uri.getHost()
          + (uri.getPort() < 0 ? "" : ":" + uri.getPort())
          + (uri.getRawPath() == null ? "" : uri.getRawPath());
    } catch (IllegalArgumentException e) {
      return "(not a URL)";
    }
  }

  private static String trim(String s) {
    return s == null ? null : s.trim();
  }

  private static String upper(String s) {
    return s.toUpperCase(java.util.Locale.ROOT);
  }

  private static String orDefault(String s, String d) {
    return s == null || s.isBlank() ? d : s;
  }

  /* The version of the controller's jar (Implementation-Version), if it has one. */
  static Optional<String> version() {
    return Optional.ofNullable(Telemetry.class.getPackage())
        .map(Package::getImplementationVersion)
        .filter(v -> !v.isBlank());
  }

  /* For tests: the telemetry of the process is this OpenTelemetry (enabled), until reset(). */
  public static Telemetry setForTesting(OpenTelemetry otel, K8sSpans k8sSpans) {
    current = new Telemetry(otel, true, k8sSpans);
    return current;
  }

  /* For tests: off again. */
  public static void reset() {
    current = disabled();
  }

  public boolean enabled() {
    return enabled;
  }

  public K8sSpans k8sSpans() {
    return k8sSpans;
  }

  public OpenTelemetry openTelemetry() {
    return otel;
  }

  public Tracer tracer() {
    return tracer;
  }

  public Meter meter() {
    return meter;
  }

  /* W3C trace context first, then the propagators of OTEL_PROPAGATORS. */
  public TextMapPropagator propagator() {
    return propagator;
  }

  public JobTraces jobs() {
    return jobs;
  }

  public PeTraces pes() {
    return pes;
  }

  public ConsistentRegionTraces regions() {
    return regions;
  }
}
