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
 * "<method> <route>" per request, the child of the trace context the request carries (a PE's
 * launch), current while the resource method runs (what it does, the Kubernetes API calls, are
 * its children), and its duration (http.server.request.duration, by method, route and status).
 *
 * Recorded: the method, the route (its template, /api/state/job/{jobName}/pe/{peId}/connectivity),
 * the path, the job, PE and region of the path, the status, and who called (the instance's token
 * or a job's: never the token). Never a header, a query or a body. Requests refused before they
 * are matched (401) have no route. The polls of the PEs (@Polled) get a span only when they carry
 * a trace context.
 */
public final class RestApiTelemetry implements ApplicationEventListener {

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

  /**
   * @param principalProperty the request property of the caller's principal
   * @param caller what to record of the principal: never a token
   */
  public RestApiTelemetry(String principalProperty, Function<Object, String> caller) {
    this.principalProperty = principalProperty;
    this.caller = caller;
  }

  @Override
  public void onEvent(ApplicationEvent event) {}

  @Override
  public RequestEventListener onRequest(RequestEvent event) {
    var telemetry = Telemetry.get();
    if (!telemetry.enabled()) {
      return null;
    }
    return new Listener(telemetry, event.getContainerRequest());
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
    private final Context parent;
    private final long startNanos;
    private final long startEpochNanos;
    private Span span;
    private Scope scope;
    private String route;
    private boolean skipSpan;
    private Throwable failure;

    Listener(Telemetry telemetry, ContainerRequest request) {
      this.telemetry = telemetry;
      this.request = request;
      this.startNanos = System.nanoTime();
      this.startEpochNanos = TimeUnit.MILLISECONDS.toNanos(System.currentTimeMillis());
      this.parent = telemetry.propagator().extract(Context.root(), request, HEADERS);
    }

    private boolean hasParent() {
      return Span.fromContext(parent).getSpanContext().isValid();
    }

    private void startSpan() {
      if (span != null || skipSpan) {
        return;
      }
      var method = request.getMethod();
      span =
          telemetry
              .tracer()
              .spanBuilder(route == null ? method : method + " " + route)
              .setSpanKind(SpanKind.SERVER)
              .setParent(parent)
              .setStartTimestamp(startEpochNanos, TimeUnit.NANOSECONDS)
              .setAttribute(HTTP_REQUEST_METHOD, method)
              .setAttribute(URL_SCHEME, request.getRequestUri().getScheme())
              .setAttribute(URL_PATH, request.getRequestUri().getRawPath())
              .startSpan();
      if (route != null) {
        span.setAttribute(HTTP_ROUTE, route);
      }
    }

    private void matched(RequestEvent event) {
      var info = event.getUriInfo();
      route = route(info);
      var method = info.getMatchedResourceMethod();
      var polled =
          method != null
              && method.getInvocable() != null
              && method.getInvocable().getHandlingMethod() != null
              && method.getInvocable().getHandlingMethod().isAnnotationPresent(Polled.class);
      skipSpan = polled && !hasParent();
      startSpan();
      if (span == null) {
        return;
      }
      MultivaluedMap<String, String> params = info.getPathParameters();
      var job = params.getFirst("jobName");
      if (job != null) {
        span.setAttribute(JOB_NAME, job);
      }
      var pe = params.getFirst("peId");
      if (pe != null) {
        span.setAttribute(PE_ID, pe);
      }
      var region = params.getFirst("regionId");
      if (region != null) {
        try {
          span.setAttribute(REGION_INDEX, Long.parseLong(region));
        } catch (NumberFormatException ignored) {
          /* Not a region: the resource refuses it. */
        }
      }
    }

    @Override
    public void onEvent(RequestEvent event) {
      switch (event.getType()) {
        case REQUEST_MATCHED:
          matched(event);
          break;
        case RESOURCE_METHOD_START:
          if (span != null && scope == null) {
            scope = span.makeCurrent();
          }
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
      var metric =
          Attributes.builder()
              .put(HTTP_REQUEST_METHOD, request.getMethod())
              .put(URL_SCHEME, request.getRequestUri().getScheme())
              .put(HTTP_RESPONSE_STATUS_CODE, (long) status);
      if (route != null) {
        metric.put(HTTP_ROUTE, route);
      }
      if (errorType != null) {
        metric.put(ERROR_TYPE, errorType);
      }
      telemetry.serverDuration.record((System.nanoTime() - startNanos) / 1e9, metric.build());
      startSpan();
      if (span == null) {
        return;
      }
      span.setAttribute(HTTP_RESPONSE_STATUS_CODE, (long) status);
      var principal = event.getContainerRequest().getProperty(principalProperty);
      if (principal != null) {
        span.setAttribute(API_CALLER, caller.apply(principal));
      }
      if (errorType != null) {
        span.setAttribute(ERROR_TYPE, errorType);
        span.setStatus(StatusCode.ERROR);
      }
      span.end();
    }
  }
}
