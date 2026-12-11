# C++ porting inventory: Ubuntu 24.04 / gcc 13 / C++17

What breaks when the C++ code (`src/cpp`) is built in the modern toolchain image
`openstreams/streams-builder-modern:7.x86_64` (Ubuntu 24.04, gcc 13.3, C++17,
Boost 1.83, ICU 74, Xerces-C 3.2.4, RocksDB 8.9, OpenJDK 17, aws-sdk-cpp 1.11,
prometheus-cpp 1.3; see `docker/images/builder-modern/README.md`), grouped by
root cause and ordered by suggested fix order: cheap, mechanical fixes that
unblock the most translation units first.

Only CMake dependency discovery was changed to get this far (branch
`mod/toolchain`); no C++ was ported. The counts are a snapshot of that branch.

## Summary

574 objects are compiled. In pass 1 (tree as is) 342 of them fail; in pass 2,
with compiler-flag stand-ins for items 1-3, 62 fail. Every object was
attempted in both passes; the 111 ninja steps never reached (113 in pass 1) are links,
installs and custom steps that depend on failed objects, so link errors and
the toolkit/code-generation layer (`make -C src toolkits`) are still unexplored.

| Fix order | Root cause | Failed objects, pass 1 / pass 2 | Size of the fix |
|---|---|---|---|
| 1 | `gettid()` macro vs glibc 2.30+ | 238 / (stand-in) | 1 line |
| 2 | ICU 59+ `UChar` is `char16_t` (also Xerces `XMLCh`) | 114 / 21 (stand-in artifacts) | 1 public typedef + ~15 casts |
| 3 | ICU 61+ classes need `icu::` | 197 / (stand-in) | 109 sites in 25 files |
| 4 | `std::tr1` ambiguous next to `std` | 32 / 32 | sweep: 743 refs in 213 files + 66 in 18 code-generator files |
| 5 | Smaller breaks: OpenSSL 3 (4 objects), explicit `make_pair` args (3), explicit stream-to-bool (2), ICU `TRUE`/`FALSE` (1), narrowing case label (1), aws-sdk-cpp 1.11 (1) | 12 / 12 | about 12 sites |
| 6 | Warnings that `-Werror` would turn into errors | 0 (built with `-DWARNINGS_AS_ERRORS=OFF`) | ~30 headers/files carry most of them |
| 7 | Java/JNI on JDK 17 (run time, not compile) | - | 2 files + runtime image |
| 8 | Not reached by compiling the runtime: generated-code `-std`, lint targets, Perl 5.38, ... | - | small |
| later | C++17-deprecated but accepted (`auto_ptr`, `throw()`, `binary_function`, ...) | - | large (`auto_ptr`: 834 sites) |

After 1-4, pass 2 leaves exactly the 12 objects of item 5, i.e. about 560 of
574 objects compile. Caveat: the 32 TR1 objects (and the `UChar` sites) stop
at their first errors, so they may hide more.

## How this was produced

Prerequisites: the image (`make -C docker builder-modern`), and the Java
platform jars that the message-catalog steps run (`make platform` in the legacy
builder, or copy `build/targets/icu4j-tools` and
`build/targets/streams.build.messagegenerator` from a legacy build).

Pass 1, the tree as it is, compiled with `-k 0` so that every translation unit
is tried:

```sh
docker run --rm -e SOURCE_PATH=$PWD -v $PWD:$PWD -w $PWD \
  openstreams/streams-builder-modern:7.x86_64 \
  make -C src BUILD_TYPE=Release NPROC=2 \
    CMAKE_ARGS=-DWARNINGS_AS_ERRORS=OFF NINJA_ARGS="-k 0" configure all \
  > cpp-build.log 2>&1
```

Pass 2, the same with compiler-flag stand-ins for the three header-level root
causes of pass 1 (items 1-3 below), to see the errors they hide:

```sh
  ... CMAKE_ARGS='-DWARNINGS_AS_ERRORS=OFF "-DCMAKE_CXX_FLAGS=-include unistd.h -DU_USING_ICU_NAMESPACE=1 -DUCHAR_TYPE=uint16_t"' ...
```

