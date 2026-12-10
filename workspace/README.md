# workspace/

Runtime data root for local development. **Nothing in this folder is committed**: `.gitignore` excludes everything except this README and `.gitkeep`.

The backend's `StorageService` writes here (setting `QAI_STORAGE_ROOT`, default `../workspace/storage` when the backend runs from `backend/`):

```
workspace/storage/
  .staging/                      in-flight writes, atomically moved into place
  projects/<projectId>/
    tmp-generation/              temporary generation files (only when QAI_TEMPORARY_ROOT is blank)
    repositories/                test repositories (only when QAI_REPOSITORIES_ROOT is blank)
    evidence/                    exploration evidence
    execution-artifacts/         screenshots, traces, videos, logs
    reports/                     rendered reports
    quarantine/                  rejected or suspicious files
    manifests/                   version manifests
  system/                        files not tied to a project (diagnostics)

workspace/projects/              QAI_REPOSITORIES_ROOT (Phase 7)
  .staging/                      staged repository trees, swapped in atomically
  <projectId>/
    tests/                       the active Playwright repository (playwright.config.ts, ui/, api/, ...)
    history/                     immutable content-addressed file versions (rollback, rebuild)
workspace/temporary/             QAI_TEMPORARY_ROOT (Phase 7)
  .staging/
  <runId>/                       one script generation run (owner-marked; never another project's)
    tests/                       the run's validated output before publication
```

See `docs/ARCHITECTURE.md` § Storage for the rules (path validation, project isolation, atomic publication).
