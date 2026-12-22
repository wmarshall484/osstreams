/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.ibm.streams.controller.instance.rest;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import com.ibm.streams.controller.consistent.rest.ConsistentRegionNotificationBoard;
import com.ibm.streams.controller.consistent.rest.ConsistentRegionResourceConfig;
import com.ibm.streams.controller.consistent.rest.services.ConsistentRegionService;
import com.ibm.streams.controller.consistent.rest.services.ConsistentRegionTestService;
import com.ibm.streams.controller.crds.crs.ConsistentRegionStore;
import com.ibm.streams.controller.crds.crs.consistent.ConsistentRegionController;
import com.ibm.streams.controller.crds.pes.ProcessingElementStore;
import com.ibm.streams.controller.instance.rest.services.EndpointsService;
import com.ibm.streams.controller.instance.rest.services.StateService;
import com.ibm.streams.controller.instance.rest.services.SubscriptionsService;
import com.ibm.streams.controller.instance.utils.JobUtils;
import com.ibm.streams.controller.k8s.pods.PodStore;
import com.ibm.streams.mock.instance.MockStreamsInstance;
import com.sun.net.httpserver.HttpServer;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import javax.ws.rs.HttpMethod;
import javax.ws.rs.Path;
import org.glassfish.jersey.jdkhttp.JdkHttpServerFactory;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

/*
 * What each token may do with each path of the REST APIs: the table of KUBERNETES.md (REST API,
 * Who can use the API). The instance's token may do anything; a job's token reaches its own job's
 * resources, and the name of any job (the name service of a PE resolves the job of the PE an import
 * or export connects it to); no token, or a wrong one, gets 401 whatever the path; a job's token
 * out of its scope gets 403. Every resource method of both APIs must be in the table, with the
 * access its JobScope gives it.
 */
public class ApiAuthorizationTest {

  private static final String ADMIN = TestApiToken.VALUE;
  /* Tokens as JobTokens issues them: 32 random bytes, base64url. */
  private static final String TOKEN_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaA";
  private static final String TOKEN_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbB";
  private static final String TOKEN_CR = "ccccccccccccccccccccccccccccccccccccccccccC";
  private static final String JOB_A = "joba";
  private static final String JOB_B = "jobb";
  private static final String CR_JOB = "crjob";
  private static final HttpClient HTTP = HttpClient.newHttpClient();

  enum Access {
    OWN_JOB,
    ANY_JOB,
    INSTANCE
  }

  /* One path of an API: the method, its template (as its annotations say), a body, the access. */
  private static final class Row {
    final String method;
    final String template;
    final String type;
    final String body;
    final Access access;

    Row(String method, String template, String type, String body, Access access) {
      this.method = method;
      this.template = template;
      this.type = type;
      this.body = body;
      this.access = access;
    }

    String key() {
      return method + " " + template;
    }

    String path(String job) {
      return template
          .replace("{jobName}", job)
          .replace("{jobId}", "1")
          .replace("{peId}", "0")
          .replace("{prId}", "pr")
          .replace("{prAlias}", "pr")
          .replace("{epName}", "ep")
          .replace("{portId}", "0")
          .replace("{pName}", "p")
          .replace("{regionId}", "0");
    }

    @Override
    public String toString() {
      return key();
    }
  }

  private static final String JSON = "application/json";
  private static final String XML = "application/xml";
  private static final String TEXT = "text/plain";
  private static final String PROPERTIES =
      "<properties xmlns=\"http://www.ibm.com/xmlns/prod/streams/platform/services\"/>";
  private static final String NAMES =
      "<names xmlns=\"http://www.ibm.com/xmlns/prod/streams/platform/services\"/>";
  private static final String PROPERTY =
      "<property xmlns=\"http://www.ibm.com/xmlns/prod/streams/platform/services\" name=\"p\""
          + " type=\"rstring\"><value>v</value></property>";
  private static final String STREAMS =
      "<streams xmlns=\"http://www.ibm.com/xmlns/prod/streams/platform/services\"/>";