These flags are diagnostics aids, not the fixes: see each item.

Analysis:

```sh
docs/modernization/tools/analyze-build-log.py cpp-build.log $PWD/src $PWD/build/objects
docs/modernization/tools/scan-cxx17-breakers.sh            # static scan, table below
```

`analyze-build-log.py` attributes each gcc diagnostic to the ninja step that
printed it and classifies errors by root cause (first matching rule). A header
error repeats in every translation unit that includes the header, so it counts
"failed objects that show the category" rather than raw messages; most of the
remaining messages ("'x' was not declared", "expected primary-expression")
are cascades of the root causes.

## Pass 1 numbers

- Configure: succeeds; every dependency is found (Boost 1.83, ICU 74, Xerces,
  xsdcxx, ANTLR 3.1.3, XQilla, RocksDB, hiredis, prometheus-cpp, aws-sdk-cpp
  core+s3, JNI from JDK 17, tidy).
- Build: ninja reached 944 of 1057 steps (the other 113 depend on failed
  ones). 345 steps failed: 342 objects and the 3 message-catalog steps (the
  latter only because that run had no `SOURCE_PATH`; with it they pass on
  ICU 74 `genrb`/`pkgdata` and Java 17).
- Of the 342 failed objects, the first error is the `gettid` macro in 238,
  the ICU namespace in 55, ICU `UChar` in 37, TR1 ambiguity in 8 (9 with an
  unusual cascade), and OpenSSL 3, aws-sdk-cpp and a narrowing case label in
  one each. Header-level causes overlap: an object usually shows several.
- Wall time 665 s at `-j2` (most objects fail early).

## Pass 2 numbers

- Stand-ins: `-include unistd.h` (glibc's `gettid` declared before the macro
  exists), `-DU_USING_ICU_NAMESPACE=1`, `-DUCHAR_TYPE=uint16_t`.
- Same reach (946 of 1057 steps, all 574 objects attempted); 62 objects
  fail: TR1 ambiguity 32, `UChar` 21, OpenSSL 4, `make_pair` 3, iostream 2,
  Xerces `XMLCh` 2, aws-sdk-cpp 1, ICU `TRUE`/`FALSE` 1, narrowing 1.
- The 21 `UChar` failures are artifacts of `-DUCHAR_TYPE=uint16_t`:
  `invalid conversion from 'const char16_t*' to 'const UChar*'` where SPL code
  takes `UnicodeString::getBuffer()` (`UTILS/SBuffer.h:908,921`,
  `UTILS/SBufferNBF.h`, `UTILS/SBufferIO.cpp`, `UTILS/UnicodeHelper.cpp`,
  `SPL/Runtime/Type/String.cpp`) and inside `boost/regex/v5/icu.hpp`, which
  assumes ICU's own `UChar`. With `UChar` = `char16_t` (fix 2) these are
  correct as written, which is the argument for that fix.
- Wall time 811 s at `-j2`.

## Root causes, in suggested fix order

Counts: "objects" = failed objects of pass 1 that show the category (sole
cause in parentheses); "sites" = source locations from the static scan.

### 1. `gettid()` macro collides with glibc (238 objects, 119 sole cause)

```
/usr/include/x86_64-linux-gnu/bits/unistd_ext.h:34: error: macro "gettid" passed 1 arguments, but takes just 0
/usr/include/x86_64-linux-gnu/bits/unistd_ext.h:34: error: expected initializer before 'noexcept'
```

- Site: `src/cpp/UTILS/UTILSTypes.h:49`, `#define gettid() syscall(SYS_gettid)`.
  UTILSTypes.h is included by 113 files, among them the public header
  `SPL/include/SPL/Runtime/Common/RuntimeException.h`, so generated
  application code hits it too. glibc 2.30+ declares `pid_t gettid(void)` in
  `<unistd.h>`; whichever of the two is seen second breaks.
