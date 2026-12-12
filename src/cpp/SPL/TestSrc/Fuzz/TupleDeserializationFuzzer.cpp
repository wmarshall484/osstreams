/*
 * Copyright 2021 IBM Corporation
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

// Fuzz target: tuple and collection deserialization.
//
// The tuple class below mirrors what the SPL compiler generates for a tuple
// type (template/tuple_h.cgt, template/tuple_cpp.cgt): an attribute per
// member, and (de)serialization that visits the attributes in order. Its
// attributes cover the primitive, string, collection, bounded and optional
// types.
//
// The first input byte selects how the rest is read; the modes are the ways
// the standard toolkit reads untrusted bytes, from files (FileSource) and
// sockets (TCPSource):
//   0 (and any other value): format bin, a StreamByteBuffer over the bytes
//      (adapter/Common/GenerateBinRead.cgt)
//   1: format txt, the tuple literal syntax "{a=1,b=...}"
//      (GenerateTxtRead.cgt, SPL::deserializeWithNanAndInfs)
//   2: format csv, one attribute after the other (GenerateCsvRead.cgt,
//      SPL::readCSV)
//
// Contract: any input either produces a tuple or fails with an exception
// derived from SPL::SPLRuntimeException or from std::exception, or a failed
// stream state; never a memory error or undefined behaviour.
//
// A tuple that was read is then put through the trusted paths, which do not
// check bounds by design (NativeByteBuffer and NetworkByteBuffer carry tuples
// between PEs): it is serialized into each buffer kind and read back, and
// must hold the same values; its text form must read back as the same
// values. Raw input is never fed to the trusted readers; see
// docs/modernization/FUZZING.md for that contract.

#include <SPL/Runtime/Common/RuntimeException.h>
#include <SPL/Runtime/Serialization/NativeByteBuffer.h>
#include <SPL/Runtime/Serialization/NetworkByteBuffer.h>
#include <SPL/Runtime/Serialization/StreamByteBuffer.h>
#include <SPL/Runtime/Type/SPLType.h>
// IOHelper.h defines static helpers for the generated operators, not all of
// which this file uses.
#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wunused-function"
#include <SPL/Toolkit/IOHelper.h>
#pragma GCC diagnostic pop

#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <new>
#include <sstream>
#include <string>
#include <utility>
#include <vector>

using namespace SPL;

// Lengths in the input claim up to 2^32 elements (2^64 bytes for a blob), and
// the readers allocate that much before reading it (vector::reserve, new[]).
// In a PE, an allocation that cannot be made throws std::bad_alloc, which the
// source operators catch; under ASan, operator new aborts instead. Here, as in
// a PE that cannot back them, allocations beyond 1 GiB throw (FUZZING.md,
// Contracts). Memory actually used is limited by libFuzzer's -rss_limit_mb.
// (libFuzzer allocates with the nothrow forms: replace those too, so that
// every allocation is paired with the delete below. They are not inlined:
// gcc would see malloc and free paired with new and delete in the callers.)
namespace {
const size_t maxAllocation = size_t(1) << 30;
}

#define FUZZ_ALLOCATION __attribute__((noinline))

FUZZ_ALLOCATION void* operator new(size_t n, const std::nothrow_t&) noexcept
{
    return n <= maxAllocation ? std::malloc(n != 0 ? n : 1) : NULL;
}

FUZZ_ALLOCATION void* operator new[](size_t n, const std::nothrow_t&) noexcept
{
    return operator new(n, std::nothrow);
}

FUZZ_ALLOCATION void* operator new(size_t n)
{
    void* p = operator new(n, std::nothrow);
    if (p == NULL) {
        throw std::bad_alloc();
    }
    return p;
}

FUZZ_ALLOCATION void* operator new[](size_t n)
{
    return operator new(n);
}

FUZZ_ALLOCATION void operator delete(void* p, const std::nothrow_t&) noexcept
{
    std::free(p);
}

FUZZ_ALLOCATION void operator delete[](void* p, const std::nothrow_t&) noexcept
{
    std::free(p);
}

FUZZ_ALLOCATION void operator delete(void* p) noexcept
{
    std::free(p);
}

FUZZ_ALLOCATION void operator delete[](void* p) noexcept
{
    std::free(p);
}

FUZZ_ALLOCATION void operator delete(void* p, size_t) noexcept
{
    std::free(p);
}

FUZZ_ALLOCATION void operator delete[](void* p, size_t) noexcept
{
    std::free(p);
}

namespace {

typedef SPL::list<SPL::list<SPL::uint8> > ListOfListT;
typedef SPL::map<SPL::rstring, SPL::int64> MapT;
typedef SPL::bmap<SPL::int32, SPL::float32, 2> BMapT;
typedef SPL::blist<SPL::int64, 3> BListT;
typedef SPL::bset<SPL::rstring, 2> BSetT;
typedef SPL::list<SPL::optional<SPL::rstring> > ListOfOptionalT;

// X(type, name): the attributes, in order.
#define FUZZ_TUPLE_ATTRIBUTES(X)                                                                   \
    X(SPL::int8, i8)                                                                               \
    X(SPL::int32, i32)                                                                             \
    X(SPL::uint64, u64)                                                                            \
    X(SPL::float32, f32)                                                                           \
    X(SPL::float64, f64)                                                                           \
    X(SPL::boolean, b)                                                                             \
    X(SPL::rstring, s)                                                                             \
    X(SPL::ustring, us)                                                                            \
    X(SPL::blob, bl)                                                                               \
    X(SPL::timestamp, ts)                                                                          \
    X(SPL::decimal64, d64)                                                                         \
    X(SPL::complex64, c64)                                                                         \
    X(SPL::list<SPL::int32>, li)                                                                   \
    X(SPL::list<SPL::rstring>, lr)                                                                 \
    X(SPL::list<SPL::float64>, lf)                                                                 \
    X(SPL::list<SPL::boolean>, lb)                                                                 \
    X(ListOfListT, ll)                                                                             \
    X(MapT, m)                                                                                     \
    X(SPL::set<SPL::int32>, st)                                                                    \
    X(SPL::bstring<5>, bs)                                                                         \
    X(BListT, bli)                                                                                 \
    X(BMapT, bm)                                                                                   \
    X(BSetT, bst)                                                                                  \
    X(SPL::optional<SPL::int32>, oi)                                                               \
    X(ListOfOptionalT, lo)

class FuzzTuple
{
  public:
#define DECLARE(T, n) T n##_;
    FUZZ_TUPLE_ATTRIBUTES(DECLARE)
#undef DECLARE

    void serialize(VirtualByteBuffer& buf) const
    {
#define OUT(T, n) buf << n##_;
        FUZZ_TUPLE_ATTRIBUTES(OUT)
#undef OUT
    }

    void deserialize(VirtualByteBuffer& buf)
    {
#define IN(T, n) buf >> n##_;
        FUZZ_TUPLE_ATTRIBUTES(IN)
#undef IN
    }

    template<class BufferType>
    void serialize(ByteBuffer<BufferType>& buf) const
    {
#define OUT(T, n) buf << n##_;
        FUZZ_TUPLE_ATTRIBUTES(OUT)
#undef OUT
    }

    template<class BufferType>
    void deserialize(ByteBuffer<BufferType>& buf)
    {
#define IN(T, n) buf >> n##_;
        FUZZ_TUPLE_ATTRIBUTES(IN)
#undef IN
    }

    void serializeWithPrecision(std::ostream& ostr) const
    {
        bool first = true;
        ostr << '{';
#define OUT(T, n)                                                                                  \
    if (!first) {                                                                                  \
        ostr << ',';                                                                               \
    }                                                                                              \
    first = false;                                                                                 \
    SPL::serializeWithPrecision(ostr << #n "=", n##_);
        FUZZ_TUPLE_ATTRIBUTES(OUT)
#undef OUT
        ostr << '}';
    }

    // As tuple_cpp.cgt's deserializeWithNanAndInfs.
    void deserializeWithNanAndInfs(std::istream& istr, bool withSuffix = false)
    {
        std::string s;
        char c;
        bool first = true;

        istr >> c;
        if (!istr) {
            return;
        }
        if (c != '{') {
            istr.setstate(std::ios_base::failbit);
            return;
        }
#define IN(T, n)                                                                                   \
    if (!first) {                                                                                  \
        if (c != ',') {                                                                            \
            istr.setstate(std::ios_base::failbit);                                                 \
            return;                                                                                \
        }                                                                                          \
    }                                                                                              \
    first = false;                                                                                 \
    if (!readAttributeIdentifier(istr, s)) {                                                       \
        return;                                                                                    \
    }                                                                                              \
    if (s != #n) {                                                                                 \
        istr.setstate(std::ios_base::failbit);                                                     \
        return;                                                                                    \
    }                                                                                              \
    istr >> c;                                                                                     \
    if (!istr) {                                                                                   \
        return;                                                                                    \
    }                                                                                              \
    if (c != '=') {                                                                                \
        istr.setstate(std::ios_base::failbit);                                                     \
        return;                                                                                    \
    }                                                                                              \
    SPL::deserializeWithNanAndInfs(istr, n##_, withSuffix);                                        \
    if (!istr) {                                                                                   \
        return;                                                                                    \
    }                                                                                              \
    istr >> c;                                                                                     \
    if (!istr) {                                                                                   \
        return;                                                                                    \
    }
        FUZZ_TUPLE_ATTRIBUTES(IN)
#undef IN
        if (c != '}') {
            istr.setstate(std::ios_base::failbit);
            return;
        }
    }

    // As GenerateCsvRead.cgt, with separator ',' and parsing "strict".
    void readCSV(std::istream& fs)
    {
        unsigned char sep;
        bool first = true;
#define IN(T, n)                                                                                   \
    if (!first) {                                                                                  \
        fs >> SPL::skipSpaceTabs;                                                                  \
        sep = fs.peek();                                                                           \
        if (sep != ',') {                                                                          \
            fs.setstate(std::ios_base::failbit);                                                   \
            return;                                                                                \
        }                                                                                          \
        fs >> sep;                                                                                 \
    }                                                                                              \
    first = false;                                                                                 \
    SPL::readCSV<T, ','>(fs, n##_);                                                                \
    if (!fs) {                                                                                     \
        return;                                                                                    \
    }
        FUZZ_TUPLE_ATTRIBUTES(IN)
#undef IN
    }
};

inline VirtualByteBuffer& operator>>(VirtualByteBuffer& buf, FuzzTuple& t)
{
    t.deserialize(buf);
    return buf;
}

void fail(const char* what, const std::string& detail)
{
    std::fprintf(stderr, "tuple deserialization fuzzer: %s\n  detail: %s\n", what, detail.c_str());
    std::abort();
}

std::string textOf(const FuzzTuple& t)
{
    std::ostringstream os;
    os.imbue(std::locale::classic());
    t.serializeWithPrecision(os);
    return os.str();
}

// A copy of the bounded map or set built by inserting its elements in the
// order it holds them; and those elements in text form, sorted.
template<class C>
C inserted(const C& c)
{
    C r;
    for (typename C::const_iterator it = c.begin(); it != c.end(); ++it) {
        r.insert(*it);
    }
    return r;
}

template<class T>
std::string elementText(const T& x)
{
    std::ostringstream os;
    os.imbue(std::locale::classic());
    SPL::serializeWithPrecision(os, x);
    return os.str();
}

template<class K, class V>
std::string elementText(const std::pair<K, V>& x)
{
    return elementText(x.first) + ":" + elementText(x.second);
}

template<class C>
std::vector<std::string> elementsOf(const C& c)
{
    std::vector<std::string> r;
    for (typename C::const_iterator it = c.begin(); it != c.end(); ++it) {
        r.push_back(elementText(*it));
    }
    std::sort(r.begin(), r.end());
    return r;
}

// Whether two tuples hold the same values. A map or set iterates, prints
// and serializes its elements in an order that depends on its insertion
// history: compare their elements.
bool sameTuple(const FuzzTuple& x, const FuzzTuple& y)
{
    if (elementsOf(x.m_) != elementsOf(y.m_) || elementsOf(x.st_) != elementsOf(y.st_)) {
        return false;
    }
    FuzzTuple a(x), b(y);
    a.m_ = b.m_ = MapT();
    a.st_ = b.st_ = SPL::set<SPL::int32>();
    return textOf(a) == textOf(b);
}

// serialize -> deserialize through one trusted buffer kind.
template<class BufferType>
void checkByteBufferRoundTrip(const FuzzTuple& t, const char* name)
{
    BufferType out;
    t.serialize(out);

    BufferType in(out.getPtr(), out.getSerializedDataSize());
    FuzzTuple copy;
    copy.deserialize(in);
    if (in.getNRemainingBytes() != 0) {
        fail("bytes left over after reading back", name);
    }
    if (!sameTuple(copy, t)) {
        fail("serialized tuple reads back differently",
             std::string(name) + "\n  tuple: " + textOf(t) + "\n  read back: " + textOf(copy));
    }
}

void checkStreamRoundTrip(const FuzzTuple& t)
{
    std::stringstream first;
    StreamByteBuffer out(first);
    t.serialize(out);

    std::stringstream in(first.str());
    StreamByteBuffer inbuf(in);
    FuzzTuple copy;
    copy.deserialize(inbuf);

    if (!sameTuple(copy, t)) {
        fail("serialized tuple reads back differently",
             "StreamByteBuffer\n  tuple: " + textOf(t) + "\n  read back: " + textOf(copy));
    }
}

// The tuple that the text reads as; false if the text cannot be read for a
// documented reason, fails for any other.
bool readBack(const std::string& text, FuzzTuple& copy)
{
    std::istringstream in(text);
    in.imbue(std::locale::classic());
    copy.deserializeWithNanAndInfs(in);
    if (!in) {
        // The few float64 values closest to the largest print, with 15
        // significant digits, as 1.79769313486232e+308, which is beyond the
        // largest and does not read (FUZZING.md, Findings).
        if (text.find("1.79769313486232e+308") != std::string::npos) {
            return false;
        }
        fail("printed tuple cannot be read back", text);
    }
    return true;
}

void checkTextRoundTrip(const FuzzTuple& t)
{
    std::string text = textOf(t);
    FuzzTuple copy;
    if (!readBack(text, copy)) {
        return;
    }

    // A bounded map or set prints its elements in slot order, and the slot
    // of an element depends on the order of insertion when hashes collide;
    // read from bytes, its elements may be in any slot, and a key may be
    // there twice (FUZZING.md, Findings). Compare their elements, with the
    // original's inserted as reading the text inserts them.
    if (elementsOf(copy.bm_) != elementsOf(inserted(t.bm_)) ||
        elementsOf(copy.bst_) != elementsOf(inserted(t.bst_))) {
        fail("printed tuple reads back with other elements",
             text + "\n  read back: " + textOf(copy));
    }
    FuzzTuple a(t);
    a.bm_ = BMapT();
    a.bst_ = BSetT();
    copy.bm_ = BMapT();
    copy.bst_ = BSetT();
    if (!sameTuple(copy, a)) {
        fail("printed tuple reads back differently", text + "\n  read back: " + textOf(copy));
    }
}

void checkTrustedPaths(const FuzzTuple& t)
{
    checkByteBufferRoundTrip<NativeByteBuffer>(t, "NativeByteBuffer");
    checkByteBufferRoundTrip<NetworkByteBuffer>(t, "NetworkByteBuffer");
    checkStreamRoundTrip(t);
    checkTextRoundTrip(t);
}

// Set TUPLE_FUZZER_VERBOSE to see what became of each input.
const bool verbose = std::getenv("TUPLE_FUZZER_VERBOSE") != NULL;

int rejected(const char* why)
{
    if (verbose) {
        std::fprintf(stderr, "  rejected: %s\n", why);
    }
    return 0;
}

} // namespace

extern "C" int LLVMFuzzerTestOneInput(const uint8_t* data, size_t size)
{
    if (size == 0) {
        return 0;
    }
    const unsigned mode = data[0];
    std::string payload(reinterpret_cast<const char*>(data) + 1, size - 1);

    FuzzTuple t;
    try {
        if (mode == 1) {
            std::istringstream in(payload);
            in.imbue(std::locale::classic());
            t.deserializeWithNanAndInfs(in);
            if (!in) {
                return rejected("txt: stream failed");
            }
        } else if (mode == 2) {
            std::istringstream in(payload);
            in.imbue(std::locale::classic());
            t.readCSV(in);
            if (!in) {
                return rejected("csv: stream failed");
            }
        } else {
            std::stringstream in(payload);
            StreamByteBuffer buf(in);
            buf >> t;
        }
    } catch (const SPLRuntimeException& e) {
        return rejected(e.what());
    } catch (const std::exception& e) {
        return rejected(e.what());
    }

    if (verbose) {
        std::fprintf(stderr, "  read: %s\n", textOf(t).c_str());
    }
    checkTrustedPaths(t);
    return 0;
}
