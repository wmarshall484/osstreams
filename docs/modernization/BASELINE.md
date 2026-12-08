# Baseline: legacy build of pristine `main`

This document records how the unmodified legacy code base builds and tests on its own
legacy toolchain. Every later modernization change is compared against these numbers.

| | |
|---|---|
| Source | `main` at `c6287bd` ("Use the OpenStreams registry on docker.io", 2021-04-07) |
| Builder image | `openstreams/streams-builder:6.x86_64`, `sha256:3632cde59c9d980114ca275902b0ab3157a44ce424c91397f7fa4853709aaa87` (built 2021-07-04) |
| Build type | Release for the C++ runtime (the benchmark workstream needs an optimized install) |
| Date | 2026-12-08 |
| Host | 4 vCPU and 15 GB RAM, shared with other build jobs (load average 5 to 8 during the C++ build) |

**Summary:** pristine `main` no longer builds as-is. Two of the four Maven failures come from
the environment and were fixed with Maven settings only. One is a real build break (open
dependency version ranges), fixed by patch 01. With patch 01 applied, every unit test passes:
Maven 128 tests, 0 failed, 2 skipped (`@Ignore`); ctest 42 out of 42 passed. Standalone SPL
applications compile, but on pristine `main` they cannot run, because of a packaging bug that
patch 02 fixes. The install tree that was kept is **`main` + patch 01 + patch 02**. Both
patches change only Maven build metadata, not runtime code.

## Toolchain

Everything below comes from the builder image. The host's toolchain is not used.

| Component | Version |
|---|---|
| OS | CentOS Linux 7.9.2009, glibc 2.17 |
| C/C++ compiler | GCC 4.8.5 20150623 (Red Hat 4.8.5-44) |
| Java | OpenJDK 1.8.0_275, Eclipse OpenJ9 VM 0.23.0 |
| Maven | 3.6.3 |
| Ant | 1.9.6 |
| CMake | 3.17.5 (`cmake3`) |
| Ninja | 1.10.2 (`ninja-build`) |
| Perl / Python | 5.16.3 / 3.6.8 |
| Boost | 1.55.0 |
| ICU | 56.2 |
| ANTLR 3 (tool and C runtime) | 3.1.3 |
| CodeSynthesis XSD | 4.0.0 |
| Xerces-C | 3.1.1 |
| XQilla | 2.3.0 |
| RocksDB | 5.18.3 |
| aws-sdk-cpp | 1.0.133 (core and S3) |
| prometheus-cpp | 0.11.0 (static) |
| decNumber++, libtecla | from the image (`/usr/local`) |
| OpenSSL / libcurl | 1.0.2k / 7.29.0 |
| libxml2 / libxslt | 2.9.1 / 1.1.28 |
| hiredis / protobuf / binutils (libbfd) / OpenLDAP | 0.12.1 / 2.5.0 / 2.27 / 2.4.44 |
| Doxygen | 1.8.5 (no `dot`, so doc diagrams are skipped) |

Compile flags actually used:

- C++ runtime, Release: `-O3 -fPIC -Wall -Wextra -Werror` plus the project's `-Wno-*` list.
  No `-std=` flag, so GCC 4.8's default `gnu++98` applies. No `-DNDEBUG`, so asserts stay
  enabled in the runtime. The Release build produced zero compiler warnings (1025 ninja steps,
  542 translation units).
- Generated SPL application code (default `sc` settings): `-O3 -DNDEBUG -std=gnu++98
  -finline-functions -fPIC`.

## How it was built

### Build outputs and order

`tools/build-info` places all outputs under `build/` in the source tree:

| Path | Contents |
|---|---|
| `build/targets/<artifactId>/` | Maven `target` dirs (jars, classes, surefire reports) |
| `build/objects/` | CMake/Ninja build tree, `compile_commands.json`, ctest files |
| `build/install/Streams/6.0.0.0/` | Install tree (`STREAMS_INSTALL`) |
| `build/pkgconfig/` | pkg-config files used by some tests |

The order is fixed. The C++ build needs the message-generator jars from
`build/targets` (via `SOURCE_PATH`), and the Maven assembly populates the Java part of the
install tree. So `make platform` must run before `make runtime`. `make platform-test` sets
`STREAMS_INSTALL` for its tests, so it runs after `make runtime`.

### Running the builder

The top-level Makefile's Docker wrapper (`docker run -it ... doas <uid> <gid>`) needs a TTY
and a non-root uid, so it cannot run in CI or other non-interactive environments. Instead, the in-container targets were
invoked directly. `DOCKER=1` selects them, and `SOURCE_PATH` is what `doas` would have exported:

