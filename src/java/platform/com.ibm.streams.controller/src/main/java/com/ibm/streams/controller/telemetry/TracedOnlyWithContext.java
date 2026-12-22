/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.telemetry;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/*
 * A method of a REST API that the processing elements call again and again for as long as they run:
 * their polls (subscriptions every minute, a consistent region operator's notifications every 5
 * seconds), their name lookups (in loops while a name is not registered), their checkpoint and
 * reset completions and their trigger's drains (one per checkpoint). A request gets a span only
 * when it carries a trace context, or when the API gives it one (a consistent region operator: the
 * region's checkpoint or reset under way): otherwise every PE would make a trace of its own at each
 * call, for as long as it runs. Its duration is measured all the same.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface TracedOnlyWithContext {}
