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

package com.ibm.streams.controller.k8s.utils;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_DOCKER_GID;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_DOCKER_UID;

import io.fabric8.kubernetes.api.model.PodSecurityContext;
import io.fabric8.kubernetes.api.model.PodSecurityContextBuilder;
import io.fabric8.kubernetes.api.model.SecurityContext;
import io.fabric8.kubernetes.api.model.SecurityContextBuilder;

/*
 * Security contexts of the pods the controller creates. Together they meet the "restricted" Pod
 * Security Standard.
 */
public final class SecurityContexts {

  private SecurityContexts() {}

  /*
   * Run as the streams user and group of the runtime image, never as root. With the runtime's
   * default seccomp profile unless the pod is for debugging (ptrace, valgrind).
   */
  public static PodSecurityContext pod(boolean debug) {
    var builder =
        new PodSecurityContextBuilder()
            .withRunAsUser(STREAMS_DOCKER_UID)
            .withRunAsGroup(STREAMS_DOCKER_GID)
            .withRunAsNonRoot(true);
    if (!debug) {
      builder.withNewSeccompProfile().withType("RuntimeDefault").endSeccompProfile();
    }
    return builder.build();
  }

  /*
   * No privilege escalation and no capabilities.
   */
  public static SecurityContext container() {
    return new SecurityContextBuilder()
        .withAllowPrivilegeEscalation(false)
        .withNewCapabilities()
        .withDrop("ALL")
        .endCapabilities()
        .build();
  }
}
