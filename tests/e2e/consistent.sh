#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test of consistent regions on Kubernetes. The application of
# tests/e2e/consistent has two consistent regions, every operator in a
# processing element of its own (legacy fusion) but Plain:
#
#  - a periodic region (a consistent state every 2 seconds): a Beacon,
#    replayable (it checkpoints its iteration count and replays from it), a
#    stateful operator (Summed: the running sum of the sequence numbers) and
#    a sink that counts the tuples it receives and prints each one
#    ("CR received seq=<n> sum=<sum> count=<count>");
#  - an operator-driven region: a Beacon that makes the region consistent
#    every 100 tuples, and a sink that counts and prints the same way
#    ("CRD received seq=<n> count=<count>");
#  - in no region, a Beacon (Plain) in the PE of the periodic region's Beacon,
#    and its sink (PlainSink, "PLAIN received seq=<n>"): that PE has two
#    output ports, one inside the periodic region and one in none.
#
# The job (tests/e2e/manifests/consistent-job.yaml) keeps the checkpoints on
# a persistent volume claim that the test creates (cr-checkpoints, the
# cluster's default StorageClass), and launches again a PE whose pod is
# deleted (restartDeletedPod). The controller creates the job's
# ConsistentRegion resources (one per region) and its consistent region
# operator (a ConsistentRegionOperator resource, a deployment and the service
# streams-cr-consistentregion-api, whose REST API the PEs call with their
# job's token).
#
#  1. The job runs: 6 PE pods, the operator's deployment available, both
#     regions PROCESSING, a completed checkpoint in each (spec.lastCompletedSeqID
#     of the ConsistentRegion > 0), checkpoint files on the volume. Each
#     output port of the two-port PE has its own behaviour after a
#     reconnection, as its sender says at its start: the port to Summed,
#     inside the periodic region, drops what it sends until a reset; the port
#     to PlainSink, in no region, sends again. PlainSink's pod is deleted: its
#     PE is launched again and prints tuples again (the region may reset from
#     a checkpoint meanwhile: the two-port PE's connectivity drops).
#  2. The operator's REST API refuses requests without the token, or with a
#     wrong one, whatever the path (401, Bearer challenge), the kill of the
#     operator and a PE's checkpoint report included, which change nothing;
#     with the instance's token it answers the region's state and trigger.
#     From a PE container, with the job's token (as the PEs send it), it
#     answers the region's state and the PE's notifications, and refuses the
#     kill (403): the operator keeps running.
#  3. The pod of the periodic region's Beacon is deleted mid-stream: its PE
#     is launched again, the region resets (spec.lastResetTime), the Beacon
#     replays from its checkpoint, the region checkpoints again.
#  4. The controller pod is deleted while the job runs: the new controller
#     resumes the job; the regions keep checkpointing. Then the pod of the
#     stateful operator (its state comes back from the volume) and the pod
#     of the operator-driven region's Beacon are deleted, with the same
#     checks.
#  5. The consistent region operator is killed through its API (with the
#     token): its container restarts, it forces a reset of every region, and
#     the regions keep checkpointing.
#  6. A PE that cannot start: the bundle is removed from the repository and
#     the pod of the operator-driven region's Beacon is deleted. The PE is
#     launched again at once (a deletion), then its launches fail (no
#     bundle): the controller launches it again at once after the first
#     failure, then after 10 s, 20 s, 40 s... (the relaunch backoff). Over
#     BACKOFF_WINDOW seconds it must be launched 3 to 5 times (some 15 times
#     without a backoff), each wait longer than the one before, with a
#     BackOff event, the time of its next launch in spec.relaunchTime and
#     its failures in spec.consecutiveFailures; its region must not give up.
#     Once the bundle is back, its next launch runs, and the region resets
#     and checkpoints.
#  7. The checkpoints stayed while the job ran (the pod deletions, launches
#     and the restart of the controller deleted none): they are recorded (a
#     config map) and no cleanup Job exists. The job is deleted, and at once
#     the controller pod: its PEs, pods, consistent regions, operator,
#     deployment and service go, and a controller (the new one, unless the
#     previous one did before it stopped) deletes the job's checkpoints: its
#     cleanup Job completes, its directory (<domain>/<instance>/<job ID>) is
#     gone from the claim, its record is deleted, and a CheckpointsDeleted
#     event says so.
#
# After every reset the sinks must have printed every sequence number from 0
# to the last with no gap, each tuple consistent with the state of the region
# (count = seq + 1, and sum = seq * (seq + 1) / 2 in the periodic region): at
# least once delivery, and exactly once state. A reset that replays tuples
# makes the sink print them again; each replay must start after 0 (from a
# checkpoint, not from the start) and at most one past the highest number
# printed before (no gap). The start of the job must reset no region: a drain
# that the operator-driven region's Beacon asks for before the consistent
# region operator sees the region healthy is held, not answered with a reset.
# Only a failure before a region's first checkpoint (a PE of the region
# launched again, or the operator restarted, its container or its pod, by the
# time the region checkpointed in step 1) resets it to its initial state: then, and only
# before any replay from a checkpoint, its sink may replay from 0 (the summary
# says so). The summary of the steps is in
# $ARTIFACTS/consistent-summary.txt, the sinks' output in
# $ARTIFACTS/sink-*.txt, the logs of the consistent region operator and of
# the controllers in $ARTIFACTS/*.log, those of every PE pod, failed ones
# included, in $ARTIFACTS/pe-logs. The logs must not mention
# NullPointerException or IllegalStateException, and neither API may have
# refused a request of a PE.
#
# Usage: tests/e2e/consistent.sh
#
# Needs what kind.sh needs, and a default StorageClass in the cluster (kind
# has one): the checkpoints and the bundle repository
# (repository.persistence.enabled=true) are on persistent volumes.
#
# Environment: as kind.sh (RUNTIME_IMAGE, SAB (the bundle of
# tests/e2e/consistent), CLUSTER (default osstreams-e2e-consistent),
# KIND_NODE_IMAGE, NAMESPACE, POD_SECURITY, ARTIFACTS (default
# build/e2e/consistent), KEEP, TIMEOUT), and
#   MIN_TUPLES  tuples each sink must print after each step (default 100)
#   BACKOFF_WINDOW  seconds step 6 counts the launches of the PE that cannot
#               start (default 60)
#

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)

