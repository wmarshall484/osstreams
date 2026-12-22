/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.tls;

import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.Volume;
import io.fabric8.kubernetes.api.model.VolumeBuilder;
import io.fabric8.kubernetes.api.model.VolumeMount;
import io.fabric8.kubernetes.api.model.VolumeMountBuilder;
import java.util.List;

/**
 * The volumes of the TLS secret ({@link ClusterTls#SECRET_ENV}) in the pods that the controller
 * creates, each with the keys it needs and no other:
 *
 * <ul>
 *   <li>the processing elements, clients of the REST APIs and of the bundle repository: the CA's
 *       certificate ({@code ca.crt}) only, never a private key;
 *   <li>the consistent region operators, servers of their API: the server certificate and its key
 *       ({@code tls.crt}, {@code tls.key}), readable by their group only.
 * </ul>
 *
 * <p>No key of the CA is in the secret: the chart keeps it in another one that no pod mounts. The
 * volumes are directories, not single files ({@code subPath}), so that the kubelet updates them
 * when the secret changes, and the processes read the new files (see {@link ClusterTls}).
 */
public final class TlsVolumes {

  public static final String CA_VOLUME = "tls-ca";
  public static final String CA_DIRECTORY = "/etc/streams/tls-ca";
  public static final String CA_FILE = CA_DIRECTORY + "/" + ClusterTls.CA_KEY;

  public static final String SERVER_VOLUME = "tls";
  public static final String SERVER_DIRECTORY = "/etc/streams/tls";
  public static final String CERT_FILE = SERVER_DIRECTORY + "/" + ClusterTls.CERT_KEY;
  public static final String KEY_FILE = SERVER_DIRECTORY + "/" + ClusterTls.KEY_KEY;

  /* r--r-----: the key is the pod's group's (fsGroup) only. */
  private static final int GROUP_READ = 0440;

  private TlsVolumes() {}

  /** The volume of the CA's certificate, from the secret. */
  public static Volume caVolume(String secret) {
    return new VolumeBuilder()
        .withName(CA_VOLUME)
        .withNewSecret()
        .withSecretName(secret)
        .addNewItem()
        .withKey(ClusterTls.CA_KEY)
        .withPath(ClusterTls.CA_KEY)
        .endItem()
        .endSecret()
        .build();
  }

  public static VolumeMount caMount() {
    return new VolumeMountBuilder()
        .withName(CA_VOLUME)
        .withMountPath(CA_DIRECTORY)
        .withReadOnly(true)
        .build();
  }

  /** The variable of a client: the CA's certificate. */
  public static EnvVar caEnv() {
    return new EnvVar(ClusterTls.CA_FILE_ENV, CA_FILE, null);
  }

  /** The volume of the server certificate and its key, from the secret. */
  public static Volume serverVolume(String secret) {
    return new VolumeBuilder()
        .withName(SERVER_VOLUME)
        .withNewSecret()
        .withSecretName(secret)
        .withDefaultMode(GROUP_READ)
        .addNewItem()
        .withKey(ClusterTls.CERT_KEY)
        .withPath(ClusterTls.CERT_KEY)
        .endItem()
        .addNewItem()
        .withKey(ClusterTls.KEY_KEY)
        .withPath(ClusterTls.KEY_KEY)
        .endItem()
        .endSecret()
        .build();
  }

  public static VolumeMount serverMount() {
    return new VolumeMountBuilder()
        .withName(SERVER_VOLUME)
        .withMountPath(SERVER_DIRECTORY)
        .withReadOnly(true)
        .build();
  }

  /** The variables of a server: its certificate and key. */
  public static List<EnvVar> serverEnv() {
    return List.of(
        new EnvVar(ClusterTls.CERT_FILE_ENV, CERT_FILE, null),
        new EnvVar(ClusterTls.KEY_FILE_ENV, KEY_FILE, null));
  }
}
