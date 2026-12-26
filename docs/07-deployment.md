# 07 — Deployment Guide (Single-Server Docker Compose & Nginx)

> **Important:** OBSTRIX is packaged for reproducible, single-server deployment using Docker Compose and unprivileged Nginx. It is **not** claimed production-ready until TLS/HTTPS, real domains, off-host backups, monitoring/alerting, and load testing under production hardware and network latency are independently verified.

---

## 1. Architecture Overview

| Service | Image | Network(s) | Exposed Host Port (Local Verify) | Purpose |
| :--- | :--- | :--- | :--- | :--- |
| `nginx` | `nginx/nginx-unprivileged:1.30.9-alpine` | `obstrix_edge_net` | `127.0.0.1:8188`, `127.0.0.1:9334` | Serves Vite SPA, proxies `/api/*` streaming, exposes locked-down S3 object gateway (`GET`/`PUT`/`HEAD`/`OPTIONS` on `/${S3_BUCKET}/*` only) |
| `backend` | `eclipse-temurin:21.0.13.1_2-jre-alpine-3.24` (build: JDK 21) | `obstrix_edge_net`, `obstrix_data_net`, `obstrix_scanner_net` | **None** | Spring Boot 4 / Java 21 API, Flyway `V1`–`V20`, Spring Session JDBC, Spring Mail, TOTP MFA, device/session management, PostgreSQL rate limiting, security monitoring & notifications, local `S3Presigner`, background & malware scan workers |
| `postgres` | `postgres:17.12-alpine` | `obstrix_data_net` (`internal: true`) | **None** | Metadata, sessions, quotas, sharing hashes, scan state, background jobs (`obstrix_deploy_postgres_data`) |
| `seaweedfs` | `chrislusf/seaweedfs:4.58` | `obstrix_data_net`, `obstrix_edge_net` | **None** | Private S3-compatible object storage (`obstrix_deploy_seaweedfs_data`) |
| `clamav` | `clamav/clamav:1.5.5-debian-unprivileged` | `obstrix_scanner_net` (`internal: true`), `obstrix_scanner_egress_net` | **None** | Streaming `INSTREAM` antivirus daemon + FreshClam signature updates (`obstrix_deploy_clamav_data`; `~1 GiB` RAM) |
| `storage-init` | `chrislusf/seaweedfs:4.58` | `obstrix_data_net` | **None** | Idempotent one-shot bucket creator (`HEAD` / `PUT` via `curl --aws-sigv4` with credentials piped via `-K -`) |

- **`obstrix_data_net` and `obstrix_scanner_net` are `internal: true`:** PostgreSQL, SeaweedFS, and ClamAV accept zero direct host connections in `compose.deploy.yaml`. Only `clamav` joins `obstrix_scanner_egress_net` so FreshClam can download signature updates outbound.
- **Two S3 endpoints:** Spring Boot talks internally to `http://seaweedfs:8333`. `S3Presigner` signs browser URLs against `S3_PUBLIC_ENDPOINT` (`http://127.0.0.1:9334` locally; `https://s3.example.com` in production). Nginx preserves `Host`, raw URI, and query strings without rewriting so SigV4 signatures validate.
- **No query-string or share-token logging:** Nginx uses a custom `obstrix_safe` log format that logs `$uri` only (never `$request_uri`) and replaces both `/api/v1/public/shares/<token>` and `/s/<token>` with `REDACTED` (`ProblemDetailFactory` applies identical redaction to RFC 9457 error `instance` paths).
- **No public Actuator access:** `/actuator/*` returns `403` through Nginx. Container health probes hit `http://127.0.0.1:8080/actuator/health` strictly inside the container.

---

## 2. Prerequisites

- Docker Engine & Docker Compose v2/v5 (Linux containers enabled on Windows via WSL 2).
- For local development outside Docker: Eclipse Temurin **JDK 21**, Maven Wrapper (`backend/mvnw.cmd`), Node.js 24, npm.
- For production HTTPS: two DNS hostnames (e.g., `obstrix.example.com` and `s3.example.com`) and TLS certificates (`fullchain.pem` and `privkey.pem`).

