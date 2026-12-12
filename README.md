# Open-source Streams (6.x.x.x)

Open-source, Cloud-native version of [IBM Streams](https://www.ibm.com/support/knowledgecenter/SSCRJU_4.3.0/com.ibm.streams.welcome.doc/doc/ibminfospherestreams-introduction.html). It is designed to natively run
on top of Kubernetes, leveraging the [operator pattern](https://kubernetes.io/docs/concepts/extend-kubernetes/operator/) to manage its internal
resources like _Jobs_ or _Processing Elements_.

This branch builds on a current toolchain (Ubuntu 24.04, gcc 13, C++17, OpenJDK
17) and runs on current Kubernetes; see
[docs/modernization](docs/modernization/README.md) for what changed, the
roadmap and the status of each workstream.

## Quick start

Everything builds in a Docker image, so the host needs Docker, GNU make and
git.

```bash
make builder                                  # the builder image (Ubuntu 24.04 toolchain)
make platform runtime BUILD_TYPE=Release      # Java platform, SPL compiler and runtime: build/install
make platform-test runtime-test BUILD_TYPE=Release  # optional: the unit tests
```

Compile and run an SPL application standalone, in the builder
(`samples/hello`, five tuples printed by a Custom operator):

```bash
make shell CMD='export STREAMS_INSTALL=$(tools/build-info --installdir);
  cd samples/hello && $STREAMS_INSTALL/bin/sc -M hello::Main -a &&
  output/bin/standalone'
```

Run applications on Kubernetes with the Helm chart in `deploy/helm/osstreams`
(controller, CRDs, bundle repository) and the runtime image:

```bash
make runtime-image-build BUILD_TYPE=Release   # openstreams/streams-runtime:7.x86_64.release
helm install osstreams deploy/helm/osstreams -n streams --create-namespace ...
```

[KUBERNETES.md](docs/modernization/KUBERNETES.md) has the whole procedure:
submitting jobs with bundles from the bundle repository or an OCI registry,
changing and autoscaling the width of parallel regions, and the kind
end-to-end tests CI runs. Python applications (streamsx.topology) are
described in [PYTHON.md](docs/modernization/PYTHON.md).

## Building Streams

[BUILDING.md](docs/modernization/BUILDING.md) lists the make targets and
variables (build type, sanitizers, hardening levels, proxies,
non-interactive builds). Images are built locally; to push them, set
`DOCKER_REGISTRY` and `DOCKER_NAMESPACE` and use the `*-push` targets, e.g.
`make runtime-image-push`.

## License.

Apache 2.0. Please see the `LICENSE` file.
