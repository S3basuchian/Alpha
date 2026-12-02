#!/usr/bin/env bash
# Run ext/proasp_bench.py inside the amd64 gcc:13 container (for non-Linux/x86 hosts such as an Apple
# Silicon laptop; x86 emulation is ~2x slower than native). The repository root is mounted at the SAME
# absolute path. ProASP must have been built in that container first:
#     docker run --rm --platform linux/amd64 -v "$PWD/experiments/copperbench/ext/vendor/ProASP":/p -w /p gcc:13 make
# Memory: DOCKER_MEM (default 7g) is a hard limit; a kill there is "exceeds 7 GB", not a 64 GB memout.
#
#   bash experiments/copperbench/ext/proasp-docker.sh groundexp experiments/copperbench/ext/proasp/groundexp examples/groundexp/instances/dom-12.lp 10
set -eu
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$HERE/../../.." && pwd)"
mkdir -p "$HERE/tmp"
exec docker run --rm -i --platform linux/amd64 --memory "${DOCKER_MEM:-7g}" --memory-swap "${DOCKER_MEM:-7g}" \
    -e EXT_TMPDIR="$HERE/tmp" -e EXT_SHOT_TIMEOUT="${EXT_SHOT_TIMEOUT:-1800}" -e PROASP_PLANS_OUT="${PROASP_PLANS_OUT:-}" \
    -v "$REPO_ROOT:$REPO_ROOT" -w "$REPO_ROOT" "${DOCKER_IMAGE:-gcc:13}" \
    python3 "$HERE/proasp_bench.py" "$@"
