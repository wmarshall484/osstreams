/*
 * Copyright 2021 IBM Corporation
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.ibm.streams.controller.instance;

import com.ibm.streams.controller.executor.DefaultExecutor;
import com.ibm.streams.controller.executor.IExecutor;
import com.ibm.streams.controller.executor.Utils;
import com.ibm.streams.controller.instance.rest.ApiToken;
import com.ibm.streams.controller.instance.rest.StreamsResourceConfig;
import com.ibm.streams.controller.k8s.utils.TimeUtils;
import com.ibm.streams.controller.telemetry.KubernetesApiTelemetry;
import com.ibm.streams.controller.telemetry.Telemetry;
import com.ibm.streams.controller.telemetry.TelemetryPodConfig;
import com.ibm.streams.controller.tls.ClusterTls;
import com.ibm.streams.controller.tls.Pem;
import com.ibm.streams.controller.utils.CommonEnvironment;
import com.ibm.streams.controller.utils.KubernetesEnvironment;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import javax.net.ssl.SSLContext;
import javax.ws.rs.core.UriBuilder;
import org.apache.log4j.Level;
import org.apache.log4j.LogManager;
import org.apache.log4j.Logger;
import org.glassfish.jersey.jdkhttp.JdkHttpServerFactory;
import org.slf4j.bridge.SLF4JBridgeHandler;

public class Main {

  private static final Lock lock = new ReentrantLock();
  private static final Condition terminated = lock.newCondition();

  private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(Main.class);

  private static final int port = 10000;

  private static IExecutor loadExecutor(KubernetesClient client, String myNs) {
    IExecutor executor;
    try {
      ConfigMap cm =
          client.configMaps().inNamespace(myNs).withName("instance-operator-failure-configs").get();
      if (cm != null) {
        var props = new Properties();
        Map<String, String> data = cm.getData();
        if (data.containsKey("Injected") && data.get("Injected").equals("true")) {
          executor =
              Utils.instantiate(
                  "com.ibm.streams.controller.executor.DefaultExecutor", IExecutor.class);
        } else {
          executor =
              Utils.instantiate(
                  "com.ibm.streams.controller.executor.PropertyExecutor", IExecutor.class);
          props.putAll(data);
          executor.setProperties(props);
          /*
           * Mark the config map, so that the next controller runs normally. A patch: an API
           * server refuses a create with the resource version of the config map read above.
           */
          client
              .configMaps()
              .inNamespace(myNs)
              .withName(cm.getMetadata().getName())
              .edit(
                  c -> {
                    c.getData().put("Injected", "true");
                    return c;
                  });
        }
      } else {
        executor =
            Utils.instantiate(
                "com.ibm.streams.controller.executor.DefaultExecutor", IExecutor.class);
      }
    } catch (Exception e) {
      e.printStackTrace();
      executor = new DefaultExecutor();
    }
    return executor;
  }

  private static Instant getStartInstant(KubernetesClient client, String ns, String name)
      throws InterruptedException {
    while (true) {
      /*
       * Make sure the pod exists.
       */
      var myPod = client.pods().inNamespace(ns).withName(name).get();
      if (myPod == null) {
        Thread.sleep(100);
        continue;
      }
      /*
       * Make sure the pod has containers.
       */
      var statuses = myPod.getStatus().getContainerStatuses();
      if (statuses == null) {
        Thread.sleep(100);
        continue;
      }
      /*
       * Make sure the pod has our container.
       */
      var status = statuses.stream().filter(cs -> cs.getName().equals("controller")).findFirst();
      if (!status.isPresent()) {
        Thread.sleep(100);
        continue;
      }
      /*
       * Make sure that our container is running.
       */
      var state = status.get().getState();
      if (state == null || state.getRunning() == null) {
        Thread.sleep(100);
        continue;
      }
      /*
       * Return our start time.
       */
      return TimeUtils.getInstance().parse(state.getRunning().getStartedAt());
    }
  }

  /*
   * The token of the REST API, and the secret that the PE pods get it from: the controller does not
   * serve its API without a token, and the PEs could not use it without the secret. Exits without
   * them.
   */
  private static ApiToken getApiToken(CommonEnvironment env) {
    try {
      var token = ApiToken.fromEnvironment();
      if (env.getApiSecret().isEmpty()) {
        throw new IllegalStateException(
            ApiToken.SECRET_ENV
                + " is not set: the processing elements would not get the token of the REST API");
      }
      return token;
    } catch (IllegalStateException e) {
      System.err.println("The controller cannot start: " + e.getMessage());
      System.exit(1);
      return null;
    }
  }

  /*
   * The TLS context of the REST API, if TLS is on: the server certificate and key, the CA that the
   * bundle repository's certificate chains to, and the secret that the pods the controller creates
   * mount, all or none. Exits otherwise.
   */
  private static Optional<SSLContext> getServerTls(CommonEnvironment env) {
    try {
      var server = ClusterTls.server(System.getenv());
      var ca = System.getenv(ClusterTls.CA_FILE_ENV);
      var some =
          server.isPresent() || env.getTlsSecret().isPresent() || (ca != null && !ca.isBlank());
      if (some
          && (server.isEmpty() || env.getTlsSecret().isEmpty() || ca == null || ca.isBlank())) {
        throw new IllegalStateException(
            "TLS needs "
                + String.join(
                    ", ",
                    ClusterTls.CERT_FILE_ENV,
                    ClusterTls.KEY_FILE_ENV,
                    ClusterTls.CA_FILE_ENV,
                    ClusterTls.SECRET_ENV)
                + ", all of them (or none: no TLS)");
      }
      return server;
    } catch (IllegalArgumentException | IllegalStateException e) {
      System.err.println("The controller cannot start: " + e.getMessage());
      System.exit(1);
      return Optional.empty();
    }
  }

  /*
   * Warns if the certificate lacks a name that clients dial: streams-api.<namespace> (the PEs and
   * the controller), and the operators' services under the wildcard *.<namespace>.svc (the PEs).
   * Such a certificate comes from tls.existingSecret or a cert-manager issuer that dropped names.
   */
  private static void checkTlsNames(String ns) {
    try {
      var file = Path.of(System.getenv(ClusterTls.CERT_FILE_ENV).trim());
      var certificate = Pem.certificates(Files.readAllBytes(file)).get(0);
      LOGGER.info("TLS certificate: {}", ClusterTls.describe(certificate));
      var env = new java.util.HashMap<String, String>(System.getenv());
      var shared =
          !env.containsKey(CommonEnvironment.TLS_OPERATOR_SECRET_ENV)
              || env.get(CommonEnvironment.TLS_OPERATOR_SECRET_ENV)
                  .equals(env.get(ClusterTls.SECRET_ENV));
      var names = new java.util.ArrayList<String>(List.of("streams-api." + ns));
      if (shared) {
        names.add("streams-job-consistentregion-api." + ns + ".svc");
        LOGGER.warn(
            "The consistent region operators serve the controller's TLS certificate (no secret"
                + " of their own, tls.operators): an operator's pod could pose as the controller");
      }
      var missing = ClusterTls.missingNames(certificate, names);
      if (!missing.isEmpty()) {
        LOGGER.warn(
            "The TLS certificate does not have the names {}{}: clients that dial them will refuse"
                + " it",
            missing,
            shared ? " (the second for the consistent region operators: *." + ns + ".svc)" : "");
      }
    } catch (Exception e) {
      LOGGER.warn("Cannot read the TLS certificate: {}", e.getMessage());
    }
  }

  /*
   * The telemetry settings of the controller's container, from its pod, which its consistent region
   * operators get. A read that fails is tried again for about 30 s (TelemetryPodConfig.read); then
   * the controller does not start, and Kubernetes starts it again: it reads its own pod right after
   * anyway (getStartInstant), and taking "no telemetry" for a failed read would replace every
   * operator whose telemetry is on (each region resets once), and again at the next start.
   */
  private static TelemetryPodConfig getTelemetryPodConfig(
      KubernetesClient client, String ns, String name, CommonEnvironment env)
      throws InterruptedException {
    var config =
        TelemetryPodConfig.read(
            () -> client.pods().inNamespace(ns).withName(name).get(),
            "controller",
            secret -> env.secretRefusal(ns, secret).isPresent(),
            6,
            java.time.Duration.ofSeconds(1));
    LOGGER.info("The consistent region operators get the telemetry settings: {}", config);
    return config;
  }

  public static void main(String[] args) {
    /*
     * Register a shutdown hook.
     */
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  lock.lock();
                  terminated.signal();
                  lock.unlock();
                }));
    /*
     * Send JUL log events to SLF4J.
     */
    SLF4JBridgeHandler.removeHandlersForRootLogger();
    SLF4JBridgeHandler.install();
    /*
     * Set the JUL loggers' to the minimum verbosity.
     */
    var juls = java.util.logging.LogManager.getLogManager().getLoggerNames();
    while (juls.hasMoreElements()) {
      var logger = java.util.logging.Logger.getLogger(juls.nextElement());
      logger.setLevel(java.util.logging.Level.OFF);
    }
    /*
     * Main try block.
     */
    try {
      /*
       * Grab the controller namespace and pod name environment variable.
       */
      var myName =
          Optional.ofNullable(System.getenv("MY_POD_NAME")).orElseThrow(RuntimeException::new);
      var myNs =
          Optional.ofNullable(System.getenv("MY_POD_NAMESPACE")).orElseThrow(RuntimeException::new);
      /*
       * Telemetry (off unless STREAMS_TELEMETRY is true), before the Kube client: its requests are
       * measured.
       */
      Telemetry.init(Telemetry.CONTROLLER_SERVICE);
      /*
       * Grab a new Kube client.
       */
      var client = KubernetesApiTelemetry.clientBuilder().build();
      /*
       * Create the environment.
       */
      KubernetesEnvironment env;
      try {
        env = new KubernetesEnvironment(client);
      } catch (IllegalArgumentException e) {
        System.err.println("The controller cannot start: " + e.getMessage());
        System.exit(1);
        return;
      }
      var token = getApiToken(env);
      var tls = getServerTls(env);
      if (Telemetry.get().enabled()) {
        try {
          env.setTelemetry(getTelemetryPodConfig(client, myNs, myName, env));
        } catch (IllegalStateException e) {
          System.err.println("The controller cannot start: " + e.getMessage());
          System.exit(1);
          return;
        }
      }
      /*
       * Update the loggers.
       */
      var loggers = LogManager.getCurrentLoggers();
      while (loggers.hasMoreElements()) {
        Logger logger = (Logger) loggers.nextElement();
        logger.setLevel(Level.toLevel(env.getStreamsLogLevel()));
      }
      /*
       * Grab the timestamp when the container starts running. Note that this is NOT the creation
       * timestamp. The pod creation timestamp is problematic because if the pod restarts due to
       * container failure the creation timestamp stays the same.
       */
      var cTime = getStartInstant(client, myNs, myName);
      /*
       * The CA bundle that the PE pods mount, before any PE is launched (without TLS, the config
       * map of an earlier controller with TLS goes).
       */
      env.publishCaBundle();
      /*
       * Create the Streams instance, and start the Job FSM and the controllers: once start()
       * returns, the instance has read the job IDs, the checkpoint records and the tokens of the
       * jobs, and the REST API accepts the PEs of every job from its first request. It creates no
       * secret before: the tokens of the jobs found without one are issued once the API serves.
       */
      var instance = new StreamsInstance(client, loadExecutor(client, myNs), myNs, env, cTime);
      lock.lock();
      instance.start();
      /*
       * Create the REST HTTP server.
       */
      var config = new StreamsResourceConfig(instance, myNs, token);
      if (tls.isPresent()) {
        var baseUri = UriBuilder.fromUri("https://0.0.0.0/").port(port).build();
        JdkHttpServerFactory.createHttpServer(baseUri, config, tls.get(), true);
        LOGGER.info("The REST API serves HTTPS on port {}", port);
        checkTlsNames(myNs);
        /*
         * Every 10 s: publish the CA bundle again if it changed (a new CA), and have the bundle
         * repository, which reads its certificate when it starts, read it again when the files
         * changed (a renewal, a new CA after the switch delay).
         */
        var watch =
            Executors.newSingleThreadScheduledExecutor(
                r -> {
                  var t = new Thread(r, "tls-watch");
                  t.setDaemon(true);
                  return t;
                });
        watch.scheduleWithFixedDelay(env::publishCaBundle, 10, 10, TimeUnit.SECONDS);
        watch.scheduleWithFixedDelay(env::reloadRepositoryTls, 30, 10, TimeUnit.SECONDS);
      } else {
        var baseUri = UriBuilder.fromUri("http://0.0.0.0/").port(port).build();
        JdkHttpServerFactory.createHttpServer(baseUri, config);
        LOGGER.warn(
            "TLS is off: the REST API serves plain HTTP on port {}, and the bundle repository is"
                + " reached without TLS",
            port);
      }
      instance.serving();
      terminated.await();
      lock.unlock();
      /*
       * Close the controllers upon termination.
       */
      instance.close();
    } catch (IOException | KubernetesClientException | InterruptedException e) {
      e.printStackTrace();
    }
  }
}
