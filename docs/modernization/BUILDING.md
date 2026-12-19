# Building OSStreams

The build runs inside the builder image
`openstreams/streams-builder-modern:7.<arch>`: Ubuntu 24.04, gcc 13.3 (C++17),
CMake 3.28, Ninja, Maven 3.8, OpenJDK 17, Boost 1.83, ICU 74, Perl 5.38; see
[docker/images/builder-modern/README.md](../../docker/images/builder-modern/README.md)
for the full list. The top-level `Makefile` wraps `docker run` for you: on the
host you only need Docker and GNU make.

The legacy image `openstreams/streams-builder:6.<arch>` (CentOS 7, gcc 4.8.5,
OpenJDK 8) is still selectable with `BUILDER_IMAGE`. It builds trees from
before the C++17/Java 17 port, such as pristine `main` for the reference
numbers in [BASELINE.md](BASELINE.md); it cannot build the current tree.

## Prerequisites

- Linux on x86_64 with Docker; the user running `make` must be able to run
  `docker`.
- GNU make and bash.
- The builder image. It is built locally (it is not published yet):
  `make builder` builds it; the first build takes a while, as aws-sdk-cpp and
  a few other dependencies are compiled from source. Pushing it is a separate
  step:
  `make -C docker builder-modern-push`.
- Disk: the builder image is about 2.9 GB; plan for 20 GB or more free for the
  Maven cache and the `build/` tree. Debug builds (the default) are much larger
  than Release builds.
- Memory: 16 GB recommended. The platform tests run two JVMs by default (half
  the cores), each with `-Xms4g -Xmx8g`.
- Network access to Maven Central and the repositories listed in `pom.xml`
  for the first platform build; later builds reuse the Maven cache.

## Quick start

```bash
make builder            # once: build the builder image
make                    # platform (Java) + runtime (C++), Debug
make BUILD_TYPE=Release # same, optimized
make platform-test      # Java unit tests; run after `make runtime`
make runtime-test       # C++ tests (CTest)
```

Each target starts a fresh container, mounts the source tree at the same path
and your Maven cache (`~/.m2`), and runs the matching in-container target as
you, so files in `build/` stay owned by your user.

## Make targets

