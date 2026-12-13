#!/usr/bin/env bash
# Stops everything started by run-demo.sh.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PIDS="$ROOT/target/demo-logs/pids"

if [[ -f "$PIDS" ]]; then
  while read -r pid; do
    if kill -0 "$pid" 2>/dev/null; then
      kill "$pid" 2>/dev/null || true
      echo "stopped $pid"
    fi
  done < "$PIDS"
  rm -f "$PIDS"
else
  echo "no pid file at $PIDS; falling back to pattern match"
  pkill -f 'tenedos-server-0.1.0-SNAPSHOT.jar' 2>/dev/null && echo "stopped proxy" || true
  pkill -f 'tenedos-demo-0.1.0-SNAPSHOT.jar' 2>/dev/null && echo "stopped demo backends" || true
fi
