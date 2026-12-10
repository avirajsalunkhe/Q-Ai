#!/usr/bin/env bash
# Starts the local stack. Default: MySQL + Redis in Docker, backend and workers as host processes
# (logs/<name>.log, logs/<name>.pid).  --infra-only: only MySQL + Redis.  --containers: everything in Docker.
set -euo pipefail
cd "$(dirname "$0")/.."
[ -f .env ] || { echo ".env missing. Run scripts/setup.sh first." >&2; exit 1; }
TIMEOUT=${TIMEOUT:-180}
BACKEND_PORT=$(grep -E '^SERVER_PORT=' .env | cut -d= -f2- | tr -d '[:space:]')
BACKEND_PORT=${BACKEND_PORT:-8080}

port_busy() { (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null; }

wait_http() {
  local url=$1 deadline=$((SECONDS + $2))
  until curl -fsS "$url" >/dev/null 2>&1; do
    [ $SECONDS -lt $deadline ] || { echo "Timed out waiting for $url" >&2; exit 1; }
    sleep 2
  done
}

if [ "${1:-}" = "--containers" ]; then
  docker compose --profile app up -d --build --wait --wait-timeout "$TIMEOUT"
  exit 0
fi

docker compose up -d --wait --wait-timeout "$TIMEOUT" mysql redis
echo "MySQL and Redis are healthy."
[ "${1:-}" = "--infra-only" ] && exit 0

mkdir -p logs
npm run build -w @qai/contracts -w @qai/worker-runtime -w @qai/ai-engine -w @qai/automation-engine >/dev/null

# Fail fast instead of mistaking another application on the port for the backend.
for port in "$BACKEND_PORT" 8091 8092; do
  if port_busy "$port"; then
    echo "Port $port is already in use. Stop that process, or set SERVER_PORT and QAI_BACKEND_URL in .env." >&2
    exit 1
  fi
done

(cd backend && nohup ./mvnw -B -q spring-boot:run > ../logs/backend.log 2>&1 & echo $! > ../logs/backend.pid)
wait_http "http://localhost:$BACKEND_PORT/actuator/health/readiness" "$TIMEOUT"
echo "Backend ready on http://localhost:$BACKEND_PORT"

for svc in ai-engine automation-engine; do
  (cd "$svc" && nohup node --env-file=../.env dist/main.js > "../logs/$svc.log" 2>&1 & echo $! > "../logs/$svc.pid")
done
wait_http http://localhost:8091/health/ready 60
wait_http http://localhost:8092/health/ready 60
echo "Workers ready. Frontend dev server: npm run dev -w @qai/frontend"
