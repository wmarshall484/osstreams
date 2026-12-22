/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.telemetry;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.EnvVarBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.Test;

/*
 * What the consistent region operators get of the controller's telemetry: its OTEL_* and
 * STREAMS_TELEMETRY* variables as its pod spec has them (a secret's stays a reference), those they
 * refer to, its telemetry-* volumes; and their own service and resource.
 */
public class TelemetryPodConfigTest {

  private static EnvVar value(String name, String value) {
    return new EnvVar(name, value, null);
  }

  private static Pod controller() {
    return new PodBuilder()
        .withNewMetadata()
        .withName("osstreams-abc")
        .endMetadata()
        .withNewSpec()
        .addNewContainer()
        .withName("controller")
        .withEnv(
            new EnvVarBuilder()
                .withName("MY_POD_NAME")
                .withNewValueFrom()
                .withNewFieldRef()
                .withFieldPath("metadata.name")
                .endFieldRef()
                .endValueFrom()
                .build(),
            new EnvVarBuilder()
                .withName("NODE_IP")
                .withNewValueFrom()
                .withNewFieldRef()
                .withFieldPath("status.hostIP")
                .endFieldRef()
                .endValueFrom()
                .build(),
            value("STREAMS_API_SECRET", "osstreams-api"),
            new EnvVarBuilder()
                .withName("STREAMS_API_TOKEN")
                .withNewValueFrom()
                .withNewSecretKeyRef("token", "osstreams-api", false)
                .endValueFrom()
                .build(),
            value("STREAMS_TELEMETRY", "true"),
            value("STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES", "deployment.environment.name=prod"),
            value("OTEL_EXPORTER_OTLP_ENDPOINT", "https://$(NODE_IP):4318"),
            new EnvVarBuilder()
                .withName("OTEL_EXPORTER_OTLP_HEADERS")
                .withNewValueFrom()
                .withNewSecretKeyRef("headers", "collector-auth", false)
                .endValueFrom()
                .build(),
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
                "$(STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES),k8s.pod.name=$(MY_POD_NAME)"))
        .addNewVolumeMount()
        .withName("telemetry-ca")
        .withMountPath("/etc/streams/telemetry/ca")
        .withReadOnly(true)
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
        .withName("tls")
        .withNewSecret()
        .withSecretName("osstreams-tls")
        .endSecret()
        .endVolume()
        .endSpec()
        .build();
  }

  @Test
  public void operatorsGetTheControllersTelemetry() {
    var config = TelemetryPodConfig.of(controller(), "controller");
    assertFalse(config.isEmpty());
    var names = config.names();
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
        names);
    var headers = config.envByName().get("OTEL_EXPORTER_OTLP_HEADERS");
    assertNull("a secret's value never goes into a pod spec", headers.getValue());
    assertEquals("collector-auth", headers.getValueFrom().getSecretKeyRef().getName());
    assertEquals(
        List.of("telemetry-ca"),
        config.volumes().stream().map(v -> v.getName()).collect(Collectors.toList()));
    assertEquals(
        List.of("telemetry-ca"),
        config.mounts().stream().map(m -> m.getName()).collect(Collectors.toList()));

    var env =
        config.operatorEnv(
            "ns", "job1-consistent-region-operator", "consistent-region-operator", "job1", "4");
    var byName = env.stream().collect(Collectors.toMap(EnvVar::getName, e -> e));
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
    assertTrue(TelemetryPodConfig.none().operatorEnv("ns", "d", "c", "j", "1").isEmpty());
  }
}
