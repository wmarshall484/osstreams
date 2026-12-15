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

/*! This is a lock-free circular queue for single consumer thread and single
producer thread setups.

Below is an example use:
Producer:

\code
   if(!q.full()) {
     T & x = q.rear();
     writeData(x);
     q.push_back();
   }
\endcode

Consumer:
\code
   if(!q.empty()) {
     T & x = q.front();
     readOrWriteData(x);
     q.pop_front();
   }
\endcode
*/
#ifndef SPL_TOOLKIT_CIRCULAR_QUEUE
#define SPL_TOOLKIT_CIRCULAR_QUEUE

#include <cstddef>

#define compiler_memory_barrier()     asm volatile("" ::: "memory")

#if defined(__i386__) || defined(__x86_64__)
  #define read_memory_barrier()       asm volatile("lfence" ::: "memory")
  #define write_memory_barrier()      asm volatile("sfence" ::: "memory")
  #define full_memory_barrier()       __sync_synchronize();
#elif defined(__PPC__) || defined(__PPC64__)
  #define read_memory_barrier()       asm volatile("lwsync" ::: "memory")
  #define write_memory_barrier()      asm volatile("lwsync" ::: "memory")
  #define full_memory_barrier()       __sync_synchronize();
#else
   #error "Unsupported architecture, CircularQueue is not designed to work with this"
#endif

template <typename T>
class CircularQueue
{
private:
    struct QueueEntry
    {
        T data;
    };
public:
    /// Distance in bytes that keeps two variables on different cache lines (the cache line size
    /// of x86-64; std::hardware_destructive_interference_size is not used because its value may
    /// change with compiler options, and with it the layout of the class).
    static constexpr std::size_t cacheLineSize = 64;

    /// Constructor.
    /// @param capacity capacity of the buffer
    CircularQueue(size_t capacity)
        : buffer_(new QueueEntry[capacity+1]), capacity_(capacity+1), head_(0), tail_(0)
    {
    }

    /// Destructor.
    ~CircularQueue()
    {
        delete [] buffer_;
    }

    /// Check if the queue is empty.
    /// Return true if the queue is empty.
    bool empty() const
    {
        return head_ == tail_;
    }

    /// Check if the queue is empty,
    /// and set the current queue length.
    /// Return true if the queue is empty.
    bool empty(size_t *len) const
    {
        *len = (tail_ - head_ + capacity_) % capacity_;
        return (*len == 0);
    }

    /// Get the item at the front of the queue.
    /// @pre !empty()
    /// @return the item at the front of the queue
    T & front()
    {
#if defined(__i386__) || defined(__x86_64__)
        compiler_memory_barrier();
#elif defined(__PPC__) || defined(__PPC64__)
        read_memory_barrier();
#endif
        return buffer_[head_].data;
    }

    /// Pop the item at the front of the queue.
    /// @pre !empty()
    void pop_front()
    {
#if defined(__i386__) || defined(__x86_64__)
        compiler_memory_barrier();
#elif defined(__PPC__) || defined(__PPC64__)
        write_memory_barrier();
#endif
        head_ = inc(head_);
    }

    /// Check if the queue is full.
    /// Return true if the queue is full
    bool full() const
    {
        return inc(tail_) == head_;
    }

    /// Check if the queue is full,
    /// and set the current queue length.
    /// Return true if the queue is full.
    bool full(size_t *len) const
    {
        *len = (tail_ - head_ + capacity_) % capacity_;
        return (*len >= capacity_ - 1);
    }

    /// Get the item at the rear of the queue.
    /// @pre !empty()
    /// @return the item at the front of the queue
    T & rear()
    {
        return buffer_[tail_].data;
    }

    /// Add an item at the end of the queue.
    /// @pre !full()
    void push_back()
    {
#if defined(__i386__) || defined(__x86_64__)
        compiler_memory_barrier();
#elif defined(__PPC__) || defined(__PPC64__)
        write_memory_barrier();
#endif
        tail_ = inc(tail_);
    }

    /// Get the capacity of the queue
    size_t getCapacity() const
    {
        return capacity_;
    }

    T & getRawData(size_t i)
    {
        return buffer_[i].data;
    }
private:
    // Written by the constructor only, read by both threads.
    QueueEntry * const buffer_;
    const size_t capacity_;
    // The consumer writes head_ for every item it pops, the producer tail_ for every item it
    // pushes, and each reads the other's. Each index has a cache line of its own, apart from the
    // read-only members above: a write to one index does not invalidate the other thread's copy
    // of the other index or of buffer_ and capacity_. The class is aligned to a cache line and
    // its size is a multiple of one, so no other object shares these lines either.
    alignas(cacheLineSize) volatile size_t head_;
    alignas(cacheLineSize) volatile size_t tail_;
    size_t inc(size_t index) const
    {
        return (index + 1) % capacity_;
    }
};

#endif /* SPL_TOOLKIT_CIRCULAR_QUEUE */
