# mod/width-keep: width changes that keep the running channels

Branch `mod/width-keep`, worktree `/home/user/wt/width-keep`, base `origin/modernization`
44ad434. `file:line` references are to that commit. Path prefixes:

- `ctl/` = `src/java/platform/com.ibm.streams.controller/src/main/java/com/ibm/streams/controller/`
- `sam/` = `src/java/platform/com.ibm.streams.platform/src/main/java/com/ibm/streams/instance/sam/`
- `rt/` = `src/cpp/SPL/Runtime/`, `trans/` = `src/cpp/TRANS/`, `k8s/` = `src/cpp/K8S/`

**Status.** Revision 2, after the independent design review (REVIEW-1) and the coordinator's
decisions:

- **Built now: A1 only.** Live scale-up, opt-in per region (`widthChange: Live`; the default is
  `Restart`), with a restart fallback.
- **Not built:** scale-down keeps today's restart path, whatever the policy. A2 is only
  outlined (section 7), and A3 (partitioned regions) is a follow-up.
- **Narrowest correct path.** Wherever a case is awkward, it restarts, with the reason in an
  event, instead of being handled live.

## 0. Summary

Today a width change resubmits the job and restarts every PE whose AADL changed:

- the region's channels (`maxChannels`);
- the PE that holds the split (new ports);
- the PE that holds the merge (new connections).

Their tuples in flight and their state are lost (section 1).

**In A1, an eligible scale-up keeps every running PE:**

1. The controller builds the new generation's model as today.
2. It checks, with a normalised AADL comparison and a short list of structural rules (3.1),
   that every PE except the new channels' changes only in those three ways.
3. It then drives the change in four phases (3.2):
   1. **prepare:** the merges expect the new senders;
   2. **create:** the new channels' PEs start;
   3. **activate:** the splits connect to the new channels and only then route to them;
   4. **commit:** the kept channels' `getMaxChannels()` becomes the new width.
4. A change that cannot complete within the activation timeout finishes the restart way.
5. A newer width that arrives before any split activated reverts the change and replaces it.

Anything the planner cannot classify with certainty restarts, as today, with the reason in a
`ParallelRegionWidthChangeRestart` event.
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
- **Receiver.** The TCP receiver accepts a connection from any sender of the same job (with
  TLS, the job of its certificate is checked, `trans/TCPReceiver.cpp:427-443`), but after
  start-up `takeConnections()` (`:1107-1124`) calls `rejectUnexpectedSender()`
  (`:1248-1261`), which closes every *required* connection whose sender label is not in the
  listener's `recipients`. `recipients` is built once, from the AADL's static connections
  (`rt/ProcessingElement/PETransportPorts.cpp:388-395`, copied at `TCPReceiver.cpp:306-307`).
  **A new channel is rejected by a running merge** (review B1; the phase-1 claim here was
  wrong): its handshake is write-only, so it believes it is connected, writes, is closed,
  reconnects, and loses what it wrote in between. A1 adds the new senders to `recipients`
  on the receive-loop thread before anything is routed to them (3.3).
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

A1 implements option A, narrowed after the review (section 3). The comparison below is the
phase-1 one.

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

## 3. A1: live scale-up (implemented)

### 3.1 What goes live and what restarts

**Policy.** `widthChange` is a field of `ParallelRegionSpec`, shared by the ParallelRegion
resource and the job's `spec.parallelRegions`. Its values are `Restart` (the default) and
`Live`. Two more optional fields go with it: `maxWidth` and `activationTimeoutSeconds`.

**The live path is taken only when all of the following hold.** Otherwise the change
restarts, as today, and every rule except the first two names itself in a
`ParallelRegionWidthChangeRestart` event on the job:

1. The region's `widthChange` is `Live`.
2. The width grows. **A narrowing always restarts** in this version.
3. The job has no consistent region (already refused today).
4. **One split, round-robin.** The region has exactly one kind of split, `RoundRobin`:
   - `Hash` (`partitionBy`, section 9) restarts;
   - `Broadcast` restarts.
5. **Not nested.** No operator of the region is in another parallel region.
6. **Fed only by the split** (review S7a). Every input port of every region operator is fed
   only by the region's split or by operators of the same channel:
   - no source in the region (a parallel source restarts);
   - no import, internal Beacon, or input from outside the region.
