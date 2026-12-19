# Hardening of the runtime and of generated applications

OSStreams binaries are built with a deliberate set of compiler and linker
hardening flags: the runtime libraries and executables that `make runtime`
builds, and the applications that `sc` generates and compiles. The flags are
set explicitly, so every toolchain gets them, not only the ones that turn
them on by default. The default set is what Ubuntu's GCC turns on by default,
plus full RELRO for shared libraries; it passed the A/B/A benchmark gate (see [Cost](#cost)). Two further flags
failed the gate or cost consistently, and stay opt-in: performance is the
project's moat.

## What is on

| Flag | Protects against | Runtime | Applications (`sc`) |
|---|---|---|---|
| `-U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=3` | Buffer overflows in `memcpy`, `strcpy`, `snprintf`, `read`, ... with a size the compiler can work out (glibc's `__*_chk` functions); level 3 also uses sizes known only at run time | on (optimized builds) | on (`sc -a`) |
| `-fstack-protector-strong` | Stack buffer overflows that overwrite the return address (stack canary in every function with a local array or address-taken local) | on | on |
| `-fstack-clash-protection` | Stack clash: a large stack allocation that jumps over the guard page into another mapping | on | on |
| `-fcf-protection=full` (x86 only) | Control-flow hijacking (ROP/JOP) on CPUs and kernels with Intel CET: `endbr64` landing pads (IBT) and shadow-stack compatibility (SHSTK) | on | on |
| `-fPIE -pie` | Fixed addresses of executables (ASLR for the executable itself) | on | on (`standalone.exe`) |
| `-Wl,-z,relro -Wl,-z,now` | Overwriting the GOT and other relocated data: full RELRO makes them read-only after start-up | on | on |
| `-Wl,-z,noexecstack` | Executing code on the stack | on | on |

Opt-in (off by default, see [Cost](#cost)):

| CMake option | Flag | What it adds |
|---|---|---|
| `HARDENING_GLIBCXX_ASSERTIONS` | `-D_GLIBCXX_ASSERTIONS` | Precondition checks in libstdc++: bounds of `vector::operator[]`, `front()`/`back()` of empty containers, null `unique_ptr`/`shared_ptr` dereference, ... |
| `HARDENING_AUTO_VAR_INIT` | `-ftrivial-auto-var-init=zero` | Zero-initializes automatic variables that the code leaves uninitialized, so a read of one does not leak or depend on old stack contents |

Applications that `sc` compiles get the hardening flags the runtime was built
with, opt-ins included: an install built with `HARDENING=OFF` generates
applications without hardening, as Streams 6 did.

## Building

| Setting | Effect |
|---|---|
| `make runtime` | `HARDENING=ON`, the default. |
| `make runtime HARDENING=OFF` | No hardening, for the runtime and for the applications `sc` compiles; also turns off the defaults of Ubuntu's GCC (`-U_FORTIFY_SOURCE -fno-stack-protector -fno-stack-clash-protection -fcf-protection=none`), as the Streams 6 build did. |
| `make runtime CMAKE_ARGS='-DHARDENING_GLIBCXX_ASSERTIONS=ON'` | Adds the libstdc++ assertions (needs `HARDENING=ON`). |
| `make runtime CMAKE_ARGS='-DHARDENING_AUTO_VAR_INIT=ON'` | Adds zero-initialization of automatic variables (needs `HARDENING=ON`). |

`HARDENING` is always passed to CMake, so leaving it out resets a build
directory configured with `HARDENING=OFF`. The opt-ins are CMake cache
options: they stay set in a build directory until it is configured with
`=OFF` or removed (`make clean`). The CMake configure step prints the flags
in use (`-- Hardening: ON: ...`).

`_FORTIFY_SOURCE` needs optimization, so Debug builds (`-O0`) and `sc`
without `-a` go without it; the other flags apply to every build type.

Sanitizer builds (`SANITIZE=...`, [SANITIZERS.md](SANITIZERS.md)) keep the
other flags but leave `_FORTIFY_SOURCE` out: the sanitizers check memory
accesses themselves and do not see into glibc's checking functions.

### Per application

The flags of the install go into the generated `output/build/Makefile`
(`SPL_CXXFLAGS`, `SPL_LDFLAGS`, `SPL_EXE_LDFLAGS`) and into
`output/build/cppOptions` and `ldOptions`. Flags given to `sc` come later on
the command line and win, so one application can opt out or opt in:

```sh
# without fortification and stack protector, lazy binding
sc -M Main -a --cxx-flags='-U_FORTIFY_SOURCE -fno-stack-protector' --ld-flags='-Wl,-z,lazy'
# with the libstdc++ assertions
sc -M Main -a --cxx-flags='-D_GLIBCXX_ASSERTIONS'
```

`--ld-flags` now adds to the default link flags. Before this change it
replaced `-Wl,--disable-new-dtags`, so an application linked with
`--ld-flags` silently got `DT_RUNPATH` instead of the `DT_RPATH` the runtime
relies on.

## Audit

Measured with `tools/hardening/check-elf` on 2026-12-12, Release builds in
the builder image (Ubuntu 24.04, GCC 13.3, binutils 2.42, glibc 2.39).
"Before" is `modernization` at `df1b62a` (the same as `HARDENING=OFF`); "after"
is this change with the default `HARDENING=ON`. The application is
`tools/hardening/app` compiled with `sc -a`: one shared object per PE (four
here) and `standalone.exe`.

| Binaries | PIE | RELRO | stack | stack protector | fortify (`_chk` imports) | CET (IBT, SHSTK) |
|---|---|---|---|---|---|---|
| Runtime shared libraries (13: `libstreams-*.so`) | n/a | partial → **full** | nx → nx | no → **yes** (13/13) | 0 → **0-10** per library (11/13 import some) | no → **yes** |
| Executables (`sc`, `spl-*`, `st-getmsg`, `streams-k8s-pe`, `hInfoTest`) | yes → yes | full → full | nx → nx | no → **yes** (`streams-k8s-pe` had it already) | 0 → **0-6** (`streams-k8s-pe` had 6) | no → **yes** |
| Application PE shared objects (`bin/*.so`) | n/a | partial → **full** | nx → nx | no → **yes** | 0 → **1** | no → **yes** |
| Application `standalone.exe` | yes → yes | full → full | nx → nx | no → **yes** | 0 → 0 | no → **yes** |

What the previous build already had came from Ubuntu's GCC, not from the
build: its specs link every executable `-pie -z now` and every output `-z
relro`, and the linker marks the stack non-executable when every object says
so (GCC's objects do). Shared objects got no `-z now`, so only partial RELRO.
`streams-k8s-pe` had a stack protector and 6 fortified calls because it links
the static prometheus-cpp libraries of the builder image, which were compiled
with Ubuntu's defaults. Everything else had the defaults turned off
explicitly (`-U_FORTIFY_SOURCE -fno-stack-protector
-fno-stack-clash-protection -fcf-protection=none`, from the C++ port, which
kept the code generation of Streams 6).

The libraries the runtime links from the image (Boost, Xerces-C, ICU,
RocksDB, libantlr3c, ...) are built by Ubuntu or by the builder image with
Ubuntu's defaults, and carry the CET markings too. The JVM that every PE
loads (`libjvm.so` of OpenJDK 17) does not.

## Checking a binary

`tools/hardening/check-elf` reports the hardening of ELF files or of every
ELF file under a directory; with `--require` it fails unless each has full
RELRO and a non-executable stack and each executable is position-independent:

```sh
make shell CMD='tools/hardening/check-elf --require build/install/Streams/6.0.0.0'
```

`tools/hardening/run.sh` is what CI runs (step "Check hardening" of the
`build` workflow): it compiles a small application (`tools/hardening/app`)
with `sc -a`, runs it standalone, checks its output and runs `check-elf
--require` over the install and the application:

```sh
make shell CMD='STREAMS_INSTALL=$(tools/build-info --installdir) tools/hardening/run.sh'
```

By hand, with binutils:

| Property | Command | Hardened |
|---|---|---|
| PIE | `readelf -h FILE` | `Type: DYN`, and `readelf -d` shows `FLAGS_1 ... PIE` for executables |
| RELRO | `readelf -lW FILE \| grep GNU_RELRO` | present (partial RELRO) |
| full RELRO | `readelf -d FILE \| grep -E 'BIND_NOW\|FLAGS_1'` | `BIND_NOW` or `FLAGS_1 ... NOW` |
| stack | `readelf -lW FILE \| grep GNU_STACK` | flags `RW`, not `RWE` |
| stack protector | `readelf --dyn-syms -W FILE \| grep __stack_chk_fail` | imported (when at least one function needed a canary) |
| fortify | `readelf --dyn-syms -W FILE \| grep '_chk@'` | `__memcpy_chk`, `__snprintf_chk`, ... imported |
| CET | `readelf -nW FILE \| grep 'x86 feature'` | `IBT, SHSTK` |

Stack clash protection leaves no mark in the binary; check the compile flags
(`build/objects/compile_commands.json`, or `cppOptions` of an application).

## When a check fires

A failed check ends the process with `SIGABRT` and one line on standard error:
`*** buffer overflow detected ***: terminated` (`_FORTIFY_SOURCE`) or
`*** stack smashing detected ***: terminated` (stack protector). Both mean that
memory was overwritten; without the flags the program would have carried on
with corrupted memory. Rebuilding with `HARDENING=OFF` hides the symptom, not
the bug; a sanitizer build ([SANITIZERS.md](SANITIZERS.md)) usually shows where
it is.

For example, `tuple-deserialization-fuzzer-test` aborts with "stack smashing
detected" on `regress-decimal-long-mantissa-text` when the builder image is
older than the decNumber++ fix that the fuzzer found (`4f27d37`, a decimal of
more than 45 digits in text written past the number on the stack). The fix is
in the image, not in `src`: rebuild the builder image (`make builder`).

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

Measured with the same-boot A/B/A benchmark gate on 2026-12-12, Release builds,
benchmark applications compiled by each install's `sc`. Numbers, method and raw
results: [BENCHMARKS.md](BENCHMARKS.md#result-hardening-flags).

| Build | Against | Result |
|---|---|---|
| `HARDENING=ON` (the flags under [What is on](#what-is-on)) | no hardening (`modernization` before this change) | **Pass.** As built, the fused benchmarks were 4-6% faster in every run; threaded and latency benchmarks within their noise over three runs; `tcp_hop` 0-2.4% slower. The speed-up is code placement: with the layout held fixed (both runtimes built with 64-byte function alignment), `fused_pipeline` is 4.5% slower and the other fused benchmarks 0-1.6%, from the canary checks and `endbr64` in the per-tuple runtime functions (+7.4% instructions per tuple in `fused_pipeline`). |
| plus `HARDENING_GLIBCXX_ASSERTIONS` | `HARDENING=ON` | **Fails:** `fused_pipeline_nofacade` 8% and `fused_pipeline` 7% slower, in every run. |
| plus `HARDENING_AUTO_VAR_INIT` | `HARDENING=ON` | Within the threshold, but the three fused benchmarks are 2.5-4.5% slower in every run. |

So the default set costs at most about 4.5%, on the benchmark with the least work
per tuple, and as built it measured faster; the two opt-ins cost more, where the
runtime is fastest; they are for builds that trade
speed for diagnosis (testing, fuzzing, debugging a crash) or for deployments that
want them anyway. The start-up cost of `-z now` (all symbols of a library bound when
it is loaded) was not measured separately; PEs already load the operator libraries
with `RTLD_NOW`.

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
  load is not, so the markings are preparation, not protection, today.
