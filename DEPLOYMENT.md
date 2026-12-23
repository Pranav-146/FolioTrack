# Deploying FolioTrack

> **No deployment has been performed.** This guide describes how the compose stack is meant to be run. It has been
> run locally only (Docker Desktop on Windows) and in CI. FolioTrack is a **simulated paper-trading platform**:
> prices are set by an admin and no real money or brokerage is involved.

## What runs

| Service | Image | Published | Role |
|---|---|---|---|
| `frontend` | `frontend/Dockerfile`: Node builds the app, then `nginxinc/nginx-unprivileged` 1.31 (mainline, uid 101) serves it | `${APP_BIND_ADDRESS:-127.0.0.1}:${APP_PORT:-8080}` | The only entry point. Serves the React app (unknown paths fall back to `index.html`) and proxies `/api`, `/actuator/health`, Swagger UI and `/v3/api-docs` to the app |
| `app` | `Dockerfile`: Temurin 25 JRE, non-root user | no | Spring Boot API |
| `db` | `postgres:16-alpine` | no | PostgreSQL 16, data in the `pgdata` volume |

Every base image is pinned by tag and digest, so a rebuild gets the same base. Dependabot proposes updates to both. Both runtime stages also run `apk upgrade`, so Alpine security fixes released after the base image are applied at build time. The cost is that the packages depend on the day of the build, so rebuild regularly.

**Image scan (Trivy 0.77.0, pinned by digest, on `docker save` tarballs, run locally on 2026-12-23, not in CI):**
- **Frontend image and app image:** 0 findings in their OS packages.
- **App jar:** 6 findings, 5 advisories, in Spring Framework 6.2.19 and Spring Boot 3.5.16: CVE-2026-47884, CVE-2026-47890 and CVE-2026-59414 (critical), CVE-2026-47889 (high), CVE-2026-59281 (medium). Their open-source fixes are only in Spring Boot 4, which the spec rules out; Spring Boot 3.5.16 is the newest open-source 3.5.x. None applies to this app: the README's "Dependency advisories" checks each against the conditions in Spring's advisory.

`pom.xml` overrides Tomcat, Jackson, pgjdbc, Log4j API and Commons Lang to patched releases, which cleared their findings. Re-scan before any real deployment.

**Startup order:**
1. `db` must pass `pg_isready`.
2. `app` must then pass `/actuator/health`. Its check has a 90 s start period for Flyway and boot.
3. `frontend` starts last.

**Measured locally (two clean-volume runs):** the app was healthy about 10.5 s after its container started, and it idled at 280–292 MiB of its 768 MiB memory limit. The whole stack was healthy 32 s after `up` with images already built, or 49 s including the image builds.

## Run it

```bash
cp .env.example .env        # works as it is on your own machine; replace every placeholder anywhere else
docker compose up -d --build --wait
# open http://localhost:8080   (Swagger UI: http://localhost:8080/swagger-ui.html)
```

