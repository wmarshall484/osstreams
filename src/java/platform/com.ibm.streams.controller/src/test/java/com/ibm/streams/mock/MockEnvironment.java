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

package com.ibm.streams.mock;

import com.ibm.streams.controller.bundle.Bundle;
import com.ibm.streams.controller.bundle.IBundleLoader;
import com.ibm.streams.controller.bundle.MockBundleLoader;
import com.ibm.streams.controller.instance.sam.ADLUtils;
import com.ibm.streams.controller.k8s.pods.pes.RelaunchBackoff;
import com.ibm.streams.controller.utils.CommonEnvironment;
import java.util.Optional;

public class MockEnvironment extends CommonEnvironment {

  /* The secret of the bundle repository's password, as the chart names it. */
  public static final String REPOSITORY_SECRET = "osstreams-repository";

  /* The secret of the REST API's token, as the chart names it. */
  public static final String API_SECRET = "osstreams-api";

  private String dataPath;
  /* The host path for the checkpoints of the jobs that name no checkpoint store: none. */
  private volatile String checkpointPath;
  /* When PEs whose launches fail are launched again: the controller's default unless set. */
  private volatile RelaunchBackoff relaunchBackoff = RelaunchBackoff.DEFAULT;
  /* The bundle loader: the mock one (the bundle's name gives its ADL) unless set. */
  private volatile IBundleLoader bundleLoader;
  /* STREAMS_INSECURE_REGISTRIES: none unless set. */
  private volatile String insecureRegistries;

  public MockEnvironment(String dataPath) {
    this.dataPath = dataPath;
  }

  public void setCheckpointPath(String checkpointPath) {
    this.checkpointPath = checkpointPath;
  }

  public void setRelaunchBackoff(RelaunchBackoff relaunchBackoff) {
    this.relaunchBackoff = relaunchBackoff;
  }

  public void setBundleLoader(IBundleLoader bundleLoader) {
    this.bundleLoader = bundleLoader;
  }

  /* STREAMS_PE_ALLOCATOR: none unless set. */
  private volatile String peAllocator;

  public void setPeAllocator(String peAllocator) {
    this.peAllocator = peAllocator;
  }

  @Override
  public Optional<String> getPeAllocator() {
    return Optional.ofNullable(peAllocator);
  }

  public void setInsecureRegistries(String insecureRegistries) {
    this.insecureRegistries = insecureRegistries;
  }

  @Override
  public Optional<String> getInsecureRegistries() {
    return Optional.ofNullable(insecureRegistries);
  }

  /* The controller's image, its registry settings and whether PEs pull bundles: settable. */
  private volatile String controllerImage =
      "registry.example.com/osstreams/streams-runtime:7.controller";
  private volatile boolean pesPullBundles = true;
  private volatile String registryCaConfigMap;
  private volatile String registryCaSecret;
  private volatile String registryHttpsProxy;
  private volatile String registryNoProxy;

  public void setControllerImage(String image) {
    this.controllerImage = image;
  }

  public void setPesPullBundles(boolean value) {
    this.pesPullBundles = value;
  }

  public void setRegistryCa(String configMap, String secret) {
    this.registryCaConfigMap = configMap;
    this.registryCaSecret = secret;
  }

  public void setRegistryProxy(String proxy, String noProxy) {
    this.registryHttpsProxy = proxy;
    this.registryNoProxy = noProxy;
  }

  @Override
  public String getControllerImage() {
    return controllerImage;
  }

  @Override
  public boolean pesPullBundles() {
    return pesPullBundles;
  }

  @Override
  public Optional<String> getRegistryCaConfigMap() {
    return Optional.ofNullable(registryCaConfigMap);
  }

  @Override
  public Optional<String> getRegistryCaSecret() {
    return Optional.ofNullable(registryCaSecret);
  }

  @Override
  public Optional<String> getRegistryHttpsProxy() {
    return Optional.ofNullable(registryHttpsProxy);
  }

  @Override
  public Optional<String> getRegistryNoProxy() {
    return Optional.ofNullable(registryNoProxy);
  }

  @Override
  public RelaunchBackoff getRelaunchBackoff() {
    return relaunchBackoff;
  }

  @Override
  public Optional<String> getRepositorySecret() {
    return Optional.of(REPOSITORY_SECRET);
  }

  @Override
  public Optional<String> getApiSecret() {
    return Optional.of(API_SECRET);
  }

  /* Data-plane TLS: off unless set; its durations, the controller's unless set. */
  private volatile boolean dataPlaneTls;
  private volatile java.time.Duration dataTlsCertDuration;
  private volatile java.time.Duration dataTlsRenewBefore;
  private volatile java.time.Duration dataTlsCaDuration;
  private volatile java.time.Duration dataTlsSwitchDelay;
  private volatile java.time.Duration dataTlsCaOverlap;

  public void setDataPlaneTls(boolean value) {
    this.dataPlaneTls = value;
  }

