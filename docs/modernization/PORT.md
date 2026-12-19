# C++ port

What changed in the C++ code and in the code that `sc` generates, the
decisions behind it and how it was checked. The rule is to keep the behavior,
including every hash value a user can see.

## What changed

| Category | Change | Size |
|---|---|---|
| Language level | The C++ code and the applications that `sc` generates are compiled as C++11 (`-std=gnu++11`) instead of C++98. `--c++std=c++98` is accepted and ignored. | 7 files |
| `std::tr1` | `<tr1/...>`, `std::tr1::` and `tr1::` become the C++11 library throughout, including 16 code-generator templates and modules, so generated code uses `std::unordered_map`, `std::shared_ptr`, ... | 295 files |
| Hash values | `SPL::hash` (`SPL/Runtime/Type/Hash.h`) keeps the TR1 values; `SPL::map`/`SPL::set` keep the TR1 hash table. See [Hash values](#hash-values). | 25 files |
| C++11 errors | `make_pair` with explicit arguments (3), unqualified `isnan`/`isinf`, checkpointing of `const` shared pointers, an ambiguous `rstring` concatenation in a test. | 4 files |
| Lint | clang-tidy runs as C++11 (the targets asked for C++03). | 36 files |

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
lines): its output is byte-identical before and after the change. That
application is `tools/hashcheck`, with the Streams 6 output in
`tools/hashcheck/expected`; `tools/hashcheck/run.sh` compares against it, and
CI runs it.

What may change order: the other unordered containers now use the standard
library's tables. Partitioned windows (Aggregate, Join, Sort, ...) keep their
partitions in a `std::unordered_map`, and event-time windows their panes; when
several partitions are flushed at once (a final punctuation) or a watermark
closes several panes at once, they can be processed in another order than
with Streams 6. The same application shows it: two partitioned `Aggregate`s
flushed by one window marker print the same 80 lines, which the check compares
as a set. Neither order was documented, and no test depends on it.

## Decisions

- **Hash values preserved**, as above. Moving to `std::hash` (or a faster
  hash) is a separate, measured change: it changes user-visible values.
- **ABI**: the containers in the public headers are `std::` ones, so the
  mangled names of public functions change. Applications and toolkits with C++
  code must be rebuilt.
- **Source compatibility for toolkits**: C++ in toolkits must compile as
  C++11. `std::tr1::hash<SPL type>` is gone: use `std::hash` for the SPL
  types, and `SPL::hash` where the Streams 6 value of a `float64`, `float32`
  or `std::string` hash matters.
- **Checkpoints of windows of shared pointers**: the checkpoint `operator<<`
  for shared pointers took a non-const reference, so an element of a `const`
  container did not match it and, converting implicitly to a boolean, was
  written as a `bool`. It now takes a const reference and writes the object.

## Verification

In the builder image, from an empty `build/`:

```bash
rm -rf build
make platform
make runtime BUILD_TYPE=Release     # includes spl-make-toolkit and spl-make-doc
make platform-test
make runtime-test BUILD_TYPE=Release
make shell CMD='STREAMS_INSTALL=$(tools/build-info --installdir) tools/hashcheck/run.sh'
```

| Check | Before | After |
|---|---|---|
| `make platform` + `make runtime BUILD_TYPE=Release` | builds | builds, 0 compiler warnings with `-Werror` |
| `make platform-test` (Maven surefire) | 128 run, 0 failed, 2 skipped | 128 run, 0 failed, 2 skipped |
| `make runtime-test` (CTest) | 42/42 | 42/42 |
| Hash check application (values, `map`/`set` order, parallel channels) | same as Streams 6 | same as Streams 6 |
