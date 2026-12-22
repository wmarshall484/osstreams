# Java dependencies

The Java control plane (the Kubernetes controller) and the Java operator
runtime now run on current dependencies and on current Kubernetes. This
builds on the [Java 17 port](JAVA17.md) and works through its follow-ups.

Result, from a clean build in the modern builder image
(`streams-builder-modern:7`, OpenJDK 17) through the top-level Makefile, as CI
runs it:

- `make platform` and `make runtime BUILD_TYPE=Release` pass; the latter
  generates the standard toolkit's SPLDOC, whose 38 operator diagrams Batik
  draws.
- `make platform-test`: 131 run, 0 failed, 2 skipped (45 in
  `spl.expressions`, 86 in the controller): the 128 of the
  [baseline](BASELINE.md) and 3 that the Kubernetes work added.
- `make runtime-test`: 42/42.
- `sc -T` standalone applications run: Beacon -> Custom without Java;
  Beacon -> `JavaOp` (the `PassThrough` sample) -> `JavaOp` (an operator that
  logs through log4j, which resolves to `ext/lib/reload4j-1.2.27.jar`; its
  messages reach the SPL trace and log) -> Custom, beside a `JavaOp` with the
  `LoggerUseExample` sample; and an application with an annotated Java
  primitive operator.
- `spl-make-doc`, now without the Eclipse platform jars, generates the same
  SPLDOC as before for the standard toolkit and for a test toolkit.
- Every `Class-Path` entry of the install tree resolves (618), and no
  Streams jar's class path holds a class twice.
