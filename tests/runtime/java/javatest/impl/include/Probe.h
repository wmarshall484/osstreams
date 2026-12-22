// SPDX-License-Identifier: Apache-2.0
#ifndef JAVATEST_PROBE_H
#define JAVATEST_PROBE_H

#include <SPL/Runtime/Type/SPLType.h>
#include <cstdio>
#include <cstdlib>
#include <dlfcn.h>
#include <jni.h>

// A JNI_OnLoad in an operator's shared library (as a toolkit's native library
// may have one). The PE loads operator libraries with RTLD_GLOBAL, so this
// definition is in the global scope of the process. The JVM calls the
// JNI_OnLoad of each library it loads (libjava, libnio, libawt, ...), which
// it looks up in that library only; if it ever took this one, the test would
// abort here.
extern "C" __attribute__((weak)) JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM*, void*)
{
    std::fputs("javatest: the JVM called the JNI_OnLoad of an operator library\n", stderr);
    std::abort();
}

namespace javatest {

// 1 when that JNI_OnLoad is in the global scope of the process.
inline SPL::int32 jniOnLoadProbe()
{
    return dlsym(RTLD_DEFAULT, "JNI_OnLoad") == (void*)&JNI_OnLoad ? 1 : 0;
}

// The heap allocator of the process: mimalloc when it is loaded (preloaded
// by the launcher, see streams-allocator), else the C library's.
inline SPL::rstring allocator()
{
    return dlsym(RTLD_DEFAULT, "mi_version") != NULL ? "mimalloc" : "glibc";
}

} // namespace javatest

#endif
