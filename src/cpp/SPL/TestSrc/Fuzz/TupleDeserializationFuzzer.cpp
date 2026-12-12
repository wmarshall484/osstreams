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
// between PEs): it is serialized into each buffer kind, read back,
// serialized again, and the bytes must be the same; its text form must be
// readable and print the same. Raw input is never fed to the trusted
// readers; see docs/modernization/FUZZING.md for that contract.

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

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <sstream>
#include <string>

using namespace SPL;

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

std::string bytesOf(const unsigned char* p, uint64_t n)
{
    return std::string(reinterpret_cast<const char*>(p), n);
}

std::string textOf(const FuzzTuple& t)
{
    std::ostringstream os;
    os.imbue(std::locale::classic());
    t.serializeWithPrecision(os);
    return os.str();
}

// serialize -> deserialize -> serialize through one trusted buffer kind.
template<class BufferType>
void checkByteBufferRoundTrip(const FuzzTuple& t, const char* name)
{
    BufferType out;
    t.serialize(out);
    std::string first = bytesOf(out.getPtr(), out.getSerializedDataSize());

    BufferType in(out.getPtr(), out.getSerializedDataSize());
    FuzzTuple copy;
    copy.deserialize(in);
    if (in.getNRemainingBytes() != 0) {
        fail("bytes left over after reading back", name);
    }

    BufferType again;
    copy.serialize(again);
    if (bytesOf(again.getPtr(), again.getSerializedDataSize()) != first) {
        fail("serialization differs after a round trip", name);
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

    std::stringstream second;
    StreamByteBuffer again(second);
    copy.serialize(again);
    if (second.str() != first.str()) {
        fail("serialization differs after a round trip", "StreamByteBuffer");
    }
}

void checkTextRoundTrip(const FuzzTuple& t)
{
    std::string text = textOf(t);
    std::istringstream in(text);
    in.imbue(std::locale::classic());
    FuzzTuple copy;
    copy.deserializeWithNanAndInfs(in);
    if (!in) {
        fail("printed tuple cannot be read back", text);
    }
    if (textOf(copy) != text) {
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
