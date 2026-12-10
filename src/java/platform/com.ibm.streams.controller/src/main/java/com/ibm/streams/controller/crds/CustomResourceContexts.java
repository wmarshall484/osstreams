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

package com.ibm.streams.controller.crds;

import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinition;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;

public final class CustomResourceContexts {

  private CustomResourceContexts() {}

  /*
   * Look up an installed custom resource definition by name and build its context. This uses the
   * apiextensions.k8s.io/v1 API: v1beta1 was removed in Kubernetes 1.22.
   */
  public static CustomResourceDefinitionContext lookup(KubernetesClient client, String name) {
    return client.apiextensions().v1().customResourceDefinitions().list().getItems().stream()
        .filter(e -> e.getMetadata().getName().equals(name))
        .findFirst()
        .map(CustomResourceContexts::fromCrd)
        .orElseThrow(RuntimeException::new);
  }

  private static CustomResourceDefinitionContext fromCrd(CustomResourceDefinition crd) {
    var spec = crd.getSpec();
    /*
     * Use the storage version, or the first version if none is marked as such.
     */
    var version =
        spec.getVersions().stream()
            .filter(v -> Boolean.TRUE.equals(v.getStorage()))
            .findFirst()
            .orElse(spec.getVersions().get(0));
    return new CustomResourceDefinitionContext.Builder()
        .withName(crd.getMetadata().getName())
        .withGroup(spec.getGroup())
        .withVersion(version.getName())
        .withScope(spec.getScope())
        .withPlural(spec.getNames().getPlural())
        .withKind(spec.getNames().getKind())
        .build();
  }
}
