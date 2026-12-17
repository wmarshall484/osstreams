# mod/width-keep: width changes that keep the running channels (design, phase 1)

Branch `mod/width-keep`, worktree `/home/user/wt/width-keep`, base `origin/modernization`
44ad434. All `file:line` references are to that commit. Paths are abbreviated:

- `ctl/` = `src/java/platform/com.ibm.streams.controller/src/main/java/com/ibm/streams/controller/`
- `sam/` = `src/java/platform/com.ibm.streams.platform/src/main/java/com/ibm/streams/instance/sam/`
- `rt/` = `src/cpp/SPL/Runtime/`, `trans/` = `src/cpp/TRANS/`, `k8s/` = `src/cpp/K8S/`

## 0. Summary

Today a width change resubmits the job. Every channel of the region, the PE that holds the
split and the PE that holds the merge get a new AADL, so they get new pods. Their tuples in
flight and their operators' state are lost.

**Recommendation: option A, a live update.** The controller still builds the new
generation's model as it does today. It then classifies each PE's AADL change instead of
restarting every PE whose AADL hash changed. A PE whose AADL changed only in width-related
ways stays running and is told about the change:

- the new width (`getMaxChannels`);
- the split's added or retired channels;
- the merge's added or removed senders.

New channels start as new PEs. Removed channels are first sealed at the split with a final
punctuation, which drains them into the merge, and are deleted once drained. Anything the
planner does not recognise falls back, PE by PE, to today's restart. Nothing is worse than
today, and the common case keeps every running PE:

- a round-robin or broadcast region fed by a split in another PE;
- legacy fusion, one channel per PE (the autoscaling setup of `autoscale.sh` and
  `parallel.sh`).

Partitioned regions (`partitionBy`) keep today's restart. Moving keys to running channels
would leave their keyed state wrong (75 % of keys move at 3→4, section 6). A follow-up
stage (A3) can replace their channels while the neighbours stay live.

**Size:** large. About 4 kLOC of product code (Java about 2.1k, C++ about 1.9k) and 3.5 to
4 kLOC of tests, e2e and docs. Three stages, A1 to A3 (section 11). Per-tuple changes are
small but touch the split and the transport's write, so the benchmark gate applies, with
two new parallel benchmarks (section 8).

---

## 1. How it works today

### 1.1 Controller: a width change is a resubmission

1. **Request.** `spec.width` of a ParallelRegion (kubectl, the scale subresource, an
   autoscaler, or `PUT /api/state/job/<job>/pr/<alias>/width`) reaches
   `ParallelRegionReconciler.reconcile` (`ctl/crds/prs/ParallelRegionReconciler.java:196-275`).
   - It waits while the job is being submitted (`:206-210`): one change at a time.
   - It applies the first differing region (`:234-274`) through
     `JobLauncher.updateParallelWidth` (`:264-265`).
   - A failed width is remembered in `failedWidths` and not retried (`:242-244`, `:271`).
2. **Refusals.** `JobLauncher.updateParallelWidth` (`ctl/instance/jobs/JobLauncher.java:849-902`)
   refuses widths below 1 and jobs with consistent regions (`:864-870`).
3. **Model.** `JobBridge.updateParallelWidth` (`ctl/instance/jobs/JobBridge.java:151-210`)
   builds the model again:
   - It loads the bundle once and builds a "prior" model at the running widths and a "curr"
     model at the new widths.
   - It calls `transferParallelRegionDifference` (`sam/model/topology/TopologyApplication.java:617`).
     That marks as changed every node of the region, "at least … to change its maxChannels
     number" (`:727-737`), plus every node outside the region that feeds it ("splitters",
     `:785-793`) or that it feeds ("merge points", `:772-780`).
   - It re-fuses with `peIdToOperators`, so PEs keep their IDs.
4. **New generation.** `JobLauncher.update` (`:618-667`) writes generation g+1, status
   `Submitting`, and the annotations from which a restarted controller rebuilds the model:
   widths, region and prior widths (`getGenerationAnnotations`, `:595-616`).
5. **Resources.** `addResources` (`:669-691`) adds config maps, services, …, then PEs.
   `addPes` (`:373-450`):
   - creates PEs that do not exist yet;
   - calls `touchPe` on PEs whose AADL hash is unchanged (`:425-432`);
   - calls `updatePeContentIdAndIncrementLaunchCount` on the others (`:438-449`).
6. **Pod replacement.** `PodStateMachine.onModification(PE)`
   (`ctl/k8s/pods/pes/fsm/PodStateMachine.java:846-861`) deletes the pod and creates a new
   one whenever the content ID or the launch count changes.
7. **Config maps.** Config maps are named per content hash
   (`ctl/k8s/configmaps/ConfigMapFactory.java:132-171`, name lookup at `:167`). The pod mounts
   one by name.
8. **Job state machine.** `JobStateMachine.process`
   (`ctl/crds/jobs/fsm/JobStateMachine.java:293-457`) waits for the counts of the new
   generation. In order, it:
   - waits for the pods (`WAIT_FOR_PODS`, `:363`);
   - deletes the previous generation's PEs (`DELETE_PES`, `:368`), which removes the removed
     channels;
   - deletes the other previous-generation resources, ending with `DELETE_CONFIG_MAPS`
     (`:436`);
   - marks the job `Submitted` (`:453`).
9. **Controller restart mid-change.** `JobLauncher.resume`/`rebuild` (`:1259-1322`,
   `:1183-1210`) rebuild the model from the annotations and add the resources again.
   - PEs of the generation whose content differs from the model are relaunched (`:410-420`).
   - Resources not in the model are deleted (`deleteResourcesNotInModel`, `:1328-1356`).
10. **PE identity.** `PodController` matches a pod to its PE by the content hash. A pod whose
    `content-id` annotation differs from the PE's `spec.contentId` is "out of sync" and its
    phase changes are ignored (`ctl/k8s/pods/pes/PodController.java:108-112`, `:207`, `:323`).
    The relauncher has the same check (`ProcessingElementRelauncher.java:570-587`).

Existing tests assert the restarts: `ParallelRegionsTest.parallelRegionDynamicWidthIncreaseLegacy`
(`src/test/.../instance/ParallelRegionsTest.java:220-325`). KUBERNETES.md documents them
(`docs/modernization/KUBERNETES.md:1885-1941`), and HANDOFF.md lists them as open
(`docs/modernization/HANDOFF.md:245`).

### 1.2 What the AADL of each PE holds, and why it changes

