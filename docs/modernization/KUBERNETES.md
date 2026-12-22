# OSStreams on Kubernetes

OSStreams runs SPL applications on Kubernetes through the *instance operator*,
a Java controller (`src/java/platform/com.ibm.streams.controller`). This page
describes how it works, how to deploy it with the Helm chart in
`deploy/helm/osstreams`, the runtime image it needs, and the end-to-end test
that proves an SPL job runs on a current Kubernetes.

What the end-to-end test covers: an SPL job runs on kind with Kubernetes
1.29.14 and 1.37.0 (`tests/e2e/kind.sh`, CI workflow `e2e-kind`), with its
bundle uploaded to the bundle repository.

## Quick start

```bash
make platform runtime BUILD_TYPE=Release     # the install tree
make runtime-image-build BUILD_TYPE=Release  # openstreams/streams-runtime:7.x86_64.release
# make the image available to the cluster (push it to your registry, or
# `kind load docker-image ...`), then:
helm install osstreams deploy/helm/osstreams -n streams --create-namespace \
  --set image.registry=<registry> --set image.repository=<repo>/streams-runtime
```

Submit an application bundle (`sc -M my::Main -a` makes `output/my.Main.sab`):

```bash
kubectl -n streams exec -i deployment/osstreams -c repository -- \
  redis-cli -x HSET apps my.Main.sab < output/my.Main.sab
kubectl -n streams apply -f - <<'EOF'
apiVersion: streams.ibm.com/v1
kind: Job
metadata:
  name: my-app
spec:
  bundle:
    name: my.Main.sab
EOF
kubectl -n streams get streamsjobs,streamspes,pods
```

Delete the `Job` to cancel the application; the controller removes its
processing elements, pods, services and config maps.

## How it works

### Components

| Component | Runs | Image | Entry point |
|---|---|---|---|
| Controller (instance operator) | one pod per namespace (Deployment) | runtime image | `java -cp $STREAMS_INSTALL/system/impl/lib/com.ibm.streams.controller.jar com.ibm.streams.controller.instance.Main` |
| Bundle repository | `redis-server`, a second container of the controller pod | runtime image (has `redis-server`) | `redis-server` |
| Processing element (PE) | one pod per PE, created by the controller | runtime image | `$STREAMS_INSTALL/system/impl/bin/streams-k8s-bootstrap` (shell, `src/cpp/K8S`), which execs `streams-k8s-pe` |
| Consistent region operator | one Deployment per job with consistent regions, created by the controller | runtime image | `java ... com.ibm.streams.controller.consistent.Main` |

The controller is a set of watch-based controllers (vendored microbean
`Controller`/`Reflector`, see [JAVA-DEPS.md](JAVA-DEPS.md)) over the Streams
custom resources, pods, services and config maps of **its own namespace**
(`MY_POD_NAMESPACE`), a job state machine and a pod state machine, and a REST
API (Jersey on the JDK HTTP server) on port 10000 that the PEs call for name
resolution, import/export subscriptions and consistent region state.

Names that are fixed in the code:

- The service `streams-api` in the controller's namespace. PEs and the
  controller reach the REST API as `streams-api.<namespace>:10000` and the
  bundle repository as `streams-api.<namespace>:6379` (`K8SRestClient`,
  `K8S_NameService`, `streams-k8s-bootstrap`, `BundleUtils`). Hence **one
  release per namespace**, and jobs run in the namespace of their controller.
- The controller's container is named `controller`: at start the controller
  reads its own start time from that container's status, to tell events that
  happened before it started.
- The config map `instance-operator-failure-configs` (optional) turns on
  failure injection for tests.

### Custom resources

All in group `streams.ibm.com`, version `v1`, namespaced, with
`x-kubernetes-preserve-unknown-fields` specs (the controller's Java classes
define the fields; `crds/*.yaml` in the chart):

| Kind | Plural (short) | Created by | Purpose |
|---|---|---|---|
| Job | streamsjobs (stj) | user | an application instance: bundle, fusion, PE defaults |
| ProcessingElement | streamspes | controller | one per PE; owns its pod |
| HostPool | streamshostpools | controller | host pools of the application |
| ParallelRegion | streamsprs | controller | widths of parallel regions (editable) |
| Import, Export | streamsimports, streamsexports | controller | dynamic connections between jobs |
| ConsistentRegion, ConsistentRegionOperator | streamscrs, streamscros | controller | consistent regions and their operator |

