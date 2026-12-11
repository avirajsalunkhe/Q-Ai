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

aes_key() { head -c 32 /dev/urandom | base64 | tr -d '\n'; } # standard base64 of 32 bytes (QAI_MASTER_KEY)
generate() {
  case "$1" in
    MYSQL_ROOT_PASSWORD|QAI_DB_PASSWORD|QAI_REDIS_PASSWORD) secret ;;
    QAI_INTERNAL_TOKEN|QAI_JWT_SECRET|QAI_METRICS_TOKEN) secret 48 ;;
    QAI_MASTER_KEY) aes_key ;;
    QAI_BOOTSTRAP_ADMIN_PASSWORD|QAI_GRAFANA_ADMIN_PASSWORD) secret 18 ;;
    QAI_S3_DEV_SECRET_KEY) secret ;;
    *) return 1 ;;
  esac
}

if [ ! -f .env ]; then
  : > .env
  chmod 600 .env
  while IFS= read -r line || [ -n "$line" ]; do
    key="${line%%=*}"
    if [[ "$line" =~ ^[A-Z0-9_]+=$ ]] && value="$(generate "$key")"; then
      printf '%s=%s\n' "$key" "$value" >> .env
    else
      printf '%s\n' "$line" >> .env
    fi
  done < .env.example
  echo ".env created with random secrets."
else
  # Never changes existing lines: only appends keys that are missing (e.g. added by a newer phase).
  added=""
  [ -n "$(tail -c 1 .env)" ] && printf '\n' >> .env
  while IFS= read -r line || [ -n "$line" ]; do
    [[ "$line" =~ ^[A-Z0-9_]+= ]] || continue
    key="${line%%=*}"
    grep -q "^${key}=" .env && continue
    if value="$(generate "$key")"; then :; else value="${line#*=}"; fi
    printf '%s=%s\n' "$key" "$value" >> .env
    added="$added $key"
  done < .env.example
  if [ -n "$added" ]; then echo ".env exists: appended missing keys (existing values unchanged):$added"; else echo ".env exists: left unchanged."; fi
fi
echo "Bootstrap administrator: QAI_BOOTSTRAP_ADMIN_EMAIL / QAI_BOOTSTRAP_ADMIN_PASSWORD in .env (change the password after first sign-in)."

mkdir -p workspace/storage
npm ci --no-audit --no-fund
npm run build -w @qai/contracts -w @qai/worker-runtime
if [ "${SKIP_BROWSERS:-0}" != "1" ]; then
  npm run browsers:install -w @qai/automation-engine
fi
(cd backend && chmod +x mvnw && ./mvnw -B -q dependency:go-offline)

echo "Setup complete. Next: scripts/start.sh"
