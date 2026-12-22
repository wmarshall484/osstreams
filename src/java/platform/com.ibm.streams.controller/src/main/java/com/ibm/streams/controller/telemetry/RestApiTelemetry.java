/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.telemetry;

import static com.ibm.streams.controller.telemetry.TelemetryAttributes.API_CALLER;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.ERROR_TYPE;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.HTTP_REQUEST_METHOD;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.HTTP_RESPONSE_STATUS_CODE;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.HTTP_ROUTE;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.JOB_NAME;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.PE_ID;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.REGION_INDEX;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.URL_PATH;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.URL_SCHEME;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import javax.ws.rs.core.MultivaluedMap;
import org.glassfish.jersey.server.ContainerRequest;
import org.glassfish.jersey.server.ExtendedUriInfo;
import org.glassfish.jersey.server.monitoring.ApplicationEvent;
import org.glassfish.jersey.server.monitoring.ApplicationEventListener;
import org.glassfish.jersey.server.monitoring.RequestEvent;
import org.glassfish.jersey.server.monitoring.RequestEventListener;

/*
 * The requests to a REST API (the controller's, a consistent region operator's): a SERVER span
 * "<method> <route>" per authenticated request, the child of the trace context the request carries
 * (a PE's launch), current while the resource method runs (what it does, the Kubernetes API calls,
 * are its children), and the duration of every request (http.server.request.duration, by method,
 * route and status).
 *
 * Recorded: the method (one of HTTP's, else _OTHER, whose span is "HTTP <route>"), the route (its
 * template, /api/state/job/{jobName}/pe/{peId}/connectivity), the path of a matched request and the
 * job, PE and region of the path (at most 256 characters each), the status, and who called (the
 * instance's token or a job's: never the token). Never a header, a query or a body.
 *
 * A request without a valid token (refused before it is matched, 401) gets no span, and its trace
 * context is ignored: whoever reaches the API could otherwise make traces, or join others', at
 * will. Nor does one refused before its resource method runs (403: a job's token on another job's
 * path), whose path names a job that the caller may not see. Their durations are measured (status
 * 401 or 403), as the controller logs the refusals. The span starts as the resource method starts,
 * with the request's start time.
 *
 * Methods of TracedOnlyWithContext get a span only with a trace context: the request's, or the one
 * that the API gives them (parents: a consistent region's checkpoint or reset under way, found by
 * what the resource method says the request is about, SUBJECT_PROPERTY). The span of a request
 * that the API gives a parent starts once the request is done, so it is not current while its
 * method runs. The baggage of a request is dropped: it reaches neither the spans nor the
 * Kubernetes API calls.
 */
public final class RestApiTelemetry implements ApplicationEventListener {

  /* The longest path, and path parameter, recorded. */
  static final int MAX_LENGTH = 256;

  /* The methods recorded as they are (the conventions' known methods); any other is _OTHER. */
  static final Set<String> METHODS =
      Set.of("CONNECT", "DELETE", "GET", "HEAD", "OPTIONS", "PATCH", "POST", "PUT", "TRACE");

  private static final TextMapGetter<ContainerRequest> HEADERS =
      new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(ContainerRequest carrier) {
          return carrier.getHeaders().keySet();
        }

