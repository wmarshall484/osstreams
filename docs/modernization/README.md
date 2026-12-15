# OSStreams modernization

OSStreams is the open-source release of IBM Streams 6: the SPL language and its
compiler to C++, the C++ runtime, the Java operator API and a Kubernetes
controller. Development stopped in April 2021. This effort brings the code base
onto a current toolchain and then evolves it, without giving up what makes it
fast.

**Guiding principle:** keep the compiler/runtime co-design (operator fusion,
generated typed tuples, adaptive threading) and modernize everything around it.
Performance is the project's moat: no change may knowingly slow the runtime hot
path.

How to build today: [BUILDING.md](BUILDING.md). Picking up the work: [HANDOFF.md](HANDOFF.md).
Compiler and linker hardening of the runtime and of generated applications:
[HARDENING.md](HARDENING.md).

## Roadmap

### Phase 0: foundation

Make the code base safe to change.

- **Modern, reproducible build**: a pinned Ubuntu 24.04 toolchain image (gcc 13,
  C++17, Boost 1.83, ICU 74, OpenJDK 17), checksummed third-party sources, CI on
  every push and pull request.
- **Benchmarks as a regression gate**: repeatable throughput and latency
  benchmarks, with the legacy build as the reference; a change that slows the
  hot path does not merge.
- **Sanitizers and fuzzing**: ASan/UBSan/TSan builds in CI, fuzzers for the SPL
  front end and the tuple serialization code.
- **Hardening**: `_FORTIFY_SOURCE`, PIE and full RELRO for the runtime and
  for the applications `sc` compiles, set explicitly and checked in CI; the
  stack protector, stack clash protection and CET as an opt-in level, since
  they cost instructions on the per-tuple path.
- **Mechanical C++ modernization**: `std::auto_ptr` to `std::unique_ptr`, Boost
  threads, smart pointers, `bind` and `function` to their `std` equivalents,
  clang-tidy driven, behavior unchanged.

### Phase 1: Kubernetes-native control plane

- A **Go controller** built on controller-runtime, replacing the Java
  controller and the fabric8 client.
- **OCI bundles** for application bundles instead of storing them in Redis.
- **Helm** charts for installation and upgrades.
- **Autoscaling of parallel regions** driven by runtime metrics.
- **OpenTelemetry** metrics, traces and logs.

### Phase 2: compiler and front ends

- **Replace the Perl code generator** (77 `.pm` modules, 111 `.cgt` templates)
  with a generator inside the compiler.
- A **stable graph IR** between the front ends and code generation.
- A first-class **Python API** that builds the same IR as SPL.
- **Streaming SQL** as another front end.
- **Faster compiles**: incremental and parallel code generation and C++
  compilation.
- A **language server** (LSP) for SPL.

### Phase 3: runtime performance

- **Zero-copy tuples** for variable-length types (strings, lists, maps).
- **Micro-batching and SIMD** in operators and serialization.
- **io_uring and shared-memory transport** between processing elements.
- **NUMA-aware scheduling** of threads and memory.
- **Incremental, RocksDB-backed state** for checkpointing and consistent
  regions.

## Decisions

These are settled; raise problems with them explicitly instead of working
around them.

1. **Modern toolchain base**: Ubuntu 24.04 LTS, distro gcc 13, C++17 first
   (libstdc++ still provides the deprecated `std::auto_ptr` in C++17, so its
   removal is a separate later step), Boost 1.83, ICU 74, OpenJDK 17, Maven from
   the distro or pinned. From apt: Boost, ICU, xerces-c 3.2.4, xsdcxx 4.0.0,
   RocksDB 8.9, tecla 1.6.3, hiredis, curl, OpenSSL 3, protobuf, PAM, LDAP,
   libxslt, libcap, libxml-simple-perl, ninja, clang-format/clang-tidy 18. Built
   from pinned, checksummed sources: XQilla, prometheus-cpp, aws-sdk-cpp (S3
   only), decNumber. ANTLR stays pinned at 3.1.3 (tool jar and C runtime built
   from source) unless that proves impossible, because the grammar and the C
   runtime must match.
2. **The legacy build of pristine `main` is the reference** for test results,
   benchmark numbers and the install tree. The `modernization` branch moves to
   the modern toolchain outright: no compatibility scaffolding to keep
   modernized code building with gcc 4.8.5, Java 8 or Boost 1.55. Until the
   modern port lands, CI on the branch runs the legacy image; CI switches over
   when the port merges.
