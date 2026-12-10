# Python applications on OSStreams

Status: **in progress** (assessment written; port under way on `mod/python`).

Goal: a developer writes a streaming application in Python with the
`streamsx.topology` API, builds it against OSStreams (Ubuntu 24.04, gcc 13,
C++17, OpenJDK 17, Python 3.12) and runs it standalone and on Kubernetes
with the Helm chart.

## How streamsx.topology works

[streamsx.topology](https://github.com/IBMStreams/streamsx.topology)
(Apache-2.0; last release v2.2.0, commit `20d5179`, archived) has three
parts that a Python application uses:

1. **The `streamsx` Python package** (`opt/python/packages/streamsx` in the
   toolkit, ~21k lines). `Topology`, `Stream.map/filter/for_each/...` build
   an in-memory graph. Callables are serialized with `dill` (lambdas,
   closures and class instances) or referenced by module and name.
   `streamsx.topology.context.submit(ctxtype, topo)` writes the graph as JSON
   and runs **Java**:
   `java -cp <toolkit>/lib/com.ibm.streamsx.topology.jar com.ibm.streamsx.topology.context.local.StreamsContextSubmit <ctxtype> <graph.json>`.
2. **The Java topology library** (`java/`, ~45k lines: the Java Application
   API, the SPL generator, the submission contexts, REST clients). For a
   Python application only the *SPL generator* and the *local contexts* are
   used: `SPLGenerator` turns the JSON graph into an SPL main composite,
   `ToolkitRemoteContext` writes an application toolkit (SPL, `info.xml`,
   the application's Python modules and pickled callables under
   `opt/python/streams`), `InvokeMakeToolkit` indexes it with
   `spl-make-toolkit`, and `InvokeSc` compiles it with `$STREAMS_INSTALL/bin/sc`
   into a `.sab`.
3. **The SPL toolkit `com.ibm.streamsx.topology`**: the C++ primitive
   operators of `com.ibm.streamsx.topology.functional.python` (`Source`,
   `Map`, `Filter`, `FlatMap`, `ForEach`, `Aggregate`, `Split`, `HashAdder`,
   `Punctor`). Their code generator templates (`.cgt`) produce C++ that
   **embeds CPython**: at operator start it `dlopen`s `libpython3.X`, starts
   the interpreter, imports `streamsx` from the bundle
   (`opt/python/packages`) and unpickles the callable. Tuples cross into
   Python as Python objects (pickled between Python operators, `dict` or
   `tuple` for structured schemas).

## What works with OSStreams, and what is tied to IBM Streams services

| Part | Needs | OSStreams |
|---|---|---|
| Python graph API (`Topology`, `Stream`, windows, `parallel`, `split`, `union`, schemas) | Python only | usable |
| SPL generation (`SPLGenerator`, JSON → SPL) | Java, `com.ibm.streams.operator.jar` (version, types) | usable |
| Context `TOOLKIT` (application toolkit) | Java, `spl-make-toolkit` | usable |
| Context `BUNDLE` (compile to `.sab` with local `sc`) | Java, `$STREAMS_INSTALL/bin/sc` | usable after the port (see below) |
| Context `STANDALONE` | builds a standalone bundle, runs it with `java -jar app.sab`: a Streams 4.2+ self-extracting bundle | **no**: OSStreams bundles are not executable jars. A standalone application is `sc -T` and `output/bin/standalone`; replaced by an OSStreams context |
| Context `DISTRIBUTED`, `DISTRIBUTED_TESTER` | a Streams instance: `streamtool submitjob`, or the Streams REST API (Streams 5, Cloud Pak for Data) | **no**: OSStreams has no instance, no `streamtool`, no REST API. Jobs are Kubernetes `Job` resources |
| `STREAMING_ANALYTICS_SERVICE`, `ANALYTICS_SERVICE` | IBM Cloud Streaming Analytics (VCAP credentials, REST) | **no** (service retired) |
| `EDGE`, `EDGE_BUNDLE`, remote build (`BUILD_ARCHIVE` + build service) | Cloud Pak for Data build service and Edge Analytics | **no** |
| `streamsx.rest`, `streamsx.rest_primitives`, `streamsx.build`, `streamsx.service`, `streamsx-streamtool`, `streamsx-sc`, `streamsx-service`, `streamsx-runner` | Streams/CP4D REST endpoints, `requests` | **no** |
| `Stream.view()`, job/metrics access from Python, `SubmissionResult.job` | REST | **no** |
| `streamsx.topology.tester.Tester` | standalone: Java TCP tester (Apache MINA) and Streams' self-executing bundles; distributed: REST metrics | **no** (not ported yet) |
| `Stream.publish()` / `Topology.subscribe()` | SPL `Export`/`Import` | SPL only; dynamic connections between jobs depend on the controller's Import/Export support (not tested yet) |
| Jupyter/DSX helpers (`ipywidgets` progress bar, `cancel_job_button`, `icpd_core`, notebooks in CP4D projects) | Data Science Experience / CP4D | **no** |
| Conda/`pip` dependency packaging (`Topology.add_pip_package`) | `pip` at PE start | not tested |
| Java Application API (`com.ibm.streamsx.topology` Java/Scala) | Java functional operators | out of scope |

## Minimal useful path

```
Python script ──streamsx──▶ graph JSON ──java (SPLGenerator)──▶ application toolkit (SPL + Python code)
     ──sc -a / sc -T──▶ .sab / output/bin/standalone ──▶ standalone process, or
     redis-cli HSET apps + Job CR ──▶ PE pods (streams-runtime image with Python 3.12)
```

What it takes (details in the sections below as the port proceeds):

- Python package on Python 3.12: `imp` and `pkg_resources` are gone,
  `requests` is no longer needed; Java is found through `JAVA_HOME` (an
  OSStreams install has no `$STREAMS_INSTALL/java`).
- Java: the SPL generator and the local contexts compile with `javac --release 17`
  against the OSStreams install (`com.ibm.streams.operator.jar`, Gson and
  API4JSON from `ext/lib`), instead of ant, Nashorn, Scala and checked-in jars.
- C++ operators: CPython 3.12 embedding (library name `libpython3.12.so.1.0`,
  no `m` ABI suffix; Debian/Ubuntu multiarch library directory;
  deprecated initialization calls), gcc 13 / C++17, and the
  `std::auto_ptr` → `std::unique_ptr` change of the runtime API
  (`docs/modernization/API-CHANGES.md` on `mod/cxx-modernize`).
- Images: Python 3.12 headers and `dill` in the builder; `libpython3.12` and
  `dill` in the runtime image the PEs run in.
