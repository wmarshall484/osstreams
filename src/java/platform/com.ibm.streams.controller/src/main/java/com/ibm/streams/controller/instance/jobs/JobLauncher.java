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

package com.ibm.streams.controller.instance.jobs;

import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_BUNDLE_ANNOTATION_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_CONTENT_ID_ANNOTATION_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_PARALLEL_REGION_CHANGE_ANNOTATION_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_PARALLEL_REGION_WIDTHS_ANNOTATION_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceCommons.STREAMS_PE_LABEL_KEY;
import static com.ibm.streams.controller.crds.ICustomResourceEvents.BUNDLE_NOT_PINNED;
import static com.ibm.streams.controller.crds.ICustomResourceEvents.BUNDLE_PIN_IGNORED;
import static com.ibm.streams.controller.crds.jobs.EJobSubmissionStatus.Submitting;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ibm.streams.control.internal.server.consistent.ConsistentRegion;
import com.ibm.streams.controller.bundle.oci.BundlePin;
import com.ibm.streams.controller.bundle.oci.OciReference;
import com.ibm.streams.controller.bundle.oci.PinResolution;
import com.ibm.streams.controller.crds.cros.ConsistentRegionOperatorFactory;
import com.ibm.streams.controller.crds.crs.ConsistentRegionFactory;
import com.ibm.streams.controller.crds.exports.ExportFactory;
import com.ibm.streams.controller.crds.exports.ExportStore;
import com.ibm.streams.controller.crds.exports.IExportCoordinator;
import com.ibm.streams.controller.crds.hostpools.HostPoolFactory;
import com.ibm.streams.controller.crds.imports.IImportCoordinator;
import com.ibm.streams.controller.crds.imports.ImportFactory;
import com.ibm.streams.controller.crds.imports.ImportStore;
import com.ibm.streams.controller.crds.jobs.EJobSubmissionStatus;
import com.ibm.streams.controller.crds.jobs.Job;
import com.ibm.streams.controller.crds.jobs.JobFactory;
import com.ibm.streams.controller.crds.jobs.JobStatisticsSpec;
import com.ibm.streams.controller.crds.pes.PlacementSpec;
import com.ibm.streams.controller.crds.pes.ProcessingElementFactory;
import com.ibm.streams.controller.crds.pes.ProcessingElementSpec;
import com.ibm.streams.controller.crds.pes.ProcessingElementStore;
import com.ibm.streams.controller.crds.pes.instance.IProcessingElementCoordinator;
import com.ibm.streams.controller.crds.prs.IParallelRegionCoordinator;
import com.ibm.streams.controller.crds.prs.ParallelRegionFactory;
import com.ibm.streams.controller.crds.prs.ParallelRegionStore;
import com.ibm.streams.controller.executor.EExecutionCommand;
import com.ibm.streams.controller.executor.IExecutor;
import com.ibm.streams.controller.instance.broker.ImportExportCommons;
import com.ibm.streams.controller.instance.sam.ADLUtils;
import com.ibm.streams.controller.instance.sam.InputPortLabel;
import com.ibm.streams.controller.k8s.configmaps.ConfigMapFactory;
import com.ibm.streams.controller.k8s.configmaps.ConfigMapStore;
import com.ibm.streams.controller.k8s.pods.NodeAffinityMaker;
import com.ibm.streams.controller.k8s.services.IServiceCoordinator;
import com.ibm.streams.controller.k8s.services.ServiceFactory;
import com.ibm.streams.controller.k8s.services.ServiceStore;
import com.ibm.streams.controller.k8s.utils.ConfigMapUtils;
import com.ibm.streams.controller.k8s.utils.ProtectedSecrets;
import com.ibm.streams.controller.k8s.utils.ResourceRequirementsUtils;
import com.ibm.streams.controller.tls.DataPlaneTls;
import com.ibm.streams.controller.utils.CommonEnvironment;
import com.ibm.streams.controller.utils.ObjectUtils;
import com.ibm.streams.instance.sam.model.InputPort;
import com.ibm.streams.instance.sam.model.OutputPort;
import io.fabric8.kubernetes.api.model.ResourceRequirements;
import java.io.StringWriter;
import java.math.BigInteger;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.apache.commons.codec.digest.DigestUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class JobLauncher {

  private static final Logger LOGGER = LoggerFactory.getLogger(JobLauncher.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final TypeReference<Map<String, BigInteger>> WIDTHS =
      new TypeReference<Map<String, BigInteger>>() {};

  private final ConfigMapFactory cmFactory;
  private final ConfigMapStore cmStore;
  private final ExportFactory expFactory;
  private final ExportStore expStore;
  private final IExportCoordinator expCoordinator;
  private final ImportFactory impFactory;
  private final ImportStore impStore;
  private final IImportCoordinator impCoordinator;
  private final HostPoolFactory hpFactory;
  private final ParallelRegionFactory prFactory;
  private final ParallelRegionStore prStore;
  private final IParallelRegionCoordinator prCoordinator;
  private final ProcessingElementFactory peFactory;
  private final ProcessingElementStore peStore;
  private final IProcessingElementCoordinator peCoordinator;
  private final ConsistentRegionFactory crFactory;
  private final ConsistentRegionOperatorFactory consistentRegionOperatorFactory;
  private final JobFactory jobFactory;
  private final ServiceFactory svcFactory;
  private final ServiceStore svcStore;
  private final IServiceCoordinator svcCoordinator;
  private final JobBridge jobBridge;
  private final IExecutor executor;
  private final Map<String, JobModelContext> transitionalContexts;
  private final Map<String, Map<String, BigInteger>> appliedWidths;
  /*
   * Jobs that the controller found when it started and has not resumed yet (JobRecovery).
   */
  private final Set<String> resuming;
  private final CommonEnvironment env;
  private final JobTokens jobTokens;
  private final DataPlaneTls dataPlaneTls;

  public JobLauncher(
      JobFactory jobFactory,
      ExportFactory expFactory,
      ExportStore expStore,
      IExportCoordinator expCoordinator,
      ImportFactory impFactory,
      ImportStore impStore,
      IImportCoordinator impCoordinator,
      HostPoolFactory hpFactory,
      ParallelRegionFactory prFactory,
      ParallelRegionStore prStore,
      IParallelRegionCoordinator prCoordinator,
      ProcessingElementFactory peFactory,
      ProcessingElementStore peStore,
      IProcessingElementCoordinator peCoordinator,
      ConsistentRegionFactory crFactory,
      ConsistentRegionOperatorFactory consistentRegionOperatorFactory,
      ConfigMapFactory cmFactory,
      ConfigMapStore cmStore,
      ServiceFactory svcFactory,
      ServiceStore svcStore,
      IServiceCoordinator svcCoordinator,
      IExecutor executor,
      CommonEnvironment env,
      JobTokens jobTokens,
      DataPlaneTls dataPlaneTls) {
    this.cmFactory = cmFactory;
    this.cmStore = cmStore;
    this.expFactory = expFactory;
    this.expStore = expStore;
    this.expCoordinator = expCoordinator;
    this.impFactory = impFactory;
    this.impStore = impStore;
    this.impCoordinator = impCoordinator;
    this.hpFactory = hpFactory;
    this.prFactory = prFactory;
    this.prStore = prStore;
    this.prCoordinator = prCoordinator;
    this.peFactory = peFactory;
    this.peStore = peStore;
    this.peCoordinator = peCoordinator;
    this.crFactory = crFactory;
    this.consistentRegionOperatorFactory = consistentRegionOperatorFactory;
    this.jobFactory = jobFactory;
    this.svcFactory = svcFactory;
    this.svcStore = svcStore;
    this.svcCoordinator = svcCoordinator;
    this.executor = executor;
    this.transitionalContexts = new ConcurrentHashMap<>();
    this.appliedWidths = new ConcurrentHashMap<>();
    this.resuming = ConcurrentHashMap.newKeySet();
    /*
     * Grab settings from our environment. Our environment object knows if we are in test or not.
     */
    this.env = env;
    this.jobTokens = jobTokens;
    this.dataPlaneTls = dataPlaneTls;
    /*
     * The JobBridge knows about both the Kube, CRD kind of "Job" and the SAM, Pipeline model
     * kind of "Job." On this side of the bridge, we only know about the CRD kind of "Job."
     */
    this.jobBridge = new JobBridge(env);
  }

  private void addConfigMaps(Job job, JobModelContext context) {
    /*
     * The job's config map. A generation submitted again keeps it: its PEs may run with its
     * certificate.
     */
    if (!cmFactory.hasConfigMap(job)) {
      addJobConfigMap(job, context);
    }
    /*
     * Add per-pe config maps.
     */
    context
        .getAadls()
        .forEach(
            (id, aadl) -> {
              var hash = DigestUtils.sha256Hex(aadl);
              var name = JobUtils.getProcessingElementName(job, id);
              cmFactory.addConfigMap(job, name, id, aadl, hash);
            });
  }

  private void addJobConfigMap(Job job, JobModelContext context) {
    /*
     * Build the properties object.
     */
    var portLabels = context.getPortLabels();
    Properties props = new Properties();
    portLabels.forEach(
        (k, v) -> v.forEach(l -> props.setProperty(l.getOperatorPortLabel(), l.getPePortLabel())));
    /*
     * Try to create the config map.
     */
    try {
      StringWriter writer = new StringWriter();
      props.store(writer, "Operator port labels");
      /*
       * Build the config map.
       */
      HashMap<String, String> data = new HashMap<>();
      /*
       * No key here: the transport's TLS certificate of a job is in a secret of its own, which
       * its PEs alone mount (DataPlaneTls).
       */
      /*
       * Populate the config map.
       */
      data.put("operator_port_labels.properties", writer.toString());
      /*
       * Build owner reference.
       */
      cmFactory.addConfigMap(job, data);
    } catch (Exception e) {
      LOGGER.error(e.getMessage());
    }
  }

  private void addServices(Job job, JobModelContext context) {
    context.getPortLabels().forEach((k, v) -> addService(job, k, v));
  }

  private void addService(Job job, BigInteger peId, List<InputPortLabel> ports) {
    if (svcStore.getServiceWithJobAndPeId(job, peId).isPresent()) {
      return;
    }
    var old = svcStore.getServiceWithJobPeIdAndPreviousGenerationId(job, peId);
    if (old.isPresent()) {
      this.svcCoordinator.updateService(job, old.get(), ports);
    } else {
      this.svcFactory.addService(job, peId, ports);
    }
  }

  private void addExports(Job job, JobModelContext context) {
    context.getExports().forEach((k, v) -> addExports(job, k, v));
  }

  private void addExports(Job job, BigInteger peId, List<OutputPort> exports) {
    /*
     * First, build a list of the new export names and get the set of existing export names.
     */
    var newExports =
        exports.stream()
            .collect(
                Collectors.toMap(
                    op -> ImportExportCommons.getExportName(job, peId, op), Function.identity()));
    var oldExports =
        expStore.getExportsWithJobAndPreviousGenerationId(job).stream()
            .collect(Collectors.toMap(exp -> exp.getMetadata().getName(), Function.identity()));
    var currentExports =
        expStore.getExportsWithJob(job).stream()
            .map(exp -> exp.getMetadata().getName())
            .collect(Collectors.toSet());
    /*
     * Then, touch the existing exports.
     */
    oldExports.entrySet().stream()
        .filter(e -> newExports.containsKey(e.getKey()))
        .forEach(e -> this.expCoordinator.updateExport(job, e.getValue()));
    /*
     * Finally, create new exports.
     */
    newExports.entrySet().stream()
        .filter(e -> !oldExports.containsKey(e.getKey()))
        .filter(e -> !currentExports.contains(e.getKey()))
        .forEach(e -> this.expFactory.addExport(job, peId, e.getValue()));
  }

  private void addImports(Job job, JobModelContext context) {
    context.getImports().forEach((k, v) -> addImports(job, k, v));
  }

  private void addImports(Job job, BigInteger peId, List<InputPort> imports) {
    /*
     * First, build a list of the new export names and get the set of existing export names.
     */
    var newImports =
        imports.stream()
            .collect(
                Collectors.toMap(
                    ip -> ImportExportCommons.getImportName(job, peId, ip), Function.identity()));
    var oldImports =
        impStore.getImportsWithJobAndPreviousGenerationId(job).stream()
            .collect(Collectors.toMap(imp -> imp.getMetadata().getName(), Function.identity()));
    var currentImports =
        impStore.getImportsWithJob(job).stream()
            .map(imp -> imp.getMetadata().getName())
            .collect(Collectors.toSet());
    /*
     * Then, touch the existing exports.
     */
    oldImports.entrySet().stream()
        .filter(e -> newImports.containsKey(e.getKey()))
        .forEach(e -> this.impCoordinator.updateImport(job, e.getValue()));
    /*
     * Finally, create new exports.
     */
    newImports.entrySet().stream()
        .filter(e -> !oldImports.containsKey(e.getKey()))
        .filter(e -> !currentImports.contains(e.getKey()))
        .forEach(e -> this.impFactory.addImport(job, peId, e.getValue()));
  }

  private void addHostPools(Job job, JobModelContext context) {
    context.getHostPools().forEach((k, v) -> this.hpFactory.addHostPool(job, k, v));
  }

  private void addParallelRegions(Job job, JobModelContext context) {
    context
        .getParallelRegions()
        .values()
        .forEach(
            v -> addParallelRegion(job, v, context.getParallelRegionWidths().get(v.getName())));
  }

  /*
   * A parallel region that exists already, from the job's previous generation, only moves to the
   * new generation: its spec.width is the width asked for, which may have changed again since this
   * generation was built.
   */
  private void addParallelRegion(
      Job job, com.ibm.streams.instance.sam.model.topology.ParallelRegion pr, BigInteger width) {
    var old = this.prStore.getParallelRegionOfJob(job, pr.getName());
    if (old.isPresent()) {
      this.prCoordinator.updateParallelRegion(job, old.get());
    } else {
      this.prFactory.addParallelRegion(job, pr, width);
    }
  }

  private void addPes(Job job, JobModelContext context) {
    /*
     * We want to sort our PEs in the order of most-restrictive placement policies first
     * before trying to create pods for them. If we don't, and create pods for them in
     * an arbitrary order, Kube may place pods with less restrictions evenly distributed
     * among the nodes, leaving no viable placement for pods with more restrictions.
     *
     * The most restrictive constraint is host isolation, so we sort PEs with host
     * isolations first. The next most restrictive constraint is the number of
     * exlocations.
     */
    var crRegions = getPeToRegionMap(context.getConsistentRegions());
    var mostRestrictiveFirst =
        Comparator.comparing(
                PlacementSpec::getIsolation, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparingLong(p -> p.getExLocations().size());
    /*
     * For PEs that are not already running, we will create a new spec for them based off
     * of the PE spec given in the job spec. We do this operation first as it is asynchronous.
     * The PEs of the previous generation are moved to this one below. Those of this generation
     * exist when it is submitted again: they are kept.
     */
    var peMap = peStore.getPreviousPesWithJob(job);
    var current = peStore.getPesWithJob(job);
    context.getAadls().entrySet().stream()
        .filter(e -> !peMap.containsKey(e.getKey()))
        .filter(e -> !current.containsKey(e.getKey()))
        .map(
            e ->
                createProcessingElementSpec(
                    job, context, e.getKey(), e.getValue(), crRegions.get(e.getKey())))
        .sorted((e1, e2) -> mostRestrictiveFirst.compare(e1.getPlacement(), e2.getPlacement()))
        .forEach(e -> addPe(job, e));
    /*
     * A PE of this generation whose AADL is not the model's (a model built again differs from the
     * first one): update it as below.
     */
    context.getAadls().entrySet().stream()
        .filter(e -> current.containsKey(e.getKey()))
        .map(
            e ->
                new AbstractMap.SimpleEntry<>(
                    current.get(e.getKey()), DigestUtils.sha256Hex(e.getValue())))
        .filter(e -> !e.getKey().getSpec().getContentId().equals(e.getValue()))
        .forEach(
            e ->
                peCoordinator.updatePeContentIdAndIncrementLaunchCount(
                    job, e.getKey(), e.getValue()));
    /*
     * If any of the PEs are already running and they have the same content ID, update their generation ID.
     * We use the processing element coordinator to do that synchronously.
     */
    context.getAadls().entrySet().stream()
        .filter(e -> peMap.containsKey(e.getKey()))
        .map(
            e ->
                new AbstractMap.SimpleEntry<>(
                    peMap.get(e.getKey()), DigestUtils.sha256Hex(e.getValue())))
        .filter(e -> e.getKey().getSpec().getContentId().equals(e.getValue()))
        .forEach(e -> peCoordinator.touchPe(job, e.getKey()));
    /*
     * If any of the PEs are already running and they have a differing content ID, update their specs.
     * We want to preserve their various states - in particular, launch count and connectivity. We use
     * the processing element coordinator to do that synchronously.
     */
    context.getAadls().entrySet().stream()
        .filter(e -> peMap.containsKey(e.getKey()))
        .map(
            e ->
                new AbstractMap.SimpleEntry<>(
                    peMap.get(e.getKey()), DigestUtils.sha256Hex(e.getValue())))
        .filter(e -> !e.getKey().getSpec().getContentId().equals(e.getValue()))
        .forEach(
            e ->
                peCoordinator.updatePeContentIdAndIncrementLaunchCount(
                    job, e.getKey(), e.getValue()));
  }

  /*
   * Job limits are divided among the PEs. But each PE gets the same requests. The rationale is that
   * the limits are upper limits for the job, but that requests are bare-minimum needed to run the
   * job, and each PE will need that much.
   */
  private ResourceRequirements allocatePeResources(ResourceRequirements resources, long totalPes) {
    var limits = ResourceRequirementsUtils.divideQuantities(resources.getLimits(), totalPes);
    var requests = new HashMap<>(resources.getRequests());
    return new ResourceRequirements(new ArrayList<>(), limits, requests);
  }

  private ProcessingElementSpec createProcessingElementSpec(
      Job job, JobModelContext context, BigInteger peId, String aadl, Set<Integer> crRegions) {
    /*
     * Build the PE spec.
     */
    ProcessingElementSpec spec = new ProcessingElementSpec(job.getSpec().getProcessingElement());
    spec.setId(peId);
    spec.setContentId(DigestUtils.sha256Hex(aadl));
    spec.setBundleName(job.getSpec().getBundle().effectiveName());
    spec.setRestartFailedPod(
        spec.restartFailedPod().orElse(context.getPesIsRestartable().get(peId)));
    spec.setOperators(context.getPesOperatorNames().get(peId));
    /*
     * If there are resources at the job level, then we divide them among the PEs regardless of
     * anything specified anywhere else or any defaults. If we have no job resources, then we
     * use the PE resources. (Note that if the user did not not specify any PE resources in
     * the job spec, this will just re-apply the defaults.)
     */
    var jobResources = job.getSpec().getResources();
    var jobPeResources = job.getSpec().getProcessingElement().getResources();
    var totalPes = job.getSpec().getStatistics().getProcessingElementCount();
    if (jobResources != null) {
      spec.setResources(allocatePeResources(jobResources, totalPes));
    } else {
      spec.setResources(jobPeResources);
    }
    /*
     * Set host constraints.
     */
    spec.getPlacement().setHost(context.getPesHostPlacement().getOrDefault(peId, null));
    spec.getPlacement().setCoLocations(context.getPesHostCoLocations().get(peId));
    spec.getPlacement().setExLocations(context.getPesHostExLocations().get(peId));
    spec.getPlacement().setIsolation(context.getPesHostIsolation().getOrDefault(peId, null));
    spec.getPlacement().setIsolationLabels(context.getPesHostIsolationLabels().get(peId));
    spec.getPlacement()
        .setHostPoolLocation(context.getPesHostPoolLocation().getOrDefault(peId, null));
    /*
     * Set image parameters if empty.
     */
    if (spec.getImagePullPolicy() == null) {
      spec.setImagePullPolicy(job.getSpec().getImagePullPolicy());
    }
    if (spec.getImagePullSecret() == null) {
      spec.setImagePullSecret(job.getSpec().getImagePullSecret());
    }
    /*
     * Add the consistent regions if there are any.
     */
    if (crRegions != null) {
      spec.setRegions(crRegions);
    }
    return spec;
  }

  private void addPe(Job job, ProcessingElementSpec spec) {
    /*
     * Build the pod name.
     */
    String name = JobUtils.getProcessingElementName(job, spec.getId());
    /*
     * Build the pod.
     */
    peFactory.addPe(job, name, spec);
  }

  private void addConsistentRegion(Job job, JobModelContext context) {
    /*
     * Create the consistent region operator
     */
    var crMap = context.getConsistentRegions();
    if (crMap.size() > 0) {
      /*
       * A generation submitted again keeps them: they hold the state of the regions.
       */
      if (!consistentRegionOperatorFactory.hasConsistentRegionOperator(job)) {
        consistentRegionOperatorFactory.addConsistentRegionOperator(job, crMap.size(), env);
      }
      crMap.entrySet().stream()
          .filter(e -> !crFactory.hasConsistentRegion(job, e.getKey()))
          .forEach(e -> crFactory.addConsistentRegion(job, e.getKey(), e.getValue()));
    }
  }

  private Map<BigInteger, Set<Integer>> getPeToRegionMap(Map<Integer, ConsistentRegion> crMap) {
    Map<BigInteger, Set<Integer>> peToRegionsMap = new HashMap<>();
    if (crMap.size() > 0) {
      crMap.forEach(
          (k, v) ->
              v.getPesInRegion()
                  .forEach(
                      p -> {
                        if (peToRegionsMap.containsKey(p)) {
                          peToRegionsMap.get(p).add(k);
                        } else {
                          Set<Integer> regions = new HashSet<>();
                          regions.add(k);
                          peToRegionsMap.put(p, regions);
                        }
                      }));
    }
    return peToRegionsMap;
  }

  /*
   * The counts of the resources of the model, that the job state machine waits for.
   */
  private static JobStatisticsSpec getStatistics(JobModelContext context) {
    var jobStat = new JobStatisticsSpec();
    jobStat.setConfigMapCount(context.getAadls().size());
    jobStat.setConsistentRegionCount(context.getConsistentRegions().size());
    jobStat.setExportCount(context.getExports().values().stream().mapToInt(Collection::size).sum());
    jobStat.setHostPoolCount(context.getHostPools().size());
    jobStat.setImportCount(context.getImports().values().stream().mapToInt(Collection::size).sum());
    jobStat.setParallelRegionCount(context.getParallelRegions().size());
    jobStat.setProcessingElementCount(context.getAadls().size());
    jobStat.setServiceCount(
        context.getAadls().size() + (context.getConsistentRegions().size() > 0 ? 1 : 0));
    return jobStat;
  }

  private static String toJson(Object value) {
    try {
      return MAPPER.writeValueAsString(value);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  /*
   * The annotations from which a controller that starts while this generation is being submitted
   * builds its model again: the widths of the parallel regions, and for a width change the region
   * and the widths of the generation before.
   */
  private static Map<String, String> getGenerationAnnotations(
      JobModelContext context, String region, Map<String, BigInteger> priorWidths) {
    var annotations = new HashMap<String, String>();
    /*
     * The pin of a bundle from a registry: what every later load of the bundle, the controller's
     * and the PE pods', uses. None for other bundles.
     */
    annotations.put(
        STREAMS_BUNDLE_ANNOTATION_KEY, context.getBundlePin().map(BundlePin::toJson).orElse(null));
    annotations.put(
        STREAMS_PARALLEL_REGION_WIDTHS_ANNOTATION_KEY,
        toJson(new TreeMap<>(context.getParallelRegionWidths())));
    if (region == null) {
      annotations.put(STREAMS_PARALLEL_REGION_CHANGE_ANNOTATION_KEY, null);
    } else {
      var change = new TreeMap<String, Object>();
      change.put("region", region);
      change.put("priorWidths", new TreeMap<>(priorWidths));
      annotations.put(STREAMS_PARALLEL_REGION_CHANGE_ANNOTATION_KEY, toJson(change));
    }
    return annotations;
  }

  private void update(
      Job job,
      BigInteger jobId,
      BigInteger generationId,
      EJobSubmissionStatus jobStatus,
      JobModelContext context,
      Map<String, String> annotations)
      throws Exception {
    /*
     * Create the transitional context. It stays until the job is submitted with this generation:
     * width changes asked for meanwhile wait for that.
     */
    var jobName = job.getMetadata().getName();
    var previousWidths = appliedWidths.get(jobName);
    transitionalContexts.put(jobName, context);
    appliedWidths.put(jobName, Map.copyOf(context.getParallelRegionWidths()));
    /*
     * Initialize the job's statistics. The annotation of the job's token secret goes with the
     * others: the update replaces the job's annotations, which may not have it yet.
     */
    var jobStat = getStatistics(context);
    var allAnnotations = new HashMap<String, String>(annotations);
    allAnnotations.putAll(jobTokens.annotations(job));
    allAnnotations.putAll(dataPlaneTls.annotations(job));
    /*
     * Update the job. If that fails, the job keeps running the generation it had.
     */
    try {
      executor.execute(
          EExecutionCommand.UPDATE_JOB,
          () ->
              jobFactory.updateJob(
                  job,
                  jobId,
                  generationId,
                  jobStatus,
                  jobStat,
                  context.getApplicationName(),
                  context.getApplicationScope(),
                  allAnnotations));
    } catch (RuntimeException e) {
      transitionalContexts.remove(jobName);
      if (previousWidths != null) {
        appliedWidths.put(jobName, previousWidths);
      } else {
        appliedWidths.remove(jobName);
      }
      throw e;
    }
  }

  public void addResources(Job job) {
    /*
     * Grab the context.
     */
    var ctx = transitionalContexts.get(job.getMetadata().getName());
    /*
     * Add the kubernetes resources.
     */
    executor.execute(EExecutionCommand.ADD_CONFIGMAPS, () -> addConfigMaps(job, ctx));
    executor.execute(EExecutionCommand.ADD_SERVICES, () -> addServices(job, ctx));
    executor.execute(EExecutionCommand.ADD_HOST_POOLS, () -> addHostPools(job, ctx));
    executor.execute(EExecutionCommand.ADD_EXPORTS, () -> addExports(job, ctx));
    executor.execute(EExecutionCommand.ADD_IMPORTS, () -> addImports(job, ctx));
    executor.execute(EExecutionCommand.ADD_CONSISTENT_REGIONS, () -> addConsistentRegion(job, ctx));
    executor.execute(EExecutionCommand.ADD_PARALLEL_REGIONS, () -> addParallelRegions(job, ctx));
    /*
     * Note that the order in which we add and delete PEs matters. Adding PEs
     * involves looking up the specs for the currently running (old, previous)
     * PEs. They must still exist for us to do so, so we must add the new PEs
     * first, then delete the old ones.
     */
    executor.execute(EExecutionCommand.ADD_PES, () -> addPes(job, ctx));
  }

  public void deleteResources(Job job) {
    executor.execute(EExecutionCommand.DELETE_PES, () -> peFactory.deletePes(job));
    executor.execute(
        EExecutionCommand.DELETE_PARALLEL_REGIONS, () -> prFactory.deleteParallelRegions(job));
    executor.execute(
        EExecutionCommand.DELETE_CONSISTEMT_REGIONS, () -> crFactory.deleteConsistentRegions(job));
    executor.execute(EExecutionCommand.DELETE_IMPORTS, () -> impFactory.deleteImports(job));
    executor.execute(EExecutionCommand.DELETE_EXPORTS, () -> expFactory.deleteExports(job));
    executor.execute(EExecutionCommand.DELETE_HOST_POOLS, () -> hpFactory.deleteHostPools(job));
    executor.execute(EExecutionCommand.DELETE_SERVICES, () -> svcFactory.deleteServices(job));
    executor.execute(EExecutionCommand.DELETE_CONFIGMAPS, () -> cmFactory.deleteConfigMaps(job));
  }

  /*
   * Called when the job is submitted: returns the context of the generation it was submitted with.
   */
  public Optional<JobModelContext> removeJobFromTransitionalContext(String jobName) {
    return Optional.ofNullable(transitionalContexts.remove(jobName));
  }

  /*
   * True while a generation of the job is being submitted: from launch() or updateParallelWidth()
   * until the job's status is Submitted, and while a job found when the controller started waits
   * to be resumed.
   */
  public boolean isSubmitting(String jobName) {
    return transitionalContexts.containsKey(jobName) || resuming.contains(jobName);
  }

  /*
   * Mark a job found when the controller started as waiting to be resumed, or as resumed.
   */
  public void setResuming(String jobName, boolean value) {
    if (value) {
      resuming.add(jobName);
    } else {
      resuming.remove(jobName);
    }
  }

  /*
   * Parallel region alias -> width of the last generation of the job launched by this controller,
   * if it launched one.
   */
  public Optional<Map<String, BigInteger>> getAppliedWidths(String jobName) {
    return Optional.ofNullable(appliedWidths.get(jobName));
  }

  public void launch(Job job, BigInteger jobId) throws Exception {
    /*
     * The job config map is named after the job: it would replace the controller's.
     */
    var jobName = job.getMetadata().getName();
    if (JobIds.NAME.equals(jobName)) {
      throw new IllegalArgumentException(
          "the job name " + jobName + " is reserved: the controller keeps the next job ID there");
    }
    /*
     * A job may not name a secret of the installation: its PEs would mount it, or its bundle's
     * download would send it away. Before the bundle is loaded with the job's credentials.
     */
    ProtectedSecrets.check(job, env);
    /*
     * A job that asks for the transport's security (spec.processingElement.transportSecurityType)
     * gets the installation's data-plane TLS; without it, the job is refused rather than run in
     * clear.
     */
    if (job.getSpec().getProcessingElement() != null
        && job.getSpec().getProcessingElement().hasTransportSecurity()
        && !dataPlaneTls.enabled()) {
      throw new IllegalArgumentException(
          "job "
              + jobName
              + " asks for the transport's security (spec.processingElement"
              + ".transportSecurityType "
              + job.getSpec().getProcessingElement().getTransportSecurityType()
              + "), but the connections between PEs do not use TLS here (the chart's"
              + " tls.dataPlane.enabled)");
    }
    /*
     * Create the job models (logical, topological and final fusion).
     */
    var jobNamespace = job.getMetadata().getNamespace();
    var jobSpec = job.getSpec();
    /*
     * A new job is pinned to what its bundle's reference names now, whatever pin its annotations
     * have (a job copied from another): getGenerationAnnotations records the pin.
     */
    var context = jobBridge.create(jobName, jobNamespace, jobSpec, jobId, Optional.empty());
    /*
     * The tags of its host pools become node labels in the affinity of its PE pods.
     */
    NodeAffinityMaker.validateTags(context.getHostPools());
    validateCheckpointStore(job, context);
    /*
     * The job's token for the REST APIs, in a secret it owns, before it gets its ID: a controller
     * that starts reads it back for every job with an ID. Its PEs and its consistent region
     * operator get it by reference.
     */
    if (jobTokens.enabled()) {
      jobTokens.ensure(job);
    }
    /*
     * The job's data-plane TLS certificate, in a secret it owns, now that it has an ID: its PEs
     * mount it. If it cannot be had now, it is tried again in the background and the PEs wait for
     * it (DataPlaneTls).
     */
    if (dataPlaneTls.enabled()) {
      dataPlaneTls.current(job, jobId);
    }
    /*
     * Since this is the first launch of this job, its generation ID is 0. Its status is the one of
     * a new JobSpec: `Submitting`.
     */
    update(
        job,
        jobId,
        BigInteger.ZERO,
        jobSpec.getStatus(),
        context,
        getGenerationAnnotations(context, null, null));
  }

  /*
   * The operators of a consistent region checkpoint to the job's checkpoint store
   * (spec.processingElement.checkpointDataStore, or the controller's STREAMS_CHECKPOINT_PATH):
   * without one, their PEs would fail as they start, and again at each launch. The job is refused.
   */
  private void validateCheckpointStore(Job job, JobModelContext context) {
    var regions = context.getConsistentRegions().size();
    if (regions == 0 || env.getCheckpointPath().isPresent()) {
      return;
    }
    var store =
        Optional.ofNullable(job.getSpec().getProcessingElement())
            .map(ProcessingElementSpec::getCheckpointDataStore);
    if (store.map(s -> s.getFileSystem() != null || s.getRedis() != null).orElse(false)) {
      return;
    }
    throw new IllegalArgumentException(
        "job "
            + job.getMetadata().getName()
            + " has "
            + regions
            + " consistent region(s) and no checkpoint store: set"
            + " spec.processingElement.checkpointDataStore, e.g. fileSystem.volumeClaim.name, a"
            + " persistent volume claim for the checkpoints");
  }

  /*
   * Resubmit the job with a new width for one of its parallel regions: priorWidths are the widths
   * the job runs with, currWidths the same with the new width of regionName.
   *
   * Jobs with consistent regions are refused: their resubmission would create the consistent
   * region operator a second time and reset the regions' state.
   */
  public void updateParallelWidth(
      Job job,
      String regionName,
      Map<BigInteger, Set<String>> peIdToOperators,
      Map<String, BigInteger> priorWidths,
      Map<String, BigInteger> currWidths)
      throws Exception {
    var jobName = job.getMetadata().getName();
    var jobNamespace = job.getMetadata().getNamespace();
    var width = currWidths.get(regionName);
    if (width == null || width.signum() <= 0) {
      throw new IllegalArgumentException(
          "invalid width " + width + " for parallel region " + regionName + ": the minimum is 1");
    }
    var stats = job.getSpec().getStatistics();
    if (stats != null && stats.getConsistentRegionCount() > 0) {
      throw new UnsupportedOperationException(
          "job "
              + jobName
              + " has consistent regions: the width of its parallel regions cannot change while"
              + " it runs");
    }

    var context =
        jobBridge.updateParallelWidth(
            jobName,
            jobNamespace,
            job.getSpec(),
            regionName,
            peIdToOperators,
            priorWidths,
            currWidths,
            getBundlePin(job));
    reportIgnoredPin(job);
    checkNewPin(job, context);
    NodeAffinityMaker.validateTags(context.getHostPools());
    /*
     * We use the same job ID, but we insist that the job state is `Submitting` - if the job
     * had been fully submitted, this ensures that we add the resources again. We also
     * increment the generation ID.
     */
    var jobId = job.getSpec().getId();
    var generationId = job.getSpec().getGenerationId().add(BigInteger.ONE);
    update(
        job,
        jobId,
        generationId,
        Submitting,
        context,
        getGenerationAnnotations(context, regionName, priorWidths));
  }

  /*
   * The parallel region widths in an annotation of the job, if it has it.
   */
  private static Optional<Map<String, BigInteger>> readWidths(Job job, String key) {
    var annotations = job.getMetadata().getAnnotations();
    var value = annotations == null ? null : annotations.get(key);
    if (value == null) {
      return Optional.empty();
    }
    try {
      return Optional.of(MAPPER.readValue(value, WIDTHS));
    } catch (JsonProcessingException e) {
      LOGGER.warn("Job {}: cannot read annotation {}: {}", job.getMetadata().getName(), key, value);
      return Optional.empty();
    }
  }

  /*
   * The widths of the parallel regions of the job's generation, as the annotation written with the
   * generation gives them.
   */
  public static Optional<Map<String, BigInteger>> getGenerationWidths(Job job) {
    return readWidths(job, STREAMS_PARALLEL_REGION_WIDTHS_ANNOTATION_KEY);
  }

  /* The pin of the job's annotation as written, if it has one that parses. */
  private static Optional<BundlePin> annotatedPin(Job job, boolean log) {
    var annotations = job.getMetadata().getAnnotations();
    var value = annotations == null ? null : annotations.get(STREAMS_BUNDLE_ANNOTATION_KEY);
    if (value == null) {
      return Optional.empty();
    }
    try {
      return Optional.of(BundlePin.parse(value));
    } catch (IllegalArgumentException e) {
      if (log) {
        LOGGER.warn(
            "Job {}: annotation {} is not a bundle pin ({}): {}",
            job.getMetadata().getName(),
            STREAMS_BUNDLE_ANNOTATION_KEY,
            e.getMessage(),
            value);
      }
      return Optional.empty();
    }
  }

  /*
   * Why the pin does not belong to the job's spec.bundle, if it does not: the job's URL must be an
   * oci:// reference of the pin's registry, repository and tag, and if it names a digest, that must
   * be the pin's manifest. A job whose spec.bundle changed, or that is not a job of a registry,
   * never uses the pin.
   */
  public static Optional<String> pinMismatch(Job job, BundlePin pin) {
    var bundle = job.getSpec().getBundle();
    var url = bundle == null ? null : bundle.getUrl();
    if (!OciReference.isOci(url)) {
      return Optional.of("its spec.bundle.url is not an oci:// reference");
    }
    OciReference ref;
    try {
      ref = OciReference.parse(url);
    } catch (IllegalArgumentException e) {
      return Optional.of("spec.bundle.url: " + e.getMessage());
    }
    var pinned = pin.reference();
    if (!ref.registry().equals(pinned.registry())
        || !ref.repository().equals(pinned.repository())
        || !Objects.equals(ref.tag(), pinned.tag())) {
      return Optional.of("the pin is for " + pinned + ", the job names " + ref);
    }
    if (ref.digest() != null && !ref.digest().equals(pin.manifest())) {
      return Optional.of(
          "the pin is for manifest " + pin.manifest() + ", the job names " + ref.digest());
    }
    return Optional.empty();
  }

  /*
   * What the job's bundle is pinned to, if it comes from a registry and the job was submitted by a
   * controller that pins bundles: the annotation streams.ibm.com/bundle, if it is a valid pin of
   * the job's spec.bundle (pinMismatch). Otherwise none (and the job is pinned again, by the rules of
   * jobs that have no pin, at its next load).
   */
  public static Optional<BundlePin> getBundlePin(Job job) {
    var pin = annotatedPin(job, true);
    if (pin.isEmpty()) {
      return pin;
    }
    var mismatch = pinMismatch(job, pin.get());
    if (mismatch.isPresent()) {
      LOGGER.warn(
          "Job {}: its bundle pin is ignored: {}", job.getMetadata().getName(), mismatch.get());
      return Optional.empty();
    }
    return pin;
  }

  /*
   * A warning event on the job if it has a pin annotation that it does not use (invalid, or not of
   * its spec.bundle).
   */
  private void reportIgnoredPin(Job job) {
    var annotations = job.getMetadata().getAnnotations();
    if (annotations == null || !annotations.containsKey(STREAMS_BUNDLE_ANNOTATION_KEY)) {
      return;
    }
    var pin = annotatedPin(job, false);
    var reason =
        pin.isEmpty()
            ? Optional.of("the annotation is not a bundle pin")
            : pinMismatch(job, pin.get());
    reason.ifPresent(
        r ->
            jobFactory.warn(
                job,
                BUNDLE_PIN_IGNORED,
                "The job's bundle pin (annotation "
                    + STREAMS_BUNDLE_ANNOTATION_KEY
                    + ") is ignored: "
                    + r
                    + ". The job is pinned again by the rules of jobs that have no pin."));
  }

  /* The build ID an AADL carries (the bundle's, see ADLUtils.getBuildId). */
  private static final Pattern AADL_BUILD_ID = Pattern.compile("\\bbuildId=\"([^\"]*)\"");

  static Optional<String> aadlBuildId(String aadl) {
    var m = AADL_BUILD_ID.matcher(aadl);
    return m.find() && !m.group(1).isEmpty() ? Optional.of(m.group(1)) : Optional.empty();
  }

  /*
   * The build IDs of the bundles the job's PEs run, from the AADLs of the config maps of its
   * generation and of the one before, and whether one of those AADLs has none (then nothing can
   * vouch for the bundle of its PE).
   */
  static final class RunningBuilds {
    private final Set<String> ids;
    private final boolean unknown;

    RunningBuilds(Set<String> ids, boolean unknown) {
      this.ids = ids;
      this.unknown = unknown;
    }

    Set<String> ids() {
      return ids;
    }

    boolean unknown() {
      return unknown;
    }

    /* The job has no AADL: no PE runs a bundle yet. */
    boolean none() {
      return ids.isEmpty() && !unknown;
    }
  }

  RunningBuilds runningBuilds(Job job) {
    var maps = new ArrayList<>(cmStore.getConfigMapsForJob(job));
    maps.addAll(cmStore.getConfigMapsWithJobAndPreviousGenerationId(job));
    var ids = new TreeSet<String>();
    var unknown = false;
    for (var map : maps) {
      var aadl = ConfigMapUtils.getAadl(map);
      if (aadl == null) {
        continue;
      }
      var id = aadlBuildId(aadl);
      if (id.isPresent()) {
        ids.add(id.get());
      } else {
        unknown = true;
      }
    }
    return new RunningBuilds(ids, unknown);
  }

  /*
   * Why a bundle of that build ID is not known to be the one the job's PEs run, if it is not. A
   * job without AADLs runs nothing yet, so any bundle will do; a job whose AADLs carry no build ID
   * gives no evidence.
   */
  static Optional<String> buildMismatch(RunningBuilds running, Optional<String> buildId) {
    if (running.none()) {
      return Optional.empty();
    }
    if (running.unknown()) {
      return Optional.of("cannot be checked: an AADL of the job's PEs has no build ID");
    }
    if (buildId.isPresent() && running.ids().equals(Set.of(buildId.get()))) {
      return Optional.empty();
    }
    return Optional.of(
        "is build "
            + buildId.orElse("(unknown)")
            + ", the job's PEs run build "
            + String.join(", ", running.ids()));
  }

  /*
   * The positive evidence that a bundle is the one the job's PEs run: its build ID is the one of
   * their AADLs.
   */
  private PinResolution.Evidence evidence(Job job) {
    var running = runningBuilds(job);
    return content -> buildMismatch(running, ADLUtils.getBuildId(content));
  }

  /*
   * A job that has no (valid) pin and whose bundle was loaded for a width change or a resumed
   * submission: the load gives a pin, which the job takes only if the bundle is the one its PEs
   * run (the build ID of their AADLs). Otherwise the pin is dropped and a warning event says why
   * and what to do: the job runs on unpinned, as an earlier controller ran it.
   */
  private void checkNewPin(Job job, JobModelContext context) {
    if (context.getBundlePin().isEmpty() || getBundlePin(job).isPresent()) {
      return;
    }
    var mismatch = buildMismatch(runningBuilds(job), Optional.ofNullable(context.getBuildId()));
    if (mismatch.isEmpty()) {
      return;
    }
    var pin = context.getBundlePin().get();
    context.setBundlePin(Optional.empty());
    var message =
        notPinnedMessage(pin.reference() + " names " + pin.blob() + ", which " + mismatch.get());
    LOGGER.warn("Job {}: {}", job.getMetadata().getName(), message);
    jobFactory.warn(job, BUNDLE_NOT_PINNED, message);
  }

  /* The message of a job that cannot be pinned, with what to do. */
  public static String notPinnedMessage(String reason) {
    return "The job's bundle is not pinned: "
        + reason
        + ". Its PEs fetch the bundle from the bundle repository by name, as before. To pin the job,"
        + " submit it again, or name its bundle by digest (oci://<registry>/<repository>@sha256:...).";
  }

  /*
   * Pin the bundle of a running job from a registry that has no (valid) pin (an earlier controller
   * submitted it), with positive evidence that the bundle is the one its PEs run
   * (IBundleLoader.resolvePin: the bundle repository's if the controller pulled it from the job's
   * reference, else what the reference names now, if its build ID is the one of the job's AADLs).
   * From then on its PE pods pull that bundle by digest.
   *
   * Returns nothing if there is nothing to do (the job is pinned, or not a job of a registry), else
   * the resolution: pinned (the annotation is written), or not pinned and why (final: no evidence).
   * Throws if the registry cannot be asked: try again later.
   */
  public Optional<PinResolution> pinBundle(Job job) {
    if (getBundlePin(job).isPresent()) {
      return Optional.empty();
    }
    reportIgnoredPin(job);
    var bundle = job.getSpec().getBundle();
    if (bundle == null || !OciReference.isOci(bundle.getUrl())) {
      return Optional.empty();
    }
    var resolution =
        env.getBundleLoader().resolvePin(bundle, job.getMetadata().getNamespace(), evidence(job));
    resolution
        .pin()
        .ifPresent(
            p -> {
              LOGGER.info("Job {}: bundle {}", job.getMetadata().getName(), p);
              executor.execute(
                  EExecutionCommand.UPDATE_JOB,
                  () -> jobFactory.annotate(job, STREAMS_BUNDLE_ANNOTATION_KEY, p.toJson()));
            });
    return Optional.of(resolution);
  }

  /*
   * Build the model of the job's generation again. The first generation is built from the job's
   * spec. A later one changed the width of a parallel region: it is built as the width change did,
   * from the widths of the generation before and of this one, and with the PE IDs of the generation
   * before (peIdToOperators: PE ID -> names of its operators, from the config maps of both
   * generations).
   */
  public JobModelContext rebuild(Job job, Map<BigInteger, Set<String>> peIdToOperators)
      throws Exception {
    var jobName = job.getMetadata().getName();
    var jobNamespace = job.getMetadata().getNamespace();
    var jobSpec = job.getSpec();
    var pin = getBundlePin(job);
    if (jobSpec.getGenerationId().signum() == 0) {
      return jobBridge.create(jobName, jobNamespace, jobSpec, jobSpec.getId(), pin);
    }
    var currWidths = getGenerationWidths(job);
    var change =
        Optional.ofNullable(job.getMetadata().getAnnotations())
            .map(a -> a.get(STREAMS_PARALLEL_REGION_CHANGE_ANNOTATION_KEY));
    if (currWidths.isEmpty() || change.isEmpty()) {
      return rebuildFromParallelRegions(job, peIdToOperators);
    }
    var tree = MAPPER.readTree(change.get());
    var region = tree.path("region").asText();
    Map<String, BigInteger> priorWidths = MAPPER.convertValue(tree.path("priorWidths"), WIDTHS);
    return jobBridge.updateParallelWidth(
        jobName,
        jobNamespace,
        jobSpec,
        region,
        peIdToOperators,
        priorWidths,
        currWidths.get(),
        pin);
  }

  /*
   * A job whose width change started before the annotations existed: the widths it runs with are
   * in the status of its parallel regions, the widths asked for in their spec.
   */
  private JobModelContext rebuildFromParallelRegions(
      Job job, Map<BigInteger, Set<String>> peIdToOperators) throws Exception {
    var jobName = job.getMetadata().getName();
    LOGGER.warn(
        "Job {} has no {} annotation: the widths of its parallel regions give its model",
        jobName,
        STREAMS_PARALLEL_REGION_CHANGE_ANNOTATION_KEY);
    var priorWidths = new TreeMap<String, BigInteger>();
    var currWidths = new TreeMap<String, BigInteger>();
    String region = null;
    for (var pr : prStore.getParallelRegionsWithJobName(jobName)) {
      var alias = pr.getSpec().getAlias();
      var asked = pr.getSpec().getWidth();
      var status = pr.getStatus();
      var running = status != null && status.getWidth() != null ? status.getWidth() : asked;
      priorWidths.put(alias, running);
      currWidths.put(alias, asked);
      if (region == null && !running.equals(asked)) {
        region = alias;
      }
    }
    if (currWidths.isEmpty()) {
      throw new IllegalStateException("job " + jobName + " has no parallel region");
    }
    return jobBridge.updateParallelWidth(
        jobName,
        job.getMetadata().getNamespace(),
        job.getSpec(),
        region != null ? region : currWidths.firstKey(),
        peIdToOperators,
        priorWidths,
        currWidths,
        getBundlePin(job));
  }

  /*
   * Submit again the generation of a job that was being submitted when the previous controller
   * stopped: build its model again, then add the resources as the first attempt did. The resources
   * of the generation that exist are kept, those of the generation before are moved to it, and the
   * missing ones are created. Resources of the generation that the model does not have are
   * deleted.
   */
  public void resume(Job job, Map<BigInteger, Set<String>> peIdToOperators) throws Exception {
    var jobName = job.getMetadata().getName();
    var context = rebuild(job, peIdToOperators);
    reportIgnoredPin(job);
    checkNewPin(job, context);
    NodeAffinityMaker.validateTags(context.getHostPools());
    var stats = getStatistics(context);
    var target = job;
    /*
     * A job of an earlier controller is pinned by this load of its bundle, if it runs it.
     */
    var annotations = new HashMap<String, String>();
    if (context.getBundlePin().isPresent() && !context.getBundlePin().equals(getBundlePin(job))) {
      LOGGER.info("Job {}: bundle {}", jobName, context.getBundlePin().get());
      annotations.put(STREAMS_BUNDLE_ANNOTATION_KEY, context.getBundlePin().get().toJson());
    }
    /*
     * The annotation of the job's token secret, if the job does not have it (a token issued when
     * the controller started): the update below replaces the annotations.
     */
    var current = job.getMetadata().getAnnotations();
    var known = new HashMap<String, String>(jobTokens.annotations(job));
    known.putAll(dataPlaneTls.annotations(job));
    known.forEach(
        (key, value) -> {
          if (current == null || !value.equals(current.get(key))) {
            annotations.put(key, value);
          }
        });
    var statsChanged = !toJson(stats).equals(toJson(job.getSpec().getStatistics()));
    if (statsChanged) {
      /*
       * The job state machine waits for the counts of the statistics.
       */
      LOGGER.warn(
          "Job {}: the model built again has other statistics: {}, was {}",
          jobName,
          toJson(stats),
          toJson(job.getSpec().getStatistics()));
    }
    if (statsChanged || !annotations.isEmpty()) {
      jobFactory.updateJob(
          job,
          job.getSpec().getId(),
          job.getSpec().getGenerationId(),
          job.getSpec().getStatus(),
          stats,
          context.getApplicationName(),
          context.getApplicationScope(),
          annotations);
      target = ObjectUtils.deepCopy(job, Job.class).orElseThrow();
      target.getSpec().setStatistics(stats);
      var targetAnnotations =
          Optional.ofNullable(target.getMetadata().getAnnotations())
              .map(a -> new HashMap<>(a))
              .orElseGet(HashMap::new);
      targetAnnotations.putAll(annotations);
      target.getMetadata().setAnnotations(targetAnnotations);
    }
    transitionalContexts.put(jobName, context);
    appliedWidths.put(jobName, Map.copyOf(context.getParallelRegionWidths()));
    deleteResourcesNotInModel(target, context);
    addResources(target);
  }

  /*
   * Delete the PEs, services and PE config maps of the job's generation that the model does not
   * have: the job state machine waits for the counts of the model.
   */
  private void deleteResourcesNotInModel(Job job, JobModelContext context) {
    var aadls = context.getAadls();
    for (var cm : cmStore.getConfigMapsForJob(job)) {
      var peId = new BigInteger(cm.getMetadata().getLabels().get(STREAMS_PE_LABEL_KEY));
      var aadl = aadls.get(peId);
      var hash = cm.getMetadata().getAnnotations().get(STREAMS_CONTENT_ID_ANNOTATION_KEY);
      if (aadl == null || !DigestUtils.sha256Hex(aadl).equals(hash)) {
        LOGGER.info("Deleting ConfigMap {}, not in the model", cm.getMetadata().getName());
        cmFactory.deleteConfigMap(cm);
      }
    }
    for (var svc : svcStore.getServicesWithJob(job)) {
      var peId = svc.getMetadata().getLabels().get(STREAMS_PE_LABEL_KEY);
      if (peId != null && !aadls.containsKey(new BigInteger(peId))) {
        LOGGER.info("Deleting Service {}, not in the model", svc.getMetadata().getName());
        svcFactory.deleteService(svc);
      }
    }
    peStore.getPesWithJob(job).entrySet().stream()
        .filter(e -> !aadls.containsKey(e.getKey()))
        .forEach(
            e -> {
              LOGGER.info("Deleting PE {}, not in the model", e.getValue().getMetadata().getName());
              peFactory.deletePe(e.getValue());
            });
  }

  /*
   * A job that was submitted when the controller started: the widths it runs with.
   */
  public void restoreAppliedWidths(Job job) {
    getGenerationWidths(job)
        .ifPresent(widths -> appliedWidths.put(job.getMetadata().getName(), Map.copyOf(widths)));
  }

  /*
   * Called when a job is deleted.
   */
  public void forget(String jobName) {
    transitionalContexts.remove(jobName);
    appliedWidths.remove(jobName);
    resuming.remove(jobName);
  }

  public void close() {
    jobBridge.close();
  }
}
