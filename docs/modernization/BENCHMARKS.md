# Runtime benchmarks

The SPL runtime's speed (operator fusion into direct calls, generated typed and
facade tuples, threaded ports, the dynamic threading model) is the project's main
asset. Every modernization change is gated on these benchmarks not regressing.
They live in `benchmarks/`:

| path | what |
|---|---|
| `benchmarks/spl/` | SPL toolkit with the benchmark applications (`bench::*`) and a header-only native helper (`impl/include/BenchNative.h`) |
| `benchmarks/run.sh` | build + run + summarize, normally inside a container |
| `benchmarks/lib/inner.sh` | the part of the runner that executes next to the Streams install |
| `benchmarks/lib/analyze.py` | turns raw run output into `results.json` and a Markdown table |
| `benchmarks/compare.py` | regression gate: compares two `results.json` files |

## Quick start

```sh
# Official numbers (idle machine only; takes about 10-15 minutes):
benchmarks/run.sh --label baseline --require-idle --cpus 1-3

# Check that the harness works (seconds per benchmark, numbers meaningless):
benchmarks/run.sh --profile smoke --reps 1

# Gate a candidate against a baseline run:
benchmarks/compare.py benchmarks/results/<baseline-dir> benchmarks/results/<candidate-dir>
# or in one go:
benchmarks/run.sh --label candidate --cpus 1-3 --compare benchmarks/results/<baseline-dir>

# Changes to threaded ports, the dynamic threading model or elasticity: the
# scheduler set, 10 runs per install (about 8 minutes per install):
benchmarks/run.sh --set scheduler --reps 10 --cpus 1-3 ...
```

`run.sh --help` lists every option. Python 3 (standard library only) is needed on
the host for the analysis; nothing else outside the container.

## The benchmarks

Every application is compiled with `sc -a` (optimized) and runs in standalone
mode, which fuses the whole graph into one PE. Each one times itself and prints
exactly one JSON line. Throughput benchmarks count *source* tuples per second
(a Filter that drops tuples does not distort the number); latency benchmarks
report percentiles in nanoseconds.