- Fix: delete the macro and include `<unistd.h>`; the 50 `gettid()` calls then
  use glibc's function (same system call, `pid_t` result). One line, unblocks
  the most objects.

### 2. ICU 59+: `UChar` is `char16_t` (114 objects; never the only cause)

```
/usr/include/unicode/umachine.h:386: error: conflicting declaration 'typedef char16_t UChar'
src/cpp/SPL/Runtime/Function/SPLFunctions.cpp:3095: error: invalid conversion from 'const XMLCh*' {aka 'const char16_t*'} to 'const UChar*' {aka 'const short unsigned int*'}
```

- Site: the public header `src/cpp/SPL/include/SPL/Runtime/Type/UString.h:36`
  declares `typedef uint16_t UChar;` in the global namespace. ICU 74 declares
  it as `char16_t`, and so does Xerces-C 3.2 for `XMLCh`. The conflict also
  surfaces inside `boost/regex/v5/icu.hpp` (Boost.Regex ICU support).
- Other sites: `NativeByteBuffer.h:448` and `NetworkByteBuffer.h:456` (public)
  take `const uint16_t*` from `UnicodeString::getBuffer()`, which returns
  `const char16_t*`; 14 `uint16_t*`/`(UChar*)` casts in 11 files
  (`uchar_uint16_casts`); `ustring(const XMLCh*)` in `Tuple.cpp:573` and
  `SPLFunctions.cpp:3095`.
- Fix: `typedef char16_t UChar;` in UString.h (identical to ICU's, so both
  declarations coexist), then follow the compiler through the casts and
  `uint16_t*` locals (`const UChar*`). Same size and representation, so no
  runtime cost; it changes the mangled names of `ustring` members that take
  `UChar*`, which is fine because every toolkit is rebuilt for the new
  toolchain anyway.
- Not the fix: `-DUCHAR_TYPE=uint16_t` (used for pass 2 only). It would have to
  be in every compile of generated code and of toolkits, and it still
  mismatches `XMLCh` and ICU's C++ API (`UnicodeString::getBuffer()` returns
  `char16_t*`).

### 3. ICU 61+: no implicit `using namespace icu` (197 objects, 54 sole cause)

```
src/cpp/UTILS/SupportFunctions.h:579: error: 'UnicodeString' does not name a type
src/cpp/UTILS/SupportFunctions.h:675: error: 'StringPiece' was not declared in this scope; did you mean 'icu_74::StringPiece'?
```

- Headers that spread it: `UTILS/SupportFunctions.h` (included almost
  everywhere), `UTILS/ResourceBundleHelper.h`, `SPL/Runtime/Utility/JNIUtils.h`.
  Most sites: `SPL/Runtime/Utility/MessageFormatter.cpp` (41),
  `UTILS/ResourceBundleHelper.cpp` (11), `SPL/Core/SPLDocModelBuilder.cpp` (10).
- Scan: 109 unqualified ICU class names in 25 files; 4 files already say
  `using namespace icu`.
- Fix: qualify with `icu::` in headers; in .cpp files either qualify or add
  `using icu::UnicodeString;` etc. at file scope. Mechanical. Do not define
  `U_USING_ICU_NAMESPACE=1` (used for pass 2 only): ICU deprecates it and it
  would put all of ICU into the global namespace of every includer, user
  toolkits included.

### 4. `std::tr1` next to `std` is ambiguous in C++11+ (32 objects, 8 sole cause)

```
src/cpp/SPL/CodeGen/ADLGenerator.cpp:142: error: reference to 'unordered_map' is ambiguous
```

- Cause: `using namespace std; using namespace std::tr1;` (90 files). Since
  C++11 `std::unordered_map` and `std::tr1::unordered_map` (and `unordered_set`,
  `hash`, `shared_ptr`, ...) are both visible. Cascades into most of the
  "'x' was not declared" / "expected primary-expression" noise in
  `SPL/Core/PathSearch.cpp`, `CodeGen/ADLGenerator.cpp`,
  `Optimizer/ConstraintChecker.cpp`, `Core/OperatorGraph.cpp`,
  `Debugger/StandaloneClient.cpp`, `Runtime/Type/Tuple.cpp`,
  `Runtime/Operator/OperatorImpl.cpp` and 25 more.
