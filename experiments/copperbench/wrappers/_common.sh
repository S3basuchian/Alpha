# Shared helpers for the copperbench benchmark wrappers.
# Sourced by run-<benchmark>.sh. Not executable on its own.
#
# Each wrapper is invoked by copperbench as:
#     bash <abs>/run-<benchmark>.sh <config-token> <instance-params...>
# where <config-token> is any configuration of the matrix (experiments/copperbench/matrix):
#   alpha-rebuilt, the retention ladder alpha-nsonly | alpha-dropall | alpha-selective | alpha-completion | alpha-mss,
#   clingo-rebuilt, clingo-mss, dlv2-rebuilt, idlv2, proasp, and the encodings proasp-selforbid (groundexp) and
#   clingo-mss-step-act (gardener). A wrapper given a configuration it cannot run exits 3 (UNSUPPORTED).
#
# The wrapper runs exactly ONE solver configuration for ONE instance and prints the
# solver's own "overall runtime" (summed over shots, matching the paper methodology,
# excluding JVM/gradle startup) as a single canonical line:
#     RESULT_SECONDS=<float>
# On a time-out (30 min wall) or mem-out (64 GB) the process is killed by runsolver before that line
# is printed, so its absence marks a Timeout/Memout cell (collect.py reads which cap was hit).

set -u

# Resolve the repository root from this file's absolute location:
#   <root>/experiments/copperbench/wrappers/_common.sh  ->  <root>
_COMMON_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$_COMMON_DIR/../../.." && pwd)"
EXAMPLES="$REPO_ROOT/examples"

# Built Alpha classpath (produced by `./gradlew :alpha-cli-app:installDist`, run by setup.sh).
INSTALL_LIB="$REPO_ROOT/alpha-cli-app/build/install/alpha-cli-app/lib/*"

# JVM options. The Java heap is sized to use the full node memory: -Xmx is generous but kept a few
# GB under the 64 GB runsolver mem cap (-XX:MaxRAM reflects the node RAM) so a genuine blow-up is
# caught by runsolver (Memout) rather than an early JVM OutOfMemoryError — collect.py classifies
# both as Memout. The headroom also leaves room for JVM non-heap/native and, in the clingo configs,
# the clingo subprocess. Override via JVM_XMX if needed.
JVM_XMX="${JVM_XMX:-60g}"
JVM_OPTS="-XX:MaxRAM=64000M -Xmx${JVM_XMX}"

# clingo binary + python interpreter (override on clusters with module-loaded tools).
CLINGO="${CLINGO:-clingo}"
PYTHON="${PYTHON:-python3}"

MAIN_PKG="at.ac.tuwien.kr.alpha.app.examples"

# announce <bench> <instance-label> — self-identifying lines the postprocessor keys on, so it
# never has to depend on copperbench's run-directory naming. Uses the wrapper's $CONFIG.
announce() { echo "RESULT_BENCH=$1"; echo "RESULT_CONFIG=${CONFIG_LABEL:-${CONFIG:-?}}"; echo "RESULT_INSTANCE=$2"; }

resolve_config() {
    CONFIG_LABEL="$CONFIG"
    case "$CONFIG" in
        # Retention ladder (alpha.session.retention; alpha-mss = the default, closedworld):
        #   alpha-nsonly      none        every learned nogood dropped at every shot (N_s only)
        #   alpha-dropall     dropall     learned nogoods kept across add-only shots, all dropped at a retraction
        #   alpha-selective   selective   at a retraction drop only those that depend on a retracted fact
        #   alpha-completion  completion  + keep completion nogoods (and what was learned through them) under their condition
        #   alpha-closedworld closedworld + keep foundedness nogoods likewise (== alpha-mss)
        alpha-dropall)     CONFIG="alpha-mss"; JVM_OPTS="$JVM_OPTS -Dalpha.session.retention=dropall" ;;
        alpha-selective)   CONFIG="alpha-mss"; JVM_OPTS="$JVM_OPTS -Dalpha.session.retention=selective" ;;
        alpha-completion)  CONFIG="alpha-mss"; JVM_OPTS="$JVM_OPTS -Dalpha.session.retention=completion" ;;
        alpha-closedworld) CONFIG="alpha-mss"; JVM_OPTS="$JVM_OPTS -Dalpha.session.retention=closedworld" ;;
    esac
}

# emit <seconds> — print the one canonical result line the postprocessor greps for.
emit() { echo "RESULT_SECONDS=$1"; }

# grab_seconds <label-regex> <logfile> — the sweep scripts' extractor: first "<n>.<n>s"
# following <label> in <logfile>, without the trailing 's'. Empty if absent.
grab_seconds() {
    grep -oE "$1[^0-9]*[0-9]+\.[0-9]+s" "$2" 2>/dev/null | grep -oE '[0-9]+\.[0-9]+' | head -1
}

# run_java <mainClassSimpleName> <args...> — run a built Alpha benchmark driver, streaming
# its output to stdout (captured into copperbench's stdout.log) and to a temp log we can grep.
# Sets JAVA_LOG to the temp path.
JAVA_LOG=""
run_java() {
    local main="$1"; shift
    JAVA_LOG="$(mktemp)"
    # shellcheck disable=SC2086
    java $JVM_OPTS ${JVM_EXTRA:-} -cp "$INSTALL_LIB" "$MAIN_PKG.$main" "$@" 2>&1 | tee "$JAVA_LOG"
}

die_unsupported() {
    echo "UNSUPPORTED: $*" >&2
    exit 3
}

