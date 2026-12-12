# Fuzzing

Coverage-guided fuzzers (libFuzzer) for the code that reads text or bytes from
outside a PE: import filter expressions, import subscriptions, tuple
deserialization, and the SPL parser. Each fuzz target is one C++ file in
`src/cpp/SPL/TestSrc/Fuzz/` that defines `LLVMFuzzerTestOneInput`, and is built
two ways:

- **libFuzzer build** (clang, `-fsanitize=fuzzer,address,undefined`), for
  fuzzing. The harness and the runtime sources it is about are compiled with
  coverage and sanitizer instrumentation; everything else comes from the regular
  (gcc, uninstrumented) runtime libraries of `build/objects`.
- **Corpus replay** (the regular CMake build, with `FuzzReplayMain.cpp` as
  `main`): runs every file of the target's checked-in corpus through the harness.
  It is a ctest test (`<target>-test`), so the `build` and `sanitizers` CI
  workflows replay the corpora on every push, the latter under ASan and UBSan.

## Running

```sh
make fuzz-image      # once: the builder image plus clang's libFuzzer runtime
make runtime         # the regular build the fuzz targets link against
make fuzz-build      # build/fuzz/bin/<target>
make fuzz-run FUZZ_TIME=600 FUZZ_TARGETS=filter-expression-fuzzer
```

| Variable | Default | Meaning |
|---|---|---|
| `FUZZ_TARGETS` | all | targets to build or run |
| `FUZZ_TIME` | 300 | seconds per target (`-max_total_time`) |
| `FUZZ_JOBS` | 1 | fuzzing processes per target (`-jobs`/`-workers`, or `-fork` for targets that fork) |
| `FUZZ_ARGS` | | extra libFuzzer flags |

`make fuzz-run` (`tools/fuzz/run.sh`) reads the checked-in corpus, writes new
inputs to `build/fuzz/corpus/<target>/` and failing inputs to
`build/fuzz/artifacts/<target>/`, and fails if a target found one. It uses the
target's dictionary (`<target>.dict`) and extra flags (`<target>.options`) from
`src/cpp/SPL/TestSrc/Fuzz/`. To reproduce a failing input, run the libFuzzer
binary on it (`build/fuzz/bin/<target> <file>`), or the replay binary of the
regular build (`build/objects/cpp/SPL/TestSrc/Fuzz/<target> <file>`), which
also works under gdb.

The `fuzz` workflow (`.github/workflows/fuzz.yml`) runs every target for five
minutes, weekly and on demand (`workflow_dispatch`, with the time and targets as
inputs), and uploads failing inputs.

## Targets

| Target | Code under test | Input | Checks besides memory errors and UB |
|---|---|---|---|
| `filter-expression-fuzzer` | `Operator/Port/FilterExpression.cpp` (parser, Boost Spirit classic), `FilterEvaluator.cpp` | text of a filter expression, parsed against three tuple types with every attribute type | parse returns an expression, null, or throws `SPLRuntimeFilterException`; an accepted expression compiles, evaluates to a boolean, prints, and its printed form parses and evaluates the same; the parser is reusable afterwards |
| `subscription-expression-fuzzer` | `SubscriptionExpression.cpp`, `SubsExpressionEvaluator.cpp` | text of a subscription, evaluated against stream properties of every kind | same, through `SubsExpressionEvaluator::evaluate(string, properties)` (what SAM calls over JNI) and `fromString`; the printed form parses and prints the same |
| `tuple-deserialization-fuzzer` | `Serialization/StreamByteBuffer.cpp`, the collection and string types | first byte selects the format: bin (`StreamByteBuffer`), txt (tuple literal) or csv, as `FileSource`/`TCPSource` read them | reading either yields a tuple or fails with an exception or a failed stream; a tuple that was read survives `NativeByteBuffer`, `NetworkByteBuffer`, `StreamByteBuffer` and text round trips with the same values (sets, bounded maps and bounded sets: the same elements, see Findings) |
| `spl-parser-fuzzer` | `FrontEnd/grammars/SPL.g` (ANTLR 3 C runtime), `FrontEnd/TreeHelper.cpp` | an SPL source file | parses, or reports syntax errors; a tree without error nodes prints as a tree, and as source if there was no syntax error (as `sc --print-source`) |

### Contracts

