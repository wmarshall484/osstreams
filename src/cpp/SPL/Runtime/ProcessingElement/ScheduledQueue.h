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

#ifndef SPL_RUNTIME_PROCESSING_ELEMENT_SCHEDULED_QUEUE_H
#define SPL_RUNTIME_PROCESSING_ELEMENT_SCHEDULED_QUEUE_H

#include <SPL/Runtime/Operator/OperatorMetrics.h>
#include <SPL/Runtime/Operator/Port/ProcessSignal.h>
#include <SPL/Runtime/Operator/Port/Punctuation.h>
#include <SPL/Runtime/ProcessingElement/ElasticPortAdapter.h>
#include <SPL/Runtime/ProcessingElement/ElasticThreadAdapter.h>
#include <SPL/Runtime/ProcessingElement/ProcessingElement.h>
#include <SPL/Runtime/ProcessingElement/ScheduledData.h>
#include <SPL/Runtime/Type/Tuple.h>
#include <SPL/Runtime/Utility/CacheLine.h>
#include <SPL/Runtime/Utility/Thread.h>
#include <SPL/Runtime/Utility/Visibility.h>
#include <SPL/Toolkit/CircularQueue.h>
#include <UTILS/CV.h>
#include <UTILS/Mutex.h>

#include <atomic>
#include <boost/lockfree/queue.hpp>
#include <boost/lockfree/spsc_queue.hpp>
#include <boost/thread/tss.hpp>

#include <list>
#include <map>
#include <set>
#include <vector>

namespace SPL {
class ElasticPortAdapter;
class ScheduledQueue
{
  private:
    class ScheduleThread;

    // What remains to do after SPSCEnforcer::push.
    enum PushResult
    {
        Pushed,     // nothing: the item is queued and no thread is idle, or the port's queue is
                    // off and the item went to the operator directly
        PushedIdle, // the item is queued and a scheduler thread is idle: wake it
        Refused     // the producer lock is taken, the queue is full, or it is draining
    };

  public:
    // numCPUs: the CPUs the PE may run on (affinity, or the container's CPU quota)
    ScheduledQueue(uint32_t minThreads,
                   uint32_t maxThreads,
                   uint32_t activeThreads,
                   bool adaptOn,
                   uint32_t allInputPorts,
                   uint32_t numCPUs);
    ~ScheduledQueue();
    void start();
    void registerOperatorPort(ProcessSignal* sig, OperatorMetricsImpl& opm, uint32_t port);
    void registerThread(ScheduleThread* thread);
    void unregisterThread();
    void shutdown();
    void portClosed();
    void joinThreads();
    void schedule(const std::atomic<bool>& suspended,
                  const std::atomic<bool>& shutdown,
                  const std::atomic<bool>& allPortsClosed,
                  std::atomic<bool>& active);
    void adapt();

    void push(ScheduledData& data)
    {
        SPSCEnforcer* mq = _queues[data.port()->getQueueIndex()];

        // Wake a scheduler thread that found no work and sleeps (waitForWork) if the item went
        // into the queue; not if the port was called directly (elasticity turned its queue off),
        // which leaves no work for the threads. The push checks the idle list's size while it
        // holds the producer lock (SPSCEnforcer::push).
        PushResult result = mq->push(data, _idleCount);
        if (UNLIKELY(result != Pushed)) {
            if (result == Refused) {
                result = reSchedule(mq, data);
            }
            if (result == PushedIdle) {
                wakeIdleThread();
            }
        }
    }

    void turnOnScheduledPort(std::vector<uint32_t>& operators, std::pair<int, int>& p);
    void turnOffScheduledPort(std::vector<uint32_t>& operators, std::pair<int, int>& p);
    void turnOffScheduledPort(std::set<uint32_t>& operators);
    bool hasScheduledPort(uint32_t op);
    uint32_t getScheduledPortCount();
    void adjustingDone(bool recordHist,
                       AdjustDirection dir,
                       double maxThroughput,
                       std::vector<uint32_t>& affectedPorts);
    void adjustingDone(double maxThroughput);

