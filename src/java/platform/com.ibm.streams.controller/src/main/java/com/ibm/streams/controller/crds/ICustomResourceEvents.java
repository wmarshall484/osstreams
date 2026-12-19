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

public interface ICustomResourceEvents {

  String JOB_SUBMISSION_SUCCESS = "SubmissionSucceeded";
  String JOB_SUBMISSION_FAILURE = "SubmissionFailed";
  /*
   * The bundle of a job from a registry that has no pin (an earlier controller submitted it): the
   * registry cannot be asked yet (tried again), or there is no evidence that what it would be pinned
   * to is the bundle its PEs run (final; the job runs on unpinned). A pin annotation that does not
   * belong to the job's spec.bundle is ignored.
   */
  String BUNDLE_PIN_FAILURE = "BundlePinFailed";
  String BUNDLE_NOT_PINNED = "BundleNotPinned";
  /* A PE launched again because the TLS of its pod is not the controller's (an upgrade). */
  String PE_TLS_RELAUNCH = "TlsRelaunch";
  /*
   * A PE launched again because its pod's token of the REST APIs is not its job's (an upgrade to
   * job tokens, or a job given a new token).
   */
  String PE_API_TOKEN_RELAUNCH = "ApiTokenRelaunch";
  /*
   * The token of a job for the REST APIs cannot be had (the API server refuses its secret, a secret
   * of its name that is not its token): tried again; and once it is had.
   */
  String JOB_API_TOKEN_FAILURE = "ApiTokenFailed";
  String JOB_API_TOKEN_ISSUED = "ApiTokenIssued";
  /*
   * A PE of a job accepted earlier waits for its pod: the job names a secret that a job may not use
   * (ProtectedSecrets), which its pod would mount.
   */
  String PE_SECRET_REFUSED = "SecretRefused";
  /*
   * Data-plane TLS (DataPlaneTls): a job whose certificate cannot be had or renewed, a job that
   * has it after it waited, a PE launched again because its pod's data-plane TLS is not the
   * controller's, a job that asks for the transport's security while data-plane TLS is off (its
   * PEs get no pod), a job's secret whose contents the controller did not write (repaired); on the
   * CA's secret: a CA that the controller did not make for these jobs (replaced at start), a CA
   * changed while it runs (refused, written back), a rotation that an earlier controller did not
   * finish (resumed at start), a secret held in its deletion by a finalizer (the controller
   * renews with the CA it has meanwhile).
   */
  String JOB_DATA_TLS_FAILURE = "DataTlsFailed";
  String JOB_DATA_TLS_ISSUED = "DataTlsIssued";
  String PE_DATA_TLS_RELAUNCH = "DataTlsRelaunch";
  String JOB_DATA_TLS_REQUIRED = "DataTlsRequired";
  String JOB_DATA_TLS_REPAIRED = "DataTlsRepaired";
  String DATA_TLS_CA_REPLACED = "DataTlsCaReplaced";
  String DATA_TLS_CA_REFUSED = "DataTlsCaRefused";
  String DATA_TLS_CA_RESUMED = "DataTlsCaRotationResumed";
  String DATA_TLS_CA_HELD = "DataTlsCaDeletionHeld";
  String DATA_TLS_REVOCATIONS_NOT_KEPT = "DataTlsRevocationsNotKept";
  String DATA_TLS_REVOCATIONS_LARGE = "DataTlsRevocationsLarge";
  String BUNDLE_PIN_IGNORED = "BundlePinIgnored";

  /*
   * A PE whose launches fail waits to be launched again (as the kubelet's BackOff of a container).
   */
  String PE_RELAUNCH_BACKOFF = "BackOff";

  /*
   * The checkpoints of a deleted job: their cleanup starts (or is not needed), they are deleted, or
   * their cleanup failed.
   */
  String CHECKPOINT_CLEANUP = "CheckpointCleanup";
  String CHECKPOINTS_DELETED = "CheckpointsDeleted";
  String CHECKPOINT_CLEANUP_FAILURE = "CheckpointCleanupFailed";

  String PARALLEL_REGION_WIDTH_CHANGE_SUCCESS = "ParallelRegionWidthChangeSuccess";
  String PARALLEL_REGION_WIDTH_CHANGE_FAILURE = "ParallelRegionWidthChangeFailure";
  /*
   * A width change asked to be live: done live, or done as a restart (with the reason).
   */
  String PARALLEL_REGION_WIDTH_CHANGE_LIVE = "ParallelRegionWidthChangeLive";
  String PARALLEL_REGION_WIDTH_CHANGE_RESTART = "ParallelRegionWidthChangeRestart";

  String TESTSUITE_SELECTION_SUCCESS = "SelectionSucceeded";
  String TESTSUITE_SELECTION_FAILURE = "SelectionFailed";

  String TESTSUITE_ABORTION = "RunAborted";
  String TESTSUITE_SUCCESS = "RunSucceeded";
  String TESTSUITE_FAILURE = "RunFailed";
}
