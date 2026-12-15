# Python applications on OSStreams

Status: **working** on `mod/python`. A streaming application written in
Python with the `streamsx.topology` API compiles against OSStreams (Ubuntu
24.04, gcc 13, C++17, OpenJDK 17, Python 3.12) into an application bundle
(`.sab`), runs standalone, and runs on Kubernetes with the Helm chart. CI
checks both (`build.yml`: standalone; `e2e-kind.yml`: kind).

## Quick start

```bash
make builder                                # builder image, with python3-dev and dill
make BUILD_TYPE=Release                     # platform + runtime
make BUILD_TYPE=Release python-toolkit      # toolkits/com.ibm.streamsx.topology in the install
make BUILD_TYPE=Release python-test         # sample -> .sab -> standalone run, output checked
```

Write an application (`contrib/streamsx.topology/samples/pipeline.py` is a
complete one):

```python
from streamsx.topology.topology import Topology
from streamsx.topology import context

def describe(n):                      # a plain function
    return 'n={} square={}'.format(n, n * n)

topo = Topology('Pipeline', namespace='osstreams.sample')
evens = topo.source(lambda: range(20)).filter(lambda n: n % 2 == 0)
evens.map(describe).for_each(print)
context.submit('BUNDLE', topo)        # writes osstreams.sample.Pipeline.sab
```

and build it in the builder (or the `streams-runtime-modern` SDK image) with
the toolkit's package on the path:

```bash
export STREAMS_INSTALL=<install tree>       # e.g. build/install/Streams/6.0.0.0
export PYTHONPATH=$STREAMS_INSTALL/toolkits/com.ibm.streamsx.topology/opt/python/packages
python3 app.py
java -jar osstreams.sample.Pipeline.sab     # standalone; or context.submit('STANDALONE', topo)
```

