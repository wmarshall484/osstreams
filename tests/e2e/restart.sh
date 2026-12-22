#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test of controller restarts. The controller keeps the state of a
# submission in memory; a new controller must resume the jobs it finds, in
# every phase, without losing a job, without duplicate pods, services or
# config maps, and without restarting the PEs that run. The job is the one of
# tests/e2e/parallel.sh: a parallel region of width 2 with legacy fusion, so
# width + 2 PE pods (the Beacon, a channel each, the sink). The bundle
# repository runs in the controller pod: it is kept on a persistent volume
# (repository.persistence.enabled=true), or it would be empty after a restart.
#
#  1. The controller pod is deleted while the job is being submitted: the
#     controller is stopped before it creates the first PE pod (see failure
#     injection below), when the PEs are launched and have no pod. The job
#     must be the same (same UID), be Submitted as generation 0 and have one
#     pod, one service and one config map per PE, and the job's config map.
#  2. The controller pod is deleted while the job runs: the PE pods (UIDs)
#     and the launch counts of the PEs must not change, and tuples must keep
#     crossing between the PEs (the sum of pe_input_n_tuples_processed over
#     the PEs grows).
#  3. The release is upgraded to job tokens: steps 1 and 2 ran without them
#     (api.auth.jobTokens=false: the PEs got the instance's token, as a
#     controller before job tokens gave it), and the upgrade turns them on
#     with no other step. The new controller gives the running job a token
#     of its own (a secret the job owns) and launches every PE again with it
#     (stamp job:<secret UID>/<fingerprint of the token>, an ApiTokenRelaunch
#     event each, one launch more, no failure counted);
#     the job is the same (UID, Submitted/0), every PE reports full
#     connectivity with its new token, and every channel delivers tuples.
#  4. The controller pod is deleted during a width change from 2 to 3 (asked
#     through the REST API of a controller that just started, with the token
#     of the API's secret), stopped before it creates the first pod of the
#     new generation. The job
#     must be Submitted as generation 1 with status.width 3 and 5 PE pods; a
#     PE whose AADL did not change keeps its pod and launch count, one whose
#     AADL changed was launched once more, the new channel once; every channel
#     delivers tuples of width 3.
#  5. The job is deleted (foreground cascade) and the controller pod at once:
#     the job, its PEs, pods, services, config maps and token secret must go,
#     and the job must not come back.
#
# After each restart the new controller must have resumed the job (its log
# says so). The logs of all the controllers, saved before each deletion in
# $ARTIFACTS/controller-<n>.log, must not contain NullPointerException, nor
# "Jedis connection exception" (a controller that starts waits for the
# bundle repository of its pod, which starts with it), nor a refused request
# to the REST API (the PEs' requests carry the instance's token, then their
# job's, which every controller reads from its secret before it serves). The
# job's config maps (the AADLs of its PEs) are saved before each restart and
# once the PEs run again (configmaps-*.yaml).
#
# Failure injection: when the config map instance-operator-failure-configs
# exists, the next controller that starts stops at the steps it names, here
# `addPod: pause` (it blocks before it creates a pod), and marks the config
# map (Injected: "true"), so that the controller after it runs normally.
#
# Usage: tests/e2e/restart.sh
#
# Needs what kind.sh needs, and a default StorageClass in the cluster (kind
# has one).
#
# Environment: as kind.sh (RUNTIME_IMAGE, SAB (the bundle of
# tests/e2e/parallel), CLUSTER (default osstreams-e2e-restart),
# KIND_NODE_IMAGE, NAMESPACE, POD_SECURITY, ARTIFACTS (default
# build/e2e/restart), KEEP, TIMEOUT), and
#   MIN_PER_CHANNEL  tuples each channel must deliver at width 3 (default 20)
#

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)

