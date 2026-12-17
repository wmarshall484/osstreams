# C++ API changes for toolkit and operator authors

This release is a new major version. C++ code in toolkits (primitive
operators, native functions, code in `impl/`) that includes the runtime
headers (`$STREAMS_INSTALL/include`, `$STREAMS_INSTALL/system/impl/include`)
may need the changes below. Toolkits must be recompiled anyway: the toolchain
is gcc 13 with C++17 (see [PORT.md](PORT.md)), and the mangled names of many
functions changed.

## `std::auto_ptr` is replaced by `std::unique_ptr`

C++17 removed `std::auto_ptr`. The runtime, the compiler, the code that `sc`
generates and the standard toolkit now use `std::unique_ptr` everywhere, and
the runtime headers no longer name `std::auto_ptr`.

### Functions

| Header | Before | After |
|---|---|---|
| `SPL/Runtime/Operator/Port/OperatorPort.h` | `virtual std::auto_ptr<Tuple> createTuple() const` | `virtual std::unique_ptr<Tuple> createTuple() const` |

`createTuple()` is what `getInputPortAt(i).createTuple()` and
`getOutputPortAt(i).createTuple()` call. Code that keeps the result in a
`std::unique_ptr` or in `auto` compiles unchanged:

```cpp
// Before
std::auto_ptr<SPL::Tuple> t = getOutputPortAt(0).createTuple();
std::auto_ptr<SPL::Tuple> t2(getOutputPortAt(0).createTuple());

// After (both work)
std::unique_ptr<SPL::Tuple> t = getOutputPortAt(0).createTuple();
auto t2 = getOutputPortAt(0).createTuple();
```

Code that passes the result on to a function taking a raw pointer is
unchanged (`f(port.createTuple().release())`).

### Classes

| Header | Change | Effect on your code |
|---|---|---|
| `SPL/Runtime/Utility/FormattableMessage.h` | The message implementation is held in a `std::unique_ptr`; `FormattableMessage` now declares a copy assignment operator. | Assigning a `FormattableMessage` (or one of `FormattableMessage0` ... `FormattableMessageN`) copies the message. Before, the implicitly generated assignment took the message implementation away from the right-hand side (it was left empty, and using it crashed). |
| `SPL/Runtime/Window/SlidingWindow.h`, `TumblingWindow.h`, `TimeIntervalWindow.h`, `TimeIntervalWindowPane.h`, `WindowCommon.h` (`BaseWindow`) | Private members hold their implementation and policies in `std::unique_ptr`. | None for correct code. The windows cannot be copied any more (a copy used to steal the implementation of the original). |
| `SPL/Runtime/Type/Map.h`, `Set.h`, `BMap.h`, `BSet.h` | The private static iterator manager is a `std::unique_ptr`. | None (layout of a static member only). |
| `SPL/Runtime/Operator/EventTime/EventTimeContext.h` | Private implementation pointer is a `std::unique_ptr`. | None. |
| Installed implementation headers (`Runtime/Window/*Impl.h`, `Runtime/ProcessingElement/PE.h`, `StandaloneApplication.h`, `Runtime/Utility/MessageFormatter.h`) | Private members are `std::unique_ptr`. | None. |

### Standard toolkit operators

The code generator templates (`.cgt`) of `FileSource`, `FileSink`,
`TCPSource`, `TCPSink`, `Parse`, `Compress`, `Decompress`, `Aggregate` and
`spl.compat::V1TCPSink`, and the secure-connection code shared by the TCP
adapters, use `std::unique_ptr`. The generated operators behave as before.
With `format: block`, the source operators (`FileSource`, `TCPSource`,
`UDPSource`, `Parse`, `V1TCPSource`) now free their read buffer with
`delete[]` if reading it fails with an exception (it was allocated with
`new[]` and freed with `delete`).

If your toolkit copied one of these templates, apply the recipe below to the
copy.

## Deprecated declarations

`sc` used to compile generated code and toolkit operators with
`-Wno-deprecated-declarations` (added with the C++17 port because of
`std::auto_ptr`). It no longer does, and the runtime headers no longer use
deprecated declarations:

| Header | Before | After |
|---|---|---|
| `SPL/Runtime/Type/MappedOperators.h` | `SPL::_and`, `_or`, `lshift`, `rshift`, `_xor` derive from `std::binary_function<T, T, T>` | no base class; the same `first_argument_type`, `second_argument_type` and `result_type` typedefs |
| `SPL/Runtime/Function/CollectionFunctions.h` | `ListIndexSorter`, `BListIndexSorter` derive from `std::binary_function` | no base class; the same typedefs |
| `SPL/Runtime/Utility/WatermarkPunctPayload.h`, `SPL/Runtime/Common/BlockingQueue.h` (`system/impl/include`) | `std::hash<StreamIdType>` and `unary_handler` derive from `std::unary_function` | no base class; the same typedefs |
| `SPL/Runtime/Utility/BackoffSpinner.h` | calls `pthread_yield()` | calls `sched_yield()` (what glibc's `pthread_yield()` does) |

Code that names these typedefs compiles unchanged. Code that converts one of
these objects to a `std::binary_function` or `std::unary_function` (nothing
should) no longer compiles.

The SSL code that `TCPSource` and `TCPSink` generate no longer falls back to
`RAND_pseudo_bytes()` (deprecated since OpenSSL 1.1) when `RAND_bytes()`
fails: since OpenSSL 1.1 both use the same generator.

Your own toolkit code may now get deprecation warnings (not errors) from gcc
13, typically for `std::binary_function`, `std::bind1st`/`bind2nd`,
`std::random_shuffle`, Boost.Filesystem v2 names (`leaf()`, `branch_path()`,
...) or OpenSSL 1.x functions. To hide them, as before, pass
`--cxx-flags=-Wno-deprecated-declarations` to `sc`.

## Boost smart pointers and atomics are replaced by `std`

The runtime, the compiler and the standard toolkit use `std::shared_ptr`,
`std::make_shared`, `std::unique_ptr` (for `boost::scoped_ptr` and, as
`std::unique_ptr<T[]>`, for `boost::scoped_array`), `std::atomic` with the
same memory orders, and lambdas instead of `boost::bind`. Where Boost
initialized an atomic that the code did not initialize, the `std::atomic`
is initialized to zero explicitly. The size and alignment of the objects are
unchanged.

What toolkit code can see:

| Header | Change | Effect on your code |
|---|---|---|
| `SPL/Runtime/Operator/State/CheckpointContext.h` | The private implementation pointer is a `std::unique_ptr`; the header includes `<memory>` instead of `<boost/scoped_ptr.hpp>`. | None, unless your code used `boost::scoped_ptr` without including `<boost/scoped_ptr.hpp>` itself. |
| `SPL/Runtime/Window/DeltaWindowPolicy.h` | New `WTDereferencer<std::shared_ptr<P> >` next to the `boost::shared_ptr` one. | Delta windows can hold `std::shared_ptr` tuples, as the other windows already could. |
| `SPL/Runtime/Window/WindowImpl.h`, `SPL/Runtime/Utility/JNIUtils.h` (`system/impl/include`) | Private `boost::atomic<bool>` members are `std::atomic<bool>`; the headers include `<atomic>` instead of `<boost/atomic/atomic.hpp>`. | None, unless your code used `boost::atomic` without including it itself. |
| Generated code of `Sort`, `Join` and `ThreadedSplit` | `Sort` with a time-interval window keeps its tuples in `std::shared_ptr` (like `Aggregate`), and includes `<memory>` instead of `<boost/shared_ptr.hpp>`; `ThreadedSplit` includes `<atomic>` instead of `<boost/atomic/atomic.hpp>`; `Join` no longer contains a disabled `std::hash<boost::shared_ptr<T> >`. | None for the operators. Code that used these Boost headers through the generated code must include them itself. |

The windows (`WindowImpl.h`) and the checkpoint operators
(`CheckpointHelpers.h`) keep their `boost::shared_ptr` support next to the
`std::shared_ptr` one, so toolkits that use `boost::shared_ptr` tuples in
windows or checkpoints compile unchanged.

These stay on Boost, because `std` has no equivalent in C++17 or the Boost
version has semantics that `std` lacks:

- `SPL/Runtime/Common/BlockingQueue.h` (`system/impl/include`): its
  `boost::mutex` and `boost::condition_variable` make `get()` a
  Boost.Thread interruption point that throws `boost::thread_interrupted`.
- `boost::thread_specific_ptr` in the scheduled-port queue: thread-local
  storage per object, deleted at thread exit (`thread_local` is per variable).
- `boost::barrier` in the tests (`std::barrier` is C++20).
- Boost libraries outside this migration: Asio, Filesystem, IOStreams,
  Lockfree, Spirit, Property Tree, Regex, Program Options, Multiprecision,
  Format, Tuple/MPL (`TMPTuple.h`), `lexical_cast`, `noncopyable`.

## Move operations, tuple constructors and facade tuple layout

To cut heap allocations per tuple ([BENCHMARKS.md](BENCHMARKS.md#result-fewer-heap-allocations-per-tuple)),
`rstring` and `list` can be moved, the generated tuple classes move string and
list arguments into the tuple, and facade tuples keep their data in the tuple
object. All of it is source compatible: existing operator and native-function
code compiles unchanged and does what it did.

### Runtime headers: additions

| Header | Added | Effect on your code |
|---|---|---|
| `SPL/Runtime/Type/String.h` | `rstring(rstring &&) noexcept`, `rstring(std::string &&) noexcept`, `const rstring & operator=(rstring &&) noexcept` | A temporary `rstring` (the result of `+`, of a function returning `rstring`) or `std::string` is moved into the `rstring` instead of copied. |
| `SPL/Runtime/Type/List.h` | `list(list<T> &&) noexcept`, `list(std::vector<T> &&) noexcept`, `operator=(list<T> &&)`, `operator=(std::vector<T> &&)` (both `noexcept`) | The same for `list`; a `std::vector` of `list`s moves its elements when it grows. |

The only change in behavior: an `rstring` or `list` named in `std::move(x)`
is now moved from and left empty; before, it was copied and kept its value.
Code that reads a variable after `std::move`-ing it relied on that copy (with
`std::string` and `std::vector`, which these classes extend, it was already
moved). No other class in the runtime headers changed, and the installed
window implementation header `Runtime/Window/StarCountSlidingWindowImpl.h`
changed only inside a function (`try_emplace` instead of `insert`).

### Generated tuple classes

| Tuple class | Change | Effect on your code |
|---|---|---|
| Typed tuples (`tuple_h.cgt`, the default) | The constructor that takes every attribute takes `rstring` and `list<T>` attributes by value and moves them into the tuple; the others by `const &` as before. | None: any argument that converted to the attribute type still does. A temporary is moved instead of copied; an lvalue is copied once, as before. |
| Facade tuples (`facade_tuple_h.cgt`, `sc -k`) | The data (a type byte and the attributes, as before) is a 16-byte aligned array member of the tuple object, no longer allocated with `new[]`, unless it is larger than 1024 bytes. The default constructor zeroes it. | `sizeof` of the class grows by the data size (rounded to 16) and its alignment is 16; the default constructor's attribute values are zero instead of indeterminate. The layout of the data itself, which `getDataPtr()`, `getSerializedDataPtr()` and `adopt()` expose, is unchanged. |

### Binary compatibility

- **Runtime headers:** no class changed its size, layout or virtual
  functions; the new members are inline. Toolkit libraries built for this
  release before the change (native functions in `impl/lib`) work with code
  built after it, and need not be rebuilt for it. Libraries built for Streams
  6 must be rebuilt anyway (gcc 13, C++17, see the top of this file).
- **Generated tuple classes:** their layout (facade tuples) and the
  signature of the attribute constructor (typed tuples) changed. They are
  generated into every application and compiled with it, and the runtime
  only sees them as `SPL::Tuple`; no library outside the application links
  against them. Applications compiled with an older `sc` run unchanged (they
  keep their own tuple code); they get the gain when they are compiled again.

### Serialization

Tuples reach the network, checkpoints and the Java and Python operators only
through their serialization functions or through the facade data pointer,
never as the bytes of the object:

- network: `serialize(NativeByteBuffer &)` (facade: the data after the type
  byte, unchanged), `deserialize`, and on receipt `adopt()` of the received
  bytes; threaded and scheduled ports copy tuples with `assign` or the copy
  constructor;
- checkpoints (operator state, windows, `IncrDeque`): the `ByteBuffer`
  operators `<<` and `>>`, which call `serialize`/`deserialize` attribute by
  attribute;
- Java operators (JNI): `getSerializedDataPtr()` of facade tuples, otherwise
  `serialize`;
- Python operators (`contrib/streamsx.topology`): attribute accessors.

No code in the runtime, the standard toolkit templates, the Java operator
bridge or the Python toolkit copies a tuple object with `memcpy`, takes
`sizeof` of a generated tuple class, or constructs one in raw storage
(placement `new`): tuples are created with `new` or held in standard
containers, which honor the 16-byte alignment without aligned `new`.

## Migration recipe (`std::auto_ptr`)

1. Replace the name: `std::auto_ptr` to `std::unique_ptr` (and a bare
   `auto_ptr` after `using namespace std;`):

   ```sh
   grep -rlw auto_ptr <dirs> | xargs perl -pi -e 's/\bauto_ptr\b/unique_ptr/g'
   ```

2. Compile. Every error `use of deleted function
   'std::unique_ptr<...>::unique_ptr(const std::unique_ptr<...>&)'` or
   `... operator=(const std::unique_ptr<...>&)` is a place where the
   `auto_ptr` was copied and so transferred ownership. Make the transfer
   explicit with `std::move`; the source is empty afterwards, exactly as
   before:

   ```cpp
   // Before
   std::auto_ptr<Item> item(new Item);
   list.push_back(item);        // list takes ownership, item becomes NULL
   current_ = next_;            // current_ takes next_'s object, next_ becomes NULL

   // After
   std::unique_ptr<Item> item(new Item);
   list.push_back(std::move(item));
   current_ = std::move(next_);
   ```

   Returning a local `unique_ptr` by value needs no `std::move`. A function
   that took an `auto_ptr` by value takes a `unique_ptr` by value; callers
   pass `std::move(p)` or a temporary.

3. `std::unique_ptr<T> p(NULL)` and `p(0)` are ambiguous: write
   `std::unique_ptr<T> p;` (or `p(nullptr)`). `p.reset(NULL)` is fine.

4. Arrays: `std::auto_ptr<char> p(new char[n])` freed the array with
   `delete` (undefined behavior); use `std::unique_ptr<char[]>`, whose
   `get()`, `release()` and `operator[]` work as expected.

5. Incomplete types: `std::unique_ptr<Impl>` needs `Impl` to be complete where
   the owner is destroyed. With a forward-declared `Impl` ("pimpl"), declare
   the owner's destructor (and constructors) in the header and define them in
   the `.cpp` file, where `Impl` is complete. (`auto_ptr` compiled, but deleted
   the incomplete object without running its destructor.)

6. `p.reset(q)` where `q == p.get()` was a no-op for `auto_ptr`; `unique_ptr`
   deletes the object and keeps a dangling pointer. Do not reset a pointer to
   the object it already owns.

7. Classes with `std::auto_ptr` members had a compiler-generated copy
   constructor and assignment that moved the object out of the source (and
   took a non-`const` reference). With `std::unique_ptr` members they are
   deleted: copying such a class no longer compiles. Define the copy
   operations you need (a deep copy, as `FormattableMessage` does), or move.

Code that has to build with both this release and Streams 6 (gcc 4.8,
C++98) cannot use `std::unique_ptr` there; use a macro or a typedef that
selects the smart pointer by `__cplusplus`.