On Kubernetes the bundle is deployed like any other: store it in the
repository (`redis-cli --tls --cacert /etc/streams/tls/ca.crt -x HSET apps
<name>.sab` in its container, which has the repository's password and CA)
and create a `Job` resource that names it; see
[KUBERNETES.md](KUBERNETES.md#bundle-repository).
`tests/e2e/python.sh` does it end to end on kind.

## How streamsx.topology works

[streamsx.topology](https://github.com/IBMStreams/streamsx.topology)
(Apache-2.0; last release v2.2.0, commit `20d5179`, repository archived) has
three parts that a Python application uses:

1. **The `streamsx` Python package** (`opt/python/packages/streamsx` in the
   toolkit). `Topology`, `Stream.map/filter/for_each/...` build an
   in-memory graph. Callables are serialized with `dill` (lambdas, closures,
   functions of `__main__`, class instances) or referenced by module and
   name. `streamsx.topology.context.submit(ctxtype, topo)` writes the graph
   as JSON and runs **Java**: `StreamsContextSubmit <ctxtype> <graph.json>`
   from the toolkit's `lib/com.ibm.streamsx.topology.jar`.
2. **The Java SPL generator** (`java/` here). `SPLGenerator` turns the JSON
   graph into an SPL main composite; `ToolkitRemoteContext` writes an
   application toolkit (SPL, `info.xml`, the application's Python modules);
   `InvokeMakeToolkit` indexes it with `spl-make-toolkit`; `InvokeSc`
   compiles it with `$STREAMS_INSTALL/bin/sc` into a `.sab`;
   `InvokeStandalone` runs `java -jar <bundle>.sab`.
3. **The SPL toolkit `com.ibm.streamsx.topology`**: the C++ primitive
   operators of `com.ibm.streamsx.topology.functional.python` (`Source`,
   `Map`, `Filter`, `FlatMap`, `ForEach`, `Aggregate`, `Split`, `HashAdder`,
   `Punctor`). Their code generators produce C++ that **embeds CPython**: at
   operator start it `dlopen`s `libpython3.X`, starts the interpreter, runs
   `splpy_setup.py` from the bundle's copy of the toolkit and unpickles the
   callable. Tuples between Python operators are pickled Python objects.

## What works on OSStreams, and what is tied to IBM Streams services

| Part | Needs | OSStreams |
|---|---|---|
| Python graph API (`Topology`, `Stream`, windows, `parallel`, `split`, `union`, schemas) | Python | works (the sample uses source, filter, map, for_each) |
| SPL generation (JSON → SPL) | Java, `com.ibm.streams.operator.jar` | works |
| Context `TOOLKIT` (application toolkit) | Java, `spl-make-toolkit` | works |
| Contexts `BUNDLE`, `STANDALONE_BUNDLE` (`sc` to a `.sab`) | Java, local `sc` | works |
| Context `STANDALONE` | `java -jar app.sab` | works: an OSStreams bundle is an executable jar too (`Main-Class` `...bundle.Standalone`) |
| `DISTRIBUTED`, `DISTRIBUTED_TESTER` | a Streams instance: `streamtool submitjob` or the Streams REST API | **no**: OSStreams has no instance, `streamtool` or REST API. Jobs are Kubernetes `Job` resources; `submit()` raises `ValueError` naming the supported contexts |
| `STREAMING_ANALYTICS_SERVICE`, `ANALYTICS_SERVICE` | IBM Cloud Streaming Analytics (retired) | **no**, removed |
| `EDGE`, `EDGE_BUNDLE`, `BUILD_ARCHIVE` + build service | Cloud Pak for Data build service, Edge Analytics | **no**, removed |
| `streamsx.rest`, `rest_primitives`, `build`, `service`, `st`, the `streamsx-streamtool`/`-sc`/`-service`/`-runner` scripts | Streams/CP4D REST endpoints | **no**, removed |
| `Stream.view()`, `SubmissionResult.job`, job and metrics access from Python | REST | **no**: `job` is `None`; a view raises an error saying OSStreams has no REST API |
| `streamsx.topology.tester.Tester` | Java TCP tester (Apache MINA), REST metrics | **no**, removed; `make python-test` checks the sink's output instead |
| Jupyter/DSX/CP4D helpers (`ipywidgets` progress, `cancel_job_button`, CP4D projects) | DSX/CP4D | **no**, removed |
| `spl-python-extract` (Python functions as SPL operators, `@spl.map` etc.) | its own code generator templates | not ported (out of scope); `streamsx.spl.spl` stays for the decorators' types |
| `Stream.publish()` / `Topology.subscribe()` | SPL `Export`/`Import` | compiles; not tested (needs the controller's import/export) |
| `Topology.add_pip_package`, application modules beside the script | `pip` at PE start; modules in the bundle | not tested |
| Java/Scala Application API | Java functional operators | out of scope, not imported |

## How OSStreams carries the code: a trimmed, vendored copy

`contrib/streamsx.topology/` holds the part of upstream that Python
applications need, imported **unmodified first** and ported in later
commits:

| Commit | Content |
|---|---|
| `57ec6d3` | toolkit and `streamsx` package as in v2.2.0 (pristine) |
| `ddd0b2d` | the 72 Java files (of 384) the SPL generator and local contexts need, found by javac's closure from `StreamsContextSubmit` (pristine) |
| `a664b60` and later | the port |

`git diff ddd0b2d HEAD -- contrib/streamsx.topology` is the whole port:
24 kept files changed (+286/−1473 lines), 50 removed, 4 added.

Why this and not the alternatives:

- **Pinned upstream + patch series** (download v2.2.0 at build time, apply
  `patches/*.patch`). Its advantage is rebasing onto new upstream releases;
  upstream is archived, so there will be none. The build would depend on a
  GitHub tarball that may disappear, the patches would be reviewed as diffs
  of diffs, and most of the 1700+ upstream files (Java API, Scala, tests,
  ant/Nashorn build, checked-in jars) would still be downloaded for nothing.
- **Git submodule or a fork**: another repository to keep (the brief rules
  that out) and the same dead-upstream problem.
- **Vendoring the whole repository**: 10x the code, with its build (ant,
  Nashorn `<script>`, Scala) and jars (old Gson, httpclient, MINA, JAXB)
  that do not build on Java 17 and that OSStreams does not need.

The trimmed copy is 205 files (2.1 MB): the toolkit, the Python package
(~12k lines), the C++ embedding (~8.6k lines) and the Java generator
(~11k lines). Its provenance is in the git history; `LICENSE` (Apache-2.0)
and the upstream copyright headers are kept. It builds without Maven or
network access: `build.sh` compiles the Java with `javac --release 17`
against the jars of the OSStreams install.

## What the port changed

**Python package** (Python 3.12): `pkg_resources` is not installed by
default any more, so versions and distributions come from
`importlib.metadata` and requirement names are parsed with a regular
expression; two docstrings with invalid escapes became raw strings. The
contexts are reduced to those above (`run()` defaults to `STANDALONE`); the
generator is run with `JAVA_HOME/bin/java` (or `java` on `PATH`) and a
classpath of the toolkit jar plus the install's `lib/com.ibm.streams.operator.jar`
and `ext/lib/*` (OSStreams has no `$STREAMS_INSTALL/java`). The toolkit is
found as before when the package is used from inside it, else through
`STREAMSX_TOPOLOGY_TOOLKIT` or `$STREAMS_INSTALL/toolkits/com.ibm.streamsx.topology`.
`dill` is the only dependency (the distribution's `python3-dill`, 0.3.8).

**Java generator** (Java 17): the context factories serve only `TOOLKIT`,
`BUNDLE`, `STANDALONE_BUNDLE` and `STANDALONE`; the instance, REST, cloud
and Edge code and the JSON4J configuration code they used are gone. `sc` and
`spl-make-toolkit` now get `JAVA_HOME` (upstream removed it to force the JVM
bundled with IBM Streams; OSStreams' tools run Java from `JAVA_HOME`).

**C++ operators** (gcc 13, C++17, CPython 3.12):

- `libpython` is found by soname, `libpython3.12.so.1.0`, through the
  dynamic linker, so `PYTHONHOME` is no longer required; when set, its
  `lib`/`lib64` are searched first, for the 3.8+ names (no `m` ABI flag)
  and then the old ones.
- `PySys_SetArgvEx` (deprecated 3.11) and `PyEval_InitThreads` (deprecated
  3.9) are no longer called: since 3.8 `Py_InitializeEx` creates the GIL and
  sets `sys.argv`.
- `_Py_Dealloc`, which `Py_DECREF` calls since Python 3.8, gets a trampoline
  like the other Python functions (`splpy_sym.h`). It was the only Python
  symbol left undefined in the operator libraries (`nm -D --undefined-only`),
  and the PE loads them with `RTLD_NOW`, so no operator could load.
- `PyUnicode_AsUTF8AndSize`'s trampoline had the size as a value instead of
  a pointer (it only worked because both fit one register); fixed.
- `std::tr1::hash<PyObject*>` → `std::hash` (the SPL windows use
  `std::unordered_map`); map and set iteration uses the SPL collections' own
  iterators instead of naming `std::tr1` types.
- The operators do not create output tuples through the `auto_ptr` API, so
  they compile with and without the `unique_ptr` change of
  `mod/cxx-modernize`.

The operators are compiled against the **full** C API of the build's
Python: `splpy_python.h` sets `Py_LIMITED_API` only `#if PY_MAJOR_VERSION ==
3`, which is tested before `Python.h` defines it, so upstream never built for
the stable ABI either. A bundle therefore needs the same Python minor
version (3.12) where it runs, and the same `dill` that pickled the callables:
both images take them from Ubuntu 24.04.

**Toolkit**: the message set (`impl/nl`, XLIFF) is replaced by a
hand-written `TopologySplpyResource.h` with the same six messages and ids,
because OSStreams' `spl-make-resource` cannot build toolkit message sets
(see below). `opt/python/templates` (spl-python-extract) is removed.
`info.xml` describes the OSStreams port.

**Images**: `builder-modern` gains `python3-dev` and `python3-dill` (one last
layer); `runtime-modern` gains `libpython3.12t64` and `python3-dill` in both
targets (about 40 MB) and `python3-dev` in the SDK target.

**Build and tests**: `make python-toolkit` (`contrib/streamsx.topology/build.sh`),
`make python-test` (`contrib/streamsx.topology/tests/standalone.sh`),
`tests/e2e/python.sh` (kind, via `kind.sh`, which now takes `JOB`,
`JOB_MANIFEST`, `SAB_NAME` and `SINK_PATTERN`), and the CI steps.

## Found on the way (OSStreams core, not changed here)

- **`spl-make-resource` cannot build a toolkit's message set**
  (`src/cpp/SPL/script/impl/bin/spl-make-resource`): its classpath names
  `ext/lib/xliff.jar`, which the install does not have; the converter class
  name is doubled (`com.ibm.icu.dev.tool.com.ibm.icu.dev.tool.localeconverter.XLIFF2ICUConverter`);
  `genrb` and `pkgdata` are expected in `/usr/local/bin` (Ubuntu has them
  in `/usr/bin`); and `ext/etc/xliff` (schemas) is missing.
  `spl-make-toolkit` on any toolkit with `<messageSet>` fails with
  `CDISP9211E ... xliff file was not converted`. This port avoids it; other
  toolkits with message sets will hit it.

## Verification

- `make python-toolkit python-test` in the builder image with the two new
  packages: the bundle prints the 10 expected tuples, exit 0.
- The same bundle in the `streams-runtime` image built from this branch
  (non-root, no compiler): same output.
- `tests/e2e/python.sh` on kind (Kubernetes 1.37 node image, chart
  installed, `restricted` Pod Security): two PE pods running, the Python
  sink printing in the pod logs, `pe_input_n_tuples_processed` > 0 (tuples
  crossed between the PEs), job deleted and PEs removed: PASS.
- CI on `mod/python`: `build` and `e2e-kind` (see the workflow runs).

## Limitations and follow-ups

- Python 3.12 only, coupled at build and run time (full C API, `dill`
  pickles). Another Python needs the same version in the builder and the
  runtime image.
- The package is used from the toolkit (`PYTHONPATH`), not installed with
  `pip`; there is no `pyproject.toml` because nothing is published.
- Not tested: windows and `Aggregate`, `parallel`, `split`, publish/subscribe,
  checkpointing, `add_pip_package`, application modules imported from beside
  the script.
- Not ported: the `Tester`, views, `spl-python-extract`, the Java/Scala API.
