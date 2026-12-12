# streamsx.topology for OSStreams

Python application API for OSStreams: write a streaming application in
Python with the `streamsx.topology` API, compile it with `sc` into an
application bundle (`.sab`), and run it standalone or on Kubernetes.

This directory is a vendored, trimmed and ported copy of IBM's
[streamsx.topology](https://github.com/IBMStreams/streamsx.topology)
(Apache-2.0), imported from release **v2.2.0**, commit
`20d5179b` ("version 2.2.0 remove log4j files"), the last release before the
project was archived. See [docs/modernization/PYTHON.md](../../docs/modernization/PYTHON.md)
for what was kept, what was dropped and why, and how to use it.

The commits that add this directory contain the upstream files unmodified;
later commits port them. To see every change made to upstream:

```bash
git log -- contrib/streamsx.topology
git diff ddd0b2d HEAD -- contrib/streamsx.topology   # ddd0b2d: last pristine import
```

`LICENSE` is upstream's Apache License 2.0; the upstream copyright notices
in the source files are kept.

## Build and test

```bash
make python-toolkit   # build.sh: toolkit into $STREAMS_INSTALL/toolkits/com.ibm.streamsx.topology
make python-test      # tests/standalone.sh: samples/pipeline.py -> .sab -> standalone, output checked
tests/e2e/python.sh   # (top level) the sample on a kind cluster with the Helm chart
```

`build.sh` copies the toolkit, compiles the Java SPL generator with
`javac --release 17` against the install's jars (no Maven, no network) into
`lib/com.ibm.streamsx.topology.jar`, and indexes the toolkit with
`spl-make-toolkit`.

## Contents

| Here | Upstream | |
|---|---|---|
| `com.ibm.streamsx.topology/info.xml`, `CHANGELOG.md` | same paths | `info.xml` ported |
| `com.ibm.streamsx.topology/com.ibm.streamsx.topology` | same | SPL types |
| `com.ibm.streamsx.topology/com.ibm.streamsx.topology.functional.python` | same | C++ primitive operators that embed CPython (`Source`, `Map`, `Filter`, `FlatMap`, `ForEach`, `Aggregate`, `Split`, `HashAdder`, `Punctor`) |
| `com.ibm.streamsx.topology/com.ibm.streamsx.topology.python`, `.topic` | same | SPL documentation namespace, `Publish`/`Subscribe` composites |
| `com.ibm.streamsx.topology/opt/python/include`, `codegen` | same | CPython embedding headers and code generation; ported to Python 3.12 and C++17. `TopologySplpyResource.h` is new: it replaces the message set (`impl/nl`, removed) |
| `com.ibm.streamsx.topology/opt/python/packages/streamsx` | same | the `streamsx` Python package, without the REST, service, build, tester and command-line modules |
| `java/src`, `java/runtime/src` | `java/src`, `java/runtime/src` | the 72 Java files of the SPL generator and the local contexts, out of 384 |
| `build.sh`, `samples/`, `tests/` | | OSStreams |

Not imported: the Java and Scala application APIs, upstream's tests,
samples and build (ant, Nashorn, checked-in jars). Removed after the import:
`impl/nl` and `opt/python/templates` (spl-python-extract).