---

## 3. Local Development vs. Docker Deployment

- **Local development** uses `compose.yaml` (`obstrix-dev` project, PostgreSQL `127.0.0.1:5442`, SeaweedFS `127.0.0.1:9333`, ClamAV `127.0.0.1:3310`, Mailpit SMTP `127.0.0.1:1025` / UI `http://127.0.0.1:8025`, `.env`) alongside `backend` on `:8081` and Vite on `:5174`. Manage local services cleanly using `scripts/dev/`:
  - `.\scripts\dev\start-all.ps1` (or `.\scripts\dev\start-all.ps1 -Cloud` for cloud-hybrid Neon + Backblaze B2 mode) — starts/reuses infra, waits for ClamAV and Mailpit health, launches backend directly with JDK 21 (Maven skipped when classes/classpath are current), waits for `/actuator/health` `UP`, and starts/reuses Vite.
  - `.\scripts\dev\start-infra.ps1` (`-CloudOnly` starts only ClamAV and Mailpit) / `start-backend.ps1` / `scripts\cloud\start-backend-cloud.ps1` / `start-frontend.ps1` — manage individual layers.
  - `.\scripts\dev\status.ps1` — inspect running OBSTRIX containers, active profile, source staleness, ports, and RAM usage.
  - `.\scripts\dev\stop-all.ps1` (`-KeepInfra` preserves running containers) — stop only OBSTRIX-owned processes/containers (never deletes volumes).
  - **Windows Docker Desktop reliability note:** Start Docker Desktop via its normal GUI/supported interface before running startup scripts (or reuse it when `docker info` succeeds). Inside automated Windows runner shells, `Start-Process "Docker Desktop.exe"` from a short-lived command exits when Windows Job Object cleanup terminates that command; keep Docker Desktop running in the user session instead of launching internal Docker binaries or altering Windows startup services.
- **Isolated deployment packaging** uses `compose.deploy.yaml` (`obstrix-deploy` project, separate volumes `obstrix_deploy_postgres_data`, `obstrix_deploy_seaweedfs_data`, and `obstrix_deploy_clamav_data`, `.env.deploy`, Nginx app on `127.0.0.1:8188`, S3 gateway on `127.0.0.1:9334`). It never touches development volumes or `.env`.

---

## 4. Generating Credentials & Environment Setup

Copy `.env.deploy.example` to `.env.deploy` (`.env.deploy` is ignored by Git; never commit it):

```powershell
Copy-Item .env.deploy.example .env.deploy
```

Generate strong random credentials in PowerShell (do not paste real values into chat, issues, or Git):

```powershell
function New-RandomHex([int]$Bytes = 24) {
    $buf = New-Object byte[] $Bytes
    [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($buf)
    ($buf | ForEach-Object { $_.ToString("x2") }) -join ""
}

# Print locally only to copy into .env.deploy:
"POSTGRES_PASSWORD=$(New-RandomHex 24)"
"S3_ACCESS_KEY=$(New-RandomHex 16)"
"S3_SECRET_KEY=$(New-RandomHex 32)"
```

### Required Environment Variables

