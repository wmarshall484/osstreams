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

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class BundleUtils {

  private static final Logger LOGGER = LoggerFactory.getLogger(BundleUtils.class);

  /*
   * Same as the defaults of the OkHttp client this used before: follow redirects, 10 s to connect
   * and to receive the response.
   */
  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  private static HttpRequest.Builder newRequest(String url) {
    return HttpRequest.newBuilder(URI.create(url))
        .timeout(TIMEOUT)
        .header("Accept", "application/vnd.github.v3.raw");
  }

  private static Optional<byte[]> loadBundleFromGithub(HttpRequest request) {
    Optional<byte[]> result = Optional.empty();
    /*
     * Try to fetch the bundle.
     */
    try {
      var client =
          HttpClient.newBuilder()
              .followRedirects(HttpClient.Redirect.NORMAL)
              .connectTimeout(TIMEOUT)
              .build();
      var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
      /*
       * Load the bundle.
       */
      if (response.statusCode() >= 200 && response.statusCode() < 300) {
        result = Optional.of(response.body());
      } else {
        LOGGER.error("GET {} failed ({})", request.uri(), response.statusCode());
      }
    } catch (IOException e) {
      LOGGER.error("GET {} failed", request.uri());
      e.printStackTrace();
    } catch (InterruptedException e) {
      LOGGER.error("GET {} interrupted", request.uri());
      Thread.currentThread().interrupt();
    }
    /*
     * Return the result.
     */
    return result;
  }

  /*
   * The bundle of a GitHub URL (a token, if not null, authenticates the request), stored in the
   * repository under its name; with IfNotPresent, the bundle the repository holds under that name,
   * if any.
   */
  public static Optional<byte[]> loadBundleFromGithub(
      String name,
      String url,
      String token,
      EBundlePullPolicy pullPolicy,
      IBundleRepository repository) {
    /*
     * Evaluate the pull policy.
     */
    if (pullPolicy == EBundlePullPolicy.IfNotPresent) {
      var present = repository.get(name);
      if (present.isPresent()) {
        LOGGER.info("Bundle {} already present in the repository", name);
        return present;
      }
    }
    /*
     * Perform the request.
     */
    var builder = newRequest(url);
    if (token != null) {
      builder.header("Authorization", "token " + token);
    }
    var result = loadBundleFromGithub(builder.build());
    result.ifPresent(
        v -> {
          LOGGER.info("Bundle {} successfully loaded from {}", name, url);
          repository.put(name, v);
        });
    return result;
  }
}
