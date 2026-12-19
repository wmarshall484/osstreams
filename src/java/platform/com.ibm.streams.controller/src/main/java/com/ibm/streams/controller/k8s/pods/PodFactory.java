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

package com.ibm.streams.controller.k8s.pods;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_CONTENT_ID_ANNOTATION_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_CRD_GROUP;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_CRD_VERSION;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_GENERATION_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_LAUNCH_COUNT_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_SVC_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_SVC_ZOMBIE_LABEL_VALUE;

import com.ibm.streams.controller.crds.pes.ProcessingElement;
import com.ibm.streams.controller.instance.jobs.JobTokens;
import com.ibm.streams.controller.tls.ClusterTls;
import com.ibm.streams.controller.tls.DataPlaneTls;
import com.ibm.streams.controller.utils.CommonEnvironment;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import java.util.Collections;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.commons.lang3.RandomStringUtils;

public class PodFactory {

  private final KubernetesClient client;
  private final ConcurrentHashMap<String, Boolean> names;

  public PodFactory(KubernetesClient client, PodStore store) {
    this.client = client;
    this.names = new ConcurrentHashMap<>();
  }

  /**
   * Synchronously allocate a scope-wide unique name.
   *
   * @param name the name to allocate
   * @return true if the name already exists
   */
  private boolean allocateUniquePodName(String name) {
    return names.putIfAbsent(name, true) != null;
  }

  private String getUniquePodName(ProcessingElement pe) {
    String podName;
    do {
      var suffix = RandomStringUtils.insecure().next(5, true, true).toLowerCase();
      podName = pe.getMetadata().getName() + "-" + suffix;
    } while (allocateUniquePodName(podName));
    return podName;
  }

  /**
   * Register a pod name as a reaction to an onAddition() event.
   *
   * @param name the pod name
   */
  public void registerPodName(String name) {
    this.names.put(name, true);
  }

  /**
   * Unregister a pod name as a reaction to an onDelete() event.
   *
   * @param name the pod name
   */
  public void unregisterPodName(String name) {
    this.names.remove(name);
  }

  /*
   * The TLS of a PE pod's spec: "on" if its PE container trusts a CA (STREAMS_TLS_CA_FILE), "off"
   * otherwise.
   */
  public static String tlsStamp(PodSpec spec) {
    var containers = spec == null ? null : spec.getContainers();
    var on =
        containers != null
            && containers.stream()
                .filter(c -> c.getEnv() != null)
                .flatMap(c -> c.getEnv().stream())
                .anyMatch(e -> ClusterTls.CA_FILE_ENV.equals(e.getName()));
    return on ? "on" : "off";
  }

  /* The TLS of a PE pod: its annotation, or else (a pod of an earlier controller) its spec's. */
  public static String tlsStamp(Pod pod) {
    var annotations = pod.getMetadata().getAnnotations();
    var stamp =
        annotations == null ? null : annotations.get(CommonEnvironment.TLS_STAMP_ANNOTATION);
    return stamp != null ? stamp : tlsStamp(pod.getSpec());
  }

