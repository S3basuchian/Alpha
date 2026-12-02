#!/usr/bin/env bash
# Ground explosion at ONE answer set per shot (maxAS=1) — the ProASP comparison benchmark (ext).
# ProASP's generated solver prints exactly one model, so its column is only comparable at maxAS=1; the Alpha
# and clingo columns of this benchmark are re-run at maxAS=1 for the same reason. Same args as run-groundexp.sh.
export GE_MAXAS=1 GE_BENCH_NAME=groundexp-1as
exec bash "$(cd "$(dirname "$0")" && pwd)/run-groundexp.sh" "$@"