- **Split side.** A split's channels are separate PE output ports: "create PE ports for just
  this connection's channel", one `FusedContainerOutputPort` per parallel channel
  (`sam/model/fuser/FusedContainer.java:384-421`).
  - In the AADL, the upstream operator's output port has a `splitter` with one
    `parallelChannel` per channel (`src/schema/SAM/applicationModel.xsd:1460-1479`).
  - Each inter-PE channel is a PE output port whose `operInstanceConnection` names the
    splitter and channel index, with one static connection to the channel's PE input port.
  - **A width change adds or removes `parallelChannel` elements and PE output ports.**
- **Merge side.** There is one PE input port per operator input port, whatever the number of
  senders (`FusedContainer.java:434-447`).
  - The channels are N static connections of that one port: the
    `staticConnections` of the PE input port (`augmentedApplicationModel.xsd:332-347`) and
    the `interPeConnection` of the operator input port.
  - **A width change adds or removes connections, not ports.**
- **Channels.** Every operator of a channel carries
  `parallelRegions/parallelRegion@localMaxChannels/@globalMaxChannels`
  (`src/schema/SAM/physicalApplicationModel.xsd:36-42`).
  - **A width change changes only these attributes.** Exceptions: strings that the submission
    substituted with `getMaxChannels()` (1.7), and node names in nested regions
    (`TopologyApplication.java:727-737`).
- **Port numbering.** PE port IDs and indexes are assigned in the order of the lowest PE ID
  each port connects to (`sam/model/Pe.java:173-213`).
  - New channel PEs get the highest IDs, so their ports are appended.
  - Removed channels are the highest channel indexes, so their ports are usually last.
  - When they are not, other ports are renumbered. The planner must detect that (4.1).
- **Fused channels.** A split whose channel is in the same PE gets an injected threaded port
  (`FusedContainer.java:506-512`).
  - With `manual`/`automatic` fusion, new channels' operators land in existing PEs, whose
    operator sets change. Those PEs cannot be updated in place.

### 1.3 The PE's model of its ports

- `PEImpl::connectOperatorsToPE` (`rt/ProcessingElement/PEImpl.cpp:1428-1505`) builds one
  `PETransportOPort` per AADL output port.
  - A split port is connected to its splitter channel through a
    `PEOutputPortParallelConnection` (`:1453-1468`).
  - Any other port connects to the operator's `SubmitSignal` (`:1469-1472`).
- Per-port state lives in vectors sized from the AADL at start:
  - `outputPorts_`, `oportBuffers_`, `facadeOPorts_`, `multiThreadedOPorts_`,
    `outputPortToOperPort_`, `autoRetryAfterReconnect_` (`rt/ProcessingElement/PEImpl.h:1387-1460`);
  - the PE metrics block arrays (`rt/ProcessingElement/PEMetricsImpl.cpp:37-67`).
- The hot path indexes them per tuple. `sendMessage` uses `facadeOPorts_[port]` and
  `oportBuffers_[port]` (`PEImpl.h:687-715`). `submitDataToPort` uses
  `multiThreadedOPorts_[port]` (`:967`) and `peMetric_->updateSendCounters(..., port, ...)`
  (`:972`).
- **None of these can grow while tuples flow.**
- `PETransportOPort` (`rt/ProcessingElement/PETransportPorts.cpp:123-157`) uses a **static**
  TCP sender, or a `DynDataSender` for exported ports (`:146-152`).

### 1.4 The split

- **Algorithms** (`rt/Operator/Port/Splitter.h`):
  - `SplitterAlgorithm` keeps `activeChannels_` (`:32-42`).
  - `RoundRobin` does a CAS per tuple on `next_` modulo `activeChannels_` (`:44-66`).
  - `AttributeHash` returns `hash % activeChannels_` (`:74`).
  - `Splitter::split` indexes `_channels[(*_alg)(tuple)]`, or for broadcast loops over
    `_channels.size()` (`:170-181`).
  - Punctuations go to every channel (`:183-190`). `ParallelChannel::submit` fans out to the
    channel's connections and nested splitters (`:203-228`).
  - **`SplitterAlgorithm::setActiveChannels` (`Splitter.cpp:29-33`) exists but has no caller.**
    It is a latent hook for "fewer active channels than built".
- **Construction.** The PE builds splitters from the AADL (`PEImpl.cpp:1280-1290`,
  `createSplitter` `:1295-1365`, `createParallelChannel` `:1367-1406`).
  - The channel count is fixed there: `channelSize = modelChannels.size()` (`:1305`).
  - The round-robin start position is the upstream operator's own channel (`:1337`).
- **Callers.** Splitters are called from `SubmitSignal::submitInternalNoProfile`
  (`rt/Operator/Port/SubmitSignal.h:242-263`), on whatever thread submits.

### 1.5 The merge

- **Final punctuation.** `ProcessSignal` takes `numStaticConnections_` from the operator
  model at construction and initializes `unresolvedFinalPuncts_`, the drain count and the
  reset count from it (`rt/Operator/Port/ProcessSignal.cpp:47-52`; the count is read from the
  AADL in `OperatorInputPortImpl.cpp:75-90`).
  - The port closes when that many final punctuations arrived (`:107-123`).
  - Final punctuations are never propagated in consistent regions (`:111-113`). Drain
    markers are dropped outside them (`:128-140`).
- **Deduplication.** The PE drops duplicate final punctuations per
  (input port, sender PE, operator, port) (`PEImpl.h:661-681`, set `seen_`).
- **Event time.** Watermark receivers build their per-connection table from the AADL
  connections (`rt/Operator/EventTime/WatermarkReceiver.cpp:35-83`; the `eventTime`
  annotation is checked in `EventTimeContextImpl.cpp:251`).
- **Receiver.** The TCP receiver accepts any sender of the same job; with TLS, the job of
  its certificate is checked (`trans/TCPReceiver.cpp:427-443`). It does not check against the
  static list, so **a new channel can connect to a running merge as is.**
- **Connectivity.** The thread seeds its table with the static labels
  (`k8s/K8SConnectivityThread.cpp:49-64`). A static (non-optional) connection that closes
  stays in the table as `CLOSED` (`:159-172`), so the PE reports `Partial` for good. Removed
  channels must be forgotten explicitly.

### 1.6 Dynamic connections (import/export): what is reusable

- **Controller side.** The controller notifies a PE with a UDP datagram to its service, port
  10000 `sys-notifications` (`ctl/k8s/services/ServiceFactory.java:80-85`;
  `ctl/instance/broker/ImportExportCommons.java:135-153`).
- **PE side.** `K8SSubscriptionsThread` (`k8s/K8SSubscriptionsThread.cpp`):
  - polls `GET /api/subscriptions/...` at start and every 60 s (`:123`, `:131-146`);
  - treats the datagram `deadbeef` as "fetch now" (`:169-171`);
  - parses any other datagram as subscriptions (`:172-174`, `:250-262`). An unknown JSON
    there throws (`get_child("exports")`), so **an old PE must never get a new kind of
    datagram.**
