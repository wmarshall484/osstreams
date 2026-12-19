# Open-source Streams (6.x.x.x)

Open-source, Cloud-native version of [IBM Streams](https://www.ibm.com/support/knowledgecenter/SSCRJU_4.3.0/com.ibm.streams.welcome.doc/doc/ibminfospherestreams-introduction.html). Is is designed to natively run
on top of Kubernetes, leveraging the [operator pattern](https://kubernetes.io/docs/concepts/extend-kubernetes/operator/) to manage its internal
resources like _Jobs_ or _Processing Elements_.

## Building Streams

See [docs/modernization/BUILDING.md](docs/modernization/BUILDING.md) for the
full list of targets and variables, non-interactive builds and proxy setup.

Everything builds in a Docker image (Ubuntu 24.04, gcc 13, OpenJDK 17), so the
host needs Docker and GNU make.

### Building the builder image
```bash
$ make builder
```
### Building Streams platform and runtime
```bash
$ make
```
### (Optional) Running unit tests
```bash
$ make platform-test
$ make runtime-test
```
### Building the runtime image
```bash
$ make runtime-modern-image-build
```
Images are built locally. To push them, set `DOCKER_REGISTRY` and
`DOCKER_NAMESPACE` and use `make -C docker builder-modern-push` and
`make runtime-modern-image-push`. The `runtime-image-*` and
`runtime-manifest-*` targets still package a build of the legacy toolchain.

## Running Streams

The wiki contains a page about running Streams applications on Kubernetes.
The folder `src/java/platform/com.ibm.streams.controller/examples` contains some
job examples to get you started.

## License.

Apache 2.0. Please see the `LICENSE` file.
