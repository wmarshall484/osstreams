/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.telemetry;

import static com.ibm.streams.controller.telemetry.TelemetryAttributes.ERROR_TYPE;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.HTTP_REQUEST_METHOD;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.HTTP_RESPONSE_STATUS_CODE;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.K8S_NAME;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.K8S_NAMESPACE_NAME;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.K8S_RESOURCE;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.K8S_SUBRESOURCE;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.K8S_VERB;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.SERVER_ADDRESS;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.SERVER_PORT;
import static com.ibm.streams.controller.telemetry.TelemetryAttributes.URL_FULL;

import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.jdkhttp.JdkHttpClientFactory;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

/*
 * The requests of the Kubernetes client (fabric8, on the JDK's HTTP client) to the API server: the
 * duration of each (http.client.request.duration, by verb, resource and status), and a CLIENT span
 * "<verb> <resource>" for those made within a span of the controller (a submission, a launch, a
 * transition), or for all of them (STREAMS_TELEMETRY_K8S_SPANS). A request with a span carries its
 * trace context (traceparent), which an API server with tracing on (APIServerTracing) joins.
 *
 * Recorded: the method, the URL without its query, the namespace, resource, subresource and name of
 * the object, the status. Never a header (the bearer token of the service account), a query or a
 * body (a secret's data).
 */
public final class KubernetesApiTelemetry {

  private KubernetesApiTelemetry() {}

  /* A builder of Kubernetes clients whose requests are measured when telemetry is on. */
  public static KubernetesClientBuilder clientBuilder() {
    var builder = new KubernetesClientBuilder();
    if (Telemetry.get().enabled()) {
      builder.withHttpClientFactory(new Factory());
    }
    return builder;
  }

  /* The JDK HTTP client factory of fabric8, whose clients are wrapped. */
  public static final class Factory extends JdkHttpClientFactory {
    @Override
    protected HttpClient.Builder createNewHttpClientBuilder() {
      return new TracingBuilder(super.createNewHttpClientBuilder());
    }
  }

  /* What a request is to the Kubernetes API: its verb, and the object's coordinates. */
  static final class Target {
    final String verb;
    final String resource;
    final String subresource;
    final String namespace;
    final String name;

    Target(String verb, String resource, String subresource, String namespace, String name) {
      this.verb = verb;
      this.resource = resource;
      this.subresource = subresource;
      this.namespace = namespace;
      this.name = name;
    }

    /* The span's name: "<verb> <resource>[/<subresource>]", e.g. "create pods". */
    String spanName() {
      if (resource == null) {
        return verb;
      }
      return verb + " " + resource + (subresource == null ? "" : "/" + subresource);
    }

    /*
     * /api/v1[/namespaces/<ns>]/<resource>[/<name>[/<subresource>]] and
     * /apis/<group>/<version>[/namespaces/<ns>]/<resource>[/<name>[/<subresource>]]; anything else
     * (discovery, /version) has no resource.
     */
    static Target of(String method, URI uri) {
      var path = uri.getRawPath() == null ? "" : uri.getRawPath();
      var parts = path.replaceAll("^/+|/+$", "").split("/+");
      int i;
      if (parts.length >= 2 && parts[0].equals("api")) {
        i = 2;
      } else if (parts.length >= 3 && parts[0].equals("apis")) {
        i = 3;
      } else {
        return new Target(method.toLowerCase(Locale.ROOT), null, null, null, null);
      }
      String ns = null;
      if (parts.length > i + 2 && parts[i].equals("namespaces")) {
        ns = parts[i + 1];
        i += 2;
      }
      var resource = parts.length > i ? parts[i] : null;
      var name = parts.length > i + 1 ? parts[i + 1] : null;
      var sub = parts.length > i + 2 ? parts[i + 2] : null;
      if (resource == null) {
        return new Target(method.toLowerCase(Locale.ROOT), null, null, null, null);
      }
      var query = uri.getRawQuery() == null ? "" : uri.getRawQuery();
      var watch = query.matches("(^|.*&)watch=(true|1)(&.*|$)");
      String verb;
      switch (method) {
        case "GET":
          verb = watch ? "watch" : name == null ? "list" : "get";
          break;
        case "POST":
          verb = "create";
          break;
        case "PUT":
          verb = "update";
          break;
        case "PATCH":
          verb = "patch";
          break;
        case "DELETE":
          verb = name == null ? "deletecollection" : "delete";
          break;
        default:
          verb = method.toLowerCase(Locale.ROOT);
      }
      return new Target(verb, resource, sub, ns, name);
    }
  }

