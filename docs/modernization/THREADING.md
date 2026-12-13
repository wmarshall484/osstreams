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
    `max`; surplus threads are suspended (`notifySuspended` sets a flag; the thread waits in
    `suspend()` when it next passes the top of its loop) or woken (`notifyWakeup`);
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
