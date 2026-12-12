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
