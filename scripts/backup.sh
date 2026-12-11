#!/usr/bin/env bash
# Backs up Q-AI (MySQL database "qai" + storage/repository files) and proves the backup restores.
# Bash twin of scripts/backup.ps1 (same layout and manifest.json); see that file and docs/OPERATIONS.md.
#
#   scripts/backup.sh [--root DIR] [--keep N] [--files auto|host|container|none] [--skip-verify]
#   scripts/backup.sh --verify [--path DIR]        verify an existing backup (default: the newest)
#
# Output: <root>/qai-<yyyyMMdd-HHmmss>/ (UTC) with qai.sql.gz, files/*.tar.gz and manifest.json.
# Verification restores the dump into qai_restore_check, compares per-table row counts with the live "qai"
# database and drops the scratch database. Retention keeps the newest N backups (default QAI_BACKUP_KEEP or 7).
set -euo pipefail
# shellcheck source=lib/backup-common.sh
. "$(dirname "$0")/lib/backup-common.sh"

ROOT_ARG="" KEEP="" FILES=auto VERIFY_ONLY=0 VERIFY_PATH="" SKIP_VERIFY=0
while [ $# -gt 0 ]; do
  case "$1" in
    --root) ROOT_ARG=$2; shift 2 ;;
    --keep) KEEP=$2; shift 2 ;;
    --files) FILES=$2; shift 2 ;;
    --verify) VERIFY_ONLY=1; shift ;;
    --path) VERIFY_PATH=$2; shift 2 ;;
    --skip-verify) SKIP_VERIFY=1; shift ;;
    -h|--help) sed -n '2,10p' "$0"; exit 0 ;;
    *) die "Unknown option $1" ;;
  esac
done
case "$FILES" in auto|host|container|none) ;; *) die "--files must be auto, host, container or none" ;; esac
require_tools
ROOT=$(backup_root "$ROOT_ARG")
KEEP=${KEEP:-$(dotenv QAI_BACKUP_KEEP 7)}

list_backups() { # newest first
  [ -d "$ROOT" ] || return 0
  local name
  for name in $(ls -1 "$ROOT" | grep -E "$BACKUP_NAME_RE" | sort -r); do
    [ -f "$ROOT/$name/manifest.json" ] && echo "$name"
  done
  return 0
}

SCRATCH_CONTAINER=""
drop_scratch() {
  [ -n "$SCRATCH_CONTAINER" ] || return 0
  mysql_query "$SCRATCH_CONTAINER" "DROP DATABASE IF EXISTS \`$SCRATCH_DB\`" >/dev/null
  echo "Scratch database $SCRATCH_DB dropped."
  SCRATCH_CONTAINER=""
}

