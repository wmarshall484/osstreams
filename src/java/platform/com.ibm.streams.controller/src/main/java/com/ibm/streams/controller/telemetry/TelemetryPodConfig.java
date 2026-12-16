/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.telemetry;

import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.EnvVarBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Volume;
import io.fabric8.kubernetes.api.model.VolumeBuilder;
import io.fabric8.kubernetes.api.model.VolumeMount;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/*
 * The telemetry settings of the controller that its consistent region operators get, read from
 * the controller's own pod:
 *
 *  - the variables of its container named OTEL_* and STREAMS_TELEMETRY* (the endpoint, the
 *    protocol, the headers, the CA, the sampler...) as the pod spec has them: a variable from a
 *    secret or a config map stays a reference, never a value;
 *  - the variables their values refer to ($(NAME)), only if they come from a field of the pod
 *    (metadata.name, metadata.namespace, metadata.uid, spec.nodeName, status.hostIP, status.podIP
 *    and their lists) or from a secret: nothing else of the controller's environment;
 *  - its volumes named telemetry-* with their mounts (the collector's CA, a client certificate).
 *
 * Refused (and left out): a reference to a protected secret of the installation (the repository's
 * password, the API's token, the TLS secrets...), a resource field of the controller's container, a
 * variable that refers to one left out or to one the controller's container does not have (it
 * would take the operator's value). The operator's own variables win: a forwarded variable of one
 * of their names is left out, and so is one that refers to it.
 *
 * The references to secrets and config maps, in variables and volumes, are optional in the
 * operators' pods: an operator still starts after the secret or config map is deleted (telemetry
 * turned off, say), until the controller replaces its deployment (DeploymentFactory.mismatch
 * compares the stamp of these settings).
 *
 * Each operator gets its own OTEL_SERVICE_NAME and OTEL_RESOURCE_ATTRIBUTES: the operators'
 * service, its pod (downward API), its job; the controller's STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES
 * (the chart's telemetry.resourceAttributes) follow.
 */
public final class TelemetryPodConfig {

  public static final String VOLUME_PREFIX = "telemetry-";
  public static final String RESOURCE_ATTRIBUTES_ENV = "STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES";
  /* The stamp of no settings. */
  public static final String OFF = "off";
  private static final Set<String> PER_COMPONENT =
      Set.of("OTEL_SERVICE_NAME", "OTEL_RESOURCE_ATTRIBUTES");
  private static final Set<String> FIELDS =
      Set.of(
          "metadata.name",
          "metadata.namespace",
          "metadata.uid",
          "spec.nodeName",
          "status.hostIP",
          "status.hostIPs",
          "status.podIP",
          "status.podIPs");
  private static final Pattern REFERENCE = Pattern.compile("\\$\\(([A-Za-z_][A-Za-z0-9_]*)\\)");
  private static final String POD_NAME_ENV = "STREAMS_TELEMETRY_POD_NAME";
  private static final String POD_UID_ENV = "STREAMS_TELEMETRY_POD_UID";
  private static final String NODE_NAME_ENV = "STREAMS_TELEMETRY_NODE_NAME";
  private static final Set<String> OWN =
      Set.of(
          POD_NAME_ENV,
          POD_UID_ENV,
          NODE_NAME_ENV,
          "OTEL_SERVICE_NAME",
          "OTEL_RESOURCE_ATTRIBUTES");

  private final List<EnvVar> env;
  private final List<Volume> volumes;
  private final List<VolumeMount> mounts;
  private final List<String> refused;
  private final boolean hasResourceAttributes;
  private final String stamp;

  private TelemetryPodConfig(
      List<EnvVar> env, List<Volume> volumes, List<VolumeMount> mounts, List<String> refused) {
    this.env = Collections.unmodifiableList(env);
    this.volumes = Collections.unmodifiableList(volumes);
    this.mounts = Collections.unmodifiableList(mounts);
    this.refused = Collections.unmodifiableList(refused);
    this.hasResourceAttributes =
        env.stream().anyMatch(e -> RESOURCE_ATTRIBUTES_ENV.equals(e.getName()));
    this.stamp = env.isEmpty() ? OFF : digest(env, volumes, mounts);
  }