  /**
   * @param apiTokenStamp what token of the REST API the pod gets (JobTokens.STAMP_ANNOTATION)
   * @param dataTlsStamp the pod's data-plane TLS (DataPlaneTls.STAMP_ANNOTATION)
   * @return the pod's name
   */
  public String addPod(
      ProcessingElement pe, PodSpec spec, String apiTokenStamp, String dataTlsStamp) {
    /*
     * Allocate a unique pod name.
     */
    var name = getUniquePodName(pe);
    /*
     * Build owner reference.
     */
    var or = new OwnerReference();
    or.setApiVersion(STREAMS_CRD_GROUP + '/' + STREAMS_CRD_VERSION);
    or.setKind("ProcessingElement");
    or.setName(pe.getMetadata().getName());
    or.setUid(pe.getMetadata().getUid());
    or.setController(true);
    or.setBlockOwnerDeletion(true);
    /*
     * Build the annotations.
     */
    var annotations = new HashMap<String, String>();
    annotations.put(STREAMS_CONTENT_ID_ANNOTATION_KEY, pe.getSpec().getContentId());
    /*
     * Whether the PE calls the REST APIs and the repository with TLS (it trusts the CA bundle):
     * after an upgrade that turned TLS on or off, the controller launches again the PEs whose pod
     * says otherwise (JobRecovery).
     */
    annotations.put(CommonEnvironment.TLS_STAMP_ANNOTATION, tlsStamp(spec));
    /*
     * The token the PE sends to the REST APIs: after an upgrade to job tokens, or when its job got
     * another token, the controller launches again the PEs whose pod says otherwise (JobRecovery).
     */
    annotations.put(JobTokens.STAMP_ANNOTATION, apiTokenStamp);
    /*
     * Whether the PE's connections to other PEs use TLS, and with which secret of its job: after
     * an upgrade that turned data-plane TLS on or off, or when its job got another secret, the
     * controller launches again the PEs whose pod says otherwise (JobRecovery).
     */
    annotations.put(DataPlaneTls.STAMP_ANNOTATION, dataTlsStamp);
    /*
     * Build the labels.
     */
    var labels = new HashMap<String, String>(pe.getMetadata().getLabels());
    labels.put(STREAMS_LAUNCH_COUNT_LABEL_KEY, Integer.toString(pe.getSpec().getLaunchCount()));
    /*
     * Build the pod metadata.
     */
    var meta = new ObjectMeta();
    meta.setName(name);
    meta.setNamespace(pe.getMetadata().getNamespace());
    meta.setOwnerReferences(Collections.singletonList(or));
    meta.setAnnotations(annotations);
    meta.setLabels(labels);
    /*
     * Build the pod.
     */
    var pod = new Pod();
    pod.setMetadata(meta);
    pod.setSpec(spec);
    /*
     * Create the pod.
     */
    client
        .pods()
        .inNamespace(pe.getMetadata().getNamespace())
        .resource(pod)
        .createOr(NonDeletingOperation::update);
    return name;
  }

  public void markFailedPodAsZombie(ProcessingElement pe, Pod pod) {
    /*
     * Update the labels.
     */
    var labels = new HashMap<String, String>(pod.getMetadata().getLabels());
    labels.put(STREAMS_SVC_LABEL_KEY, STREAMS_SVC_ZOMBIE_LABEL_VALUE);
    /*
     * Build the pod metadata.
     */
    var meta = new ObjectMeta();
    meta.setName(pod.getMetadata().getName());
    meta.setNamespace(pe.getMetadata().getNamespace());
    meta.setOwnerReferences(pod.getMetadata().getOwnerReferences());
    meta.setLabels(labels);
    meta.setAnnotations(pod.getMetadata().getAnnotations());
    /*
     * Build the pod.
     */
    var newPod = new Pod();
    newPod.setMetadata(meta);
    newPod.setSpec(pod.getSpec());
    /*
     * Create the pod.
     */
    client
        .pods()
        .inNamespace(pe.getMetadata().getNamespace())
        .resource(newPod)
        .createOr(NonDeletingOperation::update);
  }

  public void updatePodGenerationId(ProcessingElement pe, Pod pod) {
    /*
     * Update the labels.
     */
    var labels = new HashMap<String, String>(pod.getMetadata().getLabels());
    labels.put(
        STREAMS_GENERATION_LABEL_KEY,
        pe.getMetadata().getLabels().get(STREAMS_GENERATION_LABEL_KEY));
    /*
     * Build the pod metadata.
     */
    var meta = new ObjectMeta();
    meta.setName(pod.getMetadata().getName());
    meta.setNamespace(pe.getMetadata().getNamespace());
    meta.setOwnerReferences(pod.getMetadata().getOwnerReferences());
    meta.setLabels(labels);
    meta.setAnnotations(pod.getMetadata().getAnnotations());
    /*
     * Build the pod.
     */
    var newPod = new Pod();
    newPod.setMetadata(meta);
    newPod.setSpec(pod.getSpec());
    /*
     * Create the pod.
     */
    client
        .pods()
        .inNamespace(pe.getMetadata().getNamespace())
        .resource(newPod)
        .createOr(NonDeletingOperation::update);
  }

  /*
   * The pod of a PE that applied a live width change runs the PE's new content now
   * (LiveWidthChanges): its content annotation says so.
   */
  public void updatePodContentId(Pod pod, String contentId) {
    var annotations = new HashMap<String, String>(pod.getMetadata().getAnnotations());
    annotations.put(STREAMS_CONTENT_ID_ANNOTATION_KEY, contentId);
    client
        .pods()
        .inNamespace(pod.getMetadata().getNamespace())
        .withName(pod.getMetadata().getName())
        .edit(
            p -> {
              p.getMetadata().setAnnotations(annotations);
              return p;
            });
  }
}