# verify_backup DIR: sets VERIFY_OK=true|false (restored copy matches the live database) and records the result in
# manifest.json. Returns 0 so that set -e stays effective inside (a function used as an if condition ignores it).
VERIFY_OK=false
verify_backup() {
  local dir=$1 c work restored_flyway expected_flyway mismatches tables total ok counts_json mism_json started
  echo "Verifying $dir"
  check_manifest_hashes "$dir"
  c=$(mysql_container)
  work=$(mktemp -d)
  SCRATCH_CONTAINER=$c
  trap "drop_scratch; rm -rf '$work'" EXIT
  mysql_query "$c" "DROP DATABASE IF EXISTS \`$SCRATCH_DB\`" >/dev/null
  mysql_query "$c" "CREATE DATABASE \`$SCRATCH_DB\` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci" >/dev/null
  started=$(date +%s)
  import_dump "$c" "$dir/$(jq -r '.database.dump' "$dir/manifest.json")" "$SCRATCH_DB"
  echo "Dump restored into $SCRATCH_DB in $(($(date +%s) - started))s"
  table_row_counts "$c" "$SCRATCH_DB" > "$work/restored.tsv"
  table_row_counts "$c" "$LIVE_DB" > "$work/live.tsv"
  restored_flyway=$(flyway_version "$c" "$SCRATCH_DB")
  drop_scratch
  trap "rm -rf '$work'" EXIT

  awk -F'\t' 'NR==FNR { b[$1]=$2; next } { l[$1]=$2 }
    END { for (t in b) if (!(t in l) || b[t] != l[t]) print t "\t" b[t] "\t" ((t in l) ? l[t] : "");
          for (t in l) if (!(t in b)) print t "\t\t" l[t] }' "$work/restored.tsv" "$work/live.tsv" | sort > "$work/mismatch.tsv"
  mismatches=$(wc -l < "$work/mismatch.tsv" | tr -d ' ')
  tables=$(wc -l < "$work/restored.tsv" | tr -d ' ')
  total=$(awk -F'\t' '{ s += $2 } END { print s + 0 }' "$work/restored.tsv")
  expected_flyway=$(jq -r '.database.flywayVersion // ""' "$dir/manifest.json")
  ok=true
  { [ "$mismatches" -eq 0 ] && [ "$tables" -gt 0 ] && [ "$restored_flyway" = "$expected_flyway" ]; } || ok=false

  echo "Row counts: $tables tables, $total rows in backup, $mismatches table(s) differ from live '$LIVE_DB'."
  while IFS=$'\t' read -r t b l; do warn "  $t: backup=${b:-missing} live=${l:-missing}"; done < "$work/mismatch.tsv"
  [ "$mismatches" -eq 0 ] || warn "Differences can come from writes after the dump; verify again with the backend and workers stopped."
  [ "$restored_flyway" = "$expected_flyway" ] || warn "Flyway version in restored copy ($restored_flyway) differs from manifest ($expected_flyway)."

  counts_json=$(jq -Rn '[inputs | split("\t") | {(.[0]): (.[1] | tonumber)}] | add // {}' < "$work/restored.tsv")
  mism_json=$(jq -Rn '[inputs | split("\t") | {table: .[0], backup: (if .[1] == "" then null else (.[1] | tonumber) end),
    live: (if .[2] == "" then null else (.[2] | tonumber) end)}]' < "$work/mismatch.tsv")
  jq --argjson counts "$counts_json" --argjson mism "$mism_json" --argjson ok "$ok" --arg at "$(date -u +%Y-%m-%dT%H:%M:%SZ)" \
    --arg scratch "$SCRATCH_DB" --argjson tables "$tables" --argjson total "$total" --arg fw "$restored_flyway" \
    '.verification = {verifiedAt: $at, ok: $ok, scratchDatabase: $scratch, tables: $tables, totalRows: $total,
      restoredFlyway: $fw, mismatchesVsLive: $mism} | .tableRowCounts = $counts' \
    "$dir/manifest.json" > "$work/manifest.json"
  mv "$work/manifest.json" "$dir/manifest.json"
  rm -rf "$work"
  trap - EXIT
  VERIFY_OK=$ok
}

if [ "$VERIFY_ONLY" -eq 1 ]; then
  if [ -z "$VERIFY_PATH" ]; then
    latest=$(list_backups | head -n 1)
    [ -n "$latest" ] || die "No backups found in $ROOT"
    VERIFY_PATH="$ROOT/$latest"
  fi
  verify_backup "$(cd "$VERIFY_PATH" && pwd)"
  if [ "$VERIFY_OK" = true ]; then echo "VERIFICATION PASSED"; exit 0; fi
  echo "VERIFICATION FAILED"; exit 2
fi

# ---- Create a backup ---------------------------------------------------------------------------------------------
CONTAINER=$(mysql_container)
DIR="$ROOT/qai-$(date -u +%Y%m%d-%H%M%S)"
[ ! -e "$DIR" ] || die "$DIR already exists"
mkdir -p "$DIR/files"
STARTED=$(date +%s)
BACKUP_DONE=0
remove_partial() { [ "$BACKUP_DONE" -eq 1 ] || { rm -rf "$DIR"; echo "Backup failed; incomplete folder removed." >&2; }; }
trap remove_partial EXIT