export APP_DIR=$ROOT/tests/e2e/parallel
export MAIN_COMPOSITE=e2e.parallel::Main
export APP_OUT=$ROOT/build/e2e/parallel-app
export JOB=parallel
export JOB_MANIFEST=$ROOT/tests/e2e/manifests/parallel-job.yaml
export SAB_NAME=e2e.parallel.Main.sab
export SINK_PATTERN='^PRS received seq=[0-9]+ channel=[0-9]+ width=[0-9]+$'
export CLUSTER=${CLUSTER:-osstreams-e2e-restart}
export ARTIFACTS=${ARTIFACTS:-$ROOT/build/e2e/restart}
export CHART_SET="${CHART_SET:+$CHART_SET }repository.persistence.enabled=true api.auth.jobTokens=false"
MIN_PER_CHANNEL=${MIN_PER_CHANNEL:-20}

# shellcheck source=tests/e2e/kind.sh
source "$ROOT/tests/e2e/kind.sh"

PR=$JOB-0
OTHER_PES=2
FAILURE_CONFIGS=instance-operator-failure-configs
CONTROLLER_SELECTOR="app.kubernetes.io/instance=$RELEASE,app.kubernetes.io/component=controller"
JOB_SELECTOR="streams.ibm.com/job=$JOB"
SUMMARY=$ARTIFACTS/restart-summary.txt
RESTARTS=0

# The controller pod that is not being deleted.
controller_pod() {
  kn get pods -l "$CONTROLLER_SELECTOR" -o go-template='{{range .items}}{{if not .metadata.deletionTimestamp}}{{.metadata.name}}{{"\n"}}{{end}}{{end}}' \
    | head -n 1
}

# A controller pod other than $1 runs and is ready.
controller_replaced() {
  local pod
  pod=$(controller_pod)
  [ -n "$pod" ] && [ "$pod" != "$1" ] \
    && [ "$(kn get pod "$pod" -o jsonpath='{.status.containerStatuses[?(@.name=="controller")].ready}')" = true ]
}

controller_log() {
  kn logs "$(controller_pod)" -c controller 2> /dev/null
}

# The controller's log has a line that matches $1 (extended regular expression).
controller_logged() {
  # Not "controller_log | grep -q": grep exits at the first match, kubectl,
  # still writing the rest of the log, dies of SIGPIPE, and pipefail makes
  # the match a failure.
  local log
  log=$(controller_log) || true
  grep -qE "$1" <<< "$log"
}

# Save the log of the current controller (and of its previous container, if
# it restarted) as controller-<n>.log.
save_controller_log() {
  local pod
  pod=$(controller_pod)
  RESTARTS=$((RESTARTS + 1))
  {
    kn logs "$pod" -c controller --previous 2> /dev/null || true
    kn logs "$pod" -c controller 2>&1 || true
  } > "$ARTIFACTS/controller-$RESTARTS.log"
}

# Save the job's config maps (the AADLs of its PEs) as configmaps-<name>.yaml.
save_configmaps() {
  kn get configmaps -l "$JOB_SELECTOR" -o yaml > "$ARTIFACTS/configmaps-$1.yaml" 2>&1 || true
}

# Delete the controller pod, as a node drain or an upgrade does, and wait for
# its replacement; its log and the job's config maps are saved first.
restart_controller() {
  local pod
  pod=$(controller_pod)
  save_controller_log
  save_configmaps "before-restart-$RESTARTS"
  log "Deleting the controller pod $pod (restart $RESTARTS)"
  kn delete pod "$pod" --wait=false
  wait_for "a new controller pod" "$TIMEOUT" controller_replaced "$pod"
  echo "new controller pod: $(controller_pod)"
}

# Make the next controller stop before it creates a pod, and restart the
# controller so that the new one reads it.
arm_failure_injection() {
  log "Failure injection: the next controller pauses before it creates a pod"
  kn delete configmap "$FAILURE_CONFIGS" --ignore-not-found
  kn create configmap "$FAILURE_CONFIGS" --from-literal=addPod=pause
  restart_controller
  wait_for "the controller to read $FAILURE_CONFIGS" "$TIMEOUT" failure_injection_read
}