  /* The controller's API. */
  private static final List<Row> CONTROLLER =
      List.of(
          new Row("GET", "/api/state", null, null, Access.INSTANCE),
          new Row("GET", "/api/state/job/by-id/{jobId}/name", null, null, Access.ANY_JOB),
          new Row(
              "GET", "/api/state/job/{jobName}/pe/{peId}/connectivity", null, null, Access.OWN_JOB),
          new Row(
              "PUT",
              "/api/state/job/{jobName}/pe/{peId}/connectivity",
              JSON,
              "\"Full\"",
              Access.OWN_JOB),
          new Row("GET", "/api/state/job/{jobName}/pr/{prId}/width", null, null, Access.OWN_JOB),
          new Row("PUT", "/api/state/job/{jobName}/pr/{prAlias}/width", JSON, "2", Access.INSTANCE),
          new Row("GET", "/api/endpoints/job/{jobName}/pe/{peId}", null, null, Access.OWN_JOB),
          new Row(
              "GET", "/api/endpoints/job/{jobName}/endpoint/{epName}", null, null, Access.OWN_JOB),
          new Row(
              "PUT",
              "/api/endpoints/job/{jobName}/pe/{peId}/endpoint/{epName}",
              JSON,
              "{\"port\": 1, \"protocol\": \"TCP\"}",
              Access.OWN_JOB),
          new Row(
              "DELETE",
              "/api/endpoints/job/{jobName}/pe/{peId}/endpoint/{epName}",
              null,
              null,
              Access.OWN_JOB),
          new Row("GET", "/api/subscriptions/job/{jobName}/pe/{peId}", null, null, Access.OWN_JOB),
          new Row(
              "GET",
              "/api/subscriptions/job/{jobName}/pe/{peId}/export/{portId}",
              null,
              null,
              Access.OWN_JOB),
          new Row(
              "GET",
              "/api/subscriptions/job/{jobName}/pe/{peId}/import/{portId}",
              null,
              null,
              Access.OWN_JOB),
          new Row(
              "PUT",
              "/api/subscriptions/job/{jobName}/pe/{peId}/export/{portId}/properties",
              XML,
              PROPERTIES,
              Access.OWN_JOB),
          new Row(
              "PATCH",
              "/api/subscriptions/job/{jobName}/pe/{peId}/export/{portId}/properties",
              XML,
              PROPERTIES,
              Access.OWN_JOB),
          new Row(
              "POST",
              "/api/subscriptions/job/{jobName}/pe/{peId}/export/{portId}/properties",
              XML,
              NAMES,
              Access.OWN_JOB),
          new Row(
              "DELETE",
              "/api/subscriptions/job/{jobName}/pe/{peId}/export/{portId}/properties",
              XML,
              NAMES,
              Access.OWN_JOB),
          new Row(
              "PUT",
              "/api/subscriptions/job/{jobName}/pe/{peId}/export/{portId}/property/{pName}",
              XML,
              PROPERTY,
              Access.OWN_JOB),
          new Row(
              "PATCH",
              "/api/subscriptions/job/{jobName}/pe/{peId}/export/{portId}/property/{pName}",
              XML,
              PROPERTY,
              Access.OWN_JOB),
          new Row(
              "GET",
              "/api/subscriptions/job/{jobName}/pe/{peId}/export/{portId}/property/{pName}",
              null,
              null,
              Access.OWN_JOB),
          new Row(
              "DELETE",
              "/api/subscriptions/job/{jobName}/pe/{peId}/export/{portId}/property/{pName}",
              XML,
              "",
              Access.OWN_JOB),
          new Row(
              "PUT",
              "/api/subscriptions/job/{jobName}/pe/{peId}/import/{portId}/filter",
              TEXT,
              "a == 1",
              Access.OWN_JOB),
          new Row(
              "GET",
              "/api/subscriptions/job/{jobName}/pe/{peId}/import/{portId}/filter",
              null,
              null,
              Access.OWN_JOB),
          new Row(
              "PUT",
              "/api/subscriptions/job/{jobName}/pe/{peId}/import/{portId}/streams",
              XML,
              STREAMS,
              Access.OWN_JOB),
          new Row(
              "GET",
              "/api/subscriptions/job/{jobName}/pe/{peId}/import/{portId}/streams",
              null,
              null,
              Access.OWN_JOB));

