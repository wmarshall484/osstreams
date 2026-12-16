/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.telemetry;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.EnvVarBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.Test;

/*
 * What the consistent region operators get of the controller's telemetry: its OTEL_* and
 * STREAMS_TELEMETRY* variables as its pod spec has them (a secret's stays a reference, optional),
 * the variables they refer to that are fields of the pod or unprotected secrets, its telemetry-*
 * volumes; and their own service and resource.
 */
public class TelemetryPodConfigTest {

  private static final String API_SECRET = "osstreams-api";

  private static EnvVar value(String name, String value) {
    return new EnvVar(name, value, null);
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

  private static EnvVar secret(String name, String secret, String key) {
    return new EnvVarBuilder()
        .withName(name)
        .withNewValueFrom()
        .withNewSecretKeyRef(key, secret, false)
        .endValueFrom()
        .build();
  }

  private static EnvVar configMap(String name, String configMap, String key) {
    return new EnvVarBuilder()
        .withName(name)
        .withNewValueFrom()
        .withNewConfigMapKeyRef(key, configMap, false)
        .endValueFrom()
        .build();
  }

  private static Pod controller(EnvVar... extra) {
    var env =
        new ArrayList<>(
            List.of(
                field("MY_POD_NAME", "metadata.name"),
                field("NODE_IP", "status.hostIP"),
                value("STREAMS_API_SECRET", API_SECRET),
                secret("STREAMS_API_TOKEN", API_SECRET, "token"),
                value("STREAMS_TELEMETRY", "true"),
                value("STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES", "deployment.environment.name=prod"),
                value("OTEL_EXPORTER_OTLP_ENDPOINT", "https://$(NODE_IP):4318"),
                secret("OTEL_EXPORTER_OTLP_HEADERS", "collector-auth", "headers"),
                new EnvVarBuilder()
                    .withName("OTEL_BSP_MAX_QUEUE_SIZE")
                    .withNewValueFrom()
                    .withNewResourceFieldRef()
                    .withContainerName("controller")
                    .withResource("limits.memory")
                    .endResourceFieldRef()
                    .endValueFrom()
                    .build(),
                value("OTEL_EXPORTER_OTLP_CERTIFICATE", "/etc/streams/telemetry/ca/ca.crt"),
                value("OTEL_SERVICE_NAME", "osstreams-controller"),
                value(
                    "OTEL_RESOURCE_ATTRIBUTES",
                    "$(STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES),k8s.pod.name=$(MY_POD_NAME)")));
    env.addAll(Arrays.asList(extra));
    return new PodBuilder()
        .withNewMetadata()
        .withName("osstreams-abc")
        .endMetadata()
        .withNewSpec()
        .addNewContainer()
        .withName("controller")
        .withEnv(env)
        .addNewVolumeMount()
        .withName("telemetry-ca")
        .withMountPath("/etc/streams/telemetry/ca")
        .withReadOnly(true)
        .endVolumeMount()
        .addNewVolumeMount()
        .withName("telemetry-client")
        .withMountPath("/etc/streams/telemetry/client")
        .endVolumeMount()
        .addNewVolumeMount()
        .withName("tls")
        .withMountPath("/etc/streams/tls")
        .endVolumeMount()
        .endContainer()
        .addNewVolume()
        .withName("telemetry-ca")
        .withNewConfigMap()
        .withName("collector-ca")
        .endConfigMap()
        .endVolume()
        .addNewVolume()
        .withName("telemetry-client")
        .withNewSecret()
        .withSecretName("collector-client")
        .endSecret()
        .endVolume()
        .addNewVolume()
        .withName("tls")
        .withNewSecret()
        .withSecretName("osstreams-tls")
        .endSecret()
        .endVolume()
        .endSpec()
        .build();
  }

  private static TelemetryPodConfig of(Pod pod) {
    return TelemetryPodConfig.of(pod, "controller", Set.of(API_SECRET, "osstreams-tls")::contains);
  }

  private static Map<String, EnvVar> byName(List<EnvVar> env) {
    return env.stream().collect(Collectors.toMap(EnvVar::getName, e -> e));
  }

  @Test
  public void operatorsGetTheControllersTelemetry() {
    var config = of(controller());
    assertFalse(config.isEmpty());
    /*
     * In the controller's order, with what they refer to; not the API's secret, not a resource
     * field of the controller's container, not the per-component variables.
     */
    assertEquals(
        List.of(
            "NODE_IP",
            "STREAMS_TELEMETRY",
            "STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES",
            "OTEL_EXPORTER_OTLP_ENDPOINT",
            "OTEL_EXPORTER_OTLP_HEADERS",
            "OTEL_EXPORTER_OTLP_CERTIFICATE"),
        config.names());
    assertTrue(
        config.refused().toString(),
        config.refused().stream().anyMatch(r -> r.startsWith("OTEL_BSP_MAX_QUEUE_SIZE")));
    var headers = config.envByName().get("OTEL_EXPORTER_OTLP_HEADERS");
    assertNull("a secret's value never goes into a pod spec", headers.getValue());
    assertEquals("collector-auth", headers.getValueFrom().getSecretKeyRef().getName());
    /* Optional: an operator starts after the secret is deleted. */
    assertEquals(Boolean.TRUE, headers.getValueFrom().getSecretKeyRef().getOptional());
    assertEquals(
        List.of("telemetry-ca", "telemetry-client"),
        config.volumes().stream().map(v -> v.getName()).collect(Collectors.toList()));
    assertEquals(Boolean.TRUE, config.volumes().get(0).getConfigMap().getOptional());
    assertEquals(Boolean.TRUE, config.volumes().get(1).getSecret().getOptional());
    assertEquals(
        List.of("telemetry-ca", "telemetry-client"),
        config.mounts().stream().map(m -> m.getName()).collect(Collectors.toList()));

    var env =
        config.operatorEnv(
            "ns",
            "job1-consistent-region-operator",
            "consistent-region-operator",
            "job1",
            "4",
            Set.of());
    var byName = byName(env);
    assertEquals(Telemetry.OPERATOR_SERVICE, byName.get("OTEL_SERVICE_NAME").getValue());
    var attributes = byName.get("OTEL_RESOURCE_ATTRIBUTES").getValue();
    assertTrue(attributes, attributes.startsWith("$(STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES),"));
    assertTrue(attributes, attributes.contains("k8s.namespace.name=ns"));
    assertTrue(attributes, attributes.contains("k8s.pod.name=$(STREAMS_TELEMETRY_POD_NAME)"));
    assertTrue(
        attributes, attributes.contains("k8s.deployment.name=job1-consistent-region-operator"));
    assertTrue(attributes, attributes.contains("streams.job.name=job1"));
    assertTrue(attributes, attributes.contains("streams.job.uid=4"));
    assertEquals(
        "metadata.name",
        byName.get("STREAMS_TELEMETRY_POD_NAME").getValueFrom().getFieldRef().getFieldPath());
    /* Each variable comes after those it refers to. */
    var order = env.stream().map(EnvVar::getName).collect(Collectors.toList());
    assertTrue(order.indexOf("NODE_IP") < order.indexOf("OTEL_EXPORTER_OTLP_ENDPOINT"));
    assertTrue(
        order.indexOf("STREAMS_TELEMETRY_POD_NAME") < order.indexOf("OTEL_RESOURCE_ATTRIBUTES"));
  }

  /*
   * A forwarded variable may refer only to a field of the pod or to an unprotected secret: never to
   * another variable of the controller (its API token, say), nor to one it does not have, which
   * Kubernetes would expand from the operator's environment.
   */
  @Test
  public void referencesStayWithinTheRules() {
    var config =
        of(
            controller(
                secret("VENDOR_KEY", "vendor-secret", "key"),
                value("OTEL_EXPORTER_OTLP_TRACES_HEADERS", "api-key=$(VENDOR_KEY)"),
                value("OTEL_EXPORTER_OTLP_METRICS_HEADERS", "api-key=$(STREAMS_API_TOKEN)"),
                value("OTEL_EXPORTER_OTLP_LOGS_HEADERS", "api-key=$(STREAMS_JOB_API_TOKEN)"),
                value("OTEL_EXPORTER_OTLP_TIMEOUT", "$(STREAMS_API_SECRET)"),
                configMap("COLLECTOR_HOST", "collector", "host"),
                value("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", "https://$(COLLECTOR_HOST)"),
                field("SERVICE_ACCOUNT", "spec.serviceAccountName"),
                value("OTEL_BSP_EXPORT_TIMEOUT", "$(SERVICE_ACCOUNT)"),
                configMap("OTEL_BSP_SCHEDULE_DELAY", "telemetry-tuning", "delay"),
                secret("OTEL_EXPORTER_OTLP_CLIENT_KEY", API_SECRET, "token"),
                value("OTEL_METRIC_EXPORT_TIMEOUT", "$(OTEL_EXPORTER_OTLP_CLIENT_KEY)")));
    var names = config.names();
    /* An unprotected secret, referred to: forwarded, optional. */
    assertTrue(names.toString(), names.contains("VENDOR_KEY"));
    assertTrue(names.toString(), names.contains("OTEL_EXPORTER_OTLP_TRACES_HEADERS"));
    assertEquals(
        Boolean.TRUE,
        config.envByName().get("VENDOR_KEY").getValueFrom().getSecretKeyRef().getOptional());
    /* A config map's variable itself: forwarded, optional; referred to: not. */
    assertTrue(names.toString(), names.contains("OTEL_BSP_SCHEDULE_DELAY"));
    assertEquals(
        Boolean.TRUE,
        config
            .envByName()
            .get("OTEL_BSP_SCHEDULE_DELAY")
            .getValueFrom()
            .getConfigMapKeyRef()
            .getOptional());
    for (var left :
        List.of(
            "STREAMS_API_TOKEN",
            "OTEL_EXPORTER_OTLP_METRICS_HEADERS",
            "OTEL_EXPORTER_OTLP_LOGS_HEADERS",
            "STREAMS_API_SECRET",
            "OTEL_EXPORTER_OTLP_TIMEOUT",
            "COLLECTOR_HOST",
            "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT",
            "SERVICE_ACCOUNT",
            "OTEL_BSP_EXPORT_TIMEOUT",
            "OTEL_EXPORTER_OTLP_CLIENT_KEY",
            "OTEL_METRIC_EXPORT_TIMEOUT")) {
      assertFalse(left, names.contains(left));
      assertTrue(
          left + " " + config.refused(),
          config.refused().stream().anyMatch(r -> r.startsWith(left + " (")));
    }
    /* The reasons name no value. */
    assertFalse(config.toString(), config.toString().contains(API_SECRET));
    assertTrue(
        config.refused().toString(),
        config.refused().contains("STREAMS_API_TOKEN (a protected secret of the installation)"));
    /* A volume of a protected secret: refused. */
    var pod = controller();
    pod.getSpec().getVolumes().get(1).getSecret().setSecretName(API_SECRET);
    var refused = of(pod);
    assertEquals(
        List.of("telemetry-ca"),
        refused.volumes().stream().map(v -> v.getName()).collect(Collectors.toList()));
    assertEquals(
        List.of("telemetry-ca"),
        refused.mounts().stream().map(m -> m.getName()).collect(Collectors.toList()));
  }

  /*
   * The operator's own variables win: a forwarded variable of one of their names is left out, and
   * so is one that refers to it (it would get the operator's value).
   */
  @Test
  public void operatorNamesWin() {
    var env =
        of(controller())
            .operatorEnv(
                "ns",
                "d",
                "consistent-region-operator",
                "job1",
                null,
                Set.of("NODE_IP", "STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES"));
    var byName = byName(env);
    assertFalse(byName.containsKey("NODE_IP"));
    assertFalse(byName.containsKey("OTEL_EXPORTER_OTLP_ENDPOINT"));
    assertFalse(byName.containsKey("STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES"));
    assertTrue(byName.containsKey("OTEL_EXPORTER_OTLP_HEADERS"));
    var attributes = byName.get("OTEL_RESOURCE_ATTRIBUTES").getValue();
    assertFalse(attributes, attributes.contains("STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES"));
    assertFalse(attributes, attributes.contains("streams.job.uid"));
    /* Each name once. */
    assertEquals(env.size(), byName.size());
  }

  /*
   * The stamp of the settings, which an operator's deployment records: the same for the same
   * settings, another when they change, "off" without; a digest, never a value.
   */
  @Test
  public void stamps() {
    var stamp = of(controller()).stamp();
    assertEquals(16, stamp.length());
    assertTrue(stamp, stamp.matches("[0-9a-f]{16}"));
    assertEquals(stamp, of(controller()).stamp());
    var other = controller();
    other
        .getSpec()
        .getContainers()
        .get(0)
        .getEnv()
        .set(7, secret("OTEL_EXPORTER_OTLP_HEADERS", "other-auth", "headers"));
    assertNotEquals(stamp, of(other).stamp());
    var volume = controller();
    volume.getSpec().getVolumes().get(0).getConfigMap().setName("other-ca");
    assertNotEquals(stamp, of(volume).stamp());
    assertNotEquals(stamp, of(controller(value("OTEL_BSP_SCHEDULE_DELAY", "2000"))).stamp());
    /* A variable that is not forwarded changes nothing. */
    assertEquals(stamp, of(controller(value("STREAMS_LOG_LEVEL", "DEBUG"))).stamp());
    assertEquals(TelemetryPodConfig.OFF, TelemetryPodConfig.none().stamp());
    assertFalse(of(controller()).toString().contains("collector-auth/headers"));
  }

  @Test
  public void noTelemetry() {
    var pod =
        new PodBuilder()
            .withNewSpec()
            .addNewContainer()
            .withName("controller")
            .withEnv(value("STREAMS_LOG_LEVEL", "INFO"))
            .endContainer()
            .endSpec()
            .build();
    assertTrue(TelemetryPodConfig.of(pod, "controller").isEmpty());
    assertTrue(TelemetryPodConfig.of(null, "controller").isEmpty());
    assertEquals(TelemetryPodConfig.OFF, TelemetryPodConfig.of(pod, "controller").stamp());
    assertTrue(TelemetryPodConfig.none().operatorEnv("ns", "d", "c", "j", "1", Set.of()).isEmpty());
  }
}
