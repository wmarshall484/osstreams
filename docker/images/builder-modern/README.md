# streams-builder-modern

Builder image for the modern toolchain: Ubuntu 24.04, gcc 13, CMake 3.28,
Ninja, ccache, Boost 1.83, ICU 74, Xerces-C 3.2.4, xsdcxx 4.0.0, RocksDB 8.9,
OpenJDK 17, Maven 3.8, Ant 1.10, clang-format/clang-tidy 18.

Image: `docker.io/openstreams/streams-builder-modern:7.<arch>`, e.g.
`openstreams/streams-builder-modern:7.x86_64`. It is built locally; nothing
pushes it unless you run `make -C docker builder-modern-push`.

## Build and test

```sh
make -C docker builder-modern NPROC=4
make -C docker builder-modern-test
```

`builder-modern-test` runs `smoke-test.sh` in the image: it compiles, links
and runs a small C++17 program against every C++ dependency of the build
(with `-Wall -Wextra -Werror`), generates and compiles an ANTLR 3.1.3 C parser
and an xsd cxx-tree binding, starts a JVM through JNI, loads the Perl modules
of the code generators, and checks the tool versions.

Variables (see the `Makefile` next to this file):

| Variable            | Default | Meaning                                                    |
|---------------------|---------|------------------------------------------------------------|
| `NPROC`             | 2       | parallel jobs inside each from-source stage                |
| `WITH_AWS_SDK`      | 1       | 0 leaves aws-sdk-cpp out; CMake then skips the S3 adapters |
| `BUILD_CA`          |         | extra CA certificate (PEM) for downloads, see below        |
| `DOCKER_BUILD_ARGS` |         | extra `docker build` arguments                             |

## From-source dependencies

Not packaged by Ubuntu 24.04 (or not at the version the build needs), built in
throw-away stages from pinned, checksummed sources and installed under
`/usr/local`, where the build expects them:

| Dependency     | Version  | Source                                                       |
|----------------|----------|--------------------------------------------------------------|
| ANTLR tool     | 3.1.3    | complete jar (bundles StringTemplate 3.2, ANTLR 2.7.7), sha256 |
| libantlr3c     | 3.1.3    | antlr3.org tarball, sha256, `--enable-64bit`                 |
| XQilla         | 2.3.4    | Debian orig tarball (snapshot.debian.org fallback), sha256   |
| prometheus-cpp | 1.3.0    | release tarball with submodules, sha256; static, PIC         |
| decNumber++    | 1.0.0    | `docker/packages/decnumber/decNumber` (in this repository)   |
| aws-sdk-cpp    | 1.11.946 | git tag, commit verified; `BUILD_ONLY=s3`, shared            |
| DITA-OT        | 1.5.4    | full easy-install tarball (SourceForge), sha256; run by `spl-make-doc` from `/usr/local/DITA-OT1.5.4` |

The versions are recorded in `/usr/local/share/streams-builder/versions`.
To bump one, change its `ARG` (version and checksum or commit) at the top of
the `Dockerfile`.

## Proxies and private CAs

The Dockerfile needs nothing special in a plain CI runner. Behind a proxy:

- `HTTPS_PROXY`/`https_proxy`/`NO_PROXY` (and the HTTP ones) are forwarded from
  the environment as build arguments by the Makefile. Docker does not keep these
  predefined arguments in the image.
- If the proxy re-signs TLS, pass its CA: `BUILD_CA=/path/to/ca.pem`. The file
  is mounted as the BuildKit secret `build_ca` only into the download steps
  (`scripts/with-build-ca`), and never written to a layer.
- Add `DOCKER_BUILD_ARGS=--network host` if the proxy listens on localhost.

Example:

```sh
make -C docker builder-modern NPROC=2 \
  BUILD_CA=/etc/ssl/certs/proxy-ca.pem DOCKER_BUILD_ARGS="--network host"
```

## Using the image

The image has no Streams-specific entry point. Build the C++ runtime with:

```sh
docker run --rm -e DOCKER=1 -e SOURCE_PATH=$PWD -v $PWD:$PWD -w $PWD \
  openstreams/streams-builder-modern:7.x86_64 \
  make -C src BUILD_TYPE=Release NPROC=4 configure all
```

`SOURCE_PATH` (set by `doas` when you go through the top-level Makefile) and
the jars of `make platform` (`build/targets/icu4j-tools`,
`build/targets/streams.build.messagegenerator`) are needed by the message
catalog steps. `CMAKE_ARGS` and `NINJA_ARGS` pass extra arguments to CMake and
Ninja, e.g. `CMAKE_ARGS=-DWARNINGS_AS_ERRORS=OFF NINJA_ARGS="-k 0"`.
This is the default build image (`BUILDER_IMAGE` of the top-level Makefile);
see `docs/modernization/BUILDING.md` and, for the C++ port to this toolchain,
`docs/modernization/PORT.md`.

`JAVA_HOME` is `/usr/lib/jvm/java-17` (its `lib/server`, where JDK 17 keeps
libjvm.so, is in the loader path), the locale is `en_US.UTF-8`, and
`doas` is installed for the top-level Makefile's docker wrapper.

Differences from the legacy `streams-builder:6` image that the build may
notice: no mkdocs (documentation only); `tidy` (HTML Tidy 5)
instead of `tidyp`; the xsd compiler is called `xsdcxx`; ICU 74 has no layout
engine libraries (`icule`, `iculx`).
