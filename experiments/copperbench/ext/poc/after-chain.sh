#!/usr/bin/env bash
D="$(cd "$(dirname "$0")" && pwd)"
while pgrep -f "^bash chain.sh" >/dev/null; do sleep 20; done
bash "$D/extra.sh"
