/* -*- mode: Java; c-basic-offset: 2; indent-tabs-mode: nil; coding: utf-8-unix -*-
 *
 * Copyright © 2017-2018 microBean.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or
 * implied.  See the License for the specific language governing
 * permissions and limitations under the License.
 *
 * Modified for OSStreams: vendored from microbean-kubernetes-controller 0.3.0
 * and ported to fabric8 kubernetes-client 7.x; see package-info.java.
 */

/**
 * Provides classes and interfaces assisting in the writing of Kubernetes controllers.
 *
 * <p>Vendored from microbean-kubernetes-controller 0.3.0 (Apache License 2.0,
 * https://github.com/microbean/microbean-kubernetes-controller). That release only works with
 * kubernetes-client 4.x. Changes for OSStreams:
 *
 * <ul>
 *   <li>{@link org.microbean.kubernetes.controller.Reflector} lists and watches through the
 *       kubernetes-client 7.x {@code Listable}/{@code Watchable} API ({@code ListOptions} with the
 *       last resource version instead of the removed {@code VersionWatchable}), handles {@code
 *       BOOKMARK} events, and implements the {@code WatcherException} variant of {@code
 *       Watcher.onClose}.
 *   <li>{@link org.microbean.kubernetes.controller.Controller} takes a {@code Watchable}
 *       accordingly, and {@link
 *       org.microbean.kubernetes.controller.Controller#awaitInitialConsumption(long,
 *       java.util.concurrent.TimeUnit)} waits until its consumer has processed the first list (the
 *       synchronization of the event queues only waits until the last of its resources is taken).
 *   <li>The event pump thread factory of {@link
 *       org.microbean.kubernetes.controller.EventDistributor} no longer consults the {@code
 *       SecurityManager} (deprecated for removal).
 *   <li>The {@code net.jcip} and {@code org.microbean.development} annotations (documentation only)
 *       were removed.
 * </ul>
 *
 * @author <a href="https://about.me/lairdnelson" target="_parent">Laird Nelson</a>
 * @see org.microbean.kubernetes.controller.Controller
 * @see org.microbean.kubernetes.controller.EventCache
 * @see org.microbean.kubernetes.controller.EventQueueCollection
 * @see org.microbean.kubernetes.controller.EventQueue
 * @see org.microbean.kubernetes.controller.Reflector
 */
package org.microbean.kubernetes.controller;
