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

public interface ICustomResourceCommons {

  String STREAMS_CRD_GROUP = "streams.ibm.com";
  String STREAMS_CRD_VERSION = "v1";

  static String GROUP(String name) {
    return STREAMS_CRD_GROUP + "/" + name;
  }

  String STREAMS_API_VERSION = GROUP(STREAMS_CRD_VERSION);

  String STREAMS_APP_LABEL_KEY = "app";
  String STREAMS_APP_LABEL_VALUE = "streams";

  /*
   * Docker UID/GID.
   */
  Long STREAMS_DOCKER_UID = 2098L;
  Long STREAMS_DOCKER_GID = 2015L;

  /*
   * We cannot scope SVC here because we use this label for service selectors, and
   * apparently service selectors don't support forward slashes.
   */

  String STREAMS_SVC_LABEL_KEY = "svc";
  String STREAMS_SVC_JOB_LABEL_VALUE = "job";
  String STREAMS_SVC_PE_LABEL_VALUE = "pe";
  String STREAMS_SVC_RUNNER_LABEL_VALUE = "runner";
  String STREAMS_SVC_ZOMBIE_LABEL_VALUE = "zombie";
  String STREAMS_SVC_CR_LABEL_VALUE = "consistent-region-operator";
  /*
   * The record of the checkpoints of a job (a config map) and the Kubernetes Job that deletes them
   * once the job is deleted (CheckpointCleanup).
   */
  String STREAMS_SVC_CHECKPOINT_CLEANUP_LABEL_VALUE = "checkpoint-cleanup";
  /*
   * The config map of the lowest ID a new job may get (JobIds).
   */
  String STREAMS_SVC_JOB_IDS_LABEL_VALUE = "job-ids";

  String STREAMS_PE_LABEL_KEY = GROUP("pe");
  String STREAMS_JOB_LABEL_KEY = GROUP("job");
  String STREAMS_CR_LABEL_KEY = GROUP("cr");
  String STREAMS_LAUNCH_COUNT_LABEL_KEY = GROUP("launch-count");
  String STREAMS_GENERATION_LABEL_KEY = GROUP("generation");
  /*
   * On the checkpoint cleanup of a job: the ID and the UID of the job whose checkpoints it deletes.
   * Not the job label: what selects the resources of a job by its name must not select these, which
   * outlive it.
   */
  String STREAMS_JOB_ID_LABEL_KEY = GROUP("job-id");
  String STREAMS_JOB_UID_LABEL_KEY = GROUP("job-uid");

  String STREAMS_TESTSUITE_LABEL_KEY = GROUP("testsuite");
  String STREAMS_TEST_LABEL_KEY = GROUP("test");

  Integer STREAMS_PE_BASE_PORT = 10000;
  Integer STREAMS_PE_CONSISENT_REGION_PORT = 10001;

  /*
   * The Streams domain of the PEs (STREAMS_DOMAIN_ID; their instance, STREAMS_INSTANCE_ID, is the
   * namespace), and where a PE mounts its job's checkpoint store: the runtime keeps the checkpoints
   * of an operator in <mount path>/<domain>/<instance>/<job ID>/<operator index>.
   */
  String STREAMS_DOMAIN_ID = "kubernetes";
  String STREAMS_CHECKPOINT_MOUNT_PATH = "/checkpoint";

  Integer STREAMS_API_PORT = 10000;
  Integer STREAMS_METRIC_PORT = 9696;

  String STREAMS_APP_NAME_ANNOTATION_KEY = GROUP("applicationName");
  String STREAMS_APP_SCOPE_ANNOTATION_KEY = GROUP("applicationScope");
  String STREAMS_CONTENT_ID_ANNOTATION_KEY = GROUP("contentId");
  String STREAMS_REDIS_CONFIG_ANNOTATION_KEY = GROUP("redisConfig");
  /*
   * On the checkpoint cleanup of a job: the job's name, and the directory it deletes.
   */
  String STREAMS_JOB_NAME_ANNOTATION_KEY = GROUP("jobName");
  String STREAMS_CHECKPOINT_DIRECTORY_ANNOTATION_KEY = GROUP("checkpointDirectory");
  /*
   * On a Job: the widths of the parallel regions of its generation, and for a generation that
   * changes the width of a parallel region, the region and the widths of the generation before.
   */
  String STREAMS_PARALLEL_REGION_WIDTHS_ANNOTATION_KEY = GROUP("parallelRegionWidths");
  String STREAMS_PARALLEL_REGION_CHANGE_ANNOTATION_KEY = GROUP("parallelRegionWidthChange");
  /*
   * On a Job whose generation changes a width live (LiveWidthChanges): the plan (LivePlan, JSON).
   * On a PE that keeps running through it: where the PE is in it (LivePeState, JSON). On a PE: what
   * the runtime of its launch registered (PeRuntime, JSON). On a config map of such a PE: the
   * content it replaced, and the AADL of that content (data key).
   */
  String STREAMS_LIVE_WIDTH_CHANGE_ANNOTATION_KEY = GROUP("liveWidthChange");
  String STREAMS_LIVE_PE_ANNOTATION_KEY = GROUP("liveChange");
  String STREAMS_PE_RUNTIME_ANNOTATION_KEY = GROUP("runtime");
  String STREAMS_PREVIOUS_CONTENT_ID_ANNOTATION_KEY = GROUP("previousContentId");
  String STREAMS_PREVIOUS_AADL_DATA_KEY = "previous.aadl";
  /*
   * On a Job whose bundle comes from an OCI registry: what the bundle is pinned to (BundlePin, JSON),
   * which every PE pod of the job pulls.
   */
  String STREAMS_BUNDLE_ANNOTATION_KEY = GROUP("bundle");
}