failure_injection_read() {
  [ "$(kn get configmap "$FAILURE_CONFIGS" -o jsonpath='{.data.Injected}')" = true ]
}

job_uid() {
  kn get streamsjob "$JOB" -o jsonpath='{.metadata.uid}'
}

job_status() {
  kn get streamsjob "$JOB" -o jsonpath='{.spec.status}/{.spec.generationId}'
}

job_generation_submitted() {
  [ "$(job_status)" = "Submitted/$1" ]
}

job_gone() {
  ! kn get streamsjob "$JOB" > /dev/null 2>&1
}

pr_exists() {
  kn get streamspr "$PR" > /dev/null
}

status_width_is() {
  [ "$(kn get streamspr "$PR" -o jsonpath='{.status.width}')" = "$1" ]
}

# "<PE ID> <content ID> <launch count> <pod UID>" for every PE of the job.
pe_states() {
  local pods
  pods=$(kn get pods -l "$PE_SELECTOR" -o go-template='{{range .items}}{{if not .metadata.deletionTimestamp}}{{index .metadata.labels "streams.ibm.com/pe"}} {{.metadata.uid}}{{"\n"}}{{end}}{{end}}')
  kn get streamspes -l "$JOB_SELECTOR" \
    -o go-template='{{range .items}}{{.spec.id}} {{.spec.contentId}} {{.spec.launchCount}}{{"\n"}}{{end}}' \
    | while read -r id content launches; do
      echo "$id $content $launches $(awk -v id="$id" '$1 == id { print $2 }' <<< "$pods" | paste -sd, -)"
    done | sort -n
}

count() {
  kn get "$1" -l "$JOB_SELECTOR" -o go-template='{{range .items}}{{if not .metadata.deletionTimestamp}}{{.metadata.name}}{{"\n"}}{{end}}{{end}}' \
    | grep -c . || true
}

# Exactly $1 PEs, each with one running pod, one service and one config map,
# and the job's config map: nothing twice.
assert_resources() {
  local pes=$1 states pods
  wait_for "$pes running PE pods" "$TIMEOUT" pes_running "$pes"
  save_configmaps "after-restart-$RESTARTS"
  states=$(pe_states)
  echo "$states"
  [ "$(count streamspes)" -eq "$pes" ] || fail "$(count streamspes) PEs, not $pes"
  pods=$(awk '{ print $4 }' <<< "$states")
  if grep -q , <<< "$pods" || grep -qx '' <<< "$pods"; then
    fail "a PE has no pod or more than one: $states"
  fi
  [ "$(count pods)" -eq "$pes" ] || fail "$(count pods) PE pods, not $pes"
  [ "$(count services)" -eq "$pes" ] || fail "$(count services) services, not $pes"
  [ "$(count configmaps)" -eq "$((pes + 1))" ] || fail "$(count configmaps) config maps, not $((pes + 1))"
}

# Sum of the tuples that the PEs' input ports processed.
tuples_processed() {
  pe_metric_sum pe_input_n_tuples_processed
}

tuples_processed_above() {
  [ "$(tuples_processed)" -gt "$1" ]
}

# "<channel> <tuples>" for the sink's tuples tagged with width $1.
channel_counts() {
  kn logs -l "$PE_SELECTOR" -c pe --tail=-1 2> /dev/null | grep -E "$SINK_PATTERN" \
    | awk -v w="width=$1" '$5 == w { split($4, c, "="); n[c[2]]++ }
        END { for (k in n) print k, n[k] }' | sort -n
}