| Target | What it does |
|---|---|
| `all` (default) | `platform` then `runtime`. |
| `platform` | Builds the Java modules with Maven (`mvn package`). |
| `runtime` | Configures CMake/ninja in `build/objects`, builds the C++ compiler and runtime, installs into `build/install/Streams/<version>`, indexes the SPL standard toolkit (`spl-make-toolkit`) and generates its SPLDOC (`spl-make-doc`). Needs `platform` first. |
| `platform-test` | Runs the Maven unit tests. Tests use the install tree, so build the runtime first. |
| `runtime-test` | Runs the C++ tests (`ninja test`, i.e. CTest) in `build/objects`. A test that sets no `TIMEOUT` of its own gets 300 s (the CMake cache variable `TEST_TIMEOUT`); ctest has no default. |
| `runtime-doc` | Generates the SPL and C++ API documentation. |
| `python-toolkit` | Builds the Python application toolkit (`contrib/streamsx.topology`) into the install tree, `toolkits/com.ibm.streamsx.topology`; needs `runtime` first. See [PYTHON.md](PYTHON.md). |
| `python-test` | Compiles the sample Python application into a bundle and runs it standalone, checking its output; needs `python-toolkit`. |
| `java-test` | Compiles `tests/runtime/java` (an annotated Java primitive operator that uses AWT, Java functions, `JavaOp`), with typed and facade tuples, and runs it standalone with each heap allocator (`STREAMS_ALLOCATOR=glibc` and `mimalloc`); the output must match `expected.txt`. See [Heap allocator](#heap-allocator). |
| `messages-test` | Indexes the test toolkit `tests/toolkits/messageset` with the install's `spl-make-toolkit`, which turns its XLIFF message files into a C++ header, a Perl module and an ICU bundle (`spl-make-resource`), and checks all three; needs `runtime` first. |
| `format`, `lint` | clang-format and clang-tidy over the C++ sources (`format` rewrites files). CI fails when `make format` would change a file; the formatting-only commits are listed in `.git-blame-ignore-revs` (`git config blame.ignoreRevsFile .git-blame-ignore-revs`). |
| `shell CMD='...'` | Runs a shell command line in the builder, from the source tree, e.g. `make shell CMD='gcc --version && mvn -v'`. Without `CMD`, opens a shell. |
| `interactive` | Opens a shell in the builder. |
| `clean` | Removes `build/`. |
| `builder` | Builds the builder image locally (`make -C docker builder-modern`). |
| `builder-legacy` | Builds the legacy builder image and its package images, and **pushes** them to `DOCKER_REGISTRY/DOCKER_NAMESPACE`. |
| `runtime-image-build`, `runtime-image-push` | Build (locally) and push the Kubernetes runtime image `streams-runtime:7.<arch>.<build type>` (controller and processing elements, no compiler, non-root) from the install tree of the last `make runtime`; see [KUBERNETES.md](KUBERNETES.md). `runtime-manifest-*` make the multi-architecture `streams-runtime:7.<build type>`. |
| `runtime-modern-image-build`, `runtime-modern-image-push` | Build (locally) and push the runtime image with the SPL compiler, `streams-runtime-modern:7.<arch>.<build type>`, from the install tree of the last `make runtime`; see below. |

## Variables

Set them on the command line (`make runtime BUILD_TYPE=Release`) or in the
environment.

| Variable | Default | Meaning |
|---|---|---|
| `BUILD_TYPE` | `Debug` | CMake build type (`Debug`, `Release`). |
| `NPROC` | all cores | Parallel jobs for Maven (`-T`) and ninja. Forwarded to the container only when you set it; it then also sets the number of test JVMs. |
| `BUILDER_IMAGE` | `$(MODERN_BUILDER_IMAGE)`, i.e. `$(DOCKER_REGISTRY)/$(DOCKER_NAMESPACE)/streams-builder-modern:7.<arch>` | Image the build runs in. `make BUILDER_IMAGE='$(LEGACY_BUILDER_IMAGE)' ...` selects the legacy one. |
| `DOCKER_REGISTRY`, `DOCKER_NAMESPACE` | `docker.io`, `openstreams` | Where images are pulled from and pushed to. |
| `DOCKER_RUN_ARGS` | empty | Extra `docker run` arguments: proxy variables, extra mounts, `--network host`, resource limits. May span several lines. |
| `DOCKER_TTY` | `-it` if stdin is a terminal, else empty | Terminal flags for `docker run`. |
| `AS_UID`, `AS_GID` | your uid and gid | Identity the build runs as in the container. With uid 0 the build runs directly as root. |
| `M2_DIR` | `~/.m2` | Host Maven directory mounted into the container (repository cache and `settings.xml`). |
| `CCACHE_DIR` | empty | Host directory of a ccache cache: it is mounted into the container at the same path, and the runtime's C and C++ compilations go through ccache (the builder image has it). CI sets it. |
| `CMD` | empty | Command line for `make shell`. It reaches the container shell unchanged, so `$VAR` refers to the container's environment. |
| `HARDENING` | `ON` | Hardening level of the runtime and of the applications `sc` compiles: `ON` (fortify, PIE, full RELRO), `FULL` (also stack protector, stack clash protection, CET) or `OFF` (as Streams 6). See [HARDENING.md](HARDENING.md). |
| `CMAKE_ARGS` | empty | Extra CMake arguments for the runtime, e.g. `CMAKE_ARGS=-DHARDENING_GLIBCXX_ASSERTIONS=ON`, or the [build options for speed](#build-options-for-speed) (`-DLTO=ON`, `-DTLS_MODEL=...`, ...). |

Inside the container `DOCKER=1` selects the in-container targets and
`SOURCE_PATH` (required by the Maven build) points at the source tree. To use
the image without the wrapper:

```bash
docker run --rm -e DOCKER=1 -e SOURCE_PATH="$PWD" -v "$PWD:$PWD" -w "$PWD" \
  -v "$HOME/.m2:/root/.m2" openstreams/streams-builder-modern:7.x86_64 \
  make BUILD_TYPE=Release platform runtime
```

`make runtime` (and `make -C src`) accept `CMAKE_ARGS` for the CMake configure
step, for example `CMAKE_ARGS=-DWARNINGS_AS_ERRORS=OFF` to build past new
compiler warnings (the default, `ON`, compiles the runtime with `-Werror`).
`HARDENING=FULL` adds the stack protector, stack clash protection and CET to
the default hardening of the runtime and of the applications `sc` compiles,
`HARDENING=OFF` builds both without hardening; see [HARDENING.md](HARDENING.md).

## Build options for speed

CMake options of the runtime build that change only how the code is compiled
and linked, not what it does. Pass them with `CMAKE_ARGS`, e.g.
`make runtime BUILD_TYPE=Release CMAKE_ARGS='-DLTO=ON'`. Like the hardening
opt-ins they are CMake cache options: they stay set in a build directory
until it is configured with another value or removed (`make clean`). The
configure step prints them (`-- Build options: semantic interposition: ON,
TLS model: initial-exec, LTO: OFF, PGO: OFF: -ftls-model=initial-exec`).
Each was measured on its own against the build without it; the numbers are in
[BENCHMARKS.md](BENCHMARKS.md#result-build-options-semantic-interposition-alignment-lto-pgo).

| CMake option | Default | Effect |
|---|---|---|
| `TLS_MODEL` | `initial-exec` | `-ftls-model=` for the runtime. The thread-local variables of `libstreams-spl-runtime.so` (the operator tracker that every tuple passes through) are read at a fixed offset from the thread pointer instead of through a call to `__tls_get_addr`, which the compiler's default for shared libraries (`global-dynamic`) makes for every access: about 340 instructions per tuple, 11-33% of all, and 19-97% more throughput on the fused benchmarks. Empty gives the compiler's default. |
| `SEMANTIC_INTERPOSITION` | `ON` | `OFF` builds with `-fno-semantic-interposition`. Not a gain: the per-tuple calls cross source files, and it lets GCC inline cold code into the per-tuple functions (3% more instructions). |
| `ALIGN_FUNCTIONS`, `ALIGN_LOOPS` | empty (compiler default) | `-falign-functions=N`, `-falign-loops=N`. With 64 and 32 the placement of hot code in the instruction cache no longer depends on the code before it: no faster, 4-6% more `.text`, but the fused benchmarks stay within 1% when the code moves (3.7% without); use it on both sides of an A/B comparison when layout is in doubt. |
| `LTO` | `OFF` | Link-time optimization within each library and executable (`-flto=auto -fno-fat-lto-objects`). 14% less `.text`, but 3-11% more instructions per tuple and slower links; warnings at the LTO link are not errors. |
| `PGO`, `PGO_DIR` | `OFF`, `build/objects/pgo` | Profile-guided optimization: `GENERATE` builds with instrumentation that writes profiles to `PGO_DIR`, `USE` builds with them. Up to 14% faster on every benchmark, also those not in the training; an opt-in build because the profiles must be regenerated when the code changes. See below. |

Sanitizer builds (`SANITIZE=`) go without LTO and PGO.

### Initial-exec TLS and dlopen

A shared library with initial-exec TLS must get its thread-local storage when
the program starts, or, when it is loaded later with `dlopen`, from the small
reserve glibc keeps for that (the static TLS surplus). The processing elements
(`standalone`, `streams-k8s-pe`) and the tools link the runtime libraries, so
they are loaded at start. Java loads `libstreams-spl-runtime.so` with
`System.load` (subscription expressions in the controller, Java operators);
its 72 bytes of TLS fit in the reserve (tested by loading the runtime
libraries into a JVM with `System.load`). Applications
are not compiled with `-ftls-model=initial-exec`: an operator's own
thread-local variables would then have to fit in that reserve when the
processing element loads the operator's shared object. The one runtime
variable that application code reads directly,
`WindowTracker::currentWindowStack_` (window operators), is declared
initial-exec in its header instead.

### Profile-guided builds

A PGO build needs a training run between two builds, so it is a separate
script rather than a `make` variable. In the builder, after `make platform`:

```bash
make shell CMD='tools/pgo/build.sh NPROC=4'
```

It builds the runtime with `PGO=GENERATE`, compiles and runs the training
benchmarks (`fused_pipeline`, `threaded_port`, `windowed_aggregate` and
`tcp_hop` at a fifth of their default size; `--train`, `--scale`) with that
install, which writes the profiles, and builds and installs the runtime again
with `PGO=USE`. The profiles name the object files by their absolute path, so
both builds use the same build directory. Profiles go stale when the sources
change: GCC then warns (`-Wcoverage-mismatch`) and ignores the profile of
that function; rerun the script.

## Heap allocator

Processing elements run on mimalloc where it is installed: their launchers
put `libmimalloc.so.2` (Ubuntu's `libmimalloc2.0`) first in `LD_PRELOAD`.
`STREAMS_ALLOCATOR` chooses:

| `STREAMS_ALLOCATOR` | Allocator |
|---|---|
| unset or empty | mimalloc where `libmimalloc.so.2` is installed, else glibc's `malloc`; glibc's under a debugger or valgrind |
| `mimalloc` | mimalloc; an error where it is not installed |
| `glibc` | the C library's `malloc` |

`system/impl/bin/streams-allocator` decides, and prints the library to
preload; it refuses an unknown name, `mimalloc` where it is not installed,
and `mimalloc` in a sanitizer build (`SANITIZE=`), whose run-time library
replaces `malloc` (CMake writes the sanitizers into the script). Its users:

- the standalone launcher (`output/bin/standalone`, `java -jar app.sab`:
  `BundleLoaderImpl` sets `LD_PRELOAD` for the standalone process, not for
  its own JVM), so a standalone application runs on mimalloc in the builder
  image and the `streams-runtime-modern` image, which install it;
- the Kubernetes PE bootstrap (`streams-k8s-bootstrap`); the chart's
  `processingElements.allocator` sets `STREAMS_ALLOCATOR` for every PE (see
  [KUBERNETES.md](KUBERNETES.md#runtime-image)).

An explicit choice that cannot be honoured stops the launcher with
streams-allocator's message instead of falling back. `LD_PRELOAD` is
inherited: programs a PE starts (an operator's `system()`) run on mimalloc
too. A PE whose executable has file capabilities (operators with
capabilities in standalone mode, `setcap`) runs in secure-execution mode,
where the dynamic loader ignores `LD_PRELOAD` paths with a slash: it runs on
glibc's `malloc`.

`sc` and `spl-make-toolkit` are not preloaded. They work with mimalloc
(`LD_PRELOAD=libmimalloc.so.2 sc ...`, which also preloads it into `make`
and `g++`; `make java-test` compiles one variant that way), 3-4% faster; see
[BENCHMARKS.md](BENCHMARKS.md#sc).

This needs the JVM loaded without `RTLD_DEEPBIND` (OSStreams before this
change: every PE that starts a JVM, and `sc`, abort under mimalloc), and the
same for the checkpoint store adapters. Tests: `make java-test` (Java
operators, Java functions, AWT, `sc`, with each allocator) and the ctest
`data-store-adapter-test` (the file system and Redis checkpoint stores, also
with mimalloc preloaded).

## Running non-interactively

No setup is needed for CI, cron, `nohup` or piped output: without a terminal on
stdin the wrapper does not pass `-it`, and make's exit status is the build's.

```bash
make BUILD_TYPE=Release platform runtime </dev/null 2>&1 | tee build.log
```

Running `make` as root works too: the build then runs as root inside the
container and the Maven cache is mounted at `/root/.m2`.

## Corporate proxies and custom CAs

Builds download Maven dependencies, so behind a proxy the container needs the
proxy settings and, if the proxy re-signs TLS traffic, your CA. Pass them with
`DOCKER_RUN_ARGS`; exporting it once applies it to every target.

```bash
export DOCKER_RUN_ARGS='--network host
  -e https_proxy=http://proxy.example.com:3128
  -e HTTPS_PROXY=http://proxy.example.com:3128
  -e no_proxy=localhost,127.0.0.1
  -v /path/to/corp-ca.pem:/etc/corp-ca.pem:ro
  -e SSL_CERT_FILE=/etc/corp-ca.pem
  -v /path/to/truststore.jks:/etc/corp-truststore.jks:ro
  -e JAVA_TOOL_OPTIONS="-Djavax.net.ssl.trustStore=/etc/corp-truststore.jks -Djavax.net.ssl.trustStoreType=JKS -Dhttps.proxyHost=proxy.example.com -Dhttps.proxyPort=3128 -Dhttp.nonProxyHosts=localhost|127.0.0.1"'
make platform
```

- `--network host` is only needed when the proxy listens on the host's
  loopback interface.
- Maven reads proxy and TLS settings from the JVM system properties in
  `JAVA_TOOL_OPTIONS`. Alternatively put a `<proxies>` section in
  `~/.m2/settings.xml`; it is visible in the container through the `M2_DIR`
  mount.
- Build the Java truststore from the JDK's default one plus your CA, so public
  certificates stay trusted:
  `cp "$JAVA_HOME/lib/security/cacerts" truststore.jks && keytool -importcert -noprompt -alias corp-ca -file corp-ca.pem -keystore truststore.jks -storepass changeit`.
- Values with spaces must be quoted inside `DOCKER_RUN_ARGS`, as above.
- Pulling images goes through the Docker daemon, which has its own proxy
  configuration (see the Docker documentation on daemon proxies). Building the
  builder image behind a proxy: see the builder image's README.

## Build outputs

Everything is generated under `build/` at the top of the tree:

| Path | Content |
|---|---|
| `build/targets/<artifact>` | Maven module outputs, including `surefire-reports`. |
| `build/objects` | CMake/ninja tree; CTest logs in `Testing/Temporary`. |
| `build/install/Streams/<version>` | The install tree (`bin`, `lib`, `system`, `toolkits`, ...). |
| `build/pkgconfig` | pkg-config files used by the tests. |
| `build/doc` | Generated documentation. |
| `build/images` | Build contexts of the runtime images. |

`make clean` removes it. The Maven cache lives outside the tree in `M2_DIR`.

## Compiling applications

`sc` compiles the C++ it generates as C++17 (`-std=gnu++17`), with `-O3
-DNDEBUG` for optimized builds as before, and with the hardening level the
runtime was built with (by default `_FORTIFY_SOURCE`, PIE and full RELRO; see
[HARDENING.md](HARDENING.md)). A toolkit with C++ code that is not
C++17 compatible (for example `std::tr1` or `register`) has to be ported; see
[PORT.md](PORT.md). Applications get the compiler's default TLS model and no
LTO or `-fno-semantic-interposition`: those were measured and execute the
same instructions per tuple (see [Build options for speed](#build-options-for-speed));
`--cxx-flags` passes them to one application. In the builder:

```bash
make shell CMD='export STREAMS_INSTALL=$PWD/build/install/Streams/6.0.0.0 \
  PATH=$PWD/build/install/Streams/6.0.0.0/bin:$PATH; \
  cd /path/to/app && sc -M Main -T && ./output/bin/standalone'
```

## Runtime image

`docker/images/runtime-modern` packages the install tree of a modern build on
Ubuntu 24.04 with the shared libraries it needs, OpenJDK 17, and g++
with the headers and libraries that `sc` needs. The libraries built from
source (libantlr3c, XQilla, decNumber++, aws-sdk-cpp, ...) are copied from the
builder image.

```bash
make BUILD_TYPE=Release platform runtime
make runtime-modern-image-build BUILD_TYPE=Release
# compile and run an application (main composite Main) in /path/to/app
docker run --rm -v /path/to/app:/app -w /app \
  openstreams/streams-runtime-modern:7.x86_64.release \
  bash -c 'sc -M Main -T && ./output/bin/standalone'
```

The image runs as root; `/app/output` is then owned by root on the host.

The same Dockerfile (target `runtime`) makes the leaner `streams-runtime`
image that Kubernetes runs (`make runtime-image-build`); see
[KUBERNETES.md](KUBERNETES.md). Unlike the legacy runtime image, neither
includes `kubectl`, which nothing in the runtime uses. The legacy runtime
image is `make -C docker runtime`.

## Continuous integration

Three workflows run on a push (`.github/workflows`); a round is the time from
the push to the last workflow's result.

| Workflow | Runs on | Jobs (side by side unless marked) |
|---|---|---|
| `build` | every push and pull request, except documentation-only changes | `Platform tests`: platform build and `make platform-test`. `Build and test`: platform and Release runtime build, the formatting check (C++ and Java), `make runtime-test` (ctest), hardening, build options, the hello sample, message sets, threading models, tuple types, Java operators, Python. |
| `sanitizers` | pushes to `modernization` and `mod/**`, weekly, on demand | The runtime built with ASan+UBSan and with TSan, and ctest under each (see [SANITIZERS.md](SANITIZERS.md)). |
| `e2e-kind` | pushes to `modernization` and `mod/k8s`, on demand (`gh workflow run e2e-kind.yml --ref <branch>`) | `chart` (Helm lint, schema validation, the sink and pipefail checks); `build`, then the scenario shards (after `build`), then `summary` (after the shards). |

`e2e-kind`'s `build` job builds the platform, the Release runtime, the Python
toolkit and the runtime image once, and hands the install tree (with
`build/pkgconfig`) and the runtime image to the shards as the artifact
`e2e-build` (zstd tar files, about 80 and 230 MB, kept 3 days). Each shard
runs its scenarios one after the other on kind clusters of their own; a
scenario that fails fails its shard, and the shard's other scenarios still
run. The shards are balanced by the scenarios' measured times; the mapping
is the `scenarios` job's matrix:

| Shard | Scenarios |
|---|---|
| 1 | `tls` |
| 2 | `autoscale`, `placement`, `otel` |
| 3 | `restart`, `importexport`, `consistent` |
| 4 | `current`, `oldest`, `python`, `oci`, `parallel`, `oci-pin` |

Each scenario step runs in the shard whose `scenarios` name it, and is
skipped in the others; a scenario whose bundle another one compiled
(`SAB`, `CR_SAB`) compiles it itself when that one ran in another shard.
Each shard uploads `e2e-kind-<shard>` (`build/ci-logs`, `build/e2e`: logs,
diagnostics, summaries) and `e2e-results-<shard>` (the outcome of every
scenario step). `summary` fails unless every scenario ran in exactly one
shard and passed, and lists them in the job summary. To move a scenario,
change its shard's `scenarios`.

### Caches

Everything is in the GitHub Actions cache (no image registry). A branch
reads its own entries and those of the default branch (`main`, which has
none), so the first run on a new branch fills them; pull requests read
their own and the base branch's.

| Cache | Key | What is in it | Written |
|---|---|---|---|
| Builder image | `builder-modern-v<N>-<hash>`: N is `KEY_VERSION` in `.github/actions/builder-image/action.yml`, the hash is of `docker/images/builder-modern/Dockerfile`, its `scripts/`, `docker/images/builder/doas` and `docker/packages/decnumber/` | The image's `docker save` tar (2.2 GB; 640 MB in the cache, loaded in about a minute) | By a job that missed it, after building the image with buildx; jobs that miss it at once all build it, the first to finish saves it |
| Builder layers | buildx's `type=gha,scope=builder-modern` | The image's layers, every stage's (`mode=max`) | Only when the builder image is built |
| ccache | `ccache-<kind>-<builder key>-<commit>`, kind `release` (`build` and `e2e-kind`), `asan`, `tsan`; restored from the newest entry of its kind and builder key | The objects of one runtime build: 47 MB (release), 570 MB (asan), 347 MB (tsan) in the cache | After a runtime build that succeeded, unless its entry came from this commit; first the entries this build did not use are dropped |
| Maven | `m2-Linux-<hash of the pom.xml files>` | `~/.m2/repository` (120 MB) | By `actions/cache` at the end of a job that missed it |

ccache decides itself what is a hit, with no sloppiness: the compiler (its
size and time, within one builder image: the builder's key is part of the
cache's), every option, and the preprocessed source with every header it
reads. A hit gives the object the compiler would give. Checked on one
runner per kind of build, one commit, each build from empty `build/objects`
and `build/install`: built without ccache (A), through an empty cache (B,
every compilation a miss), through the cache B filled (C, every one a hit)
and, for release, without ccache again (D). The 561 object files and the 20
ELF files of the install tree were byte-identical in all of them, for
release, ASan+UBSan and TSan. Other installed files differ between any two
builds, with or without ccache, and ccache makes none of them: `.product`
(`Build=` the time of the build), the jars of the platform build (the times
in their zip entries), spldoc's `dita.list`, and four code generators that
the build makes from `.cgt` templates with two includes (`TCPSource_cpp.pm`,
`UDPSource_cpp.pm`, `FileSource_cpp.pm`, `Parse_cpp.pm`), whose `#
SPL_CGT_INCLUDE:` comment lines come in Perl's hash order, which changes from
run to run.
The `build` jobs report the hit rate in their summary (`ccache (release):
... hits`). `make` uses ccache when `CCACHE_DIR` names a cache directory on
the host (see Variables), as CI does.

A cancelled or failed job saves nothing: the saves come after the build
step succeeded, and an interrupted upload is never committed.

To clear a cache: delete its entries in the repository's Actions tab
(Caches; filter by the key's prefix) or with `gh cache delete <key>` (`gh
cache list` shows them), or change its key: `KEY_VERSION` for the builder
image (and with it every ccache), a `pom.xml` for Maven. A new builder key
starts with an empty ccache.

### Times

Minutes, from GitHub's job records; the round's wall clock runs from the
push to the last workflow's result.

| | Before (1fe8b46, one workflow job per workflow, e2e in one job) | First round on a new branch (a0087af: every cache empty, three shards) | Warm (1dfc098, the push of the final layout) |
|---|---|---|---|
| Round (wall clock) | 68.1 | 46.6 | 18.8 |
| `build`: platform tests | (in the job below) | 25.1 | 18.7 |
| `build`: runtime build and tests | 44.6 | 27.4 | 10.7 |
| `sanitizers`: ASan+UBSan | 38.8 | 41.2 | 8.1 |
| `sanitizers`: TSan | 30.3 | 29.8 | 8.6 |
| `e2e-kind`: build | (in the job below) | 23.6 | 3.5 |
| `e2e-kind`: scenarios | 68.0 (one job, 13 scenarios) | 18.4-22.9 (3 shards) | 12.6-14.2 (4 shards) |

Where the warm round's time goes: loading the builder image 0.6-1.1
minutes (3.4 once), the release runtime 0.5 minutes with every compilation
a ccache hit (10.8 before), ASan+UBSan 0.8 (27.0), TSan 0.7 (14.5);
the platform tests 14.6 minutes, in two JVMs at a time (the slowest classes:
`DataPlaneTlsTest` 446 s, `ControllerRestartTest` 311 s); the e2e shards
12.6-14.2 minutes each, `tls.sh` alone 11-13. The platform tests now set
the round. A new builder image (its key changed, or a new branch) costs each
job that misses it 5-8 minutes to build it, and a build through an empty
ccache takes 4-9% longer than one without (the check above: A against B).

To reproduce a CI run locally:

```bash
make builder
BUILD_TYPE=Release make platform runtime platform-test runtime-test
```

## Known issues

- The `doas` script that maps your uid inside the container is part of the
  builder image (both images copy `docker/images/builder/doas`); changes to it
  take effect only once the image is rebuilt. The Makefile does not depend on them.
