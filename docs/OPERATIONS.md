# Operations: deployment, backup and recovery

How to run Q-AI in production with Docker Compose, back it up, prove the backups restore, and recover. Local
development setup is in [SETUP.md](SETUP.md); the security model is in [SECURITY_MODEL.md](SECURITY_MODEL.md).

## 1. Deployment (compose profile `app`)

```powershell
scripts\setup.ps1                                   # once: creates .env with random secrets (never overwrites it)
docker compose --profile app up -d --build --wait   # or scripts\start.ps1 -Containers
```

`docker compose up -d` without a profile still starts only MySQL and Redis for host development.

### Services

| Service | Role | Networks | Published port | CPU / memory limit |
|---|---|---|---|---|
| `frontend` | Nginx: serves the SPA, reverse proxy for `/api` and `/actuator/health` | edge | `${QAI_FRONTEND_BIND_ADDRESS:-127.0.0.1}:${QAI_FRONTEND_HOST_PORT:-8088}` → 80 | 0.5 / 128M |
| `backend` | Spring Boot API, Flyway migrations on start | edge, app, data | none | 2 / 2G |
| `ai-engine` | AI worker (queue `ai`) | app | none | 1 / 512M |
| `automation-engine` | Playwright worker (discovery, scripts, execution) | app | none | 2 / 4G |
| `redis` | Redis Streams (notifications only) | app | `127.0.0.1:6379` (host development only) | 1 / 512M |
| `mysql` | MySQL 8.4 (authoritative state) | data | `127.0.0.1:3307` (host development only) | 2 / 2G |

- **Reverse proxy.** The `frontend` image *is* the Nginx reverse proxy (`infrastructure/docker/frontend.Dockerfile`,
  `infrastructure/nginx/`). It blocks `/internal/**` (worker API) and every actuator endpoint except health.
  Security headers (`X-Content-Type-Options`, `X-Frame-Options`, `Referrer-Policy`, `Permissions-Policy`, and
  `Strict-Transport-Security` on HTTPS) are set in `infrastructure/nginx/security-headers.conf`.
- **Network segmentation.** `edge` connects Nginx to the backend only; `app` connects backend, workers and Redis;
  `data` connects only the backend to MySQL. Workers cannot reach MySQL, and Nginx cannot reach Redis, MySQL or
  the workers. `app` is not `internal` because workers call AI providers and the applications under test.
- **Ports.** In the `app` profile only Nginx publishes a port. MySQL and Redis keep their loopback-only host ports
  so the host development workflow keeps working. **On a production host, remove them** with an override file, for
  example `docker-compose.prod.yml` (use `!reset` so the list is cleared, not merged):

  ```yaml
  services:
    mysql:
      ports: !reset []
    redis:
      ports: !reset []
  ```

  Then run `docker compose -f docker-compose.yml -f docker-compose.prod.yml --profile app up -d`. With no host port
  on MySQL you can also mark the `data` network `internal: true` in the override.
- **Restart and health.** Every service has `restart: unless-stopped` and a healthcheck (section 4). Container logs
  use the `json-file` driver with rotation (5 × 20 MB per container).
- **Resource limits** are `deploy.resources.limits`, which `docker compose` v2 applies without Swarm. Adjust them in
  an override file; keep `automation-engine` memory ≥ 2G per `QAI_BROWSER_MAX_CONTEXTS=4` (each browser context
  needs several hundred MB). The backend JVM uses 75 % of its container limit (`-XX:MaxRAMPercentage=75`).
- **Volumes.** `mysql-data`, `redis-data`, `storage-data` (artifacts, evidence) and `workspace-data` (published
  test repositories, Git export, temporary trees) are named volumes. Back up `mysql-data` through `scripts/backup`,
  never by copying the volume of a running server.
- **First start after upgrading this compose file.** Adding networks, limits and log rotation changes the MySQL and
  Redis container definitions, so the next `docker compose up -d` recreates them once. Data stays in the volumes.

### Smoke test against the container stack

Nginx hides `/internal/**`, which the smoke test needs, so run it from the compose `app` network:

```powershell
docker run --rm --network qai_app -e QAI_BACKEND_URL=http://backend:8080 -v "${PWD}:/work" `
  -v "${PWD}\packages\contracts:/work/node_modules/@qai/contracts" -w /work node:26-alpine `
  node --preserve-symlinks --env-file=.env scripts/smoke-test.mjs
```

The OpenAPI export step fails there by design (`prod` disables API docs); everything else must pass.

Worker registrations that stay STALE longer than `qai.jobs.worker-retention` (default 7 days) are deleted.

### Scaling workers

```powershell
docker compose --profile app up -d --scale automation-engine=3 --scale ai-engine=2
```

Workers have no `container_name` and no published ports, so replicas never conflict. Jobs are leased in MySQL, so
any number of replicas is safe; each replica has its own `WORKER_CONCURRENCY` and browser-context limit. Size the
host for `replicas × memory limit`. Running several backend replicas, behind a load balancer, is not covered by this
compose file.

### HTTPS termination

TLS is terminated in the `frontend` Nginx with `infrastructure/nginx/nginx-tls.conf.example`. It redirects HTTP to
HTTPS, enables TLS 1.2/1.3 and HSTS, and reuses the same routes and headers as the HTTP config. Certificates and keys
are never stored in this repository (`*.pem` and `*.key` are gitignored). Mount them from the host, for example from
Let's Encrypt or your PKI, in an override file:

```yaml
# docker-compose.tls.yml (keep it outside git or without secrets; it only references host paths)
services:
  frontend:
    ports: !override
      - "0.0.0.0:80:80"
      - "0.0.0.0:443:443"
    volumes:
      - ./infrastructure/nginx/nginx-tls.conf.example:/etc/nginx/conf.d/default.conf:ro
      - /etc/qai/certs:/etc/nginx/certs:ro   # fullchain.pem + privkey.pem
```

Edit `server_name` in a copy of the example first. Then set `QAI_COMPOSE_PUBLIC_BASE_URL=https://your.host` so the
activation and reset links in e-mails use HTTPS, and keep `QAI_COOKIE_SECURE=true`. A Content-Security-Policy is not
set yet. Add one only after testing it against the built SPA.

## 2. Secrets

- Secrets come only from `.env` (gitignored, created by `scripts/setup`) through compose `${...}` interpolation. Every
  key is documented in `.env.example`. Never put secrets in compose files, images or logs. On a server, keep `.env`
  readable by the deploying user only (`chmod 600 .env`).
- Rotation (restart the affected services afterwards):
  - `QAI_JWT_SECRET`: replace it. Every user is signed out.
  - `QAI_INTERNAL_TOKEN`: replace it and restart the backend and all workers together.
  - `QAI_DB_PASSWORD` / `MYSQL_ROOT_PASSWORD`: change the password in MySQL first (`ALTER USER`), then in `.env`.
    The `MYSQL_*` variables only take effect when the volume is first initialised.
  - `QAI_REDIS_PASSWORD`: change it in `.env` and recreate `redis`, the backend and the workers together.
  - `QAI_MASTER_KEY` (credential vault): set a new key and a new `QAI_MASTER_KEY_ID`, keep the old key as
    `QAI_VAULT_PREVIOUSKEYS_<OLDID>` until every stored secret has been rotated, then remove it (see `.env.example`).
  - `QAI_METRICS_TOKEN`: replace it and restart the backend and Prometheus together (scrapes fail with 401 between).
  - `QAI_MAIL_PASSWORD`, `QAI_S3_SECRET_ACCESS_KEY`, `QAI_BACKUP_S3_SECRET_ACCESS_KEY`: rotate at the provider, then
    update `.env` and restart the backend (the backup scripts read theirs on each run).
  - `QAI_GRAFANA_ADMIN_PASSWORD`: only applies when the Grafana volume is first created; afterwards change it in
    Grafana (or `grafana cli admin reset-admin-password` in the container).
- **Back up `QAI_MASTER_KEY` separately from the database backups**, for example in a password manager or HSM, with
  restricted access. Database backups contain only vault ciphertext. Without the matching master key (and any
  previous keys still in use), every stored credential is lost for good. `scripts/backup` deliberately does **not**
  copy `.env`.

## 3. Backup, verification, restore

### Backup

