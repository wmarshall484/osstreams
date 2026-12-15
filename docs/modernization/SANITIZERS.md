# Sanitizer builds

The C++ runtime can be built with GCC's sanitizers. CI runs its unit tests (ctest)
under them in `.github/workflows/sanitizers.yml`.

## Building

```sh
# Whole runtime, including install and toolkits (see the JVM note below):
make runtime BUILD_TYPE=Release SANITIZE=address,undefined
# Only compile and run the unit tests, as CI does:
make shell CMD="make -C src -f Makefile dstconfig configure all BUILD_TYPE=Release SANITIZE=address,undefined"
make shell CMD="make -C src -f Makefile test BUILD_TYPE=Release CTEST_ARGS='-E expression-evaluator-test'" \
  DOCKER_RUN_ARGS='-e ASAN_OPTIONS=detect_leaks=0 -e CTEST_OUTPUT_ON_FAILURE=1'
```

`CTEST_ARGS` passes extra arguments to ctest (here, to skip a test; see [CI](#ci)).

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
Without the indexes (`toolkit.xml`), `expression-evaluator-test` cannot run, so the
sanitizer jobs skip it (`CTEST_ARGS='-E expression-evaluator-test'`). The regular build
workflow runs it.
Neither are SPL applications built by `sc` against a sanitized runtime: their generated
code is not instrumented, and linking it needs `-fsanitize` too.

## Findings

| Sanitizer | Where | Finding | Resolution |
|---|---|---|---|
| TSan | `TestSrc/Runtime/RWMutexTest.cpp`, `SpinLockTest.cpp` | The test's worker threads poll a `volatile bool` shutdown flag that the main thread sets: a data race. | Fixed: `std::atomic<bool>`. Test code only. |
| ASan | `SPL/Runtime/Operator/Port/FilterExpression.cpp`, `handle_bit_not` | Heap buffer overflow in the parser for import filter expressions. Each prefix expression pushes a "has `~`" flag on a `vector<bool>` and pops it when it completes. Completing a comparison cleared the whole stack, including the flags of the enclosing expressions, so in `(a > -100) && (a < 0)` the enclosing expression then read `back()` and called `pop_back()` on an empty vector. In libstdc++ that reads before the buffer, moves the end before it, and lets the next push write there. A stray `true` would also add a `~` to the predicate. `~(a)` popped the enclosing flag twice. | Fixed: a comparison no longer clears the stack; `~(a)` marks the enclosing flag applied instead of popping it; `handle_bit_not` ignores an empty stack. Regression cases in `FilterEvaluationTest.cpp`. |
| UBSan | `include/SPL/Runtime/Type/BList.h`, `ListSerializer<T, NativeByteBuffer>::serialize` (numeric element types) | Serializing an empty `list<T>` took `&*data.begin()` of an empty vector: a reference bound to null. | Fixed: `data.data()`, and nothing is added for an empty list (it added 0 bytes before). The header is compiled into applications; the output does not change. |
| UBSan | `include/SPL/Runtime/Type/BList.h`, `ListSerializer<T, NativeByteBuffer>::deserialize` (numeric element types) | Deserializing a `list<T>` read the elements through a `T*` into the byte buffer, where they need not be aligned for `T`. | Fixed: copy the bytes with `memcpy` into the resized vector, as the buffer's scalar getters already do. |
| UBSan | `UTILS/SBuffer.cpp` (copy constructor, `assign`, `copyData`) | Copying an empty `SBuffer` passed a null source pointer to `memcpy`, which is undefined even for 0 bytes. | Fixed: skip the `memcpy` when there is nothing to copy. |
| UBSan | `TestSrc/Runtime/WindowTest*.cpp` (16 tests), `SPL/Runtime/Window/WindowCommon.cpp` | "No operator" was a null reference: the window tests passed `*(Operator*)NULL`, and `BaseWindow` (also through its default constructor, used outside tests) bound its `OperatorImpl&` to `*(OperatorImpl*)NULL` and recognized it by address. | Fixed: `BaseWindow::noOperator()` returns a placeholder address that stands for "no operator", and `BaseWindow` binds unregistered windows to a placeholder `OperatorImpl` instead of null. The tests use `noOperator()`. A null reference passed by older code is still recognized. |
| UBSan | `TestSrc/Runtime/OperatorStateTest.cpp` | The test cast a blob pointer, 4 bytes past an aligned buffer, to `NonBinaryData*` (8-byte alignment), and compared empty operator states with `memcmp` on a null pointer. | Fixed in test code: `memcpy` into a local; skip the comparison for an empty state. |
| ASan | `Operator/State/Adapters/RedisAdapter/RedisUpdateBatch.cpp` `cleanup`, `RedisServerPoolActiveReplica.cpp` `put` and `remove` | Found by `data-store-adapter-test` (`mod/deepbind-mimalloc`): a batch frees the commands it keeps with `delete[]`, but the `HSET` and `HDEL` commands of batched `put` and `remove` come from hiredis's `redisFormatCommand`, which allocates with `malloc` (alloc-dealloc mismatch). Harmless while one allocator serves both; with the adapter loaded `RTLD_DEEPBIND` and mimalloc preloaded, hiredis's `malloc` was glibc's and the adapter's `delete[]` mimalloc's. The test then hung in ASan's abort until the step's timeout. | Fixed: those commands are copied into a `new[]` array for the batch; the test has a 300 s timeout and prints its steps. |
| TSan | `SPL/Core/CompilerApp.cpp` `iceHandler`, `mySigIntHandler` | The compiler's handlers for fatal signals and SIGINT format a localized message (allocating) and call `exit()`, which is not async-signal-safe. They only run when the compiler is already failing or interrupted. | Known, suppressed for TSan (`tools/sanitizers/tsan.supp`, `signal:` entries only). A signal-safe version would pre-format the message at startup and use `_exit()`. |

TSan suppressions live in `tools/sanitizers/tsan.supp`; CI passes them with
`TSAN_OPTIONS=suppressions=...`. Every entry must name a finding in this table.
