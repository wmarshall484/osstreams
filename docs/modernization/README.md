# OSStreams on a current toolchain and current Kubernetes

OSStreams is the open-source release of IBM Streams 6: the SPL language and its
compiler to C++, the C++ runtime, the Java operator API and a Kubernetes
controller. These documents describe how to build, run and test it on a current
toolchain (Ubuntu 24.04, gcc 13, C++17, OpenJDK 17) and on current Kubernetes,
and what changed since release 6.0.0.0.

One rule runs through all of it: the compiler and the runtime are designed
together (operator fusion, generated typed tuples, adaptive threading), and
that is what makes the runtime fast. No change may knowingly slow the runtime's
per-tuple path; [BENCHMARKS.md](BENCHMARKS.md) is how that is checked.

## Building and running

| Document | Content |
|---|---|
| [BUILDING.md](BUILDING.md) | The builder image, the make targets and variables, build options, the heap allocator, proxies, the runtime images, CI. |
| [KUBERNETES.md](KUBERNETES.md) | The Helm chart, the runtime image, submitting jobs, bundles from an OCI registry, parallel regions and autoscaling, consistent regions, authentication, TLS, telemetry, the kind end-to-end tests. |

## Testing and measuring

| Document | Content |
|---|---|
| [BENCHMARKS.md](BENCHMARKS.md) | The runtime benchmarks, the regression gate, and what was measured for each change to the per-tuple path. |
| [SANITIZERS.md](SANITIZERS.md) | ASan, UBSan and TSan builds, their CI workflow, and what they found. |
| [FUZZING.md](FUZZING.md) | The libFuzzer harnesses, their corpora, and what they found. |
| [HARDENING.md](HARDENING.md) | The compiler and linker hardening levels of the runtime and of the applications `sc` compiles, and their cost. |

## How the runtime works

| Document | Content |
|---|---|
| [THREADING.md](THREADING.md) | Threaded ports and the dynamic threading model: how they schedule work, lock their queues, wait, and lay out their shared state. |

## Upgrading from 6.0.0.0

| Document | Content |
|---|---|
| [PORT.md](PORT.md) | The C++ port to gcc 13 and C++17: what changed, hash values, source and binary compatibility for toolkits. |
| [API-CHANGES.md](API-CHANGES.md) | Changes to the public C++ API (`std::unique_ptr` instead of `std::auto_ptr`, move operations). |
| [JAVA17.md](JAVA17.md) | The Java side on OpenJDK 17. |
| [JAVA-DEPS.md](JAVA-DEPS.md) | The Java dependencies: the Kubernetes client, logging, the class path of applications. |
