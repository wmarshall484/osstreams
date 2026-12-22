# The stack: the modernization as 41 pull requests

This file is the guide to the stack: what it is, what each layer holds, what was left out
of it, how to propose it to upstream (IBMStreams/OSStreams), and what to tidy before that.
State as of 2026-12-22. It is a process note and exists only on `modernization`, like
[HANDOFF.md](HANDOFF.md).

## What the stack is

The work is on the fork, wmarshall484/osstreams, in three lines:

| Line | Head | What it is |
|---|---|---|
| `modernization` | 55b26aa is the last commit that changed code | The integration branch and the full record: everything that was built, including what was later cut. The wrap-up merged after 55b26aa (this file, the handoff) changed documents only. |
| `stack/target` | 6051056 | `modernization` minus the agreed cuts (below). Against 55b26aa, 440 files differ; 381 of them exist only on `modernization`. |
| `stack/v2/01-…` to `stack/v2/41-docs-index` | d2efe8b (the top) | The tree of `stack/target` as 41 stacked branches on upstream's `main` (c6287bd): layer 1 is based on upstream's `main`, each later layer on the one below. 417 commits, 1,542 files, +92,515 / −9,589 against upstream. |

The top of the stack and `stack/target` have the same tree:

```sh
git fetch origin
git diff --quiet origin/stack/target origin/stack/v2/41-docs-index && echo "same tree"
```

- **Pull requests.** Each layer has a pull request on the fork: layer N is pull request
  #(N+1), so #2 to #42 (`https://github.com/wmarshall484/osstreams/pull/N`). The base of each
  is the layer below, so each shows one layer; the first is against the fork's `main`. Pull
  request #1 (`modernization` into `main`) is the owner's own.
