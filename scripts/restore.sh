#!/usr/bin/env bash
# Restores a Q-AI backup made by scripts/backup.sh or backup.ps1 into the live database "qai" (+ data folders/volumes).
# Bash twin of scripts/restore.ps1; see that file and docs/OPERATIONS.md.
#
#   scripts/restore.sh (--path DIR | --latest) --force [--root DIR] [--files auto|host|container|none] [--no-safety-dump]
#
# Verifies manifest hashes, refuses without --force or while the compose backend runs, takes a safety dump of the
# current database into <root>/pre-restore-<stamp>/, drops + recreates "qai", loads the dump, checks Flyway version
# and row counts, then restores the archives (host folders are moved aside to <folder>.pre-restore-<stamp>).
set -euo pipefail
# shellcheck source=lib/backup-common.sh
. "$(dirname "$0")/lib/backup-common.sh"

ROOT_ARG="" BACKUP_PATH="" LATEST=0 FILES=auto FORCE=0 SAFETY=1
while [ $# -gt 0 ]; do
  case "$1" in
    --path) BACKUP_PATH=$2; shift 2 ;;
    --latest) LATEST=1; shift ;;
    --root) ROOT_ARG=$2; shift 2 ;;
    --files) FILES=$2; shift 2 ;;
    --force) FORCE=1; shift ;;
    --no-safety-dump) SAFETY=0; shift ;;
    -h|--help) sed -n '2,9p' "$0"; exit 0 ;;
    *) die "Unknown option $1" ;;
  esac
done
case "$FILES" in auto|host|container|none) ;; *) die "--files must be auto, host, container or none" ;; esac
require_tools
ROOT=$(backup_root "$ROOT_ARG")

if [ "$LATEST" -eq 1 ]; then
  BACKUP_PATH=""
  for name in $(ls -1 "$ROOT" | grep -E "$BACKUP_NAME_RE" | sort -r); do
    if [ -f "$ROOT/$name/manifest.json" ]; then BACKUP_PATH="$ROOT/$name"; break; fi
  done
  [ -n "$BACKUP_PATH" ] || die "No backups found in $ROOT"
fi
[ -n "$BACKUP_PATH" ] || die "Give --path <backup folder> or --latest."
DIR=$(cd "$BACKUP_PATH" && pwd)
MANIFEST="$DIR/manifest.json"

check_manifest_hashes "$DIR"
[ "$(jq -r '.verification.ok // "unknown"' "$MANIFEST")" != false ] ||
  warn "This backup FAILED its restore check when it was taken (see manifest.json verification)."
EXPECTED_FLYWAY=$(jq -r '.database.flywayVersion // ""' "$MANIFEST")
echo "Backup $DIR: created $(jq -r '.createdAt' "$MANIFEST"), Flyway version $EXPECTED_FLYWAY, files mode $(jq -r '.filesMode' "$MANIFEST")"

[ "$FORCE" -eq 1 ] || die "Restore REPLACES database '$LIVE_DB' and the data folders. Re-run with --force to proceed."
if compose_backend_running; then
  die "The compose backend is running. Stop it first: docker compose --profile app stop frontend backend ai-engine automation-engine"
fi
PORT=$(dotenv SERVER_PORT 8080)
if (exec 3<>"/dev/tcp/127.0.0.1/$PORT") 2>/dev/null; then
  warn "Something listens on port $PORT (host backend?). Stop the backend and workers (scripts/stop.sh) - writes during the restore would be lost or inconsistent."
fi

CONTAINER=$(mysql_container)
STAMP=$(date -u +%Y%m%d-%H%M%S)
if [ "$SAFETY" -eq 1 ]; then
  mkdir -p "$ROOT/pre-restore-$STAMP"
  export_dump "$CONTAINER" "$LIVE_DB" "$ROOT/pre-restore-$STAMP/qai.sql.gz"
  echo "Safety dump of the current database: $ROOT/pre-restore-$STAMP/qai.sql.gz"
fi

echo "Restoring database '$LIVE_DB'..."
mysql_query "$CONTAINER" "DROP DATABASE IF EXISTS \`$LIVE_DB\`" >/dev/null
mysql_query "$CONTAINER" "CREATE DATABASE \`$LIVE_DB\` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci" >/dev/null
import_dump "$CONTAINER" "$DIR/$(jq -r '.database.dump' "$MANIFEST")" "$LIVE_DB"

RESTORED_FLYWAY=$(flyway_version "$CONTAINER" "$LIVE_DB")
[ "$RESTORED_FLYWAY" = "$EXPECTED_FLYWAY" ] ||
  die "Flyway version after restore is $RESTORED_FLYWAY, manifest says $EXPECTED_FLYWAY."
if [ "$(jq -r 'has("tableRowCounts")' "$MANIFEST")" = true ]; then
  actual=$(table_row_counts "$CONTAINER" "$LIVE_DB")
  expected=$(jq -r '.tableRowCounts | to_entries | sort_by(.key) | .[] | "\(.key)\t\(.value)"' "$MANIFEST")
  [ "$actual" = "$expected" ] || die "Row counts after restore differ from the manifest: $(diff <(echo "$expected") <(echo "$actual") | grep '^[<>]' | tr '\n' ' ')"
  echo "Database restored: $(echo "$actual" | grep -c .) tables, row counts match the manifest, Flyway version $RESTORED_FLYWAY."
else
  warn "Manifest has no row counts (backup was not verified); only the Flyway version was checked."
fi

[ "$FILES" != auto ] || FILES=$(jq -r '.filesMode // "none"' "$MANIFEST")
if [ "$FILES" != none ]; then
  while IFS=$'\t' read -r kind path; do
    file="$DIR/$path"
    if [ "$FILES" = host ]; then
      target=$(host_data_folders | awk -F'\t' -v k="$kind" '$1 == k { print $2 }')
      if [ -z "$target" ]; then warn "No host folder configured for '$kind'; skipped."; continue; fi
      if [ -e "$target" ]; then
        mv "$target" "$target.pre-restore-$STAMP"
        echo "Moved existing $target to $target.pre-restore-$STAMP"
      fi
      mkdir -p "$target"
      tar -xzf "$file" -C "$target"
      echo "Restored $kind into $target"
    else
      volume=$(container_volumes | awk -F'\t' -v k="$kind" '$1 == k { print $2 }')
      if [ -z "$volume" ]; then warn "Archive '$kind' is not a container volume; use --files host."; continue; fi
      if ! volume_exists "$volume"; then
        docker volume create --label "com.docker.compose.project=$(compose_project)" --label "com.docker.compose.volume=$kind" "$volume" >/dev/null
      fi
      docker run --rm --entrypoint sh -v "$volume:/dst" -v "$(dirname "$file"):/backup:ro" "$(helper_image "$CONTAINER")" \
        -c "find /dst -mindepth 1 -delete && tar -xzf /backup/$(basename "$file") --numeric-owner -C /dst"
      echo "Restored volume $volume"
    fi
  done < <(jq -r '.archives[]? | [.kind, .path] | @tsv' "$MANIFEST")
fi
echo "RESTORE COMPLETE. Start the stack again (scripts/start.sh or docker compose --profile app up -d)."