7. **No Java operator** (an operator with `jvmArguments`) in the region. A running JVM's
   `OperatorContext` keeps its channel values in final fields (section 1.7). Restarting is
   smaller than a JNI update.
8. **Every PE classifies** (3.4) as exactly one of:
   - NEW (only in the new model, and only the new channels' operators);
   - UNCHANGED (same AADL);
   - SPLIT, MERGE or KEPT.
   A PE that is two of SPLIT, MERGE and KEPT restarts. So does any AADL difference the rules
   do not name.
9. **No event-time merge.** No MERGE operator input that a new connection reaches has an
   `eventTime` annotation: watermark receivers are sized from the AADL.
10. **Every SPLIT, MERGE and KEPT PE is ready:**
    - it registered the `liveWidth/1` capability for its current launch (3.3);
    - its pod is Running;
    - it is not waiting in relaunch backoff;
    - its pod's stamps (cluster TLS, the job's API token, data-plane TLS) are the ones the
      controller would give it now (review S7d). This is the same predicate as
      `JobRecovery.relaunchPesOfOtherSettings` (`ctl/instance/jobs/JobRecovery.java:436-510`),
      factored out.
11. **Capacity.** Every SPLIT PE's split capacity (3.5), reported at registration, is at
    least the new width.

**All or nothing.** If any of these fails, the whole change restarts. There is no mix of
live and restarted PEs. A restarted split would connect to the new channels before the
merges expect them, and a restarted kept channel would see the new width before the new
channels are activated (review S6).

**Final punctuation scope (review S7b).** `finalPunctuationPortScope` is compiled into each
operator's code (`src/cpp/SPL/script/impl/bin/SPL/CodeGenHelper.pm:1535-1565`). It is in
neither the ADL nor the AADL, so the controller cannot read it. Rule 6 is what makes it
irrelevant: a new channel is the same operators with the same inputs, all fed from the
split, so it forwards a final punctuation under exactly the scope the old channels use. An
operator with an input from outside the split, the case where a scope could leave a new
channel's final behind, already restarts by rule 6.

**What goes live in practice.** A round-robin `@parallel` region of operators that read only
the split, without Java operators, under any fusion that gives each new channel PEs of its
own. That is legacy fusion, the setup of `parallel.sh`, `autoscale.sh` and the
autoscaling examples. With `manual` or `automatic` fusion, new channel operators join
existing PEs, whose AADLs then differ by more than the named deltas: rule 8 restarts the
change.

### 3.2 Phases

The planner runs in `JobLauncher.updateParallelWidth` (`ctl/instance/jobs/JobLauncher.java:849-902`),
after the model is built. The live plan is written into the job's
`streams.ibm.com/parallelRegionWidthChange` annotation, in the same update that starts
generation g+1: roles per PE, the change ID (= g+1), and the start time.

`addResources` then:

- updates the SPLIT, MERGE and KEPT PEs' config maps **in place**: same name, the new AADL,
  the old one kept under `previous.aadl`, the content annotation and generation label moved;
- sets their `spec.contentId` to the new content, with a `streams.ibm.com/live-change`
  annotation `{changeId, from, applied}` and **without** a launch count increment;
- **defers the NEW PEs.**

Then the live-change coordinator (`ctl/instance/jobs/LiveWidthChanges.java`) drives:

1. **prepare** (MERGE PEs). Each expects the new senders:
   - adds their labels to the receiver's `recipients` (B1, 3.3);
   - adds one expected final punctuation per new `interPeConnection`;
   - adds the new connectivity labels.
2. **create.** Once every MERGE PE acked prepare, the NEW PE resources are created and their
   pods start. Their outputs connect to merges that already expect them.
3. **activate** (SPLIT PEs). Each:
   - creates the new output ports in spare slots;
   - connects them, without blocking heartbeats (S4);
   - only then publishes the new channels to its splitter.
   Nothing is routed to a new channel before this point.
4. **commit** (every SPLIT, MERGE and KEPT PE), once every SPLIT PE acked activate:
   - the PE adopts the new AADL as its base;
   - KEPT channels switch `getMaxChannels()` to the new width now, after activation
     (review S6).
