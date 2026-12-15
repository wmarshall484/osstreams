# OSStreams modernization: handoff

This file lets another engineer or agent pick up the modernization work: where each
branch of this fork stands, how changes are gated, and how to build in the
environment used so far. State as of 2026-12-15 05:00 UTC.

## Where things are

- **`modernization`** is the integration branch. Every workstream merges into it
  only when CI is green, and changes that touch the runtime also need the
  benchmark gate (below). Every workstream branch so far is merged into it. Pull request #1
  (`modernization` → `main`) was opened by the repository owner; leave it to them.
- **Documentation lives in this directory** (`docs/modernization/`):
  - `README.md`: roadmap (phases 0–3), decisions, status table.
  - `BUILDING.md`: how to build.
  - `BASELINE.md`: the legacy reference build and its numbers.
  - `PORT.md`, `JAVA17.md`, `JAVA-DEPS.md`: the toolchain and dependency ports and their follow-ups.
  - `BENCHMARKS.md`: harness, gate rules, results.
  - `KUBERNETES.md`: Helm chart, runtime image, kind end-to-end tests, parallel region widths and autoscaling.
  - `SANITIZERS.md`: sanitizer builds and CI, the bugs they found.
  - `PYTHON.md`: Python applications (streamsx.topology).
  - `FUZZING.md`, `HARDENING.md`: fuzzing harnesses and findings; hardening levels and their cost.
  - `THREADING.md`: how threaded ports and the dynamic threading model schedule work, lock their queues and wait.
  - `API-CHANGES.md`: user-visible C++ API changes (`std::unique_ptr` instead of `std::auto_ptr`).

  Read [README.md](README.md) first.
- **Guiding rule:** performance is the project's moat. No change may knowingly slow
  the runtime hot path.

## What is done (merged into `modernization`)