### Submitting a job

1. A `Job` appears. The controller loads its bundle (`KubernetesBundleLoader`):
   - `spec.bundle.url` empty: from the repository, Redis hash `apps`, field
     `spec.bundle.name`.
   - `spec.bundle.url` set: an HTTP GET (`Accept:
     application/vnd.github.v3.raw`; with `spec.bundle.secret`, the secret's
     `token` key is sent as `Authorization: token ...`), then stored in the
     repository under `spec.bundle.name`. With `pullPolicy: IfNotPresent`
     (the default) a bundle already in the repository is not downloaded again.
2. It reads the ADL from the bundle, fuses the operators into PEs
   (`spec.fusion`: `automatic` sizes by the number of nodes, `manual: N` asks
   for N PEs, `legacy` uses the compiler's partitions) and creates the
   ProcessingElement, HostPool, ParallelRegion, service and config map
   resources, owned by the Job.
3. For every PE it creates a pod (restart policy `Never`; the controller
   restarts PEs itself to count launches), with the PE's AADL in a config map
   at `/etc/config/pe`, the job's configuration at `/etc/config/job`, and
   `STREAMS_*` environment variables. The pod runs as uid 2098, gid 2015.
4. `streams-k8s-bootstrap` fetches the bundle from the repository with
   `redis-cli`, unpacks it with `unzip` and `tar` into `/tmp/assets`, and execs
   `streams-k8s-pe`. The liveness probe checks `/tmp/live`, which the PE
   touches. PEs connect to each other through the services the controller
   creates (port 10000 + input port index), and serve Prometheus metrics on
   port 9696.
5. When all PEs are connected the job's `spec.status` becomes `Submitted`
   (`kubectl get stj` shows it).

### Configuration of the controller

Environment variables (the chart sets them):

| Variable | Default | Meaning |
|---|---|---|
| `MY_POD_NAME`, `MY_POD_NAMESPACE` | required | the controller's pod and namespace (downward API) |
| `STREAMS_RUNTIME_IMAGE` | `$DOCKER_REGISTRY/$DOCKER_NAMESPACE/streams-runtime:7.<build type>` | image of the PE and consistent region operator pods, unless a job sets `spec.processingElement.image` |
| `STREAMS_IMAGE_PULL_POLICY` | `IfNotPresent` | their pull policy unless the job sets `spec.processingElement.imagePullPolicy` or `spec.imagePullPolicy` |
| `STREAMS_SERVICE_ACCOUNT` | unset (namespace default) | service account of the consistent region operator pods |
| `STREAMS_LOG_LEVEL` | `INFO` | log4j level of the controller and the consistent region operators |
| `STREAMS_BUILD_TYPE` | `release` | build type in the default image name (the multi-architecture tag `streams-runtime:7.<build type>`), used only without `STREAMS_RUNTIME_IMAGE`; PEs with `runWithValgrind` then force `debug` |
| `DOCKER_REGISTRY`, `DOCKER_NAMESPACE` | `docker.io`, `openstreams` | the default image name |
| `STREAMS_CHECKPOINT_PATH`, `STREAMS_DATA_PATH` | unset | host paths mounted into every PE at `/checkpoint` and `/data` |

### Permissions

What the controller calls (fabric8 kubernetes-client 7.9, JDK HTTP client):

- In its namespace: get, list, watch, create, update, patch and delete the
  eight Streams resources, pods, services, config maps and deployments
  (apps/v1); create and update events; get secrets (bundle download tokens).
  Owner references set `blockOwnerDeletion`, which needs `update` on
  `<owner>/finalizers` where the `OwnerReferencesPermissionEnforcement`
  admission plugin is on (OpenShift).
- Cluster-wide, read-only: list `customresourcedefinitions` (it looks its
  CRDs up at start and fails fast if one is missing) and list `nodes` (number
  of PEs for automatic fusion; hosts given by IP address).
- The consistent region operator watches ConsistentRegion, PE and pod
  resources of its job; it runs as the controller's service account.
- PEs never call the Kubernetes API: their pods do not mount a service
  account token.

The chart grants exactly this: a Role and RoleBinding in the release
namespace and a read-only ClusterRole. The 2021 templates bound a
ClusterRole with `*` on these resources to the group
`system:serviceaccounts`, i.e. every service account of the cluster.

## Helm chart

`deploy/helm/osstreams` (chart 0.1.0, Kubernetes 1.29 or later, Helm 3 or 4):

- `crds/`: the eight CRDs (apiextensions.k8s.io/v1). Helm installs them before
  the release and never upgrades or deletes them. To update them run
  `kubectl apply -f deploy/helm/osstreams/crds/`. The controller's tests read
  them from here too.
- ServiceAccount, Role/RoleBinding and ClusterRole/ClusterRoleBinding (see
  above).
- Deployment with the `controller` and `repository` containers, one replica
  (`Recreate`: two controllers must never run together), non-root (2098:2015),
  read-only root file system, no capabilities, `RuntimeDefault` seccomp;
  `/tmp` and the repository's `/data` are `emptyDir` volumes (or a
  PersistentVolumeClaim with `repository.persistence.enabled`).