  /* The URL without its query, user information or fragment. */
  static String urlOf(URI uri) {
    var port = uri.getPort() < 0 ? "" : ":" + uri.getPort();
    var path = uri.getRawPath() == null ? "" : uri.getRawPath();
    return uri.getScheme() + "://" + uri.getHost() + port + path;
  }

  /* Measures a request, and traces it when it should be: what to do once it is answered. */
  static final class Call {
    private final Telemetry telemetry;
    private final Target target;
    private final URI uri;
    private final String method;
    private final Span span;
    private final long start;

    Call(Telemetry telemetry, HttpRequest request) {
      this.telemetry = telemetry;
      this.uri = request.uri();
      this.method = request.method();
      this.target = Target.of(method, uri);
      this.start = System.nanoTime();
      var parent = Context.current();
      var parented = Span.fromContext(parent).getSpanContext().isValid();
      var traced =
          telemetry.k8sSpans() == Telemetry.K8sSpans.ALL
              || (telemetry.k8sSpans() == Telemetry.K8sSpans.PARENTED && parented);
      if (traced) {
        var builder =
            telemetry
                .tracer()
                .spanBuilder(target.spanName())
                .setSpanKind(SpanKind.CLIENT)
                .setParent(parent)
                .setAttribute(HTTP_REQUEST_METHOD, method)
                .setAttribute(URL_FULL, urlOf(uri))
                .setAttribute(SERVER_ADDRESS, uri.getHost())
                .setAttribute(K8S_VERB, target.verb);
        if (uri.getPort() > 0) {
          builder.setAttribute(SERVER_PORT, (long) uri.getPort());
        }
        if (target.resource != null) {
          builder.setAttribute(K8S_RESOURCE, target.resource);
        }
        if (target.subresource != null) {
          builder.setAttribute(K8S_SUBRESOURCE, target.subresource);
        }
        if (target.namespace != null) {
          builder.setAttribute(K8S_NAMESPACE_NAME, target.namespace);
        }
        if (target.name != null) {
          builder.setAttribute(K8S_NAME, target.name);
        }
        this.span = builder.startSpan();
      } else {
        this.span = null;
      }
    }

    /*
     * The request to send: with the span's trace context, if it has a span. Its trace context
     * alone: no baggage reaches the API server, whatever the current context holds.
     */
    HttpRequest request(HttpRequest request) {
      if (span == null) {
        return request;
      }
      var builder = HttpRequest.newBuilder(request, (n, v) -> true);
      telemetry
          .propagator()
          .inject(Context.root().with(span), builder, (b, k, v) -> b.setHeader(k, v));
      return builder.build();
    }

    void end(HttpResponse<?> response, Throwable error) {
      var seconds = (System.nanoTime() - start) / 1e9;
      AttributesBuilder metric =
          Attributes.builder()
              .put(HTTP_REQUEST_METHOD, method)
              .put(SERVER_ADDRESS, uri.getHost())
              .put(K8S_VERB, target.verb);
      if (target.resource != null) {
        metric.put(K8S_RESOURCE, target.resource);
      }
      String errorType = null;
      if (response != null) {
        var status = response.statusCode();
        metric.put(HTTP_RESPONSE_STATUS_CODE, (long) status);
        if (status >= 400) {
          errorType = Integer.toString(status);
        }
        if (span != null) {
          span.setAttribute(HTTP_RESPONSE_STATUS_CODE, (long) status);
        }
      } else if (error != null) {
        var cause =
            error instanceof java.util.concurrent.CompletionException && error.getCause() != null
                ? error.getCause()
                : error;
        errorType = cause.getClass().getName();
      }
      if (errorType != null) {
        metric.put(ERROR_TYPE, errorType);
      }
      telemetry.clientDuration.record(seconds, metric.build());
      if (span != null) {
        if (errorType != null) {
          span.setAttribute(ERROR_TYPE, errorType);
          /* The class of the failure, never its message: it may quote the request. */
          span.setStatus(StatusCode.ERROR);
        }
        span.end();
      }
    }
  }

  /* An HTTP client builder whose clients are wrapped. */
  static final class TracingBuilder implements HttpClient.Builder {
    private final HttpClient.Builder delegate;