- **Applying routes.** `PEImpl::routingInfoNotificationHandler` (`PEImpl.cpp:2092-2188`)
  adds and removes connections on `DynDataSender`, on exported ports only (`:2111-2114`).
  These connections are **optional**:
  - `TCPSenderDynamic::addConnection` creates them with `isRequired() == false`
    (`trans/TCPSenderDynamic.cpp:62-96`);
  - a write to an unconnected optional connection is dropped
    (`trans/TCPConnection.cpp:172-180`);
  - `removeConnection` closes only optional connections (`TCPSenderDynamic.cpp:98-119`, test at `:111`).
- **Not reusable as is for channels.** A channel must not drop tuples while it connects, and
  the split selects a *port* per channel, not a connection. Reusable: the notification
  channel (UDP plus poll), the REST pattern, and the consistent region thread's
  "notification → act → report" shape (`k8s/K8SConsistentRegionThread.cpp:150-175`,
  `:240-300`).

### 1.7 getMaxChannels

- **C++.** `OperatorContextImpl` reads the channel and max-channel vectors once, from the
  operator's `physParallelRegions` in the AADL (`rt/Operator/OperatorContextImpl.cpp:70-85`).
  `getMaxChannels()` multiplies them (`OperatorContextImpl.h:97-104`). SPL's
  `getMaxChannels()` calls it (`rt/Function/SPLFunctions.cpp:471-473`).
- **Java.** `OpInvocationInfo` copies them into final, unmodifiable lists
  (`src/java/spl/com.ibm.streams.operator.impl/.../runtime/api/OpInvocationInfo.java:63-100`).
- **Substituted at submission.** Placement strings and import/export expressions that use
  `getChannel()`/`getMaxChannels()` are substituted at submission (`sam/model/logical/spl/SPLLogicalModel.java:699-745`,
  `PrimitiveOperator.java:182-218`; the compiler stringizes them in
  `src/cpp/SPL/CodeGen/Expression.cpp:3277-3287`). Such a value is part of the AADL or of
  the Export/Import resources, and a live update cannot change it.
- **API documentation.** The API docs promise "the total number of parallel channels for the
  parallel region", not that it is constant
  (`src/java/spl/com.ibm.streams.operator.api/.../OperatorContext.java:396-404`,
  `src/cpp/SPL/include/SPL/Runtime/Operator/OperatorContext.h:124-127`).
- **Precedent for live updates to Java.** The PE already pushes changes to the Java
  operators at runtime (`logLevelUpdate`/`traceLevelUpdate`, `PEImpl.cpp:2564-2581`).

### 1.8 The transport's write path

`TCPConnection::write` takes the connection's mutex for **every** message (`trans/TCPConnection.cpp:786`).
A required connection connects synchronously before writing (`:159-171`), and a closed
connection throws `ConnectionRemoved` (`:834-836`). So every inter-PE tuple already passes a
lock per connection. The scale-down protocol uses that lock to order the final punctuation
after every tuple (4.3).

### 1.9 IBM Streams 4.x

`streamtool updateoperators <job> --force --parallelRegionWidth name=width` (4.2 to 5.x):