**Filter and subscription expressions** come from SPL applications (`Import`
parameters, the `setInputPortImport*` and `evalPredicate` functions, which can
take them from tuple data) and from the platform, which forwards a filter's
printed form to the exporting PE. They are untrusted text: no input may crash
the parsing or the evaluating process.

**Deserialization** is two contracts:

- *Untrusted readers*: `StreamByteBuffer` (format `bin` of `FileSource`,
  `TCPSource`, `UDPSource`) and the text formats (`txt`, `csv`). They read files
  and sockets, so any byte string must give a tuple or an error. Memory used
  must stay in proportion to the input. Lengths in the input claim up to
  2^32 elements (2^64 bytes for a blob), and the readers reserve that much
  before reading (`vector::reserve`, `new[]`) without touching it: in a PE
  that fails with `std::bad_alloc`, which the source operators catch and
  count as an invalid tuple, or takes address space only. Strings are the
  exception: they grow as their bytes arrive (`StreamByteBuffer.cpp`), since a
  string is filled as it is allocated. Under ASan an allocation that cannot be
  made aborts instead of throwing, so the harness replaces `operator new`:
  allocations beyond 1 GiB throw `std::bad_alloc`, as in a PE that cannot back
  them. The memory actually used is limited by `-rss_limit_mb`.
- *Trusted readers*: `NativeByteBuffer` and `NetworkByteBuffer` carry tuples
  between PEs and into checkpoints. They are built for speed and do not check
  bounds ("does not perform any bounds checking", `NativeByteBuffer.h`); every
  length in the data is believed. The fuzzer feeds them only bytes that their own
  `serialize` wrote, and checks the round trip. Feeding them arbitrary bytes would
  find out-of-bounds reads at once; that is by design, not a finding. The
  consequence: anyone who can connect to a PE's data port can crash the PE.
  Transport security (TLS with client certificates) is the defense, not checks
  in the hot path.

**SPL source** is compiler input. Malformed source must give errors, not crash
the compiler. Only the parser is fuzzed: the later front-end stages need the
toolkits, a symbol table and a full compiler configuration. The AST nodes stay
in a pool until the process exits, as in the compiler, so the fuzzer's memory
grows with every input: `spl-parser-fuzzer.options` has libFuzzer restart the
process (`-fork=1`, `-ignore_ooms=1`).

## Corpora

`src/cpp/SPL/TestSrc/Fuzz/corpus/<target>/` holds seeds (`seed-*`) and
minimized reproducers of fixed findings (`regress-*`), a few hundred small files
in all. The filter and subscription seeds are the expressions of the existing
unit tests (`FilterEvaluationTest`, `FilterExpressionTest`,
`SubscriptionExpressionTest`, `SubsEvaluatorTest`) plus edge cases; the tuple
seeds are serialized sample tuples in each format; the SPL seeds are the
repository's SPL files and a grammar tour. Fuzzing grows the working corpus in
`build/fuzz/corpus/`; do not check that in. To add a reproducer, minimize it
(`<binary> -minimize_crash=1 -runs=10000 <crash file>`) and copy it as
`regress-<short-name>`. To shrink the seeds after adding many:
`<binary> -merge=1 <new dir> <corpus dir>`.

## Findings

"Hot path" marks a change to code that runs per tuple; each has a performance
note in its commit message.