```powershell
scripts\backup.ps1                       # Windows / PowerShell 5.1+
scripts/backup.sh                        # Linux / macOS (needs jq)
```

Each run creates `<root>/qai-<yyyyMMdd-HHmmss>/` (UTC). The default root is `./backups` (gitignored), or
`QAI_BACKUP_ROOT`. A run contains:

| File | Content |
|---|---|
| `qai.sql.gz` | `mysqldump --single-transaction --routines --triggers --hex-blob` of `qai`, run through `docker exec` in the compose `mysql` container: a consistent InnoDB snapshot without stopping the application |
| `files/*.tar.gz` | Data files. **Host run**: `QAI_STORAGE_ROOT`, `QAI_REPOSITORIES_ROOT`, `QAI_GIT_EXPORT_ROOT` (same defaults as `application.yml`, relative to `backend/`). **Container run**: volumes `storage-data` and `workspace-data` (temporary trees excluded) |
| `manifest.json` | SHA-256 and size of every file, Flyway schema version, MySQL image, files mode, verification result and per-table row counts |

The MySQL root password is read from `.env` and passed only through the `MYSQL_PWD` environment variable of the
`docker exec` call. It is never on a command line or in output. `-Files auto|host|container|none` (`--files`)
chooses the data source. `auto` uses the volumes when a compose `backend` container exists, and host folders
otherwise. The database dump and the files are taken one after the other, not atomically. For a strictly matching
pair, stop the backend and workers during the backup.

### Verification (runs after every backup)

The backup is checked with a real restore. After the manifest hashes are rechecked, the dump is loaded into the
scratch database `qai_restore_check` on the same MySQL server. Its Flyway version is compared with the manifest,
and **every table's row count** is compared with the live `qai` database. Then the scratch database is dropped,
even when a step fails. The result is stored in `manifest.json` (`verification`, `tableRowCounts`). The script
prints `VERIFICATION PASSED`, or exits with code 2 and lists the tables that differ. Rows written after the dump
cause differences on a busy system. To verify again in a quiet window:

```powershell
scripts\backup.ps1 -Verify                       # newest backup
scripts\backup.ps1 -Verify -Path backups\qai-20261211-020000
```

The scratch database needs roughly as much free disk space as `qai`.

### Retention

After a successful, verified backup, only the newest `-Keep` / `--keep` backups (default `QAI_BACKUP_KEEP` or 7) are
kept. `0` disables pruning. A failed verification never prunes. Folders other than `qai-*` with a manifest are never
touched. These include `pre-restore-*` safety dumps, which you remove by hand once a restore is confirmed.
Schedule daily backups with Windows Task Scheduler or cron (for example `0 2 * * * /opt/qai/scripts/backup.sh`), and
keep a copy off the host: a backup on the same disk as the data does not protect against losing that disk.

### Off-host copy (S3-compatible)

Set `QAI_BACKUP_S3_URI=s3://bucket/prefix` (environment or `.env`) and every **verified** backup is copied to
`s3://bucket/prefix/qai-<timestamp>/` with the `amazon/aws-cli` image (no host install). Credentials default to
`QAI_S3_ACCESS_KEY_ID` / `QAI_S3_SECRET_ACCESS_KEY` (or `QAI_BACKUP_S3_*`), the endpoint to `QAI_S3_ENDPOINT`. The
endpoint must be reachable from a container: for the local dev server use `QAI_BACKUP_S3_NETWORK=qai_app` and
`QAI_BACKUP_S3_ENDPOINT=http://s3-dev:8333`. A failed upload fails the run (exit code 1) after the local backup was
written and verified. Give the backup bucket object versioning or an object lock, so an attacker with the backup
credentials cannot erase the history. To restore from the bucket, copy the folder back
(`aws s3 cp --recursive s3://bucket/prefix/qai-<timestamp>/ backups/qai-<timestamp>/`) and run `scripts/restore`; it
verifies every file against the manifest first.

With `QAI_STORAGE_BACKEND=s3`, evidence, execution artifacts, reports and manifests live in the bucket and are
**not** in the file archives. Protect them with bucket versioning or replication. The database backup still holds
their metadata, and repositories (local) are archived as before.

### Restore

