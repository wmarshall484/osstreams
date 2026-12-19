# Building OSStreams

The build runs inside the published builder image
`openstreams/streams-builder:6.<arch>` (CentOS 7, gcc 4.8.5, OpenJDK 8, CMake
3.17, Maven 3.6.3, Boost 1.55, ICU 56). The top-level `Makefile` wraps
`docker run` for you: on the host you only need Docker and GNU make.

## Prerequisites

- Linux on x86_64 (the image recipes also support ppc64le) with Docker; the
  user running `make` must be able to run `docker`.
- GNU make and bash.
- Disk: the builder image is about 2.3 GB; plan for 20 GB or more free for the
  Maven cache and the `build/` tree. Debug builds (the default) are much larger
  than Release builds.
- Memory: 16 GB recommended. The platform tests run two JVMs by default (half
  the cores), each with `-Xms4g -Xmx8g`.
- Network access to Maven Central and the repositories listed in `pom.xml`
  for the first platform build; later builds reuse the Maven cache.

## Quick start

```bash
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
| `runtime` | Configures CMake/ninja in `build/objects`, builds the C++ compiler and runtime, installs into `build/install/Streams/<version>` and indexes the SPL standard toolkit. |
| `platform-test` | Runs the Maven unit tests. Tests use the install tree, so build the runtime first. |
| `runtime-test` | Runs the C++ tests (`ninja test`, i.e. CTest) in `build/objects`. |
| `runtime-doc` | Generates the SPL and C++ API documentation. |
| `format`, `lint` | clang-format and clang-tidy over the C++ sources (`format` rewrites files). |
| `shell CMD='...'` | Runs a shell command line in the builder, from the source tree, e.g. `make shell CMD='gcc --version && mvn -v'`. Without `CMD`, opens a shell. |
| `interactive` | Opens a shell in the builder. |
| `clean` | Removes `build/`. |
| `builder` | Rebuilds the builder image and its dependency images and **pushes** them to `DOCKER_REGISTRY/DOCKER_NAMESPACE`. |
| `runtime-image-build`, `runtime-image-push`, `runtime-manifest-*` | Build and publish the runtime image. |

## Variables

Set them on the command line (`make runtime BUILD_TYPE=Release`) or in the
environment.

| Variable | Default | Meaning |
|---|---|---|
| `BUILD_TYPE` | `Debug` | CMake build type (`Debug`, `Release`). |
| `NPROC` | all cores | Parallel jobs for Maven (`-T`) and ninja. Forwarded to the container only when you set it; it then also sets the number of test JVMs. |
| `BUILDER_IMAGE` | `$(DOCKER_REGISTRY)/$(DOCKER_NAMESPACE)/streams-builder:6.<arch>` | Image the build runs in. |
| `DOCKER_REGISTRY`, `DOCKER_NAMESPACE` | `docker.io`, `openstreams` | Where images are pulled from and pushed to. |
| `DOCKER_RUN_ARGS` | empty | Extra `docker run` arguments: proxy variables, extra mounts, `--network host`, resource limits. May span several lines. |
| `DOCKER_TTY` | `-it` if stdin is a terminal, else empty | Terminal flags for `docker run`. |
| `AS_UID`, `AS_GID` | your uid and gid | Identity the build runs as in the container. With uid 0 the build runs directly as root. |
| `M2_DIR` | `~/.m2` | Host Maven directory mounted into the container (repository cache and `settings.xml`). |
| `CMD` | empty | Command line for `make shell`. It reaches the container shell unchanged, so `$VAR` refers to the container's environment. |

Inside the container `DOCKER=1` selects the in-container targets and
`SOURCE_PATH` (required by the Maven build) points at the source tree. To use
the image without the wrapper:

```bash
docker run --rm -e DOCKER=1 -e SOURCE_PATH="$PWD" -v "$PWD:$PWD" -w "$PWD" \
  -v "$HOME/.m2:/root/.m2" openstreams/streams-builder:6.x86_64 \
  make BUILD_TYPE=Release platform runtime
```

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
  `cp "$JAVA_HOME/jre/lib/security/cacerts" truststore.jks && keytool -importcert -noprompt -alias corp-ca -file corp-ca.pem -keystore truststore.jks -storepass changeit`.
- Values with spaces must be quoted inside `DOCKER_RUN_ARGS`, as above.
- Pulling the builder image goes through the Docker daemon, which has its own
  proxy configuration (see the Docker documentation on daemon proxies).

## Build outputs

Everything is generated under `build/` at the top of the tree:

| Path | Content |
|---|---|
| `build/targets/<artifact>` | Maven module outputs, including `surefire-reports`. |
| `build/objects` | CMake/ninja tree; CTest logs in `Testing/Temporary`. |
| `build/install/Streams/<version>` | The install tree (`bin`, `lib`, `system`, `toolkits`, ...). |
| `build/pkgconfig` | pkg-config files used by the tests. |
| `build/doc` | Generated documentation. |

`make clean` removes it. The Maven cache lives outside the tree in `M2_DIR`.

## Continuous integration

`.github/workflows/build.yml` runs on every push and pull request (except
documentation-only changes): it builds the platform and a Release runtime, runs
both test suites in the builder image through the targets above, checks the
hash values that users can observe (`tools/hashcheck`, see below), caches
`~/.m2/repository` and uploads the logs and test reports as the
`build-reports` artifact. It reads Maven Central through a mirror
(`.github/maven-settings.xml`), because Central rate-limits shared runners. On a
fork, enable GitHub Actions in the repository's Actions tab first.

To reproduce a CI run locally:

```bash
BUILD_TYPE=Release make platform runtime platform-test runtime-test
```

## Hash check

`hashCode()`, the order of `map` and `set` values and the channel that a
`partitionBy` parallel region picks for a tuple are visible to applications,
so they must not change. `tools/hashcheck/run.sh` compiles three applications
with `sc`, runs them standalone and compares what they print with the output
of Streams 6 in `tools/hashcheck/expected`:

```bash
make shell CMD='STREAMS_INSTALL=$(tools/build-info --installdir) tools/hashcheck/run.sh'
```

## Known issues

- The `doas` script that maps your uid inside the container is part of the
  builder image; changes to `docker/images/builder/doas` take effect only once
  the image is rebuilt. The Makefile does not depend on them.
