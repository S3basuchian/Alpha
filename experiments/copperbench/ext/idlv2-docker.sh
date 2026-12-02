#!/usr/bin/env bash
# Run the static x86-64 incremental-dlv2 binary inside an amd64 container (for non-Linux/x86 hosts, e.g.
# an Apple Silicon laptop: x86 emulation, ~2x slower than native). The repository root is mounted at the
# SAME absolute path, so every <load path=.../> the driver writes (EXT_TMPDIR must lie inside the repo,
# e.g. experiments/copperbench/ext/tmp) resolves identically inside the container. stdin/stdout/stderr are
# passed through (-i), so the interactive XML protocol works.
#
#   IDLV2_CMD="bash experiments/copperbench/ext/idlv2-docker.sh" python3 ext/idlv2_driver.py ...
#
# Memory: DOCKER_MEM (default 7g) is a hard container limit; an OOM kill shows up as rc 137 and must be
# reported as "exceeds <DOCKER_MEM>", NOT as a 64 GB memout.
set -eu
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$HERE/../../.." && pwd)"
BIN="${IDLV2_BIN:-$HERE/vendor/FullIncr-LPNMR-Results/bin/incremental-dlv2}"
exec docker run --rm -i --platform linux/amd64 --memory "${DOCKER_MEM:-7g}" --memory-swap "${DOCKER_MEM:-7g}" \
    -v "$REPO_ROOT:$REPO_ROOT" -w "$REPO_ROOT" "${DOCKER_IMAGE:-gcc:13}" "$BIN" "$@"
