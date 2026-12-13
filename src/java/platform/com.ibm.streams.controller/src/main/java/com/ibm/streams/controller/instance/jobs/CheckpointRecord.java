/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance.jobs;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_API_VERSION;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_APP_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_APP_LABEL_VALUE;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_CHECKPOINT_DIRECTORY_ANNOTATION_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_CHECKPOINT_MOUNT_PATH;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_DOMAIN_ID;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_ID_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_NAME_ANNOTATION_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_UID_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_SVC_CHECKPOINT_CLEANUP_LABEL_VALUE;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_SVC_LABEL_KEY;

import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.crds.pes.ProcessingElementSpec;
import com.ibm.streams.controller.k8s.utils.SecurityContexts;
import com.ibm.streams.controller.utils.CommonEnvironment;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.api.model.LocalObjectReference;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.SecurityContextBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import lombok.Getter;

/*
 * The checkpoints of a job on a persistent volume claim, and what it takes to delete them once the
 * job is deleted: the job (name, UID, ID), the claim and its sub-path as the PEs mount it, and the
 * secret to pull the image with. It is kept in a config map (the record, see CheckpointCleanup),
 * whose name is also the name of the Kubernetes Job that deletes them.
 *
 * The directory is computed here, from the controller's namespace and the job's ID, never taken from
 * a string: <mount path>/kubernetes/<namespace>/<job ID>, where the PEs of the job checkpoint (see
 * PodSpecBuilder and the runtime's CheckpointNaming). Every part is checked, so that a record cannot
 * name the root of the store, or a directory outside the job's.
 */
public final class CheckpointRecord {

  /* Data keys of the record. */
  static final String JOB_KEY = "job";
  static final String UID_KEY = "uid";
  static final String ID_KEY = "id";
  static final String CLAIM_KEY = "claim";
  static final String SUB_PATH_KEY = "subPath";
  static final String IMAGE_PULL_SECRET_KEY = "imagePullSecret";
  static final String DIRECTORY_KEY = "directory";

  /* The cleanup Job: attempts, how long it may take, how long it stays once finished. */
  static final int BACKOFF_LIMIT = 3;
  static final long ACTIVE_DEADLINE_SECONDS = 600;
  static final int TTL_SECONDS_AFTER_FINISHED = 3600;
  static final String CONTAINER_NAME = "cleanup";
  static final String VOLUME_NAME = "checkpoint-volume";

  /*
   * The script of the cleanup Job: $1 is the directory. Any part of the path below the mount could
   * be a symbolic link (the PEs of every job of the namespace write there), so the script works in
   * the parent directory, after it checked that the parent resolves to itself (cd -P, pwd -P): no
   * part of it is a link, and from there on a link made elsewhere changes nothing. It refuses
   * (exit 2) otherwise. rm does not follow links, the last part's included (a link is deleted, not
   * what it points to), and the container sees only the claim and a read-only root.
   */
  static final String SCRIPT =
      String.join(
          "\n",
          "set -eu",
          "dir=$1",
          "parent=${dir%/*}",
          "name=${dir##*/}",
          "if ! cd -P -- \"$parent\" 2> /dev/null; then",
          "  echo \"$parent does not exist: no checkpoint to delete\"",
          "  exit 0",
          "fi",
          "real=$(pwd -P)",
          "if [ \"$real\" != \"$parent\" ]; then",
          "  echo \"refusing to delete $dir: $parent is $real (a symbolic link)\" >&2",
          "  exit 2",
          "fi",
          "if [ ! -e \"$name\" ] && [ ! -L \"$name\" ]; then",
          "  echo \"$dir does not exist: no checkpoint to delete\"",
          "  exit 0",
          "fi",
          "files=$(find \"./$name\" -type f | wc -l)",
          "rm -rf -- \"./$name\"",
          "if [ -e \"$name\" ] || [ -L \"$name\" ]; then",
          "  echo \"cannot delete $dir\" >&2",
          "  exit 1",
          "fi",
          "echo \"deleted $dir ($files files)\"",
          "");