- "stops and restarts the operators in the parallel region and their associated PEs" and
  "can result in loss of tuples and operator state information"
  ([4.3 updateoperators](https://www.ibm.com/support/knowledgecenter/en/SSCRJU_4.3.0/com.ibm.streams.ea.doc/streamtool/doc/updateoperators.html)).
- "Both target and collateral operators are fused into new PEs and restarted". Collateral
  operators are those fused with targets or connected through a splitter or merger
  ([Changing parallel region widths in a running job](https://doc.streams.teracloud.com/com.ibm.streams.admin.doc/doc/oppechanges.html)).
- Restrictions:
  - "Only one parallel region width can be modified at a time";
  - not with `fusionType=channelExlocation`;
  - "Consistent regions are not supported in the parallel region, including collateral
    operators";
  - same for checkpointing.
- Neither page documents `getMaxChannels`
  ([dev guide caveats](https://www.ibm.com/support/knowledgecenter/SSCRJU_4.3.0/com.ibm.streams.dev.doc/doc/udpchange.html)).
  Because every operator of the region restarted, every running operator always saw the
  current width, and **the value never changed during an operator's life.**

Our current behaviour is the 4.x behaviour. The compatible semantics to keep:

- one change at a time;
- the consistent region refusal;
- a mode that restarts (`widthChange: Restart`, 4.1) for applications that rely on a
  constant width.

---

## 2. Options

### Option A: live update of split, merge and channels (recommended)

The controller computes the new generation as today, then classifies every PE (4.1):

- **NEW:** the new channels' PEs.
- **REMOVED:** the removed channels' PEs.
- **LIVE:** the PE's AADL differs only by known width deltas.
- **RESTART:** anything else, handled as today.

LIVE PEs keep their pod and launch count, and get the new AADL and the delta through a
controller→PE protocol (section 3).

| | What changes |
|---|---|
| Controller | A planner (AADL classification); a live-change coordinator; a `WAIT_FOR_LIVE` state in the job state machine; PE/pod handling of a content change without relaunch; in-place config map updates for LIVE PEs; REST endpoints; ParallelRegion fields `widthChange` and `maxWidth`; plan persisted in the job's annotation |
| Runtime | Splitter: fixed-capacity channel table and an atomic active count; PE output port tables with spare capacity; adding a channel (port, connect, publish); retiring a channel (deactivate, write final and seal, retire port); merge: adjust expected senders and final counts, connectivity; `getMaxChannels` updated in place (C++ and Java); capability registration; target fetch and ack |
| AADL | No schema change. The controller writes the new generation's AADL as today; LIVE PEs read it at runtime instead of restarting |

### Option B: drain, then restart as today

Before resubmitting, the controller asks the split PE to stop routing into the region,
waits until the channels delivered their queues to the merge, then restarts the same PEs as
today.

- **Saves** only the tuples queued inside the channels and their connections.
- **Still lost:** the split's and merge's PEs restart, so their queues, their state and the
  channels' state are lost.
- **Needs a new punctuation.** The drain cannot use the final punctuation: once every
  channel sent one, the merge operator closes its port and forwards a final punctuation
  downstream (`ProcessSignal.cpp:107-123`). Downstream PEs that keep running would close
  their port for good. The existing drain marker is consistent-region only (`:128-140`).
- **Changes:** a non-final "quiesce" marker in the runtime (consumed by the merge's PE input
  port), a controller wait step, and the restart as today.
- **Size:** small to medium (about 1 kLOC plus tests). It does not meet the goal: the same
  PEs restart and state is still lost.

### Option C: provisioned maximum (active channels)

Build the region at a declared `maxWidth`. The width is the number of *active* channels:
inactive channels have no pod, and their split ports and merge connections are dormant. A
width change within `[1, maxWidth]` activates or deactivates channels; the unused
`setActiveChannels` hook was made for this. The AADLs never change, so no PE is
reclassified.

Costs:

- every job must declare a maximum; changing it is a restart;
- SAM builds the model at `maxWidth`, and the controller creates PEs only for active
  channels: statistics, PE counts and selectors all diverge from the model;
- static connections to absent PEs need "dormant" connections in the transport, or the split
  PE blocks at start;
- Export/Import resources exist for inactive channels;
- the merge must be told the active count at start, a new startup dependency;
- `getMaxChannels` must be overridden by a runtime value anyway;
- scale-down still needs the same drain (4.3).

About as large as A, more invasive in SAM and the job model, and less general.

### Comparison

| | A (live) | B (drain, restart) | C (provisioned max) |
|---|---|---|---|
| PEs restarted by a change | none in the eligible case; RESTART PEs otherwise | split, channels, merge (as today) | none within max |
| Tuples lost | none (scale-up); none if drained in time (scale-down) | in split and merge PEs | none / same drain |
| State kept | split, merge, kept channels | none of these | all |
| Needs a declared max | no (capacity hint only, 4.3) | no | yes |
| Per-tuple changes | split (small), transport write (one branch) | none | split (small), transport |
| Controller complexity | high (planner, protocol) | low | high (model at max) |
| Size | large | small–medium | large |

A's capacity hint borrows C's good idea (spare slots), without building the model at the
maximum.

---

## 3. Protocol between controller and PEs (option A)

### 3.1 Messages

| Direction | Message | Use |
|---|---|---|
| PE → ctl | `PUT /api/state/job/{job}/pe/{pe}/runtime` `{"contentId", "capabilities":["liveWidth/1"], "splitCapacity":{"<regionIndex>":N}}` | At start. `contentId` comes from a new env `STREAMS_PE_CONTENT_ID`, the content the pod was launched with. The controller records it in the PE's status. A PE of an older runtime never calls it, so it is never sent anything new and is always RESTART |
| ctl → PE | UDP datagram `reconfigure` to `<pe-service>:10000` (next to `deadbeef`) | "A target is pending". Sent only to PEs with the capability. Sent again every 5 s while pending. The 60 s poll of the subscriptions thread also checks the target, so a lost datagram costs at most a minute |
| PE → ctl | `GET /api/state/job/{job}/pe/{pe}/target` → `{"changeId":"<gen>","baseContentId","contentId","phase":"prepare\|activate\|retire\|finish","drainTimeoutSeconds","aadl":"<xml>"}` or 204 | The PE fetches the full target AADL and keeps it as its current model. It checks `baseContentId` against what it runs |
| PE → ctl | `PUT /api/state/job/{job}/pe/{pe}/applied` `{"changeId","contentId","phase","result":"applied\|refused","reason"}` | Ack. Idempotent: applying a target already applied answers `applied` |
| PE → ctl | `PUT /api/state/job/{job}/pe/{pe}/drained` | A REMOVED channel: every PE input port processed a final punctuation, and every PE output port submitted one |

All endpoints are `JobScope OWN_JOB` (the job's own token). The AADL carries nothing that
the PE's config map does not already carry. `ApiAuthorizationTest` gets the new rows.

**Why the full AADL, with the delta computed in the PE.** The PE's in-memory model should
equal its config map, which a relaunch reads. The PE recomputes the delta from its running
model and the target with fixed rules (3.3), and refuses anything else. The controller's
planner applies the same rules (4.1), so both sides must agree, and a refusal falls back to
a restart.

### 3.2 Sequencing

The plan is written into the job's `streams.ibm.com/parallelRegionWidthChange` annotation
together with generation g+1, in the same update as today (`JobLauncher.update`, `:618-667`):

```json
{"region": "...", "priorWidths": {...}, "mode": "live",
 "plan": {"live": [..], "restart": [..], "new": [..], "removed": [..], "reasons": {"pe": "..."}}}
```

A restarted controller therefore never has to classify again (3.4).

**Scale-up (w → W):**

1. **Resources.** `addResources`:
   - NEW PEs as today; their pods start, register their input endpoints, and connect their
     outputs to the merge. Nothing flows into them yet.
   - LIVE PEs: their config map is updated in place (same name; new data, content
     annotation and generation label).
   - LIVE PEs: `spec.contentId` := target, plus a `streams.ibm.com/live-content`
     annotation `{"from": old, "changeId", "phase": "prepare"}`, without a launch count
     increment.
   - RESTART PEs as today.
2. **prepare.** Merge PEs and kept channels apply:
   - merge: expect the new senders, i.e. final count += W−w per operator input port, and
     add the connectivity labels;
   - kept channels: `getMaxChannels` := W.
   Ack.
3. **activate.** Split PEs apply, in a worker thread:
   - create the ports in spare slots;
   - connect each one synchronously, as a required static connection, which waits for the
     new channel's endpoint;
   - publish the channels to the splitter (release store of the active count).
   Ack. Before this point nothing is sent to a new channel, and the old channels keep the
   stream going.
4. **Done.** `WAIT_FOR_LIVE` sees every LIVE PE acked. The job continues to `DELETE_PES`,
   then `Submitted`. The region's status width becomes W, and a
   `ParallelRegionWidthChangeSuccess` event says "live: N kept, M started, R restarted
   (reasons)".

**Scale-down (W → w'):**

1. **Resources.** As above. REMOVED channel PEs (previous generation) get
   `streams.ibm.com/draining` with a deadline: the relauncher does not relaunch them, and
   `DELETE_PES` waits for them.
2. **retire (split PEs).** For each removed channel:
   - lower the splitter's active count to w';
   - write a final punctuation and seal the channel's port, under the connection lock (4.3).
   Kept channels apply `getMaxChannels` := w' at the same time. Ack.
3. **Drain.** Each removed channel:
   - processes what it had queued, then the final punctuation;
   - its windows flush, and its operators forward the final punctuation to the merge, whose
     final count drops by one per removed sender;
   - then it reports `drained`.
   The controller waits for all, or for the deadline (default 60 s, `spec.drainTimeoutSeconds`
   of the region).
4. **finish.**
   - Merge PEs forget the removed senders: remove their connectivity labels; for a sender
     whose final never came (crash or timeout), decrement the final count if not in `seen_`.
   - Split PEs retire the sealed ports (close the senders, no reconnect).
   Ack.
5. **Delete.** `DELETE_PES` deletes the removed channels.

Both directions keep today's "one change at a time" (`ParallelRegionReconciler.java:206-210`).

### 3.3 What a PE applies (the delta rules)

Given its running model M and the target T, the PE takes the region index from the change.

1. **Width.** For every operator with `parallelRegion@regionIndex = R`, the new
   `localMaxChannels`/`globalMaxChannels`.
2. **Splits.** For every splitter of region R in an operator output port:
   - channels in T and not in M → add, with the T output port whose
     `operInstanceConnection` names that splitter and channel;
   - channels in M and not in T → retire.
3. **Merges.** For every operator input port, `interPeConnection` entries in T and not in M
   → expect; in M and not in T → forget. Applied to the PE input port's static connections
   and the connectivity labels.

After the delta is applied, the PE keeps T as its model and the old one alive, because
operators hold references into it (`OperatorContextImpl::operModel_`). It acks with T's
content ID. Anything else in T that differs from M → `refused`.

### 3.4 Controller restart, PE failure and lost messages

The table lists each failure point (start → done) and what handles it.

| Failure | What happens | Handling |
|---|---|---|
| Controller stops at any point | Plan is in the job annotation; per-PE `live-content` (with phase), `draining` deadlines, `spec.contentId` targets are in the PE resources | `JobRecovery` → `resume()` takes the plan from the annotation and does not reclassify. `addPes` skips the launch-count bump for LIVE PEs. The coordinator rebuilds its state from the annotations and sends the pending phase again. PEs answer idempotently |
| Datagram lost | — | Resent every 5 s; the PE's 60 s poll checks the target |
| LIVE PE fails before its ack | Pod ends | `PodController`/relauncher accept a pod whose `content-id` equals the PE's `live-content.from` as "this launch" (today a mismatch is ignored, `PodController.java:207`, `:323`). The relaunch mounts the updated config map, so it starts with the target and registers it, which counts as the ack |
| LIVE PE refuses (other delta, base mismatch, no capacity) | `result: refused` | That PE becomes RESTART: launch count +1, roll forward. Event with the reason |
| New channel PE never runs (Pending, crash loop) | Split's `activate` waits on its connect | No loss: the old channels keep running and nothing is routed to the new one. The job stays `Submitting`, as today. Optional (4.6): a later width supersedes a change not yet activated |
| Split PE fails before `retire` | Removed channels never get a final | They drain nothing more. At the deadline they are deleted; their queued tuples are lost, as with any PE failure. Merge forgets them (decrement if no final seen). The split relaunches with the target |
| Split PE fails after `retire` | Removed channels have their final | Drain completes normally; the split relaunches with the target |
| Removed channel PE fails while draining | Not relaunched (`draining`) | Merge forgets it with the decrement; event notes possible loss |
| Merge PE fails mid-change | Relaunch with target | Its counts come fresh from the target AADL |
| Drain deadline passes | — | Delete anyway; `ParallelRegionDrainTimeout` warning event with the region and the PEs |

**Rollback.** There is none as such. A change rolls forward: a failed live step becomes a
restart of that PE. Going back to the old width is just another change, planned against
what the PEs run.

---

## 4. Option A in detail

### 4.1 The planner (controller)

`WidthChangePlanner` (new, `ctl/instance/jobs/`) is a pure function. Its inputs:

- the running AADLs of the current generation (from `cmCache`, as
  `ParallelRegionReconciler.getPeIdToOperatorNames` reads them, `:311-330`);
- the target AADLs of the new model;
- the region and the widths;
- the region's `widthChange` policy;
- each PE's registered capability and split capacity.

**Rules:**

1. **Job-level fallbacks to RESTART** (today's path), each with a reason:
   - **Policy:** `widthChange: Restart`.
   - **Partitioned** (`splitter@kind = Hash`; section 6).
   - **No split:** a parallel source; each channel decides what it reads, through
     `getChannel()`/`getMaxChannels()`.
   - **Nested region**, inside or containing another parallel region: node names and
     splitter indexes change (`TopologyApplication.java:727-737`, phase 3 from `:803`).
   - **Consistent regions:** already refused.
2. **Per-PE classification.** Normalise both AADLs (M and T):
   - zero the max-channel attributes of region R;
   - drop the split channels and PE output ports of region R whose channel index is
     ≥ min(w, W);
   - drop the merge connections from PEs that are channels ≥ min(w, W);
   - drop the AADL-wide attributes a generation may change.
   Then compare the canonical serialisations:
   - **equal → LIVE**, if all of the following hold:
     - the PE advertised `liveWidth/1`;
     - its split capacity holds W;
     - no merge operator of the delta has an `eventTime` annotation (watermark receivers
       are sized from the AADL);
     - no removed channel port has more than one connection (4.3 relies on one);
   - **different → RESTART**, with the first differing path as the reason. This catches:
     - renumbered ports (1.2);
     - fused operator-set changes (4.7);
     - export/placement strings derived from `getMaxChannels()`.
3. PEs only in T are NEW; PEs only in M are REMOVED.

Unit-testable without a cluster (section 9).

### 4.2 Controller changes

- **Resources.**
  - `ParallelRegionSpec` (`ctl/crds/prs/ParallelRegionSpec.java:28-30`, shared with the
    job's `spec.parallelRegions`) gets `widthChange: Auto|Restart` (default `Auto`),
    `maxWidth` (capacity hint) and `drainTimeoutSeconds`.
  - `ParallelRegionStatus` gets `lastChange {mode, restartedPes, reasons, started, completed}`.
  - The CRDs in `deploy/helm/osstreams/crds/` change, and `tests/helm/validate.sh` with them.
- **Job.** `JobLauncher.updateParallelWidth` calls the planner and records the plan.
  `addPes` (`:373-450`) handles LIVE PEs (target content, no bump, in-place config map) and
  REMOVED PEs (`draining`).
- **Live-change coordinator** (new). Sends notifications, tracks phases and acks, watches
  `drained` and deadlines, falls back on refusals, and drives the phase order of 3.2.
- **Job state machine.** A new `WAIT_FOR_LIVE` state between `WAIT_FOR_PODS` and
  `DELETE_PES` (`JobStateMachine.java:363-369`). `DELETE_PES` deletes REMOVED PEs once
  drained or past their deadline.
- **Pods.**
  - `PodStateMachine.onModification(PE)` (`:846-861`) keeps the pod when the content
    changes with `live-content` set and the launch count unchanged.
  - `PodController` (`:108-112`, `:207`, `:323`) and `ProcessingElementRelauncher`
    (`:570-587`) treat `live-content.from` as the pod's content.
  - After the ack, the coordinator patches the pod's `content-id` annotation to the target
    and removes `live-content`.
- **Pod environment.** `PodSpecBuilder` adds `STREAMS_PE_CONTENT_ID`, and
  `STREAMS_PE_SPLIT_CAPACITY` for PEs that hold a split. The capacity default is
  `max(16, 2 × width)` channels, or the region's `maxWidth`. It is recorded in the PE spec,
  so the planner knows whether a scale-up fits.
- **Config maps.** Config maps of LIVE PEs are updated in place, so a running pod never
  mounts a deleted config map.
  - `addConfigMaps` (`JobLauncher.java:204-223`) passes the existing name for LIVE PEs
    instead of `getConfigMapNameForContentId` (`ConfigMapFactory.java:167`).
  - The plan is persisted first, so the old AADL is no longer needed after a restart.
- **Telemetry.** The width-change span (`JobTraces.WIDTH_CHANGE`) gets phase events.

### 4.3 Runtime changes

**Split (per tuple; section 8):**

- `Splitter` keeps `ParallelChannel* _channels` as a fixed-capacity array (capacity from
  `STREAMS_PE_SPLIT_CAPACITY`, else the model's count) and `std::atomic<uint32_t> active_`.
  - Algorithms take `active` from a relaxed load; on x86-64 and aarch64 that is the same
    instruction as today's plain load.
  - Broadcast and punctuation loops are bounded by `active`, so draining channels get
    nothing more.
- `RoundRobin` clamps: when `next_ ≥ active` after a shrink, it restarts at 0. That is one
  compare and a predicted branch, beside the existing CAS.
- Adding channel k:
  1. construct the `ParallelChannel` and its connection;
  2. store it in slot k;
  3. `active_.store(k+1, release)`.
  Readers index only below the active count they loaded, so no barrier is needed to grow.

**PE output port tables:**

- The vectors of 1.3 and the metrics blocks become fixed-capacity arrays, allocated once at
  start with the spare slots.
- The base pointer never changes, and indexing compiles as before (checked with instruction
  counts, section 8).
- A published count, written under the PE's port mutex and read by the metrics,
  connectivity and Prometheus code, replaces `size()`.
- **No allocation per tuple; none on the hot path at all.**

**Retiring a channel without losing or misordering tuples.**

The problem: another thread may have chosen channel k before the active count dropped and
still be about to write.

- Every inter-PE write takes `TCPConnection::mutex_` (1.8).
- The retire step calls a new `TCPConnection::writeAndSeal(final punctuation)`. It writes
  the final punctuation and sets `sealed_` **under that mutex**.
- Every message written before it precedes the final punctuation in the TCP stream.
- A write after it finds `sealed_` (one branch under the existing lock) and throws
  `ConnectionSealed`.
- `PEImpl::submitDataToPort` maps that to a sentinel. `PEOutputPortParallelConnection`
  **re-splits** the tuple among the active channels; for broadcast, the tuple is dropped
  for that channel, since every other channel got it.

Consequences:

- **No tuple is lost and none follows the final punctuation.** No barrier and no new atomic
  per tuple.
- This needs one connection per retired port; the planner checks it.
- A writer blocked in the reconnect loop of a sealed connection must give up: the seal is
  also a flag the loop checks, next to `closed_` (`TCPConnection.cpp:834`).
- Retiring the port later shuts its sender down: no reconnect, removed from connectivity.

Rejected alternative: an RCU-style barrier with `membarrier()`. It costs two thread-local
stores per split call, needs thread registration (Java threads too) and depends on seccomp
allowing the syscall. The lock already exists.

**Merge:**

- `ProcessSignal` gets `addSenders(n)` and `removeSender(stream)` (`fetch_add`/`fetch_sub`
  on `unresolvedFinalPuncts_`, guarded by the PE's `seen_`).
- Removing the last pending sender closes the port, as a final punctuation would.
- Connectivity: `K8SConnectivityThread` gets `expect(label)`/`forget(label)`.

**getMaxChannels:**

- `OperatorContextImpl`'s max-channel values become `std::atomic<int32_t>`; the channel
  index never changes.
- Java: a new `JavaSPLRuntime::parallelWidthUpdate`, like `logLevelUpdate`, sets volatile
  copies in `OpInvocationInfo`.

**K8S layer:**

- `runtime` registration at start.
- A `reconfigure` datagram in the subscriptions thread wakes a new worker thread. It fetches
  the target, applies it with `PEImpl::applyTarget(...)`, and acks. The subscriptions
  thread is never blocked by a connect.
- Drain detection: PE metrics already count final punctuations per port
  (`PEMetricsImpl.cpp:56,64`). When all are in, the PE PUTs `drained`.

**TRANS:**

- `writeAndSeal`, the `sealed_` check, `ConnectionSealed`;
- a way to create and connect a static sender after the PE started (to check: `TCPInstance`
  registers senders for heartbeats);
- retiring a static connection;
- the TLS socket path goes through the same `TCPConnection`.

### 4.4 Width as operators see it (getMaxChannels)

- **Decision:** in a LIVE change, `getMaxChannels()` (SPL, C++ and Java) returns the region's
  current width.
  - Kept channels see it change when their PE applies the change: before new channels are
    activated, or when old ones are retired.
  - New channels start with it.
  - `getChannel()` never changes: removed channels are always the highest indexes.
- **Why not freeze it** at the launch value: channels would disagree, and a relaunch after a
  failure would read the target AADL, giving a third value. A live value is coherent across
  channels within seconds.
- **Difference from Streams 4.x:** the value can now change during an operator's life
  (1.9). The API docs do not promise constancy (1.7). The transient is documented: an
  operator that filters with `hash % getMaxChannels() == getChannel()` in a broadcast region
  can, for a moment, see a gap or an overlap between channels.
- **How an application learns of it:**
  - by calling `getMaxChannels()` again (it is cheap: a relaxed load);
  - a PE log line, and the region's status and event.
  - No callback in this work; one is a possible follow-up (an operator hook), recorded in
    API-CHANGES.md.
- **Compatible mode:** an application whose operators cache the width, or partition work by
  it, sets `widthChange: Restart` and gets 4.x semantics. Parallel sources get them
  automatically (4.1).

### 4.5 Fusion

The planner decides per PE, so there is no special case:

- **Legacy fusion** (each channel in its own PE, as in `parallel.sh` and `autoscale.sh`):
  everything LIVE.
- **Manual or automatic fusion:** with a fixed PE count, new channel operators land in
  existing PEs.
  - Those PEs' operator sets change → RESTART.
  - A PE whose AADL changes only by the allowed deltas (often the source's) stays LIVE.
  - This mirrors 4.x refusing `channelExlocation` and restarting "collateral operators fused
    with targets".
- **Intra-PE channels** (injected threaded ports, `FusedContainer.java:506-512`) are never
  added or removed live: adding one means creating operators in a running PE.

### 4.6 Optional in phase 2: superseding a pending scale-up

If the new channels never run, the user or an autoscaler may ask for another width. Before
`activate` acked, nothing was routed to them. The controller can then:

- plan a new change from what the PEs actually run;
- delete the unactivated PEs;
- revert the merges' expected senders.

Today the request waits for `Submitted`, which never comes. Worth doing if cheap; not
required for the goal.

---

## 5. Consistent regions (still refused)

They are still refused (`JobLauncher.java:864-870`). For the future work item, this design
changes:

1. **Reusable.** The per-PE LIVE/RESTART planner, the target/ack protocol, adding a channel
   to a running split, and the merge's sender accounting.
2. **Draining must change.** The final-punctuation drain cannot be used inside a consistent
   region: final punctuations are not propagated there (`ProcessSignal.cpp:111-113`). Use
   the region's own drain: apply the change at a cut, after a completed checkpoint and
   before the resume.
3. **Marker counts.** The merge's drain and reset marker counts come from
   `numStaticConnections_` (`ProcessSignal.cpp:158-260`). They must change atomically with
   that cut.
4. **Membership.** The consistent region operator's region→PE map (`JobLauncher.getPeToRegionMap`,
   `spec.regions` of PEs) must take new channel PEs live.
5. **Partitioned regions.** At such a cut, keyed state can be checkpointed by all channels and
   restored re-hashed to the new width. That is the real fix for partitioned regions
   (section 6), and the reason to do consistent regions after this work.

---

## 6. Partitioned regions: semantics and evidence

`AttributeHash` sends a tuple to `hash % width` (`Splitter.h:74`). That mapping is a checked
compatibility property: `tools/hashcheck` compares "the channel of 40 tuples in five
`partitionBy` regions" with Streams 6 (`docs/modernization/PORT.md:55-68`).

**Fraction of keys that change channel** with `% n` (uniform hashes; computed by
enumerating residues modulo lcm(w, W)):

| change | keys that move | minimum possible |
|---|---|---|
| 1→2 | 50 % | 50 % |
| 2→3 | 67 % | 33 % |
| 3→4 | 75 % | 25 % |
| 8→9 | 89 % | 11 % |
| 4→2 | 50 % | 50 % |

A minimal-movement mapping (jump or linear hashing) would either:

- route differently from Streams 6 at the submitted width, breaking hashcheck; or
- diverge from `% n` after the first change, with up to 2× imbalance for linear hashing.

Either way, the moved keys' state stays behind on the old channel without state migration.
Moving keys to running channels therefore yields:

- two partial aggregates per moved key;
- stale partitions that are never evicted;
- per-key order lost across the switch.

That is worse than today's honest reset.

**Decision:**

- Partitioned regions keep today's restart in A1/A2. The status and event say "restart:
  partitioned region", and it is documented.
- **Stage A3 (recommended follow-up, same machinery): replace the channels.**
  - The split and merge stay LIVE, so they keep their state and no tuple is lost.
  - All old channels are drained by the final punctuation, which flushes their windows, and
    deleted.
  - A complete new set of channel PEs at the new width starts with empty state.
  - Keys route by `hash % W`, identical to Streams 6 at that width.
  - The channels' keyed state resets as today, with nothing lost and the neighbours
    untouched.
  - Per-key order across the switch is kept only if the split blocks until the old channels
    drained; otherwise it is documented as not kept.
  - The new channels need new PE IDs (re-fuse without the region's operators in
    `peIdToOperators`) and split capacity for w + W ports during the overlap.
- **Real key-preserving rescaling** needs state migration, which belongs to the consistent
  region item (section 5).

---

## 7. Failure handling and rollback

See 3.4. The principles:

- **Level-triggered.** Every PE converges to its target, and every step can be repeated.
- **Persisted.** The plan is in the job annotation; per-PE markers are on the PE resources.
- **Roll forward.** A failed live step becomes a restart of that PE, never a stuck job.
- **No silent loss.** Loss only happens where today's design loses too, and then with an
  event:
  - a PE crash;
  - a drain past its deadline;
  - a split PE that must restart (capacity or refusal), whose removed channels then get no
    final punctuation.

---

## 8. Per-tuple path impact and benchmark gate

**Changes on the per-tuple path:**

1. **`Splitter::split`, `Splitter::submit(Punctuation&)`, `ParallelChannel` loops.** A
   fixed-capacity array instead of a vector, with the same codegen. Loops are bounded by a
   relaxed atomic load instead of `size()`.
2. **`RoundRobin`.** A relaxed load of `active` and one predicted compare for the clamp,
   next to the existing CAS (`Splitter.h:55-58`). `AttributeHash`: a relaxed load.
3. **`PEOutputPortParallelConnection::submit`.** One compare of the return value (the
   sealed sentinel).
4. **`TCPConnection::write` (both overloads).** One load and branch of `sealed_` under the
   existing mutex. This applies to **every inter-PE message**.
5. **PE port tables.** Arrays instead of vectors, indexed identically.

No allocation per tuple, no new atomic RMW, no new lock.

**Gate:**

- **Measurement gap.** No current benchmark has a parallel region
  (`docs/modernization/BENCHMARKS.md:46-59`), and standalone runs cannot exercise PE-to-PE
  TRANS (`:119-134`).
- **New benchmarks.** Add `fused_parallel` (source → `@parallel(width=4)` Functor → sink,
  round-robin) and `fused_parallel_hash` (`partitionBy`) to the `default` set. Fused, they
  exercise the split with injected threaded ports. Both installs build them, so A/B/A works
  from the first run.
- **Runs.**
  - `benchmarks/run.sh` default set, A/B/A in both orders, 5 % plus noise, with the lock
    (BENCHMARKS.md, Comparing and the regression gate);
  - `benchmarks/trans.sh` (transbench, plain and TLS), A/B/A, for item 4;
  - Callgrind: instructions and allocations per tuple for `fused_parallel` and
    `fused_pipeline`.
  - Expected: under 1 % of instructions per tuple and 0 new allocations.
- **Not needed:** the `scheduler` set. Threaded ports, `ScheduledQueue` and elasticity do
  not change.

---

## 9. Tests

**Java (platform-test; at least 498 today).**

- `WidthChangePlannerTest`: classification, from ADL fixtures in the style of `PipelineTest`
  (`src/test/.../instance/sam/PipelineTest.java:171-260`):
  - `apps.parallel.Parallel` legacy: Region2 3→6 and 6→3. Region1 feeds Region2 directly,
    so its channels are splits and Region2's channels are merges. All LIVE, plus NEW or
    REMOVED.
  - Manual fusion: RESTART reasons.
  - Partitioned, broadcast, parallel source, nested (`spl.runtime.udpNestedPEBoundary.adl`),
    event-time merge, `getMaxChannels()` in an export property, renumbered ports, capacity
    exceeded, PE without the capability.
  - New fixtures, compiled with `sc` in the builder and committed like the existing ones:
    a partitioned region, a broadcast region, a parallel source and an event-time merge.
- `LiveWidthChangeTest` (mock instance, like `ParallelRegionsTest`), with a mock PE agent
  that answers the protocol:
  - scale up and down without restarts: `assertPeDidNotRestart` for the split, the merge
    and kept channels, launch count 1, same pod names;
  - NEW PEs; REMOVED PEs deleted after `drained`;
  - drain timeout;
  - refusal → restart;
  - PE failure before ack → relaunch with the target;
  - one change at a time;
  - `Restart` policy unchanged;
  - status and events.
- `ParallelRegionsTest`'s restart assertions (`:220-325`) move to the `Restart` policy and
  the non-eligible cases.
- `ControllerRestartTest`: the controller stops in each phase (prepare, activate, retire,
  drain, finish) → resumed without relaunching LIVE PEs.
- `PodStateMachine`/`PodController`/relauncher: content change with `live-content` keeps
  the pod; a failed pod whose content is `live-content.from` is relaunched.
- `ApiAuthorizationTest`: the new endpoints, own job only (401/403 table).

**C++ (ctest, `src/cpp/SPL/TestSrc/Runtime/`; 55 today, so about 59 after; all under the
sanitizers).**

- `splitter-resize-test`:
  - grow and shrink with round-robin, hash and broadcast;
  - the round-robin clamp;
  - punctuations only to active channels;
  - several submitter threads while channels are added and retired;
  - TSan/ASan clean in the sanitizer CI.
- `transport-seal-test` (next to `TransportReconnectTest.cpp`): a sender and a receiver,
  concurrent writers and `writeAndSeal`. The receiver sees every message written before the
  final punctuation and none after; late writers get `ConnectionSealed`. Plain and TLS.
- `merge-senders-test`: `ProcessSignal` final counts with added and removed senders, removal
  with and without a seen final, closing when the last sender goes.
- `port-table-test`: publishing new port slots while a reader indexes old ones.

**e2e (kind).**

- `parallel.sh`. The application becomes: Beacon → `@parallel` Custom keeping a per-channel
  counter it tags tuples with → sink printing seq, channel, width and counter.
  - Live 2→3 and 3→1. Before and after each change, record
    `{pe, pod UID, launch-count label}` of every PE pod.
    - Pods of the Beacon, the sink and the kept channels must be unchanged, launch count 1.
    - Channel 2 is new and then deleted after `drained`.
  - **No loss:** every Beacon seq from the first to the last minus SLACK printed exactly
    once across all changes. The Beacon never restarts, so there is one run.
  - **State kept:** each kept channel's counter strictly increases across the changes; kept
    channels switch their `width` tag to the new width and never back.
  - The sink's port is not closed by the removed channels' final punctuations: tuples keep
    arriving.
  - A `widthChange: Restart` step still restarts the region (today's path).
  - A partitioned region (second job) shows "restart: partitioned region" in its status and
    event.
  - Existing HPA, `--replicas=0` and REST API steps unchanged.
- `autoscale.sh`.
  - `check_tuples` (`tests/e2e/autoscale.sh:578-601`) reads only the sink's current pod. With
    live changes that pod spans every width, so the check becomes: **one source run across
    all phases**, no duplicates, none missing but the last SLACK; widths per tuple
    non-decreasing in phase 2 and non-increasing in phase 3.
  - Load and Sink pod UIDs unchanged, launch counts 1.
  - The "dip after the restart" disappears. The phase-2 hold window stays valid; KUBERNETES.md
    gets the new timings.
- All other scenarios unchanged; CI e2e-kind: 13 scenarios and the chart.

---

## 10. Documentation

- **KUBERNETES.md:**
  - rewrite "What a width change does" (`:1885-1941`): live path, eligibility, fallbacks and
    reasons, drain, `widthChange`, `maxWidth`, `drainTimeoutSeconds`, getMaxChannels
    semantics;
  - Autoscaling: no dip and no loss, so shorter windows become possible;
  - Controller restarts: live changes.
- **API-CHANGES.md:** `getMaxChannels()` can change at runtime in live mode;
  `widthChange: Restart` for 4.x semantics.
- **HANDOFF.md:** close the autoscaling item (`:245`); open A3 and consistent regions.
- **BENCHMARKS.md:** a result section for the gate.

---

## 11. Recommendation, staging and size

**Option A, in three stages on `mod/width-keep`.** Each stage is mergeable on its own, with
the full CI and benchmark gate on its final SHA.

| Stage | Content | Product LOC | Test/e2e/doc LOC |
|---|---|---|---|
| A1 | Planner, protocol, capability, live **scale-up** (split capacity, add channel, merge senders, getMaxChannels C++/Java), `WAIT_FOR_LIVE`, PE/pod handling, CRD fields, e2e scale-up, new benchmarks | ~2.5k (Java 1.4k, C++ 1.1k) | ~2k |
| A2 | Live **scale-down**: transport seal, re-split, drain/`drained`, retire ports, merge forget, draining PEs and deadlines, e2e scale-down, autoscale.sh | ~1.5k (Java 0.6k, C++ 0.9k) | ~1.5k |
| A3 (follow-up) | Partitioned regions: replace channels with live neighbours | ~0.6k | ~0.6k |

- **Total for A1+A2:** about 4 kLOC product and 3.5 kLOC tests, e2e and docs. Large.
- **Calendar:** multiple sessions, each ending with platform-test, ctest, the sanitizers,
  e2e-kind and a benchmark gate run.
- **Main risk:** the PE-side reconfiguration of a running PE (port tables, transport). It is
  confined by the capacity rule, the refuse-to-restart fallback, and the sanitizer-covered
  tests.

**Points for the reviewer to decide:**

1. `widthChange` default `Auto` (live where eligible), or opt-in?
2. `getMaxChannels` updated in place (recommended) or frozen at launch?
3. Removed channels drain through a **final** punctuation, which flushes their windows and
   runs `onPunct` for final. This is a semantic change from "killed". Alternatively, drop
   windowed state without flushing.
4. Default split capacity `max(16, 2 × width)`, with `maxWidth` to raise it.
5. A3 in this workstream or as a follow-up.

**Verified in the code above:**

- the transport lock per write;
- one PE output port per channel and one PE input port per operator input port;
- port ordering by PE ID;
- final counts from static connections;
- a receiver accepting new same-job senders;
- the subscriptions thread choking on unknown JSON;
- the unused `setActiveChannels`;
- the hashcheck invariant.

**To verify early in phase 2:**

- `TCPInstance` accepting a static sender created after start;
- that no PE code calls `size()` on the port vectors off the hot path without a lock;
- that no PE code reads the AADL after start in a way the model swap would confuse (the
  Java `PEModel` in particular).