**Only this machine can reach it by default.** nginx is published on `127.0.0.1` only. To serve other machines, set `APP_BIND_ADDRESS` (for example `0.0.0.0`, or one interface's address), and put TLS in front (see [Reverse proxy and TLS](#reverse-proxy-and-tls)). The database and the API never get a host port.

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
| `APP_PORT`, `APP_BIND_ADDRESS` | optional | The host port for nginx (default 8080) and the address it is published on (default `127.0.0.1`, this machine only). |
| `FOLIOTRACK_PRODUCTION` | optional | `true` refuses the `.env.example` placeholders, in both the app and the database container (see [Production mode](#production-mode)). Default `false`. |
| `ASK_MAX_CONCURRENT`, `ASK_GLOBAL_PER_DAY`, `ASK_DEADLINE_SECONDS`, `ASK_PROXY_READ_TIMEOUT_SECONDS` | optional | Limits shared by all users of `/api/me/ask`: asks at once (4), asks per 24 h (500), one deadline per ask (120 s), and nginx's timeout it is checked against (150 s). See [Timeouts](#timeouts). |
| `RATE_LIMIT_MAX_TRACKED_KEYS`, `ASK_RATE_LIMIT_MAX_TRACKED_USERS` | optional | The most clients each in-memory limiter tracks at once (10000). When full, new clients get 429 (README, "Rate limits"). |
| `DB_HOST`, `DB_PORT` | dev only | Used when the API runs from source. Inside compose the app always uses `db:5432`. |

**Placeholders.** `.env.example` holds placeholders. Its `JWT_SECRET` and passwords work, so a local run and CI can start the stack unchanged, but they are public. Never use them anywhere real; production mode refuses them.

## Production mode

Set `FOLIOTRACK_PRODUCTION=true` in `.env` for anything other than a local run. Compose passes it to both containers:
- **Database container:** `docker/db/entrypoint.sh` runs `docker/db/production-check.sh` on **every start**, before PostgreSQL. A placeholder in `POSTGRES_PASSWORD` or any `DB_*_PASSWORD` stops the container, and it keeps failing on each restart. The message names the variables, never the values.
- **App:** `ProductionSettingsGuard` refuses to start if `JWT_SECRET`, `ADMIN_PASSWORD` or a database password is a placeholder. `AdminBootstrap` refuses to start if **any** ADMIN account in the database still has a placeholder password.

A placeholder is any value from `.env.example`, or anything containing `change-me`, in any case.

**Verified on throwaway stacks (Phase U8):**
- With `.env.example` values and production mode, the database restarted 8 times in 15 s with the check's error, the app never started, and the volume stayed empty.
- With the same values and no production mode, the whole stack came up healthy.

The check was first an init script. That did not hold: the container exited, the restart policy started it again, and the image skips init scripts once the data directory exists. So it now runs from the entrypoint.

**What production mode does not see:** the database's own passwords on an existing volume. The checks above read `.env`, but PostgreSQL ignores `POSTGRES_PASSWORD` once the data directory exists, and the role passwords are those the roles script last set. So a volume created with placeholders keeps them, whatever `.env` says now. See the next section.

### Switching an existing volume to production mode

1. **Back up** ([Backups](#backups)).
2. **Put real values in `.env`** ([Secrets](#secrets)) and set `FOLIOTRACK_PRODUCTION=true`.
3. **Check what the database really accepts:**

   ```bash
   docker compose stop app frontend
   docker compose up -d --wait db
   docker compose exec -T db sh /foliotrack/production-check.sh --live
   ```

   `--live` tries every placeholder as a real password login, for the superuser and the three FolioTrack roles. Any login that works is reported as `live-login:<role>`, and the check fails. Each refused attempt leaves a `password authentication failed` line in the PostgreSQL log, which is expected.
4. **If it fails, set the live passwords from `.env`.** The superuser first (the password goes in as a psql variable, never in the SQL text), then the roles script, which re-sets all three role passwords:

   ```bash
   docker compose exec -T db sh -c 'printf "%s\n" "ALTER ROLE CURRENT_USER PASSWORD :'"'"'pw'"'"';" | psql -X -q -v ON_ERROR_STOP=1 -v pw="$POSTGRES_PASSWORD" -U "$POSTGRES_USER" -d "$POSTGRES_DB"'
   docker compose exec -T db sh /docker-entrypoint-initdb.d/10-foliotrack-roles.sh
   docker compose exec -T db sh /foliotrack/production-check.sh --live
   ```

5. **Start the rest:** `docker compose up -d --build --wait`. If an admin account still has a placeholder password, the app stops with that message: rotate it ([below](#rotating-the-admin-password)), then start again.

In Git Bash on Windows, prefix the `exec` lines with `MSYS_NO_PATHCONV=1`.

**Verified (Phase U8)** on a throwaway volume created with placeholders:
- After step 2, the start check passed, but `--live` failed for all four logins.
- After step 4, `--live` passed.
- The app then refused to start because the existing admin had the placeholder password. After the rotation below it started; the new admin could log in (200), and the old account with its old password could not (401).

## Secrets

- **`JWT_SECRET`:** generate a new one for every environment, for example `openssl rand -base64 48` (48 random bytes). Changing it invalidates every issued token, so everyone must log in again.
- **Database passwords:** use a long random value for each one. The bootstrap script reads them from the environment and never echoes them.
- **`ADMIN_PASSWORD`:** 12 characters or more; it only applies when the admin is first created ([Rotating the admin password](#rotating-the-admin-password)).
- **`LLM_API_KEY`:** optional. Only the app container receives it; the database container gets only the variables it needs.
- **Never printed.** The production checks name variables, never values. Don't paste `.env` into tickets or chats.
- **Never committed.** Secrets reach the containers only through `.env` and compose interpolation. They are not in the images; the Phase U6 check searched both images' history and every layer for the values in `.env` and found none.

## Admin bootstrap

If `ADMIN_EMAIL` and `ADMIN_PASSWORD` are set (the password needs 12 or more characters), the app creates that ADMIN at startup, unless the email is already registered. Restarts don't change an existing account. If the account exists and `ADMIN_PASSWORD` no longer matches its password, the app logs a warning at startup. It never logs either password.

### Rotating the admin password

**Changing `ADMIN_PASSWORD` in `.env` does not change an admin that already exists.** To rotate it, replace the account: bootstrap a new admin, then demote the old one. Demoting also revokes the old account's tokens.

1. Set a new `ADMIN_EMAIL` and a real `ADMIN_PASSWORD` in `.env`.
2. Demote the old account, with its email in place of `old-admin@example.com`:

   ```bash
   docker compose stop app
   docker compose exec -T db sh -c 'printf "%s\n" "UPDATE users SET role = '"'"'USER'"'"', password_hash = NULL, token_version = token_version + 1 WHERE email = lower(trim(:'"'"'old'"'"'));" | psql -X -v ON_ERROR_STOP=1 -v old="$1" -U "$POSTGRES_USER" -d "$POSTGRES_DB"' sh old-admin@example.com
   docker compose up -d --wait
   ```

   `UPDATE 1` confirms it. The app logs `Admin account created from ADMIN_EMAIL`.

A NULL password hash means the account can't log in, like the seeded demo users, and its orders and history stay. The old admin keeps working until this point, so there is no time without an admin.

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

In Git Bash on Windows, prefix the `exec` line with `MSYS_NO_PATHCONV=1`. Take a backup first (below). An existing volume skips every init script, so in production mode also run the live check ([Switching an existing volume to production mode](#switching-an-existing-volume-to-production-mode)).

**Verified (Phase U8):** a volume created by `main` at `66607d0` (one user, one filled order) was started with the Phase U8 version. Flyway reported the schema up to date at version 9, the same user logged in with the same cash, holding and order, and the Postman collection passed (48 requests, 183 assertions, 0 failed).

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

**If the TLS terminator runs on the same host,** keep the default `APP_BIND_ADDRESS=127.0.0.1` and point it at `127.0.0.1:${APP_PORT}`: only the terminator is reachable from outside. Set `APP_BIND_ADDRESS` to another address only for a terminator on another machine, and then firewall that port to it.

**Client IP and rate limits.** The login and register limits are per client IP.
- **The chain inside the stack:**
  - nginx overwrites `X-Forwarded-For` with the address of whoever connected to it, and drops any forwarding headers the client sent;
  - the app trusts `X-Forwarded-For` only from private-network addresses (`SERVER_FORWARD_HEADERS_STRATEGY=native`, Tomcat's RemoteIpValve defaults);
  - the app publishes no port, so only nginx can reach it.
- **Verified locally:** 11 registrations from the host, each with a different forged `X-Forwarded-For`, got 201 ten times and then 429, so forging the header doesn't help. While that budget was spent, a registration from a different container on the compose network got 201, so each client has its own budget.
- **With another proxy in front:** nginx would see only that proxy's address, and every user would share one budget. Configure nginx's `real_ip` module (`set_real_ip_from <proxy address>`, `real_ip_header X-Forwarded-For`) so `$remote_addr` is the real client again. Then trust only that proxy.
- **Docker Desktop:** every request from the host machine reaches nginx from the Docker network's gateway address. In the tests that address was `172.20.0.1` for every host-side client, browser and curl alike. So in local runs, all host clients share one per-IP login and register budget: 20 logins and 10 registrations per minute by default. The Postman collection stays within it (5 register requests, 4 of them counted, and 6 logins per run, with no 429s). Running it three times inside one minute would not.

### Timeouts

nginx keeps its default 60 s proxy timeouts, except on `/api/me/ask`, which gets 150 s.

**One ask has one deadline, 120 s by default (`ASK_DEADLINE_SECONDS`).** It covers both LLM calls, their retries and the query. Each step gets only the time left: an HTTP attempt's connect and read timeouts are cut to it, and so are the query's timeouts. With under 1 s left, or under 5 s for a retry, the ask stops with 503.

**Why 120 s:** real Gemini calls took 23–42 s each, and an ask makes two, so 2 × 42 s plus a few seconds for the query is about 90 s. 120 s leaves headroom.

**Checked at startup:** the app refuses to start unless the deadline is at least 10 s below `ASK_PROXY_READ_TIMEOUT_SECONDS` (150 s, nginx's value). So nginx never gives up before the app has answered. If you change nginx's timeout in `frontend/nginx/default.conf`, change that variable too. An outer proxy needs at least 150 s on `/api/me/ask`.

**Measured (Phase U6, with 300 s at the time):** with a stub backend that answers after 75 s, `/api/me/ask` returned 200 after 75 s, and `/api/me/portfolio` got nginx's 504 at 60 s.

## Single-instance limits

The stack is designed for **one app instance**:
- **Rate limits** (login, register, ask) are counted in memory. Each instance would count separately, and every restart resets them. Running several instances would need a shared store.
- **Logout** revocation is stored in the database (`users.token_version`), so it would still work across instances.
- **The web app keeps the JWT in memory only.** A page refresh logs the user out, and there are no refresh tokens: a session lasts at most 30 minutes.
- **Snapshots** after a price change are written inline, one row per holder, in the price update's transaction.
