# Hardening of the runtime and of generated applications

OSStreams binaries are built with a deliberate set of compiler and linker
hardening flags: the runtime libraries and executables that `make runtime`
builds, and the applications that `sc` generates and compiles. The flags are
set explicitly, so every toolchain produces the same code, whatever it turns
on by default. There are three levels:

| `HARDENING=` | What it gives | Per-tuple cost |
|---|---|---|
| `ON` (default) | `_FORTIFY_SOURCE=3`, PIE, full RELRO, non-executable stack | none: the same instructions per tuple as without hardening (see [Cost](#cost)) |
| `FULL` | `ON` plus the stack protector, stack clash protection and CET | 3-8% more instructions per tuple: CET's `endbr64` in every function a tuple passes through and in every PLT stub, and the stack protector in application code (see [What FULL still costs](#what-full-still-costs)) |
| `OFF` | nothing: the flags of Streams 6 | none |

The project does not knowingly slow the runtime's hot path, so the default
level has only what costs nothing per tuple. Ubuntu's GCC turns the stack
protector, stack clash protection and CET on by default; `ON` turns them off
again, as the Streams 6 build did. Two more checks are separate opt-ins.

## What each level sets

| Flag | Protects against | `ON` | `FULL` |
|---|---|---|---|
| `-U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=3` | Buffer overflows in `memcpy`, `strcpy`, `snprintf`, `read`, ... with a size the compiler can work out (glibc's `__*_chk` functions); level 3 also uses sizes known only at run time | yes (optimized builds) | yes (optimized builds) |
| `-fPIE -pie` | Fixed addresses of executables (ASLR for the executable itself) | yes | yes |
| `-Wl,-z,relro -Wl,-z,now` | Overwriting the GOT and other relocated data: full RELRO makes them read-only after start-up | yes | yes |
| `-Wl,-z,noexecstack` | Executing code on the stack | yes | yes |
| `-fstack-protector-strong` | Stack buffer overflows that overwrite the return address (stack canary in every function with a local array or address-taken local) | no (`-fno-stack-protector`) | yes |
| `-fstack-clash-protection` | Stack clash: a large stack allocation that jumps over the guard page into another mapping | no (`-fno-stack-clash-protection`) | yes |
| `-fcf-protection=full` (x86 only) | Control-flow hijacking (ROP/JOP) on CPUs and kernels with Intel CET: `endbr64` landing pads (IBT) and shadow-stack compatibility (SHSTK) | no (`-fcf-protection=none`) | yes |

`OFF` sets `-U_FORTIFY_SOURCE -fno-stack-protector -fno-stack-clash-protection
-fcf-protection=none` and no link flags.

Separate opt-ins, with `ON` or `FULL` (off by default, see [Cost](#cost)):

| CMake option | Flag | What it adds |
|---|---|---|
| `HARDENING_GLIBCXX_ASSERTIONS` | `-D_GLIBCXX_ASSERTIONS` | Precondition checks in libstdc++: bounds of `vector::operator[]`, `front()`/`back()` of empty containers, null `unique_ptr`/`shared_ptr` dereference, ... |
| `HARDENING_AUTO_VAR_INIT` | `-ftrivial-auto-var-init=zero` | Zero-initializes automatic variables that the code leaves uninitialized, so a read of one does not leak or depend on old stack contents |

Applications that `sc` compiles get the level the runtime was built with,
opt-ins included: an install built with `HARDENING=FULL` compiles applications
with the stack protector and CET, one built with `HARDENING=OFF` compiles them
without hardening, as Streams 6 did.

## Building

| Setting | Effect |
|---|---|
| `make runtime` | `HARDENING=ON`, the default. |
| `make runtime HARDENING=FULL` | Adds the stack protector, stack clash protection and CET. |
| `make runtime HARDENING=OFF` | No hardening, as the Streams 6 build: also turns off the defaults of Ubuntu's GCC. |
| `make runtime CMAKE_ARGS='-DHARDENING_GLIBCXX_ASSERTIONS=ON'` | Adds the libstdc++ assertions (with `ON` or `FULL`). |
| `make runtime CMAKE_ARGS='-DHARDENING_AUTO_VAR_INIT=ON'` | Adds zero-initialization of automatic variables (with `ON` or `FULL`). |

The level is case-insensitive (`full` works too). `HARDENING` is always
passed to CMake, so leaving it out resets a build directory configured with
another level. The opt-ins are CMake cache options: they stay set in a build
directory until it is configured with `=OFF` or removed (`make clean`). The
CMake configure step prints the level and its flags (`-- Hardening: ON
(fortify: ON, ...): ...`).

`_FORTIFY_SOURCE` needs optimization, so Debug builds (`-O0`) and `sc`
without `-a` go without it; the other flags apply to every build type.

Sanitizer builds (`SANITIZE=...`, [SANITIZERS.md](SANITIZERS.md)) keep the
other flags of the level but leave `_FORTIFY_SOURCE` out: the sanitizers check
memory accesses themselves and do not see into glibc's checking functions.

### Per application

The flags of the install go into the generated `output/build/Makefile`
(`SPL_CXXFLAGS`, `SPL_LDFLAGS`, `SPL_EXE_LDFLAGS`) and into
`output/build/cppOptions` and `ldOptions`. Flags given to `sc` come later on
the command line and win, so one application can opt in or out:

```sh
# the FULL level for one application of an ON install
sc -M Main -a --cxx-flags='-fstack-protector-strong -fstack-clash-protection -fcf-protection=full'
# with the libstdc++ assertions
sc -M Main -a --cxx-flags='-D_GLIBCXX_ASSERTIONS'
# without fortification, lazy binding
sc -M Main -a --cxx-flags='-U_FORTIFY_SOURCE' --ld-flags='-Wl,-z,lazy'
```

The application's shared objects get the canaries and CET of their own
code that way; the runtime functions every tuple also passes through keep the
level of the install.

`--ld-flags` now adds to the default link flags. Before this change it
replaced `-Wl,--disable-new-dtags`, so an application linked with
`--ld-flags` silently got `DT_RUNPATH` instead of the `DT_RPATH` the runtime
relies on.

## Audit

Measured with `tools/hardening/check-elf` on 2026-12-12, Release builds in
the builder image (Ubuntu 24.04, GCC 13.3, binutils 2.42, glibc 2.39): `OFF`
is `modernization` at `df1b62a`, before this change (its flags are those of
`HARDENING=OFF`); `ON` and `FULL` are this change. The application is
`tools/hardening/app` compiled with `sc -a`: one shared object per PE (four
here) and `standalone.exe`.

Each cell: `OFF` / `ON` / `FULL`.

| Binaries | PIE | RELRO | stack | stack protector | fortify (`_chk` imports) | CET (IBT, SHSTK) |
|---|---|---|---|---|---|---|
| Runtime shared libraries (13: `libstreams-*.so`) | n/a | partial / **full** / **full** | nx / nx / nx | no / no / **yes** | 0 / **0-10** / **0-10** (11 of 13 import some) | no / no / **yes** |
| Executables (`sc`, `spl-*`, `st-getmsg`, `hInfoTest`) | yes / yes / yes | full / full / full | nx / nx / nx | no / no / **yes** | 0 / **0-1** / **0-1** | no / no / **yes** |
| `streams-k8s-pe` | yes / yes / yes | full / full / full | nx / nx / nx | yes / yes / yes | 6 / 6 / 6 | no / no / **yes** |
| Application PE shared objects (`bin/*.so`) | n/a | partial / **full** / **full** | nx / nx / nx | no / no / **yes** | 0 / **1** / **1** | no / no / **yes** |
| Application `standalone.exe` | yes / yes / yes | full / full / full | nx / nx / nx | no / no / **yes** | 0 / 0 / 0 | no / no / **yes** |

What `OFF` has came from Ubuntu's GCC, not from the build: its specs link
every executable `-pie -z now` and every output `-z relro`, and the linker
marks the stack non-executable when every object says so (GCC's objects do).
Shared objects got no `-z now`, so only partial RELRO. `streams-k8s-pe` has a
stack protector and 6 fortified calls at every level because it links the
static prometheus-cpp libraries of the builder image, which were compiled with
Ubuntu's defaults (it gets the CET notes only at `FULL`, when all its other
objects have them too).

The libraries the runtime links from the image (Boost, Xerces-C, ICU,
RocksDB, libantlr3c, ...) are built by Ubuntu or by the builder image with
Ubuntu's defaults, and carry stack protectors and the CET markings at every
level. The JVM that every PE loads (`libjvm.so` of OpenJDK 17) has no CET
markings.

## Checking a binary

`tools/hardening/check-elf` reports the hardening of ELF files or of every
ELF file under a directory. `--require` (or `--require=on`) fails unless each
has full RELRO and a non-executable stack, each executable is
position-independent and at least one file imports a fortified function;
`--require=full` also needs the stack protector and the CET notes in every
file:

```sh
make shell CMD='tools/hardening/check-elf --require build/install/Streams/6.0.0.0'
```

`tools/hardening/run.sh [--level on|full]` compiles a small application
(`tools/hardening/app`) with `sc -a`, checks that `sc` passed the level's
flags, runs the application standalone, checks its output and runs
`check-elf --require=LEVEL` over the install and the application.
`tools/hardening/check-levels` configures the runtime (CMake only) with
`OFF`, `ON` and `FULL` and checks the flags each sets for the runtime and for
`sc`; it takes seconds. CI (step "Check hardening" of the `build` workflow)
builds the default level and runs both:

```sh
make shell CMD='STREAMS_INSTALL=$(tools/build-info --installdir) tools/hardening/run.sh'
make shell CMD=tools/hardening/check-levels
```

By hand, with binutils:

| Property | Command | Hardened |
|---|---|---|
| PIE | `readelf -h FILE` | `Type: DYN`, and `readelf -d` shows `FLAGS_1 ... PIE` for executables |
| RELRO | `readelf -lW FILE \| grep GNU_RELRO` | present (partial RELRO) |
| full RELRO | `readelf -d FILE \| grep -E 'BIND_NOW\|FLAGS_1'` | `BIND_NOW` or `FLAGS_1 ... NOW` |
| stack | `readelf -lW FILE \| grep GNU_STACK` | flags `RW`, not `RWE` |
| fortify | `readelf --dyn-syms -W FILE \| grep '_chk@'` | `__memcpy_chk`, `__snprintf_chk`, ... imported |
| stack protector (`FULL`) | `readelf --dyn-syms -W FILE \| grep __stack_chk_fail` | imported (when at least one function needed a canary) |
| CET (`FULL`) | `readelf -nW FILE \| grep 'x86 feature'` | `IBT, SHSTK` |

Stack clash protection leaves no mark in the binary; check the compile flags
(`build/objects/compile_commands.json`, or `cppOptions` of an application).

## When a check fires

A failed check ends the process with `SIGABRT` and one line on standard error:
`*** buffer overflow detected ***: terminated` (`_FORTIFY_SOURCE`) or, with
`FULL`, `*** stack smashing detected ***: terminated` (stack protector). Both
mean that memory was overwritten; without the flags the program would have
carried on with corrupted memory. Rebuilding with less hardening hides the
symptom, not the bug; a sanitizer build ([SANITIZERS.md](SANITIZERS.md))
usually shows where it is.

For example, with `HARDENING=FULL`, `tuple-deserialization-fuzzer-test` aborts
with "stack smashing detected" on `regress-decimal-long-mantissa-text` when the
builder image is older than the decNumber++ fix that the fuzzer found
(`4f27d37`, a decimal of more than 45 digits in text written past the number on
the stack); at `ON` and `OFF` the overflow goes unnoticed. The fix is in the
image, not in `src`: rebuild the builder image (`make builder`).

## Code changes the flags needed

With `_FORTIFY_SOURCE`, glibc declares `write`, `read`, `pipe`, `chdir`,
`system`, `fread`, `strerror_r`, ... `warn_unused_result`, and the runtime
builds with `-Werror`. The 23 call sites that ignored a result now check it
(`pipe` failures throw, failed wake-up writes are logged) or, for
diagnostics written where a failure cannot be reported (signal handlers,
fault dumps), go through `Distillery::writeAll` (`UTILS/SupportFunctions.h`),
which also retries interrupted and partial writes. Looking at them found real
bugs, now fixed:

- `ErrnoString` (`UTILS/Formatter.h`) and the hiredis error helpers
  (`HiredisPatch.cpp`) used the GNU `strerror_r` as if it were the XSI one.
  The GNU version returns the message and often leaves the buffer untouched,
  so the error text printed was whatever was in the buffer.
- `async_safe_printf` (`UTILS/SupportFunctions.h`) and
  `Distillery::debug::lockFreeWrite` (`TRC/DistilleryDebug.cpp`) used the
  return value of `snprintf` as the length written. Output longer than the
  4 KB buffer made them read past it (`async_safe_printf`) or write past it
  (`lockFreeWrite`, which also passed a negative size on to `vsnprintf`).

`HARDENING_AUTO_VAR_INIT` makes GCC report `-Wstringop-truncation` for a
`strncpy` into a variable-length array in three unit tests (`sbuftest`,
`NativeByteBufferTest`, `NetworkByteBufferTest`); they copy into a `std::string`
now.

## Cost

Measured on 2026-12-12, and for `FULL` again on 2026-12-13 after the
per-tuple functions lost their cold paths, with Release builds and benchmark
applications compiled by each install's `sc`. Numbers, method and raw
results: [BENCHMARKS.md](BENCHMARKS.md#result-hardening-flags) and
[BENCHMARKS.md](BENCHMARKS.md#result-hardening-full-after-the-cold-paths-moved-out-of-line).

| Level | Against | Result |
|---|---|---|
| `ON` (default) | `OFF` (`modernization` at `df1b62a`) | **No per-tuple cost.** Cachegrind counts the same instructions per tuple in the runtime and operator functions: 1138.9 against 1139.2 in `fused_pipeline`, 1369.9 against 1369.6 in `threaded_port`. `Operator::submit`, `PortSignal::submit`, `updateReceiveCounters` and the `OperatorTracker` functions compile to the same code, and no fortified function runs per tuple. |
| `FULL` | `ON`, 2026-12-13 | **3.0-8.1% more instructions per tuple** (Cachegrind; 4.5-13.8% before the cold paths of the runtime's per-tuple functions moved out of line): CET's `endbr64` in every function and PLT stub a tuple passes through (2.6-6.3%), and the stack protector in application code (0.4-2.2%); the runtime's per-tuple functions no longer have canaries. The A/B/A runs measured `FULL` 0.7-5.5% faster on the fused benchmarks and 1.7-3.5% slower on `tcp_hop`, also with 64-byte function alignment on both sides: code placement (`endbr64` moves every function body by 4 bytes), which on 2026-12-12 went the other way. See [What FULL still costs](#what-full-still-costs). |
| `FULL` | `OFF`, 2026-12-12 | Passes the A/B/A gate as built: the fused benchmarks were 4-6% faster (code placement), threaded and latency benchmarks within their noise over three runs, `tcp_hop` 0-2.4% slower. With the code layout held fixed (both runtimes built with 64-byte function alignment), `fused_pipeline` is 4.5% slower in every run and the other fused benchmarks 0-1.6%: 1224.9 instructions per tuple instead of 1139.2 (+7.5%), the canary checks and `endbr64` in the per-tuple functions. |
| `FULL` plus `HARDENING_GLIBCXX_ASSERTIONS` | `FULL` | **Fails** the gate: `fused_pipeline_nofacade` 8% and `fused_pipeline` 7% slower, in every run. |
| `FULL` plus `HARDENING_AUTO_VAR_INIT` | `FULL` | Within the threshold, but the three fused benchmarks are 2.5-4.5% slower in every run. |

`FULL` and the two opt-ins are for builds that trade some speed for detection
(testing, fuzzing, chasing a memory corruption) or for deployments that want
them anyway.

The start-up cost of `-z now` (all symbols of a library bound when it is
loaded) was not measured separately; PEs already load the operator libraries
with `RTLD_NOW`.

## What FULL still costs

`-fstack-protector-strong` puts a canary into every function that has a local
array, a local whose address is taken (which includes the parameters of a
function inlined into it), or a call that returns an object through a return
slot, anywhere in it, however rarely that code runs. The runtime's per-tuple
functions had all three only on cold or alternative paths, which are now
functions of their own:

| Per-tuple function | What gave it the canary | Now |
|---|---|---|
| `Operator::submit(Tuple&)`, `Operator::submit(Tuple const&)` (`OperatorImpl::submitCommon` inlined) | The event-time path of operators that generate watermarks from their output: a `timestamp` returned through a return slot, passed by value and by reference | `OperatorImpl::submitWithOutputEventTime` |
| `PortSignal::submit(Tuple&)`, `PortSignal::submit(Punctuation&)` | The threaded ports' submits, inlined: active queue and scheduled port items on the stack, passed by reference | `submitToActiveQueue`, `submitToScheduledPort` (hidden, called directly) |
| `OperatorMetricsImpl::updateReceiveCounters`, `updateSendCounters` | An `APPTRC` trace (a `std::stringstream`, a 648-byte frame) for the punctuations without counters | `OperatorMetricsImpl::traceCounter`, with `APPTRC_AT` (`APPTRC` at a given place) |
| `ActiveQueue` push (threaded ports) | The wait while the queue is full (`timespec`), the trace of a dropped tuple, the `DropFirst` policy's item | `waitWhileFull`, `traceDroppedTuple`, `pushOneForDropFirst(Tuple&)` |

That also helps `ON`: the counter updates are small enough now to be inlined,
and `Operator::submit` keeps a 40-byte frame instead of 88 bytes. The default
level runs 4-16% fewer instructions per tuple than before
([BENCHMARKS.md](BENCHMARKS.md#result-hardening-full-after-the-cold-paths-moved-out-of-line)).

Instructions per tuple outside the JVM, PLT stubs included (Cachegrind,
2026-12-13, Release builds on the initial-exec TLS default; "refactor" is
this change):

| Build | `fused_pipeline` | `fused_pipeline_nofacade` | `fused_pipeline_strings` | `threaded_port` | `windowed_aggregate` |
|---|---:|---:|---:|---:|---:|
| before, `ON` | 1154 | 771 | 3066 | 1454 | 2368 |
| before, `FULL` (against `ON`) | 1264 (+9.6%) | 877 (+13.8%) | 3204 (+4.5%) | 1583 (+8.9%) | 2548 (+7.6%) |
| refactor, `ON` (against before, `ON`) | 1029 (-10.8%) | 647 (-16.1%) | 2938 (-4.2%) | 1335 (-8.2%) | 2232 (-5.7%) |
| refactor, `FULL` without CET (against refactor, `ON`) | 1040 (+1.1%) | 658 (+1.7%) | 2950 (+0.4%) | 1353 (+1.4%) | 2281 (+2.2%) |
| refactor, `FULL` (against refactor, `ON`) | 1084 (+5.4%) | 699 (+8.1%) | 3025 (+3.0%) | 1409 (+5.6%) | 2354 (+5.5%) |

None of the runtime library's per-tuple functions has a canary at `FULL` any
more. What remains:

- **CET, 2.6-6.3%** (`FULL` against `FULL` without CET). Every function that
  may be called indirectly starts with `endbr64`, and that is every function a
  library exports, so every call a tuple makes into the runtime or into an
  operator costs one more instruction. Libraries whose objects are all
  CET-marked also get IBT PLT stubs (`.plt.sec`: `endbr64`, then the jump), one
  more instruction per call through the PLT. In `fused_pipeline` that is 21.7
  instructions per tuple in the functions and 23.1 in the PLT stubs. Neither
  can be moved out of line; only fewer calls (inlining) or calls that bind
  directly instead of through the PLT (hidden symbols, `-Bsymbolic-functions`)
  would reduce it. The operator tracker's two functions, each called about six times
  per tuple, are also called by the Java operator library, so they stay
  exported.
  And CET protects nothing yet (see [Not adopted](#not-adopted-yet): the JVM is
  not marked).
- **The stack protector in application code, 0.4-2.2%** (`FULL` without CET
  against `ON`, with the threaded paths below). Code that `sc` generates, and
  the window library it compiles into the application, keep objects on the
  stack and pass them by reference on the tuple path itself: the output tuple
  of a `Functor` (passed to `submit`), the evicted tuple that
  `CountStarSlidingWindowImpl::evict` passes to the window's event handlers,
  the window that `WindowTracker` pushes on its stack (the slow path of
  `std::deque::push_back` takes it by reference), the partition and the
  aggregators of the generated `Aggregate` code, and the benchmark sink's
  `clock_gettime`. Those are what `-fstack-protector-strong` is meant to
  protect, not cold code. A few cold branches there could move out of line
  like the runtime's: `WindowImpl::insertPartition`'s new partition and the
  `SPLAPPTRC` trace in the generated `onWindowTriggerEvent`.
- **Threaded paths.** `Distillery::Mutex::lock`, `unlock` and `CV::signal`
  have a canary for the 256-byte message buffer of `PTHREAD_CALL_NORET`'s error
  branch (7.5 instructions per tuple in `threaded_port`); the scheduled ports
  of dynamic threading, the `DropFirst` congestion policy and the raw buffer
  (`NativeByteBuffer`) submit path keep their canaries.
- **Stack clash protection costs nothing per tuple.** It probes only frames of
  at least a page (4 KB) and dynamic allocations; in
  `libstreams-spl-runtime.so` two functions have such a frame
  (`StandaloneClient::getExecutableLocation` and
  `PETransportIPortCollection::run`), neither on the tuple path.

So `FULL` stays an opt-in level. A level with the stack protector and stack
clash protection but without CET would cost 0.4-2.2% instructions per tuple,
almost all of it in application code; whether that is worth a default is a
separate decision.

## Not adopted (yet)

- `-fno-delete-null-pointer-checks`, `-fno-strict-overflow`,
  `-fno-strict-aliasing`: recommended by the OpenSSF compiler hardening guide
  to make undefined behavior less exploitable, but they change what the
  optimizer may assume everywhere, which is where the hot path's speed comes
  from. Candidates for a separate, measured change.
- `-fstrict-flex-arrays=3`: makes `_FORTIFY_SOURCE` treat only `[]` as a
  flexible array member; the transport headers use `[0]` arrays
  (`TRANS/ViewStreamMsgHeader.h`) and would need porting first.
- `-fhardened` (GCC 14): a shorthand for most of the above; the toolchain is
  GCC 13.
- `-Wl,-z,nodlopen`: the runtime loads operators and adapters with `dlopen`.
- CET enforcement at run time needs a CPU, kernel and glibc with user-space
  shadow stacks, and every object in the process marked; the JVM that PEs
  load is not, so the markings of `FULL` are preparation, not protection,
  today.
