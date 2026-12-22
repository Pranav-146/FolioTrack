# Deploying FolioTrack

> **No deployment has been performed.** This guide describes how the compose stack is meant to be run. It has been
> run locally only (Docker Desktop on Windows) and in CI. FolioTrack is a **simulated paper-trading platform**:
> prices are set by an admin and no real money or brokerage is involved.

## What runs

| Service | Image | Published | Role |
|---|---|---|---|
| `frontend` | `frontend/Dockerfile`: Node builds the app, then `nginxinc/nginx-unprivileged` 1.31 (mainline, uid 101) serves it | `${APP_PORT:-8080}` | The only entry point. Serves the React app (unknown paths fall back to `index.html`) and proxies `/api`, `/actuator/health`, Swagger UI and `/v3/api-docs` to the app |
| `app` | `Dockerfile`: Temurin 25 JRE, non-root user | no | Spring Boot API |
| `db` | `postgres:16-alpine` | no | PostgreSQL 16, data in the `pgdata` volume |

Every base image is pinned by tag and digest, so a rebuild gets the same base. Dependabot proposes updates to both. Both runtime stages also run `apk upgrade`, so Alpine security fixes released after the base image are applied at build time. The cost is that the packages depend on the day of the build, so rebuild regularly.

**Image scan (Trivy 0.77.0, run locally, not in CI):**
- **Frontend image:** 0 findings in its OS packages.
- **App image:** 0 findings in its OS packages.
- **App jar:**
  - 3 medium;
  - **2 critical in `spring-webmvc` 6.2.19** (CVE-2026-47884, CVE-2026-47890). Trivy lists the fix only in Spring Framework 7.0.x, i.e. Spring Boot 4, which this project's spec rules out. Spring Boot 3.5.16 is the newest 3.5.x.

`pom.xml` overrides Tomcat, Jackson and pgjdbc to patched releases, which cleared their critical and high findings. Re-scan before any real deployment.

**Startup order:**
1. `db` must pass `pg_isready`.
2. `app` must then pass `/actuator/health`. Its check has a 90 s start period for Flyway and boot.
3. `frontend` starts last.

**Measured locally (two clean-volume runs):** the app was healthy about 10.5 s after its container started, and it idled at 280–292 MiB of its 768 MiB memory limit. The whole stack was healthy 32 s after `up` with images already built, or 49 s including the image builds.

## Run it

```bash
cp .env.example .env        # then replace every placeholder (see below)
docker compose up -d --build --wait
# open http://localhost:8080   (Swagger UI: http://localhost:8080/swagger-ui.html)
```

**Stop or restart:** `docker compose stop` or `docker compose up -d`. Neither touches the data.

**Database access from the host** (running the API from source, or `psql`): add the dev override. It publishes PostgreSQL on `127.0.0.1` only.

```bash
docker compose -f docker-compose.yml -f docker-compose.dev.yml up -d db
```

## Environment variables

Set these in `.env`, which is gitignored. `.env.example` lists all of them with placeholders. This table gives names only, never values.