export APP_DIR=$ROOT/tests/e2e/consistent
export MAIN_COMPOSITE=e2e.consistent::Main
export APP_OUT=$ROOT/build/e2e/consistent-app
export JOB=cr
export JOB_MANIFEST=$ROOT/tests/e2e/manifests/consistent-job.yaml
export SAB_NAME=e2e.consistent.Main.sab
export SINK_PATTERN='^CRD? received seq=[0-9]+ '
export CLUSTER=${CLUSTER:-osstreams-e2e-consistent}
export ARTIFACTS=${ARTIFACTS:-$ROOT/build/e2e/consistent}
export MIN_TUPLES=${MIN_TUPLES:-100}
BACKOFF_WINDOW=${BACKOFF_WINDOW:-60}
# The bundle repository runs in the controller pod: it keeps the bundle on a
# persistent volume across the restart of the controller, which the PEs
# launched after it fetch.
export CHART_SET="${CHART_SET:+$CHART_SET }repository.persistence.enabled=true"

# shellcheck source=tests/e2e/kind.sh
source "$ROOT/tests/e2e/kind.sh"

# The test's standard error, for the failures of wait_for's conditions.
exec {TEST_STDERR}>&2

PVC=cr-checkpoints
PES=6
CRO=$JOB-consistent-region-operator
CR_API=streams-$JOB-consistentregion-api
JOB_SELECTOR="streams.ibm.com/job=$JOB"
CRO_SELECTOR="app=streams,svc=consistent-region-operator,$JOB_SELECTOR"
CONTROLLER_SELECTOR="app.kubernetes.io/instance=$RELEASE,app.kubernetes.io/component=controller"
# The record of the job's checkpoints and the Job that deletes them.
CLEANUP_SELECTOR="app=streams,svc=checkpoint-cleanup"
JOB_UID=
SUMMARY=$ARTIFACTS/consistent-summary.txt
# A PE ID that the job does not have: the requests of the API checks use it.
NO_PE=999999
CONTROLLERS=0
# The ConsistentRegion resources of the periodic and operator-driven regions.
REGION_P=
REGION_D=
# The sinks whose region had a failure before its first checkpoint (see
# initial_reset_allowed): blank-separated, with a blank on each side.
INITIAL_RESETS=" "

# The ID of the PE that runs operator $1.
# shellcheck disable=SC2016
pe_of() {
  kn get streamspes -l "$JOB_SELECTOR" \
    -o go-template='{{range .items}}{{$id := .spec.id}}{{range .spec.operators}}{{if eq . "'"$1"'"}}{{$id}}{{"\n"}}{{end}}{{end}}{{end}}' \
    | head -n 1
}

# The running pod of PE $1 that is not being deleted.
pe_pod() {
  kn get pods -l "$PE_SELECTOR,streams.ibm.com/pe=$1" --field-selector=status.phase=Running \
    -o go-template='{{range .items}}{{if not .metadata.deletionTimestamp}}{{.metadata.name}}{{"\n"}}{{end}}{{end}}' \
    | head -n 1
}

launch_count() {
  kn get streamspe "$JOB-$1" -o jsonpath='{.spec.launchCount}'
}

# PE $1 has launch count $2 and a running pod of that launch.
pe_launched() {
  local pod
  [ "$(launch_count "$1")" = "$2" ] || return 1
  pod=$(pe_pod "$1")
  [ -n "$pod" ] && [ "$(kn get pod "$pod" -o jsonpath='{.metadata.labels.streams\.ibm\.com/launch-count}')" = "$2" ]
}

# The ConsistentRegion of the job whose trigger is $1 ("periodic" or
# "operator driven").
region_with_trigger() {
  kn get streamscrs -l "$JOB_SELECTOR" \
    -o go-template='{{range .items}}{{if eq .spec.trigger "'"$1"'"}}{{.metadata.name}}{{"\n"}}{{end}}{{end}}' \
    | head -n 1
}

regions_exist() {
  [ "$(kn get streamscrs -l "$JOB_SELECTOR" -o name | wc -l)" -eq 2 ]
}

# Field $2 of the spec of the ConsistentRegion $1.
cr_field() {
  kn get streamscr "$1" -o jsonpath="{.spec.$2}"
}

region_state() {
  cr_field "$1" state
}

# Region $1 is PROCESSING, with a completed checkpoint whose sequence ID is
# at least $2.
region_checkpointed() {
  [ "$(region_state "$1")" = PROCESSING ] && [ "$(cr_field "$1" lastCompletedSeqID)" -ge "$2" ]
}

# Region $1 completed a reset after the time $2 (spec.lastResetTime, ms) and
# is PROCESSING.
region_reset_after() {
  [ "$(cr_field "$1" lastResetTime)" -gt "$2" ] && [ "$(region_state "$1")" = PROCESSING ]
}

# Both regions are PROCESSING and checkpointed past their current sequence IDs.
wait_for_checkpoints() {
  local region seq
  for region in "$REGION_P" "$REGION_D"; do
    seq=$(cr_field "$region" lastCompletedSeqID)
    wait_for "region $region to complete a checkpoint after sequence ID $seq" "$TIMEOUT" \
      region_checkpointed "$region" $((seq + 1))
  done
}

regions_line() {
  local region
  for region in "$REGION_P" "$REGION_D"; do
    printf '%s %s %s lastCompletedSeqID=%s lastResetTime=%s; ' "$region" "$(cr_field "$region" trigger)" \
      "$(region_state "$region")" "$(cr_field "$region" lastCompletedSeqID)" "$(cr_field "$region" lastResetTime)"
  done
}

# The records that a sink printed, from the log of its PE on the standard
# input: "CR received seq=<n> sum=<sum> count=<count>" or "CRD received
# seq=<n> count=<count>". The sink and the PE's trace share the PE's output,
# each line written in two parts (its text, then its newline), so the text of
# a record may come after the text of a trace line, or before one, ahead of
# either newline (two runs on kind saw "...pendCkpt=0CR received seq=1719 ..."
# and "...count=272216 Dec 2026 07:00:31.076+0000 [51] INFO ..."): the log is
# cut before every record and every trace line ("<day> <Mon> <year>
# <time>+0000 ["), and a record taken at the start of a piece. Fails if there
# is none.
sink_records() {
  sed -E -e 's/CRD? received seq=/\n&/g' \
    -e 's/[0-9]{2} [A-Z][a-z]{2} [0-9]{4} [0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]+\+[0-9]{4} \[/\n&/g' \
    | grep -oE '^CRD? received seq=[0-9]+( sum=[0-9]+)? count=[0-9]+'
}

# The output of sink $1 ("Sink" or "DrivenSink"): its PE pod is never deleted.
sink_output() {
  local pod
  pod=$(pe_pod "$(pe_of "$1")")
  [ -n "$pod" ] || return 1
  kn logs "$pod" -c pe --tail=-1 2> /dev/null | sink_records
}