| Sanitizer / check | Where | Finding | Resolution |
|---|---|---|---|
| assertion (Release builds keep `assert`) | `FilterExpression.cpp` | Text that parses but is no predicate (`5`, `5 && a > 1`) aborted the process. | Fixed: a parse failure (`SPLRuntimeFilterParseFailed`). |
| reparse check | `FilterExpression.cpp` | The per-thread parser state was not reset when a parse failed or a semantic action threw: the next parse on the thread saw the leftovers and returned a stale expression or failed an assertion. | Fixed: the state is reset on every exit. |
| reparse check | `FilterExpression.cpp` | A nested bit not printed as `~~a`, which does not parse; the platform forwards the printed form of an `Import` filter to the exporting PE. | Fixed: printed `~(~a)`. |
| SIGFPE; UBSan signed overflow, shift out of range | `FilterEvaluator.h` | `imin % -1`, `i64 / -1` on `INT64_MIN` crashed the evaluating PE; overflowing `+ - * <<` and shift counts out of range were undefined. | Fixed: two's complement wrap-around, shift count modulo the width, `/ -1` and `% -1` without overflow. **Hot path** (filter evaluation per tuple): same instructions for `+ - * << >>`, one compare and branch before a signed divide. |
| uncaught exception | `FilterExpression.cpp`, `SubscriptionExpression.cpp` | A string literal that is not UTF-8 (`as < "\x84"`) threw `SPLRuntimeInvalidArgumentException` out of the parser, which neither the filter nor the subscription callers catch. | Fixed: an invalid literal (null filter; `SPLRuntimeSubscriptionInvalidLiteralException`). |
| reparse check | `FilterExpression.cpp`, `SubscriptionExpression.cpp` | An escaped non-ASCII byte (a backslash followed by byte 0xe5) is taken as it is, so the literal's value was not UTF-8; it printed unescaped, and that does not parse. | Fixed: a literal whose value is not UTF-8 is invalid. `interpretRStringLiteral`, which the compiler and the SPL function of that name use too, is unchanged. |
| reparse check | `FilterExpression.cpp`, `SubscriptionExpression.cpp` | A real literal beyond the range of float64 (`f <= 1e30811`), or beyond float32 compared with a float32 attribute (`f32 > 8e38`), read as infinity and printed as `inf`, which does not parse. | Fixed: rejected as out of range (filters: the existing message CDISR5253E). |
| reparse check | `FilterExpression.cpp` | The right operand of `&`, `\|` and `^` could be any expression, though an arithmetic operation is an operator and a constant: `f & f > 8` built `f > 8` and applied the operation to the next predicate. | Fixed: the operand is an integer literal, as for the other arithmetic operators. `(irving & 2) == 2` parses as before. |
| reparse check | `SubscriptionExpression.cpp` | Real literals print with 15 significant digits, and Boost Spirit classic's reading of reals is not correctly rounded (`.30` and `0.3` differ in the last bit), so the reparsed printed form can differ from the original in the last bits of a real literal. | Documented. A property value within that difference compares differently. The fuzzer compares printed forms. |
| SIGSEGV | `SubsExpressionEvaluator.cpp` | `evaluate(string, ...)`, which SAM calls over JNI, dereferenced the null result of a subscription that does not parse. | Fixed: throws `SPLRuntimeSubscriptionException`. |
| SIGFPE | `SubsExpressionEvaluator.cpp` | A property value of `INT64_MIN` with `% -1`. | Fixed: `x % -1` is 0. Not on the tuple path. |
| reparse check, assertion | `SubscriptionExpression.cpp` | Parser state not reset when a semantic action threw; an assertion on text that leaves more than one expression. | Fixed: reset on every exit; such text is no subscription (null). |
| review of the above | `SubscriptionExpression.cpp` | `Literal::operator=` leaked the string of the string literal it overwrote. | Fixed. |
| contract (error codes) | `SPLFunctions.cpp` | `evalPredicate`, `setInputPortImportFilterExpression` and `setInputPortImportSubscription` threw for some invalid expressions instead of returning their documented error code. | Fixed: every invalid expression gives the error code. |
| UBSan invalid `bool` load | `StreamByteBuffer.cpp` | `getBool` read a byte straight into a `bool`. | Fixed: any non-zero byte is true. Not the PE-to-PE transport. |
| unit test | `StreamByteBuffer.cpp` | `getNTStr` never read (its loop ran only on a failed stream), returned an unterminated buffer, and looped forever on a stream that failed early. No SPL type reads through it. | Fixed; `stream-byte-buffer-test`. |
| ASan out of memory | `StreamByteBuffer.cpp` | A string read with `getSTLString` or `getSPLString` allocated the length that its first bytes claim before reading: a 5-byte input made the PE allocate 4 GiB. | Fixed: a string grows in 64 KiB steps as its bytes arrive; `stream-byte-buffer-test`. Format `bin` of the source operators and checkpoints, not the PE-to-PE transport; a string under 64 KiB is read in one step, as before. |
| ASan stack/heap buffer overflow (write) | `BString.h` | `bstring::deserialize(VirtualByteBuffer&)` believed the used size in the data and wrote the terminating NUL at that offset, past the string for a used size beyond the bound. | Fixed: `SPLRuntimeDeserialization`. The `ByteBuffer` (PE-to-PE) overloads are unchanged. |
| ASan buffer overflow (read) | `BList.h`; `BMap.h`, `BSet.h` | A bounded list read from a `VirtualByteBuffer` believed its used size, and printing it read past its elements. Bounded maps and sets read their used size the same way. | Fixed: a used size beyond the bound throws `SPLRuntimeDeserialization`. The `ByteBuffer` overloads are unchanged. |
| round-trip check | `BMap.h`, `BSet.h`, `Set.h` | A bounded map or set is read slot by slot: its used flags are not checked against its used size, nor its keys for duplicates. Its text form reads back as the map or set built by inserting its elements, whose slots may differ. The order in which a `set` lists its elements depends on its history. | Documented: no memory error (every slot is within the bound), and checking would hash every element on read. The fuzzer compares elements. |
| UBSan reference binding to null | `Blob.cpp` | Reading an empty blob as text took `&v[0]` of an empty vector. | Fixed. Not on the tuple path. |
| UBSan null pointer passed to `memcpy` | `Blob.h` | Serializing an empty blob, whose data pointer is null, copied 0 bytes from it. | Fixed: nothing to copy for an empty blob. **Hot path** (blob serialization per tuple): one compare and branch on the size, which the loop before it already compares. |
| review | `Blob.h` | `serialize(VirtualByteBuffer&)` keeps the blob's size in 32 bits: a blob of 4 GiB or more is written truncated (consistently, so it reads back shorter). The `ByteBuffer` overload uses 64 bits. | Documented. |
| round-trip check | `Complex.h` | A complex value with a `nan` or `inf` part printed as `(nan,-inf)`, which the text reader (`std::complex`'s `operator>>`) does not read. | Fixed: `deserializeWithNanAndInfs` reads the parts as for `float32` and `float64`. |
| ASan stack buffer overflow (write) | decNumber++ `decIO.h` (`docker/packages/decnumber`) | Reading a decimal of more than 45 digits from text (`operator>>`, as the txt and csv formats do) wrote the digits past the number, on the stack. | Fixed in the in-tree copy: the digits beyond the 44th become one digit that is not 0 if any of them is not, so rounding to the format gives the same result. decNumber++ is part of the builder image, which CI builds from the tree; rebuild it locally (`make builder`). |
| UBSan signed overflow | decNumber++ `decIO.h` | Reading a decimal with a long exponent accumulated the exponent in an `int`, which overflowed. | Fixed in the in-tree copy: the exponent stops growing beyond any a decimal can have. |
| round-trip check | decNumber++ `decIO.h` | `0.00` read as `0`: a zero lost the exponent of its digits. | Fixed in the in-tree copy. |
| round-trip check | `TypeHelper.h` (`parseWithNanAndInfs`) | `-0` read as positive zero, for float32, float64 and the decimal types (txt and csv formats). | Fixed. |
| round-trip check | `String.cpp` (`makeRStringLiteral`) | Printing an rstring that is not UTF-8 wrote the bytes after the first of an invalid sequence twice. Whether a non-ASCII character printed as itself or as `\u` escapes depended on an uninitialized variable when `mbstowcs` could not decode it: always in a locale that is not UTF-8 (a PE without `LANG`), and for surrogates; the escapes changed the bytes. | Fixed: an invalid sequence is copied once, and a character that `mbstowcs` cannot decode is copied as it is. A UTF-8 locale prints valid characters as before. |
| round-trip check | float64 text | The few float64 values closest to the largest print, with 15 significant digits, as `1.79769313486232e+308`, which is beyond the largest and does not read back. | Documented: more digits would change the txt and csv output. The fuzzer accepts it. |
| UBSan reference binding to null | `FrontEnd/ParserContexts.cpp` | When the parser tested a syntactic predicate over a parenthesized expression (backtracking), or the expression in it did not parse, the context built a node from a null expression. | Fixed: no node then; the result stays the error node. Compiler only. |
| reparse check | `SubscriptionExpression.cpp` | As for filters, a real literal beyond the range of float64 read as infinity and printed as `inf`. | Fixed: `SPLRuntimeSubscriptionInvalidLiteral`. |
| assertion (internal compiler error) | `FrontEnd/FrontEndDriver.cpp` | After a syntax error, the parser's recovery can leave a tree without error nodes that is not a valid AST. `sc --print-source` printed it, and the printer failed an assertion (`infixExpr::lhs`, `astChild`, `AstVisitor::visit`): CDISP0719E after the syntax errors. Without the option, the compilation stops on the syntax errors. | Fixed: no source printing after a syntax error. Compiler only. |