```powershell
docker compose --profile app stop frontend backend ai-engine automation-engine   # or scripts\stop.ps1 for host runs (keep mysql running)
docker compose up -d mysql                                                          # MySQL must run
scripts\restore.ps1 -Path backups\qai-20261211-020000 -Force                        # or -Latest; bash: --path/--latest --force
docker compose --profile app up -d
```

`restore` does the following, in order:

1. Verifies the SHA-256 of every file listed in the manifest, and refuses a corrupt backup.
2. Refuses without `-Force` / `--force`, and refuses while the compose backend container runs. It warns when
   something listens on the host backend port.
3. Writes a safety dump of the current database to `<root>/pre-restore-<stamp>/` (skip with `-NoSafetyDump`).
4. Drops and recreates `qai`, then loads the dump. Grants for `qai.*` survive this in MySQL. It then checks the
   Flyway version and the per-table row counts against the manifest.
5. Restores the archives (`-Files none` restores the database only). Host folders are first moved to
   `<folder>.pre-restore-<stamp>`. Container volumes are emptied and refilled.

Volume names follow the compose project (`COMPOSE_PROJECT_NAME`, default `qai`). To rehearse a restore without
touching the live data, run it against a throwaway project: set `COMPOSE_PROJECT_NAME=qai-restorecheck` and
`QAI_DB_HOST_PORT=3317`, `docker compose up -d --wait mysql`, then `scripts\restore.ps1 -Path <backup> -Files container
-Force -NoSafetyDump`; remove it afterwards with `docker compose down -v` and `docker volume rm` of its two data
volumes.

The backend must run the same or a newer application version than the backup's Flyway version. Flyway then applies
only the newer migrations on start. Restoring a backup newer than the deployed application is not supported. Upgrade
the application first.

## 4. Health checks

| Check | Where |
|---|---|
| Backend readiness (DB, Redis, storage) | `GET /actuator/health/readiness`. Public through Nginx, details hidden in `prod` |
| Backend liveness | `GET /actuator/health/liveness` |
| Workers | `GET http://localhost:8091/health/ready` (ai-engine), `:8092` (automation-engine), inside the container network only |
| Nginx | `GET /nginx-health` (answers locally, never proxied) |
| MySQL / Redis | `mysqladmin ping` / `redis-cli ping` (compose healthchecks) |

`docker compose --profile app ps` shows the health of every container. `scripts\start.ps1 -Containers` waits for
all of them (`--wait`).

## 4a. Monitoring (Prometheus and Grafana)

`docker compose --profile monitoring up -d` (alone or with `--profile app`) starts Prometheus v3.13 and Grafana 13.4.

- **Scraping.** The backend exposes `/actuator/prometheus` only to `Authorization: Bearer <QAI_METRICS_TOKEN>`. With
  the token blank, every scrape gets 401. Nginx never routes `/actuator/*` other than health. Prometheus reads the
  token from a compose secret (`/run/secrets/qai_metrics_token`). The target is `backend:8080`; for a host-run
  backend set `QAI_PROMETHEUS_BACKEND_TARGET=host.docker.internal:<SERVER_PORT>`. Prometheus publishes no port;
  use Grafana, or `docker compose exec prometheus wget -qO- localhost:9090/api/v1/...`. Retention 15 days
  (`QAI_PROMETHEUS_RETENTION`).
- **Metrics.** JVM, HTTP server (with latency histograms), HikariCP and Spring defaults, plus platform gauges refreshed
  from MySQL every 30 s: `qai_jobs_open{queue,state}`, `qai_notifications_deliveries{state}` (PENDING, RETRYING,
  DEAD) and `qai_workers{service,status}`. The Node workers do not export Prometheus metrics (their health endpoints
  and heartbeats are covered by `qai_workers`).
- **Grafana** listens on `http://127.0.0.1:3000` (`QAI_GRAFANA_HOST_PORT`). User `admin`, password
  `QAI_GRAFANA_ADMIN_PASSWORD`; Grafana refuses to start without it. Anonymous access and sign-up are off. The
  provisioned dashboard "Q-AI platform" (folder Q-AI) is read-only; copy it to customise it.