  /* Kubernetes names: a DNS-1123 label (namespaces) and subdomain (jobs, claims). */
  private static final Pattern DNS_LABEL = Pattern.compile("[a-z0-9]([-a-z0-9]*[a-z0-9])?");
  private static final Pattern DNS_SUBDOMAIN =
      Pattern.compile("[a-z0-9]([-a-z0-9]*[a-z0-9])?(\\.[a-z0-9]([-a-z0-9]*[a-z0-9])?)*");
  private static final Pattern UID = Pattern.compile("[0-9a-zA-Z][-0-9a-zA-Z]{7,63}");
  private static final Pattern DIGITS = Pattern.compile("[0-9]{1,20}");
  /* The name of a Job: at most 63 characters (its pods carry it in a label). */
  private static final int MAX_NAME_LENGTH = 63;
  private static final String NAME_INFIX = "-checkpoints-";
  private static final int UID_PREFIX_LENGTH = 8;

  @Getter private final String namespace;
  @Getter private final String jobName;
  @Getter private final String jobUid;
  @Getter private final BigInteger jobId;
  @Getter private final String claim;
  @Getter private final String subPath;
  @Getter private final String imagePullSecret;
  @Getter private final String name;
  @Getter private final String directory;

  CheckpointRecord(
      String namespace,
      String jobName,
      String jobUid,
      BigInteger jobId,
      String claim,
      String subPath,
      String imagePullSecret) {
    this.namespace = namespace;
    this.jobName = checkName("job name", jobName);
    this.jobUid = check("job UID", jobUid, UID);
    this.jobId = jobId;
    this.claim = checkName("claim", claim);
    this.subPath = checkSubPath(subPath);
    this.imagePullSecret =
        imagePullSecret == null || imagePullSecret.isEmpty() ? null : imagePullSecret;
    this.directory = directory(namespace, jobId);
    this.name = name(jobName, jobUid);
  }

  /*
   * The record of a job whose PEs checkpoint to a persistent volume claim
   * (spec.processingElement.checkpointDataStore.fileSystem.volumeClaim) and that has an ID; empty
   * for any other job. Throws IllegalArgumentException if the job's names cannot be those of a
   * cleanup (a sub-path with "..", say: the PEs could not mount it either).
   */
  public static Optional<CheckpointRecord> of(Job job, String namespace) {
    var id = job.getSpec().getId();
    var claim = getClaim(job);
    if (id == null || claim.isEmpty()) {
      return Optional.empty();
    }
    var pe = job.getSpec().getProcessingElement();
    var secret =
        Optional.ofNullable(pe)
            .map(ProcessingElementSpec::getImagePullSecret)
            .orElse(job.getSpec().getImagePullSecret());
    return Optional.of(
        new CheckpointRecord(
            namespace,
            job.getMetadata().getName(),
            job.getMetadata().getUid(),
            id,
            claim.get(),
            pe.getCheckpointDataStore().getFileSystem().getVolumeClaim().getSubPath(),
            secret));
  }

  /*
   * The claim the PEs of the job checkpoint to, as PodSpecBuilder mounts it.
   */
  static Optional<String> getClaim(Job job) {
    return Optional.ofNullable(job.getSpec().getProcessingElement())
        .map(ProcessingElementSpec::getCheckpointDataStore)
        .map(s -> s.getFileSystem())
        .map(f -> f.getVolumeClaim())
        .map(c -> c.getName())
        .filter(n -> !n.isEmpty());
  }

  /*
   * A record read back from its config map. Its directory is computed again from the namespace of
   * the controller and the job ID, which must be a number. Throws IllegalArgumentException.
   */
  public static CheckpointRecord fromConfigMap(ConfigMap cm, String namespace) {
    var data = Optional.ofNullable(cm.getData()).orElse(Map.of());
    var id = check("job ID", data.get(ID_KEY), DIGITS);
    var record =
        new CheckpointRecord(
            namespace,
            data.get(JOB_KEY),
            data.get(UID_KEY),
            new BigInteger(id),
            data.get(CLAIM_KEY),
            data.get(SUB_PATH_KEY),
            data.get(IMAGE_PULL_SECRET_KEY));
    if (!record.getName().equals(cm.getMetadata().getName())) {
      throw new IllegalArgumentException(
          "the record "
              + cm.getMetadata().getName()
              + " should be named "
              + record.getName()
              + " for its job");
    }
    return record;
  }