  /* No telemetry: the operators get nothing, and run without. */
  public static TelemetryPodConfig none() {
    return new TelemetryPodConfig(List.of(), List.of(), List.of(), List.of());
  }

  public boolean isEmpty() {
    return env.isEmpty();
  }

  private static boolean forwarded(String name) {
    return (name.startsWith("OTEL_") || name.startsWith("STREAMS_TELEMETRY"))
        && !PER_COMPONENT.contains(name);
  }

  private static Set<String> references(EnvVar e) {
    var refs = new HashSet<String>();
    if (e.getValue() != null) {
      var m = REFERENCE.matcher(e.getValue());
      while (m.find()) {
        refs.add(m.group(1));
      }
    }
    return refs;
  }

  /* Why a variable may not reach the operators, if it may not. */
  private static String refusal(EnvVar e, boolean referenced, Predicate<String> protectedSecret) {
    var from = e.getValueFrom();
    if (from == null) {
      return referenced ? "not a field of the pod or a secret" : null;
    }
    if (from.getResourceFieldRef() != null) {
      return "a resource field of the controller's container";
    }
    if (from.getSecretKeyRef() != null) {
      return protectedSecret.test(from.getSecretKeyRef().getName())
          ? "a protected secret of the installation"
          : null;
    }
    if (from.getFieldRef() != null) {
      return FIELDS.contains(from.getFieldRef().getFieldPath())
          ? null
          : "the field " + from.getFieldRef().getFieldPath();
    }
    if (from.getConfigMapKeyRef() != null) {
      return referenced ? "not a field of the pod or a secret" : null;
    }
    return "an unknown source";
  }

  /* The settings of the container `container` of the controller's pod. */
  public static TelemetryPodConfig of(Pod pod, String container) {
    return of(pod, container, s -> false);
  }

  /*
   * The settings of the container `container` of the controller's pod; protectedSecret: the
   * secrets the operators may not refer to.
   */
  public static TelemetryPodConfig of(
      Pod pod, String container, Predicate<String> protectedSecret) {
    var spec = pod == null ? null : pod.getSpec();
    if (spec == null || spec.getContainers() == null) {
      return none();
    }
    var c = spec.getContainers().stream().filter(x -> container.equals(x.getName())).findFirst();
    if (c.isEmpty() || c.get().getEnv() == null) {
      return none();
    }
    var all = new LinkedHashMap<String, EnvVar>();
    c.get().getEnv().forEach(e -> all.put(e.getName(), e));
    /*
     * The variables forwarded, and those they refer to that may be; then, until nothing changes,
     * leave out those that refer to a variable left out (which Kubernetes would expand from the
     * operator's own environment, or not at all).
     */
    var refused = new ArrayList<String>();
    var kept = new HashSet<String>();
    var pending = new ArrayList<String>();
    for (var e : all.values()) {
      if (!forwarded(e.getName())) {
        continue;
      }
      var why = refusal(e, false, protectedSecret);
      if (why == null) {
        pending.add(e.getName());
      } else {
        refused.add(e.getName() + " (" + why + ")");
      }
    }
    var seen = new HashSet<String>();
    while (!pending.isEmpty()) {
      var name = pending.remove(pending.size() - 1);
      if (!seen.add(name)) {
        continue;
      }
      kept.add(name);
      for (var ref : references(all.get(name))) {
        if (!all.containsKey(ref) || kept.contains(ref) || forwarded(ref)) {
          continue;
        }
        var why = refusal(all.get(ref), true, protectedSecret);
        if (why == null) {
          pending.add(ref);
        } else if (seen.add(ref)) {
          refused.add(ref + " (" + why + ")");
        }
      }
    }
    boolean changed = true;
    while (changed) {
      changed = false;
      for (var name : new ArrayList<>(kept)) {
        for (var ref : references(all.get(name))) {
          if (!kept.contains(ref)) {
            kept.remove(name);
            refused.add(
                name
                    + " (it refers to "
                    + ref
                    + (all.containsKey(ref)
                        ? ", left out)"
                        : ", which the controller's container does not have)"));
            changed = true;
            break;
          }
        }
      }
    }
    if (kept.stream().noneMatch(TelemetryPodConfig::forwarded)) {
      return new TelemetryPodConfig(List.of(), List.of(), List.of(), refused);
    }
    var env =
        all.values().stream()
            .filter(e -> kept.contains(e.getName()))
            .map(TelemetryPodConfig::optional)
            .collect(Collectors.toCollection(ArrayList::new));
    var volumes = new ArrayList<Volume>();
    if (spec.getVolumes() != null) {
      spec.getVolumes().stream()
          .filter(v -> v.getName() != null && v.getName().startsWith(VOLUME_PREFIX))
          .filter(
              v -> {
                var secret = v.getSecret() == null ? null : v.getSecret().getSecretName();
                if (secret != null && protectedSecret.test(secret)) {
                  refused.add(
                      "volume " + v.getName() + " (a protected secret of the installation)");
                  return false;
                }
                return true;
              })
          .map(TelemetryPodConfig::optional)
          .forEach(volumes::add);
    }
    var names = volumes.stream().map(Volume::getName).collect(Collectors.toSet());
    var mounts = new ArrayList<VolumeMount>();
    if (c.get().getVolumeMounts() != null) {
      c.get().getVolumeMounts().stream()
          .filter(m -> names.contains(m.getName()))
          .forEach(mounts::add);
    }
    return new TelemetryPodConfig(env, volumes, mounts, refused);
  }

