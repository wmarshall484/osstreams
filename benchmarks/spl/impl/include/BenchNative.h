/*
 * Native helpers for the OSStreams benchmark applications.
 *
 * Kept header-only and C++98-clean on purpose: the same sources must compile
 * with every toolchain the benchmarks are used to compare (gnu++98/gnu++11
 * generated code today, C++17 after the toolchain port).
 */
#ifndef OSSTREAMS_BENCH_NATIVE_H
#define OSSTREAMS_BENCH_NATIVE_H

#include <SPL/Runtime/Type/SPLType.h>
#include <time.h>

namespace osstreams_bench {

/// CLOCK_MONOTONIC in nanoseconds. Comparable across threads and across
/// processes on the same host (used by the TCP hop benchmark).
inline SPL::int64 nowNanos()
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<SPL::int64>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;
}

/// CPU time consumed by the whole process (all threads) in nanoseconds.
inline SPL::int64 cpuNanos()
{
    struct timespec ts;
    clock_gettime(CLOCK_PROCESS_CPUTIME_ID, &ts);
    return static_cast<SPL::int64>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;
}

/// Busy-wait until CLOCK_MONOTONIC reaches target. Returns the time observed.
/// Used to pace sources at a fixed rate with sub-microsecond accuracy (sleeping
/// has 50+ microsecond granularity, far too coarse for a latency benchmark).
inline SPL::int64 spinUntil(SPL::int64 target)
{
    SPL::int64 now = nowNanos();
    while (now < target) {
#if defined(__x86_64__) || defined(__i386__)
        __asm__ __volatile__("pause");
#elif defined(__powerpc64__)
        __asm__ __volatile__("or 27,27,27");
#elif defined(__aarch64__)
        __asm__ __volatile__("yield");
#endif
        now = nowNanos();
    }
    return now;
}

/// A fixed amount of CPU work per call: `rounds` rounds of a 64-bit mixing
/// function (xorshift and multiply, a dependent chain of about 5 cycles per
/// round). The result depends on every round, so the compiler cannot drop the
/// loop. Used to give operators a per-tuple cost that is worth a thread.
inline SPL::int64 burn(SPL::int64 x, SPL::int32 rounds)
{
    SPL::uint64 v = static_cast<SPL::uint64>(x);
    for (SPL::int32 i = 0; i < rounds; ++i) {
        v ^= v >> 33;
        v *= 0xff51afd7ed558ccdULL;
        v ^= v >> 29;
    }
    return static_cast<SPL::int64>(v);
}

} // namespace osstreams_bench

#endif /* OSSTREAMS_BENCH_NATIVE_H */
