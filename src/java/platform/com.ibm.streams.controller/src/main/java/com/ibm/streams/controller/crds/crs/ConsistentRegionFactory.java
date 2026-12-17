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

package com.ibm.streams.controller.crds.crs;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_CRD_GROUP;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_CRD_VERSION;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_CR_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_GENERATION_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;

import com.ibm.streams.controller.crds.CustomResourceContexts;
import com.ibm.streams.controller.crds.jobs.Job;
import io.fabric8.kubernetes.api.model.DeletionPropagation;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ConsistentRegionFactory {

  public static final String STREAMS_CR_CRD_NAME = "streamscrs." + STREAMS_CRD_GROUP;

  @SuppressWarnings("unused")
  private static final Logger LOGGER = LoggerFactory.getLogger(ConsistentRegionFactory.class);

  private final KubernetesClient client;
  private final CustomResourceDefinitionContext context;

  public ConsistentRegionFactory(KubernetesClient client) {
    /*
     * Save the client handle, and look for the ConsistentRegion CRD.
     */
    this(client, CustomResourceContexts.lookup(client, STREAMS_CR_CRD_NAME));
  }

  private ConsistentRegionFactory(
      KubernetesClient client, CustomResourceDefinitionContext context) {
    this.client = client;
    this.context = context;
  }

  /*
   * The consistent region operator's: it does not look the CRD up, which needs the cluster-wide
   * right to list CRDs that its service account does not have (the controller checked them).
   */
  public static ConsistentRegionFactory forOperator(KubernetesClient client) {
    return new ConsistentRegionFactory(client, null);
  }

  /*
   * A factory that writes nowhere by itself: for tests, which override what they use.
   */
  protected ConsistentRegionFactory() {
    this.client = null;
    this.context = null;
  }

  public CustomResourceDefinitionContext getContext() {
    return context;
  }

  /*
   * Add ConsistentRegion, called from the Job launcher.
   */

  private static String getName(Job job, Integer regionIndex) {
    return job.getMetadata().getName() + "-cr" + regionIndex.toString();
  }

  /*
   * True if the consistent region of the job exists.
   */
  public boolean hasConsistentRegion(Job job, Integer regionIndex) {
    return client
            .resources(ConsistentRegion.class, ConsistentRegionList.class)
            .inNamespace(job.getMetadata().getNamespace())
            .withName(getName(job, regionIndex))
            .get()
        != null;
  }

  public void addConsistentRegion(
      Job job,
      Integer regionIndex,
      com.ibm.streams.control.internal.server.consistent.ConsistentRegion crMeta) {
    /*
     * create the consistent region spec (to be extended).
     */
    ConsistentRegionSpec spec = new ConsistentRegionSpec();
    spec.setRegionIndex(crMeta.getIndex());
    spec.setLogicalIndex(crMeta.getLogicalIndex());
    spec.setNumStartOperators(crMeta.getNumStartOperators());
    spec.setTrigger(crMeta.getTriggerString());
    spec.setPeriod(crMeta.getPeriod());
    spec.setDrainTimeout(crMeta.getDrainTimeout());
    spec.setResetTimeout(crMeta.getResetTimeout());
    spec.setMaxConsecutiveResetAttempts(crMeta.getMaxConsecutiveResetAttempts());
    spec.setCurrentMaxResetAttempts(crMeta.getMaxConsecutiveResetAttempts());
    spec.setPesInRegion(crMeta.getPesInRegion());
    spec.setOperatorsToStartRegionMap(crMeta.getOperatorsToStartRegionMap());
    spec.setOperatorsToTriggerMap(crMeta.getOperatorsToTriggerMap());
    spec.getPesInRegion().forEach(p -> spec.getPeToCompletion().put(p, EPeStatus.None));
    /*
     * Build owner reference.
     */
    OwnerReference or = new OwnerReference();
    or.setApiVersion(STREAMS_CRD_GROUP + '/' + STREAMS_CRD_VERSION);
    or.setKind("Job");
    or.setName(job.getMetadata().getName());
    or.setUid(job.getMetadata().getUid());
    or.setController(true);
    or.setBlockOwnerDeletion(true);

    /*
     * Build the labels.
     */
    String name = getName(job, regionIndex);
    Map<String, String> labels = new HashMap<>();
    labels.put(STREAMS_JOB_LABEL_KEY, job.getMetadata().getName());
    labels.put(STREAMS_GENERATION_LABEL_KEY, job.getSpec().getGenerationId().toString());
    labels.put(STREAMS_CR_LABEL_KEY, name);
    /*
     * Build the metadata.
     */
    ObjectMeta meta = new ObjectMeta();
    meta.setName(name);
    meta.setNamespace(job.getMetadata().getNamespace());
    meta.setOwnerReferences(Collections.singletonList(or));
    meta.setLabels(labels);
    /*
     * Add the consistent region.
     */

    addConsistentRegion(meta, spec);
  }

  private ConsistentRegion addConsistentRegion(ObjectMeta meta, ConsistentRegionSpec spec) {
    /*
     * Build the consistent region custom resource.
     */
    ConsistentRegion cr = new ConsistentRegion();
    cr.setMetadata(meta);
    cr.setSpec(spec);
    /*
     * Create the consistent region, or write its new state.
     */
    return client
        .resources(ConsistentRegion.class, ConsistentRegionList.class)
        .inNamespace(meta.getNamespace())
        .resource(cr)
        .createOr(NonDeletingOperation::update);
  }

  public void deleteConsistentRegions(Job job) {
    /* FIXME(regression) https://github.com/fabric8io/kubernetes-client/issues/2745 */
    var list =
        client
            .resources(ConsistentRegion.class, ConsistentRegionList.class)
            .inNamespace(job.getMetadata().getNamespace())
            .withLabel(STREAMS_JOB_LABEL_KEY, job.getMetadata().getName())
            .list();
    client.resourceList(list).withPropagationPolicy(DeletionPropagation.BACKGROUND).delete();
  }

  /*
   * Update ConsistentRegion, called from the ConsistentRegion controller and the ConsistentRegion state machine.
   * Returns the resource as the API server has it then.
   */

  public ConsistentRegion addConsistentRegion(ConsistentRegion cr, ConsistentRegionSpec spec) {
    /*
     * Build owner reference.
     */
    OwnerReference or = new OwnerReference();
    or.setApiVersion(STREAMS_CRD_GROUP + '/' + STREAMS_CRD_VERSION);
    or.setKind("Job");
    or.setName(cr.getMetadata().getOwnerReferences().get(0).getName());
    or.setUid(cr.getMetadata().getOwnerReferences().get(0).getUid());
    or.setController(true);
    or.setBlockOwnerDeletion(true);

    /*
     * Build the labels.
     */
    String name = cr.getMetadata().getName();
    Map<String, String> labels = new HashMap<>();
    labels.put(STREAMS_JOB_LABEL_KEY, cr.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY));
    labels.put(
        STREAMS_GENERATION_LABEL_KEY,
        cr.getMetadata().getLabels().get(STREAMS_GENERATION_LABEL_KEY));
    labels.put(STREAMS_CR_LABEL_KEY, name);
    /*
     * Build the metadata.
     */
    ObjectMeta meta = new ObjectMeta();
    meta.setName(name);
    meta.setNamespace(cr.getMetadata().getNamespace());
    meta.setOwnerReferences(Collections.singletonList(or));
    meta.setLabels(labels);
    return addConsistentRegion(meta, spec);
  }

  /*
   * Set the state of region cr and whether it is healthy (a restarted operator: STARTED, not
   * healthy), and nothing else, whatever the version of cr: a JSON patch of these two fields,
   * without the resource version, so no conflict, and no other field of a stale cr written back.
   * Returns the region as the API server has it then: a patch that changes nothing leaves its
   * resource version as it was, and no modification comes back from the watch.
   */
  public ConsistentRegion updateConsistentRegion(
      ConsistentRegion cr, EConsistentRegionState state, boolean healthy) {
    var patch =
        "[{\"op\":\"add\",\"path\":\"/spec/state\",\"value\":\""
            + state.name()
            + "\"},{\"op\":\"add\",\"path\":\"/spec/regionHealthy\",\"value\":"
            + healthy
            + "}]";
    return client
        .resources(ConsistentRegion.class, ConsistentRegionList.class)
        .inNamespace(cr.getMetadata().getNamespace())
        .withName(cr.getMetadata().getName())
        .patch(PatchContext.of(PatchType.JSON), patch);
  }
}
