# Sanitizer builds

The C++ runtime can be built with GCC's sanitizers. CI runs its unit tests (ctest)
under them in `.github/workflows/sanitizers.yml`.

## Building

```sh
# Whole runtime, including install and toolkits (see the JVM note below):
make runtime BUILD_TYPE=Release SANITIZE=address,undefined
# Only compile and run the unit tests, as CI does:
make shell CMD="make -C src -f Makefile dstconfig configure all BUILD_TYPE=Release SANITIZE=address,undefined"
make shell CMD="make -C src -f Makefile test BUILD_TYPE=Release" \
  DOCKER_RUN_ARGS='-e ASAN_OPTIONS=detect_leaks=0 -e CTEST_OUTPUT_ON_FAILURE=1'
```

- `SANITIZE` is a comma-separated list passed to `-fsanitize=`: `address,undefined`
  (ASan and UBSan, which combine) or `thread` (TSan, on its own). The build also gets
  `-fno-omit-frame-pointer -g`, and the instrumented code is linked with the sanitizer
  runtime.
- With `undefined`, the vptr check is off (`-fno-sanitize=vptr`). It makes code
  reference the `type_info` of every polymorphic class that it calls through, and some
  runtime libraries use classes from libraries they do not link (`streams-apputils` uses
  `SBuffer` from `streams-runtime`), which their `-Wl,-z,defs` link rejects.
- `-Werror` is off in sanitizer builds. GCC's instrumentation makes some warnings
  (`-Warray-bounds`, `-Wstringop-overflow`, `-Wmaybe-uninitialized`) report false
  positives.
- `make` always passes `-DSANITIZE=$(SANITIZE)` to CMake, so leaving `SANITIZE` out
  of the next build resets the build directory to an uninstrumented build. Even so, use
  a separate checkout or `make clean` before switching: every object is rebuilt.
- GCC 13's sanitizer runtimes cannot place their shadow memory when the kernel
  randomizes mmap with 32 bits (Ubuntu 24.04 kernels). Run
  `sudo sysctl -w vm.mmap_rnd_bits=28` on the host if a test dies at startup with
  "unexpected memory mapping" or "Shadow memory range interleaves".

## CI

| Job | Sanitizers | Gating | Runtime options |
|---|---|---|---|
| ASan+UBSan | `address,undefined` | fails the workflow | `ASAN_OPTIONS=detect_leaks=0:halt_on_error=1`, `UBSAN_OPTIONS=print_stacktrace=1:halt_on_error=1` |
| TSan | `thread` | informational (`continue-on-error`) | `TSAN_OPTIONS=halt_on_error=1:second_deadlock_stack=1` |

Only the unit tests run under the sanitizers. CI runs the install step, because some
tests read the installed standard toolkit, but not the toolkit indexing
(`make -C src toolkits`), which starts a JVM inside sanitized binaries (`spl-make-toolkit`). The JVM handles SIGSEGV
itself, and its own threads are not instrumented, so that needs
`ASAN_OPTIONS=handle_segv=0:allow_user_segv_handler=1` at least; it is not covered yet.
Neither are SPL applications built by `sc` against a sanitized runtime: their generated
code is not instrumented, and linking it needs `-fsanitize` too.

## Findings

| Sanitizer | Where | Finding | Resolution |
|---|---|---|---|
| TSan | `TestSrc/Runtime/RWMutexTest.cpp`, `SpinLockTest.cpp` | The test's worker threads poll a `volatile bool` shutdown flag that the main thread sets: a data race. | Fixed: `std::atomic<bool>`. Test code only. |
| TSan | `SPL/Core/CompilerApp.cpp` `iceHandler`, `mySigIntHandler` | The compiler's handlers for fatal signals and SIGINT format a localized message (allocating) and call `exit()`, which is not async-signal-safe. They only run when the compiler is already failing or interrupted. | Known, suppressed for TSan (`tools/sanitizers/tsan.supp`, `signal:` entries only). A signal-safe version would pre-format the message at startup and use `_exit()`. |

TSan suppressions live in `tools/sanitizers/tsan.supp`; CI passes them with
`TSAN_OPTIONS=suppressions=...`. Every entry must name a finding in this table.