```sh
WT=/path/to/worktree          # mounted at the same path inside the container
docker run --rm --network host \
  -e DOCKER=1 -e SOURCE_PATH=$WT \
  -v $WT:$WT -w $WT \
  -v $HOME/.m2:/root/.m2 \
  -v $PWD/maven-global-settings.xml:/usr/local/apache-maven-3.6.3/conf/settings.xml:ro \
  -v $PWD/m2-substitute:$PWD/m2-substitute:ro \
  openstreams/streams-builder:6.x86_64 bash -lc '<step>'
```

The four steps, run one after another:

```sh
make platform                                  # mvn -ntp -T 4 package
make runtime BUILD_TYPE=Release NPROC=3        # cmake -GNinja + ninja all/install + SPL toolkit index and spldoc
make platform-test                             # mvn -ntp -T 4 -DskipTests=false -Dassembly.skipAssembly=true package
make runtime-test BUILD_TYPE=Release           # ninja test (ctest)
```

In the sandbox used for this run, outbound HTTPS goes through a TLS-intercepting proxy. That
setup added a `<proxy>` entry to the settings file, a JKS truststore mount, and
`MAVEN_OPTS=-Djavax.net.ssl.trustStore=...`. `MAVEN_OPTS` was used rather than
`JAVA_TOOL_OPTIONS` so that forked test JVMs and the runtime's embedded JVM stay untouched.
None of this is needed elsewhere.

### Environmental workarounds (no tracked files changed)