  public void setDataTlsDurations(
      java.time.Duration cert,
      java.time.Duration renewBefore,
      java.time.Duration ca,
      java.time.Duration switchDelay,
      java.time.Duration overlap) {
    this.dataTlsCertDuration = cert;
    this.dataTlsRenewBefore = renewBefore;
    this.dataTlsCaDuration = ca;
    this.dataTlsSwitchDelay = switchDelay;
    this.dataTlsCaOverlap = overlap;
  }

  @Override
  public boolean dataPlaneTls() {
    return dataPlaneTls;
  }

  @Override
  public java.time.Duration getDataTlsCertDuration() {
    return dataTlsCertDuration != null ? dataTlsCertDuration : super.getDataTlsCertDuration();
  }

  @Override
  public java.time.Duration getDataTlsRenewBefore() {
    return dataTlsRenewBefore != null ? dataTlsRenewBefore : super.getDataTlsRenewBefore();
  }

  @Override
  public java.time.Duration getDataTlsCaDuration() {
    return dataTlsCaDuration != null ? dataTlsCaDuration : super.getDataTlsCaDuration();
  }

  @Override
  public java.time.Duration getDataTlsSwitchDelay() {
    return dataTlsSwitchDelay != null ? dataTlsSwitchDelay : super.getDataTlsSwitchDelay();
  }

  @Override
  public java.time.Duration getDataTlsCaOverlap() {
    return dataTlsCaOverlap != null ? dataTlsCaOverlap : super.getDataTlsCaOverlap();
  }

  /* The CRLs' validity, the chart's value of a CA rotation: the controller's unless set. */
  private volatile java.time.Duration dataTlsCrlDuration;
  private volatile String dataTlsCaRotation;

  public void setDataTlsCrlDuration(java.time.Duration duration) {
    this.dataTlsCrlDuration = duration;
  }

  public void setDataTlsCaRotation(String value) {
    this.dataTlsCaRotation = value;
  }

  @Override
  public java.time.Duration getDataTlsCrlDuration() {
    return dataTlsCrlDuration != null ? dataTlsCrlDuration : super.getDataTlsCrlDuration();
  }

  @Override
  public java.util.Optional<String> getDataTlsCaRotation() {
    return dataTlsCaRotation != null
        ? java.util.Optional.of(dataTlsCaRotation)
        : super.getDataTlsCaRotation();
  }

  /* Whether jobs get tokens of their own (STREAMS_API_JOB_TOKENS): yes unless set. */
  private volatile boolean jobApiTokens = true;

  public void setJobApiTokens(boolean value) {
    this.jobApiTokens = value;
  }

  @Override
  public boolean jobApiTokens() {
    return jobApiTokens;
  }

  /* More secrets of the installation (as STREAMS_PROTECTED_SECRETS): none unless set. */
  private volatile java.util.Set<String> protectedSecrets = java.util.Set.of();

  public void setProtectedSecrets(java.util.Set<String> names) {
    this.protectedSecrets = names;
  }

  @Override
  public java.util.Set<String> getProtectedSecrets() {
    var names = new java.util.TreeSet<String>(super.getProtectedSecrets());
    names.addAll(protectedSecrets);
    return names;
  }

  /* STREAMS_TLS_SECRET: none (TLS off) unless set. */
  private volatile String tlsSecret;

  public void setTlsSecret(String tlsSecret) {
    this.tlsSecret = tlsSecret;
  }

  @Override
  public Optional<String> getTlsSecret() {
    return Optional.ofNullable(tlsSecret);
  }

  /* The service account of the controller and of the operators, as the chart names them. */
  public static final String SERVICE_ACCOUNT = "osstreams";

  public static final String OPERATOR_SERVICE_ACCOUNT = "osstreams-consistent-region-operator";

  @Override
  public Optional<String> getServiceAccountName() {
    return Optional.of(SERVICE_ACCOUNT);
  }

  @Override
  public Optional<String> getOperatorServiceAccountName() {
    return Optional.of(OPERATOR_SERVICE_ACCOUNT);
  }

  @Override
  public Optional<String> getCheckpointPath() {
    return Optional.ofNullable(checkpointPath);
  }

  @Override
  public Optional<String> getDataPath() {
    return Optional.of(dataPath);
  }

  @Override
  public String getHarnessDataPath() {
    return "/tmp";
  }

  @Override
  public String getTestRoot() {
    return MockResourceBase.SOURCE_PATH + "/test";
  }

  @Override
  public String getTestVolumeServer() {
    return "localhost";
  }

  @Override
  public String getTestVolumeRemoteDir() {
    return "/tmp";
  }

  @Override
  public IBundleLoader getBundleLoader() {
    var loader = bundleLoader;
    return loader != null ? loader : new MockBundleLoader();
  }

  /*
   * The ADL of the bundle's content if the loader gave it (a bundle from a registry), else of the
   * test application of that name.
   */
  @Override
  public Optional<String> getADL(Bundle bundle) {
    if (bundle.getContent() != null) {
      return ADLUtils.getADLFromBundle(bundle);
    }
    return ADLUtils.getADLFromFile(getDataPath().get() + bundle.getName());
  }

  @Override
  public int getDefaultNumberOfPEs() {
    return 1;
  }

  @Override
  public boolean enableNotifications() {
    return false;
  }
}