- Service `streams-api` (ports 10000 and 6379).
- Optional: NetworkPolicy (`networkPolicy.enabled`) that admits only pods of
  the namespace to the controller pod; ServiceMonitor
  (`metrics.serviceMonitor.enabled`) for the Prometheus Operator, scraping the
  PE and consistent region operator services; ConfigMap with two Grafana
  dashboards (`metrics.grafanaDashboards.enabled`) for the Grafana sidecar.

Main values (all in `values.yaml`, checked by `values.schema.json`):

| Value | Default | |
|---|---|---|
| `image.registry`, `image.repository`, `image.tag`, `image.pullPolicy` | `docker.io`, `openstreams/streams-runtime`, `7.x86_64.release`, `IfNotPresent` | the runtime image, for every container |
| `controller.image`, `repository.image`, `processingElements.image` | `{}` | per-component overrides of `image` |
| `processingElements.imagePullPolicy` | `IfNotPresent` | `STREAMS_IMAGE_PULL_POLICY` |
| `imagePullSecrets` | `[]` | for the controller pod (jobs set `spec.imagePullSecret`) |
| `controller.logLevel` | `INFO` | |
| `controller.resources`, `repository.resources` | requests 250m/384Mi and 50m/64Mi | |
| `controller.javaOptions` | `-XX:MaxRAMPercentage=75` | `JDK_JAVA_OPTIONS` |
| `controller.checkpointHostPath`, `controller.dataHostPath` | empty | see `STREAMS_CHECKPOINT_PATH` |
| `serviceAccount.create`, `serviceAccount.name`, `rbac.create` | `true`, generated, `true` | |
| `repository.persistence.*` | disabled | keep bundles across controller restarts |
| `networkPolicy.enabled` | `false` | |
| `metrics.serviceMonitor.enabled`, `metrics.grafanaDashboards.enabled` | `false` | |

The prometheus-operator v0.35.0 deployment, Prometheus and Grafana
deployments and NodePort services of the 2021 `templates/metrics` are gone:
install a monitoring stack of your choice (e.g. kube-prometheus-stack) and
turn on the ServiceMonitor and dashboards.

Validation: `tests/helm/validate.sh` runs `helm lint --strict` and renders
three value sets (defaults, every option on, external service account and
claim) for Kubernetes 1.29.0 and 1.37.0, then validates them with kubeconform
in strict mode against the Kubernetes JSON schemas, the Prometheus Operator's
ServiceMonitor schema, and schemas generated from the chart's CRDs (also used
for `deploy/examples` and the test job). The CRDs themselves are checked for
structure there and installed on a real API server by the end-to-end test.

### Pod security

