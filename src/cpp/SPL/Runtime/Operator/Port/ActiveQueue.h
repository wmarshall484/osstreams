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

#ifndef SPL_RUNTIME_OPERATOR_PORT_ACTIVE_QUEUE_H
#define SPL_RUNTIME_OPERATOR_PORT_ACTIVE_QUEUE_H

#include <SPL/Runtime/Operator/OperatorMetricsImpl.h>
#include <SPL/Runtime/Operator/Port/Data.h>
#include <SPL/Runtime/Operator/Port/Inline.h>
#include <SPL/Runtime/Operator/Port/ProcessSignal.h>
#include <SPL/Runtime/Operator/Port/Punctuation.h>
#include <SPL/Runtime/Type/Tuple.h>
#include <SPL/Runtime/Utility/CacheLine.h>
#include <SPL/Runtime/Utility/Thread.h>
#include <SPL/Toolkit/CircularQueue.h>
#include <UTILS/CV.h>
#include <UTILS/Mutex.h>

#include <list>

namespace SPL {
class PE;
class ProcessSignal;
class OperatorImpl;
class OperatorMetricsImpl;

class ActiveQueue
  : public PortSignal
  , public Thread
{
    static const size_t MaxQueueSize = 1000;

  public:
    enum CongestionPolicy
    {
        Wait,
        DropFirst,
        DropLast
    };

    /// Constructor
    /// @param oper operator that holds this port
    /// @param index index of the port
    /// @param congestionMode congestion mode
    /// @param maxSize max queue size
    ActiveQueue(OperatorImpl& oper,
                uint32_t index,
                CongestionPolicy congestionMode,
                bool singleThreadedOnInput,
                uint32_t maxSize = MaxQueueSize);

    /// Destructor
    virtual ~ActiveQueue();

    /// Get max queue size
    /// @return max queue size
    uint32_t getMaxQueueSize() const { return maxSize_; }

    /// Submit a tuple on this port
    /// @param tuple tuple to submit
    void submit(Tuple& tuple)
    {
        if (UNLIKELY(congestionMode_ == DropFirst)) {
            pushOneForDropFirst(tuple);
        } else {
            Data item(tuple);
            pushOneForNonFirst(item);
        }
    }

    /// Submit a punctuation on this port
    /// @param punct punctuation to submit
    void submit(Punctuation& punct)
    {
        Data item(punct);
        submit(item);
    }

    /// Run the active queue thread
    /// @param threadArgs thread arguments
    /// @returns return status pointer
    void* run(void* threadArgs);

    /// Shutdown the active queue
    void shutdown();

    /// Drain the active queue
    void drain();

    /// If threaded port then we revert to the tuple creation/serialization behaviour for now
    virtual bool sendRawBufferData() { return false; }
    void submit(NativeByteBuffer& buffer) {}

  private:
    inline void submit(Data& item) ALWAYS_INLINE
    {
        if (UNLIKELY(congestionMode_ == DropFirst)) {
            pushOneForDropFirst(item);
        } else {
            pushOneForNonFirst(item);
        }
    }

    inline void pushOneForNonFirst(Data& item) ALWAYS_INLINE
    {
        if (LIKELY(singleThreadedOnInput_)) {
            pushOneForNonFirstCore(item);
        } else {
            Distillery::AutoMutex am(mutex_);
            pushOneForNonFirstCore(item);
        }
    }

    inline void pushOneForNonFirstCore(Data& item) ALWAYS_INLINE
    {
        size_t queueLength;
        if (LIKELY(congestionMode_ == Wait) || UNLIKELY(!item.isTuple())) {
            // Always have to wait for punctuations
            if (queueLF_->full(&queueLength)) {
                queueLength = waitWhileFull();
                if (UNLIKELY(queueLength == shutDownWhileWaiting)) {
                    return;
                }
            }
        } else if (queueLF_->full(&queueLength)) { // DropLast and full (and isTuple())
            operMetric_.incrementQueueCounterNoLock(index_, OperatorMetrics::nTuplesDropped);
            traceDroppedTuple(__FUNCTION__, __FILE__, __LINE__);
            return;
        }

        Data& rearItem = queueLF_->rear();
        if (LIKELY(item.isTuple())) { // we have a tuple
            rearItem.setType(Data::Tuple);
            rearItem.getTuple().assign(item.getTuple());
        } else { // we have a punctuation
            rearItem.setType(Data::Punct);
            Punctuation& ref = rearItem.getPunctuation();
            ref = item.getPunctuation();
        }

        updateMetricsInPush(item, (int64_t)queueLength + 1);
        // Wake the consumer if the queue held at most one item when this push began, or is empty
        // now: the consumer pops an item after processing it, so it may be processing the one
        // item, pop it and find the queue empty before this push is visible to it. Taking
        // mutexCons_ after the push orders the two: the consumer checks the queue again under
        // the mutex before it waits. With two items or more, it must process another one
        // before it can find the queue empty.
        bool wasEmpty = queueLF_->empty();
        queueLF_->push_back();

        if (wasEmpty || queueLength <= 1) {
            signalConsumer();
        }
    }

    __attribute__((noinline)) void signalConsumer()
    {
        Distillery::AutoMutex am(mutexCons_);
        consCV_.signal();
    }

    static constexpr size_t shutDownWhileWaiting = ~size_t(0);

    /// Wait until the queue is no longer full (the producer side of pushOneForNonFirstCore).
    /// Out of line, like traceDroppedTuple, so that the push itself needs no stack protector.
    /// @return the length of the queue, or shutDownWhileWaiting if it shut down meanwhile
    __attribute__((noinline)) size_t waitWhileFull()
    {
        size_t queueLength;
        operMetric_.incrementQueueCounterNoLock(index_, OperatorMetrics::nEnqueueWaits);
        timespec delay = { 0, 100000000 }; // 0.1 sec timeout
        Distillery::AutoMutex am(mutexProd_);
        prodWait_.store(true, std::memory_order_relaxed);
        while (queueLF_->full(&queueLength)) {
            if (UNLIKELY(isShutdown_.load(std::memory_order_acquire))) {
                prodWait_.store(false, std::memory_order_relaxed);
                return shutDownWhileWaiting;
            }
            prodCV_.waitFor(mutexProd_, delay);
        }
        prodWait_.store(false, std::memory_order_relaxed);
        return queueLength;
    }

    __attribute__((noinline, cold)) static void traceDroppedTuple(char const* function,
                                                                  char const* file,
                                                                  int line)
    {
        APPTRC_AT(L_DEBUG, "Dropping a tuple due to a full active queue and DropFirst/Last policy",
                  SPL_DATA_DBG, function, file, line);
    }

    inline void updateMetricsInPush(Data& item, int64_t queueLength) ALWAYS_INLINE
    {
        if (LIKELY(item.isTuple())) { // we have a tuple
            operMetric_.incrementQueueCounterNoLock(index_, OperatorMetrics::nTuplesQueued);
        } else { // we have a punctuation
            updatePunctMetricsInPush(item);
        }
        operMetric_.updateMaxItemsQueuedNoLock(index_, queueLength);
    }

    // outlined into a function to get it off the critical path
    void updatePunctMetricsInPush(Data& item)
    {
        if (item.getPunctuation().getValue() == Punctuation::WindowMarker) {
            operMetric_.incrementQueueCounterNoLock(index_, OperatorMetrics::nWindowPunctsQueued);
        } else if (item.getPunctuation().getValue() == Punctuation::FinalMarker) {
            operMetric_.incrementQueueCounterNoLock(index_, OperatorMetrics::nFinalPunctsQueued);
        } else if (item.getPunctuation().getValue() == Punctuation::DrainMarker ||
                   item.getPunctuation().getValue() == Punctuation::ResetMarker ||
                   item.getPunctuation().getValue() == Punctuation::ResumeMarker ||
                   item.getPunctuation().getValue() == Punctuation::WatermarkMarker ||
                   item.getPunctuation().getValue() == Punctuation::SwitchMarker) {
            // Ignore - no metrics maintained
        } else {
            assert(!"cannot happen");
        }
    }

    inline bool popOneForWait() ALWAYS_INLINE
    {
        if (queueLF_->empty()) {
            Distillery::AutoMutex am(mutexCons_);
            long ns = 100;
            timespec delay;
            delay.tv_sec = 0;
            while (queueLF_->empty()) {
                delay.tv_nsec = ns;
                consCV_.waitFor(mutexCons_, delay);
                if (ns < 10000000) {
                    ns *= 10;
                }
                if (UNLIKELY(isShutdown_.load(std::memory_order_acquire) ||
                             isDraining_.load(std::memory_order_acquire))) {
                    return false;
                }
            }
        }

        Data& item = queueLF_->front();
        if (LIKELY(item.isTuple())) {
            signal_->submit(item.getTuple());
            item.getTuple().clear();
        } else {
            assert(item.getPunctuation().getValue() != Punctuation::Invalid);
            signal_->submit(item.getPunctuation());
        }

        updateMetricsInPop(item);
        queueLF_->pop_front();

        size_t len;
        if (queueLF_->empty(&len) ||
            (prodWait_.load(std::memory_order_relaxed) && len < maxSize_ / 2)) {
            Distillery::AutoMutex am(mutexProd_);
            prodCV_.signal();
        }

        return true;
    }

    inline void updateMetricsInPop(Data& item) ALWAYS_INLINE
    {
        if (LIKELY(item.isTuple())) { // we have a tuple
            operMetric_.decrementQueueCounterNoLock(index_, OperatorMetrics::nTuplesQueued);
        } else { // we have a punctuation
            updatePunctMetricsInPop(item);
        }
    }

    // outlined into a function to get it off the critical path
    void updatePunctMetricsInPop(Data& item)
    {
        if (item.getPunctuation().getValue() == Punctuation::WindowMarker) {
            operMetric_.decrementQueueCounterNoLock(index_, OperatorMetrics::nWindowPunctsQueued);
        } else if (item.getPunctuation().getValue() == Punctuation::FinalMarker) {
            operMetric_.decrementQueueCounterNoLock(index_, OperatorMetrics::nFinalPunctsQueued);
        } else if (item.getPunctuation().getValue() == Punctuation::DrainMarker ||
                   item.getPunctuation().getValue() == Punctuation::ResetMarker ||
                   item.getPunctuation().getValue() == Punctuation::ResumeMarker ||
                   item.getPunctuation().getValue() == Punctuation::WatermarkMarker ||
                   item.getPunctuation().getValue() == Punctuation::SwitchMarker) {
            // Ignore, no metrics maintained
        } else {
            assert(!"cannot happen");
        }
    }

    void popOneForDropFirst();
    void pushOneForDropFirst(Data& item);

    // The DropFirst policy passes the item to functions that are not inlined. Here, in a function
    // of its own, so that the push of the other policies needs no stack protector.
    __attribute__((noinline)) void pushOneForDropFirst(Tuple& tuple)
    {
        Data item(tuple);
        pushOneForDropFirst(item);
    }

    bool dropTupleFromQueue();

    // The members are grouped by the threads that write them, each group on cache lines of its
    // own, so that one thread's writes do not invalidate what the other reads for every item.

    // Read by the producer for every push and by the consumer for every item; written by the
    // constructor, and isShutdown_ and isDraining_ once more at the end.
    CongestionPolicy const congestionMode_;
    uint32_t const maxSize_;
    bool const singleThreadedOnInput_;
    std::atomic<bool> isShutdown_;
    std::atomic<bool> isDraining_;
    CircularQueue<Data>* queueLF_; // lock-free
    ProcessSignal* signal_;
    OperatorMetricsImpl& operMetric_;

    // The consumer waits for work, the producer signals it.
    alignas(cacheLineSize) Distillery::Mutex mutexCons_;
    Distillery::CV consCV_;

    // The producer waits for room (prodWait_), the consumer signals it.
    alignas(cacheLineSize) Distillery::Mutex mutexProd_;
    Distillery::CV prodCV_;
    std::atomic<bool> prodWait_;

    // Pushes take mutex_ if the port has more than one upstream thread; the DropFirst policy keeps
    // its queue (queue_, currentSize_) under it.
    alignas(cacheLineSize) Distillery::Mutex mutex_;
    uint32_t currentSize_;
    std::list<Data> queue_;
};
}

#endif /* SPL_RUNTIME_OPERATOR_PORT_ACTIVE_QUEUE_H */
