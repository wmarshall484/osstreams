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

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import io.fabric8.kubernetes.api.model.KubernetesResource;
import java.math.BigInteger;
import lombok.Getter;
import lombok.Setter;

@JsonDeserialize
public class ParallelRegionSpec implements KubernetesResource {

  @Getter @Setter private BigInteger index;
  @Getter @Setter private String alias;
  @Getter @Setter private BigInteger width;
  /*
   * How a width change is applied: Restart (the default: the job is resubmitted and the PEs whose
   * AADL changes are launched again) or Live (a scale-up keeps the running PEs where the region
   * allows it, see LiveWidthChanges; anything else is a restart).
   */
  @Getter @Setter private String widthChange;
  /*
   * The width the region may grow to without launching the PEs that hold its split again: their
   * port tables have room for it. At least max(16, 2 x width) (LiveWidthChanges.splitCapacity).
   */
  @Getter @Setter private BigInteger maxWidth;
  /*
   * How long a live width change may take before it completes as a restart.
   */
  @Getter @Setter private Integer activationTimeoutSeconds;

  public static final String WIDTH_CHANGE_RESTART = "Restart";
  public static final String WIDTH_CHANGE_LIVE = "Live";

  public ParallelRegionSpec() {}

  public ParallelRegionSpec(ParallelRegionSpec spec) {
    index = spec.index;
    alias = spec.alias;
    width = spec.width;
    widthChange = spec.widthChange;
    maxWidth = spec.maxWidth;
    activationTimeoutSeconds = spec.activationTimeoutSeconds;
  }

  /*
   * True if width changes of the region may keep the running PEs.
   */
  public boolean isLive() {
    return WIDTH_CHANGE_LIVE.equals(widthChange);
  }
}