  private:
    void createNewThread();
    void createNewThreads(uint32_t toCreate);
    void waitForWork();
    bool queuesMayHaveWork();
    __attribute__((noinline)) void wakeIdleThread();
    void wakeAllIdleThreads();
    void suspendThreads(uint32_t toSuspend);
    void wakeupThreads(uint32_t toWakeup);
    void increaseMinThreads(uint32_t newMin);
    uint32_t findUnSuspendableThreads();
    bool someThreadsRunnable();

    bool isFinished()
    {
        // We try to avoid hitting global values - if we're a thread started internally here, we
        // can use thread locals. Otherwise, we're a source or PE input port thread, and we have
        // to check the global values.
        if (_thisThread.get() != NULL) {
            return _thisThread->isFinished();
        }
        return _globalIsShutdown.load(std::memory_order_acquire) ||
               _globalAllPortsClosed.load(std::memory_order_acquire);
    }

    bool isSuspended()
    {
        if (_thisThread.get() != NULL) {
            return _thisThread->isSuspended();
        }
        return false;
    }

    class SPSCEnforcer;

    // Returns how the item was finally pushed (Refused if the PE finished first).
    PushResult reSchedule(SPSCEnforcer* mq, ScheduledData& data)
    {
        // We're blocked from proceeding because mq->queue is full. So we will loop on trying to
        // push into it, and in the body, we will try to get exclusive consume access to that very
        // queue. If we do, we partially drain it. Notice that we are trying to drain the very queue
        // we're blocked on. So we will proceed when either: someone else frees up space for us, or
        // we free up space for ourselves.
        //
        // Also note that even after we drain mq->queue, we have to check the result of pushing into
        // it. This is a multi-producer queue, so it's possible that the queue re-fills back up
        // after we partially drain it.
        PushResult result;
        while ((result = mq->push(data, _idleCount)) == Refused && !isFinished()) {
            if (mq->tryLockConsumer()) {
                ProcessSignal* port = data.port();
                if (port->shouldSkipScheduledPort() && port->tryDrain()) {
                    ScheduledData reData;
                    uint32_t localProcessed = 0;
                    while (mq->front(reData)) {
                        execute(reData);
                        ++localProcessed;
                        if (localProcessed > queueSize || isFinished() || isSuspended()) {
                            break;
                        }
                    }
                    queueClosureProcessed++;
                    port->completeDrain();
                } else {
                    ScheduledData reData;
                    uint32_t localProcessed = 0;
                    while (mq->front(reData)) {
                        execute(reData);
                        ++localProcessed;
                        if (localProcessed > queueSize / 4 || isFinished() || isSuspended()) {
                            break;
                        }
                    }
                }
                mq->unLockConsumer();
            }
        }
        return result;
    }

    void execute(ScheduledData& schedData)
    {
        ProcessSignal* port = schedData.port();
        Data& data = schedData.data();

        if (data.isTuple()) {
            port->submit(data.getTuple());
            data.getTuple().clear();
        } else {
            port->submit(data.getPunctuation());
        }

        schedData.decrementQueueCounter();
        schedData.pop();
    }

    inline void freePort(ProcessSignal* port) ALWAYS_INLINE
    {
        SPSCEnforcer* mq = _queues[port->getQueueIndex()];
        mq->unLockConsumer();
        while (!_freePorts->bounded_push(port)) {
        }
    }

    bool findWorkNonBlocking(ScheduledData& data)
    {
        ProcessSignal* first = NULL;
        if (_freePorts->pop(first)) {
            // we do a priming read because we need to remember the first port
            // so that we can detect when we've wrapped around the queue
            SPSCEnforcer* mq = _queues[first->getQueueIndex()];
            if (mq->tryLockConsumer()) {
                if (mq->front(data)) {
                    return true;
                } else {
                    // no work item in the queue
                    if (first->shouldSkipScheduledPort() && first->tryDrain()) {
                        first->completeDrain();
                        queueClosureProcessed++;
                    }
                }
                mq->unLockConsumer();
            }
            // no work to be found, push the first back to the end of the queue
            while (!_freePorts->bounded_push(first)) {
            }

            ProcessSignal* port = first;
            while (_freePorts->pop(port)) {
                // see if we can grab work
                SPSCEnforcer* scq = _queues[port->getQueueIndex()];
                if (scq->tryLockConsumer()) {
                    if (scq->front(data)) {
                        return true;
                    } else {
                        // no work item in the queue
                        if (port->shouldSkipScheduledPort() && port->tryDrain()) {
                            port->completeDrain();
                            queueClosureProcessed++;
                        }
                    }
                    scq->unLockConsumer();
                }
                while (!_freePorts->bounded_push(port)) {
                }

                // have we looped around the entire queue?
                if (port == first) {
                    // yes, leave the loop
                    break;
                }
            }
        }
        return false;
    }