- Scan: 743 `tr1::`/`<tr1/...>` references in 213 C++ files, 152 of them in 37
  public headers under `SPL/include`; 66 in 18 code-generator files
  (`SPL/script/SPL/CodeGen.pm`, `template/tuple_h.cgt`,
  `template/facade_tuple_h.cgt`, ...), i.e. generated code uses it too;
  47 `namespace std { namespace tr1 {` blocks (hash specializations).
- Fix (mechanical, best done in one sweep including the templates):
  `std::tr1::` to `std::`; `<tr1/unordered_map>`, `<tr1/unordered_set>`,
  `<tr1/memory>`, `<tr1/functional>`, `<tr1/tuple>`, `<tr1/array>`,
  `<tr1/type_traits>` to the standard headers; delete `using namespace
  std::tr1`; move the `hash<>` specializations from `std::tr1` to `std`.
- Performance note for the benchmark workstream: libstdc++ hashes strings with
  FNV-1a in `std::tr1::hash` and with murmur2 (`_Hash_bytes`) in `std::hash`,
  so hash tables keyed by strings change hash function. Measure; if needed SPL
  can keep its own hasher for its string types.
- API note: user toolkits that name `std::tr1::hash<SPL::rstring>` (or use
  `std::tr1::unordered_map` with SPL keys) lose those specializations.

### 5. Smaller breaks (one to four objects each)

