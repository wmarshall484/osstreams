# OSStreams modernization: handoff

This file is for the owner of the fork (wmarshall484/osstreams) and for any engineer who
picks the work up: where things stand, what only the owner can do, what was decided, what
is open, and how to work on the code. State as of 2026-12-22.

## Start here

The modernization is finished as a body of work. No more features are being added. It is
on the fork in three lines:

| Line | Head | What it is | Tests |
|---|---|---|---|
| `modernization` | 55b26aa is the last commit that changed code | The integration branch and the full record: everything that was built, including what was later cut. The wrap-up merged after 55b26aa (this file, STACK.md) changed documents only. Pull request #1 into `main` is the owner's own. | At 55b26aa: 45 + 453 platform tests (2 skipped), 55 runtime tests, 53 under each sanitizer, 13 end-to-end scenarios |
| `stack/target` | 6051056 | `modernization` minus the agreed cuts | 45 + 445 (2 skipped), 55, 53 under each sanitizer, 12 scenarios, the hash check |
| `stack/v2/01-…` to `stack/v2/41-docs-index` | d2efe8b | The tree of `stack/target` as 41 stacked branches on upstream's `main` (c6287bd), each green by itself. Pull requests #2 to #42 on the fork: layer N is #(N+1). | at the top, the same as `stack/target` |

- **How they relate.** `stack/target` is `modernization` with the cuts applied as commits,
  and a few small changes it took from the stack (the hash check as a CI step, for one).
  The stack was replayed from history on upstream's `main`, one layer for each original
  workstream; its top has the same tree as `stack/target`. So the stack's commits are new
  ones: the stack and `modernization` hold the same code where they overlap, and neither
  merges into the other without conflicts.
- **Sizes.** At 55b26aa, `modernization` is 612 commits ahead of the fork's `main`:
  1,923 files, +235,614 / −9,578. The stack is 417 commits: 1,542 files, +92,515 /
  −9,589. The difference is the cuts, about 144,000 lines, most of them raw benchmark
  results (about 102,000) and the Python toolkit (about 37,000).
- **Nothing has been proposed upstream** (IBMStreams/OSStreams), and nothing will be unless
  the owner says so.
- **This file and [STACK.md](STACK.md) exist only on `modernization`.** The stack has the
  guides and an index of them, not the process notes.

Where to go from here:

| For | Read |
|---|---|
| The stack: its map, what is not in it and why, how to propose it upstream, what to polish first | [STACK.md](STACK.md) |
| The owner's own to-do list | [What only the owner can do](#what-only-the-owner-can-do) |
| What was decided, and why | [Decisions taken with the owner](#decisions-taken-with-the-owner) |
| What is open, by area | [Backlog](#backlog), with the detail in [Backlog details](#backlog-details) |
| What was built, and the test counts | [What is done](#what-is-done) |
| Which branches exist and what to do with each | [Branches](#branches) |
| Working on the code | [How merges are gated](#how-merges-are-gated), [CI failures and their causes](#ci-failures-and-their-causes), [Building](#building), [Environment notes](#environment-notes-the-cloud-container-used-so-far), [Conventions](#conventions) |
| The roadmap and the first decisions | [README.md](README.md) |

The guiding rule has not changed: performance is the project's moat. No change may
knowingly slow the runtime hot path.

## What only the owner can do

Each item was checked against the repository and the fork on 2026-12-22.

- [ ] **Decide what the fork's `main` becomes.** Today `main` (60e4e12) is upstream's
  `main` plus two commits that cancel each other (a handoff document added and reverted):
  the same tree as upstream. The two choices exclude each other: after either merge, the
  other line no longer merges (57 files in conflict, tried on a copy), because the stack's
  commits are new ones.
  - **Pull request #1: everything.** `main` gets `modernization`: all that was built, with
    the Python toolkit, certificate revocation, the raw benchmark results and the process
    notes. GitHub reports it mergeable today. The fork's default branch then holds more
    than what is proposed upstream, and the stack's pull requests stay only as the record
    of the layers.
  - **The stack: the cut-down tree.** `main` gets what is proposed upstream.
    `modernization` stays as a branch with the full record, and pull request #1 stays open
    or is closed unmerged. One merge does it (a merge commit, because of the two commits
    `main` has):

    ```sh
    git fetch origin
    git switch main && git merge --ff-only origin/main &&
    git merge --no-ff --no-edit origin/stack/v2/41-docs-index &&
    git diff --quiet HEAD origin/stack/target && echo "main has the tree of stack/target"
    ```

    Then `git push origin main`. Tried on a copy: the merge is clean and the line prints.
  - **What follows from it:** which line new work builds on. And the default branch is
    where GitHub takes scheduled workflows from, and whose Actions caches every other
    branch may read. Today `main` has no workflow and no cache: none of the fork's more
    than 1,000 workflow runs was started by a schedule, so the weekly `sanitizers` run
    and the `fuzz` workflow have never fired.
- [ ] **Delete the leftover branches.** The development environment could not delete
  branches. These nine are still on the fork and none is merged or needed:
  - `ci-speed-check` (80968a8), `ci-speed-tls` (f06afb2), `ci-speed-red` (16e1763):
    throwaway CI trials of `mod/ci-speed`;
  - `stack/v1/01-ci-noninteractive-build` (065470e): superseded by `stack/v2/01-…` (same
    tree, the earlier author identity);
  - `tmp/stack-v2-04-trial` (f2772af), `tmp/stack-v2-05-trial` (2eab2be),
    `tmp/stack-v2-06-trial` (52838f4), `tmp/stack-v2-07-trial` (50ddb21): CI trials of
    layers 4 to 7 before the real branches were pushed;
  - `wip/controller-restart` (19ee4a0): a snapshot, superseded by `mod/controller-restart`.

  ```sh
  git push origin --delete ci-speed-check ci-speed-tls ci-speed-red \
    stack/v1/01-ci-noninteractive-build \
    tmp/stack-v2-04-trial tmp/stack-v2-05-trial tmp/stack-v2-06-trial tmp/stack-v2-07-trial \
    wip/controller-restart
  ```

  The merged `mod/*` branches can go too: the heads of 47 are in `modernization`, and
  `mod/wrap-up`, which brought this file, makes 48.
  `git branch -r --merged origin/modernization --list 'origin/mod/*'` lists them. Keep
  `mod/width-keep` (shelved, not merged).
- [ ] **Publish the builder and runtime images, and tag a release.** Nothing publishes them
  today: no workflow pushes an image or logs in to a registry, and the fork has no tag and
  no release. The chart's default image,
  `docker.io/openstreams/streams-runtime:7.x86_64.release`, is in no public registry, so
  whoever installs the chart builds the image first. The image names default to upstream's
  namespace on Docker Hub (`DOCKER_REGISTRY ?= docker.io`, `DOCKER_NAMESPACE ?= openstreams`
  in the Makefile): publishing under another account means setting both. The targets are
  `make -C docker builder-modern-push` and `make runtime-image-push` ([BUILDING.md](BUILDING.md),
  [KUBERNETES.md](KUBERNETES.md#runtime-image)).
- [ ] **Give the Python toolkit its own repository.** It is cut from the stack and lives
  only on `modernization` (`contrib/streamsx.topology`, [PYTHON.md](PYTHON.md)). Its place
  is a fork of IBMStreams/streamsx.topology, as changes on top of release v2.2.0 (20d5179),
  which the vendored copy was imported from. The account already has
  `wmarshall484/streamsx.topology`, a fork of that repository from 2018: 71 branches, the
  newest commit of 2018-05-17, no tags. v2.2.0 is of 2022-07-24, so it is not there: fetch
  it into that fork and branch from it. `git diff ddd0b2d origin/modernization -- contrib/streamsx.topology`
  is every change made to the imported files; the vendored copy is trimmed and laid out
  differently from upstream's tree (`contrib/streamsx.topology/README.md` has the mapping),
  so the move is work, not a push.
- [ ] **Propose the stack upstream,** if and when wanted: [STACK.md](STACK.md#how-to-propose-it-upstream).
  The first step there is to ask the maintainer, before any pull request.
- [ ] **Free the fork's Actions cache.** GitHub keeps 10 GB of cache for a repository. One
  branch's entries are about 1.7 GB by the sizes in [BUILDING.md](BUILDING.md#caches) (the
  builder image 640 MB, three ccaches 47, 570 and 347 MB, Maven 120 MB), and the fork has
  102 branches, 42 of them the stack and its target. Runs found "Cache not found" for
  entries their branch had saved before, built the builder image again and compiled
  everything, so most runs start cold. Eviction is the likely cause; the cache usage could
  not be read from the development environment. Deleting the merged and abandoned branches
  (above) and their cache entries fixes it: the repository's Actions tab, Caches, or
  `gh cache list` and `gh cache delete <key>`. Once `main` has the workflows, its entries
  serve every new branch.

## Decisions taken with the owner

- **Four feature cuts** (2026-12-19), all out of the stack and still on `modernization`
  except the first, which was never built:
  1. live width changes of parallel regions: shelved (next item);
  2. certificate revocation (CRL) for the data plane and the admission policy opt-in:
     fringe, with known holes; deleting a job or rotating the CA does what they did;
  3. the telemetry settings check as an ordered walk over every way Kubernetes expands a
     variable: reduced to four simple rules;
  4. the vendored Python toolkit: to a repository of its own.

  Also out, as not product: the raw benchmark results, the process notes, the write-up of
  the NDEBUG experiment and the PGO build path. [STACK.md](STACK.md#what-is-not-in-the-stack-and-why)
  has each with its size and the commit that removes it.
- **Live width changes are shelved.** A design and an independent review that found six
  blockers are on `mod/width-keep` (dfd5530), with the start of the controller's side, not
  compiled. Not built: risky, on the per-tuple path, and nobody has asked for it.
- **The rewrite of the controller in Go is dropped from the backlog.** The Java controller
  is now tested end to end and hardened, and a rewrite would buy no user-visible gain. It
  is 259 source files and about 47,600 lines today, 342 files and about 72,000 lines with
  its tests (upstream's was 244 files and about 28,100 lines with its tests).
- **The stack's commits carry the owner's identity** as author and committer. Commits on
  `modernization`, `stack/target` and the `mod/*` branches have the development
  environment's default identity.
- **Pull requests only on the fork:** one for each layer, its base the layer below. Never
  against upstream unless the owner says so.
- **The stack was built whole on the fork,** without waiting for upstream.
- **The documentation stays under `docs/modernization/`.** Renaming it to `docs/` is left
  for when the stack is prepared for upstream.

The first decisions (the toolchain, the legacy build as the reference, performance,
compatible hash values) are in [README.md](README.md#decisions).

## Backlog

Nothing here is being worked on. Each item names what is open in a line or two; the detail
is in the guide it links, or in [Backlog details](#backlog-details) at the end of this
file. "Only on `modernization`" marks what concerns something cut from the stack.

### Runtime performance

- **`HARDENING=FULL` by default.** It still costs 3-8% instructions per tuple: CET, and
  canaries in generated code and the window library. The options are a level without CET,
  fewer PLT calls inside the runtime library, and one more cold path.
  [Details](#hardeningfull-by-default), [HARDENING.md](HARDENING.md#what-full-still-costs).
- **Function alignment by default.** Measured, not adopted: it steadies the fused
  benchmarks when code moves, gains nothing and costs 4-6% of `.text`. Build both sides of
  an A/B/A aligned when layout is in doubt:
  [BENCHMARKS.md](BENCHMARKS.md#function-and-loop-alignment-not-adopted).
- **LTO and PGO.** PGO for release images; LTO together with
  `-fno-semantic-interposition`. The PGO build is only on `modernization`.
  [Details](#lto-and-pgo).
- **The dynamic threading model.** A direct hand-off when a port's queue is empty; the
  slots' tuples share cache lines; each side reads the other's queue index.
  [Details](#dynamic-threading-model), [THREADING.md](THREADING.md).
- **Thread elasticity.** Decreases do not use the CPU measurement; the host-wide check;
  `min` and `max` read only the cgroup v1 quota. [Details](#thread-elasticity),
  [THREADING.md](THREADING.md#thread-elasticitys-limit).
- **Allocations per tuple.** List literals, the windows' heap copy of every tuple, types
  without move operations. [Details](#allocations-per-tuple),
  [BENCHMARKS.md](BENCHMARKS.md#what-was-not-changed-and-why).
- **The heap allocator.** `sc` and `spl-make-toolkit` are not preloaded; the object storage
  checkpoint adapter has no test; mimalloc runs with its default options.
  [Details](#heap-allocator).
- **Zero-copy tuples.** Not started.
- **io_uring and shared-memory transport.** Not started. The roadmap's other items of this
  kind are in [README.md](README.md#phase-3-runtime-performance).

### Kubernetes and security

- **REST API tokens.** Rotation without restarting the jobs; without data-plane TLS a PE
  still reaches the data plane of any job. [Details](#rest-api-tokens),
  [KUBERNETES.md](KUBERNETES.md#rest-api).
- **TLS for the REST APIs and the bundle repository.** Renewal only by `helm upgrade`; a
  switch of certificate source changes the CA at once; the controller's role can read
  every secret of the namespace; turning TLS on or off launches every PE again.
  [Details](#tls-for-the-rest-apis-and-the-bundle-repository),
  [KUBERNETES.md](KUBERNETES.md#tls).
- **Data-plane TLS.** Static senders keep their connections; an import port accepts any job
  of the installation; the cost per tuple (kernel TLS, batching); no benchmark of two PEs
  on Kubernetes. Only on `modernization`: the holes of revocation and of the admission
  policy. [Details](#data-plane-tls),
  [KUBERNETES.md](KUBERNETES.md#tls-between-pes-the-data-plane).
- **Consistent regions.** Checkpoints in host paths and Redis stores are not cleaned; the
  Redis store and non-blocking checkpoints are not tested; the waits and windows at
  start-up. [Details](#consistent-regions),
  [KUBERNETES.md](KUBERNETES.md#consistent-regions).
- **Bundles from registries.** Identity tokens and credential helpers, proxy credentials,
  CAs per registry, the chart's NOTES.txt. [Details](#bundles-from-registries),
  [KUBERNETES.md](KUBERNETES.md#bundle-sources).
- **OpenTelemetry.** OTLP over gRPC; a trace context for the PEs' completions; trace IDs in
  log lines; spans lost when the controller restarts. Only on `modernization`: two corners
  of the chart's guard. [Details](#opentelemetry),
  [KUBERNETES.md](KUBERNETES.md#limitations-of-telemetry).
- **Autoscaling of parallel regions.** Every width change restarts the region's channels
  (a design that keeps them is shelved on `mod/width-keep`); the PEs refresh their metrics
  every 5 seconds; the HPA example is not in CI; jobs with consistent regions refuse width
  changes. [Details](#autoscaling-of-parallel-regions),
  [KUBERNETES.md](KUBERNETES.md#autoscaling).

### Operations and release

- **Publish the builder and runtime images, tag a release.** Needs the owner:
  [What only the owner can do](#what-only-the-owner-can-do).
- **The Python toolkit's own repository.** Needs the owner; same list.
- **Propose the stack upstream.** Needs the owner: [STACK.md](STACK.md#how-to-propose-it-upstream).
- **The fork's Actions cache and its leftover branches.** Needs the owner; same list.
- **PGO for release images.** See [LTO and PGO](#lto-and-pgo).

### Build, CI and test trust

- **Fuzzing findings that are documented and not fixed.** Four: float64 values next to the
  maximum that do not read back, real literals in subscriptions after a reparse, unchecked
  slot invariants of bounded maps and sets, `blob` sizes of 4 GiB or more in one
  `serialize` overload: [FUZZING.md](FUZZING.md#findings).
- **The `fuzz` workflow has never run on GitHub.** It has only schedule and dispatch
  triggers, which GitHub takes from the default branch, and `main` has no workflow. The
  corpora replay in `build` and `sanitizers` instead. It starts to run once `main` has the
  workflows (the first item of the owner's list).
- **CI trust, what is left.** A reconnecting watch of a stopped controller that is not
  identified; whole lines only on the C++ side; the builder image built again after any
  failure. [Details](#ci-trust),
  [CI failures and their causes](#ci-failures-and-their-causes).
- **Java dependencies: nothing is open.** The item that stood here (JUnit 4.13,
  Jersey/HK2, the Prometheus operator) is done or gone: `pom.xml` has JUnit 4.13.2, Jersey
  2.48 and HK2 2.6.1, and the 2021 Prometheus operator templates went with the Helm chart
  ([KUBERNETES.md](KUBERNETES.md#helm-chart), [JAVA-DEPS.md](JAVA-DEPS.md#remaining)).
- **Before upstream.** The polish list of
  [STACK.md](STACK.md#before-proposing-upstream-polish-that-was-left-on-purpose): commit
  messages, the size of layer 36, the triggers, and the open items of the stack's rounds
  (the hash check with `JAVA_TOOL_OPTIONS` set, TSan informational).

### Language tooling

Not started. This is phase 2 of the roadmap ([README.md](README.md#phase-2-compiler-and-front-ends)):

- Replace the Perl code generator.
- A graph IR shared by the front ends.
- A Python API on that IR.
- An SPL language server.

## What is done

What was built is listed once, in the map of [STACK.md](STACK.md#the-map): 41 layers, each
with a pull request on the fork whose description says what it does, why, and how to
verify it.

Only on `modernization`, and so not in that map
([STACK.md](STACK.md#what-is-not-in-the-stack-and-why) has the sizes and the reasons):

- the Python toolkit (`contrib/streamsx.topology`, [PYTHON.md](PYTHON.md), the 13th
  end-to-end scenario);
- certificate revocation for the data plane and the admission policy;
- the telemetry settings check as an ordered walk (`osstreams.checkTelemetryEnv`);
- the raw benchmark results (`docs/modernization/benchmark-results`);
- the process notes: this file, [STACK.md](STACK.md), [BASELINE.md](BASELINE.md),
  [PORTING-INVENTORY.md](PORTING-INVENTORY.md), `docs/modernization/tools`, and the
  roadmap and status table of [README.md](README.md);
- the write-up of the NDEBUG experiment and the PGO build path.

The history by workstream is the first-parent merges of `modernization`
(`git log --first-parent --merges origin/modernization`: 45, of which 42 merge a `mod/*`
workstream), and the status table of [README.md](README.md#status) has a row for each
workstream with its numbers.

The guides, in this directory:

- `BUILDING.md`: how to build, the make targets and variables, CI and its caches.
- `PORT.md`, `JAVA17.md`, `JAVA-DEPS.md`: the toolchain and dependency ports.
- `API-CHANGES.md`: user-visible C++ API changes (`std::unique_ptr` instead of
  `std::auto_ptr`, move operations).
- `BENCHMARKS.md`: harness, gate rules, results.
- `SANITIZERS.md`, `FUZZING.md`, `HARDENING.md`: sanitizer builds and what they found;
  fuzzing targets and findings; hardening levels and their cost.
- `THREADING.md`: how threaded ports and the dynamic threading model schedule work, lock
  their queues and wait.
- `KUBERNETES.md`: the Helm chart, the runtime image, the controller, security, parallel
  region widths and autoscaling, consistent regions, telemetry, the end-to-end tests.
- `PYTHON.md`: Python applications (streamsx.topology). Only on `modernization`.
- `BASELINE.md`, `PORTING-INVENTORY.md`: the legacy reference build and its numbers; the
  inventory the port started from. Only on `modernization`.

### Test baselines

On `modernization` (55b26aa), on the modern toolchain:

- `make platform-test`: 498 Java tests (45 + 453), 0 failed, 2 skipped.
- `make runtime-test`: 55 of 55 CTest tests in the builder image, which has `redis-server`
  and `libmimalloc2.0`; 53 under the sanitizers (no mimalloc run there). An older local
  builder image without those packages registers 48 and skips the Redis part.
- `make threading-test`: the threading models end to end (`tests/runtime/threading`, three
  applications; `LOOP=n` repeats them).
- `make tuples-test`: tuple types end to end (`tests/runtime/tuples`): typed and facade
  tuples through the standard operators, output compared with `expected.txt` (1260 lines).
- `make java-test`: the JVM of `sc`, `spl-make-toolkit` and the PE (`tests/runtime/java`:
  an annotated Java primitive operator that uses AWT, Java functions, `JavaOp`), typed and
  facade tuples, each run with glibc's `malloc` and with mimalloc; output compared with
  `expected.txt` (2021 lines).
- `e2e-kind`: every scenario of `tests/e2e` on kind (see `KUBERNETES.md`, End-to-end test),
  13 and the chart's validation, in four shards (`BUILDING.md`, Continuous integration);
  its `summary` job fails unless each ran in one shard and passed. `tls.sh` runs its kind
  cluster with a 10 s kubelet sync and shorter switch delays and certificate lifetimes
  than the chart's (11-13 minutes instead of 20-22; `KUBERNETES.md`, End-to-end test).

On `stack/target` and the top of the stack: 490 Java tests (45 + 445; the ten fewer and
two more are tests of `DataPlaneTlsTest`), the same 55 and 53, 12 scenarios (no Python
application), and the hash check as a CI step.

What each count was before each workstream's tests:
[Test counts through the history](#test-counts-through-the-history).

## Branches

102 branches are on the fork.

| Branch | Head | State | Next step |
|---|---|---|---|
| `main` | 60e4e12 | Upstream's `main` (c6287bd) plus a commit and its revert; the same tree as upstream. | The owner decides what it becomes. |
| `modernization` | 55b26aa is the last commit that changed code; the wrap-up after it changed documents only | The integration branch, the full record. Pull request #1 into `main`. | Stays, whatever `main` becomes. |
| `stack/target` | 6051056 | `modernization` minus the cuts; the tree the stack had to reach. | Keep as the reference for the stack's top. |
| `stack/v2/01-…` to `stack/v2/41-docs-index` | d2efe8b (top) | The stack, 41 branches, pull requests #2 to #42. | [STACK.md](STACK.md). |
| `mod/width-keep` | dfd5530 | Shelved: the design of live width changes, its review's findings, and the start of the controller's side (not compiled). Not merged. | Nothing. Not to be merged as it is. |
| the other 48 `mod/*` branches | | Merged: their heads are in `modernization`. `mod/eclipse-deps` (f76a84c) is among them, and `mod/wrap-up`, which brought this file and STACK.md. | Can be deleted. |
| `ci-speed-check`, `ci-speed-tls`, `ci-speed-red`, `stack/v1/01-ci-noninteractive-build`, `tmp/stack-v2-04-trial` to `tmp/stack-v2-07-trial`, `wip/controller-restart` | | Leftovers: trials and superseded snapshots. | Delete (the owner's list). |

## How merges are gated

These rules gated every merge into `modernization`. They hold for whoever continues.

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
     run the `scheduler` set (`--set scheduler --reps 10`) A/B/A in both orders,
     with both allocators (`--allocator glibc` and the default): `threaded_dynamic`
     moves with where the scheduler's shared state lands (it was bimodal until
     `mod/sched-sharing`; check new per-tuple shared state with the census in
     [BENCHMARKS.md](BENCHMARKS.md#result-scheduler-false-sharing)), `threaded_elastic` gates the elastic PE's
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
     default): `threaded_dynamic` moved by 20% with where its queues landed
     until `mod/sched-sharing` laid them out by writer.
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

## CI failures and their causes

Every failed run of `e2e-kind`, `build` and `sanitizers` on any branch of the fork, every
earlier attempt of a run that was re-run, and every run cancelled after one of its jobs or steps
had failed, from the first runs (2026-12-08) to the end of 2026-12-16: 69 runs, 77 failed jobs,
each classified from its log (`gh run view --log-failed`, the logs of the cancelled jobs, and
artifacts where they were kept). The full list, run by run, is in `mod/e2e-flakes`'s report.

| Class | Failed jobs (e2e-kind / build / sanitizers) | What they were | Fixed by |
|---|---|---|---|
| Work in progress | 24 (10 / 9 / 5) | A branch's own unfinished code or new test, on that branch: compile and formatting errors, new assertions that were wrong, new probes, new tests under TSan. | On their branch, before the merge. |
| Real bug, later fixed | 16 (3 / 3 / 10) | Sanitizer and fuzzer findings in older code (filter expression parser, `BList`, `SBuffer`, parser, tuple deserialization, Redis adapter `delete[]`, test code); JAXB namespace prefixes in a JVM-dependent order (a PE launched twice after a controller restart); the pod state machine ignoring a job's config maps listed before the job; the consistent-region start-up reset to 0; the hello sample step. | `4d12c9f`, `717d709`, `dce4c48`, `d7857f9`, `6671416`, `400cf8b`, `cb4ffb7`, `6295155`, `5bb3a3f`, `84c47ec`, `2b9afe2`, `850bb0b`. |
| Flake | 12 (11 / 1 / 0) | The data-port probe's name lookup (5 jobs); `kubectl logs \| grep -q` under `pipefail`, SIGPIPE (2); a sink record sharing a line with a trace line (1, on `modernization` 5f267c3); metrics read once (1); the operator API answering `DRAINING` (1); registry trace spans exported late (1); fabric8 logging a stopped controller's watch reconnect (1, `build`). | `31c23f5`; `03f38da`, `9ea4af4`; `0fd01ec`/`3c81800`; `f86f484`; `2d16bec`; `925de89`; `5de9293`. Still present in `004d2b0` and fixed by `mod/e2e-flakes`: the SIGPIPE shape in 3 more `grep -q` and 22 `head` pipelines (10 of them on `kubectl get` output, which it writes item by item), two in `tools/check-build-options` (one could not fail), the sink line-start matching in 8 scenarios, the runtime writing a line in two parts, the fabric8 log in `RelaunchBackoffTest`; and one CI never hit, found by its first local run: `autoscale.sh`'s `kubectl wait --for condition=Established` fails at once on a CRD created a moment before (its conditions still null). |
| Infrastructure | 25 (13 / 10 / 2) | Ubuntu's archives (8): a mirror syncing ("File has unexpected size ... Mirror sync in progress?": two builder image builds, three runtime image builds) and a 404 for a package the index had just listed (three runtime image builds). Docker Hub (13), in a login incident on GitHub's runners on 2026-12-16 from about 20:17 to 21:18 UTC (the runners' credentials refused, "unauthorized: incorrect username or password", then "too many failed login attempts"): the runtime image build's token for `ubuntu:24.04` (2) and `docker/setup-buildx-action`'s `docker pull moby/buildkit:buildx-stable-1` (11: `build` 5, `sanitizers` 2 jobs, `e2e-kind` 4, on `mod/e2e-flakes` and `mod/otel`). Maven Central HTTP 429 (3). `get.helm.sh` 504 (1). | `f109b20` (Google's mirror), `1080b8d` (builder image built again once), `mod/e2e-flakes`: the runtime image built again after 1, 2 and 4 minutes, only when apt failed to fetch from an Ubuntu archive or buildkit could not get an image of `docker.io` (its own runs hit both: 49851084320, 49889140750 still syncing a minute later, 49893457350; 49907778771 then got the 404 and passed on the retry); e2e-kind's pinned, checksummed tool downloads tried again by curl; `oci.sh` pulls its registry image, pinned by digest, only when it is not there (Docker Hub answered a local run with 429). Set up Docker Buildx is not tried again: the incident lasted an hour, every try is one more failed login of the kind that locked the runners out, a bounded retry would have saved at most one of the 11 jobs, and the step fails within a minute, before any work, naming Docker Hub. |

The data-port probe's DNS flake (`BIO_lookup_ex ... Name or service not known`) has not come back
since `31c23f5`: both e2e-kind runs on it before `mod/e2e-flakes` (8 probes each) resolved every
address and looked up no name. The retries of the workflows and the scenarios, and which were kept
or narrowed, are in `mod/e2e-flakes`'s report; the jobs that agents ran again by hand had
hidden one real bug (the start-up reset, run 49662901336, attempt 1) and the DNS flake.

Since then, in the rounds that built the stack (2026-12-19 to 2026-12-22, from their
reports): no new class of failure. Runs on the fork started cold (the Actions cache, see
the owner's list) and waited for runners, up to 36 minutes, when dozens of branches were
pushed within minutes. A push of nine new branches in one command started runs for one
branch only; the others were started with `workflow_dispatch`. `e2e-kind` and `sanitizers`
cancel a run in progress on the same branch, so a dispatch right after a push cancels the
run the push started.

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
- Branch deletion is refused from this environment, and so is reading the Actions cache
  usage. `gh pr create` does not work either (it needs GraphQL): the pull requests on the
  fork were opened with the REST API
  (`gh api repos/<owner>/<repository>/pulls -f title=... -f head=... -f base=... -F body=@file`).
- Two local runs of the platform tests collide: the controller tests bind fixed ports, and
  `make shell` with the proxy arguments runs on the host's network. Run one at a time.

## Conventions

- Work on a `mod/<topic>` branch from `modernization`, push to this fork, never force-push.
- Pull requests only on the fork, never against upstream unless the owner says so. `main`
  is not pushed to: the owner decides what it becomes.
- The branches of the stack (`stack/*`) change only by a fix commit on a layer and plain
  merges up through the layers above ([STACK.md](STACK.md#if-the-maintainer-asks-for-changes-in-a-layer)).
- Small commits with clear messages. Keep model names and identifiers out of code,
  comments, docs and commit messages.
- Keep the sources formatted: `make format` for C++ (clang-format 18); the platform build
  formats Java in place. CI's formatting check fails when either changes a file under
  `src`.
- Treat a report as unverified until you check it yourself (CI run, test counts,
  benchmark tables).

## Backlog details

The full text of the backlog items that no guide holds whole. Each heading is linked from
[Backlog](#backlog). The items say what is open; "merged" work they name is in
`modernization`.

### `HARDENING=FULL` by default

The runtime's per-tuple functions have no stack protector any more (`mod/hardening-full`),
but `FULL` still costs 3-8% instructions per tuple: CET's `endbr64` in every call and IBT
PLT stub (2.6-6.3%) and canaries in generated code and the window library (0.4-2.2%). See
`HARDENING.md` ("What FULL still costs"). Options:

- a level with the stack protector but without CET;
- fewer PLT calls inside `libstreams-spl-runtime.so` (hidden symbols or
  `-Bsymbolic-functions`, which also helps `ON`);
- the `PTHREAD_CALL_NORET` error branch out of line (threaded paths).

### REST API tokens

See `KUBERNETES.md`, REST API. Each job's PEs have a token of their own (`mod/job-tokens`).

- Open: rotation without restarting the jobs. Accept two tokens for a while: a job's new
  token without relaunching its PEs, the instance's token without restarting the consistent
  region operators.
- Without data-plane TLS (off by default), a PE still reaches the data plane of any job.
- What the tests cover: `tests/e2e/consistent.sh` covers consistent regions (their API
  calls carry the job's token), `tests/e2e/importexport.sh` import/export and the refusals
  across jobs.

### TLS for the REST APIs and the bundle repository

`mod/inpod-tls`; see `KUBERNETES.md`, TLS. The REST APIs and the bundle repository use
TLS. Open:

- **Renewal without the operator's help.** The chart's certificates and CA are renewed
  only by a `helm upgrade` (templates cannot schedule; cert-manager renews by itself). The
  chart's keys are in Helm's release secrets: production should use cert-manager or
  existing secrets.
- **Switching between the chart's, cert-manager's and existing certificates** changes the
  CA at once (the old CA stays in the bundle, but PEs may fail calls for a minute or two
  until they trust the new one); a switch could keep serving the old certificate for the
  delay, as a rotation does.
- **The controller's role can `get` every secret of the namespace** (for the jobs'
  registry and GitHub credentials), the CA's included: a role limited to the jobs' secrets
  would need their names in advance. Jobs cannot name the installation's secrets (refused
  at submission), but a job's code can still read whatever its own secrets hold.
- **An upgrade that turns TLS on or off launches every running PE again** (regions reset
  to their last checkpoint); a transition mode serving both would avoid it at the price of
  the token in clear meanwhile.

### Data-plane TLS

PE to PE, `TRANS`; `mod/data-tls`, `mod/dtls-hardening`; see `KUBERNETES.md`, TLS between
PEs. What there is:

- mutual TLS 1.3 with a certificate per job (in a secret the job owns, mounted by its PEs
  only) of a data-plane CA that the controller keeps;
- open connections checked again when the files change;
- off by default for its cost (`BENCHMARKS.md`, Result: data-plane TLS);
- only on `modernization`: revocation by a CRL that the controller publishes in a config
  map every PE mounts (deleted jobs at once, replaced certificates after the switch delay;
  fail closed without a valid CRL), and an opt-in `ValidatingAdmissionPolicy` that keeps
  the data plane's secrets to the controller (`tls.dataPlane.admissionPolicy`, Kubernetes
  1.30+). Both are cut from the stack.

Open, on both lines:

- **Static senders:** once a sender shuts down, its connections stay until it is deleted
  (they were freed on the writer's path while the heartbeat thread may walk them; the
  static sender has no lock on its writes).
- The senders check their receivers again only with heartbeats (`STREAMS_TCP_HEARTBEAT`,
  on by default).
- An import port accepts any job of the installation, not only those the subscription
  matches.
- A sender learns that a receiver refused its certificate only at its next writes (TLS
  1.3), losing what it wrote.
- An accepted peer can still hold the receive loop while it reads a message (a TLS record
  waits 10 s at most).
- Under a sustained flood of new connections, eviction still delays new senders (they
  retry every 100 ms).
- Kernel TLS (`SSL_OP_ENABLE_KTLS`) could take the record layer off the PEs where the
  nodes have the `tls` module, and batching small tuples into one record would cut most of
  the per-tuple cost (it needs a flush policy, as `TCPSink` has).
- A two-PE benchmark on Kubernetes, beyond `transbench`.

Open, only on `modernization` (the holes of what was cut):

- **Revocation:**
  - The certificates of a previous CA cannot be revoked once a rotation replaced it (its
    key is not kept): a certificate of it replaced at the end of the switch delay, or of a
    job deleted during the switch delay, stays valid until the previous CA leaves `ca.crt`
    (the overlap; 0 for an emergency).
  - The revocations live in one secret and one config map (1 MiB each): the controller
    warns past half (`DataTlsRevocationsLarge`), and at the limit it can no longer keep
    them and publishes no newer CRL (the PEs then make no new connections once the CRL
    expires); several thousand certificates revoked within a certificate's validity fit,
    an installation with more would need them elsewhere (several objects, or a CRD).
  - A job deleted while no controller runs is revoked by the next one only if the ledger
    had its certificate (it is written within a round of an issue; a crash in between
    loses it).
  - A PE of an image older than the controller checks no CRL.
  - A PE keeps each CA's newest CRL in memory only: a restarted PE takes any valid CRL, so
    without the admission policy whoever may write config maps can give it an older one of
    the CA (the controller never publishes a lower number, and writes it back within a
    round) until it expires.
- **Admission policy:**
  - None for the jobs' API tokens yet (`streams.ibm.com/api-token`); it does not cover who
    may create pods or tokens with the controller's service account.
  - With it on, a rotation goes through `tls.dataPlane.caRotation` (an upgrade), not a
    deletion.
  - Its exemptions for the garbage collector and the namespace controller assume
    kube-controller-manager runs with `--use-service-account-credentials` (kubeadm and
    kind do); elsewhere their deletions are refused (a deleted job's secret stays, a
    namespace deletion hangs on it).
  - Only the e2e test on kind checks the CEL; there is no unit test of the policy's
    expressions.

### Consistent regions

See `KUBERNETES.md`, Consistent regions, Limitations.

Checkpoint cleanup (`mod/ckpt-cleanup`):

- The controller deletes the checkpoints of a deleted job on a claim, not those in a host
  path (on the nodes the PEs ran on) or in the Redis store (it would need the servers'
  passwords from the job's restricted properties; untested as a store, too).
- A failed cleanup is reported, not tried again (job IDs never go back, so no new job
  reads what is left).
- Two small windows are documented: a job deleted between getting its ID and its record
  while no controller runs; a pod the controller has not seen yet.

Not tested or not done:

- No test of the Redis checkpoint store or of non-blocking checkpoints.
- The PEs do nothing on `resetFailed`.
- `ProcessingElement::isJobCancelling()` is always false on Kubernetes.

Start-up (`mod/cr-startup`), what was done:

- A drain that an operator-driven region's trigger asks for before the operator sees the
  region healthy is held until then, not answered with a reset to 0 (`KUBERNETES.md`,
  Consistent regions, Start-up).
- A held drain is kept consistent by the transport (a sender inside a region drops
  everything after a reconnection until a ResetMarker; ctest `transport-reconnect-test`),
  not by the operator's view of health.
- That setting is now each PE output port's own. It was port 0's for every port, since the
  initial commit: a PE with ports inside and outside a region could commit a checkpoint
  past tuples lost on a broken connection, or drop a port's tuples for good after one.
  `consistent.sh` checks a two-port PE.
- An operator restarted before it saw a region healthy no longer waits for good for a
  modification that its no-op write never brings.

Start-up, open:

- The operator lists its regions, the PEs and their pods one after the other and only then
  knows a region's health (2 to 8 s after its start on CI), so an operator-driven region's
  first drain waits that long (listing them together would shorten it).
- A connection that breaks while a drain is held, before its DrainMarker crossed, costs
  the region the drain timeout (180 s by default) before it resets, as for any drain the
  operator does not see unhealthy.
- A start operator waits 180 s at most for the operator's API (`connectToJCP`), then its
  PE fails, so an operator that cannot be scheduled or pulled for 3 minutes fails the PEs
  of its regions (launched again with the backoff).
- The held drain is not tested with non-blocking checkpoints (`CHECKPOINT_PENDING`).
- An image rolled back while a drain is held cannot read that region (`spec.drainHeld`, a
  few seconds at a job's start; `KUBERNETES.md` says how to remove it).
- A previous operator pod still running while its replacement starts (a deleted or evicted
  pod terminating: the deployment is `Recreate`, so not a rollout) can write a region
  after the new operator's restart write, which the new one then takes for its restart (it
  waits for a version at least its own) and starts on a region that is not `STARTED`,
  without the forced reset. Checking the state at start-up would not close it (that pod's
  later writes can come after the start): a lease, or the old operator stopping its writes
  on SIGTERM before it exits, would.

### Bundles from registries

The controller pulls bundles from OCI registries, pins each job to a digest, and the PEs
pull that digest in an init container (merged, see `KUBERNETES.md`). Next:

- identity tokens and credential helpers;
- proxy credentials;
- CAs per registry (`controller.registryCA` is one bundle for all);
- the chart's NOTES.txt.

### OpenTelemetry

`mod/otel`; see `KUBERNETES.md`, Telemetry. Traces and metrics of the controller and the
consistent region operators over OTLP/HTTP, the PEs' trace context on their requests to
the controller, `tests/e2e/otel.sh`. Open:

- OTLP over gRPC (needs OkHttp and Kotlin, or a gRPC sender on the JDK).
- The PEs' completions are attributed by the operator to the region's checkpoint under
  way, as the PEs send it no context (the operator could send its checkpoint's context
  with its notifications and the PEs send it back).
- Trace IDs in the log lines of the controller and the PEs (log correlation by trace).
- The spans live in memory (a restarted controller loses the open ones and gives no span
  to the submissions it resumes).
- A long-running PE's reconnections add spans to its launch's old trace.
- The PEs' metrics are scraped, not pushed (opentelemetry-cpp in the runtime was weighed
  and not taken: a new dependency of the builder and runtime images, for metrics the
  collector already scrapes).

Only on `modernization`: the chart's guard of the controller's telemetry variables
(`osstreams.checkTelemetryEnv`, ordered as the kubelet expands them, `mod/otel-guards`)
leaves two corners. The stack has four simple rules in its place.

- The Helm release secret (`sh.helm.release.v1.*`) is not among the protected secrets, so
  a deliberate alias of it into an `OTEL_*` value passes.
- A user's own secret named like a job's (`<name>-api-token-<10 letters and digits>`) is
  refused as the controller's credential, with a confusing message.

### Autoscaling of parallel regions

Merged: the scale subresource with its e2e, and KEDA on the PEs' metrics in Prometheus end
to end (`mod/autoscale-e2e`, `tests/e2e/autoscale.sh`: the Prometheus Operator and the
chart's ServiceMonitor, the rate into the region). Still open:

- Every width change restarts the region's channels and neighbours and loses their tuples
  in flight (a change that keeps the running channels, or drains them first, would make
  autoscaling cheaper). A design for the first is on `mod/width-keep`, shelved.
- The PEs refresh their metrics every 5 seconds, so the query's range must be long (a
  minute in the test) and the scale-down window longer still (collecting at scrape time
  would allow shorter ones).
- The HPA and prometheus-adapter example is not in CI.
- Width changes of jobs with consistent regions (refused for now).
- Keeping the bundle for width changes when the repository restarts.

### CI trust

`mod/e2e-flakes`; see [CI failures and their causes](#ci-failures-and-their-causes). What
is left:

- The watch of a stopped controller that fabric8 reconnects (and logs as an error) is not
  identified; the controller tests that stop controllers accept that one log.
- Lines stay whole on the C++ side only: a Java operator's `System.out` and a Python print
  are separate writes of their own (whole lines in practice: `println` flushes per line,
  and the Python sample prints with `flush=True`).
- A test that sets no ctest timeout gets 300 s (`mod/ci-speed`; it held its step for 60-90
  minutes before).
- The builder image is built again after any failure, not only a mirror's
  (`docker/build-push-action` gives no log to look at; it has not fired since it exists);
  since `mod/ci-speed` it is built only when its cache key is new.
- `oci.sh` and `oci-pin.sh` name their registries after the cluster and let docker pick
  their ports (`mod/ci-speed`), so runs on clusters of other names no longer collide on
  one host.
- e2e-kind runs one at a time per branch (`cancel-in-progress`).

### LTO and PGO

Measured (`mod/build-opts`). LTO executes more instructions per tuple and is not adopted;
PGO is an opt-in build (`tools/pgo/build.sh`), on `modernization` only: the stack has no
PGO build. Open:

- PGO for release images (the profiles must be regenerated whenever the runtime changes; a
  CI job could train and build).
- LTO together with `-fno-semantic-interposition` (not measured together).

### Dynamic threading model

`mod/dynamic-wakeup`, `mod/sched-sharing`, [THREADING.md](THREADING.md). Idle threads are
woken by new work, and the scheduler's per-tuple state is laid out by writer, so
`threaded_dynamic` is no longer bimodal and runs the same under glibc's `malloc` and
mimalloc. Open:

- Running a port's downstream operators on the same thread when its queue is empty (a
  direct hand-off instead of a queue).
- The slots' tuples, which the generated tuple classes allocate, are not kept on lines of
  their own (under glibc neighbouring slots' tuples share 0-5 lines per PE, and each slot
  array's last line holds the start of a tuple).
- Each side reads the other's queue index for every item (the producer for the full check
  and the queue length metrics): caching it, as single-producer queues usually do, would
  need the metrics to accept a stale length.
- Threaded ports still back off with timeouts as a backstop (THREADING.md).

### Thread elasticity

`mod/sched-sharing`. Thread elasticity adds a thread to a count not measured yet only for
a CPU that the PE's threads left idle in the last period, against the PE's CPU budget
(affinity, at most the cgroup v1 or v2 quota), so busy sources and threaded ports count
against the maximum (`elastic_adapt` no longer tries a third thread at 60 s). Open:

- Decreases do not use the measurement.
- The host-wide check (`isCPUUsageAcceptable`, 80% of `/proc/stat`) looks at the whole
  machine, not at the PE's budget.
- `min` and `max` still come from `getNumberOfLogicalProcessors`, which reads only the
  cgroup v1 quota, rounded down (a quota below one CPU gives 0 there; its other caller is
  the code generator's job count).

### Allocations per tuple

`mod/tuple-alloc` removed those of facade tuples, string concatenations into tuples and
window trigger counts; see
[BENCHMARKS.md](BENCHMARKS.md#what-was-not-changed-and-why). Left:

- List literals grow one element at a time and are copied into the tuple
  (`list<T>().add(a).add(b)`; 4 of the 7 allocations left in `fused_pipeline_strings`;
  reserving and moving needs a new `list` member or braced lists in generated code).
- Windows keep a heap copy of every tuple (1 per tuple in `windowed_aggregate`).
- Generated tuples, `map`, `set`, `ustring` and `blob` have no move operations.
- Operators that copy input attributes into output tuples copy strings and lists (needed:
  the input is shared).

### Heap allocator

`mod/deepbind-mimalloc`: PEs on mimalloc by default. `threaded_dynamic`'s gain with every
allocator but glibc's was false sharing of the scheduler's state, gone since
`mod/sched-sharing`. Open:

- `sc` and `spl-make-toolkit` are not preloaded (3-4% faster compiles under mimalloc; a
  wrapper around the `bin/sc` binary, or a re-exec, would give it).
- The object storage checkpoint adapter (AWS SDK) has no test.
- mimalloc runs with its default options (eager commit, purge delay).
- `LD_PRELOAD` is inherited by programs a PE starts.
- A `standalone.exe` started by hand, or one with file capabilities (secure execution
  ignores `LD_PRELOAD` paths), runs on glibc's.

## Test counts through the history

On `modernization`. Each count held until the tests named next to it came.

Platform tests (`make platform-test`, Java; 0 failed and 2 skipped throughout):

| Count | Until |
|---|---|
| 128 | the Kubernetes merge (also the count of the legacy baseline) |
| 131 | the OCI bundle tests |
| 186 | the parallel region tests |
| 195 | the host pool tag tests |
| 198 | the controller restart tests |
| 209 | the bundle repository tests |
| 218 | the REST API authentication tests |
| 230 | the consistent region tests |
| 240 | the relaunch backoff tests |
| 252 | the checkpoint cleanup tests |
| 271 | the bundle pinning tests |
| 312 | the build ID evidence tests |
| 319 | the TLS tests |
| 357 | the TLS review fixes |
| 373 | the PE allocator tests |
| 375 | the job token tests |
| 405 | the data-plane TLS tests, which also removed the test of the old transport certificate |
| 416 | the data-plane TLS review fixes |
| 424 | the second data-plane TLS review |
| 429 | `mod/dtls-hardening`'s tests |
| 446 | `mod/cr-startup`'s consistent region start-up tests |
| 456 | `mod/otel`'s telemetry tests |
| 483 | `mod/otel`'s first review fixes |
| 494 | `mod/otel`'s second review fixes |
| 498 | now |

Runtime tests (`make runtime-test`, CTest), and the same under the sanitizers:

| Count | Under the sanitizers | Until |
|---|---|---|
| 42 | | the fuzzing merge, which added 5 corpus replays |
| 47 | | `data-store-adapter-test` and its mimalloc run |
| 49 | | `mod/sched-sharing`'s tests |
| 51 | | `transport-tls-test` |
| 52 | 50 | `transport-reconnect-test` |
| 53 | 51 | `rest-trace-context-test` |
| 54 | 52 | `mod/e2e-flakes`'s `console-line-test` |
| 55 | 53 | now |

`e2e-kind`: 13 scenarios and the chart's validation since `mod/otel` (`otel.sh`), in four
shards since `mod/ci-speed`.

On the stack the counts are those of the same points up to layer 35 (405 platform tests),
then 438 at layer 36, 448 at layer 37 and 490 from layer 38, without the tests of what was
cut; each pull request's description has its own.
