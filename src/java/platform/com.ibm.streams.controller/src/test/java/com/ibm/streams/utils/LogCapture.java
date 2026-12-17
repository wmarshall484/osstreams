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

package com.ibm.streams.utils;

import static org.junit.Assert.fail;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.apache.log4j.AppenderSkeleton;
import org.apache.log4j.Level;
import org.apache.log4j.LogManager;
import org.apache.log4j.spi.LoggingEvent;
import org.junit.rules.ExternalResource;

/*
 * Collects the errors that the code under test logs, to check that there is none.
 */
public class LogCapture extends ExternalResource {

  private final List<LoggingEvent> errors = new CopyOnWriteArrayList<>();
  /* Every message logged, with its exception, for the checks that a secret is never logged. */
  private final List<String> messages =
      java.util.Collections.synchronizedList(new java.util.ArrayList<>());

  private final AppenderSkeleton appender =
      new AppenderSkeleton() {
        @Override
        protected void append(LoggingEvent event) {
          if (event.getLevel().isGreaterOrEqual(Level.ERROR)) {
            errors.add(event);
          }
          messages.add(describe(event));
        }

        @Override
        public void close() {}

        @Override
        public boolean requiresLayout() {
          return false;
        }
      };

  @Override
  protected void before() {
    LogManager.getRootLogger().addAppender(appender);
  }

  @Override
  protected void after() {
    LogManager.getRootLogger().removeAppender(appender);
  }

  public void clear() {
    errors.clear();
    messages.clear();
  }

  /*
   * Fail if a message logged so far has the text (a secret: the failure does not quote it).
   */
  public void assertNotLogged(String what, String secret) {
    synchronized (messages) {
      var n = messages.stream().filter(m -> m.contains(secret)).count();
      if (n > 0) {
        fail(n + " message(s) logged have " + what);
      }
    }
  }

  /* How many messages logged so far have the text. */
  public long countLogged(String text) {
    synchronized (messages) {
      return messages.stream().filter(m -> m.contains(text)).count();
    }
  }

  private static String describe(LoggingEvent event) {
    var info = event.getThrowableInformation();
    var throwable = info == null ? "" : " " + info.getThrowable();
    return event.getLoggerName() + ": " + event.getRenderedMessage() + throwable;
  }

  private static boolean thrown(LoggingEvent event, Class<? extends Throwable> type) {
    var info = event.getThrowableInformation();
    for (var t = info == null ? null : info.getThrowable(); t != null; t = t.getCause()) {
      if (type.isInstance(t)) {
        return true;
      }
    }
    return false;
  }

  /*
   * Fail if an error was logged, other than those the predicate accepts.
   */
  public void assertNoError(Predicate<LoggingEvent> accepted) {
    var unexpected =
        errors.stream()
            .filter(accepted.negate())
            .map(LogCapture::describe)
            .collect(Collectors.toList());
    if (!unexpected.isEmpty()) {
      fail("errors logged:\n  " + String.join("\n  ", unexpected));
    }
  }

  /*
   * Fail if a NullPointerException was logged.
   */
  public void assertNoNullPointerException() {
    var npes =
        errors.stream()
            .filter(
                e ->
                    thrown(e, NullPointerException.class)
                        || e.getRenderedMessage().contains("NullPointerException"))
            .map(LogCapture::describe)
            .collect(Collectors.toList());
    if (!npes.isEmpty()) {
      fail("NullPointerException logged:\n  " + String.join("\n  ", npes));
    }
  }

  public static Predicate<LoggingEvent> thrownBy(Class<? extends Throwable> type) {
    return event -> thrown(event, type);
  }

  /*
   * A reconnect of a watch that fabric8 tries after its client's executor shut down: logged when a
   * test stops a controller while one of its watches reconnects ("Exception in reconnect",
   * RejectedExecutionException). Accept it wherever a test stops a controller.
   */
  public static Predicate<LoggingEvent> watchReconnectRejected() {
    return event ->
        event.getLoggerName().startsWith("io.fabric8.kubernetes.client.")
            && thrown(event, java.util.concurrent.RejectedExecutionException.class);
  }
}
