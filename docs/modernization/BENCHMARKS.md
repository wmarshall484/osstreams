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
  warm-up. The clock starts at the first tuple past the warm-up and stops at the
  final punctuation, which the runtime sends after the source's last tuple.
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
  (`cpu_ns_per_tuple`, all threads). It is informational, not gated, but it shows
  spinning threads and changes in work per tuple that wall-clock throughput hides.
* **Threading model.** Every application states `@threading(model = manual)`
  (or `dynamic` for `threaded_dynamic`). The runtime default is `automatic`,
  which picks manual or dynamic from the number of operators, threads and logical
  CPUs (`PEImpl::resolveThreadingModel`), so without the annotation the same
  benchmark could exercise different code on different machines.
* **Repetitions.** Benchmarks run round-robin (`rep 1: all benchmarks, rep 2: all
  ...`) so slow drifts such as thermal throttling or background load spread over
  all benchmarks. Default R=5. Every run is a fresh process.
* **Start-up is not measured.** A standalone run starts a JVM (bundle launcher and
  the PE's Java runtime) and takes about 3 s before the first tuple (over 10 s on
  the first run after a reboot, with cold caches); this is outside the timed
  interval.

### Standalone mode and the network hop

Standalone mode runs the whole application in one PE
(`StandaloneApplicationImpl::createPE` creates a single `SplPE`), and distributed
mode needs the Kubernetes platform, so the PE-to-PE transport (`src/cpp/TRANS`)
cannot be exercised by a standalone benchmark. `tcp_hop` approximates the hop with
`TCPSink` -> `TCPSource` (binary format) between two standalone processes on
localhost; the receiver listens with `reconnectionPolicy: NoRetry`, so it emits
the final punctuation when the sender disconnects. This covers serialization,
the kernel socket path and deserialization, but not TRANS's own framing, buffer
management and threading. **Follow-up:** a TRANS-layer microbenchmark (a small C++
driver linking the transport library directly, or a two-PE run on a local
Kubernetes cluster).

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
* **No container:** `--image none --streams-install DIR` runs `lib/inner.sh`
  directly; the machine needs the install's runtime dependencies, `g++`, `java`
  (`JAVA_HOME` or on `PATH`) and `taskset` if pinning.

Requirements inside the image: bash, coreutils, grep, sed, awk, `timeout`, and
`taskset` for `--cpus`. The CentOS 7 legacy images and Ubuntu images both qualify.

The environment is recorded with every run: harness git commit and dirty flag,
image ID and digest, `STREAMS_INSTALL`, the SHA-256 of
`libstreams-spl-runtime.so` (identifies the runtime build), the install's
`build.json` if present, compiler and Java versions, the `-std` used for the
generated code, OS, kernel, CPU model, CPU count, pinning, frequency governor,
and the load average at start and end.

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
benchmarks and median p99 latency (`p99_ns`) of the latency benchmarks, except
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
  at least three CPUs: `threaded_dynamic` has three busy threads (source and two
  workers), the threaded-port and latency benchmarks two, the TCP benchmarks two
  processes. Avoid CPU 0 (interrupts) and SMT siblings of busy cores. Use the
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
   values.
3. Smoke-test it: `benchmarks/run.sh --profile smoke --reps 1 --bench <name>`.

A new benchmark is reported as "new" by `compare.py` until the baseline is re-run.