3. **Performance is the moat**: no change may knowingly slow the runtime hot
   path.
4. **Observable values stay compatible**: `SPL::hash` keeps the values of
   Streams 6 (TR1 hashes for `float`, `double` and strings), and `SPL::map` and
   `SPL::set` keep the TR1 hash table, so hash values, parallel-region
   partitioning, iteration order and the printed form of maps and sets are what
   Streams 6 gives (see [PORT.md](PORT.md#hash-values), `tools/hashcheck`).
   Changing them would re-route tuples between channels and change checkpointed
   and printed data, for no measured gain. A faster hash or table, if
   benchmarks ever show one is worth it, comes as a new opt-in type or option,
   never as a silent change of the existing ones.

## Status

| Workstream | Phase | Status | Scope |
|---|---|---|---|
| Baseline | 0 | done | Legacy build of pristine `main`: 128 Java tests (0 failed, 2 skipped), 42/42 ctest. Pristine `main` needed two build-metadata fixes to build and run; see [BASELINE.md](BASELINE.md). |
| Build tooling & CI | 0 | done | Makefile docker wrapper (non-interactive, root, proxies), GitHub Actions `build` workflow (modern image since the C++ port; the legacy-build workflow is gone), these docs. |
| Benchmarks | 0 | done | Throughput/latency benchmarks and regression gate; see [BENCHMARKS.md](BENCHMARKS.md). Reference numbers need an idle machine. |
| Modern toolchain image | 0 | done | Ubuntu 24.04 builder image `streams-builder-modern:7` with pinned, checksummed third-party sources (`docker/images/builder-modern`); the default `BUILDER_IMAGE` and the CI image. Runtime image `streams-runtime-modern:7` (`docker/images/runtime-modern`). |
| C++ port | 0 | done (merged) | The C++ runtime and compiler build with gcc 13 / C++17 and `-Werror` on the modern image; same test results as the baseline (128 Java tests, 0 failed, 2 skipped; 42/42 ctest), hash values and parallel-region partitioning unchanged; +18% to +51% throughput on every benchmark from the compiler upgrade alone. See [PORT.md](PORT.md) and [BENCHMARKS.md](BENCHMARKS.md). |
| Java 17 port | 0 | done (merged) | Maven reactor builds and tests on OpenJDK 17 (`--release 17`) with the same totals as the Java 8 baseline. See [JAVA17.md](JAVA17.md). |
| Java dependencies | 0 | done | Controller on fabric8 kubernetes-client 7.9 and Kubernetes RBAC/apiextensions v1; dependencies without known critical or high advisories; no deprecated-for-removal API use; see [JAVA-DEPS.md](JAVA-DEPS.md). |
| Kubernetes packaging | 1 | done (merged) | Helm chart `deploy/helm/osstreams` (CRDs, least-privilege RBAC, controller and bundle repository), runtime image `streams-runtime:7` on the Java runtime rather than the JDK (`make runtime-image-build`), kind end-to-end test of an SPL job and CI workflow `e2e-kind`; see [KUBERNETES.md](KUBERNETES.md). |
| Python applications | 2 | done (merged) | IBM `streamsx.topology` (v2.2.0, archived) vendored and trimmed in `contrib/streamsx.topology`, ported to Python 3.12, Java 17 and C++17: Python applications compile to bundles and run standalone and on Kubernetes (`make python-toolkit python-test`, `tests/e2e/python.sh`, CI); see [PYTHON.md](PYTHON.md). |
| Toolkit message sets | 0 | done (merged) | `spl-make-resource` (run by `spl-make-toolkit` for a toolkit's `<messageSet>`) failed on every toolkit: wrong converter jar and class name, ICU tools looked for in `/usr/local/bin`, XLIFF schemas not installed. Fixed, with a test toolkit in English and German checked in CI (`make messages-test`). |
| Compiler hardening | 0 | done (merged) | Hardening levels for the runtime and for the applications `sc` compiles (until then the build turned Ubuntu's defaults off): `HARDENING=ON`, the default, gives `_FORTIFY_SOURCE=3`, PIE and full RELRO at no per-tuple cost (same instructions per tuple, Cachegrind); `HARDENING=FULL` adds the stack protector, stack clash protection and CET; `OFF` as Streams 6. The cold paths that gave the runtime's per-tuple functions a stack protector (event-time submit, threaded port submits, a trace in the metric updates) are out of line now, which also makes the default level 4-16% cheaper in instructions per tuple; `FULL` still costs 3-8% (CET's `endbr64` in every call and PLT stub, canaries in the code `sc` generates), so it stays opt-in. Checked in CI (`tools/hardening`). `_GLIBCXX_ASSERTIONS` (fails the gate, -8%) and zero-initialized locals (-2.5 to -4.5%) are separate opt-ins. The flags found real bugs: GNU `strerror_r` used as the XSI one, `snprintf` overruns in the signal-safe output. See [HARDENING.md](HARDENING.md) and [BENCHMARKS.md](BENCHMARKS.md#result-hardening-flags). |
| Build options for speed | 3 | done | The runtime's thread-local variables are read without `__tls_get_addr` (`TLS_MODEL=initial-exec`, now the default; the operator tracker made about 30 such calls per tuple): 11-33% fewer instructions per tuple, fused benchmarks +19% to +97%, `windowed_aggregate` +26-32%, `tcp_hop` +8-9%, A/B/A in both orders. PGO is an opt-in build (`tools/pgo/build.sh`): +5-14% on every benchmark, also those it was not trained on. `-fno-semantic-interposition`, 64-byte function alignment and LTO, for the runtime and for applications, were measured and not adopted (the same or more instructions per tuple). Checked in CI (`tools/check-build-options`). See [BUILDING.md](BUILDING.md#build-options-for-speed) and [BENCHMARKS.md](BENCHMARKS.md#result-build-options-semantic-interposition-alignment-lto-pgo). |
| Dynamic threading wakeup | 3 | done (merged) | Idle scheduler threads of the dynamic threading model slept up to 100 ms and were not woken by new work: after an idle gap the first tuples waited 2.5-47 ms (median, 90th percentile; up to 90 ms). Threads now keep their short sleeps (up to 100 us, which batch work) and then wait until a push wakes them (one load and a branch per push, no fence): 30-90 us. Pushes that call a port directly (elasticity) wake no one. A lost wakeup of threaded ports is closed. Gates: no regression (the fused benchmarks' 5-9% in the first gate was placement: byte-identical code, within noise with aligned builds; `threaded_dynamic` within its scatter); idle CPU unchanged. End-to-end test `make threading-test` in CI. See [THREADING.md](THREADING.md) and [BENCHMARKS.md](BENCHMARKS.md#result-waking-the-dynamic-models-idle-threads). |
| Elastic benchmarks | 3 | done (merged) | The benchmark suite ran the dynamic threading model only with elasticity off, so the first version of the wakeup change, which woke an idle thread for every direct call (elasticity's starting state), passed the gates and was caught only in review. `threaded_elastic` (queues off, scheduler threads idle; gated on throughput and CPU time per tuple) and `elastic_adapt` (the adaptation turns queues on during the run) now cover it; `run.sh --set scheduler` runs the threading benchmarks for scheduler changes. The gate fails that version (-78% throughput, +912% CPU per tuple) and passes `modernization` against itself. See [BENCHMARKS.md](BENCHMARKS.md#result-elastic-benchmarks). |
| Code formatting | 0 | done (merged) | C++ sources formatted with clang-format 18 (as C++17), checked in CI; formatting commits in `.git-blame-ignore-revs`. |
| NDEBUG runtime experiment | 0 | done (not adopted) | Building the runtime with `-DNDEBUG` (asserts off, forced inlining of the submit path) gave no measurable gain; the runtime keeps its asserts. The fixes the experiment needed stay; see [BENCHMARKS.md](BENCHMARKS.md#result-runtime-built-with-ndebug-not-adopted). |
| auto_ptr/Boost migration | 0 | done (merged) | `std::auto_ptr` replaced by `std::unique_ptr` (a public API change), Boost smart pointers, atomics and `bind` by `std`; Boost stays where `std` has no equivalent. Tests, generated code and hash values unchanged. The `fused_pipeline_strings` gap of the first gate runs is code layout, not the change; see [BENCHMARKS.md](BENCHMARKS.md#result-auto_ptrboost-migration-and-code-layout) and [API-CHANGES.md](API-CHANGES.md). |
| Sanitizer CI | 0 | done (merged) | ASan+UBSan and TSan builds of the runtime and its tests (`SANITIZE=`), run by the `sanitizers` workflow on every push and weekly; the memory errors they found are fixed (filter-expression parser, list serialization, empty `reverse()`, windows without an operator, empty buffers). See [SANITIZERS.md](SANITIZERS.md). |
| Fuzzing | 0 | done (merged) | libFuzzer harnesses for filter and subscription expressions, tuple deserialization and the SPL front end; their corpora replay under ctest in every build and under the sanitizers. They found and we fixed memory errors in decimal text input and in reading bounded types from untrusted bytes, undefined arithmetic in filters, and compiler asserts; see [FUZZING.md](FUZZING.md). |
| Java follow-ups | 0 | done (merged) | commons-lang3/commons-text instead of commons-lang 2.4, the operator runtime's `log4j.properties` packaged (Java operators' log and trace reach the SPL log and trace), unused Eclipse platform jars removed, `sc` fixed for annotated Java primitive operators; no known advisories in the dependencies (OSV). See [JAVA-DEPS.md](JAVA-DEPS.md). |
| OCI bundles | 1 | done (merged) | A job can name its bundle by an OCI reference (`spec.bundle.url: oci://registry/repo:tag` or `@sha256:...`, pushed with `oras push ... app.sab:application/vnd.osstreams.sab.v1+zip`): the controller pulls it with the distribution API (JDK HTTP client; anonymous, Basic or Bearer token authentication with a `kubernetes.io/dockerconfigjson` secret; digests checked; `pullPolicy` as for images; plain HTTP only for `controller.insecureRegistries`) into the bundle repository, which the PEs still read unchanged. 55 unit tests on a fake registry, kind end-to-end test with two local registries (`tests/e2e/oci.sh`); see [KUBERNETES.md](KUBERNETES.md#bundle-sources). |
| Autoscaling of parallel regions | 1 | done (merged) | The width of a parallel region changes while its job runs through its `ParallelRegion` resource: `kubectl scale`, the HorizontalPodAutoscaler and KEDA drive it (CRD `scale` and `status` subresources; `status.width`, and `status.selector` selects the pods of the region's channels). Width changes are applied one job generation at a time: before, a width asked for during a submission was applied at once, and two in a row killed the job state machine, leaving every job `Submitting`. Jobs with consistent regions refuse width changes. Kind end-to-end test (`tests/e2e/parallel.sh`: widths 2, 3, 1, 4 and 2, by `kubectl scale`, a patch and an HPA; PE pods and the tuples of every channel follow), HPA (prometheus-adapter) and KEDA examples; see [KUBERNETES.md](KUBERNETES.md#parallel-regions-width-and-autoscaling). |
| Placement in tagged host pools | 1 | done (merged) | A host pool's tags are conjunctive, as in Streams; the controller ORed them and gave a node one tag at most. Nodes now carry tags as `tags.streams.ibm.com/<tag>` labels (the old `streams.ibm.com/hostpool=<tag>` still counts), PEs of a tagged pool get a node affinity that asks for every tag, and tags that cannot be label names fail the submission. Kind end-to-end test (`tests/e2e/placement.sh`); see [KUBERNETES.md](KUBERNETES.md#placement-operators-pes-pods-and-nodes). |
| Controller restarts | 1 | done (merged) | A restart of the controller lost a job being submitted (deleted, never recreated) and broke running ones (the pod state machine's NullPointerException: PEs launched again got no pod, width changes stalled). The controller now resumes every job it finds once its first lists are in, keeps running PEs and pods, and writes AADLs byte-identical across JVMs. Unit tests restart the controller in every phase; kind end-to-end test `tests/e2e/restart.sh`. See [KUBERNETES.md](KUBERNETES.md#controller-restarts). |
| Bundle repository authentication | 1 | done (merged) | Anything that could reach `streams-api:6379` could replace a bundle, and so run code in the PEs. The repository (Redis in the controller pod) now wants a password (`requirepass`) from a secret that the chart generates on install and keeps on upgrade, or `repository.auth.existingSecret`: the controller authenticates (`STREAMS_REPOSITORY_PASSWORD`), PE pods get `REDISCLI_AUTH` through a `secretKeyRef` (no new RBAC), and `kubectl exec ... -c repository -- redis-cli` works as before. The password is in no command line, pod spec, Streams resource, event or log. A controller that starts waits quietly for the repository of its pod before it loads bundles (no more `Jedis connection exception` errors). Unit tests on a fake Redis; the kind tests check `NOAUTH` from another pod, the password kept by `helm upgrade`, no leak, and no connection error in the controller logs. See [KUBERNETES.md](KUBERNETES.md#bundle-repository). |
| REST API authentication | 1 | done (merged) | Anything that could reach `streams-api:10000` could use the controller's REST API (change a parallel region's width, register endpoints, change import/export subscriptions), and the consistent region operators' API (even make them exit). Both now refuse every request without `Authorization: Bearer <token>` (401, `WWW-Authenticate: Bearer`), whatever the path, in a Jersey filter that compares SHA-256 digests in constant time. The token comes from a secret that the chart generates on install and keeps on upgrade, or `api.auth.existingSecret`; the controller and the operators do not start without it. PE pods and operator deployments get `STREAMS_API_TOKEN` through a `secretKeyRef` (no new RBAC); the PEs (libcurl: `K8SRestClient`, the subscription and consistent region threads, the name service) send it with every request, and keep it: application code in a PE can read it. Users call the API with `kubectl port-forward` and curl, the token from the secret. The token is in no pod spec, resource, event or log. Unit tests (401 without or with a wrong token, 200 with it, both APIs); the kind tests check 401 from a pod of the namespace, full connectivity of the PEs and no refused PE request, width changes through the API with and without the token (also across a controller restart), the token kept by `helm upgrade`, no leak. See [KUBERNETES.md](KUBERNETES.md#rest-api). |
| Consistent regions on Kubernetes | 1 | done (merged) | Deleting any PE pod of a consistent region broke the region for good: on SIGTERM the PE stopped as a cancelled job and deleted its operators' checkpoints, so the relaunched PE could not reset, until `MAXIMUM_RESET_ATTEMPTS_REACHED`. A termination signal now stops the PE, never the job. The consistent region operator survives notifications it refuses and writes that change nothing or fail (each froze every region of the job); a relaunched PE has no connectivity until it reports it; a job with consistent regions and no checkpoint store is refused at submission (`STREAMS_CHECKPOINT_PATH` now applies); a new controller creates a missing operator deployment or service; `kubectl get streamscrs` shows state, last completed checkpoint and reset attempts. Kind end-to-end test (`tests/e2e/consistent.sh`): periodic and operator-driven regions with a checkpoint claim, the operator API's token, PE kills, a controller restart and an operator kill, each checked for gaps and for tuples consistent with the region's state. See [KUBERNETES.md](KUBERNETES.md#consistent-regions). |
| PE relaunch backoff | 1 | done (merged) | A PE that could not start (bundle gone, unreadable checkpoint, crash at start) was launched again at once, forever: 150 launches in 5 minutes in one run, each a reset attempt of its consistent region, which gave up within seconds. The controller now launches it again with the kubelet's `CrashLoopBackOff` delays: at once after the first failure, then 10 s, doubling up to 5 minutes, reset by a launch that ran 10 minutes; deleted pods, width changes and new generations are not delayed, and a job deleted during the backoff is not launched again. The state is in the PE (`spec.consecutiveFailures`, `spec.relaunchTime`, shown by `kubectl get streamspes`), so a new controller goes on with it; each delayed launch is a `BackOff` event. Unit tests in the mock environment (growing delays, reset, deletions, restarts, width change); kind end-to-end test (`tests/e2e/consistent.sh`, a PE without its bundle). See [KUBERNETES.md](KUBERNETES.md#pes-that-fail). |
| Checkpoint cleanup | 1 | done (merged) | The checkpoints of a deleted job stayed in its store forever: a PE cannot tell its job's deletion from its pod's (both a SIGTERM), and only the PEs reached the store. The controller now records a job's checkpoints when the job gets its ID (a config map), and once the job is deleted and its pods are gone, runs a Job that mounts the claim as the PEs do and deletes `/checkpoint/kubernetes/<namespace>/<job ID>`, a path it computes and checks itself; pod deletions, relaunches and controller restarts keep the checkpoints. No finalizer (a deletion never waits for the controller), and no cleanup is lost to a controller restart: the records outlive the job. Job IDs never go back (kept in a config map), so no job gets the checkpoint directory of another. Events and log lines say what happened; RBAC adds batch jobs create/list and claims get. Host path and Redis stores are not cleaned. Unit tests in the mock environment; kind end-to-end test (`tests/e2e/consistent.sh`, step 7: the job and the controller deleted together, the directory gone from the claim). See [KUBERNETES.md](KUBERNETES.md#consistent-regions). |
| PEs pull registry bundles by digest | 1 | done (merged) | A job's PEs fetched a registry bundle from the bundle repository by name: a PE that restarted after the tag moved (or after another job pulled the same reference) ran another bundle than its siblings, and with the repository empty (a new controller pod without persistence) or the controller pod down, no PE could start. Jobs are now pinned at submission to the manifest and bundle digests (annotation `streams.ibm.com/bundle`, checked against `spec.bundle.url`); width changes and resumed submissions use the pin; every PE pod pulls the pinned blob in an init container that runs the controller's image and registry client (HTTPS unless insecure, the chart's registry CA and proxy, digest and size checked, size and time logged), the registry secret mounted into that container only; cached bundles pin only if the registry still has them. `pullPolicy` now only decides what a new job is pinned to; `processingElements.pullBundles: false` turns PE pulls off. Jobs of an older controller are pinned only with evidence that their PEs run that bundle (build ID), else they run on unpinned with a warning event. Each PE start is a registry pull: use a mirror or pull-through cache for rate-limited registries. Unit tests on the fake registry (HTTP and HTTPS with a private CA) and the mock controller; kind end-to-end tests `tests/e2e/oci.sh` (pins, pulls, no credentials in the PE containers, a TLS registry with a private CA) and `tests/e2e/oci-pin.sh` (tag moved, PE relaunches, empty repository, width change). See [KUBERNETES.md](KUBERNETES.md#bundle-sources). |
| Fewer allocations per tuple | 3 | done (merged) | `malloc`/`free` were the largest per-tuple cost outside the operators (320 of 1012 instructions per tuple in `fused_pipeline`, 1417 of 2878 in `fused_pipeline_strings`). Every allocation per tuple of the benchmarks counted with Callgrind and attributed; the runtime's own per-tuple code allocates nothing. Facade tuples keep their data in the tuple object (fused, threaded, latency and TCP benchmarks: 2 allocations per tuple to 0; `fused_pipeline` +47%, `threaded_port` +68%, `threaded_elastic` +37%); `rstring` and `list` can be moved and generated tuples move string and list arguments in (`fused_pipeline_strings` 9 to 7, +17-21%); sliding windows with count triggers no longer allocate a map node per tuple (`windowed_aggregate` 4 to 1, +28%). Public headers: additions only, source compatible (see [API-CHANGES.md](API-CHANGES.md#move-operations-tuple-constructors-and-facade-tuple-layout)); `make tuples-test` (CI) checks every standard operator's output with typed and facade tuples. mimalloc not adopted: preloaded, it aborts every PE when the JVM starts (the runtime loads it with `RTLD_DEEPBIND`); without that flag it gives `fused_pipeline_strings` +32% for 2-3% more memory, a follow-up. See [BENCHMARKS.md](BENCHMARKS.md#result-fewer-heap-allocations-per-tuple). |
| TLS inside the cluster | 1 | done (merged) | The REST APIs (the controller's and the consistent region operators') carried their bearer token, and the bundle repository its password and the bundles, in clear on the pod network: whoever could sniff it could take them, and with the password replace a bundle and run code in the PEs. Every connection now uses TLS, on by default (`tls.enabled`), and every client checks that the server's certificate chains to a CA the release trusts and names the host it dials (PEs: libcurl, and `streams-k8s-bundle-fetch` instead of `redis-cli`, which does not check names; the controller's Jedis client); plain HTTP and plain Redis get no answer. The controller and the consistent region operators have certificates of their own (the operators also their own service account, without access to secrets), from the chart (a CA kept in a secret that no pod mounts, certificates renewed and the CA rotated by `helm upgrade` with the previous CA trusted meanwhile), existing secrets, or cert-manager; GitOps tools must use the last two. PE pods mount no secret: the controller publishes the CAs to trust in a config map. Servers read renewed certificates without restarting, and serve those of a new CA only after a delay, once every client trusts it, so a CA rotation keeps running PEs and the repository working. Jobs may not name the installation's secrets. Upgrades that turn TLS on or off need no other step: the controller relaunches the running PEs and operators with the new setting; jobs are not submitted again. Unit tests with CAs made at test time (success, another CA, names outside the certificate, plain refused, expired, renewed files, CA switch delay, CA bundle, protected secrets, TLS stamps); chart checks; kind e2e checks in every scenario and `tests/e2e/tls.sh` (a consistent-region job through the upgrade to TLS, renewal, CA rotation and TLS off). PE-to-PE connections stay in clear (backlog). See [KUBERNETES.md](KUBERNETES.md#tls). |