- No installed dependency, and no artifact of `mvn dependency:tree`, has a
  known advisory ([Advisories](#advisories)).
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
  `org.microbean.development` annotations are removed. `Controller` can wait
  until its consumer has processed the first list
  (`awaitInitialConsumption`), which a restarted controller needs before it
  resumes jobs. See its `package-info.java`.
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
- `JobFactory.resetJob` recreated a Job with its old `resourceVersion` set,
  which a real API server rejects: a job that a restarted controller found in
  `Submitting` was deleted and never came back. It is gone; restarted
  controllers resume such jobs (see KUBERNETES.md, "Controller restarts").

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
- A list gave the smallest resource version of its items, so a watch from it
  replayed older states of the other items (a running pod reported Pending
  again, a launched PE with launch count 0). Nothing noticed while every test
  started its controller on an empty server; a controller started over
  existing resources (`ControllerRestartTest`) relaunched PEs. A list now
  gives the latest version of the resources it matches, deleted ones
  included, as an API server gives the version of the collection. The status
  of a pod can be written (`.../pods/<name>/status`), as the kubelet does.

One controller bug surfaced with the new client: the pod state machine
(`PodStateMachine`) counted HostPool events and let a pod continue once the
count equaled the job's HostPool count. Modifications count as events too,
and a re-list after a watch restart reports every known HostPool again, so
the count could overshoot and leave pods waiting forever (seen in
`KubernetesServerStressTest` under load: a 10-PE job stuck in `Submitting`
with one pod). It now keeps the set of HostPool names. A HostPool or Job
event also stopped evaluating a job's pods at the first one that still
waited; it now evaluates all of them.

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
| commons-compress | 1.19 | 1.28.0 | |
| commons-lang | 2.4 | removed | uses moved to commons-lang3 and commons-text, see [commons-lang 2](#commons-lang-2) |
| commons-lang3 | (none) | 3.20.0 | managed; commons-compress needs 3.18.0 or later, commons-text 3.20.0 |
| commons-text | (none) | 1.15.0 | CSV tokenizer and XML escaping |
| commons-io | 2.4 | 2.22.0 | |
| commons-codec | 1.10 | 1.23.0 | |
| commons-beanutils | 1.9.2 | 1.11.0 | via commons-validator |
| dnsjava | 2.1.8 | 3.7.1 | |
| Jersey | 2.27 | 2.48 | latest 2.x (`javax.ws.rs`); the controller now declares `jersey-media-jaxb`, which `jersey-server` no longer brings and the REST API's XML bodies need |
| HK2 | 2.5.0 | 2.6.1 | the version Jersey 2.48 uses |
| JAX-RS API | javax.ws.rs-api 2.1.1 | jakarta.ws.rs-api 2.1.6 | same `javax.ws.rs` package |
| Annotation API | javax.annotation-api 1.2 and jakarta.annotation-api 1.3.4 | jakarta.annotation-api 1.3.5 | one copy of `javax.annotation` |
| Inject API | javax.inject 2.5.0-b42 and jakarta.inject 2.5.0 | jakarta.inject 2.6.1 | one copy of `javax.inject` |
| Batik | 1.7 | 1.20 | spldoc diagrams |
| xmlgraphics-commons | 1.2 | 2.12 | from Batik |
| fop, avalon-framework, xalan | 0.94, 4.3.1, 2.6.0 | removed | only Batik 1.7 needed them; XSLT is the JDK's |
| Eclipse platform: `core.runtime` 3.12.0, `core.contenttype`, `core.jobs`, `core.resources`, `core.expressions`, `core.filesystem`, `equinox.app`, `equinox.common`, `equinox.preferences`, `equinox.registry`, `osgi` | 3.12.0 and companions | removed | unused at run time, see [Eclipse platform jars](#eclipse-platform-jars); EMF 2.12 stays |
| JUnit | 4.10 | 4.13.2 | test |
| Netty | 4.1.136 | 4.1.142 | test only (fabric8 mockwebserver) |
| Ant | 1.10.9 | 1.10.18 | build time only (exception generator) |

Code changes for the upgrades: `IOUtils.toInputStream(String, Charset)`
(commons-io no longer declares `IOException` there). The rest compiled
unchanged.

### commons-lang 2

commons-lang 2.4 (CVE-2025-48924, no fixed 2.x release) was used by the
platform model and the controller. Each use moved to the maintained
library:

| commons-lang 2.4 | Now | Used for |
|---|---|---|
| `builder.EqualsBuilder`, `HashCodeBuilder`, `CompareToBuilder` (19 classes) | `org.apache.commons.lang3.builder`, same classes | model `equals`, `hashCode`, `compareTo` |
| `RandomStringUtils.random(5, true, true)` | `RandomStringUtils.insecure().next(5, true, true)` (lang3) | pod and ConfigMap name suffixes |
| `text.StrTokenizer.getCSVInstance` | `org.apache.commons.text.StringTokenizer.getCSVInstance` | `SubmissionTimeValue.getValueList` |
| `StringEscapeUtils.escapeXml` | `ModelDumper.escapeXml`: commons-text `ESCAPE_XML10` plus numeric references from U+007F up | `RuntimeConstant` and `Annotation` model dumps (`toString`) |

lang3 deprecates its own `StrTokenizer` and `StringEscapeUtils` in favor of
commons-text, and the static `RandomStringUtils` methods in favor of
`secure()`/`insecure()`; `insecure()` keeps the non-cryptographic generator
of 2.x. A side-by-side run of both libraries (182 checks) gave identical
results for the CSV tokenizer (18 inputs, quoting, empty and unterminated
tokens), for the builders (hash codes of every `append` type the model uses,
arrays, `null`, `appendSuper`; equals and compare results) and for the
random alphabet (`[0-9A-Za-z]`, 62 characters). The XML escaping differs in
four cases: U+007F becomes `&#127;` (2.x wrote it as is); C0 control
characters other than tab, CR and LF, which 2.x wrote as is, and U+FFFE,
which it wrote as `&#65534;`, are dropped, since XML 1.0 does not allow them
(the commons-text documentation says the same of U+FFFF and unpaired
surrogates); and a supplementary character is one numeric reference
(`&#128512;`) instead of one per surrogate (`&#55357;&#56832;`).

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

## Eclipse platform jars

`org.eclipse.core.runtime` 3.12.0 (CVE-2023-4218, moderate: XXE when
reading workspace files, fixed in 3.29.0) came with ten companion bundles,
which only `spl-make-doc` had on its class path. Two ways out were
evaluated:

- **Move the set to fixed releases.** Current Eclipse bundles depend on
  each other through exact versions, so the open ranges that BASELINE.md
  patch 01 pins are gone, and `core.runtime` 3.35.100 and most companions
  are built for Java 17. But `core.resources` 3.25.0 and `core.filesystem`
  1.12.0 require Java 25, so these two would stay at 3.24.100 and 1.11.500,
  and the set brings JNA 5.19.1, `jna-platform` and
  `org.osgi.service.prefs` into `ext/lib`.
- **Remove them.** `spl-make-doc` does not run inside OSGi and uses none of
  them at run time:
  - its only reference was `org.eclipse.core.runtime.Path.SEPARATOR`, a
    `char` constant (`'/'`) that javac inlines; it is now
    `Constants.PATH_SEPARATOR`;
  - four `BundleActivator` classes, left over from the Eclipse plug-in, were
    never loaded (the jar has no OSGi headers and nothing referenced them);
    they are deleted;
  - EMF (`emf.common` and `emf.ecore` 2.12.0, `emf.ecore.xmi` 2.11.1), for
    which spldoc's models are generated, runs standalone: its poms declare
    no dependencies, and it calls the Eclipse platform only when
    `Platform.isRunning()`.

The eleven jars were removed: `core.runtime`, `core.contenttype`,
`core.jobs`, `core.resources`, `core.expressions`, `core.filesystem`,
`equinox.app`, `equinox.common`, `equinox.preferences`, `equinox.registry`
and `osgi`, from the spldoc module, the root `dependencyManagement` (with
their Java 8 pins) and `ext/lib`. The legacy reference build is not
affected: it builds pristine `main`.

Checked with the install trees from before and after, in the builder image:

- OSV: `core.runtime` 3.12.0 and CVE-2023-4218 are gone from both lists
  ([Advisories](#advisories)).
- `spl-make-doc` generates the standard toolkit's SPLDOC (128 files, with the
  command `make runtime` uses) and that of a test toolkit with an SPL type,
  function and composite and an annotated Java primitive operator
  (`spl-make-toolkit`, then `spl-make-doc`). The outputs from before and
  after are byte-identical except `dita.list` and `dita.xml.properties`,
  which hold a timestamp and the output path.
- Classes the `spl-make-doc` JVMs load (`-Xlog:class+load`, one log per
  JVM): before, 384 EMF classes and 7 of the platform (`Platform`,
  `InternalPlatform`, `NLS` and its helpers, for EMF's
  `Platform.isRunning()`); after, the same 384 EMF classes and none of the
  platform.
- CI generates the standard toolkit's SPLDOC in `make runtime`.

## Operator runtime log4j configuration

The C++ runtime starts the PE JVM with
`-Dlog4j.configuration=com/ibm/streams/operator/internal/logtrace/log4j/log4j.properties`
(`JNIUtils.cpp`; `CodeGenHelper.cpp` and the `JavaOp` operator's
`verify.pm` pass it too). That file routes the root logger to the SPL trace
appender and `com.ibm.streams.operator.log` to the SPL log, with the
appender classes taken from system properties that `JNISPLRuntimeBridge`
sets. The resource entry of `com.ibm.streams.operator.impl/pom.xml` pointed
at `src/`, where the path does not exist (the file is under
`src/main/java/`), so no jar had it: log4j found no configuration and Java
operators' log4j output was dropped ("log4j:WARN No appenders could be
found"). It now points at `src/main/java/`, and the file is in
`com.ibm.streams.operator.internal.jar` at that path. The log4j root level
follows the PE trace level (`logtrace.Setup`), so disabled levels stay
cheap.

With the file found, log4j could not create the appenders it names
(`log4j:ERROR Could not instantiate class
[com.ibm.streams.operator.internal.jni.JNITraceAppender]`,
`ClassNotFoundException`). The PE loads the operator API,
`com.ibm.streams.operator.internal.jar` and reload4j through one class
loader, and the JNI bridge (`com.ibm.streams.operator.internal.javaop.jar`)
through a child of it, which is the thread's context class loader. log4j
1.2.17 tried the context class loader first and found the JNI appenders
there; reload4j 1.2.27 loads appender classes with `Class.forName`, from its
own loader only. The appenders log4j creates are now
`RuntimeAppenders.SPLTrace` and `RuntimeAppenders.SPLLog`, in
`com.ibm.streams.operator.internal.jar` beside `TraceAppender` and
`LogAppender`. `JNISPLRuntimeBridge` registers the JNI senders they send
through (`RuntimeAppenders.register`) before it sets up logging, and
`JNITraceAppender` and `JNILogAppender` are deleted.

The sample operators had the same defect: the resource bundle of
`LoggerUseExample` (`com/ibm/streams/operator/samples/operators/messages.properties`)
was not in `com.ibm.streams.operator.samples.jar`, so creating the operator
failed with `MissingResourceException`. It is packaged now.

Checked:

- `unzip -l`: `log4j.properties` (1437 bytes) is in
  `system/impl/lib/com.ibm.streams.operator.internal.jar` and
  `messages.properties` in `lib/com.ibm.streams.operator.samples.jar`;
  neither jar had them before.
- A JVM with the operator class path and `-Dlog4j.configuration`: before,
  the resource is not found and log4j has no appenders; after, reload4j reads
  the file from the jar, root logger events reach `SPLTRACE`,
  `com.ibm.streams.operator.log` events reach `SPLLOG`, and of those only the
  ones at DEBUG or below also reach `SPLLOGTRACE` (the `LevelRangeFilter`).
  Creating `LoggerUseExample` fails before with `MissingResourceException`
  and works after.
- The smoke application (`sc -T`, standalone run) with an operator that logs
  through log4j at ERROR and DEBUG and, on `com.ibm.streams.operator.log`,
  at WARN, and a `JavaOp` with `LoggerUseExample`: before, log4j prints
  three `log4j:WARN` lines, the messages are lost and the PE fails to create
  `LoggerUseExample`; after, the error is in the SPL trace
  (`ERROR #splapptrc ... Log4jEcho initialized through log4j`), the warning
  in the SPL log (`WARN #splapplog ... Log4jEcho log warning through log4j`),
  DEBUG is below the default trace level, `LoggerUseExample` logs
  `Example warn message`, all tuples arrive, and log4j prints no warning or
  error.

## Annotated Java primitive operators in sc

The test toolkit of [Eclipse platform jars](#eclipse-platform-jars) showed
that `sc` could not compile an application with an annotated Java primitive
operator; the tree from before this work fails the same way. `sc` runs the
operator's compile-time check (`OperatorCompileTime.verify`) through JNI,
here from a thread whose context class loader is null.
`JAXBContext.newInstance(String)` takes that loader, and the javax.xml.bind
2.3 API then throws a `NullPointerException`
(`ModuleUtil.getClassesFromContextPath`), so `sc` stops with `CDISP0118E
ERROR: Error calling verify method`. The check now passes the class loader
of the model classes; the application compiles and its standalone run
prints the expected tuples.

## Advisories

Checked with [OSV](https://osv.dev) (one batch query per artifact list, no
local database): the jars of the install tree mapped to their Maven
coordinates, and every artifact of `mvn dependency:tree` (all scopes).

Before, the baseline install tree had 23 artifacts with advisories: 3
critical, 37 high, 28 moderate and 1 low.

| Artifact | Version | Critical | High | Moderate | Low | Critical and high |
|---|---|---|---|---|---|---|
| `com.fasterxml.jackson.core:jackson-core` | 2.11.2 |  | 3 | 1 |  | CVE-2025-52999, CVE-2026-68494, CVE-2026-89425 |
| `com.fasterxml.jackson.core:jackson-databind` | 2.11.2 |  | 8 | 7 |  | CVE-2020-36518, CVE-2021-46877, CVE-2022-42003, CVE-2022-42004, CVE-2026-54512, CVE-2026-54513, CVE-2026-91776, CVE-2026-91777 |
| `com.google.code.gson:gson` | 2.3.1 |  | 1 |  |  | CVE-2022-25647 |
| `com.google.guava:guava` | 24.1.1-jre |  | 1 | 1 | 1 | CVE-2026-102554 |
| `com.squareup.okhttp3:okhttp` | 3.12.1 |  | 1 |  |  | CVE-2021-0341 |
| `com.squareup.okio:okio` | 1.15.0 |  |  | 1 |  |  |
| `commons-beanutils:commons-beanutils` | 1.9.2 |  | 3 |  |  | CVE-2014-0114, CVE-2019-10086, CVE-2025-48734 |
| `commons-io:commons-io` | 2.4 |  | 1 | 1 |  | CVE-2024-47554 |
| `commons-lang:commons-lang` | 2.4 |  |  | 1 |  |  |
| `dnsjava:dnsjava` | 2.1.8 |  | 1 |  |  | CVE-2024-25638 |
| `io.fabric8:kubernetes-client` | 4.11.1 |  | 1 |  |  | CVE-2021-20218 |
| `log4j:log4j` | 1.2.17 | 3 | 3 |  |  | CVE-2019-17571, CVE-2021-4104, CVE-2022-23302, CVE-2022-23305, CVE-2022-23307, CVE-2023-26464 |
| `org.apache.commons:commons-compress` | 1.19 |  | 4 | 1 |  | CVE-2021-35515, CVE-2021-35516, CVE-2021-35517, CVE-2021-36090 |
| `org.apache.xmlgraphics:batik-bridge` | 1.7 |  | 2 | 1 |  | CVE-2022-42890, CVE-2022-44729 |
| `org.apache.xmlgraphics:batik-script` | 1.7 |  |  | 1 |  |  |
| `org.apache.xmlgraphics:batik-transcoder` | 1.7 |  | 1 |  |  | CVE-2022-44729 |
| `org.apache.xmlgraphics:fop` | 0.94 |  | 1 |  |  | CVE-2017-5661 |
| `org.apache.xmlgraphics:xmlgraphics-commons` | 1.2 |  | 1 |  |  | CVE-2020-11988 |
| `org.bouncycastle:bcpkix-jdk15on` | 1.66 |  |  | 2 |  |  |
| `org.bouncycastle:bcprov-jdk15on` | 1.66 |  | 1 | 5 |  | CVE-2020-28052 |
| `org.eclipse.platform:org.eclipse.core.runtime` | 3.12.0 |  |  | 1 |  |  |
| `org.yaml:snakeyaml` | 1.26 |  | 2 | 5 |  | CVE-2022-1471, CVE-2022-25857 |
| `xalan:xalan` | 2.6.0 |  | 2 |  |  | CVE-2014-0107, CVE-2022-34169 |

After the dependency upgrades, the install tree (137 third-party jars) had
two artifacts with advisories, both moderate and without a compatible
upgrade; `mvn dependency:tree` over the whole reactor (165 third-party
artifacts in all scopes, test and provided included) reported the same two.
Both are gone now:

| Artifact | Version | Advisory | Severity | Resolved by |
|---|---|---|---|---|
| `commons-lang:commons-lang` | 2.4 | CVE-2025-48924 | moderate | uses moved to commons-lang3 3.20.0 and commons-text 1.15.0 ([commons-lang 2](#commons-lang-2)) |
| `org.eclipse.platform:org.eclipse.core.runtime` | 3.12.0 | CVE-2023-4218 | moderate | the Eclipse platform jars removed ([Eclipse platform jars](#eclipse-platform-jars)) |

Now neither list has an artifact with a known advisory: the install tree
holds 126 third-party jars (`icu4j-tools-68.2.jar`, built by this
repository, has no Maven Central coordinates), and `mvn dependency:tree`
lists 154 third-party artifacts. Checked on 2026-12-12, in the same run as
the two lists from before the change, which still give exactly the two
advisories above.

## Runtime class path

Java code in the install tree finds third-party jars only through the
`Class-Path` entries of the `lib/` and `system/impl/lib/` jars' manifests,
which the build regenerates. No C++ code, script or packaging file names a
jar under `ext/lib`, so nothing outside the Maven build needs to change.

The C++ runtime starts the PE JVM with only
`system/impl/lib/com.ibm.streams.javart.bootstrap.jar` on `-Djava.class.path`
(`JNIUtils.cpp`); the operator runtime then follows the manifests. Changes to
the `Class-Path` entries of the installed jars (both names of each jar, e.g.
`com.ibm.streams.operator.jar` and `streams.operator-6.0.0.0.jar`):

| Jar | Removed | Added |
|---|---|---|
| `lib/com.ibm.streams.operator.jar`, `lib/com.ibm.streams.operator.samples.jar`, `system/impl/lib/com.ibm.streams.operator.internal.jar`, `system/impl/lib/com.ibm.streams.spl.tools.internal.jar` | `log4j-1.2.17.jar` | `reload4j-1.2.27.jar` |
| `system/impl/lib/com.ibm.streams.application.models.jar` | `gson-2.3.1.jar` | `gson-2.15.0.jar`, `error_prone_annotations-2.52.0.jar` |
| `system/impl/lib/com.ibm.streams.platform.jar`, `spl.compiler.impl`, `spl.internal.impl`, `spl-app-info` | Guava 24.1.1 with `animal-sniffer-annotations`, `checker-compat-qual`, `jsr305`, `error_prone_annotations-2.1.3`, `j2objc-annotations-1.1`; `gson-2.3.1`, `commons-io-2.4`, `commons-compress-1.19`, `commons-lang-2.4` | Guava 33.8.0 with `failureaccess`, `listenablefuture`, `jspecify`, `error_prone_annotations-2.52.0`, `j2objc-annotations-3.1`; `gson-2.15.0`, `commons-io-2.22.0`, `commons-compress-1.28.0` with `commons-codec-1.23.0`, `commons-lang3-3.20.0`, `commons-text-1.15.0` |
| `system/impl/lib/com.ibm.streams.spl-make-doc.jar` | Batik 1.7 (23 jars), `fop-0.94`, `avalon-framework-api`/`-impl`, `xalan-2.6.0`, `xmlgraphics-commons-1.2`, `xml-apis-1.3.04`, `commons-io-2.4`; the 12 Eclipse platform jars (`org.eclipse.core.*`, `org.eclipse.equinox.*`, `org.eclipse.osgi` 3.10.100 and 3.16.200) | Batik 1.20 (27 jars: the same without `batik-js`, plus `batik-constants`, `batik-i18n`, `batik-shared-resources`, `batik-svgbrowser`, `batik-svgrasterizer`), `xmlgraphics-commons-2.12`, `xml-apis-1.4.01` |
| `system/impl/lib/com.ibm.streams.controller.jar` | 76 of 103 entries | 72 (99 entries now): the fabric8, Jackson, Jersey, HK2, Bouncy Castle, slf4j and commons-lang changes in the table above |

`samples/spl/feature/JavaOperators/lib/samples.jar` lists bare jar names; its
`log4j-1.2.17.jar` entry is now `reload4j-1.2.27.jar`.

Jars that left `ext/lib`: `animal-sniffer-annotations`, `automaton`,
`avalon-framework-api`, `avalon-framework-impl`, `batik-js`, `bcpkix-jdk15on`, `bcprov-jdk15on`,
`checker-compat-qual`, `fop`, `generex`, `javax.annotation-api`,
`javax.inject`, `javax.ws.rs-api`, `jcip-annotations`,
`jsr305`, `kubernetes-model` (the 4.x aggregate), `kubernetes-model-settings`,
`log4j`, `logging-interceptor`, `microbean-development-annotations`,
`microbean-kubernetes-controller`, `okhttp`, `okio`, `openshift-model`,
`slf4j-log4j12`, `validation-api`, `xalan`, `commons-lang`,
`org.eclipse.core.contenttype`, `org.eclipse.core.expressions`,
`org.eclipse.core.filesystem`, `org.eclipse.core.jobs`,
`org.eclipse.core.resources`, `org.eclipse.core.runtime`,
`org.eclipse.equinox.app`, `org.eclipse.equinox.common`,
`org.eclipse.equinox.preferences`, `org.eclipse.equinox.registry`,
`org.eclipse.osgi`. New in `ext/lib`:
`bcpkix-jdk18on`, `bcprov-jdk18on`, `bcutil-jdk18on`, `batik-constants`, `batik-i18n`, `batik-shared-resources`,
`batik-svgbrowser`, `batik-svgrasterizer`, `commons-lang3`, `commons-text`, `failureaccess`,
`jspecify`, `listenablefuture`, `jakarta.validation-api`, `jakarta.ws.rs-api`,
`kubernetes-client-api`, `kubernetes-httpclient-jdk`,
`kubernetes-model-flowcontrol`, `kubernetes-model-gatewayapi`,
`kubernetes-model-node`, `kubernetes-model-resource`, `reload4j`,
`slf4j-reload4j`, `snakeyaml-engine`. The others keep their names with the
new version.

`bundleInfoModel_v4000Sample.xml` (an example document of the bundle schema)
still lists `lib/log4j-1.2.17.jar`; it is not read at build or run time.
`JNIUtils` passes `-Dlog4j.configuration`, which reload4j reads as log4j did;
the file it names is now packaged ([Operator runtime log4j
configuration](#operator-runtime-log4j-configuration)).

## Remaining

Nothing of this section is open any more. What became of its two items:

- **Prometheus operator** v0.35.0 (in the 2021 metrics templates) registered
  its own CRDs through `apiextensions.k8s.io/v1beta1`, so it could not start
  on Kubernetes 1.22 or later, and its role lacked `secrets`. Those templates
  are gone: the Helm chart has a ServiceMonitor and dashboards for a
  monitoring stack of the user's choice instead (see
  [KUBERNETES.md](KUBERNETES.md#helm-chart)).
- The roadmap replaced the Java controller with a Go controller, and the
  vendored microbean code was to go with it. That rewrite is dropped (see the
  roadmap in [README.md](README.md#phase-1-kubernetes-native-control-plane)):
  the Java controller and the vendored code stay.