# Check the output of sink $1 and print "<lines> <highest seq> <replays>
# <duplicates> <replay starts>": every line consistent with the region's
# state (count = seq + 1; sum = seq * (seq + 1) / 2 where there is a sum),
# the first number 0, no gap (every number at most one past the highest
# before it), and every replay (a number that is not one past the previous)
# after 0, from a checkpoint; from 0 only if the sink is in INITIAL_RESETS,
# and then only before the first replay from a checkpoint. Fails on the first
# violation.
sink_check() {
  local out result initial=0
  out=$(sink_output "$1") || {
    echo "no output from $1" >&2
    return 1
  }
  [[ "$INITIAL_RESETS" == *" $1 "* ]] && initial=1
  result=$(awk -v initial="$initial" '
    {
      split("", v)
      for (i = 3; i <= NF; i++) { split($i, kv, "="); v[kv[1]] = kv[2] }
      seq = v["seq"] + 0; count = v["count"] + 0
      if (count != seq + 1) { printf "line %d: count %s for seq %s: %s\n", NR, count, seq, $0; bad = 1; exit }
      if (("sum" in v) && v["sum"] + 0 != seq * (seq + 1) / 2) {
        printf "line %d: sum %s for seq %s: %s\n", NR, v["sum"], seq, $0; bad = 1; exit
      }
      if (NR == 1) {
        if (seq != 0) { printf "line 1: the first tuple is seq %s, not 0\n", seq; bad = 1; exit }
        max = seq; prev = seq; next
      }
      if (seq > max + 1) { printf "line %d: gap: seq %s after %s\n", NR, seq, max; bad = 1; exit }
      if (seq != prev + 1) {
        # From 0: a reset to the initial state, which only a failure before
        # the first checkpoint allows, before any replay from a checkpoint.
        if (seq == 0 && !(initial && fromckpt == 0)) {
          printf "line %d: replay from 0, not from a checkpoint\n", NR; bad = 1; exit
        }
        if (seq > 0) fromckpt++
        replays++; starts = starts sep seq; sep = ","
      }
      if (seq <= max) dups++
      if (seq > max) max = seq
      prev = seq
    }
    END {
      if (bad) exit 1
      if (NR == 0) { print "no tuples"; exit 1 }
      printf "%d %d %d %d %s\n", NR, max, replays + 0, dups + 0, (starts == "" ? "-" : starts)
    }' <<< "$out") || {
    echo "sink $1: $result" >&2
    return 1
  }
  echo "$result"
}

# The highest sequence number sink $1 printed (-1: none).
sink_max() {
  local stats
  stats=$(sink_check "$1" 2> /dev/null) || {
    echo -1
    return
  }
  awk '{ print $2 }' <<< "$stats"
}

# Sink $1 printed a sequence number above $2. Output that breaks sink_check's
# rules fails the test at once, with the reason (wait_for discards the
# standard error of its condition: the reason goes to the test's).
sink_beyond() {
  local stats
  if ! stats=$(sink_check "$1" 2>&1); then
    case $stats in
      "no output from "* | *": no tuples") return 1 ;;
    esac
    sink_output "$1" > "$ARTIFACTS/sink-$1.txt" 2>&1 || true
    fail "$stats (see $ARTIFACTS/sink-$1.txt)" 2>&"$TEST_STDERR"
  fi
  [ "$(awk '{ print $2 }' <<< "$stats")" -gt "$2" ]
}

# Save the output of sink $1 and check it (sink_check): SINK_RESULT says
# what it found.
check_sink() {
  local sink=$1 stats lines max replays dups starts
  sink_output "$sink" > "$ARTIFACTS/sink-$sink.txt" 2>&1 || true
  stats=$(sink_check "$sink") || fail "the output of $sink is not consistent (see $ARTIFACTS/sink-$sink.txt)"
  read -r lines max replays dups starts <<< "$stats"
  SINK_RESULT="$sink: $lines tuples, seq 0..$max without a gap, every tuple consistent, $replays replays (from seq $starts), $dups tuples printed again"
}

# Append a line to the summary, and print it.
report() {
  echo "$*" | tee -a "$SUMMARY"
}

job_submitted() {
  [ "$(kn get streamsjob "$JOB" -o jsonpath='{.spec.status}')" = Submitted ]
}

cro_available() {
  [ "$(kn get deployment "$CRO" -o jsonpath='{.status.availableReplicas}')" = 1 ]
}

cro_pod() {
  kn get pods -l "$CRO_SELECTOR" \
    -o go-template='{{range .items}}{{if not .metadata.deletionTimestamp}}{{.metadata.name}}{{"\n"}}{{end}}{{end}}' \
    | head -n 1
}

cro_restarts() {
  kn get pod "$(cro_pod)" -o jsonpath='{.status.containerStatuses[0].restartCount}'
}

cro_restarted() {
  [ "$(cro_restarts)" -gt "$1" ] \
    && [ "$(kn get pod "$(cro_pod)" -o jsonpath='{.status.containerStatuses[0].ready}')" = true ]
}

# Save the log of the consistent region operator (its previous container's
# first, if it restarted) as cro.log.
save_cro_log() {
  local pod
  pod=$(cro_pod)
  [ -n "$pod" ] || return 0
  {
    kn logs "$pod" --previous 2> /dev/null || true
    kn logs "$pod" 2>&1 || true
  } > "$ARTIFACTS/cro.log"
}

controller_pod() {
  kn get pods -l "$CONTROLLER_SELECTOR" \
    -o go-template='{{range .items}}{{if not .metadata.deletionTimestamp}}{{.metadata.name}}{{"\n"}}{{end}}{{end}}' \
    | head -n 1
}

controller_replaced() {
  local pod
  pod=$(controller_pod)
  [ -n "$pod" ] && [ "$pod" != "$1" ] \
    && [ "$(kn get pod "$pod" -o jsonpath='{.status.containerStatuses[?(@.name=="controller")].ready}')" = true ]
}

controller_logged() {
  local logs
  logs=$(kn logs "$(controller_pod)" -c controller 2> /dev/null) || true
  grep -qE "$1" <<< "$logs"
}

save_controller_log() {
  CONTROLLERS=$((CONTROLLERS + 1))
  kn logs "$(controller_pod)" -c controller > "$ARTIFACTS/controller-$CONTROLLERS.log" 2>&1 || true
}

