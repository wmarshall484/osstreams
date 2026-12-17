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

package com.ibm.streams.controller.crds.jobs;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_APP_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_APP_LABEL_VALUE;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_APP_NAME_ANNOTATION_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_APP_SCOPE_ANNOTATION_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_CRD_GROUP;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_GENERATION_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_REDIS_CONFIG_ANNOTATION_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_SVC_JOB_LABEL_VALUE;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_SVC_LABEL_KEY;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ibm.streams.controller.crds.CustomResourceContexts;
import com.ibm.streams.controller.instance.utils.RedisServiceConfigurator;
import com.ibm.streams.controller.k8s.utils.EventUtils;
import com.ibm.streams.controller.utils.ObjectUtils;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class JobFactory {

  private static final Logger LOGGER = LoggerFactory.getLogger(JobFactory.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final String COMPONENT_NAME = "streams-job-controller";
  private static final int MAX_REPLACE_ATTEMPTS = 10;
  private static final int HTTP_UNPROCESSABLE_ENTITY = 422;

  private static final String STREAMS_JOB_PLURAL_NAME = "streamsjobs";
  public static final String STREAMS_JOB_CRD_NAME =
      STREAMS_JOB_PLURAL_NAME + "." + STREAMS_CRD_GROUP;

  private final KubernetesClient client;
  private final CustomResourceDefinitionContext context;

  public JobFactory(KubernetesClient client) {
    /*
     * Save the client handle.
     */
    this.client = client;
    /*
     * Look for the Job CRD.
     */
    this.context = CustomResourceContexts.lookup(client, STREAMS_JOB_CRD_NAME);
  }

  public CustomResourceDefinitionContext getContext() {
    return context;
  }

  /*
   * Update Job, called from the Job launcher and the Job state machine.
   */

  /*
   * Set the status of the Job's generation. A JSON patch of that one field, applied only if the Job
   * still has the generation: a patch of a copy of the whole Job carries its resource version, and
   * fails with a conflict whenever the Job changed since the copy was taken.
   */
  public void updateJob(Job job, EJobSubmissionStatus status) {
    LOGGER.debug("UPD {} {}", job.getMetadata().getName(), status);
    var patch =
        "[{\"op\":\"test\",\"path\":\"/spec/generationId\",\"value\":"
            + job.getSpec().getGenerationId()
            + "},{\"op\":\"add\",\"path\":\"/spec/status\",\"value\":\""
            + status.name()
            + "\"}]";
    try {
      client
          .resources(Job.class, JobList.class)
          .inNamespace(job.getMetadata().getNamespace())
          .withName(job.getMetadata().getName())
          .patch(PatchContext.of(PatchType.JSON), patch);
    } catch (KubernetesClientException e) {
      if (e.getCode() == HTTP_UNPROCESSABLE_ENTITY) {
        LOGGER.info(
            "Job {} has a generation other than {}: status {} not set",
            job.getMetadata().getName(),
            job.getSpec().getGenerationId(),
            status);
        return;
      }
      throw e;
    }
  }

  /*
   * Set an annotation of the job's generation and leave the others: a JSON patch of that one key,
   * applied only if the job still has the generation. A job without annotations gets the map, only
   * if it did not change since it was read (a test of its resource version): never a patch that
   * replaces annotations the job has. Returns false if the job is gone or has another generation.
   */
  public boolean annotate(Job job, String key, String value) {
    LOGGER.debug("UPD {} {}", job.getMetadata().getName(), key);
    var resource =
        client
            .resources(Job.class, JobList.class)
            .inNamespace(job.getMetadata().getNamespace())
            .withName(job.getMetadata().getName());
    for (int attempt = 1; ; attempt++) {
      var current = resource.get();
      if (current == null
          || !Objects.equals(
              current.getSpec().getGenerationId(), job.getSpec().getGenerationId())) {
        return false;
      }
      var ops = new ArrayList<Map<String, Object>>();
      ops.add(
          Map.of(
              "op",
              "test",
              "path",
              "/spec/generationId",
              "value",
              job.getSpec().getGenerationId()));
      /*
       * A job without annotations reads with an empty map: the patch adds one.
       */
      if (current.getMetadata().getAnnotations() == null
          || current.getMetadata().getAnnotations().isEmpty()) {
        ops.add(
            Map.of(
                "op",
                "test",
                "path",
                "/metadata/resourceVersion",
                "value",
                current.getMetadata().getResourceVersion()));
        ops.add(Map.of("op", "add", "path", "/metadata/annotations", "value", Map.of(key, value)));
      } else {
        ops.add(
            Map.of(
                "op",
                "add",
                "path",
                "/metadata/annotations/" + key.replace("~", "~0").replace("/", "~1"),
                "value",
                value));
      }
      String patch;
      try {
        patch = MAPPER.writeValueAsString(ops);
      } catch (JsonProcessingException e) {
        throw new IllegalStateException(e);
      }
      try {
        resource.patch(PatchContext.of(PatchType.JSON), patch);
        return true;
      } catch (KubernetesClientException e) {
        if (e.getCode() != HTTP_UNPROCESSABLE_ENTITY || attempt == MAX_REPLACE_ATTEMPTS) {
          throw e;
        }
      }
    }
  }

  /*
   * A warning event on the job.
   */
  public void warn(Job job, String reason, String message) {
    EventUtils.sendEvent(
        client, COMPONENT_NAME, job.getMetadata().getNamespace(), job, reason, "Warning", message);
  }

  /*
   * Set the job's ID, generation, status and statistics, and annotations: those of the given map
   * with a null value are removed.
   */
  public void updateJob(
      Job job,
      BigInteger id,
      BigInteger generationId,
      EJobSubmissionStatus status,
      JobStatisticsSpec stats,
      String appName,
      String appScope,
      Map<String, String> extraAnnotations) {
    /*
     * Duplicate the Job.
     */
    ObjectUtils.deepCopy(job, Job.class)
        .ifPresent(
            target -> {
              /*
               * Prepare the annotations.
               */
              var annotations =
                  Optional.ofNullable(target.getMetadata().getAnnotations())
                      .orElse(new HashMap<>());
              annotations.put(STREAMS_APP_NAME_ANNOTATION_KEY, appName);
              annotations.put(STREAMS_APP_SCOPE_ANNOTATION_KEY, appScope);
              extraAnnotations.forEach(
                  (key, value) -> {
                    if (value == null) {
                      annotations.remove(key);
                    } else {
                      annotations.put(key, value);
                    }
                  });
              /*
               * If we are using a Redis cluster for checkpointing, make sure it's valid.
               */
              if (target.getSpec().getProcessingElement().getCheckpointDataStore() != null
                  && target.getSpec().getProcessingElement().getCheckpointDataStore().getRedis()
                      != null) {
                var redis =
                    target.getSpec().getProcessingElement().getCheckpointDataStore().getRedis();
                var configurator =
                    new RedisServiceConfigurator(
                        redis.getService(),
                        redis.getReplicaCount(),
                        redis.getShardCount(),
                        redis.getRestrictedProperty(),
                        redis.isShuffle());
                /*
                 * Validate the configuration. It will throw an exception if it fails.
                 */
                if (configurator.validate()) {
                  annotations.put(
                      STREAMS_REDIS_CONFIG_ANNOTATION_KEY, configurator.getReplicaServers());
                }
              }
              /*
               * Update the annotations.
               */
              target.getMetadata().setAnnotations(annotations);
              /*
               * Update the labels.
               */
              var labels =
                  Optional.ofNullable(target.getMetadata().getLabels()).orElse(new HashMap<>());
              labels.put(STREAMS_APP_LABEL_KEY, STREAMS_APP_LABEL_VALUE);
              labels.put(STREAMS_SVC_LABEL_KEY, STREAMS_SVC_JOB_LABEL_VALUE);
              labels.put(STREAMS_JOB_LABEL_KEY, target.getMetadata().getName());
              labels.put(STREAMS_GENERATION_LABEL_KEY, generationId.toString());
              target.getMetadata().setLabels(labels);
              /*
               * Update the spec.
               */
              target.getSpec().setId(id);
              target.getSpec().setGenerationId(generationId);
              target.getSpec().setStatus(status);
              target.getSpec().setStatistics(stats);
              /*
               * Replace the Job. Not sure why but patching fails on Kubernetes.
               */
              LOGGER.debug("UPD {}", job.getMetadata().getName());
              replace(target);
            });
  }

  /*
   * Overwrite the Job with the given state, whatever its current resource version. This is what
   * replace() did in kubernetes-client 4.x: update() with no resource version uses the latest one
   * from the server; retry if the Job changed in between.
   */
  private void replace(Job target) {
    var op =
        client.resources(Job.class, JobList.class).inNamespace(target.getMetadata().getNamespace());
    for (int attempt = 1; ; attempt++) {
      target.getMetadata().setResourceVersion(null);
      try {
        op.resource(target).update();
        return;
      } catch (KubernetesClientException e) {
        if (e.getCode() != HttpURLConnection.HTTP_CONFLICT || attempt == MAX_REPLACE_ATTEMPTS) {
          throw e;
        }
      }
    }
  }
}
