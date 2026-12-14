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
import java.util.Optional;
import lombok.Getter;

public class Bundle {

  @Getter private final String name;
  @Getter private final byte[] content;
  /* For a bundle from an OCI registry: what pins it (the digests of its manifest and of itself). */
  @Getter private final Optional<BundlePin> pin;

  Bundle(String name) {
    this(name, null, null);
  }

  Bundle(String name, byte[] content) {
    this(name, content, null);
  }

  Bundle(String name, byte[] content, BundlePin pin) {
    this.name = name;
    this.content = content;
    this.pin = Optional.ofNullable(pin);
  }
}