  /*
   * <mount path>/kubernetes/<namespace>/<job ID>: the directory of the job's checkpoints in the
   * store, as the PEs see it. Never the root of the store, nor anything outside it.
   */
  public static String directory(String namespace, BigInteger jobId) {
    check("namespace", namespace, DNS_LABEL);
    if (namespace.length() > MAX_NAME_LENGTH) {
      throw new IllegalArgumentException("invalid namespace: " + namespace);
    }
    if (jobId == null || jobId.signum() < 0) {
      throw new IllegalArgumentException("invalid job ID: " + jobId);
    }
    var components = List.of(STREAMS_DOMAIN_ID, namespace, jobId.toString());
    for (var c : components) {
      if (c.isEmpty() || c.equals(".") || c.equals("..") || c.contains("/") || c.contains("\0")) {
        throw new IllegalArgumentException("invalid checkpoint path component: " + c);
      }
    }
    var result = STREAMS_CHECKPOINT_MOUNT_PATH + "/" + String.join("/", components);
    var path = Path.of(result);
    var root = Path.of(STREAMS_CHECKPOINT_MOUNT_PATH);
    if (!path.normalize().toString().equals(result)
        || !path.startsWith(root)
        || path.getNameCount() != root.getNameCount() + components.size()) {
      throw new IllegalArgumentException("invalid checkpoint directory: " + result);
    }
    return result;
  }

  /*
   * <job>-checkpoints-<the first 8 characters of its UID>: one per job, whatever its name, and a
   * valid Job name (63 characters at most, a DNS label).
   */
  static String name(String jobName, String jobUid) {
    var suffix = NAME_INFIX + jobUid.substring(0, UID_PREFIX_LENGTH).toLowerCase();
    var prefix = jobName.toLowerCase().replaceAll("[^a-z0-9-]", "-");
    if (prefix.length() > MAX_NAME_LENGTH - suffix.length()) {
      prefix = prefix.substring(0, MAX_NAME_LENGTH - suffix.length());
    }
    prefix = prefix.replaceAll("^-+|-+$", "");
    if (prefix.isEmpty()) {
      prefix = "job";
    }
    return prefix + suffix;
  }

  private static String check(String what, String value, Pattern pattern) {
    if (value == null || !pattern.matcher(value).matches()) {
      throw new IllegalArgumentException("invalid " + what + ": " + value);
    }
    return value;
  }

  /*
   * A Kubernetes name (a DNS-1123 subdomain): those of jobs and claims.
   */
  private static String checkName(String what, String name) {
    check(what, name, DNS_SUBDOMAIN);
    if (name.length() > 253) {
      throw new IllegalArgumentException("invalid " + what + ": " + name);
    }
    return name;
  }

  /*
   * As Kubernetes checks the sub-path of a volume mount: relative, without "..". Empty: none.
   */
  static String checkSubPath(String subPath) {
    if (subPath == null || subPath.isEmpty()) {
      return null;
    }
    if (subPath.startsWith("/") || subPath.contains("\0") || subPath.contains("\\")) {
      throw new IllegalArgumentException("invalid sub-path: " + subPath);
    }
    for (var c : subPath.split("/")) {
      if (c.equals("..")) {
        throw new IllegalArgumentException("invalid sub-path: " + subPath);
      }
    }
    return subPath;
  }

  private Map<String, String> labels() {
    var labels = new LinkedHashMap<String, String>();
    labels.put(STREAMS_APP_LABEL_KEY, STREAMS_APP_LABEL_VALUE);
    labels.put(STREAMS_SVC_LABEL_KEY, STREAMS_SVC_CHECKPOINT_CLEANUP_LABEL_VALUE);
    labels.put(STREAMS_JOB_ID_LABEL_KEY, jobId.toString());
    labels.put(STREAMS_JOB_UID_LABEL_KEY, jobUid);
    return labels;
  }

  private Map<String, String> annotations() {
    var annotations = new LinkedHashMap<String, String>();
    annotations.put(STREAMS_JOB_NAME_ANNOTATION_KEY, jobName);
    annotations.put(STREAMS_CHECKPOINT_DIRECTORY_ANNOTATION_KEY, directory);
    return annotations;
  }

  /*
   * A description for logs and events: "/checkpoint/kubernetes/<ns>/<id> on the claim <claim>".
   */
  public String describe() {
    return directory
        + " on the claim "
        + claim
        + (subPath == null ? "" : " (sub-path " + subPath + ")");
  }

