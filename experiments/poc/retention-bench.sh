#!/bin/bash
# Selective retention of learned nogoods across fact retraction: timing comparison on coloring with edge rotation.
# Usage: retention-bench.sh <V> <E> <shots> <cap-sec> <seed>...
# Variants (identical edit sequence per seed; the rotate edits do not depend on the models found):
#   rebuilt    fresh solve per shot
#   dropall    session, all learned nogoods dropped at every retraction (current behaviour)
#   selective  session, only learned nogoods that depend on a retracted fact are dropped
#   guided     dropall + previous-model guidance (truth values of the last answer set until the first conflict)
#   sel+guided selective + previous-model guidance
# ROTATION=grow gives the add-only workload (there dropall and selective coincide).
# Prerequisite: ./gradlew :alpha-cli-app:installDist
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
CP="$ROOT/alpha-cli-app/build/install/alpha-cli-app/lib/*"
V=$1; E=$2; SHOTS=$3; CAP=$4; shift 4
ROT=${ROTATION:-rotate}
run() { # extra JVM flags...
	java -Xmx8g "$@" -Dcoloring.rotation=$ROT -cp "$CP" at.ac.tuwien.kr.alpha.app.examples.IncrementalColoringBenchmark $V $E $SHOTS $SEED $CAP 2>&1
}
printf "%-6s %10s %10s %10s %10s %11s   %s\n" seed rebuilt dropall selective guided sel+guided "(seconds; * = a shot hit the cap)"
for SEED in "$@"; do
	OUT=$(run -Dalpha.session.retention=dropall)
	D=$(echo "$OUT" | awk '/total live:/ {print $3}' | tr -d s); DT=$(echo "$OUT" | grep -c "live: .*timed out")
	B=$(echo "$OUT" | awk '/total batch:/ {print $3}' | tr -d s); BT=$(echo "$OUT" | grep -c "batch shot.*TIMEOUT")
	OUT=$(run -Dcoloring.skipBatch=true -Dalpha.session.retention=selective)
	S=$(echo "$OUT" | awk '/total live:/ {print $3}' | tr -d s); ST=$(echo "$OUT" | grep -c "live: .*timed out")
	OUT=$(run -Dcoloring.skipBatch=true -Dalpha.session.retention=dropall -Dalpha.session.modelGuidance=first)
	G=$(echo "$OUT" | awk '/total live:/ {print $3}' | tr -d s); GT=$(echo "$OUT" | grep -c "live: .*timed out")
	OUT=$(run -Dcoloring.skipBatch=true -Dalpha.session.retention=selective -Dalpha.session.modelGuidance=first)
	U=$(echo "$OUT" | awk '/total live:/ {print $3}' | tr -d s); UT=$(echo "$OUT" | grep -c "live: .*timed out")
	m() { [ "$1" -gt 0 ] && echo "*" || echo ""; }
	printf "%-6s %10s %10s %10s %10s %11s\n" $SEED "$B$(m $BT)" "$D$(m $DT)" "$S$(m $ST)" "$G$(m $GT)" "$U$(m $UT)"
done
