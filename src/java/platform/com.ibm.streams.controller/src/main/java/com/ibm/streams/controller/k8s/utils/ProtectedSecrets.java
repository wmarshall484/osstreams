/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.k8s.utils;

import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.utils.CommonEnvironment;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The secrets of the installation, which no job may name: the controller mounts the secrets of a
 * job's {@code spec.processingElement.appPropertiesSecret} and {@code restrictedPropertiesSecret}
 * into its PEs, whose application code reads them, and reads the one of {@code spec.bundle.secret}
 * to send its credentials to the job's URL. A job that named the bundle repository's password, the
 * REST API's token, a TLS secret or the CA's would hand them to its code or to any server.
 *
 * <p>They are those the controller's settings name ({@link CommonEnvironment#getProtectedSecrets}),
 * any secret with the chart's label {@link #PART_OF_LABEL}={@link #PART_OF_VALUE} (the chart's own,
 * cert-manager's secrets of the chart's certificates, the jobs' tokens), and the secrets of the
 * {@link #PROTECTED_TYPES}: Helm's release secrets hold the rendered chart, the keys it generated
 * included, service account tokens are credentials to the cluster, a job that named another job's
 * token (JobTokens) would act for that job, and one that named another job's data-plane TLS secret
 * (DataPlaneTls) would have its key, or the CA's.
 */
public final class ProtectedSecrets {

  public static final String PART_OF_LABEL = "app.kubernetes.io/part-of";
  public static final String PART_OF_VALUE = "osstreams";

  /** The types of secrets no job may name, whatever their name and labels. */
  public static final java.util.Set<String> PROTECTED_TYPES =
      java.util.Set.of(
          "helm.sh/release.v1",
          "kubernetes.io/service-account-token",
          com.ibm.streams.controller.instance.jobs.JobTokens.SECRET_TYPE,
          com.ibm.streams.controller.tls.DataPlaneTls.SECRET_TYPE,
          com.ibm.streams.controller.tls.DataPlaneTls.CA_SECRET_TYPE);

  private ProtectedSecrets() {}

  /** The secrets the job names, by the field that names them. */
  public static Map<String, String> named(Job job) {
    var result = new LinkedHashMap<String, String>();
    var spec = job.getSpec();
    if (spec == null) {
      return result;
    }
    if (spec.getBundle() != null) {
      put(result, "spec.bundle.secret", spec.getBundle().getSecret());
    }
    var pe = spec.getProcessingElement();
    if (pe != null) {
      put(result, "spec.processingElement.appPropertiesSecret", pe.getAppPropertiesSecret());
      put(
          result,
          "spec.processingElement.restrictedPropertiesSecret",
          pe.getRestrictedPropertiesSecret());
    }
    return result;
  }

  private static void put(Map<String, String> map, String field, String secret) {
    if (secret != null && !secret.isBlank()) {
      map.put(field, secret.trim());
    }
  }

  /**
   * Why the secret may not be named by a job, if it may not: it is one of the names, or it has the
   * chart's label or one of the {@link #PROTECTED_TYPES} (read with the client, if there is one).
   */
  public static Optional<String> refusal(
      KubernetesClient client, String namespace, java.util.Set<String> names, String secret) {
    if (names.contains(secret)) {
      return Optional.of("it is a secret of the installation");
    }
    /*
     * By its name alone, whether it exists or not: a name of the form of the jobs' tokens
     * (<name>-api-token-<10 letters and digits>); a PE whose volume waits for a missing secret of
     * that form would mount a job's token if the controller ever gave it that name. Other names
     * with "-api-token-" in them (github-api-token-ro) are the users'.
     */
    if (com.ibm.streams.controller.instance.jobs.JobTokens.isTokenSecretName(secret)) {
      return Optional.of(
          "it is named as the token of a job (<name>-api-token-<10 letters and digits>)");
    }
    /* The same for the jobs' data-plane TLS secrets, which hold a job's key. */
    if (com.ibm.streams.controller.tls.DataPlaneTls.isSecretName(secret)) {
      return Optional.of(
          "it is named as the data-plane TLS secret of a job (<name>-data-tls-<10 letters and"
              + " digits>)");
    }
    if (client != null) {
      var found = client.secrets().inNamespace(namespace).withName(secret).get();
      if (found == null) {
        return Optional.empty();
      }
      var labels = found.getMetadata().getLabels();
      if (labels != null && PART_OF_VALUE.equals(labels.get(PART_OF_LABEL))) {
        return Optional.of("it has the label " + PART_OF_LABEL + "=" + PART_OF_VALUE);
      }
      if (found.getType() != null && PROTECTED_TYPES.contains(found.getType())) {
        return Optional.of("it is of the type " + found.getType());
      }
    }
    return Optional.empty();
  }

  /**
   * Refuses a job that names a secret of the installation ({@link
   * CommonEnvironment#secretRefusal}).
   *
   * @throws IllegalArgumentException that names the field and the secret
   */
  public static void check(Job job, CommonEnvironment env) {
    var namespace = job.getMetadata().getNamespace();
    for (var e : named(job).entrySet()) {
      var why = env.secretRefusal(namespace, e.getValue());
      if (why.isPresent()) {
        throw new IllegalArgumentException(
            e.getKey()
                + " names the secret "
                + e.getValue()
                + ", which a job may not use: "
                + why.get()
                + " (the bundle repository's password, a token of the REST API, a TLS key)");
      }
    }
  }
}