- **Nothing has been proposed upstream,** and nothing will be unless the owner says so.
- **Tests.** Every layer's head passed CI by itself: the workflow `build` from layer 1,
  `sanitizers` from layer 10, `e2e-kind` from layer 21. At the top (runs 50995106759,
  50995110065, 50995113428), and the same on `stack/target`:
  - 45 + 445 platform tests (Maven), 2 skipped;
  - 55 runtime tests (CTest), 53 under ASan+UBSan and 53 under TSan;
  - 12 end-to-end scenarios on kind, each run once and passed;
  - the hash check: values, parts and window order the same as Streams 6.

  The counts grow with the layers (128 platform tests and 42 runtime tests at layer 1). Each
  pull request's description lists its own, under "How to verify"; the two benchmark layers
  (#13 and #18) add no test and say that CI is unchanged.
- **Commits.** All 417 are authored and committed with the owner's identity.

## The map

Files, + and − are the diff of the layer against the layer below.

### 1 to 7: the toolchain port

| Layer | PR | Branch | What | Files | + | − |
|---|---|---|---|---|---|---|
| 1 | #2 | `stack/v2/01-ci-noninteractive-build` | CI and a build that runs without a terminal | 10 | 553 | 123 |
| 2 | #3 | `stack/v2/02-cxx11-stdlib` | Use the C++11 standard library instead of TR1, keeping every hash value | 370 | 1725 | 1188 |
| 3 | #4 | `stack/v2/03-portable-fixes` | Fix defects that gcc 13 reports, on the current toolchain | 60 | 242 | 98 |
| 4 | #5 | `stack/v2/04-toolchain-switch` | Build on a current toolchain: Ubuntu 24.04, gcc 13, C++17, OpenJDK 17 | 235 | 2497 | 497 |
| 5 | #6 | `stack/v2/05-java-deps` | Java dependencies: current Kubernetes APIs, kubernetes-client 7, no known advisories | 152 | 7398 | 1723 |
| 6 | #7 | `stack/v2/06-cxx-modernize` | std::unique_ptr instead of std::auto_ptr, std instead of Boost smart pointers and atomics | 254 | 1928 | 1706 |
| 7 | #8 | `stack/v2/07-clang-format` | Format the C++ sources with clang-format 18 and check it in CI | 196 | 671 | 736 |

### 8 to 12: CI layout and test tooling

| Layer | PR | Branch | What | Files | + | − |
|---|---|---|---|---|---|---|
| 8 | #9 | `stack/v2/08-ci-layout` | CI: cached builder image, ccache, platform tests in their own job | 11 | 476 | 84 |
| 9 | #10 | `stack/v2/09-small-fixes` | Three small fixes: toolkit message sets, Join's generated code, stale code generators | 12 | 231 | 29 |
| 10 | #11 | `stack/v2/10-sanitizers` | Sanitizer builds of the runtime, a sanitizers workflow, and the bugs they found | 46 | 474 | 69 |
| 11 | #12 | `stack/v2/11-fuzzing` | Fuzzing: libFuzzer targets, corpora replayed as unit tests, and the bugs found | 388 | 4188 | 118 |
| 12 | #13 | `stack/v2/12-benchmarks` | Runtime benchmarks, a regression gate, and the results so far | 19 | 2016 | 6 |

### 13 to 20: the runtime (hardening, build options, performance)

| Layer | PR | Branch | What | Files | + | − |
|---|---|---|---|---|---|---|
| 13 | #14 | `stack/v2/13-hardening` | Hardening levels for the runtime and for the applications sc compiles | 33 | 1089 | 79 |
| 14 | #15 | `stack/v2/14-build-options` | Build options for speed; initial-exec TLS for the runtime by default | 7 | 653 | 6 |
| 15 | #16 | `stack/v2/15-cold-paths` | Cold paths out of the per-tuple functions | 11 | 433 | 72 |
| 16 | #17 | `stack/v2/16-dynamic-wakeup` | Idle scheduler threads of the dynamic threading model wake on new work | 11 | 935 | 27 |
| 17 | #18 | `stack/v2/17-elastic-benchmarks` | Benchmarks with elasticity on, and benchmark sets | 10 | 310 | 32 |
| 18 | #19 | `stack/v2/18-tuple-alloc` | Fewer heap allocations per tuple | 13 | 2015 | 17 |
| 19 | #20 | `stack/v2/19-runtime-allocator` | The JVM without RTLD_DEEPBIND; mimalloc for standalone processing elements | 26 | 3393 | 24 |
| 20 | #21 | `stack/v2/20-sched-sharing` | No false sharing in the scheduler; thread elasticity adds threads only for idle CPUs | 15 | 1192 | 96 |

### 21 to 30: running on a current Kubernetes

| Layer | PR | Branch | What | Files | + | − |
|---|---|---|---|---|---|---|
| 21 | #22 | `stack/v2/21-kubernetes-base` | Run on a current Kubernetes: Helm chart, runtime image, and an end-to-end test on kind | 55 | 3526 | 1725 |
| 22 | #23 | `stack/v2/22-oci-bundles` | Jobs can pull their bundle from an OCI registry | 36 | 3427 | 33 |
| 23 | #24 | `stack/v2/23-parallel-widths` | Parallel region widths: one generation at a time, the scale subresource, autoscaling | 33 | 2202 | 237 |
| 24 | #25 | `stack/v2/24-hostpool-tags` | Host pool tags are conjunctive; placement documented and tested | 9 | 469 | 25 |
| 25 | #26 | `stack/v2/25-controller-restarts` | Jobs survive controller restarts | 44 | 2976 | 348 |
| 26 | #27 | `stack/v2/26-repository-password` | The bundle repository requires a password | 26 | 1208 | 184 |
| 27 | #28 | `stack/v2/27-api-token` | The REST APIs require a bearer token | 45 | 1705 | 141 |
| 28 | #29 | `stack/v2/28-consistent-regions` | Consistent regions on Kubernetes, tested end to end | 24 | 1891 | 85 |
| 29 | #30 | `stack/v2/29-relaunch-backoff` | PEs that keep failing are relaunched with a backoff | 22 | 1888 | 56 |
| 30 | #31 | `stack/v2/30-checkpoint-cleanup` | A deleted job's checkpoints are deleted from its claim; job IDs never repeat | 18 | 2716 | 40 |

### 31 to 38: registry pulls by digest, security (TLS, job tokens), autoscaling, telemetry

| Layer | PR | Branch | What | Files | + | − |
|---|---|---|---|---|---|---|
| 31 | #32 | `stack/v2/31-registry-pulls-by-digest` | PE pods pull registry bundles by digest, pinned at submission | 49 | 5340 | 259 |
| 32 | #33 | `stack/v2/32-tls-rest-and-repository` | TLS for the REST APIs and the bundle repository | 61 | 7057 | 372 |
| 33 | #34 | `stack/v2/33-allocator-on-kubernetes` | The heap allocator of PE pods (mimalloc by default, a chart value to choose) | 13 | 233 | 33 |
| 34 | #35 | `stack/v2/34-job-tokens` | Each job's REST API token reaches only its job | 58 | 5019 | 329 |
| 35 | #36 | `stack/v2/35-autoscale-e2e` | Autoscaling a parallel region on Prometheus metrics, tested end to end | 9 | 1285 | 72 |
| 36 | #37 | `stack/v2/36-data-plane-tls` | Mutual TLS 1.3 between processing elements (tls.dataPlane, off by default) | 67 | 11164 | 977 |
| 37 | #38 | `stack/v2/37-consistent-region-startup` | Consistent regions at start-up; each output port retries after a reconnect by itself | 15 | 1492 | 90 |
| 38 | #39 | `stack/v2/38-opentelemetry` | OpenTelemetry for the controller, the consistent region operators and the PEs (off by default) | 56 | 8142 | 214 |

### 39 to 41: CI fixes, CI speed, the documentation index

| Layer | PR | Branch | What | Files | + | − |
|---|---|---|---|---|---|---|
| 39 | #40 | `stack/v2/39-e2e-flakes` | CI failures fixed at their cause | 24 | 711 | 148 |
| 40 | #41 | `stack/v2/40-ci-speed` | CI: the remaining speed work and its measurements | 6 | 158 | 47 |
| 41 | #42 | `stack/v2/41-docs-index` | An index of the documentation | 2 | 44 | 1 |

## What is not in the stack, and why

These exist only on `modernization`. The commits are the ones that remove them on
`stack/target`.

| What | Size | Why it is out | Removed by |
|---|---|---|---|
| The Python toolkit: `contrib/streamsx.topology` (IBM's streamsx.topology v2.2.0, vendored, trimmed and ported; 204 files, about 36k lines), [PYTHON.md](PYTHON.md), `make python-toolkit python-test`, `tests/e2e/python.sh` (the 13th end-to-end scenario), its CI steps, its packages in the images | 219 files, +17 / −36,625 | It belongs in a fork of IBMStreams/streamsx.topology, as changes on top of v2.2.0, not in this repository. That move is not done (see [HANDOFF.md](HANDOFF.md#what-only-the-owner-can-do)). | b3ada12 |
| Certificate revocation for the data plane (a CRL that the controller signs and every PE mounts) and the opt-in admission policy (`tls.dataPlane.admissionPolicy`) | 36 files, +239 / −3,222; docs 2 files, +62 / −158 | Fringe, with known holes (listed in [HANDOFF.md](HANDOFF.md#data-plane-tls)). Deleting a job, or rotating the CA with no overlap, does what they did. | aede0e2, 1700d78 |
| The telemetry settings check as an ordered walk over every way Kubernetes expands a variable (`osstreams.checkTelemetryEnv` and its helpers) | 5 files, +62 / −331 | Reduced to four simple rules: OTLP headers come only from a secret; `endpoint`, `samplerArg` and `resourceAttributes` take no `$(NAME)` reference; a variable of `telemetry.extraEnv` may not repeat one the chart sets; gRPC is refused. | 8dc558a |
| Raw benchmark results: `docs/modernization/benchmark-results` (166 files, about 100k lines) | 167 files, +65 / −101,775 | Data, not product. BENCHMARKS.md keeps its tables and conclusions and says where the raw results are. | 8b57e86 |
| Process notes: HANDOFF.md (and now this file), BASELINE.md, PORTING-INVENTORY.md, `docs/modernization/tools` (two build-log scripts), the roadmap and status table of README.md (an index of the guides in the stack) | 15 files, +186 / −1,453 | They describe how the work was done on the fork, not the product. | 5f42424, 5bd298e |
| The write-up of the NDEBUG experiment, and the profile-guided build path (`PGO`, `PGO_DIR`, `tools/pgo/build.sh`) | 5 files, +22 / −289 | Experiments that were not adopted. No image and no CI job used the PGO build. The fixes the NDEBUG experiment found stay. | d747baf |

From the same work as the cuts, the stack keeps: the check of open connections when a PE's
TLS files change, the CA rotation on request (`tls.dataPlane.caRotation`), the caps on
connections, the controller's own protections of telemetry settings, and the benchmark
harness and method.

**Designed and shelved:** width changes of a parallel region that keep the running channels
(today every width change restarts the region's channels). Branch `mod/width-keep`
(dfd5530): a design document (`docs/modernization/WIDTH-KEEP-DESIGN.md`), revised after an
independent review that found six blockers (B1 to B6), and the start of the controller's
side, not compiled and not tested. It is not built, not in `modernization` and not to be
merged as it is.

**An installation that ran `modernization` with data-plane TLS and moves to the stack**
(from the report of the cut; not tested on a cluster): its PE pods keep their TLS stamp, so
the new controller does not launch them again, and their image refuses new connections once
the CRL it mounts expires, which nothing refreshes any more (`crlDuration`, 168h by
default). Launch the PEs again after such an upgrade
(`kubectl delete pods -l app=streams,svc=pe`). The config map
`<fullname>-data-plane-crl` stays, and the keys `ledger.json.gz` and `previous.crl` stay in
the CA's secret until the controller next writes it.

## How to propose it upstream

Nothing in this section opens a pull request. The commands prepare branches on the fork;
a pull request is opened by hand on GitHub, when the owner decides to.

### What to know first

- **One layer at a time.** A pull request from a fork can only target a branch that exists
  in the upstream repository. Upstream has `main` only, so the stack cannot be opened there
  as stacked pull requests: the layers go one at a time, each against upstream's `main`, in
  order. A pull request for a layer whose lower layers are not upstream yet would show all
  of them.
- **Upstream has been quiet since April 2021.** Its `main` has four commits; the last was
  written on 2021-04-04 (c6287bd). It has had two pull requests (#12 and #13), both by the
  maintainer, both merged in 2021. It has no CI: there is no `.github` directory, and layer
  1 brings the first workflow.
- **Both of those pull requests landed as a new commit, not as a merge commit:** the commit
  on `main` has the pull request's tree and message, one parent, and another ID than the
  pull request's head. So expect the squash or rebase case below.
- **Issue #18** (opened 2026-05-26 by someone outside the project, open, one comment, by
  its author) asks for AMD64 support and for running on Apple M1/M2; its comment proposes
  C++17, Ubuntu instead of CentOS 7, and Apple-specific code. Layers 1 to 7 do the
  toolchain part: Ubuntu 24.04, gcc 13, C++17, OpenJDK 17. They were built and tested on
  x86_64 Linux only (BUILDING.md's prerequisite, and CI's runners): no layer was built or
  tested on arm64 or on macOS, so the issue is answered in part.
- **Ask first.** A sensible first step is to ask the maintainer whether they would take
  pull requests at all, before opening any: for example on issue #18, with a link to the
  fork's pull requests #2 to #8, which show the toolchain port layer by layer.

### Setup

In a clone of the fork (`origin`) with a clean work tree:

```sh
git remote add upstream https://github.com/IBMStreams/OSStreams.git
git remote set-url --push upstream no_push
git fetch upstream
git fetch origin
```

The second line makes a push to `upstream` fail, whatever rights the account has.

What a pull request from a branch will show, before it is opened:

```sh
git diff --shortstat upstream/main...origin/stack/v2/01-ci-noninteractive-build
git log --oneline upstream/main..origin/stack/v2/01-ci-noninteractive-build | wc -l
```

The first is "Files changed" (three dots: from where the branch left `main`), the second
the number under "Commits" (two dots). For layer 1 today: 10 files, +553 / −123, and 8
commits. Layer 1 needs no preparation: its branch is on upstream's `main`.

### After a layer is merged: which case it is

```sh
git fetch upstream
git merge-base --is-ancestor origin/stack/v2/01-ci-noninteractive-build upstream/main \
  && echo "merged as it is: the next layer needs no work" \
  || echo "squashed or rebased: prepare the next layer"
```

### If upstream merges with a merge commit

The next layer needs no work. The layer below is now an ancestor of upstream's `main`, so a
pull request from `stack/v2/NN-…` to `main` shows only that layer.

Tested for all 41 layers on a stand-in for upstream: after each merge, the next layer's
pull request showed the files and the commits of that layer alone, and after the last one
upstream's tree was the top's.

### If upstream squashes or rebases

The commits on upstream's `main` are then new ones, and the stack's branches do not descend
from them. A pull request from the next layer's branch would show every earlier layer
again: after a squash of layer 1, layer 2 shows 378 files, +2,277 / −1,310 and 17 commits,
instead of 370 files, +1,725 / −1,188 and 9 commits.

Three ways were tested, each for layers 2 to 41 on a stand-in for upstream:

| Way | "Files changed" | "Commits" | Upstream can then merge by | Cost |
|---|---|---|---|---|
| **A new branch from upstream's `main` with the layer as one commit** (recommended) | the layer | 1 | squash, rebase or merge commit | The layer's own commits are not in the pull request; they stay on the fork, in `stack/v2/NN-…` and its pull request. One more branch on the fork for each layer. |
| The layer's commits rebased onto upstream's `main` | the layer | the layer's commits, without its merges | squash, rebase or merge commit | Stops at a conflict in layers 13, 14, 16 and 18. The commit messages go upstream as they are (see the polish list). |
| A merge of upstream's `main` into the layer with the `ours` strategy | the layer | with upstream squashing every layer: every commit of this and of all earlier layers and the merge, 18 at layer 2, 418 at layer 41 | squash or merge commit, not rebase | Unreadable "Commits". It silently takes out whatever upstream has that the layer below has not. |

**Recommended: the one-commit branch.** It works for every layer and with every way
upstream may merge, it cannot conflict, the pull request shows exactly the layer, and the
stack's branches stay as they are. Its message is written new, from the pull request's
title and description, so it names nothing of the fork. What it costs, the layer's commit
history, a squash upstream would drop anyway. Use the rebase where the maintainer wants to
read or keep the single commits.

**The check that comes first, whichever way.** Upstream's `main` must be the layer below,
and the layer must contain the layer below:

```sh
below=stack/v2/01-ci-noninteractive-build
layer=stack/v2/02-cxx11-stdlib
pr=pr/02-cxx11-stdlib

git fetch upstream && git fetch origin
git diff --quiet upstream/main origin/$below && echo "upstream is the layer below"
git merge-base --is-ancestor origin/$below origin/$layer && echo "the layer contains the layer below"
```

Go on only if both lines print. If the first does not, see
"If upstream's `main` has something the stack does not". If the second does not, a fix of
the layer below was not merged up: run the loop of "If the maintainer asks for changes".

**The one-commit branch:**

```sh
git switch --no-track -c $pr upstream/main &&
git restore --source=origin/$layer --staged --worktree -- :/ &&
git commit -m "Use the C++11 standard library instead of TR1, keeping every hash value" &&
git diff --quiet HEAD origin/$layer && echo "the branch is the layer"
git push -u origin $pr
```

- `git restore` makes the work tree and the index the layer's tree, deletions included.
- The message is the layer's title from the map; put the description of the fork's pull
  request in its body.
- `--no-track` keeps the new branch from tracking upstream's `main`.
- The pull request is then opened from `pr/02-cxx11-stdlib` of the fork against upstream's
  `main`. It shows 370 files, +1,725 / −1,188, and one commit.
- The stack's commits end with a `Co-Authored-By` trailer; the new commit has it only if
  its message does.

**The rebase,** where the single commits should go upstream. Same check, same branch name:

```sh
git switch --no-track -c $pr origin/$layer &&
git rebase --onto upstream/main origin/$below &&
git diff --quiet HEAD origin/$layer && echo "the branch is the layer"
git push -u origin $pr
```

It was clean and gave the layer's tree for 36 of the 40 layers, with upstream merging them
by squash, by rebase and with a merge commit in turn. In layers 13, 14, 16 and 18 it stops
at a conflict in `docs/modernization/BUILDING.md` (its CI table), the conflict that the
stack's own merge commit resolved there: take the one-commit branch for those, or resolve
it by hand until the last line prints.

**The `ours` merge,** for the record:

```sh
git switch $layer && git merge --ff-only origin/$layer &&
git merge -s ours -m "Merge upstream's main, which has the layer below as one commit" upstream/main
```

It makes upstream's `main` an ancestor of the layer without changing the layer's tree, so
"Files changed" is right. It is not recommended:

- "Commits" lists all 17 commits of layers 1 and 2 and the merge, and more with every layer.
- A rebase of such a branch onto upstream's `main` stops at a conflict in the first commit
  of layer 1, so upstream could not use "Rebase and merge".
- It is only right when the check above prints. Done without it on an upstream `main` with
  one more commit (a new file), the pull request deleted that file.

**Layer 7 after a squash or a rebase.** `.git-blame-ignore-revs` names the two formatting
commits of layer 7 by ID (c29b7fd, b7441b9). Those IDs exist upstream only if layer 7 is
merged with a merge commit; otherwise a follow-up has to name upstream's commit instead.

### If upstream's `main` has something the stack does not

For example a commit of the maintainer's own, or a change made while merging. The first
check then prints nothing. Bring upstream's `main` into the layer below, then merge up:

```sh
git diff --stat origin/$below upstream/main
git switch $below && git merge --ff-only origin/$below &&
git merge --no-edit upstream/main &&
git diff --quiet upstream/main HEAD && echo "the layer is upstream again"
git push origin $below
```

- The first line shows what upstream has and the stack has not. Read it before merging.
- If the last check does not print, the layer has something that upstream has not, for
  example a fix pushed after upstream merged: `git diff upstream/main HEAD` shows it.
- Then run the loop below with `layer=$below`, so that every layer above has upstream's
  change, and do the first check again.

Tested with layers 1 to 21 upstream as squashes and one more commit by the maintainer: the
merge into layer 21 was clean and gave upstream's tree, and the 20 merges up were clean.

### If the maintainer asks for changes in a layer

The change is a new commit on that layer's branch in the stack, then plain merges up
through the layers above, as was done on the fork. Nothing in the stack is force-pushed.

```sh
git fetch origin
git switch $layer && git merge --ff-only origin/$layer
```

Edit, commit, `git push origin $layer`. Then the loop (bash):

```sh
git fetch origin
fixed=$layer
prev=$fixed
for b in $(git for-each-ref --format='%(refname:short)' 'refs/remotes/origin/stack/v2/*' | sed 's#^origin/##' | sort); do
  [[ "$b" > "$fixed" ]] || continue
  git switch "$b" && git merge --ff-only "origin/$b" && git merge --no-edit "$prev" && git push origin "$b" || break
  prev=$b
done
```

- **It stops at the first merge that conflicts, inside that merge.** Resolve it,
  `git commit --no-edit`, push that branch, and run the loop again with `fixed=` that
  branch. In the stack's own history this happened in four merges (into layers 13, 14, 16
  and 18), always in the CI table of BUILDING.md, where the layer's own row and a changed
  row are adjacent lines.
- **Do not skip it.** A layer that lacks a fix of the layer below would take the fix out
  again in its own pull request.
- **It costs CI rounds on the fork:** each pushed branch starts its workflows, and its open
  pull request starts them again. A change that touches only documents starts none.

Then the pull request's branch follows the layer:

- **A pull request from the stack's own branch** (layer 1, or after merge commits): the
  push of the fix is all.
- **A one-commit branch:** a second commit with the layer's new tree.

  ```sh
  git switch $pr &&
  git restore --source=origin/$layer --staged --worktree -- :/ &&
  git commit -m "Review: what changed" &&
  git diff --quiet HEAD origin/$layer && echo "the branch is the layer"
  git push origin $pr
  ```

- **A rebased branch:** the fix commit by `git cherry-pick`, then the same check and push.

Tested: a fix in layer 2 merged up through 39 layers without a conflict, and one that
later layers also change stopped the loop in four layers and went through after each was
resolved. In both, every layer above still differed from the one below by its own change
only, and after upstream squashed the pull request, the first check printed for the next
layer.

### What stays true whatever the order

- Every layer is green by itself, so the series can stop at any height.
- A later layer never repairs an earlier one.
- Before each layer: upstream's `main` is the layer below, and the layer contains it.
- Fixes are commits and merges. Nothing in the stack is force-pushed.
- The fork's pull requests #2 to #42 stay as the record of each layer, commit by commit.

## Before proposing upstream: polish that was left on purpose

None of these makes a layer wrong. They were left because each changes pushed branches or
is a matter of taste for the maintainer.

1. **Commit messages that name things outside the stack.** Found by searching the
   messages:
   - aee9616 (layer 4), 671538d and a2af315 (39) name the branch `modernization`; 850dc0a
     and fef24cd (39) name a `mod/…` branch;
   - 80a2c34 (35), 170d2dc and 7a91e28 (36), ebe3c0f (37) name HANDOFF.md, and 170d2dc a
     test baseline;
   - 99c2ec3 (10) has a "cherry picked from" line of a commit that is not in the stack;
   - twelve commits cite commit IDs of the fork's history that the stack does not have
     (layers 10, 11, 18, 21, 25, 28, 39 and 40), and six cite run numbers of the fork's CI
     (layers 28, 31, 39 and 40).

   A squash or the one-commit branch drops them all; a rebase keeps them.
2. **The pull request descriptions** open with a line that names the fork's pull request
   and branch ("Builds on #2 (base branch …)") and end with a "Generated by" footer.
   Upstream, `#2` would link to upstream's own number 2: rewrite the first line.
3. **Layer 36 is the largest:** 67 files, +11,164 / −977. It could be split, the runtime
   first: `src/cpp` is 29 of the files, +4,648 / −731, with `transport-tls-test`; then the
   controller (21 files with its tests, +5,035 / −199), the chart, the end-to-end tests and
   the documents. By the report of the round that built it, the runtime part builds and
   passes by itself; that was not repeated here.
4. **`docs/modernization` → `docs`.** The directory names the effort, not the content. One
   mechanical change at the end, with the links.
5. **Workflow triggers.** `build`, `sanitizers` and `e2e-kind` run on every push and on
   every pull request, so a branch with an open pull request runs each twice. Upstream,
   `push` could be limited to the default branch.
6. **The fixed password of the OCI test's registry** (layer 22): `tests/e2e/oci.sh` sets
   it and `tests/e2e/registry/htpasswd` holds its hash. The registry exists only on the
   kind network while the test runs. It could be generated at each run.
7. **Migration code for states that only existed between layers.** Kept and listed:
   - layer 31: a job whose bundle comes from a registry and that has no pin (submitted by a
     controller of layers 22 to 30) is pinned at recovery if there is evidence
     (`PinResolution`, the event `BundleNotPinned`). It also covers a pin annotation that
     someone removed;
   - layer 32: `PodFactory.tlsStamp(PodSpec)` reads the TLS state from a pod's spec when
     the pod has no stamp annotation. An upgrade from upstream needs the "off" it gives;
     recognizing TLS without an annotation serves only pods of an early controller of the
     fork;
   - layer 34: PEs that carry the instance-wide token (every PE between layers 27 and 33)
     are launched again with their job's token (`ApiTokenRelaunch`), and
     `JobTokens.stampOf(PodSpec, …)` reads the token's kind from a pod's spec without a
     stamp annotation. An upgrade from upstream needs the "none" it gives, and the same
     code repairs a pod whose stamp does not match its job's token, so it is not dead
     upstream;
   - layer 36: `previous.key` in the data-plane CA's secret
     (`DataPlaneTls.PREVIOUS_PRIVATE_KEY`) is dropped when the secret is written again.
     Only early commits of the same layer wrote it;
   - layer 38: one commit message says that a change to how the telemetry stamp is
     computed replaces the consistent region operators once. That concerns operators
     stamped by an earlier commit of the same layer;
   - layer 39: `tests/e2e/kind.sh` fails with a message when `SINK_PATTERN` is set.
     `SINK_PATTERN` enters the stack in layer 21 and `SINK_RECORD` replaces it in layer 39;
     upstream never had it. Introducing `SINK_RECORD` in layer 21 would remove the rename
     and the guard, and needs the sink library of layer 39 earlier.
8. **Layers 1 to 3 pull the legacy builder image** from Docker Hub
   (`docker.io/openstreams/streams-builder:6.x86_64`). If it ever leaves the registry,
   those three cannot be shown green and would have to merge into layer 4.
9. **The guides still cite the fork.** BENCHMARKS.md (15 lines) and HARDENING.md (2) name
   `modernization` and its commits as what was measured; the raw results they summarize
   are on the fork only.
10. **Open from earlier rounds, by their reports:** `tools/hashcheck/run.sh` reports a
    false difference when `JAVA_TOOL_OPTIONS` is set (the JVM's notice lands in the
    compared output); TSan is informational in the `sanitizers` workflow
    (`continue-on-error`); the `fuzz` workflow has never run on GitHub, because it has only
    schedule and dispatch triggers, which need it on the default branch; the header comment
    of `e2e-kind.yml` is one long paragraph that every scenario extends.
