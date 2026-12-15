# Threading models: how work is scheduled and how idle threads wait

How the SPL runtime runs operators on threads, how the queues between them are locked,
how idle threads wait, and what their timeouts are for. The code is under
`src/cpp/SPL/Runtime`: `Operator/Port/ActiveQueue.*` (threaded ports),
`Operator/Port/ScheduledPort.*` and `ProcessingElement/ScheduledQueue.*` (dynamic
threading), `ProcessingElement/ElasticPortAdapter.*` and `ElasticThreadAdapter.*`
(elasticity), `PEImpl::resolveThreadingModel` (choice of model). The measurements are in
[BENCHMARKS.md](BENCHMARKS.md#result-waking-the-dynamic-models-idle-threads). The benchmarks
that exercise these models form the `scheduler` set (`benchmarks/run.sh --set scheduler`):
`threaded_port` and `latency_threaded` (threaded ports), `threaded_dynamic` (dynamic, elasticity
off), `threaded_elastic` (elasticity on, queues off: direct calls, idle scheduler threads) and
`elastic_adapt` (elasticity turning queues on during the run); see
[BENCHMARKS.md](BENCHMARKS.md#result-elastic-benchmarks).

## Models

- **manual**: an operator's `process` runs on the thread that submits to it (a direct
  call), unless its input port has a threaded port (`config threadedPort: queue(...)`):
  then a queue and a thread of its own sit in front of it.
- **dynamic**: every input port of the PE gets a *scheduled port*, a queue that a pool of
  scheduler threads serves (`@threading(model=dynamic, threads=N, elastic=...)`).
- **automatic** (the default): manual or dynamic, from the number of operators, threads
  and logical CPUs.

Source operators and PE input ports always run on threads of their own.

## Threaded ports (`SPL::ActiveQueue`)

- **Queue.** A `CircularQueue<Data>`: a ring of `queueSize` (default 1000) preallocated
  tuples, lock-free for one producer and one consumer (`volatile` head and tail, compiler
  barriers on x86). A push copies the tuple into the ring. With the `DropFirst` policy the
  queue is a `std::list` under a mutex instead. If the port has more than one upstream
  thread (`singleThreadedOnInput` false), pushes take a mutex.
- **Consumer.** One thread per port runs the operator's `process` for each item, then
  pops it.
- **Waiting for work.** A consumer that finds the queue empty takes `mutexCons_` and waits
  on `consCV_` with a timeout of 100 ns, then 1 us, 10 us, ..., up to 10 ms, checking the
  queue after each. (The kernel's timer slack, 50 us for ordinary threads, makes the first
  few timeouts last about 50 us.) A producer signals `consCV_` under `mutexCons_` when the
  queue held at most one item when its push began, or is empty just before the item goes
  in, so new work wakes the consumer.
- **Waiting for room.** A producer that finds the queue full (`Wait` policy) waits on
  `prodCV_` with a 100 ms timeout; the consumer signals it when the queue becomes empty, or
  falls below half while the producer waits.
- **What the timeouts are for.** The consumer pops an item only after processing it. Until
  this change a producer signalled only when the queue was empty: if it found the one item
  that the consumer was processing, it did not signal, and the consumer could pop that item
  and find the queue empty before the push was visible to it, then sleep until its timeout
  (about 50 us). Counters added for the purpose saw this up to 943 times in a
  `threaded_port` run and 908 times in a `latency_threaded` run of 250,000 tuples. Now the
  producer also signals when the queue held one item, and taking `mutexCons_` after the
  push orders it with the consumer, which checks the queue again under the mutex before it
  waits. With two items or more the consumer must process another item before it can find
  the queue empty, which takes far longer than a store takes to become visible; the
  timeouts remain as the backstop for that case. With the change the counters saw at most 3
  timeouts per run that found work, and for all but one per run the producer had signalled
  (the signal arrived as the timer fired). Shutdown and drain broadcast both condition
  variables, so they need no timeout.

## Dynamic threading (`SPL::ScheduledQueue`)

- **Queues.** One `CircularQueue<ScheduledData>` of 1000 items per scheduled input port.
  An `SPSCEnforcer` turns the single-producer, single-consumer ring into one that any
  thread may push to and any scheduler thread may consume from, one at a time on each side:
  a producer lock and a consumer lock, each an atomic flag taken with a compare-and-swap
  (try-lock).
- **Push** (`ScheduledQueue::push`, called through the port's `submit`): take the producer
  lock, copy the tuple or punctuation into the ring, release the lock. If the lock is taken
  or the ring is full, the producer loops in `reSchedule`: it retries the push and, whenever
  it can take the queue's consumer lock, runs up to 250 of the queue's items itself, so the
  PE cannot deadlock when every scheduler thread is blocked on a full queue.
- **Scheduling.** The ports are on a lock-free ring (`_freePorts`). A scheduler thread pops
  a port, tries its consumer lock and, if it gets it and the queue has items, runs up to
  1001 items (each runs the operator, which may push to the next port's queue), releases the
  lock and pushes the port back on the ring. Ports are thus served round robin, and the
  items of one port in order: a single stream keeps its order.
- **Thread count.** `threads=N`, or by default `min(max input ports + 1, logical CPUs)`.
  With `elastic=true` (the default) an adaptation thread wakes every 10 s
  (`ADAPT_PERIOD`), takes the throughput (tuples submitted by all operators) of the last
  period and, alternately:
  - *thread elasticity* (`ElasticThreadAdapter`): more or fewer threads, between `min` and
    `max` (`max(max input ports + 1, logical CPUs)`, or `threads=N` if that is more);
    surplus threads are suspended (`notifySuspended` sets a flag; the thread waits in
    `suspend()` when it next passes the top of its loop) or woken (`notifyWakeup`). An
    increase to a thread count not measured yet adds at most one thread for each CPU that the
    PE left idle in the last period (see *Thread elasticity's limit* below);
  - *queue elasticity* (`ElasticPortAdapter`): turns the queues of chosen operators off
    (the port is then called directly: the producer takes the producer lock and runs the
    downstream operator while it holds it, once the queue has drained) or on again.
  Before adapting it checks that some thread passed through the scheduling loop in the
  period (`someThreadsRunnable`); if none did, all are taken to be blocked inside
  operators, and it adds a thread (`increaseMinThreads`).
- **Waiting for work.** A scheduler thread that finds no work sleeps on its own condition
  variable, first for 1 ns, then 10 ns, ..., 100 us, growing tenfold, without producers
  knowing: in a busy pipeline threads run out of work for microseconds at a time, and a
  sleep of 1 ns, a system call that ends within microseconds, lets the queues fill and be
  run in batches. In `threaded_dynamic` each thread sleeps 17,000 to 30,000 times per run,
  nearly all for 1 ns, a few hundred for 10 ns, and reaches 1 ms 2 to 5 times. From that
  step on the thread puts itself on an idle list and examines every queue under the
  queue's producer lock (waiting for the lock if a push holds it). If no queue has items
  that no other thread is consuming, it waits until a producer wakes it, or for 100 ms.
  A push that queued an item checks the size of the idle list (`_idleCount`, a relaxed
  load, in `SPSCEnforcer::push`) and, if a thread is idle, `push()` takes the most
  recently idle one off the list and signals it. Either the idle thread took a queue's
  producer lock before the producer did, and then the producer's later acquisition of the
  lock makes the thread's entry on the list visible to the producer's check; or the
  producer pushed first, and the thread sees the item. So the producer needs no fence and
  no system call while no thread is idle; a queued push gains a load and a compare. A push
  to a port that elasticity switched to direct calls queues nothing and wakes no one (it
  did in the first version of this change, review found it: with all queues off, as every
  elastic PE starts, each tuple woke a thread that had nothing to do, and throughput fell
  by 84%). Idle threads skip those ports' queues too (they are empty, and their producers
  hold the lock while the downstream operator runs); switching queues on or off wakes
  every idle thread.
- **What the timeouts are for.** The short sleeps batch work (see above, and the
  measurements: waking threads at once, or keeping them polling, halved or cut
  `threaded_dynamic` by a quarter). An idle thread still wakes every 100 ms
  (`IDLE_TIMEOUT`): the runnable check above counts only threads that pass through the
  scheduling loop, and a suspension request is noticed there. Shutdown and the closing of
  the last input port signal every thread's condition variable.
- **Before.** Until this change the sleeps went on growing, 1 ms, 10 ms, then 100 ms
  each, and nothing but suspension and shutdown ended them: new work did not wake the
  threads. After an idle gap the first tuples waited until a thread polled again: in the
  test below, 2.5 to 15 ms at the median and 39 to 47 ms at the 90th percentile, up to
  90 ms; in a pipeline that ran at 27 tuples/s, 5.5 ms at the median.

## Thread elasticity's limit

The logical CPUs (the PE's affinity, or its container's CPU quota) bound the scheduler
threads, but they are not all free for them: sources, threaded ports and PE input ports run on
threads of their own. In `elastic_adapt` (3 CPUs, a source thread that is always busy,
`threads=2`) thread elasticity tried a third scheduler thread at 60 s: four busy threads on
three CPUs, 35-43% less throughput for the 40-50 s until it went back to two.

Since `mod/sched-sharing` the adaptation thread reads the PE's CPU time
(`CLOCK_PROCESS_CPUTIME_ID`, all of its threads) every period (`sampleCPUUsage`), and the
CPUs that it left idle are the PE's CPU budget minus that time per second. The budget
(`processCPUBudget`, `Runtime/Utility/CPUBudget.h`) is the number of CPUs in the PE's
affinity mask, at most its cgroup's CPU quota, and at least 1, and it may be fractional (a
quota of 2.5 CPUs gives 2.5). The quota is the smallest of the quotas of the PE's cgroup and
the cgroups above it, from cgroup v2's `cpu.max` (`docker --cpus`, Kubernetes CPU limits on
current nodes; `max` means none) or cgroup v1's `cpu.cfs_quota_us` / `cpu.cfs_period_us`
(`-1` means none); a cgroup path that is not under the mount, as in a container whose cgroup is
mounted as the root, is read from the mount's root. (`min` and `max` still come from
`getNumberOfLogicalProcessors`, which reads only the v1 quota, as a whole number.)

