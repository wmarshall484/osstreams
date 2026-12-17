#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Checks, without a cluster, how the end-to-end tests read what the
# applications print in the logs of their processing elements
# (tests/e2e/lib/sink.sh):
#
#  - the records of every scenario's sink (the SINK_RECORD of each script, read
#    from the script), and the other lines that importexport.sh and
#    consistent.sh read: each is read wherever it starts on a line of the
#    log, also when a record and a line of the PE's trace share a line (runtimes
#    before mod/e2e-flakes wrote the text of a line and its newline in two
#    parts, and two runs on kind saw it), and when the logs of two pods meet on
#    a line; a record must be whole: one cut short, or followed by anything
#    but a trace line or another record, is not read;
#  - what consistent.sh's sink_check accepts (every tuple in order, a replay
#    from a checkpoint, a replay from 0 for a sink whose region had a failure
#    before its first checkpoint, before any replay from a checkpoint) and
#    refuses (a gap, a replay from 0 otherwise, a tuple inconsistent with the
#    state of its region).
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

# The SINK_RECORD that scenario $1 (a script of tests/e2e) sets.
record_of() {
  local file=$ROOT/tests/e2e/$1 record
  record=$(sed -n -E "s/^ *(export )?SINK_RECORD='(.*)'\$/\\2/p" "$file")
  if [ -z "$record" ]; then
    # kind.sh: the default.
    record=$(sed -n -E 's/^SINK_RECORD=\$\{SINK_RECORD:-(.*)\}$/\1/p' "$file")
  fi
  [ "$(grep -c . <<< "$record")" -eq 1 ] || {
    echo "no single SINK_RECORD in $file" >&2
    exit 1
  }
  echo "$record"
}

TRACE='16 Dec 2026 06:38:26.443+0000 [51] INFO :::K8S M[K8SConsistentRegionThread.cpp:processNotifications:257]  - processing data {"0":{"type":"resumeSubmission","message":"seqId=21;retId=19;pendCkpt=0"}}'
TRACE_TEXT='16 Dec 2026 06:38:26.445+0000 [51] INFO :::K8S M[K8SConsistentRegionThread.cpp:sendNotification:294]  - send notification 0 type resumeSubmission msg seqId=21;retId=19;pendCkpt=0'
# A trace line whose day follows digits that end a record.
TRACE_DAY='16 Dec 2026 07:00:31.076+0000 [51] INFO :::K8S - x'

# The records $2 to $3 of template $1, where SEQ stands for the sequence
# number, TWO for twice it and SQR for its square.
records() {
  awk -v tmpl="$1" -v from="$2" -v to="$3" \
    'BEGIN {
      for (i = from; i <= to; i++) {
        r = tmpl; gsub(/SEQ/, i, r); gsub(/TWO/, i * 2, r); gsub(/SQR/, i * i, r); print r
      }
    }'
}

# reads ERE EXPECTED: log_lines ERE reads, from LOG, exactly the lines of
# EXPECTED.
reads() {
  local got
  got=$(log_lines "$1" <<< "$LOG") || got=
  if [ "$got" != "$2" ]; then
    diff <(echo "$2") <(echo "$got") | sed -n 1,10p >&2
    return 1
  fi
}

# misses ERE LINE: log_lines ERE does not read LINE from LOG.
misses() {
  local got
  got=$(log_lines "$1" <<< "$LOG") || got=
  ! grep -qxF -- "$2" <<< "$got"
}