# ---------------------------------------------------------------------------------------------------
# The other systems:
#   dlv2-rebuilt   fresh DLV2 2.1.2 process per shot          (ext/dlv2_rebuilt.py)
#   idlv2          one long-lived Incremental-DLV2 process     (ext/idlv2_driver.py)
#   proasp         ProASP compiled solver, one process/shot    (ext/proasp_bench.py)
# ---------------------------------------------------------------------------------------------------
EXT="$REPO_ROOT/experiments/copperbench/ext"
NSONLY_FLAG="-Dalpha.session.retention=none"
# External binaries; override per cluster. Defaults: the vendored copies (see paper/ijcai-server-runbook.md).
export DLV2="${DLV2:-$EXT/vendor/dlv2/dlv-2.1.2-linux-x86_64}"
export IDLV2_CMD="${IDLV2_CMD:-$EXT/vendor/FullIncr-LPNMR-Results/bin/incremental-dlv2}"
export PROASP_HOME="${PROASP_HOME:-$EXT/vendor/ProASP}"
# How to invoke the ProASP driver: natively by default; on a Mac "bash $EXT/proasp-docker.sh" (container).
PROASP_RUNNER="${PROASP_RUNNER:-$PYTHON $EXT/proasp_bench.py}"
# Job-local scratch for the ext drivers' temp files (ProASP copies its 160 MB tree here per run).
export EXT_TMPDIR="${EXT_TMPDIR:-${TMPDIR:-/tmp}}"
# Per-shot cap inside the ext drivers: just under runsolver's wall cap so runsolver stays the real limit.
export EXT_SHOT_TIMEOUT="${EXT_SHOT_TIMEOUT:-1790}"
export EXT_MEM_CAP_MB="${EXT_MEM_CAP_MB:-63000}"

# run_ext <logfile> <cmd...> — run an ext driver, tee its output; then emit RESULT_SECONDS only when
# every requested shot completed (RESULT_SHOTS_DONE=k/k). A partial run prints RESULT_UNFINISHED=1 so
# collect.py reports it as "Unfinished" rather than guessing Timeout/Memout.
run_ext() {
    local log="$1"; shift
    "$@" 2>&1 | tee "$log"
    local done secs
    done="$(grep -oE '^RESULT_SHOTS_DONE=[0-9]+/[0-9]+' "$log" | tail -1 | cut -d= -f2)"
    secs="$(grep -oE '^total [a-z0-9 -]+ time: [0-9.]+s' "$log" | tail -1 | grep -oE '[0-9.]+s$' | tr -d s)"
    # A groundexp forbid stream that runs out of elements before the last shot (dom < shots) is complete:
    # Alpha and clingo stop at the same point and report their time.
    local exhausted=""
    grep -qE '^\s*\((no selected element to forbid|empty selection: nothing to forbid)' "$log" \
        && ! grep -qE '^shot [0-9]+: [0-9.]+s (TIMEOUT|MEMOUT|ERROR)' "$log" && exhausted=1
    if [[ -n "$done" && ( "${done%/*}" == "${done#*/}" || -n "$exhausted" ) && -n "$secs" ]]; then
        emit "$secs"
    elif [[ -n "$done" ]]; then
        echo "RESULT_UNFINISHED=1"
    fi
}

# coloring_dump <rotation> <V> <E> <SHOTS> <SEED> [capSec] — run the Alpha coloring driver once (output hidden) to
# write each shot's full program to a fresh dump dir; sets DUMP. Every non-Alpha configuration of the three
# coloring domains replays these dumps, so all systems solve the identical sequence of programs.
DUMP=""
coloring_dump() {
    local rot="$1"; shift
    DUMP="$(mktemp -d "$EXT_TMPDIR/dump.XXXXXX")"
    JVM_EXTRA="-Dcoloring.rotation=$rot -DclingoDumpDir=$DUMP ${COLORING_DUMP_EXTRA:-}" run_java IncrementalColoringBenchmark "$@" >/dev/null
    [[ -n "$(ls "$DUMP")" ]] || { echo "no program dump produced" >&2; exit 1; }
}

# on_dumps <proasp-program-dir> — run the (non-Alpha) $CONFIG on the dumps in $DUMP and emit its result.
on_dumps() {
    local prog="$1" log secs
    log="$(mktemp)"
    case "$CONFIG" in
      clingo-rebuilt)
        "$PYTHON" "$EXAMPLES/coloring/clingo-coloring.py" "$DUMP" 2>&1 | tee "$log"
        secs="$(grab_seconds 'total clingo rebuilt time:' "$log")"; [[ -n "$secs" ]] && emit "$secs" ;;
      clingo-mss)
        "$PYTHON" "$EXAMPLES/coloring/clingo-coloring-mss.py" "$DUMP" 2>&1 | tee "$log"
        secs="$(grab_seconds 'total clingo MSS wall time \(incl. base setup\):' "$log")"; [[ -n "$secs" ]] && emit "$secs" ;;
      dlv2-rebuilt) run_ext "$log" "$PYTHON" "$EXT/dlv2_rebuilt.py" coloring "$DUMP" ;;
      idlv2)        run_ext "$log" "$PYTHON" "$EXT/idlv2_driver.py" coloring "$DUMP" ;;
      proasp)       run_ext "$log" $PROASP_RUNNER coloring "$prog" "$DUMP" ;;
      *) rm -f "$log"; die_unsupported "config $CONFIG" ;;
    esac
    rm -rf "$log" "$DUMP"
}
