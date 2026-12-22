/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance.jobs;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_APP_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_APP_LABEL_VALUE;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_SVC_JOB_IDS_LABEL_VALUE;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_SVC_LABEL_KEY;
import static java.net.HttpURLConnection.HTTP_CONFLICT;

import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import java.math.BigInteger;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/*
 * The job IDs of the namespace never go back: the lowest ID a new job may get is kept in a config
 * map of the controller (NAME, labels app=streams, svc=job-ids), written before a job gets its ID.
 * Without it, a controller that started with no job gave IDs from 0 again, and a new job shared the
 * checkpoint directory (<domain>/<instance>/<job ID>) of a deleted job whose checkpoints were still
 * there: a cleanup that failed, a host path or Redis store. With none yet (an upgrade), the first
 * ID is past those of the jobs and of the checkpoint records (JobController).
 *
 * The job config map of a job is named after the job: a job may not be named NAME (JobLauncher).
 */
public class JobIds {

  private static final Logger LOGGER = LoggerFactory.getLogger(JobIds.class);

  public static final String NAME = "streams-job-ids";
  static final String NEXT_KEY = "next";
  private static final Pattern DIGITS = Pattern.compile("[0-9]{1,20}");

  private final KubernetesClient client;
  private final String ns;
  /* The lowest ID a new job may get, as written in the config map (0: none yet). */
  private BigInteger next;
  /* The resource version of the config map, null if there is none. */
  private String resourceVersion;
  /* False if NAME is taken by a config map that is not ours: the IDs are kept in memory only. */
  private boolean usable;
  private boolean loaded;

  public JobIds(KubernetesClient client, String ns) {
    this.client = client;
    this.ns = ns;
    this.next = BigInteger.ZERO;
    this.usable = true;
  }

  private static boolean isOurs(ConfigMap cm) {
    var labels = cm.getMetadata().getLabels();
    return labels != null
        && STREAMS_APP_LABEL_VALUE.equals(labels.get(STREAMS_APP_LABEL_KEY))
        && STREAMS_SVC_JOB_IDS_LABEL_VALUE.equals(labels.get(STREAMS_SVC_LABEL_KEY));
  }

  private void read(ConfigMap cm) {
    if (cm == null) {
      next = BigInteger.ZERO;
      resourceVersion = null;
      return;
    }
    if (!isOurs(cm)) {
      if (usable) {
        LOGGER.error(
            "The config map {} is not the controller's (labels {}={}, {}={}): job IDs are not"
                + " kept across restarts of the controller; delete or rename it",
            NAME,
            STREAMS_APP_LABEL_KEY,
            STREAMS_APP_LABEL_VALUE,
            STREAMS_SVC_LABEL_KEY,
            STREAMS_SVC_JOB_IDS_LABEL_VALUE);
      }
      usable = false;
      return;
    }
    usable = true;
    var value = cm.getData() == null ? null : cm.getData().get(NEXT_KEY);
    if (value == null || !DIGITS.matcher(value).matches()) {
      LOGGER.error("The config map {} has no valid next job ID: {}", NAME, value);
      value = "0";
    }
    next = next.max(new BigInteger(value));
    resourceVersion = cm.getMetadata().getResourceVersion();
  }

  /*
   * Read the next job ID. Throws KubernetesClientException if the API server cannot tell.
   */
  public synchronized void load() {
    read(client.configMaps().inNamespace(ns).withName(NAME).get());
    loaded = true;
    LOGGER.info("The next job ID is at least {} ({})", next, NAME);
  }

  /*
   * The ID of a new job: at least floor and past every ID given before, written to the API server
   * (next = ID + 1) before it is returned. Throws KubernetesClientException if it cannot be written:
   * the job then gets no ID.
   */
  public synchronized BigInteger reserve(BigInteger floor) {
    if (!loaded) {
      load();
    }
    var id = next.max(floor);
    var value = id.add(BigInteger.ONE);
    if (!usable) {
      next = value;
      return id;
    }
    for (int attempt = 0; ; attempt++) {
      var cm =
          new ConfigMapBuilder()
              .withNewMetadata()
              .withName(NAME)
              .withNamespace(ns)
              .withResourceVersion(resourceVersion)
              .withLabels(
                  Map.of(
                      STREAMS_APP_LABEL_KEY,
                      STREAMS_APP_LABEL_VALUE,
                      STREAMS_SVC_LABEL_KEY,
                      STREAMS_SVC_JOB_IDS_LABEL_VALUE))
              .endMetadata()
              .withData(Map.of(NEXT_KEY, value.toString()))
              .build();
      try {
        var resource = client.configMaps().inNamespace(ns).resource(cm);
        var written = resourceVersion == null ? resource.create() : resource.update();
        resourceVersion = written.getMetadata().getResourceVersion();
        next = value;
        return id;
      } catch (KubernetesClientException e) {
        if (e.getCode() != HTTP_CONFLICT || attempt > 0) {
          throw e;
        }
        /*
         * Changed or created since it was read (by hand, or a previous controller): read it again.
         */
        read(client.configMaps().inNamespace(ns).withName(NAME).get());
        id = next.max(floor);
        value = id.add(BigInteger.ONE);
        if (!usable) {
          next = value;
          return id;
        }
      }
    }
  }

  /*
   * The lowest ID a new job may get, as far as this controller knows.
   */
  public synchronized BigInteger getNext() {
    return next;
  }
}