    bool findWorkBlocking(ScheduledData& data,
                          const std::atomic<bool>& suspended,
                          const std::atomic<bool>& localShutdown,
                          const std::atomic<bool>& localAllPortsClosed,
                          std::atomic<bool>& active)
    {
        long nsDelay = 1;
        while (!localShutdown.load(std::memory_order_acquire) &&
               !localAllPortsClosed.load(std::memory_order_acquire)) {
            if (suspended.load(std::memory_order_acquire)) {
                _thisThread->suspend();
            }
            active.store(true, std::memory_order_release);

            if (findWorkNonBlocking(data)) {
                return true;
            }

            // Short sleeps first, growing tenfold: work that arrives meanwhile waits for the
            // thread and is then run in a batch, and producers pay nothing. Then a sleep that
            // the next push ends.
            if (nsDelay < WAKEABLE_SLEEP) {
                _thisThread->waitForWork(nsDelay);
                nsDelay *= 10;
            } else {
                waitForWork();
            }
        }

        // if we reach here, we're done and shutting down
        return false;
    }

    void queueElasticity(double& throughput);
    void threadElasticity(double& throughput);
    void sampleCPUUsage();
    uint32_t threadLimit();
    void validatePerformance(double& throughput);
    void shouldTriggerQueueElasticity(uint32_t& lastAdjThreadNum, uint32_t& _activeThread);

    class AdaptThread;

    // record for one queue adjustment
    class AdjustRec
    {
      public:
        AdjustRec(uint32_t t, double throughput)
          : threadCount_(t)
          , throughput_(throughput)
          , hasAdjustment_(true)
        {}

        AdjustRec(uint32_t t, double throughput, bool hasAdjustment)
          : threadCount_(t)
          , throughput_(throughput)
          , hasAdjustment_(hasAdjustment)
        {}

        uint32_t getThreadCount() { return threadCount_; }

        double getThroughput() { return throughput_; }

        void addThread(uint32_t t) { threadsExplored_.insert(t); }

        void updateThroughput(double newThroughput) { throughput_ = newThroughput; }

        bool toContinue(uint32_t newThreadCount, bool increasing)
        {
            if (hasAdjustment_) {
                if (increasing) {
                    for (std::set<uint32_t>::iterator it = threadsExplored_.begin();
                         it != threadsExplored_.end(); it++) {
                        uint32_t t = *it;
                        if (t >= newThreadCount) {
                            return false;
                        }
                    }
                } else {
                    for (std::set<uint32_t>::iterator it = threadsExplored_.begin();
                         it != threadsExplored_.end(); it++) {
                        uint32_t t = *it;
                        if (t <= newThreadCount) {
                            return false;
                        }
                    }
                }
                return true;
            } else {
                for (std::set<uint32_t>::iterator it = threadsExplored_.begin();
                     it != threadsExplored_.end(); it++) {
                    uint32_t t = *it;
                    if (t == newThreadCount) {
                        return false;
                    }
                }
                return true;
            }
        }

      private:
        uint32_t threadCount_;
        double throughput_;
        bool hasAdjustment_;
        std::set<uint32_t> threadsExplored_;
    };

