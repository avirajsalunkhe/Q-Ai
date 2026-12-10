#!/usr/bin/env bash
# One-time local setup on Linux/macOS: checks prerequisites, creates .env with random secrets (never overwrites an
# existing .env), installs Node dependencies from the lock file, installs Chromium and pre-fetches Maven deps.
set -euo pipefail
cd "$(dirname "$0")/.."

need() { command -v "$1" >/dev/null 2>&1 || { echo "Missing prerequisite '$1'. $2" >&2; exit 1; }; }
secret() { head -c "${1:-32}" /dev/urandom | base64 | tr -d '=\n' | tr '+/' '-_'; }

need node "Install Node.js 24+."
need npm "npm ships with Node.js."
need java "Install a JDK 21 and set JAVA_HOME."
need docker "Install Docker and start the engine."
docker info >/dev/null 2>&1 || { echo "Docker engine is not running." >&2; exit 1; }
echo "java: $(java -version 2>&1 | head -n 1)"
echo "node: $(node --version)"

if [ -f .env ]; then
  echo ".env exists: left unchanged."
else
  sed -e "s|^MYSQL_ROOT_PASSWORD=$|MYSQL_ROOT_PASSWORD=$(secret)|" \
      -e "s|^QAI_DB_PASSWORD=$|QAI_DB_PASSWORD=$(secret)|" \
      -e "s|^QAI_REDIS_PASSWORD=$|QAI_REDIS_PASSWORD=$(secret)|" \
      -e "s|^QAI_INTERNAL_TOKEN=$|QAI_INTERNAL_TOKEN=$(secret 48)|" \
      .env.example > .env
  chmod 600 .env
  echo ".env created with random secrets."
fi

mkdir -p workspace/storage
npm ci --no-audit --no-fund
npm run build -w @qai/contracts -w @qai/worker-runtime
if [ "${SKIP_BROWSERS:-0}" != "1" ]; then
  npm run browsers:install -w @qai/automation-engine
fi
(cd backend && chmod +x mvnw && ./mvnw -B -q dependency:go-offline)

echo "Setup complete. Next: scripts/start.sh"