An increase to a thread count that was not measured yet may add at most one thread for each
idle CPU, counting a CPU from a quarter idle on (`ElasticThreadAdapter::threadLimit`:
`active + floor(idle + 0.75)`, at most `max`). A thread count that was measured, and measured
better, may always be taken again: the adaptation may step down to try fewer threads while
the CPUs are busy (with `threads=8` on two CPUs that a source and a parser keep busy, it goes
from 8 to 6), and must be able to return. The PE's other busy threads count against the
maximum without being named, and so do its scheduler threads while they are busy; a source
that blocks (on I/O, say) counts only for the CPU time it uses. When all scheduler threads are
busy this is the maximum minus the CPUs the other threads keep busy; when they are not, adding
threads cannot help either way, and the throughput trend decides as before. Decreases are
unchanged. The host-wide check that adds threads only while the machine's CPUs are at most 80%
busy (`/proc/stat`, `isCPUUsageAcceptable`) stays; it did not stop the trial in
`elastic_adapt`, where the PE may use 3 of the host's 4 CPUs.

`elastic-thread-adapter-test` (ctest) runs the adapter's decisions with a given throughput and
idle CPU per thread count: the third thread of `elastic_adapt` is not tried while the CPUs are
busy and is with a CPU idle, and the step from 8 to 6 threads is undone although no CPU is
idle. `cpu-budget-test` reads cgroup v1 and v2 quotas from file systems it writes into a
temporary directory.