A global `settings.xml` (mounted over the image's Maven `conf/settings.xml`) contains:

1. **`maven.averbis.com` is gone.** The root `pom.xml` declares it for
   `org.eclipse.equinox:{app 1.3.300, preferences 3.5.300, registry 3.6.0, common 3.7.0}`. None of the other
   public repositories checked (Central, Eclipse, JBoss, Red Hat, Atlassian, WSO2) has these coordinates. They are the Eclipse 4.5.1 (Mars.1) bundles, so the repository
   id is mirrored to a local file repository holding the identical jars from the Eclipse archive
   (`https://archive.eclipse.org/eclipse/updates/4.5/R-4.5.1-201509040015/plugins/`). Each jar
   is md5-verified against that p2 repository's `artifacts.xml`:

   | Maven coordinates | Eclipse bundle | md5 |
   |---|---|---|
   | `org.eclipse.equinox:app:1.3.300` | `org.eclipse.equinox.app_1.3.300.v20150423-1356` | `e7b4a7315c5c28347aff44f6a41b9918` |
   | `org.eclipse.equinox:preferences:3.5.300` | `org.eclipse.equinox.preferences_3.5.300.v20150408-1437` | `1124cf47f78116fb12a719353038ea6c` |
   | `org.eclipse.equinox:registry:3.6.0` | `org.eclipse.equinox.registry_3.6.0.v20150318-1503` | `4be08fe7faf98af8cd05b9ae29737832` |
   | `org.eclipse.equinox:common:3.7.0` | `org.eclipse.equinox.common_3.7.0.v20150402-1709` | `1d599c6e07a96a77cfff9f4c58809273` |

   ```xml
   <mirror><id>averbis-substitute</id><mirrorOf>maven.averbis.com</mirrorOf>
           <url>file:///path/to/m2-substitute</url></mirror>
   ```

   (The `modernization` branch replaces these four dependencies with the
   `org.eclipse.platform:org.eclipse.equinox.*` artifacts, so it no longer needs this mirror.)

2. **Maven Central rate-limits shared egress IPs (HTTP 429).** Maven 3.6.3 then *stores the 429
   body as the artifact* (`.pom`, `.jar` and `.sha1` all containing "Your ip has exceeded rate
   limits"). That poisons the local repository and later fails as "Non-parseable POM" or "error
   in opening zip file". Two fixes: Central is read through its Google Cloud Storage mirror, and
   checksums are made fatal so that a bad body is never cached:

   ```xml
   <mirror><id>central-gcs</id><mirrorOf>central</mirrorOf>
           <url>https://maven-central.storage-download.googleapis.com/maven2</url></mirror>
   <!-- plus an active profile redefining repository and pluginRepository "central"
        with <releases><checksumPolicy>fail</checksumPolicy></releases> -->
   ```

### Patches applied to the working tree

| Patch | File | Why |
|---|---|---|
| 01-pin-eclipse-platform-ranges | `pom.xml` (`dependencyManagement`) | **Build break.** `org.eclipse.platform:org.eclipse.core.runtime` 3.12.0 and its siblings depend on `equinox.common`, `equinox.app`, `equinox.registry`, `equinox.preferences`, `osgi`, `core.expressions` and `core.filesystem` through open ranges such as `[3.8.0,4.0.0)`. These now resolve to releases built for Java 17 and 25, and the spldoc module fails with `class file has wrong version 61.0, should be 52.0`. The patch pins them to the last releases published before the 2021-04-07 commit (all Java 8 bytecode): core.expressions 3.7.100, core.filesystem 1.7.700, equinox.app 1.5.100, equinox.common 3.14.100, equinox.preferences 3.8.200, equinox.registry 3.10.100, osgi 3.16.200. |
| 02-package-tupletypemodel-xsd | `src/java/spl/com.ibm.streams.operator.impl/pom.xml` | **Runtime break** (see Known failures). The resource directory `../../schema/SPL` does not exist, so `tupleTypeModel.xsd` is missing from `streams.operator.internal.jar`. Fixed to `../../../schema/SPL/Core`. Applied after the test runs; it changes only a resource in one jar. |

All test results below were produced with patch 01 only. Patch 02 adds one resource file to a
module that has no tests, then `make platform` was re-run to refresh the install tree.

## Timings

All wall-clock times. The four cores were shared with other jobs (load average 5 to 8 during
the C++ build), so read these as upper bounds, not clean measurements. Failed attempts caused
by the environment (proxy, Docker daemon restarts) are not included.

| Step | Command | Wall time | Notes |
|---|---|---|---|
| platform | `make platform` | 264 s (4 min 24 s) | Maven `-T 4`. Local repository already held most dependencies from two earlier attempts; a cold cache adds the download time. |
| runtime | `make runtime BUILD_TYPE=Release NPROC=3` | 806 s (13 min 26 s) | cmake configure, 1025 ninja steps, install, standard-toolkit index and spldoc. |
| platform-test | `make platform-test` | 305 s (5 min 5 s) | Maven `-T 4`, surefire `forkCount=.5C` (2), `-Xms4g -Xmx8g` per fork. |
| runtime-test | `make runtime-test BUILD_TYPE=Release` | 29 s | ctest total 26.7 s; `window-test9` and `window-test10` take about 8 s each. |
| platform (with patch 02) | `make platform` | 43 s | Incremental; refreshes the jars in the install tree. |
| smoke: `sc` | `sc -M Smoke -T -j 2` | 11.6 s cold, 4.6 s warm | |
| smoke: run | `./output/bin/standalone` | 3.7 s | Mostly JVM start-up (ADL loading and the Java SPL runtime). |

## Test results

### Maven / surefire (`make platform-test`)

Only two of the 26 projects in the Maven reactor contain tests:

| Module | Test classes | Tests | Failures | Errors | Skipped |
|---|---|---|---|---|---|
| `streams.controller` (Kubernetes controller) | 16 | 83 | 0 | 0 | 2 |
| `streams.spl.expressions` | 3 | 45 | 0 | 0 | 0 |
| **Total** | **19** | **128** | **0** | **0** | **2** |

The two skipped tests are `KubernetesServerStressTest.stress_100` and `stress_500`, both
annotated `@Ignore` in the source. The surefire configuration uses
`skipAfterFailureCount=1`: after the first failure, the remaining tests of a module are skipped,
so totals can drop sharply once anything fails.

### C++ unit tests (`make runtime-test`, ctest)

**42 tests, 42 passed, 0 failed.**

| Area (`src/cpp/SPL/TestSrc/`) | Tests run | Sources excluded upstream |
|---|---|---|
| Core | 6 (enumeration-model, expression-evaluator, pool-populator, probe-point-expression, spl-functions, tuple-model) | 12: ExpressionSubstitution, LoadStats, FunctionModel, OperatorGraph, OperatorInstanceModel, OperatorModel, PathSearch, PEMangler, PEModel, ToolkitModel, TransportStats, TupleMangler |
| FrontEnd | 2 (function-lookup, generics-unifier) | 1: IRGenerator |
| Runtime | 34 (collection/primitive/tuple/reflective types, byte buffers, filters and subscriptions, mutex and spin lock, operator state, watermark, Window 1 to 14 and 2 event-time window tests, ...) | 1: XmlTest |
| Utility | 0 | 1: ProcessLauncher |
| CodeGen | 0 | 5: all (Expression, FunctionGeneration, OperatorIR, Statement, UsedFunction) |

The excluded sources are removed in their `CMakeLists.txt` with the note that they "were not
included in the original Makefile.am and simply do not compile". That is 20 test sources that
are never built.

## Known failures

No unit test fails. These are the defects found while building and running pristine `main`:

1. **Pristine `main` does not build** (spldoc module, `class file has wrong version 61.0`).
   Cause: open version ranges on Eclipse platform bundles now resolve to Java 17+ releases.
   Fixed by patch 01.
2. **Standalone SPL applications exit with status 1 and print nothing.** `sc` compiles fine, but at
   PE start-up `JNISPLRuntimeBridge.startSPLJavaRuntime` → `Type.getTupleType()` calls
   `SchemaFactory.newSchema(null)` (NPE), because `tupleTypeModel.xsd` was never packaged into
   `streams.operator.internal.jar`. `StandaloneApplicationImpl::run` swallows the exception
   (`catch (...) { return 1; }`). This affects every standalone application. It also affects
   every distributed PE that starts a JVM, such as a PE with Java operators. The
   published `openstreams/streams-runtime:6.x86_64.release` image has the same defect. Fixed by
   patch 02 (already on `modernization`).
3. **`maven.averbis.com` no longer exists**, so the four `org.eclipse.equinox` bundles cannot be
   resolved. Worked around with a Maven mirror (see above).
4. **Maven 3.6.3 caches HTTP 429 bodies as artifacts.** This is environmental, but it corrupts
   the shared `~/.m2`. Worked around with a Central mirror and `checksumPolicy=fail`.
5. **Top-level Makefile Docker wrapper** (`docker run -it` and `doas`) requires a TTY and a
   non-root uid. Bypassed by running the `DOCKER=1` targets inside the builder directly.
6. Minor: `sc -T` prints `CDISP0850I The -T, --standalone-application option is no longer
   supported and will be removed in a future release.` but still works. Every Maven build runs
   `googleformatter-maven-plugin:format` on the sources in place; it changed nothing on `main`,
   but it is not thread-safe under `-T` and can rewrite files during a build. Doxygen's `dot` is
   missing, so documentation diagrams are not generated.

## Install tree

- Location: `build/install/Streams/6.0.0.0` in the worktree (`STREAMS_INSTALL`). It is kept in
  place for the benchmark workstream.
- Contents: `main` at `c6287bd` + patch 01 + patch 02, Release C++ runtime. `.product` reports
  `Version=6.0.0.0`, `Build=20261208095728`.
- Size: 128 MB, 1031 files, with top-level directories `bin etc ext include lib messages
  samples schema system test toolkits`. The whole `build/` directory is 394 MB.
- The install links against libraries in the builder image's `/usr/local` (Boost 1.55,
  ICU 56, XQilla, RocksDB, ...). Applications must be compiled and run inside
  `openstreams/streams-builder:6.x86_64`, with `STREAMS_INSTALL` set.

## Smoke test

`Smoke.spl` (Beacon → Custom, 10 tuples):

```spl
composite Smoke {
  graph
    stream<int32 seq, rstring msg> Beat = Beacon() {
      param iterations : 10u;
      output Beat : seq = (int32) IterationCount(), msg = "hello";
    }
    () as Printer = Custom(Beat) {
      logic onTuple Beat : printStringLn((rstring) seq + " " + msg);
    }
}
```

Run inside the builder image (`$INSTALL` = the install tree above):

```sh
export STREAMS_INSTALL=$INSTALL
$STREAMS_INSTALL/bin/sc -M Smoke -T -j 2
./output/bin/standalone
```

Output with the kept install (patches 01 + 02):

```
CDISP0850I The -T, --standalone-application option is no longer supported and will be removed in a future release.
Checking the constraints.
Creating the types.
Creating the functions.
Creating the operators.
Creating the standalone application.
Creating the application model.
Building the binaries.
 [CXX-type] tuple<int32 seq,rstring msg>
 [CXX-operator] Beat
 [CXX-operator] Printer
 [CXX-standalone] standalone
 [LD-so] so Beat
 [LD-standalone] standalone
 [LN-standalone] standalone
 [LD-so] so Printer
 [Bundle] Smoke.sab
0 hello
1 hello
2 hello
3 hello
4 hello
5 hello
6 hello
7 hello
8 hello
9 hello
```

The exit status is 0. On pristine `main` + patch 01 (before patch 02), the same `sc`
command succeeds, but `./output/bin/standalone` exits 1 with no output. The cause shows only
in an OpenJ9 throw dump (`JAVA_TOOL_OPTIONS=-Xdump:stack:events=throw+systhrow`):

```
java/lang/NullPointerException
  at javax/xml/validation/SchemaFactory.newSchema(Ljava/net/URL;) (SchemaFactory.java:670)
  at com/ibm/streams/operator/Type$Factory.getTupleType (Type.java:1386)
  at com/ibm/streams/operator/internal/pemodel/PEModelStreams.<init> (PEModelStreams.java:140)
  at com/ibm/streams/operator/internal/runtime/api/SPLRuntime.<init> (SPLRuntime.java:58)
  at com/ibm/streams/operator/internal/jni/JNISPLRuntimeBridge.startSPLJavaRuntime (JNISPLRuntimeBridge.java:93)
```
