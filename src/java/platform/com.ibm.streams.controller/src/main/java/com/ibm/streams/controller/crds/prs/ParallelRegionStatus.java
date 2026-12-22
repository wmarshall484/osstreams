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

package com.ibm.streams.controller.crds.prs;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import io.fabric8.kubernetes.api.model.KubernetesResource;
import java.math.BigInteger;
import lombok.Getter;
import lombok.Setter;

/*
 * The status of a parallel region, written by the controller through the status subresource. The
 * scale subresource of the CRD reads the width (status.replicas) and the selector from here.
 */
@JsonDeserialize
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ParallelRegionStatus implements KubernetesResource {

  /*
   * The width the running job generation was built with. It follows spec.width once the job has
   * been resubmitted with it.
   */
  @Getter @Setter private BigInteger width;
  /*
   * Label selector of the pods of the processing elements that run the channels of the region.
   */
  @Getter @Setter private String selector;
  /*
   * The metadata.generation of the spec whose width is the width above.
   */
  @Getter @Setter private Long observedGeneration;
  /*
   * Why the last width change asked for could not be applied, if it could not.
   */
  @Getter @Setter private String message;

  public ParallelRegionStatus() {}

  public ParallelRegionStatus(ParallelRegionStatus status) {
    width = status.width;
    selector = status.selector;
    observedGeneration = status.observedGeneration;
    message = status.message;
  }

  @Override
  public String toString() {
    return "{ width="
        + width
        + ", selector='"
        + selector
        + "', observedGeneration="
        + observedGeneration
        + ", message='"
        + message
        + "' }";
  }
}
