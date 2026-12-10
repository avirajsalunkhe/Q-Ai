#!/usr/bin/env bash
# Stops host processes started by start.sh and the Docker stack. --remove-volumes also deletes local data.
set -euo pipefail
cd "$(dirname "$0")/.."

for f in logs/*.pid; do
  [ -e "$f" ] || continue
  pid=$(cat "$f")
  # Terminate the process group first (mvnw spawns a JVM), then the process itself.
  pkill -TERM -P "$pid" 2>/dev/null || true
  kill -TERM "$pid" 2>/dev/null || true
  rm -f "$f"
  echo "Stopped $(basename "$f" .pid) (pid $pid)"
done

if [ "${1:-}" = "--remove-volumes" ]; then
  docker compose --profile app down --volumes
else
  docker compose --profile app down
fi