# Requests to the consistent region operator's REST API from a pod of the
# namespace (kind.sh's client_pod, with TLS as the PEs make them: the CA of
# the release, the name $CR_API.<namespace>.svc that the certificate's
# wildcard covers). $1 is the script of the requests (req LABEL METHOD PATH
# AUTH [BODY], which prints "LABEL: <status> <challenge>| <body>"). Prints
# their results.
operator_api() {
  client_pod e2e-cr-api "$1" "HOST=$CR_API.$NAMESPACE.svc" "NS=$NAMESPACE" "CR_API=$CR_API"
}

# Follow the log of every PE pod that starts, into $ARTIFACTS/pe-logs: the
# pods of failed PEs are deleted, and their logs with them.
follow_pe_logs() {
  local dir=$ARTIFACTS/pe-logs pod
  mkdir -p "$dir"
  while true; do
    for pod in $(kn get pods -l "$PE_SELECTOR" \
      -o jsonpath='{range .items[?(@.status.phase!="Pending")]}{.metadata.name}{" "}{end}' 2> /dev/null); do
      if [ ! -e "$dir/$pod.log" ]; then
        kn logs -f "$pod" -c pe > "$dir/$pod.log" 2>&1 &
      fi
    done
    sleep 2
  done
}

start_log_collector() {
  follow_pe_logs &
  LOG_COLLECTOR=$!
}

stop_log_collector() {
  if [ -n "${LOG_COLLECTOR:-}" ]; then
    pkill -P "$LOG_COLLECTOR" 2> /dev/null || true
    kill "$LOG_COLLECTOR" 2> /dev/null || true
    LOG_COLLECTOR=
  fi
}

# The requests of the PEs that an API refused: the paths with /pe/<id>, but
# the API checks' own (PE $NO_PE, and kind.sh's for the job e2e-intruder,
# which tls.sh runs).
refused_pe_requests() {
  grep -E "Refused [A-Z]+ /api/[^ ]*/pe/[0-9]+" | grep -v -e "/pe/$NO_PE" -e "/job/e2e-intruder/" || true
}

# Whether the consistent region operator restarted since the job started:
# its container restarted in place, or its pod was replaced (an operator that
# finds that the job's operator started before, spec.hasStarted of the
# ConsistentRegionOperator, logs "consistent region restarted"; the first one
# logs "consistent region fresh start"). Prints how.
operator_restarted() {
  local pod restarts
  pod=$(cro_pod)
  [ -n "$pod" ] || return 0
  restarts=$(cro_restarts)
  if [ "${restarts:-0}" -gt 0 ]; then
    echo "the operator's container restarted $restarts times"
  elif grep -q "consistent region restarted" < <(kn logs "$pod" 2> /dev/null); then
    echo "the operator's pod was replaced"
  fi
}

# The failure that region $1 had, if any: a PE of the region launched more
# than once, or the operator restarted. Prints it.
region_failure() {
  local pe count
  for pe in $(cr_field "$1" 'pesInRegion[*]'); do
    count=$(launch_count "$pe")
    if [ "$count" -gt 1 ]; then
      echo "PE $pe launched $count times"
      return
    fi
  done
  operator_restarted
}

# Region $1, whose sink is $2, has just checkpointed for the first time: if it
# had a failure by then, it may have reset to its initial state before, and
# its sink replayed from 0 (sink_check accepts it). Otherwise no reset at 0 is
# allowed: the start of a job must not reset a region.
initial_reset_allowed() {
  local cause
  cause=$(region_failure "$1")
  if [ -n "$cause" ]; then
    INITIAL_RESETS+="$2 "
    report "1. region $1 had a failure before its first checkpoint ($cause): $2 may replay from 0"
  fi
}

# The PE of Numbers has two output ports (Plain runs in it): to Summed,
# inside the periodic region, and to PlainSink, in no region. Each port's
# sender says at its start what it does after a reconnection
# (PETransportOPortCollection::open, from PEImpl::configureAutoRetryAfterReconnect):
# the first drops what it sends until a ResetMarker passes, the second sends
# again. Every port had port 0's before.
check_port_retry() {
  local id pod logs summed plain
  id=$(pe_of Numbers)
  pod=$(pe_pod "$id")
  summed=$(pe_of Summed)
  plain=$(pe_of PlainSink)
  logs=$(kn logs "$pod" -c pe --tail=-1 2> /dev/null) || true
  grep -qE "PE output port [0-9]+ to '$summed\.[0-9]+@[0-9]+': drops until a reset after a reconnection" <<< "$logs" \
    || fail "the port of PE $id inside the periodic region (to PE $summed) does not drop until a reset after a reconnection"
  grep -qE "PE output port [0-9]+ to '$plain\.[0-9]+@[0-9]+': sends again after a reconnection" <<< "$logs" \
    || fail "the port of PE $id in no region (to PE $plain) does not send again after a reconnection"
}

# The tuples that the running pod of PlainSink printed.
plain_tuples() {
  local pod
  pod=$(pe_pod "$(pe_of PlainSink)")
  [ -n "$pod" ] || {
    echo 0
    return
  }
  { kn logs "$pod" -c pe --tail=-1 2> /dev/null || true; } | { grep -c "PLAIN received seq=" || true; }
}

# PE $1 (PlainSink) runs launch $2 and printed MIN_TUPLES tuples.
plain_sink_prints() {
  pe_launched "$1" "$2" && [ "$(plain_tuples)" -ge "$MIN_TUPLES" ]
}

# 1. The port of the two-port PE that leaves the regions sends again once its
# connection comes back: PlainSink's pod is deleted, its PE launched again,
# and it prints tuples again (with every port on port 0's behaviour, that
# port dropped everything after the reconnection, for good: no ResetMarker
# passes it).
check_port_after_reconnect() {
  local id pod launches
  id=$(pe_of PlainSink)
  pod=$(pe_pod "$id")
  launches=$(launch_count "$id")
  log "1. Deleting the pod $pod of PE $id (PlainSink, in no region): the port of PE $(pe_of Numbers) to it must send again"
  kn delete pod "$pod" --wait=false
  wait_for "PE $id to run again and print $MIN_TUPLES tuples" "$TIMEOUT" plain_sink_prints "$id" $((launches + 1))
  wait_for_checkpoints
  report "1. the ports of PE $(pe_of Numbers) (Numbers, Plain) after a reconnection: to Summed (periodic region) drops until a reset, to PlainSink (no region) sends again; PlainSink's PE launched again (launch $((launches + 1))) printed $(plain_tuples) tuples; $(regions_line)"
}

