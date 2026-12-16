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

package com.ibm.streams.controller.instance.rest;

import com.ibm.streams.controller.instance.IStreamsInstance;
import com.ibm.streams.controller.instance.rest.providers.ImportedStreamsTypeWriter;
import com.ibm.streams.controller.instance.rest.providers.StreamPropertiesTypeWriter;
import com.ibm.streams.controller.instance.rest.providers.StreamPropertyNamesTypeWriter;
import com.ibm.streams.controller.instance.rest.providers.StreamPropertyTypeWriter;
import com.ibm.streams.controller.instance.rest.services.EndpointsService;
import com.ibm.streams.controller.instance.rest.services.StateService;
import com.ibm.streams.controller.instance.rest.services.SubscriptionsService;
import com.ibm.streams.controller.telemetry.RestApiTelemetry;
import org.glassfish.jersey.jackson.JacksonFeature;
import org.glassfish.jersey.server.ResourceConfig;

public class StreamsResourceConfig extends ResourceConfig {

  /**
   * @param instance the Streams instance the API serves
   * @param ns the namespace of the instance
   * @param token the instance's token; every request must carry it or the token of a job of the
   *     instance ({@code Authorization: Bearer}), and a job's token reaches its own job only
   */
  public StreamsResourceConfig(IStreamsInstance instance, String ns, ApiToken token) {
    register(new ApiTokenFilter(token, instance.getJobTokenRegistry()::authenticate));
    var jobs = instance.getJobStore();
    register(
        new JobScopeFilter(name -> jobs.getJobWithName(name).map(j -> j.getMetadata().getUid())));
    register(JacksonFeature.class);
    register(EndpointsService.class);
    register(SubscriptionsService.class);
    register(StateService.class);
    register(new StreamsBinder(instance, ns));
    register(IllegalArgumentExceptionProvider.class);
    register(NotFoundExceptionProvider.class);
    register(ImportedStreamsTypeWriter.class);
    register(StreamPropertyNamesTypeWriter.class);
    register(StreamPropertiesTypeWriter.class);
    register(StreamPropertyTypeWriter.class);
    register(restApiTelemetry());
  }

  /* The spans and the durations of the requests, when telemetry is on: who called, not the token. */
  public static RestApiTelemetry restApiTelemetry() {
    return new RestApiTelemetry(ApiPrincipal.PROPERTY, StreamsResourceConfig::caller);
  }

  /*
   * The same, for an API that gives the requests of its TracedOnlyWithContext methods a parent of
   * its own (a consistent region operator: the region's checkpoint or reset under way).
   */
  public static RestApiTelemetry restApiTelemetry(
      java.util.function.Function<
              javax.ws.rs.core.MultivaluedMap<String, String>,
              java.util.Optional<io.opentelemetry.context.Context>>
          parents) {
    return new RestApiTelemetry(ApiPrincipal.PROPERTY, StreamsResourceConfig::caller, parents);
  }

  private static String caller(Object principal) {
    return ((ApiPrincipal) principal).isAdmin() ? "instance" : "job";
  }
}