| Variable | Example (Local Verify) | Production HTTPS Value |
| :--- | :--- | :--- |
| `POSTGRES_DB` | `obstrix` | `obstrix` |
| `POSTGRES_USER` | `obstrix_app` | Dedicated least-privilege DB user |
| `POSTGRES_PASSWORD` | random hex | Strong secret from secret manager |
| `S3_BUCKET` | `obstrix-data` | Dedicated lowercase bucket (no dots) |
| `S3_REGION` | `us-east-1` | Provider region |
| `S3_ACCESS_KEY` / `S3_SECRET_KEY` | random hex | Strong unique S3 credentials |
| `S3_PUBLIC_ENDPOINT` | `http://127.0.0.1:9334` | `https://s3.example.com` |
| `APP_PUBLIC_BASE_URL` | `http://127.0.0.1:8188` | `https://obstrix.example.com` |
| `S3_CORS_ALLOWED_ORIGINS` | `http://127.0.0.1:8188` | `https://obstrix.example.com` (no `*`) |
| `SESSION_COOKIE_SECURE` | `false` *(HTTP localhost only!)* | `true` *(mandatory)* |
| `FORWARD_HEADERS_STRATEGY` | `native` | `native` (trusted internal proxy CIDRs only) |
| `DIRECT_DOWNLOADS_ENABLED` | `true` | `true` |
| `DIRECT_UPLOADS_ENABLED` | `true` | `true` |
| `CLAMAV_HOST` / `CLAMAV_PORT` | `clamav` / `3310` | `clamav` / `3310` (or remote private scanner host) |
| `CLAMAV_MAX_SIGNATURE_AGE_HOURS` | `48` | `24`–`48` (fail closed if signatures go stale) |
| `EMAIL_VERIFICATION_REQUIRED` | `true` | `true` *(recommended)* |
| `SMTP_HOST` / `SMTP_PORT` | `127.0.0.1` / `1025` *(dev Mailpit)* | External SMTP host / `587` (`SMTP_AUTH=true`, `SMTP_STARTTLS=true`) |
| `PASSWORD_RESET_TOKEN_TTL_MINUTES` | `15` | `15` (single-use `#token=` links; reuses `SMTP_*` & `APP_PUBLIC_BASE_URL`) |
| `MFA_ENABLED` | `true` | `true` (optional RFC 6238 TOTP 2FA; fails closed if key missing) |
| `MFA_ENCRYPTION_KEY_ID` | `k1` | Active key identifier stored alongside each encrypted secret |
| `MFA_ENCRYPTION_KEY` | *(Base64 32-byte key)* | Store strictly in secret manager, **never** inside PostgreSQL or Git |
| `MFA_PREVIOUS_KEYS` | *(blank)* | Comma-separated `oldId:base64Key` entries during key rotation |
| `SESSION_TRUSTED_PROXIES` | *(blank)* | Exact internal reverse-proxy IPs/CIDRs trusted for `X-Forwarded-For` |
| `SESSION_LOGIN_HISTORY_RETENTION_DAYS` | `30` | Bounded cleanup retention for `login_history_events` |
| `SESSION_ACTIVITY_UPDATE_INTERVAL_SECONDS` | `300` | Throttle interval for `user_sessions.last_activity_at` writes |
| `RATE_LIMIT_STORE` | `postgres` | Distributed PostgreSQL limiter (`memory` for isolated tests only) |
| `RATE_LIMIT_HMAC_SECRET` | *(32-byte Base64 secret)* | Dedicated HMAC-SHA256 secret for key privacy; rotation resets active windows |
| `RATE_LIMIT_CLEANUP_ENABLED` | `true` | Set `false` in serverless cloud profile so DB auto-suspend works |
| `ADMIN_BOOTSTRAP_EMAIL` | *(blank)* | Existing `ACTIVE`+`APPROVED`+**verified** user email (one-time only; never auto-verifies email) |

### MFA Encryption-Key Backup, Rotation & Lost-Device Recovery
- **Key backup:** Store `MFA_ENCRYPTION_KEY` in a separate secret store/offline encrypted backup from PostgreSQL dumps. Losing the key renders all encrypted TOTP secrets permanently unrecoverable (AES-256-GCM).
- **Zero-downtime key rotation:** Move the old `k1:<oldKey>` entry to `MFA_PREVIOUS_KEYS`, set `MFA_ENCRYPTION_KEY_ID=k2` and `MFA_ENCRYPTION_KEY=<new32ByteBase64Key>`, restart backend, and new enrollments encrypt under `k2` while existing `k1` accounts continue decrypting cleanly until re-enrolled or re-encrypted.
- **Lost-device recovery:** Users should first consume one of their `10` single-use recovery codes. If both authenticator and recovery codes are lost, there is **no** self-service email bypass (password reset intentionally preserves MFA). After out-of-band identity verification on the private host, an operator can remove `user_mfa_totp` and `mfa_recovery_codes` rows for that exact `user_id` and review `mfa_audit_events`.

