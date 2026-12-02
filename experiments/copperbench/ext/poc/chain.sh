#!/usr/bin/env bash
# Run all PoC parts sequentially (re-runnable: finished runs are skipped).
D="$(cd "$(dirname "$0")" && pwd)"
bash "$D/a1.sh"; STAGE=a bash "$D/a2.sh"; STAGE=b bash "$D/a2.sh"; bash "$D/a3.sh"; bash "$D/a4.sh"; bash "$D/a5.sh"
echo CHAIN_DONE
