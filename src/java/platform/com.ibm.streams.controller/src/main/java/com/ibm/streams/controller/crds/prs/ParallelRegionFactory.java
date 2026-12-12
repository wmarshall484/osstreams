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

package com.ibm.streams.controller.crds.prs;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_APP_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_APP_LABEL_VALUE;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_APP_NAME_ANNOTATION_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_APP_SCOPE_ANNOTATION_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_CRD_GROUP;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_CRD_VERSION;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_GENERATION_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ibm.streams.controller.crds.CustomResourceContexts;
import com.ibm.streams.controller.crds.jobs.Job;
import io.fabric8.kubernetes.api.model.DeletionPropagation;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ParallelRegionFactory {

  public static final String STREAMS_PARALLEL_REGION_CRD_NAME = "streamsprs." + STREAMS_CRD_GROUP;
  private static final Logger LOGGER = LoggerFactory.getLogger(ParallelRegionFactory.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final KubernetesClient client;
  private final CustomResourceDefinitionContext context;
  private final boolean hasStatusSubresource;

  public ParallelRegionFactory(KubernetesClient client) {
    /*
     * Save the client handle.
     */
    this.client = client;
    /*
     * Look for the ParallelRegion CRD.
     */
    this.context = CustomResourceContexts.lookup(client, STREAMS_PARALLEL_REGION_CRD_NAME);
    /*
     * Helm installs the CRDs but never upgrades them: the CRD may predate the status and scale
     * subresources. Width changes still work then (through spec.width), but the status is written
     * with the resource itself, and `kubectl scale` and autoscalers cannot drive the width.
     */
    this.hasStatusSubresource =
        CustomResourceContexts.hasStatusSubresource(client, STREAMS_PARALLEL_REGION_CRD_NAME);
    if (!hasStatusSubresource) {
      LOGGER.warn(
          "The {} CRD has no status and scale subresources: update the CRDs"
              + " (kubectl apply -f deploy/helm/osstreams/crds/) to scale parallel regions with"
              + " kubectl scale or an autoscaler",
          STREAMS_PARALLEL_REGION_CRD_NAME);
    }
  }

  public CustomResourceDefinitionContext getContext() {
    return context;
  }

  /*
   * Add/delete ParallelRegion, called by the Job launcher and the Job state machine.
   */

  public void addParallelRegion(
      Job job, com.ibm.streams.instance.sam.model.topology.ParallelRegion pr, BigInteger width) {
    var spec = new ParallelRegionSpec();
    spec.setIndex(pr.getRegionIndex());
    spec.setAlias(pr.getName());
    spec.setWidth(width);
    addParallelRegion(job, job.getMetadata().getName() + "-" + pr.getRegionIndex(), spec);
  }

  ParallelRegion addParallelRegion(Job job, String name, ParallelRegionSpec spec) {
    /*
     * Build owner reference.
     */
    var or = new OwnerReference();
    or.setApiVersion(STREAMS_CRD_GROUP + '/' + STREAMS_CRD_VERSION);
    or.setKind("Job");
    or.setName(job.getMetadata().getName());
    or.setUid(job.getMetadata().getUid());
    or.setController(true);
    or.setBlockOwnerDeletion(true);
    /*
     * Build the labels.
     */
    var labels = new HashMap<String, String>();
    labels.put(STREAMS_JOB_LABEL_KEY, job.getMetadata().getName());
    labels.put(STREAMS_GENERATION_LABEL_KEY, job.getSpec().getGenerationId().toString());
    labels.put(STREAMS_APP_LABEL_KEY, STREAMS_APP_LABEL_VALUE);
    /*
     * Build the annotations.
     */
    var annotations = new HashMap<String, String>();
    annotations.put(
        STREAMS_APP_NAME_ANNOTATION_KEY,
        job.getMetadata().getAnnotations().get(STREAMS_APP_NAME_ANNOTATION_KEY));
    annotations.put(
        STREAMS_APP_SCOPE_ANNOTATION_KEY,
        job.getMetadata().getAnnotations().get(STREAMS_APP_SCOPE_ANNOTATION_KEY));
    /*
     * Build the parallel region metadata.
     */
    var meta = new ObjectMeta();
    meta.setName(name);
    meta.setNamespace(job.getMetadata().getNamespace());
    meta.setOwnerReferences(Collections.singletonList(or));
    meta.setLabels(labels);
    meta.setAnnotations(annotations);
    /*
     * Build the parallel region.
     */
    var pr = new ParallelRegion();
    pr.setMetadata(meta);
    pr.setSpec(spec);
    /*
     * Create the parallel region.
     */
    LOGGER.debug("ADD {}", pr.getMetadata().getName());
    var op =
        client
            .resources(ParallelRegion.class, ParallelRegionList.class)
            .inNamespace(job.getMetadata().getNamespace());
    try {
      return op.resource(pr).create();
    } catch (KubernetesClientException e) {
      if (e.getCode() != HttpURLConnection.HTTP_CONFLICT) {
        throw e;
      }
    }
    /*
     * It exists already. If it is the job's, only move it to the job's generation: its spec.width
     * is what the user (or an autoscaler) asks for, and must not be overwritten. If it is a
     * leftover of an earlier job of the same name, take it over.
     */
    var existing = op.withName(name).get();
    var jobUid = job.getMetadata().getUid();
    if (existing != null
        && existing.getMetadata().getOwnerReferences().stream()
            .anyMatch(r -> r.getUid().equals(jobUid))) {
      return op.withName(name).patch(PatchContext.of(PatchType.JSON), generationPatch(job));
    }
    return op.resource(pr).update();
  }

  /*
   * Recreate a parallel region that was deleted while its job runs, with its spec and status.
   */
  void restoreParallelRegion(Job job, ParallelRegion deleted) {
    var spec = new ParallelRegionSpec(deleted.getSpec());
    var created = addParallelRegion(job, deleted.getMetadata().getName(), spec);
    if (deleted.getStatus() != null && created != null) {
      updateParallelRegionStatus(created, new ParallelRegionStatus(deleted.getStatus()));
    }
  }

  public void deleteParallelRegion(ParallelRegion pr) {
    LOGGER.debug("DEL {}", pr.getMetadata().getName());
    client.resources(ParallelRegion.class, ParallelRegionList.class).delete(pr);
  }

  public void deleteParallelRegions(Job job) {
    /* FIXME(regression) https://github.com/fabric8io/kubernetes-client/issues/2745 */
    var list =
        client
            .resources(ParallelRegion.class, ParallelRegionList.class)
            .inNamespace(job.getMetadata().getNamespace())
            .withLabel(STREAMS_JOB_LABEL_KEY, job.getMetadata().getName())
            .list();
    client.resourceList(list).withPropagationPolicy(DeletionPropagation.BACKGROUND).delete();
  }

  /*
   * Update ParallelRegion, called by the ParallelRegion coordinator. Both are JSON patches of the one
   * field they change, without a resource version: a patch of a whole copy of the resource from the
   * store would undo whatever changed since, a width asked for by kubectl scale for instance.
   */

  void updateParallelRegion(ParallelRegion pr, BigInteger width) {
    LOGGER.debug("UPD {} width {}", pr.getMetadata().getName(), width);
    patch(pr, List.of(Map.of("op", "add", "path", "/spec/width", "value", width)));
  }

  void updateParallelRegion(Job job, ParallelRegion pr) {
    LOGGER.debug(
        "UPD {} generation {}", pr.getMetadata().getName(), job.getSpec().getGenerationId());
    client
        .resources(ParallelRegion.class, ParallelRegionList.class)
        .inNamespace(pr.getMetadata().getNamespace())
        .withName(pr.getMetadata().getName())
        .patch(PatchContext.of(PatchType.JSON), generationPatch(job));
  }

  /*
   * Write the status of a parallel region, through the status subresource where the CRD has it.
   * Returns false if the parallel region is gone.
   */
  public boolean updateParallelRegionStatus(ParallelRegion pr, ParallelRegionStatus status) {
    LOGGER.debug("UPD {} status {}", pr.getMetadata().getName(), status);
    var ops = List.of(Map.of("op", "add", "path", "/status", "value", status));
    var resource =
        client
            .resources(ParallelRegion.class, ParallelRegionList.class)
            .inNamespace(pr.getMetadata().getNamespace())
            .withName(pr.getMetadata().getName());
    try {
      if (hasStatusSubresource) {
        resource.subresource("status").patch(PatchContext.of(PatchType.JSON), toJson(ops));
      } else {
        resource.patch(PatchContext.of(PatchType.JSON), toJson(ops));
      }
      return true;
    } catch (KubernetesClientException e) {
      if (e.getCode() == HttpURLConnection.HTTP_NOT_FOUND) {
        LOGGER.debug("ParallelRegion {} is gone", pr.getMetadata().getName());
        return false;
      }
      throw e;
    }
  }

  private void patch(ParallelRegion pr, List<?> ops) {
    client
        .resources(ParallelRegion.class, ParallelRegionList.class)
        .inNamespace(pr.getMetadata().getNamespace())
        .withName(pr.getMetadata().getName())
        .patch(PatchContext.of(PatchType.JSON), toJson(ops));
  }

  private static String generationPatch(Job job) {
    /*
     * JSON pointer: "/" in the label key is written "~1".
     */
    var path =
        "/metadata/labels/" + STREAMS_GENERATION_LABEL_KEY.replace("~", "~0").replace("/", "~1");
    return toJson(
        List.of(
            Map.of(
                "op", "add", "path", path, "value", job.getSpec().getGenerationId().toString())));
  }

  private static String toJson(Object value) {
    try {
      return MAPPER.writeValueAsString(value);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }
}
