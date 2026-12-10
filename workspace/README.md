# workspace/

Runtime data root for local development. **Nothing in this folder is committed**: `.gitignore` excludes everything except this README and `.gitkeep`.

The backend's `StorageService` writes here (setting `QAI_STORAGE_ROOT`, default `../workspace/storage` when the backend runs from `backend/`):

```
workspace/storage/
  .staging/                      in-flight writes, atomically moved into place
  projects/<projectId>/
    tmp-generation/              temporary generation files
    repositories/                active test repositories
    evidence/                    exploration evidence
    execution-artifacts/         screenshots, traces, videos, logs
    reports/                     rendered reports
    quarantine/                  rejected or suspicious files
    manifests/                   version manifests
  system/                        files not tied to a project (diagnostics)
```

See `docs/ARCHITECTURE.md` § Storage for the rules (path validation, project isolation, atomic publication).