- **Alerts** (`infrastructure/monitoring/prometheus/alerts.yml`, checked with `promtool`): backend down or not
  scrapeable, more than 5% 5xx, p95 above 2 s, a queue backlog, a worker service without an active worker,
  dead-lettered notifications, heap pressure. No Alertmanager is bundled: add one (or Grafana alerting with a contact
  point) to route them.

## 5. Disaster recovery runbook

The targets below are **recommendations to plan against, not measured values**. Measure your own restore time with a
periodic restore drill.

- **RPO (recommended ≤ 24 h)**: daily verified backups copied off-host. For a smaller RPO, back up more often (a
  dump of a database this size takes seconds) or add MySQL binary-log shipping (not provided here).
- **RTO (recommended ≤ 2 h)**: dominated by provisioning the host and pulling or building the images. The database
  restore itself is usually minutes for a typical installation.

Steps after losing the host or the data:

1. Provision a host with Docker and check out the **same release** (git tag) that wrote the backup, or a newer one.
2. Restore `.env` from your secret store. It must contain the original `QAI_MASTER_KEY` (and any previous keys).
3. `docker compose up -d mysql redis` (empty volumes are initialised).
4. Copy the newest backup folder to the backup root and run `scripts/restore.sh --latest --force` (or `.ps1`).
5. `docker compose --profile app up -d --wait`, then sign in, open a project and check that a credential can still
   be used, for example by running a discovery. That proves the master key matches.
6. Redis holds only notifications. It needs no restore, because the backend reconciles job state from MySQL.
7. Record the incident and the measured RTO and RPO.

Run a restore drill at least quarterly: restore the newest backup on a staging host and run the smoke test there
(`node --env-file=.env scripts/smoke-test.mjs`).

## 6. Upgrade and rollback

Order for every release:

1. **Back up** (`scripts/backup`) and confirm `VERIFICATION PASSED`.
2. **Migrations first.** Flyway runs when the new backend starts. Migrations follow expand-and-contract (`AGENTS.md`):
   a release only *adds* columns and tables, or makes changes the previous release tolerates. Columns are removed
   only in a later release, once no running version reads them.
3. Deploy the **backend** (`docker compose --profile app up -d --build backend`) and wait until it is healthy.
4. Deploy the **workers**, then the **frontend**. Contracts are versioned (`packages/contracts/schemas/v1`), so old
   workers keep working against the new backend during the rollout.

Rollback:

- **Application only (normal case):** redeploy the previous images or tag. Expand-only migrations stay in place and
  the previous version ignores the new columns. Never edit or delete applied migrations.
- **Data must go back too** (a bad migration or data corruption): stop the stack, run `scripts/restore` with the
  pre-upgrade backup, and deploy the previous release. Writes made since that backup are lost.

## 7. E-mail and object storage

- **E-mail** (`QAI_MAIL_*`, off while `QAI_MAIL_HOST` is blank). It is used for EMAIL notification channels (through
  the delivery outbox, with retries and dead letters), for new users' activation links and for self-service
  password resets. Account e-mails are sent after the request commits, on a background thread, so response times do
  not reveal whether an account exists. `QAI_MAIL_ALLOWED_DOMAINS` restricts channel recipients. Local testing:
  `docker compose --profile mail-dev up -d mailpit` (SMTP `localhost:1025`, inbox at `http://localhost:8025`).
  Never deploy Mailpit.
- **S3-compatible storage** (`QAI_STORAGE_BACKEND=s3`, `QAI_S3_*`). Evidence, execution artifacts, reports and
  manifests go to the bucket; repositories, generation trees and quarantine stay on the local volume, because they
  rely on atomic directory renames. The bucket must exist, and the credentials need Get, Put, Delete and List on the
  prefix. Writes use conditional puts (`If-None-Match: *`), which AWS S3 and current S3-compatible servers support.
  Switching an existing installation from `local` to `s3` does not move old objects: copy
  `<QAI_STORAGE_ROOT>/projects/<id>/<area>/` to `<prefix>projects/<id>/<area>/` in the bucket first. Local testing:
  `docker compose --profile s3-dev up -d s3-dev` (SeaweedFS on `localhost:8333`, access key `QAI_S3_DEV_ACCESS_KEY`,
  secret `QAI_S3_DEV_SECRET_KEY`). Never deploy it as production storage.
