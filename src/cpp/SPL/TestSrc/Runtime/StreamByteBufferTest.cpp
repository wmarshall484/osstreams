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

// StreamByteBuffer reads untrusted bytes (FileSource and TCPSource, format
// bin): reading must give the value written, or an exception.

#include <SPL/Runtime/Common/RuntimeException.h>
#include <SPL/Runtime/Serialization/StreamByteBuffer.h>
#include <SPL/Runtime/Type/String.h>
#include <UTILS/DistilleryApplication.h>
#include <UTILS/DistilleryException.h>

#include <cassert>
#include <cstdlib>
#include <cstring>
#include <iostream>
#include <sstream>
#include <string>

using namespace std;
UTILS_NAMESPACE_USE
using namespace SPL;

class StreamByteBufferTest : public DistilleryApplication
{
    // getNTStr() of the bytes, which must fail.
    static void expectNTStrFailure(const string& bytes)
    {
        stringstream ss(bytes);
        StreamByteBuffer buf(ss);
        char small[4];
        try {
            char* s = buf.getNTStr(small, sizeof(small));
            cerr << "getNTStr read '" << string(s, strnlen(s, 64))
                 << "' from an unterminated string" << endl;
            assert(false);
        } catch (SPLRuntimeSerializationException& e) {
        }
    }

  public:
    virtual int run(const arg_vector_t& args)
    {
        // Null-terminated strings, shorter and longer than the caller's buffer
        // and than the first buffer getNTStr allocates.
        const string longString(3000, 'x');
        const char* strs[] = { "", "a b\tc", "0123456789", longString.c_str() };
        for (size_t i = 0; i < sizeof(strs) / sizeof(strs[0]); ++i) {
            stringstream ss;
            StreamByteBuffer out(ss);
            out.addNTStr(strs[i]);
            out.addNTStr("next");

            StreamByteBuffer in(ss);
            char small[4];
            char* s = in.getNTStr(small, sizeof(small));
            assert(strcmp(s, strs[i]) == 0);
            if (s != small) {
                free(s);
            }
            s = in.getNTStr(NULL, 0);
            assert(strcmp(s, "next") == 0);
            free(s);
        }
        expectNTStrFailure("");
        expectNTStrFailure("abc");
        expectNTStrFailure(longString);

        // Booleans: any non-zero byte is true.
        {
            stringstream ss(string("\x00\x01\x02\xff", 4));
            StreamByteBuffer in(ss);
            assert(in.getBool() == false);
            assert(in.getBool() == true);
            assert(in.getBool() == true);
            assert(in.getBool() == true);
            try {
                in.getBool();
                assert(false);
            } catch (SPLRuntimeSerializationException& e) {
            }
        }

        // Length-prefixed strings, shorter and longer than the chunk the reader
        // grows them by.
        const string strings[] = { "", "abc", string(200000, 'y') };
        for (size_t i = 0; i < sizeof(strings) / sizeof(strings[0]); ++i) {
            stringstream ss;
            StreamByteBuffer out(ss);
            out.addSTLString(strings[i]);
            out.addSPLString(rstring(strings[i]));

            StreamByteBuffer in(ss);
            string stl("left over");
            in.getSTLString(stl);
            assert(stl == strings[i]);
            rstring spl("left over");
            in.getSPLString(spl);
            assert(spl == rstring(strings[i]));
        }

        // A string whose length claims more bytes than there are: an
        // exception, without first allocating the claimed 4 GiB.
        {
            const string claims4GiB("\x80\xff\xff\xff\xff"
                                    "abc",
                                    8);
            stringstream ss1(claims4GiB);
            StreamByteBuffer in1(ss1);
            string stl;
            try {
                in1.getSTLString(stl);
                assert(false);
            } catch (SPLRuntimeSerializationException& e) {
            }
            assert(stl.capacity() < 1024 * 1024);
            stringstream ss2(claims4GiB);
            StreamByteBuffer in2(ss2);
            rstring spl;
            try {
                in2.getSPLString(spl);
                assert(false);
            } catch (SPLRuntimeSerializationException& e) {
            }
            assert(spl.capacity() < 1024 * 1024);
        }

        cout << "All StreamByteBuffer tests succeeded" << endl;
        return 0;
    }
};

MAIN_APP(StreamByteBufferTest)