  /* A consistent region operator's API: it serves its own job. */
  private static final List<Row> OPERATOR =
      List.of(
          new Row("GET", "/api/consistentregion/pe/{peId}", null, null, Access.OWN_JOB),
          new Row(
              "GET",
              "/api/consistentregion/pe/{peId}/region/{regionId}",
              null,
              null,
              Access.OWN_JOB),
          new Row(
              "GET", "/api/consistentregion/region/{regionId}/state", null, null, Access.OWN_JOB),
          new Row(
              "GET",
              "/api/consistentregion/region/{regionId}/lastcompletedseqid",
              null,
              null,
              Access.OWN_JOB),
          new Row(
              "GET", "/api/consistentregion/region/{regionId}/trigger", null, null, Access.OWN_JOB),
          new Row(
              "GET", "/api/consistentregion/region/{regionId}/period", null, null, Access.OWN_JOB),
          new Row(
              "GET",
              "/api/consistentregion/region/{regionId}/draintimeout",
              null,
              null,
              Access.OWN_JOB),
          new Row(
              "GET",
              "/api/consistentregion/region/{regionId}/resettimeout",
              null,
              null,
              Access.OWN_JOB),
          new Row(
              "GET",
              "/api/consistentregion/region/{regionId}/maxconsecutiveresetattempts",
              null,
              null,
              Access.OWN_JOB),
          new Row(
              "PUT",
              "/api/consistentregion/region/{regionId}/pe/{peId}/checkpoint",
              TEXT,
              "1",
              Access.OWN_JOB),
          new Row(
              "PUT",
              "/api/consistentregion/region/{regionId}/pe/{peId}/blockingcheckpoint",
              TEXT,
              "1",
              Access.OWN_JOB),
          new Row(
              "PUT",
              "/api/consistentregion/region/{regionId}/pe/{peId}/reset",
              JSON,
              "{\"progress\": {\"seqId\": \"1\", \"resetAttempt\": \"0\"}}",
              Access.OWN_JOB),
          new Row(
              "PUT",
              "/api/consistentregion/region/{regionId}/drain",
              JSON,
              "{\"request\": {\"seqId\": \"1\", \"operator\": \"op\"}}",
              Access.OWN_JOB),
          new Row(
              "PUT",
              "/api/consistentregion/region/{regionId}/reset",
              JSON,
              "{\"request\": {\"force\": \"false\"}}",
              Access.OWN_JOB),
          new Row("PUT", "/api/consistentregion/internal/kill", TEXT, "", Access.INSTANCE));

  private static MockStreamsInstance mockInstance;
  private static HttpServer server;
  private static HttpServer crServer;
  private static KubernetesClient crClient;

  @BeforeClass
  public static void startServers() {
    mockInstance = new MockStreamsInstance();
    server =
        JdkHttpServerFactory.createHttpServer(
            URI.create("http://127.0.0.1:0/"),
            new StreamsResourceConfig(mockInstance, "test", TestApiToken.TOKEN));
    crClient =
        new KubernetesClientBuilder()
            .withConfig(new ConfigBuilder().withMasterUrl("http://127.0.0.1:1/").build())
            .build();
    var crBoard = new ConsistentRegionNotificationBoard();
    var crStore = new ConsistentRegionStore();
    /*
     * A controller of consistent regions that is never started: the notifications of the PEs are
     * queued, and nothing reaches a Kubernetes API server.
     */
    var crController =
        new ConsistentRegionController(
            false,
            crClient,
            null,
            crStore,
            new ProcessingElementStore(),
            new PodStore(),
            crBoard,
            null,
            "test",
            CR_JOB,
            "0",
            1);
    crServer =
        JdkHttpServerFactory.createHttpServer(
            URI.create("http://127.0.0.1:0/"),
            new ConsistentRegionResourceConfig(
                crController,
                crBoard,
                CR_JOB,
                crStore,
                1,
                TestApiToken.TOKEN,
                Optional.of(ApiToken.of(TOKEN_CR))));
  }