| Site | Error | Fix |
|---|---|---|
| `SPL/FrontEnd/TreeHelper.cpp:548` | `narrowing conversion of '4294967295' from 'unsigned int' to 'int'` (case label `ANTLR3_TOKEN_EOF` in a `switch` on `int`) | switch on `ANTLR3_UINT32` or cast the label; ANTLR is unchanged (3.1.3), only the C++11 rule is new |
| `UTILS/HashStream.h:31` (included by `HashStream.cpp`, `SymbolReader.cpp`), `UTILS/SupportFunctions.cpp:947-985` | `field '_mdctx' has incomplete type 'EVP_MD_CTX'`; `'EVP_MD_CTX_cleanup' was not declared` (OpenSSL 1.1+/3 made the struct opaque) | hold an `EVP_MD_CTX*` from `EVP_MD_CTX_new()`, release with `EVP_MD_CTX_free()`; `EVP_MD_CTX_reset()` instead of `_cleanup` |
| `SPL/Runtime/Operator/State/Adapters/S3ClientAdapter/S3ClientAdapter.cpp:144` | `no matching function for call to 'Aws::S3::S3Client::S3Client(AWSCredentials&, ClientConfiguration&)'` (aws-sdk-cpp 1.11) | pass the two arguments that lost their defaults: `S3Client(credentials, clientConfig, Aws::Client::AWSAuthV4Signer::PayloadSigningPolicy::Never, /*useVirtualAddressing=*/true)` (the 1.0 defaults), or move to the `S3ClientConfiguration` constructor; then rebuild with `INCLUDE_OBJECTSTORAGE` and check the link (`-Wl,-z,defs`, only core and s3 are linked by `FindAWSSDKCPP.cmake`; the smoke test links fine with those two) |
| `SPL/Runtime/Window/TimeIntervalWindowImpl.h:402`, `SPL/CodeGen/Literal.cpp:60,131` | `cannot bind rvalue reference of type 'interval<timestamp>&&' to lvalue` from `std::make_pair<A, B>(a, b)` | drop the explicit template arguments: `std::make_pair(a, b)` |
| `UTILS/Socket.cpp:330` | `'SSLv3_server_method' was not declared` (removed in OpenSSL 1.1; Ubuntu's OpenSSL 3 has no SSLv3) | drop the `SSLv3` choice of `Security` (`UTILS/Security.cpp:27`) or map it to an error; better, use `TLS_method()` with `SSL_CTX_set_min_proto_version`/`max_proto_version` instead of the per-version methods (`TLSv1_*_method` are deprecated; TLS 1.0/1.1 fail at the default security level of Ubuntu 24.04) |
| `SPL/Debugger/TracePoint.cpp:253` | `no match for 'operator<<' (operand types are 'std::basic_ostream<char>' and 'std::stringstream')` | C++98 converted the stream to `void*` and printed a pointer (a bug); print `ss.str()` |
| `SPL/FrontEnd/IRGenerator.cpp:1870` | `cannot convert 'std::basic_istream<char>' to 'bool' in initialization` (`bool done = v >> width;`) | `bool done = static_cast<bool>(v >> width);` (stream `operator bool` is explicit since C++11) |
| `SPL/CodeGen/Expression.cpp:1108` | `'FALSE' was not declared in this scope` (ICU 68+ no longer defines `TRUE`/`FALSE`) | `false`. `UTILS/BacktraceDumper.cpp:139,143` also uses `TRUE`/`FALSE` and old libbfd calls (`bfd_get_section_flags`, `bfd_get_section_vma`, gone since binutils 2.34), but only under `DUMP_LINE_NUMBER`, which nothing defines |
| `SPL/Runtime/Common/BlockingQueue.h:65` | `throw(queue_shutdown_exception&)` is an error in C++17 | not compiled (no file includes this header): delete the specification or the header |

### 6. Warnings that `-Werror` turns into errors

The tree builds with `-Wall -Wextra -Werror` (minus a few `-Wno-...`), and
gcc 13 warns about much more than gcc 4.8. Both passes used
`-DWARNINGS_AS_ERRORS=OFF` (new option, default ON) to see past them. Pass 2:
376 distinct warnings, in 485 of the 574 objects; most come from a handful of
headers. Keep `-DWARNINGS_AS_ERRORS=OFF` until items 1-5 are done, then clear
these and turn it back on.

| Warning | Distinct / objects | Main sources | Fix |
|---|---|---|---|
| `-Woverloaded-virtual` | 4 / 484 | `TRC/DistilleryDebugLogger.h:90` (included almost everywhere), `SPL/Runtime/Window/SlidingWindowImpl.h:88` | `using Base::writeMessage;` in the derived class (or rename) |
| `-Wdeprecated-copy` | 218 / 271 | 75 in 10 public headers (`SPL/include/.../BList.h` 35, `Optional.h` 16, `String.h`, ...), `SPL/Runtime/Function/BuiltinMathFunctions.h` 19, xsd-generated `build/schema/CLI/streamsTypes.h` | classes with a user-declared `operator=` or copy constructor but not both: declare the missing one `= default` (no runtime cost); for xsd output add `-Wno-deprecated-copy` to the generated targets |
| unflagged "has not been declared within" | 12 / 72 | `UTILS/UTILSTypes.h:28` (8), `PEImpl.h:1549`, `FilterExpression.cpp:1477` | friend `operator<<` defined via a namespace-qualified name: declare it in the namespace first |
| `-Wunused-result` | 23 / 34 | `write` (most), `strerror_r`, `read`, `pipe`, `fread`, `system`, `chdir` calls in `Debugger/StandaloneClient.cpp`, `K8S/*Thread.cpp`, `RedisAdapter/HiredisPatch.cpp`, ... | check the result (most are real error paths) |
| `-Wimplicit-fallthrough` | 40 / 14 | `SPL/Core/Visitor.h` (29) | `[[fallthrough]];` |
| `-Wmismatched-new-delete` | 6 / 8 | `Runtime/Toolkit/TCPServer.cpp`, `TCPClient.cpp`, `BString.h` (public), `auto_ptr` of arrays | real bugs: `new[]` released with `delete`; use `std::unique_ptr<T[]>`/`std::vector` |
| `-Wdangling-reference` | 18 / 7 | `SPLFunctions.cpp`, `BMap.h`/`BList.h` (public), `Debugger/*` | mostly false positives of gcc 13 on functions returning references; check each, then restructure or `#pragma GCC diagnostic` locally |
| `-Wcatch-value` | 17 / 6 | `UTILS/DistilleryKnobs.cpp`, `Runtime/Toolkit/JavaOp.cpp`, `NAM/FS_NameService.cpp` | catch by `const&` |
| `-Waddress`, `-Wnonnull-compare` | 8 / 3 | `SPL/Runtime/Window/WindowCommon.cpp:29-32` (`this`/reference compared to NULL), `UTILS/RegEx.cpp` | delete the dead checks |
| `-Winfinite-recursion` | 3 / 2 | `SPL/Runtime/Operator/EventTime/WatermarkReceiverImpl.h:71-75` (CRTP `static_cast<T*>(this)->f()` where `T` lacks `f`) | check: a real infinite loop for any `T` that does not define these |
| `-Wreturn-local-addr` | 1 / 1 | `SPL/Runtime/Operator/Port/FilterExpression.cpp:1253` | real bug candidate |
| `-Wstringop-overflow`, `-Waddress-of-packed-member` | 3 / 5 | `TRANS/ViewStreamMsgHeader.h:194,258,267` | check the packed header accessors (memcpy into the struct) |
| others, 1-4 each | 24 / ~15 | `-Wformat-security` (`SupportFunctions.h:787`, `TRC/SyslogLogger.cpp`), `-Wint-in-bool-context`, `-Wtype-limits`, `-Wvexing-parse`, `-Wbool-compare`, `-Wclass-memaccess`, `-Wmemset-elt-size`, `-Wmaybe-uninitialized`, `-Wuninitialized`, `-Woverflow`, `-Wunused-*` | individual |

Also printed, not a warning gcc can fail on: Boost's `#pragma message` about
global bind placeholders (see below) and Perl's "Unescaped left brace" (see
below).

