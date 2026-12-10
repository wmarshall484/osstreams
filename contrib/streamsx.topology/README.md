# streamsx.topology for OSStreams

Python application API for OSStreams: write a streaming application in
Python with the `streamsx.topology` API, compile it with `sc` into an
application bundle (`.sab`), and run it standalone or on Kubernetes.

This directory is a vendored, trimmed and ported copy of IBM's
[streamsx.topology](https://github.com/IBMStreams/streamsx.topology)
(Apache-2.0), imported from release **v2.2.0**, commit
`20d5179b` ("version 2.2.0 remove log4j files"), the last release before the
project was archived. See [docs/modernization/PYTHON.md](../../docs/modernization/PYTHON.md)
for what was kept, what was dropped and why.

The first commit that adds this directory contains the upstream files
unmodified; later commits port them. To see every change made to upstream:

```bash
git log --follow -- contrib/streamsx.topology
git diff <import commit> HEAD -- contrib/streamsx.topology
```

`LICENSE` is upstream's Apache License 2.0; the upstream copyright notices
in the source files are kept.

## Imported from upstream

| Here | Upstream |
|---|---|
| `com.ibm.streamsx.topology/info.xml`, `CHANGELOG.md` | same paths |
| `com.ibm.streamsx.topology/com.ibm.streamsx.topology` | SPL types |
| `com.ibm.streamsx.topology/com.ibm.streamsx.topology.functional.python` | C++ primitive operators that embed CPython (`Source`, `Map`, `Filter`, `FlatMap`, `ForEach`, `Aggregate`, `Split`, `HashAdder`, `Punctor`) |
| `com.ibm.streamsx.topology/com.ibm.streamsx.topology.python` | SPL documentation namespace |
| `com.ibm.streamsx.topology/com.ibm.streamsx.topology.topic` | SPL `Publish`/`Subscribe` composites |
| `com.ibm.streamsx.topology/impl/nl` | operator messages |
| `com.ibm.streamsx.topology/opt/python/{include,codegen,templates}` | CPython embedding headers and code generation templates |
| `com.ibm.streamsx.topology/opt/python/packages/streamsx` | the `streamsx` Python package |
