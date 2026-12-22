/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.k8s.utils;

import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.EnvVarBuilder;

/*
 * Environment variables of the pods the controller creates that hold a secret's value: a reference
 * to the secret (the kubelet resolves it), never the value, so that no pod spec has it.
 */
public final class SecretEnvVars {

  private SecretEnvVars() {}

  /** The variable {@code name}, the key {@code key} of the secret {@code secret}. */
  public static EnvVar of(String name, String secret, String key) {
    return new EnvVarBuilder()
        .withName(name)
        .withNewValueFrom()
        .withNewSecretKeyRef()
        .withName(secret)
        .withKey(key)
        .endSecretKeyRef()
        .endValueFrom()
        .build();
  }
}