## Memory layout: what each thread writes

A core that writes a cache line takes it from every other core that holds it, and their next
access to the line misses. Two threads that write different variables on one line (false
sharing) pay this as if they shared the variable. The state that the threads of both models
use for every tuple or batch is laid out so that a line holds what one thread writes, or what
no thread writes once the PE runs, or variables that the same threads use together (64-byte
lines, `SPL::cacheLineSize` in `Runtime/Utility/CacheLine.h`, `alignas`; a class with such
members is allocated aligned, so no other heap block shares its lines):

| state | line | written by | read for every item by |
|---|---|---|---|
| `CircularQueue` (both models) | `head_`, `tail_` | consumer, every pop (`head_`); producer, every push (`tail_`) | both: the producer needs the length, the consumer whether the queue is empty |
| | buffer address, capacity | constructor | both |
| `SPSCEnforcer` (dynamic) | producer lock, queue address | producers, every push | |
| | consumer lock, queue address | consumer, every batch | |
| `ScheduleThread` | its own two lines | the thread: every pass through its loop, every sleep; a producer that wakes it | the thread (suspend and shutdown flags) |
| `ScheduledQueue` | `_queues`, `_freePorts`, shutdown flags | before `start()`; at shutdown | every push and batch |
| | idle list, `_idleCount` | a thread that goes idle or is woken | every push (`_idleCount`) |
| | the rest | adaptation thread, start-up | |
| array of queue addresses (`_queues`) | own block (`CacheLineAllocator`) | before `start()` | every push and batch |
| `ScheduledPort` | own lines | constructor | every push |
| `ActiveQueue` (threaded ports) | policy, sizes, queue address, port, shutdown flags | constructor; at shutdown | producer, consumer |
| | `mutexCons_`, `consCV_` | consumer waiting, producer signalling | |
| | `mutexProd_`, `prodCV_`, `prodWait_` | producer waiting, consumer signalling | consumer (`prodWait_`) |
| | `mutex_`, the `DropFirst` list | producers if the port has several upstream threads; `DropFirst` | |