# 1. Submit the job; wait for both regions to checkpoint.
run_job() {
  local files
  log "Creating the persistent volume claim $PVC for the checkpoints"
  kn apply -f - << YAML
apiVersion: v1
kind: PersistentVolumeClaim
metadata:
  name: $PVC
spec:
  accessModes: ["ReadWriteOnce"]
  resources:
    requests:
      storage: 1Gi
YAML

  log "1. Submitting job $JOB"
  kn apply -f "$JOB_MANIFEST"
  wait_for "job $JOB to be submitted" "$TIMEOUT" job_submitted
  wait_for "$PES running PE pods" "$TIMEOUT" pes_running "$PES"
  wait_for "the consistent regions of job $JOB" "$TIMEOUT" regions_exist
  wait_for "the consistent region operator $CRO to be available" "$TIMEOUT" cro_available
  kn get streamsjobs,streamspes,streamscrs,streamscros,deployments,services,pvc -o wide
  kn get streamspes -l "$JOB_SELECTOR" \
    -o custom-columns=NAME:.metadata.name,OPERATORS:.spec.operators,REGIONS:.spec.regions
  REGION_P=$(region_with_trigger periodic)
  REGION_D=$(region_with_trigger "operator driven")
  if [ -z "$REGION_P" ] || [ -z "$REGION_D" ]; then
    kn get streamscrs -o yaml
    fail "the regions of job $JOB are not one periodic and one operator-driven"
  fi
  echo "periodic region: $REGION_P, operator-driven region: $REGION_D"

  log "Waiting for both regions to checkpoint"
  wait_for "region $REGION_P to checkpoint" "$TIMEOUT" region_checkpointed "$REGION_P" 1
  initial_reset_allowed "$REGION_P" Sink
  wait_for "region $REGION_D to checkpoint" "$TIMEOUT" region_checkpointed "$REGION_D" 1
  initial_reset_allowed "$REGION_D" DrivenSink
  wait_for "the sink of $REGION_P to print $MIN_TUPLES tuples" "$TIMEOUT" sink_beyond Sink "$MIN_TUPLES"
  wait_for "the sink of $REGION_D to print $MIN_TUPLES tuples" "$TIMEOUT" sink_beyond DrivenSink "$MIN_TUPLES"
  files=$(kn exec "$(pe_pod "$(pe_of Summed)")" -c pe -- find /checkpoint -type f | wc -l)
  [ "$files" -gt 0 ] || fail "no checkpoint file on the volume $PVC"
  wait_for "every PE to report full connectivity" "$TIMEOUT" pes_fully_connected
  check_port_retry
  report "1. job $JOB runs: $PES PE pods, operator $CRO available, $files checkpoint files on $PVC; $(regions_line)"
  check_sink Sink
  report "1. $SINK_RESULT"
  check_sink DrivenSink
  report "1. $SINK_RESULT"
}

