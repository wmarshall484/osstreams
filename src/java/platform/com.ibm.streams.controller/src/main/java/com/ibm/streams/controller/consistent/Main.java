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

package com.ibm.streams.controller.consistent;

import com.ibm.streams.controller.consistent.rest.ConsistentRegionNotificationBoard;
import com.ibm.streams.controller.consistent.rest.ConsistentRegionResourceConfig;
import com.ibm.streams.controller.consistent.utils.ConsistentRegionOperatorMetric;
import com.ibm.streams.controller.crds.cros.ConsistentRegionOperator;
import com.ibm.streams.controller.crds.cros.ConsistentRegionOperatorFactory;
import com.ibm.streams.controller.crds.cros.ConsistentRegionOperatorList;
import com.ibm.streams.controller.crds.crs.ConsistentRegionFactory;
import com.ibm.streams.controller.crds.crs.ConsistentRegionStore;
import com.ibm.streams.controller.crds.crs.consistent.ConsistentRegionController;
import com.ibm.streams.controller.crds.pes.ProcessingElementStore;
import com.ibm.streams.controller.crds.pes.consistent.ProcessingElementController;
import com.ibm.streams.controller.instance.rest.ApiToken;
import com.ibm.streams.controller.k8s.pods.PodStore;
import com.ibm.streams.controller.k8s.pods.crs.PodController;
import com.ibm.streams.controller.telemetry.KubernetesApiTelemetry;
import com.ibm.streams.controller.telemetry.Telemetry;
import com.ibm.streams.controller.tls.ClusterTls;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import java.io.IOException;
import java.util.Optional;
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

  private static final int port = 10000;

  /*
   * Warns if the certificate does not have the name the PEs dial,
   * streams-<job>-consistentregion-api.<namespace>.svc (*.<namespace>.svc).
   */
  private static void checkTlsName(String ns, String jobName) {
    var logger = org.slf4j.LoggerFactory.getLogger(Main.class);
    try {
      var file = java.nio.file.Path.of(System.getenv(ClusterTls.CERT_FILE_ENV).trim());
      var certificate =
          com.ibm.streams.controller.tls.Pem.certificates(java.nio.file.Files.readAllBytes(file))
              .get(0);
      var name = "streams-" + jobName + "-consistentregion-api." + ns + ".svc";
      logger.info("TLS certificate: {}", ClusterTls.describe(certificate));
      if (!ClusterTls.missingNames(certificate, java.util.List.of(name)).isEmpty()) {
        logger.warn(
            "The TLS certificate does not have the name {} (*.{}.svc): the PEs will refuse it",
            name,
            ns);
      }
    } catch (Exception e) {
      logger.warn("Cannot read the TLS certificate: {}", e.getMessage());
    }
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
       * Grab the controller namespace environment variable.
       */
      var myNs = System.getenv("MY_POD_NAMESPACE");
      if (myNs == null) {
        myNs = "default";
      }

      var jobName = System.getenv("STREAMS_JOB_NAME");
      var logLevel = System.getenv("STREAMS_LOG_LEVEL");
      var jobId = System.getenv("STREAMS_JOB_ID");
      var generationId = System.getenv("STREAMS_GENERATION_ID");
      var numRegions = Integer.parseInt(System.getenv("NUM_CONSISTENT_REGIONS"));
      /*
       * The instance's token (the controller sets it from its secret): the operator does not serve
       * its API without it. And its job's token, which the job's processing elements send (job
       * tokens on): it may do what they do on this operator's API, and no more.
       */
      ApiToken token;
      Optional<ApiToken> jobToken;
      try {
        token = ApiToken.fromEnvironment();
        jobToken = ApiToken.fromEnvironment(ApiToken.JOB_ENV);
      } catch (IllegalStateException e) {
        System.err.println("The consistent region operator cannot start: " + e.getMessage());
        System.exit(1);
        return;
      }

      /*
       * The certificate of its API, which the controller mounts when TLS is on (the PEs then dial
       * HTTPS): the operator does not start without it, nor with a certificate it cannot read.
       */
      Optional<SSLContext> tls;
      try {
        tls = ClusterTls.server(System.getenv());
      } catch (IllegalArgumentException e) {
        System.err.println("The consistent region operator cannot start: " + e.getMessage());
        System.exit(1);
        return;
      }

      /*
       * Grab a new Kube client.
       */
      Telemetry.init(Telemetry.OPERATOR_SERVICE);
      final KubernetesClient client = KubernetesApiTelemetry.clientBuilder().build();

      /*
       * Update the loggers.
       */
      var loggers = LogManager.getCurrentLoggers();
      while (loggers.hasMoreElements()) {
        Logger logger = (Logger) loggers.nextElement();
        logger.setLevel(Level.toLevel(logLevel));
      }

      /*
       * Create the consistent region store and factory (the operator's: they do not look the CRDs
       * up, which its service account may not).
       */
      var crStore = new ConsistentRegionStore();
      var crFactory = ConsistentRegionFactory.forOperator(client);

      ConsistentRegionOperatorFactory croFactory =
          ConsistentRegionOperatorFactory.forOperator(client);
      String croName = jobName + "-consistent-region-operator";
      ConsistentRegionOperator consistentRegionOperator =
          client
              .resources(ConsistentRegionOperator.class, ConsistentRegionOperatorList.class)
              .inNamespace(myNs)
              .withName(croName)
              .get();
      boolean isRestart = false;
      if (consistentRegionOperator.getSpec().isHasStarted()) {
        isRestart = true;
      } else {
        croFactory.updateConsistentRegionOperator(consistentRegionOperator, true);
      }

      /*
       * Create the processing element store
       */
      var peStore = new ProcessingElementStore();

      /*
       * Create the pod store and factory.
       */
      var podStore = new PodStore();

      /*
       * Create the consistent region controllers (one per job that has consistent regons).
       */
      var consistentRegionOperatorMetric = new ConsistentRegionOperatorMetric();

      var crNotificationBoard = new ConsistentRegionNotificationBoard();
      var crController =
          new ConsistentRegionController(
              isRestart,
              client,
              crFactory,
              crStore,
              peStore,
              podStore,
              crNotificationBoard,
              consistentRegionOperatorMetric,
              myNs,
              jobName,
              jobId,
              numRegions);
      var peMonitor = new ProcessingElementController(client, crController, peStore, myNs, jobName);
      var podMonitor = new PodController(client, crController, podStore, peStore, myNs, jobName);
      var config =
          new ConsistentRegionResourceConfig(
              crController, crNotificationBoard, jobName, crStore, numRegions, token, jobToken);
      if (tls.isPresent()) {
        var baseUri = UriBuilder.fromUri("https://0.0.0.0/").port(port).build();
        JdkHttpServerFactory.createHttpServer(baseUri, config, tls.get(), true);
        checkTlsName(myNs, jobName);
      } else {
        var baseUri = UriBuilder.fromUri("http://0.0.0.0/").port(port).build();
        JdkHttpServerFactory.createHttpServer(baseUri, config);
      }

      /*
       * Start the controllers.
       */
      lock.lock();
      crController.start();
      peMonitor.start();
      podMonitor.start();
      terminated.await();
      lock.unlock();
      /*
       * Close the controllers upon termination.
       */
      crController.close();
      peMonitor.close();
      podMonitor.close();
    } catch (IOException | KubernetesClientException | InterruptedException e) {
      e.printStackTrace();
    }
  }
}
