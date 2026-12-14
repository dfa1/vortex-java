#!/usr/bin/env bash
# Instruction-level profile of a full scan of one .vortex file (#901), with instructive
# (https://github.com/richardstartin/instructive): which machine instructions of the hottest
# C2-compiled methods the CPU time goes to, and what its rules flag in them (loops not unrolled or
# not vectorized, range checks a loop kept, megamorphic calls, long dependency chains, ...).
#
# Runs scripts/InstructiveScan.java (full scans on one reused reader) in its own JVM, attaches
# instructive once the JIT has warmed up, records, and prints `instructive hotspots`. The
# recording is kept, for `instructive profile` and `instructive gantt` afterwards.
#
#   scripts/instructive.sh <file.vortex> [recording.rec]
#
# Environment:
#   INSTRUCTIVE_HOME  instructive's command-line tool, the directory holding bin/instructive and
#                     lib/*.jar (required; see docs/testing.md for how to get it)
#   JAR       benchmarks jar (default performance/target/benchmarks.jar; build it with
#             ./mvnw package -DskipTests -DskipShade=false -pl performance -am)
#   WARMUP    seconds of scanning before recording starts (default 15)
#   DURATION  seconds recorded (default 20)
#   TOP       methods to list (default 8)
set -euo pipefail

if [[ $# -lt 1 || $# -gt 2 ]]; then
    echo "usage: scripts/instructive.sh <file.vortex> [recording.rec]" >&2
    exit 2
fi
FILE=$1
REC=${2:-performance/target/instructive/$(basename "$FILE" .vortex).rec}
JAR=${JAR:-performance/target/benchmarks.jar}
WARMUP=${WARMUP:-15}
DURATION=${DURATION:-20}
TOP=${TOP:-8}

if [[ -z "${INSTRUCTIVE_HOME:-}" || ! -x "$INSTRUCTIVE_HOME/bin/instructive" ]]; then
    echo "error: set INSTRUCTIVE_HOME to instructive's tool directory (bin/instructive, lib/*.jar)" >&2
    exit 2
fi
[[ -f "$FILE" ]] || { echo "error: no such file: $FILE" >&2; exit 2; }
[[ -f "$JAR" ]] || { echo "error: no $JAR; build it with ./mvnw package -DskipTests -DskipShade=false -pl performance -am" >&2; exit 2; }
INSTRUCTIVE="$INSTRUCTIVE_HOME/bin/instructive"
mkdir -p "$(dirname "$REC")"
rm -f "$REC"

# scan for warmup + recording + a margin, so the JVM outlives the recording
java -XX:+EnableDynamicAgentLoading --enable-native-access=ALL-UNNAMED -cp "$JAR" \
    "$(dirname "$0")/InstructiveScan.java" "$FILE" $((WARMUP + DURATION + 5)) &
SCAN=$!
trap 'kill $SCAN 2>/dev/null || true' EXIT

sleep "$WARMUP"
"$INSTRUCTIVE" record "$SCAN" --duration "${DURATION}s" --output "$REC" --detach
wait "$SCAN"
trap - EXIT

"$INSTRUCTIVE" hotspots "$REC" --top "$TOP"
echo
echo "recording: $REC"
echo "next:      $INSTRUCTIVE profile $REC <rank>   |   $INSTRUCTIVE gantt $REC <rank> -o loop.html"