# 2. The operator's API wants the token.
check_operator_api() {
  local index pe out line
  index=$(cr_field "$REGION_P" regionIndex)
  pe=$(pe_of Summed)
  log "2. The consistent region operator's REST API without and with the token"
  out=$(operator_api "
req none GET /api/consistentregion/region/$index/state ''
req unknown-path GET /api/no/such/path ''
req notifications GET /api/consistentregion/pe/$NO_PE ''
req checkpoint PUT /api/consistentregion/region/$index/pe/$NO_PE/checkpoint '' 1
req kill PUT /api/consistentregion/internal/kill ''
req wrong GET /api/consistentregion/region/$index/state 'Bearer wrong-token'
req basic GET /api/consistentregion/region/$index/state 'Basic dXNlcjpwYXNzd29yZA=='
req state GET /api/consistentregion/region/$index/state \"Bearer \$TOKEN\"
req trigger GET /api/consistentregion/region/$index/trigger \"Bearer \$TOKEN\"
req pe GET /api/consistentregion/pe/$pe \"Bearer \$TOKEN\"
if [ -n \"\${CA:-}\" ]; then
  PLAIN=1 req plain GET /api/consistentregion/region/$index/state 'Bearer wrong-token'
  CA=/tmp/other-ca.crt req wrong-ca GET /api/consistentregion/region/$index/state 'Bearer wrong-token'
  NAME=\$CR_API.\$NS req no-svc GET /api/consistentregion/region/$index/state 'Bearer wrong-token'
fi
")
  echo "$out"
  if [ -n "$(tls_secret)" ]; then
    grep -qE '^plain:  \| *$' <<< "$out" || fail "the consistent region operator's API answered plain HTTP"
    for line in wrong-ca no-svc; do
      grep -qE "^$line: tls-refused .*(verify|error)" <<< "$out" \
        || fail "a client accepted the consistent region operator's certificate ($line)"
    done
  fi
  for line in none unknown-path notifications checkpoint kill basic; do
    grep -qE "^$line: 401 Bearer realm=\"streams\" *\|" <<< "$out" \
      || fail "the consistent region operator's API did not refuse a request without the token ($line)"
  done
  grep -qE '^wrong: 401 Bearer realm="streams", error="invalid_token"' <<< "$out" \
    || fail "the consistent region operator's API did not refuse a wrong token"
  # The periodic region drains for every checkpoint: a healthy region answers either state.
  grep -qE '^state: 200 .*"(PROCESSING|DRAINING)"' <<< "$out" \
    || fail "the consistent region operator's API did not answer the state of region $index with the token"
  grep -qE '^trigger: 200 .*periodic' <<< "$out" \
    || fail "the consistent region operator's API did not answer the trigger of region $index"
  grep -qE '^pe: (200|404) ' <<< "$out" || fail "the consistent region operator's API refused the notifications of PE $pe"
  # The job's own token, from a PE container, as the PEs send it: what the
  # PEs do, not the kill.
  out=$(pe_requests "$(pe_pod "$pe")" "
A='Bearer '\$STREAMS_API_TOKEN
req job-state GET /api/consistentregion/region/$index/state \"\$A\"
req job-pe GET /api/consistentregion/pe/$pe \"\$A\"
TYPE=text/plain req job-kill PUT /api/consistentregion/internal/kill \"\$A\"
" "HOST=$CR_API.$NAMESPACE.svc")
  echo "$out"
  grep -qE '^job-state: 200 .*"(PROCESSING|DRAINING)"' <<< "$out" \
    || fail "the consistent region operator's API did not answer the state of region $index to the job's token"
  grep -qE '^job-pe: (200|404) ' <<< "$out" \
    || fail "the consistent region operator's API refused the notifications of PE $pe to the job's token"
  grep -qE '^job-kill: 403 ' <<< "$out" \
    || fail "the consistent region operator's API did not refuse the kill to the job's token (403)"
  if [ -n "$(tls_secret)" ]; then
    CA_NOTE="; HTTPS only: plain HTTP got no answer, another CA and the name $CR_API.$NAMESPACE (not .svc) were refused"
  fi
  [ "$(cro_restarts)" = 0 ] || fail "the consistent region operator restarted"
  wait_for_checkpoints
  report "2. operator API: 401 without the token, with a wrong one and with Basic (a kill and a checkpoint report included: the operator kept running and checkpointing); with the instance's token: state PROCESSING, trigger periodic; with the job's token from a PE container: the state and the PE's notifications, the kill refused (403)${CA_NOTE:-}"
}

# Delete the pod of the PE that runs operator $1, of region $2 whose sink is
# $3, and check that the region resets, its source replays and it
# checkpoints again: KILL_RESULT says what happened.
kill_pe() {
  local op=$1 region=$2 sink=$3 id pod launches reset_time max seq
  id=$(pe_of "$op")
  pod=$(pe_pod "$id")
  launches=$(launch_count "$id")
  reset_time=$(cr_field "$region" lastResetTime)
  max=$(sink_max "$sink")
  log "Deleting the pod $pod of PE $id ($op, region $region, launch $launches); $sink printed up to seq $max"
  kn delete pod "$pod" --wait=false
  wait_for "PE $id to be launched again" "$TIMEOUT" pe_launched "$id" $((launches + 1))
  wait_for "region $region to reset" "$TIMEOUT" region_reset_after "$region" "$reset_time"
  wait_for "the sink $sink to print $MIN_TUPLES tuples past seq $max" "$TIMEOUT" \
    sink_beyond "$sink" $((max + MIN_TUPLES))
  seq=$(cr_field "$region" lastCompletedSeqID)
  wait_for "region $region to checkpoint after the reset" "$TIMEOUT" region_checkpointed "$region" $((seq + 1))
  wait_for "every PE to report full connectivity" "$TIMEOUT" pes_fully_connected
  check_sink "$sink"
  KILL_RESULT="PE $id ($op) launched again (launch $((launches + 1))), region $region reset and checkpointed (lastCompletedSeqID $seq -> $(cr_field "$region" lastCompletedSeqID)); $SINK_RESULT"
}

# 3. A PE of the periodic region fails.
kill_source() {
  log "3. Deleting the pod of the periodic region's source"
  kill_pe Numbers "$REGION_P" Sink
  report "3. $KILL_RESULT"
}

pe_launch_counts() {
  kn get streamspes -l "$JOB_SELECTOR" \
    -o go-template='{{range .items}}{{.spec.id}} {{.spec.launchCount}}{{"\n"}}{{end}}' | sort -n
}

# 4. The controller restarts while the job runs; then PEs fail.
restart_controller() {
  local pod before after
  pod=$(controller_pod)
  before=$(pe_launch_counts)
  save_controller_log
  log "4. Deleting the controller pod $pod while job $JOB runs"
  kn delete pod "$pod" --wait=false
  wait_for "a new controller pod" "$TIMEOUT" controller_replaced "$pod"
  wait_for "the new controller to resume job $JOB" "$TIMEOUT" controller_logged "Job $JOB runs, generation 0"
  sleep 10
  after=$(pe_launch_counts)
  [ "$before" = "$after" ] || fail "the PEs were launched again across the restart: before
$before
after
$after"
  wait_for_checkpoints
  report "4. controller restarted: job resumed, no PE launched again, both regions checkpoint; $(regions_line)"
  log "4. Deleting the pod of the stateful operator of the periodic region"
  kill_pe Summed "$REGION_P" Sink
  report "4. $KILL_RESULT"
  log "4. Deleting the pod of the operator-driven region's source"
  kill_pe Driven "$REGION_D" DrivenSink
  report "4. $KILL_RESULT"
}

# 5. The consistent region operator exits (PUT /internal/kill, with the
# token): its container restarts and resets every region.
kill_operator() {
  local restarts reset_p reset_d max_p max_d
  restarts=$(cro_restarts)
  reset_p=$(cr_field "$REGION_P" lastResetTime)
  reset_d=$(cr_field "$REGION_D" lastResetTime)
  max_p=$(sink_max Sink)
  max_d=$(sink_max DrivenSink)
  log "5. Killing the consistent region operator through its API"
  operator_api "req kill PUT /api/consistentregion/internal/kill \"Bearer \$TOKEN\""
  wait_for "the consistent region operator to restart" "$TIMEOUT" cro_restarted "$restarts"
  wait_for "region $REGION_P to reset" "$TIMEOUT" region_reset_after "$REGION_P" "$reset_p"
  wait_for "region $REGION_D to reset" "$TIMEOUT" region_reset_after "$REGION_D" "$reset_d"
  wait_for_checkpoints
  wait_for "the sink Sink to print $MIN_TUPLES tuples past seq $max_p" "$TIMEOUT" \
    sink_beyond Sink $((max_p + MIN_TUPLES))
  wait_for "the sink DrivenSink to print $MIN_TUPLES tuples past seq $max_d" "$TIMEOUT" \
    sink_beyond DrivenSink $((max_d + MIN_TUPLES))
  report "5. consistent region operator killed through its API: restarted, both regions reset and checkpoint; $(regions_line)"
  check_sink Sink
  report "5. $SINK_RESULT"
  check_sink DrivenSink
  report "5. $SINK_RESULT"
}

pe_field() {
  kn get streamspe "$JOB-$1" -o jsonpath="{.spec.$2}"
}

# PE $1 runs its current launch and is connected: it started.
pe_started() {
  [ "$(pe_field "$1" connectivity)" = Full ] && pe_launched "$1" "$(launch_count "$1")"
}

backoff_events() {
  kn get events --field-selector "involvedObject.name=$JOB-$1,reason=BackOff" -o name | wc -l
}

# 6. A PE that cannot start is launched again with a backoff.
backoff_pe() {
  local op=Driven region=$REGION_D sink=DrivenSink id pod launches reset_time max start now
  local count last relaunch="" waiting="" times=() gaps=() n i events failures seq
  id=$(pe_of "$op")
  pod=$(pe_pod "$id")
  launches=$(launch_count "$id")
  reset_time=$(cr_field "$region" lastResetTime)
  max=$(sink_max "$sink")
  log "6. Removing $SAB_NAME from the bundle repository, then deleting the pod $pod of PE $id ($op, region $region, launch $launches)"
  [ "$(repository_cli HDEL apps "$SAB_NAME")" = 1 ] \
    || fail "the repository did not hold $SAB_NAME"
  start=$SECONDS
  kn delete pod "$pod" --wait=false
  # The launches of the PE (seconds after the deletion), for BACKOFF_WINDOW
  # seconds.
  last=$launches
  while [ $((SECONDS - start)) -lt "$BACKOFF_WINDOW" ]; do
    count=$(launch_count "$id")
    now=$((SECONDS - start))
    while [ "$last" -lt "$count" ]; do
      last=$((last + 1))
      times+=("$now")
      echo "launch $last of PE $id at ${now}s"
    done
    relaunch=$(pe_field "$id" relaunchTime)
    if [ -n "$relaunch" ] && [ -z "$waiting" ]; then
      waiting=$(kn get streamspe "$JOB-$id")
      echo "$waiting"
    fi
    sleep 1
  done
  n=${#times[@]}
  for ((i = 1; i < n; i++)); do
    gaps+=($((times[i] - times[i - 1])))
  done
  failures=$(pe_field "$id" consecutiveFailures)
  events=$(backoff_events "$id")
  kn get streamspe "$JOB-$id" | tee "$ARTIFACTS/backoff-pe.txt"
  kn get events --field-selector "involvedObject.name=$JOB-$id" >> "$ARTIFACTS/backoff-pe.txt" 2>&1 || true
  echo "launches at ${times[*]} s, gaps ${gaps[*]} s, $failures failures in a row, $events BackOff events"
  [ "$n" -ge 3 ] || fail "PE $id was launched $n times in ${BACKOFF_WINDOW}s: it did not fail as it should (see $ARTIFACTS/pe-logs)"
  [ "$n" -le 5 ] || fail "PE $id was launched $n times in ${BACKOFF_WINDOW}s (at ${times[*]} s): no backoff"
  # The gaps after the second failure grow: 10 s and 20 s, plus the time a
  # launch takes to fail; the first ones are the launch after the deletion
  # and after the first failure, at once.
  [ "${gaps[1]}" -ge 9 ] || fail "PE $id was launched again ${gaps[1]}s after its second failure (gaps ${gaps[*]} s)"
  if [ "$n" -ge 4 ]; then
    [ "${gaps[2]}" -ge 18 ] && [ "${gaps[2]}" -gt "${gaps[1]}" ] \
      || fail "PE $id: the wait after its third failure is not longer (gaps ${gaps[*]} s)"
  fi
  [ -n "$waiting" ] || fail "PE $id never showed when it is launched again (spec.relaunchTime)"
  [ "$failures" -ge 2 ] || fail "PE $id has $failures failures in a row"
  [ "$events" -ge 2 ] || fail "PE $id has $events BackOff events"
  [ "$(region_state "$region")" != MAXIMUM_RESET_ATTEMPTS_REACHED ] || fail "region $region gave up"
  report "6. PE $id ($op) without its bundle: $n launches in ${BACKOFF_WINDOW}s (at ${times[*]} s after its pod was deleted, gaps ${gaps[*]} s), $failures failures in a row, $events BackOff events, region $region $(region_state "$region")"
  report "6. $(grep -v '^NAME' <<< "$waiting")"
  upload_bundle
  wait_for "PE $id to start again" "$TIMEOUT" pe_started "$id"
  wait_for "region $region to reset" "$TIMEOUT" region_reset_after "$region" "$reset_time"
  wait_for "the sink $sink to print $MIN_TUPLES tuples past seq $max" "$TIMEOUT" \
    sink_beyond "$sink" $((max + MIN_TUPLES))
  seq=$(cr_field "$region" lastCompletedSeqID)
  wait_for "region $region to checkpoint after the reset" "$TIMEOUT" region_checkpointed "$region" $((seq + 1))
  wait_for "every PE to report full connectivity" "$TIMEOUT" pes_fully_connected
  [ -z "$(pe_field "$id" relaunchTime)" ] || fail "PE $id still waits to be launched again"
  kn get streamspes -l "$JOB_SELECTOR" | tee -a "$ARTIFACTS/backoff-pe.txt"
  check_sink "$sink"
  report "6. bundle back: PE $id runs again (launch $(launch_count "$id"), $(($(launch_count "$id") - launches)) launches since its pod was deleted), region $region reset and checkpointed; $SINK_RESULT"
}

# The record (config map) or the cleanup Job ($1: configmaps, jobs) of the
# checkpoints of the job.
cleanup_of() {
  kn get "$1" -l "$CLEANUP_SELECTOR,streams.ibm.com/job-uid=$JOB_UID" -o name
}

cleanup_completed() {
  [ "$(kn get jobs -l "$CLEANUP_SELECTOR,streams.ibm.com/job-uid=$JOB_UID" \
    -o jsonpath='{.items[0].status.conditions[?(@.type=="Complete")].status}')" = True ]
}

no_record() {
  [ -z "$(cleanup_of configmaps)" ]
}

checkpoints_deleted_event() {
  [ -n "$(kn get events --field-selector "involvedObject.name=$JOB,reason=CheckpointsDeleted" -o name)" ]
}

job_gone() {
  ! kn get streamsjob "$JOB" > /dev/null 2>&1
}

# The entries of /checkpoint/<domain>/<instance> on the claim, from a pod that
# mounts it as the PEs do.
claim_entries() {
  local pod=e2e-claim-ls
  kn delete pod "$pod" --ignore-not-found --wait=true > /dev/null
  kn apply -f - > /dev/null << YAML
apiVersion: v1
kind: Pod
metadata:
  name: $pod
spec:
  restartPolicy: Never
  automountServiceAccountToken: false
  securityContext:
    runAsNonRoot: true
    runAsUser: 2098
    runAsGroup: 2015
    seccompProfile:
      type: RuntimeDefault
  containers:
    - name: ls
      image: $RUNTIME_IMAGE
      imagePullPolicy: IfNotPresent
      command: ["sh", "-c", "ls -A /checkpoint/kubernetes/$NAMESPACE; echo end"]
      securityContext:
        allowPrivilegeEscalation: false
        readOnlyRootFilesystem: true
        capabilities:
          drop: ["ALL"]
      volumeMounts:
        - name: checkpoints
          mountPath: /checkpoint
          readOnly: true
  volumes:
    - name: checkpoints
      persistentVolumeClaim:
        claimName: $PVC
YAML
  wait_for "pod $pod to complete" "$TIMEOUT" pod_completed "$pod"
  kn logs "$pod"
  kn delete pod "$pod" --wait=false > /dev/null
}

none_left() {
  local kind
  for kind in streamspes streamscrs streamscros pods configmaps; do
    [ -z "$(kn get "$kind" -l "$JOB_SELECTOR" -o name 2> /dev/null)" ] || return 1
  done
  ! kn get deployment "$CRO" > /dev/null 2>&1 && ! kn get service "$CR_API" > /dev/null 2>&1
}

# 7. Delete the job, and at once the controller: the job's checkpoints are
# deleted.
delete_job() {
  local id dir files pod entries cleanup out by next
  id=$(kn get streamsjob "$JOB" -o jsonpath='{.spec.id}')
  JOB_UID=$(kn get streamsjob "$JOB" -o jsonpath='{.metadata.uid}')
  dir=/checkpoint/kubernetes/$NAMESPACE/$id
  [ -n "$(cleanup_of configmaps)" ] || fail "the checkpoints of job $JOB are not recorded"
  [ -z "$(cleanup_of jobs)" ] || fail "job $JOB runs, and its checkpoints have a cleanup Job: $(cleanup_of jobs)"
  files=$(kn exec "$(pe_pod "$(pe_of Summed)")" -c pe -- find "$dir" -type f | wc -l)
  [ "$files" -gt 0 ] || fail "no checkpoint file in $dir"
  # Job IDs never go back: the next one is past the job's.
  next=$(kn get configmap streams-job-ids -o jsonpath='{.data.next}')
  [ "${next:-0}" -gt "$id" ] || fail "the next job ID ($next, config map streams-job-ids) is not past $id"
  kn get configmaps -l "$CLEANUP_SELECTOR" | tee "$ARTIFACTS/cleanup.txt"
  report "7. job $JOB (ID $id) ran with its checkpoints: $files files in $dir, recorded ($(cleanup_of configmaps)), no cleanup Job; next job ID $next"
  save_cro_log
  save_controller_log
  kn logs -l "$PE_SELECTOR" -c pe --tail=-1 --prefix > "$ARTIFACTS/pe-logs.txt" 2>&1 || true
  kn get streamscrs,streamscros -o yaml > "$ARTIFACTS/consistent-regions.yaml" 2>&1 || true
  pod=$(controller_pod)
  log "7. Deleting job $JOB, and at once the controller pod $pod"
  kn delete streamsjob "$JOB" --wait=false
  kn delete pod "$pod" --wait=false
  wait_for "job $JOB to be deleted" "$TIMEOUT" job_gone
  wait_for "the resources of job $JOB to be deleted" "$TIMEOUT" none_left
  report "7. job deleted: its PEs, pods, consistent regions, operator, deployment, service and config maps are gone"
  wait_for "a new controller pod" "$TIMEOUT" controller_replaced "$pod"
  wait_for "the cleanup Job of the checkpoints of job $JOB to complete" "$TIMEOUT" cleanup_completed
  cleanup=$(cleanup_of jobs)
  kn get jobs -l "$CLEANUP_SELECTOR" | tee -a "$ARTIFACTS/cleanup.txt"
  out=$(kn logs "$cleanup" 2>&1) || true
  echo "$out" | tee -a "$ARTIFACTS/cleanup.txt"
  grep -qE "^deleted $dir \([1-9][0-9]* files\)$" <<< "$out" \
    || fail "the cleanup Job did not delete $dir: $out"
  wait_for "the record of the checkpoints of job $JOB to be deleted" "$TIMEOUT" no_record
  wait_for "a CheckpointsDeleted event of job $JOB" "$TIMEOUT" checkpoints_deleted_event
  entries=$(claim_entries)
  if grep -qx "$id" <<< "$entries"; then
    fail "$dir is still on the claim $PVC: $entries"
  fi
  grep -qx end <<< "$entries" || fail "cannot list the claim $PVC: $entries"
  kn get events --field-selector "involvedObject.name=$JOB" \
    | grep -E 'LAST SEEN|Checkpoint' | tee -a "$ARTIFACTS/cleanup.txt" || true
  if controller_logged "Job $JOB \(ID $id\): Job deleted: deleting its checkpoints"; then
    by="the new controller, from the record"
  else
    by="the previous controller, before it stopped"
  fi
  save_controller_log
  report "7. checkpoints deleted (cleanup Job created by $by): $cleanup completed ($out), $dir gone from the claim $PVC, record deleted, CheckpointsDeleted event"
}

check_logs() {
  local logs n refused
  log "Checking the logs of the controllers and of the consistent region operator"
  logs=$(cat "$ARTIFACTS"/controller-*.log "$ARTIFACTS"/cro.log)
  for n in NullPointerException IllegalStateException; do
    if grep -q "$n" <<< "$logs"; then
      grep -n "$n" "$ARTIFACTS"/controller-*.log "$ARTIFACTS"/cro.log | head -n 20
      fail "the logs mention $n"
    fi
  done
  refused=$(refused_pe_requests <<< "$logs")
  [ -z "$refused" ] || fail "the REST APIs refused requests of the PEs:
$(head -n 5 <<< "$refused")"
  report "logs: $CONTROLLERS controllers and the consistent region operator, no NullPointerException, no IllegalStateException, no refused PE request"
}

main() {
  mkdir -p "$ARTIFACTS"
  rm -rf "$SUMMARY" "$ARTIFACTS"/controller-*.log "$ARTIFACTS"/cro.log "$ARTIFACTS"/sink-*.txt \
    "$ARTIFACTS/pe-logs"
  # cleanup reads the exit status first (set +e: under errexit, (exit $rc) would
  # end the trap before it).
  trap 'rc=$?; set +e; stop_log_collector; (exit $rc); cleanup' EXIT
  for tool in docker "$KIND" "$KUBECTL" "$HELM"; do
    command -v "$tool" > /dev/null || fail "$tool not found"
  done
  docker image inspect "$RUNTIME_IMAGE" > /dev/null 2>&1 \
    || fail "image $RUNTIME_IMAGE not found; run make runtime-image-build"
  build_sab
  create_cluster
  install_chart
  upload_bundle
  start_log_collector
  run_job
  check_port_after_reconnect
  check_operator_api
  kill_source
  restart_controller
  kill_operator
  backoff_pe
  delete_job
  check_logs
  log "Summary"
  cat "$SUMMARY"
  if [ "$KEEP" != 1 ]; then
    log "Uninstalling the chart"
    "$HELM" --kube-context "kind-$CLUSTER" uninstall "$RELEASE" --namespace "$NAMESPACE" --wait
  fi
}

# tests/e2e/tls.sh sources this file for its functions.
if [ "${BASH_SOURCE[0]}" = "$0" ]; then
  main "$@"
fi
