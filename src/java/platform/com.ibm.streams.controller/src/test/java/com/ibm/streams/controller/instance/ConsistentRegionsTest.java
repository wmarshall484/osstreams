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

package com.ibm.streams.controller.instance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.instance.utils.JobUtils;
import com.ibm.streams.mock.MockEnvironment;
import com.ibm.streams.mock.instance.MockResource;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import java.util.stream.Collectors;
import org.junit.Rule;
import org.junit.Test;

public class ConsistentRegionsTest {

  @Rule public MockResource mock = new MockResource();

  @Test
  public void parseConsistentRegionApplication() {
    Job job = JobUtils.makeJob("test", "apps.consistent.ConsistentRegion.sab", 1);
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted("test", 600);
    assertEquals(1, mock.getCRClient().list().getItems().size());
    assertEquals(1, mock.getCROClient().list().getItems().size());
    assertNotNull(mock.getDeployment("test-consistent-region-operator"));
  }

  /*
   * The consistent region operator checks the token of the REST API, which the PEs send to its API
   * too: it gets it from the API's secret, a reference to the secret, never the value.
   */
  @Test
  public void operatorApiToken() {
    Job job = JobUtils.makeJob("crtoken", "apps.consistent.ConsistentRegion.sab", 1);
    mock.getJobClient().resource(job).createOr(NonDeletingOperation::update);
    mock.assertJobSubmitted("crtoken", 600);
    var deployment = mock.getDeployment("crtoken-consistent-region-operator");
    assertNotNull(deployment);
    var containers = deployment.getSpec().getTemplate().getSpec().getContainers();
    assertEquals(1, containers.size());
    var token =
        containers.get(0).getEnv().stream()
            .filter(e -> e.getName().equals("STREAMS_API_TOKEN"))
            .collect(Collectors.toList());
    assertEquals(1, token.size());
    assertNull(token.get(0).getValue());
    var ref = token.get(0).getValueFrom().getSecretKeyRef();
    assertEquals(MockEnvironment.API_SECRET, ref.getName());
    assertEquals("token", ref.getKey());
  }
}
