#!/usr/bin/env bash
# Shared helpers for scripts/backup.sh and scripts/restore.sh (sourced). PowerShell twin: scripts/lib/backup-common.ps1.
# The MySQL root password is read from .env and handed to `docker exec` only through the MYSQL_PWD environment
# variable of that single command (`docker exec -e MYSQL_PWD` copies it); it never appears on a command line or in output.
# Requires: docker (compose v2), tar, gzip, jq, sha256sum or shasum.

QAI_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
COMPOSE=(docker compose -f "$QAI_ROOT/docker-compose.yml" --project-directory "$QAI_ROOT")
SCRATCH_DB=qai_restore_check
LIVE_DB=qai
BACKUP_NAME_RE='^qai-[0-9]{8}-[0-9]{6}$'

die() { echo "ERROR: $*" >&2; exit 1; }
warn() { echo "WARNING: $*" >&2; }

require_tools() {
  local t
  for t in docker tar jq; do command -v "$t" >/dev/null 2>&1 || die "$t is required"; done
  command -v sha256sum >/dev/null 2>&1 || command -v shasum >/dev/null 2>&1 || die "sha256sum or shasum is required"
}

# dotenv NAME DEFAULT: last value of NAME in .env (surrounding quotes removed), or DEFAULT when unset/blank.
dotenv() {
  local value=""
  if [ -f "$QAI_ROOT/.env" ]; then
    value=$(grep -E "^[[:space:]]*$1=" "$QAI_ROOT/.env" | tail -n 1 | cut -d= -f2- | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' -e 's/\r$//')
    value=${value#\"}; value=${value%\"}; value=${value#\'}; value=${value%\'}
  fi
  if [ -n "$value" ]; then echo "$value"; else echo "$2"; fi
}
dotenv_has() { [ -f "$QAI_ROOT/.env" ] && grep -qE "^[[:space:]]*$1=" "$QAI_ROOT/.env"; }

abs_path() { # abs_path PATH BASE: PATH made absolute against BASE (no need for the folder to exist)
  case "$1" in /*) echo "$1" ;; *) echo "$2/$1" ;; esac
}

mysql_container() {
  local id
  id=$("${COMPOSE[@]}" ps -q --status running mysql) || die "docker compose ps failed"
  [ -n "$id" ] || die 'The compose "mysql" service is not running (scripts/start.sh --infra-only).'
  echo "$id"
}
compose_backend_running() { [ -n "$("${COMPOSE[@]}" --profile app ps -q --status running backend)" ]; }
compose_backend_exists() { [ -n "$("${COMPOSE[@]}" --profile app ps -a -q backend)" ]; }

# with_mysql_pwd CMD...: runs CMD with MYSQL_PWD set for that command only.
with_mysql_pwd() {
  local pw
  pw=$(dotenv MYSQL_ROOT_PASSWORD "")
  [ -n "$pw" ] || die "MYSQL_ROOT_PASSWORD is not set in .env"
  MYSQL_PWD="$pw" "$@"
}

# mysql_query CONTAINER SQL [DATABASE]: tab-separated rows, no header.
mysql_query() {
  with_mysql_pwd docker exec -e MYSQL_PWD "$1" mysql -uroot --batch --skip-column-names \
    --default-character-set=utf8mb4 -e "$2" ${3:+"$3"}
}

assert_ident() { [[ $1 =~ ^[A-Za-z0-9_\$]+$ ]] || die "Unexpected identifier '$1'"; }

# table_row_counts CONTAINER DATABASE: "table<TAB>rows" per base table, sorted by name.
table_row_counts() {
  local c=$1 db=$2 tables t sql=""
  assert_ident "$db"
  tables=$(mysql_query "$c" "SELECT table_name FROM information_schema.tables WHERE table_schema='$db' AND table_type='BASE TABLE' ORDER BY table_name") || die "listing tables of $db failed"
  [ -n "$tables" ] || return 0
  for t in $tables; do
    assert_ident "$t"
    [ -n "$sql" ] && sql="$sql UNION ALL "
    sql="${sql}SELECT '$t', COUNT(*) FROM \`$db\`.\`$t\`"
  done
  mysql_query "$c" "$sql" | sort
}

# Latest successfully applied Flyway version (installed_rank order: MAX(version) would compare strings, '9' > '15').
flyway_version() {
  assert_ident "$2"
  mysql_query "$1" "SELECT version FROM \`$2\`.flyway_schema_history WHERE success=1 AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1"
}

sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi
}

# check_manifest_hashes DIR: every file listed in manifest.json exists and has the recorded SHA-256.
check_manifest_hashes() {
  local dir=$1 path expected actual n=0
  [ -f "$dir/manifest.json" ] || die "No manifest.json in $dir"
  while IFS=$'\t' read -r path expected; do
    [ -f "$dir/$path" ] || die "Backup file missing: $path"
    actual=$(sha256_of "$dir/$path")
    [ "$actual" = "$expected" ] || die "SHA-256 mismatch for $path (backup is corrupt or was modified)"
    n=$((n + 1))
  done < <(jq -r '.files[] | [.path, .sha256] | @tsv' "$dir/manifest.json")
  # Every archive must be one of the hashed files: an archive without a hash (or without a file) is never trusted.
  while IFS= read -r path; do
    die "Archive $path is listed in the manifest but has no file entry with a SHA-256 (incomplete backup)"
  done < <(jq -r '(.files | map(.path)) as $hashed | .archives[]?.path | select(. as $p | ($hashed | any(. == $p)) | not)' "$dir/manifest.json")
  echo "Manifest OK: $n file(s), SHA-256 verified."
}

# export_dump CONTAINER DATABASE DEST: consistent gzipped mysqldump copied out of the container.
export_dump() {
  local c=$1 db=$2 dest=$3 tmp rc=0
  assert_ident "$db"
  tmp="/tmp/qai-dump-$$-$RANDOM.sql"
  with_mysql_pwd docker exec -e MYSQL_PWD "$c" mysqldump -uroot --single-transaction --routines --triggers --hex-blob \
    --set-gtid-purged=OFF --no-tablespaces --default-character-set=utf8mb4 "--result-file=$tmp" "$db" || rc=$?
  if [ "$rc" -eq 0 ]; then docker exec "$c" gzip -f "$tmp" || rc=$?; fi
  if [ "$rc" -eq 0 ]; then docker cp "$c:$tmp.gz" "$dest" >/dev/null || rc=$?; fi
  docker exec "$c" rm -f "$tmp" "$tmp.gz"
  [ "$rc" -eq 0 ] || die "dump of $db failed"
}

# import_dump CONTAINER DUMPFILE DATABASE: loads a gzipped dump into an existing database.
import_dump() {
  local c=$1 file=$2 db=$3 tmp rc=0
  assert_ident "$db"
  tmp="/tmp/qai-import-$$-$RANDOM.sql.gz"
  docker cp "$file" "$c:$tmp" >/dev/null || die "docker cp (dump into container) failed"
  with_mysql_pwd docker exec -e MYSQL_PWD "$c" sh -c "gunzip -c $tmp | mysql -uroot --default-character-set=utf8mb4 $db" || rc=$?
  docker exec "$c" rm -f "$tmp"
  [ "$rc" -eq 0 ] || die "import into $db failed"
}

# host_data_folders: "kind<TAB>absolute path" for the host-run data folders (relative paths resolve from backend/).
host_data_folders() {
  local repos
  printf 'storage\t%s\n' "$(abs_path "$(dotenv QAI_STORAGE_ROOT ../workspace/storage)" "$QAI_ROOT/backend")"
  # Unset: application.yml default ../workspace/projects. Set but blank: repositories live under the storage root.
  if dotenv_has QAI_REPOSITORIES_ROOT; then repos=$(dotenv QAI_REPOSITORIES_ROOT ""); else repos=../workspace/projects; fi
  [ -n "$repos" ] && printf 'repositories\t%s\n' "$(abs_path "$repos" "$QAI_ROOT/backend")"
  printf 'git\t%s\n' "$(abs_path "$(dotenv QAI_GIT_EXPORT_ROOT ../workspace/git)" "$QAI_ROOT/backend")"
}

# container_volumes: "kind<TAB>volume" for the container-run data volumes (compose project "qai").
# Compose project name: COMPOSE_PROJECT_NAME overrides the file's "name: qai", as it does for docker compose itself.
compose_project() { echo "${COMPOSE_PROJECT_NAME:-qai}"; }

container_volumes() {
  printf 'storage-data\t%s_storage-data\n' "$(compose_project)"
  printf 'workspace-data\t%s_workspace-data\n' "$(compose_project)"
}

volume_exists() { docker volume ls -q | grep -qx "$1"; }

# The MySQL image is already present and ships tar + gzip, so no extra image is pulled.
helper_image() { docker inspect -f '{{.Config.Image}}' "$1"; }

backup_root() {
  local root=${1:-$(dotenv QAI_BACKUP_ROOT backups)}
  abs_path "$root" "$QAI_ROOT"
}

# Off-host copy of a verified backup to S3-compatible storage (QAI_BACKUP_S3_URI = s3://bucket/prefix), using the
# official AWS CLI image so nothing is installed on the host. Credentials travel only as environment variables.
AWS_CLI_IMAGE=amazon/aws-cli:2.43.7
# Process environment first (cron, CI), then .env.
setting() { if [ -n "${!1:-}" ]; then echo "${!1}"; else dotenv "$1" "$2"; fi; }
copy_backup_offsite() {
  local dir=$1 uri endpoint network target
  uri=$(setting QAI_BACKUP_S3_URI "")
  [ -n "$uri" ] || return 0
  [[ $uri =~ ^s3://[a-z0-9][a-z0-9.-]{1,61}[a-z0-9](/[A-Za-z0-9._/-]*)?$ ]] || die "QAI_BACKUP_S3_URI must look like s3://bucket/prefix"
  target="${uri%/}/$(basename "$dir")/"
  endpoint=$(setting QAI_BACKUP_S3_ENDPOINT "$(setting QAI_S3_ENDPOINT "")")
  network=$(setting QAI_BACKUP_S3_NETWORK "")
  local -a args=(run --rm -v "$dir:/backup:ro")
  [ -n "$network" ] && args+=(--network "$network")
  local AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_DEFAULT_REGION
  AWS_ACCESS_KEY_ID=$(setting QAI_BACKUP_S3_ACCESS_KEY_ID "$(setting QAI_S3_ACCESS_KEY_ID "")")
  AWS_SECRET_ACCESS_KEY=$(setting QAI_BACKUP_S3_SECRET_ACCESS_KEY "$(setting QAI_S3_SECRET_ACCESS_KEY "")")
  AWS_DEFAULT_REGION=$(setting QAI_S3_REGION us-east-1)
  export AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_DEFAULT_REGION
  [ -n "$AWS_ACCESS_KEY_ID" ] && args+=(-e AWS_ACCESS_KEY_ID -e AWS_SECRET_ACCESS_KEY)
  args+=(-e AWS_DEFAULT_REGION -e AWS_REQUEST_CHECKSUM_CALCULATION=when_required -e AWS_RESPONSE_CHECKSUM_VALIDATION=when_required)
  args+=("$AWS_CLI_IMAGE" s3 cp /backup "$target" --recursive --only-show-errors)
  [ -n "$endpoint" ] && args+=(--endpoint-url "$endpoint")
  docker "${args[@]}" || die "off-host copy to $target failed"
  echo "Off-host copy: $target"
}
