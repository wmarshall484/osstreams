/*
 * SPDX-License-Identifier: Apache-2.0
 */

#ifndef SPL_RUNTIME_UTILITY_CACHE_LINE_H
#define SPL_RUNTIME_UTILITY_CACHE_LINE_H

#include <cstddef>
#include <new>

namespace SPL {

/// Distance in bytes that keeps two variables on different cache lines (the line size of x86-64).
/// Variables that different threads write, or that one thread writes while others read them for
/// every tuple, are kept this far apart (alignas), so that a write by one thread does not
/// invalidate another thread's copy of a variable it does not share.
/// std::hardware_destructive_interference_size is not used: its value may change with compiler
/// options, and with it the layout of the classes.
constexpr std::size_t cacheLineSize = 64;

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
    static std::align_val_t alignment() { return std::align_val_t(cacheLineSize); }
    static std::size_t roundUp(std::size_t n)
    {
        return (n + cacheLineSize - 1) / cacheLineSize * cacheLineSize;
    }
};

}

#endif /* SPL_RUNTIME_UTILITY_CACHE_LINE_H */