    // A scheduler thread's state. The thread writes it whenever it looks for work or sleeps; the
    // object has cache lines of its own, apart from those of the other threads.
    class alignas(cacheLineSize) ScheduleThread : public Thread
    {
      public:
        ScheduleThread();
        ~ScheduleThread();
        void* run(void* threadArgs);
        void suspend();
        void waitForWork(long nsTimeout);
        void notifyWork();
        void notifySuspended();
        void notifyWakeup();
        void notifyShutdown();
        void notifyAllPortsClosed();

        bool isFinished() const { return _shutdown || _allPortsClosed; }

        bool isSuspended() const { return _suspended; }

        bool isSuspendable() const { return _suspendable; }

        void notSuspendable() { _suspendable = false; }

        bool isInSuspension() const { return _inSuspension; }

        bool isActive() const { return _active.load(std::memory_order_acquire); }

        void resetActive() { _active.store(false, std::memory_order_release); }

      private:
        // for graceful thread suspension, and for waiting for work
        Distillery::Mutex _mutex;
        Distillery::CV _cv;
        bool _workNotified; // guarded by _mutex

        // for lock-free notifications
        std::atomic<bool> _suspended;
        std::atomic<bool> _suspendable;
        std::atomic<bool> _inSuspension;
        std::atomic<bool> _shutdown;
        std::atomic<bool> _allPortsClosed;
        std::atomic<bool> _active;
    };

    // A queue's producer lock and consumer lock. Producers take the producer lock for every push,
    // the consumer the consumer lock for every batch, and each side reads the queue's address for
    // every item. Each side's lock and its copy of the address have a cache line of their own, so
    // that neither side's lock invalidates the line that the other side reads.
    class SPSCEnforcer
    {
      public:
        explicit SPSCEnforcer(CircularQueue<ScheduledData>* q)
          : _producer(q)
          , _consumer(q)
        {}
        SPSCEnforcer(const SPSCEnforcer&) = delete;
        SPSCEnforcer& operator=(const SPSCEnforcer&) = delete;

        // A scheduler thread that found no work puts itself on the idle list (idleCount) before
        // it examines the queue under the producer lock, so after taking the lock this push
        // either sees the thread on the list or the thread sees the item.
        PushResult push(ScheduledData& data, const std::atomic<uint32_t>& idleCount)
        {
            if (tryLockProducer()) {
                ProcessSignal* port = data.port();
                if (port->shouldSkipScheduledPort()) {
                    if (port->hasDrained()) {
                        Data& actualData = data.data();
                        if (actualData.isTuple()) {
                            port->submit(actualData.getTuple());
                        } else {
                            port->submit(actualData.getPunctuation());
                        }
                        unLockProducer();
                        return Pushed;
                    } else {
                        unLockProducer();
                        return Refused;
                    }
                } else {
                    CircularQueue<ScheduledData>* queue = _producer.queue;
                    size_t queueLength;
                    if (queue->full(&queueLength)) {
                        data.incrementWaitCounter();
                        unLockProducer();
                        return Refused;
                    }
                    queue->rear().copy(data);
                    queue->push_back();
                    data.incrementQueueCounter((int64_t)queueLength + 1);
                    unLockProducer();
                    return idleCount.load(std::memory_order_relaxed) != 0 ? PushedIdle : Pushed;
                }
            }
            return Refused;
        }

        bool front(ScheduledData& data)
        {
            assert(_consumer.locked == true);
            CircularQueue<ScheduledData>* queue = _consumer.queue;
            if (queue->empty()) {
                return false;
            }
            data = queue->front();
            data.setQueue(queue);
            return true;
        }

        bool tryLockConsumer()
        {
            bool expected = false;
            return _consumer.locked.compare_exchange_strong(expected, true,
                                                            std::memory_order_acquire);
        }

        bool tryLockProducer()
        {
            bool expected = false;
            return _producer.locked.compare_exchange_strong(expected, true,
                                                            std::memory_order_acquire);
        }

        void unLockConsumer() { _consumer.locked.store(false, std::memory_order_release); }

        void unLockProducer() { _producer.locked.store(false, std::memory_order_release); }

        bool isProducerLocked() const { return _producer.locked.load(std::memory_order_relaxed); }

