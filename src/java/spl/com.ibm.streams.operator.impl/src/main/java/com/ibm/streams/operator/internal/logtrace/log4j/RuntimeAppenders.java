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

package com.ibm.streams.operator.internal.logtrace.log4j;

import com.ibm.streams.operator.internal.logtrace.Log;
import com.ibm.streams.operator.internal.logtrace.MessageSender;
import com.ibm.streams.operator.internal.logtrace.Trace;
import java.util.function.Supplier;

/**
 * The SPL trace and log appenders that log4j.properties configures in a processing element.
 *
 * <p>log4j creates the appenders of a configuration file from class names. reload4j loads those
 * classes only through its own class loader (log4j 1.2.17 tried the thread context class loader
 * first), and in a PE that is the operator API class loader, which cannot see the JNI runtime
 * classes that send the messages to the C++ runtime. So the runtime registers how to create its
 * message senders here, before log4j reads its configuration, and log4j creates the appender
 * classes below, which its class loader can see.
 */
public final class RuntimeAppenders {

  private static volatile Supplier<? extends MessageSender<Trace>> traceSenders;
  private static volatile Supplier<? extends MessageSender<Log>> logSenders;

  private RuntimeAppenders() {}

  /**
   * Register the message senders and name the appender classes in the system properties that
   * log4j.properties reads. Must be called before log4j is initialized.
   */
  public static void register(
      Supplier<? extends MessageSender<Trace>> traceSenders,
      Supplier<? extends MessageSender<Log>> logSenders) {
    RuntimeAppenders.traceSenders = traceSenders;
    RuntimeAppenders.logSenders = logSenders;
    System.setProperty(TraceAppender.APPENDER_PROPERTY, SPLTrace.class.getName());
    System.setProperty(LogAppender.APPENDER_PROPERTY, SPLLog.class.getName());
  }

  /** Appender to the SPL trace facility. */
  public static final class SPLTrace extends TraceAppender {
    public SPLTrace() {
      super(traceSenders.get());
    }
  }

  /** Appender to the SPL log facility. */
  public static final class SPLLog extends LogAppender {
    public SPLLog() {
      super(logSenders.get());
    }
  }
}
