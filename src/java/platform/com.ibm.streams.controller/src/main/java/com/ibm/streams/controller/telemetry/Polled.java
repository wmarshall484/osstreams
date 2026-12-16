/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.telemetry;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/*
 * A method of a REST API that the processing elements poll (every PE, every few seconds or every
 * minute, for as long as it runs): its requests get a span only when they carry a trace context,
 * so that the polls do not drown the traces. Their duration is measured all the same.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Polled {}