    TracingBuilder(HttpClient.Builder delegate) {
      this.delegate = delegate;
    }

    @Override
    public HttpClient.Builder cookieHandler(CookieHandler cookieHandler) {
      delegate.cookieHandler(cookieHandler);
      return this;
    }

    @Override
    public HttpClient.Builder connectTimeout(Duration duration) {
      delegate.connectTimeout(duration);
      return this;
    }

    @Override
    public HttpClient.Builder sslContext(SSLContext sslContext) {
      delegate.sslContext(sslContext);
      return this;
    }

    @Override
    public HttpClient.Builder sslParameters(SSLParameters sslParameters) {
      delegate.sslParameters(sslParameters);
      return this;
    }

    @Override
    public HttpClient.Builder executor(Executor executor) {
      delegate.executor(executor);
      return this;
    }

    @Override
    public HttpClient.Builder followRedirects(HttpClient.Redirect policy) {
      delegate.followRedirects(policy);
      return this;
    }

    @Override
    public HttpClient.Builder version(HttpClient.Version version) {
      delegate.version(version);
      return this;
    }

    @Override
    public HttpClient.Builder priority(int priority) {
      delegate.priority(priority);
      return this;
    }

    @Override
    public HttpClient.Builder proxy(ProxySelector proxySelector) {
      delegate.proxy(proxySelector);
      return this;
    }

    @Override
    public HttpClient.Builder authenticator(Authenticator authenticator) {
      delegate.authenticator(authenticator);
      return this;
    }

    @Override
    public HttpClient build() {
      return new TracingHttpClient(delegate.build());
    }
  }

  /* An HTTP client that measures and traces the requests of another. */
  static final class TracingHttpClient extends HttpClient {
    private final HttpClient delegate;

    TracingHttpClient(HttpClient delegate) {
      this.delegate = delegate;
    }

    @Override
    public Optional<CookieHandler> cookieHandler() {
      return delegate.cookieHandler();
    }

    @Override
    public Optional<Duration> connectTimeout() {
      return delegate.connectTimeout();
    }

    @Override
    public Redirect followRedirects() {
      return delegate.followRedirects();
    }

    @Override
    public Optional<ProxySelector> proxy() {
      return delegate.proxy();
    }

    @Override
    public SSLContext sslContext() {
      return delegate.sslContext();
    }

    @Override
    public SSLParameters sslParameters() {
      return delegate.sslParameters();
    }

    @Override
    public Optional<Authenticator> authenticator() {
      return delegate.authenticator();
    }

    @Override
    public Version version() {
      return delegate.version();
    }

    @Override
    public Optional<Executor> executor() {
      return delegate.executor();
    }

    @Override
    public WebSocket.Builder newWebSocketBuilder() {
      return delegate.newWebSocketBuilder();
    }

    @Override
    public <T> HttpResponse<T> send(
        HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler)
        throws IOException, InterruptedException {
      var call = new Call(Telemetry.get(), request);
      HttpResponse<T> response = null;
      Throwable error = null;
      try {
        response = delegate.send(call.request(request), responseBodyHandler);
        return response;
      } catch (IOException | InterruptedException | RuntimeException e) {
        error = e;
        throw e;
      } finally {
        call.end(response, error);
      }
    }

    /*
     * A future completed once the call ended (its span before the caller sees the response), and
     * whose cancellation (fabric8 cancels to abort a request) cancels the request.
     */
    private static <T> CompletableFuture<HttpResponse<T>> ended(
        Call call, CompletableFuture<HttpResponse<T>> future) {
      var result = new CompletableFuture<HttpResponse<T>>();
      future.whenComplete(
          (response, error) -> {
            call.end(response, error);
            if (error != null) {
              result.completeExceptionally(error);
            } else {
              result.complete(response);
            }
          });
      result.whenComplete(
          (response, error) -> {
            if (result.isCancelled()) {
              future.cancel(true);
            }
          });
      return result;
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
        HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler) {
      var call = new Call(Telemetry.get(), request);
      return ended(call, delegate.sendAsync(call.request(request), responseBodyHandler));
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
        HttpRequest request,
        HttpResponse.BodyHandler<T> responseBodyHandler,
        HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
      var call = new Call(Telemetry.get(), request);
      return ended(
          call, delegate.sendAsync(call.request(request), responseBodyHandler, pushPromiseHandler));
    }
  }
}
