# OSStreams on Kubernetes

OSStreams runs SPL applications on Kubernetes through the *instance operator*,
a Java controller (`src/java/platform/com.ibm.streams.controller`). This page
describes how it works, how to deploy it with the Helm chart in
`deploy/helm/osstreams`, the runtime image it needs, and the end-to-end test
that proves an SPL job runs on a current Kubernetes.

Status: an SPL job runs end to end on kind with Kubernetes 1.29.14 and
1.37.0 (`tests/e2e/kind.sh`, CI workflow `e2e-kind`), with its bundle
uploaded to the bundle repository, which wants a password, or pulled from an
OCI registry
(`tests/e2e/oci.sh`); its PEs use the controller's REST API, which wants a
token, each job's PEs their job's own, which reaches that job only (see
[REST API](#rest-api)); both the API and the repository use TLS
only, and a running job with consistent regions goes on, never submitted
again, through the upgrade of a release without TLS, a renewal, a rotation
of the CA and TLS turned off (`tests/e2e/tls.sh`, see [TLS](#tls)); the width of its parallel regions changes
while it runs, through `kubectl scale`, autoscalers and the REST API
(`tests/e2e/parallel.sh`, see
[Parallel regions](#parallel-regions-width-and-autoscaling)), and it survives
restarts of the controller in every phase (`tests/e2e/restart.sh`, see
[Controller restarts](#controller-restarts)); its consistent regions
checkpoint to a persistent volume and reset when a PE fails, without losing
a tuple (`tests/e2e/consistent.sh`, see
[Consistent regions](#consistent-regions)); with the chart's telemetry on,
an OpenTelemetry Collector receives the trace of its submission, of its PEs'
launches and of their requests to the controller, the controller's and the
PEs' metrics and the pods' logs, none of which holds a secret
(`tests/e2e/otel.sh`, see [Telemetry](#telemetry-opentelemetry)). Before this
work no Kubernetes deployment had been tested since 2021.

## Quick start

```bash
make platform runtime BUILD_TYPE=Release     # the install tree
make runtime-image-build BUILD_TYPE=Release  # openstreams/streams-runtime:7.x86_64.release
# make the image available to the cluster (push it to your registry, or
# `kind load docker-image ...`), then:
helm install osstreams deploy/helm/osstreams -n streams --create-namespace \
  --set image.registry=<registry> --set image.repository=<repo>/streams-runtime
```

Submit an application bundle (`sc -M my::Main -a` makes `output/my.Main.sab`;
the bundle repository wants a password, which `redis-cli` in its container
has, and TLS, see [Bundle repository](#bundle-repository)):

```bash
kubectl -n streams exec -i deployment/osstreams -c repository -- \
  redis-cli --tls --cacert /etc/streams/tls/ca.crt -x HSET apps my.Main.sab < output/my.Main.sab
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

Or push the bundle to an OCI registry and name it in the job (see
[Bundle sources](#bundle-sources)):

```bash
cd output
oras push registry.example.com/team/my-app:1.0 \
  my.Main.sab:application/vnd.osstreams.sab.v1+zip
kubectl -n streams apply -f - <<'YAML'
apiVersion: streams.ibm.com/v1
kind: Job
metadata:
  name: my-app
spec:
  bundle:
    url: oci://registry.example.com/team/my-app:1.0
YAML
```

Delete the `Job` to cancel the application; the controller removes its
processing elements, pods, services and config maps.

## How it works

### Components

| Component | Runs | Image | Entry point |
|---|---|---|---|
| Controller (instance operator) | one pod per namespace (Deployment) | runtime image | `java -cp $STREAMS_INSTALL/system/impl/lib/com.ibm.streams.controller.jar com.ibm.streams.controller.instance.Main` |
| Bundle repository | `redis-server` with a password and TLS, a second container of the controller pod | runtime image (has `redis-server`) | `sh -c`, which execs `redis-server -` with the password on its standard input |
| Processing element (PE) | one pod per PE, created by the controller | runtime image | `$STREAMS_INSTALL/system/impl/bin/streams-k8s-bootstrap` (shell, `src/cpp/K8S`), which fetches the bundle (`streams-k8s-bundle-fetch` with TLS) and execs `streams-k8s-pe`; for a bundle from an OCI registry, an init container runs `streams-k8s-bundle-pull` first (see [Bundle sources](#bundle-sources)) |
| Consistent region operator | one Deployment per job with consistent regions, created by the controller (see [Consistent regions](#consistent-regions)) | runtime image | `java ... com.ibm.streams.controller.consistent.Main` |
| Checkpoint cleanup | one Job (batch/v1) per deleted job whose checkpoints are on a persistent volume claim, created by the controller (see [Consistent regions](#consistent-regions)) | runtime image | `/bin/sh -c` (`rm -rf` of the job's directory) |

The controller is a set of watch-based controllers (vendored microbean
`Controller`/`Reflector`, see [JAVA-DEPS.md](JAVA-DEPS.md)) over the Streams
custom resources, pods, services and config maps of **its own namespace**
(`MY_POD_NAMESPACE`), a job state machine and a pod state machine, and a REST
API (Jersey on the JDK HTTP server) on port 10000 that the PEs call for name
resolution, their connectivity and import/export subscriptions; it wants a
token with every request, the instance's or a job's, which reaches its own
job only (see [REST API](#rest-api)), and serves HTTPS only (see
[TLS](#tls)). Each consistent region operator serves a REST API of its own,
for the consistent region state, which wants the instance's token or its
job's, and TLS with a certificate of the operators.

Names that are fixed in the code:

- The service `streams-api` in the controller's namespace. PEs and the
  controller reach the REST API as `streams-api.<namespace>:10000` and the
  bundle repository as `streams-api.<namespace>:6379` (`K8SRestClient`,
  `K8S_NameService`, `streams-k8s-bootstrap`, `RedisBundleRepository`). Hence
  **one release per namespace**, and jobs run in the namespace of their
  controller.
- The service of a job's consistent region operator,
  `streams-<job>-consistentregion-api`, which the PEs reach as
  `streams-<job>-consistentregion-api.<namespace>.svc:10000` (the name that
  the wildcard of the operators' TLS certificate covers).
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
| ProcessingElement | streamspes | controller | one per PE; owns its pod; its launches, and its relaunch backoff (see [PEs that fail](#pes-that-fail)) |
| HostPool | streamshostpools | controller | host pools of the application |
| ParallelRegion | streamsprs (stpr) | controller | width of a parallel region: editable, scale subresource (see [Parallel regions](#parallel-regions-width-and-autoscaling)) |
| Import, Export | streamsimports, streamsexports | controller | dynamic connections between jobs |
| ConsistentRegion, ConsistentRegionOperator | streamscrs (stcr), streamscros | controller | consistent regions (their settings and state) and their operator (see [Consistent regions](#consistent-regions)) |

### Submitting a job

1. A `Job` appears. The controller loads its bundle (`KubernetesBundleLoader`)
   from the bundle repository, an OCI registry or GitHub, and stores what it
   pulls in the repository (Redis hash `apps`) under the bundle's name; see
   [Bundle sources](#bundle-sources). A bundle from a registry pins the job:
   the annotation `streams.ibm.com/bundle` records the digests of the
   manifest and of the bundle. A bundle that cannot be loaded fails
   the submission with a `SubmissionFailed` event on the job that says
   why (`kubectl describe stj <job>`).
2. It reads the ADL from the bundle, fuses the operators into PEs
   (`spec.fusion`: `automatic` sizes by the number of nodes, `manual: N` asks
   for N PEs, `legacy` uses the compiler's partitions) and creates the
   ProcessingElement, HostPool, ParallelRegion, service and config map
   resources, owned by the Job. Before the job gets its ID, the controller
   issues its token for the REST APIs, in a secret the job owns
   (`<job>-api-token-<random>`, which the job's annotation
   `streams.ibm.com/api-token-secret` names, see [REST API](#rest-api)).
3. For every PE it creates a pod (restart policy `Never`; the controller
   restarts PEs itself to count launches, with a backoff when they keep
   failing: see [PEs that fail](#pes-that-fail)), with the PE's AADL in a config map
   at `/etc/config/pe`, the job's configuration at `/etc/config/job`,
   `STREAMS_*` environment variables, `REDISCLI_AUTH`, the bundle
   repository's password, and `STREAMS_API_TOKEN`, the job's token of the
   REST API, as references to their secrets. The pod runs as uid 2098, gid 2015. The pod
   of a job pinned to a bundle of a registry has, instead of `REDISCLI_AUTH`,
   an init container that pulls the bundle by digest into an `emptyDir`
   volume, and `STREAMS_SAB_FILE`, the file it pulled.
4. `streams-k8s-bootstrap` fetches the bundle from the repository with
   `redis-cli` (hash `apps`, field `STREAMS_SAB_NAME`: the bundle's name),
   which authenticates with `REDISCLI_AUTH`; anything but a zip archive (an
   error of Redis such as `NOAUTH`, a missing bundle) stops it with a message
   that says so. With `STREAMS_SAB_FILE` it reads that file instead, and
   needs neither the repository nor its password. It removes `REDISCLI_AUTH`
   from its environment (it keeps
   `STREAMS_API_TOKEN`, which the PE needs), unpacks the
   bundle with `unzip` (or `jar`) and `tar` into `/tmp/assets`, and execs
   `streams-k8s-pe`. The liveness probe checks `/tmp/live`, which the PE
   touches. PEs connect to each other through the services the controller
   creates (port 10000 + input port index), and serve Prometheus metrics on
   port 9696.
5. When all of these resources exist, the pods included, the job's
   `spec.status` becomes `Submitted` (`kubectl get stj` shows it). It does
   not wait for the pods to be scheduled or to run.

### Controller restarts

The controller keeps the state of a submission in memory only. When it
starts (a new controller pod after a crash, a node drain or an upgrade), it
first lists the Streams resources, pods, services and config maps of its
namespace, then resumes the jobs of these lists that have an ID (`spec.id`),
which an earlier controller launched. It waits for every list, however long
it takes (a warning every two minutes names the one missing): from partial
lists it would create PEs and pods that exist. Until a job is resumed, the
widths asked for its parallel regions wait. A job created later is launched
as a new job, even if it has an ID.

- **A running job** (`Submitted`) keeps its PEs and their pods: no PE
  restarts, and launch counts do not change. A job whose bundle comes from a
  registry and that an earlier controller submitted without pinning it is
  pinned now (see [Bundle sources](#bundle-sources), Upgrades). A PE that has no pod for its
  current launch, because the previous controller stopped before it created
  it, gets one. A PE whose pod ended while no controller ran is launched
  again if its restart policy says so, as when the controller sees a pod end;
  a launch is launched again once, whether the new controller sees its pod
  end or finds it ended, and a pod of an earlier launch that ends or goes
  launches nothing. The relaunch backoff goes on (see
  [PEs that fail](#pes-that-fail)): a PE that waited to be launched again is
  launched at the time the previous controller set, and a pod that failed
  while no controller ran counts one more failure in a row. Widths asked for
  while no controller ran are applied then.
- **A job being submitted** (`Submitting`: its first submission or a width
  change) is submitted again with the same generation. The controller builds
  the model of the generation again: from the job's spec for generation 0;
  for a width change, from the widths that the job's annotations
  `streams.ibm.com/parallelRegionWidths` and
  `streams.ibm.com/parallelRegionWidthChange` record and the PE IDs in the
  config maps of the generations, so that PE IDs are the same as before. It
  keeps the PEs, services, config maps and parallel regions of the generation
  that exist, moves those of the previous generation to it, creates the
  missing ones, and deletes those that the model does not have; then the
  submission goes on as the first attempt would. The job keeps its UID, and
  no PE, pod, service or config map exists twice. This loads the bundle
  again: it must still be in the repository, or, for a job pinned to a
  bundle of a registry, in the repository or the registry (by digest, see
  [Bundle sources](#bundle-sources)). Until it can be loaded, the controller
  tries again (after 10 seconds, then less and less often, at least once a
  minute) and reports a `SubmissionFailed` warning event on the job.
- **A job being deleted** is left to its deletion, which the garbage
  collector completes; the controller deletes what is left when the job is
  gone.
- **Job IDs and checkpoints.** Before it launches any job, the controller
  reads the next job ID (the config map `streams-job-ids`) and the records of
  the checkpoints of the jobs; it waits for the API server until it can
  (a warning says why, and it tries again after 1 s, then less and less
  often, at least every 30 s). Job IDs never go back, so a new job never
  gets the ID, and the checkpoint directory, of an earlier one. The
  checkpoints of a running job on a claim are recorded if the previous
  controller did not; those of a job deleted before or while no controller
  ran are deleted once its pods are gone; a cleanup Job that runs, or
  finished meanwhile, is reported (see
  [Consistent regions](#consistent-regions)).
- **The consistent region operator** of a job runs on, and its regions with
  it (see [Consistent regions](#consistent-regions)). If its deployment or
  service is missing (the previous controller stopped after it created the
  ConsistentRegionOperator, before them), the new controller creates them.
- **Job tokens.** Before it serves its REST API, the controller reads the
  token of every job with an ID from the job's secret, so that their PEs
  are accepted from its first request. It creates no secret before it
  serves: a running job that has none (an upgrade to job tokens, a secret
  deleted while no controller ran, a lost annotation) gets a new one in the
  background once the API serves, then its PEs are launched again with it,
  and its consistent region operator replaced (see [REST API](#rest-api)).

A PE's content ID is the SHA-256 of its AADL, so the controller writes an
AADL as the same text in every JVM: with fixed namespace prefixes, declared
in a fixed order on the root element (the JAXB runtime numbered and ordered
them differently from one start to the next, and a resumed submission then
found every PE changed and launched it again).

The pod state machine learns every job when it finds it, so PE pods are
created again after a failure or a width change, and it creates one pod per
launch of a PE however often the job's config maps or host pools are
reported (the first list after a restart reports all of them).

The bundle repository runs in the controller pod: without
`repository.persistence.enabled` a new controller pod starts with an empty
repository (see [Limitations](#limitations)); the PEs of jobs pinned to a
bundle of a registry do not need it. It starts with the controller,
and the controller reaches it through the service, which routes to the pod
once both containers are ready: a new controller waits for it before it
loads the first bundle (see [Bundle repository](#bundle-repository)).
`tests/e2e/restart.sh` deletes the controller pod in each phase (see
[End-to-end test](#end-to-end-test)).

### PEs that fail

PE pods have the restart policy `Never`: when the pod of a PE's current
launch ends, the controller launches the PE again, in a new pod, if the PE's
policy says so (`spec.processingElement` of the job: `restartFailedPod`,
whose default is the PE's `restartable` in SPL, for a pod that fails;
`restartCompletedPod`, default false, for one that completes;
`restartDeletedPod`, default false, for one that is deleted). Each launch
adds one to the PE's `spec.launchCount`.

A PE whose launches keep failing (its bundle is gone from the repository, it
cannot read its checkpoint, it crashes at start) is launched again with a
backoff, as the kubelet restarts a container in `CrashLoopBackOff`:

- after the first failure, at once (a PE that ran well and fails, or whose
  node goes, is back as fast as before);
- after the second failure in a row, in 10 seconds; the delay doubles with
  each failure in a row after it (20 s, 40 s, 80 s, 160 s), up to 5 minutes;
- a launch that ran for 10 minutes ends the series: its failure counts as the
  first again, and the controller forgets the failures of a launch once it
  has run that long. The run time is the PE container's: a pod whose init
  container (the pull of a pinned bundle, see [Bundle sources](#bundle-sources))
  failed did not run, however long the pull took.

These are the kubelet's delays (a launch, which creates a pod and fetches
and unpacks the bundle, costs more than the restart of a container), and
they are not configurable. They bound the load of a PE that cannot start on
the API server, the events and the logs (it was launched some 150 times in 5
minutes without them: now about 7 times in the first 10 minutes, then once
every 5 minutes), and the reset attempts it costs its consistent regions (see
[Consistent regions](#consistent-regions)).

What ends a launch otherwise is no failure, and is not delayed: a deleted pod
(with `restartDeletedPod`, or a pod that ends as it is deleted, an eviction by
`kubectl drain` say), a width change or another generation of the job that
changes the PE (launched at once, and its failures count from 0 again), a
deleted PE (restored and launched at once). A PE whose job, or which, is
being deleted is not launched again. To launch a waiting PE at once, delete
its failed pod.

The state of the backoff is in the PE's spec, so a new controller goes on
where the previous one stopped (see [Controller restarts](#controller-restarts)):
`consecutiveFailures`, the launches in a row that failed, and
`relaunchTime`, when a waiting PE is launched again (UTC, RFC 3339; absent
when it does not wait). A waiting PE keeps its failed pod until then: its log
can be read, and its consistent regions see it unhealthy. The controller
reports each delayed launch with a `BackOff` warning event on the PE and a
line in its log (`launching the PE again in 20 s, at ...`), and checks every
second for the PEs whose time has come.

From the end-to-end test (`tests/e2e/consistent.sh`, a PE whose bundle is
gone):

```bash
$ kubectl -n streams get streamspes
NAME   CONNECTIVITY   LAUNCH   FAILURES   RELAUNCH
cr-0   Full           2        0
cr-3   None           6        4          2026-12-13T14:03:48Z
$ kubectl -n streams get events --field-selector involvedObject.name=cr-3,reason=BackOff
LAST SEEN   TYPE      REASON    OBJECT                   MESSAGE
55s         Warning   BackOff   processingelement/cr-3   2 launches in a row failed, the last one (launch 4, pod cr-3-lcc0u, Failed) after 0 s: launching the PE again in 10 s, at 2026-12-13T14:02:42Z
42s         Warning   BackOff   processingelement/cr-3   3 launches in a row failed, the last one (launch 5, pod cr-3-0lmqj, Failed) after 0 s: launching the PE again in 20 s, at 2026-12-13T14:03:05Z
19s         Warning   BackOff   processingelement/cr-3   4 launches in a row failed, the last one (launch 6, pod cr-3-ktodm, Failed) after 0 s: launching the PE again in 40 s, at 2026-12-13T14:03:48Z
```

Its launches came 2, 4, 18 and 40 seconds after its pod was deleted (the
first two at once: the deletion, then the first failure), the next one 83
seconds after; once the bundle was back in the repository, that launch ran.
`FAILURES` stays at 4 until the PE has run for 10 minutes.

### Bundle repository

The bundle repository is the `redis-server` of the controller pod (container
`repository`), `streams-api.<namespace>:6379`. It holds the bundles in the
hash `apps`, under their names, and in `apps:sources` where the controller
pulled them from; in memory, or in an append-only file on a persistent
volume with `repository.persistence.enabled`.

It speaks TLS only (the chart's default, see [TLS](#tls)): `redis-server`
runs with `port 0` and `tls-port 6379`, with the `tls.crt` and `tls.key` of
the TLS secret; a client in clear gets no answer. With `tls.enabled: false`
it listens in clear on 6379, as before.

It wants a password of every client (Redis `requirepass`). The password is
the key `password` of a secret: `<fullname>-repository`
(`osstreams-repository` for a release named `osstreams`), which the chart
creates with 32 random letters and digits when it is installed and keeps
when it is upgraded (it reads the secret back from the cluster), or the
secret that `repository.auth.existingSecret` names. The clients get it from
the secret:

| Client | Password | TLS |
|---|---|---|
| `redis-server` | `REDISCLI_AUTH` in the `repository` container, which a shell passes to `redis-server -` as configuration on its standard input, hex-escaped: no command line has it | serves the certificate of the files; reads them again when the controller asks (a renewal) |
| `redis-cli` in the `repository` container (`kubectl exec`) | `REDISCLI_AUTH`, which `redis-cli` reads | `--tls --cacert /etc/streams/tls/ca.crt`: it checks the CA, not the name (it dials 127.0.0.1 of its pod) |
| `redis-cli` of the readiness probe | `REDISCLI_AUTH` | `--tls --insecure -h 127.0.0.1`: whether Redis answers on loopback, whatever its certificate's CA (a rotation never makes the pod unready) |
| the controller (Jedis) | `STREAMS_REPOSITORY_PASSWORD`; it sends `AUTH` on every connection | trusts the CA bundle (below) only, and checks that the certificate names `streams-api.<namespace>`; the handshake completes before the password is sent. To have Redis read a renewed certificate it connects to 127.0.0.1 of its pod, trusting any certificate (a loopback connection: no one in between) |
| the PEs' bootstrap | `REDISCLI_AUTH` in the PE pod: a `secretKeyRef` to the secret that `STREAMS_REPOSITORY_SECRET` names; the bootstrap removes it from the environment before it starts the PE, so the application does not have it. Not in the PE pods of jobs pinned to a bundle of a registry, which do not use the repository | `streams-k8s-bundle-fetch`, the controller's client (Java, in the runtime image): the CAs of `STREAMS_TLS_CA_FILE` (the CA bundle that the controller publishes in the config map `streams-tls-ca-bundle`, which the PE pod mounts) and the name `streams-api.<namespace>`; it streams the bundle to a file. `redis-cli` checks the CA but not the name, so the bootstrap uses it only without TLS |

The password is in no pod's arguments and no pod spec (they refer to the
secret), no Streams resource, no event and no log. A client without it gets
`NOAUTH Authentication required.` for every command.

Bundles in the repository, with the `redis-cli` of its container (without
TLS, leave out `--tls --cacert ...`):

```bash
cli="redis-cli --tls --cacert /etc/streams/tls/ca.crt"
kubectl -n streams exec -i deployment/osstreams -c repository -- \
  $cli -x HSET apps my.Main.sab < output/my.Main.sab     # store
kubectl -n streams exec deployment/osstreams -c repository -- \
  $cli HKEYS apps                                        # list
kubectl -n streams exec deployment/osstreams -c repository -- \
  $cli HDEL apps my.Main.sab                             # remove
```

From outside the pod, give `redis-cli` the password in its environment
(`-a` would put it on the command line) and the CA's certificate of the TLS
secret (a certificate: public):

```bash
kubectl -n streams port-forward deployment/osstreams 6379:6379 &
kubectl -n streams get secret osstreams-tls -o jsonpath='{.data.ca\.crt}' \
  | base64 -d > streams-ca.crt
REDISCLI_AUTH=$(kubectl -n streams get secret osstreams-repository \
    -o jsonpath='{.data.password}' | base64 -d) \
  redis-cli --tls --cacert streams-ca.crt -p 6379 HKEYS apps
```

To change the password, change the secret (or name another one in
`repository.auth.existingSecret`) and restart the controller pod (`kubectl
rollout restart deployment/osstreams`): containers read their environment
when they start. PE pods created after that get the new password; running
PEs no longer use it. Without `repository.persistence.enabled` the restart
empties the repository. Tools that render the chart without a cluster (`helm
template`, Argo CD and other GitOps tools) cannot read the secret back and
make a new password each time: give them `repository.auth.existingSecret`.

**When the controller starts**, the repository is not reachable yet: the
service routes to the pod once both of its containers are ready. Before its
first operation on the repository, the controller waits until it answers
`PING`, for at most a minute, and logs the attempts at debug level only (then
`The bundle repository streams-api.<namespace>:6379 answers (after N ms)`),
or a warning if the minute passes. A password that the repository refuses,
or none, is an error that says so, and fails every load at once with a
`SubmissionFailed` event; so is, with TLS, a repository whose certificate the
controller does not trust (`... fails TLS (<why>): its certificate must
chain to the CA of STREAMS_TLS_CA_FILE and name streams-api.<namespace>`). Once the controller has started, an operation
retries for 30 seconds while the repository cannot be reached or loads its
append-only file (each failure logged as an error), then fails the load: a
new submission fails, a resumed one is tried again later (see
[Controller restarts](#controller-restarts)).

### REST API

The controller serves a REST API on port 10000 of its pod,
`streams-api.<namespace>:10000`, and each consistent region operator one on
port 10000 of its own, which the PEs dial as
`streams-<job>-consistentregion-api.<namespace>.svc:10000` (Jersey on the JDK
HTTP server; HTTPS only, or plain HTTP with `tls.enabled: false`, see
[TLS](#tls)). What calls them:

| Endpoint | Called by |
|---|---|
| `GET /api/state` | users and tools: the instance's state (XML) |
| `GET /api/state/job/by-id/<id>/name` | PEs, name service (`K8S_NameService`): the job of a PE that a dynamic connection (import/export) leads to |
| `GET`, `PUT /api/state/job/<job>/pe/<pe>/connectivity` | PEs (`K8SConnectivityThread`): `PUT` when their connections change, the PE's `spec.connectivity` (`Full`, `Partial`, `None`) |
| `GET`, `PUT /api/state/job/<job>/pr/<alias>/width` | users: the width of a parallel region (see [Parallel regions](#parallel-regions-width-and-autoscaling)) |
| `GET /api/endpoints/job/<job>/pe/<pe>`, `GET /api/endpoints/job/<job>/endpoint/<name>`, `PUT`, `DELETE /api/endpoints/job/<job>/pe/<pe>/endpoint/<name>` | PEs, name service: the endpoints that operators register (`user$$` names) and look up |
| `GET /api/subscriptions/job/<job>/pe/<pe>` | PEs (`K8SSubscriptionsThread`): their import/export subscriptions, when they start, every minute and when the controller signals a change (UDP) |
| `/api/subscriptions/job/<job>/pe/<pe>/export/<port>/...`, `.../import/<port>/...` | PEs (`K8SPlatform`): the properties of their exports, the subscriptions (filters, streams) of their imports, which operators read and change at run time |
| `/api/consistentregion/pe/<pe>`, `.../region/<region>/...` (a consistent region operator) | PEs (`K8SConsistentRegionThread`, `K8SPlatform`): notifications, checkpoint and reset progress, drain and reset requests; the region's settings for tools |
| `PUT /api/consistentregion/internal/kill` (a consistent region operator) | tests: the operator exits |

The PEs call them with libcurl, over HTTPS: they trust the CA bundle that
the controller publishes only (`STREAMS_TLS_CA_FILE`, `CURLOPT_CAINFO`, read
again after a minute) and check the peer and the name (`K8SRestTls.h`). Neither the controller nor a consistent region
operator calls the controller's API, nor the operators' APIs; besides the
PEs, only users and the end-to-end tests do (see
[End-to-end test](#end-to-end-test)).

**Every request wants `Authorization: Bearer <token>`**, whatever the path,
with one of two kinds of token: the **instance's token**, which may do
anything (users, tools, the end-to-end tests), or a **job's token**, which
its PEs send and which reaches its own job only (below). A
`ContainerRequestFilter` (`ApiTokenFilter`) checks it before the path is
matched, and answers anything else, an unknown path included, with `401
Unauthorized` and `WWW-Authenticate: Bearer realm="streams"` (with
`error="invalid_token"` when the token is wrong). It compares the SHA-256
digests of the instance's tokens in constant time, and looks a job's token
up by its digest (the controller keeps no token, only digests). Once the
path is matched, a second filter (`JobScopeFilter`) answers a job's token
out of its scope with `403 Forbidden`. Refusals of both are logged at debug
level (method, path, why: no token, another scheme, a wrong token, or whose
token on which job's path), and summed up in at most one warning a minute
each; no log has a token. Nothing is open without a token: the controller's
probes are TCP probes (they open a connection and close it: no token, no
TLS needed). There is no switch to turn the check off.

The instance's token is the key `token` of a secret: `<fullname>-api`
(`osstreams-api` for a release named `osstreams`), which the chart creates
with 32 random letters and digits when it is installed and keeps when it is
upgraded, or the secret that `api.auth.existingSecret` names. A token is
letters, digits and `-._~+/`, then `=` signs (a bearer token of RFC 6750:
nothing that could break a header); white space around it is ignored.
Whoever needs a token gets it from a secret:

| Client | Token |
|---|---|
| the controller | the instance's: `STREAMS_API_TOKEN` (`secretKeyRef`); it does not start without it, nor without `STREAMS_API_SECRET`, the secret's name |
| the consistent region operator of a job | the instance's in `STREAMS_API_TOKEN`, a `secretKeyRef` to its secret, and its job's in `STREAMS_JOB_API_TOKEN`, a `secretKeyRef` to the job's token secret, in the deployment that the controller creates; they do not start without the first |
| the PEs | their job's: `STREAMS_API_TOKEN` in the PE pod, a `secretKeyRef` to the job's token secret; the bootstrap keeps it, and the PE sends it with every request, for as long as it runs. With `api.auth.jobTokens: false`, the instance's |
| users | the instance's, from its secret (below) |

No pod spec, Streams resource, event or log has a token.

**Job tokens.** Each job gets a token of its own when it is submitted,
before it gets its ID: 32 random bytes (`SecureRandom`, base64url: 43
characters), in a secret that the controller creates and the job owns, so
that the garbage collector deletes it with the job. The secret's name
cannot be guessed, `<job>-api-token-<10 random letters and digits>`, so
that no one can create it first to keep the job from its token (a name that
is taken only makes the controller take another), and the job's annotation
`streams.ibm.com/api-token-secret` records it. The secret has the type
`streams.ibm.com/api-token`, the labels `app=streams`, `svc=api-token`,
`streams.ibm.com/job`, `streams.ibm.com/job-uid` and
`app.kubernetes.io/part-of=osstreams`, and the key `token`. Its PE pods and
its consistent region operator get it by reference; it is in no pod spec,
the job's spec or annotations (they have the secret's name), no event and
no log. The controller keeps its SHA-256 digest only, accepts it for the
job's own resources, and forgets it 90 seconds after the job is deleted
(from then on: 401): meanwhile the job's PEs stop, and may still call; the
token reaches nothing of a later job of the same name (the controller
keeps the tokens by job name and UID, and checks the UID of the job a path
names). No job may name, in its spec, a secret with a name of the form of
the jobs' tokens (`<name>-api-token-<10 letters and digits>`), whether it
exists or not, nor one of their type (see [Permissions](#permissions)): its
PEs would act for the other job. Other names with `-api-token-` in them
(`github-api-token-ro`) are the users' own and allowed.

The annotation is a pointer, not a proof: the controller uses the secret it
names only if it is a token secret of this job, by its type, its `svc`
label and a controller owner reference with the job's UID. A job that a
submitter annotates with another job's token secret (another owner) or the
instance's secret (another type) gets nothing from it: it gets a token of
its own, and the annotation is replaced.

Keep the annotation. A job that loses it (a `kubectl replace` of the
StreamsJob, a GitOps apply that drops annotations it does not know) gets,
at the controller's next start, a new token in a new secret, and its PEs
are launched again with it (their regions reset to their last checkpoint);
the new controller does not know the old token (nothing names its secret
any more), so the running PEs are refused (401) from its start until they
are launched again. The old secret stays until the job is deleted (its
owner: the controller may not delete secrets). GitOps tools should leave the annotation alone: never put it
in the manifests, and have the tool ignore it; in Argo CD,
`ignoreDifferences` on the JSON pointer
`/metadata/annotations/streams.ibm.com~1api-token-secret` of the
StreamsJobs, with the sync option `RespectIgnoreDifferences=true`, and no
`Replace=true` (a replace drops it). A client-side `kubectl apply` and a
server-side apply (Flux, `kubectl apply --server-side`) keep an annotation
that the manifest never had.

A controller that starts reads the token of every job with an ID from the
secret its annotation names **before it serves its API**, so that the PEs
of every job are accepted from its first request (and a request that comes
in before gets no answer, as when no controller runs). It creates no secret
before it serves (a slow admission webhook times many jobs could otherwise
keep it past its startup probe): a running job without a token (an upgrade
to job tokens, below, a secret deleted, or an annotation that names no
secret of its own) gets a new one in the background once the API serves,
and until then is as a job whose token cannot be had yet (below: its new
PEs wait), without the event. PE pods and
operator deployments carry the annotation `streams.ibm.com/api-token`, the
token they get: `job:<UID of the job's secret>/<fingerprint>`, where the
fingerprint is the first 16 hex digits of SHA-256(`streams-api-token-stamp`,
a zero byte, the token) (no token, and none can be made from it), or
`instance`. When the controller starts, it launches again every PE of a
running job whose pod has another stamp, and replaces its operator's
deployment, as for TLS (no failure counted, no backoff; an
`ApiTokenRelaunch` event on each PE).

The controller does not watch the secrets (it may not list them): a token
secret edited or deleted by hand takes effect at the controller's next
start, which reads the secret again (or issues a new token in a new secret
for a deleted one) and launches again the PEs whose stamp is not the
secret's: a new value changes the fingerprint; a write that keeps it (a
label, a re-encryption, a storage migration) launches nothing. Until then
the controller accepts the token it read; a PE launched meanwhile gets the
new value and is refused. So restart the controller after you change a
job's token secret (`kubectl rollout restart deployment/osstreams`).

**No job's token keeps the API closed, and no PE gets the instance's token
in its place (fail closed).** When a job's token cannot be read or issued
(the API server refuses the secret: a role without `create` on secrets, an
admission webhook; or fails, or cannot be reached), the controller serves
its API all the same, reports it with a Warning event `ApiTokenFailed` on
the job (at once when the API server refuses, 4xx but 409 and 429; after
three attempts otherwise) and a log line, and tries again after 5 seconds,
then twice as late each time, at least every 5 minutes, whatever failed,
until the job has its token or is gone: no controller restart is needed.
Meanwhile:

- the PEs the job runs are not launched again: after an upgrade they have
  the instance's token, and launching them again would revoke nothing and
  stop the job;
- the PEs it launches (a failure, a width change) wait for their pod: the
  controller creates no pod for them, and the job's `ApiTokenFailed` events
  say why;
- its consistent region operator, platform code, runs with the instance's
  token only (it may be created or replaced meanwhile).

Once the token is issued (an `ApiTokenIssued` event), the operator's
deployment is replaced, the other PEs are launched again, and the PEs that
waited get their pods, all with the job's token. The PEs that waited get
their pods even if a step before fails (the API server refuses or fails the
operator's deployment or a PE); the steps that failed are tried again in
the same way (after 5 seconds, then twice as late, at least every 5
minutes; an `ApiTokenFailed` event after three attempts) until they succeed
or the job is gone, and what is done is not done again (each step compares
the stamps). A new job whose token cannot be issued fails its submission
(`SubmissionFailed`).

Why a random token in a secret, rather than a token the controller signs
(an HMAC of the job's UID with a key of its own) and checks without a
record: the PE pods must get the token by reference to a secret either
way (a value would be in the pod spec), so the signed token saves no
secret, and it needs a key that can make the token of every job, in the
controller's environment; replacing that key replaces every job's token at
once, and an operator would need either that key (and could then make any
job's token) or its job's token in a secret anyway. A random token per job
is no more than its secret: it rotates with its job (delete
its secret and restart the controller: its PEs and its operator are
launched again with a new one, or submit the job again), a controller
restart reads the secrets back, and each operator gets its own job's token
and no key.

**What each token may do.** The instance's token may call every path.
A job's token may call the paths that its PEs call, for its own job (the
job the path names, as the resource gets it, decoded: an encoded name, a
dot segment or an encoded slash do not change it), and read the name of any
job; everything else is `403 Forbidden`, including what Jersey adds
(`OPTIONS`, `application.wadl`). The ID of a PE in a path is a number
(else `404`): with job `a`'s token, `.../job/a/pe/b-3` names no PE of job
`a-b`. A path that matches no resource is `404`
for any valid token; no token, a wrong token, or the token of a job
deleted more than 90 seconds ago is `401`; the token of a deleted job on
the paths of a later job of the same name is `403`. The table (checked against the resources' annotations
by `ApiAuthorizationTest`):

| Path | Instance's token | Job A's token, a path of job A | Job A's token, a path of job B |
|---|---|---|---|
| `GET /api/state` (the whole instance) | yes | 403 | 403 |
| `GET /api/state/job/by-id/<id>/name` | yes | yes | yes: the name service of a PE resolves the job of the PE that an import or export connects it to |
| `GET`, `PUT /api/state/job/<job>/pe/<pe>/connectivity` | yes | yes | 403 |
| `GET /api/state/job/<job>/pr/<alias>/width` | yes | yes | 403 |
| `PUT /api/state/job/<job>/pr/<alias>/width` | yes | 403: a width change launches the job's PEs again; users and autoscalers ask for it, never the runtime | 403 |
| `/api/endpoints/job/<job>/...` (the 4 paths) | yes | yes | 403 |
| `GET /api/subscriptions/job/<job>/pe/<pe>` | yes | yes | 403 |
| `/api/subscriptions/job/<job>/pe/<pe>/export/<port>/...`, `.../import/<port>/...` (the 14 paths) | yes | yes | 403 |
| the consistent region operator of job A: `/api/consistentregion/pe/...`, `.../region/...` (the 14 paths) | yes | yes | 401: the operator knows its job's token only |
| the consistent region operator of job A: `PUT /api/consistentregion/internal/kill` | yes | 403 | 401 |

Import and export are what connect jobs, and they still do: the controller
matches the exports and imports of every job and tells each PE its own
subscriptions, which name the PEs of the other jobs it connects to; the
only cross-job read the runtime needs is the name of such a PE's job. A job
can change the properties of its own exports and the filters of its own
imports, and so which jobs match it, as in Streams; it cannot read or
change another job's.

Calls from outside the cluster go through `kubectl port-forward`; give curl
the header on its standard input (`-H @-`), so that no command line has the
token, the CA's certificate of the TLS secret (`--cacert`), and the
service's name, which the certificate has, sent to the forwarded port
(`--resolve`; `127.0.0.1` is not a name of the certificate). To set the
width of the parallel region `<alias>` of the job `my-app` to 4, and read
it:

```bash
kubectl -n streams port-forward service/streams-api 10000:10000 &
kubectl -n streams get secret osstreams-tls -o jsonpath='{.data.ca\.crt}' \
  | base64 -d > streams-ca.crt
api="https://streams-api.streams:10000"
tls="--cacert streams-ca.crt --resolve streams-api.streams:10000:127.0.0.1"
kubectl -n streams get secret osstreams-api -o jsonpath='{.data.token}' | base64 -d \
  | sed 's/^/Authorization: Bearer /' \
  | curl -sS $tls -H @- -X PUT -H 'Content-Type: application/json' -d 4 \
      $api/api/state/job/my-app/pr/<alias>/width
kubectl -n streams get secret osstreams-api -o jsonpath='{.data.token}' | base64 -d \
  | sed 's/^/Authorization: Bearer /' \
  | curl -sS $tls -H @- $api/api/state/job/my-app/pr/<alias>/width
```

(Without TLS: `http://127.0.0.1:10000`, and no `$tls`.)

`kubectl -n streams get streamsprs` shows the aliases (and `kubectl scale`
needs no token: the Kubernetes API checks who you are).

To change the instance's token, change its secret (or name another one in
`api.auth.existingSecret`) and restart the controller pod (`kubectl rollout
restart deployment/osstreams`): containers read their environment when they
start. The PEs do not have it (they have their jobs' tokens) and go on; the
consistent region operators started before keep the old one, for the
instance's requests to their API, until they restart (`kubectl rollout
restart deployment/<job>-consistent-region-operator`, which resets the
job's regions). Tools that render the chart without a cluster (`helm
template`, Argo CD and other GitOps tools) cannot read the secret back and
make a new token each time: give them `api.auth.existingSecret`.

**Upgrade to job tokens.** A `helm upgrade` from a chart without job
tokens (or with `api.auth.jobTokens: false`) needs one more step after it,
below. The upgrade itself: the new controller gives each running job a
token and launches its PEs again with it, and replaces its consistent
region operator's deployment, as it does when TLS is turned on (see
[TLS](#tls), Upgrade): the jobs are not submitted again, their regions reset
to their last checkpoint, and the PEs launched again fetch their bundle
again, which must still be there (`repository.persistence.enabled`, or
bundles from a registry). Until it is launched again, a PE keeps the
instance's token, which the controller still accepts: the PEs keep working
throughout. While an operator's deployment is replaced, the PEs already
launched with the job's token may be refused by the old operator for a few
seconds (it knows the instance's token only); they call again, and the
regions reset with the new operator anyway. A job being submitted while
the controller is replaced (its first submission or a width change) keeps
the PEs it has until its submission is done; then those with the
instance's token are launched again too. With `rbac.create: false`, give
the controller's role `create` on secrets first (the chart's role has it
only with `api.auth.jobTokens`); without it, the running jobs keep the
instance's token, and the PEs they launch wait, with `ApiTokenFailed`
events, until they have it (above).
There is no transition mode in which a PE holds both tokens: the boundary
is the point, and a PE that keeps the instance's token keeps every job.

**Then rotate the instance's token (required).** Before the upgrade every
PE had the instance's token in its environment, so the code of any
application may have kept a copy: the boundary between jobs holds only once
that token no longer works. When every PE has its job's token (every PE
pod's stamp is `job:...`), give the instance's secret a new token, then
restart the controller and the consistent region operators, which read it
when they start (the operators' restart resets their jobs' regions; the
PEs, which do not have the instance's token any more, go on):

```bash
ns=streams secret=osstreams-api    # or the secret of api.auth.existingSecret
# every PE pod has its job's token: no line "instance" or "none"
kubectl -n $ns get pods -l app=streams,svc=pe \
  -o jsonpath='{range .items[*]}{.metadata.annotations.streams\.ibm\.com/api-token}{"\n"}{end}' \
  | cut -d/ -f1 | sort | uniq -c
# a new token, 32 random letters and digits, on no command line
kubectl -n $ns patch secret $secret --type merge --patch-file /dev/stdin <<EOF2
{"data": {"token": "$(LC_ALL=C tr -dc 'A-Za-z0-9' < /dev/urandom | head -c 32 | base64 -w0)"}}
EOF2
kubectl -n $ns rollout restart deployment/osstreams
kubectl -n $ns rollout restart deployment -l svc=consistent-region-operator
```

The chart keeps the new token at later upgrades (it reads it back). Users
and tools read it from the secret, as before. The chart does not rotate it
by itself when job tokens are turned on: the new controller would then
refuse the PEs that still have the old token until they are launched again,
and the operators would refuse the instance's requests until replaced.

To defer the relaunch of the upgrade to a quieter time, upgrade with
`api.auth.jobTokens: false` (the PEs keep the instance's token, as before),
then turn it on with another upgrade, then rotate the instance's token.

**Rollback.** The controller of an earlier chart knows no job token: after
a direct `helm rollback`, the PEs launched with their job's token are
refused (401) by it, for every request, and it does not launch them again
(it does not know the stamp). Roll back in two steps instead: first
`helm upgrade --reuse-values --set api.auth.jobTokens=false`, which
launches every PE again with the instance's token (an `ApiTokenRelaunch`
event each) and replaces the operators; wait until every PE pod's stamp is
`instance`; then `helm rollback` to the earlier revision. The jobs' token
secrets stay, owned by their jobs (an earlier controller does not use
them; no job may name them, by their `app.kubernetes.io/part-of` label).
If you had rotated the instance's token, the earlier chart keeps the new
one.

Optional hardening: an admission policy (a `ValidatingAdmissionPolicy`)
can restrict who may create secrets of type `streams.ibm.com/api-token` in
the namespace to the controller's service account (the chart has one for
the data plane's secrets, `tls.dataPlane.admissionPolicy`, see
[TLS between PEs](#tls-between-pes-the-data-plane); not for the tokens
yet).

**Who can use the API.** The code of an application (operators, native
functions, Java and Python operators) can read its PE's token and use the
API with it, for its own job only: it can register endpoints, change the
properties of its exports and the subscriptions of its imports, report its
PEs' connectivity and its consistent regions' progress, and read the name
of other jobs; it cannot read or change anything of another job, change a
width, read the instance's state or kill an operator. Whoever can read the
namespace's secrets, create pods in it, or exec into a PE, consistent
region operator or controller pod can get the instance's token or another
job's, and with it do more: the namespace is the boundary for them. With
TLS the tokens cross the pod network encrypted, to a server whose
certificate the client checked (without TLS, in clear);
`networkPolicy.enabled` keeps pods of other namespaces away. The data plane
(the connections between PEs) has no authentication (see
[Limitations](#limitations)).

### TLS

Every connection to the REST APIs (the controller's and the consistent
region operators') and to the bundle repository uses TLS, and every client
checks the server's certificate: that it chains to a CA the release trusts,
is valid, and names the host the client dials. Plain HTTP and plain Redis
get no answer. This is the chart's default (`tls.enabled: true`). The
connections between PEs (the data plane) use TLS with
`tls.dataPlane.enabled` (off by default: see
[TLS between PEs](#tls-between-pes-the-data-plane)).

> **GitOps (Argo CD, Flux) and `helm template`:** give the chart
> `tls.existingSecret` or `tls.certManager`. Its own certificates need the
> cluster: rendered without it, the chart cannot read its CA back and makes
> a new CA and new certificates at every rendering, a rotation each time.
> The same holds for the token and the password (`api.auth.existingSecret`,
> `repository.auth.existingSecret`).

**The certificates.** Two `kubernetes.io/tls` secrets (`tls.crt`, `tls.key`,
and `ca.crt`, the CAs to trust):

- the controller's: its REST API and the bundle repository (both in the
  controller pod), with the names of the service `streams-api`;
- the consistent region operators': their REST APIs, with the wildcard
  names of the namespace's services. An operator's pod cannot pose as the
  controller or the repository: the PEs send the repository's password and
  their bundles' names there.

They come from:

| Source | Values | Secrets | Renewal |
|---|---|---|---|
| the chart, by default | `tls.generated.caDays` (3650), `certDays` (730), `renewBeforeDays` (365), `caOverlapDays` (30) | `<fullname>-tls`, `<fullname>-tls-operators`; the CA in `<fullname>-tls-ca` | a `helm upgrade` (below) |
| secrets of yours | `tls.existingSecret`, and `tls.operators.existingSecret` for the operators: `tls.crt`, `tls.key`, `ca.crt`; PEM, RSA or ECDSA, PKCS#1 or PKCS#8 | yours | yours: update the secrets |
| cert-manager | `tls.certManager.issuerRef` (`name`, `kind`, `group`), `duration` (2160h), `renewBefore` (720h): the chart makes two `Certificate`s | `<fullname>-tls-cm`, `<fullname>-tls-operators-cm` | cert-manager's; the issuer must fill `ca.crt` (CA, self-signed and Vault issuers do) |

With `tls.existingSecret` and no `tls.operators.existingSecret`, the
operators share the controller's secret, which must then have their names
too; the controller warns at start (`The consistent region operators serve
the controller's TLS certificate ...`), and so does `NOTES.txt`.

The chart's own: Helm's `genCA` and `genSignedCert` (RSA 2048). The CA's
certificate and key are kept in the secret `<fullname>-tls-ca`, which no pod
mounts: only Helm reads it back (`lookup`), at an upgrade, to sign new
certificates. But Helm keeps the rendered chart, the keys included, in its
release secrets (`sh.helm.release.v1.<release>.v<n>`), and `helm install
--dry-run=server` prints them: whoever may read the namespace's secrets may
read the keys. In production, prefer cert-manager or secrets of yours.

**Names.** The certificates have the names that clients dial:

| Certificate | Name | Dialed by |
|---|---|---|
| controller's | `streams-api.<namespace>` | the PEs (API and repository), the controller (repository) |
| controller's | `streams-api`, `streams-api.<namespace>.svc`, `streams-api.<namespace>.svc.<clusterDomain>` | the other names of the service, for users and tools |
| operators' | `*.<namespace>.svc` | the PEs, for the operators' APIs: `streams-<job>-consistentregion-api.<namespace>.svc` |
| operators' | `*.<namespace>.svc.<clusterDomain>` | the same, fully qualified |

`tls.clusterDomain` is `cluster.local` by default. A wildcard is one label:
`*.<namespace>.svc` covers `streams-x-consistentregion-api.<namespace>.svc`,
not `streams-x-consistentregion-api.<namespace>` (hence the `.svc` the PEs
add) nor `a.b.<namespace>.svc`. The operators share one certificate rather
than get one each: one each would need a CA's key in the controller. The
controller logs its certificate when it starts (`TLS certificate: ...`), and
an operator its own; each warns if it lacks the names its clients dial (a
certificate of `tls.existingSecret`, say): the PEs would refuse it.

**What the clients trust: the CA bundle.** The controller publishes the CAs
to trust, the `ca.crt` of both secrets, in the config map
`streams-tls-ca-bundle` (key `ca.crt`), and keeps it up to date (every
10 s). The PEs mount it, never a secret: whoever controls a node that runs
PEs cannot read a TLS key through their pods. A CA that leaves the secrets
stays in the bundle for 24 hours (annotation `streams.ibm.com/tls-retired`),
so that a rotation never leaves a client without the CA of the certificate
it is served. The controller trusts the same bundle (Jedis), and the
end-to-end tests too.

Whoever can edit config maps in the namespace can add a CA to the bundle:
the controller writes the bundle again from its files every 10 s, but a new
controller takes the CAs it finds there as retired ones (trusted for 24
hours). That is no more than such a user can do otherwise (create pods with
the controller's service account, or edit its deployment): give config map
rights in the namespace only to whom you would give the instance.

**Who mounts what:**

| Pod | Mounts | Variables |
|---|---|---|
| controller pod: `controller` and `repository` containers | of the controller's secret: `tls.crt`, `tls.key`, `ca.crt` (those items only, mode 0440, the pod's group) at `/etc/streams/tls`; the controller also the `ca.crt` alone of the operators' secret, at `/etc/streams/tls-operators` | the controller: `STREAMS_TLS_SECRET`, `STREAMS_TLS_CERT_FILE`, `STREAMS_TLS_KEY_FILE`, `STREAMS_TLS_CA_FILE`, `STREAMS_TLS_OPERATOR_SECRET`, `STREAMS_TLS_OPERATOR_CA_FILE`, `STREAMS_TLS_CA_SWITCH_DELAY` |
| consistent region operator | of the operators' secret: `tls.crt`, `tls.key` (mode 0440, `fsGroup` 2015) at `/etc/streams/tls` | `STREAMS_TLS_CERT_FILE`, `STREAMS_TLS_KEY_FILE`, `STREAMS_TLS_CA_SWITCH_DELAY` |
| PE | the config map `streams-tls-ca-bundle`, at `/etc/streams/tls-ca`; with data-plane TLS, its job's secret (`tls.crt`, `tls.key`, `ca.crt`, mode 0444: the PE pods have no `fsGroup`) at `/etc/streams/data-tls`, in the PE container only | `STREAMS_TLS_CA_FILE`; `STREAMS_TRANSPORT_SECURITY_TYPE` (`TLSv1.3` or `none`), `STREAMS_DATA_TLS_DIR` |
| init container that pulls a registry bundle, checkpoint cleanup | nothing | |

The volumes are directories (no `subPath`), so that the kubelet updates them
when the secret or config map changes. No private key is in a variable, an
argument, a Streams resource, an event or a log; the end-to-end tests check
it. No job may name a secret of the installation (see
[Permissions](#permissions)).

**Renewal.**

- The chart's certificates are valid `certDays` (2 years). A `helm upgrade`
  (with the same values: nothing else needs to change) issues new ones, of
  the same CA, once they expire within `renewBeforeDays` (1 year), or when
  their names (`tls.clusterDomain`) or the CA changed; otherwise it keeps
  them. A template cannot read a certificate's dates: the secrets'
  annotations `streams.ibm.com/tls-renew-after` (seconds since the epoch),
  `streams.ibm.com/tls-names` (a digest of the names) and
  `streams.ibm.com/tls-ca` (of the CA) record them. So run a `helm upgrade`
  at least once a year, or use cert-manager. The controller logs a warning
  once a day when its certificate expires within 30 days. The render fails
  if `renewBeforeDays` is not below `certDays`, or `caDays` not above it.
- The servers read a renewed certificate without restarting: the kubelet
  updates the files within a minute or two; the APIs read them again at
  their next handshake (at most every 10 s; each handshake uses one
  certificate and its key, never a mix of two), and the controller checks
  every 10 s that the repository serves the certificate of the files, and
  otherwise has it read them again, over the loopback interface (`CONFIG
  SET tls-cert-file` of its own file; log: `The bundle repository ... read
  its TLS certificate again`). Neither the controller pod nor the PEs
  restart, and the repository keeps its bundles. The same holds for
  cert-manager's renewals and for updated secrets of yours.

**Rotation of the CA.** A server that gets a certificate of another CA (by
issuer and authority key identifier) keeps serving its current one for
`tls.caSwitchDelaySeconds` (300 s), so that every client trusts the new CA
first: the controller publishes it in the CA bundle within seconds, the
kubelet updates the PEs' files within a minute or two, and libcurl reads
its CA file again after a minute. Then the servers serve the new
certificate; the controller has Redis read its own over loopback, whatever
the CA (the repository's readiness probe asks Redis over loopback too,
without checking the CA, so that a rotation never makes the pod unready).
Running PEs and the repository keep working throughout; `tests/e2e/tls.sh`
checks it.

- The chart's CA (`caDays`, 10 years): an upgrade replaces it when it would
  expire before a new certificate (annotation
  `streams.ibm.com/tls-ca-not-after` of `<fullname>-tls-ca`), or when its
  secret is gone: to rotate it, delete `<fullname>-tls-ca` and run `helm
  upgrade`. The new CA issues new certificates at once, and the previous
  CA stays in their `ca.crt`, trusted, for `caOverlapDays` (in
  `previous.crt` of `<fullname>-tls-ca`, until its annotation
  `streams.ibm.com/tls-previous-ca-until`).
- cert-manager and secrets of yours: put the new CA in `ca.crt` with the
  old one, and drop the old one once every certificate is of the new CA. A
  `ca.crt` with the new CA alone works too, as the controller keeps the old
  one in the bundle for 24 hours.

**Switching where the certificates come from.** The chart's,
cert-manager's and yours have secrets of different names, so a switch never
has two owners of one secret: an upgrade that switches creates the new
secrets (the chart's or cert-manager's), and the controller pod and the
operators' deployments are replaced, as their secrets' names change. The
CA usually changes too: the new controller starts with the new certificate
at once, and the old CA stays in the bundle, but PEs that do not trust the
new CA yet may fail their calls for a minute or two (they make them again).
Switching from cert-manager to the chart's leaves cert-manager's secrets
(`<fullname>-tls-cm`, `<fullname>-tls-operators-cm`): cert-manager keeps
the secrets of a deleted `Certificate`; delete them. Switching from the
chart's to cert-manager deletes the chart's secrets, CA included.

**Upgrade from a release without TLS, and turning TLS off.** A `helm
upgrade` turns TLS on (or, with `tls.enabled: false`, off) with no other
step. The chart makes (or deletes) the CA and the certificates, and the
controller pod is replaced. The new controller sees that the consistent
region operators' deployments and the PE pods of running jobs have
another TLS setting than its own (their annotation `streams.ibm.com/tls`:
`on` or `off`, and the operators' secret): it replaces the operators'
deployments first, then launches every such PE again with its settings,
whatever its restart policy (a `TlsRelaunch` event each; no failure
counted, no backoff). The jobs are not submitted again: their regions reset
to their last checkpoint, as when PEs fail. The PEs launched again fetch
their bundle again: it must still be there, so keep the repository on a
volume (`repository.persistence.enabled`), or store the bundles again
before the upgrade's PEs start, or pull them from a registry. There is no
transition mode that serves both: each server has one port, and a plain
port would carry the token and the password in clear again.

Without TLS the servers serve plain HTTP and plain Redis, the controller
gives the PE pods no CA and deletes the config map `streams-tls-ca-bundle`,
and they call in clear, as before TLS: the token, the password and the
bundles cross the pod network in clear, and whoever can read them can run
code in the PEs. The PEs need a runtime image of this version or later for
TLS (`processingElements.image`, a job's `spec.processingElement.image`):
older ones call in clear.

### TLS between PEs (the data plane)

With `tls.dataPlane.enabled` (off by default, see below), every connection
between PEs uses mutual TLS 1.3: the connections within a job and those of
imports and exports between jobs. A process without a certificate of the
installation can neither read the tuples nor send any to a PE's data port.

**What each end checks.** Every PE presents the certificate of its job and
checks the other end's: that it chains to a CA of the installation's
data-plane CA file (`ca.crt`), is valid now, and names a job of the
installation by the URI
`urn:osstreams:<namespace>:job:<job ID>:<job name>:<job UID>` in its
subject alternative names. Then:

- a sender requires the job of the port it dials (the job ID of the port's
  label), as a client of HTTPS requires the host it dials; a port whose
  label names no job is not dialled (fail closed);
- a receiver requires its own job, at once after the TLS handshake, unless
  the input port imports streams: then any job of the installation (the
  controller decides which exports connect to which imports, as before);
  and then the job that the sender claims in its connection handshake. So a
  PE of another job cannot send to a port that imports nothing (it is closed
  before the receiver reads a byte of its), nor pose as another job;
- a peer of the PE's own job ID must have its job's UID: the certificate of
  an earlier job that had the same ID is refused;
- a PE loads its files only if the certificate names its own job (another
  job's secret mounted by mistake fails the PE at start, and leaves a
  running PE with the files it had).

TLS 1.3 only (AES-128-GCM first, then AES-256-GCM and ChaCha20-Poly1305),
ECDSA P-256 keys, no session tickets, no resumption (the connections live as
long as the PEs), writes with `MSG_NOSIGNAL` (no `SIGPIPE`). A plain
client, a TLS client without a certificate (alert 116, certificate
required), TLS 1.2 and a certificate of another CA (alert 48, unknown CA)
are refused before the receiver reads a byte of theirs.

**Accepting connections.** A receiver accepts its connections in a thread
of its own, with or without TLS (the plain transport changed there too: per
connection, not per tuple). The thread makes the TLS handshake and reads the
connection handshake without blocking, each against an absolute deadline:
the TLS handshake 2 s after the connection
(`STREAMS_DATA_TLS_ACCEPT_TIMEOUT_USEC`), then the connection handshake its
own timeout (`STREAMS_CONN_HANDSHAKE_TIMEOUT_USEC`: 1 s in clear, from the
connection; 5 s with TLS, from the end of the TLS handshake); a connection
handshake of 64 KiB at most. At most 64 connections not past their TLS
handshake (in clear: not handed over) at a time, 8 of one address
(`STREAMS_TCP_ACCEPT_MAX_PENDING`, `STREAMS_TCP_ACCEPT_MAX_PENDING_PER_ADDRESS`):
a new connection closes the oldest of them (of its address if the address
has its share) rather than wait, so clients that hold the slots delay a
sender's connection by a handshake, never keep it out; a connection past
its TLS handshake (a PE of the installation) no longer counts against
these, but against caps of its own while it is in its connection handshake:
64 at a time, 16 of one peer job and 8 of one address
(`STREAMS_DATA_TLS_ACCEPT_MAX_PENDING`, `..._PER_JOB`, `..._PER_ADDRESS`),
with the same eviction of the oldest: a PE of the installation that opens
connections and sends nothing holds no more file descriptors than that. The
thread hands the connections it accepts to the thread that receives the
tuples.
A client that connects and sends nothing, or a byte now and then, delays no
tuple of the connections there are (`transport-tls-test` checks it, in clear
and with TLS, and that a sender gets in while such clients hold every slot,
that a client whose handshakes are slow but in time is kept, the caps past
TLS, and what the acceptor counts: closed for a newer one, at the deadline,
refused, closed when the TLS files changed). A sender
whose connection is closed that way (it was the oldest in its handshake:
a slow network, a flood) connects again, as after any refusal; in clear it
learns it at its next writes, and the tuples it wrote meanwhile are lost
until the region resets, as with any connection that ends.

**The CA.** The controller makes the installation's data-plane CA (ECDSA
P-256, valid `tls.dataPlane.caDuration`, 87600h) when it starts with
data-plane TLS on, and keeps it in the secret `<fullname>-data-plane-ca`
(type `streams.ibm.com/data-tls-ca`), which no pod mounts: the controller
reads it through the API. The chart renders no CA: its key is not in Helm's
release secrets. The controller trusts that secret only as far as it can
check it:

- at start, it decides with the jobs' secrets as it reads them (a CA's
  secret that cannot be read is read again, and if it still cannot be, the
  CA is decided at a later round with the same secrets, never as if no job
  had one; the jobs wait meanwhile). It keeps the CA there only if every
  job's secret trusts it already, and of its previous CAs only those that
  every job's secret trusts, unexpired and within their overlap (its
  annotations count only as far as they can be true: made no later than
  now, previous CAs trusted no longer than the switch delay and the overlap
  after it). Otherwise it replaces it with a new one (a Warning event
  `DataTlsCaReplaced` on the secret), and the CAs that every job's secret
  trusts stay trusted for the overlap: the controller never gives the jobs
  a CA that not every job trusted already. With no job's secret, nothing
  tells an earlier controller's CA from another one: it makes a new one (a
  Normal event `DataTlsCaReplaced`). A secret of that name of another type
  is never used (fail closed, below);
- while it runs, it keeps its CA in memory: a secret changed to another CA
  is written back with the controller's (a Warning event
  `DataTlsCaRefused`), and the jobs never get that CA; a deleted secret is a
  rotation (below); previous CAs whose overlap ended leave the secret;
- a previous CA's key is never kept (an earlier version kept it as
  `previous.key`: it is removed at start).

Write access to the namespace's secrets amounts to control of the data
plane. Whoever has it may write the jobs' secrets: the controller sees the
change at once (it watches the data plane's secrets) and repairs it, but the
kubelet may have given the PEs the forged files meanwhile (it updates a
mounted secret within a minute or so, and a PE reads its files again at most
every 10 s), so for that window a forged certificate can make new
connections. And a CA forged together with every job's secret while the
controller is stopped cannot be told from the controller's own at its next
start: it keeps it. The controller's Role grants `create`, `update` and
`watch` on every secret of the namespace (RBAC cannot limit `create` to
names, and the jobs' secrets have random names; nor `watch` to a type). Keep
that right to the controller. Where the namespace is shared, turn on
`tls.dataPlane.admissionPolicy.enabled` (off by default): the chart then
installs a `ValidatingAdmissionPolicy` and its binding to the release's
namespace that let only the controller's service account create, update or
delete the secrets of the types `streams.ibm.com/data-tls` and
`streams.ibm.com/data-tls-ca` (matched on the object's type, and on the old
object's for updates and deletions) and the config map of the CRLs (below);
the garbage collector and the namespace controller may still delete them (a
deleted job's secret, a deleted namespace), and the garbage collector may
take their owner references off (a job deleted with `--cascade=orphan`;
nothing else of them changes). Both exemptions name the service accounts of
`kube-system` that kube-controller-manager uses with
`--use-service-account-credentials` (kubeadm, kind and most distributions
set it): where it runs with its own credentials instead, the policy refuses
it too, a deleted job's secret stays (until the namespace goes, which then
hangs on it) and its certificate is revoked all the same. Everyone else is
refused, the cluster's admins included: rotate the CA with
`tls.dataPlane.caRotation` then (below). It does not protect against
whoever may edit the policy or its binding (cluster-scoped), use the
controller's service account (create pods or tokens of it, impersonate it)
or edit the controller's Deployment. The controller's pod mounts the
service account's token in the controller's container only
(`automountServiceAccountToken: false` and a projected volume): the bundle
repository's container, which the PEs reach, has none.
It needs Kubernetes 1.30 or later (`admissionregistration.k8s.io/v1`, GA in
1.30; the chart supports 1.29): the chart fails to install it on a cluster
that does not serve it, and installing it needs the right to create
cluster-scoped admission policies.

**The jobs' certificates.** Each job gets a certificate of its own when it
is submitted (valid `tls.dataPlane.certDuration`, 720h), in a secret that
the job owns (deleted with it), as the jobs' tokens are (see
[REST API](#rest-api)): an unguessable name (`<job>-data-tls-<10 random
letters and digits>`) recorded in the job's annotation
`streams.ibm.com/data-tls-secret`, type `streams.ibm.com/data-tls`, the
labels `app=streams`, `svc=data-tls`, the job's name and UID and the
chart's `part-of` label. It holds `tls.crt`, `tls.key` (PKCS#8) and
`ca.crt` (the CAs to trust). The controller uses the secret an annotation
names only if it has that type and label and is owned by the job (its UID),
and only once it has checked what it holds: a certificate of its CA (or of
the previous one during the switch delay, below) that names the job, the
certificate's key, and the CAs to trust, no other. It writes good contents
into a secret that has others (a Warning event `DataTlsRepaired`). The
controller watches the data plane's secrets (two watches: the secrets of the
jobs' type, by a field selector, and the CA's, by its name; not the
namespace's other secrets, Helm's releases included): a job's secret that
changes, is deleted, or is replaced by another of the same name is checked
at once, one check queued per job however many changes come (the job gets a
new secret, or the one there checked and repaired), and
until then no new pod gets it; the PEs whose pod mounts another are
launched again. Without the watch (it ended, or the controller may not
watch secrets) the rounds (every 30 s) do the same. Only the job's PE containers mount it (not the init containers): no
key is in a config map, a resource other than its secret, a variable, an
argument, an event or a log; the end-to-end tests check it (secret volumes,
projected volumes and variables of every pod). No job may name these
secrets (see [Permissions](#permissions)). The job's config map no longer
gets a transport key (Streams put it there, see below): the controller
removes one it finds when it starts.

**Renewal, in place.** The controller checks every 30 s, and issues a job's
certificate again, in its secret, once it expires within
`tls.dataPlane.renewBefore` (240h), or is not of the current CA, or does not
name the job. The secret keeps its name and UID: the kubelet updates the PEs'
files within a minute or two, and the runtime reads them again for its new
connections (it checks them at most every 10 s; a set of files that cannot
be read, a key that is not the certificate's, or a certificate of another
job leaves it with the files it had). No PE is launched again. The
controller must run for renewals: a certificate that expired (a controller
stopped for more than `renewBefore`) keeps the connections that exist, and
new connections of the job fail until the controller renews it.

**Revocation.** The controller keeps a CRL of its CA, signed by it (X.509
v2, numbered, valid `tls.dataPlane.crlDuration`, 168h), and publishes it in
the config map `<fullname>-data-plane-crl` (key `ca.crl`, label
`svc=data-tls-crl`), which every PE container mounts at
`/etc/streams/data-tls-crl` (a CRL is public: no secret). It lists:

- the certificates of a deleted job, at once (reason cessation of
  operation), also when its secret goes first (a deletion in the
  foreground), and those it had replaced within the switch delay;
- a certificate that the controller replaced, once `caSwitchDelaySeconds`
  has passed (superseded): a renewal, a repair (also the certificate the
  controller issued when someone else overwrote it), a job's secret deleted
  or replaced and issued again (also while no controller ran): every
  certificate the job held but its new one. Until then the PEs may present
  it, while the kubelet gives them the new one;

until each certificate expires. The controller keeps the certificates the
jobs hold, and those revoked, in the CA's secret (`ledger.json.gz`, compact
gzipped JSON: about 50 bytes a certificate), so that the next
controller revokes the certificates of a job deleted while none ran, and goes
on with the CRL numbers. It publishes a CRL only once the ledger has what it
lists: if the CA's secret cannot be written (refused, written by someone
else meanwhile), the CRL published stays as it was, a Warning event
`DataTlsRevocationsNotKept` says so, and the controller tries again each
round (a CRL that cannot be published expires: no new connections). A
controller that starts also takes what the CRLs published of its CA list
that the ledger has not (a secret restored from an older copy): only from
CRLs whose nextUpdate has not passed (an old CRL put back revives nothing),
each certificate until its revocation date plus `certDuration`, the switch
delay and an hour (it expired by then), never longer; and the number of
every CRL of its CA: the CRL number never goes back. A ledger that is not
valid (one that would inflate past 8 MiB included) is logged and replaced
by what the published CRLs list. The CA's secret writes keep its
finalizers. A secret or a config map holds 1 MiB: past half of it (the CA's
secret, or the config map of the CRLs: about 70 bytes a revoked certificate,
the previous CA's last CRL too during the overlap) a Warning
`DataTlsRevocationsLarge`; several thousand certificates revoked within a
certificate's validity (`certDuration`: jobs deleted, certificates replaced)
fit. The controller signs it again whenever what
it lists changes, and once a quarter of `crlDuration` has passed; it writes
the config map back if someone else changed it. A PE checks its peers'
certificates against the CRL of their CA (leaf only, OpenSSL's
`X509_V_FLAG_CRL_CHECK`), both ways: a revoked certificate is refused (alert
certificate revoked, logged by the receiver as "Refusing a TLS connection");
and so is every certificate of a CA without a CRL, and every certificate
once the CRL is past its nextUpdate: a controller stopped for three quarters
of `crlDuration` stops new connections between PEs (fail closed). A PE does
not start with TLS without a CRL it can use. In a new file it ignores, and
logs, a CRL that is not signed by its CA, has no nextUpdate, has expired, or
is older than the one it has for that CA (a lower CRL number, compared in
full): each CA of `ca.crt` keeps the CRL it had then, also when the file has
none of it (a CA is told by its certificate, not its name). The rest of the
new files (a renewed certificate, a new `ca.crt`) is used all the same. The
CRLs a PE read are in memory: a PE that starts takes any valid CRL, and the
controller never publishes a lower number than one it published.

The certificates of a previous CA cannot be revoked once a rotation has
replaced it (its key is not kept): at the rotation the controller signs that
CA's last CRL (what is revoked of it then, valid while it stays trusted),
publishes it with the new CA's and keeps it in the CA's secret
(`previous.crl`); a certificate of it that was replaced, or of a job deleted
during the switch delay, stays valid until the previous CA leaves `ca.crt`
(the overlap: set it to `0s` when a key is out). A controller that starts
keeps a previous CA only with its last CRL (from the CA's secret, or the
config map of the CRLs): one without is no longer trusted, and the jobs'
certificates of it are issued again at once.

**Connections that exist.** TLS checks a certificate at the handshake. When
a PE's TLS files change (its `ca.crt`, its certificate, or the CRL), it
checks the peer of each connection it has again, with the new files, and
closes the connections whose peer no longer verifies: revoked, expired, or
of a CA no longer in `ca.crt`; their sender connects again, and is refused
if it must be. A CRL that is missing or out of date closes nothing (it
refuses new connections only). The receivers check when their acceptor
sees new files (it looks every second, and the files are read at most every
10 s); a closed connection is counted (`untrusted`) and logged ("Closing the
TLS connection of sender ..."). The senders check from their heartbeat
thread (every 3 s; none with `STREAMS_TCP_HEARTBEAT=false`) and log
"Closing the TLS connection to ..."; a sender's connection whose handshake
completes after the files changed (an optional connection to an import port
that connects for long) checks its receiver with the new files first. A
receiver still waiting for its required senders (at the PE's start) checks
those connected so far, and waits again for those it closed. So a deleted job's PEs, or a key taken
from one, lose their connections to the other jobs' import ports within the
kubelet's sync (a minute or so) and 10 s after the job's deletion; a rotation
with `caOverlap` 0 cuts the connections of the previous CA's certificates
once the PEs have the new files, without launching the PEs again.

**Rotation of the CA.** The controller makes a new CA when its secret is
deleted (to rotate it: delete `<fullname>-data-plane-ca`), when the chart's
`tls.dataPlane.caRotation` has a new value (any value: each new one rotates
the CA once, at the upgrade; the way to rotate with the admission policy on;
the CA's secret records the value in its annotation
`streams.ibm.com/data-tls-ca-rotation`), or when the CA would expire before
a certificate it issues now. The previous CA vouches for the new one: it
signs the new CA's certificate (`rotation.json` in the CA's secret). A
controller that starts while a rotation is not finished (it stopped in its
first round, or a job's secret could not be written) goes on with it: it
keeps a CA that not every job's secret trusts yet if every job's secret
trusts it or the CA that vouched for it (a Normal event
`DataTlsCaRotationResumed`), instead of replacing it (a second CA, and
Warnings that look like tampering). Only a controller that had the previous
CA's key could have made that statement; a CA's secret with another one is
replaced as before. The new CA is in every
job's `ca.crt` at once, with the CAs trusted still: the current one, and
the previous ones that have not expired and are within their overlap,
none other. For `tls.dataPlane.caSwitchDelaySeconds` (300 s) the jobs keep
their certificates of the previous CA, even one due for renewal (unless it
expires within a minute), and only new jobs get certificates of the new
CA: the kubelet updates every PE's `ca.crt` meanwhile. Then every job's
certificate is issued again by the new CA; nothing is ever issued by a
previous CA again, whose key is not kept. The previous CA leaves `ca.crt`
after `tls.dataPlane.caOverlap` (24h) more. No PE is launched again;
`tests/e2e/tls.sh` checks it. The controller warns, and uses twice the sum,
if `caDuration` is below twice `certDuration + renewBefore +
caSwitchDelaySeconds` (it would make new CAs too often, at every round below
the sum); the chart refuses such values.

A CA's secret held in its deletion by a finalizer: the controller sends a
Warning event `DataTlsCaDeletionHeld`, keeps renewing the jobs'
certificates with the CA it has in memory (it writes only its ledger into
the secret, its finalizers kept, and publishes the CRLs), and makes a new CA
once the secret is gone.

**Emergency rotation** (a CA key, or a job's key, is out; a job's key alone:
deleting the job revokes it, and so does its secret's deletion after the
switch delay):

1. `helm upgrade ... --set tls.dataPlane.caSwitchDelaySeconds=0 --set
   tls.dataPlane.caOverlap=0s` (the controller is replaced; it keeps the CA,
   which the jobs trust);
2. `kubectl delete secret <fullname>-data-plane-ca` (with the admission
   policy: a new value of `tls.dataPlane.caRotation` in the upgrade of step
   1): within 30 s the controller makes a new CA, every job's `ca.crt` has
   it alone, and every job's certificate is issued again by it at once;
3. once the kubelet has updated the PEs' files (a minute or two; until
   then, PEs with the new files and PEs with the old ones refuse each
   other's new connections), the PEs close the connections made before
   with the previous CA's certificates themselves (above); to be sure, or
   with PEs of an image older than the controller, launch them again:
   `kubectl delete pods -l app=streams,svc=pe` (their regions reset to their
   last checkpoint);
4. `helm upgrade` with the delay and overlap as they were.

**Fail closed.** With data-plane TLS on, no PE pod is created without its
job's certificate (the controller refuses to build such a pod), and a PE
pod waits for the config map of the CRLs (its volume is not optional); a PE
makes no connection without a CRL valid now (above). A job whose
certificate cannot be had (the API server refuses or fails, a CA secret of
another type) gets a Warning event `DataTlsFailed` (at once when the API
server refuses for good, after three attempts otherwise) and is tried again
at the controller's rounds (every 30 s, then less and less often, at least
every 5 minutes); its new PEs wait for their pod. Once it has it
(`DataTlsIssued`), the pods that waited are created. A renewal that fails
leaves the PEs with the certificate they have, and is reported the same way.

**Upgrade.** A `helm upgrade` that turns `tls.dataPlane.enabled` on or off
needs no other step. The controller pod is replaced; the new one gives the
running jobs their certificates and launches again every PE whose pod has
the other setting, as its spec says (`STREAMS_TRANSPORT_SECURITY_TYPE` and
the secret its `data-tls` volume mounts: `off`, `on:<the name of its job's
secret>`, `on:<the secret>,no-crl` for a pod of an earlier controller that
does not mount the CRLs (it is launched again, so that every PE checks
revocation), or `legacy`, the transport security of Streams; the pod's
annotation `streams.ibm.com/data-tls` repeats it, for people), whatever its
restart policy (a `DataTlsRelaunch` event each; no failure counted, no
backoff). The jobs are not submitted again: their regions reset to their
last checkpoint, and their bundles must still be there, as for [TLS](#tls).
Meanwhile a PE with TLS and one without refuse each other's connections (a
TLS receiver closes a plain connection; a plain receiver a TLS one, at its
first bytes); the senders connect again until both ends match, so the
relaunches never deadlock: the regions reset and the tuples flow again once
the last PE runs with the new setting. A job whose secret is replaced (its
annotation lost) is launched again the same way.

One exception: with data-plane TLS off, the PEs of a job that asks for the
transport's security (`spec.processingElement.transportSecurityType`, from
Streams) are not launched again in clear. Their pods keep running as they
are (with TLS, or with Streams' transport security after an upgrade from a
controller before this one), a PE whose pod ends gets no other, and the job
gets a Warning event `DataTlsRequired`. A PE that still runs with Streams'
transport security keeps the connections it has, but the controller removes
Streams' key and certificate from the job's config map when it starts, so
a connection of it that ends is not made again: its tuples stop. To go on:
turn `tls.dataPlane.enabled` on (the PEs get their pods, with TLS), or
delete the job and submit it again without `transportSecurityType`.

**Settings.** The chart's `tls.dataPlane` values become the controller's
variables:

| Value | Default | Variable |
|---|---|---|
| `enabled` | `false` | `STREAMS_DATA_TLS` |
| `certDuration` | `720h` | `STREAMS_DATA_TLS_CERT_DURATION` |
| `renewBefore` | `240h` (below `certDuration`; the controller uses a third of `certDuration` otherwise) | `STREAMS_DATA_TLS_RENEW_BEFORE` |
| `caDuration` | `87600h` (at least twice `certDuration + renewBefore + caSwitchDelaySeconds`) | `STREAMS_DATA_TLS_CA_DURATION` |
| `caOverlap` | `24h` (`0s` for an emergency rotation) | `STREAMS_DATA_TLS_CA_OVERLAP` |
| `caSwitchDelaySeconds` | `300` | `STREAMS_DATA_TLS_SWITCH_DELAY` |
| `crlDuration` | `168h` (at least `10m`) | `STREAMS_DATA_TLS_CRL_DURATION` |
| `caRotation` | `""` (each new value rotates the CA once) | `STREAMS_DATA_TLS_CA_ROTATION` |
| `admissionPolicy.enabled` | `false` (Kubernetes 1.30 or later) | (the chart's `ValidatingAdmissionPolicy`) |
| (the CA's secret) | `<fullname>-data-plane-ca` | `STREAMS_DATA_TLS_CA_SECRET` |
| (the CRLs' config map) | `<fullname>-data-plane-crl` | `STREAMS_DATA_TLS_CRL_CONFIG_MAP` |

The PE containers get `STREAMS_TRANSPORT_SECURITY_TYPE` (`TLSv1.3`, or
`none`), `STREAMS_DATA_TLS_DIR` (`/etc/streams/data-tls`) and
`STREAMS_DATA_TLS_CRL` (`/etc/streams/data-tls-crl/ca.crl`). A PE told to
use TLS without its files, or without a CRL it can use, fails to start
rather than send in clear or unchecked. A PE of an image older than the
controller (a job's `spec.processingElement.image`) checks no CRL.

**Removing it.** The CA's secret stays when data-plane TLS is turned off,
and after `helm uninstall` (the controller made it, not the chart): delete
it then, `kubectl delete secret <fullname>-data-plane-ca`. The controller
deletes the config map of the CRLs when it starts with data-plane TLS off;
after `helm uninstall` it stays too: `kubectl delete configmap
<fullname>-data-plane-crl`. The jobs'
secrets go with their jobs. A controller that starts with data-plane TLS on
again and finds no job secret trusting the CA there makes a new one anyway.

**Why off by default.** The cost is on the path of every tuple between PEs:
the transport between two PEs (`transbench`, see
[BENCHMARKS.md](BENCHMARKS.md#result-data-plane-tls)) carries 39-45% fewer
64-byte tuples per second with TLS, 22-27% fewer of 1 KiB, and a fifth to a
quarter less data in 64 KiB tuples; its CPU time per tuple doubles for small
tuples and grows by 50-60% for the others; a hop's median latency grows by 4-7 us
(17 us in clear). Most of it is OpenSSL 3.0's work per TLS record (a record
per tuple), not the cipher. That is far above the project's gate for
runtime changes (5%), while the plain transport, the default, is unchanged
per tuple (its connections are accepted as above).
Turn it on where the pod network is not encrypted otherwise (a CNI with
WireGuard or IPsec encrypts between nodes at a lower cost, but
authenticates nodes, not jobs).

**What Streams had (`transportSecurityType`).** A job's
`spec.processingElement.transportSecurityType` (`TLSv1.2` and the like)
made the controller put a self-signed 2048-bit RSA certificate and its key
in the job's config map (keys `transport.cert` and `transport.key`), and
the runtime's TLS accepted any client without a certificate (it could
inject tuples), checked no identity, and offered TLS 1.2 at most. That is
gone: the runtime's TLS is the one above, and a job that asks for
`transportSecurityType` is refused (`SubmissionFailed`) unless data-plane
TLS is on, rather than run in clear; with it, the job runs with TLS like
the others. A job accepted before is held (above).

### Bundle sources

A job names its application bundle (`.sab`) in `spec.bundle`:

| Field | |
|---|---|
| `name` | name of the bundle in the bundle repository; optional with an `oci://` URL |
| `url` | where the controller pulls it from: `oci://...` (an OCI registry) or a GitHub API contents URL; empty: the bundle is already in the repository |
| `secret` | secret in the job's namespace with the credentials: of type `kubernetes.io/dockerconfigjson` for a registry, with a `token` key for GitHub |
| `pullPolicy` | `IfNotPresent` (default) or `Always` |

The processing elements of bundles from the repository and from GitHub fetch
the bundle from the in-cluster **bundle repository** (over TLS, see
[TLS](#tls)), the Redis server of the controller pod
(`streams-api.<namespace>:6379`, hash `apps`, field = the
bundle's name, which is `STREAMS_SAB_NAME` in the PE pod; see
[Bundle repository](#bundle-repository)). Those of a bundle from an **OCI
registry** pull it from the registry themselves, by the digest the job was
pinned to when it was submitted (see below). The controller reads the bundle
too, for the application's ADL, when the job is submitted and whenever a
parallel width changes. The CRD rejects a `spec.bundle` with neither `name`
nor `url`.

**1. The repository (no `url`).** Upload the bundle (the `redis-cli` of the
repository container has its password and the CA), then name it:

```bash
kubectl -n streams exec -i deployment/osstreams -c repository -- \
  redis-cli --tls --cacert /etc/streams/tls/ca.crt -x HSET apps my.Main.sab < output/my.Main.sab
```

```yaml
spec:
  bundle:
    name: my.Main.sab
```

It lives in the Redis server's memory unless `repository.persistence.enabled`.

**2. GitHub (`url: https://...`).** An HTTP GET with `Accept:
application/vnd.github.v3.raw` (a GitHub API contents URL); with `secret`,
the secret's `token` key is sent as `Authorization: token ...`. The bundle
is stored in the repository under `name` (required). `IfNotPresent`: a
bundle of that name already in the repository is not downloaded again,
wherever it came from; `Always`: downloaded every time the controller loads
it.

**3. An OCI registry (`url: oci://...`).** The bundle is an artifact in a
registry that implements the OCI distribution specification (distribution,
Harbor, Zot, GHCR, Docker Hub, Quay, the cloud providers' registries...):

- **Reference**: `oci://<registry>/<repository>:<tag>`,
  `oci://<registry>/<repository>@sha256:<digest>`, or both
  (`:<tag>@sha256:<digest>`; the digest wins). The registry is a host name
  or address with an optional port; there is no default registry (Docker
  Hub is `oci://docker.io/<user>/<repository>:<tag>`). A tag or a digest is
  required.
- **Artifact**: an OCI image manifest (or a Docker v2 manifest, or the
  artifact manifest of the OCI 1.1 release candidates) with a layer that is
  the `.sab` file. The media type of that layer is
  **`application/vnd.osstreams.sab.v1+zip`**. The controller takes the one
  layer of that type, or else the only layer whatever its type, and refuses
  anything else (several candidates, no layer, an image index). The
  artifact type and the config are not looked at. Push it with
  [oras](https://oras.land), from the directory of the bundle (oras takes
  relative file names):

  ```bash
  cd output
  oras push registry.example.com/team/my-app:1.0 \
    my.Main.sab:application/vnd.osstreams.sab.v1+zip
  ```

- **Pull**: the controller asks the registry's API for the manifest (`GET
  /v2/<repository>/manifests/<tag or digest>`), then for the layer's blob,
  with the JDK HTTP client. It checks the manifest against the reference's
  digest, and the blob against the size and digest (sha256 or sha512) of its
  descriptor: a digest reference pins the bundle's exact content. Redirects
  (blobs are often served from object storage) are followed, without the
  credentials once they leave the origin, and never from HTTPS to HTTP.
  Bundles are limited to 512 MiB (a Redis string); requests time out after
  60 s, the blob's after 10 minutes.
- **Authentication**: anonymous at first. When the registry answers 401 the
  controller parses its `WWW-Authenticate` challenge. `Basic` is answered
  with the credentials; `Bearer` (the token authentication of Docker Hub,
  GHCR, distribution, Harbor...) with a token from the challenge's realm,
  for its service and scope, requested with the credentials if there are any
  (public repositories give anonymous tokens). So the credentials go to the
  registry and to the token service its challenge names, which may be
  another host (Docker Hub's is `auth.docker.io`), over HTTPS (plain HTTP
  only to an insecure registry). The credentials come from the
  secret `spec.bundle.secret`, of type `kubernetes.io/dockerconfigjson`
  (`kubectl create secret docker-registry`): its `auths` entry for the
  registry gives `username` and `password`, or `auth`. Keys match by host and
  port; `https://` and the `/v1/` of `https://index.docker.io/v1/` are
  ignored, and Docker Hub's names are interchangeable. A key with a path
  (`registry.example.com/team`) applies to the repositories under it; the
  longest match wins. A secret without an entry for the registry means
  anonymous. Identity tokens (`identitytoken`) and credential helpers are
  not supported.
- **HTTPS** by default, verified with the JVM's trust store and the
  certificates of the chart's `controller.registryCA` (PEM, the key `key`,
  `ca.crt` by default, of a config map or of a secret of the release
  namespace): the controller mounts it (`STREAMS_REGISTRY_CA_FILE`) and
  mounts the same key into the init containers of the PE pods, which trust
  it too. A registry with a private CA needs nothing else. Plain HTTP only
  for the registries in the chart's `controller.insecureRegistries`
  (`STREAMS_INSECURE_REGISTRIES`), written `host[:port]` as in the URL. They
  are meant for test registries such as kind's local registry: bundles and
  credentials then cross the network unprotected. The error of an HTTPS
  request to a plain-HTTP registry says so.
- **Proxy**: `controller.registryProxy.httpsProxy` (`http://host:port`;
  HTTPS goes through `CONNECT`) and `noProxy` (comma-separated `host`,
  `host:port`, `.domain`, `*`) apply to the controller and to the init
  containers (`STREAMS_REGISTRY_HTTPS_PROXY`, `STREAMS_REGISTRY_NO_PROXY`).
  Proxy credentials are not supported. Without them the controller keeps
  its JVM's proxy settings (`controller.javaOptions`), which the PEs do not
  have.
- **Name in the repository**: `spec.bundle.name`, or, without one, a name
  derived from the reference: the repository's last component and the tag,
  plus 8 hex digits of the sha256 of `<registry>/<repository>` so that tags
  of different repositories never share a name, e.g.
  `my-app-1.0-3f1c9a0b.sab`; for a digest,
  `my-app-sha256-<first 16 hex digits>.sab`. The controller stores the
  bundle there when a job is submitted: the repository is its cache (see the
  pull policy), and serves PE pods that an older controller created. No PE
  of a pinned job reads it there.
- **Pull policy**, as for container images, **at submission**: it decides
  what a new job is pinned to. The controller records where each bundle came
  from in the repository's hash `apps:sources` (JSON with the reference, the
  manifest digest and the blob digest).
  - `IfNotPresent` (default): the bundle in the repository is used without
    pulling it again if it was pulled from the same reference (for a
    digest reference: the same manifest), has not changed since (its
    digest is the recorded one), and the registry still has its manifest
    and blob (`HEAD` requests: a registry may garbage-collect what no tag
    names any more, and the PEs pull the blob). Otherwise it is pulled as
    with `Always`.
    A tag that moves in the registry is therefore not followed by new jobs:
    use `Always`, a new tag or a digest.
  - `Always`: the manifest is fetched every time a job is submitted; the
    blob only when the repository does not hold that content already.

  After the submission the pull policy no longer matters: the job is pinned.

**Pinning.** When a job is submitted, the controller pins it to what its
reference names then: the job's annotation `streams.ibm.com/bundle` records
the reference, the digest of the manifest, and the digest and size of the
bundle (the layer):

```bash
$ kubectl -n streams get stj my-app -o jsonpath='{.metadata.annotations.streams\.ibm\.com/bundle}'
{"reference":"oci://registry.example.com/team/my-app:1.0","manifest":"sha256:5d2c...","blob":"sha256:9f4e...","size":482137}
```

Every later load of the job's bundle uses the pin, never the tag again: a
width change and a resumed submission (after a controller restart) take the
bundle from the repository if it holds that digest (and the registry still
has the blob, which their new PE pods pull; else the load fails and says to
submit the job again), else pull the blob by its digest from the registry
(no manifest is asked for, and what is pulled is not stored: the
repository's entry for the name follows the submissions); and every PE pod
pulls it by digest (below). So all the PEs of a job run the bundle it was
submitted with, whatever the tag names later, whatever another job pulled
into the repository under the same name, and the model of a width change
matches the running PEs. To run another bundle, submit a new job (or delete
and create it again). A new job is pinned afresh, whatever annotation it was
created with. The annotation is part of the job like `spec.id`; do not edit
it.

A pin is used only if it belongs to the job's `spec.bundle.url`: an `oci://`
reference with the pin's registry, repository and tag, and, if the URL has a
digest, the pin's manifest. A pin of another reference (the URL was edited,
or the job is not one of a registry any more) is ignored everywhere (pod
specs, loads), a `BundlePinIgnored` warning event says so, and the job is
pinned again by the rules of jobs that have no pin (below).

**PEs pull the bundle.** A PE pod of a pinned job has an init container,
`bundle`, that pulls the bundle before the PE starts:

- It runs `streams-k8s-bundle-pull` of the controller's own image
  (`STREAMS_CONTROLLER_IMAGE`, which the chart sets to the controller
  container's image; never the job's `spec.processingElement.image` or
  `processingElements.image`, which may be an older runtime), with the
  instance's image pull policy, the PE's resources and the PE pod's image
  pull secret: the controller's registry client in a short Java process
  (`com.ibm.streams.controller.bundle.oci.BundlePull`), with the
  controller's rules and settings: HTTPS unless the registry is one of
  `STREAMS_INSECURE_REGISTRIES`, the CA certificates of
  `controller.registryCA` and the proxy of `controller.registryProxy` (the
  controller passes them to the init container); the credentials sent to
  the registry and to the token service its challenge names, never over
  plain HTTP but to an insecure registry, redirects followed without them
  once they leave the origin and never from HTTPS to HTTP; the 512 MiB
  limit; timeouts of 60 s (10 minutes for the blob). It pulls the blob by its digest (`GET /v2/<repository>/blobs/<digest>`,
  no manifest), streams it to a file of an `emptyDir` volume mounted at
  `/bundle`, checks its size and digest against the pin, and only then
  renames it to `/bundle/bundle.sab`.
- It logs the pull, with its size and time:
  ```
  streams-k8s-bundle-pull: pulling kind-registry-auth:5000/e2e/parallel@sha256:9f4e... (482137 bytes, manifest sha256:5d2c...) with the job's credentials over plain HTTP (insecure registry)
  streams-k8s-bundle-pull: pulled kind-registry-auth:5000/e2e/parallel@sha256:9f4e...: 482137 bytes in 412 ms (1.2 MB/s), digest verified, in /bundle/bundle.sab
  ```
  (`kubectl logs <pod> -c bundle`). A bundle that cannot be pulled or does
  not match fails the init container with a message that says why (also the
  container's termination message, `kubectl describe pod`): the pod fails,
  and the controller launches the PE again, with the backoff of
  [PEs that fail](#pes-that-fail).
- The PE container mounts the volume read-only and gets
  `STREAMS_SAB_FILE=/bundle/bundle.sab`: the bootstrap unpacks that file. It
  gets no `REDISCLI_AUTH`: it does not use the bundle repository.
- The init container runs as the PE (uid 2098), with the restricted security
  context and a read-only root file system; its pod mounts no service account
  token.

So a PE starts without the bundle repository and without the controller pod:
it needs the registry. (The PE then needs the controller's REST API to run,
as every PE.)

**Turning PE pulls off.** `processingElements.pullBundles: false`
(`STREAMS_PE_PULL_BUNDLES=false`) makes the PE pods of pinned jobs fetch the
bundle from the repository by name, as before, without an init container.
Jobs are still pinned, so width changes and resumed submissions load the
bundle the job was submitted with; but a PE that restarts reads what the
repository holds under the name then, and depends on the repository and the
controller pod again. Use it where the PE pods cannot reach the registries
and the controller can (egress rules or network policies that only allow the
controller out, a proxy that only the controller may use), or to go back to
the earlier behaviour.

**Credentials.** The job's `spec.bundle.secret` is mounted, as a file
(`/etc/streams/registry/config.json`, its `.dockerconfigjson` key alone),
into the init container only: it is in no argument and no environment
variable, the PE container does not mount it, and so the application's code
never sees it. The volume is optional: if the secret is gone, the init
container says that it cannot read the credentials and fails, instead of the
pod waiting for the volume. The kubelet reads the secret for the pod; the
controller still reads it too, at submission and width changes.

**Cost.** Each PE start now pulls the bundle from the registry: a job of N
PEs pulls it N times when it is submitted, and once more at each relaunch (a
failure, a deleted pod, a width change that changes the PE). That is
bandwidth and registry load proportional to bundle size and PE starts, and
counts against rate limits: Docker Hub limits anonymous and free accounts by
the number of pulls in a period, measured on manifest requests; the PEs ask
for the blob only, the controller for the manifest at submission, but other
registries meter blob downloads or bandwidth too. For many PEs, big bundles
or a rate-limited registry, use a registry in or near the cluster: a mirror
or a pull-through cache (distribution as a proxy, Harbor's proxy cache,
Zot's sync, the cloud providers' pull-through caches), and name the bundle
by that registry's URL. The init container's log line gives each pull's
size and time.

**Upgrades: jobs not pinned yet.** Jobs that an older controller submitted
have no pin, and their PE pods fetch the bundle from the repository. Such a
job is pinned only with positive evidence that the bundle is the one its PEs
run: the bundle's build ID (the `buildId` of its `bundleInfo.xml`, the
SHA-224 of its `bundle.tar`, which changes with any change of the
application's code, and which every AADL carries) must be the build ID of
every AADL of the job's config maps (an AADL without a build ID gives no
evidence, so such a job is not pinned). A controller that finds such a job
running when it starts tries, before it launches any of its PEs again:

1. the bundle that the repository holds under the job's bundle name, if the
   controller pulled it from the job's reference, it is unchanged since, and
   the registry still has it;
2. else what the reference names in the registry now (its blob is pulled,
   to read its build ID, and not stored).

With evidence, the job is pinned, the controller waits until its stores have
the pin, and the PE pods it creates from then on pull that bundle; the pods
that run keep running. Without (the repository lost the bundle, the tag
moved to another build), the job is not pinned: it runs on as before, its
PE pods fetch the bundle from the repository, and a `BundleNotPinned`
warning event on the job says why and what to do: submit it again, or name
its bundle by digest (`oci://<registry>/<repository>@sha256:...`). If the
registry cannot be asked, the job runs on unpinned meanwhile, a
`BundlePinFailed` warning event says so, and the pin is tried again after 10
seconds, then less and less often, at least once a minute. A width change
or a resumed submission of a job without a pin loads its bundle by the pull
policy, as an older controller did, and pins the job only if that bundle's
build ID is the one of its AADLs (else a `BundleNotPinned` event). PE pods
that an older controller created keep working: they read the repository,
where the controller still stores registry bundles at submission. A job
pinned by this controller should not go back to an older controller (whose
PE pods would read the repository).

Example: a private registry, a pinned bundle.

```bash
kubectl -n streams create secret docker-registry registry-pull \
  --docker-server=registry.example.com \
  --docker-username=robot --docker-password="$TOKEN"
digest=$(oras resolve registry.example.com/team/my-app:1.0)
kubectl -n streams apply -f - <<YAML
apiVersion: streams.ibm.com/v1
kind: Job
metadata:
  name: my-app
spec:
  bundle:
    url: oci://registry.example.com/team/my-app@$digest
    secret: registry-pull
YAML
kubectl -n streams get stj my-app                   # Submitted
kubectl -n streams exec deployment/osstreams -c repository -- \
  redis-cli --tls --cacert /etc/streams/tls/ca.crt \
  HGETALL apps:sources                              # where it came from
```

`deploy/examples/streams-job-oci.yaml` is such a job. On kind,
`tests/e2e/oci.sh` sets up local registries on the kind network as kind's
local registry guide does (see [End-to-end test](#end-to-end-test)).

### Placement: operators, PEs, pods and nodes

Operators run in processing elements (PEs), one process each; operators in
the same PE pass tuples by function call, PEs over TCP through their
services. The controller fuses the operators into PEs when the job is
submitted (`spec.fusion`, see [Submitting a job](#submitting-a-job)) and
creates one pod per PE, with one container. The Kubernetes scheduler places
the pods on nodes; the controller turns the application's placement
configuration into constraints in the pod spec:

| SPL placement | Pod spec |
|---|---|
| `hostColocation(id)` | pod affinity (`kubernetes.io/hostname`): PEs with the same id run on the same node |
| `hostExlocation(id)` | pod anti-affinity: PEs with the same id run on different nodes |
| `hostIsolation` | pod anti-affinity: no other PE of the same job runs on the PE's node (pods of other jobs may) |
| `host(pool)`, pool with tags | node affinity: nodes with every tag of the pool |
| `host(pool)`, pool of named hosts; `host(pool[i])` | ignored: the scheduler chooses |

A host pool's tags are conjunctive, as in Streams:
`createPool({tags=["ib","blue"]}, Sys.Shared)` asks for nodes that carry both
tags. A node carries the tag `T` if it has the label
`tags.streams.ibm.com/T` (any value), or the label
`streams.ibm.com/hostpool=T`, which earlier versions of the controller used
and which gives a node one tag at most:

```bash
kubectl label node worker-1 tags.streams.ibm.com/ib= tags.streams.ibm.com/blue=
```

Tags must be valid label names (at most 63 characters: letters, digits, `-`,
`_` and `.`, starting and ending with a letter or digit); the controller
refuses to submit a job whose host pools have other tags (a
`SubmissionFailed` event names the pool and the tag). A pool's `size` and
`Sys.Exclusive` are not enforced: any number of PEs may run on a tagged
node, alongside other jobs' PEs.

### Configuration of the controller

Environment variables (the chart sets them):

| Variable | Default | Meaning |
|---|---|---|
| `MY_POD_NAME`, `MY_POD_NAMESPACE` | required | the controller's pod and namespace (downward API) |
| `STREAMS_RUNTIME_IMAGE` | `$DOCKER_REGISTRY/$DOCKER_NAMESPACE/streams-runtime:7.<build type>` | image of the PE and consistent region operator pods, unless a job sets `spec.processingElement.image` |
| `STREAMS_IMAGE_PULL_POLICY` | `IfNotPresent` | their pull policy unless the job sets `spec.processingElement.imagePullPolicy` or `spec.imagePullPolicy` |
| `STREAMS_SERVICE_ACCOUNT` | unset (namespace default) | the controller's service account: that of the consistent region operator pods without `STREAMS_OPERATOR_SERVICE_ACCOUNT` |
| `STREAMS_OPERATOR_SERVICE_ACCOUNT` | unset | the consistent region operators' own service account (the chart's, `<fullname>-consistent-region-operator`, may not read secrets); the controller replaces the deployments of running operators that run as another (see [Permissions](#permissions)) |
| `STREAMS_LOG_LEVEL` | `INFO` | log4j level of the controller and the consistent region operators |
| `STREAMS_BUILD_TYPE` | `release` | build type in the default image name (the multi-architecture tag `streams-runtime:7.<build type>`), used only without `STREAMS_RUNTIME_IMAGE`; PEs with `runWithValgrind` then force `debug` |
| `DOCKER_REGISTRY`, `DOCKER_NAMESPACE` | `docker.io`, `openstreams` | the default image name |
| `STREAMS_CHECKPOINT_PATH`, `STREAMS_DATA_PATH` | unset | host paths mounted into every PE at `/checkpoint` and `/data`; the first is the checkpoint store of the jobs that name none (see [Consistent regions](#consistent-regions)) |
| `STREAMS_INSECURE_REGISTRIES` | unset | OCI registries (`host[:port]`, comma-separated) that bundles are pulled from over plain HTTP, by the controller and by the init containers of the PE pods (which get the same value); see [Bundle sources](#bundle-sources) |
| `STREAMS_REGISTRY_CA_FILE` | unset | PEM certificates that registries' TLS certificates may chain to, trusted besides the JVM's trust store |
| `STREAMS_REGISTRY_CA_CONFIG_MAP`, `STREAMS_REGISTRY_CA_SECRET`, `STREAMS_REGISTRY_CA_KEY` | unset, unset, `ca.crt` | the config map (or secret) and key of those certificates, which the controller mounts into the init containers of PE pods (as their `STREAMS_REGISTRY_CA_FILE`) |
| `STREAMS_REGISTRY_HTTPS_PROXY`, `STREAMS_REGISTRY_NO_PROXY` | unset | the HTTP proxy of the requests to registries and the hosts reached without it, for the controller and the init containers |
| `STREAMS_CONTROLLER_IMAGE` | the default runtime image | the controller's own image, which the init containers that pull bundles run |
| `STREAMS_PE_PULL_BUNDLES` | `true` | `false`: the PE pods of pinned jobs fetch the bundle from the repository |
| `STREAMS_PE_ALLOCATOR` | empty | heap allocator of the PEs, `mimalloc` or `glibc`: the PE containers get it as `STREAMS_ALLOCATOR`; empty: the image's default (see [Runtime image](#runtime-image)) |
| `STREAMS_REPOSITORY_PASSWORD` | unset (no `AUTH`) | the bundle repository's password (the chart sets it from the repository's secret); see [Bundle repository](#bundle-repository) |
| `STREAMS_REPOSITORY_SECRET` | unset (PE pods get no password) | the secret in the controller's namespace with the repository's password under the key `password`: PE pods get `REDISCLI_AUTH` from it |
| `STREAMS_API_TOKEN` | required | the instance's token of the REST API, which may do anything (the chart sets it from the API's secret); see [REST API](#rest-api) |
| `STREAMS_API_SECRET` | required | the secret in the controller's namespace with that token under the key `token`: consistent region operators get `STREAMS_API_TOKEN` from it (and PE pods, without job tokens) |
| `STREAMS_API_JOB_TOKENS` | `true` | each job gets a token of its own, which its PE pods get instead of the instance's (`false`: they get the instance's); the chart's `api.auth.jobTokens` |
| `STREAMS_TLS_SECRET` | unset (no TLS) | the TLS secret of the controller's REST API and the bundle repository; see [TLS](#tls) |
| `STREAMS_TLS_OPERATOR_SECRET` | `STREAMS_TLS_SECRET` | the TLS secret of the consistent region operators, which mount its `tls.crt` and `tls.key` |
| `STREAMS_TLS_CERT_FILE`, `STREAMS_TLS_KEY_FILE` | unset | the certificate and key of the REST API (the operators get the same variables, for the files of their secret); HTTPS only. Read again when they change |
| `STREAMS_TLS_CA_FILE` | unset | the CAs to trust (`ca.crt` of `STREAMS_TLS_SECRET`): the controller trusts them for the repository and publishes them, with those of `STREAMS_TLS_OPERATOR_CA_FILE`, in the config map `streams-tls-ca-bundle`, which the PE pods mount (their `STREAMS_TLS_CA_FILE`); the controller needs the four variables `STREAMS_TLS_SECRET`, `..._CERT_FILE`, `..._KEY_FILE`, `..._CA_FILE` or none |
| `STREAMS_TLS_OPERATOR_CA_FILE` | unset | the `ca.crt` of `STREAMS_TLS_OPERATOR_SECRET`, when it is another secret |
| `STREAMS_TLS_CA_SWITCH_DELAY` | `300` | seconds a server keeps its certificate when its files have one of another CA (a rotation), so that the clients trust the new CA first; the operators get the same value |
| `STREAMS_PROTECTED_SECRETS` | unset | more secrets (comma-separated) that no job may name, besides those the variables above name (the chart: its CA's); see [Permissions](#permissions) |
| `STREAMS_TELEMETRY`, `STREAMS_TELEMETRY_K8S_SPANS`, `STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES`, `OTEL_*` | unset (off) | OpenTelemetry of the controller and the consistent region operators; see [Telemetry](#telemetry-opentelemetry) |

### Permissions

What the controller calls (fabric8 kubernetes-client 7.9, JDK HTTP client):

- In its namespace: get, list, watch, create, update, patch and delete the
  eight Streams resources, pods, services, config maps and deployments
  (apps/v1); get, update and patch `streamsprs/status`; create and update
  events; get secrets (the one a job names in `spec.bundle.secret`: a GitHub
  token or registry credentials); get secrets, and with `api.auth.jobTokens`
  create them (the jobs' tokens, owned by their jobs: the garbage collector
  deletes them); with `tls.dataPlane.enabled`, create, update and watch them
  (the data-plane CA's secret and the jobs' certificates, renewed in place,
  checked at once when they change: every secret of the namespace, RBAC
  cannot limit it to names or types; see
  [TLS between PEs](#tls-between-pes-the-data-plane) for the admission
  policy, `tls.dataPlane.admissionPolicy`, that keeps the data plane's
  secrets to the controller);
  create and list
  Jobs (batch/v1) and get
  persistent volume claims, for the checkpoints of deleted jobs: the Job that
  deletes them, and the claim they are on, which must exist (see
  [Consistent regions](#consistent-regions); their records are config maps).
  Owner references set `blockOwnerDeletion`, which needs `update` on
  `<owner>/finalizers` where the `OwnerReferencesPermissionEnforcement`
  admission plugin is on (OpenShift).
- Cluster-wide, read-only: list `customresourcedefinitions` (it looks its
  CRDs up at start and fails fast if one is missing) and list `nodes` (number
  of PEs for automatic fusion; hosts given by IP address).
- The consistent region operator watches ConsistentRegion, PE and pod
  resources of its job, writes its ConsistentRegions and marks its
  ConsistentRegionOperator started. With the chart it runs as a service
  account of its own (`STREAMS_OPERATOR_SERVICE_ACCOUNT`,
  `<fullname>-consistent-region-operator`, `consistentRegionOperators.serviceAccount`)
  whose Role has only that: get, list and watch `streamscrs`, `streamspes`
  and pods, create, update and patch `streamscrs`, get, update and patch
  `streamscros`, update `streamsjobs/finalizers`; no secrets, no pods, no
  deployments, nothing cluster-wide (unlike the controller, it does not
  look the CRDs up). Without it, the controller's service account, as
  before.
  The controller replaces the deployment of a running operator whose
  service account (or TLS setting, or job token) is not the one it would
  give it.
- PEs never call the Kubernetes API: their pods do not mount a service
  account token; nor do the pods of the Jobs that delete the checkpoints of
  deleted jobs. The PE pods of a job pinned to a bundle of a registry mount
  the job's registry secret (into their init container): the kubelet reads
  it, as for the secrets below.
- The secrets of the bundle repository's password, of the REST API's
  instance token and of the TLS certificate need no permission: the
  controller gets them from its environment and its volume,
  and the PE pods and consistent region operator deployments it creates refer
  to the secrets by name (`secretKeyRef`, secret volumes); the kubelet reads
  the secrets for all of them, the jobs' token secrets too. The controller's
  `get` on secrets (for the jobs' credentials and tokens) would let it read
  the CA's secret of the chart, which it never does, and its `create` (RBAC
  cannot limit it to names) would let it create any secret. Kubernetes does
  not check the rights of whoever creates a pod on the secrets the pod
  refers to, so whoever may create pods in the namespace may read the
  password and every token: the namespace is the boundary.
- **No job may name a secret of the installation** in `spec.bundle.secret`,
  `spec.processingElement.appPropertiesSecret` or `restrictedPropertiesSecret`
  (its PEs would mount it, or the controller would send it to the job's
  URL): the secrets that the controller's variables name (password, token,
  TLS secrets), those of `STREAMS_PROTECTED_SECRETS` (the chart's CA),
  those with the label `app.kubernetes.io/part-of=osstreams` (the chart's,
  cert-manager's for its `Certificate`s, and the jobs' tokens), Helm's
  release secrets (type `helm.sh/release.v1`: they hold the rendered chart,
  its keys included), service account tokens, the jobs' tokens (type
  `streams.ibm.com/api-token`: a job's PEs would act for another job), the
  data plane's secrets (types `streams.ibm.com/data-tls` and
  `streams.ibm.com/data-tls-ca`, and the CA's secret by its name: a job's
  PEs would have another job's key, or the CA's), and
  any secret with a name of the form of the jobs' tokens
  (`<name>-api-token-<10 letters and digits>`, what the controller names
  them) or of their data-plane secrets (`<name>-data-tls-<10 letters and
  digits>`), whether it exists or not; other names with `-api-token-` or
  `-data-tls-` in them are allowed.
  The submission fails (`SubmissionFailed`, with an
  event: `... names the secret <name>, which a job may not use: ...`). The
  controller neither mounts nor reads such a secret for a job accepted
  earlier (by an earlier controller, or whose secret became one of the
  installation since): the PE whose pod would mount it waits for its pod
  rather than run without it, and a Warning event `SecretRefused` on the
  job says why (submit the job again with another secret).

The chart grants exactly this: a Role and RoleBinding in the release
namespace and a read-only ClusterRole. The 2021 templates bound a
ClusterRole with `*` on these resources to the group
`system:serviceaccounts`, i.e. every service account of the cluster.

## Parallel regions: width and autoscaling

Every parallel region of a job (`@parallel` in SPL) is a ParallelRegion
resource named `<job>-<region index>`; `spec.alias` is the region's name in
the application and `spec.width` its number of channels. The application sets
the width (or a submission-time value, or the job's `spec.parallelRegions`)
when the job is submitted; it can change while the job runs:

```bash
kubectl -n streams get streamsprs                 # NAME ALIAS WIDTH CURRENT
kubectl -n streams scale streamspr/my-app-0 --replicas=4
kubectl -n streams patch streamspr my-app-0 --type merge -p '{"spec":{"width":4}}'
kubectl -n streams get streamspr my-app-0 --subresource=scale -o yaml
```

The controller's REST API sets it too, with its token: `PUT
/api/state/job/<job>/pr/<alias>/width` (see [REST API](#rest-api)).

### What a width change does

The controller resubmits the job as its next generation (status
`Submitting`, `spec.generationId` one more):

1. It loads the bundle again: from the bundle repository (it must still be
   there), or, for a job pinned to a bundle of a registry, the pinned bundle,
   from the repository or the registry by digest, whatever the tag names now
   (see [Bundle sources](#bundle-sources)). It builds the application's
   model with the new width and fuses it again, keeping every operator in the
   PE it runs in: PE IDs do not change.
2. It creates the PEs of new channels, and restarts (a new pod, the launch
   count goes up) the PEs whose AADL changed: the region's channels, which
   know the width, and the PEs connected to the region, upstream (the split
   is in their output port) and downstream (the merge is in their input
   port). PEs whose AADL did not change keep running.
3. Once the pods of the new generation run, it deletes the PEs of removed
   channels and the services and config maps of the previous generation, and
   the job is `Submitted` again. The region's `status.width` becomes the new
   width.

In the end-to-end test on kind each change takes a few seconds.

- **Tuples in flight.** Without a consistent region, the tuples queued in
  the PEs that restart, and in their connections, are lost, and the restarted
  operators start over without their state (a Beacon counts from 0 again).
  The PEs that keep running keep their state.
- **Consistent regions.** Jobs with consistent regions refuse width changes
  (`status.message`, a `ParallelRegionWidthChangeFailure` warning on the
  job): resubmitting them would create their consistent region operator a
  second time, which fails, and reset the state of their regions.
- **One change at a time.** A width asked for while the job is being
  submitted (its first submission or another width change) waits until it is
  `Submitted`; then the width asked for last is applied, and widths asked for
  in between are skipped. A resubmission changes one region: changes of
  several regions are applied one after the other.
- **Limits.** At least 1: the CRD refuses 0 and negative widths (`kubectl
  scale --replicas=0` fails), and so does the controller. There is no maximum
  but the cluster's capacity: give autoscalers one.
- **PE pods follow the width only when channels get their own PEs**: with
  `spec.fusion.legacy: true` every operator runs in its own PE unless the
  application's placement says otherwise, and a region of width N has N PE
  pods. With `manual` or `automatic` fusion the number of PEs is fixed and the
  channels are fused into them.

The controller writes the status through the status subresource:

| Field | |
|---|---|
| `width` | the width the running generation of the job has |
| `selector` | label selector of the pods of the PEs that run the region's channels, e.g. `app=streams,svc=pe,streams.ibm.com/job=my-app,streams.ibm.com/pe in (1,3,4)` |
| `observedGeneration` | the `metadata.generation` whose `spec.width` the job runs with |
| `message` | why the width asked for was not applied, if it was not |

A completed width change sends a `ParallelRegionWidthChangeSuccess` event on
the ParallelRegion.

### Scale subresource

The CRD declares the `scale` subresource (`specReplicasPath: .spec.width`,
`statusReplicasPath: .status.width`, `labelSelectorPath: .status.selector`),
which `kubectl scale`, the HorizontalPodAutoscaler and KEDA use, and the
`status` subresource. Helm does not upgrade CRDs: after upgrading the chart,
run `kubectl apply -f deploy/helm/osstreams/crds/`. With an older CRD the
controller logs a warning and writes the status with the resource; width
changes through `spec.width` still work, `kubectl scale` and autoscalers do
not.

### Autoscaling

The HorizontalPodAutoscaler and KEDA scale a ParallelRegion as they scale a
Deployment, with `scaleTargetRef: {apiVersion: streams.ibm.com/v1, kind:
ParallelRegion, name: <job>-<index>}`; both may use the scale subresource of
any resource by default. Pods metrics are averaged over the pods that
`status.selector` selects: the region's channels.

The PEs serve Prometheus metrics on port 9696 (service port `sys-metrics`),
labelled with the Streams job (`job`) and the PE ID (`pe`); the operator
metrics add the operator's name (`name`, e.g. `Tagged[1]`), its name without
the channel (`logical_name`, `Tagged`) and the port (`op_port`). A PE
refreshes them every 5 seconds from the counters the runtime keeps anyway:
no cost per tuple. For a region:

- `op_output_n_tuples_submitted` (counter) of the operator that feeds the
  region, on the port that does (`logical_name`, `op_port`): its rate is the
  rate of the tuples into the region, what the region is asked to handle,
  whether or not its channels keep up. This is the metric of the tested
  setup below: one channel per so many tuples per second. When the channels
  fall behind, the tuples pile up in the socket buffers between the PEs
  (megabytes) before the operator that feeds the region has to wait, so the
  rate stays the load for that long; once it waits, the rate is what the
  channels handle, as below.
- `op_input_n_tuples_processed` (counter) of the region's operator: what the
  channels handle. It is the rate into the region while they keep up, and
  what they manage when they do not: a policy on it widens a saturated
  region only if its threshold is below what one channel can handle, one
  step at a time (each a restart, see below). The HorizontalPodAutoscaler
  example averages it over the channels' pods.
- `pe_output_congestion_factor` (gauge, 0 to 100) of the PE that feeds the
  region, per connection: how long it waited on the connections to channels
  that cannot keep up (TCP flow control). It only rises once those socket
  buffers are full, minutes at small tuples and low rates, and tells that
  channels fall behind, not how many more the region needs.
- `op_input_n_tuples_queued`, `op_input_queue_size` (gauges): tuples queued
  at the region's input ports, for threaded ports only (`threadedPort`,
  `@threading(model=dedicated)`); 0 otherwise. The queue fills as soon as
  the channels fall behind, but like the congestion factor it tells that
  they do, not how many more the region needs.
- CPU of the channels' pods, through metrics-server (an HPA `Resource`
  metric): give the PEs CPU requests (`spec.processingElement.resources`).

#### The tested setup: KEDA, the Prometheus Operator and the chart's ServiceMonitor

`tests/e2e/autoscale.sh` runs this on kind (see
[End-to-end test](#end-to-end-test)), for a job whose source, `Load`, feeds a
parallel region of width 1, `Work` (the ParallelRegion `autoscale-0`), whose
channels handle up to 100 tuples per second each:

1. The Prometheus Operator (its release's `bundle.yaml`, v0.95.2) and a
   Prometheus (v3.16.0) that selects the chart's ServiceMonitor, through the
   label the chart gives it:

   ```yaml
   # values of the chart
   metrics:
     serviceMonitor:
       enabled: true
       interval: 5s      # the test's: 30s by default
       labels:
         release: e2e    # what the Prometheus selects
   ---
   apiVersion: monitoring.coreos.com/v1
   kind: Prometheus
   metadata:
     name: e2e
     namespace: monitoring
   spec:
     serviceMonitorSelector:
       matchLabels:
         release: e2e
     serviceMonitorNamespaceSelector: {}   # the release's namespace too
   ```

   With kube-prometheus-stack, set `labels` to what its Prometheus selects
   (`release: <its release>` by default). The ServiceMonitor scrapes the
   services of the PEs and of the consistent region operators, port
   `sys-metrics`, with `honorLabels`: the series keep the PE's `job`, the
   Streams job, and get `namespace`, `pod` and `service` from Prometheus.
   Prometheus's service account must list and watch services, endpoints,
   endpoint slices and pods in the release's namespace, the only one the
   ServiceMonitor names (`namespaceSelector`): the test gives it a Role and
   a RoleBinding there, no cluster role. The PE pods need no network policy
   for it (the chart's restricts the controller pod only).
2. KEDA 2.21.1 (its release's `keda-2.21.1-core.yaml`) and the ScaledObject
   `tests/e2e/manifests/autoscale-scaledobject.yaml`:

   ```yaml
   apiVersion: keda.sh/v1alpha1
   kind: ScaledObject
   metadata:
     name: autoscale-0
   spec:
     scaleTargetRef:
       apiVersion: streams.ibm.com/v1
       kind: ParallelRegion
       name: autoscale-0
     minReplicaCount: 1
     maxReplicaCount: 4
     advanced:
       horizontalPodAutoscalerConfig:
         behavior:
           scaleUp:
             stabilizationWindowSeconds: 0
           scaleDown:
             stabilizationWindowSeconds: 120
     triggers:
       - type: prometheus
         metadata:
           serverAddress: http://prometheus-operated.monitoring.svc:9090
           query: >-
             sum(rate(op_output_n_tuples_submitted{namespace="streams",
             job="autoscale", logical_name="Load", op_port="0"}[1m]))
           threshold: "60"
           ignoreNullValues: "false"
   ```

   KEDA makes the HorizontalPodAutoscaler `keda-hpa-autoscale-0`, whose
   external metric is the query's value; with the default `metricType`
   `AverageValue` the width is that value divided by the threshold, rounded
   up, from 1 to 4: 40 tuples per second, 1 channel; 160, 3.

   `ignoreNullValues: "false"` matters: by default (`true`) KEDA's
   Prometheus scaler takes an empty result for 0, so a lost target (the
   source's PE not scraped, a label that changed, Prometheus restarted)
   would narrow the region to `minReplicaCount` as surely as a load that
   drops. With `"false"` an empty result is an error: the autoscaler gets
   no value (`ScalingActive` False, `FailedGetExternalMetric` events) and
   keeps the width until the metric is back. That is also what happens when
   a job starts, until Prometheus has two scrapes of its source (the test
   checks it: the width stays 1). Checked once by hand on kind with the
   test's job at width 3 and the chart's ServiceMonitor deleted: with
   `"false"` the width stayed 3 for the 4 minutes watched, the autoscaler
   without a value once the query's range had emptied; switched to `"true"`,
   the width went to 1 within 15 seconds. While the range empties, the rate
   falls before it is gone (here from 150 to 30 in 45 seconds): the
   scale-down window, longer than the range, is what keeps the width then.

What the test shows (three local kind runs and one in CI): at 40 tuples per
second the width stays 1, first while the autoscaler has no value (a
`FailedGetExternalMetric` event before Prometheus has a rate), then with
the query at 40 and the autoscaler wanting 1. Raised to 160, the width went
to 2 after about 20 seconds, while the query's range filled with the new
rate, and to 3 after 66 to 72 (the job's generations 1 and 2),
and stayed 3 through the dip after the last restart: the query fell to 115
for a moment, the autoscaler's recommendation to 2, and the scale-down
window kept 3. Back to 40, the width went to 2 after about 150 seconds and
to 1 after 160 to 175. Each change resubmitted the job and launched its PEs again;
in each generation the sink printed every tuple of the source's run once
(15000 tuples at width 3), none missing.

`deploy/examples/parallel-region-keda.yaml` is the same for the job of the
examples, with production windows; `deploy/examples/parallel-region-hpa.yaml`
does it with a HorizontalPodAutoscaler and prometheus-adapter, on the
channels' `op_input_n_tuples_processed`: that one was run by hand on kind
when the scale subresource was added (prometheus-adapter 0.12.0, from 1 to 3
channels and back), and is not part of the end-to-end test. CI checks both
against their schemas (`tests/helm/validate.sh`).

Caveats:

- **Missing metric.** Set `ignoreNullValues: "false"` (above): KEDA's
  default narrows the region to its minimum whenever the query is empty.
  KEDA's `fallback` (a fixed width after so many failures) is the other way
  to handle it; the test uses neither: the width stays.
- **KEDA reads every secret.** The operator of KEDA's release manifest has
  `get`, `list` and `watch` on the secrets of every namespace (for its
  TriggerAuthentications), the chart's included: the bundle repository's
  password, the REST API's and the jobs' tokens, the TLS keys. In
  production install KEDA with its Helm chart and
  `permissions.operator.restrict.secret=true` (and
  `permissions.metricServer.restrict.secret=true`): it then reads the
  secrets of its own namespace only, and this ScaledObject needs none; or
  limit it to some namespaces (`watchNamespace`). Otherwise whoever
  controls KEDA's namespace can read the release's secrets.
- **Cooldowns.** Every width change restarts the region's channels and the
  PEs next to it, which loses their tuples in flight (see
  [What a width change does](#what-a-width-change-does)), and the rate
  dips: no tuple while the PEs restart, and a lower rate for as long as the
  query's range after. The scale-down stabilization window must be longer
  than the range, the restart and the autoscaler's period (15 seconds)
  together, or the dip after a scale-up scales the region down again; the
  test's is 120 seconds for a 1 minute range. In production keep both
  windows at minutes (the example: 2 and 10). With KEDA they go in
  `advanced.horizontalPodAutoscalerConfig.behavior`: its `cooldownPeriod`
  only applies to scaling to zero, which a region cannot.
- **Range and interval.** The range of `rate()` should hold at least 4
  scrapes, and is better long next to the PEs' 5 second refresh: with a
  30 second range and 5 second scrapes, the value can be a fifth off. The
  test uses 5 second scrapes and a 1 minute range; with the chart's default
  30 second interval use `[2m]` or more.
- **Minimum and maximum.** `minReplicaCount` (`minReplicas`) at least 1:
  the CRD refuses width 0. Give a maximum: nothing else bounds the width but
  the cluster.
- **Threshold.** Below what one channel handles. On the rate into the region
  the width follows the load in one or two steps (the rate ramps up over the
  range); on the channels' processed rate, a threshold above it never
  widens a saturated region.
- **Consistent regions.** Jobs with consistent regions refuse width changes
  (`status.message`, a `ParallelRegionWidthChangeFailure` warning): an
  autoscaler would keep asking. Do not autoscale their regions.
- **One change at a time.** The controller applies the width asked for
  last once the job is `Submitted` again: an autoscaler that changes its
  mind during a resubmission costs one restart, not two.

## Consistent regions

A consistent region (`@consistent` in SPL) is Streams' at-least-once
mechanism: the operators of the region checkpoint their state together,
periodically or when an operator of the region asks, and when a PE of the
region fails, every operator of the region goes back to the last consistent
state and the sources replay the tuples since. On Kubernetes, for a job with
consistent regions, the controller creates:

| Resource | Name | |
|---|---|---|
| ConsistentRegion (`streamscrs`, `stcr`) | `<job>-cr<index>` | one per region: its settings (trigger, period, drain and reset timeouts, `maxConsecutiveResetAttempts`, PEs, start and trigger operators) and its state, which the operator keeps in the spec |
| ConsistentRegionOperator (`streamscros`) | `<job>-consistent-region-operator` | the job's consistent region operator |
| Deployment | `<job>-consistent-region-operator` | the operator: one pod of the runtime image (`com.ibm.streams.controller.consistent.Main`), with the controller's service account: it watches the job's ConsistentRegion, ProcessingElement and pod resources and writes the ConsistentRegions |
| Service | `streams-<job>-consistentregion-api` | headless; port 10000, its REST API (see [REST API](#rest-api)), 9696, its metrics |

They belong to the job and go with it.

**How it works.** The operator runs the state machine of every region of the
job (in Streams, the job control plane's): it starts a drain at every period
of a periodic region, or when the trigger operator of an operator-driven
region asks; it collects the checkpoint and reset completions of the PEs;
it resets a region when one of its PEs was unhealthy and is healthy again
(its pod of its current launch runs, and it reports full connectivity), when
an operator asks, and when a drain or a reset times out; it gives up after
`maxConsecutiveResetAttempts` resets without a checkpoint
(`MAXIMUM_RESET_ATTEMPTS_REACHED`) until a forced reset. It writes the
region's new state to its ConsistentRegion before it tells the PEs, so that
an operator that restarts goes on from there (and resets every region
first). It tells the PEs through a notification board that each PE polls
(`GET /api/consistentregion/pe/<pe>`, every 5 seconds) and a UDP datagram to
port 10001 of the PE's service, which brings the notification at once; the
PEs report through the same API (`K8SConsistentRegionThread`,
`K8SPlatform`), with the token. The operators checkpoint to the job's
checkpoint store.

**Start-up.** The controller creates the job's operator before the pods of
its PEs, but they start together, and the PEs usually run first: the
operator is a JVM, which lists its regions, the job's PEs and their pods
before it knows the health of a region. Meanwhile:

- A region is `STARTED` until every PE of the region runs (the pod of its
  current launch) and reports full connectivity; then it is healthy for the
  first time, and `PROCESSING`. A periodic region drains at its first
  period after that.
- The operator serves its API at once; the requests of the PEs wait in its
  queue until it has listed its regions. A start operator waits for the
  operator's API before it drains or resets (`connectToJCP`, 180 seconds at
  most, then its PE fails), not before it submits: the sources run from the
  start.
- The trigger operator of an operator-driven region drains when it asks
  (`makeConsistent`: at once, as Streams documents it), whether the operator
  knows the region healthy or not; the e2e application's Beacon asks after
  100 tuples, 2 seconds after its start. A drain asked for while the region
  is `STARTED` is held (`spec.drainHeld` of the ConsistentRegion, there only
  while it is held, and a line in the operator's log), with the checkpoint
  completions that the PEs report
  for it, until the region is healthy for the first time: then it completes,
  and is the region's first consistent state, or, if completions are
  missing, goes on as a drain, with the drain timeout from then. The trigger
  operator waits in `makeConsistent` meanwhile: the region's source pauses
  until the operator sees the region healthy, a few seconds.

So the start of a job resets no region: the first reset of a region is from
a checkpoint, and its sources replay from there. A region resets to its
initial state (sequence ID 0: the operators' `resetToInitialState`, and the
sources replay from their start, what the sinks may have had already) only
after a failure before its first checkpoint, as Streams resets a region
after a failure only: a PE of the region launched again before the region
was healthy (not a clean start, the held drain goes), a restart of the
operator (it resets every region once healthy), a reset that an operator
asks for (`ConsistentRegionContext::reset`), a drain or reset that times
out, or a drain asked for before the region is healthy that the operator
cannot hold (of another sequence ID than the region's). Before, every drain
asked for while the region was `STARTED` made the region reset once healthy:
in a CI run the operator listed the PEs' pods 2.5 seconds after the PEs
started, under a second after the Beacon's first drain, and the region reset
to 0 (1 start of about 60 on CI; in 12 more the region was healthy less than
a second before the first drain).

What keeps a held drain consistent is the transport, not the operator's
view of the region's health (launch counts, pods, the connectivity that the
PEs report, which the operator may not have seen yet). A PE reports a drain
complete once its DrainMarker came through each of its connections of the
region, after the tuples sent before it (a connection keeps their order). A
static connection that breaks and connects again, without either PE launched
again (a network fault), may lose what was in flight; then its sender, an
operator inside a region, drops every tuple and DrainMarker that it sends
until a ResetMarker passes (`PEImpl::configureAutoRetryAfterReconnect`,
`TCPConnection::doWriteAfterReconnect`; ctest `transport-reconnect-test`).
This holds per PE output port, after the operator of each: until
`mod/cr-startup`, every output port of a PE had the setting of its port 0
(`PETransportOPortCollection::open` indexed the settings with a counter
that never moved), so in a PE with ports of operators inside and outside a
region, a port inside the region could send again after a reconnection,
past tuples lost in flight, and a drain then complete without them; or a
port that leaves the region dropped everything after a reconnection, for
good (no ResetMarker passes the end of a region). Each PE logs the setting
of each port at its start (`PE output port <n> to '<label>': drops until a
reset` or `sends again after a reconnection`), and `consistent.sh` checks
it on a PE with one port of each kind.
So a drain whose DrainMarker did not cross the connection before it broke
never completes: once the region is healthy, the held drain goes on and
times out (`drainTimeout`, 180 seconds unless the application says
otherwise), and the region resets. A drain whose DrainMarker crossed before
is consistent, and the next one times out the same way. The same holds for
every drain; when the operator sees the connectivity drop (in `PROCESSING`),
it resets the region sooner.

An operator that restarts writes every region `STARTED` and not healthy,
and resets it once healthy. One that restarts before it saw a region healthy
finds it so already: its write changes nothing, the API server keeps the
resource version and the watch brings no modification, and the operator
goes on at once (before, it waited for that modification for good: the
region stayed `STARTED`, a held drain neither completed nor reset, and the
trigger operator waited in `makeConsistent`). The write sets these two
fields only (a JSON patch), and is tried again until the API server takes
it.

A controller or operator of an earlier version refuses fields that it does
not know, so it cannot read a ConsistentRegion while a drain is held
(`spec.drainHeld`, the seconds between a job's start and its region's first
health): do not roll the image back while jobs with consistent regions
start, or remove the field (`kubectl -n <ns> patch streamscr <region>
--type=json -p '[{"op":"remove","path":"/spec/drainHeld"}]'`). This version
ignores the fields of a later one.

`kubectl get streamscrs` shows each region's trigger, state, the sequence ID
of its last completed checkpoint (its last consistent state) and the reset
attempts since; `spec.lastConsistentStateTime` and `spec.lastResetTime` (ms
since the epoch) date the last checkpoint and the last completed reset:

```bash
$ kubectl -n streams get streamscrs
NAME     TRIGGER           STATE        CHECKPOINT   RESETS
cr-cr0   periodic          PROCESSING   57           0
cr-cr1   operator driven   PROCESSING   28           0
```

**Checkpoint store.** `spec.processingElement.checkpointDataStore` of the
job; every PE pod gets it as `STREAMS_CHECKPOINT_REPOSITORY` and
`STREAMS_CHECKPOINT_REPOSITORY_CONFIGURATION`:

| `checkpointDataStore` | The checkpoints are |
|---|---|
| `fileSystem: {volumeClaim: {name: <claim>, subPath: <dir>}}` | files on a PersistentVolumeClaim of the job's namespace, mounted at `/checkpoint` in every PE pod (`/checkpoint/<domain>/<instance>/<job ID>/<operator index>`). A PE launched again, in a new pod, mounts the same claim and finds them. PEs on several nodes need a `ReadWriteMany` claim (NFS, CephFS, a cloud file share); PEs on one node can share a `ReadWriteOnce` claim (the end-to-end test does, on kind's local path provisioner). Works with the `restricted` Pod Security Standard. |
| `fileSystem: {path: <dir>}` (`path` defaults to `/checkpoint`) | files in a `hostPath` volume of each PE's node: a PE launched on another node does not find them. Refused by the `baseline` and `restricted` Pod Security Standards. |
| none, with the controller's `STREAMS_CHECKPOINT_PATH` (the chart's `controller.checkpointHostPath`) | the same, in that host path. |
| `redis: {service, replicaCount, shardCount, restrictedProperty}` | in an external Redis: the controller finds its servers by the DNS A records of `service` (a headless service), port 6379, when it submits the job. The runtime image has the adapter (`libstreams-spl-redis-store-adapter.so`) and hiredis; no test covers it. |

A job with consistent regions and none of these is refused (a
`SubmissionFailed` event on the job says why): the operators of its regions
would fail as their PEs start, at every launch.

**The checkpoints of a deleted job** are deleted from a claim
(`fileSystem.volumeClaim`), and only those of a deleted job: deleted pods,
evictions, PEs launched again and restarts of the controller keep them. A PE
cannot tell the deletion of its job from the deletion of its pod (both are a
SIGTERM, and a PE stops as a PE, see [PEs that fail](#pes-that-fail)), so the
controller deletes them (`CheckpointCleanup`):

1. When the job gets its ID, the controller records its checkpoints: a config
   map `<job>-checkpoints-<the first 8 characters of the job's UID>` (labels
   `app=streams`, `svc=checkpoint-cleanup`, `streams.ibm.com/job-id`,
   `streams.ibm.com/job-uid`) with the job's name, UID and ID, the claim and
   its `subPath`. The job does not own it: it outlives the job.
2. Once the job is gone (from the controller's stores and from the API
   server), no PE or running pod is left of it, nor of another deleted job
   with its ID (a pod that terminates may still write, and jobs with the
   same ID share the directory), no job has its ID (the API server's list of
   the jobs says so too), and the claim exists, the controller creates a Job
   with the record's name. Its pod runs
   the controller's runtime image (`STREAMS_RUNTIME_IMAGE`, with the job's
   `imagePullSecret`) with the PEs' pod security (`restricted`: uid 2098, no
   capability, no service account token) and a read-only root file system,
   mounts the claim at `/checkpoint` as the PEs do (with the same `subPath`),
   and deletes `/checkpoint/kubernetes/<namespace>/<job ID>`, the job's
   directory and nothing else. The controller computes that path from its
   own namespace and the job's ID, a number, and checks every part (no empty,
   `.` or `..` part, no `/` in one, never the root of the store), and the
   script gets it as an argument. The PEs of every job of the namespace write
   below the mount, so any part of the path could be a symbolic link: the
   script moves to the parent directory (`cd -P`) and goes on only if it is
   the path itself (`pwd -P`), no link on the way; otherwise it refuses
   (exit 2: `refusing to delete ...`, and the Job fails). From there a link
   made elsewhere changes nothing, and `rm` follows none (a link in the
   job's directory, or the directory itself if it is one, is deleted, not
   what it points to). The Job has `backoffLimit` 3, `activeDeadlineSeconds`
   600 (a claim that cannot be mounted fails it) and
   `ttlSecondsAfterFinished` 3600.
3. When the Job completes or fails, the controller reports it and deletes the
   record. A failed cleanup is not tried again: delete the directory by hand.
   A claim that is gone (or being deleted) has nothing to delete: the record
   is deleted with an event that says so.

Each step is an event on the job (`CheckpointCleanup`; `CheckpointsDeleted`,
or the warning `CheckpointCleanupFailed`) and a line in the controller's
log. The events outlive the job: `kubectl get events --field-selector
involvedObject.name=<job>`.

There is no finalizer on the job: its deletion never waits for the cleanup,
nor for a controller (a job with a finalizer would stay `Terminating`, its
PEs running, while no controller runs, and would hold up the deletion of the
namespace once the chart is uninstalled). The record, made before the job
can be deleted, is what survives the controller: a controller that starts
reads the records before it launches any job, and goes on with them once its
first lists are in (see [Controller restarts](#controller-restarts)). A job
deleted while no controller ran is cleaned up by the next one, and a cleanup
Job that finished meanwhile is reported.

**Job IDs never go back.** A job's checkpoints are in a directory named by
its ID, so a new job must never get the ID of an earlier one: it would find
its checkpoints (a cleanup that failed, a host path or Redis store), or lose
its own to that job's cleanup. The controller keeps the next job ID in the
config map `streams-job-ids` (labels `app=streams`, `svc=job-ids`), which it
writes before a job gets its ID; without it (an upgrade), the first ID is
past those of the jobs and of the records. The job config map of a job is
named after the job, so a job may not be named `streams-job-ids` (a
`SubmissionFailed` event says so). A job whose ID cannot be written gets
none, as when its submission fails.

**Names.** A record and its cleanup Job are the controller's only with its
labels (`svc=checkpoint-cleanup`) and the job's UID: a config map or a Job of
that name that is not (another job named like a record, say) is neither
taken for its own nor deleted. A record is deleted with its resource version
as a precondition. A Job name that is taken fails the cleanup
(`CheckpointCleanupFailed`).

**Who can delete checkpoints.** The records are config maps of the
namespace, and the controller trusts the job name, UID, ID, claim and
sub-path it finds in them, after it checked their form. So whoever can
create or change config maps in the namespace can have the controller
delete `kubernetes/<namespace>/<ID>` under the sub-path of any claim of the
namespace, for an ID that no job has. As for the REST API's token, the
namespace is the boundary.

There is no switch to keep the checkpoints of deleted jobs: a new job does
not resume from them (it gets another ID), and a later job given the same ID
would read them. To keep those of a job, copy them before you delete it.

From the end-to-end test (`tests/e2e/consistent.sh`, step 7), where the
controller pod is deleted with the job: the new controller, which started 3
seconds later, found the record and created the cleanup Job a second after
that; the checkpoints were gone 7 seconds after the deletion:

```bash
$ kubectl -n streams get configmaps -l svc=checkpoint-cleanup    # the job runs
NAME                      DATA   AGE
cr-checkpoints-979e8236   5      3m29s
$ kubectl -n streams delete stj cr
$ kubectl -n streams get jobs -l svc=checkpoint-cleanup
NAME                      STATUS     COMPLETIONS   DURATION   AGE
cr-checkpoints-979e8236   Complete   1/1           2s         3s
$ kubectl -n streams logs job/cr-checkpoints-979e8236
deleted /checkpoint/kubernetes/streams/0 (46 files)
$ kubectl -n streams get events --field-selector involvedObject.name=cr | grep Checkpoint
10s   Normal   CheckpointCleanup    job/cr   Job deleted: deleting its checkpoints, /checkpoint/kubernetes/streams/0 on the claim cr-checkpoints, Job cr-checkpoints-979e8236
6s    Normal   CheckpointsDeleted   job/cr   Deleted the checkpoints of the job, /checkpoint/kubernetes/streams/0 on the claim cr-checkpoints
```

Host path stores (`fileSystem.path`, the controller's `STREAMS_CHECKPOINT_PATH`)
and the Redis store are not cleaned up (see [Limitations](#limitations)); the
controller logs that their checkpoints stay when it sees such a job deleted.

**PEs that fail.** A PE whose pod fails is launched again, in a new pod, if
the PE is restartable (`restartable` in SPL, the default; the job's
`spec.processingElement.restartFailedPod` overrides it); one whose pod is
deleted, only with `spec.processingElement.restartDeletedPod: true` (the
default is false). The new launch starts paused; the operator sees the
region unhealthy (the controller resets the PE's connectivity when it
launches it again), then healthy once the PE runs and is connected, and
resets the region: every operator of the region goes back to the last
checkpoint, the sources replay from there, and the region checkpoints again.
The PEs of the region that did not fail keep running. A restart of the
controller changes nothing for the regions; a restart of the operator resets
them. A PE that cannot start is launched again with a backoff (see
[PEs that fail](#pes-that-fail)): at once, then after 10 s, 20 s, 40 s... up
to 5 minutes. Until then its failed pod keeps its region unhealthy. A launch
that fails before it is healthy (its bundle gone from the repository) costs
its region no reset attempt; one that fails in the reset (a checkpoint it
cannot read) costs one, so a region with `maxConsecutiveResetAttempts` 5
gives up (`MAXIMUM_RESET_ATTEMPTS_REACHED`) after some 3 minutes instead of
seconds.

**What the platform supports**, checked by the end-to-end test or the unit
tests of the state machine (`ConsistentRegionStateMachineTest`):

| Feature | |
|---|---|
| `trigger = periodic` | yes (e2e, unit) |
| `trigger = operatorDriven` (e.g. a Beacon's `triggerCount`) | yes (e2e, unit) |
| reset after a PE fails, replay from the last checkpoint | yes (e2e: a source, a stateful operator, an operator-driven source) |
| restart of the controller, of the consistent region operator | yes (e2e): the regions keep checkpointing; the operator resets them when it starts again |
| reset asked by an operator (`ConsistentRegionContext::reset`) | yes (unit, the operator's side) |
| `resetTimeout`, `drainTimeout` | yes: a reset or drain that times out resets the region again (unit for `resetTimeout`) |
| `maxConsecutiveResetAttempts` | yes (unit): the region stops in `MAXIMUM_RESET_ATTEMPTS_REACHED`; the PEs get a `resetFailed` notification, on which the runtime does nothing (`ConsistentRegionEventHandler`), and a forced reset (`PUT /api/consistentregion/region/<index>/reset` with `{"request": {"force": "true"}}`) allows as many attempts again |
| a drain that the trigger operator asks for before the operator sees the region healthy (start-up) | held until the region is healthy, then completed: no reset (unit; e2e: no reset at the start) |
| non-blocking checkpoints (`CHECKPOINT_PENDING`) | implemented, not tested |
| width changes of parallel regions in jobs with consistent regions | refused (see [Parallel regions](#parallel-regions-width-and-autoscaling)) |
| checkpoints deleted with their job | yes, on a claim (e2e, unit: `CheckpointCleanupTest`, `CheckpointRecordTest`); not in a host path or Redis store |

## Telemetry (OpenTelemetry)

The controller and the consistent region operators send traces and metrics
to an [OpenTelemetry Collector](https://opentelemetry.io/docs/collector/)
over OTLP/HTTP when the chart's `telemetry.enabled` is true. It is off by
default, and then nothing is instrumented: the controller runs as before
([Cost](#cost)). The PEs export nothing themselves: they send the trace
context of their launch with their requests to the controller, their metrics
stay the Prometheus metrics of port 9696, which the collector scrapes, and
their logs, as the controller's, are the pods' logs, which the collector
reads on the nodes. `tests/e2e/otel.sh` tests all of it
([End-to-end test](#end-to-end-test)).

### Setup

```yaml
telemetry:
  enabled: true
  otlp:
    # The collector's OTLP/HTTP endpoint; https:// for TLS.
    endpoint: https://otel-collector.observability.svc:4318
    # The headers of every export (an API key), from a secret.
    headers:
      secret: otel-auth        # key "headers"
    # The CA of the collector's certificate, if the image does not trust it.
    ca:
      configMap: otel-ca       # key "ca.crt"
  metrics:
    exportInterval: 30s
  resourceAttributes:
    deployment.environment.name: prod
```

```sh
kubectl -n streams create secret generic otel-auth \
  --from-literal=headers='Authorization=Bearer%20<token>'   # key=value,key=value, values percent-encoded
kubectl -n streams create configmap otel-ca --from-file=ca.crt=collector-ca.crt
```

| Value | Default | |
|---|---|---|
| `telemetry.enabled` | `false` | the controller's and the operators' telemetry |
| `telemetry.otlp.endpoint` | empty (required) | `OTEL_EXPORTER_OTLP_ENDPOINT`: `/v1/traces` and `/v1/metrics` are appended. No user information, query or fragment (the schema refuses them): credentials go in the headers |
| `telemetry.otlp.protocol` | `http/protobuf` | the only one: OTLP over gRPC needs OkHttp and Kotlin in the controller, which left OkHttp with fabric8 4.x ([JAVA-DEPS.md](JAVA-DEPS.md)); the specification makes HTTP the default |
| `telemetry.otlp.headers.secret`, `.key` | empty, `headers` | `OTEL_EXPORTER_OTLP_HEADERS` from the key of a secret (`secretKeyRef`): no pod spec, deployment or config map has the value. Whatever the case of the names or `.` in place of `_` (the SDK reads `otel_exporter_otlp_headers` too), and whether telemetry is on or not, the chart refuses, in `telemetry.extraEnv` and `controller.extraEnv`: an `OTEL_EXPORTER_OTLP_*HEADERS` neither from a `secretKeyRef` nor a value whose every header (`key=value`, comma-separated) takes its value from a variable from a secret defined before it (`Authorization=Bearer%20$(OTEL_TOKEN)`, `OTEL_TOKEN` from a `secretKeyRef` above it); an `OTEL_*ENDPOINT` with user information, a query or a fragment; and any value with `-Dotel.`, `-Dotel-` or `-Dotel_` in any case (the SDK's system properties, which would set the headers around these rules), as in `controller.javaOptions`. Among all the controller's variables, in the order in which Kubernetes expands them (a `$(NAME)` is the last `NAME` defined before it; a name defined only after it, or not at all, stays as it is), it refuses a reference to a credential of the controller (a variable the chart gives it from a secret: `STREAMS_API_TOKEN`, `STREAMS_REPOSITORY_PASSWORD`, the OTLP headers; or any variable from a secret of the installation, whatever its name: the repository's, the API's, the TLS and CA secrets, one named as a job's token), or to a variable that refers to one, in an `OTEL_*`, `STREAMS_TELEMETRY*`, `JAVA_TOOL_OPTIONS` or `JDK_JAVA_OPTIONS` value or `controller.javaOptions`, and a reference to any variable from a secret in an `OTEL_*ENDPOINT` (no secret in a URL). Other references are allowed: a field of the pod (`$(HOST_IP)` from `status.hostIP`, for a collector on the node), a value, a secret in the headers. `telemetry.otlp.endpoint` and `telemetry.traces.samplerArg` refer to no variable at all |
| `telemetry.otlp.ca.configMap`, `.secret`, `.key` | empty, empty, `ca.crt` | the collector's CA, mounted at `/etc/streams/telemetry/ca` (`OTEL_EXPORTER_OTLP_CERTIFICATE`) |
| `telemetry.otlp.clientCertificate.secret` | empty | a `kubernetes.io/tls` secret for a collector that wants mutual TLS (`OTEL_EXPORTER_OTLP_CLIENT_CERTIFICATE`, `_CLIENT_KEY`) |
| `telemetry.otlp.compression` | empty (none) | `gzip` or `none` |
| `telemetry.traces.enabled`, `.sampler`, `.samplerArg` | `true`, `parentbased_always_on`, empty | `OTEL_TRACES_EXPORTER` (`otlp` or `none`), `OTEL_TRACES_SAMPLER`, `_ARG` |
| `telemetry.traces.kubernetesApiSpans` | `parented` | which Kubernetes API calls get a span: those made within a span of the controller (`parented`), `all` (the informers' lists and watches and the periodic work too) or `none`; their durations are measured whatever it says |
| `telemetry.metrics.enabled`, `.exportInterval` | `true`, `60s` | `OTEL_METRICS_EXPORTER`, `OTEL_METRIC_EXPORT_INTERVAL` |
| `telemetry.resourceAttributes` | `{}` | more resource attributes (values without commas) |
| `telemetry.extraEnv` | `[]` | any other `OTEL_*` variable of the SDK's [autoconfiguration](https://opentelemetry.io/docs/languages/java/configuration/) (`OTEL_EXPORTER_OTLP_TIMEOUT`, `OTEL_BSP_*`, `OTEL_PROPAGATORS`, `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT`...), not one the values above set (a container may not have a variable twice: the chart refuses it) |

The chart gives the controller `STREAMS_TELEMETRY=true`, the standard
`OTEL_*` variables (`OTEL_LOGS_EXPORTER=none`: it exports no logs), its
service (`OTEL_SERVICE_NAME=osstreams-controller`) and resource
(`OTEL_RESOURCE_ATTRIBUTES`: `k8s.namespace.name`, `k8s.pod.name`,
`k8s.pod.uid`, `k8s.node.name` from the downward API, `k8s.container.name`,
`k8s.deployment.name`, and `telemetry.resourceAttributes`; `service.version`
is the controller's). The controller reads its own pod spec when it starts
and gives each consistent region operator it creates the same variables (a
variable from a secret stays a reference to the secret, one from a field of
the pod refers to the operator's pod) and volumes (`telemetry-*`), with its
own service (`osstreams-consistent-region-operator`) and resource (its pod,
`streams.job.name`, `streams.job.uid`: the Job's UID, the operator knows no
job ID). A configuration that the SDK refuses
turns telemetry off with an error in the log (it names no value): the
controller still runs the jobs.

A collector on each node (a DaemonSet, reached through the node's IP):
give the per-signal endpoints in `telemetry.extraEnv`, after a variable of
the node's IP, which the operators get too (theirs is their node's);
`telemetry.otlp.endpoint` itself refers to no variable:

```yaml
telemetry:
  otlp:
    endpoint: http://otel-collector.observability:4318   # required; overridden below
  extraEnv:
    - name: HOST_IP
      valueFrom: {fieldRef: {fieldPath: status.hostIP}}
    - name: OTEL_EXPORTER_OTLP_TRACES_ENDPOINT
      value: http://$(HOST_IP):4318/v1/traces
    - name: OTEL_EXPORTER_OTLP_METRICS_ENDPOINT
      value: http://$(HOST_IP):4318/v1/metrics
```

What the chart cannot check: values it does not render (a variable's
config map or secret, `envFrom`, an `@argfile` of the JVM's options, the
Deployment edited after the install). Whoever may edit the controller's
Deployment may read its secrets anyway; the checks keep the chart's own
values from putting a credential where any reader of the Deployment sees
it.

**Upgrade note.** The checks run whether telemetry is on or not: an
OpenTelemetry Java agent of the installation's own (`-javaagent:` in
`controller.javaOptions`) must not get the controller's credentials, nor
set the headers around the secret rule, either. An installation fails
`helm upgrade` with this release if it:

- passes `-Dotel.*` system properties to the controller
  (`controller.javaOptions: "-javaagent:... -Dotel.service.name=..."`, or
  `JAVA_TOOL_OPTIONS` in `controller.extraEnv`): they could set the
  headers or the endpoint without the rules above. Give the agent the same
  settings as `OTEL_*` variables in `controller.extraEnv` instead
  (`OTEL_SERVICE_NAME`, `OTEL_EXPORTER_OTLP_ENDPOINT`, a configuration
  file with `OTEL_JAVAAGENT_CONFIGURATION_FILE`);
- gives `OTEL_EXPORTER_OTLP_*HEADERS` as a plain value or from a config
  map, or as a value with a header whose value comes from no secret
  (`x-tenant=t1,Authorization=Bearer%20$(OTEL_TOKEN)`: `x-tenant`): the
  headers hold credentials, which any reader of the Deployment would see.
  Put them in a secret: `valueFrom.secretKeyRef` (all the headers, the
  `x-tenant` too, in one key), or a value whose every header refers to a
  variable from a secret defined before it
  (`Authorization=Bearer%20$(OTEL_TOKEN)`). A header that refers to a
  variable defined after it is refused too: Kubernetes would leave
  `$(OTEL_TOKEN)` as it is;
- puts user information, a query or a fragment, or a variable from a
  secret, in an `OTEL_*ENDPOINT`: a URL is logged and shown; credentials go
  in the headers;
- refers to `$(STREAMS_API_TOKEN)`, `$(STREAMS_REPOSITORY_PASSWORD)` (or
  any variable the chart gives the controller from a secret, any variable
  from a secret of the installation whatever its name, or one that refers
  to one, as defined at that point) in an `OTEL_*`, `STREAMS_TELEMETRY*`
  or JVM options value: Kubernetes would put the instance's token or the
  repository's password there, and the agent would send it.

The `-javaagent:` option itself, and references to fields of the pod or
plain values (`OTEL_EXPORTER_OTLP_ENDPOINT=http://$(HOST_IP):4318` with
`HOST_IP` from `status.hostIP`, `OTEL_RESOURCE_ATTRIBUTES=k8s.pod.name=$(MY_POD_NAME)`),
are accepted as before.

What the operators get of the controller's variables (`TelemetryPodConfig`):

- the variables named `OTEL_*` and `STREAMS_TELEMETRY*`, but
  `OTEL_SERVICE_NAME` and `OTEL_RESOURCE_ATTRIBUTES` (their own), as the pod
  spec has them: a value, or a reference to a secret or a config map;
- a variable that one of them refers to (`$(NAME)`) only if it is a field of
  the pod (`metadata.name`, `.namespace`, `.uid`, `spec.nodeName`,
  `status.hostIP(s)`, `status.podIP(s)`: the operator's pod's, then) or a
  secret's key; nothing else of the controller's environment;
- the volumes named `telemetry-*` and their mounts.

Left out, with a line in the controller's log that names the variable or
volume and why (never a value): a reference to a protected secret of the
installation, by the same check as a job's secrets (the repository's
password, the API's token, the TLS secrets, `STREAMS_PROTECTED_SECRETS`, any
secret with the chart's label `app.kubernetes.io/part-of=osstreams` or of a
protected type: the jobs' tokens, service account tokens, Helm's release
secrets), in a variable or a volume, a projected one included; a
`telemetry-*` volume that is not a secret, a config map or a projection of
them (a CSI driver's, a projected service account token); a resource field
of the controller's container; another field; a variable that refers to one
left out or to one the controller's container does not have (it would take
the operator's value: `$(STREAMS_API_TOKEN)`); a variable of a name the
operator has itself (its own wins), and one that refers to such a name. The
operators' references to secrets and config maps, in variables and volumes,
are optional: an operator still starts once they are deleted.

The operators follow the controller's settings: each operator's deployment
records a digest of what it got (annotation `streams.ibm.com/telemetry`,
`off` without telemetry), and a controller whose settings differ (an
upgrade turned telemetry on or off, or changed `telemetry.*`) replaces it,
as for TLS. The jobs are not submitted again and the PEs are not launched
again; the new operator writes every region `STARTED`, so that each region
resets once to its last checkpoint ([Consistent regions](#consistent-regions)).
The digest is of the variables' names and sources and of the volumes, in
no order (a chart that only reorders them replaces no operator), but for
whether each `$(NAME)` refers to a variable defined before it, which is
what Kubernetes expands.

With telemetry on, the controller reads its own pod for these settings as
it starts; a read that fails (an error of the API server, the pod not
found yet) is tried again after 1, 2, 4, 8 and 16 seconds. If the last
read fails too, the controller does not start (it logs why and exits),
and Kubernetes starts it again: it needs its pod anyway (it reads its
start time from it next), and taking a failed read for "no telemetry"
would replace every operator whose telemetry is on, each region resetting
once, and again at the next good start.

Variables of the controller:

| Variable | Default | Meaning |
|---|---|---|
| `STREAMS_TELEMETRY` | unset (off) | `true`: the OpenTelemetry SDK, configured by the `OTEL_*` variables (`OTEL_SDK_DISABLED=true` still turns it off) |
| `STREAMS_TELEMETRY_K8S_SPANS` | `parented` | `telemetry.traces.kubernetesApiSpans` |
| `STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES` | unset | `telemetry.resourceAttributes`, which the operators' resource gets too |

#### The collector

What the collector needs besides its OTLP receiver: the PEs' Prometheus
metrics, scraped from the PE pods (labels `app=streams`, `svc=pe`, port
9696; the consistent region operators' pods, `svc=consistent-region-operator`,
serve theirs on 9696 too), and the pods' logs, read on each node. As
`tests/e2e/otel.sh` configures it:

```yaml
receivers:
  otlp:
    protocols:
      http:
        endpoint: 0.0.0.0:4318
        # tls: {cert_file: ..., key_file: ...}
        # auth: {authenticator: bearertokenauth}
  prometheus:
    config:
      scrape_configs:
        - job_name: osstreams-pe
          scrape_interval: 30s
          kubernetes_sd_configs:
            - role: pod
              namespaces: {names: [streams]}
              selectors: [{role: pod, label: "app=streams,svc=pe"}]
          relabel_configs:
            - {source_labels: [__meta_kubernetes_pod_container_name], regex: pe, action: keep}
            - {source_labels: [__meta_kubernetes_pod_container_init], regex: "true", action: drop}
            - {source_labels: [__meta_kubernetes_pod_ip], regex: (.+), replacement: "$$1:9696", target_label: __address__}
            - {source_labels: [__meta_kubernetes_namespace], target_label: k8s_namespace_name}
            - {source_labels: [__meta_kubernetes_pod_name], target_label: k8s_pod_name}
            - {source_labels: [__meta_kubernetes_pod_node_name], target_label: k8s_node_name}
          metric_relabel_configs:
            # The PEs label their metrics with the Streams job (job), which the
            # scrape's job label renames to exported_job.
            - {source_labels: [exported_job], target_label: streams_job}
            - {regex: exported_job, action: labeldrop}
  filelog:
    include: [/var/log/pods/streams_*/*/*.log]
    include_file_path: true
    operators: [{type: container}]
processors:
  batch: {}
exporters:
  otlphttp:
    endpoint: https://backend.example.com
service:
  pipelines:
    traces: {receivers: [otlp], processors: [batch], exporters: [otlphttp]}
    metrics: {receivers: [otlp, prometheus], processors: [batch], exporters: [otlphttp]}
    logs: {receivers: [filelog], processors: [batch], exporters: [otlphttp]}
```

The Prometheus receiver needs `get`, `list` and `watch` on the pods of the
namespace (a Role and RoleBinding for the collector's service account), and
one collector to scrape (a Deployment, or the target allocator of the
OpenTelemetry Operator, which also reads the chart's ServiceMonitor,
`metrics.serviceMonitor.enabled`). The filelog receiver must run on every
node that runs PEs, with `/var/log/pods` mounted (a DaemonSet: the
collector's Helm chart has it as its `logsCollection` preset), as root or a
user that may read the files. The `container` operator gives each record the
pod, namespace and container as resource attributes; the `k8sattributes`
processor can add the pods' labels (`streams.ibm.com/job`,
`streams.ibm.com/pe` on a PE's pod).

### What is exported

Traces (the scope `com.ibm.streams.controller`):

| Span | Kind | From, to | Parent | Attributes |
|---|---|---|---|---|
| `streams.job.submit` | internal | the job's creation (the controller gives it an ID, loads its bundle, makes its models) to its status `Submitted` (its resources and the pods of its PEs exist) | none | `streams.job.name`, `.id`, `.generation`, `k8s.namespace.name`, `streams.job.submission.outcome` (`submitted`, `failed`, `deleted`, `superseded`), `error.type`; the steps of the job state machine as events (`WAIT_FOR_PODS`...) |
| `streams.job.width_change` | internal | a width change, to the job `Submitted` again | none | the same, `generation` the new one; the change as an event |
| `streams.pe.launch` | internal | the creation of the pod of a launch of a PE | the submission (first launches, width changes), the relaunch, or none (a PE restored after its deletion, launched by a new controller) | `streams.job.name`, `.id`, `streams.pe.id`, `.launch_count`, `.launch.kind` (`initial`, `relaunch`, `other`), `k8s.pod.name` |
| `streams.pe.relaunch` | internal | the end of a launch's pod to the next launch: the relaunch backoff | none | `streams.pe.relaunch.reason` (`deleted`, `Failed`, `Succeeded`, `backoff` when a new controller relaunches), `.delay` (s), `streams.pe.consecutive_failures`, `.run_time` (s) |
| `<method> <route>` | server | an authenticated request to the controller's REST API (and to an operator's) that its job's scope does not refuse; from the request's start | the trace context of the request (a PE's launch); a PE's checkpoint or reset completion, the checkpoint or reset attempt it completes, if still under way | `http.request.method` (a method HTTP does not define: `_OTHER`, and the span `HTTP <route>`), `http.route` (`/api/state/job/{jobName}/pe/{peId}/connectivity`), `url.path` (of a matched request only), `url.scheme`, `http.response.status_code`, `streams.job.name`, `streams.pe.id`, `streams.consistent_region.index` (from the path), `streams.api.caller` (`instance` or `job`: whose token, never the token), `error.type` for 5xx; the path and its parameters cut at 256 characters |
| `<verb> <resource>` | client | a Kubernetes API call, to the response's headers | the span it is made in | `http.request.method`, `url.full` (without the query), `server.address`, `server.port`, `http.response.status_code`, `streams.k8s.verb` (`create`, `get`, `list`, `watch`, `update`, `patch`, `delete`), `.resource`, `.subresource`, `.name`, `k8s.namespace.name` |
| `streams.consistent_region.checkpoint` | internal | a drain (`DRAINING`) to processing again, through `CHECKPOINT_PENDING` (an operator) | none | `streams.job.name`, `.uid`, `streams.consistent_region.index`, `.sequence_id`, `.trigger`; an error if it ends otherwise |
| `streams.consistent_region.reset` | internal | an attempt to reset (`RESETTING`) to processing | none | the same, `.reset_attempt` |
| `streams.consistent_region.transition` | internal | the operator moves a region (a notification handled, the region written: the write is its child) | the checkpoint or reset | `.state.from`, `.state.to`, `.notification` (`Progress/Drain`, `Timeout/ResetTimeout`, `PeConnectivity`...), `.sequence_id`, `.reset_attempt` |

A request to a REST API, and the work it causes, joins the trace of the
context it carries (W3C `traceparent`, whatever `OTEL_PROPAGATORS` says, then
those it names); its span context only: the request's baggage reaches
neither its spans nor the Kubernetes API calls it makes, which carry their
span's trace context alone. A request without a valid token (refused with
401 before it is matched) gets no span, and its trace context is ignored:
whoever reaches the API could otherwise start traces, or add spans to
others', at will. Nor does a request that the job's scope refuses before
its resource method runs (403: a job's token on another job's path), whose
path names a job that the caller may not see. Their durations are measured
all the same (status 401 or 403), and the controller logs the refusals. A
request's span starts as its resource method starts (it is current while
the method runs), with the time the request came in.

The controller gives each PE pod the context of its launch in
`TRACEPARENT` (and `TRACESTATE`): OpenTelemetry's environment carrier. The
PE sends it with two kinds of requests to the controller only
(`K8SRestTrace.h`): its connectivity (`PUT .../connectivity`) and the
registration of its names (the name service's `PUT`s), so that a trace
shows a job's submission, the launch of each PE, the creation of its pod,
and when the PE started, registered and connected. It exports no span of
its own: its requests are children of the launch. It sends no context with
the requests that repeat for as long as it runs, which would grow a
launch's trace without end: its polls (`GET
/api/subscriptions/job/{jobName}/pe/{peId}` every minute, the operator's
notifications every 5 seconds), its lookups (`GET
/api/endpoints/job/{jobName}/endpoint/{epName}` and `GET
/api/state/job/by-id/{jobId}/name`, in loops until the name is registered,
and again at each connection), its import and export calls (whenever the
application makes them), and its requests to the consistent region
operator. The routes of the polls, lookups and drains are
`@TracedOnlyWithContext`: a span only with a trace context; their duration
is measured all the same. The PEs' checkpoint and reset completions
(`PUT /api/consistentregion/region/{regionId}/pe/{peId}/checkpoint`,
`/blockingcheckpoint`, `/reset`, one per PE and checkpoint) are
`@TracedOnlyWithContext` too, and the operator gives them a parent: the
checkpoint of the sequence ID the completion carries, or the reset attempt
it answers, if that one is under way, whose spans then show each PE's
completion. A late completion (of a checkpoint or reset attempt that ended,
when the next one has started) gets no span: it is not the next one's
child. The span of a completion starts and ends once the request is done,
from its start (the operator knows what it completes only from its body). A drain that a trigger
operator asks for comes before its checkpoint's span: the transition that
starts the checkpoint records it (`.notification`). The PE's requests
follow the launch's sampling decision.

A PE that reconnects (an import's other end relaunched, a network failure)
reports its connectivity again with its launch's context (and once a
minute while the controller does not take it): a PE that runs for weeks
adds a span to its launch's trace at each reconnection, to a trace that
started weeks before. A backend that closes traces after a
while shows these as spans whose parent it no longer has; the launch's span
itself ended when its pod was created.

Metrics (the scope `com.ibm.streams.controller`):

| Metric | Type | Attributes |
|---|---|---|
| `http.server.request.duration` (s) | histogram | `http.request.method`, `http.route`, `http.response.status_code`, `url.scheme`, `error.type` |
| `http.client.request.duration` (s): the Kubernetes API | histogram | `http.request.method`, `http.response.status_code`, `server.address`, `streams.k8s.verb`, `.resource`, `error.type` |
| `streams.job.submission.duration` (s) | histogram | `streams.job.submission.outcome`, `.kind` (`streams.job.submit`, `streams.job.width_change`) |
| `streams.pe.launches`: the pods created | counter | `streams.pe.launch.kind` |
| `streams.pe.relaunch.delay` (s) | histogram | `streams.pe.relaunch.reason` |
| `streams.consistent_region.transitions` | counter | `.state.from`, `.state.to` |
| `streams.consistent_region.checkpoint.duration`, `.reset.duration` (s) | histogram | |

and the SDK's own (`otlp.exporter.exported`, `otlp.exporter.seen`,
`processedSpans`, `queueSize`). No metric has a job's name or ID: jobs come
and go, and each would be a new series; the spans have them. The PEs' metrics are those of
[Autoscaling](#autoscaling) (`pe_*`, `op_*`), as the collector scrapes them.

### What is never exported

No span, attribute, metric label or log record that the installation
exports carries an API token or an `Authorization` header, the bundle
repository's password, a TLS key, a job's submission-time value or its
restricted properties:

- The instrumentation records identifiers (job, PE, region, route, resource
  and object names, statuses), never a header, a query string, a request or
  response body, a failure's message (only its class) or an environment.
- The controller logs the names of a job's submission-time values, no longer
  their values (`Submission parameters: [names]`), since the collector
  collects the logs.
- The headers of the exports come from a secret by reference; the operators
  get the reference. `tests/helm/validate.sh` checks that no rendering has a
  literal `OTEL_EXPORTER_OTLP_*HEADERS` or OTLP settings in a config map,
  and that the chart refuses headers from a config map or as a value, an
  endpoint with user information, a query or a secret, a reference to a
  credential of the controller in a telemetry or JVM options variable, and
  `-Dotel` system properties, whatever the case of the names and options;
  and that it accepts an agent of the installation's own that reaches a
  collector on the node (`$(HOST_IP)`) and headers built from a secret.
- The baggage of a request to a REST API is dropped, and a request without
  a valid token gets no span.
- The unit tests check that nothing recorded holds the service account's or
  the REST API's token, the word `Bearer`, a secret's data, a failure's
  message or a submission-time value. `tests/e2e/otel.sh` searches all the
  collector received (traces, metrics, the pods' logs) for the repository's
  password, the instance's and the job's tokens, the collector's own token
  and the words `Bearer` and `Authorization` (in traces and metrics), a line
  of every private key of the namespace's secrets, the job's submission-time
  value and its restricted properties, and checks that the collector's token
  is in no resource of the namespace but its secret, and in no log; the
  leak checks of `kind.sh` run on that job too. The search fails if it has
  nothing to search (no span, no metric point or no log record received) or
  if it cannot read what the collector exported, and it has the tokens of
  both jobs (the first job's, kept before its deletion).

### Cost

Off (the default): the controller makes the API's no-op telemetry, the
Kubernetes client keeps fabric8's own HTTP client, the REST APIs get no
listener for their requests, and the PE pods no `TRACEPARENT`: nothing
instrumented, nothing per request. The runtime image has 1.54 MB more of
jars (the SDK, autoconfigure, the OTLP exporter on the JDK's HTTP client).

On: the SDK's start-up is lost in the controller's: from the JVM's start to
the REST API serving, the median of 5 starts was 5.5 s against 6.0 s off
(within the noise of a shared host), CPU time in the first minute 11.9 s
against 11.1 s, memory (RSS) 239 MiB against 230 MiB ([the
measurements](#why-the-sdk-and-not-the-java-agent)). Each request to the
REST API or the Kubernetes API records a histogram point, and a span within
a traced operation; the spans and points leave in batches (every 5 s for
spans, `exportInterval` for metrics) on a thread of the SDK.

The PEs: no per-tuple code changed. A PE reads `TRACEPARENT` once, and its
requests to the controller (a few at its start and at reconnections) carry
one more header; their transport, operators and metrics are as before, so
the benchmark gate (BENCHMARKS.md) does not apply.

### Why the SDK and not the Java agent

The two ways for Java: the OpenTelemetry Java agent (`-javaagent`, which
instruments the libraries it knows at load time), or the SDK with
autoconfiguration and spans made by the controller's code. Measured on kind
(the controller of the e2e test's release, telemetry on, no job, the same
collector; the variants switched in turn, 5 starts each, the medians and
ranges; from the JVM's start, `/proc/1/stat`, to the log line "The REST API
serves"; CPU time and RSS of the JVM 60 s after its start; a host shared
with other work, so the ranges are wide):

| | off | SDK (this branch) | Java agent 2.34.0 |
|---|---|---|---|
| Image | | +1.5 MB (15 jars) | +26.6 MB (one jar), and the SDK's jars for the spans of the controller's own code |
| Start-up to serving | 6.0 s (5.4-6.4) | 5.5 s (5.0-11.0) | 12.9 s (11.6-17.8) |
| CPU time, first minute | 11.1 s (10.7-13.6) | 11.9 s (10.6-13.8) | 28.9 s (27.4-30.2) |
| RSS at one minute | 230 MiB (224-249) | 239 MiB (228-248) | 347 MiB (345-365) |
| Spans of a job's submission, launches, relaunches, transitions | | yes | no |
| Spans of HTTP | | the REST APIs (by route), the Kubernetes API calls within the controller's spans | every Kubernetes API call (305 in 5 minutes of an idle controller: lists, watches, the periodic work), the Redis commands to the repository (`PING`, with `db.statement`) |

The SDK, because:

- **Cost:** the agent more than doubles the controller's start-up and its CPU in
  the first minute, and takes 110 MiB more memory (the controller asks for
  250m of CPU and 384 MiB), for each start; its jar is 17 times the SDK's
  jars. The SDK costs nothing measurable here.
- **What a person debugging a job needs** is the controller's own work:
  submissions, launches, relaunches with their backoff, region transitions.
  The agent knows none of it (it would need the API and spans in the code
  anyway). What it does know is the HTTP of the REST API and of the
  Kubernetes client, which the SDK gets with two small classes (a Jersey
  event listener, a wrapper of the JDK HTTP client of fabric8), with route
  names and Kubernetes verbs, resources and objects the agent does not give.
- **Control of what is exported:** the agent instruments every library it
  knows (here every Kubernetes API request with its URL, the Redis commands
  with their statements; more with each version), which a leak check would
  have to keep up with; the SDK records only what the controller chooses.
- **Configuration:** both read the same `OTEL_*` variables.

### Why the PEs' metrics are scraped

The PEs serve their metrics already (Prometheus, port 9696), refreshed every
5 seconds from counters the runtime keeps anyway; the collector's Prometheus
receiver turns them into OTLP metrics with the pods' labels, and the
autoscaling setup reads the same endpoint. Pushing OTLP from the PEs would
take opentelemetry-cpp into the runtime: a new dependency built from source
in the builder image (its OTLP exporters bring protobuf and gRPC or an HTTP
client, and abseil), more in the runtime image, and in every PE a thread and
a connection to the collector, for the same numbers. Scraped, they cost the
PEs nothing new. The same holds for the logs: the PEs and the controller
write them to their standard output, which the collector's filelog receiver
reads on the nodes, as for any pod.

### Limitations of telemetry

- OTLP over HTTP only (above). `OTEL_EXPORTER_OTLP_PROTOCOL=grpc` turns
  telemetry off with an error.
- Spans are kept in memory while they last: a controller that restarts ends
  none of its predecessor's (they are lost), gives no span to the
  submissions it resumes, and relaunches after a backoff its predecessor
  decided with a relaunch span of their own (`backoff`). A submission that
  never completes keeps its span open until the job is deleted (its steps
  say where it waits; the job state machine adds `timing out`).
- The PEs' checkpoint and reset completions are children of their
  checkpoint or reset attempt because the operator matches what they carry
  (the sequence ID, the attempt) with the one under way, not because the PE
  sends its context (it sends none to the operator); a completion that
  arrives after it ended gets no span. The PEs' polls and
  lookups get no span unless something sends them a context.
- Changing `telemetry.*` replaces the consistent region operators of the
  running jobs (above): each region resets once.
- A PE's reconnections add spans to its launch's trace for as long as it
  runs (above).
- A Kubernetes API span ends when the response's headers arrive, before the
  body is read; watches have no span unless `kubernetesApiSpans: all`.
- Logs: the controller exports none (`OTEL_LOGS_EXPORTER=none`); its log
  lines and the PEs' carry no trace ID, so the backend correlates them with
  the traces by time, pod and job, not by trace.
- The PEs' metrics refresh every 5 seconds ([Autoscaling](#autoscaling));
  scraped, they keep their Prometheus names and labels (`job` renamed,
  above).

## Helm chart

`deploy/helm/osstreams` (chart 0.1.0, Kubernetes 1.29 or later, Helm 3 or 4):

- `crds/`: the eight CRDs (apiextensions.k8s.io/v1). Helm installs them before
  the release and never upgrades or deletes them. To update them run
  `kubectl apply -f deploy/helm/osstreams/crds/`. The controller's tests read
  them from here too.
- ServiceAccounts (the controller's, the consistent region operators'),
  Roles/RoleBindings and ClusterRole/ClusterRoleBinding (see
  [Permissions](#permissions)). `helm uninstall` leaves the Streams resources, the next job ID
  (config map `streams-job-ids`), the records of the jobs' checkpoints
  (config maps with `svc=checkpoint-cleanup`) and the cleanup Jobs (deleted
  an hour after they finish): a controller installed again goes on with
  them.
- Secret `<fullname>-repository` with the bundle repository's password
  (random when installed, kept when upgraded), unless
  `repository.auth.existingSecret` names one; secret `<fullname>-api` with
  the REST API's instance token (the same), unless `api.auth.existingSecret`
  names one (the jobs' tokens are secrets that the controller creates, owned
  by their jobs: `api.auth.jobTokens`, see [REST API](#rest-api)); with TLS,
  secrets `<fullname>-tls` (the controller's certificate, its
  key, the CAs' certificates), `<fullname>-tls-operators` (the consistent
  region operators') and `<fullname>-tls-ca` (the CA, which no pod mounts),
  unless `tls.existingSecret` names secrets of yours or cert-manager issues
  them (two `Certificate`s), see [TLS](#tls).
- Deployment with the `controller` and `repository` containers, one replica
  (`Recreate`: two controllers must never run together), non-root (2098:2015),
  read-only root file system, no capabilities, `RuntimeDefault` seccomp;
  `/tmp` and the repository's `/data` are `emptyDir` volumes (or a
  PersistentVolumeClaim with `repository.persistence.enabled`); with TLS,
  both containers mount the controller's TLS secret at `/etc/streams/tls`
  (the controller also the operators' `ca.crt`), and `redis-server` has no
  plain port.
- Service `streams-api` (ports 10000 and 6379).
- Optional: NetworkPolicy (`networkPolicy.enabled`) that admits only pods of
  the namespace to the controller pod (which still want the token and the
  password); ServiceMonitor
  (`metrics.serviceMonitor.enabled`) for the Prometheus Operator, scraping the
  PE and consistent region operator services; ConfigMap with two Grafana
  dashboards (`metrics.grafanaDashboards.enabled`) for the Grafana sidecar;
  OpenTelemetry (`telemetry.enabled`): the controller's `OTEL_*` variables,
  the headers' secret by reference, the collector's CA (see
  [Telemetry](#telemetry-opentelemetry)).

Main values (all in `values.yaml`, checked by `values.schema.json`):

| Value | Default | |
|---|---|---|
| `image.registry`, `image.repository`, `image.tag`, `image.pullPolicy` | `docker.io`, `openstreams/streams-runtime`, `7.x86_64.release`, `IfNotPresent` | the runtime image, for every container |
| `controller.image`, `repository.image`, `processingElements.image` | `{}` | per-component overrides of `image` |
| `processingElements.imagePullPolicy` | `IfNotPresent` | `STREAMS_IMAGE_PULL_POLICY` |
| `processingElements.pullBundles` | `true` | the PE pods of jobs pinned to a bundle of a registry pull it in an init container; `false`: from the repository (`STREAMS_PE_PULL_BUNDLES`), see [Bundle sources](#bundle-sources) |
| `processingElements.allocator` | empty | heap allocator of the PEs: `mimalloc` or `glibc` (`STREAMS_PE_ALLOCATOR` of the controller, `STREAMS_ALLOCATOR` of the PE containers); empty: the image's default, mimalloc. See [Runtime image](#runtime-image) |
| `imagePullSecrets` | `[]` | for the controller pod (jobs set `spec.imagePullSecret`) |
| `controller.logLevel` | `INFO` | |
| `controller.resources`, `repository.resources` | requests 250m/384Mi and 50m/64Mi | |
| `controller.javaOptions` | `-XX:MaxRAMPercentage=75` | `JDK_JAVA_OPTIONS`; no `-Dotel.*` system properties ([Telemetry](#telemetry-opentelemetry), upgrade note) |
| `controller.checkpointHostPath`, `controller.dataHostPath` | empty | see `STREAMS_CHECKPOINT_PATH` |
| `controller.insecureRegistries` | `[]` | registries that bundles are pulled from over plain HTTP, by the controller and the PE pods (`STREAMS_INSECURE_REGISTRIES`), e.g. `["kind-registry:5000"]` |
| `controller.registryCA.configMap`, `.secret`, `.key` | empty, empty, `ca.crt` | PEM certificates of the CAs of registries, for the controller and the PEs' init containers |
| `controller.registryProxy.httpsProxy`, `.noProxy` | empty | HTTP proxy of the requests to registries, for the controller and the PEs' init containers |
| `serviceAccount.create`, `serviceAccount.name`, `rbac.create` | `true`, generated, `true` | |
| `consistentRegionOperators.serviceAccount.create`, `.name`, `.annotations` | `true`, generated, empty | the consistent region operators' own service account |
| `repository.persistence.*` | disabled | keep bundles across controller restarts |
| `repository.auth.existingSecret` | empty | secret with the bundle repository's password under the key `password`; empty: the chart's `<fullname>-repository`, see [Bundle repository](#bundle-repository) |
| `api.auth.existingSecret` | empty | secret with the REST API's token under the key `token`; empty: the chart's `<fullname>-api`, see [REST API](#rest-api) |
| `tls.enabled` | `true` | TLS for the REST APIs and the bundle repository; see [TLS](#tls) |
| `tls.existingSecret`, `tls.operators.existingSecret` | empty | `kubernetes.io/tls` secrets with `tls.crt`, `tls.key` and `ca.crt` instead of the chart's own (the operators share the first without the second); the way for GitOps tools |
| `tls.certManager.issuerRef.name`, `.kind`, `.group`, `tls.certManager.duration`, `.renewBefore` | empty, `Issuer`, `cert-manager.io`, `2160h`, `720h` | cert-manager `Certificate`s instead |
| `tls.generated.caDays`, `.certDays`, `.renewBeforeDays`, `.caOverlapDays` | `3650`, `730`, `365`, `30` | the chart's own CA and certificates; a `helm upgrade` renews the certificates within `renewBeforeDays` of their expiry, and the CA when it would expire before a new certificate (the previous one trusted `caOverlapDays` more) |
| `tls.caSwitchDelaySeconds` | `300` | how long a server keeps its certificate when it gets one of another CA |
| `tls.clusterDomain` | `cluster.local` | the cluster's DNS domain, in the certificate's names |
| `tls.dataPlane.enabled` | `false` | mutual TLS 1.3 between PEs; see [TLS between PEs](#tls-between-pes-the-data-plane) |
| `tls.dataPlane.certDuration`, `.renewBefore`, `.caDuration`, `.caOverlap`, `.caSwitchDelaySeconds` | `720h`, `240h`, `87600h`, `24h`, `300` | the jobs' certificates (renewed in place), the data-plane CA the controller makes (`<fullname>-data-plane-ca`), its rotation |
| `networkPolicy.enabled` | `false` | |
| `metrics.serviceMonitor.enabled`, `.interval`, `.scrapeTimeout`, `.labels` | `false`, `30s`, empty, `{}` | a ServiceMonitor of the PE and operator services for the Prometheus Operator; `labels`: those the Prometheus's `serviceMonitorSelector` wants (see [Autoscaling](#autoscaling)) |
| `metrics.grafanaDashboards.enabled` | `false` | |
| `telemetry.enabled`, `telemetry.otlp.*`, `.traces.*`, `.metrics.*`, `.resourceAttributes`, `.extraEnv` | `false` | OpenTelemetry of the controller and the consistent region operators; see [Telemetry](#telemetry-opentelemetry) |

The prometheus-operator v0.35.0 deployment, Prometheus and Grafana
deployments and NodePort services of the 2021 `templates/metrics` are gone:
install a monitoring stack of your choice (e.g. kube-prometheus-stack) and
turn on the ServiceMonitor and dashboards.

Validation: `tests/helm/validate.sh` runs `helm lint --strict` and renders
its value sets (defaults, every option on, external service account,
claim and secrets, TLS from cert-manager, TLS off, job tokens off, the data
plane's TLS and its admission policy, telemetry with every option and with
metrics only) for Kubernetes 1.29.0 and
1.37.0, then validates them with kubeconform in strict mode against the
Kubernetes JSON schemas, the Prometheus Operator's ServiceMonitor schema,
cert-manager's Certificate schema, and schemas generated from the chart's
CRDs (also used for `deploy/examples` and the test job). The CRDs themselves
are checked for structure there and installed on a real API server by the
end-to-end test. It also checks that the repository's password and the REST
API's token are each in their secret only, that the controller and
repository containers refer to the password's secret, and the controller
alone to the token's; and, with TLS, the secrets of the certificate (each
private key in its secret only, the CA's in a secret that no volume refers
to), the three items the controller pod mounts, Redis without a plain port
and its probe with TLS, and the names and chain of the chart's certificate
(openssl).

### Pod security

The controller pod, the PE pods, the consistent region operator pods and
the pods that delete the checkpoints of deleted jobs satisfy the
`restricted` Pod Security Standard: uid 2098, `runAsNonRoot`,
`RuntimeDefault` seccomp profile, no privilege escalation, all capabilities
dropped. The exception is a job that asks for `allowPtrace` or
`runWithValgrind` (debugging): its PEs get `SYS_PTRACE` and `SYS_ADMIN` and
no seccomp profile, which needs a `privileged` namespace. PE pods do not
mount a service account token; they never call the Kubernetes API. The init
container that pulls a pinned bundle has the restricted context in every
case, and a read-only root file system.
`checkpointHostPath`/`dataHostPath` add `hostPath` volumes, which `baseline`
and `restricted` forbid.

### Limitations

- REST API (see [REST API](#rest-api)): each job's PEs have their job's
  token, which reaches that job only; the code of an application can still
  do with its own job what its PEs can (register endpoints, change the
  properties of its exports and the filters of its imports, and so which
  jobs connect to it, as in Streams), and read the name of any job.
  Without data-plane TLS, the data plane has no authentication: a PE can
  connect to another job's PE services (see
  [TLS between PEs](#tls-between-pes-the-data-plane)). A job's token
  rotates only with a new token secret and a controller restart (or a resubmission), which launches its PEs again;
  there is no rotation that keeps them running, and an edit or deletion of
  a token secret takes effect at the controller's next start only. The
  instance's token is the admin's: whoever can read the namespace's
  secrets, create pods in it or exec into the controller or an operator has
  it. PEs started before the instance's token changed with job tokens off
  (or before an upgrade to a chart with a token) are refused until they
  restart; the consistent region operators keep the instance's token they
  started with until they restart. The upgrade to job tokens launches every
  running PE again (their regions reset to their last checkpoint), which
  needs their bundles still available, and the instance's token must be
  rotated after it (every PE had it before); a rollback to a chart without
  job tokens goes through `api.auth.jobTokens=false` first. While a job's
  token cannot be issued (`ApiTokenFailed` events), the PEs it launches
  wait for their pod, and those that run after an upgrade keep the
  instance's token. A job that loses its annotation
  `streams.ibm.com/api-token-secret` (a `kubectl replace`, a GitOps apply)
  gets a new token at the next controller start, and its PEs are refused
  until they are launched again with it; the old secret stays until the job
  is deleted.
- Whoever can read the secrets of the namespace, create pods in it or exec
  into the controller pod can get the bundle repository's password, and with
  it replace a bundle, and so run code in the PEs; the same holds for the
  TLS keys (the CA's too, in its secret).
- The connections between PEs use TLS only with `tls.dataPlane.enabled`,
  off by default for its cost (see
  [TLS between PEs](#tls-between-pes-the-data-plane)): otherwise tuples cross
  the pod network in clear, and whoever reaches a PE's data port can send it
  tuples. With it:
  - A PE of any job of the installation may connect to an input port that
    imports streams (as before, the controller decides which exports
    connect, but the receiver does not check the subscription), and the
    jobs of one installation trust one CA.
  - Revocation has limits. The controller's CRL, which every PE mounts,
    lists a deleted job's certificate at once and one that the controller
    replaced once the switch delay has passed, and a PE makes no connection
    without a valid CRL (see
    [Revocation](#tls-between-pes-the-data-plane)). But:
    - The certificates of a previous CA cannot be revoked once a rotation
      has replaced it (its key is not kept): one that was replaced, or of a
      job deleted during the switch delay, stays valid until the previous
      CA leaves `ca.crt` (`caOverlap`: `0s` when a key is out, see the
      emergency rotation above).
    - A job deleted while no controller runs is revoked by the next
      controller only if the CA's secret had its certificate: the
      controller records a certificate there soon after it issues it, not
      in the same write.
    - A revocation reaches a PE with its files: after the kubelet's sync (a
      minute or so) and the PE's next look at them (at most every 10 s).
    - The CRL needs the controller: one stopped for three quarters of
      `crlDuration` stops new connections between PEs (none is made with a
      CRL past its nextUpdate).
    - The revocations must fit the CA's secret and the config map of the
      CRLs (1 MiB each; a Warning event `DataTlsRevocationsLarge` past
      half): at the limit the controller can no longer keep them, and
      publishes no newer CRL.
    - A PE of an image older than the controller checks no CRL.
    - A PE that starts takes any valid CRL: without the admission policy,
      whoever may write the namespace's config maps can give it an older
      one of the CA (the controller never publishes a lower number, and
      writes its own back within a round), until that one expires.
  - A certificate that is not revoked (the cases above) is valid until it
    expires (`certDuration`) or its CA leaves `ca.crt`, also after its job
    is deleted: it may still connect to the input ports that import
    streams, of any job. Keep `certDuration` short where that matters, and
    rotate the CA with no overlap (emergency rotation, above) when such a
    key is out. Job IDs are never given again
    (the config map `streams-job-ids`), unless someone who may write the
    namespace's config maps deletes or replaces that config map: then a new
    job may get the ID of a deleted one. Its own PEs refuse the deleted
    job's certificate (the URI's UID differs), but the PEs of other jobs
    check the job ID only (they do not know the UID).
  - Whoever may write the namespace's secrets controls the data plane (see
    [The CA](#tls-between-pes-the-data-plane)).
  - A connection is checked again only when its PE's TLS files change (its
    `ca.crt`, its certificate or the CRL): it is closed then if the
    certificate its peer presented at the handshake is revoked, has
    expired, or is of a CA that left `ca.crt`, and its sender connects
    again (see "Connections that exist" under
    [TLS between PEs](#tls-between-pes-the-data-plane)). So:
    - Between changes nothing is checked: a connection whose peer's
      certificate expires lasts until the PE's files next change (the
      controller signs the CRL again at least once in a quarter of
      `crlDuration`).
    - A renewal or a repair ends the job's connections once: the
      certificate they were made with is revoked once the switch delay has
      passed, and they are made again with the new one, as when any
      connection ends. So does a rotation, once the previous CA leaves
      `ca.crt`.
    - The senders check from their heartbeat thread: with
      `STREAMS_TCP_HEARTBEAT=false` their connections are not checked
      again. A static sender that has shut down keeps its connections until
      it is deleted.
    - A CRL that is missing or out of date closes nothing: it refuses new
      connections only.
  - A peer that is accepted (a PE of the job, or of any job on a port that
    imports streams) can still delay its receiver: once the receive loop
    starts to read a message, it reads it whole (a TLS record waits 10 s at
    most).
  - Renewals need the controller: a certificate expires if the controller
    is stopped for longer than `renewBefore`; the connections that exist
    keep working, new ones of that job fail until it runs again.
  - A sender learns that a receiver refused its certificate only at its
    next writes (TLS 1.3: the client's handshake ends before the server
    checks its certificate), as when a plain receiver refuses a connection
    handshake: the tuples it wrote meanwhile are lost, and it connects
    again. During the upgrade that turns it on or off, PEs of both settings
    refuse each other until the last PE is launched again.
  - The key file has mode 0444 in the PE container, whose processes all run
    as the PE's user: the PE pods have no `fsGroup`, which would change the
    ownership of the checkpoint volumes (and fail on NFS volumes that squash
    root).
- The chart renews its own certificates and CA only at a `helm upgrade`: run
  one at least once a year (`tls.generated`), or use cert-manager. Its keys
  are in Helm's release secrets; GitOps tools cannot use its own
  certificates (see [TLS](#tls)). Switching between the chart's
  certificates, cert-manager's and yours changes the CA at once: PEs may
  fail calls for a minute or two. An upgrade that turns TLS on or off
  launches every running PE again (their regions reset to their last
  checkpoint), which needs their bundles still available. PE images older
  than TLS call in clear.
- Bundles uploaded straight to the repository live in its memory unless
  `repository.persistence.enabled`, and the repository runs in the
  controller pod: a new controller pod has none of them, and cannot resume
  the submission of a job whose bundle was uploaded (see
  [Controller restarts](#controller-restarts)); the PEs of such a job that
  restart fail until the bundle is uploaded again. Jobs from a registry do
  not depend on the repository (see [Bundle sources](#bundle-sources)).
- The PE pods of a job from a registry need the registry for every start,
  and the registry must keep the pinned manifest and blob for as long as the
  job runs: a registry that garbage-collects untagged manifests after the
  tag moved breaks the job's relaunches (their init containers fail, and say
  why) and width changes (which check the blob and fail). Each PE start is
  a pull (see Cost under [Bundle sources](#bundle-sources)). The init
  containers get the registries' CA and proxy from the chart's
  `controller.registryCA` and `controller.registryProxy`, not from
  `controller.javaOptions`; proxy credentials, identity tokens and
  credential helpers are not supported. `processingElements.pullBundles:
  false` brings back the earlier behaviour for the PEs.
- A job submitted by an older controller is pinned only with evidence that
  the bundle is the one its PEs run (its build ID): after an upgrade that
  lost the repository's bundle while the tag moved to another build, it
  stays unpinned (a `BundleNotPinned` event) until it is submitted again.
- One controller per namespace, one replica.
- Consistent regions (see [Consistent regions](#consistent-regions)):
  - The controller deletes the checkpoints of a deleted job on a claim
    (see [Consistent regions](#consistent-regions)), but not those in a
    host path (`fileSystem.path`, `STREAMS_CHECKPOINT_PATH`: they are on the
    nodes its PEs ran on, which the controller no longer knows) or in the
    Redis store (the servers' passwords are in the job's restricted
    properties): delete them by hand (`kubernetes/<namespace>/<job ID>`
    under the host path; the Redis keys `Mkubernetes/<namespace>/<job ID>/*`
    and `Dkubernetes/<namespace>/<job ID>/*` on every server). Nor does it
    try a failed cleanup again (a `CheckpointCleanupFailed` event), and a
    job deleted with its claim has nothing left to delete. Their IDs are
    never given again, so no new job finds these checkpoints.
  - Two windows: a job that gets its ID and is deleted before its record is
    written, with no controller running in between (the controller stopped
    right after it gave the ID), keeps its checkpoints (its ID is not given
    again). And the controller knows the PEs and pods of a job from its
    watches: a pod of a deleted job that it has not seen yet could write
    after the cleanup, into the deleted job's directory only.
  - `ProcessingElement::isJobCancelling()` is always false on Kubernetes: a
    PE cannot tell the deletion of its job from the deletion of its pod
    (both are a SIGTERM), so operators that clean up on job cancellation do
    not.
  - The checkpoints of a claim are shared by the PEs of its jobs: PEs on
    several nodes need a `ReadWriteMany` claim. `hostPath` stores keep
    the checkpoints on one node.
  - Width changes of parallel regions are refused in jobs with consistent
    regions.
  - When a region gives up (`MAXIMUM_RESET_ATTEMPTS_REACHED`) it stays so
    until a forced reset through the operator's API; the PEs do nothing on
    the `resetFailed` notification.
  - The Redis checkpoint store and non-blocking checkpoints
    (`CHECKPOINT_PENDING`) have no test.

## Runtime image

`make runtime-image-build BUILD_TYPE=Release` builds
`openstreams/streams-runtime:7.<arch>.<build type>` from the install tree of
the last `make runtime` (target `runtime` of
`docker/images/runtime-modern/Dockerfile`): Ubuntu 24.04, the OpenJDK 17
headless Java runtime (not the JDK: the bootstrap unpacks bundles with
`unzip`), the runtime's shared libraries and
those built from source in the builder image, `redis-server` and
`redis-cli`, and the install tree, which has `streams-k8s-bundle-pull` (the
init container of PE pods that pull their bundle from a registry) and
`streams-k8s-bundle-fetch` (the bootstrap's client of the bundle repository
with TLS) next to `streams-k8s-bootstrap`. `openssl` is there too (a
dependency of the CA certificates): the end-to-end tests make their HTTPS
requests from pods with it. No compiler; runs as `streams`
(2098:2015). `make runtime-image-push` pushes it. Nothing publishes it yet.

The image has `libmimalloc2.0`, and the PEs run on mimalloc: the bootstrap
preloads it (`system/impl/bin/streams-allocator`, see
[BUILDING.md](BUILDING.md#heap-allocator)). It is faster where tuples
allocate (strings, lists, windows: up to a third more throughput) and takes
a few percent more memory; see
[BENCHMARKS.md](BENCHMARKS.md#result-the-jvm-without-rtld_deepbind-and-mimalloc).
To run the PEs on glibc's `malloc`, install the chart with
`--set processingElements.allocator=glibc` (every PE pod gets
`STREAMS_ALLOCATOR=glibc`; running PEs keep their allocator until they are
launched again). PEs of a job with `runWithValgrind` run under valgrind and
use glibc's unless the chart says `mimalloc`. A name the image cannot
honour (`mimalloc` in an image without it, a typo the schema did not catch
because the controller was configured by hand) stops the PE at its start
with streams-allocator's message in the pod log, and the launch counts as
failed ([PEs that fail](#pes-that-fail)). The consistent region operators
and the controller are Java programs and are not affected.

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
3. stores the bundle in the repository with `redis-cli -x HSET` in the
   repository container (with `--tls --cacert`); checks that a pod of the
   namespace without the password gets `NOAUTH` for `PING`, `HGET` and `HSET`
   over TLS (and stored nothing); that the REST API answers a pod of the
   namespace (with `openssl s_client`, trusting the CA that the pod mounts as
   the PE pods do: the runtime image has no HTTP client) with 401 and a
   `Bearer` challenge without the token, whatever the path (the state, an
   unknown path, a width change, a PE's subscriptions), with a wrong token
   (`invalid_token`) and with `Basic`, and with 200 given the token of the
   secret; that plain HTTP (bash on `/dev/tcp`) and plain Redis get no
   answer and store nothing; that `openssl` and `redis-cli` with another CA,
   `openssl` checking a name outside the certificate or the service's
   address, and the PEs' client of the repository
   (`streams-k8s-bundle-fetch`) with another CA or for the service's address
   are refused before they send anything, while with the CA and the name it
   gets to `NOAUTH`; that `streams-api.<namespace>.svc` is a name of the
   certificate; and that a `helm upgrade` keeps the password, the token, the
   certificate, the CA and the controller pod;
4. applies `tests/e2e/manifests/job.yaml` (`fusion.manual: 2`), and waits
   for the job to be `Submitted` and its two PE pods to run;
5. waits for the sink to print 20 tuples (`kubectl logs`), and reads
   `pe_input_n_tuples_processed` from the PEs' metrics through the API
   server's pod proxy: it must be positive, i.e. tuples crossed from one PE
   pod to the other. Each PE pod's bootstrap must have preloaded the
   expected heap allocator (`PE_ALLOCATOR`, default mimalloc: its log shows
   `export LD_PRELOAD=...libmimalloc.so.2`). Every PE must report full connectivity
   (`spec.connectivity`), which it does through the REST API, and the
   controller must have refused no request of a PE (it logs each refusal at
   debug level). The PE pods must get `REDISCLI_AUTH` from the repository's
   secret and `STREAMS_API_TOKEN` from their job's token secret (label
   `svc=api-token`), none from the instance's, and a consistent region
   operator `STREAMS_JOB_API_TOKEN` from its job's; neither the password
   nor any token (the instance's, every job's), in clear or in base64, may
   be in a resource of the namespace but its secret (deployments, pods,
   jobs, PEs, config maps, events...) or in a container's log. With TLS, the PE pods must mount the
   CA bundle (the config map `streams-tls-ca-bundle`) and no secret, and
   trust it (`STREAMS_TLS_CA_FILE`), only the controller pod may mount its
   TLS secret and only the operators theirs (the controller its `ca.crt`
   alone), no pod may mount the CA's secret, and no private key (lines of its PEM text,
   its secret's base64, any `PRIVATE KEY` block) may be in a resource but its
   secret (the pods' environment and arguments included) or in a log;
6. deletes the job and checks that the controller removes its PEs and pods,
   and that the controller's log has no `Jedis connection exception`; then
   uninstalls the chart and deletes the cluster.

It adapts the kind configuration to the host: on a cgroup v1 host the
kubelet gets `failCgroupV1: false`, and where a privileged container may not
lower its `oom_score_adj` (some sandboxed Docker hosts), containerd gets
`restrict_oom_score_adj = true`; without it no pod sandbox starts.
Variables: `RUNTIME_IMAGE`, `SAB` (skip the compilation), `CLUSTER` (an
existing cluster is reused and kept), `KIND_NODE_IMAGE`, `NAMESPACE`,
`POD_SECURITY`, `ARTIFACTS`, `TIMEOUT`, `MIN_TUPLES`, `PE_ALLOCATOR`, `KEEP`. Another
application is tested by setting `SAB` and `JOB`, `JOB_MANIFEST`,
`SAB_NAME` and `SINK_RECORD` (its job, bundle name and an extended regular
expression of the whole record its sink prints per tuple):
`tests/e2e/python.sh` does so for a Python application
([PYTHON.md](PYTHON.md)). `CHART_SET` adds chart values.

Every scenario reads what its application prints in the logs of its PEs
with `tests/e2e/lib/sink.sh` (`sink_records`, `log_lines`): the log is cut
before every trace header (`<day> <Mon> <year> <time>+0000 [`) and before
every match of the record's expression, and a record is a piece that the
expression matches whole. A record is so read wherever it starts on a line
of the log: runtimes before `mod/e2e-flakes` wrote a line in two parts (its
text, then its newline), so a sink's record and a line of the PE's trace
could share a line, in either order; the logs of two pods read one after
the other can meet on a line too. A record followed by other text, or cut
short, is not read. `tests/e2e/sink-check-test.sh` checks the record of
every scenario (taken from its script) on these shapes, without a cluster,
in the chart job of the `e2e-kind` workflow; so does
`tests/e2e/pipefail-check.sh` for the pipelines of the scripts, which run
under `pipefail`: none may end in `head`, `grep -q`, `-m` or `-L`, which
stop reading early and can fail the pipeline with `SIGPIPE` although they
matched (two e2e-kind runs failed so).

`tests/e2e/parallel.sh` changes the width of a parallel region while its
job runs. Its application, `tests/e2e/parallel` (`e2e.parallel::Main`), has a
region of width 2 whose channels tag each tuple with their channel number
and their width (`getChannel()`, `getMaxChannels()`); the sink prints every
tuple. The job (`tests/e2e/manifests/parallel-job.yaml`) has legacy fusion:
width + 2 PE pods. The width then goes to 3 with `kubectl scale`, to 1 with a
patch of `spec.width`, to 3 and at once to 4 with two `kubectl scale` (the
second waits for the first), and to 2 by a HorizontalPodAutoscaler with
`minReplicas` and `maxReplicas` 2 (it brings the replicas within its bounds
before it reads any metric: no metrics server needed). After each change the
job must be `Submitted` as its next generation, `status.width` and `kubectl
get --subresource=scale` must give the width, the selector must select
exactly the running pods of the channels, the number of PE pods must be
width + 2, and every channel must deliver tuples of the new width to the sink
(`MIN_PER_CHANNEL`, default 20). `kubectl scale --replicas=0` must fail.
Last, the width goes to 3 through the REST API, as a user changes it
(`kubectl port-forward` and curl, the header on curl's standard input):
`PUT /api/state/job/parallel/pr/Tagged/width` must be refused (401) without
the token and with a wrong one, and leave `spec.width` alone, then be
applied with the token of the secret (204), and `GET` must answer 3. The
results of the steps are in `parallel-summary.txt`, the PEs' metrics at each
width in `parallel-metrics.txt`. It reuses `kind.sh`, with `APP_DIR`,
`MAIN_COMPOSITE` and `APP_OUT` for the application to compile.

`tests/e2e/autoscale.sh` lets KEDA change the width on the PEs' metrics, the
[tested setup](#the-tested-setup-keda-the-prometheus-operator-and-the-charts-servicemonitor)
of Autoscaling. It installs the Prometheus Operator and KEDA from their
release manifests, downloaded and checked against their sha256 (their
images replaced by the same images pinned by digest), the chart with its
ServiceMonitor, and a Prometheus that selects it. Its application,
`tests/e2e/autoscale` (`e2e.autoscale::Main`), has a source, `Load`, that
reads its rate from `/data/rate` every second (a persistent volume claim
that every PE of the job mounts, `spec.processingElement.dataVolumeClaim`;
the test writes the file from a PE container), a parallel region of width
1, `Work`, whose channels sleep 10 ms per tuple, and a sink that prints
every tuple with its channel, its width and the run of the source (the time
the source started); legacy fusion. At 40 tuples per second the width must
stay 1, while the autoscaler has no metric yet and once it reads 30 to 60;
at 160 it must reach 3, and no more, within `SCALE_UP_WITHIN` seconds and
stay 3 for `HOLD_HIGH` (90), the query then above 120; back at 40 it must
come back to 1 within `SCALE_DOWN_WITHIN`, the query below 60 when it does
and then 30 to 60 (the load narrowed the region, not a missing metric). By
default the bounds come from the ScaledObject: the query's range, the
scale-down window (down) and 90 seconds for each of the two steps, 240 and
360 seconds. In the timeline (at least 6 samples a phase) the width stays 1
at low load, goes from 1 to 3 and only up at high load, from 3 to 1 and only
down at low load again, never past 3. After each phase the job must run the width as
`parallel.sh` checks it (it reuses its checks), and in the sink's log of the
current generation every tuple of each run of the source must be there once:
none twice, none missing but the last `SLACK` (200, in flight), none of
another width. The width changes themselves lose the tuples in flight (no
consistent region). `autoscale-timeline.txt` has, every 5 seconds, the load,
the query's value, the autoscaler's metric and desired width, the region's
width and the job's generation; `autoscale-summary.txt` a line per phase.
Every container of the Prometheus Operator, Prometheus and KEDA must run an
image pinned by digest, and every pinned image must run. KEDA is installed
last: once it registers `external.metrics.k8s.io`, kubectl and helm, which
discover every API, log errors until its metrics server answers, so the
test waits for that first with requests that need no discovery.
`PRELOAD_IMAGES=1` pulls the third-party images on the host, for its
platform (`uname -m`), and loads them into the kind node (for hosts whose
kind nodes cannot reach `quay.io` and `ghcr.io`; `docker save --platform`
needs Docker 28). It takes about 9 minutes.

`tests/e2e/restart.sh` deletes the controller pod in every phase of the job
of `parallel.sh` (width 2, 4 PE pods), with the bundle repository on a
persistent volume (`repository.persistence.enabled=true`), and upgrades the
release to job tokens (it installs the chart with `api.auth.jobTokens=false`).
To land in a
submission, it makes the controller stop before it creates a pod: the config
map `instance-operator-failure-configs` with `addPod: pause` makes the next
controller that starts pause at that step (and mark the config map
`Injected: "true"`, so that the controller after it runs normally; `before`
and `after` make it exit instead). The test then deletes the controller pod:

1. during the first submission, when the PEs are launched and have no pod:
   the job must keep its UID, be `Submitted` as generation 0, and have one
   pod, one service and one config map per PE and the job's config map, and
   every PE launched once;
2. while the job runs: the PE pods (their UIDs) and launch counts must not
   change, and the PEs must keep processing tuples (the sum of
   `pe_input_n_tuples_processed` grows);
3. not deleted: an upgrade of the release to job tokens (`helm upgrade` with
   `api.auth.jobTokens=true`, no other step) replaces it. The PE pods had the
   instance's token (stamp `instance`); the new controller must give the
   running job a token secret owned by the job and launch every PE once
   more with it (stamp `job:<secret UID>/<fingerprint>`, an
   `ApiTokenRelaunch` event each,
   no failure counted), the job must keep its UID and be `Submitted` as
   generation 0, every PE must report full connectivity, the tuples keep
   flowing and every channel deliver tuples; the leak checks of `kind.sh`
   run before and after;
4. during a width change from 2 to 3, asked through the REST API (with the
   instance's token) of the controller that just started, before the first pod of the
   new generation: the job must be `Submitted` as generation 1 with
   `status.width` 3 and 5 PE pods; a PE whose AADL (content ID) did not
   change keeps its pod and launch count, one whose AADL changed was launched
   once more, the new channel once, and every channel delivers tuples of
   width 3 (in this application every PE is a channel or next to the region,
   so all four are launched again);
5. right after a foreground deletion of the job: the job, its PEs, pods,
   services, config maps, parallel region and token secret must go, and the
   job must not come back.

The logs of all the controllers (saved before each deletion as
`controller-<n>.log`) must not mention `NullPointerException`, nor `Jedis
connection exception`: each new controller waits for the bundle repository
of its pod; nor a refused request: each controller reads the instance's
token from the same secret as the PEs before the upgrade, and the job's
token from its secret before it serves. The results of the steps are in
`restart-summary.txt`.
`oci.sh`, `parallel.sh`, `autoscale.sh` and `placement.sh` check the
controller's log for `Jedis connection exception` too.

`tests/e2e/placement.sh` checks placement in a tagged host pool
([Placement](#placement-operators-pes-pods-and-nodes)). In its application,
`tests/e2e/placement` (`e2e.placement::Main`), the Beacon runs in a pool
with the tags `ib` and `blue`; the job
(`tests/e2e/manifests/placement-job.yaml`) has legacy fusion. With no tag on
the node the Beacon's pod must be unschedulable and its node affinity must
name both tag labels; with `tags.streams.ibm.com/ib` alone it must stay so
(`SETTLE` seconds, default 15); once the node also has
`streams.ibm.com/hostpool=blue` the pod must run there and the sink must
print the Beacon's tuples. (The job is `Submitted` as soon as its pods
exist, scheduled or not.)

`tests/e2e/importexport.sh` connects two jobs, each in one PE, by an
exported and an imported stream (`tests/e2e/importexport`, two main
composites, two bundles): `ie-exporter` exports a Beacon's stream with the
property `topic = "unset"`, which its PE changes to `"e2e.numbers"` when it
starts (`setOutputPortExportProperties`, a request to the REST API);
`ie-importer` imports the streams with `topic == "e2e.numbers"` and prints
them. The controller matches them and signals the PEs, which read their
subscriptions from the REST API; the exporting PE looks up the importing
PE's job there and connects to it. The importer must print the exporter's
tuples, the Export resource must have the property, every PE must report
full connectivity, and the controller must have refused no request of a PE:
every one of these requests carries the PE's job's token. Then, from the PE
container of each job, with its job's token (`STREAMS_API_TOKEN`, as the PE
sends it): its own connectivity and subscriptions must answer (200), and the
name of the other job (the cross-job read of the name service); the other
job's PE connectivity and subscriptions, a change of its import's filter
(which must stay as it was), the instance's state and a width change must
be refused with 403; the controller must have logged exactly these six
refusals of PE paths, and the later checks leave out only these (the check
before them leaves out none); and the importer must go on printing the
exporter's tuples.

`tests/e2e/consistent.sh` runs consistent regions (see
[Consistent regions](#consistent-regions)). Its application,
`tests/e2e/consistent` (`e2e.consistent::Main`), has two regions, every
operator in a PE of its own (`tests/e2e/manifests/consistent-job.yaml`:
legacy fusion, `restartDeletedPod`, checkpoints on the claim
`cr-checkpoints`, which the test creates; the bundle repository on a
persistent volume, as in `restart.sh`): a periodic region (a period of 2
seconds) with a Beacon, a stateful Custom (the running sum of the sequence
numbers) and a sink that counts the tuples it receives and prints each one
(`CR received seq=<n> sum=<sum> count=<count>`), and an operator-driven
region with a Beacon that makes it consistent every 100 tuples
(`triggerCount`) and a sink that counts the same way; and, in no region, a
Beacon in the PE of the periodic region's Beacon, and its sink, so that
this PE has one output port inside a region and one in none. The test:

1. waits for the job, its 6 PE pods, the operator's deployment, both
   regions `PROCESSING` with a completed checkpoint
   (`spec.lastCompletedSeqID` of the ConsistentRegion) and checkpoint files
   on the claim; checks that each output port of the two-port PE does what
   its own operator needs after a reconnection (its sender says it at its
   start): the port inside the region drops what it sends until a reset,
   the other sends again; deletes the pod of the sink in no region, whose
   PE must print tuples again once launched again;
2. checks the operator's REST API from a pod of the namespace, at
   `streams-<job>-consistentregion-api.<namespace>.svc` as the PEs dial it:
   without the token, with a wrong one and with `Basic`, every request is
   refused (401 and the `Bearer` challenge), a PE's checkpoint report and the
   kill of the operator included, which change nothing; with the instance's
   token it answers the region's state and trigger; plain HTTP gets no
   answer, and another CA and the name without `.svc` are refused; from a
   PE container, with the job's token, it answers the region's state and
   the PE's notifications, and refuses the kill (403);
3. deletes the pod of the periodic region's Beacon mid-stream: the PE must
   be launched again, the region must reset (`spec.lastResetTime`), the sink
   go on past where it was, and the region checkpoint again;
4. deletes the controller pod: the new controller must resume the job
   without launching a PE again, and both regions must keep checkpointing;
   then deletes the pods of the stateful operator (its state comes back
   from the claim) and of the operator-driven region's Beacon, with the
   checks of step 3;
5. kills the operator through its API, with the token (`PUT
   /api/consistentregion/internal/kill`): its container restarts and resets
   both regions, which checkpoint again;
6. makes a PE that cannot start: it removes the bundle from the repository
   and deletes the pod of the operator-driven region's Beacon. The PE is
   launched again at once (a deletion), then its launches fail, and the
   controller launches it again with the backoff of
   [PEs that fail](#pes-that-fail): in `BACKOFF_WINDOW` seconds (default 60)
   it must be launched 3 to 5 times (some 15 times without a backoff), at
   least 10 seconds after its second failure and each wait longer than the
   one before, with `BackOff` events, `spec.relaunchTime` and
   `spec.consecutiveFailures`, and its region must not give up. Once the
   bundle is back, the PE's next launch must run, and the region reset,
   replay and checkpoint, with the checks of step 3;
7. checks that the job's checkpoints stayed through steps 3 to 6: recorded
   (a config map), files in `/checkpoint/kubernetes/streams/<job ID>`, no
   cleanup Job; then deletes the job and, at once, the controller pod: its
   PEs, pods, consistent regions, operator, deployment, service and config
   maps must go, the cleanup Job must complete (its log says how many files
   it deleted), its record be deleted, a `CheckpointsDeleted` event be on the
   job, and the job's directory be gone from the claim (a pod that mounts it
   lists `/checkpoint/kubernetes/streams`), and the next job ID (config map
   `streams-job-ids`) must be past the job's. Whichever controller sees the
   deletion, the old or the new one, the checkpoints are deleted; the
   summary says which one created the cleanup Job.

After each step, the sinks' output must have every sequence number from 0
to the last, without a gap, and every tuple consistent with the state of the
region: `count = seq + 1`, and `sum = seq * (seq + 1) / 2` in the periodic
region. The state of the regions is exactly once: the sources replay from
the checkpoint, and the stateful operator and the sinks go back to it. The
output is at least once: a replay prints again the tuples since the
checkpoint, and must start after 0 (from a checkpoint) and at most one past
the highest number printed before. The start of the job must reset no region
(see Start-up, in [Consistent regions](#consistent-regions)): a replay from 0
is accepted only for a region that had a failure by its first checkpoint (a
PE of the region launched more than once, or a restart of the operator, of
its container or its pod, when step 1 sees the region checkpointed), and only before any replay from a
checkpoint; the summary then says so. Output that breaks these rules fails
the test at once, with the line that breaks them. The sink and the PE's
trace share the PE's output. Before `mod/e2e-flakes` each wrote a line in
two parts (its text, then its newline), so a record and a trace line could
share a line of the log, in either order: two runs on kind read a gap so,
and an e2e-kind run on `modernization` (5f267c3) failed on it. The runtime
now writes each line whole (`printStringLn`, `println`, the trace and the
log hold the lock of `stdout` or `stderr` across the text and the newline;
ctest `console-line-test`), and the test reads the records with
`tests/e2e/lib/sink.sh`, as every scenario does (see the kind test above).
`tests/e2e/sink-check-test.sh` checks these rules without a cluster (in the
chart job of the `e2e-kind` workflow). The logs of the controllers and of the
operator must not mention `NullPointerException` or
`IllegalStateException`, and neither API may have refused a request of a
PE. The results of the steps are in `consistent-summary.txt`, the sinks'
output in `sink-*.txt`, the logs in `controller-*.log` and `cro.log`, and
those of every PE pod, the pods of failed PEs included (the controller
deletes them), in `pe-logs/`, and the PE of step 6 with its events in
`backoff-pe.txt`, the cleanup (its record, Job, log and events) in `cleanup.txt`. It takes
about 5 minutes; `MIN_TUPLES`
(default 100) is how far each sink must go past where it was after each
step.

`tests/e2e/tls.sh` (needs `openssl` too) tests TLS on a running job with
consistent regions, that of `consistent.sh` (6 PEs, a periodic and an
operator-driven region, checkpoints on a claim, the repository on a
volume), which is never submitted again, with `tls.caSwitchDelaySeconds`
`CA_SWITCH_DELAY` (default 90; the chart's is 300). Its kind cluster's
kubelet syncs every 10 s (`KUBELET_SYNC_FREQUENCY`; the kubelet's own is
1m), so that changed secrets and config maps reach the pods' volumes within
seconds, and the waits that the controller times are shorter than the
chart's in about the same proportion: the switch delays (`CA_SWITCH_DELAY`
90 s, `DATA_SWITCH_DELAY` 60 s, for `tls.dataPlane.caSwitchDelaySeconds`)
and the data-plane certificates (valid 10 minutes, renewed 8 minutes
before); the checks are the same:

1. installs the chart with `tls.enabled=false`, stores the bundle and runs
   the job (`consistent.sh`'s step 1): the repository and the API answer in
   clear; the PE pods and the operator's deployment have the TLS stamp
   `off`, and the operator runs as its own service account;
2. upgrades the release to the chart's defaults, TLS on, with no other step:
   the secrets `osstreams-tls`, `osstreams-tls-operators` and
   `osstreams-tls-ca` appear, the controller pod is replaced, and the new
   controller replaces the operator's deployment (stamp
   `on:osstreams-tls-operators`) and launches every PE again (stamp `on`, a
   `TlsRelaunch` event each, no failure counted). The job is the same (UID,
   generation 0); the regions reset and checkpoint; every PE fetched its
   bundle over TLS (`streams-k8s-bundle-fetch: fetched ... over TLS
   (certificate verified)`) and reports full connectivity through HTTPS;
   the sinks' tuples are consistent and without a gap since their launch;
   the operator's API answers HTTPS only (`consistent.sh`'s step 2);
3. runs the TLS checks of `kind.sh` (above), the leaks and mounts included,
   and an upgrade that keeps the certificates;
4. marks both certificates due (`streams.ibm.com/tls-renew-after=0`) and
   upgrades: they change, the CA does not; within `RELOAD_TIMEOUT` seconds
   (default 300) the API, the repository and the operator serve them (read
   through `kubectl port-forward` with `openssl s_client`, trusting the CA
   bundle, the name checked), the controller pod stays, no PE is launched
   again, and the regions keep checkpointing; a PE whose pod is deleted
   fetches its bundle over TLS;
5. rotates the CA: deletes `osstreams-tls-ca` and upgrades. The CA and both
   certificates are new, their `ca.crt` has the new CA then the previous
   one, which `previous.crt` of the CA's secret keeps; the PEs' CA bundle
   trusts both before any server switches; when the controller logs that
   the repository's certificate is of another CA, the API and the
   repository still serve the previous one, and only after the delay the
   new ones (the operator's too). Throughout, the controller pod, the
   repository container (no restart, ready) and every PE pod stay, the PEs
   stay connected, no request is refused, the controller's Redis client
   never fails, and the regions checkpoint after the switch; a PE whose pod
   is deleted then fetches its bundle (the new CA) and runs;
6. upgrades with `tls.enabled=false`: the controller pod is replaced, the
   operator's deployment and every PE launched again (stamp `off`), the
   config map of the CA bundle and the TLS secrets deleted, and the job
   goes on through plain HTTP.

The logs must not mention `NullPointerException` or
`IllegalStateException`. The results are in `tls-summary.txt`, the logs of
the controllers, the operator and the PEs in `controller-*.log`,
`cro*.log` and `pe-logs/`. It takes 11 to 13 minutes on CI (20 to 22 with
the chart's switch delays and the kubelet's own sync).

`tests/e2e/oci.sh` (needs `oras` too) runs the same application with its
bundle in OCI registries. It starts two registries (distribution 3.1.4,
pinned by digest; the second wants the user name and password of
`tests/e2e/registry/htpasswd`), pushes the bundle to both with `oras push
... e2e.Main.sab:application/vnd.osstreams.sab.v1+zip`, connects them to the
kind network as `<cluster>-registry:5000` and `<cluster>-registry-auth:5000`
(named after the kind cluster, `CLUSTER`, on host ports that docker picks
unless `REGISTRY_PORT` is set, so that runs on clusters of other names do not
collide on one host), and a third one served with HTTPS,
`<cluster>-registry-tls:5000`, whose certificate a CA that the test
generates (openssl) signs; installs the chart with the
first two in `controller.insecureRegistries` and the CA in a config map
named by `controller.registryCA`, and checks that the bundle repository is
empty. Then it runs three jobs: `tests/e2e/manifests/oci-job.yaml` (a tag,
anonymous, no bundle name), one with the digest of the second registry's
manifest, a `kubernetes.io/dockerconfigjson` secret and `pullPolicy:
Always`, and one of the TLS registry by tag (the controller and the init
containers must trust its CA, which only the init containers mount). Each must
run its two PEs and pass tuples, as in `kind.sh`; the job must be pinned to
the expected manifest and to the bundle's sha256 and size (its annotation
`streams.ibm.com/bundle`), every PE pod must pull that bundle in its init
container (its args, and its log: `pulled ...@<digest>: <n> bytes in <t> ms
..., digest verified`) and read it from there (`STREAMS_SAB_FILE`, no
`REDISCLI_AUTH`); and the repository must then hold the bundle under the
expected name (the script recomputes the derived one) with a record of the
expected manifest digest. For the job with the secret, the secret's volume
must be mounted into the init containers only, no container must refer to
the secret, the PE containers' environment (the container's and the PE
process's) and file system must have none of the credentials, and the
password, the `auth` string and the secret's data must appear in no
resource of the namespace but the secret and in no log, init containers'
included. In between, a job whose tag does not exist must fail with a
`SubmissionFailed` event that says so. `KEEP=1` keeps the registries too.

`tests/e2e/oci-pin.sh` pins a job to a bundle whose tag then moves. The job
is the application of `parallel.sh` (width 2, 4 PE pods), its bundle (A)
pushed by tag to the registry with credentials, `pullPolicy: Always`, the
secret, `restartDeletedPod`; the repository has no persistent volume. Once
the job runs, pinned to A, with every PE pod pulling A:

1. the tag moves to bundle B (A with one more file: another digest), and a
   second job of the same URL is pinned to B and stores B in the repository
   under the name A had (what a restarted PE read before); then a PE pod of
   the first job is deleted: the PE must run again, its init container must
   have pulled A, the registry must have served no manifest meanwhile, and
   the sink must go on printing tuples;
2. the controller pod is deleted: the new one must start with an empty
   repository; another PE pod is deleted: the PE must pull A from the
   registry and run (it failed until a resubmission before);
3. the width goes to 3 (`kubectl scale`) while the tag names B and the
   repository is empty: the job must be `Submitted` as generation 1 with 5
   PE pods that all pulled A, every channel must deliver tuples of width 3,
   the registry must have served no manifest, the controller must have
   loaded the pinned bundle (its log) and stored nothing in the repository.

The credential and password checks of `oci.sh` run after the submission and
after step 3. The results of the steps are in `oci-pin-summary.txt`, the
init containers' logs in `bundle-logs.txt`.

`tests/e2e/otel.sh` (needs `openssl` too) tests
[telemetry](#telemetry-opentelemetry). It installs an OpenTelemetry
Collector (opentelemetry-collector-contrib 0.167.0, pinned by digest, in the
namespace `otel`) with an OTLP/HTTP receiver behind TLS (a CA and a
certificate the test makes) that wants a bearer token (`bearertokenauth`),
the Prometheus receiver of the PE pods and the filelog receiver of the pods'
logs of [The collector](#the-collector), and file exporters that a busybox
sidecar reads; then the chart with telemetry on, the collector's CA in a
config map and `OTEL_EXPORTER_OTLP_HEADERS` (`Authorization=Bearer%20<token>`)
in a secret. It runs the job `tests/e2e/manifests/otel-job.yaml` (the
application of `kind.sh`, with a submission-time value and a secret of
restricted properties) as `kind.sh` does, its leak checks included, and the
collector must have received:

1. the span of its submission (`streams.job.submit`) with the job's name
   and ID (as the Job has it), ended `submitted`, from
   `osstreams-controller` with the `k8s.*` attributes of the controller's
   pod and `deployment.environment.name` (`telemetry.resourceAttributes`);
2. the launch of each of its two PEs, a child of the submission, and the
   creation of each pod (`create pods`, a CLIENT span), a child of its
   launch;
3. a request of a PE to the controller's REST API (`PUT
   /api/state/job/{jobName}/pe/{peId}/connectivity`) whose span is a child of
   the PE's launch: the PE sent the launch's trace context;
4. the controller's metrics (`http.server.request.duration`,
   `http.client.request.duration`, `streams.job.submission.duration`,
   `streams.pe.launches`), and `pe_input_n_tuples_processed` of the job's
   PEs above 0, scraped;
5. the logs of the controller and of the sink;
6. then, from the job of `consistent.sh` (`tests/e2e/manifests/consistent-job.yaml`,
   checkpoints on a claim), the spans of its consistent region operator
   (`osstreams-consistent-region-operator`, with its pod, its job's name and
   UID and `deployment.environment.name` as resource attributes): a
   checkpoint (`streams.consistent_region.checkpoint`) with its transitions
   and a PE's checkpoint completion (a SERVER span) as children, no
   completion as a root span, and `streams.consistent_region.transitions`;
   the operator's deployment must get the headers from the secret, by
   reference, and mount the collector's CA.

Then nothing it received (traces, metrics, logs; none of the three may be
empty, and the step fails if it cannot read them) may hold the bundle
repository's password, the instance's or the two jobs' API tokens (the
first job's kept before its deletion), the collector's token, a line of any private key of the namespace's secrets, the
job's submission-time value or its restricted properties, nor (traces and
metrics) the words `Bearer` or `Authorization`; the collector's token must be
in no resource of the namespace but its secret, and in no log, and the
controller must get the headers from the secret. The results are in
`otel-summary.txt`, what the collector received in `otel/`. It takes about 3
minutes; with `PRELOAD_IMAGES=1` this host loads the collector's images into
the node; `CR_SAB` gives the bundle of `tests/e2e/consistent` (compiled
otherwise).

On failure it saves `kubectl get/describe`, events, the logs of every
container and `kind export logs` in `build/e2e/diagnostics` and prints their
tails. `KEEP=1` keeps the cluster.

The CI workflow `.github/workflows/e2e-kind.yml` runs on pushes to
`modernization` and `mod/k8s` and on demand: chart validation, then a
Release build, the runtime image and the end-to-end test on kind node images
1.37.0 and 1.29.14, the Python application, the OCI registries, the
parallel region widths, the pinned bundles of OCI registries, the
controller restarts, the placement in tagged host pools, the import and
export of streams, the consistent regions (with the relaunch backoff),
TLS (upgrade and renewal) and telemetry on 1.37.0
(kind, kubectl, helm, kubeconform and oras pinned and checked by sha256),
and uploads the logs and diagnostics as the `e2e-kind` artifact.