        // True if the queue holds items and no thread holds its consumer lock (a thread that
        // holds it looks at the queue again before it goes idle). Call with the producer lock.
        bool hasUnclaimedWork()
        {
            assert(_producer.locked == true);
            return !_producer.queue->empty() && !_consumer.locked.load(std::memory_order_acquire);
        }

        ~SPSCEnforcer() { delete _producer.queue; }

      private:
        struct alignas(cacheLineSize) Side
        {
            explicit Side(CircularQueue<ScheduledData>* q)
              : queue(q)
              , locked(false)
            {}
            CircularQueue<ScheduledData>* const queue;
            std::atomic<bool> locked;
        };
        Side _producer;
        Side _consumer;
    };

    // Read by every push, and by the scheduler threads for every batch; written before start(),
    // and once at shutdown (_globalIsShutdown, _globalAllPortsClosed). The queues' addresses are
    // in blocks of their own (CacheLineAllocator).
    alignas(cacheLineSize) std::vector<SPSCEnforcer*, CacheLineAllocator<SPSCEnforcer*>> _queues;
    boost::lockfree::queue<ProcessSignal*, boost::lockfree::fixed_sized<true>>* _freePorts;
    boost::thread_specific_ptr<ScheduleThread> _thisThread;
    std::atomic<bool> _globalIsShutdown;
    std::atomic<bool> _globalAllPortsClosed;

    // Scheduler threads that found no work and wait for a producer to wake them (waitForWork),
    // most recently idle last. _idleCount is the size of _idleThreads, for the producers' check.
    // Written when a thread goes idle or is woken.
    alignas(cacheLineSize) Distillery::Mutex _idleMutex;
    std::vector<ScheduleThread*> _idleThreads; // guarded by _idleMutex
    std::atomic<uint32_t> _idleCount;

    // Start-up, shutdown and elasticity (the adaptation thread, every ADAPT_PERIOD). _queuePorts:
    // the port of each queue, same index as _queues.
    alignas(cacheLineSize) std::vector<ProcessSignal*> _queuePorts;
    std::vector<ProcessSignal*> _startupFreePorts;
    std::vector<ScheduleThread*> _threads;
    std::list<ScheduleThread*> _suspended;
    uint32_t _minThreads;
    uint32_t _maxThreads;
    uint32_t _activeThreads;
    uint32_t _prevThreadLevel; // thread level after the previous thread count adaptation
    uint32_t _unSuspendableThreads;

    ElasticThreadAdapter _adapter;
    AdaptThread* _adaptThread;

    Distillery::CV _cv;
    Distillery::Mutex _cvMutex;

    volatile size_t _portsClosed; // only accessed when _cvMutex is acquired
    uint32_t _allInputPorts;
    uint64_t _prevNTuples;
    double _prevThroughput;

    // CPU time of the whole PE in the last adaptation period (sampleCPUUsage), for the most threads
    // that thread elasticity may run (threadLimit)
    uint32_t _numCPUs;
    int64_t _prevCPUTime;  // ns, CLOCK_PROCESS_CPUTIME_ID
    int64_t _prevWallTime; // ns, CLOCK_MONOTONIC
    double _idleCPUs;      // _numCPUs minus the CPUs that the PE's threads kept busy

    static const long ONE_MILLISECOND;
    static const long IDLE_TIMEOUT;
    static const long WAKEABLE_SLEEP;
    static const uint32_t queueSize;

    // for adjusting scheduler queues
    ElasticPortAdapter* _portAdapter;
    bool _adjustingQueueInProgress;
    bool _shouldValidatePerformance;
    std::unordered_map<int32_t, std::vector<ProcessSignal*>> operatorSigMap;
    AdjustRec* _lastQueueAdjustment;
    std::map<uint32_t, double> _threadPerfInfo;
    std::map<uint32_t, bool> _threadQueueAdjustInfo;
    int _adaptCount;
    double efficiencyFactor;

    std::atomic<int> queueClosureRequested{};
    std::atomic<int> queueClosureProcessed{};
};
}

#endif /* SPL_RUNTIME_PROCESSING_ELEMENT_SCHEDULED_QUEUE_H */
