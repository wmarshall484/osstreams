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

package com.ibm.streams.mock.instance;

import static org.junit.Assert.assertTrue;

import com.ibm.streams.controller.executor.EExecutionCommand;
import com.ibm.streams.controller.executor.IExecutor;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/*
 * An executor that stops the controller at a step, as if its pod was deleted right before it: the
 * step, and every step after it, waits until the controller is stopped, then fails without running.
 */
public class PausingExecutor implements IExecutor {

  /*
   * What a step that the stopped controller would have run throws.
   */
  public static class ControllerStopped extends RuntimeException {
    ControllerStopped(EExecutionCommand command) {
      super("the controller stopped before " + command.getName());
    }
  }

  private final EExecutionCommand pauseAt;
  private final int occurrence;
  private final java.util.concurrent.atomic.AtomicInteger seen;
  private final CountDownLatch paused;
  private final CountDownLatch stopped;

  public PausingExecutor(EExecutionCommand pauseAt) {
    this(pauseAt, 1);
  }

  /* Stops at the occurrence-th time the controller reaches the step (1: the first). */
  public PausingExecutor(EExecutionCommand pauseAt, int occurrence) {
    this.pauseAt = pauseAt;
    this.occurrence = occurrence;
    this.seen = new java.util.concurrent.atomic.AtomicInteger();
    this.paused = new CountDownLatch(1);
    this.stopped = new CountDownLatch(1);
  }

  @Override
  public void setProperties(Properties properties) {}

  @Override
  public void execute(EExecutionCommand command, Runnable fun) {
    if (command == pauseAt && seen.incrementAndGet() >= occurrence) {
      paused.countDown();
    }
    if (paused.getCount() == 0) {
      try {
        stopped.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      throw new ControllerStopped(command);
    }
    fun.run();
  }

  /*
   * Wait until the controller reached the step.
   */
  public void awaitPause(long seconds) {
    try {
      assertTrue(
          "the controller did not reach " + pauseAt.getName(),
          paused.await(seconds, TimeUnit.SECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  void stop() {
    stopped.countDown();
  }
}