5. **done.** Once every PE acked commit:
   - the pods' content annotation moves to the new content;
   - the `live-change` annotations and `previous.aadl` are removed;
   - a `ParallelRegionWidthChangeLive` event is sent;
   - the job state machine is poked.

A new state `WAIT_FOR_LIVE`, between `WAIT_FOR_PODS` and `DELETE_PES`
(`ctl/crds/jobs/fsm/JobStateMachine.java:363-369`), waits for done. The job then becomes
`Submitted` as today.

**Activation deadline (review S5).** The whole change must reach done within
`activationTimeoutSeconds`: the region's value, else the controller's
`STREAMS_PR_ACTIVATION_TIMEOUT_SECONDS`, else **300 s**. Why 300 s:

- it covers a new pod's scheduling, a cold image pull and the bundle pull;
- it equals the relaunch backoff's 5-minute cap, so a crash-looping PE is caught within one
  backoff;
- it is half a Deployment's default `progressDeadlineSeconds` (600 s);
- an autoscaler is held back at most that long, as by a slow restart today.

On expiry the change **finishes the restart way**:

- create any NEW PE not created yet;
- every PE with a `live-change` annotation whose pod has not committed is relaunched (launch
  count + 1; its spec and config map already hold the new AADL);
- annotations removed, a `ParallelRegionWidthChangeRestart` event ("activation timed out"),
  done.

`WAIT_FOR_PODS` counts pods in any phase (`ctl/k8s/pods/PodStore.java:74-86`), so the job
reaches `Submitted` even when a new pod stays Pending, as today.

**Supersede (review S5).** A newer width asked for while the change runs, before any SPLIT
PE acked activate, supersedes it:

1. MERGE PEs get the phase `revert` (their recipients, expected finals and connectivity
   labels are removed).
2. SPLIT PEs get `revert` too, which cancels a connect in progress. No channel was published.
3. NEW PEs are deleted.
4. Config maps are restored from `previous.aadl`, and `spec.contentId` from `from`.
5. Once every reverted PE acked, the job is resubmitted at once as generation g+2, from the
   prior widths to the newest one. That may be a plain resubmission to the old width, with
   no restart: every AADL equals the running one.
6. The job state machine resets its progress when the generation changes while
   `Submitting`. Today it resets only on Submitted → Submitting,
   `JobStateMachine.java:487-529`.

After a split's activate ack the change can only complete: commit is quick. The newer width
then waits, as today.

**PEs that fail mid-change.** A SPLIT, MERGE or KEPT PE whose pod ends is relaunched as usual.
Its spec and config map already hold the new AADL, so it starts at the target and
registers with that content, which counts as its commit.

- `PodController` and the relauncher accept a pod whose content is the `live-change`'s
  `from` as this launch's. Today they ignore a content mismatch: `PodController.java:207`,
  `:323`; `ProcessingElementRelauncher.java:570-587`.
- A PE that keeps failing is relaunched with the usual backoff until the deadline finishes
  the change.
- A PE already in backoff at planning time restarts the change (rule 10).

**Controller restart mid-change.** Everything is persisted:

- the plan and its start time in the job's annotation;
- each PE's progress in its `live-change` annotation (`applied`);
- the old AADLs in the config maps.

`JobLauncher.resume` rebuilds the model from the annotations as today. `addPes` sees the plan:
no launch bump for live PEs, NEW PEs deferred until prepare is done. The coordinator resumes
from the persisted progress and sends the current phase again. PEs answer idempotently with
their level.

### 3.3 Protocol between controller and PEs