| Variable | Required | Purpose |
|---|---|---|
| `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD` | yes | The database and its bootstrap **superuser**. Only the init script and operators use the superuser, and the app container never receives it. |
| `DB_MIGRATION_USER`, `DB_MIGRATION_PASSWORD` | yes | The schema owner. It runs Flyway only. |
| `DB_APP_USER`, `DB_APP_PASSWORD` | yes | The app's runtime login (DML only). |
| `DB_READONLY_USER` (must be `foliotrack_readonly`), `DB_READONLY_PASSWORD` | yes | The ask feature's login (it can only SELECT the `v_my_*` views). |
| `JWT_SECRET` | yes | The HS256 signing key, at least 32 bytes. The app refuses to start without it. |
| `ADMIN_EMAIL`, `ADMIN_PASSWORD` | optional, set both or neither | Creates the first ADMIN at startup. |
| `LLM_API_KEY` | optional | The Gemini key. Without it `/api/me/ask` returns 503. |
| `LLM_PROVIDER`, `LLM_MODEL`, `LLM_CONNECT_TIMEOUT_SECONDS`, `LLM_READ_TIMEOUT_SECONDS` | optional | LLM settings. |
| `JWT_ISSUER`, `JWT_AUDIENCE` | optional | Token `iss` and `aud`. |
| `RATE_LIMIT_LOGIN_PER_IP`, `RATE_LIMIT_LOGIN_PER_EMAIL`, `RATE_LIMIT_REGISTER_PER_IP`, `ASK_RATE_LIMIT_PER_MINUTE`, `ASK_RATE_LIMIT_PER_DAY` | optional | Rate limits. |
| `APP_PORT` | optional | The host port for nginx (default 8080). |
| `DB_HOST`, `DB_PORT` | dev only | Used when the API runs from source. Inside compose the app always uses `db:5432`. |

**Placeholders.** `.env.example` holds placeholders. Its `JWT_SECRET` and passwords work, so CI can start the stack, but they are public. Never use them anywhere real.

## Secrets

- **`JWT_SECRET`:** generate a new one for every environment, for example `openssl rand -base64 48` (48 random bytes). Changing it invalidates every issued token, so everyone must log in again.
- **Database passwords:** use a long random value for each one. The bootstrap script reads them from the environment and never echoes them.
- **Never committed.** Secrets reach the containers only through `.env` and compose interpolation. They are not in the images; the Phase U6 check searched both images' history and every layer for the values in `.env` and found none.

## Admin bootstrap

If `ADMIN_EMAIL` and `ADMIN_PASSWORD` are set (the password needs 12 or more characters), the app creates that ADMIN at startup, unless the email is already registered. Restarts don't change an existing account. To rotate the admin password, change it in the database or create a new admin; changing `.env` alone does nothing once the account exists.

Only an ADMIN may change prices (`PUT /api/instruments/{symbol}/price`). The server enforces this; the web app hiding the control is only a convenience.

## Database roles and privileges

| Login | Used by | Can |
|---|---|---|
| `POSTGRES_USER` (superuser) | `docker/initdb/10-foliotrack-roles.sh`, operators | everything |
| `DB_MIGRATION_USER` | Flyway, at app startup, on its own connection | own and change the schema. No superuser rights. It has `CREATEROLE` because migration V3 manages the read-only role |
| `DB_APP_USER` | the app's connection pool | SELECT, INSERT, UPDATE and DELETE on tables, and use sequences. No DDL |
| `foliotrack_readonly` | the ask feature's second pool | SELECT on the `v_my_*` views only |

**How the app is kept off the superuser:**
- `DatabaseRoleGuard` refuses to start the app if its login is a superuser, has `CREATEROLE` or `CREATEDB`, can create objects in schema `public`, or owns tables there.
- The compose file blanks the superuser variables in the app container.

**Verified on a fresh volume:**
- the app's connections were all `foliotrack_app` (10) and `foliotrack_readonly` (2), neither with any superuser, create-role, create-db, bypass-RLS or replication attribute;
- every table is owned by `foliotrack_migration`, which also installed all 9 migrations.

### Upgrading an existing database

A volume created before the role split has everything owned by the superuser and no migration or app logins. The new app then stops at startup with `password authentication failed for user "foliotrack_migration"`, and nothing is changed.

Upgrade it once. The script is idempotent and non-destructive: it only creates roles, transfers ownership and grants privileges. Row data and `flyway_schema_history` stay the same.

```bash
# add DB_MIGRATION_USER/PASSWORD and DB_APP_USER/PASSWORD to .env first
docker compose up -d db
docker compose exec -T db sh /docker-entrypoint-initdb.d/10-foliotrack-roles.sh
docker compose up -d --build
```

