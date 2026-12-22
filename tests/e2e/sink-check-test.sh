#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Checks of how consistent.sh (and tls.sh) read the sinks of their job,
# without a cluster: the records taken from the log of a PE (sink_records),
# also when a record and a line of the PE's trace share a line of the log, as
# two runs on kind saw (each is written in two parts, its text then its
# newline, and the texts came one after the other), and what sink_check accepts (every tuple
# in order, a replay from a checkpoint, a replay from 0 for a sink whose region
# had a failure before its first checkpoint, before any replay from a
# checkpoint) and refuses (a gap, a replay from 0 otherwise, a tuple
# inconsistent with the state of its region).
#
# Usage: tests/e2e/sink-check-test.sh
#

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)

# shellcheck source=tests/e2e/consistent.sh
source "$ROOT/tests/e2e/consistent.sh"

FAILURES=0

check() {
  local what=$1
  shift
  if "$@"; then
    echo "ok   $what"
  else
    echo "FAIL $what"
    FAILURES=$((FAILURES + 1))
  fi
}

# Records of the periodic region's sink for seq $1 to $2: in a consistent
# state, sum = seq * (seq + 1) / 2 and count = seq + 1.
periodic() {
  awk -v from="$1" -v to="$2" \
    'BEGIN { for (i = from; i <= to; i++) printf "CR received seq=%d sum=%d count=%d\n", i, i * (i + 1) / 2, i + 1 }'
}

# Records of the operator-driven region's sink.
driven() {
  awk -v from="$1" -v to="$2" \
    'BEGIN { for (i = from; i <= to; i++) printf "CRD received seq=%d count=%d\n", i, i + 1 }'
}

TRACE='16 Dec 2026 06:38:26.443+0000 [51] INFO :::K8S M[K8SConsistentRegionThread.cpp:processNotifications:257]  - processing data {"0":{"type":"resumeSubmission","message":"seqId=21;retId=19;pendCkpt=0"}}'
TRACE_TEXT='16 Dec 2026 06:38:26.445+0000 [51] INFO :::K8S M[K8SConsistentRegionThread.cpp:sendNotification:294]  - send notification 0 type resumeSubmission msg seqId=21;retId=19;pendCkpt=0'

# The log of the sink's PE, which sink_output reads.
LOG=
sink_output() {
  sink_records <<< "$LOG"
}

# sink_check $1 succeeds, and prints "<lines> <max> <replays> ..." starting with $2.
accepts() {
  local stats
  stats=$(sink_check "$1" 2> /dev/null) || return 1
  [[ "$stats" == "$2"* ]]
}

refuses() {
  ! sink_check "$1" > /dev/null 2>&1
}

# The pattern that the sinks were read with before missed the record of seq $1.
anchored_misses() {
  local read
  read=$(grep -E "^CRD? received seq=[0-9]+ " <<< "$LOG")
  ! grep -q "seq=$1 " <<< "$read"
}

no_records() {
  ! sink_records <<< "$TRACE" > /dev/null
}

# A record after the text of a trace line, the trace line's newline after it.
LOG="$(periodic 0 1718)
$TRACE
${TRACE_TEXT}CR received seq=1719 sum=1478340 count=1720

$(periodic 1720 1800)"
check "a record after the text of a trace line is read" accepts Sink "1801 1800 0 0 -"
check "the anchored pattern of before missed it" anchored_misses 1719
check "no record: nothing read, a failure" no_records

# A trace line's text after a record's text, the two newlines after them; and
# a record whose count ends where the day of a trace line begins.
LOG="$(periodic 0 2720)
CR received seq=2721 sum=3703281 count=2722${TRACE_TEXT}

$(periodic 2722 2800)
CR received seq=2801 sum=3924201 count=280216 Dec 2026 07:00:31.076+0000 [51] INFO :::K8S - x

$(periodic 2802 2810)"
check "a record before the text of a trace line is read" accepts Sink "2811 2810 0 0 -"
LOG="$(driven 0 25)
CRD received seq=26 count=2706 Dec 2026 07:00:31.076+0000 [51] INFO :::K8S - x

$(driven 27 40)"
check "... also when the record's count and the trace's day are both digits" accepts DrivenSink "41 40 0 0 -"

LOG="$(driven 0 150)
$(driven 100 220)"
check "a replay from a checkpoint" accepts DrivenSink "272 220 1 51 100"

LOG="$(periodic 0 100)
$(periodic 102 150)"
check "a gap is refused" refuses Sink

LOG="$(periodic 0 100)
CR received seq=101 sum=7 count=102
$(periodic 102 150)"
check "a sum inconsistent with the state is refused" refuses Sink

LOG="$(driven 0 120)
$(driven 0 150)"
INITIAL_RESETS=" "
check "a replay from 0 is refused" refuses DrivenSink
INITIAL_RESETS=" DrivenSink "
check "a replay from 0 is accepted after a failure before the first checkpoint" \
  accepts DrivenSink "272 150 1 121 0"
INITIAL_RESETS=" Sink "
check "... for the sink of that region only" refuses DrivenSink
LOG="$(driven 0 120)
$(driven 100 200)
$(driven 0 250)"
INITIAL_RESETS=" DrivenSink "
check "... and not after a replay from a checkpoint" refuses DrivenSink

if [ "$FAILURES" -gt 0 ]; then
  echo "$FAILURES checks failed"
  exit 1
fi
echo "all checks passed"
