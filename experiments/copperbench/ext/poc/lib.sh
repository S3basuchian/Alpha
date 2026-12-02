# Helpers for the laptop proof-of-concept runs (paper/ijcai-poc-results.md). Sourced by poc/*.sh.
# Every run is SEQUENTIAL; each command's full output goes to $LOGS/<name>.log and one ledger line
# (name, wall, load average at start/end, exit code) is appended to $LOGS/ledger.tsv.
set -u
POC_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
EXT="$(cd "$POC_DIR/.." && pwd)"
CB="$(cd "$EXT/.." && pwd)"
REPO_ROOT="$(cd "$CB/../.." && pwd)"
W="$CB/wrappers"
E="$REPO_ROOT/examples"
LOGS="${LOGS:-$EXT/poc-logs}"
mkdir -p "$LOGS"
LIB="$REPO_ROOT/alpha-cli-app/build/install/alpha-cli-app/lib/*"
PKG="at.ac.tuwien.kr.alpha.app.examples"
export JVM_XMX="${JVM_XMX:-16g}"
JAVA="java -XX:MaxRAM=30000M -Xmx$JVM_XMX"
NSONLY="-Dalpha.session.dropLearnedEveryShot=true"
# laptop: native arm64 DLV2, x86 binaries in the amd64 container
export DLV2="${DLV2:-$EXT/vendor/dlv2/dlv-2.1.2-arm64}"
export IDLV2_CMD="${IDLV2_CMD:-bash $EXT/idlv2-docker.sh}"
export PROASP_RUNNER="${PROASP_RUNNER:-bash $EXT/proasp-docker.sh}"
export TMPDIR="$EXT/tmp" EXT_TMPDIR="$EXT/tmp"
mkdir -p "$TMPDIR"

load1() { sysctl -n vm.loadavg 2>/dev/null | awk '{print $2}' || uptime | awk -F'averages?: ' '{print $2}' | cut -d, -f1; }

# run <name> <cmd...> — skip if the log already has a completion marker (re-runnable script).
run() {
    local name="$1"; shift
    local log="$LOGS/$name.log"
    if [[ -f "$log" ]] && grep -q '^POC_DONE' "$log"; then echo "skip $name (done)"; return 0; fi
    local l0 t0 rc
    l0="$(load1)"; t0=$(date +%s)
    echo "== $name: $*" | tee "$log"
    "$@" >> "$log" 2>&1; rc=$?
    local t1 l1
    t1=$(date +%s); l1="$(load1)"
    echo "POC_DONE rc=$rc wall=$((t1 - t0))s load_start=$l0 load_end=$l1" >> "$log"
    printf '%s\t%s\t%s\t%s\t%s\n' "$name" "$((t1 - t0))" "$l0" "$l1" "$rc" >> "$LOGS/ledger.tsv"
    echo "   $name rc=$rc $((t1 - t0))s load $l0->$l1"
}