# Every channel 0..$1-1 delivered MIN_PER_CHANNEL tuples tagged with width $1.
channels_deliver() {
  local width=$1 counts c n
  counts=$(channel_counts "$width")
  for ((c = 0; c < width; c++)); do
    n=$(awk -v c="$c" '$1 == c { print $2 }' <<< "$counts")
    [ "${n:-0}" -ge "$MIN_PER_CHANNEL" ] || return 1
  done
}

# Compare the PE states $1 (before) and $2 (after): a PE whose content ID did
# not change keeps its launch count and pod; one whose content ID changed was
# launched once more, in another pod; a new PE was launched once. Prints how
# many PEs kept their pod.
check_launches() {
  local before=$1 after=$2
  awk 'NR == FNR { content[$1] = $2; launches[$1] = $3; pod[$1] = $4; next }
    !($1 in content) {
      if ($3 != 1) { printf "new PE %s launched %s times\n", $1, $3; bad = 1 }
      next
    }
    $2 == content[$1] {
      if ($3 != launches[$1] || $4 != pod[$1]) {
        printf "PE %s restarted: launch count %s -> %s, pod %s -> %s\n", $1, launches[$1], $3, pod[$1], $4
        bad = 1
      }
      kept++
      next
    }
    {
      if ($3 != launches[$1] + 1 || $4 == pod[$1]) {
        printf "changed PE %s: launch count %s -> %s, pod %s -> %s\n", $1, launches[$1], $3, pod[$1], $4
        bad = 1
      }
    }
    END { if (bad) exit 1; print kept + 0 }' <(echo "$before") <(echo "$after")
}

# 1. Restart during the submission of the job.
restart_while_submitting() {
  local uid states
  arm_failure_injection
  log "1. Submitting job $JOB; the controller pauses before the first PE pod"
  kn apply -f "$JOB_MANIFEST"
  wait_for "the controller to pause" "$TIMEOUT" controller_logged 'Failure injection: pausing before addPod'
  uid=$(job_uid)
  [ "$(job_status)" = Submitting/0 ] || fail "job $JOB is $(job_status), not Submitting/0"
  kn get streamsjobs,streamspes,pods -o wide
  [ "$(count pods)" -eq 0 ] || fail "PE pods exist before the restart"
  restart_controller
  wait_for "the new controller to resume the submission" "$TIMEOUT" \
    controller_logged "Resuming the submission of job $JOB, generation 0"
  wait_for "job $JOB to be submitted as generation 0" "$TIMEOUT" job_generation_submitted 0
  [ "$(job_uid)" = "$uid" ] || fail "job $JOB was created again (UID $uid -> $(job_uid))"
  assert_resources $((2 + OTHER_PES))
  states=$(pe_states)
  awk '$3 != 1 { bad = 1 } END { exit bad }' <<< "$states" \
    || fail "a PE was not launched exactly once: $states"
  wait_for "status.width 2" "$TIMEOUT" status_width_is 2
  wait_for "the PE metrics to count tuples" "$TIMEOUT" tuples_processed_above 0
  wait_for "every channel to deliver $MIN_PER_CHANNEL tuples at width 2" "$TIMEOUT" channels_deliver 2
  printf '1. restart while submitting: job uid kept, Submitted/0, pe_pods=%s, launch counts all 1, tuples=%s\n' \
    "$(count pods)" "$(tuples_processed)" | tee -a "$SUMMARY"
}

# 2. Restart while the job runs.
restart_while_running() {
  local before after tuples
  log "2. Restarting the controller while job $JOB runs"
  before=$(pe_states)
  tuples=$(tuples_processed)
  kn delete configmap "$FAILURE_CONFIGS" --ignore-not-found
  restart_controller
  wait_for "the new controller to resume job $JOB" "$TIMEOUT" controller_logged "Job $JOB runs, generation 0"
  # Give it time to do what it would wrongly do.
  sleep 20
  after=$(pe_states)
  echo "$after"
  [ "$before" = "$after" ] || fail "the PEs changed across the restart: before
$before
after
$after"
  job_generation_submitted 0 || fail "job $JOB is $(job_status), not Submitted/0"
  assert_resources $((2 + OTHER_PES))
  wait_for "tuples to keep flowing (more than $tuples processed)" "$TIMEOUT" tuples_processed_above "$tuples"
  printf '2. restart while running: PEs, launch counts and pods unchanged, tuples %s -> %s\n' \
    "$tuples" "$(tuples_processed)" | tee -a "$SUMMARY"
}

