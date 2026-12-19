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

package com.ibm.streams.controller.crds.pes;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_CONTENT_ID_ANNOTATION_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_LIVE_PE_ANNOTATION_KEY;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.fabric8.kubernetes.api.model.Pod;
import java.util.Optional;
import lombok.Getter;
import lombok.Setter;

/*
 * Where a PE that keeps running through a live width change is in it: the annotation
 * streams.ibm.com/liveChange of the PE (LiveWidthChanges). While it is there, the PE's
 * spec.contentId is the content the change goes to, and its pod may still be the one launched with
 * the content it comes from: that pod is the PE's launch all the same.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class LivePeState {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  /* The generation of the job that changes the width. */
  @Getter @Setter private String changeId;
  /* The content the PE ran before the change. */
  @Getter @Setter private String from;
  /* The last phase the PE applied: none, prepare, activate, commit, revert. */
  @Getter @Setter private String applied;

  public LivePeState() {}

  public LivePeState(String changeId, String from, String applied) {
    this.changeId = changeId;
    this.from = from;
    this.applied = applied;
  }

  public String toJson() {
    try {
      return MAPPER.writeValueAsString(this);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  public static Optional<LivePeState> of(ProcessingElement pe) {
    var annotations = pe.getMetadata().getAnnotations();
    var value = annotations == null ? null : annotations.get(STREAMS_LIVE_PE_ANNOTATION_KEY);
    if (value == null) {
      return Optional.empty();
    }
    try {
      return Optional.of(MAPPER.readValue(value, LivePeState.class));
    } catch (JsonProcessingException e) {
      return Optional.empty();
    }
  }

  /*
   * True if the pod is of the PE's current launch as far as its content goes: it was launched with
   * the PE's content, or with the content a live width change of the PE comes from.
   */
  public static boolean podHasContentOf(ProcessingElement pe, Pod pod) {
    var annotations = pod.getMetadata().getAnnotations();
    var podContent = annotations == null ? null : annotations.get(STREAMS_CONTENT_ID_ANNOTATION_KEY);
    if (podContent == null) {
      return false;
    }
    if (podContent.equals(pe.getSpec().getContentId())) {
      return true;
    }
    return of(pe).map(s -> podContent.equals(s.getFrom())).orElse(false);
  }
}