| Branch | Content |
|---|---|
| `mod/build-tooling` | Docker build wrapper (non-interactive), GitHub Actions `build` workflow, docs |
| `mod/toolchain` | C++ compiler and runtime on Ubuntu 24.04, gcc 13, C++17, Boost 1.83, `-Werror`; same test results as the legacy build; +18% to +51% throughput on every benchmark |
| `mod/java17` | Maven reactor on OpenJDK 17 (`--release 17`), same test totals |
| `mod/benchmarks` | 10 SPL benchmark applications, `benchmarks/run.sh`, `compare.py`, regression gate |
| `mod/java-deps` | fabric8 7.9, RBAC/apiextensions v1, reload4j; no critical or high advisories left |
| `mod/ndebug` | Runtime built with `-DNDEBUG`: no gain, not adopted; its build fixes were kept |
| `mod/k8s` | Helm chart `deploy/helm/osstreams`, non-root runtime image, kind e2e workflow (passes on Kubernetes 1.29 and 1.37) |
| `mod/python` | streamsx.topology Python applications on OSStreams (`contrib/streamsx.topology`), standalone and on kind; see [PYTHON.md](PYTHON.md). It found that `spl-make-resource` could not build any toolkit's message set; fixed by `mod/spl-resource`. |
| `mod/sanitizers` | ASan+UBSan and TSan builds (`SANITIZE=` make/CMake option) and the `sanitizers` workflow (41 runtime tests under each; `expression-evaluator-test` excluded). Fixed what they found: the filter-expression parser's bit-not stack (heap overflow), (de)serialization of empty and unaligned lists, `reverse()` of an empty list, windows bound to a null operator reference, `memcpy`/`memcmp` of empty buffers. See [SANITIZERS.md](SANITIZERS.md). |
| `mod/cxx-modernize` | `std::auto_ptr` → `std::unique_ptr` (public API change, see [API-CHANGES.md](API-CHANGES.md)), Boost smart pointers/bind/atomic → `std`. Tests, generated code and hash values unchanged; its benchmark gap was code layout (see [BENCHMARKS.md](BENCHMARKS.md#result-auto_ptrboost-migration-and-code-layout)). |
| `mod/java-followups` | commons-lang 2.4 → commons-lang3 3.20 / commons-text 1.15; the operator runtime's `log4j.properties` packaged and PE log4j appenders that reload4j can create; 11 unused Eclipse platform jars removed (EMF stays); `sc` no longer fails with CDISP0118E on annotated Java primitive operators (JAXB class loader). OSV: no advisories. See [JAVA-DEPS.md](JAVA-DEPS.md). |
| `mod/fuzzing` | libFuzzer harnesses (filter and subscription expressions, tuple deserialization, SPL front end) in a small clang fuzz image; corpora with every crash input replayed under ctest in the gcc build and under ASan+UBSan. Fixed a stack overflow in decNumber++ text input, an out-of-bounds write and unchecked sizes reading bounded types from untrusted bytes, undefined filter arithmetic, and more; see [FUZZING.md](FUZZING.md). The `fuzz` workflow can only be dispatched or scheduled from the default branch (`main`), which stays upstream: the corpora replay in `build` and `sanitizers` instead. |
| `mod/hardening` | Hardening levels (`HARDENING=OFF|ON|FULL`, runtime and sc-compiled applications). `ON`, the default, is free per tuple (cachegrind): fortify, PIE, full RELRO, NX stack. `FULL` adds stack protector, stack-clash protection and CET at ~7.5% instructions per tuple on the fused path, so it is opt-in. Fixed `strerror_r`, `snprintf` overruns, unchecked syscalls. See [HARDENING.md](HARDENING.md). |
| `mod/hardening-full` | The cold paths that gave the runtime's per-tuple functions a stack protector (event-time submit, threaded port submits and queue waits, a trace in the metric updates) moved out of line (`APPTRC_AT` keeps the trace's place): no canary left on the runtime's per-tuple path, and the default level 4-16% fewer instructions per tuple (fused +4-6%, threaded +10-12% wall clock). `FULL` still costs 3-8% (mostly CET), so `ON` stays the default. See [HARDENING.md](HARDENING.md). |
| `mod/dynamic-wakeup` | Idle scheduler threads of the dynamic threading model are woken by new work: they keep their short sleeps (1 ns to 100 us, which batch work in busy pipelines), and from the 1 ms step on wait on an idle list that every push checks (one load and a branch; no fence: the queue's producer lock orders push and check). The first tuple after an idle gap takes 30-90 us instead of 2.5-47 ms (median, 90th percentile; up to 90 ms before). Threaded ports no longer lose a wakeup when the producer sees the one item the consumer is still processing (up to ~900 stalls of ~50 us per run before). New end-to-end test `make threading-test` (in CI). Waking at every push, or polling, slowed `threaded_dynamic` by 25-50% and was dropped; its bimodality does not come from the sleeps. A push that calls a port directly (elasticity's queues off, as every elastic PE starts) wakes no one: the first version did, 84% slower there (found in review). Gates: fused benchmarks within noise with aligned builds (5-9% in the first gate was placement), `threaded_dynamic` within its scatter with the final build (+25-32% with the first one was placement). The benchmark suite had no elastic benchmark then; `threaded_elastic` (`mod/bench-elastic`) now catches this. See [THREADING.md](THREADING.md) and [BENCHMARKS.md](BENCHMARKS.md#result-waking-the-dynamic-models-idle-threads). |
| `mod/build-opts` | Build options for speed (CMake, [BUILDING.md](BUILDING.md#build-options-for-speed)): `TLS_MODEL=initial-exec`, the new default, reads the runtime's thread-local variables without `__tls_get_addr` (the operator tracker made ~30 such calls per tuple): 11-33% fewer instructions per tuple, fused benchmarks +19% to +97%, `windowed_aggregate` +26-32%. PGO as an opt-in build (`tools/pgo/build.sh`, +5-14% on every benchmark). `-fno-semantic-interposition`, 64-byte alignment and LTO measured, not adopted; the same for applications. `tools/check-build-options` in CI. See [BENCHMARKS.md](BENCHMARKS.md#result-build-options-semantic-interposition-alignment-lto-pgo). |
| `mod/controller-restart` | Jobs survive controller restarts: a job found `Submitting` is resumed (its generation's model built again, existing resources kept, missing ones created, extra ones deleted) instead of deleted and lost; a running job keeps its PEs and pods; the pod state machine learns jobs found at start (the cause of the NullPointerException; PEs relaunched after a restart never got a pod). AADLs are written with fixed namespace prefixes in a fixed order, so a PE's content ID is the same in every JVM. `ControllerRestartTest` (11), kind e2e `tests/e2e/restart.sh`. See [KUBERNETES.md](KUBERNETES.md#controller-restarts). |
| `mod/clang-format` | `make format` with clang-format 18 and `.clang-format` `Standard: c++17`; CI fails when `make format` would change a file; `.git-blame-ignore-revs` lists the formatting commits. Keep C++ edits formatted (`make format`). |
| `mod/oci-bundles` | `spec.bundle.url: oci://...`: the controller pulls the bundle from an OCI registry (anonymous or `dockerconfigjson` secret, digest-checked, HTTPS unless allow-listed) into the bundle repository; 55 unit tests on a fake registry; e2e-kind scenario with a local registry. See [KUBERNETES.md](KUBERNETES.md). |
| `mod/pr-scaling` | Width changes of parallel regions on Kubernetes applied one job generation at a time (fixes the job state machine dying on concurrent changes), widths below 1 and width changes of consistent-region jobs refused; `ParallelRegion` status and scale subresources, so `kubectl scale`, HPA and KEDA drive the width; kind e2e `tests/e2e/parallel.sh`; HPA/KEDA examples. See [KUBERNETES.md](KUBERNETES.md). |
| `mod/runtime-jre` | Runtime image on `openjdk-17-jre-headless`; the PE bootstrap unpacks bundles with `unzip` (falls back to `jar`); the sdk image adds the JDK (`javac` for Java operators, `jar` for bundles). |
| `mod/join-indent` | `Join_cpp.cgt`: braces for the equality-map inserts (a partitioned equality `Join` compiled with 4 `-Wmisleading-indentation` warnings, now none). |
| `mod/hostpool-tags` | Host pool tags are conjunctive, as in Streams (the controller ORed them on one label key, so a node could carry one tag): nodes carry tags as `tags.streams.ibm.com/<tag>` labels (or, as before, `streams.ibm.com/hostpool=<tag>`), the PE's node affinity asks for every tag, tags that cannot be label names are refused at submission. Placement section in [KUBERNETES.md](KUBERNETES.md#placement-operators-pes-pods-and-nodes); kind e2e `tests/e2e/placement.sh`. |
| `mod/spl-resource` | `spl-make-resource` finds the XLIFF converter (`icu4j-tools` jar, right class name), the ICU tools on the `PATH` and the XLIFF schemas the install now carries (`ext/etc/xliff`); `make messages-test` (CI) indexes `tests/toolkits/messageset` (English, German) and checks the header, Perl module and ICU bundle. |
| `mod/repo-auth` | The bundle repository wants a password (Redis `requirepass`, from a secret the chart generates and keeps, or `repository.auth.existingSecret`); the controller (`STREAMS_REPOSITORY_PASSWORD`), the PEs (`REDISCLI_AUTH` by `secretKeyRef`) and `kubectl exec ... -c repository -- redis-cli` authenticate. A starting controller waits quietly for the repository of its pod (no more `Jedis connection exception` errors at start). `RedisBundleRepositoryTest` on a fake Redis; kind e2e checks `NOAUTH`, upgrades, leaks. See [KUBERNETES.md](KUBERNETES.md#bundle-repository). |
| `mod/api-auth` | The REST APIs (the controller's, `streams-api:10000`, and the consistent region operators') want `Authorization: Bearer <token>` with every request (401 otherwise, whatever the path; constant-time check in a Jersey filter; no open path, the probes are TCP). Token from a secret the chart generates and keeps, or `api.auth.existingSecret`; the controller and the operators need it to start; PE pods and operator deployments get `STREAMS_API_TOKEN` by `secretKeyRef`, and the PEs (libcurl) send it with every request. `ApiTokenTest`, `ApiAuthenticationTest`; kind e2e checks 401 from a pod, PE connectivity and no refused PE request, width changes through the API (`parallel.sh`, `restart.sh`), upgrade, leaks. See [KUBERNETES.md](KUBERNETES.md#rest-api). |
| `mod/cr-e2e` | Consistent regions work on Kubernetes and have a kind e2e (`tests/e2e/consistent.sh`). A PE stops as a PE on SIGTERM (it stopped as a cancelled job and deleted its checkpoints, so any pod deletion ended the region in `MAXIMUM_RESET_ATTEMPTS_REACHED`); the operator's state machine survives refused notifications and no-op or failed writes; relaunched PEs start without connectivity; jobs with consistent regions need a checkpoint store (refused at submission otherwise); a new controller recreates a missing operator deployment or service; printer columns on `streamscrs`. `ConsistentRegionStateMachineTest`, `ConsistentRegionsTest`. See [KUBERNETES.md](KUBERNETES.md#consistent-regions). |
| `mod/pe-backoff` | A PE whose launches keep failing is launched again with the kubelet's `CrashLoopBackOff` delays instead of at once (one run saw 150 launches in 5 minutes, and a consistent region gave up within seconds): at once after the first failure, then 10 s, doubling up to 5 minutes; a launch that ran 10 minutes resets it. Deleted pods, width changes and new generations are not delayed; a job deleted during the backoff is not launched again. The state is in the PE's spec (`consecutiveFailures`, `relaunchTime`; printer columns), so it survives controller restarts; `BackOff` events. `RelaunchBackoffPolicyTest`, `RelaunchBackoffTest` (12); kind e2e step 6 of `tests/e2e/consistent.sh`. See [KUBERNETES.md](KUBERNETES.md#pes-that-fail). |
| `mod/bench-elastic` | Benchmarks with elasticity on, the default of `@threading(model=dynamic)`: `threaded_elastic` (the `threaded_dynamic` graph with `elastic=true`: every queue off, so the source calls the operators directly and the scheduler threads stay idle; in the default set, gated on throughput and on CPU time per tuple; 13.9 M/s, CV 1.4-1.8% per 10 runs, not bimodal) and `elastic_adapt` (three operators of 2 us per tuple; the adaptation turns their queues on at 10 s, the timed interval runs from about 13 to 26 s; 0.44 M/s, CV 3-4%, not bimodal; `scheduler` set only, 26 s per run). `run.sh --set default\|scheduler\|all`; scheduler changes run `--set scheduler --reps 10`. The gate fails `926876f` (the first `mod/dynamic-wakeup`, which woke a thread for every direct call): `threaded_elastic` -77.8% and CPU per tuple +912%; `modernization` against itself passes (-1.0%, +1.2%). See [BENCHMARKS.md](BENCHMARKS.md#result-elastic-benchmarks). |
| `mod/ckpt-cleanup` | The checkpoints of a deleted job are deleted from its claim, and only those of a deleted job (a PE cannot tell its job's deletion from its pod's, so they stayed forever): when a job gets its ID the controller records its checkpoints (a config map the job does not own); once the job is gone, with no PE or running pod left of it or of another deleted job with its ID, no running job with its ID, and its claim there, it creates a Job (runtime image, restricted pod security, read-only root, no token) that mounts the claim as the PEs do and deletes `/checkpoint/kubernetes/<namespace>/<job ID>` (computed from the namespace and the numeric ID, every part checked), reports it (`CheckpointCleanup`, `CheckpointsDeleted`, `CheckpointCleanupFailed` events, log lines) and deletes the record. The script refuses a symbolic link in the parents (`cd -P`/`pwd -P`) and works from the parent. No finalizer: deletions never wait for a controller; a controller that starts waits for the API server, reads the records and the next job ID before it launches a job, and resumes the cleanups. Job IDs never go back (the next ID is in the config map `streams-job-ids`, written before a job gets it; a job may not have that name), so no job gets the directory of another, also after a failed cleanup or with host path or Redis stores. Records and cleanup Jobs are the controller's only with their labels and the job's UID (no deletion of a config map named like a record). Host path and Redis stores are not cleaned (documented). RBAC: batch jobs create/list, persistentvolumeclaims get. `CheckpointRecordTest` (10, the script run on real symbolic links), `CheckpointCleanupTest` (9); kind e2e step 7 of `tests/e2e/consistent.sh` (job and controller deleted together; the Job completes, the directory is gone from the claim). See [KUBERNETES.md](KUBERNETES.md#consistent-regions). |
| `mod/oci-pe-pull` | Jobs whose bundle comes from an OCI registry are pinned at submission (annotation `streams.ibm.com/bundle`: reference, manifest digest, bundle digest and size; used only if it belongs to the job's `spec.bundle.url`); width changes and resumed submissions load the pinned bundle (repository if it holds that digest and the registry still has it, else the blob by digest from the registry), never the tag again. Every PE pod pulls the bundle in an init container that runs the controller's own image (`streams-k8s-bundle-pull`: the controller's registry client; same rules and settings: HTTPS unless insecure, `controller.registryCA` for private CAs, `controller.registryProxy`, credentials only to the registry and its token service, size and digest checked, size and time logged), so a PE starts without the bundle repository and the controller pod, and all PEs of a job run the bundle it was submitted with even after the tag moved. The `dockerconfigjson` secret is mounted into the init container only; the PE container gets the file and no `REDISCLI_AUTH`. `processingElements.pullBundles: false` turns PE pulls off (repository as before, jobs still pinned). Jobs of an older controller are pinned only with evidence that the bundle is the one their PEs run (its build ID, the SHA-224 of its `bundle.tar`, equals their AADLs'), before their PEs are launched again, retried with a backoff while the registry cannot be asked; else they stay unpinned with a `BundleNotPinned` event (resubmit, or use a digest URL). A pull that fails in the init container counts as a launch that did not run (relaunch backoff). `BundlePinTest`, `BundlePullTest`, `RegistryHttpTest`, `PodSpecBuilderBundleTest`, `BundlePinningTest`, `RelaunchBackoffPolicyTest` (41 tests); kind e2e `tests/e2e/oci-pin.sh` (tag moved, PE relaunches, controller pod replaced with an empty repository, width change) and in `tests/e2e/oci.sh` credential/leak checks and a TLS registry with a private CA. See [KUBERNETES.md](KUBERNETES.md#bundle-sources). |
| `mod/tuple-alloc` | Fewer heap allocations per tuple. Every allocation per tuple of the default set counted with Callgrind and attributed (inventory in [BENCHMARKS.md](BENCHMARKS.md#result-fewer-heap-allocations-per-tuple)); the runtime's own per-tuple code allocates nothing. Facade tuples keep their data in the tuple object (they allocated it in every constructor): 2 allocations per tuple gone in the fused, threaded, latency and TCP benchmarks, `fused_pipeline` 1012 → 666 instructions per tuple, A/B/A `fused_pipeline` +47%, `threaded_port` +68%, `threaded_elastic` +37% (27% less CPU per tuple), `latency_fused` p90 -20%, `windowed_aggregate` +11%. `rstring` and `list` got move operations and generated tuples take string and list attributes by value (additions only; source and binary compatibility in [API-CHANGES.md](API-CHANGES.md#move-operations-tuple-constructors-and-facade-tuple-layout)): `fused_pipeline_strings` 9 → 7 allocations, A/B/A +17-21%; the first gate's -5-6% on two fused benchmarks at the same instruction count was code layout (with aligned builds none is below). Sliding windows with count triggers allocate no node per tuple: `windowed_aggregate` 4 → 1, A/B/A +28%. mimalloc not adopted: preloaded, it aborts every PE (and `sc`) when the JVM starts, because the runtime loads `libjvm.so`/`libawt.so` with `RTLD_DEEPBIND`; measured without that flag, `fused_pipeline_strings` +32%, memory +2-3% (adopted since `mod/deepbind-mimalloc`). New `make tuples-test` (in CI): every standard operator that builds, copies or keeps tuples, typed and facade, output compared with the base's. |
| `mod/inpod-tls` | TLS for the REST APIs (the controller's and the consistent region operators') and the bundle repository, on by default (`tls.enabled`): every client checks that the server's certificate chains to a CA the release trusts and names the host it dials; plain HTTP and plain Redis get no answer. Two certificates: the controller's (`streams-api`, `.<ns>`, `.<ns>.svc`, `.<ns>.svc.<domain>`) and the operators' (`*.<ns>.svc`, `*.<ns>.svc.<domain>`; the PEs now dial the operators as `streams-<job>-consistentregion-api.<ns>.svc`): the chart's own (Helm `genCA` 10 years, kept in `<fullname>-tls-ca`, which no pod mounts; `genSignedCert` 2 years, renewed by a `helm upgrade` within a year of expiry; the CA replaced when it would expire before a new certificate or when its secret is deleted, the previous CA kept in `ca.crt` for `caOverlapDays`), `tls.existingSecret` (+ `tls.operators.existingSecret`, else shared with a warning), or two cert-manager `Certificate`s (secrets `-cm`, so a switch never has two owners). The controller publishes the CAs to trust in the config map `streams-tls-ca-bundle` (retired CAs kept 24 h), which the PE pods mount: no PE pod mounts a secret. A server that gets a certificate of another CA keeps its current one for `tls.caSwitchDelaySeconds` (300 s) so that clients trust the new CA first; each handshake uses one key snapshot. Redis is reloaded by the controller over loopback (any CA); the readiness probe asks Redis over loopback with `--insecure`. The operators run as their own service account (no secrets). Jobs may not name the installation's secrets (by name, the chart's label, Helm release and service account token types): `SubmissionFailed`. Upgrades that turn TLS on or off need no other step: the controller stamps PE pods and operator deployments (`streams.ibm.com/tls`), replaces mismatched operator deployments and launches mismatched PEs again (`TlsRelaunch`, no failure counted); jobs are not submitted again (bundles must still be available: `repository.persistence`). `ClusterTlsTest`, `CaBundleTest`, `ApiTlsTest`, `RepositoryFetchTest`, `PodSpecBuilderTlsTest`, TLS cases of `RedisBundleRepositoryTest`, `ConsistentRegionsTest`, `JobControllerTest`, `ControllerRestartTest` (54 tests); chart checks in `validate.sh` (6 value sets); kind e2e: TLS checks in every scenario (plain refused, another CA and names outside the certificate refused, mounts, no private key leaks) and `tests/e2e/tls.sh` (a consistent-region job through the upgrade from a release without TLS, renewal, CA rotation and TLS off, never resubmitted). See [KUBERNETES.md](KUBERNETES.md#tls). |
| `mod/deepbind-mimalloc` | The JVM (PE, `sc`, `spl-make-toolkit`) and the checkpoint store adapters are loaded without `RTLD_DEEPBIND`: it protected against no symbol of the runtime, its dependencies or the tools (`nm -D` over the 67 objects of a PE's or `sc`'s global scope against the 37 JDK libraries and both adapters: no clash; `LD_DEBUG=bindings` of a PE with Java operators: one of 1393 JDK bindings moves, `frexp` from libm to libc), and only kept the JDK on glibc's `malloc` when the PE preloaded another, which aborted every PE that starts a JVM. The `libawt.so` preload, whose `RTLD_DEEPBIND` was for a foreign `JNI_OnLoad` that the JVM never looks up outside the library, is gone. PEs now run on mimalloc (Ubuntu's `libmimalloc2.0`): `system/impl/bin/streams-allocator` and `STREAMS_ALLOCATOR` (`mimalloc`, `glibc`; unset: mimalloc where installed), preloaded by the standalone launcher and the Kubernetes bootstrap, refused under sanitizers, glibc's under valgrind and debuggers; the runtime and builder images install it; chart value `processingElements.allocator`. Gates: `fused_pipeline_strings` +32% (every run), `threaded_dynamic` +17-21% in both orders (glibc packs the scheduler queues' control words onto cache lines that other threads write: padding every glibc block to a cache line gives the same gain, as do jemalloc and tcmalloc), `elastic_adapt` +2-4%, the others within their scatter; long runs `windowed_aggregate` +3-4% and `fused_pipeline_strings` +25%, 2-5% more resident memory (8-14 MB per PE), and no growth of the resident set where glibc's still grew; `sc` 3-4% faster under it (not preloaded). The `RTLD_DEEPBIND` change alone executes the same instructions per tuple, but moves the hot code by 48 bytes (fused benchmarks 6-10% slower, `tcp_hop` 6% faster unaligned); with aligned builds the fused benchmarks are within 1% and nothing is consistently slower beyond 1.4%. New: `make java-test` (CI: Java primitive operator with AWT, Java functions, `JavaOp`, `sc` under mimalloc, each allocator), ctest `data-store-adapter-test` (file system and Redis checkpoint stores, also under mimalloc; under ASan it found that Redis update batches freed hiredis's `malloc`ed commands with `delete[]`, fixed), kind e2e checks that every PE pod preloads mimalloc; `benchmarks/run.sh --allocator`. See [BENCHMARKS.md](BENCHMARKS.md#result-the-jvm-without-rtld_deepbind-and-mimalloc). |
| `mod/job-tokens` | Each job gets a token of its own for the REST APIs, and its PEs get it instead of the namespace's: the code of an application can act on its own job only. The controller issues the token when the job is submitted (32 random bytes, in a secret `<job>-api-token-<UID prefix>` of type `streams.ibm.com/api-token` that the job owns, so it goes with the job; `secretKeyRef` into the PE pods and, as `STREAMS_JOB_API_TOKEN`, the job's consistent region operator), keeps only its SHA-256 digest, and reads the secrets back before it serves its API at start. A random token per job, not a signed one: the pods need a secret by reference either way, and a signing key would make every job's token, live in the controller, and rotate all at once. Authorization by path (`JobScope` on every resource method, checked after matching on the decoded path parameter): a job's token reaches its own job's connectivity, endpoints, subscriptions and import/export properties and filters, its operator's API but the kill, and the name of any job (the only cross-job read the name service needs); not the instance's state, width changes, other jobs (403); no or a wrong token 401; the operators answer other jobs' tokens with 401 (they know their own only). The chart's token stays the admin's (users, tools, tests). Upgrade: at start the controller gives running jobs a token and launches their PEs again with it (annotation stamp `streams.ibm.com/api-token`, `ApiTokenRelaunch` events, no backoff) and replaces their operators, as for TLS; `api.auth.jobTokens: false` keeps the old behaviour. RBAC: secrets `get`, `create`. No C++ change: the PE still sends `STREAMS_API_TOKEN`. `ApiAuthorizationTest` (the table, every path x own/other/instance/none/wrong, both APIs, path tricks), `JobTokensTest`, restart, upgrade (also during a submission) and lost-secret cases in `ControllerRestartTest`, `operatorReplacedForJobTokens` (16 tests); `validate.sh` value set `nojobtokens`; kind e2e: `importexport.sh` (from each job's PE, 403 for the other job, 200 for its own), `consistent.sh` (the operator refuses the job's kill), `restart.sh` (upgrade to job tokens relaunches the PEs), leak checks of every job token in every scenario. See [KUBERNETES.md](KUBERNETES.md#rest-api). |

Test baselines on the modern toolchain:
- `make platform-test`: 391 Java tests, 0 failed, 2 skipped (375 before the job token tests, 373 before the PE allocator tests, 357 before the TLS review fixes, 319 before the TLS tests, 312 before the build ID evidence tests, 271 before the bundle pinning tests, 128 before the Kubernetes merge, 131 before the OCI bundle tests, 186 before the parallel region tests, 195 before the host pool tag tests, 198 before the controller restart tests, 209 before the bundle repository tests, 218 before the REST API authentication tests, 230 before the consistent region tests, 240 before the relaunch backoff tests, 252 before the checkpoint cleanup tests).
- `make runtime-test`: 49/49 ctest in the builder image, which has `redis-server` and `libmimalloc2.0` (47 before `data-store-adapter-test` and its mimalloc run, 42 before the fuzzing merge added 5 corpus replays); 47 under the sanitizers (no mimalloc run there). An older local builder image without those packages registers 48 and skips the Redis part.
- `make threading-test`: the threading models end to end (`tests/runtime/threading`, three applications; `LOOP=n` repeats them).
- `make tuples-test`: tuple types end to end (`tests/runtime/tuples`): typed and facade tuples through the standard operators, output compared with `expected.txt` (1260 lines).
- `make java-test`: the JVM of `sc`, `spl-make-toolkit` and the PE (`tests/runtime/java`: an annotated Java primitive operator that uses AWT, Java functions, `JavaOp`), typed and facade tuples, each run with glibc's `malloc` and with mimalloc; output compared with `expected.txt` (2021 lines).

## Open branches and the next step for each

| Branch | Head | State | Next step |
|---|---|---|---|
| `mod/eclipse-deps` | `f76a84c` | Old: pins the Eclipse platform bundle ranges for the legacy build. Superseded by the baseline patches. | Nothing. |
| `wip/controller-restart` | `19ee4a0` | A snapshot of the controller restart work in progress, pushed so that it survived the container; superseded by `mod/controller-restart` (merged). | Delete it (this environment's proxy refuses branch deletion). |


## How merges are gated

1. CI green on the branch: workflow `build` (always), plus `sanitizers` and
   `e2e-kind` where relevant.
2. For runtime or code-generation changes: a same-boot **A/B/A** benchmark on an idle
   machine.
   - A is the base install, B the branch, and A2 the base again. A2 measures drift.
   - `benchmarks/run.sh ... --compare <dir>` computes the limit per metric:
     `5% + noise_k * sqrt(cvA² + cvB²)`.
   - Latency benchmarks are gated on p90, not p99, whose tail is too noisy.
   - A "pass" is not enough when B is consistently slower than A and A2 across runs:
     investigate before merging. Example: `mod/cxx-modernize` was held until
     cachegrind and aligned builds showed its gap was code layout.
   - Changes to threaded ports, the dynamic threading model or elasticity also
     run the `scheduler` set (`--set scheduler --reps 10`) A/B/A in both orders:
     `threaded_dynamic` is bimodal, `threaded_elastic` gates the elastic PE's
     direct calls (throughput and CPU time per tuple: its scheduler threads must
     stay idle), `elastic_adapt` the adaptation turning queues on during the run.
   - Fused benchmarks move several percent with any shift of hot runtime code.
     When B executes no more instructions per tuple than A (cachegrind) but is
     slower, rebuild both with `-falign-functions=64 -falign-loops=32`
     (`CMAKE_ARGS='-DALIGN_FUNCTIONS=64 -DALIGN_LOOPS=32'`) and run
     the A/B/A again before concluding. A change to a runtime header that
     inline code uses everywhere (`mod/tuple-alloc`'s `rstring` moves) moves the
     whole runtime: its first gate showed two fused benchmarks 5-6% slower at
     the same instruction count.
   - Start the timed runs only on an idle machine, which the 1-minute load
     average shows late: wait until it has stayed below 0.4 for a minute and no
     Valgrind run or build of your own is running (a `mod/tuple-alloc` gate whose
     first A ran next to Callgrind runs had to be repeated).
   - The heap allocator is part of the gate. PEs run on the image's default:
     mimalloc in the builder image, which has `libmimalloc2.0` since
     `mod/deepbind-mimalloc` (rebuild it locally with `make builder`), glibc's
     where it is missing. An install from before that branch has no
     `streams-allocator` and always runs on glibc's: give the candidate
     `--allocator glibc` against it, or rebuild the base. `results.json`
     records each run's allocator (`allocator`), and `compare.py` warns when
     base and candidate differ. Changes that add or remove allocations per
     tuple, or change what the PE allocates at start (queues, windows, metrics),
     run the default set with both allocators (`--allocator glibc` and the
     default): `threaded_dynamic` moves by 20% with where its queues land.
   - Changes to the code generator templates, the generated tuple classes or the
     SPL value types (`rstring`, `list`, ...) also run `make tuples-test` (in CI)
     and count allocations per tuple with Callgrind (`--separate-callers`, see
     [BENCHMARKS.md](BENCHMARKS.md#result-fewer-heap-allocations-per-tuple)).
3. Merge with `git merge --no-ff` into `modernization`, push, and update the status
   table in `docs/modernization/README.md`.

The A/B/A driver used so far:

```sh
# Env: TAG, A_INST, A_SHA, B_INST, B_SHA; optional BENCH (comma list) or SET (e.g. scheduler),
# REPS (default 5).
IMG=openstreams/streams-builder-modern:7.x86_64
R=benchmarks/results; A=$R/$TAG-A; B=$R/$TAG-B; A2=$R/$TAG-A2
common="--image $IMG --cpus 1-3 --reps ${REPS:-5}"; [ -n "${BENCH:-}" ] && common="$common --bench $BENCH"
[ -n "${SET:-}" ] && common="$common --set $SET"
for x in "A $A_INST $A_SHA $A" "B $B_INST $B_SHA $B" "A2 $A_INST $A_SHA $A2"; do set -- $x
  benchmarks/run.sh $common --streams-install $2 --install-commit $3 --label $TAG-$1 --out $4 --build-only; done
# wait until /proc/loadavg has stayed < 0.4 for a minute, then:
benchmarks/run.sh $common --streams-install $A_INST --install-commit $A_SHA --label $TAG-A  --out $A  --skip-build
benchmarks/run.sh $common --streams-install $B_INST --install-commit $B_SHA --label $TAG-B  --out $B  --skip-build --compare $A
benchmarks/run.sh $common --streams-install $A_INST --install-commit $A_SHA --label $TAG-A2 --out $A2 --skip-build --compare $A
```

Only one benchmark may run at a time, with no builds alongside it. Earlier runs used
a lock file that all agents checked before starting heavy work.

## Building

See [BUILDING.md](BUILDING.md). In short:

- `make platform`: Java, in the builder image.
- `make runtime BUILD_TYPE=Release NPROC=4`: C++ runtime, install tree under `build/install`.
- `make platform-test`, `make runtime-test`.
- `make shell CMD='...'` runs a command in the builder image `openstreams/streams-builder-modern:7.x86_64`. Build it from `docker/images/builder-modern` if it is not local.
- Sanitizers: `make runtime SANITIZE=address,undefined` (or `thread`). See `SANITIZERS.md`.

## Environment notes (the cloud container used so far)

- The machine reboots without warning. After a reboot, start dockerd if it is not
  running; never kill a running one. The local HTTPS proxy port changes on every
  reboot: read it from `$HTTPS_PROXY`.
- Pass the proxy into containers with
  `DOCKER_RUN_ARGS='--network host -e HTTPS_PROXY=... -e JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStore=...'`.
  Java needs a truststore with the proxy's CA.
- Maven Central rate-limits the shared egress IP (HTTP 429), and Maven caches the
  429 body as an artifact. Use the Google Cloud Storage mirror of Central with
  `checksumPolicy=fail`. CI does this with `.github/maven-settings.xml` (on
  `modernization`); locally, pass the same settings with `mvn -s`. Delete corrupt
  `.pom`/`.jar` directories from `~/.m2` if a 429 got cached.
- The GitHub API (`gh`) works only for this fork. Use `git ls-remote` or
  `git clone --depth 1` to look at other repositories.
- Sanitizer runtimes need `sudo sysctl -w vm.mmap_rnd_bits=28` on Ubuntu 24.04
  kernels.
- The legacy toolchain (CentOS 7, gcc 4.8.5, Java 8) is only the baseline reference.
  `BASELINE.md` documents it.

## Conventions

- Work on a `mod/<topic>` branch, push to this fork, never force-push, never open
  pull requests. `main` stays as upstream left it.
- Small commits with clear messages. Keep model names and identifiers out of code,
  comments, docs and commit messages.
- Treat a report as unverified until you check it yourself (CI run, test counts,
  benchmark tables).

## Backlog

- **Phase 0:**
  - `HARDENING=FULL` by default: the runtime's per-tuple functions have no stack protector any more (`mod/hardening-full`), but `FULL` still costs 3-8% instructions per tuple: CET's `endbr64` in every call and IBT PLT stub (2.6-6.3%) and canaries in generated code and the window library (0.4-2.2%). Options: a level with the stack protector but without CET; fewer PLT calls inside `libstreams-spl-runtime.so` (hidden symbols or `-Bsymbolic-functions`, which also helps `ON`); the `PTHREAD_CALL_NORET` error branch out of line (threaded paths). See `HARDENING.md` ("What FULL still costs").
  - Fuzzing, documented and not fixed (see `FUZZING.md`): float64 values next to the maximum print in a form that does not read back; real literals in subscriptions may differ in the last bits after print and reparse; bounded map/set slot invariants unchecked when read from bytes; `blob` sizes truncated to 32 bits in `serialize(VirtualByteBuffer&)`.
  - Function alignment by default: measured (`mod/build-opts`), not adopted. It keeps the fused benchmarks within 1% when the code moves (3.7% without), but gains nothing and costs 4-6% of `.text`; build both sides of an A/B/A with `CMAKE_ARGS='-DALIGN_FUNCTIONS=64 -DALIGN_LOOPS=32'` when layout is in doubt.
  - Remaining Java items in `JAVA17.md` / `JAVA-DEPS.md`: JUnit 4.13, Jersey/HK2, Prometheus operator.
  - REST API (see `KUBERNETES.md`, REST API): each job's PEs have a token of their own (`mod/job-tokens`). Open: rotation without restarting the jobs (accept two tokens for a while: a job's new token without relaunching its PEs, the instance's token without restarting the consistent region operators); a PE still reaches the data plane of any job (no authentication between PEs). `tests/e2e/consistent.sh` covers consistent regions (their API calls carry the job's token), `tests/e2e/importexport.sh` import/export and the refusals across jobs.
  - TLS (`mod/inpod-tls`, see `KUBERNETES.md`, TLS): the REST APIs and the bundle repository use TLS. Open:
    - Data-plane TLS (PE to PE, `TRANS`): the runtime has `transportSecurityType` from Streams, and the controller already generates a self-signed certificate per job for it, but puts its key in the job's config map. It would need the key in a secret mounted by the job's PEs only, a CA the PEs trust (per job, or the release's with the CA key in the controller), the hostname or certificate checks of the PE services, a kind e2e, and the benchmark gate (`tcp_hop`): it is on the per-tuple path.
    - Renewal without the operator's help: the chart's certificates and CA are renewed only by a `helm upgrade` (templates cannot schedule; cert-manager renews by itself). The chart's keys are in Helm's release secrets: production should use cert-manager or existing secrets.
    - Switching between the chart's, cert-manager's and existing certificates changes the CA at once (the old CA stays in the bundle, but PEs may fail calls for a minute or two until they trust the new one); a switch could keep serving the old certificate for the delay, as a rotation does.
    - The controller's role can `get` every secret of the namespace (for the jobs' registry and GitHub credentials), the CA's included: a role limited to the jobs' secrets would need their names in advance. Jobs cannot name the installation's secrets (refused at submission), but a job's code can still read whatever its own secrets hold.
    - An upgrade that turns TLS on or off launches every running PE again (regions reset to their last checkpoint); a transition mode serving both would avoid it at the price of the token in clear meanwhile.
  - Consistent regions (see `KUBERNETES.md`, Consistent regions, Limitations): the controller deletes the checkpoints of a deleted job on a claim (`mod/ckpt-cleanup`), not those in a host path (on the nodes the PEs ran on) or in the Redis store (it would need the servers' passwords from the job's restricted properties; untested as a store, too); a failed cleanup is reported, not tried again (job IDs never go back, so no new job reads what is left); two small windows are documented (a job deleted between getting its ID and its record while no controller runs; a pod the controller has not seen yet). No test of the Redis checkpoint store or of non-blocking checkpoints; the PEs do nothing on `resetFailed`; `ProcessingElement::isJobCancelling()` is always false on Kubernetes.
- **Phase 1:**
  - Publish the builder and runtime images (outward-facing: needs the owner).
  - Bundles: the controller pulls them from OCI registries, pins each job to a digest, and the PEs pull that digest in an init container (merged, see `KUBERNETES.md`). Next: identity tokens and credential helpers, proxy credentials, CAs per registry (`controller.registryCA` is one bundle for all), the chart's NOTES.txt.
  - OpenTelemetry.
  - Autoscaling of parallel regions: merged (scale subresource, e2e). Still open: an end-to-end run with Prometheus and an autoscaler on metrics, width changes of jobs with consistent regions (refused for now), keeping the bundle for width changes when the repository restarts; region-level metrics in the PE exporter.
  - The Go controller to replace the Java controller (about 27k lines, 210 files in `com.ibm.streams.controller`).
- **Phase 2:**
  - Replace the Perl code generator.
  - A graph IR shared by the front ends.
  - A Python API on that IR.
  - An SPL language server.
- **Phase 3:**
  - LTO/PGO: measured (`mod/build-opts`). LTO executes more instructions per tuple and is not adopted; PGO is an opt-in build (`tools/pgo/build.sh`). Open: PGO for release images (the profiles must be regenerated whenever the runtime changes; a CI job could train and build), LTO together with `-fno-semantic-interposition` (not measured together).
  - The dynamic threading model (`mod/dynamic-wakeup`, [THREADING.md](THREADING.md)): idle threads are now woken by new work, but `threaded_dynamic` is still bimodal (CV 15-20%): in slow runs every thread, the source included, spends more CPU per tuple, so the cause is probably cache traffic or placement, not sleeping. Each tuple is copied into three queues; a queue's head and tail share a cache line (`CircularQueue`), as do its producer and consumer lock flags (`SPSCEnforcer`); the producer writes the tail and its lock flag for every tuple, the consumer the head. Padding them apart, and running a port's downstream operators on the same thread when its queue is empty, are the obvious experiments. `mod/deepbind-mimalloc` found that `threaded_dynamic` runs 16-20% faster with every allocator that keeps small blocks apart (mimalloc, jemalloc, tcmalloc, and glibc's own with every block padded to a cache line by a preloaded shim), so the false sharing is real and comes from where `malloc` puts these objects. Threaded ports still back off with timeouts as a backstop (THREADING.md).
  - Thread elasticity sets the maximum to the PE's CPUs and does not count its other busy threads: in `elastic_adapt` (3 CPUs, a source thread that is always busy) it tried a third scheduler thread at 60 s, which cost 35% for the 40 s until it went back to two ([BENCHMARKS.md](BENCHMARKS.md#result-elastic-benchmarks)). Counting busy source and threaded-port threads against the maximum would avoid the trial; measure with a longer `elastic_adapt` run.
  - Allocations per tuple (`mod/tuple-alloc` removed those of facade tuples, string concatenations into tuples and window trigger counts; see [BENCHMARKS.md](BENCHMARKS.md#what-was-not-changed-and-why)): list literals grow one element at a time and are copied into the tuple (`list<T>().add(a).add(b)`; 4 of the 7 allocations left in `fused_pipeline_strings`; reserving and moving needs a new `list` member or braced lists in generated code); windows keep a heap copy of every tuple (1 per tuple in `windowed_aggregate`); generated tuples, `map`, `set`, `ustring` and `blob` have no move operations; operators that copy input attributes into output tuples copy strings and lists (needed: the input is shared).
  - Heap allocator (`mod/deepbind-mimalloc`: PEs on mimalloc by default). Open: `threaded_dynamic`'s gain with every allocator but glibc's is false sharing of what the PE allocates at start; padding the queue's head and tail and the `SPSCEnforcer` lock flags apart (the dynamic threading item below) would give glibc the same and take the placement lottery out of the benchmark. `sc` and `spl-make-toolkit` are not preloaded (3-4% faster compiles under mimalloc; a wrapper around the `bin/sc` binary, or a re-exec, would give it). The object storage checkpoint adapter (AWS SDK) has no test. mimalloc runs with its default options (eager commit, purge delay); `LD_PRELOAD` is inherited by programs a PE starts; a `standalone.exe` started by hand, or one with file capabilities (secure execution ignores `LD_PRELOAD` paths), runs on glibc's.
  - Zero-copy tuples.
  - io_uring and shared-memory transport.
