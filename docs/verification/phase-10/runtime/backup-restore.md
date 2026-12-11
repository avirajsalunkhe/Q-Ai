# Runtime evidence: backup, verification and restore (bash twins on Linux)

Recorded: 2026-12-11 11:47–11:53 (IST)
Commit: 2c50fce plus the uncommitted archive-check fix in `scripts/backup.sh`, `scripts/backup.ps1` and
`scripts/lib/backup-common.{sh,ps1}`
Environment: `docker:29-cli` container (Alpine, GNU bash 5.3.9, jq 1.8.2, docker client 29.10.2) driving the host's
Docker engine 29.9.3 through its socket; live dev stack (MySQL 8.4.13, Flyway version 18).
Requirement: Phase 10 item 7, "backup and restore (verified)". The bash twins had never been run before this audit.

## Runs

| Step | Command (inside the container) | Result |
|---|---|---|
| A | `scripts/backup.sh --root /backups/host --files host --keep 2` | dump + `storage` and `repositories` archives (7.4 MB); manifest 3 files SHA-256 OK; dump restored into scratch DB `qai_restore_check`; 89 tables, 18 838 rows, 0 tables differ from live; **VERIFICATION PASSED** |
| B | container-mode backup with a root the engine cannot see | **defect found**: the manifest listed `files/storage-data.tar.gz` and `files/workspace-data.tar.gz`, neither file existed, and `--verify` still printed VERIFICATION PASSED (only `files[]` was hashed, not `archives[]`) |
| B (after fix) | `backup.sh --verify` on that incomplete backup | `ERROR: Archive files/storage-data.tar.gz is listed in the manifest but has no file entry with a SHA-256 (incomplete backup)`, exit 1 |
| B (after fix) | container-mode backup with an invisible root | `ERROR: Archive of volume qai_storage-data was not written to …`; incomplete folder removed; exit 1 |
| A (after fix) | `backup.sh --verify` on the host backup | Manifest OK: 3 files; **VERIFICATION PASSED**, exit 0 |
| B' | container-mode backup, root mounted at the engine-visible path, verification on, then `--verify` | manifest 3 files SHA-256 OK; 89 tables, 18 838 rows, 0 differ; **VERIFICATION PASSED** (twice) |
| C' | `COMPOSE_PROJECT_NAME=qai-restorecheck scripts/restore.sh --path <B'> --files container --force --no-safety-dump` (isolated compose project, MySQL started from the host with `QAI_DB_HOST_PORT=3317`) | Database restored: 89 tables, row counts match the manifest, Flyway version 18; volumes `qai-restorecheck_storage-data` and `qai-restorecheck_workspace-data` restored; **RESTORE COMPLETE** |
| C' check | SHA-256 of every file, live volume vs restored volume | storage-data: 70 files live, 70 restored, **IDENTICAL**; workspace-data: 69 / 69, **IDENTICAL** |

## Fix

Both twins now check, right after writing, that each archive exists and is non-empty, and refuse during verification
any archive listed in `archives[]` that has no hashed entry in `files[]`. A backup can no longer be reported verified
while part of its data is missing.

## Not covered here

The PowerShell twin's container-mode restore rehearsal was run in the earlier Phase 10 audit (89 tables match,
volumes byte-identical); its new archive check is exercised by the same manifest code as the bash twin and was
parse-checked, not rerun against an incomplete backup.

RESULT: PASS