  /* A copy whose reference to a secret or a config map is optional. */
  private static EnvVar optional(EnvVar e) {
    var copy = new EnvVarBuilder(e).build();
    var from = copy.getValueFrom();
    if (from != null && from.getSecretKeyRef() != null) {
      from.getSecretKeyRef().setOptional(true);
    }
    if (from != null && from.getConfigMapKeyRef() != null) {
      from.getConfigMapKeyRef().setOptional(true);
    }
    return copy;
  }

  private static Volume optional(Volume v) {
    var copy = new VolumeBuilder(v).build();
    if (copy.getSecret() != null) {
      copy.getSecret().setOptional(true);
    }
    if (copy.getConfigMap() != null) {
      copy.getConfigMap().setOptional(true);
    }
    return copy;
  }

  /* The settings in short: what they are, not their values (some name secrets). */
  private static String digest(
      Collection<EnvVar> env, Collection<Volume> volumes, Collection<VolumeMount> mounts) {
    var text = new StringBuilder();
    for (var e : env) {
      text.append("env ").append(e.getName()).append('=');
      var from = e.getValueFrom();
      if (from == null) {
        text.append(e.getValue());
      } else if (from.getSecretKeyRef() != null) {
        text.append("secret:")
            .append(from.getSecretKeyRef().getName())
            .append('/')
            .append(from.getSecretKeyRef().getKey());
      } else if (from.getConfigMapKeyRef() != null) {
        text.append("configMap:")
            .append(from.getConfigMapKeyRef().getName())
            .append('/')
            .append(from.getConfigMapKeyRef().getKey());
      } else if (from.getFieldRef() != null) {
        text.append("field:").append(from.getFieldRef().getFieldPath());
      }
      text.append('\n');
    }
    for (var v : volumes) {
      text.append("volume ").append(v.getName()).append('=');
      if (v.getSecret() != null) {
        text.append("secret:").append(v.getSecret().getSecretName()).append(':');
        items(text, v.getSecret().getItems());
      } else if (v.getConfigMap() != null) {
        text.append("configMap:").append(v.getConfigMap().getName()).append(':');
        items(text, v.getConfigMap().getItems());
      }
      text.append('\n');
    }
    for (var m : mounts) {
      text.append("mount ").append(m.getName()).append('=').append(m.getMountPath()).append('\n');
    }
    try {
      var hash =
          MessageDigest.getInstance("SHA-256")
              .digest(text.toString().getBytes(StandardCharsets.UTF_8));
      var hex = new StringBuilder();
      for (int i = 0; i < 8; i++) {
        hex.append(String.format("%02x", hash[i]));
      }
      return hex.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void items(
      StringBuilder text, List<io.fabric8.kubernetes.api.model.KeyToPath> items) {
    if (items == null) {
      return;
    }
    var sorted = new TreeMap<String, String>();
    items.forEach(i -> sorted.put(i.getKey(), i.getPath()));
    text.append(sorted);
  }

  private static EnvVar field(String name, String path) {
    return new EnvVarBuilder()
        .withName(name)
        .withNewValueFrom()
        .withNewFieldRef()
        .withFieldPath(path)
        .endFieldRef()
        .endValueFrom()
        .build();
  }

  /*
   * The environment of a consistent region operator: the controller's telemetry, its service, its
   * resource (its pod; its job's name and UID: the operator knows no job ID). Empty without
   * telemetry. taken: the names of the operator's own variables, which a forwarded one may not
   * have.
   */
  public List<EnvVar> operatorEnv(
      String namespace,
      String deployment,
      String container,
      String jobName,
      String jobUid,
      Set<String> taken) {
    if (isEmpty()) {
      return List.of();
    }
    /*
     * Left out: a variable of a name the operator has (its own wins), and one that refers to such a
     * variable, which Kubernetes would expand to the operator's value.
     */
    var skipped = new HashSet<String>();
    boolean changed = true;
    while (changed) {
      changed = false;
      for (var e : env) {
        var name = e.getName();
        if (skipped.contains(name)) {
          continue;
        }
        if (taken.contains(name)
            || OWN.contains(name)
            || references(e).stream()
                .anyMatch(r -> skipped.contains(r) || taken.contains(r) || OWN.contains(r))) {
          skipped.add(name);
          changed = true;
        }
      }
    }
    var result = new ArrayList<EnvVar>();
    for (var e : env) {
      if (!skipped.contains(e.getName())) {
        result.add(e);
      }
    }
    result.add(field(POD_NAME_ENV, "metadata.name"));
    result.add(field(POD_UID_ENV, "metadata.uid"));
    result.add(field(NODE_NAME_ENV, "spec.nodeName"));
    result.add(new EnvVar("OTEL_SERVICE_NAME", Telemetry.OPERATOR_SERVICE, null));
    var attributes = new LinkedHashMap<String, String>();
    attributes.put("k8s.namespace.name", namespace);
    attributes.put("k8s.pod.name", "$(" + POD_NAME_ENV + ")");
    attributes.put("k8s.pod.uid", "$(" + POD_UID_ENV + ")");
    attributes.put("k8s.node.name", "$(" + NODE_NAME_ENV + ")");
    attributes.put("k8s.container.name", container);
    attributes.put("k8s.deployment.name", deployment);
    attributes.put("streams.job.name", jobName);
    if (jobUid != null) {
      attributes.put("streams.job.uid", jobUid);
    }
    var value =
        attributes.entrySet().stream()
            .map(e -> e.getKey() + "=" + e.getValue())
            .collect(Collectors.joining(","));
    if (hasResourceAttributes && !skipped.contains(RESOURCE_ATTRIBUTES_ENV)) {
      value = "$(" + RESOURCE_ATTRIBUTES_ENV + ")," + value;
    }
    result.add(new EnvVar("OTEL_RESOURCE_ATTRIBUTES", value, null));
    return result;
  }

  public List<Volume> volumes() {
    return volumes;
  }

  public List<VolumeMount> mounts() {
    return mounts;
  }

  /*
   * The stamp of the settings (a digest of the variables' names and sources and of the volumes;
   * "off" without): an operator's deployment of another stamp is replaced.
   */
  public String stamp() {
    return stamp;
  }

  /* The names of the variables forwarded, for the logs. */
  public List<String> names() {
    return env.stream().map(EnvVar::getName).collect(Collectors.toList());
  }

  /* What was left out, and why. */
  public List<String> refused() {
    return refused;
  }

  @Override
  public String toString() {
    return "variables "
        + names()
        + ", volumes "
        + volumes.stream().map(Volume::getName).collect(Collectors.toList())
        + (refused.isEmpty() ? "" : ", left out " + refused)
        + ", stamp "
        + stamp;
  }

  /* For tests. */
  Map<String, EnvVar> envByName() {
    var m = new LinkedHashMap<String, EnvVar>();
    env.forEach(e -> m.put(e.getName(), e));
    return m;
  }
}