  @AfterClass
  public static void stopServers() {
    server.stop(0);
    crServer.stop(0);
    crClient.close();
  }

  /* A job of the store, with its UID, as the API server gives it. */
  private static com.ibm.streams.controller.crds.jobs.Job job(String name, String uid) {
    var job = JobUtils.makeJob(name);
    job.getMetadata().setUid(uid);
    return job;
  }

  @Before
  public void tokens() {
    mockInstance.clear();
    mockInstance.getExportStore().clear();
    mockInstance.getImportStore().clear();
    var registry = mockInstance.getJobTokenRegistry();
    registry.register(JOB_A, "uid-a", TOKEN_A, "job:secret-a");
    registry.register(JOB_B, "uid-b", TOKEN_B, "job:secret-b");
    mockInstance.getJobStore().put(job(JOB_A, "uid-a"));
    mockInstance.getJobStore().put(job(JOB_B, "uid-b"));
  }

  private static HttpResponse<String> send(
      HttpServer s, String method, String path, String type, String body, String token)
      throws IOException, InterruptedException {
    var request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + s.getAddress().getPort() + path))
            .method(
                method,
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body));
    if (type != null) {
      request.header("Content-Type", type);
    }
    if (token != null) {
      request.header("Authorization", "Bearer " + token);
    }
    return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static int status(HttpServer s, Row row, String job, String token) throws Exception {
    return send(s, row.method, row.path(job), row.type, row.body, token).statusCode();
  }

  /* The resource answered (whatever it answered): the token was neither refused nor forbidden. */
  private static void assertAllowed(String what, int status) {
    assertNotEquals(what, 401, status);
    assertNotEquals(what, 403, status);
  }

  /*
   * Every resource method of the services, as "METHOD /path/template" -> its JobScope (INSTANCE
   * without one).
   */
  private static Map<String, Access> annotated(Class<?>... services) {
    var result = new TreeMap<String, Access>();
    for (var service : services) {
      var base = service.getAnnotation(Path.class).value();
      for (Method m : service.getDeclaredMethods()) {
        String verb = null;
        for (var a : m.getAnnotations()) {
          var http = a.annotationType().getAnnotation(HttpMethod.class);
          if (http != null) {
            verb = http.value();
          }
        }
        if (verb == null) {
          continue;
        }
        var path = m.getAnnotation(Path.class);
        var template = base + (path == null ? "" : path.value());
        var scope = m.getAnnotation(JobScope.class);
        var access =
            scope == null
                ? Access.INSTANCE
                : scope.value() == JobScope.Access.ANY_JOB ? Access.ANY_JOB : Access.OWN_JOB;
        assertFalse(verb + " " + template, result.containsKey(verb + " " + template));
        result.put(verb + " " + template, access);
      }
    }
    return result;
  }

  private static Map<String, Access> table(List<Row> rows) {
    var result = new TreeMap<String, Access>();
    rows.forEach(r -> result.put(r.key(), r.access));
    return result;
  }

  /* The table covers every method of the APIs, with the access each one's JobScope gives. */
  @Test
  public void everyPathIsInTheTable() {
    assertEquals(
        annotated(StateService.class, EndpointsService.class, SubscriptionsService.class),
        table(CONTROLLER));
    assertEquals(
        annotated(ConsistentRegionService.class, ConsistentRegionTestService.class),
        table(OPERATOR));
  }

  /* The controller's API: every path, with every kind of token. */
  @Test
  public void controllerApi() throws Exception {
    for (var row : CONTROLLER) {
      var what = row.toString();
      /* No token, a wrong one: 401, whatever the path. */
      assertEquals(what, 401, status(server, row, JOB_A, null));
      var wrong = send(server, row.method, row.path(JOB_A), row.type, row.body, "wrong");
      assertEquals(what, 401, wrong.statusCode());
      assertTrue(
          what,
          wrong
              .headers()
              .firstValue("WWW-Authenticate")
              .orElse("")
              .contains("error=\"invalid_token\""));
      /* The instance's token: anything. */
      assertAllowed(what + " (instance)", status(server, row, JOB_A, ADMIN));
      /* The job's own token. */
      var own = status(server, row, JOB_A, TOKEN_A);
      /* Another job's token, on a path of job A. */
      var other = status(server, row, JOB_A, TOKEN_B);
      switch (row.access) {
        case INSTANCE:
          assertEquals(what + " (own job)", 403, own);
          assertEquals(what + " (other job)", 403, other);
          break;
        case ANY_JOB:
          assertAllowed(what + " (own job)", own);
          assertAllowed(what + " (other job)", other);
          break;
        case OWN_JOB:
          assertAllowed(what + " (own job)", own);
          assertEquals(what + " (other job)", 403, other);
          break;
        default:
          throw new AssertionError(row.access);
      }
    }
  }

  /*
   * The consistent region operator's API: the operator's own job's token may do what its PEs do,
   * not kill it; it does not know other jobs' tokens (401, as wrong tokens).
   */
  @Test
  public void operatorApi() throws Exception {
    for (var row : OPERATOR) {
      var what = row.toString();
      assertEquals(what, 401, status(crServer, row, CR_JOB, null));
      assertEquals(what, 401, status(crServer, row, CR_JOB, "wrong"));
      assertEquals(what + " (other job)", 401, status(crServer, row, CR_JOB, TOKEN_A));
      if (row.access == Access.INSTANCE) {
        /* The kill: forbidden to the job (the test JVM would exit), not tried with the instance's. */
        assertEquals(what + " (own job)", 403, status(crServer, row, CR_JOB, TOKEN_CR));
        continue;
      }
      assertAllowed(what + " (instance)", status(crServer, row, CR_JOB, ADMIN));
      assertAllowed(what + " (own job)", status(crServer, row, CR_JOB, TOKEN_CR));
    }
  }

  /*
   * A refused request does not reach the resource: another job's token cannot change the
   * connectivity of a PE of job A, nor job A's own token the width of its parallel region.
   */
  @Test
  public void refusedWritesChangeNothing() throws Exception {
    var pe =
        com.ibm.streams.controller.instance.utils.ProcessingElementUtils.makeProcessingElement(
            JOB_A, java.math.BigInteger.ZERO);
    mockInstance.getProcessingElementStore().put(pe);
    var before = pe.getSpec().getConnectivity();
    var path = "/api/state/job/" + JOB_A + "/pe/0/connectivity";
    assertEquals(403, send(server, "PUT", path, JSON, "\"Full\"", TOKEN_B).statusCode());
    assertEquals(before, pe.getSpec().getConnectivity());
    assertEquals(204, send(server, "PUT", path, JSON, "\"Full\"", TOKEN_A).statusCode());
    assertEquals(
        com.ibm.streams.controller.crds.pes.Connectivity.Full, pe.getSpec().getConnectivity());
    var width = "/api/state/job/" + JOB_A + "/pr/pr/width";
    assertEquals(403, send(server, "PUT", width, JSON, "2", TOKEN_A).statusCode());
  }

  /*
   * The job a path names is the one its resource method gets, decoded: encoded names, dot segments
   * and encoded slashes do not lead another job's request through. Jersey's own methods (OPTIONS)
   * are the instance's alone; HEAD is the GET's.
   */
  @Test
  public void pathTricks() throws Exception {
    for (var path :
        List.of(
            "/api/state/job/%6Aobb/pe/0/connectivity",
            "/api/state/job/joba/../jobb/pe/0/connectivity",
            "/api/state/job/joba/..%2Fjobb/pe/0/connectivity",
            "/api/state/job/joba%2F..%2Fjobb/pe/0/connectivity",
            "/api/state/job/jobb%00/pe/0/connectivity",
            "/api/state/job/jobb;joba/pe/0/connectivity",
            "/api/state/job/jobb/pe/0/connectivity?jobName=joba",
            "/api/subscriptions/job/jobb/pe/0",
            "//api/state/job/jobb/pe/0/connectivity")) {
      var status = send(server, "GET", path, null, null, TOKEN_A).statusCode();
      assertTrue(path + ": " + status, status == 403 || status == 404 || status == 400);
    }
    /*
     * The ID of a PE is a number: with the token of job joba, ".../job/joba/pe/b-3" does not name
     * PE 3 of job joba-b (the subscriptions of a PE are kept under "<job>-<PE ID>").
     */
    var ab = "joba-b";
    mockInstance.getJobStore().put(job(ab, "uid-ab"));
    var exp =
        com.ibm.streams.controller.instance.utils.ExportUtils.makeNamedExport(
            "Export", "Stream", ab, java.math.BigInteger.valueOf(3), java.math.BigInteger.ZERO);
    var imp =
        com.ibm.streams.controller.instance.utils.ImportUtils.makeNamedImport(
            JOB_B, "Import", "Stream", JOB_B, java.math.BigInteger.ZERO, java.math.BigInteger.ZERO);
    mockInstance.getExportStore().put(exp);
    mockInstance.getImportStore().put(imp);
    mockInstance.getSubscriptionBoard().add(exp, imp);
    assertTrue(mockInstance.getSubscriptionBoard().containsKey(ab + "-3"));
    mockInstance.getJobTokenRegistry().register(ab, "uid-ab", TOKEN_CR, "job:secret-ab");
    assertEquals(
        200,
        send(server, "GET", "/api/subscriptions/job/" + ab + "/pe/3", null, null, TOKEN_CR)
            .statusCode());
    for (var path :
        List.of(
            "/api/subscriptions/job/joba/pe/b-3",
            "/api/subscriptions/job/joba/pe/-b-3",
            "/api/subscriptions/job/joba/pe/b-3/export/0",
            "/api/subscriptions/job/joba/pe/03-",
            "/api/subscriptions/job/joba/pe/%62-3")) {
      var status = send(server, "GET", path, null, null, TOKEN_A).statusCode();
      assertTrue(path + ": " + status, status == 404 || status == 400);
    }
    assertEquals(
        403,
        send(server, "GET", "/api/subscriptions/job/" + ab + "/pe/3", null, null, TOKEN_A)
            .statusCode());
    var own = "/api/state/job/" + JOB_A + "/pe/0/connectivity";
    assertEquals(403, send(server, "OPTIONS", own, null, null, TOKEN_A).statusCode());
    assertAllowed("HEAD", send(server, "HEAD", own, null, null, TOKEN_A).statusCode());
    assertEquals(403, send(server, "OPTIONS", own, null, null, TOKEN_B).statusCode());
    assertEquals(403, send(server, "GET", "/application.wadl", null, null, TOKEN_A).statusCode());
  }

  /*
   * The token of a deleted job, still known while its PEs stop, does not reach a later job of the
   * same name: the controller checks the UID of the job the path names.
   */
  @Test
  public void staleTokenOfAnEarlierJob() throws Exception {
    var later = JobUtils.makeJob("jobc");
    later.getMetadata().setUid("uid-new");
    mockInstance.getJobStore().put(later);
    var registry = mockInstance.getJobTokenRegistry();
    registry.register("jobc", "uid-old", TOKEN_CR, "job:old");
    var path = "/api/state/job/jobc/pe/0/connectivity";
    assertEquals(403, send(server, "GET", path, null, null, TOKEN_CR).statusCode());
    assertEquals(403, send(server, "PUT", path, JSON, "\"None\"", TOKEN_CR).statusCode());
    /* The ANY_JOB read stays open to it. */
    assertAllowed(
        "name",
        send(server, "GET", "/api/state/job/by-id/1/name", null, null, TOKEN_CR).statusCode());
    registry.register("jobc", "uid-new", TOKEN_CR, "job:new");
    assertAllowed("current", send(server, "GET", path, null, null, TOKEN_CR).statusCode());
  }

  /*
   * When the controller does not know the UID of the job a path names (its store has no such job
   * yet, as just after a start, or a job without a UID), the job's name decides: the resource then
   * answers for a job it may not have (400).
   */
  @Test
  public void uidUnknownFallback() throws Exception {
    var registry = mockInstance.getJobTokenRegistry();
    registry.register("jobd", "uid-d", TOKEN_CR, "job:d");
    var path = "/api/state/job/jobd/pe/0/connectivity";
    assertEquals(400, send(server, "GET", path, null, null, TOKEN_CR).statusCode());
    mockInstance.getJobStore().put(JobUtils.makeJob("jobd"));
    assertAllowed("no UID", send(server, "GET", path, null, null, TOKEN_CR).statusCode());
    assertEquals(
        403,
        send(server, "GET", "/api/state/job/" + JOB_A + "/pe/0/connectivity", null, null, TOKEN_CR)
            .statusCode());
  }

  /*
   * The registry keeps the tokens of jobs of one name and two UIDs apart (a job deleted and
   * submitted again): registering or forgetting one never touches the other.
   */
  @Test
  public void registryKeepsJobsOfOneNameApart() {
    var registry = new JobTokenRegistry();
    registry.register("x", "uid2", TOKEN_B, "job:2", "x-api-token-bbbbbbbbbb");
    registry.register("x", "uid1", TOKEN_A, "job:1", "x-api-token-aaaaaaaaaa");
    assertEquals(Optional.of(ApiPrincipal.job("x", "uid2")), registry.authenticate(TOKEN_B));
    assertEquals(Optional.of(ApiPrincipal.job("x", "uid1")), registry.authenticate(TOKEN_A));
    registry.forget("x", "uid1");
    assertTrue(registry.authenticate(TOKEN_A).isEmpty());
    assertEquals("x-api-token-bbbbbbbbbb", registry.get("x", "uid2").orElseThrow().getSecretName());
  }

  /* A job's token is forgotten with its job: refused (401) from then on. */
  @Test
  public void forgottenToken() throws Exception {
    var path = "/api/state/job/" + JOB_A + "/pe/0/connectivity";
    assertAllowed("before", send(server, "GET", path, null, null, TOKEN_A).statusCode());
    mockInstance.getJobTokenRegistry().forget(JOB_A, "uid-other");
    assertAllowed("other UID", send(server, "GET", path, null, null, TOKEN_A).statusCode());
    mockInstance.getJobTokenRegistry().forget(JOB_A, "uid-a");
    assertEquals(401, send(server, "GET", path, null, null, TOKEN_A).statusCode());
    /* A new token of the job replaces the old one. */
    mockInstance.getJobTokenRegistry().register(JOB_A, "uid-a", TOKEN_B, "job:secret-a2");
    assertAllowed("new token", send(server, "GET", path, null, null, TOKEN_B).statusCode());
    assertEquals(
        403,
        send(server, "GET", "/api/state/job/" + JOB_B + "/pe/0/connectivity", null, null, TOKEN_B)
            .statusCode());
    var registry = new JobTokenRegistry();
    registry.register(JOB_A, "uid", TOKEN_A, "job:1");
    registry.register(JOB_A, "uid", TOKEN_B, "job:2");
    assertTrue(registry.authenticate(TOKEN_A).isEmpty());
    assertEquals(Optional.of(ApiPrincipal.job(JOB_A, "uid")), registry.authenticate(TOKEN_B));
    assertEquals("job:2", registry.get(JOB_A, "uid").orElseThrow().getStamp());
    assertFalse(registry.get(JOB_A, "uid").orElseThrow().toString().contains(TOKEN_B));
    assertTrue(registry.authenticate(" ").isEmpty());
    assertTrue(registry.authenticate(null).isEmpty());
  }
}
