/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.telemetry;

import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.EnvVarBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Volume;
import io.fabric8.kubernetes.api.model.VolumeMount;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/*
 * The telemetry settings of the controller that its consistent region operators get, read from
 * the controller's own pod: the variables of its container named OTEL_* and STREAMS_TELEMETRY*
 * (the endpoint, the protocol, the headers, the CA, the sampler...) as the pod spec has them (a
 * variable from a secret stays a reference to the secret: no value of a secret goes into the
 * operators' deployments), with those their values refer to ($(NAME)), and its volumes named
 * telemetry-* with their mounts (the CA of the collector, a client certificate).
 *
 * Each operator gets its own OTEL_SERVICE_NAME and OTEL_RESOURCE_ATTRIBUTES: the operators'
 * service, its pod (downward API), its job; the controller's STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES
 * (the chart's telemetry.resourceAttributes) follow.
 */
public final class TelemetryPodConfig {

  public static final String VOLUME_PREFIX = "telemetry-";
  public static final String RESOURCE_ATTRIBUTES_ENV = "STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES";
  private static final Set<String> PER_COMPONENT =
      Set.of("OTEL_SERVICE_NAME", "OTEL_RESOURCE_ATTRIBUTES");
  private static final Pattern REFERENCE = Pattern.compile("\\$\\(([A-Za-z_][A-Za-z0-9_]*)\\)");
  private static final String POD_NAME_ENV = "STREAMS_TELEMETRY_POD_NAME";
  private static final String POD_UID_ENV = "STREAMS_TELEMETRY_POD_UID";
  private static final String NODE_NAME_ENV = "STREAMS_TELEMETRY_NODE_NAME";

  private final List<EnvVar> env;
  private final List<Volume> volumes;
  private final List<VolumeMount> mounts;
  private final boolean hasResourceAttributes;

  private TelemetryPodConfig(List<EnvVar> env, List<Volume> volumes, List<VolumeMount> mounts) {
    this.env = Collections.unmodifiableList(env);
    this.volumes = Collections.unmodifiableList(volumes);
    this.mounts = Collections.unmodifiableList(mounts);
    this.hasResourceAttributes =
        env.stream().anyMatch(e -> RESOURCE_ATTRIBUTES_ENV.equals(e.getName()));
  }

  /* No telemetry: the operators get nothing, and run without. */
  public static TelemetryPodConfig none() {
    return new TelemetryPodConfig(List.of(), List.of(), List.of());
  }

  public boolean isEmpty() {
    return env.isEmpty();
  }

  private static boolean forwarded(String name) {
    return (name.startsWith("OTEL_") || name.startsWith("STREAMS_TELEMETRY"))
        && !PER_COMPONENT.contains(name);
  }

  /*
   * What the container `container` of the controller's pod has of telemetry. A variable from a
   * resource field (resourceFieldRef names the controller's container) is left out.
   */
  public static TelemetryPodConfig of(Pod pod, String container) {
    var spec = pod == null ? null : pod.getSpec();
    if (spec == null || spec.getContainers() == null) {
      return none();
    }
    var c = spec.getContainers().stream().filter(x -> container.equals(x.getName())).findFirst();
    if (c.isEmpty() || c.get().getEnv() == null) {
      return none();
    }
    var all = new LinkedHashMap<String, EnvVar>();
    for (var e : c.get().getEnv()) {
      if (e.getValueFrom() != null && e.getValueFrom().getResourceFieldRef() != null) {
        continue;
      }
      all.put(e.getName(), e);
    }
    /*
     * The variables forwarded, and those their values refer to (which Kubernetes expands only if
     * they come before): in the controller's order.
     */
    var wanted = new HashSet<String>();
    var pending = new ArrayList<String>();
    for (var name : all.keySet()) {
      if (forwarded(name)) {
        pending.add(name);
      }
    }
    while (!pending.isEmpty()) {
      var name = pending.remove(pending.size() - 1);
      if (!wanted.add(name)) {
        continue;
      }
      var value = all.get(name).getValue();
      if (value == null) {
        continue;
      }
      var m = REFERENCE.matcher(value);
      while (m.find()) {
        var ref = m.group(1);
        if (all.containsKey(ref) && !PER_COMPONENT.contains(ref)) {
          pending.add(ref);
        }
      }
    }
    if (wanted.stream().noneMatch(TelemetryPodConfig::forwarded)) {
      return none();
    }
    var env =
        all.values().stream()
            .filter(e -> wanted.contains(e.getName()))
            .map(e -> new EnvVarBuilder(e).build())
            .collect(Collectors.toCollection(ArrayList::new));
    var volumes = new ArrayList<Volume>();
    if (spec.getVolumes() != null) {
      spec.getVolumes().stream()
          .filter(v -> v.getName() != null && v.getName().startsWith(VOLUME_PREFIX))
          .forEach(volumes::add);
    }
    var names = volumes.stream().map(Volume::getName).collect(Collectors.toSet());
    var mounts = new ArrayList<VolumeMount>();
    if (c.get().getVolumeMounts() != null) {
      c.get().getVolumeMounts().stream()
          .filter(m -> names.contains(m.getName()))
          .forEach(mounts::add);
    }
    return new TelemetryPodConfig(env, volumes, mounts);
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
   * telemetry.
   */
  public List<EnvVar> operatorEnv(
      String namespace, String deployment, String container, String jobName, String jobUid) {
    if (isEmpty()) {
      return List.of();
    }
    var result = new ArrayList<EnvVar>(env);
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
    if (hasResourceAttributes) {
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

  /* The names of the variables forwarded, for the logs. */
  public List<String> names() {
    return env.stream().map(EnvVar::getName).collect(Collectors.toList());
  }

  @Override
  public String toString() {
    return "variables "
        + names()
        + ", volumes "
        + volumes.stream().map(Volume::getName).collect(Collectors.toList());
  }

  /* For tests. */
  Map<String, EnvVar> envByName() {
    var m = new LinkedHashMap<String, EnvVar>();
    env.forEach(e -> m.put(e.getName(), e));
    return m;
  }
}
