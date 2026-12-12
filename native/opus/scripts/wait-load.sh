#!/bin/bash
# Wait until load1 < threshold (default 15). Log waits.
# Prefer the registered load entry (os.getloadavg); fall back to /proc when needed.
set -euo pipefail
THRESH=${1:-15}
LOG=${2:-./load-wait.log}
mkdir -p "$(dirname "$LOG")"
while true; do
  load1=$(python3 -c 'import os; print(os.getloadavg()[0])')
  ts=$(date -u +%Y-%m-%dT%H:%M:%SZ)
  echo "$ts load1=$load1 thresh=$THRESH" | tee -a "$LOG"
  awk -v l="$load1" -v t="$THRESH" 'BEGIN{ exit (l+0 < t+0) ? 0 : 1 }' && exit 0
  sleep 60
done