## Java/JNI on JDK 17

None of this fails to compile: `FindJNI` finds JDK 17 (`/usr/lib/jvm/java-17`,
AWT and JVM components) and the JNI sources (`JNIUtils.cpp`,
`JNISPLRuntimeBridge.cpp`, `LogicalToPhysicalJNI.cpp`,
`SubsExpressionEvalJNI.cpp`) compile in pass 2.
It breaks at run time or in packaging. The Java side itself is ported on
`mod/java17` (Maven reactor builds and tests on JDK 17, `--release 17`).

| Item | Where | Fix |
|---|---|---|
| libjvm.so is looked up in the JDK 8 layout `$JAVA_HOME/jre/lib/<arch>/{server,j9vm}` | `src/cpp/SPL/Runtime/Utility/JNIUtils.cpp:83` (Java operators, PE), `src/cpp/SPL/Core/MakeToolkit.cpp:560` (`spl-make-toolkit`, run by the `toolkits` step of `src/Makefile`) | JDK 9+ has `$JAVA_HOME/lib/server/libjvm.so` and no `jre/` directory: look there directly (the directory walk over `<arch>` goes away) |
| Loader path for libjvm.so | legacy `docker/images/builder/Dockerfile:58-60` and `docker/images/runtime/Dockerfile:103-105` add `$JAVA_HOME/jre/lib/amd64{,/compressedrefs,/j9vm}` to `/etc/ld.so.conf.d/openjdk.conf` | the modern builder now adds `/usr/lib/jvm/java-17/lib/server` (this branch); a modern runtime image must do the same for its JDK |
| `-Dcom.ibm.tools.attach.enable=no` is an OpenJ9/IBM J9 option; on HotSpot it is an unused system property, so the attach listener stays enabled | `JNIUtils.cpp:203`, `MakeToolkit.cpp:591` (`JNI_CreateJavaVM` options) | add `-XX:+DisableAttachMechanism` (HotSpot). Both call sites set `ignoreUnrecognized = JNI_TRUE`, which skips unknown `-X...` options, so passing both is safe on either VM |
| IBM-only options `-Xquickstart`, `-Xshareclasses` | `SPL/CodeGen/CodeGenHelper.cpp:773-775`, `SPL/toolkit/spl/utility/JavaOp/verify.pm:160-161` | only used when `JVMEnv::isIBMJVM()` (`JNIUtils.cpp:140`), which is true when `JAVA_HOME` contains "ibm" **or lies under `STREAMS_INSTALL`**: if a HotSpot JDK is ever bundled under the install, `java` refuses `-Xquickstart`. Detect the VM instead (e.g. `java.vm.vendor`/`release` file) |
| `javah` (removed in JDK 10) | not used by CMake, Maven or any script. The JNI headers are committed: `src/cpp/SAM/LogicalToPhysicalJNI.h`, `src/cpp/SPL/Runtime/Operator/Port/SubsExpressionEvalJNI.h`; only comments mention `javah` (`LogicalToPhysicalJNI.java:161`, `SubsExpressionEvalJNI.java:165`) | nothing to do for the build; regenerate with `javac -h <dir>` when a native signature changes, and update those comments |
| `JNI_VERSION_1_4` | `JNIUtils.cpp:189`, `MakeToolkit.cpp:582`, `PEImpl.cpp:129` | still accepted by JDK 17; no change needed |
| Message catalogs and the Maven build need ICU's `genrb`/`pkgdata` (`icu-devtools`) and `/usr/bin/perl` | `tools/gen-message-dat`, `tools/message-processing`, Maven reactor | in the modern builder (`icu-devtools` now listed explicitly; the smoke test checks `genrb`, `pkgdata`, the Perl modules and that libjvm.so is in the loader cache) |