# The shapes of a scenario's records: $1 the scenario, $2 the template of
# its record (records).
check_scenario() {
  local scenario=$1 format=$2 record r1719 r2721 r2801 whole short expected
  record=$(record_of "$scenario")
  r() { records "$format" "$1" "$1"; }
  r1719=$(r 1719)
  r2721=$(r 2721)
  r2801=$(r 2801)

  # Every record on a line of its own.
  LOG="$(records "$format" 0 50)"
  check "$scenario: records on lines of their own are read" reads "$record" "$(records "$format" 0 50)"

  # A record after the text of a trace line, the trace line's newline after it.
  LOG="$(records "$format" 1700 1718)
$TRACE
${TRACE_TEXT}${r1719}

$(records "$format" 1720 1730)"
  check "$scenario: a record after the text of a trace line is read" \
    reads "$record" "$(records "$format" 1700 1730)"

  # A record before the text of a trace line, the two newlines after them; and
  # a record whose last digits meet the day of a trace line.
  LOG="$(records "$format" 2700 2720)
${r2721}${TRACE_TEXT}

$(records "$format" 2722 2800)
${r2801}${TRACE_DAY}

$(records "$format" 2802 2810)"
  check "$scenario: a record before the text of a trace line, also when its last digits meet the trace's day, is read" \
    reads "$record" "$(records "$format" 2700 2810)"

  # The logs of two pods, read one after the other: the last line of the first
  # has no newline.
  LOG="$(records "$format" 0 10)
$(r 11)$(r 12)
$(records "$format" 13 20)"
  check "$scenario: two records on one line (the logs of two pods) are both read" \
    reads "$record" "$(records "$format" 0 20)"

  # Whole records only.
  LOG="$(r 5)x"
  check "$scenario: a record followed by other text is not read" misses "$record" "$(r 5)"
  LOG="x$(r 6)"
  check "$scenario: a record after other text is read" reads "$record" "$(r 6)"
  whole=$(r 2722)
  short=${whole% *}
  LOG="$short
$TRACE"
  check "$scenario: a record cut short is not read" misses "$record" "$short"
  LOG="$TRACE
+ exec /usr/local/streams/system/impl/bin/streams-k8s-pe"
  check "$scenario: no record, nothing read and a failure" eval '! log_lines "$record" <<< "$LOG" > /dev/null'
  expected=$(log_count "$record" <<< "$LOG")
  check "$scenario: no record, a count of 0" test "$expected" -eq 0
}

check_scenario kind.sh 'E2E received tuple SEQ doubled=TWO'
check_scenario python.sh 'PYTHON received n=SEQ square=SQR'
check_scenario placement.sh 'PLACEMENT received seq=SEQ'
check_scenario parallel.sh 'PRS received seq=SEQ channel=TWO width=SQR'
check_scenario restart.sh 'PRS received seq=SEQ channel=TWO width=SQR'
check_scenario oci-pin.sh 'PRS received seq=SEQ channel=TWO width=SQR'
check_scenario autoscale.sh 'ASC received seq=SEQ channel=TWO width=SQR run=TWO'
check_scenario importexport.sh 'IE received seq=SEQ'
check_scenario consistent.sh 'CR received seq=SEQ sum=TWO count=SQR'
check_scenario consistent.sh 'CRD received seq=SEQ count=TWO'

# The source of autoscale.sh prints lines of its own (in a PE of its own:
# legacy fusion); they are no records.
LOG="ASC load run=1765900000000 rate=40
ASC load run=1765900000000 rate=40ASC received seq=7 channel=0 width=1 run=1765900000000
ASC received seq=8 channel=0 width=1 run=1765900000000
ASC load run=1765900000000 rate=400 seq=9"
check "autoscale.sh: the source's lines are no records" reads "$(record_of autoscale.sh)" \
  "$(records 'ASC received seq=SEQ channel=0 width=1 run=1765900000000' 7 8)"

# The other lines that importexport.sh and consistent.sh read.
LOG="$TRACE_TEXT
${TRACE_TEXT}IE export properties set rc=0
IE pair seq=3${TRACE_TEXT}
IE export properties set rc=-12"
check "importexport.sh: the exporter's line, after a trace line's text" reads 'IE export properties set rc=0' 'IE export properties set rc=0'
check "importexport.sh: ... any rc" reads 'IE export properties set rc=-?[0-9]+' "IE export properties set rc=0
IE export properties set rc=-12"
check "importexport.sh: the pair's record, before a trace line's text" reads 'IE pair seq=[0-9]+' 'IE pair seq=3'
LOG="$(records 'PLAIN received seq=SEQ' 0 5)
${TRACE_TEXT}PLAIN received seq=6

PLAIN received seq=7${TRACE_DAY}
PLAIN received seq=8x"
check "consistent.sh: PlainSink's records (log_count)" test "$(log_count 'PLAIN received seq=[0-9]+' <<< "$LOG")" -eq 8

# consistent.sh's sinks: what sink_check accepts and refuses.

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

# The log of the sink's PE, which sink_output reads.
LOG=
sink_output() {
  sink_records "$SINK_RECORD" <<< "$LOG"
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
  ! sink_records "$SINK_RECORD" <<< "$TRACE" > /dev/null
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
CR received seq=2801 sum=3924201 count=2802${TRACE_DAY}

$(periodic 2802 2810)"
check "a record before the text of a trace line is read" accepts Sink "2811 2810 0 0 -"
LOG="$(driven 0 25)
CRD received seq=26 count=27${TRACE_DAY}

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

LOG="$(periodic 0 100)
CR received seq=101 sum=5151 count=102x
$(periodic 102 150)"
check "a record followed by other text is not read: a gap" refuses Sink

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
