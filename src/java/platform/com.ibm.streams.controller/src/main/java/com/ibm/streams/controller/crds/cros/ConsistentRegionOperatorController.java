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

package com.ibm.streams.controller.crds.cros;

import com.ibm.streams.controller.events.GenericEventQueueConsumer;
import com.ibm.streams.controller.k8s.deployments.DeploymentFactory;
import com.ibm.streams.controller.k8s.services.ServiceFactory;
import com.ibm.streams.controller.k8s.utils.TimeUtils;
import com.ibm.streams.controller.utils.CommonEnvironment;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.io.IOException;
import java.time.Instant;
import org.microbean.kubernetes.controller.AbstractEvent;
import org.microbean.kubernetes.controller.Controller;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ConsistentRegionOperatorController
    extends GenericEventQueueConsumer<ConsistentRegionOperator> {

  private static final Logger LOGGER =
      LoggerFactory.getLogger(ConsistentRegionOperatorController.class);

  private final Instant creationTime;
  private final KubernetesClient client;
  private final ServiceFactory svcFactory;
  private final DeploymentFactory depFactory;
  private final String namespace;
  private final CommonEnvironment env;
  private final Controller<ConsistentRegionOperator> controller;

  public ConsistentRegionOperatorController(
      Instant creationTime,
      KubernetesClient client,
      ConsistentRegionOperatorFactory factory,
      ConsistentRegionOperatorStore croStore,
      ServiceFactory svcFactory,
      DeploymentFactory depFactory,
      String ns,
      CommonEnvironment env) {
    /*
     * Super constructor.
     */
    super(croStore);
    /*
     * Save the client handle.
     */
    this.creationTime = creationTime;
    this.client = client;
    this.svcFactory = svcFactory;
    this.depFactory = depFactory;
    this.namespace = ns;
    this.env = env;
    /*
     * Create the controller.
     */
    controller =
        fedBy(
            new Controller<>(
                client
                    .resources(ConsistentRegionOperator.class, ConsistentRegionOperatorList.class)
                    .inNamespace(ns),
                this));
  }

  @Override
  public void onAddition(AbstractEvent<? extends ConsistentRegionOperator> event) {
    /*
     * Get the event resource.
     */
    var cro = event.getResource();
    /*
     * An operator created before this controller started: the controller that created it may have
     * stopped before it created the operator's deployment or service. Create what is missing.
     */
    if (TimeUtils.happenedBefore(cro, this.creationTime)) {
      if (cro.getMetadata().getDeletionTimestamp() == null) {
        if (!depFactory.hasDeployment(cro)) {
          LOGGER.info("Creating the missing deployment of {}", cro.getMetadata().getName());
          depFactory.addDeployment(cro);
        } else {
          /*
           * A deployment of an earlier controller with other settings (an upgrade turned TLS on
           * or off, or gave the operators a secret or a service account of their own): the PEs
           * of the job, launched again with this controller's settings (JobRecovery), could not
           * reach the operator. Replace it first.
           */
          var mismatch = depFactory.mismatch(cro);
          if (mismatch.isPresent()) {
            LOGGER.info(
                "Replacing the deployment of {}: {}", cro.getMetadata().getName(), mismatch.get());
            depFactory.replaceDeployment(cro);
          }
        }
        if (!svcFactory.hasService(cro)) {
          LOGGER.info("Creating the missing service of {}", cro.getMetadata().getName());
          svcFactory.addService(cro);
        }
      }
      return;
    }
    LOGGER.debug("ADD {}", cro.getMetadata().getName());
    /*
     * Add the deployment and service.
     */
    svcFactory.addService(cro);
    depFactory.addDeployment(cro);
  }

  @Override
  public void onModification(AbstractEvent<? extends ConsistentRegionOperator> event) {
    var cro = event.getResource();
    LOGGER.debug("MOD {}", cro.getMetadata().getName());
  }

  @Override
  public void onDeletion(AbstractEvent<? extends ConsistentRegionOperator> event) {
    var cro = event.getResource();
    LOGGER.debug("DEL {}", cro.getMetadata().getName());
  }

  public void start() throws IOException {
    controller.start();
  }

  public void close() throws IOException {
    controller.close();
  }
}