        @Override
        public String get(ContainerRequest carrier, String key) {
          return carrier == null ? null : carrier.getHeaderString(key);
        }
      };

  /* The request property that holds whose token the request carries (ApiPrincipal). */
  private final String principalProperty;
  /* What the caller is, from that property: "instance" or "job". */
  private final Function<Object, String> caller;
  /* The context the API gives a request of a TracedOnlyWithContext method. */
  private final Parents parents;

  /*
   * The request property that a resource method of TracedOnlyWithContext sets to what the request
   * is about, for the API's parent of it (a consistent region's completion: its sequence ID).
   */
  public static final String SUBJECT_PROPERTY = RestApiTelemetry.class.getName() + ".subject";

  /* The parent that an API gives a request of TracedOnlyWithContext, if it gives one. */
  @FunctionalInterface
  public interface Parents {
    /**
     * @param params the request's path parameters
     * @param subject what the resource method said the request is about (SUBJECT_PROPERTY), or null
     */
    Optional<Context> of(MultivaluedMap<String, String> params, Object subject);
  }

  /**
   * @param principalProperty the request property of the caller's principal, set once the request's
   *     token is accepted
   * @param caller what to record of the principal: never a token
   */
  public RestApiTelemetry(String principalProperty, Function<Object, String> caller) {
    this(principalProperty, caller, (params, subject) -> Optional.empty());
  }

  /**
   * @param parents the parent of a request of a TracedOnlyWithContext method that carries no trace
   *     context, if the API gives it one
   */
  public RestApiTelemetry(
      String principalProperty, Function<Object, String> caller, Parents parents) {
    this.principalProperty = principalProperty;
    this.caller = caller;
    this.parents = parents;
  }

  @Override
  public void onEvent(ApplicationEvent event) {}

  /* Off: no listener, nothing per request. */
  @Override
  public RequestEventListener onRequest(RequestEvent event) {
    var telemetry = Telemetry.get();
    if (!telemetry.enabled()) {
      return null;
    }
    return new Listener(telemetry, event.getContainerRequest());
  }

  /* The method as recorded: one of HTTP's, or _OTHER. */
  static String method(String method) {
    return method != null && METHODS.contains(method) ? method : "_OTHER";
  }

  /* "<method> <route>"; HTTP for _OTHER, and without a route the method alone. */
  static String spanName(String method, String route) {
    var name = "_OTHER".equals(method) ? "HTTP" : method;
    return route == null ? name : name + " " + route;
  }

  static String capped(String s) {
    return s == null || s.length() <= MAX_LENGTH ? s : s.substring(0, MAX_LENGTH);
  }

  /*
   * The parent that a request's headers give: their span context alone, without their baggage.
   * Root if they give none.
   */
  static Context parentOf(Context extracted) {
    var span = Span.fromContext(extracted);
    return span.getSpanContext().isValid() ? Context.root().with(span) : Context.root();
  }

  /* The route of a matched request: the templates of its resource and method. */
  static String route(ExtendedUriInfo info) {
    var templates = new ArrayList<>(info.getMatchedTemplates());
    if (templates.isEmpty()) {
      return null;
    }
    Collections.reverse(templates);
    var route = new StringBuilder();
    for (var t : templates) {
      var s = t.getTemplate();
      if (s.isEmpty() || s.equals("/")) {
        continue;
      }
      if (route.length() > 0 && route.charAt(route.length() - 1) == '/' && s.startsWith("/")) {
        route.append(s.substring(1));
      } else if (route.length() > 0
          && route.charAt(route.length() - 1) != '/'
          && !s.startsWith("/")) {
        route.append('/').append(s);
      } else {
        route.append(s);
      }
    }
    return route.length() == 0 ? "/" : route.toString();
  }

  private final class Listener implements RequestEventListener {
    private final Telemetry telemetry;
    private final ContainerRequest request;
    private final String method;
    private final long startNanos;
    private final long startEpochNanos;
    private Span span;
    private Scope scope;
    private String route;
    private MultivaluedMap<String, String> params;
    private boolean contextOnly;
    private boolean methodStarted;
    private Throwable failure;

    Listener(Telemetry telemetry, ContainerRequest request) {
      this.telemetry = telemetry;
      this.request = request;
      this.method = method(request.getMethod());
      this.startNanos = System.nanoTime();
      this.startEpochNanos = TimeUnit.MILLISECONDS.toNanos(System.currentTimeMillis());
    }

    private boolean authenticated() {
      return request.getProperty(principalProperty) != null;
    }

    /* The parent that the request's headers give: invalid without a trace context. */
    private Context carried() {
      return parentOf(telemetry.propagator().extract(Context.root(), request, HEADERS));
    }

    /* Whether the API gives the request its parent: then known once the request is done. */
    private boolean apiParented() {
      return contextOnly && !Span.fromContext(carried()).getSpanContext().isValid();
    }

    /*
     * The span of an authenticated request: the child of its trace context, or of the one the API
     * gives it; none for a request of a TracedOnlyWithContext method that has neither.
     */
    private void startSpan() {
      if (span != null || !authenticated()) {
        return;
      }
      var parent = carried();
      if (contextOnly && !Span.fromContext(parent).getSpanContext().isValid()) {
        var given =
            params == null
                ? Optional.<Context>empty()
                : parents.of(params, request.getProperty(SUBJECT_PROPERTY));
        if (given.isEmpty()) {
          return;
        }
        parent = given.get();
      }
      var builder =
          telemetry
              .tracer()
              .spanBuilder(spanName(method, route))
              .setSpanKind(SpanKind.SERVER)
              .setParent(parent)
              .setStartTimestamp(startEpochNanos, TimeUnit.NANOSECONDS)
              .setAttribute(HTTP_REQUEST_METHOD, method)
              .setAttribute(URL_SCHEME, request.getRequestUri().getScheme());
      if (route != null) {
        builder
            .setAttribute(HTTP_ROUTE, route)
            .setAttribute(URL_PATH, capped(request.getRequestUri().getRawPath()));
      }
      if (params != null) {
        var job = params.getFirst("jobName");
        if (job != null) {
          builder.setAttribute(JOB_NAME, capped(job));
        }
        var pe = params.getFirst("peId");
        if (pe != null) {
          builder.setAttribute(PE_ID, capped(pe));
        }
        var region = params.getFirst("regionId");
        if (region != null) {
          try {
            builder.setAttribute(REGION_INDEX, Long.parseLong(region));
          } catch (NumberFormatException ignored) {
            /* Not a region: the resource refuses it. */
          }
        }
      }
      span = builder.startSpan();
    }

    private void matched(RequestEvent event) {
      var info = event.getUriInfo();
      route = route(info);
      params = info.getPathParameters();
      var resourceMethod = info.getMatchedResourceMethod();
      contextOnly =
          resourceMethod != null
              && resourceMethod.getInvocable() != null
              && resourceMethod.getInvocable().getHandlingMethod() != null
              && resourceMethod
                  .getInvocable()
                  .getHandlingMethod()
                  .isAnnotationPresent(TracedOnlyWithContext.class);
    }

    /*
     * The resource method starts: the request passed the filters (authorized). Its span starts,
     * current while the method runs, unless the API gives it its parent.
     */
    private void methodStarts() {
      methodStarted = true;
      if (apiParented()) {
        return;
      }
      startSpan();
      if (span != null && scope == null) {
        scope = span.makeCurrent();
      }
    }

    @Override
    public void onEvent(RequestEvent event) {
      switch (event.getType()) {
        case REQUEST_MATCHED:
          matched(event);
          break;
        case RESOURCE_METHOD_START:
          methodStarts();
          break;
        case RESOURCE_METHOD_FINISHED:
          closeScope();
          break;
        case ON_EXCEPTION:
          failure = event.getException();
          break;
        case FINISHED:
          finished(event);
          break;
        default:
          break;
      }
    }

    private void closeScope() {
      if (scope != null) {
        scope.close();
        scope = null;
      }
    }

    /* The span ends first, then the duration is recorded: once it is, the request is done. */
    private void finished(RequestEvent event) {
      closeScope();
      var response = event.getContainerResponse();
      var status = response != null ? response.getStatus() : 500;
      String errorType = null;
      if (status >= 500) {
        errorType =
            failure != null && response == null
                ? failure.getClass().getName()
                : Integer.toString(status);
      }
      /*
       * Not refused before the resource method (403: the job's scope): a span (if it has none yet:
       * the request never reached its method, or the API gives its parent).
       */
      if (methodStarted || status != 403) {
        startSpan();
      }
      if (span != null) {
        span.setAttribute(HTTP_RESPONSE_STATUS_CODE, (long) status);
        var principal = request.getProperty(principalProperty);
        if (principal != null) {
          span.setAttribute(API_CALLER, caller.apply(principal));
        }
        if (errorType != null) {
          span.setAttribute(ERROR_TYPE, errorType);
          span.setStatus(StatusCode.ERROR);
        }
        span.end();
      }
      var metric =
          Attributes.builder()
              .put(HTTP_REQUEST_METHOD, method)
              .put(URL_SCHEME, request.getRequestUri().getScheme())
              .put(HTTP_RESPONSE_STATUS_CODE, (long) status);
      if (route != null) {
        metric.put(HTTP_ROUTE, route);
      }
      if (errorType != null) {
        metric.put(ERROR_TYPE, errorType);
      }
      telemetry.serverDuration.record((System.nanoTime() - startNanos) / 1e9, metric.build());
    }
  }
}