| name | graph | exercises | why it matters |
|---|---|---|---|
| `fused_pipeline` | Custom source -> Functor -> Filter -> Custom sink, one thread, `SmallT` (int64, int64, float64, int32), built with `-k` | per-tuple cost of fused submit/process calls with facade tuples | the core fused hot path: port dispatch, operator call overhead, facade tuple construction and copy |
| `fused_pipeline_nofacade` | same source, built without `-k` | same path with regular generated (typed) tuple classes | the default code generation most applications get |
| `fused_pipeline_strings` | same shape, `StrT` with a 22-char `rstring` and `list<int32>`; the Functor appends to the string | heap allocation, `std::string`/`std::vector` copies, tuple deep copies | sensitive to the standard library and allocator (e.g. copy-on-write strings in the old libstdc++ ABI vs SSO strings in the new one) |
| `threaded_port` | `fused_pipeline` with `config threadedPort: queue(Src, Sys.Wait, 1000)` on the Functor | thread hand-off through the threaded port queue (`SPL::ActiveQueue`), tuple clone into the queue | the standard way to add pipeline parallelism |
| `threaded_dynamic` | `fused_pipeline` under `@threading(model=dynamic, threads=2, elastic=false)` | `SPL::ScheduledQueue` (boost lock-free queues), scheduler threads, per-port locking | the dynamic/adaptive threading model; elastic is off so the thread count is fixed and the result repeatable |
| `threaded_elastic` | `threaded_dynamic` with `elastic=true`, the default; over before the first adaptation (10 s) | the direct-call path of scheduled ports: elasticity starts every queue off, so the source thread calls Functor, Filter and sink through `SPSCEnforcer::push`, and the two scheduler threads have nothing to do | how every elastic PE starts, and stays where queues do not pay off; the scheduler threads must stay idle, so CPU time per tuple is gated too |
| `elastic_adapt` | source -> three `Work` operators (about 2 us of CPU per tuple each) -> sink, `@threading(model=dynamic, threads=2)`, elastic; about 26 s per run | queue elasticity during the run: the adaptation turns the three operators' queues on at 10 s, keeps them at 20 s and tries the sink's queue; the timed interval starts at about 13 s | that adaptation still finds the configuration that pays off, and that scheduler threads run the queued work they are handed; `scheduler` set only (see [Benchmark sets](#benchmark-sets)) |
| `windowed_aggregate` | source -> Aggregate (`sliding, count(16), count(1), partitioned`, `partitionBy` over 4096 keys, `aggregateIncompleteWindows`) -> sink | window library, partition map lookups, per-trigger aggregation over 16 tuples | windowed operators are the most common stateful workload |
| `latency_fused` | paced source (50k tuples/s) -> Functor -> Filter -> sink, fused | end-to-end latency of the direct-call path, p50/p99/p99.9 | latency must not regress even if throughput is unchanged |
| `latency_threaded` | same with a threaded port on the Functor | wake-up latency of the queue consumer thread | cross-thread hand-off latency at moderate load |
| `tcp_hop` | process 1: source -> TCPSink (bin) ; process 2: TCPSource (bin) -> sink, on localhost | serialization, socket I/O, deserialization between two standalone processes | approximates the PE-to-PE network hop, see below |
| `latency_tcp` | `tcp_hop` with a paced source (50k tuples/s) and `flush: 1u` | per-tuple latency over a TCP connection | |

### Method

* **Fixed work.** Each run processes a fixed number of tuples (the `count`
  submission-time value), so two builds do exactly the same work. Counts are in the
  table in `benchmarks/lib/inner.sh`; they target roughly 2-5 s of timed work per
  run on current server hardware. `--profile smoke` divides them by 50 and
  `--scale X` multiplies them.
* **Warm-up.** The sinks ignore the first 10% of the source tuples (by sequence
  number), which covers operator start-up, page faults, window fill and cache
  warm-up. `elastic_adapt` ignores 35%, the first 13 s or so, until the
  adaptation has turned the queues on; its timed interval lasts about 13 s. The
  clock starts at the first tuple past the warm-up and stops at the final
  punctuation, which the runtime sends after the source's last tuple.
* **Clocks.** `CLOCK_MONOTONIC` via a native function (`bench::nowNanos`),
  comparable across threads and across the two processes of the TCP benchmarks.
  The runtime's own `getCPUCounterInNanoSeconds()` was not used: it divides the TSC
  by the `cpu MHz` from `/proc/cpuinfo`, which is wrong on CPUs with frequency
  scaling.
* **Latency.** The paced source busy-waits until each tuple's scheduled send time
  and stamps the tuple with that *intended* time, not the actual time. If the
  pipeline falls behind, the queueing delay is charged to the measurement (no
  coordinated omission). The sink stores every sample in a preallocated list and
  sorts it at the end; percentiles are exact. The source spins, so the latency
  benchmarks use one core fully.
* **CPU time.** Throughput results also report process CPU time per tuple
  (`cpu_ns_per_tuple`, all threads). It shows spinning threads and changes in work
  per tuple that wall-clock throughput hides. It is gated only for
  `threaded_elastic`, whose scheduler threads must stay idle.
* **Threading model.** Every application states `@threading(model = manual)`
  (or `dynamic` for `threaded_dynamic`, `threaded_elastic` and `elastic_adapt`).
  The runtime default is `automatic`, which picks manual or dynamic from the
  number of operators, threads and logical CPUs (`PEImpl::resolveThreadingModel`), so without the annotation the same
  benchmark could exercise different code on different machines.
* **Repetitions.** Benchmarks run round-robin (`rep 1: all benchmarks, rep 2: all
  ...`) so slow drifts such as thermal throttling or background load spread over
  all benchmarks. Default R=5. Every run is a fresh process.
* **Start-up is not measured.** A standalone run starts a JVM (bundle launcher and
  the PE's Java runtime) and takes about 3 s before the first tuple (over 10 s on
  the first run after a reboot, with cold caches); this is outside the timed
  interval.

### Benchmark sets

The last column of the table in `benchmarks/lib/inner.sh` lists the sets a
benchmark belongs to; `run.sh --set NAME` runs one (`--bench` picks benchmarks by
name instead).

| set | benchmarks | one repetition | when |
|---|---|---|---|
| `default` (no `--set`) | all but `elastic_adapt` | about 50 s | every runtime or code generation change |
| `scheduler` | `threaded_port`, `threaded_dynamic`, `threaded_elastic`, `latency_threaded`, `elastic_adapt` | about 50 s | in addition, for changes to threaded ports (`ActiveQueue`), the dynamic threading model (`ScheduledQueue`, `ScheduledPort`) or elasticity (`ElasticPortAdapter`, `ElasticThreadAdapter`): `--reps 10`, A/B/A in both orders |
| `all` | every benchmark | about 75 s | |

(One repetition runs every benchmark of the set once, on this machine; building
the applications takes a few minutes more.) `elastic_adapt` is not in `default`:
the adaptation works on a fixed 10 s period, so a run takes about 26 s on any
machine, which would add half to the default set's time.

### Standalone mode and the network hop

Standalone mode runs the whole application in one PE
(`StandaloneApplicationImpl::createPE` creates a single `SplPE`), and distributed
mode needs the Kubernetes platform, so the PE-to-PE transport (`src/cpp/TRANS`)
cannot be exercised by a standalone benchmark. `tcp_hop` approximates the hop with
`TCPSink` -> `TCPSource` (binary format) between two standalone processes on
localhost; the receiver listens with `reconnectionPolicy: NoRetry`, so it emits
the final punctuation when the sender disconnects. This covers serialization,
the kernel socket path and deserialization, but not TRANS's own framing, buffer
management and threading. `transbench` (`src/cpp/MISC/Tools/Transport`, run by
`benchmarks/trans.sh`) measures TRANS itself: a `TCPSender` and a `TCPReceiver`
in two processes, plain or with the data plane's TLS (see
[Result: data-plane TLS](#result-data-plane-tls)). A two-PE run on Kubernetes
remains a follow-up.

## Running against a given install or image

`run.sh` runs everything in a container (`docker run --rm --init --network host`).
The benchmark sources are mounted read-only and the output directory read-write,
both at their host paths.

* **Prebuilt release image** (default):
  `benchmarks/run.sh` uses `openstreams/streams-runtime:6.x86_64.release` and its
  install at `/usr/local/streams`.
* **An install built from source**, e.g. the legacy baseline: give the install
  directory and an image that has its runtime dependencies (the legacy builder):

  ```sh
  benchmarks/run.sh --image openstreams/streams-builder:6.x86_64 \
      --streams-install /path/to/install --install-commit <sha> --label baseline \
      --require-idle --cpus 1-3
  ```

  The install is mounted read-only at the same path and `STREAMS_INSTALL` is set
  to it.
* **The modern toolchain build:** the same, with the modern builder or runtime
  image and the modern install.
* **Heap allocator:** the PEs run on the install's default, mimalloc where the
  image has `libmimalloc2.0` (the builder image does) and glibc's `malloc`
  where it does not, or for installs from before `streams-allocator`;
  `--allocator glibc|mimalloc` sets `STREAMS_ALLOCATOR` for them. Compare like
  with like; see [Result: the JVM without RTLD_DEEPBIND, and mimalloc](#result-the-jvm-without-rtld_deepbind-and-mimalloc).
* **No container:** `--image none --streams-install DIR` runs `lib/inner.sh`
  directly; the machine needs the install's runtime dependencies, `g++`, `java`
  (`JAVA_HOME` or on `PATH`) and `taskset` if pinning.

Requirements inside the image: bash, coreutils, grep, sed, awk, `timeout`, and
`taskset` for `--cpus`. The CentOS 7 legacy images and Ubuntu images both qualify.

The environment is recorded with every run: harness git commit and dirty flag,
image ID and digest, `STREAMS_INSTALL`, the SHA-256 of
`libstreams-spl-runtime.so` (identifies the runtime build), the install's
`build.json` if present, compiler and Java versions, the `-std` used for the
generated code, the PEs' heap allocator (`allocator`; `compare.py` warns when
base and candidate differ), OS, kernel, CPU model, CPU count, pinning,
frequency governor, and the load average at start and end.

### Known issue: standalone PEs fail to start in the Streams 6 build

`streams.operator.internal-*.jar` does not contain
`com/ibm/streams/operator/internal/schema/tupleTypeModel.xsd` because
`src/java/spl/com.ibm.streams.operator.impl/pom.xml` points its resource at
`${project.basedir}/../../schema/SPL`, which does not exist (the file is
`src/schema/SPL/Core/tupleTypeModel.xsd`). Every standalone PE then exits with
status 1 and no message right after starting the SPL Java runtime. Until that is
fixed, `inner.sh` detects the missing resource and puts the install's own copy of
the XSD on the PE JVM's boot class path (`JAVA_TOOL_OPTIONS=-Xbootclasspath/a:...`).
This only affects JVM start-up, never the measured path; `xsd_shim=yes` in the
metadata records it.

### Fixed: stale code generators after an incremental build

Because the install is mounted read-only, `sc` fails when it finds an operator's
code generator (`*_h.pm`, `*_cpp.pm` in the install's `toolkits/spl`) older than its
template or a template it includes, and tries to regenerate it:
`CDISP9007E ERROR: ... TCPSink_h.pm file cannot be opened for writing`. The build
rule that generates them (`SplMixedModePreprocessor` in `src/cmake/Generators.cmake`)
used to depend only on the template itself, not on the templates it includes
(`# SPL_CGT_INCLUDE:`), so an incremental build after a change to, say,
`adapter/Common/SecureConnectionImpl.cgt` left `TCPSink_cpp.pm` out of date; the
first hardening gate failed on such an install. Since the merge of `mod/cgt-deps`
(`SplTemplateIncludes` in the same file) the generators depend on the templates they
include, recursively, and incremental builds no longer leave stale generators.

## Output

`benchmarks/results/<UTC time>-<label>/` (gitignored) by default:

| file | content |
|---|---|
| `raw.jsonl` | one line per run: the app's JSON plus `rep`, `count`, `warmup`, `wall_s` |
| `results.json` | per benchmark and metric: values, median, min, max, mean, stdev, CV, unit, direction, gated flag; workload; environment |
| `summary.md` | the Markdown table that is also printed |
| `env.host.txt`, `env.inner.txt` | raw environment probes |
| `logs/` | build logs and the full output of every run |
| `build/` | the compiled applications (`--skip-build` reuses them) |

## Comparing and the regression gate

```sh
benchmarks/compare.py [--threshold 5] [--noise-k 1] [--gate p50_ns,...] BASE NEW
```

For each benchmark it compares the medians. A **gated** metric fails when it is
worse by more than

    limit = threshold + noise_k * sqrt(CV_base^2 + CV_new^2)

Gated by default: median throughput (`tuples_per_sec`) of the throughput
benchmarks, also the median CPU time per tuple (`cpu_ns_per_tuple`) of
`threaded_elastic`, whose scheduler threads have no work and must stay idle, and
median p99 latency (`p99_ns`) of the latency benchmarks, except
`latency_fused` and `latency_tcp`, which gate p90 (`p90_ns`); their p99 measures
OS scheduling noise rather than the runtime. `latency_fused`'s direct-call path takes
about 120 ns: across runs of one install its p99 ranged from 659 ns to 67 us (CV 141%),
and two same-boot runs of the same install differed by +348%. `latency_tcp`'s p99
ranged from 308 us to 2.0 ms across same-boot runs of one install, while its p90 stayed
within 21-27 us. The overrides are `GATE_OVERRIDES` in `lib/analyze.py`; p99 is still
reported.

### How merges are gated: A/B/A

The noise band protects against flaky failures but is wide: a real 7% loss on a
benchmark with a 1% CV can pass it. Merges into `modernization` are therefore
measured A/B/A in one boot on an idle machine (A = the current install, B = the
candidate, A2 = A again), with `compare.py` for B against A and for A2 against A. A2
against A shows the actual drift. A candidate whose gated throughput is consistently
below A by clearly more than that drift is treated as a regression even when
`compare.py` passes. The coordinator's script for this is not in the repository; it
is three `run.sh` calls, with `--build-only` first and `--skip-build` after.
`--gate` adds more (`p50_ns`, `p999_ns`, `cpu_ns_per_tuple`, ...). With the
defaults and a CV of 2% on both sides the limit is 5% + 2.8% = 7.8%.

A benchmark that NEW did not select (`run.sh --bench`) is reported as skipped;
one that was selected but crashed, timed out or is missing fails the gate.

Exit status: 0 pass; 1 regression, or a benchmark failed or is missing in NEW
(`--allow-missing` relaxes that); 2 incomparable inputs (different counts, rate,
profile or scale; `--force` overrides). Differences in host, CPU, pinning or
kernel are printed as warnings.

## Reference numbers: legacy baseline

Recorded 2026-12-08 on the legacy toolchain (CentOS 7, gcc 4.8.5, generated code
`-std=gnu++98`) from the baseline install of `main` at `c6287bd` (plus the two
build-metadata fixes described in [BASELINE.md](BASELINE.md)). Default profile, 5 runs
each, pinned to CPUs 1-3 of a 4 vCPU cloud VM (Intel Xeon @ 2.30 GHz), machine otherwise
idle (load average 0.08 at start). Raw results:
[benchmark-results/20261208-baseline-legacy.json](benchmark-results/20261208-baseline-legacy.json).

These numbers are for orientation. A regression check must compare a baseline and a
candidate measured on the same machine in the same boot (see "Noise" below); this JSON is
not a substitute for re-running the baseline next to the candidate.

| benchmark | metric | median | min | max | CV | runs |
|---|---|---:|---:|---:|---:|---:|
| fused_pipeline | throughput * | 7.138 M/s | 5.588 M/s | 7.500 M/s | 11.4% | 5 |
| fused_pipeline | CPU/tuple | 140.4 ns | 133.8 ns | 180.0 ns | 12.6% | 5 |
| fused_pipeline_nofacade | throughput * | 9.885 M/s | 9.587 M/s | 10.025 M/s | 1.9% | 5 |
| fused_pipeline_nofacade | CPU/tuple | 100.6 ns | 100.2 ns | 105.0 ns | 2.0% | 5 |
| fused_pipeline_strings | throughput * | 2.848 M/s | 2.676 M/s | 2.898 M/s | 3.2% | 5 |
| fused_pipeline_strings | CPU/tuple | 351.3 ns | 343.4 ns | 373.9 ns | 3.4% | 5 |
| threaded_port | throughput * | 3.778 M/s | 3.278 M/s | 4.256 M/s | 11.2% | 5 |
| threaded_port | CPU/tuple | 513.6 ns | 399.5 ns | 593.8 ns | 15.9% | 5 |
| threaded_dynamic | throughput * | 1.962 M/s | 1.944 M/s | 2.099 M/s | 3.1% | 5 |
| threaded_dynamic | CPU/tuple | 1325.1 ns | 1220.4 ns | 1342.2 ns | 3.9% | 5 |
| windowed_aggregate | throughput * | 3.637 M/s | 3.446 M/s | 3.815 M/s | 4.3% | 5 |
| windowed_aggregate | CPU/tuple | 276.2 ns | 261.8 ns | 286.6 ns | 4.0% | 5 |
| latency_fused | p50 | 136 ns | 136 ns | 142 ns | 1.9% | 5 |
| latency_fused | p99 * | 11.2 us | 659 ns | 67.2 us | 141.0% | 5 |
| latency_fused | p99.9 | 686.2 us | 18.9 us | 1.50 ms | 98.4% | 5 |
| latency_threaded | p50 | 19.2 us | 16.1 us | 20.1 us | 8.8% | 5 |
| latency_threaded | p99 * | 117.5 us | 47.7 us | 403.1 us | 89.6% | 5 |
| latency_threaded | p99.9 | 1.62 ms | 444.1 us | 2.18 ms | 42.7% | 5 |
| tcp_hop | throughput * | 6.723 M/s | 4.966 M/s | 7.054 M/s | 13.3% | 5 |
| tcp_hop | CPU/tuple | 133.8 ns | 108.7 ns | 139.6 ns | 10.7% | 5 |
| latency_tcp | p50 | 19.6 us | 19.0 us | 20.7 us | 3.4% | 5 |
| latency_tcp | p99 * | 2.56 ms | 1.76 ms | 3.65 ms | 26.6% | 5 |
| latency_tcp | p99.9 | 3.96 ms | 3.89 ms | 32.01 ms | 129.9% | 5 |

`*` = gated by `compare.py` (median throughput, median p99 latency). CV = stdev/mean over
the runs.

Observations worth following up:

- **Fixed-layout ("facade") tuples are slower than regular tuples in a fused pipeline**
  (7.1 M/s vs 9.9 M/s, with the facade run noisier). Facade tuples exist to make
  serialization a single memcpy; in a fused pipeline nothing is serialized, and attribute
  access goes through an extra indirection into a heap buffer. Worth profiling before
  recommending `-k` (prefer facade tuples) for fused-heavy applications.
- **Tail latency is very noisy on this VM** (p99 CV 27-141%). The p99 gate is therefore
  weak here; trustworthy tail-latency comparisons need dedicated, isolated hardware.

## Result: C++ port to the modern toolchain

Same-boot comparison on 2026-12-09: the legacy baseline install (gcc 4.8.5, generated
code `-std=gnu++98`) against the ported install at `c9daf49` (gcc 13.3, generated code
`-std=gnu++17`), both with identical optimization flags (runtime `-O3` without `NDEBUG`,
generated code `-O3 -DNDEBUG`, no hardening flags). Default profile, 5 runs each, pinned
to CPUs 1-3, machine otherwise idle. `compare.py` result: **PASS**. Raw results:
[baseline](benchmark-results/20261209-baseline-legacy.json),
[port](benchmark-results/20261209-port-modern.json).

| benchmark | metric | base median | new median | delta | limit | status |
|---|---|---:|---:|---:|---:|---|
| fused_pipeline | tuples_per_sec * | 5.044 M/s | 7.373 M/s | +46.2% | 15.0% | improved |
| fused_pipeline | cpu_ns_per_tuple | 198.6 ns | 135.6 ns | -31.7% | 15.0% | improved |
| fused_pipeline_nofacade | tuples_per_sec * | 7.453 M/s | 8.769 M/s | +17.7% | 12.5% | improved |
| fused_pipeline_nofacade | cpu_ns_per_tuple | 134.1 ns | 113.8 ns | -15.1% | 12.2% | improved |
| fused_pipeline_strings | tuples_per_sec * | 2.048 M/s | 3.095 M/s | +51.1% | 16.7% | improved |
| fused_pipeline_strings | cpu_ns_per_tuple | 488.7 ns | 318.4 ns | -34.8% | 17.2% | improved |
| threaded_port | tuples_per_sec * | 3.577 M/s | 4.387 M/s | +22.6% | 13.9% | improved |
| threaded_port | cpu_ns_per_tuple | 538.6 ns | 408.5 ns | -24.2% | 18.9% | improved |
| threaded_dynamic | tuples_per_sec * | 1.558 M/s | 1.968 M/s | +26.3% | 18.4% | improved |
| threaded_dynamic | cpu_ns_per_tuple | 1704.4 ns | 1303.5 ns | -23.5% | 20.3% | improved |
| windowed_aggregate | tuples_per_sec * | 2.644 M/s | 3.372 M/s | +27.5% | 17.9% | improved |
| windowed_aggregate | cpu_ns_per_tuple | 380.1 ns | 296.2 ns | -22.1% | 18.3% | improved |
| latency_fused | p50_ns | 226 ns | 188 ns | -16.8% | 29.8% | ok |
| latency_fused | p90_ns | 613 ns | 513 ns | -16.3% | 27.1% | ok |
| latency_fused | p99_ns * | 58.4 us | 114.6 us | +96.4% | 168.3% | ok (within noise) |
| latency_fused | p999_ns | 2.61 ms | 2.38 ms | -9.0% | 113.7% | ok |
| latency_fused | max_ns | 5.76 ms | 4.30 ms | -25.4% | 93.0% | ok |
| latency_fused | mean_ns | 8.8 us | 10.7 us | +20.8% | 114.1% | ok (within noise) |
| latency_threaded | p50_ns | 19.8 us | 20.0 us | +0.8% | 13.6% | ok |
| latency_threaded | p90_ns | 27.8 us | 27.0 us | -2.9% | 9.9% | ok |
| latency_threaded | p99_ns * | 311.9 us | 217.8 us | -30.2% | 122.3% | ok |
| latency_threaded | p999_ns | 2.13 ms | 2.04 ms | -4.4% | 146.9% | ok |
| latency_threaded | max_ns | 5.22 ms | 4.52 ms | -13.3% | 106.9% | ok |
| latency_threaded | mean_ns | 28.3 us | 25.2 us | -10.9% | 74.6% | ok |
| tcp_hop | tuples_per_sec * | 5.169 M/s | 6.093 M/s | +17.9% | 16.3% | improved |
| tcp_hop | cpu_ns_per_tuple | 174.7 ns | 145.9 ns | -16.5% | 13.1% | improved |
| latency_tcp | p50_ns | 22.5 us | 21.5 us | -4.1% | 9.8% | ok |
| latency_tcp | p90_ns | 49.4 us | 41.7 us | -15.5% | 82.1% | ok |
| latency_tcp | p99_ns * | 2.65 ms | 2.54 ms | -3.9% | 34.6% | ok |
| latency_tcp | p999_ns | 4.33 ms | 4.38 ms | +1.1% | 131.2% | ok |
| latency_tcp | max_ns | 7.30 ms | 7.37 ms | +0.9% | 120.0% | ok |
| latency_tcp | mean_ns | 114.1 us | 107.1 us | -6.2% | 64.9% | ok |

Every throughput benchmark improved (+18% to +51%), and no latency metric regressed
beyond its noise band. The gain comes from the newer compiler alone: the port changed no
hot-path code and kept the optimization flags. The legacy baseline measured in this boot
is slower than the reference numbers above from the previous day; the CPU reported a
different clock after a reboot, which is why only same-boot comparisons are meaningful.

## Result: runtime built with NDEBUG (not adopted)

The Release runtime is built `-O3` without `-DNDEBUG`, as in Streams 6, so its
`assert`s stay on, and `ALWAYS_INLINE` (`SPL/Runtime/Operator/Port/Inline.h`), which
forces inlining of the port submit path only under `NDEBUG`, expands to nothing.
The experiment on branch `mod/ndebug` built it with `-O3 -DNDEBUG`.

Same-boot A/B/A on 2026-12-10, measured in this order: A = the modern install at
`c9daf49` (no `NDEBUG`), B = the same sources with `-DNDEBUG` (`44163e8`), A2 = A
again. Each install was built separately, with 5 runs per install, pinned to CPUs
1-3. A2 against A gives the drift between two runs of the same install. Gated
metrics, deltas against A. Raw results:
[A](benchmark-results/20261210-ndebug-ab-modern.json),
[B](benchmark-results/20261210-ndebug-ab-ndebug.json),
[A2](benchmark-results/20261210-ndebug-ab-modern-2.json).

| benchmark | metric | A median | B (NDEBUG) | B delta | A2 delta (drift) |
|---|---|---:|---:|---:|---:|
| fused_pipeline | throughput | 9.476 M/s | 9.237 M/s | -2.5% | -2.4% |
| fused_pipeline_nofacade | throughput | 11.855 M/s | 11.232 M/s | -5.3% | +0.8% |
| fused_pipeline_strings | throughput | 4.396 M/s | 4.219 M/s | -4.0% | -0.1% |
| threaded_port | throughput | 5.528 M/s | 5.120 M/s | -7.4% | +10.7% |
| threaded_dynamic | throughput | 2.212 M/s | 2.514 M/s | +13.6% | -8.1% |
| windowed_aggregate | throughput | 4.591 M/s | 4.741 M/s | +3.3% | +1.8% |
| tcp_hop | throughput | 8.324 M/s | 8.390 M/s | +0.8% | -0.5% |
| latency_fused | p90 | 271 ns | 280 ns | +3.3% | -1.5% |
| latency_threaded | p99 | 61.2 us | 72.6 us | +18.6% | -14.3% |
| latency_tcp | p99 | 1.34 ms | 1.02 ms | -24.5% | -36.7% |

`NDEBUG` bought nothing measurable. The fused pipelines, where the inlined submit
path matters most, were 2.5-5.3% *slower* (within the noise band), and everything else
moved within noise in both directions. GCC 13 already inlines the submit path at `-O3`.
Forcing it with `always_inline` mostly grows the code, and the runtime's asserts are not
on any path hot enough to measure. Since asserts catch real bugs in production, the
runtime keeps them. The branch's two fixes stay, so `-DNDEBUG` still builds cleanly
with `-Werror`:
- `XmlInternal.h` hides SPL's `Assert` macro from Xerces-C.
- The window implementations re-expose `insert(Punctuation const&)`.

`sc -a` still compiles applications with `-O3 -DNDEBUG`, as before. The window templates
are header-only, so a window's checkpoint format (debug builds add markers and hashes)
follows the application's flags, not the runtime's.

The first gate run of this experiment also failed `latency_fused` p99 for A2 against
A (+348%). That metric is noise, which is why `latency_fused` now gates p90 (see above).

## Result: auto_ptr/Boost migration and code layout

`mod/cxx-modernize` replaces `std::auto_ptr` with `std::unique_ptr`, and Boost smart pointers,
`bind` and atomics with `std` (see [API-CHANGES.md](API-CHANGES.md)). It does not change the
C++ that `sc` generates. Its first A/B/A gate still measured it 4-10% slower on three
throughput benchmarks. Only `fused_pipeline_strings` was consistently slower, and that
is caused by code placement, not added work. With both runtimes built so that function
and loop alignment no longer depends on the code before them, its difference is gone.

Same-boot A/B/A runs, pinned to CPUs 1-3, 5 runs per install (7 for the aligned runs).
Throughput medians in M tuples/s; "B vs A, A2" is B against the mean of A and A2. Absolute
numbers differ between boots, because the VM landed on different hosts. The gate and the
aligned runs ran on a 2.30 GHz Xeon, the base runs on a 2.10 GHz one. So the unaligned gap
and its absence with aligned runtimes were both seen on the same kind of host.

| run | A | B | `fused_pipeline_strings` A / B / A2 | B vs A, A2 |
|---|---|---|---|---:|
| gate, 2026-12-10 | `c9daf49` | `77a5fbe` | 4.436 / 4.124 / 4.459 | -7.3% |
| base, 2026-12-10 | `f109b20` | `77a5fbe` | 3.735 / 3.479 / 3.714 | -6.6% |
| base, idle re-run, 2026-12-11 | `f109b20` | `77a5fbe` | 3.688 / 3.528 / 3.972 | -7.9% |
| aligned, 2026-12-12 | `f109b20` aligned | `77a5fbe` aligned | 3.964 / 4.124 / 4.261 | +0.3% |
| aligned, re-run, 2026-12-12 | `f109b20` aligned | `77a5fbe` aligned | 4.322 / 4.275 / 4.326 | -1.1% |

| run | `windowed_aggregate` A / B / A2 | B vs A, A2 | `fused_pipeline_nofacade` A / B / A2 | B vs A, A2 |
|---|---|---:|---|---:|
| gate | 4.727 / 4.277 / 4.827 | -10.5% | 11.912 / 11.440 / 12.122 | -4.8% |
| base | 4.121 / 3.881 / 4.006 | -4.5% | 10.003 / 9.850 / 10.283 | -2.9% |
| base, idle re-run | 4.210 / 4.084 / 4.052 | -1.1% | 10.103 / 10.377 / 10.279 | +1.8% |
| aligned | 3.858 / 3.635 / 4.473 | -12.7% | 10.873 / 10.862 / 10.869 | -0.1% |
| aligned, re-run | 4.507 / 4.441 / 4.591 | -2.4% | not run | |

- `c9daf49` is the install that was current at the gate; `f109b20` is the branch's merge
  base. B is the branch's merge commit `77a5fbe`; nothing in `src/cpp` changed after it.
  The base and aligned installs were built in worktrees whose paths have the same length
  as the branch's, because `__FILE__` strings end up in the code (the gate's A path was
  4 characters shorter).
- "Aligned" runtimes were built with `-falign-functions=64 -falign-loops=32`
  (`CXXFLAGS`/`CFLAGS` set for the first CMake configure of a fresh build directory). That
  grows `libstreams-spl-runtime.so` by 2.2%. Applications were compiled by `sc` as usual.
- `fused_pipeline_strings` is the only benchmark that was clearly slower: in all three
  unaligned runs, by 6.6-7.9%, with B below both A and A2 in every run. With aligned
  runtimes the difference is +0.3% and -1.1%.
- `windowed_aggregate` and `fused_pipeline_nofacade` scatter by about as much as the
  differences. Over the five runs, B against A and A2 ranges from -12.7% to -1.1% for
  `windowed_aggregate` and from -4.8% to +1.8% for `fused_pipeline_nofacade`. CVs reached
  10-27% in the gate and in the first aligned run (activity of other agents on the
  machine). In the two `windowed_aggregate` runs where B's CV is under 3%, B is 4.5% below
  (unaligned; drift -2.8%) and 2.4% below (aligned; drift +1.8%). Cachegrind finds the same
  instructions per tuple (below). That is at the limit of what these runs resolve, and
  not a consistent loss like the one in `fused_pipeline_strings`.

Raw results: unaligned base run [A](benchmark-results/20261210-cxxmod-ab-base.json),
[B](benchmark-results/20261210-cxxmod-ab-branch.json),
[A2](benchmark-results/20261210-cxxmod-ab-base-2.json); aligned re-run
[A](benchmark-results/20261212-cxxmod-aligned-ab-base.json),
[B](benchmark-results/20261212-cxxmod-aligned-ab-branch.json),
[A2](benchmark-results/20261212-cxxmod-aligned-ab-base-2.json).

The VM exposes no hardware performance counters ("no PMU driver"), so the following
evidence comes from Cachegrind. It ran the native PE of each benchmark application under
Valgrind, twice per install with different tuple counts; the difference divided by the
count difference gives per-tuple numbers. The functions of the embedded JVM (JIT, GC) are
excluded: they vary from run to run.

- **Same work.** For all three benchmarks, every function of the runtime, the operators,
  libc and libstdc++ executes the same number of instructions per tuple, with two
  exceptions. `Operator::submit(Tuple&)` goes from 228 to 224 instructions, and
  `Operator::submit(Punctuation const&)` from 33 to 31. The branch drops the null check
  that `boost::shared_ptr::operator->` asserts, because the runtime is built without
  `NDEBUG`. In `fused_pipeline_strings` that is 2862 against 2858 instructions per tuple
  (`memcpy`/`memset` excluded, which the JVM uses too). Apart from that check and block
  order, the runtime's submit path is the same code. The compiled operators are
  byte-identical apart from path strings and the build ID, with one exception:
  `windowed_aggregate`'s Aggregate, whose window code comes from runtime headers. There
  only window construction, destruction, printing, checkpoint/reset and time-based
  eviction code changed. The per-tuple insert and aggregate code is the same.
- **Different placement.** With the cache and branch simulation on, the branch's
  unaligned build has 1.7 more simulated L1 instruction cache misses per tuple in
  `fused_pipeline_strings` (base: 0.0). They all fall in the `process` functions of
  the generated `Src` and `Mapped` operators. It also has 2.1 more simulated branch
  mispredictions per tuple (9.0 against 6.9). The operator code is the same, so this is runtime code that
  now maps to the same cache sets. The L1i set index comes from address bits 6-11, which
  address space randomization does not change, so every run is hit the same way. With
  aligned runtimes the extra instruction cache misses are gone (0.0 per tuple on both
  sides), and the extra mispredictions drop to 0.5 per tuple (6.3 against 5.8).

The NDEBUG experiment above shows the same sensitivity. Removing code made
`fused_pipeline_strings` 4.0% and `fused_pipeline_nofacade` 5.3% slower. Any change that
shifts the runtime's hot code can move these fused benchmarks by several percent either
way. The branch is merged on this evidence. Building the runtime with
`-falign-functions=64` by default would make such comparisons less sensitive to layout;
that is a separate change, to be measured on its own.

## Result: hardening flags

`mod/hardening` first built the runtime, and the applications that `sc` compiles,
with `-D_FORTIFY_SOURCE=3`, `-fstack-protector-strong`, `-fstack-clash-protection`,
`-fcf-protection=full`, PIE and `-z now` (full RELRO), which is now the opt-in level
`HARDENING=FULL`. Until then the build turned these defaults of Ubuntu's GCC off
explicitly. The measurements below led to the levels of [HARDENING.md](HARDENING.md):
the default `ON` keeps `_FORTIFY_SOURCE`, PIE and full RELRO, which cost nothing per
tuple ([below](#default-level-instructions-per-tuple)), and leaves the stack protector,
stack clash protection and CET to `FULL`. Each install's own `sc` compiles the
benchmark applications, so B is a hardened runtime running hardened operators.

Same-boot A/B/A on 2026-12-12, pinned to CPUs 1-3, 5 runs per install: A =
`modernization` at `df1b62a`, B = the branch at `6b94a6f` (the same C++ sources with
hardening on), A2 = A again. Both installs were built from scratch, in worktrees with
paths of the same length. Gated metrics, deltas against A; "B vs A, A2" is B against
the mean of A and A2. Raw results: [A](benchmark-results/20261212-hardening-ab-base.json),
[B](benchmark-results/20261212-hardening-ab-hardened.json),
[A2](benchmark-results/20261212-hardening-ab-base-2.json).

| benchmark | metric | A median | B (hardened) | B delta | A2 delta (drift) | B vs A, A2 | B runs worse than A and A2 |
|---|---|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 8.882 M/s | 9.241 M/s | +4.0% | -0.5% | +4.3% | 0/5 |
| fused_pipeline_nofacade | throughput | 10.940 M/s | 11.517 M/s | +5.3% | -0.7% | +5.6% | 0/5 |
| fused_pipeline_strings | throughput | 4.229 M/s | 4.393 M/s | +3.9% | -0.2% | +4.0% | 0/5 |
| threaded_port | throughput | 5.613 M/s | 5.169 M/s | -7.9% | +14.4% | -14.1% | 3/5 |
| threaded_dynamic | throughput | 2.006 M/s | 1.745 M/s | -13.0% | +5.4% | -15.3% | 4/5 |
| windowed_aggregate | throughput | 4.749 M/s | 4.692 M/s | -1.2% | -3.6% | +0.6% | 0/5 |
| latency_fused | p90 | 243 ns | 260 ns | +7.0% | +6.6% | +3.6% | 3/5 |
| latency_threaded | p99 | 38.2 us | 50.0 us | +31.1% | -4.0% | +33.8% | 3/5 |
| tcp_hop | throughput | 8.248 M/s | 8.023 M/s | -2.7% | -0.6% | -2.4% | 4/5 |
| latency_tcp | p90 | 21.7 us | 23.3 us | +7.6% | -2.4% | +8.9% | 4/5 |

`compare.py` passes B against A (limits 6.8-38.1%). The threaded and TCP benchmarks
scattered (CV 12-22% for the threaded ones), so they were measured again with 10 runs
per install, once A/B/A and once in the reverse order (hardened, base, hardened).
"Hardened vs base" compares the hardened median with the mean of the two base medians
(A/B/A) or the mean of the two hardened medians with the base median (B/A/B); the last
column averages it over the three runs. Raw results: A/B/A
[A](benchmark-results/20261212-hardening-thr-ab-base.json),
[B](benchmark-results/20261212-hardening-thr-ab-hardened.json),
[A2](benchmark-results/20261212-hardening-thr-ab-base-2.json); B/A/B
[hardened](benchmark-results/20261212-hardening-thr-rev-ab-hardened.json),
[base](benchmark-results/20261212-hardening-thr-rev-ab-base.json),
[hardened](benchmark-results/20261212-hardening-thr-rev-ab-hardened-2.json).

| benchmark | metric | A/B/A: base / hardened / base | hardened vs base | B/A/B: hardened / base / hardened | hardened vs base | mean of the 3 runs |
|---|---|---|---:|---|---:|---:|
| threaded_port | throughput | 4.964 / 5.200 / 4.928 M/s | +5.1% | 5.142 / 5.155 / 6.099 M/s | +9.0% | +0.0% |
| threaded_dynamic | throughput | 1.772 / 1.980 / 1.868 M/s | +8.8% | 1.950 / 2.087 / 2.419 M/s | +4.7% | -0.6% |
| latency_threaded | p99 | 40.4 / 36.5 / 36.7 us | -5.4% | 35.1 / 49.1 / 40.4 us | -23.2% | +1.7% |
| tcp_hop | throughput | 8.159 / 8.230 / 8.577 M/s | -1.6% | 8.512 / 8.349 / 8.190 M/s | +0.0% | -1.3% |
| latency_tcp | p90 | 20.8 / 20.2 / 20.2 us | -1.2% | 20.8 / 22.6 / 23.5 us | -1.9% | +1.9% |

- **Threaded benchmarks: no measurable cost.** The losses of the first run turned
  into gains in the second and third. Across all eight runs of the hardened install
  in this boot (including the opt-in gates below), `threaded_dynamic` ranged from 1.71
  to 2.42 M/s and the base install from 1.77 to 2.11 M/s. `latency_threaded` p99 was
  worse for whichever install ran in the middle in two of the three runs.
- **TCP: at most about 2%.** `tcp_hop` was 2.4%, 1.6% and 0.0% slower with hardening,
  well inside the 5% threshold; `latency_tcp` p90 moved within its noise.
- **Fused benchmarks: 4-6% faster as built, up to 4.5% slower with the code layout
  held fixed.** The hardened runtime executes more instructions per tuple, not fewer.
  Cachegrind, run as in the auto_ptr/Boost section (native PE, two tuple counts; the
  JVM's functions, `memcpy` and `memset` excluded), counts 1224 instead of 1139
  instructions per tuple in the runtime and operator functions of `fused_pipeline`
  (+7.4%), and 2951 instead of 2861 in `fused_pipeline_strings` (+3.1%). The added
  instructions are the stack protector's canary check (3 instructions on entry, 3 on
  return) and CET's `endbr64` in the functions every tuple passes through:
  `Operator::submit`, `PortSignal::submit`, `OperatorMetricsImpl::updateReceiveCounters`,
  `OperatorTracker::setCurrentOperator` and `resetCurrentOperator`. No fortified
  (`__*_chk`) function is on the per-tuple path. So the gain is code placement. With
  both runtimes built `-falign-functions=64 -falign-loops=32` (as in the auto_ptr/Boost
  section; same day, 7 runs per install), the cost of the extra instructions shows:

| benchmark | metric | A median (aligned) | B (hardened, aligned) | B delta | A2 delta (drift) | B vs A, A2 | B runs worse than A and A2 |
|---|---|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 9.398 M/s | 9.023 M/s | -4.0% | +1.0% | -4.5% | 7/7 |
| fused_pipeline_nofacade | throughput | 11.527 M/s | 11.386 M/s | -1.2% | +0.8% | -1.6% | 5/7 |
| fused_pipeline_strings | throughput | 4.336 M/s | 4.346 M/s | +0.2% | +1.6% | -0.6% | 3/7 |
| windowed_aggregate | throughput | 4.469 M/s | 4.643 M/s | +3.9% | -0.6% | +4.2% | 1/7 |
| latency_fused | p90 | 231 ns | 213 ns | -7.8% | -2.6% | -6.6% | 1/7 |

  Raw results: [A](benchmark-results/20261212-hardening-aligned-ab-base.json),
  [B](benchmark-results/20261212-hardening-aligned-ab-hardened.json),
  [A2](benchmark-results/20261212-hardening-aligned-ab-base-2.json).
  `fused_pipeline`, the benchmark with the least work per operator, pays about 4.5%,
  in every run; the others pay 0-1.6%. That is below the 5% threshold, and the
  shipped (unaligned) build measures faster than before.

**Verdict: the gate passes, but the stack protector and CET cost up to 4.5%.** As
built, no gated metric is consistently worse by more than the drift. With the layout
held fixed, these flags cost up to 4.5% on `fused_pipeline` and less elsewhere: the
canary checks and `endbr64` instructions in the per-tuple runtime functions. Since
no change may knowingly slow the hot path, they became the opt-in level
`HARDENING=FULL`; the default keeps only the flags without a per-tuple cost (next
section). `updateReceiveCounters` gets its canary and a 648-byte stack frame probably
only because of the trace statement (`APPTRC`, which builds a `std::stringstream`) in
one of its punctuation branches; moving such cold code out of the per-tuple
functions could take the canaries off the hot path and let the stack protector into
the default later. That is a separate, measured change.

### Default level: instructions per tuple

The default level was checked with Cachegrind rather than another A/B/A run: the
question is whether it runs any extra instruction per tuple, and Cachegrind answers
that exactly, without the layout noise. It ran the native PE as in the auto_ptr/Boost
section, with 1 and 2 million tuples; the difference divided by 1 million gives
instructions per tuple; the functions of the embedded JVM, `memcpy` and `memset` are
excluded. OFF is the base install (`modernization` at `df1b62a`), ON and FULL are
`daf56c1` built with the default level and with `HARDENING=FULL`, each with its
own `sc`. Instructions per tuple:

| function | `fused_pipeline` OFF | ON | FULL | `threaded_port` OFF | ON |
|---|---:|---:|---:|---:|---:|
| `Operator::submit(Tuple&, uint32_t)` | 224.0 | 224.0 | 238.0 | 224.0 | 224.0 |
| `Operator::submit(Tuple const&, uint32_t)` | 99.5 | 99.5 | 105.5 | 99.5 | 99.5 |
| `PortSignal::submit` | 140.0 | 140.0 | 157.2 | 121.0 | 121.0 |
| `OperatorMetricsImpl::updateReceiveCounters` | 88.6 | 88.6 | 108.6 | 57.6 | 57.6 |
| `OperatorTracker::setCurrentOperator` | 85.7 | 85.7 | 91.4 | 85.7 | 85.7 |
| `OperatorTracker::resetCurrentOperator` | 62.9 | 62.9 | 68.6 | 62.9 | 62.9 |
| all runtime and operator functions | 1139.2 | 1138.9 | 1224.9 | 1369.6 | 1369.9 |

- **ON runs the same instructions per tuple as OFF.** The totals differ by 0.3, in
  functions the JVM runs too (`CodeCache::reverse_free_ratio`, which the name filter
  lets through, `_int_malloc`, `memcmp`): the method's noise. The six functions above compile to the same code in OFF and
  ON (`objdump`, addresses aside): no canary, no `endbr64`. The fortified (`__*_chk`)
  functions of ON do run, but not per tuple (0.00 per tuple each), and PIE and full
  RELRO do not change the code of a shared library.
- **FULL adds 85.7 instructions per tuple to `fused_pipeline` (+7.5%)**, all in the
  functions every tuple passes through, as in the gate's install above.
- Under Valgrind the threads of `threaded_port` run one at a time, so its numbers
  count the work per tuple, not the cost of contention between the threads.
- Besides the level, ON and OFF also differ by what merged into `modernization`
  after `df1b62a` (fuzzing fixes in deserialization, Java changes); none of it is on
  these paths.

The default level is free on the hot path; it is the default. The stack protector and
CET are opt-in (`HARDENING=FULL`).

### Opt-in flags

`_GLIBCXX_ASSERTIONS` and `-ftrivial-auto-var-init=zero` were measured the same way
against the hardened install above (A and A2 = hardened, now the `FULL` level; B = the
same plus the flag), same boot, 5 runs per install. They are opt-ins at either level. Raw results: `_GLIBCXX_ASSERTIONS`
[A](benchmark-results/20261212-hardening-asrt-ab-hardened.json),
[B](benchmark-results/20261212-hardening-asrt-ab-asrt.json),
[A2](benchmark-results/20261212-hardening-asrt-ab-hardened-2.json);
`-ftrivial-auto-var-init=zero`
[A](benchmark-results/20261212-hardening-zero-ab-hardened.json),
[B](benchmark-results/20261212-hardening-zero-ab-zero.json),
[A2](benchmark-results/20261212-hardening-zero-ab-hardened-2.json). (The metadata of
the hardened side says `ce998d0`, the branch head at the time; the install was built
from `6b94a6f`, and the merge in between changed only Java code. The runtime library
hash is the same in all runs of the hardened install.)

| benchmark | `_GLIBCXX_ASSERTIONS` vs A, A2 | B runs worse than A and A2 | `auto-var-init=zero` vs A, A2 | B runs worse than A and A2 |
|---|---:|---:|---:|---:|
| fused_pipeline | -6.8% | 5/5 | -2.5% | 5/5 |
| fused_pipeline_nofacade | **-8.0%** (limit 5.9%) | 5/5 | -4.2% | 5/5 |
| fused_pipeline_strings | -1.8% | 5/5 | -4.5% | 5/5 |
| threaded_port | -14.5% | 4/5 | -10.4% | 3/5 |
| threaded_dynamic | +1.2% | 1/5 | +13.0% | 0/5 |
| windowed_aggregate | -0.4% | 1/5 | -0.5% | 2/5 |
| latency_fused (p90) | -1.2% | 1/5 | +0.0% | 2/5 |
| latency_threaded (p99) | -15.1% | 0/5 | -29.6% | 1/5 |
| tcp_hop | -0.3% | 1/5 | +4.1% | 0/5 |
| latency_tcp (p90) | +2.2% | 3/5 | +5.3% | 3/5 |

(For latency a positive number is worse.)

- `_GLIBCXX_ASSERTIONS` **fails** the gate: `fused_pipeline_nofacade` 8.2% below A
  (`compare.py`: REGRESSION), `fused_pipeline` 6.7% below, both in every run. The
  assertions add a check to every `std::vector::operator[]` and similar call, and the
  runtime's submit path (`submit_[port]` in `OperatorImpl::submitCommon`) and the
  generated operators make such calls for every tuple; which checks cost the most was
  not measured. It stays opt-in.
- `-ftrivial-auto-var-init=zero` passes `compare.py` but costs 2.5-4.5% on the three
  fused benchmarks, consistently (every run below both A and A2). The project does not
  pay a consistent hot-path cost for a mitigation the other flags do not need; it stays
  opt-in.
- In these runs the hardened install against itself (A2 against A) drifted by -15% on
  `threaded_port` and `threaded_dynamic` and by +41% on `latency_threaded` p99, the
  same scatter as above.

## Result: build options (semantic interposition, alignment, LTO, PGO)

Which compiler and linker options make the runtime's hot path faster? Each
candidate was built on its own and measured against the same base,
`modernization` at `96b197b` with the default options (Release,
`HARDENING=ON`): Cachegrind for the mechanism, the same-boot A/B/A gate for
throughput and latency. Every install was built from scratch in a worktree
with a path of the same length, in the same builder image
(`streams-builder-modern:7`, rebuilt 2026-12-12 22:18 UTC), and each install's
own `sc` compiled the benchmark applications. The options are CMake options of
the runtime build now ([BUILDING.md](BUILDING.md#build-options-for-speed));
the candidate builds are commits of `mod/build-opts` that differ from
`96b197b` only in CMake files, built with one option set.

**Result:** the TLS model is the only clear win, and a large one: with
`-ftls-model=initial-exec` the runtime no longer calls `__tls_get_addr` for
the operator tracker's thread-local variables: 11-33% fewer instructions per
tuple, and the fused benchmarks run 19-97% faster, `windowed_aggregate` 26-32%
(with the window header). It is the default now (`TLS_MODEL=initial-exec`).
The threaded benchmarks stay within their scatter, except that
`threaded_dynamic`, which a mere shift of the code moves by 17%, measured
lower in more of its runs (below). PGO gains up to 14% on every
benchmark, also on those it was not trained on; it needs a training run and
fresh profiles whenever the code changes, so it is an opt-in build
(`tools/pgo/build.sh`). Semantic interposition, function alignment and LTO
add instructions or leave them unchanged and are not adopted; neither are
the same options for the applications `sc` compiles.

| option | instructions per tuple, `fused_pipeline` | fused benchmarks, A/B/A | verdict |
|---|---:|---|---|
| `TLS_MODEL=initial-exec` | 1483 → 1111 (-25%) | +19% to +97%, every run | **default** |
| PGO (`tools/pgo/build.sh`) | 1483 → 1403 (-5%); on the new default 1110 → 1003 (-10%) | +5% to +14% (old default), +4% to +10% (new default), every run | opt-in |
| `SEMANTIC_INTERPOSITION=OFF` | 1483 → 1527 (+3%) | -0.4% to +5.3% (code layout) | not adopted |
| `ALIGN_FUNCTIONS=64 ALIGN_LOOPS=32` | 1483 → 1484 | +0.5% to +4.3% | not adopted |
| `LTO=ON` | 1483 → 1603 (+8%) | -1.4% to +2.0% | not adopted |
| applications: `-fno-semantic-interposition -flto=auto` | 1483 → 1481 | not run (no instruction difference) | not adopted |

### Method

- **A/B/A**: one boot on 2026-12-13 (2.30 GHz Xeon), pinned to CPUs 1-3, 5
  runs per install unless noted, machine otherwise idle (load below 0.4 at the
  start). "B vs A, A2" compares B's median with the mean of the A and A2
  medians, "A2 drift" A2's median with A's; both are positive when better
  (more throughput, less latency). The last column counts B's runs that are
  better / worse than both the A and the A2 median. Raw results are in
  `benchmark-results/20261213-buildopts-*.json`.
- **Cachegrind**: the native PE of each application as in the sections above
  (two tuple counts, the difference divided by the difference in tuples), with
  the PE's JVM in interpreter mode (`JAVA_TOOL_OPTIONS=-Xint`, so no JIT
  compilation runs during the measurement) and without the functions of
  `libjvm.so` (the garbage collector still runs now and then). The count
  covers everything else: runtime, operators, libc, libstdc++,
  `__tls_get_addr`, `memcpy`.

### Instructions per tuple

| build | `fused_pipeline` | `fused_pipeline_nofacade` | `fused_pipeline_strings` | `threaded_port` | `windowed_aggregate` |
|---|---:|---:|---:|---:|---:|
| base (A, `96b197b`) | 1483 | 1121 | 3315 | 1698 | 2715 |
| `TLS_MODEL=initial-exec` (`d062fc0`) | 1111 (-25.1%) | 749 (-33.2%) | 2942 (-11.2%) | 1282 (-24.5%) | 2325 (-14.4%) |
| the new default: TLS model and window header (`a294ac6`) | 1110 (-25.1%) | 751 (-33.0%) | 2942 (-11.2%) | 1406 (-17.2%) | 2300 (-15.3%) |
| the new default with PGO | 1003 (-32.4%) | 641 (-42.8%) | 2828 (-14.7%) | 1295 (-23.8%) | 2180 (-19.7%) |
| PGO, old TLS model (`73a14a6`) | 1403 (-5.4%) | 1041 (-7.1%) | 3229 (-2.6%) | 1694 (-0.2%) | 2628 (-3.2%) |
| `SEMANTIC_INTERPOSITION=OFF` (`ecb476e`) | 1527 (+3.0%) | 1167 (+4.1%) | 3358 (+1.3%) | 1753 (+3.2%) | 2743 (+1.0%) |
| `ALIGN_FUNCTIONS=64 ALIGN_LOOPS=32` (`ecb476e`) | 1484 (+0.0%) | 1121 (+0.0%) | 3319 (+0.1%) | 1692 (-0.3%) | 2717 (+0.1%) |
| `LTO=ON` (`3a2679c`) | 1603 (+8.1%) | 1244 (+10.9%) | 3437 (+3.7%) | 1803 (+6.2%) | 2800 (+3.1%) |
| base, applications with `-fno-semantic-interposition -flto=auto` | 1481 (-0.1%) | 1124 (+0.3%) | 3303 (-0.4%) |  | 2717 (+0.1%) |

`threaded_port`'s count includes the queue's lock, signal and wait calls,
which depend on how the two threads interleave under Valgrind (about 60
instructions per tuple between two builds of the same code); the others are
reproducible to 0.5%.

The base build spends 343 of `fused_pipeline`'s 1483 instructions per tuple
in `__tls_get_addr` (384 in `windowed_aggregate`), plus the PLT stubs that
lead there.

### TLS model (adopted)

Every tuple an operator receives passes through
`OperatorTracker::setCurrentOperator` and `resetCurrentOperator`
(`SPL/Runtime/Operator/OperatorTracker.cpp`), which read and write three
`__thread` variables of `libstreams-spl-runtime.so`. In a shared library GCC
uses the global-dynamic TLS model unless told otherwise: every access is a
call to `__tls_get_addr`, three in `setCurrentOperator` and two in
`resetCurrentOperator`, about 30 calls per tuple in `fused_pipeline`.
`-ftls-model=initial-exec` turns each into a load of the variable's offset
from the GOT and an access relative to `%fs`. The window templates compiled
into applications read `WindowTracker::currentWindowStack_` the same way
(another 26 instructions per tuple in `windowed_aggregate`); applications are
not compiled with `-ftls-model` (see [BUILDING.md](BUILDING.md#initial-exec-tls-and-dlopen)),
so that variable is declared `tls_model("initial-exec")` in its header.

A library with initial-exec TLS must get its thread-local storage when the
program starts, or, if loaded later with `dlopen`, from glibc's static TLS
surplus. The processing elements and tools link the runtime libraries.
`libstreams-spl-runtime.so` has 72 bytes of TLS and now carries the
`STATIC_TLS` flag; it still loads into a running JVM with `System.load`, as
the controller (subscription expressions) and Java operators do (tested with
a JVM loading `libstreams-runtime.so`, `libstreams-spl-runtime.so` and
`libstreams-sam-ltop.so`). No other runtime library has TLS.

The TLS model alone (`d062fc0`, without the header change); raw results
[A](benchmark-results/20261213-buildopts-tls-ab-base.json),
[B](benchmark-results/20261213-buildopts-tls-ab-tls.json),
[A2](benchmark-results/20261213-buildopts-tls-ab-base-2.json):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 9.438 M/s | 15.485 M/s | 9.413 M/s | +64.3% | -0.3% | 1.6 / 1.5 / 1.5% | 5 / 0 of 5 |
| fused_pipeline_nofacade | throughput | 11.622 M/s | 22.538 M/s | 11.653 M/s | +93.7% | +0.3% | 1.1 / 1.1 / 1.4% | 5 / 0 of 5 |
| fused_pipeline_strings | throughput | 4.533 M/s | 5.519 M/s | 4.496 M/s | +22.2% | -0.8% | 1.0 / 1.5 / 2.4% | 5 / 0 of 5 |
| threaded_port | throughput | 5.537 M/s | 5.151 M/s | 4.901 M/s | -1.3% | -11.5% | 13.0 / 21.0 / 10.7% | 2 / 2 of 5 |
| threaded_dynamic | throughput | 1.993 M/s | 1.730 M/s | 2.240 M/s | -18.3% | +12.4% | 9.6 / 26.6 / 19.3% | 1 / 4 of 5 |
| windowed_aggregate | throughput | 5.038 M/s | 5.208 M/s | 4.769 M/s | +6.2% | -5.4% | 7.7 / 11.0 / 5.9% | 3 / 0 of 5 |
| latency_fused | p90 | 248 ns | 155 ns | 144 ns | +20.9% | +41.9% | 7.2 / 27.1 / 31.2% | 2 / 0 of 5 |
| latency_threaded | p99 | 35.5 us | 39.9 us | 43.8 us | -0.6% | -23.4% | 19.0 / 36.9 / 25.4% | 2 / 2 of 5 |
| tcp_hop | throughput | 9.185 M/s | 9.347 M/s | 8.705 M/s | +4.5% | -5.2% | 14.2 / 7.3 / 9.8% | 4 / 1 of 5 |
| latency_tcp | p90 | 20.1 us | 21.8 us | 19.9 us | -9.1% | +1.1% | 9.8 / 13.3 / 5.9% | 2 / 3 of 5 |

The branch's default, the TLS model and the window header (`a294ac6`, which
also has `modernization` up to `850bb0b` merged: formatting only, the code
layout is identical, every function at the same address), A/B/A and in the
reverse order (A = the default, B = the base); raw results
[A](benchmark-results/20261213-buildopts-default-ab-base.json),
[B](benchmark-results/20261213-buildopts-default-ab-default.json),
[A2](benchmark-results/20261213-buildopts-default-ab-base-2.json) and
[A](benchmark-results/20261213-buildopts-default-rev-ab-default.json),
[B](benchmark-results/20261213-buildopts-default-rev-ab-base.json),
[A2](benchmark-results/20261213-buildopts-default-rev-ab-default-2.json):

A = base (`96b197b`), B = default (`a294ac6`):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 9.479 M/s | 15.369 M/s | 9.340 M/s | +63.3% | -1.5% | 1.1 / 1.3 / 1.3% | 5 / 0 of 5 |
| fused_pipeline_nofacade | throughput | 11.594 M/s | 22.256 M/s | 11.573 M/s | +92.1% | -0.2% | 2.0 / 1.5 / 1.2% | 5 / 0 of 5 |
| fused_pipeline_strings | throughput | 4.474 M/s | 5.537 M/s | 4.498 M/s | +23.4% | +0.5% | 2.2 / 1.7 / 1.0% | 5 / 0 of 5 |
| threaded_port | throughput | 6.391 M/s | 4.787 M/s | 5.864 M/s | -21.9% | -8.2% | 18.9 / 22.3 / 11.6% | 1 / 4 of 5 |
| threaded_dynamic | throughput | 2.073 M/s | 1.813 M/s | 2.137 M/s | -13.9% | +3.1% | 18.1 / 20.0 / 18.6% | 1 / 4 of 5 |
| windowed_aggregate | throughput | 4.871 M/s | 6.181 M/s | 4.950 M/s | +25.9% | +1.6% | 6.6 / 3.8 / 4.5% | 5 / 0 of 5 |
| latency_fused | p90 | 206 ns | 198 ns | 222 ns | +7.5% | -7.8% | 15.0 / 10.1 / 14.4% | 4 / 0 of 5 |
| latency_threaded | p99 | 37.0 us | 34.1 us | 37.7 us | +8.7% | -1.8% | 23.1 / 14.5 / 27.8% | 4 / 1 of 5 |
| tcp_hop | throughput | 8.625 M/s | 9.471 M/s | 8.868 M/s | +8.3% | +2.8% | 3.6 / 2.9 / 7.9% | 5 / 0 of 5 |
| latency_tcp | p90 | 20.7 us | 21.2 us | 21.8 us | +0.2% | -5.1% | 8.9 / 8.0 / 10.3% | 2 / 2 of 5 |

Reverse order, A = default, B = base (so here B's losses are the default's gains):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 15.275 M/s | 9.226 M/s | 14.700 M/s | -38.4% | -3.8% | 1.7 / 1.6 / 1.5% | 0 / 5 of 5 |
| fused_pipeline_nofacade | throughput | 22.464 M/s | 11.192 M/s | 21.715 M/s | -49.3% | -3.3% | 2.6 / 2.3 / 1.0% | 0 / 5 of 5 |
| fused_pipeline_strings | throughput | 5.390 M/s | 4.500 M/s | 5.309 M/s | -15.9% | -1.5% | 2.0 / 1.4 / 1.6% | 0 / 5 of 5 |
| threaded_port | throughput | 5.134 M/s | 5.279 M/s | 4.171 M/s | +13.5% | -18.8% | 18.4 / 16.3 / 16.8% | 3 / 1 of 5 |
| threaded_dynamic | throughput | 1.933 M/s | 1.892 M/s | 1.474 M/s | +11.1% | -23.7% | 19.6 / 21.6 / 12.5% | 2 / 0 of 5 |
| windowed_aggregate | throughput | 6.155 M/s | 4.770 M/s | 6.400 M/s | -24.0% | +4.0% | 4.5 / 4.3 / 4.9% | 0 / 5 of 5 |
| latency_fused | p90 | 213 ns | 260 ns | 202 ns | -25.3% | +5.2% | 3.6 / 5.7 / 14.0% | 0 / 5 of 5 |
| latency_threaded | p99 | 41.2 us | 40.8 us | 37.0 us | -4.2% | +10.2% | 18.3 / 17.7 / 13.9% | 0 / 2 of 5 |
| tcp_hop | throughput | 9.261 M/s | 8.558 M/s | 9.375 M/s | -8.2% | +1.2% | 5.3 / 4.0 / 4.8% | 0 / 5 of 5 |
| latency_tcp | p90 | 22.7 us | 20.7 us | 23.5 us | +10.3% | -3.3% | 6.1 / 10.3 / 11.8% | 4 / 0 of 5 |

The fused benchmarks gain much more than the instructions saved:
`__tls_get_addr` is a call through the PLT, with a lookup in the dynamic
thread vector, on the critical path of every submit. `windowed_aggregate`
gains 6% with the runtime change alone and 26-32% with the window header too.
`tcp_hop` gains 8-9%.

**Threaded benchmarks.** `threaded_port` and `threaded_dynamic` scatter by
±20% between runs of one install (CV 10-25%; A2 against A drifted by up to
24%), so they were also measured with 10 runs per install, both orders,
`threaded_port`, `threaded_dynamic` and `latency_threaded` only; raw results
`20261213-buildopts-threaded-*.json`:

A = base, B = default, 10 runs per install:

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| threaded_port | throughput | 5.704 M/s | 5.596 M/s | 5.205 M/s | +2.6% | -8.7% | 18.0 / 24.4 / 8.3% | 5 / 4 of 10 |
| threaded_dynamic | throughput | 2.259 M/s | 2.136 M/s | 1.968 M/s | +1.1% | -12.9% | 22.9 / 18.7 / 14.5% | 3 / 4 of 10 |
| latency_threaded | p99 | 36.3 us | 36.2 us | 42.8 us | +8.5% | -17.9% | 16.5 / 21.8 / 12.7% | 5 / 4 of 10 |

A = default, B = base, 10 runs per install:

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| threaded_port | throughput | 5.437 M/s | 5.004 M/s | 5.800 M/s | -10.9% | +6.7% | 19.8 / 21.4 / 16.7% | 2 / 7 of 10 |
| threaded_dynamic | throughput | 1.821 M/s | 1.959 M/s | 2.043 M/s | +1.4% | +12.2% | 15.5 / 20.9 / 13.8% | 4 / 4 of 10 |
| latency_threaded | p99 | 34.4 us | 43.5 us | 35.6 us | -24.3% | -3.6% | 31.3 / 26.9 / 41.7% | 2 / 8 of 10 |

Over all five runs that compared a TLS build with the base (the TLS-only
gate, the default in both orders, the two 10-run gates), pooling the runs of
each side: `threaded_port` -0.8% (50 against 55 runs), `latency_threaded`
p99 11.5% lower, but `threaded_dynamic` -11.7% (median 1.82 against 2.06 M/s).
`threaded_dynamic` is bimodal: 58% of the TLS builds' runs fall below
1.9 M/s, against 33% of the base's in the same gates and 40% of the base's
in the other gates of this boot, and those runs use more CPU per tuple
(1453 against 1312 ns, median) although the work per tuple is smaller
(`threaded_port`: 17-25% fewer instructions). Slow runs are the ones in which
the two scheduler threads block most: sampled from `/proc` outside the
harness, each scheduler thread made about 17,000 voluntary context switches
in a 1.7 M/s run (base), against 3,000-8,000 in runs of 2.7-3.5 M/s of
either build (the sampling missed the threads in some runs). A scheduler thread that finds no work
waits with a timeout that grows tenfold each time, up to 100 ms
(`ScheduledQueue::findWorkBlocking`), and new work does not wake it, so a
thread that once outruns the source can stall the pipeline. Whether the
faster TLS build falls into that mode more often, or the difference is
layout, these runs cannot tell: moving the base's code by 1000 bytes, with
no other change, measured `threaded_dynamic` 17.4% slower in one gate
(below). The work per tuple is lower everywhere, so the TLS model stays the
default; the dynamic
threading model's behavior when its threads outrun the source is a separate
issue (see [HANDOFF.md](HANDOFF.md); idle threads are now woken by new work, see
[below](#result-waking-the-dynamic-models-idle-threads), which did not remove
the bimodality).

### Semantic interposition (not adopted)

`-fno-semantic-interposition` lets GCC inline, and call directly, a function
of a shared library that is defined in the same source file. The per-tuple
calls cross source files (`Operator::submit` → `PortSignal::submit` →
`OperatorMetricsImpl`, `OperatorTracker`) and go through the PLT as before.
What changes is that GCC now inlines the cold `OperatorTracker::init` into
`setCurrentOperator` and `resetCurrentOperator`, which then save and restore
two more registers on every call: 45 more instructions per tuple (+3%).

A = base, B = `SEMANTIC_INTERPOSITION=OFF` (`ecb476e`); raw results `20261213-buildopts-nsip-ab-*.json`:

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 9.358 M/s | 9.712 M/s | 9.245 M/s | +4.4% | -1.2% | 2.3 / 1.3 / 1.9% | 5 / 0 of 5 |
| fused_pipeline_nofacade | throughput | 11.568 M/s | 12.012 M/s | 11.244 M/s | +5.3% | -2.8% | 0.5 / 2.1 / 0.7% | 5 / 0 of 5 |
| fused_pipeline_strings | throughput | 4.525 M/s | 4.470 M/s | 4.449 M/s | -0.4% | -1.7% | 2.2 / 2.3 / 2.2% | 2 / 2 of 5 |
| threaded_port | throughput | 5.622 M/s | 5.091 M/s | 5.274 M/s | -6.5% | -6.2% | 16.9 / 21.6 / 13.0% | 2 / 3 of 5 |
| threaded_dynamic | throughput | 2.045 M/s | 1.970 M/s | 1.916 M/s | -0.6% | -6.3% | 16.0 / 19.5 / 13.0% | 2 / 2 of 5 |
| windowed_aggregate | throughput | 4.732 M/s | 4.866 M/s | 4.717 M/s | +3.0% | -0.3% | 5.4 / 7.9 / 4.9% | 3 / 2 of 5 |
| latency_fused | p90 | 245 ns | 245 ns | 243 ns | -0.4% | +0.8% | 5.9 / 3.6 / 3.4% | 2 / 2 of 5 |
| latency_threaded | p99 | 31.6 us | 39.3 us | 35.9 us | -16.4% | -13.8% | 13.6 / 28.9 / 34.0% | 0 / 5 of 5 |
| tcp_hop | throughput | 8.817 M/s | 8.736 M/s | 8.386 M/s | +1.6% | -4.9% | 4.6 / 4.6 / 4.8% | 2 / 1 of 5 |
| latency_tcp | p90 | 20.4 us | 21.0 us | 23.5 us | +4.2% | -15.1% | 7.4 / 8.8 / 12.0% | 1 / 1 of 5 |

The fused benchmarks were 4-5% faster in this run while executing 3-4% more
instructions: code layout (the libraries' `.text` shrinks by 0.7-3.8%), the
effect described in the auto_ptr/Boost section. Not adopted.

Nothing in the runtime relies on interposition between its libraries. The
symbols defined in more than one ELF file of the install are
`instantiate_new_app` (a weak default in `libstreams-apputils.so` that every
executable overrides; its source is compiled with `-fsemantic-interposition`,
so it stays interposable even with LTO, which otherwise binds a weak
definition locally), the adapters' `create` (looked up with `dlsym` on the
handle), and the XSD-generated schema classes compiled into both
`libstreams-runtime.so` and `libstreams-spl-compiler.so` from the same
source.

### Function and loop alignment (not adopted)

`-falign-functions=64 -falign-loops=32` executes the same instructions (the
padding between functions is never executed) and grows `.text` by 4.1%
(`libstreams-spl-runtime.so`) and 6.0% (`libstreams-runtime.so`).

A = base, B = `ALIGN_FUNCTIONS=64 ALIGN_LOOPS=32` (`ecb476e`); raw results `20261213-buildopts-align-ab-*.json`:

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 9.466 M/s | 9.438 M/s | 9.319 M/s | +0.5% | -1.5% | 1.7 / 2.5 / 2.0% | 2 / 2 of 5 |
| fused_pipeline_nofacade | throughput | 11.277 M/s | 11.855 M/s | 11.465 M/s | +4.3% | +1.7% | 1.6 / 2.0 / 2.0% | 5 / 0 of 5 |
| fused_pipeline_strings | throughput | 4.404 M/s | 4.439 M/s | 4.382 M/s | +1.1% | -0.5% | 0.7 / 2.1 / 2.0% | 3 / 2 of 5 |
| threaded_port | throughput | 4.782 M/s | 4.976 M/s | 4.936 M/s | +2.4% | +3.2% | 16.5 / 17.4 / 9.9% | 3 / 2 of 5 |
| threaded_dynamic | throughput | 1.831 M/s | 1.973 M/s | 1.964 M/s | +4.0% | +7.3% | 14.4 / 10.5 / 16.3% | 3 / 2 of 5 |
| windowed_aggregate | throughput | 4.530 M/s | 4.352 M/s | 4.733 M/s | -6.0% | +4.5% | 5.0 / 6.5 / 8.9% | 2 / 3 of 5 |
| latency_fused | p90 | 262 ns | 251 ns | 231 ns | -1.8% | +11.8% | 8.6 / 12.0 / 20.1% | 1 / 2 of 5 |
| latency_threaded | p99 | 36.2 us | 36.8 us | 40.3 us | +3.8% | -11.3% | 23.4 / 30.5 / 15.2% | 2 / 2 of 5 |
| tcp_hop | throughput | 8.831 M/s | 8.668 M/s | 8.555 M/s | -0.3% | -3.1% | 2.6 / 3.4 / 4.0% | 1 / 2 of 5 |
| latency_tcp | p90 | 21.0 us | 21.2 us | 18.7 us | -6.6% | +10.7% | 6.4 / 7.0 / 11.0% | 0 / 3 of 5 |

The question was whether it makes A/B comparisons less sensitive to code
layout. To test that, a second pair of builds moved every function of
`libstreams-spl-runtime.so` by 1000 bytes (a function of that size linked
first; the code is otherwise unchanged), without and with alignment, and
compared each with its unmoved twin:

Without alignment, A = base, B = base moved by 1000 bytes; raw results `20261213-buildopts-pad-ab-*.json`:

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 9.514 M/s | 9.697 M/s | 9.433 M/s | +2.4% | -0.9% | 0.9 / 2.3 / 0.6% | 4 / 1 of 5 |
| fused_pipeline_nofacade | throughput | 11.636 M/s | 12.076 M/s | 11.648 M/s | +3.7% | +0.1% | 0.2 / 3.2 / 2.2% | 4 / 1 of 5 |
| fused_pipeline_strings | throughput | 4.534 M/s | 4.549 M/s | 4.512 M/s | +0.6% | -0.5% | 0.5 / 0.9 / 2.3% | 3 / 1 of 5 |
| threaded_port | throughput | 4.915 M/s | 4.678 M/s | 4.970 M/s | -5.3% | +1.1% | 26.0 / 9.7 / 21.3% | 1 / 4 of 5 |
| threaded_dynamic | throughput | 2.333 M/s | 1.821 M/s | 2.079 M/s | -17.4% | -10.9% | 23.3 / 11.3 / 27.8% | 0 / 4 of 5 |
| windowed_aggregate | throughput | 4.894 M/s | 5.061 M/s | 4.751 M/s | +4.9% | -2.9% | 3.5 / 10.0 / 6.4% | 3 / 2 of 5 |
| latency_fused | p90 | 244 ns | 240 ns | 240 ns | +0.8% | +1.6% | 8.2 / 3.6 / 5.1% | 2 / 2 of 5 |
| latency_threaded | p99 | 35.7 us | 46.3 us | 36.0 us | -29.2% | -1.0% | 10.6 / 13.0 / 10.5% | 0 / 4 of 5 |
| tcp_hop | throughput | 8.704 M/s | 8.681 M/s | 9.046 M/s | -2.2% | +3.9% | 4.3 / 1.4 / 2.2% | 0 / 3 of 5 |
| latency_tcp | p90 | 19.2 us | 20.0 us | 19.3 us | -4.0% | -0.3% | 5.8 / 13.5 / 10.3% | 1 / 4 of 5 |

With alignment, A = aligned base (`ecb476e`), B = the same moved by 1000 bytes; raw results `20261213-buildopts-pad-aligned-ab-*.json`:

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 9.742 M/s | 9.641 M/s | 9.692 M/s | -0.8% | -0.5% | 0.9 / 1.4 / 1.8% | 1 / 3 of 5 |
| fused_pipeline_nofacade | throughput | 12.193 M/s | 12.184 M/s | 11.930 M/s | +1.0% | -2.2% | 0.6 / 1.7 / 1.7% | 2 / 0 of 5 |
| fused_pipeline_strings | throughput | 4.541 M/s | 4.556 M/s | 4.504 M/s | +0.7% | -0.8% | 1.7 / 1.4 / 0.7% | 4 / 0 of 5 |
| threaded_port | throughput | 5.705 M/s | 5.943 M/s | 5.262 M/s | +8.4% | -7.8% | 9.3 / 18.3 / 15.2% | 3 / 2 of 5 |
| threaded_dynamic | throughput | 2.260 M/s | 2.379 M/s | 1.950 M/s | +13.0% | -13.7% | 10.2 / 17.4 / 11.0% | 3 / 1 of 5 |
| windowed_aggregate | throughput | 4.798 M/s | 4.805 M/s | 4.617 M/s | +2.1% | -3.8% | 3.5 / 3.8 / 7.7% | 3 / 1 of 5 |
| latency_fused | p90 | 241 ns | 234 ns | 243 ns | +3.3% | -0.8% | 4.0 / 6.0 / 6.2% | 3 / 1 of 5 |
| latency_threaded | p99 | 35.2 us | 30.9 us | 33.8 us | +10.3% | +3.9% | 8.1 / 6.4 / 27.0% | 4 / 0 of 5 |
| tcp_hop | throughput | 8.942 M/s | 8.858 M/s | 8.664 M/s | +0.6% | -3.1% | 4.1 / 6.6 / 4.2% | 1 / 1 of 5 |
| latency_tcp | p90 | 19.5 us | 20.9 us | 22.8 us | +1.3% | -16.6% | 5.4 / 7.5 / 7.6% | 2 / 0 of 5 |

Moving the code changed the fused benchmarks by up to 3.7% without
alignment (`fused_pipeline_nofacade`, 4 of 5 runs above both A medians) and
by at most 1.0% with it; the threaded benchmarks moved by 5-17% either way,
in both pairs. So 64-byte alignment does what it was meant to do for the
fused paths, which are the layout-sensitive ones (this is one shift of one
size, not a survey). It is not a throughput gain, costs 4-6% of `.text`,
and the A/B/A comparisons of code changes can turn it on for both sides
when layout is in doubt, as the auto_ptr/Boost and hardening sections did,
so it stays an option (`ALIGN_FUNCTIONS=64 ALIGN_LOOPS=32`) rather than the
default. Run-to-run CVs are the same with and without it.

### LTO (not adopted)

`-flto=auto -fno-fat-lto-objects` over each library and executable. GCC 13
reports two false positives at the LTO link that `-Werror` turned into
errors: maybe-uninitialized in the copy of a `boost::variant`
(`FilterExpression::Literal`) and alloc-size-larger-than for `blist::swap`'s
`int32_t` size (in three tests); with `LTO=ON`, warnings at the link stay
warnings (the same warnings are errors at compile time without LTO). LTO
shrinks `.text` by 14-15% but executes 3-11% more instructions per tuple: it
inlines `PortSignal::submit` into `Operator::submit`, but outlines
`DirectPortSignal::submit` and `OperatorMetricsImpl::updateSendCounters`,
which were inlined before. Without `-fno-semantic-interposition` it may not
inline any exported function across sources. The links of
`libstreams-spl-runtime.so`, `libstreams-runtime.so` and
`libstreams-spl-compiler.so` take 30, 23 and 58 s instead of under a second.

A = base, B = `LTO=ON` (`3a2679c`); raw results `20261213-buildopts-lto-ab-*.json`:

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 9.433 M/s | 9.537 M/s | 9.383 M/s | +1.4% | -0.5% | 0.8 / 2.2 / 1.0% | 4 / 1 of 5 |
| fused_pipeline_nofacade | throughput | 11.613 M/s | 11.787 M/s | 11.497 M/s | +2.0% | -1.0% | 1.2 / 2.1 / 2.5% | 3 / 1 of 5 |
| fused_pipeline_strings | throughput | 4.488 M/s | 4.438 M/s | 4.517 M/s | -1.4% | +0.7% | 1.5 / 2.0 / 1.4% | 1 / 4 of 5 |
| threaded_port | throughput | 5.349 M/s | 4.859 M/s | 5.699 M/s | -12.0% | +6.6% | 5.2 / 15.9 / 17.5% | 1 / 4 of 5 |
| threaded_dynamic | throughput | 1.743 M/s | 1.756 M/s | 2.015 M/s | -6.5% | +15.6% | 11.1 / 14.0 / 22.5% | 2 / 2 of 5 |
| windowed_aggregate | throughput | 4.619 M/s | 4.856 M/s | 4.959 M/s | +1.4% | +7.4% | 4.6 / 5.1 / 3.6% | 1 / 1 of 5 |
| latency_fused | p90 | 258 ns | 235 ns | 190 ns | -4.9% | +26.4% | 9.7 / 25.7 / 25.0% | 2 / 0 of 5 |
| latency_threaded | p99 | 35.1 us | 36.8 us | 31.8 us | -9.9% | +9.4% | 14.6 / 14.0 / 19.6% | 0 / 3 of 5 |
| tcp_hop | throughput | 8.785 M/s | 8.874 M/s | 8.897 M/s | +0.4% | +1.3% | 4.4 / 4.0 / 11.6% | 2 / 2 of 5 |
| latency_tcp | p90 | 20.2 us | 20.7 us | 19.4 us | -4.3% | +4.0% | 2.6 / 8.4 / 11.9% | 1 / 3 of 5 |

### PGO (opt-in build)

`tools/pgo/build.sh` builds the runtime with `-fprofile-generate`
(`-fprofile-update=prefer-atomic`, the runtime is multi-threaded), compiles
and runs `fused_pipeline`, `threaded_port`, `windowed_aggregate` and
`tcp_hop` at a fifth of their size as the training, and rebuilds with
`-fprofile-use -fprofile-partial-training -fprofile-correction`. Three things
had to be fixed for it: the shared libraries exported the profiling runtime
(`libgcov`), so that test executables bound their profiling calls to
`libstreams-spl-runtime-nrgdb.so` and then failed to resolve that library's
undefined symbols (`-Wl,--exclude-libs,libgcov.a`); the counts around
`fork()` in `ProcessLauncher` are not flow-consistent ("corrupted profile
info", `-fprofile-correction`); and code the training does not run must not
be optimized for size (`-fprofile-partial-training`).

Against the base (PGO with the old TLS model, `73a14a6`), the untrained
benchmarks gain as much as the trained ones:

A = base, B = PGO (`73a14a6`); raw results `20261213-buildopts-pgo-ab-*.json`:

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 9.442 M/s | 10.300 M/s | 9.147 M/s | +10.8% | -3.1% | 1.6 / 0.7 / 2.0% | 5 / 0 of 5 |
| fused_pipeline_nofacade | throughput | 11.496 M/s | 12.891 M/s | 11.099 M/s | +14.1% | -3.5% | 1.7 / 1.0 / 1.3% | 5 / 0 of 5 |
| fused_pipeline_strings | throughput | 4.497 M/s | 4.670 M/s | 4.425 M/s | +4.7% | -1.6% | 0.8 / 1.3 / 2.9% | 5 / 0 of 5 |
| threaded_port | throughput | 5.217 M/s | 5.436 M/s | 5.095 M/s | +5.4% | -2.4% | 14.5 / 8.8 / 22.7% | 4 / 1 of 5 |
| threaded_dynamic | throughput | 2.218 M/s | 2.323 M/s | 2.014 M/s | +9.8% | -9.2% | 14.4 / 24.6 / 23.2% | 3 / 1 of 5 |
| windowed_aggregate | throughput | 4.820 M/s | 5.141 M/s | 4.551 M/s | +9.7% | -5.6% | 3.9 / 4.0 / 5.3% | 4 / 0 of 5 |
| latency_fused | p90 | 254 ns | 225 ns | 265 ns | +13.3% | -4.3% | 10.8 / 12.5 / 10.5% | 4 / 1 of 5 |
| latency_threaded | p99 | 36.0 us | 31.9 us | 38.0 us | +13.7% | -5.3% | 13.5 / 16.5 / 9.6% | 3 / 1 of 5 |
| tcp_hop | throughput | 8.726 M/s | 9.017 M/s | 8.296 M/s | +5.9% | -4.9% | 14.2 / 5.3 / 5.9% | 4 / 0 of 5 |
| latency_tcp | p90 | 21.2 us | 20.7 us | 20.7 us | +1.0% | +2.6% | 4.2 / 5.2 / 7.6% | 2 / 0 of 5 |

On top of the new default (A = default `a294ac6`, B = the same built with
`tools/pgo/build.sh`, end to end, A2 = default); raw results
`20261213-buildopts-default-pgo-ab-*.json`:

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 15.004 M/s | 16.432 M/s | 14.917 M/s | +9.8% | -0.6% | 1.0 / 2.3 / 2.2% | 5 / 0 of 5 |
| fused_pipeline_nofacade | throughput | 21.908 M/s | 23.365 M/s | 21.393 M/s | +7.9% | -2.4% | 1.4 / 0.5 / 1.8% | 5 / 0 of 5 |
| fused_pipeline_strings | throughput | 5.322 M/s | 5.515 M/s | 5.321 M/s | +3.6% | -0.0% | 1.6 / 1.6 / 4.5% | 5 / 0 of 5 |
| threaded_port | throughput | 6.608 M/s | 7.069 M/s | 5.933 M/s | +12.7% | -10.2% | 21.0 / 12.5 / 17.1% | 3 / 1 of 5 |
| threaded_dynamic | throughput | 2.017 M/s | 1.720 M/s | 1.594 M/s | -4.8% | -21.0% | 20.5 / 13.2 / 29.2% | 1 / 0 of 5 |
| windowed_aggregate | throughput | 5.621 M/s | 6.154 M/s | 5.768 M/s | +8.1% | +2.6% | 5.0 / 4.6 / 5.2% | 4 / 0 of 5 |
| latency_fused | p90 | 237 ns | 224 ns | 226 ns | +3.2% | +4.6% | 5.3 / 5.3 / 3.8% | 4 / 1 of 5 |
| latency_threaded | p99 | 41.2 us | 44.7 us | 36.8 us | -14.6% | +10.9% | 10.7 / 16.9 / 18.1% | 1 / 4 of 5 |
| tcp_hop | throughput | 9.495 M/s | 9.254 M/s | 8.947 M/s | +0.4% | -5.8% | 6.1 / 8.4 / 2.0% | 2 / 1 of 5 |
| latency_tcp | p90 | 20.3 us | 22.3 us | 21.5 us | -6.9% | -6.0% | 14.1 / 8.3 / 9.5% | 1 / 4 of 5 |

With the TLS model in place PGO still removes 4-15% of the instructions per
tuple (the table above) and makes the fused and windowed benchmarks 4-10%
faster in every run; the threaded and TCP benchmarks moved within their
scatter, both ways. The script took 20 minutes on 4 cores (two full builds
and one minute of training; the first build ran alongside the platform
tests). PGO stays an opt-in: its profiles describe one version of the code
and one workload, they must be regenerated whenever the runtime changes,
and a release build would need the training in CI.

### Generated applications (not adopted)

`sc` puts its flags into `SPL_CXXFLAGS`, which every compile and link of an
application uses. Each operator becomes a shared object of its own, with the
tuple types it uses compiled in, and the per-tuple calls between operators go
through the runtime (`Operator::submit`), so there is little for LTO or
`-fno-semantic-interposition` to work on inside an application. With
`--cxx-flags` giving both, `process()` is inlined into `processRaw()`, and
the instructions per tuple stay the same (-0.4% to +0.3%, table above), while
the compile takes as long (33-37 s for the five benchmark applications either way). No A/B/A run, no change to `sc`.
`-ftls-model=initial-exec` is not given to applications either: an operator's
own thread-local variables would then have to fit into glibc's static TLS
surplus when the PE loads its shared object.

### Build time and size

`.text` of the two main runtime libraries, and the wall time of a clean
`make runtime BUILD_TYPE=Release NPROC=4` (CMake, ninja, install, toolkit
index; the machine was shared with another workstream's builds, load 1.5-3.5
at the start):

| build | `libstreams-spl-runtime.so` `.text` | `libstreams-runtime.so` `.text` | clean build |
|---|---:|---:|---|
| base | 5,236,853 | 4,610,194 | |
| `TLS_MODEL=initial-exec` (the default) | 5,236,469 (-0.0%) | 4,610,194 | 425 s |
| `SEMANTIC_INTERPOSITION=OFF` | 5,200,469 (-0.7%) | 4,434,498 (-3.8%) | |
| `ALIGN_FUNCTIONS=64 ALIGN_LOOPS=32` | 5,451,973 (+4.1%) | 4,884,802 (+6.0%) | |
| `LTO=ON` | 4,509,447 (-13.9%) | 3,930,738 (-14.7%) | 424 s; links of 30 s (`libstreams-spl-runtime.so`), 23 s (`libstreams-runtime.so`), 58 s (`libstreams-spl-compiler.so`) |
| PGO (old TLS model) | 5,142,197 (-1.8%) | 4,593,186 (-0.4%) | `tools/pgo/build.sh`: 20 min (two builds and the training) |

The semantic interposition, alignment and TLS builds compile the same
sources with one more flag; their build times were not measured separately.

## Result: hardening FULL after the cold paths moved out of line

`HARDENING=FULL` cost 7.5% more instructions per tuple in `fused_pipeline`,
mostly stack protector canaries in the runtime's per-tuple functions, which
had them only for code that rarely runs (see [above](#result-hardening-flags)).
`mod/hardening-full` moves that code into functions of its own: the event-time
path of `OperatorImpl::submitCommon` (inlined into `Operator::submit`), the
threaded ports' submits that `PortSignal::submit` inlined, the `APPTRC` trace
in `OperatorMetricsImpl::updateReceiveCounters` and `updateSendCounters`, and
the wait, trace and `DropFirst` paths of the active queue's push
([HARDENING.md](HARDENING.md#what-full-still-costs) has the details). The
question was whether `FULL` is then free per tuple and can become the default.
It is not: CET and the canaries in generated code remain, 3-8% of the
instructions per tuple. The refactor itself makes the default level cheaper.

### Method

- Base: `modernization` at `8486e90` (the merge of `mod/build-opts`, with the
  initial-exec TLS model as the default), built from `576cae0`, the same tree.
  Refactor: `6fdc41b`. Each built with `HARDENING=ON` and `HARDENING=FULL`, and
  the refactor also as "`FULL` without CET": the `FULL` flags with
  `-fcf-protection=none` (a local change of `src/CMakeLists.txt` for this
  measurement, not committed), to separate CET from the stack protector and
  stack clash protection. All from scratch, in worktrees with paths of the same
  length, in the same builder image; each install's own `sc` compiled the
  benchmark applications, so `FULL` applies to the operators too.
- Cachegrind as in the [build options](#method-1) section: the native PE, two
  tuple counts, the difference per tuple, JVM in interpreter mode and its
  functions left out. The counts below include the PLT stubs (`???` in
  Cachegrind's output), which CET makes longer.
- A/B/A gates as in the sections above, one boot on 2026-12-13, pinned to CPUs
  1-3, 5 runs per install; the threaded benchmarks also with 10 runs per
  install, in both orders.

### Instructions per tuple

| build | `fused_pipeline` | `fused_pipeline_nofacade` | `fused_pipeline_strings` | `threaded_port` | `windowed_aggregate` |
|---|---:|---:|---:|---:|---:|
| base, `ON` | 1154 | 771 | 3066 | 1454 | 2368 |
| base, `FULL` (against base, `ON`) | 1264 (+9.6%) | 877 (+13.8%) | 3204 (+4.5%) | 1583 (+8.9%) | 2548 (+7.6%) |
| refactor, `ON` (against base, `ON`) | 1029 (-10.8%) | 647 (-16.1%) | 2938 (-4.2%) | 1335 (-8.2%) | 2232 (-5.7%) |
| refactor, `FULL` without CET (against refactor, `ON`) | 1040 (+1.1%) | 658 (+1.7%) | 2950 (+0.4%) | 1353 (+1.4%) | 2281 (+2.2%) |
| refactor, `FULL` (against refactor, `ON`) | 1084 (+5.4%) | 699 (+8.1%) | 3025 (+3.0%) | 1409 (+5.6%) | 2354 (+5.5%) |

`fused_pipeline` per function (instructions per tuple; `PortSignal::submit`
includes the receive counters, which the refactor inlines into it):

| function | base `ON` | base `FULL` | refactor `ON` | refactor, `FULL` without CET | refactor `FULL` |
|---|---:|---:|---:|---:|---:|
| `Operator::submit(Tuple&, uint32_t)` | 224.0 | 238.0 | 190.0 | 190.0 | 192.0 |
| `Operator::submit(Tuple const&, uint32_t)` | 99.5 | 105.5 | 83.2 | 83.2 | 84.0 |
| `PortSignal::submit(Tuple&)` | 140.0 | 157.2 | 157.2 | 157.2 | 160.0 |
| `OperatorMetricsImpl::updateReceiveCounters` | 88.6 | 108.6 | 0.0 | 0.0 | 0.0 |
| `OperatorTracker::setCurrentOperator` | 68.6 | 74.3 | 68.6 | 68.6 | 74.3 |
| `OperatorTracker::resetCurrentOperator` | 51.4 | 57.1 | 51.4 | 51.4 | 57.1 |
| `Mapped` (Functor) `process` | 55.0 | 62.0 | 55.0 | 61.0 | 62.0 |
| `Kept` (Filter) `process` | 5.9 | 6.9 | 5.9 | 5.9 | 6.9 |
| `Sink` (benchmark sink) `processRaw` | 17.1 | 23.2 | 17.1 | 22.3 | 23.2 |
| `Mapped_Base`, `Kept_Base` `processRaw` | 2.0 | 4.0 | 2.0 | 2.0 | 4.0 |
| PLT stubs (`???`) | 41.9 | 67.9 | 39.3 | 39.2 | 62.3 |

- **The runtime's functions have no canary left at `FULL`**: the refactor's
  `FULL` adds 1-2.9 instructions per tuple to each of them, the `endbr64` at
  every call (`setCurrentOperator` and `resetCurrentOperator` run 5.7 times per
  tuple, `PortSignal::submit` 2.9 times).
- **CET** adds 44.8 instructions per tuple to `fused_pipeline` (`FULL`
  against `FULL` without CET): 21.7 for the `endbr64` at the start of every
  function called, 23.1 in the PLT stubs, which become `endbr64` plus the jump
  (`.plt.sec`) when every object of a library is CET-marked.
- **The stack protector** adds 11.2 instructions per tuple, all in
  application code: the `Functor`'s output tuple, built on the stack and passed
  to `submit` by reference (6.0), and the benchmark sink's `clock_gettime`
  (5.1). In `windowed_aggregate` (+48.4) the window library compiled into the
  application and the generated `Aggregate` code add their own; in
  `threaded_port` (+18.9) also `Distillery::Mutex::lock`, `unlock` and
  `CV::signal` (7.5), whose `PTHREAD_CALL_NORET` error branch has a 256-byte
  buffer.
- **Stack clash protection** adds nothing: no per-tuple function has a frame
  of a page or more.
- **The default level runs 4-16% fewer instructions per tuple** with the
  refactor. `updateReceiveCounters` was an out-of-line function with a
  648-byte frame (for the trace's `std::stringstream`), called 2.9 times per
  tuple; without the trace it is small enough to be inlined. `Operator::submit`
  keeps a 40-byte frame instead of 88 bytes.

### Gates

The refactor at the default level, A = base `ON` (`8486e90`), B = refactor
`ON` (`6fdc41b`); raw results
[A](benchmark-results/20261213-hardening-full-on-ab-base.json),
[B](benchmark-results/20261213-hardening-full-on-ab-refactor.json),
[A2](benchmark-results/20261213-hardening-full-on-ab-base-2.json):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 15.817 M/s | 16.725 M/s | 15.736 M/s | +6.0% | -0.5% | 0.8 / 1.8 / 2.9% | 5 / 0 of 5 |
| fused_pipeline_nofacade | throughput | 23.035 M/s | 24.217 M/s | 22.909 M/s | +5.4% | -0.5% | 1.5 / 1.1 / 2.9% | 5 / 0 of 5 |
| fused_pipeline_strings | throughput | 5.415 M/s | 5.605 M/s | 5.361 M/s | +4.0% | -1.0% | 1.9 / 2.4 / 1.3% | 4 / 1 of 5 |
| threaded_port | throughput | 4.726 M/s | 6.603 M/s | 7.059 M/s | +12.1% | +49.3% | 21.5 / 8.2 / 21.9% | 0 / 0 of 5 |
| threaded_dynamic | throughput | 1.756 M/s | 1.993 M/s | 1.870 M/s | +9.9% | +6.5% | 16.3 / 19.0 / 8.7% | 4 / 1 of 5 |
| windowed_aggregate | throughput | 6.157 M/s | 6.326 M/s | 6.273 M/s | +1.8% | +1.9% | 3.8 / 4.1 / 1.8% | 3 / 1 of 5 |
| latency_fused | p90 | 224 ns | 195 ns | 229 ns | +13.9% | -2.2% | 15.2 / 4.5 / 14.5% | 5 / 0 of 5 |
| latency_threaded | p99 | 32.8 us | 37.8 us | 35.6 us | -10.4% | -8.5% | 27.6 / 6.6 / 12.2% | 0 / 4 of 5 |
| tcp_hop | throughput | 9.652 M/s | 9.862 M/s | 9.451 M/s | +3.3% | -2.1% | 5.2 / 3.9 / 4.3% | 4 / 1 of 5 |
| latency_tcp | p90 | 22.9 us | 20.9 us | 19.6 us | +1.7% | +14.6% | 13.4 / 8.8 / 4.8% | 1 / 0 of 5 |

The threaded benchmarks, 10 runs per install, A = base, B = refactor
([A](benchmark-results/20261213-hardening-full-threaded-ab-base.json),
[B](benchmark-results/20261213-hardening-full-threaded-ab-refactor.json),
[A2](benchmark-results/20261213-hardening-full-threaded-ab-base-2.json)):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| threaded_port | throughput | 4.908 M/s | 6.728 M/s | 5.287 M/s | +32.0% | +7.7% | 7.5 / 20.5 / 16.0% | 8 / 2 of 10 |
| threaded_dynamic | throughput | 1.517 M/s | 2.063 M/s | 1.818 M/s | +23.7% | +19.8% | 15.1 / 21.5 / 19.3% | 8 / 1 of 10 |
| latency_threaded | p99 | 41.7 us | 32.3 us | 40.8 us | +21.7% | +2.2% | 19.6 / 18.0 / 28.8% | 9 / 1 of 10 |

and in the reverse order, A = refactor, B = base, so here B's losses are the
refactor's gains
([A](benchmark-results/20261213-hardening-full-threaded-rev-ab-refactor.json),
[B](benchmark-results/20261213-hardening-full-threaded-rev-ab-base.json),
[A2](benchmark-results/20261213-hardening-full-threaded-rev-ab-refactor-2.json)):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| threaded_port | throughput | 4.963 M/s | 5.342 M/s | 5.598 M/s | +1.2% | +12.8% | 19.8 / 21.4 / 15.7% | 5 / 5 of 10 |
| threaded_dynamic | throughput | 1.891 M/s | 1.702 M/s | 1.826 M/s | -8.4% | -3.5% | 13.8 / 12.9 / 23.4% | 3 / 6 of 10 |
| latency_threaded | p99 | 37.1 us | 38.3 us | 48.0 us | +9.9% | -29.3% | 29.9 / 30.6 / 14.3% | 5 / 4 of 10 |

The fused benchmarks are 4-6% faster with the refactor, in every run, as the
11-16% fewer instructions suggest; `latency_fused` p90 13.9% lower,
`tcp_hop` 3.3% faster. The threaded benchmarks scatter by as much as ever
(A2 drifted by up to 49%); pooled over the 85 runs of this boot (40 of the
base, 45 of the refactor, including the refactor's runs as A in the `FULL`
gate below) the refactor is 12.1% faster on `threaded_port` and 9.9% on
`threaded_dynamic` (runs below 1.9 M/s: 47% against 68%), and
`latency_threaded` p99 is 2.7% lower. `latency_threaded`'s p99 was 10.4%
higher in the first 5-run gate, 21.7% lower in the 10-run gate and 9.9%
higher in the reverse one (where A2 drifted by 29%): noise.

`FULL` against `ON`, both the refactor, as built: A = `ON`, B = `FULL`
([A](benchmark-results/20261213-hardening-full-full-ab-on.json),
[B](benchmark-results/20261213-hardening-full-full-ab-full.json),
[A2](benchmark-results/20261213-hardening-full-full-ab-on-2.json)):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 16.445 M/s | 17.147 M/s | 16.215 M/s | +5.0% | -1.4% | 2.0 / 1.4 / 2.8% | 5 / 0 of 5 |
| fused_pipeline_nofacade | throughput | 23.786 M/s | 24.610 M/s | 23.837 M/s | +3.4% | +0.2% | 1.2 / 2.8 / 2.4% | 4 / 1 of 5 |
| fused_pipeline_strings | throughput | 5.446 M/s | 5.619 M/s | 5.393 M/s | +3.7% | -1.0% | 1.9 / 2.1 / 2.2% | 5 / 0 of 5 |
| threaded_port | throughput | 5.338 M/s | 4.993 M/s | 4.192 M/s | +4.8% | -21.5% | 26.5 / 10.0 / 26.7% | 1 / 0 of 5 |
| threaded_dynamic | throughput | 1.746 M/s | 1.778 M/s | 1.877 M/s | -1.8% | +7.5% | 11.3 / 18.2 / 19.4% | 1 / 2 of 5 |
| windowed_aggregate | throughput | 6.016 M/s | 6.495 M/s | 5.907 M/s | +8.9% | -1.8% | 6.8 / 4.9 / 4.3% | 4 / 1 of 5 |
| latency_fused | p90 | 150 ns | 168 ns | 192 ns | +1.8% | -28.0% | 21.6 / 19.0 / 6.0% | 1 / 0 of 5 |
| latency_threaded | p99 | 39.3 us | 36.2 us | 38.2 us | +6.6% | +2.7% | 22.0 / 13.7 / 19.4% | 4 / 0 of 5 |
| tcp_hop | throughput | 9.129 M/s | 9.039 M/s | 9.265 M/s | -1.7% | +1.5% | 4.9 / 3.1 / 1.8% | 2 / 3 of 5 |
| latency_tcp | p90 | 21.8 us | 22.5 us | 23.2 us | +0.1% | -6.6% | 7.7 / 14.8 / 4.6% | 2 / 2 of 5 |

As built, `FULL` is 3-5% *faster* on the fused benchmarks and 8.9% on
`windowed_aggregate`, although it runs 3-8% more instructions per tuple:
code placement, as in the first hardening gate
([above](#result-hardening-flags)). `tcp_hop` is 1.7% slower (3 of 5 runs
below both). With the layout held fixed (both runtimes built with
`-falign-functions=64 -falign-loops=32`, `ALIGN_FUNCTIONS=64 ALIGN_LOOPS=32`,
7 runs per install; raw results
[A](benchmark-results/20261213-hardening-full-aligned-ab-on.json),
[B](benchmark-results/20261213-hardening-full-aligned-ab-full.json),
[A2](benchmark-results/20261213-hardening-full-aligned-ab-on-2.json)):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 16.858 M/s | 17.337 M/s | 16.650 M/s | +3.5% | -1.2% | 1.7 / 1.2 / 2.9% | 7 / 0 of 7 |
| fused_pipeline_nofacade | throughput | 24.613 M/s | 25.423 M/s | 24.593 M/s | +3.3% | -0.1% | 3.6 / 1.6 / 3.1% | 7 / 0 of 7 |
| fused_pipeline_strings | throughput | 5.696 M/s | 5.865 M/s | 5.621 M/s | +3.6% | -1.3% | 2.2 / 1.9 / 2.1% | 6 / 0 of 7 |
| windowed_aggregate | throughput | 6.532 M/s | 6.458 M/s | 6.411 M/s | -0.2% | -1.8% | 1.8 / 2.7 / 5.2% | 2 / 2 of 7 |
| latency_fused | p90 | 138 ns | 136 ns | 183 ns | +15.3% | -32.6% | 20.7 / 20.0 / 20.5% | 4 / 2 of 7 |
| tcp_hop | throughput | 9.607 M/s | 9.220 M/s | 9.296 M/s | -2.5% | -3.2% | 10.2 / 2.1 / 4.2% | 1 / 5 of 7 |

and with the applications aligned too (`sc --cxx-flags` with the same two
flags, on both sides; raw results
[A](benchmark-results/20261213-hardening-full-aligned-apps-ab-on.json),
[B](benchmark-results/20261213-hardening-full-aligned-apps-ab-full.json),
[A2](benchmark-results/20261213-hardening-full-aligned-apps-ab-on-2.json)):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 16.675 M/s | 17.537 M/s | 16.559 M/s | +5.5% | -0.7% | 1.8 / 1.0 / 2.0% | 7 / 0 of 7 |
| fused_pipeline_nofacade | throughput | 24.296 M/s | 24.739 M/s | 24.847 M/s | +0.7% | +2.3% | 1.4 / 2.1 / 1.9% | 2 / 1 of 7 |
| fused_pipeline_strings | throughput | 5.813 M/s | 5.946 M/s | 5.642 M/s | +3.8% | -2.9% | 1.5 / 1.4 / 2.7% | 7 / 0 of 7 |
| windowed_aggregate | throughput | 5.174 M/s | 6.189 M/s | 5.388 M/s | +17.2% | +4.1% | 9.7 / 4.7 / 8.1% | 7 / 0 of 7 |
| tcp_hop | throughput | 9.693 M/s | 9.418 M/s | 9.832 M/s | -3.5% | +1.4% | 3.8 / 3.7 / 6.0% | 1 / 6 of 7 |

`FULL` stays faster on the fused benchmarks (0.7-5.5%) and on
`windowed_aggregate` (up to 17%, with A's CV at 9.7%) in all three layouts,
and `tcp_hop` is 1.7-3.5% slower in all three (3, 5 and 6 of its runs below
both A medians). Alignment does not hold this layout fixed: `endbr64` takes
the first 4 bytes of every function, so at `FULL` every function body sits 4
bytes later than at `ON` even when both start on a 64-byte boundary, and the
canaries change the code of the functions that have them. On
2026-12-12, before the TLS model and the refactor, the same comparison
measured `FULL` 4.5% *slower* on `fused_pipeline`
([above](#result-hardening-flags)). The direction of these timing differences
is a property of the code placement, not of the flags; the instructions per
tuple are not.

### Verdict

- **`FULL` is not free per tuple and stays opt-in.** After the refactor the
  runtime's per-tuple functions have no canaries left, but `FULL` still runs
  3.0-8.1% more instructions per tuple (52-122 instructions): CET's `endbr64`
  at every call and in every PLT stub (2.6-6.3%), which nothing can move out of
  line, and the stack protector in generated and window code (0.4-2.2%), which
  protects stack objects that the code really passes by reference. The A/B/A
  runs measured `FULL` faster on the fused and windowed benchmarks and
  1.7-3.5% slower on `tcp_hop`, in every layout tried; that is placement, and
  it went the other way on 2026-12-12. The default stays `ON`; the options for
  getting the rest are in [HARDENING.md](HARDENING.md#what-full-still-costs).
- **The refactor is kept.** At the default level it removes work from the
  hot path: 4-16% fewer instructions per tuple, the fused benchmarks 4-6%
  faster in every run, `latency_fused` p90 14% lower, `tcp_hop` +3%, the
  threaded benchmarks within their scatter (pooled 10-12% faster). Behaviour is
  unchanged: the moved code runs as before (trace messages keep their function,
  file and line through `APPTRC_AT`), and runtime-test (47/47), platform-test
  (198 run, 0 failed, 2 skipped), `tools/hashcheck` (same as Streams 6), the
  hello sample and the hardening and build option checks pass at `ON`, and
  the same runtime checks at `FULL`.

## Result: waking the dynamic model's idle threads

A scheduler thread of the dynamic threading model that found no work slept
with a timeout that grew tenfold each time, 1 ns up to 100 ms
(`ScheduledQueue::findWorkBlocking`), and new work did not wake it.
`mod/dynamic-wakeup` keeps the short sleeps (1 ns to 100 us) and makes the long
ones (from 1 ms on) end with the next push; it also closes a lost wakeup of
threaded ports (`ActiveQueue`). How both models schedule and wait, and what the
timeouts are for, is in [THREADING.md](THREADING.md).

**Result:** after an idle gap the first tuple reaches the operator after 30-90 us
instead of 2.5-47 ms (median and 90th percentile; up to 90 ms before), and a
pipeline at 27 tuples/s sees 54 us instead of 5.5 ms. A queued push gains four
instructions in a scheduled port, a direct call one, a threaded port's push two.
Idle CPU is unchanged. The fused benchmarks and `windowed_aggregate` lost 5-9% in
the first gate, with byte-identical code that only moved; with both runtimes
aligned they are within noise. `threaded_dynamic` was 25-32% faster in every gate
of the first build and within its scatter (-3.9% and +11.1%) with the final one:
its busy threads reach the changed code only a few times per run, and the gain
was placement. Its bimodality does not come from the long sleeps. Review found
that the first version woke a thread for pushes that called a port directly,
which every elastic PE does at first: 84% slower there; fixed (below).

### Method

- A = `modernization` at `227b0fa`, B = `926876f` (the runtime commits and the
  test), and after review B = `778e107` (the fix for direct calls, below, and the
  merges of `modernization`, which touch the Kubernetes and name service clients
  and the PE's SIGTERM handler, not the tuple path). Both built from scratch in worktrees with paths of the same
  length, in the same builder image; each install's own `sc` compiled the
  benchmark applications.
- A/B/A gates as in the sections above, one boot on 2026-12-13, pinned to CPUs
  1-3: all benchmarks with 5 runs per install, and `threaded_port`,
  `threaded_dynamic` and `latency_threaded` with 10 runs per install in both
  orders. During the gates a sampler read `/proc/<pid>/task/*/status` of every PE
  every 50 ms and kept the last voluntary context switch count of each thread.
- Diagnostic builds (not committed) counted, per scheduler thread, its sleeps by
  length and its waits for a push, and per threaded port the consumer's waits that
  timed out while the queue held work.
- Cachegrind as in the [build options](#method-1) section.

### What the scheduler threads do

In `threaded_dynamic` (10 million tuples, source, Functor, Filter, sink, two
scheduler threads) the source thread is busy all the time and is the
bottleneck. Each scheduler thread sleeps 17,000 to 30,000 times per run: nearly
all for 1 ns (a system call that ends within microseconds), 300-480 times for
10 ns, 20-46 times for 100 ns, and reaches the 1 ms step 2 to 5 times. The first
attempts at the fix, measured with 5 runs per install against A (quick runs, not
gates):

| B | `threaded_dynamic` (A: 1.55-2.32 M/s) | voluntary context switches per scheduler thread (A: 15,000-23,000) |
|---|---|---|
| wake on every push, no short sleeps (`fbc4a2d`) | 0.76-1.23 M/s | 150,000-295,000 (the source: 100,000, on the idle list's mutex) |
| poll the queues for 50 us, then wait for a push | 1.17-1.55 M/s | 10-95 |
| short sleeps up to 100 us, then wait for a push (the branch) | 1.93-2.52 M/s (A 1.89-2.64 in the same set) | 12,000-23,000 |

Waking a thread at every push makes the producer pay a system call each time a
thread runs dry, which happens thousands of times per second. Polling keeps the
threads awake but reads the queue indexes and locks that the producer writes
for every tuple, and eager consumers keep the queues nearly empty, so producer
and consumer contend for the same cache lines: the source's CPU time per tuple
rose from 500-690 to 645-850 ns. The short sleeps let work accumulate and be run in
batches; they stay.

Slow runs have more context switches (base: median 21,000 per scheduler thread
in runs below 1.9 M/s, 12,000 at 1.9 M/s or more), but these are the 1 ns
sleeps, which end by themselves, and in slow runs every thread spends more CPU per
tuple (the source 532 against 374 ns in the fastest run of the same install): the
slow mode is not a matter of threads sleeping while work waits.

### Latency after idle gaps, and idle CPU

The test of [THREADING.md](THREADING.md#test) (bursts of 1 to 400 tuples with
gaps of 0.2, 2 and 20 ms; latency of the first tuple of each burst), and a run of
the same application at 27 tuples/s (one tuple, then a gap of 1, 10 or 100 ms),
and with the source idle for 30 s; CPU time and context switches over 20 s:

| application | A: first tuple p50 / p90 / max | B: first tuple p50 / p90 / max |
|---|---|---|
| dynamic, 3 threads | 2.5-15.4 ms / 39-47 ms / 67-90 ms | 43-48 us / 79-88 us / 0.2-1.2 ms |
| dynamic, elastic | 8 us / 24.6 ms / 47 ms | 30 us / 71 us / 227 us |
| threaded ports | 53-58 us / 75-91 us / 0.2-0.3 ms | 49-54 us / 73-77 us / 0.25-0.6 ms |
| dynamic, 27 tuples/s | 5.5 ms / 8.8 ms / 16 ms | 54 us / 166 us / 435 us |

| dynamic, 3 threads, 20 s | A: process CPU, context switches per thread | B |
|---|---|---|
| source idle | 0.30% of a CPU, 202 | 0.35%, 201 |
| 27 tuples/s | 0.70%, 1,118-1,201 | 0.90%, 1,718-1,973 |

The elastic application starts with its queues off (direct calls), hence A's
low median there. At 27 tuples/s B's threads wake for every tuple and then go
through their short sleeps again: 0.2% of a CPU more.

Threaded ports: with the counters, the consumer's waits that timed out with work
queued (the producer had seen the one item still being processed and not
signalled) numbered 16, 943 and 1 in three `threaded_port` runs and 66, 130 and
908 in three `latency_threaded` runs of 250,000 tuples, each costing about 50 us
(100 ns timeout, 50 us timer slack). With the change: 0, 1 and 3, and 56, 68 and 31,
for all but at most one per run with the producer's signal arriving as the timer
fired. `latency_threaded`'s percentiles did not change measurably (pooled p99
37.2 against 36.9 us; its p99.9, 430-510 us, is set by preemption).

### Elastic mode: no wakeup for direct calls

With `elastic=true`, the default, every scheduled port starts with its queue off:
its producer calls the operator directly, and the scheduler threads have nothing
to do until the adaptation turns queues on (10 s at the earliest, and it may keep
them off). The first version of the change (`926876f`) checked the idle list after
every push, direct calls included: each tuple then woke an idle thread, which
found no work and went back on the list, and the next push woke it again. Review
found it; the gates above did not, since `threaded_dynamic` runs with elasticity
off. Now `SPSCEnforcer::push` checks the idle list only when it queued the item.
The `threaded_dynamic` graph with `elastic=true` (two threads, 20 million tuples,
under 10 s, so that every port stays a direct call; not a benchmark of the
harness), 5 runs of each, alternating:

| build | throughput | CPU per tuple | voluntary context switches per scheduler thread |
|---|---|---|---|
| base | 18.6-19.3 M/s | 52-54 ns | 18-20 |
| first version (`926876f`) | 1.50-3.09 M/s | 710-1,444 ns | 553,655-662,158 |
| base (again) | 17.9-19.9 M/s, median 19.1 | 50-56 ns | 18-21 |
| fixed (`778e107`) | 18.7-19.4 M/s, median 19.0 | 52-56 ns | 16-21 |

The fixed build's direct call runs the same instructions in `SPSCEnforcer::push`
as the base (100.0 per tuple in both) plus one in the caller, which passes the
idle count's address: 864.4 against 861.7 instructions per tuple for the whole
process outside the JVM.

The suite now runs this case as `threaded_elastic`, and `926876f` fails its gate
by 78% ([below](#result-elastic-benchmarks)).

### Gates

A = base, B = branch (raw results
[A](benchmark-results/20261213-dynamic-wakeup-ab-base.json),
[B](benchmark-results/20261213-dynamic-wakeup-ab-wakeup.json),
[A2](benchmark-results/20261213-dynamic-wakeup-ab-base-2.json)):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 17.334 M/s | 16.130 M/s | 17.394 M/s | -7.1% | +0.3% | 2.0 / 2.6 / 3.4% | 0 / 5 of 5 |
| fused_pipeline_nofacade | throughput | 25.210 M/s | 23.950 M/s | 24.990 M/s | -4.6% | -0.9% | 2.0 / 1.0 / 2.1% | 0 / 5 of 5 |
| fused_pipeline_strings | throughput | 5.715 M/s | 5.690 M/s | 5.677 M/s | -0.1% | -0.7% | 1.0 / 1.6 / 1.4% | 1 / 2 of 5 |
| threaded_port | throughput | 5.045 M/s | 5.062 M/s | 6.198 M/s | -9.9% | +22.9% | 20.1 / 5.9 / 19.3% | 0 / 2 of 5 |
| threaded_dynamic | throughput | 1.660 M/s | 1.825 M/s | 1.687 M/s | +9.0% | +1.7% | 28.4 / 19.2 / 26.7% | 4 / 1 of 5 |
| windowed_aggregate | throughput | 6.575 M/s | 5.914 M/s | 6.431 M/s | -9.1% | -2.2% | 6.6 / 4.8 / 7.0% | 0 / 4 of 5 |
| latency_fused | p90 | 187 ns | 198 ns | 203 ns | -1.5% | -8.6% | 5.5 / 1.0 / 4.1% | 0 / 0 of 5 |
| latency_threaded | p99 | 33.9 us | 36.4 us | 36.7 us | -3.0% | -8.2% | 12.2 / 4.4 / 12.8% | 0 / 1 of 5 |
| tcp_hop | throughput | 9.709 M/s | 9.523 M/s | 9.905 M/s | -2.9% | +2.0% | 3.3 / 3.9 / 3.8% | 1 / 3 of 5 |
| latency_tcp | p90 | 19.6 us | 20.1 us | 20.3 us | -1.2% | -3.5% | 9.6 / 6.4 / 6.2% | 0 / 1 of 5 |

The threaded benchmarks, 10 runs per install, A = base, B = branch
([A](benchmark-results/20261213-dynamic-wakeup-threaded-ab-base.json),
[B](benchmark-results/20261213-dynamic-wakeup-threaded-ab-wakeup.json),
[A2](benchmark-results/20261213-dynamic-wakeup-threaded-ab-base-2.json)):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| threaded_port | throughput | 4.581 M/s | 5.499 M/s | 4.886 M/s | +16.2% | +6.6% | 26.3 / 17.9 / 9.5% | 9 / 1 of 10 |
| threaded_dynamic | throughput | 1.666 M/s | 2.005 M/s | 1.529 M/s | +25.5% | -8.3% | 20.1 / 13.6 / 24.4% | 9 / 0 of 10 |
| latency_threaded | p99 | 38.0 us | 39.6 us | 36.6 us | -6.0% | +3.6% | 26.4 / 137.8 / 12.7% | 4 / 5 of 10 |

and in the reverse order, A = branch, B = base, so here B's losses are the
branch's gains
([A](benchmark-results/20261213-dynamic-wakeup-threaded-rev-ab-wakeup.json),
[B](benchmark-results/20261213-dynamic-wakeup-threaded-rev-ab-base.json),
[A2](benchmark-results/20261213-dynamic-wakeup-threaded-rev-ab-wakeup-2.json)):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| threaded_port | throughput | 6.641 M/s | 5.082 M/s | 5.198 M/s | -14.2% | -21.7% | 20.2 / 12.4 / 24.6% | 0 / 6 of 10 |
| threaded_dynamic | throughput | 2.375 M/s | 1.671 M/s | 2.078 M/s | -25.0% | -12.5% | 9.9 / 16.1 / 17.3% | 0 / 8 of 10 |
| latency_threaded | p99 | 33.0 us | 43.0 us | 40.5 us | -17.1% | -22.6% | 28.1 / 26.5 / 64.5% | 1 / 5 of 10 |

Pooled over the 75 runs of this boot (40 of the base, 35 of the branch):

| benchmark | base: median, CV | branch: median, CV | branch |
|---|---|---|---|
| `threaded_dynamic` | 1.66 M/s, 21.6% | 2.10 M/s, 15.7% | +26.8% |
| `threaded_dynamic`, runs below 1.9 M/s | 75% | 34% | |
| `threaded_dynamic`, quartiles | 1.48 / 1.66 / 1.92 M/s | 1.82 / 2.10 / 2.39 M/s | |
| `threaded_dynamic`, voluntary context switches per scheduler thread | median 20,500 (8,500-37,300) | 19,200 (11,700-32,500) | |
| `threaded_port` | 5.01 M/s, 19.1% | 5.48 M/s, 20.8% | +9.4% |
| `latency_threaded` p99 | 37.2 us, 22.8% | 36.9 us, 109% | +0.9% |

`threaded_dynamic` was faster in every gate of this build: +25.5%, the base 25.0%
slower in the reverse gate (9 of 10 and 8 of 10 runs beyond both medians), and
+32.3% with both runtimes aligned (below), with its slow mode rarer. Its busy
threads reach the changed wait 2 to 5 times per run and sleep as often as before;
the push gains three instructions, and the scheduler's objects gained members.
With the final build (`778e107`), 10 runs per install in both orders
([A](benchmark-results/20261213-dynamic-wakeup-final-td-ab-base.json),
[B](benchmark-results/20261213-dynamic-wakeup-final-td-ab-wakeup.json),
[A2](benchmark-results/20261213-dynamic-wakeup-final-td-ab-base-2.json);
reverse: [A](benchmark-results/20261213-dynamic-wakeup-final-td-rev-ab-wakeup.json),
[B](benchmark-results/20261213-dynamic-wakeup-final-td-rev-ab-base.json),
[A2](benchmark-results/20261213-dynamic-wakeup-final-td-rev-ab-wakeup-2.json)),
A = base, B = branch:

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| threaded_dynamic | throughput | 1.802 M/s | 1.786 M/s | 1.916 M/s | -3.9% | +6.3% | 16.5 / 12.1 / 20.2% | 4 / 5 of 10 |

A = branch, B = base:

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| threaded_dynamic | throughput | 2.005 M/s | 1.729 M/s | 1.886 M/s | -11.1% | -5.9% | 16.0 / 20.0 / 22.0% | 3 / 6 of 10 |

Pooled (30 runs each): 1.81 against 1.92 M/s (+6.4%), CV 19.4% and 17.0%, runs
below 1.9 M/s 60% and 46%, voluntary context switches per scheduler thread median
17,700 and 18,600. The gain of the first build is gone: it was placement, not the
wakeup.

The fused benchmarks and `windowed_aggregate` lost 5-9% in the first gate (every
run below both A medians). They do not use either queue, and the code they run
is byte-identical: `PortSignal::submit(Tuple&)`, `Operator::submit` and
`OperatorTracker::setCurrentOperator` have the same instructions, but every one
of them moved (by 3.8-5.7 KB, to different offsets within a cache line, and the
functions of `PortSignal.cpp` in a different order), because `ScheduledQueue.cpp`
and the threaded port's submit grew.

With both runtimes built with `ALIGN_FUNCTIONS=64 ALIGN_LOOPS=32`
(every function at a 64-byte boundary, so the hot functions sit at the same
offsets within their cache lines on both sides), A = base, B = branch, 5 runs per
install ([A](benchmark-results/20261213-dynamic-wakeup-aligned-ab-base.json),
[B](benchmark-results/20261213-dynamic-wakeup-aligned-ab-wakeup.json),
[A2](benchmark-results/20261213-dynamic-wakeup-aligned-ab-base-2.json)):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 15.965 M/s | 16.095 M/s | 16.209 M/s | +0.0% | +1.5% | 2.2 / 2.2 / 1.2% | 2 / 1 of 5 |
| fused_pipeline_nofacade | throughput | 23.959 M/s | 23.838 M/s | 23.536 M/s | +0.4% | -1.8% | 1.1 / 0.9 / 1.4% | 2 / 0 of 5 |
| fused_pipeline_strings | throughput | 5.464 M/s | 5.572 M/s | 5.429 M/s | +2.3% | -0.6% | 1.5 / 1.5 / 0.5% | 5 / 0 of 5 |
| threaded_port | throughput | 5.219 M/s | 5.450 M/s | 5.125 M/s | +5.4% | -1.8% | 12.0 / 13.0 / 13.7% | 5 / 0 of 5 |
| threaded_dynamic | throughput | 1.885 M/s | 2.386 M/s | 1.723 M/s | +32.3% | -8.6% | 13.5 / 20.7 / 13.0% | 3 / 0 of 5 |
| windowed_aggregate | throughput | 6.223 M/s | 6.274 M/s | 6.335 M/s | -0.1% | +1.8% | 6.0 / 7.6 / 1.4% | 2 / 2 of 5 |
| latency_fused | p90 | 208 ns | 210 ns | 216 ns | +0.9% | -3.8% | 4.8 / 6.5 / 6.8% | 2 / 2 of 5 |
| latency_threaded | p99 | 50.3 us | 41.5 us | 79.5 us | +36.1% | -58.1% | 23.4 / 9.2 / 96.1% | 5 / 0 of 5 |
| tcp_hop | throughput | 9.117 M/s | 9.319 M/s | 9.015 M/s | +2.8% | -1.1% | 3.4 / 1.6 / 0.7% | 5 / 0 of 5 |
| latency_tcp | p90 | 22.9 us | 20.7 us | 23.1 us | +9.9% | -1.2% | 9.4 / 10.1 / 13.2% | 3 / 1 of 5 |

Aligned, the fused benchmarks, `windowed_aggregate` and `latency_fused` are
within 0.0-2.3% of the base (`fused_pipeline_strings` +2.3%, 5 of 5 runs above),
`tcp_hop` +2.8%: the losses of the first gate were placement. `threaded_dynamic` is
again faster; `latency_threaded`'s p99 differs by 36% with A2 drifting by 58%.

### Instructions per tuple

Outside the JVM, two tuple counts, the difference per tuple (`threaded_dynamic`:
0.5 and 1 million tuples):

| benchmark | base | branch | where |
|---|---:|---:|---|
| `fused_pipeline` | 989.9 | 989.6 | identical |
| `threaded_port` | 1199.0 | 1191.1 | `PortSignal::submitToActiveQueue` 69.0 → 71.0 (the compare and branch); the rest is how the two threads interleave under Valgrind (about 60 instructions between two builds of the same code, see above) |
| `threaded_dynamic` | 1916.6 | 1922.4 | `PortSignal::submitToScheduledPort` 80.0 → 88.6: three instructions (load, test, branch) for each of the 2.86 pushes per tuple |
| `threaded_dynamic`, final (`778e107`) | 1916.6 | 2033.5 | the idle check moved into `SPSCEnforcer::push` (257.0 → 266.8, 3.4 per push) and the caller passes one more argument (80.0 → 83.0); the total differs because under Valgrind the source thread happened to run nearly all the work itself (`reSchedule` 150.0 → 320.0, `execute` and `schedule` near 0), which costs TLS lookups |
| `threaded_dynamic` graph, elastic, ports called directly | 861.7 | 864.4 | `SPSCEnforcer::push` 100.0 in both; one more argument in the caller |

### Correctness

runtime-test 47/47, under ASan+UBSan and TSan 46/46 (CI), platform-test, the hello
sample and `tools/hashcheck` as before. `make threading-test` passes in CI, and ran
200 times in a row locally (dynamic and threaded ports, 400 runs, while other
builds ran): every tuple arrived, in order, in every run; first-tuple latency
median 49 us (dynamic) and 58 us (threaded ports), at most 7.9 and 10.1 ms in a
single burst. With the 100 ms cap on an idle wait raised to an hour (a local
build), so that only a push could end it, 200 more runs of the dynamic application
all completed, in order (first-tuple latency p90 at most 115 us, at most 5.0 ms
in a single burst). These loops ran on `926876f`; on the final build the test ran
50 times (dynamic and threaded ports) and the elastic application 5 times, all
complete and in order (p90 at most 117, 183 and 91 us).

### Verdict

- **Merge.** Idle scheduler threads are woken by new work: the latency of the
  first tuples after an idle gap drops from milliseconds (up to 90 ms) to tens of
  microseconds, at four instructions per queued push and no fence or system call
  while threads are busy. Idle CPU is unchanged; at a low rate 0.2% of a CPU more.
- **Which timeouts stay, and why.** The short sleeps (1 ns to 100 us) batch work
  in busy pipelines; without them `threaded_dynamic` lost 25-50%. The 100 ms cap
  on an idle wait keeps thread elasticity's runnable check and suspension working.
  A threaded port's backoff remains the backstop for a case the producer's check
  does not cover.
- **Direct calls wake no one.** With elasticity's queues off, the fixed build runs
  as fast as the base (19.0 against 19.1 M/s), where the first version ran at 1.5-3.1.
- **The bimodality of `threaded_dynamic` remains** and does not come from the
  sleeps; see [HANDOFF.md](HANDOFF.md) for what to try next. (It came from false sharing:
  [Result: scheduler false sharing](#result-scheduler-false-sharing).)

## Result: elastic benchmarks

`threaded_dynamic` runs with `elastic=false`, so no gate could see that the first
version of `mod/dynamic-wakeup` (`926876f`) woke an idle scheduler thread for every
push that called a port directly, which is what every elastic PE does at first
([above](#elastic-mode-no-wakeup-for-direct-calls)). `mod/bench-elastic` adds two
benchmarks with elasticity on, the default of `@threading(model = dynamic)`, and the
`scheduler` set ([Benchmark sets](#benchmark-sets)) that runs them with the other
threading benchmarks:

- **`threaded_elastic`** (sets `default` and `scheduler`): the `threaded_dynamic`
  graph with `elastic=true`. The elastic port adapter starts every scheduled port
  with its queue off, so the source thread calls Functor, Filter and sink through
  `SPSCEnforcer::push` and the two scheduler threads have nothing to do; 30 million
  tuples end well before the first adaptation, 10 s after the PE starts. Each
  scheduler thread wakes 27 to 30 times per run (its 100 ms idle timeout) and uses
  no measurable CPU; the source thread spends 72 ns per tuple (13.9 M/s), against
  about 60 ns for `fused_pipeline` (same graph and tuples, manual threading; 16-17
  M/s in the gates above): the difference is the scheduled port's direct call, its
  producer lock and checks. (The 19 M/s measured in review were with regular tuples;
  like `threaded_dynamic`, the benchmark is built with `-k`, facade tuples.)
  Gated on throughput and on CPU time per tuple, which catches scheduler threads
  that poll or are woken for nothing even where they do not slow the source down.
- **`elastic_adapt`** (set `scheduler`): source -> three `Work` operators (each
  spends about 2 us per tuple in `burn()`, a mixing loop) -> sink, `threads = 2`,
  elastic, 8.5 million tuples, about 26 s per run. The adaptation, as traced in a
  run of 113 s (throughput in source tuples per second):

  | time | adaptation | throughput |
  |---|---|---:|
  | 0-10 s | every queue off: the source thread runs the three operators and the sink | 0.17 M/s |
  | 10 s | turns on the queues of the three `Work` operators (the heaviest group) | 0.41-0.46 M/s, 3 CPUs busy |
  | 20 s | keeps them (more than 5% better) and turns on the sink's queue | same |
  | 30 s | turns the sink's queue off again (no gain) | same |
  | 50 s | thread elasticity: stays at 2 threads | same |
  | 60 s | thread elasticity: 3 threads | 0.30 M/s |
  | 70-80 s | tries the sink's queue again | |
  | 100 s | back to 2 threads | |

  The warm-up (3 million tuples) ends at about 13 s and the run at about 26 s, so the
  timed interval measures the configuration the adaptation chose and includes its
  step at 20 s. A runtime whose adaptation leaves the queues off would measure
  about 0.17 M/s; one whose scheduler threads do not pick up the queued work, less.
  It does not see what happens in the first 10 s: that is `threaded_elastic`'s job.
  The warm-up and the count are tuple counts sized for this machine (about
  0.17 M/s before the adaptation): on a machine twice as fast the warm-up would
  end before 10 s and the timed interval would include the unadapted start. Check
  the adaptation's log on a new machine and scale both with `--scale` so that the
  warm-up still ends after the first adaptation.
  (With 100 rounds per operator, about 0.3 us, the queues did not pay off, and the
  adaptation turned them off again at 20 s.)

The third thread at 60 s cost 35% for 40 s: the dynamic model's maximum is the
number of CPUs the PE may use (3 here), and the source thread already keeps one of
them busy. It is outside the benchmark's window. Since `mod/sched-sharing` thread
elasticity adds threads only for CPUs that the PE leaves idle, and no longer tries it; see
[Thread elasticity's limit](#thread-elasticitys-limit).

### Stability

Three sets of 10 runs of the modernization install (`3c34491`) on 2026-12-13,
pinned to CPUs 1-3, idle machine; "largest gap" is the largest difference between
two neighbouring runs when sorted, a sign of two modes when it is large:

| benchmark | metric | medians of the 3 sets | CV of the 3 sets | all 30 runs: median, CV, range | largest gap | bimodal |
|---|---|---|---|---|---:|---|
| `threaded_elastic` | throughput | 13.67, 14.01, 13.86 M/s | 1.7, 1.4, 1.8% | 13.86 M/s, 1.7%, 13.34-14.25 | 0.9% | no |
| `threaded_elastic` | CPU/tuple | 73.0, 71.4, 72.2 ns | 1.6, 1.4, 1.7% | 72.2 ns, 1.7%, 70-75 | | no |
| `elastic_adapt` | throughput | 0.433, 0.461, 0.437 M/s | 4.0, 3.5, 3.0% | 0.440 M/s, 4.0%, 0.417-0.477 | 1.3% | no |

`threaded_elastic` is as steady as the fused benchmarks: with a CV under 2% the gate's
limit is about 7.5%. `elastic_adapt` spreads evenly over ±7% and two sets of the same
install differed by 5.2%, so its limit is about 10%: enough for its purpose (an
adaptation that keeps the queues off costs 60%), too wide for small changes of the
queues' cost, which `threaded_dynamic` measures. For comparison, in the same sets
`threaded_dynamic` had a CV of 25.7% and 7.6%, `threaded_port` 17.5% and 14.2%.

### The gate catches `926876f`

A = `modernization` at `3c34491`, B = `926876f` (the version that woke a thread for
every direct call), A2 = A again; both built from scratch (Release, default
options) in worktrees with paths of the same length, each install's own `sc`
compiling the applications; `run.sh --set scheduler --reps 10 --cpus 1-3`, one boot,
idle machine (load 0.37 at the start). Raw results:
[A](benchmark-results/20261213-bench-elastic-ab-modernization.json),
[B](benchmark-results/20261213-bench-elastic-ab-926876f.json),
[A2](benchmark-results/20261213-bench-elastic-ab-modernization-2.json).

| benchmark | metric | A | B (`926876f`) | A2 | B vs A (limit) | A2 vs A (limit) |
|---|---|---:|---:|---:|---|---|
| threaded_elastic | throughput | 14.005 M/s | 3.105 M/s | 13.859 M/s | **-77.8% (25.1%): REGRESSION** | -1.0% (7.2%): ok |
| threaded_elastic | CPU/tuple | 71.4 ns | 722.3 ns | 72.2 ns | **+911.9% (32.2%): REGRESSION** | +1.2% (7.2%): ok |
| threaded_dynamic | throughput | 1.896 M/s | 1.710 M/s | 1.897 M/s | -9.8% (33.3%): ok | +0.0% (31.8%): ok |
| threaded_port | throughput | 5.409 M/s | 5.506 M/s | 5.316 M/s | +1.8% (31.4%): ok | -1.7% (27.5%): ok |
| latency_threaded | p99 | 42.8 us | 57.8 us | 47.0 us | +35.2% (43.3%): ok | +9.8% (43.4%): ok |
| elastic_adapt | throughput | 0.461 M/s | 0.444 M/s | 0.437 M/s | -3.6% (9.2%): ok | -5.2% (9.6%): ok |

`compare.py`: **FAIL** for B against A, **PASS** for A2 against A. In B's
`threaded_elastic` runs (1.83-3.52 M/s, as in review: 1.50-3.09) each scheduler
thread switched context 661,000 to 732,000 times per run and used 7.7 to 13.4 s of
CPU, against 27 to 30 times and no CPU in A; B's source thread switched 8,000 to
37,000 times (A: 0 or 1), waiting for the mutexes of the wakeup. B's limit is wide
because its own runs scatter (CV 20%). The other benchmarks pass, as they should:
`threaded_dynamic` has no direct calls, and in `elastic_adapt` B's slow first 10 s
(450,000 to 600,000 context switches per scheduler thread, runs about 5 s longer)
fall into the warm-up, after which both builds run the same code.

## Result: fewer heap allocations per tuple

After `mod/build-opts` and `mod/hardening-full`, `malloc` and `free` were the
largest per-tuple cost outside the operators' own work. `mod/tuple-alloc`
counted every heap allocation per tuple in the default set, attributed each to
its owner, and removed the ones that need not happen, in three changes, each
gated on its own:

1. **Facade tuples keep their data in the tuple object** (`facade_tuple_h.cgt`,
   generated code): a facade tuple (`sc -k`) allocated its data buffer in every
   constructor. 2 of 2 allocations per tuple in the fused, threaded, latency
   and TCP benchmarks, 2 of 4 in `windowed_aggregate`.
2. **`rstring` and `list` can be moved; tuples take string and list attributes
   by value** (`String.h`, `List.h`, `tuple_h.cgt`): a concatenation was copied
   into an `rstring` and again into the tuple. 2 of 9 in
   `fused_pipeline_strings`.
3. **Sliding windows with a count trigger allocate no node per tuple**
   (`StarCountSlidingWindowImpl.h`, window template compiled into applications):
   1 of 4 in `windowed_aggregate`.

The runtime's own per-tuple code (ports, queues, punctuation, metrics, the
operator tracker, the transport) allocates nothing in any of the benchmarks.
What is left: 7 allocations per tuple in `fused_pipeline_strings` (5 of them
in the benchmark's source: a list literal and a string copy, 2 in the Functor:
the concatenation and the list it copies) and 1 in `windowed_aggregate` (the
copy of each tuple that the window keeps).

**Result:** allocations per tuple fall from 2 to 0 in the fused, threaded,
latency and TCP benchmarks, from 9 to 7 in `fused_pipeline_strings` and from 4
to 1 in `windowed_aggregate`; instructions per tuple by 34% in
`fused_pipeline`, 27% in `threaded_port`, 24% in `windowed_aggregate` and 14%
in `fused_pipeline_strings`. Throughput, A/B/A for each change:
`fused_pipeline` +47%, `threaded_port` +68%, `threaded_elastic` +37% (27% less
CPU per tuple), `latency_fused` 20% lower p90 (facade tuples);
`fused_pipeline_strings` +17-21% (moves); `windowed_aggregate` +11% (facade
tuples) and +28% (window). No benchmark got slower: the first gate of the moves
showed two fused benchmarks 5-6% slower at the same instruction count, and with
aligned builds neither is. mimalloc was not adopted here: preloaded, it aborted every PE at the start of its
JVM, which the runtime loaded with `RTLD_DEEPBIND` (measured without that flag:
`fused_pipeline_strings` +32%, memory +2-3%; [below](#a-faster-allocator-mimalloc-not-adopted)).
`mod/deepbind-mimalloc` removed the flag and made mimalloc the default
([result](#result-the-jvm-without-rtld_deepbind-and-mimalloc)).

### Method

- **Allocation counts**: Callgrind (Valgrind 3.22.0) with
  `--separate-callers12=malloc` (and `free`, `realloc`, `calloc`), which
  records the call chain of every allocation. Each benchmark's native PE ran
  under Callgrind at two tuple counts, as in the Cachegrind measurements
  above, and the difference is divided by the difference in tuples; the JVM
  ran in interpreter mode (`-Xint`). "Instructions per tuple" are Callgrind's
  instruction counts (the same as Cachegrind's) without the JVM (`libjvm.so`
  and the other libraries under `/usr/lib/jvm`, and the interpreter's
  generated code). The fused benchmarks, `fused_pipeline_strings`,
  `windowed_aggregate` and `threaded_port` (±60 instructions, see above)
  reproduce to a few instructions; in `threaded_dynamic`, `threaded_elastic`,
  the latency and the TCP benchmarks the count depends on how the threads
  interleave under Valgrind (in one base run of `threaded_elastic`, 117
  instructions per tuple went to rescheduling in the scheduled queue, none in
  the other runs), so for them only the allocation counts are exact.
- **Installs**: the base is `modernization` at `d22feeb`, built in the
  branch's worktree (Release, default options, the builder image of 2026-12-12 22:18 UTC),
  then each change on top, in the same worktree. Changes 1 and 3 touch only a
  code generator template and an installed window header: their installs have
  byte-identical runtime libraries, so the gates of those two compare only the
  applications. Change 2 changes runtime headers, so its runtime was rebuilt.
  Each install's own `sc` compiled the benchmark applications.
- **Gates**: A/B/A as in the sections above, pinned to CPUs 1-3, 5 runs per
  install, the default set, idle machine; A, B and A2 of a gate always in one
  boot. The gates of the three changes ran on 2026-12-13 (a 2.30 GHz Xeon), the
  aligned and the allocator gates on 2026-12-14 after a reboot (2.10 GHz). Raw
  results in `benchmark-results/2026121[34]-tuplealloc-*.json`.

### Inventory: allocations per tuple at `d22feeb`

| benchmark | mallocs per tuple | instructions per tuple in `malloc`/`free` (of all) | where |
|---|---:|---:|---|
| `fused_pipeline` | 2 | 320 (of 1012) | generated code: the data buffers of the source's tuple literal (`Custom`) and of the Functor's output tuple (facade tuples) |
| `fused_pipeline_nofacade` | 0 | 0 (of 648) | typed tuples of fixed-size attributes live on the stack |
| `fused_pipeline_strings` | 9 | 1417 (of 2878) | source (benchmark SPL, generated code): the list literal `[k, k+1, k+2, k+3]` 3 (the vector grows to 1, 2 and 4 elements: the code generator emits `list<T>().add(a).add(b)...`) and 1 (its copy into the tuple), the 22-character name 1 (the tuple's own copy); Functor (generated code, runtime header): `name + "/f"` 1, its copy into an `rstring` 1 (`rstring` had no move constructor), its copy into the output tuple 1 (the tuple constructor took a `const &`), the copy of `vals` 1 |
| `threaded_port`, `threaded_dynamic`, `threaded_elastic` | 2 | 320 | as `fused_pipeline`; the queues (the threaded port's in `Wait` mode, the scheduled ports') assign tuples into preallocated slots and allocate nothing |
| `windowed_aggregate` | 4.02 | 649 (of 2201) | source tuple literal 1, Aggregate's output tuple 1 (facade data); the window's per-partition trigger counter 1 (`std::unordered_map::insert` of a pair allocates the node before it finds the key, runtime window template); the copy of the tuple the window keeps 1 (generated Aggregate code: `new` of the projected tuple); `std::deque` blocks 0.02 |
| `latency_fused`, `latency_threaded` | 2 | 319 | as `fused_pipeline` |
| `tcp_hop`, `latency_tcp` | sender 1, receiver 0 | sender 160 | the sender's source tuple literal (facade data); `TCPSink` serializes into its buffer and `TCPSource` deserializes into one tuple it keeps, without allocating |

Every allocation but the window's copies is freed before the tuple's
processing returns, by the thread that made it.

### The changes

**1. Facade tuples** (`8c4f0bc`). The data buffer (a type byte, then the
attributes) is a 16-byte aligned array member of the tuple object, so
constructing, copying or destroying a facade tuple allocates nothing; tuples
whose data is larger than 1024 bytes (only possible with large bounded
collections) still allocate it, to keep tuples on the stack small. The data's
layout, which the network and checkpoint formats, the PE's receive path
(`adopt`) and Java operators (`getSerializedDataPtr`) use, is unchanged. The
default constructor zeroes the data, which was indeterminate before and which
`reset()` copied (GCC warned about it once the data was on the stack). Thread
safety: the storage belongs to the tuple object exactly as the heap buffer did.

**2. `rstring` and `list` moves** (`66f4bba`). `rstring` and `list` declare
their copy operations, so the compiler gave them no move operations, and every
temporary was copied: `rstring + rstring` built a `std::string` and copied it
into the `rstring` it returns. Both now have a move constructor and move
assignment, `rstring` can take over a `std::string` and `list` a `std::vector`,
and the generated typed tuples take `rstring` and `list` attributes by value
in their attribute constructor and move them in (a temporary is moved, an
lvalue copied once, as before). Additions only: existing code compiles
unchanged; see [API-CHANGES.md](API-CHANGES.md#move-operations-tuple-constructors-and-facade-tuple-layout)
for source and binary compatibility. It also makes every other `rstring`
concatenation in user code one allocation cheaper.

**3. Count triggers of sliding windows** (`857f756`).
`StarCountSlidingWindowImpl::trigger` counts tuples per partition with
`try_emplace`, which allocates a node only for a new partition, instead of
`insert(std::make_pair(partition, 0))`.

What `sc` generates and what tuples look like on the wire, in checkpoints and to
Java operators is otherwise unchanged; `make tuples-test` (new, in CI) compiles
every standard operator that builds, copies or keeps tuples with typed and with
facade tuples and compares their output with that of the base (identical, 1260
lines).

### Instructions and allocations per tuple

Instructions per tuple without the JVM / mallocs per tuple; "+" means with the
changes before it:

| benchmark | base `d22feeb` | 1. facade tuples | + 2. moves | + 3. window (`857f756`) | change |
|---|---:|---:|---:|---:|---:|
| `fused_pipeline` | 1012 / 2 | 666 / 0 | 666 / 0 | 666 / 0 | -34.2% |
| `fused_pipeline_nofacade` | 648 / 0 | = | 648 / 0 | 646 / 0 | -0.3% |
| `fused_pipeline_strings` | 2878 / 9 | 2868 / 9 | 2467 / 7 | 2462 / 7 | -14.4% |
| `threaded_port` | 1261 / 2 | 903 / 0 | = | 922 / 0 | -26.9% |
| `threaded_dynamic` | - / 2 | = | = | - / 0 |  |
| `threaded_elastic` | - / 2 | = | = | - / 0 |  |
| `windowed_aggregate` | 2201 / 4.02 | 1846 / 2.02 | 1839 / 2.02 | 1667 / 1.02 | -24.2% |
| `latency_fused` | - / 2 | - / 0 | = | - / 0 |  |
| `latency_threaded` | - / 2 | = | = | - / 0 |  |
| `tcp_hop` sender | - / 1 | - / 0 | = | - / 0 |  |
| `tcp_hop` receiver | - / 0 | - / 0 | = | - / 0 |  |

"=": not measured, the change does not touch the code this benchmark runs (the
applications are built from the same generated code, and changes 1 and 3 leave
the runtime libraries byte-identical). "-": the instruction count depends on
thread interleaving under Valgrind (see Method); the allocation counts are
exact. `threaded_port`'s count moves by about 60 between runs of the same code
(see above).

### Gates

Columns as in the sections above: "B vs A, A2" compares B's median with the mean
of the A and A2 medians, "A2 drift" A2's median with A's, both positive when
better; the last column counts B's runs better / worse than both the A and the
A2 median.

**1. Facade tuples**, A = base (`d22feeb`), B = `8c4f0bc`; the runtime libraries
are byte-identical, only the applications differ. Raw results
[A](benchmark-results/20261213-tuplealloc-facade-ab-base.json),
[B](benchmark-results/20261213-tuplealloc-facade-ab-facade.json),
[A2](benchmark-results/20261213-tuplealloc-facade-ab-base-2.json):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 15.032 M/s | 22.329 M/s | 15.299 M/s | +47.2% | +1.8% | 1.8 / 2.7 / 1.9% | 5 / 0 of 5 |
| fused_pipeline_nofacade | throughput | 22.507 M/s | 22.724 M/s | 22.654 M/s | +0.6% | +0.7% | 1.1 / 0.4 / 2.3% | 3 / 0 of 5 |
| fused_pipeline_strings | throughput | 5.270 M/s | 5.279 M/s | 5.290 M/s | -0.0% | +0.4% | 4.9 / 2.2 / 0.5% | 2 / 1 of 5 |
| threaded_port | throughput | 5.631 M/s | 9.485 M/s | 5.660 M/s | +68.0% | +0.5% | 10.2 / 15.2 / 12.9% | 5 / 0 of 5 |
| threaded_dynamic | throughput | 2.264 M/s | 2.140 M/s | 2.137 M/s | -2.8% | -5.6% | 13.0 / 16.3 / 13.8% | 2 / 2 of 5 |
| threaded_elastic | throughput | 12.886 M/s | 17.490 M/s | 12.741 M/s | +36.5% | -1.1% | 1.4 / 0.9 / 8.8% | 5 / 0 of 5 |
| threaded_elastic | CPU/tuple | 78 ns | 57 ns | 79 ns | +26.7% | -1.5% | 1.3 / 0.9 / 9.2% | 5 / 0 of 5 |
| windowed_aggregate | throughput | 5.341 M/s | 6.268 M/s | 5.920 M/s | +11.3% | +10.8% | 13.9 / 8.6 / 4.0% | 5 / 0 of 5 |
| latency_fused | p90 | 239 ns | 194 ns | 244 ns | +19.7% | -2.1% | 6.4 / 3.3 / 5.2% | 5 / 0 of 5 |
| latency_threaded | p99 | 40.0 us | 51.3 us | 54.7 us | -8.4% | -36.8% | 16.8 / 26.4 / 13.6% | 0 / 2 of 5 |
| tcp_hop | throughput | 8.683 M/s | 9.134 M/s | 8.768 M/s | +4.7% | +1.0% | 2.0 / 2.7 / 6.4% | 4 / 1 of 5 |
| latency_tcp | p90 | 27.9 us | 23.1 us | 28.6 us | +18.3% | -2.3% | 7.8 / 13.5 / 9.5% | 3 / 2 of 5 |

Every benchmark that builds facade tuples gains, in every run or 4 of 5:
`fused_pipeline` +47%, `threaded_port` +68%, `threaded_elastic` +37% with 27%
less CPU per tuple, `windowed_aggregate` +11%, `latency_fused` 20% lower p90,
`latency_tcp` 18% lower p90, `tcp_hop` +5%. `fused_pipeline_nofacade` and
`fused_pipeline_strings` (typed tuples, the same applications in A and B) are
unchanged; `threaded_dynamic` (-2.8%) and `latency_threaded` (A2 drifted by
-37%) are within their scatter. The threaded benchmarks gain more than their
instructions per tuple: each of their two threads allocated and freed a tuple
for every tuple. (A first run of this gate, whose first A overlapped Callgrind
runs, gave the same picture: +44%, +19%, +39%, +28% and +18% for the first five.)

**2. Moves**, A = `8c4f0bc`, B = `66f4bba`. The headers changed, so the runtime
was rebuilt; raw results
[A](benchmark-results/20261213-tuplealloc-strings-ab-facade.json),
[B](benchmark-results/20261213-tuplealloc-strings-ab-strings.json),
[A2](benchmark-results/20261213-tuplealloc-strings-ab-facade-2.json):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 21.940 M/s | 20.912 M/s | 22.165 M/s | -5.2% | +1.0% | 16.1 / 0.7 / 0.9% | 0 / 5 of 5 |
| fused_pipeline_nofacade | throughput | 22.612 M/s | 21.303 M/s | 22.657 M/s | -5.9% | +0.2% | 0.7 / 0.6 / 0.4% | 0 / 5 of 5 |
| fused_pipeline_strings | throughput | 5.287 M/s | 6.164 M/s | 5.287 M/s | +16.6% | -0.0% | 1.4 / 0.7 / 7.5% | 5 / 0 of 5 |
| threaded_port | throughput | 6.243 M/s | 7.374 M/s | 7.077 M/s | +10.7% | +13.4% | 27.2 / 13.3 / 23.8% | 3 / 2 of 5 |
| threaded_dynamic | throughput | 2.315 M/s | 2.236 M/s | 1.846 M/s | +7.5% | -20.2% | 13.1 / 12.6 / 22.6% | 2 / 0 of 5 |
| threaded_elastic | throughput | 17.496 M/s | 17.587 M/s | 17.755 M/s | -0.2% | +1.5% | 1.1 / 0.3 / 2.1% | 0 / 0 of 5 |
| threaded_elastic | CPU/tuple | 57 ns | 57 ns | 57 ns | -0.6% | +0.6% | 0.8 / 0.4 / 1.8% | 0 / 4 of 5 |
| windowed_aggregate | throughput | 7.361 M/s | 6.964 M/s | 7.033 M/s | -3.2% | -4.4% | 8.7 / 5.4 / 6.8% | 1 / 3 of 5 |
| latency_fused | p90 | 188 ns | 174 ns | 174 ns | +3.9% | +7.4% | 1.2 / 14.6 / 4.6% | 2 / 0 of 5 |
| latency_threaded | p99 | 51.9 us | 50.4 us | 74.1 us | +20.1% | -42.6% | 22.6 / 37.3 / 16.7% | 4 / 1 of 5 |
| tcp_hop | throughput | 9.248 M/s | 9.727 M/s | 9.135 M/s | +5.8% | -1.2% | 1.1 / 4.1 / 2.1% | 4 / 0 of 5 |
| latency_tcp | p90 | 26.9 us | 25.9 us | 23.5 us | -2.4% | +12.6% | 8.8 / 18.8 / 16.7% | 2 / 1 of 5 |

`fused_pipeline_strings` gains 17% in every run. `fused_pipeline` and
`fused_pipeline_nofacade` lost 5-6% in every run, with the same instructions
per tuple (666 and 648/646): the header change moved every function of the
runtime library (the hot ones by 4288 bytes, 3 KB more `.text`), the case the
merge rules ask to check with aligned builds. Both installs again with
`CMAKE_ARGS='-DALIGN_FUNCTIONS=64 -DALIGN_LOOPS=32'`, built from scratch in
worktrees with paths of the same length; raw results
[A](benchmark-results/20261214-tuplealloc-strings-aligned-ab-facade.json),
[B](benchmark-results/20261214-tuplealloc-strings-aligned-ab-strings.json),
[A2](benchmark-results/20261214-tuplealloc-strings-aligned-ab-facade-2.json):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 18.319 M/s | 19.069 M/s | 19.496 M/s | +0.9% | +6.4% | 2.2 / 1.2 / 6.3% | 0 / 0 of 5 |
| fused_pipeline_nofacade | throughput | 18.169 M/s | 19.788 M/s | 19.125 M/s | +6.1% | +5.3% | 7.8 / 2.5 / 3.0% | 5 / 0 of 5 |
| fused_pipeline_strings | throughput | 4.136 M/s | 5.255 M/s | 4.558 M/s | +20.9% | +10.2% | 4.1 / 4.4 / 4.9% | 5 / 0 of 5 |
| threaded_port | throughput | 5.588 M/s | 6.454 M/s | 6.211 M/s | +9.4% | +11.1% | 7.4 / 4.4 / 8.1% | 5 / 0 of 5 |
| threaded_dynamic | throughput | 1.931 M/s | 2.058 M/s | 2.120 M/s | +1.6% | +9.8% | 11.1 / 8.9 / 7.6% | 1 / 0 of 5 |
| threaded_elastic | throughput | 14.538 M/s | 15.795 M/s | 15.963 M/s | +3.6% | +9.8% | 7.5 / 11.2 / 11.9% | 1 / 0 of 5 |
| threaded_elastic | CPU/tuple | 69 ns | 63 ns | 63 ns | +3.6% | +9.4% | 7.7 / 9.4 / 13.4% | 1 / 0 of 5 |
| windowed_aggregate | throughput | 5.896 M/s | 6.292 M/s | 6.245 M/s | +3.7% | +5.9% | 8.4 / 2.8 / 1.8% | 3 / 0 of 5 |
| latency_fused | p90 | 369 ns | 269 ns | 256 ns | +13.9% | +30.6% | 115.6 / 14.8 / 39.1% | 1 / 0 of 5 |
| latency_threaded | p99 | 357.7 us | 197.7 us | 148.1 us | +21.8% | +58.6% | 73.3 / 31.0 / 15.8% | 1 / 0 of 5 |
| tcp_hop | throughput | 7.576 M/s | 7.949 M/s | 8.240 M/s | +0.5% | +8.8% | 5.8 / 5.4 / 1.3% | 2 / 0 of 5 |
| latency_tcp | p90 | 39.0 us | 34.8 us | 36.8 us | +8.3% | +5.5% | 64.3 / 21.0 / 11.5% | 4 / 1 of 5 |

With aligned builds no benchmark is below both A medians in more than one run,
and `fused_pipeline_strings` gains 21% in every run; `fused_pipeline` is between
A and A2, `fused_pipeline_nofacade` above both. So the change costs nothing,
and the first gate's 5-6% was where the code landed. (This gate ran after a
reboot onto a 2.10 GHz host, hence the lower numbers, and A2 drifted up by
5-10%; the comparison is within the boot.)

**3. Window trigger**, A = `66f4bba`, B = `857f756`; byte-identical runtime
libraries, and only `windowed_aggregate`'s application differs. Raw results
[A](benchmark-results/20261213-tuplealloc-window-ab-strings.json),
[B](benchmark-results/20261213-tuplealloc-window-ab-window.json),
[A2](benchmark-results/20261213-tuplealloc-window-ab-strings-2.json):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 20.944 M/s | 21.034 M/s | 20.989 M/s | +0.3% | +0.2% | 1.1 / 1.5 / 1.3% | 3 / 2 of 5 |
| fused_pipeline_nofacade | throughput | 21.006 M/s | 21.230 M/s | 21.326 M/s | +0.3% | +1.5% | 5.4 / 1.5 / 0.3% | 2 / 0 of 5 |
| fused_pipeline_strings | throughput | 6.186 M/s | 6.171 M/s | 6.195 M/s | -0.3% | +0.2% | 0.6 / 2.1 / 0.9% | 2 / 3 of 5 |
| threaded_port | throughput | 6.740 M/s | 9.102 M/s | 6.979 M/s | +32.7% | +3.5% | 25.1 / 24.1 / 21.7% | 3 / 2 of 5 |
| threaded_dynamic | throughput | 2.146 M/s | 2.171 M/s | 2.177 M/s | +0.4% | +1.5% | 12.0 / 11.9 / 22.4% | 2 / 2 of 5 |
| threaded_elastic | throughput | 17.405 M/s | 17.500 M/s | 17.488 M/s | +0.3% | +0.5% | 3.3 / 1.8 / 1.4% | 3 / 2 of 5 |
| threaded_elastic | CPU/tuple | 58 ns | 57 ns | 57 ns | +0.6% | +0.5% | 3.5 / 1.7 / 1.8% | 3 / 2 of 5 |
| windowed_aggregate | throughput | 6.925 M/s | 8.843 M/s | 6.902 M/s | +27.9% | -0.3% | 14.4 / 8.1 / 7.9% | 5 / 0 of 5 |
| latency_fused | p90 | 190 ns | 187 ns | 187 ns | +0.8% | +1.6% | 5.2 / 3.8 / 4.0% | 2 / 0 of 5 |
| latency_threaded | p99 | 55.6 us | 65.3 us | 55.6 us | -17.5% | -0.1% | 71.3 / 32.0 / 26.5% | 1 / 4 of 5 |
| tcp_hop | throughput | 9.585 M/s | 9.631 M/s | 9.275 M/s | +2.1% | -3.2% | 4.3 / 4.6 / 2.4% | 4 / 0 of 5 |
| latency_tcp | p90 | 22.1 us | 22.9 us | 27.0 us | +6.6% | -22.4% | 12.1 / 14.8 / 15.0% | 2 / 0 of 5 |

`windowed_aggregate` gains 28%, every run above both A medians: 9% fewer
instructions, and the node that `insert` allocated and freed was also hashed and
compared. The other applications are identical between A and B: their
differences (`threaded_port` +33%, `latency_threaded` -18% with CVs of 24-71%)
are their usual scatter.

### What was not changed, and why

- **Output tuples kept as operator members** (no construction per tuple at
  all): an operator's `process` can run on several threads at once (threaded
  ports, the dynamic model, several input ports), and in a fused graph an
  operator can be re-entered (operator instances of one generated class share
  code, and graphs may have cycles), so a member tuple would be a data race or
  be overwritten while downstream operators still read it. Thread-local
  storage has the same re-entrancy problem. Change 1 removes the allocation
  without sharing anything.
- **List literals** (4 of the 7 allocations left in
  `fused_pipeline_strings`): the code generator emits `list<T>().add(a).add(b)`,
  so the vector grows one element at a time, and `add` returns an lvalue, so the
  finished literal is copied rather than moved into the tuple. A literal could
  reserve its size and be moved, but that needs a new public `list` member (or
  braced initializer lists in generated code, which turn some implicit
  conversions of element expressions into narrowing errors). Left open.
- **The window's copy of each tuple** (the 1 allocation left in
  `windowed_aggregate`): the windows keep pointers to tuples they own; a pool
  or by-value storage would change the window templates that toolkits
  compile against. Left open.
- **Move operations for generated tuples, `map`, `set`, `ustring`, `blob`**:
  not on the measured paths; they would let windows, queues and collections of
  tuples move instead of copy. Left open.

### A faster allocator: mimalloc (not adopted)

*Since `mod/deepbind-mimalloc` the runtime loads the JVM without
`RTLD_DEEPBIND` and processing elements run on mimalloc by default; see
[Result: the JVM without RTLD_DEEPBIND, and mimalloc](#result-the-jvm-without-rtld_deepbind-and-mimalloc).
This section is the measurement that led to it.*

mimalloc 2.1.2 (Ubuntu 24.04's `libmimalloc2.0`), preloaded (`LD_PRELOAD`) into
the benchmark containers.

**It does not work with the PE's JVM as the runtime loads it.** Every
standalone PE, and every distributed PE with Java operators, starts a JVM in
the process (`SPL::JNI::JVMFactory::createJavaVM`,
`Runtime/Utility/JNIUtils.cpp`), which loads `libjvm.so` and `libawt.so` with `dlopen(..., RTLD_LAZY | RTLD_DEEPBIND)`.
With `RTLD_DEEPBIND` those libraries, and `libjava.so`, which `libawt.so` pulls
in, look up `malloc` and `free` in their own dependencies first, that is in
glibc, not in the preloaded allocator. Memory that one allocator hands out
reaches the other's `free`, and every PE aborts while its JVM starts (`free():
invalid pointer` in `libjvm.so`, then `munmap_chunk(): invalid pointer` in
`libjava.so`'s `TimeZone.getSystemTimeZoneID` once `libjvm.so` alone is loaded
without it). Linking mimalloc into the PE instead of preloading it would fail
the same way. The `RTLD_DEEPBIND` of `libawt.so` dates from Streams (a comment
names a `librum.so` whose `JNI_OnLoad` it must not pick up); that of `libjvm.so`
is not explained.

To measure what mimalloc would give, the final install was built again with
both `dlopen` calls without `RTLD_DEEPBIND` (a local change, not committed;
"no-deepbind" below), and run with and without mimalloc:

Instructions per tuple (Callgrind as above, without the JVM; in brackets those
in the allocator: `malloc`, `free`, `operator new`/`delete` and mimalloc's
functions):

| benchmark | glibc `malloc` | mimalloc | change |
|---|---:|---:|---:|
| `fused_pipeline` (no allocation per tuple) | 667 (0) | 666 (0) | 0% |
| `fused_pipeline_strings` (7 per tuple) | 2463 (1100) | 1770 (392) | -28% |
| `windowed_aggregate` (1 per tuple) | 1665 (170) | 1550 (50) | -7% |

A/B/A, A = no-deepbind with glibc, B = the same install and applications with
mimalloc preloaded (`sc` compiled the applications without it, see below);
default set, 5 runs per install; raw results
[A](benchmark-results/20261214-tuplealloc-mimalloc-ab-glibc.json),
[B](benchmark-results/20261214-tuplealloc-mimalloc-ab-mimalloc.json),
[A2](benchmark-results/20261214-tuplealloc-mimalloc-ab-glibc-2.json):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 18.839 M/s | 18.559 M/s | 18.145 M/s | +0.4% | -3.7% | 7.1 / 4.3 / 5.4% | 2 / 2 of 5 |
| fused_pipeline_nofacade | throughput | 19.105 M/s | 18.352 M/s | 18.600 M/s | -2.7% | -2.6% | 3.4 / 2.9 / 3.8% | 1 / 3 of 5 |
| fused_pipeline_strings | throughput | 5.129 M/s | 6.878 M/s | 5.291 M/s | +32.0% | +3.1% | 5.2 / 4.6 / 6.6% | 5 / 0 of 5 |
| threaded_port | throughput | 6.707 M/s | 6.887 M/s | 6.779 M/s | +2.1% | +1.1% | 7.2 / 8.8 / 6.1% | 3 / 2 of 5 |
| threaded_dynamic | throughput | 2.103 M/s | 2.535 M/s | 2.009 M/s | +23.3% | -4.5% | 6.5 / 5.2 / 5.8% | 5 / 0 of 5 |
| threaded_elastic | throughput | 14.964 M/s | 14.421 M/s | 14.830 M/s | -3.2% | -0.9% | 7.4 / 4.4 / 4.9% | 1 / 4 of 5 |
| threaded_elastic | CPU/tuple | 67 ns | 69 ns | 68 ns | -2.6% | -1.2% | 6.8 / 3.9 / 4.9% | 1 / 3 of 5 |
| windowed_aggregate | throughput | 6.915 M/s | 6.962 M/s | 6.902 M/s | +0.8% | -0.2% | 4.5 / 3.3 / 2.9% | 3 / 2 of 5 |
| latency_fused | p90 | 259 ns | 261 ns | 251 ns | -2.4% | +3.1% | 8.7 / 4.5 / 2.4% | 0 / 3 of 5 |
| latency_threaded | p99 | 157.0 us | 144.8 us | 174.8 us | +12.7% | -11.4% | 26.8 / 32.6 / 18.6% | 4 / 1 of 5 |
| tcp_hop | throughput | 8.419 M/s | 8.267 M/s | 7.882 M/s | +1.4% | -6.4% | 3.5 / 4.8 / 4.8% | 2 / 1 of 5 |
| latency_tcp | p90 | 33.5 us | 32.4 us | 30.5 us | -1.2% | +8.9% | 18.8 / 11.2 / 7.1% | 2 / 2 of 5 |

`fused_pipeline_strings` gains 32% (every run above both A medians), with its
7 allocations per tuple. `threaded_dynamic` gains 23%, although it allocates
nothing per tuple; a likely cause (not checked) is where mimalloc puts what the
PE allocates at start, such as the scheduler's queues and their locks: this
benchmark moves with placement (see the build options section). The others are
within their scatter (`threaded_elastic` -3%, 4 of 5 runs below both, CPU per
tuple 2.6% higher).

The `scheduler` set, 5 runs per install; raw results
[A](benchmark-results/20261214-tuplealloc-mimalloc-sched-ab-glibc.json),
[B](benchmark-results/20261214-tuplealloc-mimalloc-sched-ab-mimalloc.json),
[A2](benchmark-results/20261214-tuplealloc-mimalloc-sched-ab-glibc-2.json):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| threaded_port | throughput | 6.981 M/s | 7.394 M/s | 6.980 M/s | +5.9% | -0.0% | 5.8 / 4.8 / 5.1% | 4 / 1 of 5 |
| threaded_dynamic | throughput | 2.026 M/s | 2.473 M/s | 2.050 M/s | +21.3% | +1.2% | 3.1 / 3.9 / 13.8% | 5 / 0 of 5 |
| threaded_elastic | throughput | 14.737 M/s | 14.472 M/s | 14.526 M/s | -1.1% | -1.4% | 1.5 / 1.8 / 1.7% | 2 / 3 of 5 |
| threaded_elastic | CPU/tuple | 68 ns | 69 ns | 68 ns | -1.6% | -0.6% | 1.8 / 2.2 / 1.7% | 2 / 3 of 5 |
| latency_threaded | p99 | 156.2 us | 236.3 us | 368.0 us | +9.8% | -135.6% | 62.2 / 56.2 / 53.3% | 1 / 1 of 5 |
| elastic_adapt | throughput | 0.391 M/s | 0.388 M/s | 0.381 M/s | +0.4% | -2.7% | 1.7 / 1.2 / 1.3% | 1 / 1 of 5 |

`threaded_dynamic` +21% again, `threaded_port` +6%; the elastic benchmarks
unchanged; `latency_threaded`'s p99 scatters too much to tell (A2 drifted by
136%).

Long runs, one each, pinned to CPUs 1-3: throughput and the PE's maximum
resident set size (its JVM included):

| run | glibc `malloc` | mimalloc |
|---|---:|---:|
| `windowed_aggregate`, 100 million tuples, 4096 partitions | 6.72 M/s, 172 MB | 7.02 M/s, 175 MB (+2.1%) |
| `windowed_aggregate`, 100 million tuples, 262144 partitions (4.2 million tuples in the windows) | 4.25 M/s, 642 MB | 4.34 M/s, 661 MB (+2.9%) |
| `fused_pipeline_strings`, 60 million tuples | 5.22 M/s, 165 MB | 6.95 M/s, 170 MB (+3.0%) |

The JVM: with the no-deepbind install every benchmark PE starts its JVM under
mimalloc, and a Java operator (`spl.utility::JavaOp` with the API's
`PassThrough` sample, typed and facade tuples, compiled without mimalloc) passes
4000 tuples through JNI with the same output as with glibc. `sc` itself
aborts under mimalloc: `spl-make-toolkit` loads `libjvm.so` with
`RTLD_DEEPBIND` too (`Core/MakeToolkit.cpp`), as does the PE for checkpoint
store adapters (`DataStoreAdapterFactory.cpp`). Python operators were not
tried.

**Verdict: not adopted, neither as the default nor as an option.** As the
runtime loads the JVM, a preloaded (or linked) mimalloc aborts every PE that
starts one and `sc`. Loading `libjvm.so` and `libawt.so` without
`RTLD_DEEPBIND` (and `libjvm.so` in `MakeToolkit.cpp`, the checkpoint store
adapters in `DataStoreAdapterFactory.cpp`) is a prerequisite with risks of its
own: it changes which definitions the JVM's, the Java operators' and the
adapters' native libraries bind to, and why the flags were set is not recorded
beyond the `librum.so` comment. That belongs in a change of its own, tested
with Java operators, checkpoint stores and the Kubernetes end-to-end tests.
With it, mimalloc pays where tuples still allocate (`fused_pipeline_strings`
+32%, 28% fewer instructions; most real applications carry strings), costs
2-3% more memory, and is neutral on the benchmarks that the changes above made
free of allocations (`threaded_dynamic`'s +21-23% is not explained by
allocation and needs a look of its own). See [HANDOFF.md](HANDOFF.md)
(backlog).

## Result: the JVM without RTLD_DEEPBIND, and mimalloc

`mod/tuple-alloc` measured mimalloc and could not adopt it: the runtime
loaded the JVM with `RTLD_DEEPBIND`, so the JVM's libraries took glibc's
`malloc` while the rest of the PE took mimalloc's, and every PE that starts a
JVM (every standalone PE, and every distributed PE with Java operators)
aborted, as did `sc`. `mod/deepbind-mimalloc` made two changes, each with
its own evidence:

1. **The JVM and the checkpoint store adapters are loaded without
   `RTLD_DEEPBIND`** (`8599e36`: `JNIUtils.cpp`, `MakeToolkit.cpp`,
   `DataStoreAdapterFactory.cpp`). The flag guarded against no symbol of the
   runtime, its dependencies or the tools; the one binding it changed was the
   allocator's ([below](#loading-the-jvm-without-rtld_deepbind)).
2. **Processing elements run on mimalloc by default** (`620cb1d`,
   `6e68611`): `system/impl/bin/streams-allocator` names the library to
   preload for `STREAMS_ALLOCATOR` (`mimalloc` or `glibc`; unset: mimalloc
   where it is installed), the standalone launcher and the Kubernetes PE
   bootstrap preload it, the runtime image installs `libmimalloc2.0`, and the
   chart's `processingElements.allocator` turns it off. How to use it:
   [BUILDING.md](BUILDING.md#heap-allocator),
   [KUBERNETES.md](KUBERNETES.md#runtime-image).

New tests: `make java-test` (CI) runs the JVM of `sc`, `spl-make-toolkit` and
the PE (a Java primitive operator that uses AWT, Java functions, `JavaOp`,
typed and facade tuples) with each allocator; the ctest
`data-store-adapter-test` the file system and Redis checkpoint stores, also
under mimalloc; the kind end-to-end tests check that every PE pod preloads
mimalloc.

**Result:**

- `RTLD_DEEPBIND` changed one binding of 1393 in a PE with Java operators
  (`frexp`, which glibc exports from libc and from libm alike) and no
  symbol of the 67 objects that a PE, `sc` or `spl-make-toolkit` can have in
  its global scope clashes with what the JDK's 37 libraries or the adapters
  import. Same instructions per tuple; the first gate's 6-10% on the fused
  benchmarks was code placement (48 bytes), gone with aligned builds.
- mimalloc: `fused_pipeline_strings` +32% (every run; 31% fewer
  instructions, 344 instead of 1100 of them in the allocator),
  `threaded_dynamic` +17-21% in both orders (false sharing that glibc's
  packing creates: padding every glibc block to a cache line gains the same,
  as do jemalloc and tcmalloc), `elastic_adapt` +2-4%, `windowed_aggregate`
  +3-4% in long runs; nothing slower beyond its scatter. 2-5% more resident
  memory (8-14 MB per PE), no growth where glibc's still grew.
- `sc` and `spl-make-toolkit` work under mimalloc (they aborted before), and
  compile 3-4% faster; they are not preloaded.

### Method

- **Installs**: base = `modernization` at `2d16bec` (Release, default
  options, the builder image of 2026-12-12 22:18 UTC); `8599e36` (no
  `RTLD_DEEPBIND`) built incrementally in the same worktree. The allocator
  gates compare `8599e36` with itself: the same install and applications,
  once with mimalloc preloaded into the benchmark container (the launcher's
  JVM and the PE; `streams-allocator` preloads it into the PE alone), once
  without. The scripts and Java of `620cb1d` do not change the runtime's
  libraries.
- **Gates**: A/B/A as in the sections above, pinned to CPUs 1-3, idle
  machine; the default set with 5 runs per install, the scheduler set with
  10, in both orders (A = glibc and A = mimalloc). A, B and A2 of a gate
  always in one boot. The DEEPBIND and default-set allocator gates ran on
  2026-12-14 (2.30 GHz Xeon), the rest on 2026-12-15 (2.10 GHz), in the
  boots between the machine's reboots. Raw results in `benchmark-results/2026121[45]-allocator-*.json`.
- **Instructions per tuple**: Cachegrind (Valgrind 3.22.0), each benchmark's
  native PE at two tuple counts, the difference divided by the difference in
  tuples, JVM in interpreter mode, as in the sections above; "in the
  allocator": `malloc`, `free`, `operator new`/`delete` and mimalloc's
  functions.
- **Bindings**: `LD_DEBUG=bindings` of the PE of `tests/runtime/java`,
  started directly (not through the launcher), with each install and
  allocator; static: `nm -D` and `ldd` over the install, its dependencies and
  the JDK of the builder image (OpenJDK 17.0.21.1, the same packages as the
  runtime image's JRE plus the JDK's).

### Loading the JVM without RTLD_DEEPBIND

The runtime opened four libraries with `dlopen(..., RTLD_LAZY | RTLD_DEEPBIND)`:

| Where | What | Why, as far as recorded |
|---|---|---|
| `Runtime/Utility/JNIUtils.cpp`, `JVMFactory::createJavaVM` (every PE that starts a JVM, and `sc` when it checks a Java operator) | `libjvm.so` | nothing recorded |
| the same | `libawt.so`, loaded before the JVM needs it | "RTC20738: Load libawt.so and set its symbol scoping to be self-contained so the JNI_OnLoad from librum.so is not selected as the JNI_OnLoad for libawt.so" (an IBM defect; `librum.so` is not part of OSStreams or of OpenJDK) |
| `Core/MakeToolkit.cpp` (`spl-make-toolkit`, and `sc`, which indexes the application's directory) | `libjvm.so` | nothing recorded |
| `Runtime/Operator/State/DataStoreAdapterFactory.cpp` | the Redis and object storage checkpoint store adapters | nothing recorded |

Upstream's history starts with one commit of 2021, so these lines have no
history. `RTLD_DEEPBIND` makes the loaded library, and every library loaded
with it, look a symbol up in its own dependencies before the global scope.
It matters only where an object of the global scope (the executable, what it
links, `LD_PRELOAD`, and libraries opened with `RTLD_GLOBAL`, as the PE opens
operator libraries) defines a name that these libraries import.

**Which names clash.** Two checks, on the install of the change and the
builder image's OpenJDK 17.0.21.1:

- *Statically* (`nm -D`, `ldd`): the global scope of a PE, `sc` and
  `spl-make-toolkit` is at most the closure of `streams-k8s-pe`, `sc`,
  `spl-make-toolkit`, `libstreams-spl-runtime-standalone.so` and the standard
  toolkit's libraries: 67 objects (the runtime's libraries, Boost, ICU 74,
  xerces-c, libxml2, XQilla, RocksDB, curl, OpenSSL, the AWS SDK, ...),
  112,851 exported names. For each of the 37 native libraries of the JDK
  (`libjvm.so` and the 36 in `lib/`) and the two adapters, the names that it
  and the libraries it brings in import are exported by none of the 67
  objects outside its own dependency closure (libc, libm, libz, libstdc++,
  libgcc_s, the JDK's own libraries; hiredis; the AWS SDK). With and without
  `RTLD_DEEPBIND` the dynamic loader finds them in the same objects; the
  runtime's ICU, xerces, libxml2, zlib and libstdc++ are the very objects the
  JDK uses, or export nothing it imports.
- *At run time* (`LD_DEBUG=bindings`, the PE of `tests/runtime/java`: a
  `JavaOp`, a Java operator that draws with AWT, Java functions): of the 1393
  bindings of the 12 JDK libraries the PE loads, one differs between the
  two builds: `libjvm.so`'s `frexp` resolves to `libm.so.6` with
  `RTLD_DEEPBIND` and to `libc.so.6` without; glibc exports the same `frexp`
  from both. No object outside the JDK binds to a JDK symbol (the JVM's
  libraries are loaded `RTLD_LOCAL`). With mimalloc preloaded and without
  `RTLD_DEEPBIND`, 35 bindings move to `libmimalloc.so.2`: `malloc`,
  `calloc`, `realloc`, `free`, `posix_memalign` and `operator new`/`delete`
  of every JDK library, and nothing else. With `RTLD_DEEPBIND` 11 of them
  stay with glibc while the rest of the process uses mimalloc: the PE dies
  of `SIGSEGV` as the JVM starts, `spl-make-toolkit` of `free(): invalid
  pointer`.

So `RTLD_DEEPBIND` protected the JDK from no definition in the runtime, its
dependencies or the tools; it only kept the JDK on glibc's allocator when
the process had another.

**`librum.so` and `JNI_OnLoad`.** The JVM calls a library's `JNI_OnLoad`
after it loads it, and looks it up with `dlsym` on that library's handle
(`JVM_FindLibraryEntry`), which searches the library and its dependencies
only, never the global scope; `libawt.so` defines its own and has no relocation
against the name. A `JNI_OnLoad` in an operator library (loaded
`RTLD_GLOBAL`) therefore cannot be taken for the JDK's. `make java-test`
checks it: an operator library of the test application exports a
`JNI_OnLoad` that aborts, and the JVM loads `libjava`, `libzip`, `libnio`,
`libnet`, `libawt` and `libawt_headless` without calling it. The preload of
`libawt.so` existed only for its `RTLD_DEEPBIND`, and is gone: the JVM loads
`libawt.so` itself when Java code first uses AWT (`Draw` in the test does).

**The checkpoint store adapters.** With `RTLD_DEEPBIND` and mimalloc
preloaded, `LD_DEBUG` shows hiredis's `malloc`, `calloc`, `realloc` and
`free` and the Redis adapter's `free` bound to glibc, while the adapter's
`operator new`/`delete` reach mimalloc through libstdc++: one library on two
allocators. No name they import clashes (above), so the adapters are loaded
without the flag too, and run on the process's allocator. The Redis
adapter's `create()` result, its byte buffers and the values it returns
(`new[]` in the adapter, `delete[]` in the runtime) cross the boundary; the
new ctest `data-store-adapter-test` exercises both adapters (file system
and Redis, against a `redis-server` of its own) with glibc and with mimalloc.
Under ASan the test found that a Redis update batch frees the `HSET` and
`HDEL` commands of batched `put` and `remove`, which hiredis allocates with
`malloc`, with `delete[]`: harmless on one allocator, a crash with the
adapter on glibc's (`RTLD_DEEPBIND`) and the runtime on mimalloc; fixed
([SANITIZERS.md](SANITIZERS.md#findings)). The object storage adapter (AWS
SDK) has no test: it needs an S3 endpoint, and Kubernetes never selects it.

**What changes for applications.** An operator library, or a library it
links, that exports a name the JDK imports (a C library function, a zlib
function) now overrides it for the JDK too, as it already did for the runtime
and every other library of the PE; before, the JDK's own dependencies won.
This is how every C++ program that embeds a JVM behaves, and the one case
the runtime itself creates, an allocator, is the one that has to be shared.

### Gate of the RTLD_DEEPBIND change

The change touches no per-tuple code: in `libstreams-spl-runtime.so` the
`dlopen` flags are immediates, and the `libawt.so` preload is gone: the
library is 104 bytes smaller, and the cold part of `createJavaVM`, which the
linker puts before the hot code, 48 bytes shorter. So every hot function of
the library sits 48 bytes lower; `libstreams-spl-runtime-standalone.so` and `streams-k8s-pe` are
byte-identical.

A/B/A, A = `modernization` at `2d16bec`, B = `8599e36` (built incrementally in
the same worktree), default set, 5 runs per install, builder image, idle
machine (2.30 GHz Xeon, 2026-12-14); raw results
[A](benchmark-results/20261214-allocator-deepbind-ab-base.json),
[B](benchmark-results/20261214-allocator-deepbind-ab-nodeepbind.json),
[A2](benchmark-results/20261214-allocator-deepbind-ab-base-2.json):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 22.347 M/s | 20.526 M/s | 23.025 M/s | -9.5% | +3.0% | 2.6 / 2.1 / 0.8% | 0 / 5 of 5 |
| fused_pipeline_nofacade | throughput | 23.393 M/s | 21.342 M/s | 23.572 M/s | -9.1% | +0.8% | 1.0 / 1.5 / 4.1% | 0 / 5 of 5 |
| fused_pipeline_strings | throughput | 6.333 M/s | 6.171 M/s | 6.435 M/s | -3.3% | +1.6% | 3.9 / 4.1 / 0.6% | 0 / 5 of 5 |
| threaded_port | throughput | 6.448 M/s | 6.317 M/s | 6.745 M/s | -4.2% | +4.6% | 27.9 / 25.1 / 25.3% | 1 / 4 of 5 |
| threaded_dynamic | throughput | 2.564 M/s | 1.898 M/s | 1.770 M/s | -12.4% | -31.0% | 22.3 / 15.0 / 7.0% | 0 / 1 of 5 |
| threaded_elastic | throughput | 18.395 M/s | 17.244 M/s | 18.309 M/s | -6.0% | -0.5% | 2.3 / 0.9 / 1.8% | 0 / 5 of 5 |
| threaded_elastic | CPU/tuple | 55 ns | 58 ns | 55 ns | -6.5% | -0.4% | 2.3 / 0.8 / 1.5% | 0 / 5 of 5 |
| windowed_aggregate | throughput | 7.407 M/s | 8.003 M/s | 7.355 M/s | +8.4% | -0.7% | 9.8 / 9.5 / 10.6% | 3 / 2 of 5 |
| latency_fused | p90 | 186 ns | 203 ns | 188 ns | -8.6% | -1.1% | 4.8 / 2.2 / 1.9% | 0 / 5 of 5 |
| latency_threaded | p99 | 55.2 us | 58.6 us | 75.8 us | +10.5% | -37.4% | 28.4 / 110.2 / 42.8% | 1 / 1 of 5 |
| tcp_hop | throughput | 9.296 M/s | 10.088 M/s | 9.666 M/s | +6.4% | +4.0% | 1.5 / 4.1 / 4.9% | 3 / 0 of 5 |
| latency_tcp | p90 | 22.5 us | 26.8 us | 26.9 us | -8.7% | -19.2% | 16.7 / 7.7 / 16.9% | 0 / 2 of 5 |

The fused benchmarks, `threaded_elastic` and `latency_fused` are 6-10% slower
in every run, `tcp_hop` and `windowed_aggregate` 6-8% faster: the pattern of a
move of hot code (`mod/tuple-alloc`'s first gate of its moves, 5-6%), not of a
change in what the code does. Cachegrind counts the same instructions per
tuple for A and B (below). As the merge rules ask, both installs again with
`CMAKE_ARGS='-DALIGN_FUNCTIONS=64 -DALIGN_LOOPS=32'`, built from scratch in
checkouts with paths of the same length; same boot (2.10 GHz, 2026-12-15);
raw results
[A](benchmark-results/20261215-allocator-deepbind-aligned-ab-base.json),
[B](benchmark-results/20261215-allocator-deepbind-aligned-ab-nodeepbind.json),
[A2](benchmark-results/20261215-allocator-deepbind-aligned-ab-base-2.json):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 15.888 M/s | 15.985 M/s | 15.882 M/s | +0.6% | -0.0% | 1.3 / 1.7 / 2.5% | 4 / 1 of 5 |
| fused_pipeline_nofacade | throughput | 16.658 M/s | 16.481 M/s | 16.257 M/s | +0.1% | -2.4% | 2.0 / 3.5 / 2.6% | 2 / 1 of 5 |
| fused_pipeline_strings | throughput | 4.612 M/s | 4.424 M/s | 4.436 M/s | -2.2% | -3.8% | 1.7 / 4.6 / 6.8% | 1 / 3 of 5 |
| threaded_port | throughput | 7.876 M/s | 7.794 M/s | 8.043 M/s | -2.1% | +2.1% | 4.3 / 2.3 / 4.1% | 1 / 3 of 5 |
| threaded_dynamic | throughput | 2.582 M/s | 2.612 M/s | 2.521 M/s | +2.4% | -2.3% | 3.1 / 9.5 / 7.2% | 4 / 1 of 5 |
| threaded_elastic | throughput | 13.591 M/s | 13.329 M/s | 13.270 M/s | -0.8% | -2.4% | 5.4 / 3.2 / 3.0% | 0 / 2 of 5 |
| threaded_elastic | CPU/tuple | 74 ns | 75 ns | 75 ns | -1.0% | -2.2% | 5.4 / 2.9 / 2.8% | 0 / 2 of 5 |
| windowed_aggregate | throughput | 6.341 M/s | 6.241 M/s | 6.316 M/s | -1.4% | -0.4% | 4.7 / 1.0 / 2.0% | 0 / 5 of 5 |
| latency_fused | p90 | 294 ns | 286 ns | 292 ns | +2.4% | +0.7% | 3.0 / 24.9 / 4.9% | 3 / 1 of 5 |
| latency_threaded | p99 | 165.4 us | 86.5 us | 128.9 us | +41.2% | +22.1% | 51.8 / 63.5 / 50.6% | 3 / 2 of 5 |
| tcp_hop | throughput | 7.585 M/s | 6.985 M/s | 6.929 M/s | -3.8% | -8.7% | 5.7 / 4.8 / 6.9% | 1 / 0 of 5 |
| latency_tcp | p90 | 30.7 us | 34.4 us | 32.8 us | -8.1% | -7.0% | 13.1 / 21.6 / 20.5% | 2 / 3 of 5 |

With aligned builds the fused benchmarks are within 1% (`fused_pipeline`
+0.6%, `fused_pipeline_nofacade` +0.1%), `threaded_elastic` -0.8% with the
same CPU time per tuple, `fused_pipeline_strings` between A and A2;
`windowed_aggregate` is 1.4% below both A medians in every run, within its
1-5% CV and with the same code; `tcp_hop` and `latency_tcp` scatter with
their A2 (-8.7%, -7.0%). So the change costs nothing, and the first gate's
6-10% was where the hot code landed, as in `mod/tuple-alloc`'s gate of its
moves. The merged runtime keeps the unaligned layout: the next change that
moves hot code may give the 6-10% back, or take more.

### mimalloc: preloaded by the launchers

mimalloc 2.1.2 (Ubuntu 24.04's `libmimalloc2.0`, default options). The PE's
launchers preload it: the standalone launcher (`BundleLoaderImpl`, which
starts the standalone process; not its own JVM) and the Kubernetes bootstrap
(`streams-k8s-bootstrap`), both through `system/impl/bin/streams-allocator`
and `STREAMS_ALLOCATOR` ([BUILDING.md](BUILDING.md#heap-allocator)). Why
preloading rather than linking it into `streams-k8s-pe` and every
`standalone.exe`:

- one switch for every PE, at run time (`STREAMS_ALLOCATOR`, the chart's
  `processingElements.allocator`), and the same binaries on both allocators,
  so one install can be measured or debugged on either;
- applications need nothing new to build (no `-lmimalloc`, no
  `libmimalloc-dev` for `sc`), and bundles compiled before run on it too;
- sanitizer builds refuse it in one place (their run-time library replaces
  `malloc`), and valgrind and debuggers get glibc's by default.

What linking would have given: programs that a PE starts would not inherit
`LD_PRELOAD`, and a `standalone.exe` started by hand would get it. Neither is
worth an allocator that cannot be turned off.

### Instructions per tuple

Cachegrind, instructions per tuple (without the JVM's startup: the
difference of two tuple counts) and, in brackets, those in the allocator:

| benchmark | `2d16bec` (glibc) | `8599e36`, glibc | `8599e36`, mimalloc | mimalloc vs glibc |
|---|---:|---:|---:|---:|
| `fused_pipeline` (no allocation per tuple) | 645.5 (0) | 646.8 (0) | 646.5 (0) | 0% |
| `fused_pipeline_strings` (7 per tuple) | 2421.8 (1100) | 2423.1 (1100) | 1663.1 (344) | -31.4% |
| `windowed_aggregate` (1 per tuple) | - | 1644.6 (171) | 1519.8 (50) | -7.6% |

The JVM's own code is left out (the functions of the JDK's libraries, and the
interpreter's code); the runtime's code is the same in both builds, and so
is the count, to about one instruction (what is left of the JVM's threads).
mimalloc takes 344 instead of 1100 instructions for the 7 allocations and
frees per tuple of `fused_pipeline_strings` (about 49 instead of 157 per
pair), and 50 instead of 171 for `windowed_aggregate`'s copy of each tuple
into its window; with no allocation per tuple nothing changes. These match
`mod/tuple-alloc`'s Callgrind counts (1100 and 392, 170 and 50).

### Gates: mimalloc against glibc's malloc

A = `8599e36` with glibc's `malloc`, B = the same install and applications
with mimalloc preloaded. Default set, 5 runs per install (2026-12-14, 2.30
GHz); raw results
[A](benchmark-results/20261214-allocator-mimalloc-ab-glibc.json),
[B](benchmark-results/20261214-allocator-mimalloc-ab-mimalloc.json),
[A2](benchmark-results/20261214-allocator-mimalloc-ab-glibc-2.json):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 20.794 M/s | 21.050 M/s | 21.009 M/s | +0.7% | +1.0% | 1.0 / 1.3 / 2.2% | 4 / 1 of 5 |
| fused_pipeline_nofacade | throughput | 21.523 M/s | 21.685 M/s | 21.707 M/s | +0.3% | +0.9% | 1.0 / 1.5 / 2.1% | 2 / 2 of 5 |
| fused_pipeline_strings | throughput | 6.198 M/s | 8.316 M/s | 6.438 M/s | +31.6% | +3.9% | 1.6 / 1.9 / 1.3% | 5 / 0 of 5 |
| threaded_port | throughput | 6.661 M/s | 7.378 M/s | 6.634 M/s | +11.0% | -0.4% | 26.0 / 25.0 / 14.5% | 3 / 2 of 5 |
| threaded_dynamic | throughput | 1.775 M/s | 2.630 M/s | 2.241 M/s | +31.0% | +26.2% | 12.2 / 20.1 / 18.3% | 4 / 0 of 5 |
| threaded_elastic | throughput | 17.540 M/s | 17.590 M/s | 17.692 M/s | -0.1% | +0.9% | 1.1 / 0.9 / 2.2% | 1 / 2 of 5 |
| threaded_elastic | CPU/tuple | 57 ns | 57 ns | 57 ns | +0.0% | +1.0% | 1.1 / 0.9 / 2.1% | 0 / 2 of 5 |
| windowed_aggregate | throughput | 8.336 M/s | 7.742 M/s | 7.746 M/s | -3.7% | -7.1% | 10.8 / 10.6 / 7.4% | 1 / 3 of 5 |
| latency_fused | p90 | 189 ns | 186 ns | 177 ns | -1.6% | +6.3% | 1.3 / 5.4 / 6.3% | 1 / 0 of 5 |
| latency_threaded | p99 | 38.8 us | 44.0 us | 37.8 us | -14.9% | +2.6% | 32.8 / 28.3 / 10.0% | 1 / 4 of 5 |
| tcp_hop | throughput | 9.763 M/s | 9.927 M/s | 10.071 M/s | +0.1% | +3.2% | 5.0 / 1.9 / 5.6% | 1 / 1 of 5 |
| latency_tcp | p90 | 25.5 us | 23.5 us | 20.5 us | -2.2% | +19.5% | 7.3 / 10.7 / 11.2% | 1 / 1 of 5 |

`fused_pipeline_strings`, with its 7 allocations per tuple, gains 32% in
every run, as `mod/tuple-alloc` measured. `threaded_dynamic` +31% (A2 drifted
by +26%: bimodal, see the scheduler gates and below), `threaded_port` +11%
with a CV of 25%. The other benchmarks allocate nothing per tuple and do not
move beyond their scatter; `windowed_aggregate` (-3.7%, 1 run of 5 below both
A medians, CV 8-11%) is within it, and its long runs below gain 2-5%.

The scheduler set, 10 runs per install, in both orders (2026-12-15, 2.10
GHz). A = glibc, B = mimalloc; raw results
[A](benchmark-results/20261215-allocator-mimalloc-sched-ab-glibc.json),
[B](benchmark-results/20261215-allocator-mimalloc-sched-ab-mimalloc.json),
[A2](benchmark-results/20261215-allocator-mimalloc-sched-ab-glibc-2.json):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| threaded_port | throughput | 6.369 M/s | 6.599 M/s | 6.546 M/s | +2.2% | +2.8% | 6.4 / 6.0 / 8.2% | 6 / 3 of 10 |
| threaded_dynamic | throughput | 2.111 M/s | 2.456 M/s | 1.957 M/s | +20.8% | -7.3% | 9.7 / 6.0 / 9.4% | 10 / 0 of 10 |
| threaded_elastic | throughput | 14.193 M/s | 13.911 M/s | 14.048 M/s | -1.5% | -1.0% | 3.3 / 2.7 / 7.9% | 3 / 7 of 10 |
| threaded_elastic | CPU/tuple | 70 ns | 72 ns | 71 ns | -2.0% | -0.4% | 4.3 / 2.6 / 8.8% | 3 / 7 of 10 |
| latency_threaded | p99 | 201.4 us | 155.1 us | 166.4 us | +15.6% | +17.4% | 50.8 / 52.5 / 84.4% | 6 / 3 of 10 |
| elastic_adapt | throughput | 0.369 M/s | 0.379 M/s | 0.372 M/s | +2.2% | +0.9% | 2.1 / 1.9 / 3.2% | 9 / 0 of 10 |

A = mimalloc, B = glibc; raw results
[A](benchmark-results/20261215-allocator-mimalloc-sched-reverse-ab-mimalloc.json),
[B](benchmark-results/20261215-allocator-mimalloc-sched-reverse-ab-glibc.json),
[A2](benchmark-results/20261215-allocator-mimalloc-sched-reverse-ab-mimalloc-2.json):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| threaded_port | throughput | 6.307 M/s | 6.159 M/s | 7.052 M/s | -7.8% | +11.8% | 11.6 / 7.9 / 8.1% | 1 / 6 of 10 |
| threaded_dynamic | throughput | 2.362 M/s | 2.121 M/s | 2.515 M/s | -13.0% | +6.5% | 4.8 / 10.8 / 6.1% | 2 / 8 of 10 |
| threaded_elastic | throughput | 13.144 M/s | 13.195 M/s | 14.828 M/s | -5.7% | +12.8% | 11.3 / 13.5 / 2.6% | 0 / 4 of 10 |
| threaded_elastic | CPU/tuple | 76 ns | 76 ns | 68 ns | -5.2% | +10.9% | 13.9 / 15.5 / 2.6% | 0 / 4 of 10 |
| latency_threaded | p99 | 137.5 us | 94.0 us | 59.9 us | +4.8% | +56.5% | 81.5 / 104.7 / 21.2% | 1 / 1 of 10 |
| elastic_adapt | throughput | 0.375 M/s | 0.370 M/s | 0.395 M/s | -3.8% | +5.4% | 5.3 / 1.9 / 1.3% | 0 / 8 of 10 |

`threaded_dynamic` is faster on mimalloc in both orders: +20.8% (10 of 10
runs above both glibc medians), and glibc 13.0% slower (8 of 10 below both
mimalloc medians). `elastic_adapt` +2.2% and -3.8% (9 and 8 of 10 runs), a
small gain. `threaded_elastic` (throughput and CPU time per tuple) and
`threaded_port` do not move consistently: `threaded_elastic` -1.5% on
mimalloc in one order and +5.7% in the other (the reverse gate's A and B runs
had outliers of 9-10 M/s, and its A2 drifted by +13%), `threaded_port` +2.2%
and +7.8% with A2 drifts of 3-12%. Across the six runs of the two gates,
`threaded_elastic`'s medians are 13.1-14.8 M/s on mimalloc and 13.2-14.2 M/s
on glibc. `latency_threaded`'s p99 scatters by 50-100%.

### Why `threaded_dynamic` gains

*Since `mod/sched-sharing` the scheduler's shared state is laid out by writer, and
`threaded_dynamic` runs as fast under glibc's `malloc` as under mimalloc; see
[Result: scheduler false sharing](#result-scheduler-false-sharing).*

`threaded_dynamic` allocates nothing per tuple (Callgrind, `mod/tuple-alloc`),
yet it gains 17-21% (default set and both scheduler gates; `mod/tuple-alloc`
measured +21-23%). The PE's threads share
what it allocates at start: each scheduled port's `CircularQueue` (32 bytes:
`head_`, `tail_`, written by the consumer and the producer for every tuple),
its `SPSCEnforcer` (the producer and consumer lock flags, taken with a
compare-and-swap for every push and pop), and other small objects. glibc's
`malloc` puts small blocks next to each other, each behind a 16-byte header,
so these land on cache lines shared with blocks that other threads write.
Other allocators place blocks by size class or pad them. `threaded_dynamic`,
10 runs of each, round robin, pinned to CPUs 1-3, the same install and
application (2026-12-15):

| allocator (preloaded) | median | vs glibc | min - max | CV |
|---|---:|---:|---:|---:|
| glibc's `malloc` | 2.093 M/s | +0.0% | 1.82 - 2.55 M/s | 9.7% |
| mimalloc 2.1.2 | 2.451 M/s | +17.2% | 2.22 - 2.62 M/s | 5.0% |
| jemalloc 5.3.0 | 2.507 M/s | +19.8% | 2.22 - 2.71 M/s | 6.1% |
| tcmalloc (gperftools 2.15, minimal) | 2.445 M/s | +16.9% | 2.21 - 2.74 M/s | 6.8% |
| glibc's, every block 64-byte aligned and padded to 64 bytes (shim) | 2.426 M/s | +16.0% | 2.14 - 2.57 M/s | 5.9% |

Every allocator that keeps blocks apart gains the same 16-20%, and so does
glibc's own `malloc` when a preloaded shim (`__libc_memalign`) gives every
block a cache line of its own. Which blocks: the same experiment in the next
boot, 10 runs each, padding only the blocks of up to 64 bytes (the queues'
control objects among them) gives +17.8%, padding only the larger ones (the
queues' slot arrays among them, which glibc starts 16 bytes into a cache
line) +13.3%, mimalloc +14.2% (glibc 2.635 M/s; that boot's host ran this
benchmark 25% faster). So the gain is false sharing between the threads of
the dynamic model, which glibc's packing creates and
which the PE's layout does not prevent: the backlog's "pad the queue's head
and tail, and the lock flags, apart" ([HANDOFF.md](HANDOFF.md#backlog)) would
give it to glibc too, and would take `threaded_dynamic`'s placement lottery
(it moved by 20-30% between builds and boots in earlier gates) out of its
numbers. That change touches `CircularQueue.h`, a toolkit header that applications
compile against, and is left to a change of its own.

### Memory and long runs

One run per allocator and twice in turn, the PE started directly (no
launcher), pinned to CPUs 1-3; throughput, the PE's maximum resident set
(its JVM included, `wait4`) and its resident set sampled every 2 s:

| run | glibc `malloc` | mimalloc |
|---|---:|---:|
| `windowed_aggregate`, 100 million tuples, 4096 partitions | 6.90 / 6.80 M/s, 165 / 167 MB | 7.24 / 6.98 M/s (+3.8%), 173 / 176 MB (+5%, 8 MB) |
| `windowed_aggregate`, 100 million tuples, 262144 partitions (4.2 million tuples in the windows) | 4.99 / 4.93 M/s, 638 / 621 MB | 5.14 / 5.12 M/s (+3.4%), 642 / 644 MB (+2%) |
| `fused_pipeline_strings`, 60 million tuples | 4.52 / 4.43 M/s, 180 / 158 MB | 5.63 / 5.59 M/s (+25%), 167 / 157 MB |

The 4096-partition runs ran on 2026-12-15 before the reboot of 01:14, the
others after it. mimalloc keeps 2-5% more resident (about 8 MB of a PE
that holds little, 10-20 MB with 4 million tuples in its windows), as
`mod/tuple-alloc` measured. The windows hold the most tuples, are filled and
emptied all through the run, and are where fragmentation would show: with
262144 partitions glibc's resident set still grew in the second half of the
run (by 12 MB), mimalloc's did not (it shrank by 2 MB).

### `sc`

`sc` and `spl-make-toolkit` work under mimalloc now (they aborted before);
`make java-test` compiles one variant that way. Compile time with mimalloc
preloaded into the whole `sc` process tree (`sc`, its JVMs, `make`, `g++`),
`sc -a -j 3` pinned to CPUs 1-3, 3 runs each, alternating (raw results in
[`20261215-allocator-experiments.json`](benchmark-results/20261215-allocator-experiments.json),
which also has the long runs and the `threaded_dynamic` runs):

| application | glibc `malloc` | mimalloc |
|---|---:|---:|
| `tests/runtime/tuples` (`tuples::Main`) | 57.9 / 53.9 / 54.5 s | 55.7 / 52.7 / 50.2 s (-3.3%, medians) |
| `bench::FusedPipelineStrings` | 7.2 / 6.8 / 7.0 s | 6.7 / 6.7 / 5.9 s (-4.4%) |

3-4% is not worth a wrapper around `bin/sc` (an ELF program that tools and
users call directly), so `sc` is not preloaded; `LD_PRELOAD=libmimalloc.so.2
sc ...` gives it to those who want it.

### Verdict

**`RTLD_DEEPBIND`: removed** from the JVM, `spl-make-toolkit` and the
checkpoint store adapters. It protected against no symbol of the runtime,
its dependencies or the tools, and only kept the JDK and the adapters on
glibc's allocator when the process had another; the `JNI_OnLoad` case it was
added for cannot happen with OpenJDK. Same instructions per tuple, and with
aligned builds the same throughput; the unaligned layout moved the hot code
by 48 bytes, which costs the fused benchmarks 6-10% until the next change
moves it again.

**mimalloc: the default** for processing elements wherever it is installed
(the runtime and SDK images, the builder image), off with
`STREAMS_ALLOCATOR=glibc` or the chart's `processingElements.allocator:
glibc`:

- it pays where tuples allocate: `fused_pipeline_strings` +32% (31% fewer
  instructions), `windowed_aggregate` 7.6% fewer instructions and 3-4%
  more throughput in long runs; most real applications carry strings,
  lists or windows;
- `threaded_dynamic` +17-21%, because glibc's packing puts the dynamic
  model's shared control words on shared cache lines; any allocator that
  keeps blocks apart does the same;
- nothing else moves beyond its scatter (`elastic_adapt` +2-4%);
- it keeps 2-5% more memory resident (8-14 MB per PE in the long runs),
  and its resident set stopped growing where glibc's still grew;
- every Java path works on it (`make java-test`: JVM in the PE, `sc` and
  `spl-make-toolkit`, Java primitive operators, Java functions, AWT; the
  checkpoint store adapters; the kind tests, Python and consistent regions
  included, with every PE pod on mimalloc), and sanitizer builds refuse it.

## Result: scheduler false sharing

`threaded_dynamic` ran 17-21% slower under glibc's `malloc` than under any allocator that
keeps small blocks apart, and moved by 20-30% between builds and boots
([Why `threaded_dynamic` gains](#why-threaded_dynamic-gains)): threads of the dynamic model
wrote cache lines that other threads read for every tuple. `mod/sched-sharing` lays the
scheduler's shared state out by writer ([THREADING.md](THREADING.md#memory-layout-what-each-thread-writes)),
for both threading models, and makes thread elasticity count the PE's other busy threads
against its maximum ([THREADING.md](THREADING.md#thread-elasticitys-limit)).

**Result:** `threaded_dynamic` +64-85% (pooled over the scheduler gates, 30 runs per
install and allocator: 3.00 to 4.93 M tuples/s under mimalloc, 2.61 to 4.83 under glibc), and
the same under glibc's `malloc` and mimalloc (medians 2% apart, where the base's were 15%
apart); its CPU time per tuple halves (1076 and 853 ns to 511 and 503 ns, glibc and
mimalloc). It is no longer bimodal: under glibc 7 of the base's 44 runs in this boot fell in
a fast mode 10-24% above the rest, none of the branch's 36. `threaded_port`,
`latency_threaded` and the fused benchmarks are within their scatter; `threaded_elastic` is
within every gate's limit, 2% lower at the median over the boot and level in round-robin runs
([below](#thread-elasticitys-limit)); the hot functions execute the same instructions. In a long `elastic_adapt` run thread elasticity no longer tries the third
thread that cost 38-43% for 50 s (+16-18% over the run); with a source that blocks between
bursts it still adds the third thread, which pays there.

### Method

- A = `modernization` at `ba935e0`, B = `mod/sched-sharing` at `107c759` (the runtime
  as it is merged; later commits change documentation only), and where noted the first
  version of the layout (`7606909`, a queue's indexes on lines of their own); all built from
  scratch (Release, default options) in worktrees with paths of the same length, in the same
  builder image, each install's own `sc` compiling the benchmark applications. One boot,
  pinned to CPUs 1-3 (Xeon at 2.10 GHz, 4 vCPUs), idle machine.
- **No `perf c2c`:** the container's VM exposes no hardware performance counters
  (`/sys/bus/event_source/devices` has no `cpu` PMU, `perf_event_paranoid` aside), so
  neither `perf c2c` nor `perf mem` can sample memory accesses.
- **Census instead.** A preloaded library (diagnostic, not committed: it reads the runtime's
  private members) interposes `PEImpl::startScheduledQueue`, which the PE calls once all
  operators, ports and queues exist, and writes the address and size of everything the PE's
  threads touch per tuple or batch: each queue's indexes, lock flags, slot array, the tuple
  and punctuation of every slot, the scheduler threads' objects, the `ScheduledQueue`
  members and the array of queue addresses, the free-port ring, the ports (`ProcessSignal`,
  `ScheduledPort`, `ActiveQueue`), the operators and their metric blocks. A script gives each
  the threads that write or read it per tuple or per batch (in the dynamic model each
  operator's executor counts as a thread of its own, since the scheduler threads run
  different operators at the same time; a scheduler thread's own state is its own) and
  lists every 64-byte line that two threads use, one of them writing: *true* sharing if they
  use the same variable (a queue index that the other side reads, a slot, a tuple), *false*
  if different ones. Three PE starts per install, allocator and benchmark (the layout of
  glibc's heap differs from start to start: the JVM's threads allocate while the PE starts).
- The screenings, long runs and census summaries are in
  [`20261215-sched-sharing-experiments.json`](benchmark-results/20261215-sched-sharing-experiments.json).

### Shared lines, before and after

Lines that two threads use for every tuple or batch, one of them writing, for different
variables (false sharing), in three PE starts of each benchmark, install and allocator:

| benchmark | install | glibc `malloc` | mimalloc |
|---|---|---|---|
| `threaded_dynamic` (3 queues) | base | 5-6: each queue's lock flags and address (3); the end of a queue's slot array and a slot tuple (2-3); in 2 of 3 starts the last queue's lock flags also shared their line with the array of queue addresses that every push reads | 3: each queue's lock flags and address |
| | branch | 3: the end of each slot array and a slot tuple (written once per 1001 items) | 0 |
| `threaded_port` | base | 2-4: the port's mutexes and condition variables with the members read for every item (queue address, policy, flags) | 4: the same |
| | branch | 0 | 0 |


Shared by necessity in both: a queue's two indexes (each side reads both for every item),
the free-port ring, and the slots and their tuples. Neighbouring slots' tuples shared 0-5
lines per PE under glibc (glibc puts a punctuation between two slot tuples, mimalloc keeps
the 64-byte tuples in a size class of their own, line-aligned): not changed, since the
generated tuple classes allocate them.

The first version also put a queue's head and tail on lines of their own. Each side reads
both indexes for every item, so a push or pop then missed on two contended lines instead of
one; measured in the same set of runs as the final version (6 runs each, round robin, pinned
to CPUs 1-3; the base, the indexes apart, the final branch), in M tuples/s:

| install | `threaded_dynamic` glibc | mimalloc | `threaded_port` glibc | mimalloc |
|---|---:|---:|---:|---:|
| base | 2.569 (2.49-3.22, CV 10.3%) | 3.085 (2.97-3.24) | 8.769 | 9.091 |
| indexes apart | 4.568 (4.50-4.85) | 4.523 (4.39-4.88) | 7.525 | 8.118 |
| branch | 5.140 (4.95-5.24, CV 2.1%) | 5.195 (5.01-5.63) | 8.585 | 9.182 |

So the indexes stay together (as they were), and `CircularQueue.h`, a toolkit header, is
unchanged. The lock flags are different: the consumer does not read the producer's flag for
every item, but it read the queue address next to it.

### Instructions per tuple

Cachegrind, two tuple counts, without the JVM, as in the sections above: `fused_pipeline`
646.1 instructions per tuple in the base and 646.3 in the branch. In the threaded benchmarks
the count depends on how Valgrind, which runs one thread at a time, interleaves the threads
(in one pair of `threaded_dynamic` runs 2979 and 1635, the difference being how often a push
found the queue's lock taken and retried), so the hot functions were compared instead:
`SPSCEnforcer::push` (177 instructions), `ScheduledQueue::schedule` (1133), `reSchedule`
(1403), `execute` (210), `waitForWork` and `queuesMayHaveWork`, `ActiveQueue::run` (575),
`PortSignal::submitToActiveQueue` (193) and `submitToScheduledPort` (44) have the same
instructions in both builds, apart from displacements (the members moved) and alignment
padding. The first version kept the queue address in a local in `SPSCEnforcer::push`, and
gcc held it in one more callee-saved register (a push and a pop per call); it reads the
member, as the base did.

### Gates

A = base, B = branch, A2 = base again; mimalloc (the default); default set, 5 runs per
install (raw results
[A](benchmark-results/20261215-sched-sharing-ab-base.json),
[B](benchmark-results/20261215-sched-sharing-ab-branch.json),
[A2](benchmark-results/20261215-sched-sharing-ab-base-2.json)):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| fused_pipeline | throughput | 16.966 M/s | 16.810 M/s | 16.670 M/s | -0.0% | -1.7% | 2.4 / 1.4 / 1.7% | 1 / 1 of 5 |
| fused_pipeline_nofacade | throughput | 17.066 M/s | 17.253 M/s | 16.358 M/s | +3.2% | -4.2% | 2.1 / 2.5 / 3.5% | 3 / 0 of 5 |
| fused_pipeline_strings | throughput | 5.792 M/s | 5.790 M/s | 5.749 M/s | +0.3% | -0.7% | 4.2 / 1.2 / 2.4% | 2 / 1 of 5 |
| threaded_port | throughput | 8.876 M/s | 8.873 M/s | 8.752 M/s | +0.7% | -1.4% | 4.0 / 3.4 / 4.5% | 2 / 2 of 5 |
| threaded_dynamic | throughput | 3.101 M/s | 5.091 M/s | 2.923 M/s | +69.0% | -5.7% | 2.0 / 2.6 / 2.0% | 5 / 0 of 5 |
| threaded_elastic | throughput | 13.435 M/s | 13.215 M/s | 13.243 M/s | -0.9% | -1.4% | 2.6 / 3.0 / 1.9% | 0 / 4 of 5 |
| threaded_elastic | CPU/tuple | 74 ns | 76 ns | 75 ns | -1.2% | -1.7% | 2.4 / 2.7 / 1.8% | 0 / 5 of 5 |
| windowed_aggregate | throughput | 7.024 M/s | 6.977 M/s | 6.801 M/s | +0.9% | -3.2% | 4.1 / 2.1 / 4.6% | 1 / 0 of 5 |
| latency_fused | p90 | 257 ns | 287 ns | 280 ns | -6.9% | -8.9% | 10.6 / 4.0 / 4.1% | 0 / 3 of 5 |
| latency_threaded | p99 | 42.0 us | 74.2 us | 166.8 us | +28.9% | -297.4% | 48.1 / 36.3 / 47.3% | 0 / 0 of 5 |
| tcp_hop | throughput | 7.207 M/s | 7.573 M/s | 7.324 M/s | +4.2% | +1.6% | 1.2 / 4.8 / 4.9% | 4 / 1 of 5 |
| latency_tcp | p90 | 22.3 us | 28.5 us | 32.5 us | -4.3% | -45.5% | 23.6 / 33.8 / 22.6% | 1 / 2 of 5 |

`threaded_dynamic` +69% (every run above both base medians, CVs 2.0-2.6%). The fused
benchmarks, `windowed_aggregate`, `threaded_port` and `tcp_hop` are within 0-4%; nothing that
does not use the scheduler moved beyond its scatter, so no aligned builds were needed.
`threaded_elastic` -0.9% (CPU per tuple +1.2%, A2 drifted by -1.4% and -1.7%): its push is a
direct call through the same instructions. `latency_fused`'s p90 -6.9% with A2 drifting by
-8.9%. The latency benchmarks' tails drifted more between
A and A2 than between A and B (`latency_threaded` p99 by 297%; `compare.py` failed A2 against
A on it, as B against A).

The scheduler set, 10 runs per install, in both orders, with mimalloc and with glibc's
`malloc` (`run.sh --allocator`). mimalloc, A = base, B = branch (raw results
[A](benchmark-results/20261215-sched-sharing-sched-mimalloc-ab-base.json),
[B](benchmark-results/20261215-sched-sharing-sched-mimalloc-ab-branch.json),
[A2](benchmark-results/20261215-sched-sharing-sched-mimalloc-ab-base-2.json)):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| threaded_port | throughput | 8.635 M/s | 8.533 M/s | 8.604 M/s | -1.0% | -0.4% | 3.7 / 1.4 / 4.8% | 2 / 7 of 10 |
| threaded_dynamic | throughput | 2.997 M/s | 4.970 M/s | 3.019 M/s | +65.2% | +0.7% | 2.9 / 2.2 / 2.2% | 10 / 0 of 10 |
| threaded_elastic | throughput | 13.388 M/s | 12.820 M/s | 12.776 M/s | -2.0% | -4.6% | 3.6 / 2.8 / 3.0% | 1 / 5 of 10 |
| threaded_elastic | CPU/tuple | 75 ns | 78 ns | 78 ns | -2.0% | -4.1% | 3.3 / 2.9 / 2.9% | 1 / 5 of 10 |
| latency_threaded | p99 | 130.9 us | 195.4 us | 131.4 us | -49.0% | -0.4% | 35.1 / 98.5 / 90.7% | 3 / 7 of 10 |
| elastic_adapt | throughput | 0.368 M/s | 0.374 M/s | 0.365 M/s | +2.0% | -0.8% | 1.6 / 1.8 / 1.4% | 9 / 1 of 10 |

mimalloc, A = branch, B = base, so here B's losses are the branch's gains
([A](benchmark-results/20261215-sched-sharing-sched-mimalloc-reverse-ab-branch.json),
[B](benchmark-results/20261215-sched-sharing-sched-mimalloc-reverse-ab-base.json),
[A2](benchmark-results/20261215-sched-sharing-sched-mimalloc-reverse-ab-branch-2.json)):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| threaded_port | throughput | 8.390 M/s | 8.332 M/s | 7.792 M/s | +3.0% | -7.1% | 3.2 / 6.3 / 4.6% | 5 / 2 of 10 |
| threaded_dynamic | throughput | 4.987 M/s | 2.957 M/s | 4.606 M/s | -38.4% | -7.6% | 2.6 / 2.8 / 5.6% | 0 / 10 of 10 |
| threaded_elastic | throughput | 12.855 M/s | 12.719 M/s | 11.618 M/s | +3.9% | -9.6% | 2.2 / 2.2 / 8.8% | 4 / 0 of 10 |
| threaded_elastic | CPU/tuple | 78 ns | 79 ns | 86 ns | +4.1% | -10.3% | 2.1 / 2.1 / 10.8% | 4 / 0 of 10 |
| latency_threaded | p99 | 92.7 us | 99.2 us | 201.5 us | +32.6% | -117.4% | 49.4 / 65.1 / 56.2% | 4 / 2 of 10 |
| elastic_adapt | throughput | 0.372 M/s | 0.363 M/s | 0.360 M/s | -0.8% | -3.3% | 1.9 / 1.1 / 0.9% | 0 / 3 of 10 |

glibc's `malloc`, A = base, B = branch
([A](benchmark-results/20261215-sched-sharing-sched-glibc-ab-base.json),
[B](benchmark-results/20261215-sched-sharing-sched-glibc-ab-branch.json),
[A2](benchmark-results/20261215-sched-sharing-sched-glibc-ab-base-2.json)):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| threaded_port | throughput | 7.746 M/s | 7.701 M/s | 7.841 M/s | -1.2% | +1.2% | 5.6 / 5.6 / 13.8% | 4 / 5 of 10 |
| threaded_dynamic | throughput | 2.619 M/s | 4.703 M/s | 2.609 M/s | +79.9% | -0.4% | 4.8 / 4.8 / 6.8% | 10 / 0 of 10 |
| threaded_elastic | throughput | 13.047 M/s | 11.857 M/s | 12.799 M/s | -8.2% | -1.9% | 4.3 / 11.8 / 2.3% | 0 / 9 of 10 |
| threaded_elastic | CPU/tuple | 77 ns | 84 ns | 78 ns | -9.0% | -1.8% | 4.5 / 14.3 / 2.1% | 0 / 9 of 10 |
| latency_threaded | p99 | 78.3 us | 74.0 us | 74.3 us | +3.0% | +5.2% | 48.3 / 33.3 / 63.5% | 5 / 5 of 10 |
| elastic_adapt | throughput | 0.354 M/s | 0.362 M/s | 0.354 M/s | +2.3% | -0.1% | 1.4 / 1.4 / 1.2% | 9 / 1 of 10 |

glibc's `malloc`, A = branch, B = base
([A](benchmark-results/20261215-sched-sharing-sched-glibc-reverse-ab-branch.json),
[B](benchmark-results/20261215-sched-sharing-sched-glibc-reverse-ab-base.json),
[A2](benchmark-results/20261215-sched-sharing-sched-glibc-reverse-ab-branch-2.json)):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| threaded_port | throughput | 8.111 M/s | 7.948 M/s | 7.965 M/s | -1.1% | -1.8% | 3.9 / 5.5 / 3.4% | 1 / 5 of 10 |
| threaded_dynamic | throughput | 4.945 M/s | 2.545 M/s | 4.837 M/s | -48.0% | -2.2% | 2.3 / 6.9 / 3.7% | 0 / 10 of 10 |
| threaded_elastic | throughput | 12.845 M/s | 12.928 M/s | 12.563 M/s | +1.8% | -2.2% | 3.3 / 2.9 / 5.2% | 8 / 1 of 10 |
| threaded_elastic | CPU/tuple | 78 ns | 77 ns | 79 ns | +1.5% | -1.4% | 3.2 / 2.7 / 5.5% | 7 / 1 of 10 |
| latency_threaded | p99 | 153.8 us | 158.5 us | 199.0 us | +10.1% | -29.4% | 67.8 / 29.9 / 48.4% | 5 / 2 of 10 |
| elastic_adapt | throughput | 0.374 M/s | 0.360 M/s | 0.366 M/s | -2.7% | -2.3% | 1.2 / 1.0 / 1.4% | 0 / 10 of 10 |

Pooled over the four gates (30 runs per install and allocator):

| benchmark | allocator | base: median, CV | branch: median, CV | branch |
|---|---|---|---|---:|
| `threaded_dynamic` | glibc | 2.608 M/s, 6.0% | 4.829 M/s, 4.3% | +85.2% |
| | mimalloc | 2.998 M/s, 2.7% | 4.928 M/s, 4.6% | +64.4% |
| `threaded_port` | glibc | 7.853 M/s, 8.8% | 7.916 M/s, 5.1% | +0.8% |
| | mimalloc | 8.530 M/s, 5.3% | 8.351 M/s, 5.7% | -2.1% |
| `threaded_elastic` | glibc | 12.916 M/s, 3.2% | 12.520 M/s, 8.4% | -3.1% |
| | mimalloc | 12.913 M/s, 3.6% | 12.620 M/s, 7.5% | -2.3% |
| `latency_threaded` p99 | glibc | 98 us, 50% | 127 us, 70% | |
| | mimalloc | 121 us, 73% | 146 us, 88% | |
| `elastic_adapt` | glibc | 0.355 M/s, 1.4% | 0.367 M/s, 1.9% | +3.4% |
| | mimalloc | 0.365 M/s, 1.4% | 0.370 M/s, 2.2% | +1.4% |

`threaded_dynamic` is faster in every run of every gate (10 of 10 beyond both medians, in
both orders, with both allocators): +65% and +80% in the forward gates, the base 38% and 48%
slower in the reverse ones. Under glibc the base's runs had a fast mode (7 of its 44 runs in
this boot, screenings included, 10-24% above the median, the others within 7% below it); the
branch's had none (36 runs, CV 4.7%, no gap between neighbouring runs above 2.6%), and its
glibc and mimalloc medians are 2% apart, the base's 15%.

The others move within their scatter: `threaded_port` -1.0% and -1.2% in the forward
gates; in the reverse ones the base +3.0% (A2 drifted by -7.1%) and -1.1%.
`threaded_elastic`'s pooled medians are 2-3% lower, from a few slow runs (8.5-10.0 M/s, three
of them in the two gates whose A2 or first B runs were disturbed: CV 8.8-11.8% there); its
gates give -2.0%, -8.2% (with two of those runs), and +3.9% and +1.8% for the base, and a
separate round-robin set of 10 runs each (no gate) gave base and branch 12.46 and 12.71 M/s
under glibc and 12.24 and 12.24 under mimalloc, with slow runs in both. Its push is a direct
call through the same instructions, and its scheduler threads stay idle. `latency_threaded`'s
p99 scatters by 50-90% (A2 drifted by up to 297%); its p50 (15.5-16.5 us) and p90 (20-26 us)
are the same for both installs in every gate. `elastic_adapt` +1.4% and +3.4% (its window
ends before thread elasticity's first decision).

### Thread elasticity's limit

Long runs of `elastic_adapt` (50 million tuples, of which 47 timed, about 125-150 s), A and B
in turn, pinned to CPUs 1-3, with the adaptation's trace (throughput: tuples submitted by all
operators per second, 4 per source tuple) and the CPU time of each thread sampled every second;
and of a variant whose source blocks for 1 ms (`block(0.001)`, as if on I/O) before each burst
of 500 tuples, so that it keeps less than half a CPU busy while the work still needs more than
two threads (40 million tuples, not a benchmark of the suite). Three runs each: two with the
first build of the layout (indexes apart; the elasticity code is the same) and one with the
final one.

| run | base | branch |
|---|---|---|
| `elastic_adapt`, whole run | 0.319, 0.319, 0.320 M/s | 0.375, 0.378, 0.372 M/s (+16-18%) |
| `elastic_adapt`, adaptation | 2 threads: 1.44-1.49 M/s; at 60 s 3 threads: 0.85-0.90 M/s (-38-43%), back to 2 at 110 s | 2.96-2.98 of 3 CPUs busy in every period from 20 s on (source thread 0.99, scheduler threads 1.97): at most 2 threads; 1.47-1.52 M/s all along |
| bursty source, whole run | 0.295, 0.307, 0.279 M/s | 0.301, 0.320, 0.285 M/s |
| bursty source, adaptation | 2 threads: 1.05-1.12 M/s; at 60 s 3 threads, kept: 1.12-1.31 M/s | 2.34-2.38 of 3 CPUs busy with 2 threads (source 0.39): at most 3; at 60 s 3 threads, kept: 1.15-1.34 M/s (2.79-2.86 busy) |

In `elastic_adapt` the source thread and the two scheduler threads kept 2.97 of the 3 CPUs
busy; a third scheduler thread could only take time from them. With the bursty source 0.6 of
a CPU was idle, the limit allowed the third thread, and it raised the throughput by 6-17% in
both builds, which kept it (the final build's run tried two threads again for 10 s at 120 s,
as the base's adaptation may). The benchmark's own window (13 to 26 s) ends before the first
thread adaptation, so the gates do not see this.

**Review of the limit.** Review found that the first version also applied the limit to a
thread count that had been measured, and measured better: with `threads=8` on two CPUs that
other threads keep busy, the adaptation steps from 8 to 6 threads (to measure fewer) and then
could not go back to 8, as the base does. It also read the CPU count from cgroup v1's quota
as a whole number (a quota of half a CPU gave 0: no thread could ever be added) and did not
read cgroup v2's `cpu.max`. Since `6c4fec7` the limit applies only to counts not measured yet,
and the budget is the affinity mask, at most the cgroup v1 or v2 quota, fractional, at least 1
([THREADING.md](THREADING.md#thread-elasticitys-limit)). `elastic-thread-adapter-test`
replays the scenario: 6 8 8 8 8 8 thread counts with the fix, 6 6 6 6 6 6 with the first
version's logic. Same-boot runs of the base (A0), the branch before the fix (`107c759`) and
after it (`6c4fec7`), in turn:

| run | base | branch before the fix | branch |
|---|---|---|---|
| `elastic_adapt`, 50 million tuples, 2 runs | 0.309, 0.308 M/s; 3 threads at 60 s | 0.362, 0.364 M/s (+17-18%); stays at 2 | 0.357, 0.365 M/s (+16-18%); stays at 2 |
| bursty source, 40 million tuples, 1 run | 0.286 M/s; 3 threads at 60 s | 0.291 M/s; 3 threads at 60 s | 0.291 M/s; 3 threads at 60 s, kept |

`threaded_elastic` and `elastic_adapt`, 10 runs per install, A = the branch before the fix,
B = the branch (raw results
[A](benchmark-results/20261215-sched-sharing-fix-ab-head.json),
[B](benchmark-results/20261215-sched-sharing-fix-ab-fixed.json),
[A2](benchmark-results/20261215-sched-sharing-fix-ab-head-2.json)):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| threaded_elastic | throughput | 12.675 M/s | 12.456 M/s | 12.491 M/s | -1.0% | -1.5% | 3.4 / 10.4 / 11.2% | 3 / 6 of 10 |
| threaded_elastic | CPU/tuple | 78 ns | 80 ns | 80 ns | -0.7% | -1.9% | 3.6 / 12.3 / 15.3% | 2 / 5 of 10 |
| elastic_adapt | throughput | 0.369 M/s | 0.366 M/s | 0.367 M/s | -0.4% | -0.5% | 1.5 / 0.7 / 1.1% | 1 / 6 of 10 |

and A = base, B = the branch
([A](benchmark-results/20261215-sched-sharing-fix-ab-base.json),
[B](benchmark-results/20261215-sched-sharing-fix-ab-branch.json),
[A2](benchmark-results/20261215-sched-sharing-fix-ab-base-2.json)):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| threaded_elastic | throughput | 12.353 M/s | 11.787 M/s | 12.518 M/s | -5.2% | +1.3% | 10.0 / 7.8 / 4.7% | 2 / 8 of 10 |
| threaded_elastic | CPU/tuple | 80 ns | 84 ns | 80 ns | -5.6% | +1.0% | 10.4 / 9.3 / 4.7% | 2 / 7 of 10 |
| elastic_adapt | throughput | 0.351 M/s | 0.364 M/s | 0.358 M/s | +2.9% | +1.9% | 2.1 / 1.1 / 0.9% | 9 / 0 of 10 |

`elastic_adapt`'s timed window (13-26 s) ends before thread elasticity's first decision:
-0.4% against the branch before the fix and +2.9% against the base. Neither benchmark reaches
a thread decision (`threaded_elastic` ends before 10 s), so the fix cannot move them; the +16-18%
of the long `elastic_adapt` runs holds.

`threaded_elastic` deserves a note. Over all of this boot's gates its branch runs were 2% slower
at the median (12.59 against 12.85 M/s, 105 and 110 runs), and the gate above gives -5.2%;
but the per-gate results range from -8.2% to +3.9%, its push executes the same instructions
(Cachegrind: 908.2 against 908.5 per tuple, no simulated L1 misses per tuple in either), and
round-robin runs, which spread the machine's drift over both installs, give 0.0% and +2.0%
(10 runs each, mimalloc and glibc) and -0.4% (12 runs; trimmed means 12.02 against 12.07
M/s). With both runtimes built with `ALIGN_FUNCTIONS=64 ALIGN_LOOPS=32` (raw results
[A](benchmark-results/20261215-sched-sharing-aligned-ab-base.json),
[B](benchmark-results/20261215-sched-sharing-aligned-ab-branch.json),
[A2](benchmark-results/20261215-sched-sharing-aligned-ab-base-2.json)):

| benchmark | metric | A | B | A2 | B vs A, A2 | A2 drift | CV A / B / A2 | B runs above / below both |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| threaded_elastic | throughput | 12.848 M/s | 12.166 M/s | 12.248 M/s | -3.0% | -4.7% | 7.9 / 8.7 / 9.4% | 1 / 7 of 10 |
| threaded_elastic | CPU/tuple | 78 ns | 82 ns | 81 ns | -3.1% | -4.6% | 8.8 / 11.0 / 10.2% | 1 / 6 of 10 |
| fused_pipeline | throughput | 15.958 M/s | 15.488 M/s | 14.569 M/s | +1.5% | -8.7% | 5.5 / 5.3 / 12.2% | 1 / 4 of 10 |
| threaded_dynamic | throughput | 2.952 M/s | 4.665 M/s | 3.024 M/s | +56.1% | +2.4% | 2.3 / 3.1 / 5.0% | 10 / 0 of 10 |

the branch lies between A and A2 (A2 drifted by -4.7%), and 12 round-robin runs of the aligned
builds gave -4.4% (trimmed means). The machine was noisy for these late sets (CVs of 7-12%,
against 1.4-1.8% for `threaded_elastic` on 2026-12-13), with slow runs of 8.5-10 M/s in every
install. So a loss of up to 2% cannot be ruled out, nor shown; it is within every gate's
limit. A gate on a quiet machine would settle it.

In a container with `docker run --cpus=3` (and pinned to CPUs 1-3) the PE reads a budget of
3 CPUs from the container's quota (cgroup v1 on this host: `cpu.cfs_quota_us`; cgroup v2's
`cpu.max` is covered by `cpu-budget-test`), sees 2.93-2.95 of them busy, and stays at two
threads: `elastic_adapt` at 0.365 M/s over 50 million tuples.

### Verdict

- **Merge.** `threaded_dynamic` +64-85%, independent of the allocator, and not bimodal any
  more; its CPU per tuple halves. Nothing else moves beyond its scatter, and the hot functions
  execute the same instructions; `threaded_elastic` is within every gate's limit, but whether
  its 2% lower median over the boot is real needs a gate on a quiet machine
  ([above](#thread-elasticitys-limit)).
- **What was shared:** each queue's lock flags with the queue address that the other side
  reads for every item, and, by the allocator's choice, the scheduler's small objects with
  others (the last queue's lock flags with the array of queue addresses in two of three starts
  under glibc); in threaded ports the mutexes and condition variables with the members read
  for every item. A queue's head and tail stay together: each side reads both.
- **Thread elasticity** counts what the PE's threads keep busy, against the PE's CPU budget
  (affinity, at most the cgroup v1 or v2 quota, at least 1): no third thread in `elastic_adapt`
  (+16-18% over a long run), one where a CPU is idle, and a thread count measured better may
  always be taken again.
- `threaded_dynamic`'s 17-21% under mimalloc against glibc's `malloc`
  ([above](#why-threaded_dynamic-gains)) is gone: the allocator no longer decides which of
  the scheduler's objects share lines.

## Result: data-plane TLS

`mod/data-tls` gives the connections between PEs mutual TLS 1.3 (OpenSSL 3.0.13 of the
builder image; see [KUBERNETES.md](KUBERNETES.md#tls-between-pes-the-data-plane)),
behind `tls.dataPlane.enabled`. Two questions: does the plain transport, the default, stay
as it was; and what does TLS cost.

**Result:** the plain transport is unchanged per message (its connections are now accepted
by a thread of their own, with deadlines and limits: see
[KUBERNETES.md](KUBERNETES.md#tls-between-pes-the-data-plane)): the same throughput and latency within the
drift between the runs of the base, and 1-2% fewer instructions per message (also after the
review, which moved the accepting of connections to a thread of its own: see
[below](#after-the-review-the-acceptor-thread)). TLS costs 39-45% of the messages per second
with 64-byte messages, 22-27% with 1 KiB and 19-26% of the bytes per second with 64 KiB
(four gates); the CPU time per message of the two processes doubles for 64 bytes and grows
by 50-60% for the others; the median latency of a hop grows by 4-7 us (17 us plain). That
is why data-plane TLS is off by default.

### Method

- `tcp_hop` and `latency_tcp` do not use the PE-to-PE transport (`TCPSink` and
  `TCPSource`, see [above](#standalone-mode-and-the-network-hop)), so they cannot gate it.
  `transbench` does: the sender and the receiver of TRANS (`TCPSender`, `TCPReceiver`,
  `TCPConnection`, the connection handshake, the name service on files), in two processes
  pinned to CPUs 2 and 3, over the loopback interface, heartbeats on as in a PE. Throughput:
  2,000,000 messages of 64 bytes, 1,000,000 of 1 KiB, 50,000 of 64 KiB, as fast as the
  sender writes them (the first tenth not measured), messages per second at the receiver and
  CPU time per message of both processes (`getrusage`). Latency: 100,000 messages of 64 bytes
  at 20,000 per second, from the write to the receiver's callback (`CLOCK_MONOTONIC`).
  `benchmarks/trans.sh -r 10 BINARY` runs the cases ten times and prints medians and CVs; with
  TLS, `transbench` makes a CA and a certificate at run time, in a temporary directory.
- A = `modernization` at `5de9293`: its install's libraries, and `transbench` compiled
  against its headers (the TRANS and UTILS headers this branch changes, taken from
  `5de9293`; the other headers are the same). B = `mod/data-tls`. Same flags (Release,
  default options), same builder image. Two gates in one boot, each A, B, A2, B with TLS,
  B2; load 0.3 to 1.6 (other agents' builds: the CVs of the second gate are 3-12% for
  throughput). The first gate's B run stopped at its 64 KiB case (a port in TIME_WAIT;
  `transbench` now tries another port), so its B2 stands in for B there.
- Instructions per message, Callgrind, of the receiver's loop and the sender's
  `TCPSender::write` (inclusive): 10,000 messages paced at 1,000 per second, so that each
  message is one wakeup of the receiver (in throughput mode the number of messages per read
  depends on the timing, and so does the count per message).
- Raw lines: [`20261215-data-tls-transbench.json`](benchmark-results/20261215-data-tls-transbench.json).

### The plain transport

Medians of ten runs; msgs/s for throughput, us for latency.

| Case | A | B | A2 | B2 |
|---|---|---|---|---|
| 64 B, gate 1 | 854,216 | (B2) | 884,374 | 850,093 |
| 1 KiB, gate 1 | 603,692 | (B2) | 593,556 | 597,467 |
| 64 KiB, gate 1 | 37,566 | (B2) | 37,563 | 37,670 |
| latency p50 / p99, gate 1 | 17.45 / 120.4 | (B2) | 17.4 / 86.5 | 17.3 / 100.4 |
| 64 B, gate 2 | 798,118 | 846,525 | 825,692 | 857,122 |
| 1 KiB, gate 2 | 582,366 | 590,026 | 576,816 | 585,740 |
| 64 KiB, gate 2 | 36,414 | 43,241 | 35,774 | 37,128 |
| latency p50 / p99, gate 2 | 17.6 / 99.3 | 17.55 / 104.5 | 19.0 / 99.5 | 17.4 / 81.8 |

B is within A and A2, or above them, in every case; the p99 latencies scatter by 20-46%
(CV) on either side. Instructions per message (Callgrind, paced; both counts include the
receiver's shutdown exception, see [below](#after-the-review-the-acceptor-thread)): 64 bytes A 1,210, B 1,192
(-1.5%); 1 KiB A 1,482, B 1,465 (-1.1%); the sender's path is identical, the receiver's loop
(`run()`, now `runLoop<false>()`: a template on TLS, whose plain instance has the code the
loop had) a little shorter. In throughput mode the counts per message follow the batching
(64 KiB: 34,313 both).

### The cost of TLS

B without and with TLS (gate 1, the quieter; gate 2 in parentheses):

| Case | plain | TLS | change |
|---|---|---|---|
| 64 B, msgs/s | 850,093 | 506,007 | -40% (-45%) |
| 64 B, CPU ns per message (receiver + sender) | 1,880 (711 + 1,168) | 3,744 (1,785 + 1,958) | +99% |
| 1 KiB, msgs/s | 597,467 | 433,187 | -27% (-27%) |
| 1 KiB, CPU ns per message | 2,702 | 4,378 | +62% |
| 64 KiB, MB/s | 2,469 | 1,884 | -24% (-26%) |
| 64 KiB, CPU ns per message | 39,845 | 62,982 | +58% |
| latency p50 / p99, us | 17.3 / 100.4 | 21.4 / 88.6 | +4.1 us (+6.8) / within the scatter |

### After the review: the acceptor thread

The review moved the accepting of connections off the receive loop (an acceptor thread that
makes the handshakes and hands the connections over through an eventfd), changed the loop's
dispatch (the shutdown pipe and the hand-off are tagged by address), its loads of the
shutdown flag (relaxed) and the TLS write path (a BIO that sends with `MSG_NOSIGNAL`, a
would-block test before `SSL_get_error`). The same gate again, one boot, A = the same base
(`5de9293`: `modernization` at `c030425` has no change under `src/cpp`), B = the branch
after the review, load 0.5 to 1.6 (other agents' work; CVs 2-13%):

| Case | A | B | A2 | B2 | B with TLS |
|---|---|---|---|---|---|
| 64 B, msgs/s | 817,872 | 856,447 | 852,928 | 870,573 | 521,532 |
| 1 KiB, msgs/s | 593,318 | 547,530 (cv 11.7%) | 577,138 | 571,346 | 445,668 |
| 64 KiB, msgs/s | 38,190 | 33,937 | 40,041 | 36,475 | 30,181 (1,978 MB/s) |
| latency p50 / p99, us | 19.55 / 73.8 | 17.5 / 78.6 | 17.3 / 53.6 | 17.6 / 75.7 | 21.5 / 98.7 |
| CPU ns per message, 64 B | 1,960 | 1,890 | 1,885 | 1,852 | 3,667 |

B's 1 KiB and 64 KiB medians fell below A and A2 in this gate, with the sender's CPU time
per message up as much as the receiver's (the sender's code is the same). An interleaved run
of those two cases settles it: 20 pairs each, A and B alternating which goes first, 1 KiB A
547,427 / B 544,720 msgs/s (CVs 17%), 64 KiB A 31,326 / B 31,458, the CPU time per message
of either process within 2%. And the instructions per message (Callgrind, as above, but
without the `ShutdownRequestedException` that the receiver throws once when it stops,
2.8 million instructions: a run that stops through the flag instead throws none, which
made one of the branch's paced runs look 280 instructions per message cheaper):

| Case | A | B |
|---|---|---|
| 64 B, paced | 930-932 | 912-914 (-2.0%) |
| 1 KiB, paced | 1,204 | 1,188 (-1.3%) |
| 64 KiB, throughput | 34,427-34,428 | 34,432-34,433 (+0.02%) |

So the plain path is unchanged per message. With TLS, B costs what it cost before the review: -39% of
the messages per second at 64 B, -22% at 1 KiB, -19% of the bytes at 64 KiB, the CPU time
per message +95%, +53%, +50%, the median latency +4 us. Raw lines: `gate3` and
`interleaved` in
[`20261215-data-tls-transbench.json`](benchmark-results/20261215-data-tls-transbench.json).

### After the second review: the acceptor makes room

The second review changed the acceptor (a new connection closes the oldest one still in its
handshake instead of being refused; a TLS deadline of its own; counters) and the receive
loop's hand-over path (connections closed when a registration throws). The gate again, one
boot, same base, load 0.7 to 1.5:

| Case | A | B | A2 | B2 | B with TLS |
|---|---|---|---|---|---|
| 64 B, msgs/s | 799,393 | 872,527 | 851,491 | 878,450 | 532,498 |
| 1 KiB, msgs/s | 581,934 | 578,486 | 587,180 | 593,500 | 455,915 |
| 64 KiB, msgs/s | 35,495 (cv 20%) | 33,812 (cv 28%) | 39,446 | 42,265 | 28,866 (1,892 MB/s) |
| latency p50 / p99, us | 17.7 / 62.2 | 20.75 / 74.2 | 17.7 / 59.1 | 17.3 / 53.2 | 21.3 / 75.8 |

B's 64 KiB and latency medians looked off (B2, the same binary, did not), so those two cases
ran interleaved, 20 pairs each, A and B alternating which goes first: 64 KiB A 41,562 / B
45,587 msgs/s (CVs 16-22%), the CPU time per message of either process within 8% (B's
lower); latency p50 16.8 / 16.8 us, p99 43.7 / 44.6. Instructions per message without the
receiver's shutdown exception: 64 B paced 932 / 913, 1 KiB paced 1,204 / 1,187, 64 KiB
34,424 / 34,379. The plain path is unchanged per message; with TLS: -39%, -22% and -23%,
the CPU time per message +97%, +54%, +58%, the median latency +4 us. Raw lines: `gate4` and
`interleaved2` in
[`20261215-data-tls-transbench.json`](benchmark-results/20261215-data-tls-transbench.json).

Where it goes: every message is a TLS record (the transport writes each tuple at once; a
record per tuple keeps the latency), and OpenSSL 3.0's record layer costs far more per
record than the cipher: under Callgrind, AES-GCM (`CRYPTO_gcm128_*`) is 2-3% of a 64-byte
record's instructions, while parameter lookups (`OSSL_PARAM_locate`, `strcmp`), `BIO_ctrl`
and five heap allocations per record (`CRYPTO_malloc`, on each side) dominate. Large
messages pay the cipher and a copy into 16 KiB records. What would lower it (follow-ups,
see [HANDOFF.md](HANDOFF.md)): several small tuples per record (a flush policy, as `TCPSink`
has), kernel TLS (`SSL_OP_ENABLE_KTLS`, which needs the `tls` module loaded on the nodes:
a PE cannot load it), a later OpenSSL (3.2 reworked the record layer).

### Revocation and the hardening (`mod/dtls-hardening`)

`mod/dtls-hardening` adds revocation (a CRL per CA, checked by OpenSSL at each handshake, both
ways), checks of the open connections when the TLS files change (from the acceptor and the
heartbeat thread, not the receive loop), caps on connections past TLS (the acceptor), and
moves the receive loop's hand-over of new connections to a function of its own. Nothing of it
runs per message: the CRL is checked when a connection is made, the files are looked at by
the acceptor (every second) and the heartbeat thread (every 3 s), and the receive loop sees
an eventfd only when they changed (TLS only: the plain loop has no such event). Questions:
is the plain path unchanged per message, and does TLS cost the same per message.

**Result:** the plain path is unchanged within what can be measured: 2 instructions more per
message under Callgrind (+0.2%; GCC keeps the shutdown flag's address on the stack instead of
a register in the receive loop, a register-allocation choice that moving the hand-over out of
the loop did not change; the loop's code is 118 instructions shorter), and throughput and
latency within the scatter of the base: 64-byte messages -2% (30 interleaved pairs, CVs
11-13%), 1 KiB +1%, 64 KiB and latency the same. TLS costs the same per message with the CRL
check as without; a handshake costs more (the CRL's lookup and signature check, about 2.8
million instructions once per connection, client side).

Method: A = `modernization` at `66ef9c5` (the base, built from a copy of its sources), B =
`mod/dtls-hardening`, the same image and flags, `benchmarks/trans.sh -r 10` run in the
builder image, one boot. Gate 2 (B as merged) ran on a quieter machine (load 0.3 to 1.8);
gate 1 (B before the hand-over function and the atomic of `TCPInstance::secure_`, neither on
the message path) while another agent's kind clusters ran (load 1.3 to 4.6). CVs 4-16% for
throughput, 25-60% for p99. Callgrind (paced, one message per wakeup; `TCPReceiver::runLoop`
and `TCPSender::write` inclusive) settles the per-message question. Raw lines:
[`20261216-dtls-hardening-transbench.json`](benchmark-results/20261216-dtls-hardening-transbench.json).

Gate 2, medians of ten runs, msgs/s or us:

| Case | A | B | A2 | B2 | A, TLS | B, TLS |
|---|---|---|---|---|---|---|
| 64 B | 968,625 | 939,147 | 968,208 | 921,511 | 553,419 | 537,486 |
| 1 KiB | 666,080 | 626,347 | 673,226 | 650,054 | 507,410 | 512,328 |
| 64 KiB | 36,057 | 36,024 | 35,368 | 37,305 | 28,742 | 29,128 |
| latency p50 / p99 | 19.15 / 58.1 | 19.2 / 59.3 | 19.95 / 66.4 | 19.3 / 74.7 | 23.45 / 75.5 | 23.3 / 87.9 |
| CPU ns per message, 64 B | 1,648 | 1,697 | 1,651 | 1,723 | 3,303 | 3,417 |

B's 64 B and 1 KiB medians fell 3-6% below A and A2 (CVs 4-16%), so those cases ran
interleaved, 30 pairs, A and B alternating which goes first: 64 B A 974,030 / B 951,862
msgs/s (CVs 11-13%; receiver 616 / 634 ns per message, sender 1,022 / 1,048), 1 KiB A 627,633
/ B 635,704 (CVs 8-15%; receiver 934 / 926, sender 1,588 / 1,568). Gate 1 gave the same
picture (64 B: A 1,237,200, B 1,185,670, A2 1,072,420, B2 1,089,540; 20 interleaved pairs
A 1,152,060 / B 1,108,570; 1 KiB pairs A 754,846 / B 801,159; TLS pairs 64 B A 593,174 / B
663,740, 1 KiB A 514,294 / B 495,932).

Instructions per message, Callgrind, paced at 1,000 per second; runs of 10,000 and 20,000
messages, whose difference is the cost of 10,000 messages without the costs per run:

| Case | A | B |
|---|---|---|
| 64 B plain, per message | 909.6 | 911.6-911.9 (+0.2%) |
| 1 KiB plain, per message in a run of 10,000 | 1,465-1,466 | 1,468 |
| 64 KiB plain, throughput, per message | 34,376-34,377 | 34,237-34,377 |
| 64 B TLS, a run of 10,000 / 20,000 | 140.4 / 283.6 million | 143.2 / 283.7 million |

The TLS runs differ by 2.8 million instructions in the first pair and 0.05 million in the
second: a cost per run (the client's handshake checks the CRL), not per message.

## Noise and how to get trustworthy numbers

* **Absolute numbers need dedicated hardware.** On a shared or virtualized machine,
  use only relative comparisons: run BASE and NEW on the same machine, close
  together in time, with the same options, and preferably alternate them
  (base, new, base, new) when the result is borderline.
* **Same machine, same boot.** On a cloud VM the underlying host can change
  across a reboot: the development container reported a 2.10 GHz Xeon before one
  reboot and a 2.30 GHz Xeon after it. `compare.py` warns when the CPU model,
  host name, kernel, CPU count or pinning differ; treat such a comparison as
  invalid and re-run the baseline.
* **Idle machine.** `run.sh` warns loudly when the 1-minute load average is above
  `--max-load` (0.5) and `--require-idle` aborts instead. Official runs should use
  `--require-idle`. The load at the end of the run is recorded too.
* **Pinning.** `--cpus 1-3` pins all benchmark processes with `taskset`. Give
  at least three CPUs: `threaded_dynamic` and `elastic_adapt` have three busy
  threads (source and two workers), the threaded-port and latency benchmarks two,
  the TCP benchmarks two processes. The dynamic model's thread limits follow the
  CPUs the PE may run on (`sched_getaffinity`): with `--cpus 1-3`,
  `elastic_adapt` may grow to three scheduler threads. Avoid CPU 0 (interrupts) and SMT siblings of busy cores. Use the
  same list for BASE and NEW.
* **Frequency scaling.** Use the `performance` governor where you can; the governor
  is recorded. Turbo boost makes short runs faster than long ones.
* **Watch the CV.** A CV above a few percent means the machine is noisy; more
  repetitions (`--reps 10`) or longer runs (`--scale 2`) narrow the noise band.
* **Latency tails are the noisiest metric.** p99.9 and max depend on scheduler
  preemption and are not gated by default; p99 is (p90 for `latency_fused` and
  `latency_tcp`).
* **Container overhead.** The container uses the host network (`--network host`)
  and no CPU or memory limits, so the overhead should be negligible, but it has not
  been measured: keep BASE and NEW in the same mode (container vs `--image none`).

## Adding a benchmark

1. Write a main composite in `benchmarks/spl/bench/` that uses the shared sources
   and sinks in `Common.spl` (`SmallSource`, `PacedSource`, `ThroughputSink`,
   `LatencySink`), or prints the same JSON fields.
2. Add a line to `BENCH_TABLE` in `benchmarks/lib/inner.sh`: name, `single` or
   `pair`, main composite(s), sc flags, count, warm-up, extra submission-time
   values, sets (`default`, and `scheduler` for a threading benchmark).
3. Smoke-test it: `benchmarks/run.sh --profile smoke --reps 1 --bench <name>`.

A new benchmark is reported as "new" by `compare.py` until the baseline is re-run.
