/*
 * SPDX-License-Identifier: Apache-2.0
 */

#ifndef SPL_RUNTIME_UTILITY_CACHE_LINE_H
#define SPL_RUNTIME_UTILITY_CACHE_LINE_H

#include <cstddef>
#include <limits>
#include <new>

namespace SPL {

/// Distance in bytes that keeps two variables on different cache lines (the line size: 64 bytes on
/// x86-64 and aarch64, 128 on POWER).
/// Variables that different threads write, or that one thread writes while others read them for
/// every tuple, are kept this far apart (alignas), so that a write by one thread does not
/// invalidate another thread's copy of a variable it does not share.
/// std::hardware_destructive_interference_size is not used: its value may change with compiler
/// options, and with it the layout of the classes.
#if defined(__powerpc64__)
constexpr std::size_t cacheLineSize = 128;
#else
constexpr std::size_t cacheLineSize = 64;
#endif

/// Allocator for containers that threads read for every tuple: each block starts on a cache line
/// and fills its last one, so that no object allocated next to it shares its lines.
template<typename T>
class CacheLineAllocator
{
  public:
    typedef T value_type;

    CacheLineAllocator() = default;
    template<typename U>
    CacheLineAllocator(const CacheLineAllocator<U>&)
    {}

    T* allocate(std::size_t n)
    {
        if (n > (std::numeric_limits<std::size_t>::max() - lineAlignment) / sizeof(T)) {
            throw std::bad_array_new_length();
        }
        return static_cast<T*>(::operator new(roundUp(n * sizeof(T)), alignment()));
    }

    void deallocate(T* p, std::size_t) { ::operator delete(p, alignment()); }

    template<typename U>
    bool operator==(const CacheLineAllocator<U>&) const
    {
        return true;
    }
    template<typename U>
    bool operator!=(const CacheLineAllocator<U>&) const
    {
        return false;
    }

  private:
    static constexpr std::size_t lineAlignment = alignof(T) > cacheLineSize ? alignof(T)
                                                                            : cacheLineSize;
    static std::align_val_t alignment() { return std::align_val_t(lineAlignment); }
    static std::size_t roundUp(std::size_t n)
    {
        return (n + lineAlignment - 1) / lineAlignment * lineAlignment;
    }
};

}

#endif /* SPL_RUNTIME_UTILITY_CACHE_LINE_H */