# The running PE pods of the job, not being deleted, are $2 and all have a
# token stamp (annotation streams.ibm.com/api-token) that matches the
# extended regular expression $1.
pods_stamped() {
  local stamps
  stamps=$(kn get pods -l "$PE_SELECTOR" --field-selector=status.phase=Running \
    -o go-template='{{range .items}}{{if not .metadata.deletionTimestamp}}{{index .metadata.annotations "streams.ibm.com/api-token"}}{{"\n"}}{{end}}{{end}}')
  [ "$(grep -c . <<< "$stamps")" -eq "$2" ] && ! grep -qvxE -- "$1" <<< "$stamps"
}

job_has_token_secret() {
  [ -n "$(job_token_secret "$JOB")" ]
}

# No token secret of the job is left (by its labels).
no_token_secret() {
  [ -z "$(kn get secrets -l "app=streams,svc=api-token,streams.ibm.com/job=$JOB" -o name)" ]
}

# 3. Upgrade to job tokens.
upgrade_to_job_tokens() {
  local before after uid pod secret stamp tuples events failures relaunched
  log "3. Upgrading the release to job tokens (api.auth.jobTokens=true)"
  ! job_tokens_on || fail "job tokens are on before the upgrade"
  no_token_secret || fail "job $JOB has a token secret before the upgrade"
  pods_stamped instance $((2 + OTHER_PES)) || fail "the PE pods do not have the instance's token"
  check_password_hidden
  before=$(pe_states)
  uid=$(job_uid)
  tuples=$(tuples_processed)
  pod=$(controller_pod)
  save_controller_log
  kn delete configmap "$FAILURE_CONFIGS" --ignore-not-found
  helm_upgrade --set api.auth.jobTokens=true
  wait_for "a new controller pod" "$TIMEOUT" controller_replaced "$pod"
  job_tokens_on || fail "job tokens are off after the upgrade"
  wait_for "the token secret of job $JOB" "$TIMEOUT" job_has_token_secret
  secret=$(job_token_secret "$JOB")
  # job:<UID of the secret>/<16 hex digits of a fingerprint of the token>
  stamp="job:$(kn get secret "$secret" -o jsonpath='{.metadata.uid}')/[0-9a-f]{16}"
  [ "$(kn get secret "$secret" -o jsonpath='{.metadata.ownerReferences[0].uid}')" = "$uid" ] \
    || fail "the token secret $secret is not owned by job $JOB"
  [ "$(kn get streamsjob "$JOB" -o jsonpath='{.metadata.annotations.streams\.ibm\.com/api-token-secret}')" = "$secret" ] \
    || fail "job $JOB does not name its token secret $secret in its annotation"
  wait_for "every PE pod of job $JOB to have its job's token" "$TIMEOUT" pods_stamped "$stamp" $((2 + OTHER_PES))
  assert_resources $((2 + OTHER_PES))
  after=$(pe_states)
  echo "$after"
  relaunched=$(awk 'NR == FNR { launches[$1] = $3; pod[$1] = $4; next }
    { if ($3 != launches[$1] + 1 || $4 == pod[$1]) { printf "PE %s: launch count %s -> %s, pod %s -> %s\n", $1, launches[$1], $3, pod[$1], $4; bad = 1 } n++ }
    END { if (bad) exit 1; print n + 0 }' <(echo "$before") <(echo "$after")) \
    || fail "the PEs were not each launched once more with the job's token:
$relaunched"
  events=$(kn get events --field-selector reason=ApiTokenRelaunch -o name | wc -l)
  [ "$events" -ge $((2 + OTHER_PES)) ] || fail "$events ApiTokenRelaunch events for $((2 + OTHER_PES)) PEs"
  failures=$(kn get streamspes -l "$JOB_SELECTOR" -o jsonpath='{range .items[*]}{.spec.consecutiveFailures}{"\n"}{end}' | sort -u)
  [ "$failures" = 0 ] || fail "the relaunch counted failures: $failures"
  [ "$(job_uid)" = "$uid" ] || fail "job $JOB was created again (UID $uid -> $(job_uid))"
  job_generation_submitted 0 || fail "job $JOB is $(job_status), not Submitted/0"
  wait_for "the PEs to report full connectivity with their job's token" "$TIMEOUT" pes_fully_connected
  wait_for "tuples to keep flowing (more than $tuples processed)" "$TIMEOUT" tuples_processed_above "$tuples"
  wait_for "every channel to deliver $MIN_PER_CHANNEL tuples at width 2" "$TIMEOUT" channels_deliver 2
  check_password_hidden
  printf '3. upgrade to job tokens: controller pod replaced, token secret %s owned by the job, %s PEs launched once more with it (%s ApiTokenRelaunch events, no failure counted), job uid kept, Submitted/0, full connectivity, tuples %s -> %s\n' \
    "$secret" "$relaunched" "$events" "$tuples" "$(tuples_processed)" | tee -a "$SUMMARY"
}

# 4. Restart during a width change.
restart_while_changing_width() {
  local before after kept
  before=$(pe_states)
  arm_failure_injection
  # The restart that arms the injection is one while the job runs, too.
  wait_for "the new controller to resume job $JOB" "$TIMEOUT" controller_logged "Job $JOB runs, generation 0"
  sleep 10
  after=$(pe_states)
  [ "$before" = "$after" ] || fail "the PEs changed across the restart: before
$before
after
$after"
  # Through the REST API of the controller that just started, as a user
  # would (kind.sh api_request): it wants the token of the API's secret.
  local path status
  path=/api/state/job/$JOB/pr/$(kn get streamspr "$PR" -o jsonpath='{.spec.alias}')/width
  log "4. PUT $path 3 through the REST API; the controller pauses before the first pod"
  status=$(api_request token PUT "$path" 3)
  [ "$status" = 204 ] || fail "PUT $path with the token answered $status, not 204"
  wait_for "the controller to pause" "$TIMEOUT" controller_logged 'Failure injection: pausing before addPod'
  [ "$(job_status)" = Submitting/1 ] || fail "job $JOB is $(job_status), not Submitting/1"
  kn get streamsjobs,streamspes,pods -o wide
  restart_controller
  wait_for "the new controller to resume the width change" "$TIMEOUT" \
    controller_logged "Resuming the submission of job $JOB, generation 1"
  wait_for "job $JOB to be submitted as generation 1" "$TIMEOUT" job_generation_submitted 1
  wait_for "status.width 3" "$TIMEOUT" status_width_is 3
  assert_resources $((3 + OTHER_PES))
  after=$(pe_states)
  kept=$(check_launches "$before" "$after") || fail "PEs launched wrongly across the restart:
$kept"
  # In this application every PE is a channel of the region or next to it
  # (the Beacon holds the split, the sink the merge): a width change gives
  # them all a new AADL, so none keeps its pod. check_launches has checked
  # that each was launched exactly once more, across the restart.
  wait_for "every channel to deliver $MIN_PER_CHANNEL tuples at width 3" "$TIMEOUT" channels_deliver 3
  printf '4. restart during a width change 2 -> 3: Submitted/1, status.width 3, pe_pods=%s, %s PEs kept their pod, channels: %s\n' \
    "$(count pods)" "$kept" "$(channel_counts 3 | awk '{ printf "%s%s=%s", sep, $1, $2; sep = " " }')" \
    | tee -a "$SUMMARY"
}

# 5. Restart while the job is being deleted.
restart_while_deleting() {
  log "5. Deleting job $JOB (foreground) and restarting the controller"
  kn delete configmap "$FAILURE_CONFIGS" --ignore-not-found
  kn delete streamsjob "$JOB" --cascade=foreground --wait=false
  restart_controller
  wait_for "job $JOB to be deleted" "$TIMEOUT" job_gone
  wait_for "the PE pods to be deleted" "$TIMEOUT" pes_running 0
  local kind
  for kind in streamspes services configmaps streamsprs; do
    wait_for "the $kind of job $JOB to be deleted" "$TIMEOUT" test_count_zero "$kind"
  done
  wait_for "the token secret of job $JOB to be deleted" "$TIMEOUT" no_token_secret
  sleep 15
  job_gone || fail "job $JOB came back"
  printf '5. restart while deleting: job, PEs, pods, services, config maps and token secret deleted; the job did not come back\n' \
    | tee -a "$SUMMARY"
}

test_count_zero() {
  [ "$(count "$1")" -eq 0 ]
}

check_controller_logs() {
  save_controller_log
  log "Controller logs: $ARTIFACTS/controller-*.log"
  local npes jedis refused
  npes=$(cat "$ARTIFACTS"/controller-*.log | grep -c NullPointerException || true)
  grep -n NullPointerException "$ARTIFACTS"/controller-*.log | head -n 20 || true
  [ "$npes" -eq 0 ] || fail "$npes lines of the controller logs mention NullPointerException"
  # A controller that starts waits for the bundle repository of its pod.
  grep -h -E "The bundle repository .* (answers|does not answer)" "$ARTIFACTS"/controller-*.log || true
  jedis=$(cat "$ARTIFACTS"/controller-*.log | grep -c "Jedis connection exception" || true)
  grep -n "Jedis connection exception" "$ARTIFACTS"/controller-*.log | head -n 20 || true
  [ "$jedis" -eq 0 ] || fail "$jedis lines of the controller logs mention a Jedis connection exception"
  # Every request to the REST API, the PEs' and the width change's, had a
  # token the controller knew: the instance's, then the job's, which each
  # controller read from its secret before it served.
  refused=$(cat "$ARTIFACTS"/controller-*.log | grep -c "Refused " || true)
  grep -n "Refused " "$ARTIFACTS"/controller-*.log | head -n 20 || true
  [ "$refused" -eq 0 ] || fail "$refused lines of the controller logs mention a refused request"
  printf 'controller logs: %s controllers, no NullPointerException, no Jedis connection exception, no refused request, %s ERROR lines\n' \
    "$RESTARTS" "$(cat "$ARTIFACTS"/controller-*.log | grep -c ' ERROR ' || true)" | tee -a "$SUMMARY"
}

main() {
  mkdir -p "$ARTIFACTS"
  rm -f "$SUMMARY" "$ARTIFACTS"/controller-*.log
  trap cleanup EXIT
  for tool in docker "$KIND" "$KUBECTL" "$HELM"; do
    command -v "$tool" > /dev/null || fail "$tool not found"
  done
  docker image inspect "$RUNTIME_IMAGE" > /dev/null 2>&1 \
    || fail "image $RUNTIME_IMAGE not found; run make runtime-image-build"
  build_sab
  create_cluster
  install_chart
  upload_bundle
  restart_while_submitting
  restart_while_running
  upgrade_to_job_tokens
  restart_while_changing_width
  restart_while_deleting
  check_controller_logs
  log "Summary"
  cat "$SUMMARY"
  if [ "$KEEP" != 1 ]; then
    log "Uninstalling the chart"
    "$HELM" --kube-context "kind-$CLUSTER" uninstall "$RELEASE" --namespace "$NAMESPACE" --wait
  fi
}

main "$@"