### Secure Administrator Recovery Path (Unverified Admin)
Privileged `/api/v1/admin/**` endpoints strictly require `email_verified = true` when `EMAIL_VERIFICATION_REQUIRED=true`.
1. **Standard recovery:** Sign in with the admin account → OBSTRIX routes to `/check-email` → click **Resend verification email** → confirm via Mailpit (dev) or configured SMTP (prod). Full admin access restores on the next login.
2. **Emergency host-level break-glass (only if SMTP is permanently unavailable):** From the private server host (never via HTTP API), verify strictly the known operator email via PostgreSQL:
   ```sql
   UPDATE users
   SET email_verified = TRUE,
       email_verified_at = GREATEST(created_at, now()),
       updated_at = GREATEST(updated_at, now())
   WHERE email = '<exact-operator-email>'
     AND role = 'ADMIN'
     AND account_status = 'ACTIVE';
   ```
   Immediately restore SMTP and review `admin_audit_logs` afterward.

---

## 5. Starting, Checking, and Stopping Services

Validate Compose configuration (never prints expanded secrets if `--quiet` is used):

```powershell
docker compose -f compose.deploy.yaml --env-file .env.deploy config --quiet
```

Build and start the deployment stack:

```powershell
docker compose -f compose.deploy.yaml --env-file .env.deploy up -d --build
```

Check container status and health:

```powershell
docker compose -f compose.deploy.yaml --env-file .env.deploy ps
Invoke-RestMethod http://127.0.0.1:8188/healthz
```

View sanitized logs (follow with `-f`, always inspect before sharing externally):

```powershell
docker compose -f compose.deploy.yaml --env-file .env.deploy logs --tail 100 nginx backend
```

Stop containers safely **without** removing volumes:

```powershell
docker compose -f compose.deploy.yaml --env-file .env.deploy down
```

> Never run `docker compose down -v` or `docker system prune --volumes` on an environment holding real data.

---

## 6. Administrator Provisioning

OBSTRIX never auto-creates a default admin account or promotes the first registered user.

1. Register a normal account through the UI (`POST /api/v1/auth/register`).
2. Temporarily set `ADMIN_BOOTSTRAP_EMAIL=<registered-email>` in `.env.deploy`.
3. Recreate only the backend container:
   ```powershell
   docker compose -f compose.deploy.yaml --env-file .env.deploy up -d backend
   ```
4. Confirm admin access, then **clear `ADMIN_BOOTSTRAP_EMAIL=`** from `.env.deploy` and recreate `backend` again so the bootstrap variable does not linger.

---

## 7. Production HTTPS Configuration (`compose.https.yaml`)

