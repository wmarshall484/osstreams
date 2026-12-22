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

package com.ibm.streams.mock.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ibm.streams.controller.telemetry.KubernetesApiTelemetry;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.fabric8.kubernetes.api.model.DeleteOptions;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.mockwebserver.crud.AttributeSet;
import io.fabric8.zjsonpatch.JsonPatch;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class KubernetesServer implements HttpHandler {

  private static final Logger LOGGER = LoggerFactory.getLogger(KubernetesServer.class);
  private static final long WATCH_HOLD_MS = 5000;
  private static final long WATCH_POLL_MS = 10;
  /*
   * A request for the status or scale subresource of a named resource.
   */
  private static final Pattern SUBRESOURCE =
      Pattern.compile(
          "^/(api/[^/]+|apis/[^/]+/[^/]+)(/namespaces/[^/]+)?/[^/]+/[^/]+/(status|scale)$");

  /*
   * The DeletionBroken class handles resource deletion transition steps.
   */
  private final class DeletionBroker {

    /*
     * The FinalizationRunner class handles the finalization upon deletion.
     */
    private final class FinalizationRunner implements Runnable {
      public void run() {
        while (keepRunning.get()) {
          try {
            var log = finalizationQueue.poll(250, TimeUnit.MILLISECONDS);
            if (log == null) {
              continue;
            }
            /*
             * Delete the resource.
             */
            synchronized (lock) {
              LOGGER.debug("Delete {} with UUID {}", log.getKind(), log.getUuid().toString());
              var version = getNextResourceVersion(log.getKind());
              log.delete(version);
              deletionQueue.add(log);
              /*
               * Propagate deletion to dependents.
               */
              for (var dep : getDependents(log.getUuid())) {
                prepareForDeletion(dep, dep.getPropagationPolicy());
              }
            }
          } catch (InterruptedException | IOException ignored) {
          }
        }
      }
    }

    /*
     * The DeletionRunner class handles the actual deletion of the resource from the in-memory store.
     */
    private final class DeletionRunner implements Runnable {
      public void run() {
        while (keepRunning.get()) {
          try {
            var log = deletionQueue.poll(250, TimeUnit.MILLISECONDS);
            if (log != null) {
              LOGGER.debug("Removing resource {}", log.getUuid());
              synchronized (lock) {
                resources.remove(log.getUuid());
              }
            }
          } catch (InterruptedException ignored) {
          }
        }
      }
    }

    private final AtomicBoolean keepRunning;
    private final BlockingQueue<ResourceLog> finalizationQueue;
    private final BlockingQueue<ResourceLog> deletionQueue;
    private final Thread finalizationThread;
    private final Thread deletionThread;

    private DeletionBroker() {
      this.keepRunning = new AtomicBoolean(true);
      this.finalizationQueue = new DelayQueue<>();
      this.deletionQueue = new DelayQueue<>();
      this.finalizationThread = new Thread(new FinalizationRunner());
      this.deletionThread = new Thread(new DeletionRunner());
    }

    void enqueue(ResourceLog log) {
      LOGGER.debug("Enqueue {} for finalization", log.getUuid());
      finalizationQueue.add(log);
    }

    void start() {
      this.finalizationThread.start();
      this.deletionThread.start();
    }

    void stop() {
      try {
        keepRunning.set(false);
        deletionThread.join();
        finalizationThread.join();
      } catch (InterruptedException ignored) {
      }
    }
  }

  private final Integer port;
  private final ObjectMapper mapper;
  private final AttributesExtractor attributesExtractor;
  private final HttpServer httpServer;
  private final Map<UUID, ResourceLog> resources;
  private final Map<String, AtomicInteger> versions;
  private final DeletionBroker deletionBroker;
  private final ExecutorService executor;
  private final AtomicBoolean running = new AtomicBoolean(true);
  /*
   * Requests are handled concurrently. Changes to the resources, and the reads of them, hold this
   * lock, so that taking the next resource version and storing the change are one step: otherwise a
   * watch could see version N + 1 of a kind before version N, resume after N + 1 and miss N.
   */
  private final Object lock = new Object();

  public KubernetesServer() throws IOException {
    this(new Random().nextInt(5000) + 10000);
  }

  public KubernetesServer(Integer port) throws IOException {
    LOGGER.info("Mock Kubernetes server listening on port: {}", port);
    this.port = port;
    this.mapper = new ObjectMapper();
    this.attributesExtractor = new AttributesExtractor();
    this.httpServer = HttpServer.create(new InetSocketAddress(port), 0);
    this.httpServer.createContext("/", this);
    /*
     * Watches are held open (see handleWatch), so each needs its own thread.
     */
    this.executor = Executors.newCachedThreadPool();
    this.httpServer.setExecutor(this.executor);
    this.resources = new ConcurrentHashMap<>();
    this.versions = new ConcurrentHashMap<>();
    this.deletionBroker = new DeletionBroker();
  }

  private String getBody(HttpExchange ex) {
    var reader = new BufferedReader(new InputStreamReader(ex.getRequestBody()));
    return reader.lines().collect(Collectors.joining());
  }

  private Map<String, String> parseQuery(HttpExchange ex) {
    var result = new HashMap<String, String>();
    var query = ex.getRequestURI().getQuery();
    if (query != null) {
      for (var e : query.split("&")) {
        var kv = e.split("=");
        result.put(kv[0], kv[1]);
      }
    }
    return result;
  }

  private Integer getNextResourceVersion(String resourceName) {
    var version = versions.computeIfAbsent(resourceName, k -> new AtomicInteger(0));
    return version.addAndGet(1);
  }

  @SuppressWarnings("deprecation")
  private String composeWatchResponse(List<ResourceEntry> collection)
      throws JsonProcessingException {
    var result = new StringBuilder();
    for (var e : collection) {
      var node = mapper.createObjectNode();
      node.put("type", e.getAction().getValue());
      node.put("object", e.getContentAsTree(mapper));
      result.append(mapper.writeValueAsString(node));
      result.append("\n");
    }
    return result.toString();
  }

  /*
   * The resource version of a list is the latest version of the resources the query matches,
   * deleted ones included, as an API server gives the version of the collection: a watch from it
   * reports only the changes made after the list. (The smallest version of the listed resources
   * made a watch replay older states of the others, and of deleted resources, after the list.)
   */
  private String composeListResponse(List<ResourceLog> collection, AttributeSet query)
      throws JsonProcessingException {
    var node = mapper.createObjectNode();
    node.put("apiVersion", "v1");
    node.put("kind", "List");
    var meta = node.putObject("metadata");
    int version;
    synchronized (lock) {
      version =
          resources.values().stream()
              .filter(log -> log.getFeatures().matches(query))
              .map(ResourceLog::getVersion)
              .max(Comparator.naturalOrder())
              .orElse(0);
    }
    meta.put("resourceVersion", version);
    var items = node.putArray("items");
    collection.stream().map(ResourceLog::getContentAsTree).forEach(items::add);
    return mapper.writeValueAsString(node);
  }

  private boolean isWatch(Map<String, String> fields) {
    return fields.containsKey("watch") && fields.get("watch").equals("true");
  }

  private boolean returnSingletonForQuery(AttributeSet query) {
    return query.containsKey("uuid")
        || (query.containsKey("name") && query.containsKey("namespace"));
  }

  private List<ResourceLog> getDependents(UUID uuid) {
    return resources.values().stream()
        .filter(
            log -> {
              try {
                var meta = mapper.readValue(log.getContent(), HasMetadata.class);
                var refs = meta.getMetadata().getOwnerReferences();
                if (refs.isEmpty()) {
                  return false;
                }
                return refs.get(0).getUid().equals(uuid.toString());
              } catch (IOException ignored) {
                return false;
              }
            })
        .collect(Collectors.toList());
  }

  private void prepareForDeletion(ResourceLog log, String propagationPolicy) throws IOException {
    LOGGER.debug("Preparing {} with UUID {} for deletion", log.getKind(), log.getUuid().toString());
    /*
     * Grab the metadata and check if the resource is already being deleted.
     */
    var meta = mapper.readValue(log.getContent(), HasMetadata.class);
    if (meta.getMetadata().getDeletionTimestamp() != null) {
      return;
    }
    /*
     * If it's a pod, switch it to Succeeded.
     */
    if (meta.getKind().equals("Pod")) {
      var pod = mapper.readValue(log.getContent(), Pod.class);
      pod.getStatus().setPhase("Succeeded");
      var version = getNextResourceVersion(meta.getKind());
      var rsrc = mapper.writeValueAsString(pod);
      log.update(version, log.getFeatures(), rsrc);
    }
    /*
     * Delete the resource.
     */
    var version = getNextResourceVersion(log.getKind());
    log.prepareForDeletion(version, propagationPolicy);
    deletionBroker.enqueue(log);
  }

  private List<ResourceLog> doGet(AttributeSet query) {
    synchronized (lock) {
      return resources.values().stream()
          .filter(log -> log.getFeatures().matches(query))
          .filter(log -> log.getAction() != EResourceAction.DELETION)
          .collect(Collectors.toList());
    }
  }

  private List<ResourceEntry> doWatch(AttributeSet query, Integer resourceVersion) {
    synchronized (lock) {
      return resources.values().stream()
          .filter(log -> log.getFeatures().matches(query))
          .flatMap(log -> log.getLog(resourceVersion).stream())
          .sorted(Comparator.comparing(ResourceEntry::getVersion))
          .collect(Collectors.toList());
    }
  }

  public KubernetesClient createClient() {
    /*
     * NOTE(xrg) the withWatchReconnectInterval(8) is EXTREMELY important. It is used to
     * reduce the exponential connection back-off mechanism in WatchHTTPManager to 128 millisecond.
     */
    var config =
        new ConfigBuilder()
            .withMasterUrl("http://localhost:" + port)
            .withNamespace("test")
            .withWatchReconnectInterval(4)
            /*
             * This server has no WebSocket support: watch with HTTP requests directly instead of
             * having each watch first try a WebSocket upgrade.
             */
            .withOnlyHttpWatches(true)
            .build();
    /*
     * As the controller builds its client: its requests are measured when telemetry is on.
     */
    return KubernetesApiTelemetry.clientBuilder().withConfig(config).build();
  }

  public void start() {
    this.deletionBroker.start();
    this.httpServer.start();
  }

  public void stop() {
    this.running.set(false);
    this.httpServer.stop(0);
    this.executor.shutdownNow();
    this.deletionBroker.stop();
    this.resources.clear();
    this.versions.clear();
  }

  /*
   * Tests: the requests that the server refuses, as an admission webhook would: (method, path) ->
   * the HTTP status of the refusal, or null to handle the request.
   */
  private volatile java.util.function.BiFunction<String, String, Integer> refusal = (m, p) -> null;

  public void setRefusal(java.util.function.BiFunction<String, String, Integer> refusal) {
    this.refusal = refusal == null ? (m, p) -> null : refusal;
  }

  private void refuse(HttpExchange ex, int code) throws IOException {
    var body =
        "{\"kind\":\"Status\",\"apiVersion\":\"v1\",\"status\":\"Failure\","
            + "\"message\":\"refused by the test\",\"reason\":\"BadRequest\",\"code\":"
            + code
            + "}";
    var bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    ex.getResponseHeaders().set("Content-Type", "application/json");
    ex.sendResponseHeaders(code, bytes.length);
    try (var os = ex.getResponseBody()) {
      os.write(bytes);
    }
  }

  public void handle(HttpExchange ex) throws IOException {
    var path = ex.getRequestURI().toString();
    var method = ex.getRequestMethod().toUpperCase();
    var refused = refusal.apply(method, path);
    if (refused != null) {
      LOGGER.debug("Refusing {} {}: {}", method, path, refused);
      refuse(ex, refused);
      return;
    }
    var fields = method.equals("GET") ? parseQuery(ex) : Map.<String, String>of();
    if (isWatch(fields)) {
      /*
       * A watch waits for changes: it takes the lock only to read them.
       */
      handleWatch(ex, fields);
    } else {
      synchronized (lock) {
        switch (method) {
          case "DELETE":
            handleDelete(ex);
            break;
          case "GET":
            if ("scale".equals(getSubresource(path))) {
              handleGetScale(ex);
            } else {
              handleGet(ex);
            }
            break;
          case "PATCH":
            if ("scale".equals(getSubresource(path))) {
              ex.sendResponseHeaders(HttpURLConnection.HTTP_BAD_METHOD, -1);
            } else {
              handlePatch(ex);
            }
            break;
          case "PUT":
            if ("scale".equals(getSubresource(path))) {
              handleUpdateScale(ex);
            } else {
              handleUpdate(ex);
            }
            break;
          case "POST":
            handleCreate(ex);
            break;
        }
      }
    }
    LOGGER.trace("RESP {} - {}", path, ex.getResponseCode());
  }

  private void handleCreate(HttpExchange ex) throws IOException {
    var path = ex.getRequestURI().toString();
    var rsrc = getBody(ex);
    /*
     * Unpack the resource.
     */
    var meta = mapper.readValue(rsrc, HasMetadata.class);
    LOGGER.trace("CREATE {} - {} {}", path, meta.getKind(), meta.getMetadata().getName());
    /*
     * Buit the attributes.
     */
    var attr0 = attributesExtractor.fromPath(path);
    var attr1 = attributesExtractor.fromResource(rsrc);
    var feat = AttributeSet.merge(attr0, attr1);
    /*
     * Check if there is any conflict: as an API server, a resource of that kind and name in the
     * namespace, whatever its labels.
     */
    var rawPath = URI.create(path).getRawPath();
    var named = attributesExtractor.fromPath(rawPath + "/" + meta.getMetadata().getName());
    if (meta.getMetadata().getName() != null && !doGet(named).isEmpty()) {
      LOGGER.debug("Cannot create {} {}, conflict", meta.getKind(), meta.getMetadata().getName());
      ex.sendResponseHeaders(HttpURLConnection.HTTP_CONFLICT, -1);
      return;
    }
    /*
     * If we are dealing with a pod, we need to add some kind of status.
     */
    if (meta.getKind().equals("Pod")) {
      var pod = mapper.readValue(rsrc, Pod.class);
      var status = new PodStatus();
      status.setPhase("Pending");
      pod.setStatus(status);
      rsrc = mapper.writeValueAsString(pod);
    }
    /*
     * As an API server: the status of a resource with the status subresource is not created with
     * it, and its generation starts at 1.
     */
    if (hasStatusSubresource(getCustomResourceVersion(mapper.readTree(rsrc)))) {
      var tree = (ObjectNode) mapper.readTree(rsrc);
      tree.remove("status");
      ((ObjectNode) tree.get("metadata")).put("generation", 1);
      rsrc = mapper.writeValueAsString(tree);
    }
    /*
     * Build the log for the resource.
     */
    var uuid = UUID.randomUUID();
    var version = getNextResourceVersion(meta.getKind());
    var log = new ResourceLog(uuid, meta.getKind(), version, feat, rsrc);
    /*
     * If it's a pod, switch it immediately to Running.
     */
    if (meta.getKind().equals("Pod")) {
      var pod = mapper.readValue(log.getContent(), Pod.class);
      pod.getStatus().setPhase("Running");
      version = getNextResourceVersion(meta.getKind());
      rsrc = mapper.writeValueAsString(pod);
      log.update(version, feat, rsrc);
    }
    /*
     * Add the log in the resources.
     */
    LOGGER.debug("Create resource {}", uuid);
    this.resources.put(uuid, log);
    /*
     * Handle the response.
     */
    ex.sendResponseHeaders(HttpURLConnection.HTTP_OK, log.getContent().length());
    var os = ex.getResponseBody();
    os.write(log.getContent().getBytes());
    os.close();
  }

  private void handlePatch(HttpExchange ex) throws IOException {
    var path = ex.getRequestURI().toString();
    var payload = getBody(ex);
    /*
     * Parse and execute the query.
     */
    var query = attributesExtractor.extract(path);
    var items = doGet(query);
    if (items.isEmpty()) {
      ex.sendResponseHeaders(HttpURLConnection.HTTP_NOT_FOUND, -1);
      return;
    }
    /*
     * Perform the update.
     */
    try {
      var log = items.get(0);
      var content = log.getContent();
      /*
       * Update the feature.
       */
      var attr0 = attributesExtractor.fromPath(path);
      var attr1 = attributesExtractor.fromResource(content);
      var feats = AttributeSet.merge(attr0, attr1);
      /*
       * Get the metadata object.
       */
      var meta = mapper.readValue(content, HasMetadata.class);
      /*
       * If we are dealing with pods, we need to carry the status through.
       */
      if (meta.getKind().equals("Pod")) {
        var pre = mapper.readValue(content, Pod.class);
        var cur = mapper.readValue(payload, Pod.class);
        cur.setStatus(pre.getStatus());
        payload = mapper.writeValueAsString(cur);
      }
      /*
       * Update the resource.
       */
      var version = getNextResourceVersion(log.getKind());
      LOGGER.debug("Patch resource {} to version {}", log.getUuid(), version);
      var subresource = getSubresource(path);
      var current = mapper.readTree(content);
      var crd = getCustomResourceVersion(current);
      if (subresource == null && !hasStatusSubresource(crd)) {
        log.patch(version, feats, payload);
      } else {
        var patched = JsonPatch.apply(mapper.readTree(payload), current);
        var result = applySubresourceRules(subresource, crd, current, patched);
        log.update(version, feats, mapper.writeValueAsString(result));
      }
      ex.sendResponseHeaders(HttpURLConnection.HTTP_OK, log.getContent().length());
      var os = ex.getResponseBody();
      os.write(log.getContent().getBytes());
      os.close();
    } catch (Exception e) {
      e.printStackTrace();
      throw new RuntimeException(e);
    }
  }

  private void handleUpdate(HttpExchange ex) throws IOException {
    var path = ex.getRequestURI().toString();
    var payload = getBody(ex);
    /*
     * Parse and execute the query.
     */
    var query = attributesExtractor.extract(path);
    var items = doGet(query);
    if (items.isEmpty()) {
      ex.sendResponseHeaders(HttpURLConnection.HTTP_NOT_FOUND, -1);
      return;
    }
    /*
     * Perform the update.
     */
    try {
      var log = items.get(0);
      var content = log.getContent();
      /*
       * Update the feature.
       */
      var attr0 = attributesExtractor.fromPath(path);
      var attr1 = attributesExtractor.fromResource(content);
      var feats = AttributeSet.merge(attr0, attr1);
      /*
       * Get the metadata object.
       */
      var meta = mapper.readValue(content, HasMetadata.class);
      /*
       * If we are dealing with pods, we need to carry the status through, unless the status is
       * what is updated (as the kubelet does).
       */
      if (meta.getKind().equals("Pod")) {
        var pre = mapper.readValue(content, Pod.class);
        var cur = mapper.readValue(payload, Pod.class);
        if ("status".equals(getSubresource(path))) {
          pre.setStatus(cur.getStatus());
          cur = pre;
        } else {
          cur.setStatus(pre.getStatus());
        }
        payload = mapper.writeValueAsString(cur);
      }
      /*
       * Update the resource.
       */
      var subresource = getSubresource(path);
      var current = mapper.readTree(content);
      var crd = getCustomResourceVersion(current);
      if (subresource != null || hasStatusSubresource(crd)) {
        var result = applySubresourceRules(subresource, crd, current, mapper.readTree(payload));
        payload = mapper.writeValueAsString(result);
      }
      var version = getNextResourceVersion(log.getKind());
      LOGGER.debug("Update resource {} to version {}", log.getUuid(), version);
      log.update(version, feats, payload);
      ex.sendResponseHeaders(HttpURLConnection.HTTP_OK, log.getContent().length());
      var os = ex.getResponseBody();
      os.write(log.getContent().getBytes());
      os.close();
    } catch (Exception e) {
      e.printStackTrace();
      throw new RuntimeException(e);
    }
  }

  /*
   * Subresources, as an API server serves them for custom resources whose definition declares
   * them: a write of the resource keeps its status, a write of its status changes nothing else, and
   * the scale subresource reads and writes the replica count at the paths the definition gives.
   * metadata.generation counts the changes of everything but the metadata and the status.
   */

  private static String getSubresource(String path) {
    var m = SUBRESOURCE.matcher(URI.create(path).getRawPath());
    return m.matches() ? m.group(3) : null;
  }

  /*
   * The storage version of the CustomResourceDefinition of a resource, or a missing node.
   */
  private JsonNode getCustomResourceVersion(JsonNode resource) {
    var apiVersion = resource.path("apiVersion").asText();
    var kind = resource.path("kind").asText();
    if (!apiVersion.contains("/")) {
      return MissingNode.getInstance();
    }
    var group = apiVersion.substring(0, apiVersion.indexOf('/'));
    for (var log : resources.values()) {
      if (!log.getKind().equals("CustomResourceDefinition")
          || log.getAction() == EResourceAction.DELETION) {
        continue;
      }
      var spec = log.getContentAsTree().path("spec");
      if (!spec.path("group").asText().equals(group)
          || !spec.path("names").path("kind").asText().equals(kind)) {
        continue;
      }
      for (var version : spec.path("versions")) {
        if (version.path("storage").asBoolean()) {
          return version;
        }
      }
    }
    return MissingNode.getInstance();
  }

  private static boolean hasStatusSubresource(JsonNode crdVersion) {
    return !crdVersion.path("subresources").path("status").isMissingNode();
  }

  private static JsonNode applySubresourceRules(
      String subresource, JsonNode crdVersion, JsonNode current, JsonNode next) {
    if (!hasStatusSubresource(crdVersion)) {
      return next;
    }
    var result = ((ObjectNode) current).deepCopy();
    if ("status".equals(subresource)) {
      if (next.has("status")) {
        result.set("status", next.get("status"));
      } else {
        result.remove("status");
      }
      return result;
    }
    result = ((ObjectNode) next).deepCopy();
    if (current.has("status")) {
      result.set("status", current.get("status"));
    } else {
      result.remove("status");
    }
    bumpGeneration(current, result);
    return result;
  }

  private static void bumpGeneration(JsonNode current, ObjectNode next) {
    var before = ((ObjectNode) current).deepCopy();
    var after = next.deepCopy();
    for (var node : new ObjectNode[] {before, after}) {
      node.remove("metadata");
      node.remove("status");
    }
    var generation = current.path("metadata").path("generation").asLong(1);
    if (!before.equals(after)) {
      generation += 1;
    }
    ((ObjectNode) next.get("metadata")).put("generation", generation);
  }

  private static String[] fieldPath(String jsonPath) {
    return jsonPath.replaceFirst("^\\.", "").split("\\.");
  }

  private static JsonNode getField(JsonNode node, String jsonPath) {
    for (var name : fieldPath(jsonPath)) {
      node = node.path(name);
    }
    return node;
  }

  private ObjectNode toScale(JsonNode resource, JsonNode scale) {
    var result = mapper.createObjectNode();
    result.put("apiVersion", "autoscaling/v1");
    result.put("kind", "Scale");
    var meta = result.putObject("metadata");
    var resourceMeta = resource.path("metadata");
    for (var field : new String[] {"name", "namespace", "uid", "resourceVersion"}) {
      if (resourceMeta.has(field)) {
        meta.set(field, resourceMeta.get(field));
      }
    }
    result
        .putObject("spec")
        .put("replicas", getField(resource, scale.path("specReplicasPath").asText()).asInt(0));
    var status = result.putObject("status");
    status.put("replicas", getField(resource, scale.path("statusReplicasPath").asText()).asInt(0));
    if (scale.has("labelSelectorPath")) {
      var selector = getField(resource, scale.path("labelSelectorPath").asText());
      if (selector.isTextual()) {
        status.put("selector", selector.asText());
      }
    }
    return result;
  }

  private void sendJson(HttpExchange ex, int code, String body) throws IOException {
    ex.getResponseHeaders().set("Content-Type", "application/json");
    ex.sendResponseHeaders(code, body.length());
    var os = ex.getResponseBody();
    os.write(body.getBytes());
    os.close();
  }

  private void handleGetScale(HttpExchange ex) throws IOException {
    var path = ex.getRequestURI().toString();
    var items = doGet(attributesExtractor.extract(path));
    if (items.isEmpty()) {
      ex.sendResponseHeaders(HttpURLConnection.HTTP_NOT_FOUND, -1);
      return;
    }
    var resource = mapper.readTree(items.get(0).getContent());
    var scale = getCustomResourceVersion(resource).path("subresources").path("scale");
    if (scale.isMissingNode()) {
      ex.sendResponseHeaders(HttpURLConnection.HTTP_NOT_FOUND, -1);
      return;
    }
    sendJson(ex, HttpURLConnection.HTTP_OK, mapper.writeValueAsString(toScale(resource, scale)));
  }

  private void handleUpdateScale(HttpExchange ex) throws IOException {
    var path = ex.getRequestURI().toString();
    var payload = mapper.readTree(getBody(ex));
    var items = doGet(attributesExtractor.extract(path));
    if (items.isEmpty()) {
      ex.sendResponseHeaders(HttpURLConnection.HTTP_NOT_FOUND, -1);
      return;
    }
    var log = items.get(0);
    var current = mapper.readTree(log.getContent());
    var crd = getCustomResourceVersion(current);
    var scale = crd.path("subresources").path("scale");
    if (scale.isMissingNode()) {
      ex.sendResponseHeaders(HttpURLConnection.HTTP_NOT_FOUND, -1);
      return;
    }
    /*
     * Set the replica count at specReplicasPath.
     */
    var next = ((ObjectNode) current).deepCopy();
    var names = fieldPath(scale.path("specReplicasPath").asText());
    ObjectNode parent = next;
    for (int i = 0; i < names.length - 1; i++) {
      parent =
          parent.has(names[i]) ? (ObjectNode) parent.get(names[i]) : parent.putObject(names[i]);
    }
    parent.put(names[names.length - 1], payload.path("spec").path("replicas").asInt());
    var result = applySubresourceRules(null, crd, current, next);
    var feats =
        AttributeSet.merge(
            attributesExtractor.fromPath(path), attributesExtractor.fromResource(log.getContent()));
    var version = getNextResourceVersion(log.getKind());
    LOGGER.debug("Scale resource {} to version {}", log.getUuid(), version);
    log.update(version, feats, mapper.writeValueAsString(result));
    var updated = mapper.readTree(log.getContent());
    sendJson(ex, HttpURLConnection.HTTP_OK, mapper.writeValueAsString(toScale(updated, scale)));
  }

  private void handleGet(HttpExchange ex) throws IOException {
    var path = ex.getRequestURI().toString();
    var query = attributesExtractor.extract(path);
    var items = doGet(query);
    LOGGER.trace("GET {} - {}", path, items.size());
    /*
     * If there is no match and we were asked for an exact match, return 404.
     */
    if (items.isEmpty() && returnSingletonForQuery(query)) {
      ex.sendResponseHeaders(HttpURLConnection.HTTP_NOT_FOUND, -1);
      return;
    }
    /*
     * Return the response.
     */
    var body =
        returnSingletonForQuery(query)
            ? items.get(0).getContent()
            : composeListResponse(items, query);
    ex.getResponseHeaders().set("Content-Type", "application/json");
    ex.sendResponseHeaders(HttpURLConnection.HTTP_OK, body.length());
    /*
     * Write the response body.
     */
    var os = ex.getResponseBody();
    os.write(body.getBytes());
    os.close();
  }

  private void handleWatch(HttpExchange ex, Map<String, String> fields) throws IOException {
    var path = ex.getRequestURI().toString();
    var query = attributesExtractor.extract(path);
    var version =
        fields.containsKey("resourceVersion") ? Integer.parseInt(fields.get("resourceVersion")) : 0;
    var items = doWatch(query, version);
    /*
     * Hold the watch until there is something to report, as an API server does, or until
     * WATCH_HOLD_MS. kubernetes-client 7 takes a watch that ends within 2 seconds without any event
     * for a rejected (too old) resource version, and gives the watch up.
     */
    var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WATCH_HOLD_MS);
    while (items.isEmpty() && running.get() && System.nanoTime() < deadline) {
      try {
        TimeUnit.MILLISECONDS.sleep(WATCH_POLL_MS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
      items = doWatch(query, version);
    }
    LOGGER.trace("WATCH {} - {}", path, items.size());
    /*
     * If there is no history, return an empty payload.
     */
    if (items.isEmpty()) {
      ex.sendResponseHeaders(HttpURLConnection.HTTP_OK, -1);
      return;
    }
    /*
     * Compute the response.
     */
    var body = composeWatchResponse(items);
    ex.getResponseHeaders().set("Content-Type", "application/json");
    if (body.isEmpty()) {
      ex.sendResponseHeaders(HttpURLConnection.HTTP_OK, -1);
    } else {
      ex.sendResponseHeaders(HttpURLConnection.HTTP_OK, body.length());
    }
    /*
     * Write the response body.
     */
    var os = ex.getResponseBody();
    os.write(body.getBytes());
    os.close();
  }

  private void handleDelete(HttpExchange ex) throws IOException {
    var path = ex.getRequestURI().toString();
    /*
     * Grab the propagation policy.
     */
    var propagationPolicy = "";
    try {
      var options = mapper.readValue(getBody(ex), DeleteOptions.class);
      propagationPolicy =
          options.getPropagationPolicy() == null ? "Background" : options.getPropagationPolicy();
    } catch (IOException ignored) {
      propagationPolicy = "Background";
    }
    /*
     * Perform the query.
     */
    var query = attributesExtractor.extract(path);
    var items = doGet(query);
    if (items.isEmpty()) {
      ex.sendResponseHeaders(HttpURLConnection.HTTP_NOT_FOUND, -1);
      return;
    }
    /*
     * Prepare the resource for deletion.
     */
    for (var item : items) {
      prepareForDeletion(item, propagationPolicy);
    }
    /*
     * Send the response.
     */
    ex.sendResponseHeaders(HttpURLConnection.HTTP_OK, -1);
  }
}