## Not found by compiling the runtime

These break later (code generation, application compile, runtime, tooling):

| Item | Where | Fix |
|---|---|---|
| Generated application code is compiled `-std=gnu++98` (default `LangLevelCxx98`) or `-std=gnu++11` | `SPL/CodeGen/MakefileGenerator.cpp:1296-1300`, default in `SPL/Core/CompilerConfiguration.cpp:39` | emit `-std=gnu++17` (Boost 1.83 and ICU 74 headers need C++11 or later; the public SPL headers will be C++17 after this port) and drop the 98/11 levels |
| Lint targets request `gnu++03` | 37 `add_lint_target(... gnu++03 ...)` in `src/cpp/**/CMakeLists.txt` | pass `gnu++17` (or drop the argument and use `CMAKE_CXX_STANDARD`) |
| `doxy.pl` runs `/usr/bin/tidyp` | `src/doxygen/doxy.pl:97` | use the `Tidyp_EXECUTABLE` that CMake found (`tidy` in the new image); options are compatible with HTML Tidy 5 but check the output |
| Perl 5.38: `Unescaped left brace in regex is passed through` | `src/cpp/SPL/script/SPL/CodeGen/Type.pm:319`, `:760` (printed 200 times in the build, once per operator-model code generation) | escape the `{` (it becomes an error in a future Perl) |
| Message catalogs need the Java platform jars and `SOURCE_PATH` | `tools/gen-message-dat`, `tools/message-processing` | build order: `make platform` before `src`; `SOURCE_PATH` is set by `doas`, pass it yourself in plain `docker run` |
| `clang-format` 18 instead of 9 | `make -C src format`, `.clang-format` | expect formatting churn; reformat once in a separate commit after the port |
| Boost bind global placeholders | `SAM/SubmissionExpression.cpp:1265`, `Runtime/Operator/Port/FilterExpression.cpp:1978`, `Port/SubscriptionExpression.cpp:705` (`BIND1`/`BIND2` macros) | Boost prints a `#pragma message` deprecation; use `boost::placeholders::_1` or `std::bind`/lambdas |

## Deprecated in C++17 but still accepted by gcc 13 (later, not blocking)

libstdc++ 13 still provides these in `-std=gnu++17`; `-Wno-deprecated-declarations`
(already in `src/CMakeLists.txt`) hides the warnings. They must go before
C++20.