| Direction | Message | Notes |
|---|---|---|
| PE → ctl | `PUT /api/state/job/{job}/pe/{pe}/runtime` `{"launchCount","contentId","capabilities":["liveWidth/1"],"splitCapacity"}` | After the PE's ports are open. `contentId` comes from a new env `STREAMS_PE_CONTENT_ID`, the content the pod was launched with. Stored on the PE as the `streams.ibm.com/runtime` annotation, **valid only while its launch count is the PE's** (review NIT) |
| ctl → PE | UDP datagram `reconfigure` to the PE's service, port 10000 | Only to a PE registered for its current launch. An old runtime would abort on it (`k8s/K8SSubscriptionsThread.cpp:166-175` parses unknown datagrams as JSON). Sent again every 5 s while pending |
| PE → ctl | `GET /api/state/job/{job}/pe/{pe}/target` → `{"changeId","baseContentId","contentId","phase","aadl"}`, or 204 | The PE also asks every 30 s, so a lost datagram costs little. `phase` is one of `prepare`, `activate`, `commit` or `revert` |
| PE → ctl | `PUT /api/state/job/{job}/pe/{pe}/applied` `{"changeId","contentId","phase","result":"applied\|refused","reason"}` | Rejected (409) unless `changeId` and `contentId` are the plan's for that PE (review NIT). `refused` finishes the change the restart way at once |

All endpoints are `JobScope OWN_JOB`. The AADL is what the PE's config map holds already.

**PE side** (`PEImpl::applyWidthChange`, called from a new K8S worker thread, never from the
subscriptions thread). The PE keeps:

- its base, the AADL it launched with or last committed;
- the target;
- its level: none, prepared, activated, committed.

A phase applies everything up to its level, so a split's `activate` also does `prepare`,
which has nothing to do there. Repeating a phase is a no-op. The PE checks:

- that `baseContentId` is its base;
- that the target's output ports extend its own (same IDs and indexes, new ones appended,
  each a channel of a splitter it has);
- that its input ports are the same, with connections only added.

Anything else is `refused`. The controller's normalised comparison (3.4) is the full check;
the PE's is a guard.

- **prepare.**
  - Senders in the target's PE input port static connections that are not in the base are
    added to that port's receiver `recipients`. This goes through a request queue and an
    eventfd that the receive loop reads, so `recipients` is only ever touched on the
    receive-loop thread (B1). The call returns once the loop applied it. The
    unexpected-sender check is unchanged.
  - Each new operator `interPeConnection` adds one expected final punctuation
    (`ProcessSignal::addSenders`, a `fetch_add` on `unresolvedFinalPuncts_`). A port already
    closed (its stream ended) refuses.
  - The connectivity thread is told to expect the new labels.
- **activate.** For each new output port:
  - extend the per-port tables (3.5);
  - create its `PETransportOPort` with a static sender;
  - connect it **before registering it with `TCPInstance`**, so heartbeats and `recheckPeers`
    never wait on it (S4);
  - register it.
  When every new port of a splitter is connected, the splitter gets its new
  `ParallelChannel`s and publishes its count (release store).
  - **Upstream final race (review NIT).** `SubmitSignal::finalMarkerSent_` becomes
    `std::atomic<bool>`, stored seq_cst. The splitter's punctuation loop loads the count
    seq_cst. After publishing, the worker loads the flag seq_cst; if it is set, it sends the
    new channels a final punctuation through `sendFinalPunctMessage`. One side always sees
    the other; a duplicate final is dropped by the merge's `seen_`.
- **commit.** For every operator whose `parallelRegion` max-channel values differ in the
  target, store the new values (atomics in `OperatorContextImpl`). The target becomes the
  base.
- **revert.** Undo prepare: remove the added recipients, expected finals and labels. Stop a
  connect in progress: shut the unpublished port's sender down. Its slot is not reused.
  Refused after activate.

### 3.4 The planner's AADL comparison

`WidthChangePlanner` (pure; unit-tested) parses the running and the new AADL of each PE
(DOM), neutralises the named deltas and compares the canonical serialisations. A PE with
equal AADLs is UNCHANGED. Otherwise it gets exactly one role:

- **KEPT:** only the `localMaxChannels`/`globalMaxChannels` of region R's
  `parallelRegion` elements differ.
- **SPLIT:**
  - the new AADL's output ports are the running ones followed by new ports, each with one
    static connection to a NEW PE, connected to splitter s of region R with a new channel
    index;
  - splitter s's `parallelChannel` list gains exactly those channels.
- **MERGE:**
  - PE input ports are the same;
  - their static connections and the operators' `interPeConnection` lists gain entries,
    all from NEW PEs.

Anything else restarts. Two notes:

- **Port order.** `Pe.java` orders ports by the lowest PE ID they connect to, through a
  `PriorityQueue` without a tie-break (`sam/model/Pe.java:173-209`). Ties could renumber
  ports between two builds of the same model, and so give spurious restarts. A1 adds the
  fused container port index as the tie-break (review NIT).