In Git Bash on Windows, prefix the `exec` line with `MSYS_NO_PATHCONV=1`. Take a backup first (below).

**Nothing in this repo deletes the `pgdata` volume.** Only `docker compose down -v` would, and the only place that runs it is CI, against its own throwaway database. Don't run it against a volume you care about.

## Backups

```bash
# logical backup of the app database (as the superuser, so every object and the role grants' targets are included)
docker compose exec -T db sh -c 'pg_dump -U "$POSTGRES_USER" -d "$POSTGRES_DB" -Fc' > foliotrack-$(date +%F).dump
# roles too (passwords included as hashes): keep this file as secret as .env
docker compose exec -T db sh -c 'pg_dumpall -U "$POSTGRES_USER" --roles-only' > foliotrack-roles-$(date +%F).sql
```

- **Store dumps outside the repository** and outside the Docker volume.
- **Restore** into a fresh volume: start `db` alone (the init script recreates the roles), then `pg_restore -U "$POSTGRES_USER" -d "$POSTGRES_DB" --clean --if-exists` from the dump. Then start the app; Flyway sees the history and applies nothing.
- **Test a restore** before relying on it.

## Reverse proxy and TLS

**TLS is terminated outside this compose stack.** nginx here listens on plain HTTP. In any real deployment, put a TLS terminator in front of it: a load balancer, Caddy, Traefik, or another nginx. That terminator should:
- forward to `frontend:8080` (or the host's `APP_PORT`);
- set HSTS, and redirect HTTP to HTTPS.

The app never builds absolute URLs, so it doesn't need to know the outer scheme.

**Client IP and rate limits.** The login and register limits are per client IP.
- **The chain inside the stack:**
  - nginx overwrites `X-Forwarded-For` with the address of whoever connected to it, and drops any forwarding headers the client sent;
  - the app trusts `X-Forwarded-For` only from private-network addresses (`SERVER_FORWARD_HEADERS_STRATEGY=native`, Tomcat's RemoteIpValve defaults);
  - the app publishes no port, so only nginx can reach it.
- **Verified locally:** 11 registrations from the host, each with a different forged `X-Forwarded-For`, got 201 ten times and then 429, so forging the header doesn't help. While that budget was spent, a registration from a different container on the compose network got 201, so each client has its own budget.
- **With another proxy in front:** nginx would see only that proxy's address, and every user would share one budget. Configure nginx's `real_ip` module (`set_real_ip_from <proxy address>`, `real_ip_header X-Forwarded-For`) so `$remote_addr` is the real client again. Then trust only that proxy.
- **Docker Desktop:** every request from the host machine reaches nginx from the Docker network's gateway address. In the tests that address was `172.20.0.1` for every host-side client, browser and curl alike. So in local runs, all host clients share one per-IP login and register budget: 20 logins and 10 registrations per minute by default. The Postman collection stays within it (5 register requests, 4 of them counted, and 6 logins per run, with no 429s). Running it three times inside one minute would not.

**Timeouts.** nginx keeps its default 60 s proxy timeouts, except on `/api/me/ask`, which gets 300 s. One ask can make two LLM calls, each with a 60 s read timeout and one retry. Verified with a stub backend that answers after 75 s: `/api/me/ask` returned 200 after 75 s, and `/api/me/portfolio` got nginx's 504 at 60 s. An outer proxy needs at least the same timeout on `/api/me/ask`.

## Single-instance limits

The stack is designed for **one app instance**:
- **Rate limits** (login, register, ask) are counted in memory. Each instance would count separately, and every restart resets them. Running several instances would need a shared store.
- **Logout** revocation is stored in the database (`users.token_version`), so it would still work across instances.
- **The web app keeps the JWT in memory only.** A page refresh logs the user out, and there are no refresh tokens: a session lasts at most 30 minutes.
- **Snapshots** after a price change are written inline, one row per holder, in the price update's transaction.