Shared by necessity, and left so: a queue's indexes, the free-port ring (written by every
scheduler thread), and each ring slot and the tuple it holds, which the producer writes and the
consumer reads (and clears). The indexes stay on one line: each side reads the other's index
for every item, so apart they cost a push and a pop two contended lines instead of one
(measured: `threaded_port` 3-12% slower, `threaded_dynamic` 13% less of a gain). The ring
slots (56-byte `ScheduledData`, 24-byte `Data`) and the slots' tuples (allocated by the
generated tuple class) are not padded: neighbouring slots share lines, which costs only while
the consumer is within a line of the producer, and glibc's `malloc` puts a punctuation
between two slot tuples. The operators' queue metrics already kept their enqueue and dequeue
counters on lines of their own (`OperatorMetricsImpl`).

Until `mod/sched-sharing` each queue's two lock flags and its address shared a line, so the
producer's lock took the line from the consumer that read the address for every item, and
the heap allocator chose the neighbours of these small objects: glibc's `malloc` packs small
blocks behind 16-byte headers, and in two of three starts put the last queue's lock flags on
the line of the array of queue addresses that every push reads. In threaded ports the
mutexes and condition variables shared lines with the members read for every item. Which
lines were shared, before and after, under glibc's allocator and mimalloc, is in
[BENCHMARKS.md](BENCHMARKS.md#result-scheduler-false-sharing).

## Shutdown, final punctuation and consistent regions

Final punctuations, drain, reset and resume markers travel through the same queues as
tuples, in order. When the last input port of the PE has received its final punctuation
(`ScheduledQueue::portClosed`) or the PE shuts down, every scheduler thread is told and
signalled, and leaves its loop; a threaded port's consumer stops when its port is drained
or shut down.

## Test

`tests/runtime/threading` (`make threading-test`, run by the `build` workflow) compiles
three applications and runs them standalone: dynamic threading with three threads,
dynamic threading with elasticity (about 25 s, so that the adaptation runs twice), and
threaded ports in front of two operators. A source sends 300 (elastic: 3000) bursts of 1 to
400 tuples with idle gaps of 0.2, 2 and 20 ms. The sink checks that every tuple arrives
once, in order, with the value the Functor computed, and measures how long the first tuple
of each burst took. The test fails if the 90th percentile of that latency is above 10 ms
in the dynamic model (it is below 100 us now).