- **Config maps.** `deleteResourcesNotInModel` (`JobLauncher.java:1328-1356`) compares a
  config map's content with the rebuilt model. A test checks that it never deletes the
  config map that a LIVE pod mounts, mid-change or after a controller restart (review NIT).

### 3.5 Runtime: tables, capacity, and who reads them

**Split capacity.** `STREAMS_PE_SPLIT_CAPACITY` is set on every PE pod:
`max(16, 2 × width, maxWidth)` over the job's regions. At start, a PE with splitters
reserves room in its port tables for every splitter to reach that many channels. It reports
the value at registration, and the planner checks it (rule 11). A scale-up beyond it
restarts.

**Splitter** (`rt/Operator/Port/Splitter.h`):

- `_channels` gets the capacity at construction;
- the channel count and `SplitterAlgorithm::activeChannels_` become `std::atomic<uint32_t>`;
- the algorithms and the broadcast loop load the count with **acquire** (review S1; free on
  x86, one `ldar` on ARM); the punctuation loop loads it **seq_cst** (3.3);
- adding a channel writes the slot, then stores the count with release;
- the count never shrinks in A1, so round-robin needs no clamp.

**PE output-port tables (review S3).** Every per-port table gets the capacity at start, and
a new port is appended under a new `oportsMutex_`; nothing is ever reallocated or swapped.
The hot path keeps indexing the tables' storage directly, through `data()` so that a
`_GLIBCXX_ASSERTIONS` build never reads a size that another thread is writing. Other readers
use a published count or take the mutex. **`peModel_` is not swapped:** its 22 readers keep
the launch model. Readers found at 44ad434, and what each one gets:

