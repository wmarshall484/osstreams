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

package com.ibm.streams.controller.crds.prs;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_GENERATION_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_JOB_LABEL_KEY;

import com.ibm.streams.controller.crds.jobs.Job;
import java.math.BigInteger;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

public class ParallelRegionStore extends ConcurrentHashMap<Object, ParallelRegion> {

  public void put(ParallelRegion pr) {
    put(pr.getMetadata().getName(), pr);
  }

  public long countParallelRegionsWithJob(Job job) {
    var jobName = job.getMetadata().getName();
    var jobGenerationId = job.getSpec().getGenerationId().toString();
    return values().stream()
        .filter(pr -> pr.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY).equals(jobName))
        .filter(
            pr ->
                pr.getMetadata()
                    .getLabels()
                    .get(STREAMS_GENERATION_LABEL_KEY)
                    .equals(jobGenerationId))
        .count();
  }

  public Optional<ParallelRegion> getParallelRegionWithAlias(String jobName, String alias) {
    return values().stream()
        .filter(pr -> pr.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY).equals(jobName))
        .filter(pr -> pr.getSpec().getAlias().equals(alias))
        .findAny();
  }

  public Optional<ParallelRegion> getParallelRegionWithJobAndAlias(Job job, String alias) {
    var jobName = job.getMetadata().getName();
    var jobGenerationId = job.getSpec().getGenerationId().toString();
    return values().stream()
        .filter(pr -> pr.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY).equals(jobName))
        .filter(
            pr ->
                pr.getMetadata()
                    .getLabels()
                    .get(STREAMS_GENERATION_LABEL_KEY)
                    .equals(jobGenerationId))
        .filter(pr -> pr.getSpec().getAlias().equals(alias))
        .findFirst();
  }

  /*
   * The parallel region of a job (whatever its generation, but not a leftover of an earlier job of
   * the same name) with an alias.
   */
  public Optional<ParallelRegion> getParallelRegionOfJob(Job job, String alias) {
    var jobName = job.getMetadata().getName();
    var jobUid = job.getMetadata().getUid();
    return values().stream()
        .filter(pr -> jobName.equals(pr.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY)))
        .filter(pr -> alias.equals(pr.getSpec().getAlias()))
        .filter(
            pr ->
                pr.getMetadata().getOwnerReferences().stream()
                    .anyMatch(or -> or.getUid().equals(jobUid)))
        .findFirst();
  }

  /*
   * The parallel regions of a job, whatever their generation.
   */
  public List<ParallelRegion> getParallelRegionsWithJobName(String jobName) {
    return values().stream()
        .filter(pr -> jobName.equals(pr.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY)))
        .sorted(Comparator.comparing(pr -> pr.getMetadata().getName()))
        .collect(Collectors.toList());
  }

  Optional<ParallelRegion> getParallelRegionWithName(String name) {
    return values().stream().filter(pr -> pr.getMetadata().getName().equals(name)).findFirst();
  }

  Map<String, BigInteger> getParallelRegionWidthsForJob(String jobName) {
    return values().stream()
        .filter(pr -> pr.getMetadata().getLabels().get(STREAMS_JOB_LABEL_KEY).equals(jobName))
        .map(ParallelRegion::getSpec)
        .collect(Collectors.toMap(ParallelRegionSpec::getAlias, ParallelRegionSpec::getWidth));
  }
}