FLYWAY=$(flyway_version "$CONTAINER" "$LIVE_DB")
echo "Backing up database '$LIVE_DB' (Flyway version $FLYWAY) to $DIR"
export_dump "$CONTAINER" "$LIVE_DB" "$DIR/qai.sql.gz"

if [ "$FILES" = auto ]; then
  if compose_backend_exists; then FILES=container; else FILES=host; fi
fi
ARCHIVES="[]"
if [ "$FILES" = host ]; then
  while IFS=$'\t' read -r kind src; do
    if [ ! -d "$src" ]; then echo "Skipping $kind (folder does not exist)"; continue; fi
    tar -czf "$DIR/files/$kind.tar.gz" -C "$src" .
    ARCHIVES=$(jq -c --arg k "$kind" '. + [{kind: $k, path: ("files/" + $k + ".tar.gz")}]' <<< "$ARCHIVES")
    echo "Archived $kind folder"
  done < <(host_data_folders)
elif [ "$FILES" = container ]; then
  IMAGE=$(helper_image "$CONTAINER")
  while IFS=$'\t' read -r kind volume; do
    if ! volume_exists "$volume"; then echo "Skipping $kind (volume $volume does not exist)"; continue; fi
    exclude=()
    [ "$kind" = workspace-data ] && exclude=(--exclude=./temporary)
    docker run --rm --entrypoint tar -v "$volume:/src:ro" -v "$DIR/files:/backup" "$IMAGE" \
      -czf "/backup/$kind.tar.gz" --numeric-owner "${exclude[@]}" -C /src .
    # The helper container writes through a bind mount resolved by the Docker engine: if $DIR is not visible to the
    # engine (backup.sh running inside another container), nothing arrives here. Never record an archive that is absent.
    [ -s "$DIR/files/$kind.tar.gz" ] ||
      die "Archive of volume $volume was not written to $DIR/files (run backup.sh on the Docker host, with --root on a host path)"
    ARCHIVES=$(jq -c --arg k "$kind" '. + [{kind: $k, path: ("files/" + $k + ".tar.gz")}]' <<< "$ARCHIVES")
    echo "Archived volume $volume"
  done < <(container_volumes)
fi

FILE_ENTRIES=$(cd "$DIR" && find . -type f ! -name manifest.json | sed 's|^\./||' | sort | while read -r f; do
  jq -n --arg p "$f" --argjson b "$(wc -c < "$f" | tr -d ' ')" --arg s "$(sha256_of "$f")" '{path: $p, bytes: $b, sha256: $s}'
done | jq -s '.')
jq -n --arg at "$(date -u +%Y-%m-%dT%H:%M:%SZ)" --arg fw "$FLYWAY" --arg img "$(helper_image "$CONTAINER")" \
  --arg mode "$FILES" --argjson archives "$ARCHIVES" --argjson files "$FILE_ENTRIES" \
  '{format: 1, createdAt: $at, database: {name: "qai", dump: "qai.sql.gz", flywayVersion: $fw, mysqlImage: $img},
    filesMode: $mode, archives: $archives, files: $files}' > "$DIR/manifest.json"
BACKUP_DONE=1
trap - EXIT
echo "Backup written: $DIR ($(du -sh "$DIR" | cut -f1), $(($(date +%s) - STARTED))s)"

if [ "$SKIP_VERIFY" -eq 1 ]; then
  warn "Verification skipped: run scripts/backup.sh --verify before relying on this backup."
else
  verify_backup "$DIR"
  if [ "$VERIFY_OK" != true ]; then
    echo "VERIFICATION FAILED: backup kept, retention not applied."
    exit 2
  fi
  echo "VERIFICATION PASSED"
  copy_backup_offsite "$DIR"
fi

if [ "$KEEP" -gt 0 ]; then
  list_backups | tail -n +"$((KEEP + 1))" | while read -r old; do
    rm -rf "${ROOT:?}/$old"
    echo "Retention: removed $old (keeping newest $KEEP)"
  done
fi