| Reader (thread) | Tables | Change |
|---|---|---|
| `sendMessage`/`submitDataToPort`/`sendFinalPunctMessage` (operator threads; `PEImpl.h:687-1005`) | `facadeOPorts_`, `multiThreadedOPorts_`, `oportBuffers_`, `(*outputPorts_)[p]`, `outputPortToOperPort_`, metrics block `p` | reach a new port only through the splitter's acquire; index through `data()` |
| `routingInfoNotificationHandler` (subscriptions thread; `PEImpl.cpp:2092-2188`) | `oportIdToPortIndex_`, `outputPorts_`, `exportedPortsBlockOnCongestion_`, `outputPortToOperPort_` | map lookup under `oportsMutex_`; exported ports are never new |
| `getOutputPortIndex(id)`, `getOutputPortId(i)`, `getNumberOfOutputPorts()` (`PEImpl.h:187`, `:397-431`) | the two ID↔index maps | under `oportsMutex_`; the count from a published atomic |
| `getOutputPortIndex(peOp, oper, opOp)` (`PEImpl.h:1130-1138`; caller `OperatorContextImpl.cpp:100`, at start) | `operPortToOportIndex_` | not extended (it maps an operator port to one PE port; a split's ports overwrite it at start, last one wins); read under `oportsMutex_` |
| `getOutputPortConnections`/`getOutputPortCongestionFactor` (operator-callable; `PEImpl.cpp:2460-2530`), `getCongestionFactors*` (`PETransportPorts.cpp:692-718`) | `outputPorts_` | already under the collection's `statusMutex_` with a bounds check; the append takes `statusMutex_` |
| `getConnectionStates` (connectivity; `PETransportPorts.cpp:721-740`), `shutdown` | `outputPorts_` | under `statusMutex_`; a new port is in the collection before it connects, so shutdown closes it |
| `PEMetricsImpl::getMetrics` (metrics thread; `PEMetricsImpl.cpp:155-200`) | metrics blocks | counts ports by the published count, not by `peModel_` |
| `K8SMetricsThread::collectPEOutputMetrics` (metrics thread; `k8s/K8SMetricsThread.cpp:241-330`) | its label sets | appends label sets for new ports when the count grows |
| `PETransportOPortCollection::open` (start), `isExportedPort` (start) | `autoRetryAfterReconnect_`, `exportedPorts_`, `exportedPortsBlockOnCongestion_` | extended with the new port's values (not exported; auto-retry from its operator, as at start) |

**Merge** (`rt/Operator/Port/ProcessSignal.cpp`). `addSenders(int)` and `removeSenders(int)`
change `unresolvedFinalPuncts_` with `fetch_add`/`fetch_sub`. A revert that brings the count
to 0 closes the port through the normal port path (review NIT). The receiver gets
`addRecipients`/`removeRecipients`, run on its receive loop. The connectivity thread gets
`expect`/`forget`.

**getMaxChannels.** `OperatorContextImpl`'s max-channel values become
`std::atomic<int32_t>`, read relaxed (`OperatorContextImpl.h:97-112`). The channel index never
changes.

### 3.6 Width as operators see it

- **On the live path only,** `getMaxChannels()` (SPL, C++) of a kept channel returns the new
  width from its PE's commit on. That is after the split activated the new channels.
  - A broadcast filter of the form `hash % getMaxChannels() == getChannel()` therefore never
    sees a gap. It can see a moment where two channels both take the new share.
  - New channels start with the new width.
  - `getChannel()` never changes.
- **Values cached at initialisation stay at the old width for good** (review S6): SPL
  `state:` initialisers, C++ constructors, parameters evaluated once.
- **How an application learns of it:** by reading `getMaxChannels()` again, from the PE log
  line, or from the region's status and events. There is no callback.
- **Compatible behaviour.** An application that needs IBM Streams 4.x semantics (a width
  that is constant for an operator's life, section 1.9) keeps the default `Restart`.
  Parallel sources (rule 6) and Java operators (rule 7) always restart.
- These semantics are documented in KUBERNETES.md and in the SPL function docs of
  `getMaxChannels`.

### 3.7 PE IDs (review B5)

New PEs get max(current IDs) + 1 (`sam/model/JobUtils.java:33-66`), so after a narrowing an
ID can come back.

In A1 every narrowing restarts the split, the merges and the kept channels. A reused ID
therefore always meets a merge and a split that started after the PE that last had it was
gone, with empty `seen_` and receiver port data. The e2e cycle 2→3 live, 3→2 restart,
2→3 live (section 5) shows it.

B5 becomes real only with a live narrowing (A2).

## 4. Per-tuple path impact and gate

**Per-tuple changes:**

- **The splitter's count.**
  - round-robin and hash: an acquire load instead of a plain load (the same instruction on
    x86);
  - broadcast and punctuation loops: bounded by the atomic count instead of `size()`;
  - punctuations: seq_cst.
- **`SubmitSignal::finalMarkerSent_`.** The check on every submit becomes a relaxed atomic
  load, the same instruction; the store happens once.
- **PE port tables:** `data()[p]` instead of `[p]`, the same code.

No new lock, no new atomic read-modify-write, and no allocation per tuple.

**Gate (review S8).** Standalone benchmarks have no PE output ports, and `fused_parallel`
would mostly measure the threaded port. A1 adds a harness, `benchmarks/peout`: Splitter →
`PEOutputPortParallelConnection` → `PEImpl::sendMessage` → `TCPSender`, over loopback to a
`TCPReceiver` in the same process. The gate:

- Callgrind instructions per tuple on that harness and on `transbench` (`benchmarks/trans.sh`),
  baseline 44ad434 against the candidate;
- the plain A/B/A of the default set (BENCHMARKS.md);
- with BENCH_RUNNING held, owner line and trap.

## 5. Tests

- **Java** (platform-test, 498 today):
  - `WidthChangePlannerTest`: every rule of 3.1 and every role of 3.4, on the
    `apps.parallel` fixture (Region1: source split, Region2 channels as merges) and new ADL
    fixtures where needed;
  - `LiveWidthChangeTest` (mock instance with a mock PE that answers the protocol):
    - a live scale-up keeps the split, merge and kept PEs' pods and launch counts;
    - NEW PEs are created after prepare;
    - commit after activate;
    - refusal and deadline finish the restart way;
    - supersede reverts and resubmits;
    - a LIVE PE that fails is relaunched at the target;
    - `Restart` and narrowing are unchanged;
  - `ControllerRestartTest`: the controller stops between phases;
  - `ApiAuthorizationTest`: the new endpoints;
  - a `deleteResourcesNotInModel` test.
- **C++ ctest** (55 today), all under both sanitizer builds:
  - `transport-recipients-test`: a new sender is rejected by a running receiver until
    `addRecipients`, then accepted. It fails without the fix;
  - `splitter-grow-test`: channels added while several threads submit, under TSan;
  - `transport-unregistered-connect-test`: heartbeats and `recheckPeers` keep running while a
    new sender waits for a receiver that is not there.
- **e2e:**
  - `parallel.sh`, on a `Live` region whose channels keep a counter:
    - **live 2→3:** the pod UIDs and launch counts of the source, the sink and channels 0 and
      1 are unchanged; every sequence number reaches the sink exactly once; each kept
      channel's counter keeps increasing; kept channels' width tag switches to 3;
    - **then the cycle:** 3→2 (restart), 2→3 (live);
    - the restart path, HPA, refused 0 and REST steps as before.
  - `autoscale.sh`: the sink is read across widths. Its check of one source run without
    duplicates or gaps spans the whole scenario.

## 6. Size

| Part | LOC |
|---|---|
| Controller | about 1.5k (planner, coordinator, REST, state machine and pod handling) |
| Runtime | about 1k (splitter, PE tables, apply, receiver, sender, K8S worker) |
| Tests, e2e, harness, docs | about 2k |
## 7. A2 redesign: live narrowing (not implemented)

Phase 1 proposed to narrow a region live: seal the removed channels at the split with a final
punctuation, let them drain into the merges, and delete them. The review found that protocol
unsafe. The problems, and the shape of a fix for each, are kept here for a later decision.
Nothing of this is built.

- **B2: drained must be confirmed by the receiver.**
  - Problem: the sending PE counts its final punctuation before the write
    (`PEImpl.h:972` vs `:988`), and the write can block holding the connection lock. So a
    removed channel could report "drained" with its final and buffered tuples still unsent,
    and be deleted.
  - Fix: each merge reports that the removed sender's final reached its `seen_`. A removed PE
    is deleted only when all its receivers confirm, or at a deadline.
- **B3: forgetting a sender must be atomic.**
  - Problem: a late final arriving after a deadline-driven `forget` decrements the count a
    second time. The merge port then closes and forwards a final downstream, and the job
    goes silent.
  - Fix: under `finalPunctMutex_`, insert the sender into `seen_` if it is absent and
    decrement only then. Close the sender's connection on the receiver.
- **B4: sealing must not wait on a stuck writer.**
  - Problem: the reconnect loop and `block()` hold the connection mutex. Taking it to seal
    can wait forever on a writer stuck on a dead channel.
  - Fix, a two-phase seal:
    - an atomic `sealing_` flag, set before taking the lock and checked by both loops (the
      stuck writer gives up and re-splits its tuple);
    - `ConnectionSealed` not derived from `ConnectionRemovedException` (`TCPSender.cpp:285-305`
      would delete connections from a data thread);
    - heartbeats skip sealed connections;
    - `draining` set only after the split acks the seal;
    - an ack timeout that falls back to a restart.
- **B5: PE IDs are reused.**
  - Problem: new PEs get max+1, so after 3→2 the next new channel gets the removed one's ID.
    A live merge would still hold that ID in `seen_` and in the receiver's port data.
  - Fix: a per-job high-water mark of PE IDs, persisted in an annotation, or receiver state
    and `seen_` keyed by incarnation and purged when a sender is expected again.
- **B6: fused removed channels.**
  - Problem: a removed channel's operators in a PE that stays (fusion) make that PE restart
    before the seal, and the live split spins on a port that no longer exists.
  - Fix: the planner restarts the split and the merges in that case, or restarts such PEs
    only after the drain.
- **S2: slots are a lifetime budget.**
  - Reusing a sealed slot races with stragglers (a round-robin value computed before the
    shrink). So slots are never reused, and `ParallelChannel`, `PETransportOPort` and
    senders are never freed while the PE runs.
  - A retired sender must keep throwing: after `shutdown()`, `TCPSender::write` drops
    silently (`TCPSender.cpp:289`).
  - Round-robin needs a clamp for a shrunk count.
## 8. Consistent regions (still refused)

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

## 9. Partitioned regions: semantics and evidence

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