1. Point DNS `A`/`AAAA` records for `OBSTRIX_APP_DOMAIN` and `OBSTRIX_S3_DOMAIN` to your server (using separate hostnames isolates storage requests from application cookies).
2. Provision TLS certificates (e.g., Let's Encrypt / Certbot or ACME client) placing `fullchain.pem` and `privkey.pem` in a read-only host directory readable by Nginx UID `101`.
3. Set in `.env.deploy`:
   - `OBSTRIX_APP_DOMAIN=obstrix.example.com`
   - `OBSTRIX_S3_DOMAIN=s3.example.com`
   - `TLS_CERT_DIR=/etc/letsencrypt/live/obstrix.example.com` (or your cert dir)
   - `SESSION_COOKIE_SECURE=true`
   - `APP_PUBLIC_BASE_URL=https://obstrix.example.com`
   - `S3_PUBLIC_ENDPOINT=https://s3.example.com`
   - `S3_CORS_ALLOWED_ORIGINS=https://obstrix.example.com`
   - `APP_BIND_ADDR=0.0.0.0`, `HTTP_HOST_PORT=80`, `HTTPS_HOST_PORT=443`
4. Start with both Compose files:
   ```powershell
   docker compose -f compose.deploy.yaml -f compose.https.yaml --env-file .env.deploy up -d --build
   ```
5. If fronted by an upstream load balancer or CDN, uncomment `set_real_ip_from` in `infra/nginx/https.conf.template` scoped strictly to that proxy's IP/CIDR — never `0.0.0.0/0`.

---

## 8. Backup & Recovery

> **Docker volumes alone are NOT backups.** They live on the same host disk and fail together with hardware loss, accidental deletes, or filesystem corruption. Always store encrypted backups **off-host** and periodically practice restoring to an isolated environment.

### PostgreSQL Logical Backup (`pg_dump`)

```powershell
# Export inside container without exposing DB port publicly:
docker compose -f compose.deploy.yaml --env-file .env.deploy exec -T postgres `
    sh -c 'pg_dump -U "$POSTGRES_USER" -d "$POSTGRES_DB" --format=custom' > obstrix-pg-backup.dump
```

### PostgreSQL Restore (`pg_restore` into an isolated empty database)

```powershell
Get-Content -AsByteStream obstrix-pg-backup.dump |
    docker compose -f compose.deploy.yaml --env-file .env.deploy exec -T postgres `
        sh -c 'pg_restore -U "$POSTGRES_USER" -d "$POSTGRES_DB" --clean --if-exists --no-owner'
```

### SeaweedFS Object Data Backup

- **Option A (recommended on single host):** Stop writes briefly (or use filesystem/LVM/cloud-volume snapshots) and archive the `obstrix_deploy_seaweedfs_data` volume contents off-host with encryption.
- **Option B (live logical sync):** Use an S3-compatible sync tool with a read-only backup credential to mirror `s3://<bucket>` to an off-host object store / backup target.
- **Consistency rule:** Back up PostgreSQL and SeaweedFS closely together. Always restore **PostgreSQL and SeaweedFS together** and confirm active file SHA-256 checks and `storage_quotas` totals before opening traffic.

---

## 9. Troubleshooting

| Symptom | Likely Cause & Fix |
| :--- | :--- |
| `backend` fails with `NoSuchBucket` | Check `storage-init` logs (`docker compose -f compose.deploy.yaml logs storage-init`). Re-run `up -d storage-init` safely (idempotent). |
| Direct upload fails with CORS or `403 SignatureDoesNotMatch` | Ensure `S3_PUBLIC_ENDPOINT` matches the exact browser origin+port signed by `S3Presigner`, `S3_CORS_ALLOWED_ORIGINS` matches `APP_PUBLIC_BASE_URL` exactly, and Nginx forwards `Host $http_host` without rewriting URI/query. |
| Browser loses login session on HTTP localhost | Confirm `SESSION_COOKIE_SECURE=false` for plain HTTP localhost verification (must be `true` on HTTPS). |
| Large proxied upload returns `413` | Simple uploads max at `100 MiB` (`client_max_body_size 102m`); multipart proxied chunks max at `32 MiB`. |
| `403` on `/actuator/health` via Nginx | Expected by design. Probe inside the backend container instead: `docker compose -f compose.deploy.yaml exec backend wget -qO- http://127.0.0.1:8080/actuator/health`. |

---

## 10. Known Deployment Limitations

- **Distributed rate limiting:** Production uses `PostgresRateLimiter` (`RATE_LIMIT_STORE=postgres`); the in-memory limiter is retained only for isolated unit tests.
- **ClamAV memory footprint:** `clamav/clamav:1.5.5-debian-unprivileged` uses ~991 MiB idle RAM (~1.5–1.9 GiB during FreshClam reload) and speaks raw TCP (`3310`) — always run it on a private internal Docker network alongside the backend, never on a 512 MB container or public port.
- **TLS key permissions for unprivileged Nginx:** Nginx runs as UID `101`; ensure `privkey.pem` is readable by group `101` (`chgrp 101 privkey.pem && chmod 640 privkey.pem`) before mounting read-only into `/etc/nginx/certs/`.
- **No built-in observability stack:** Logs go to stdout/stderr; wire centralized log shipping, disk-space alerts, and `FAILED` background-job monitoring before production.
- **Manual TLS renewal:** Certificate issuance/renewal and Nginx reload (`nginx -s reload`) are outside Compose.
- **Local HTTP tests ≠ production:** Loopback HTTP verification does not substitute for HTTPS, real DNS, external firewall rules, off-host backups, or load/soak testing.

---

## 11. Cloud Database Migration Script (`scripts/cloud/migrate-cloud-db.ps1`)

- Runs strict read-only preflight checks (exact `-ExpectedDatabase`, direct non-pooled `FLYWAY_URL`, `sslmode=verify-full` + `DefaultJavaSSLFactory`, OBSTRIX table allow-list including `share_download_redemptions`).
- Only executes pending Flyway migrations when `-Apply` is passed; **never** runs `flyway clean`.
- Invokes Spring Boot in migration-only mode (`--spring.main.web-application-type=none --spring.task.scheduling.enabled=false --app.migration-only=true` with all workers, session cleanup cron, and `ADMIN_BOOTSTRAP_EMAIL` disabled) so `ObjectStorageApplication.main` calls `SpringApplication.exit(ctx, () -> 0)` and terminates cleanly with exit code `0` on success or nonzero on failure instead of hanging on `@EnableScheduling` threads.
- **Rollout status (`V1`–`V30` live on Neon):** `V30__add_editor_collaboration.sql` was applied and verified on Neon `obstrix` (PostgreSQL 18.7, `FLYWAY_TOTAL=30`, `SUCCESS=30`, `FAILED=0`, migration-only auto-exit `0` in `3.79s` Flyway time, `chk_resource_shares_permission` updated to `('VIEWER', 'DOWNLOADER', 'EDITOR')`, 8 attribution/session columns and 3 partial indexes confirmed). Cloud-hybrid backend (`:8081`) is running on `V30` with Hibernate `ddl-auto=validate`, health `UP`, and frontend proxy CSRF `200`. Live 4-user Neon + private Backblaze B2 + local ClamAV Playwright E2E passed `24/24` assertions (`E2E_EXIT=0`, `PAGE_ERRORS=0`, `UNEXPECTED_CONSOLE_ERRORS=0`, `UNEXPECTED_HTTP_FAILURES=0`) with exact SHA-256 download match, exact quota accounting, and baseline restored (`USERS=1, ADMINS=1, FILES=2, FILE_VERSIONS=2, FOLDERS=0, ACTIVE_BYTES_SUM=181548369`).
- **Scale-to-zero share & malware scan recovery:** Cloud profile sets `SHARE_REDEMPTION_CLEANUP_ENABLED=false` and `MALWARE_SCAN_WORKER_ENABLED=false` so scheduled sweeps never block DB auto-suspend; `GET /api/internal/maintenance` (`Authorization: Bearer <CRON_SECRET>`) executes bounded `FOR UPDATE SKIP LOCKED` recovery for both `UPLOAD_VERIFICATION`, `MALWARE_SCAN`, and `share_download_redemptions` (`SHARE_REDEMPTION_RETENTION_HOURS=168`, batch `500`).

---

## 12. External Cloud Production Deployment (`compose.prod.yaml` + `cloud,prod`)

Use [compose.prod.yaml](../compose.prod.yaml) with `.env.prod` (copied from `.env.prod.example`) when deploying to a single US-East host (recommended: **4 GB RAM, 2 vCPU, 20–40 GB SSD**) backed by existing Neon PostgreSQL and private Backblaze B2:

1. **Pre-deploy checklist:**
   - Scope the B2 application key strictly to the single private bucket (least privilege).
   - Use separate PostgreSQL runtime (least-privilege DML) and migration (DDL) roles.
   - Generate fresh production `MFA_ENCRYPTION_KEY` (with safe backup — losing it locks out MFA users; preserve existing key if migrating accounts!), `RATE_LIMIT_HMAC_SECRET`, and `CRON_SECRET`.
   - Configure real TLS SMTP (`SMTP_AUTH=true`, `SMTP_STARTTLS=true`, non-`.local` sender — never Mailpit `127.0.0.1:1025`).
   - Set `SESSION_TRUSTED_PROXIES` strictly to the real proxy/bridge CIDR (never `*` or `0.0.0.0/0`).
   - Ensure `privkey.pem` is group-readable by Nginx UID `101` (`chmod 640`).
   - Run pending migrations separately with `migrate-cloud-db.ps1 -ExpectedDatabase obstrix -Apply` (never set `FLYWAY_ENABLED=true` at runtime in `prod`).
2. **Startup validation:** `ProductionConfigurationValidator` (`@Profile("prod")`) fails closed on startup if any local/dev/insecure default is detected (skipped automatically when `--app.migration-only=true` except `DB_SSLMODE`).
3. **Rollback & recovery:**
   - **App rollback:** Re-deploy the previous backend/frontend image tag; schema migrations `V1–V30` are strictly additive/backward-compatible with rollback safety.
   - **Database recovery:** Use Neon point-in-time branch restore prior to any future DDL migration (never run `flyway clean`).
   - **MFA key rotation:** Add old key to `MFA_PREVIOUS_KEYS=oldId:oldBase64Key` before switching `MFA_ENCRYPTION_KEY_ID` + `MFA_ENCRYPTION_KEY`.
   - **B2 orphaned uploads:** Expired multipart uploads and `PENDING_CLEANUP` objects are reclaimed idempotently by `MultipartExpiryWorker` + `ObjectCleanupWorker` (and `CloudMaintenanceService` when workers are disabled).

---

## 13. Vercel Hobby Compatibility & Standalone `/demo` Deployment

### Full-Stack Vercel Hobby Feasibility: **BLOCKED** (₹0 / No Credit Card + Live ClamAV)

`vercel.json` passes strict validation against `https://openapi.vercel.sh/vercel.json` (`jsonschema 4.26.0`, `0` errors). However, running the **full OBSTRIX stack with mandatory live ClamAV** on Vercel Hobby (`₹0`, no credit card) is **blocked** by platform architecture constraints:

| Requirement | Vercel Hobby Reality | Status |
| :--- | :--- | :--- |
| Multi-service HTTP routing (`frontend` + `backend` container) | Supported (`services` + `runtime: "container"` + `rewrites`) | PASS |
| Container resources & duration | Fixed `2 GB RAM / 1 vCPU`, `300s` max duration, scales to zero | PASS (API only) |
| Private ClamAV sidecar + persistent `/var/lib/clamav` | **No persistent volumes**; `services.<name>.bindings` supports `"format": "url"` (HTTP/HTTPS only), not private raw TCP (`3310`); `clamav/clamav:1.5.5-debian-unprivileged` uses `~991 MiB` idle RAM (`~1.5–1.9 GiB` FreshClam reload peak) | **BLOCKED** |
| Public/external ClamAV over TCP | Unsafe — `ClamAvTcpScanner` speaks raw unauthenticated TCP without TLS (never expose publicly, never send user files to third-party public scanners, never disable scanning) | **BLOCKED** |
| Hobby Cron frequency | Once per day minimum (`0 3 * * *`) — transient outage recovery waits up to 24h without an always-on worker | LIMITED |
| Monthly Hobby quotas | `360 GB-hours` provisioned memory, `4 CPU-hours` active CPU, `1,000,000` invocations, `100 GB` transfer; non-commercial use only | LIMITED |

> **Full-stack deployment path:** Use `compose.prod.yaml` (Section 12) on a single **≥4 GB RAM, 2 vCPU US-East host** (near Neon `us-east-2` and B2 `us-east-005`) so `clamav` stays private on `obstrix_prod_internal` with persistent signatures and active workers.

### Viable ₹0 / No-Credit-Card Option: Standalone `/demo` on Vercel Hobby

The browser-local `/demo` workspace (`10 MB` IndexedDB, zero `/api/v1/` calls, zero database/B2/ClamAV dependency) deploys cleanly on Vercel Hobby with full functionality for portfolio visitors:

1. **Project settings in Vercel Dashboard:**
   - **Framework Preset:** `Vite`
   - **Root Directory:** `frontend`
   - **Build Command:** `npm run build`
   - **Output Directory:** `dist`
   - **Region:** `iad1` (Washington, D.C. — closest to Neon `us-east-2` if later paired with an external backend)
   - **Config file:** Copy `frontend/vercel.demo.json` over `frontend/vercel.json` (or point the project config to it). It redirects `/` → `/demo`, rewrites SPA paths to `/index.html`, caches `/assets/*` as `immutable`, marks `/index.html` `no-store`, and applies strict least-privilege CSP (`connect-src 'self'`).
   - **Environment variables:** None required for standalone `/demo`.
2. **If deploying full-stack with an external private ClamAV + Neon + B2 later (root `vercel.json`):**
   - **Root Directory:** `.` (repository root, using root `vercel.json` defining `frontend` and `backend` services).
   - **Required env var names (never commit values):** `SPRING_PROFILES_ACTIVE=cloud,prod`, `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `DB_SSLMODE=verify-full`, `FLYWAY_ENABLED=false`, `STORAGE_S3_ENABLED=true`, `S3_ENDPOINT`, `S3_PUBLIC_ENDPOINT`, `S3_REGION`, `S3_BUCKET`, `S3_ACCESS_KEY`, `S3_SECRET_KEY`, `S3_CORS_ALLOWED_ORIGINS`, `APP_PUBLIC_BASE_URL`, `SESSION_COOKIE_SECURE=true`, `FORWARD_HEADERS_STRATEGY=framework`, `SESSION_TRUSTED_PROXIES`, `MFA_ENCRYPTION_KEY_ID`, `MFA_ENCRYPTION_KEY`, `RATE_LIMIT_STORE=postgres`, `RATE_LIMIT_HMAC_SECRET`, `CRON_SECRET` (min 32 chars — Vercel Cron sends `Authorization: Bearer <CRON_SECRET>`), `EMAIL_FROM_ADDRESS`, `SMTP_HOST`, `SMTP_PORT`, `SMTP_USERNAME`, `SMTP_PASSWORD`, `SMTP_AUTH=true`, `SMTP_STARTTLS=true`, `MALWARE_SCAN_ENABLED=true`, `CLAMAV_HOST`, `CLAMAV_PORT`.
   - **Backblaze B2 CORS:** Add the Vercel production HTTPS origin (`https://<project>.vercel.app` or custom domain) with methods `GET, PUT, HEAD`, allowed headers `Content-Type, x-amz-checksum-sha256`, exposed header `ETag`, max age `300`.
   - **SMTP:** Use a free TLS transactional SMTP relay (e.g., Resend/Brevo SMTP on port `587` with `SMTP_AUTH=true` and `SMTP_STARTTLS=true`; never Mailpit).
   - **Verification & Rollback:** Confirm `/` loads `/demo` (or auth shell), zero console/CSP errors, security headers present via `curl -I`, and `GET /api/internal/maintenance` returns `401` without `CRON_SECRET`. Roll back via Vercel Deployments → **Promote to Production** on the previous immutable deployment.
