# Java 17 port

The Maven reactor (the top-level `pom.xml`, everything `make platform` and
`make platform-test` build) compiles with `--release 17`, packages and passes
its unit tests on OpenJDK 17. There is no Java 8 compatibility scaffolding:
the code uses Java 10+ `var`, `java.util.HexFormat` (Java 17) and
`javax.annotation.processing.Generated` (Java 9).

Scope: the Java side. The C++ runtime still finds `libjvm.so` with the Java 8
directory layout. That code belongs to the toolchain work and is described in
[Notes for the C++ runtime](#notes-for-the-c-runtime).

## Building on Java 17

Until the modern builder image lands, build the reactor in the Maven 3.9 /
Temurin 17 image plus `icu-devtools` (for `genrb`, which
`tools/gen-message-dat` runs for the message modules):

```dockerfile
FROM maven:3.9-eclipse-temurin-17
RUN apt-get update \
 && apt-get install -y --no-install-recommends icu-devtools \
 && rm -rf /var/lib/apt/lists/*
```

The two Maven commands mirror the in-container `platform` and `platform-test`
targets of `src/Makefile`:

```bash
docker build -t osstreams-mvn17 - < Dockerfile.mvn17   # the Dockerfile above
run17() {
  docker run --rm -v "$PWD:$PWD" -w "$PWD" -v "$HOME/.m2:/root/.m2" \
    -e SOURCE_PATH="$PWD" -e DOCKER=1 osstreams-mvn17 mvn -ntp "$@"
}
run17 package                                                 # platform
run17 -DskipTests=false -Dassembly.skipAssembly=true package  # platform-test
```

Behind a proxy, add the settings described in
[BUILDING.md](BUILDING.md#corporate-proxies-and-custom-cas).

Maven 3.6.3 or later works; every plugin is pinned in the root
`pluginManagement`, so the result does not depend on the Maven version's
default plugin versions.

After changing dependencies, build from clean (`make clean` or
`mvn clean`). The JAR plugin does not rebuild a module JAR whose classes did
not change, so its manifest `Class-Path` can keep naming JARs that are no
longer installed. The install step's manifest updater prints
`Invalid Class-Path entry` in that case but does not fail the build.

## What changed and why

### Compiler level and plugins

- `maven.compiler.release` is 17 and the compiler plugin passes it as
  `--release`, so the JDK 17 API is enforced at compile time. The per-module
  `source`/`target` settings (1.6 in `streams.trace`, 1.8 in the manifest
  updater) are gone: javac 17 rejects source level 6.
- All plugin versions are pinned once in the root `pluginManagement`; the
  per-module `<version>` overrides are gone. The old versions predate Java 17
  (for example, `maven-jar-plugin` 3.1.0, `maven-surefire-plugin` 3.0.0-M3).
  The new versions need Maven 3.6.3 or later.
- `com.sun:tools` (the JDK 8 `tools.jar`) is no longer managed; it only
  appeared as an exclusion.

### JAXB

JAXB left the JDK in Java 11. The code keeps the `javax.xml.bind` namespace:

- API: `jakarta.xml.bind:jakarta.xml.bind-api` 2.3.3 (still `javax.xml.bind`
  packages) replaces `javax.xml.bind:jaxb-api` 2.2.7.
- Runtime: `org.glassfish.jaxb:jaxb-runtime` 2.3.9, which brings
  `com.sun.activation:jakarta.activation` 1.2.2 for `javax.activation`.
- Schema compiler: `jaxb2-maven-plugin` 2.5.0, the last release that
  generates `javax.xml.bind` code (3.x generates `jakarta.xml.bind`). The
  generated sources are the same as the Java 8 build's apart from comments.
- Code that named the JDK-internal implementation now names the RI:
  `com.sun.xml.internal.bind.*` became `com.sun.xml.bind.*` (the fast-boot
  property and logger names in `PEModelStreams` and the trace setup).
- `DatatypeConverter.printHexBinary` (`SmallBlob`, `StreamsInstall`) became
  `HexFormat.of().withUpperCase().formatHex`, which gives the same output and
  does not need JAXB at all.
- Duplicate JARs are excluded: fabric8 4.11.1 pulled `javax.xml.bind:jaxb-api`
  2.3.0, and `jackson-module-jaxb-annotations` pulled
  `jakarta.activation-api` 1.2.1 next to the activation implementation.

**Runtime class path.** A processing element starts its JVM through JNI with
`-Djava.class.path` set to the Java runtime bootstrap JAR only; everything
else is loaded by Streams class loaders. JAXB's `ContextFinder` looks up its
implementation through the thread context class loader, which in a PE thread
can be the system class loader. On Java 8 that worked because JAXB was in the
JDK. `streams.javart.bootstrap` therefore declares the JAXB API and runtime as
runtime dependencies, so the install step writes them into the bootstrap JAR's
`Class-Path` (`../../../ext/lib/jaxb-runtime-2.3.9.jar` and so on) and they are
on the system class path again. A stand-alone check that reproduces the
bootstrap class loader chain fails with "Implementation of JAXB-API has not
been found" without these entries and passes with them.

### Annotations and Lombok

- The Java operator annotation processor generated shadow classes annotated
  with `javax.annotation.Generated`, which was in the `java.xml.ws.annotation`
  module removed in Java 11. It now emits
  `javax.annotation.processing.Generated` (module `java.compiler`, also
  source-retention). This code is also generated into user toolkits.
- Lombok 1.18.8 cannot run inside javac 16+ (it reaches into javac
  internals that are now encapsulated); it is 1.18.48. The controller's 93
  `lombok.var` / `lombok.val` uses are now the language's `var`. The manifest
  updater no longer depends on Lombok.

### Other JDK changes

- Manifest updater: `FileSystems.newFileSystem(path, null)` is ambiguous since
  Java 13; it uses `newFileSystem(path)` and closes the ZIP file system.
- `VMPathDetect` (the library path helper of the Java operator) looked for
  `$JAVA_HOME/lib/<arch>/<vm>/libjvm.so` and chose the VM by vendor string
  (IBM, Sun, Oracle). Since Java 9 the library is in `$JAVA_HOME/lib/<vm>/`
  and OpenJDK builds come from many vendors. It now looks in `lib/server`
  (HotSpot) or `lib/j9vm` (OpenJ9), chosen from `java.vm.name`.
- No `--add-opens` or `--add-exports` flags are needed anywhere. The one
  reflective access into the JDK found by the tests was Jersey's PATCH
  workaround in `SubscriptionsTest`: Jersey's `HttpURLConnection` connector
  sets the private `HttpURLConnection.method` field, which Java 17 denies. The
  test client now uses `jersey-apache-connector` (test scope), which supports
  PATCH. The controller itself serves PATCH through the JDK HTTP server
  container and is not affected.

### Tests

- Surefire 3.5.4 picks the JUnit Platform provider when it finds
  `junit-jupiter-api` on the test class path (fabric8's
  `kubernetes-server-mock` brings it). The vintage engine rejects JUnit 4.10,
  so the root POM pins the `surefire-junit4` provider. JUnit stays at 4.10 to
  avoid changing test behaviour in this step.
- `skipAfterFailureCount` is 1 (unchanged), so the first failing test skips
  the rest of the run. Compare totals only between green runs.

### Build scripts

- `tools/make-symlinks` declares `#!/bin/sh` but used the bash-only `function`
  keyword. It failed where `/bin/sh` is dash (Debian, Ubuntu, and so the
  Temurin images). It is POSIX sh now.

## Dependency and plugin changes

| Artifact | Before (Java 8) | After (Java 17) | Why |
|---|---|---|---|
| `maven-compiler-plugin` | 3.8.1 | 3.14.1 | `--release 17` |
| `maven-surefire-plugin` | 3.0.0-M3 | 3.5.4 (+ `surefire-junit4` provider) | Java 17 support; provider pinned, see [Tests](#tests) |
| `maven-jar-plugin` | 3.1.0 / 3.1.1 | 3.4.2 | Java 17 support |
| `maven-assembly-plugin` | 3.1.1 | 3.7.1 | Java 17 support |
| `maven-dependency-plugin` | 3.1.1 | 3.8.1 | Java 17 class files |
| `maven-javadoc-plugin` | 3.1.0 | 3.11.2 | Java 17 javadoc |
| `maven-antrun-plugin` | 1.8 | 3.1.0 | current |
| `maven-enforcer-plugin` | 3.0.0-M2 | 3.5.0 | current |
| `maven-clean/resources/install/deploy-plugin` | Maven defaults | 3.5.0 / 3.3.1 / 3.1.4 / 3.1.4 | pinned for reproducibility |
| `exec-maven-plugin` | 1.6.0 | 3.5.0 | current |
| `build-helper-maven-plugin` | 1.7 | 3.6.0 | current |
| `jaxb2-maven-plugin` | 2.4 | 2.5.0 | XJC on Java 17, `javax` output |
| `antlr4-maven-plugin` | 4.5.3 | 4.5.3 | unchanged: must match the 4.5.3 runtime |
| `googleformatter-maven-plugin` | 1.7.3 | 1.7.3 | unchanged: works on 17; a newer formatter would reformat the tree |
| `org.projectlombok:lombok` | 1.18.8 | 1.18.48 | javac 16+ |
| `javax.xml.bind:jaxb-api` | 2.2.7 (classes in the JDK) | `jakarta.xml.bind:jakarta.xml.bind-api` 2.3.3 | JAXB removed from the JDK |
| `org.glassfish.jaxb:jaxb-runtime` | (in the JDK) | 2.3.9 | JAXB removed from the JDK |
| `com.sun:tools` | 1.8.0 | removed | `tools.jar` does not exist since Java 9 |
| `org.glassfish.jersey.connectors:jersey-apache-connector` | none | 2.27 (test) | PATCH without JDK reflection |
| `org.osgi:org.eclipse.osgi` | 3.10.100.v20150529-1857 | removed; `org.eclipse.platform:org.eclipse.osgi` 3.16.200 only | same classes in two JARs |

The Eclipse platform pins (`org.eclipse.platform:*`, replacing the open
version ranges and the dead `maven.averbis.com` repository) come from the
`modernization` branch; see [BUILDING.md](BUILDING.md).

## Test totals

`mvn -DskipTests=false -Dassembly.skipAssembly=true package` (the
`platform-test` target). Java 8: the legacy builder on `main` (see
[BASELINE.md](BASELINE.md)). Java 17: after `mvn clean` and `mvn package`, in
the Temurin 17 image described above.

| Module | Java 8 | Java 17 |
|---|---|---|
| `streams.spl.expressions` | 45 run, 0 failed, 0 skipped | 45 run, 0 failed, 0 skipped |
| `streams.controller` | 83 run, 0 failed, 2 skipped | 83 run, 0 failed, 2 skipped |
| **Total** | **128 run, 0 failed, 2 skipped** | **128 run, 0 failed, 2 skipped** |

The two skipped tests are `@Ignore`d in the source
(`KubernetesServerStressTest`) on both JDKs. The per-class counts are the
same on both JDKs. No test was disabled or changed apart from the client
connector in `SubscriptionsTest`.

### SPLDOC

`spldoc` has no unit tests, so `spl-make-doc` was run for real on Java 17: the
legacy (Java 8) install tree with its Java JARs (`ext/lib`,
`system/impl/lib`) replaced by the Java 17 build's, in the legacy builder
image with `JAVA_HOME` set to a Temurin 17 JDK. It generated the standard
toolkit's SPLDOC with the same command line as the runtime build
(`--output-directory .../toolkits/spl/doc/en_US/spldoc -t .../toolkits/spl`),
including the HTML step, which runs DITA-OT 1.5.4 through Ant 1.9.6 on the same
JDK. All 128 output files match the Java 8 output except:

- `html/dita.list` and `html/dita.xml.properties`: timestamp, the output
  path, and the order of entries in comma-separated lists (same sets);
- one SVG diagram (`op$spl.utility$Beacon.svg`): a line break inside an
  embedded base64 image attribute.

## Notes for the C++ runtime

The PE and `spl-make-toolkit` start the JVM through JNI and still assume the
Java 8 directory layout. These need changing in the C++ code; the Java side
is ready.

- `src/cpp/SPL/Runtime/Utility/JNIUtils.cpp`, `getJVMLibDirPath()` (line 83),
  and `src/cpp/SPL/Core/MakeToolkit.cpp`, `getJavaLibPath()` (line 560),
  append `jre/lib` to `$JAVA_HOME` and search `<arch>/{j9vm,server}`. On Java
  9+ there is no `jre/` and no architecture directory: `libjvm.so` is
  `$JAVA_HOME/lib/server/libjvm.so` (HotSpot) or `$JAVA_HOME/lib/j9vm/`
  (OpenJ9). `libawt.so` and friends are in `$JAVA_HOME/lib`, the parent of
  `lib/server`, so anything that derives them from the libjvm directory works
  once that is fixed.
- `-Dcom.ibm.tools.attach.enable=no` (JNIUtils.cpp line 203, MakeToolkit.cpp
  line 591) only affects the IBM J9 VM. On HotSpot the attach API stays on;
  the equivalent is `-XX:+DisableAttachMechanism`.
- `-Xrs`, `-Djava.awt.headless=true`, `JNI_VERSION_1_4` and
  `ignoreUnrecognized = JNI_TRUE` are fine on Java 17.
  `-Xquickstart`/`-Xshareclasses` (CodeGenHelper.cpp) are only added for IBM
  Java.
- `-Djava.class.path` stays the bootstrap JAR only; JAXB reaches the system
  class path through that JAR's manifest (see [JAXB](#jaxb)).
- `MakeToolkit.cpp` kept its `JavaVMOption` array in a `std::auto_ptr`,
  which deleted it with `delete` instead of `delete[]`; it is a
  `std::unique_ptr<JavaVMOption[]>` now.
- `docker/images/builder/Dockerfile` and `docker/images/runtime/Dockerfile`
  add `${JAVA_HOME}/jre/lib/amd64{,/compressedrefs,/j9vm}` to `ld.so.conf`;
  for Java 17 that is `${JAVA_HOME}/lib` and `${JAVA_HOME}/lib/server`.
- `StreamsInstall.isJCEInstalled` (Java) still looks for the Java 8 JCE policy
  JARs in `jre/lib/security`. Java 9+ ships unlimited crypto, so this only
  affects a diagnostic.

## Follow-ups

These, and the vulnerable dependencies below, are addressed in
[JAVA-DEPS.md](JAVA-DEPS.md).

- **fabric8 6.x**: the controller uses fabric8 4.11.1 (Kubernetes model of
  2020). Moving to 6.x is an API migration; the roadmap replaces the Java
  controller with a Go controller anyway. Since then: the controller is on
  kubernetes-client 7.9 (see
  [JAVA-DEPS.md](JAVA-DEPS.md#fabric8-kubernetes-client-4111-to-790)), and
  the Go controller is dropped from the roadmap (see
  [README.md](README.md#phase-1-kubernetes-native-control-plane)).
- **Jersey 2.27 / HK2 2.5.0**: old but working on 17. Jersey 2.4x is the
  minimal upgrade (CVE below).
- **Deprecated-for-removal APIs** (77 javac warnings in a clean build): 73
  boxed primitive constructors (`new Integer(...)`, `new Double(...)` and so
  on), `ThreadGroup.setDaemon`/`destroy` in `OperatorThreadFactory`, and
  `AccessController` in `OperatorClassLoader`. They work on 17; since JDK 19
  thread groups have no daemon or destroyed state, so those calls do
  nothing.
- **Duplicate annotation APIs**: `javax.annotation-api` 1.2 (from
  `jersey-common`) and `jakarta.annotation-api` 1.3.4 (from `hk2-utils`) are
  both installed; same `javax.annotation` package. Resolve together with the
  Jersey/HK2 upgrade.
- **JUnit 4.10**: move to 4.13.2 (or JUnit 5 with the vintage engine) together
  with the surefire provider change.
- **Manifest updater**: an invalid `Class-Path` entry should fail the build
  instead of printing a stack trace.

### Known vulnerable dependencies (unchanged by this port)

| Dependency | Version | Advisories |
|---|---|---|
| log4j | 1.2.17 | CVE-2019-17571, CVE-2021-4104, CVE-2022-23302, CVE-2022-23305, CVE-2022-23307 (end of life) |
| jackson-databind | 2.11.2 | CVE-2020-36518, CVE-2022-42003, CVE-2022-42004 |
| guava | 24.1.1 | CVE-2020-8908, CVE-2023-2976 |
| commons-compress | 1.19 | CVE-2021-35515, CVE-2021-35516, CVE-2021-35517, CVE-2021-36090 |
| commons-io | 2.4 | CVE-2021-29425 |
| bcprov / bcpkix | 1.66 | CVE-2020-28052 |
| gson | 2.3.1 | CVE-2022-25647 |
| jersey | 2.27 | CVE-2021-28168 |
| batik | 1.7 | CVE-2019-17566, CVE-2022-41704 and others |
| xalan | 2.6.0 | CVE-2022-34169 |
| snakeyaml | 1.26 | CVE-2022-1471 |
| okhttp | 3.12.1 | CVE-2021-0341 |
| dnsjava | 2.1.8 | CVE-2024-25638 |
| commons-beanutils | 1.9.2 | CVE-2019-10086 |
| junit | 4.10 | CVE-2020-15250 (test only) |
