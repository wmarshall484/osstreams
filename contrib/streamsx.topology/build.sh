#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Builds the com.ibm.streamsx.topology toolkit for OSStreams from the sources
# in this directory, into an OSStreams install tree:
#
#   $STREAMS_INSTALL/toolkits/com.ibm.streamsx.topology
#     lib/com.ibm.streamsx.topology.jar   SPL generator (Java 17)
#     opt/python/packages/streamsx        the streamsx Python package
#     com.ibm.streamsx.topology.functional.python/...  C++ operators that
#                                         embed CPython (code generators)
#     toolkit.xml                         index (spl-make-toolkit)
#
# Usage: build.sh [toolkit|clean]
#
# Needs: an OSStreams install (STREAMS_INSTALL, `make platform runtime`),
# a JDK 17 (javac, jar), and Python 3.12 with its headers (python3-config)
# to compile applications; the builder image has all of them.
#
# Environment:
#   STREAMS_INSTALL  OSStreams install tree (required)
#   TOOLKIT_DIR      where to build the toolkit
#                    (default $STREAMS_INSTALL/toolkits/com.ibm.streamsx.topology)
#   WORK_DIR         scratch directory for the Java classes
#                    (default: a temporary directory)
#

set -euo pipefail

SRC=$(cd "$(dirname "$0")" && pwd)
TK_NAME=com.ibm.streamsx.topology
: "${STREAMS_INSTALL:?STREAMS_INSTALL must point to an OSStreams install}"
TOOLKIT_DIR=${TOOLKIT_DIR:-$STREAMS_INSTALL/toolkits/$TK_NAME}

log() { printf '=== %s\n' "$*"; }

build_java() {
  local work=$1 classes=$1/classes
  log "Compiling the SPL generator (Java)"
  rm -rf "$classes"
  mkdir -p "$classes" "$TOOLKIT_DIR/lib"
  (cd "$SRC/java" && find src runtime/src -name '*.java') | sed "s|^|$SRC/java/|" > "$work/sources.txt"
  # Gson and JAXB come from the install (ext/lib), the operator API from lib.
  javac -encoding UTF-8 --release 17 -nowarn \
    -cp "$STREAMS_INSTALL/lib/com.ibm.streams.operator.jar:$STREAMS_INSTALL/ext/lib/*" \
    -d "$classes" "@$work/sources.txt"
  local root
  for root in "$SRC/java/src" "$SRC/java/runtime/src"; do
    (cd "$root" && find . -name '*.properties' -exec cp --parents {} "$classes" \;)
  done
  jar --create --file "$TOOLKIT_DIR/lib/$TK_NAME.jar" -C "$classes" .
}

build_toolkit() {
  [ -x "$STREAMS_INSTALL/bin/spl-make-toolkit" ] \
    || { echo "error: $STREAMS_INSTALL is not an OSStreams install" >&2; exit 1; }
  log "Building $TK_NAME in $TOOLKIT_DIR"
  rm -rf "$TOOLKIT_DIR"
  mkdir -p "$(dirname "$TOOLKIT_DIR")"
  cp -R "$SRC/$TK_NAME" "$TOOLKIT_DIR"
  mkdir -p "$TOOLKIT_DIR/license"
  cp "$SRC/LICENSE" "$TOOLKIT_DIR/license/LICENSE"

  chmod 0755 "$TOOLKIT_DIR/$TK_NAME.functional.python/pyversion.sh"

  WORK=${WORK_DIR:-}
  if [ -z "$WORK" ]; then
    WORK=$(mktemp -d)
    trap 'rm -rf "$WORK"' EXIT
  fi
  build_java "$WORK"

  log "Indexing the toolkit (spl-make-toolkit)"
  find "$TOOLKIT_DIR" -name '__pycache__' -prune -exec rm -rf {} +
  "$STREAMS_INSTALL/bin/spl-make-toolkit" --make-operator -i "$TOOLKIT_DIR"
  log "Built $TOOLKIT_DIR"
}

case "${1:-toolkit}" in
  toolkit) build_toolkit ;;
  clean) rm -rf "$TOOLKIT_DIR" ;;
  *) echo "usage: $0 [toolkit|clean]" >&2; exit 2 ;;
esac