The controller pod, the PE pods and the consistent region operator pods
satisfy the `restricted` Pod Security Standard: uid 2098, `runAsNonRoot`,
`RuntimeDefault` seccomp profile, no privilege escalation, all capabilities
dropped. The exception is a job that asks for `allowPtrace` or
`runWithValgrind` (debugging): its PEs get `SYS_PTRACE` and `SYS_ADMIN` and
no seccomp profile, which needs a `privileged` namespace. PE pods do not
mount a service account token; they never call the Kubernetes API.
`checkpointHostPath`/`dataHostPath` add `hostPath` volumes, which `baseline`
and `restricted` forbid.

### Limitations

- The REST API and the bundle repository have no authentication: anything
  that can reach `streams-api:6379` can replace a bundle, and so run code in
  the PEs. Turn on `networkPolicy.enabled` where the network plugin enforces
  it.
- Bundles uploaded straight to the repository live in its memory unless
  `repository.persistence.enabled`.
- One controller per namespace, one replica.

## Runtime image

`make runtime-image-build BUILD_TYPE=Release` builds
`openstreams/streams-runtime:7.<arch>.<build type>` from the install tree of
the last `make runtime` (target `runtime` of
`docker/images/runtime-modern/Dockerfile`): Ubuntu 24.04, the OpenJDK 17
headless Java runtime (not the JDK: the bootstrap unpacks bundles with
`unzip`), the runtime's shared libraries and
those built from source in the builder image, `redis-server` and
`redis-cli`, and the install tree. No compiler; runs as `streams`
(2098:2015). `make runtime-image-push` pushes it. Nothing publishes it yet.

The `sdk` target of the same Dockerfile is `streams-runtime-modern` (runtime
plus `sc`, `make runtime-modern-image-build`), as before. `kubectl` is in
neither: nothing in the controller or the PEs runs it. The legacy CentOS
runtime image is `make -C docker runtime`.

## End-to-end test

`tests/e2e/kind.sh` (needs docker, kind, kubectl, helm):

1. compiles `tests/e2e/app` (`e2e::Main`: Beacon -> Functor -> Custom, with
   the source and the sink in different PEs) with `sc -a` in the builder
   image;
2. creates a kind cluster, loads the runtime image, labels the namespace with the `restricted` Pod
   Security Standard and installs the chart;
3. stores the bundle in the repository with `redis-cli -x HSET`, applies
   `tests/e2e/manifests/job.yaml` (`fusion.manual: 2`), and waits for the job
   to be `Submitted` and its two PE pods to run;
4. waits for the sink to print 20 tuples (`kubectl logs`), and reads
   `pe_input_n_tuples_processed` from the PEs' metrics through the API
   server's pod proxy: it must be positive, i.e. tuples crossed from one PE
   pod to the other;
5. deletes the job and checks that the controller removes its PEs and pods,
   uninstalls the chart and deletes the cluster.

It adapts the kind configuration to the host: on a cgroup v1 host the
kubelet gets `failCgroupV1: false`, and where a privileged container may not
lower its `oom_score_adj` (some sandboxed Docker hosts), containerd gets
`restrict_oom_score_adj = true`; without it no pod sandbox starts.
Variables: `RUNTIME_IMAGE`, `SAB` (skip the compilation), `CLUSTER` (an
existing cluster is reused and kept), `KIND_NODE_IMAGE`, `NAMESPACE`,
`POD_SECURITY`, `ARTIFACTS`, `TIMEOUT`, `MIN_TUPLES`, `KEEP`. Another
application is tested by setting `SAB` and `JOB`, `JOB_MANIFEST`,
`SAB_NAME` and `SINK_PATTERN` (its job, bundle name and sink output).

On failure it saves `kubectl get/describe`, events, the logs of every
container and `kind export logs` in `build/e2e/diagnostics` and prints their
tails. `KEEP=1` keeps the cluster.

The CI workflow `.github/workflows/e2e-kind.yml` runs on every push and pull
request (except documentation-only changes) and on demand: chart validation,
then a
Release build, the runtime image and, in shards (see
[BUILDING.md](BUILDING.md#continuous-integration)), the end-to-end test on
kind node images 1.37.0 and 1.29.14
(kind, kubectl, helm and kubeconform pinned and checked by sha256);
each shard uploads its logs and diagnostics as the `e2e-kind-<shard>`
artifact, and the workflow fails unless every scenario ran once and passed.