  public ConfigMap toConfigMap() {
    var data = new LinkedHashMap<String, String>();
    data.put(JOB_KEY, jobName);
    data.put(UID_KEY, jobUid);
    data.put(ID_KEY, jobId.toString());
    data.put(CLAIM_KEY, claim);
    if (subPath != null) {
      data.put(SUB_PATH_KEY, subPath);
    }
    if (imagePullSecret != null) {
      data.put(IMAGE_PULL_SECRET_KEY, imagePullSecret);
    }
    data.put(DIRECTORY_KEY, directory);
    return new ConfigMapBuilder()
        .withNewMetadata()
        .withName(name)
        .withNamespace(namespace)
        .withLabels(labels())
        .withAnnotations(annotations())
        .endMetadata()
        .withData(data)
        .build();
  }

  /*
   * The reference to the (deleted) job for events: kubectl get events
   * --field-selector involvedObject.name=<job> shows them with the job's own.
   */
  public Job toJobReference() {
    var job = new Job();
    job.setApiVersion(STREAMS_API_VERSION);
    job.setKind("Job");
    var meta = new ObjectMeta();
    meta.setName(jobName);
    meta.setNamespace(namespace);
    meta.setUid(jobUid);
    job.setMetadata(meta);
    return job;
  }

  /*
   * The Kubernetes Job that deletes the checkpoints: one pod of the runtime image with the pod
   * security of the PEs (restricted), a read-only root file system and no service account token,
   * which mounts the claim as the PEs do and deletes the job's directory. A pod that fails is
   * replaced BACKOFF_LIMIT times; the Job fails after ACTIVE_DEADLINE_SECONDS (a claim that cannot
   * be mounted) and is deleted TTL_SECONDS_AFTER_FINISHED after it finished.
   */
  public io.fabric8.kubernetes.api.model.batch.v1.Job toJob(CommonEnvironment env) {
    var podLabels = new LinkedHashMap<String, String>();
    podLabels.put(STREAMS_APP_LABEL_KEY, STREAMS_APP_LABEL_VALUE);
    podLabels.put(STREAMS_SVC_LABEL_KEY, STREAMS_SVC_CHECKPOINT_CLEANUP_LABEL_VALUE);
    var container =
        new io.fabric8.kubernetes.api.model.ContainerBuilder()
            .withName(CONTAINER_NAME)
            .withImage(env.getRuntimeImage(env.getBuildType()))
            .withImagePullPolicy(env.getImagePullPolicy())
            .withCommand("/bin/sh", "-c", SCRIPT, "streams-checkpoint-cleanup", directory)
            .withSecurityContext(
                new SecurityContextBuilder(SecurityContexts.container())
                    .withReadOnlyRootFilesystem(true)
                    .build())
            .withNewResources()
            .addToRequests("cpu", new Quantity("10m"))
            .addToRequests("memory", new Quantity("32Mi"))
            .addToLimits("memory", new Quantity("64Mi"))
            .endResources()
            .addNewVolumeMount()
            .withName(VOLUME_NAME)
            .withMountPath(STREAMS_CHECKPOINT_MOUNT_PATH)
            .withSubPath(subPath)
            .endVolumeMount()
            .build();
    List<LocalObjectReference> pullSecrets = new ArrayList<>();
    if (imagePullSecret != null) {
      pullSecrets.add(new LocalObjectReference(imagePullSecret));
    }
    return new JobBuilder()
        .withNewMetadata()
        .withName(name)
        .withNamespace(namespace)
        .withLabels(labels())
        .withAnnotations(annotations())
        .endMetadata()
        .withNewSpec()
        .withBackoffLimit(BACKOFF_LIMIT)
        .withActiveDeadlineSeconds(ACTIVE_DEADLINE_SECONDS)
        .withTtlSecondsAfterFinished(TTL_SECONDS_AFTER_FINISHED)
        .withNewTemplate()
        .withNewMetadata()
        .withLabels(podLabels)
        .endMetadata()
        .withNewSpec()
        .withRestartPolicy("Never")
        .withAutomountServiceAccountToken(false)
        .withEnableServiceLinks(false)
        .withSecurityContext(SecurityContexts.pod(false))
        .withImagePullSecrets(pullSecrets)
        .withContainers(container)
        .addNewVolume()
        .withName(VOLUME_NAME)
        .withNewPersistentVolumeClaim(claim, false)
        .endVolume()
        .endSpec()
        .endTemplate()
        .endSpec()
        .build();
  }
}