| Construct | C++ hits/files | Codegen hits/files | Notes |
|---|---|---|---|
| `std::auto_ptr` | 799/132 | 35/11 | 20 in 12 public headers; separate migration step (decision 1 of the brief) |
| empty `throw()` | 20/8 | | `UTILS/auto_array.h` (8), `DistilleryException.h` (4), `RuntimeException.h` (public); replace with `noexcept` |
| `std::unary_function`/`binary_function` | 13/8 | | 5 in the public `SPL/include/SPL/Runtime/Type/MappedOperators.h`; delete the base class |
| `std::bind1st`/`bind2nd` | 2/2 | | `UTILS/TimingInfo.cpp:152`, `UTILS/SupportFunctions.cpp:1135`; lambda |
| `std::mem_fun_ref` | 1/1 | | `std::mem_fn` |
| `std::random_shuffle` | 2/1 | | `SPL/Optimizer/ConstraintChecker.cpp:1453-1454`; `std::shuffle` with an explicit engine (changes the sequence: check optimizer test expectations) |
| Boost.Filesystem v2-style names (`leaf`, `branch_path`, `normalize`, `complete`, `change_extension`, `extension`) | 52/23 | | still in Boost 1.83 (v3, deprecated), removed in Boost 1.85; `filename`, `parent_path`, `lexically_normal`, `absolute`, `replace_extension`, `path::extension` |

## Static scan

`docs/modernization/tools/scan-cxx17-breakers.sh` (counts "hits/files";
comment lines skipped):

```
pattern                    C++ hits/files codegen hits/files
dyn_exc_spec_nonempty          1/1            0/0
register_keyword               0/0            0/0
trigraphs                      0/0            0/0
make_pair_explicit             3/2            0/0
auto_ptr                     799/132         35/11
bind1st_bind2nd                2/2            0/0
ptr_fun_mem_fun                1/1            0/0
unary_binary_function         13/8            0/0
random_shuffle                 2/1            0/0
dyn_exc_spec_empty            20/8            0/0
std_iterator_base              0/0            0/0
uncaught_exception             0/0            0/0
strstream                      0/0            0/0
std_tr1                      743/213         66/18
using_namespace_tr1           90/90           0/0
ext_hash                       0/0            0/0
boost_bind_placeholders        7/4            0/0
boost_fs_deprecated           52/23           0/0
boost_asio_io_service          0/0            0/0
icu_unqualified_class        109/25           0/0
icu_using_namespace            4/4            0/0
uchar_uint16_casts            14/11           0/0
gettid_macro                   1/1            0/0
jre_lib_layout                 4/2            0/0
old_std_flags                  3/2            0/0
rocksdb_api                   27/3            0/0
cmake_old_std_flags           37/37           0/0
```

Zero hits: `register`, trigraphs, `std::iterator` base classes,
`std::uncaught_exception`, `<strstream>`, `<ext/hash_*>`, Boost.Asio. RocksDB
usage (27 hits in 3 files, the FileSystem checkpoint adapter) compiles
unchanged against RocksDB 8.9 (pass 2).

## Toolchain facts the port can rely on

- Build options added on `mod/toolchain`: `-DWARNINGS_AS_ERRORS=OFF` (default
  ON), `CMAKE_ARGS`, `NINJA_ARGS` and `NINJA` in `src/Makefile`;
  `CMAKE_CXX_STANDARD 17` with GNU extensions; the S3 adapter builds only if
  aws-sdk-cpp is found (`INCLUDE_OBJECTSTORAGE` is switched off otherwise).
- prometheus-cpp 1.3.0 keeps the API the K8S code uses
  (`K8S/K8SMetrics.cpp` compiles unchanged).
- XQilla 2.3.4 itself is built `-std=gnu++14` in the image (its comparators
  are not const-invocable as C++17 libstdc++ requires); its headers work from
  C++17 code (smoke test).
- Xerces-C 3.2.4 from Ubuntu uses `char16_t` for `XMLCh`.
