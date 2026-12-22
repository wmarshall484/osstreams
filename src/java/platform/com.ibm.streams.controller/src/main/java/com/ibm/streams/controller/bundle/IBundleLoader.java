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

package com.ibm.streams.controller.bundle;

import com.ibm.streams.controller.bundle.oci.BundlePin;
import com.ibm.streams.controller.bundle.oci.PinResolution;
import com.ibm.streams.controller.crds.jobs.BundleSpec;
import java.util.Optional;

public interface IBundleLoader {

  /**
   * The bundle of a job. With a pin (a job from an OCI registry, once submitted), the pinned
   * bundle, whatever the reference names now; without, what the spec names now, and for an OCI
   * registry the pin of what was loaded ({@link Bundle#getPin()}).
   */
  Optional<Bundle> load(BundleSpec bundleSpec, String namespace, Optional<BundlePin> pin);

  /**
   * The pin of the bundle of a job from an OCI registry that was not pinned when it was submitted
   * (an earlier controller submitted it), given positive evidence that it is the bundle the job's
   * PEs run: see {@link com.ibm.streams.controller.bundle.oci.OciBundleLoader#resolvePin}. Not
   * pinned for other bundles.
   */
  default PinResolution resolvePin(
      BundleSpec bundleSpec, String namespace, PinResolution.Evidence evidence) {
    return PinResolution.notPinned("the bundle does not come from an OCI registry");
  }
}
