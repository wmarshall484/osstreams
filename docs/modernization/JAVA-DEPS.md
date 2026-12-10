# Java dependencies

The Java control plane (the Kubernetes controller) and the Java operator
runtime now run on current dependencies and on current Kubernetes. This
builds on the [Java 17 port](JAVA17.md) and works through its follow-ups.

Result, from a clean build on OpenJDK 17:

- `mvn -ntp package` and
  `mvn -ntp -DskipTests=false -Dassembly.skipAssembly=true package` pass.
- Tests: 128 run, 0 failed, 2 skipped (45 in `spl.expressions`, 83 in the
  controller), as in the [baseline](BASELINE.md).
- No installed dependency has a known critical or high advisory
  ([Advisories](#advisories)).
- javac reports no deprecated-for-removal API use (77 warnings before).
- No new `--add-opens`.

## Kubernetes APIs

Two API groups that the controller used were removed in Kubernetes 1.22:

| Object | Was | Now |
|---|---|---|
| Role, ClusterRole, RoleBinding, ClusterRoleBinding (operator and Prometheus templates) | `rbac.authorization.k8s.io/v1beta1` | `rbac.authorization.k8s.io/v1` (same schema) |
| CRD lookups in the custom resource factories | `apiextensions.k8s.io/v1beta1` | `apiextensions.k8s.io/v1` (the CRD manifests already were v1) |

The `extensions/thirdpartyresources` rule was dropped from the Prometheus
operator role (removed in 1.8). The other manifests already used current
groups (`apps/v1`, `v1`, `apiextensions.k8s.io/v1`).

## fabric8 kubernetes-client 4.11.1 to 7.9.0

7.9.0 is the latest 7.x. The custom resource schemas and the controller's
behavior are unchanged.

- **HTTP client**: the JDK `java.net.http` client
  (`kubernetes-httpclient-jdk`) instead of the default Vert.x/Netty one, so
  okhttp, okio and logging-interceptor are gone and nothing replaces them.
- **microbean-kubernetes-controller** 0.3.0 only works with kubernetes-client
  4.x and is unmaintained. Its 12 classes are vendored, under their Apache 2.0
  license, as `org.microbean.kubernetes.controller` in the controller module,
  and ported: the `Reflector` lists and watches through `Listable`/`Watchable`
  with `ListOptions`, handles `BOOKMARK` events and the `WatcherException`
  form of `onClose`; the documentation-only `net.jcip` and
  `org.microbean.development` annotations are removed. See its
  `package-info.java`.
- **Custom resources** use the annotation model: each class is a
  `CustomResource<Spec, Void>` with `@Group`, `@Version`, `@Kind`, `@Plural`
  and `@Singular`, and implements `Namespaced`. The `Doneable*` classes and
  `KubernetesDeserializer.registerCustomKind` are gone. Clients come from
  `client.resources(X.class, XList.class)`. The factories still look the CRDs
  up at start, so a missing CRD still fails fast.
- **Writes**: `createOrReplace(x)` became `resource(x).createOr(update)`,
  `create(x)` became `resource(x).create()`. The Job replace is an `update()`
  that fetches the current resource version and retries on 409 (4.x
  `replace()` did the same internally). `patch(x)` keeps its 4.x meaning: a
  JSON patch computed against the current server state.
- **Other API changes**: `KubernetesClientBuilder` instead of
  `DefaultKubernetesClient`; `client.v1().events()`; `ResourceRequirements`
  takes a list of resource claims; `Serialization.asJson` became the
  controller's own `ObjectMapper`.
- **Null namespaces**: 7.x rejects `inNamespace(null)`, which 4.x mapped to
  the client's namespace. ConsistentRegion metadata had no namespace; it now
  takes the owning Job's.
- **Bundle download** (`BundleUtils`) uses the JDK `HttpClient` (follows
  redirects, 10 s connect and request timeouts, non-2xx is an error).
- Jackson 2.23 and Bouncy Castle `jdk18on` came with this step, because
  kubernetes-client 7 requires them.

Behavior notes:

- In 7.x, `CustomResource.equals`/`hashCode` compare metadata, spec and status
  (4.x used identity). No controller code depends on either.
- `JobFactory.resetJob` recreates a Job with its old `resourceVersion` set;
  this predates the migration and is unchanged (a real API server rejects a
  create with a resource version).

### Test mock server

The controller tests run against an in-process mock API server
(`com.ibm.streams.mock.server.KubernetesServer`). Two changes were needed:

- kubernetes-client 7 takes a watch that ends within 2 seconds without any
  event as "resource version too old" and restarts the list and watch. The
  mock answered idle watches at once, which caused restart storms. It now
  holds a watch until there is an event or 5 seconds pass, as an API server
  does, and the client uses HTTP watches.
- Holding watches open needs a thread per request, and concurrent writes could
  publish resource version N + 1 before N: a watch then resumed after N + 1
  and never reported N, so jobs stayed in `Submitting` under load. Writes and
  reads now hold one lock.

## Dependency upgrades

Versions resolved in the install tree (`ext/lib`) or, where marked, only at
build or test time.

| Dependency | Was | Now | Notes |
|---|---|---|---|
| fabric8 kubernetes-client and model | 4.11.1 | 7.9.0 | model split into more jars, see below |
| okhttp, okio, logging-interceptor | 3.12.1, 1.15.0, 3.12.1 | removed | JDK HTTP client |
| microbean-kubernetes-controller | 0.3.0 | vendored source | with microbean-development-annotations, jcip-annotations removed |
| zjsonpatch | 0.3.0 | 7.9.0 (`io.fabric8`) | |
| snakeyaml | 1.26 | 2.5 | plus snakeyaml-engine 3.0.1 (kubernetes-client) |
| Jackson | 2.11.2 | 2.23.0 (annotations 2.23) | jackson-bom |
| Bouncy Castle | bcprov/bcpkix-jdk15on 1.66 | bcprov/bcpkix/bcutil-jdk18on 1.87 | |
| log4j | 1.2.17 | reload4j 1.2.27 | drop-in fork, same `org.apache.log4j` API and configuration |
| slf4j | api 1.7.22, slf4j-log4j12 1.7.13, jul-to-slf4j 1.7.13 | 2.0.20, slf4j-reload4j, jul-to-slf4j | |
| Guava | 24.1.1-jre | 33.8.0-jre | |
| Gson | 2.3.1 | 2.15.0 | |
| commons-compress | 1.19 | 1.28.0 | brings commons-lang3 3.18.0 |
| commons-io | 2.4 | 2.22.0 | |
| commons-codec | 1.10 | 1.23.0 | |
| commons-beanutils | 1.9.2 | 1.11.0 | via commons-validator |
| dnsjava | 2.1.8 | 3.7.1 | |
| Jersey | 2.27 | 2.48 | latest 2.x (`javax.ws.rs`) |
| HK2 | 2.5.0 | 2.6.1 | the version Jersey 2.48 uses |
| JAX-RS API | javax.ws.rs-api 2.1.1 | jakarta.ws.rs-api 2.1.6 | same `javax.ws.rs` package |
| Annotation API | javax.annotation-api 1.2 and jakarta.annotation-api 1.3.4 | jakarta.annotation-api 1.3.5 | one copy of `javax.annotation` |
| Inject API | javax.inject 2.5.0-b42 and jakarta.inject 2.5.0 | jakarta.inject 2.6.1 | one copy of `javax.inject` |
| Batik | 1.7 | 1.20 | spldoc diagrams |
| xmlgraphics-commons | 1.2 | 2.12 | from Batik |
| fop, avalon-framework, xalan | 0.94, 4.3.1, 2.6.0 | removed | only Batik 1.7 needed them; XSLT is the JDK's |
| JUnit | 4.10 | 4.13.2 | test |
| Netty | 4.1.136 | 4.1.142 | test only (fabric8 mockwebserver) |
| Ant | 1.10.9 | 1.10.18 | build time only (exception generator) |

Code changes for the upgrades: `IOUtils.toInputStream(String, Charset)`
(commons-io no longer declares `IOException` there). The rest compiled
unchanged.

## Deprecated-for-removal APIs

javac reported 77 uses; there are none left.

- 73 boxed primitive constructors (`new Integer(...)` and so on, 61 of them in
  spldoc) became `valueOf`, `parseX`, `Boolean.TRUE`/`FALSE` or a cast
  (`new Double(x).intValue()` is `(int) x`). None of the values is compared
  with `==`.
- `OperatorThreadFactory` no longer calls `ThreadGroup.setDaemon` and
  `destroy`. The operator's thread group stays, because threads that operator
  code creates inherit its uncaught-exception handling. From Java 19 these
  calls do nothing and an empty group is released; on Java 17 the empty group
  stays referenced by its parent until the PE exits (at most two per
  operator).
- `OperatorClassLoader` creates its class loader directly instead of in
  `AccessController.doPrivileged`: no security manager is ever installed.

The manifest updater (`com.ibm.streams.manifest.Main`, run when the install
tree is assembled) now fails the build when a `Class-Path` entry does not
resolve to a jar in the install tree, when a jar cannot be read, or when a
walk fails. It used to print a stack trace, skip the rest of the tree and exit
0. It reports every problem before exiting with status 1.

## Advisories

Checked with [OSV](https://osv.dev) (one batch query per artifact list, no
local database): the jars of the install tree mapped to their Maven
coordinates, and every artifact of `mvn dependency:tree` (all scopes).

<!-- ADVISORY-TABLES -->

## Runtime class path

Java code in the install tree finds third-party jars only through the
`Class-Path` entries of the `lib/` and `system/impl/lib/` jars' manifests,
which the build regenerates. No C++ code, script or packaging file names a
jar under `ext/lib`, so nothing outside the Maven build needs to change.

<!-- CLASSPATH-CHANGES -->

## Remaining

- **Prometheus operator** v0.35.0 (in the metrics templates) registers its own
  CRDs through `apiextensions.k8s.io/v1beta1`, so it cannot start on
  Kubernetes 1.22 or later, and its role lacks `secrets`. It needs a current
  prometheus-operator release; out of scope here.
- **commons-lang 2.4**: CVE-2025-48924 (moderate). There is no fixed 2.x;
  the fix is moving the remaining `org.apache.commons.lang` uses to
  commons-lang3.
- **Eclipse platform jars** (`org.eclipse.core.runtime` 3.12.0 and its
  companions, used by the SPL tooling): CVE-2023-4218 (moderate, XXE when
  reading workspace files), fixed in 3.29.0, which needs the whole Eclipse
  platform set moved together.
- The roadmap replaces the Java controller with a Go controller; the vendored
  microbean code goes with it.
