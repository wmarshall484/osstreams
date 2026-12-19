# shellcheck shell=bash
# SPDX-License-Identifier: Apache-2.0
#
# How the end-to-end tests read what an application printed in the log of a
# processing element: the records of its sinks (one per tuple, printStringLn)
# and its other lines. Sourced by tests/e2e/kind.sh, and so by every
# scenario; tests/e2e/sink-check-test.sh checks it without a cluster.
#
# A PE's standard output carries the application's lines and the PE's trace
# (ConsoleTracer), written by different threads. The runtime of release
# 6.0.0.0 wrote the text of a line and its newline in two parts, so
# the text of one line could come between the text of another and its
# newline: kind runs saw "...pendCkpt=0CR received seq=1719 ..." and
# "...count=272216 Dec 2026 07:00:31.076+0000 [51] INFO ...". A line can also
# start in the middle of a line of the log when the logs of several pods are
# read one after the other. So a record is not looked for at the start of a
# line of the log: the log is cut before every trace header and before every
# match of the record's expression, and a record is a piece that the
# expression matches whole (as an expression anchored at both ends matched a
# line before: no looser).

# The header of a line of a PE's trace: "16 Dec 2026 06:38:26.443+0000 [51] ".
SINK_TRACE_HEADER='[0-9]{2} [A-Z][a-z]{2} [0-9]{4} [0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]+[+-][0-9]{4} \['

# log_lines ERE: the lines that a PE printed which ERE (an extended regular
# expression of a whole line, without ^ or $) matches, one per line, from the
# log on the standard input. Fails if there is none, as grep.
log_lines() {
  local ere=$1 d=$'\001'
  sed -E -e "s${d}${SINK_TRACE_HEADER}${d}\n&${d}g" -e "s${d}${ere}${d}\n&${d}g" \
    | grep -xE -- "$ere"
}

# sink_records ERE: the records of a sink (log_lines).
sink_records() {
  log_lines "$1"
}

# log_count ERE: how many lines log_lines would print (0 if none).
log_count() {
  { log_lines "$1" || true; } | wc -l
}
