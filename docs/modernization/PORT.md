# C++ port to the modern toolchain

What it took to build and test OSStreams with the modern toolchain image
`openstreams/streams-builder-modern:7` (Ubuntu 24.04, gcc 13.3, C++17, CMake
3.28, Boost 1.83, ICU 74, OpenSSL 3, aws-sdk-cpp 1.11, OpenJDK 17, Perl 5.38)
instead of the legacy one (CentOS 7, gcc 4.8.5, C++98, Java 8), with the same
results as the legacy build. The Java side is in [JAVA17.md](JAVA17.md).

The rules were: keep the behavior, including every hash value a user can see;
keep the runtime's optimization flags (Release: `-O3`, without `-DNDEBUG`);
change hot-path code only where the compiler forces it; leave `std::auto_ptr`
and Boost in place (separate migrations).

## What changed

| Category | Change | Size |
|---|---|---|
| glibc 2.30+ `gettid()` | Drop the `gettid()` macro of `UTILS/UTILSTypes.h`; the callers get glibc's function (same system call). Unblocked 238 objects. | 1 file |
| ICU 59+ `UChar` | The public `UString.h` declares `UChar` as `char16_t`, like ICU and Xerces-C 3.2. Same size and representation; the byte buffers read Unicode strings into `UChar` buffers; `HostToNetwork<char16_t>`. | 9 files |
| ICU 61+ namespace | Name `icu::UnicodeString`, `icu::Locale`, ... (no `U_USING_ICU_NAMESPACE`, which would put ICU into the global namespace of every toolkit). | 11 files |
| `std::tr1` | `<tr1/...>`, `std::tr1::` and `tr1::` become the C++11 library throughout, including 16 code-generator templates and modules, so generated code uses `std::unordered_map`, `std::shared_ptr`, ... | 295 files |
| Hash values | `SPL::hash` (`SPL/Runtime/Type/Hash.h`) keeps the TR1 values; `SPL::map`/`SPL::set` keep the TR1 hash table. See [Hash values](#hash-values). | 25 files |
| OpenSSL 3 | `EVP_MD_CTX_new/free`; no SSLv3 methods (asking for one throws `InvalidSecureMethod`); no `FIPS_mode_set` (it only ever turned FIPS mode off). | 5 files |
| aws-sdk-cpp 1.11 | Pass the `S3Client` arguments that 1.0 defaulted. | 1 file |
| C++11, C++17 and gcc 13 errors | Dynamic exception specification, `make_pair` with explicit arguments (3), stream-to-bool and stream-to-pointer conversions (2), a narrowing case label, ICU's `FALSE`, checkpointing of `const` shared pointers, unqualified `isnan`/`isinf`, an ambiguous `rstring` concatenation in a test. | 9 files |
| JNI, Java 17 | Find `libjvm.so` in `$JAVA_HOME/lib/server` (or `lib/j9vm`); decide J9-only options from the VM instead of the path; also pass HotSpot's `-XX:+DisableAttachMechanism`. | 3 files |
| Generated applications | `sc` compiles generated code as `-std=gnu++17` (`--c++std` 98/11 still accepted and ignored, as before); `-O3 -DNDEBUG` unchanged; `-Wno-deprecated-declarations` for `auto_ptr` (dropped since, see [API-CHANGES.md](API-CHANGES.md)). | 5 files |
| Perl 5.38 | Escape literal braces in two code-generator regexes. | 1 file |
| CMake 3.28 | xsd's `.ixx` files are headers, not C++ module units. | 1 file |
| Lint | clang-tidy runs as C++17 (37 targets asked for C++03). | 37 files |
| Docs | `doxy.pl` uses HTML Tidy where tidyp is missing; the builder image gets DITA-OT 1.5.4 (checksummed, identical to the legacy image's), which `spl-make-doc` runs on Java 17 to generate the standard toolkit's SPLDOC. | 3 files |
| Code generation flags | Ubuntu's default hardening off, as in the legacy build. See [Decisions](#decisions). | 2 files |
| Run paths | Link with `--disable-new-dtags` (runtime and generated code), so run paths are `DT_RPATH` as with the legacy linker, not Ubuntu's default `DT_RUNPATH`, which the PE's `dlopen()` of operators does not inherit (applications with a TCPSource stopped: `libstreams-stdtk-runtime.so.6` not found). | 2 files |
| Undefined behavior | Three places relied on what gcc 4.8 did with undefined behavior; gcc 13 optimizes them away. Kept the behavior explicitly. See [Decisions](#decisions). | 3 files |
| Locale | Compare the codeset name in the classic locale instead of `en_US`, which Ubuntu does not have (spl-make-toolkit stopped). | 1 file |
| Stand-alone applications | The bundle launcher (`output/bin/standalone`) makes its class loader the thread context class loader, so that JAXB, no longer in the JDK, finds its implementation next to the SPL jar (every stand-alone application stopped with "Can't read bundleInfo.xml"). | 1 file |
| Warnings | Fixed or, for false positives, turned off; the runtime builds with `-Werror`. See [Warnings](#warnings). | 69 files |

## Hash values

`hashCode()`, the `hashCode()` of the SPL types, the order and the printed and
serialized form of `map` and `set` values, and the channel that a
`partitionBy` parallel region picks are all visible to users, and they all
came from libstdc++'s `std::tr1::hash`. `std::hash` gives other values for
`float`, `double` and `std::string` (murmur instead of FNV-1a), so a plain
switch would have changed them.

- `SPL::hash<T>` is `std::hash<T>` except for `float`, `double` and
  `std::string`, which hash with FNV-1a exactly like `std::tr1::hash`
  (including `0.0 == -0.0`). Everything a user can observe hashes with it.
- `SPL::map` and `SPL::set` keep the TR1 hash table (`SPL::MapTable`,
  `SPL::SetTable`, with `SPL::hash`), so their iteration order, and the
  `hashCode()` and string form that depend on it, stay the same. The TR1 table
  code is the same in gcc 4.8 and gcc 13.
- The `std::hash` specializations of the SPL types moved from `std::tr1` to
  `std`, in the headers and in generated tuple, enum and xml code.

Checked with an SPL application that prints the `hashCode()` of every SPL type
(36 lines: primitives, strings, blobs, xml, enums, collections, optionals,
nested tuples), `map`/`set` values with 50 entries with their `hashCode()`, and
the channel that each of 40 tuples takes in five `partitionBy` regions (200
lines): its output is byte-identical with the legacy and the modern install.
That application is `tools/hashcheck`, with the Streams 6 output in
`tools/hashcheck/expected`; `tools/hashcheck/run.sh` compares against it, and
CI runs it.

What may change order: the other unordered containers now use the standard
library's tables. Partitioned windows (Aggregate, Join, Sort, ...) keep their
partitions in a `std::unordered_map`, and event-time windows their panes; when
several partitions are flushed at once (a final punctuation) or a watermark
closes several panes at once, they can be processed in another order than
with Streams 6. The same application shows it: two partitioned `Aggregate`s
flushed by one window marker print the same 80 lines as with the legacy
install, in another order. Neither order was documented, and no test
depends on it.

## Decisions

- **Hash values preserved**, as above. Moving to `std::hash` (or a faster
  hash) is a separate, measured change: it changes user-visible values.
- **Ubuntu's default hardening is off** for the runtime and for generated
  code: `-U_FORTIFY_SOURCE -fno-stack-protector -fno-stack-clash-protection
  -fcf-protection=none`. Ubuntu's gcc turns these on by default; gcc 4.8 on
  CentOS 7 did not. The code is generated as before; adopting the hardening is
  a separate, measured change. (Since done: `_FORTIFY_SOURCE`, PIE and full
  RELRO are on by default, the stack protector, stack clash protection and CET
  with `HARDENING=FULL`, and `HARDENING=OFF` gives the flags above; see
  [HARDENING.md](HARDENING.md).)
- **Run paths stay `DT_RPATH`** (`-Wl,--disable-new-dtags`), with the
  legacy search order: the PE's run path also covers what the operators'
  shared objects need, and it takes precedence over `LD_LIBRARY_PATH`.
- **Optimization flags unchanged**: Release runtime `-O3` without `-DNDEBUG`
  (the runtime's asserts stay on, as in Streams 6); generated applications
  `-O3 -DNDEBUG` when optimized.
- **Undefined behavior made explicit, behavior kept**:
  - window tests build windows on a NULL operator reference and the window
    code tests `&oper != NULL`; gcc 13 drops such tests. The address is now
    tested through an empty `asm` that hides its origin (`isNullRef`, not on a
    per-tuple path);
  - `SBufferIO::getBool()` read the `'T'`/`'F'` byte into a `bool`; it reads a
    `char`;
  - `FilterExpression::getModuloDivisor()` returned a reference into a local
    copy.
- **ABI**: `UChar` is `char16_t` and the containers are `std::` ones, so the
  mangled names of public functions change. Toolkits with C++ code are
  rebuilt for the new toolchain anyway.
- **Source compatibility for toolkits**: C++ in toolkits must compile as
  C++17. `std::tr1::hash<SPL type>` is gone: use `std::hash` for the SPL
  types, and `SPL::hash` where the Streams 6 value of a `float64`, `float32`
  or `std::string` hash matters.
- **Checkpoints of windows of shared pointers**: the checkpoint `operator<<`
  for shared pointers took a non-const reference, so an element of a `const`
  container did not match it and, converting implicitly to a boolean, was
  written as a `bool`. It now takes a const reference and writes the object.
- **Bugs that never had an effect, kept as they behaved**: `AutoErrorTrap
  aet();` declared a function and never trapped errors (removed); `canCast()`
  accepted every `int8` cast through a stray `|| MetaType::UINT64`; a
  `Directory::rmdir()` call passed `NODOTS` as its boolean argument; an
  unmarked fall-through in `ExpressionTypeFinder` (`SAME_COLLECTION` into
  `T0_ELEMOF_T1`) is now marked.
- **Bugs fixed** because the fix was the only sensible reading: the trace
  point output printed a stream's address instead of the file name; sdb
  copied `"q"` through a NULL pointer when interrupted (crash); arrays freed
  with `delete` and an object with `delete[]` (`-Wmismatched-new-delete`, 12
  places); `SymbolReader` could leave `argv[0]` unterminated.
- **`WARNINGS_AS_ERRORS` stays `ON`** by default: the runtime builds with
  `-Wall -Wextra -Werror` on gcc 13.

## Warnings

gcc 13 warns about much more than gcc 4.8: 376 distinct warnings in a first
build. All are fixed or, where they are false positives or come from
generated or third-party code, turned off narrowly:

| Warning | Distinct | Resolution |
|---|---|---|
| `-Wdeprecated-copy` | 218 | Declare the missing copy assignment or constructor `= default` (8 public type headers, `StreamPropertyCollection`); off for xsd-generated code and `SAMHelperFunctions.cpp`, which assigns xsd objects. |
| `-Wimplicit-fallthrough` | 40 | `[[fallthrough]]` (Visitor.h macros and 11 places). |
| `-Wunused-result` | 23 | Gone with `_FORTIFY_SOURCE` off (glibc marks these functions only when fortifying), as in the legacy build. Fixed since, with hardening on ([HARDENING.md](HARDENING.md)). |
| `-Wdangling-reference` | 18 | gcc 13 false positives: references to what value handles refer to and to the types `makeType()` returns. Off for gcc 13 and later; `bmap::assignFrom()` (a public header compiled into applications) rewritten so that applications do not see it. |
| `-Wcatch-value` | 17 | Catch by reference (17 handlers). |
| "has not been declared within" (no `-W` flag) | 12 | Declare the friend `operator<<`s in their namespace. |
| `-Waddress`, `-Wnonnull-compare` | 8 | Dead `this`/reference tests: see the NULL operator reference above; RegEx test removed. |
| `-Wmismatched-new-delete` | 6 | Real: `boost::scoped_array` for arrays held in `auto_ptr`, `delete[]` for arrays, `delete` for objects. |
| `-Woverloaded-virtual` | 4 | `using` declarations (loggers, sliding windows). |
| `-Winfinite-recursion` | 3 | Define the CRTP accessors in `ZeroStreamWatermarkReceiver` (never called). |
| `-Wstringop-overflow`, `-Warray-bounds`, `-Waddress-of-packed-member` | 3 | Read the packed view header without a pointer to the packed array; off for `ViewStreamMsgHeaderTest` (headers in local buffers). |
| `-Wreturn-local-addr` | 1 | Real: see `getModuloDivisor()` above. |
| others (1-4 each) | 24 | `-Wformat-security` (pass messages as `"%s"` arguments), `-Wtype-limits` (`i >= 0` on `size_t` in loops that break at 0), `-Wvexing-parse` (`AutoErrorTrap`), `-Wbool-compare` (`getBool()`), `-Wclass-memaccess`, `-Wmemset-elt-size`, `-Wmaybe-uninitialized`, `-Wnonnull`, `-Wstringop-truncation`, `-Woverflow`: fixed one by one. |

Also printed and now silenced: Boost's note that `<boost/bind.hpp>` declares
the placeholders globally (`-DBOOST_BIND_GLOBAL_PLACEHOLDERS` keeps exactly
that), Perl's "Unescaped left brace in regex" (fixed). `auto_ptr` deprecation
stays hidden by the existing `-Wno-deprecated-declarations`.

Remaining: none in the runtime build. The flags that are off are the legacy
ones (`-Wno-deprecated-declarations`, `-Wno-ignored-qualifiers`,
`-Wno-missing-field-initializers`, `-Wno-parentheses`, `-Wno-sign-compare`,
`-Wno-unused-parameter`, `-Wno-unused-local-typedefs`) plus
`-Wno-dangling-reference` (gcc 13+), and the three per-file exceptions above.
Generated applications are compiled with `-Wall` without `-Werror`, as before;
the smoke application, the hash check and the benchmarks compile without
warnings. The code that `TCPSink` and `Join` (equality match with partitions)
generate was re-indented for `-Wmisleading-indentation`; other operator
templates were not compiled in all their variants, so applications may still
see a few such warnings.

## Verification

All in `openstreams/streams-builder-modern:7.x86_64`, from an empty `build/`,
with the runtime built with `WARNINGS_AS_ERRORS=ON` (the default):

```bash
rm -rf build
make platform NPROC=4
make runtime BUILD_TYPE=Release NPROC=4     # includes spl-make-toolkit and spl-make-doc
make platform-test
make runtime-test BUILD_TYPE=Release
```

| Check | Legacy baseline | Modern |
|---|---|---|
| `make platform` + `make runtime BUILD_TYPE=Release` | builds | builds, 0 compiler warnings with `-Werror` |
| `make platform-test` (Maven surefire) | 128 run, 0 failed, 2 skipped | 128 run, 0 failed, 2 skipped |
| `make runtime-test` (CTest) | 42/42 | 42/42 |
| SPL standard toolkit index and SPLDOC (`spl-make-toolkit`, `spl-make-doc`) | built | built; the same 128 SPLDOC files |
| `sc` standalone smoke application (Beacon to Custom, 10 tuples) | prints 10 tuples | prints 10 tuples; `sc` 0 warnings |
| Hash check application (values, `map`/`set` order, parallel channels) | reference output | `hashCode()`, `map`/`set` and channels byte-identical (36 and 200 lines); partitioned windows: the same 80 lines in another order |
| `benchmarks/run.sh --profile smoke`, 10 benchmarks | all run | all 10 run; `sc` 0 warnings |
| `streams-runtime-modern` image: smoke application inside it | - | all 20 ELF files of the install resolve their libraries; the smoke application compiles and prints 10 tuples |

The smoke application, `Smoke.spl` in an empty directory:

```
composite Smoke {
  graph
    stream<int32 seq, rstring msg> Beat = Beacon() {
      param iterations : 10u;
      output Beat : seq = (int32) IterationCount(), msg = "hello";
    }
    () as Printer = Custom(Beat) {
      logic onTuple Beat : printStringLn((rstring) seq + " " + msg);
    }
}
```

Commands for the application checks (in the builder, with
`STREAMS_INSTALL=$PWD/build/install/Streams/6.0.0.0` and its `bin` on `PATH`):

```bash
sc -M Smoke -T -j 2 && ./output/bin/standalone      # smoke application
tools/hashcheck/run.sh                              # hash check
```

On the host:

```bash
benchmarks/run.sh --profile smoke --reps 1 \
  --image openstreams/streams-builder-modern:7.x86_64 \
  --streams-install "$PWD/build/install/Streams/6.0.0.0"
make runtime-modern-image-build BUILD_TYPE=Release   # runtime image
docker run --rm -v "$PWD:$PWD" -w "$PWD" \
  openstreams/streams-runtime-modern:7.x86_64.release tools/hashcheck/run.sh build/hashcheck-img
```

In the image, `ldd` finds every library of the 20 ELF files of the install,
and the smoke application (`sc -M Smoke -T && ./output/bin/standalone` in a
mounted directory) and the hash check pass.

## Follow-ups

- **Hash algorithm**: switch `SPL::hash` to `std::hash` or a faster hash, and
  `SPL::map`/`SPL::set` to `std::unordered_map`/`set`; changes user-visible
  values and order, so it needs a decision and a benchmark.
- **Hardening**: adopt `_FORTIFY_SOURCE`, the stack protector and CET once the
  benchmarks show their cost. Done: [HARDENING.md](HARDENING.md) (the stack
  protector and CET are opt-in, `HARDENING=FULL`).
- **`auto_ptr` and Boost**: done after the port; see
  [API-CHANGES.md](API-CHANGES.md).
- **Possible bugs kept as they behaved**: the `ExpressionTypeFinder`
  fall-through, `canCast()` for `int8`, the `Directory::rmdir()` argument, and
  what `AutoErrorTrap` was meant to do. (`reverse()` of an empty `list` or
  `blist`, which read before the start of the list, has since been fixed.)
- **`-Wdangling-reference`**: turn it back on with gcc 14, which has fewer
  false positives.
- **Runtime image**: `streams-runtime-modern` has no `kubectl`, unlike the
  legacy image; the `runtime-image-*` and manifest targets still package a
  legacy build. Publish the builder and runtime images.
- **Formatting**: clang-format 18 reformats differently from 9; reformat once,
  in its own commit.
