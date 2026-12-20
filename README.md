# FolioTrack

A portfolio and trade-management REST API in Spring Boot and PostgreSQL. You can hold cash and stocks, place market orders safely under concurrency, track P&L and history, and ask questions about your portfolio in plain English through a guarded GenAI SQL pipeline.

[![CI](https://github.com/Pranav-146/FolioTrack/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/Pranav-146/FolioTrack/actions/workflows/ci.yml)
[![Quality Gate Status](https://sonarcloud.io/api/project_badges/measure?project=Pranav-146_FolioTrack&metric=alert_status)](https://sonarcloud.io/summary/new_code?id=Pranav-146_FolioTrack)
[![Coverage](https://sonarcloud.io/api/project_badges/measure?project=Pranav-146_FolioTrack&metric=coverage)](https://sonarcloud.io/summary/new_code?id=Pranav-146_FolioTrack)

![FolioTrack dashboard showing a portfolio with an unrealized gain on AAPL and a loss on KO](docs/screenshots/dashboard.png)

More screenshots: [filled order](docs/screenshots/order-filled.png) · [rejected order](docs/screenshots/order-rejected.png) · [ask your portfolio](docs/screenshots/ask.png) · [error handling](docs/screenshots/error.png)

## Features

- **Accounts:** register, log in and log out with email and password (BCrypt). Stateless JWT (HS256, 30 min) in the `Authorization` header; logout revokes every token of the account. Login and registration are rate limited. Every user-scoped endpoint lives under `/api/me` and takes the user from the token, never from the request.
- **Portfolio:** cash, holdings, market value, cost basis and unrealized P&L per holding and in total.
- **Orders:** BUY/SELL market orders at the current price, with a weighted average cost. Orders that fail a business rule (not enough cash or shares) are stored as `REJECTED` with a reason.
- **History:** paginated order and transaction history, newest first.
- **Ask your portfolio:** a plain-English question goes to the LLM, which writes SQL. The SQL is validated and run read-only, scoped to your data, and the result comes back as a plain-English answer (Google Gemini).
- **React dashboard:** login, portfolio table, order form and ask box (Vite, in [`frontend/`](frontend/)).
- **Market simulation:** an ADMIN moves prices with `PUT /api/instruments/{symbol}/price`, so P&L changes. FolioTrack is a simulated paper-trading platform, not a brokerage.

## Architecture

```mermaid
flowchart LR
    subgraph Client
        UI["React dashboard<br/>Vite :5173"]
        PM["Postman / Newman"]
    end

    subgraph App["Spring Boot 3.5 · Java 25 · :8080"]
        SEC["Security filter chain<br/>JWT (HS256) · roles"]
        API["REST controllers<br/>Bean Validation + global error handler"]
        ORD["OrderService<br/>one @Transactional per order"]
        ASK["AskService"]
        VAL["SqlValidator<br/>JSqlParser + allowlist"]
        RO["ReadOnlyQueryExecutor<br/>read-only tx · SET LOCAL app.user_id"]
    end

    subgraph PG["PostgreSQL 16 · Flyway"]
        TBL[("tables<br/>users · instruments · holdings<br/>orders · transactions")]
        VW[("v_my_* views<br/>security_barrier<br/>filter on app.user_id")]
    end

    LLM["Google Gemini"]

    UI -- "JSON + Bearer token · CORS allowlist" --> SEC
    PM --> SEC
    SEC --> API
    API --> ORD
    API --> ASK
    ORD -- "app role · JPA<br/>SELECT … FOR UPDATE" --> TBL
    ASK -- "1 question → SQL<br/>4 rows → answer" --> LLM
    ASK -- "2 validate" --> VAL
    ASK -- "3 run" --> RO
    RO -- "foliotrack_readonly role<br/>SELECT on views only · 5 s timeout" --> VW
    VW -.-> TBL

    subgraph CI["GitHub Actions"]
        direction LR
        C1["frontend build"] --> C2["mvnw verify<br/>tests + JaCoCo"] --> C3["SonarCloud<br/>quality gate"] --> C4["docker build"] --> C5["compose up<br/>+ Newman"]
    end
```

## Tech stack

| Area | Tools |
|---|---|
| Backend | Java 25, Spring Boot 3.5 (Web, Data JPA, Validation), springdoc-openapi (Swagger UI) |
| Database | PostgreSQL 16, Flyway migrations, `NUMERIC` money columns |
| GenAI | Google Gemini (model set via `LLM_MODEL`), JSqlParser for SQL validation |
| Frontend | React 19, Vite 8 |
| Testing | JUnit 5, Mockito, `@WebMvcTest` + MockMvc, JaCoCo, Postman/Newman |
| DevOps | Docker (multi-stage), Docker Compose, GitHub Actions, SonarCloud, reference Jenkinsfile |

## Key engineering decisions

**Stateless JWT with Spring's resource server.** `/api/auth/login` checks the BCrypt hash and returns an HS256 token (30 min) carrying only the user id (`sub`), `role` and `token_version`. On every request Spring Security's OAuth2 resource-server filter verifies the signature, expiry, issuer and audience (`aud`), and requires `exp`. The algorithm is pinned, so `alg: none` is rejected. `JWT_SECRET` has no default: the app refuses to start without one of at least 32 bytes. Then `@CurrentUserId` hands the id to the controller ([`SecurityConfig`](src/main/java/com/foliotrack/config/SecurityConfig.java)).

**Logout through a token version, not a denylist.** Each user row has a `token_version`, copied into every token. After signature checks, [`TokenStateAuthenticationConverter`](src/main/java/com/foliotrack/security/TokenStateAuthenticationConverter.java) loads the user's `token_version` and `role` by primary key and rejects the token (401) if the account is gone, the version differs or the role claim disagrees. `POST /api/auth/logout` increments the version in one `UPDATE`, so every token the user holds dies at once. The alternative, a denylist table of revoked token ids (`jti`), can log out one device while others stay signed in, but it grows with every logout, needs a cleanup job for expired entries, and still costs a lookup per request. The version is a single integer that never needs cleaning, at the cost of "log out everywhere" semantics. Either way the check is one indexed lookup per request: that is the price of revocation with stateless tokens.

**Roles come from the database.** The same lookup supplies the authorities, so a forged `"role": "ADMIN"` claim gains nothing even if the signing key leaked, and a demoted admin loses access on the next request instead of when the token expires. A claim that disagrees with the database is rejected outright rather than silently corrected, so a stale or forged token fails loudly. Registration ignores any `role` in the body, and the only `ADMIN` comes from the environment.

**Rate limiting on login and register, in memory.** Login allows 20 attempts per minute per client IP (password spraying) and 5 per minute per normalized email (a botnet guessing one account); registration allows 10 per minute per IP. Over the limit: 429 with `Retry-After` and the standard error JSON, before any password is hashed ([`AuthRateLimiter`](src/main/java/com/foliotrack/security/AuthRateLimiter.java)). Fixed windows in a `ConcurrentHashMap`: simple and exact, at the cost of a possible 2x burst across a window boundary. The counters live in one JVM, so this is **single-instance only**; several instances would need a shared store, which is out of scope. `X-Forwarded-For` is not trusted, because any client can set it.

**CSRF is off because nothing is automatic.** CSRF abuses credentials a browser attaches by itself (cookies, HTTP auth). This API keeps no session and sets no cookie (a test asserts no `Set-Cookie` on login, authenticated calls, 401 and 403); the token travels only in the `Authorization` header, which another site's page can't add. If auth ever moves to a cookie, CSRF protection must come back.

**Identity comes only from the token.** Endpoints moved from `/api/users/{id}/…` to `/api/me/…`, so no client-supplied id can select another user. Access rules are URL-based in one place: auth, Swagger and health are public, the price update needs `ADMIN`, and everything else needs a login. 401/403 come back in the same ApiError JSON as every other error. Login returns one message for every failure and hashes even for unknown emails, so neither the text nor the timing reveals which accounts exist. Seeded demo users have no password and can't log in. The only `ADMIN` is bootstrapped from `ADMIN_EMAIL`/`ADMIN_PASSWORD`, and an existing account is never promoted.

**Three database logins, least privilege.** The app no longer runs as the Postgres superuser:

| Login | Used by | Can |
|---|---|---|
| `POSTGRES_USER` (superuser) | the role bootstrap script and operators only | everything |
| `DB_MIGRATION_USER` | Flyway (`spring.flyway.user`) | owns the schema; DDL; `CREATEROLE` (needed by V3, see below) |
| `DB_APP_USER` | the application (`spring.datasource.username`) | `SELECT/INSERT/UPDATE/DELETE` on tables, `USAGE` on sequences; no DDL, owns nothing, no access to `flyway_schema_history` |
| `foliotrack_readonly` | the ask feature | `SELECT` on the four `v_my_*` views only (unchanged) |

A superuser step, [`docker/initdb/10-foliotrack-roles.sh`](docker/initdb/10-foliotrack-roles.sh), creates the logins, moves ownership of existing objects to the migration role, grants the runtime privileges (plus `ALTER DEFAULT PRIVILEGES`, so tables from future migrations are usable by the app with no extra grant), and does the one REVOKE that only a superuser can. It is idempotent and never touches data or Flyway history. On a fresh volume the postgres image runs it automatically; on an existing volume you run it once (see [Upgrading an existing database](#upgrading-an-existing-database)). A Flyway `afterMigrate` callback keeps the runtime role off the history table, and [`DatabaseRoleGuard`](src/main/java/com/foliotrack/config/DatabaseRoleGuard.java) stops the app from starting if its login is a superuser, has `CREATEROLE`/`CREATEDB`, can create in `public` or owns tables, so a config slip can't quietly hand the app DDL.

*Why this shape: an experiment, not a guess.* [`PostgresPrivilegeExperimentIT`](src/test/java/com/foliotrack/integration/PostgresPrivilegeExperimentIT.java) runs the real V1–V3 on PostgreSQL 16 as weaker logins. Findings: a login with only `CREATEROLE` (with or without `CREATEDB`) can run all of V3, **except** `REVOKE EXECUTE ON FUNCTION pg_catalog.set_config FROM PUBLIC`, which doesn't fail: Postgres prints `WARNING: no privileges could be revoked for "set_config"` and moves on, so Flyway would record V3 as applied while every role could still call `set_config` (the function the ask feature's isolation depends on). Without `CREATEROLE`, or without `ADMIN OPTION` on the pre-created read-only role, V3 fails with `permission denied to alter role`. The REVOKE is per database. And Flyway itself calls `set_config('search_path', …)` when it connects, so the migration role must keep `EXECUTE` on it. Hence: a superuser does the REVOKE (and gives `set_config` back to the migration role only), and the migration role gets `CREATEROLE` plus `ADMIN OPTION` (without `INHERIT`/`SET`) on the read-only role. On PG16 `CREATEROLE` only lets it manage roles it holds `ADMIN OPTION` on. Alternatives considered: running Flyway as the superuser (simplest, but every migration then runs with unlimited power); a new migration to redo V3's REVOKE (impossible: it would run as the same non-superuser and hit the same silent no-op); editing V3 (forbidden: applied migrations are immutable).

**Pessimistic locking for concurrent orders.** Every order first loads the user row with `PESSIMISTIC_WRITE` (`SELECT … FOR UPDATE`, see [`UserRepository`](src/main/java/com/foliotrack/repository/UserRepository.java)). Orders for the same user therefore run one at a time, and the cash and holdings checks can't go stale. It was chosen over optimistic `@Version` locking because many clicks on one account are exactly the case where optimistic locking fails and needs a retry loop. Orders for different users don't block each other. *Proof:* [`scripts/concurrency-check.sh`](scripts/concurrency-check.sh) fires 20 parallel BUYs that only 14 can afford. Result: 14 filled, 6 rejected, final cash exactly start − 14 × cost, no overspend.

**One `@Transactional` method per order, with rollback.** Debiting cash, upserting the holding, and saving the order and its transaction all happen in one transaction, so if any step fails nothing is saved. *Proof:* [`scripts/rollback-check.sh`](scripts/rollback-check.sh) installs a temporary trigger that makes the final `transactions` insert fail. The API returned 500, and the user's cash, holding and order count were unchanged.

**BigDecimal end to end.** Money is `NUMERIC(15,2)` / `NUMERIC(12,2)` in Postgres and `BigDecimal` in Java (average cost rounded `HALF_UP` to 2 dp), and never a `double`. The frontend does **no money math**. It only formats values the backend has already computed ([`format.js`](frontend/src/format.js)), because JavaScript numbers are binary floats.

**A rejected order returns `201`.** A BUY you can't afford still creates and stores an order resource, with `status: REJECTED` and a reason. That is a business outcome, not a client error. `4xx` is reserved for bad input (`400`) and unknown users or symbols (`404`).

**GenAI defense in depth.** The LLM writes SQL, so every layer assumes the one before it can fail:
1. **Prompt:** a versioned template ([`ask-sql-v1.txt`](src/main/resources/prompts/ask-sql-v1.txt)) shows the LLM only the user-scoped views, with few-shot examples.
2. **Validator:** [`SqlValidator`](src/main/java/com/foliotrack/service/SqlValidator.java) allows only a single `SELECT`, with no `;`, `--` or `/*`. It blocks write/DDL keywords plus `SET` and `INTO`, and blocks functions such as `set_config` and `pg_*`. JSqlParser must parse the query and find only allowlisted views. The query is then wrapped as `SELECT * FROM (<query>) q LIMIT 100`. A query that fails these checks returns `422` and never runs.
3. **Database:** the query runs on a separate `foliotrack_readonly` role ([V3 migration](src/main/resources/db/migration/V3__ask_views_and_readonly_role.sql)).
   - The role has `SELECT` on the `v_my_*` views only. The views are `security_barrier` and filter on `current_setting('app.user_id')`.
   - The executor sets `app.user_id` with `SET LOCAL` inside a read-only transaction that is always rolled back.
   - There is a 5 s `statement_timeout`, and `set_config` is revoked from `PUBLIC`.

**CORS allowlist.** Only the dashboard origin (`http://localhost:5173`, configurable) can call the API from a browser, with `GET`/`POST`/`PUT` and the `Content-Type`, `Authorization` and `Idempotency-Key` headers. Spring Security's CORS filter answers preflights before authentication ([`CorsConfig`](src/main/java/com/foliotrack/config/CorsConfig.java)).

**Supply-chain hardening.**
- Exact npm versions (`save-exact`) with a committed `package-lock.json`.
- CI installs with `npm ci --ignore-scripts`, and [`.npmrc`](frontend/.npmrc) disables install scripts.
- Newman is pinned to `6.2.3`, installed with `--ignore-scripts` and run without `npx`.
- Maven plugin versions are pinned.
- The CI token has `contents: read` only.
- Secrets live in `.env`, which is gitignored; only `.env.example` is committed.

## Testing & quality

| What | Result |
|---|---|
| Unit + controller tests (surefire, `*Test`, no DB) | **261 tests**, 0 failures |
| Integration tests (failsafe, `*IT`, PostgreSQL 16 via Testcontainers) | **34 tests**, 0 failures |
| Local JaCoCo, unit + IT merged (`target/site/jacoco`) | **98.4 %** instruction (3227/3280), **97.9 %** line (684/699), **92.0 %** branch (127/138) |
| Local JaCoCo, unit tests only (`target/site/jacoco-unit`) | **93.8 %** instruction (3077/3280), **91.7 %** line (641/699), **88.4 %** branch (122/138) |
| SonarCloud quality gate | **Passed**. Ratings A / A / A (reliability, security, maintainability) |
| SonarCloud coverage (its combined line + branch figure, backend only) | **90.3 %** line, **89.4 %** branch (last SonarCloud run, before the auth upgrade) |
| Bugs / vulnerabilities / code smells / duplication | **0 / 0 / 0 / 0 %** |
| Postman collection via Newman (in CI against docker compose) | **40 requests, 149 assertions**, 0 failures |

- **Service tests were written first** for order execution: buy, sell, insufficient cash or holdings, average cost, unknown symbol, invalid quantity. Repositories and the LLM client are mocked with Mockito.
- **Security tests** ([`SecurityConfigTest`](src/test/java/com/foliotrack/web/SecurityConfigTest.java)) send real signed tokens through the real filter chain: missing, malformed, tampered, expired, wrong-key, wrong-issuer, wrong-audience, no-audience, no-`exp`, no-version and `alg: none` tokens all get 401, as do a token used after logout, a token for a deleted account and a signed token whose role claim says ADMIN for a USER. A USER gets 403 on the price update and an ADMIN gets 200. No response sets a cookie. Controller tests prove the user id comes only from the token.
- **Integration tests** ([`src/test/java/com/foliotrack/integration`](src/test/java/com/foliotrack/integration)) run the whole app on a random port against one shared PostgreSQL 16 container that is set up exactly like a fresh compose volume (bootstrap script, Flyway as the migration role, app as the runtime role). They cover register/login, the `lower(email)` index and the normalized-email CHECK, 8 concurrent registrations of one email (exactly one wins, the rest get 409), logout revoking every token, a role changed in the database applying on the next request, cross-user isolation on portfolio, orders, transactions and ask, USER 403 / ADMIN 200 on the price update, an idempotent admin bootstrap, the privilege model of every login, and the app refusing to start as the migration or superuser login. [`ExistingDatabaseUpgradeIT`](src/test/java/com/foliotrack/integration/ExistingDatabaseUpgradeIT.java) rebuilds an old-style database (V1–V5 applied by the superuser, with data), runs the upgrade twice, and checks data and Flyway history are byte-for-byte unchanged before booting the app on it. Each test class deletes the users it created; none relies on the seeded users.
- **Rate limiter tests** ([`RateLimiterTest`](src/test/java/com/foliotrack/security/RateLimiterTest.java), [`AuthRateLimiterTest`](src/test/java/com/foliotrack/security/AuthRateLimiterTest.java)) drive a movable clock, so window resets and `Retry-After` values are exact without sleeping.
- **`SqlValidator` tests** cover allowed queries plus injection attempts: stacked statements, comments, forbidden keywords and functions, Unicode-escaped identifiers, and non-allowlisted tables.
- **Manual checks** run against a local dev stack, not in CI, and both pass. They need bash (Git Bash on Windows) and the running `docker compose` stack. Both change the dev data, so don't run them anywhere else.
  ```bash
  scripts/concurrency-check.sh KO   # [SYMBOL]; registers a throwaway user for the run
  scripts/rollback-check.sh KO      # always drops its trigger on exit, even on failure
  ```

## CI/CD

[`.github/workflows/ci.yml`](.github/workflows/ci.yml) runs on every push and pull request to `main`:

| Job | Steps |
|---|---|
| `build` | checkout (full history for Sonar) → Temurin 25 + Node 22 → **build frontend** (`npm ci --ignore-scripts && npm run build`) → **`./mvnw verify`** (unit tests, then integration tests on PostgreSQL 16 via Testcontainers, merged JaCoCo) → upload reports → **SonarCloud scan** with `sonar.qualitygate.wait=true` (a failed gate fails the build) → **`docker build`** |
| `api-smoke-test` (needs `build`) | `docker compose up --build` (app + Postgres) → wait for `/actuator/health` → **Newman** runs the Postman collection → tear down |

**Jenkins mapping.** [`Jenkinsfile`](Jenkinsfile) is a **reference only and is not run** for this repo. It shows the same pipeline as Jenkins stages:

| Jenkins stage | GitHub Actions equivalent |
|---|---|
| Checkout | `actions/checkout` |
| Build (`package -DskipTests`) | covered by `./mvnw verify` |
| Test (`verify`, JUnit + JaCoCo archive; the agent needs Docker for the `*IT` tests) | `./mvnw verify` + upload reports |
| SonarCloud analysis | SonarCloud scan step |
| Quality gate (`waitForQualityGate`) | `-Dsonar.qualitygate.wait=true` |
| Docker build | `docker build` step |
| *(not in Jenkinsfile)* | frontend build, `api-smoke-test` job |

## API

Interactive docs: **http://localhost:8080/swagger-ui.html** (log in, click **Authorize**, paste the `accessToken`). Every error uses one JSON shape: `timestamp, status, error, message, path, fieldErrors`. Every endpoint except register and login needs `Authorization: Bearer <token>`; without a valid one it returns 401.

| Method | Path | Access | Purpose | Success | Errors |
|---|---|---|---|---|---|
| `POST` | `/api/auth/register` | public | Create a USER `{name, email, password}` with 100000.00 cash → `{accessToken, tokenType, expiresAt, user}` | 201 | 400, 409, 429 |
| `POST` | `/api/auth/login` | public | `{email, password}` → same as register | 200 | 400, 401, 429 |
| `POST` | `/api/auth/logout` | user | Revoke all of the caller's tokens | 204 | 401 |
| `GET` | `/api/me/portfolio` | user | Cash, holdings, P&L, totals | 200 | 401, 404 |
| `POST` | `/api/me/orders` | user | Market order `{symbol, side, quantity}` | 201 (`FILLED` or `REJECTED`) | 400, 401, 404 |
| `GET` | `/api/me/orders?page=&size=` | user | Order history, newest first | 200 | 400, 401 |
| `GET` | `/api/me/transactions?page=&size=` | user | Transaction history, newest first | 200 | 400, 401 |
| `GET` | `/api/instruments` | user | Instruments and current prices | 200 | 401 |
| `PUT` | `/api/instruments/{symbol}/price` | ADMIN | Set price `{price}` (simulate market) | 200 | 400, 401, 403, 404 |
| `POST` | `/api/me/ask` | user | Ask a question `{question}` → `{question, sql, rowCount, answer}` | 200 | 400, 401, 422 (unsafe SQL), 503 (LLM unavailable) |
| `GET` | `/actuator/health` | public | Liveness (`{"status":"UP"}`) | 200 | — |

Paging: `page` defaults to 0, `size` defaults to 20 (1–100).

## Run locally

Prerequisites: Docker, and Node 22 for the dashboard. Java 25 is only needed to build or test outside Docker.

```bash
cp .env.example .env              # set all the passwords and JWT_SECRET (openssl rand -base64 48); LLM_API_KEY is optional
docker compose up -d --build      # Postgres + API on http://localhost:8080 (Flyway seeds 3 users, 10 instruments)

cd frontend
npm ci                            # .npmrc already disables install scripts
npm run dev                       # dashboard on http://localhost:5173
```

Other commands:
- Run tests: `./mvnw verify`.
- Run the API from source: `docker compose up -d db`, then `./mvnw spring-boot:run`.
- Run the Postman suite: `newman run postman/FolioTrack.postman_collection.json -e postman/FolioTrack.local.postman_environment.json` (add `--env-var adminPassword=…` if your `ADMIN_PASSWORD` differs from `.env.example`).
- Log in on the dashboard: the seeded users (alice, bob, charlie) have no password, so register a new account. The admin is `ADMIN_EMAIL`/`ADMIN_PASSWORD` from `.env`.

### Upgrading an existing database

A `pgdata` volume created before the role split has everything owned by the superuser and no migration/app logins, so the new app fails at startup with `password authentication failed for user "foliotrack_migration"` (nothing is changed). Upgrade it once; it is non-destructive and safe to repeat:

```bash
# add DB_MIGRATION_USER/PASSWORD and DB_APP_USER/PASSWORD to .env first (see .env.example)
docker compose up -d db                     # recreates the db container with the new env vars and init-script mount
docker compose exec -T db sh /docker-entrypoint-initdb.d/10-foliotrack-roles.sh
docker compose up -d --build                # app now migrates as the migration role, runs as the runtime role
```

In Git Bash on Windows, prefix the `exec` line with `MSYS_NO_PATHCONV=1`, or Git Bash rewrites the container path. The script only creates roles, transfers ownership and grants privileges: row data and `flyway_schema_history` stay identical (verified by md5 on a real volume and in `ExistingDatabaseUpgradeIT`). Take a `pg_dumpall` first anyway if the data matters.

## Known limitations

- **Plain `SET app.user_id = …` is not blocked by the database.** Any role can set a custom setting. It is blocked only by the validator (which rejects the `SET` keyword) and by the `SELECT * FROM (…)` wrapper, where a `SET` statement can't parse. (`set_config()` *is* revoked at the DB level.)
- **The migration role has `CREATEROLE`.** Migration V3 creates and alters the read-only role, and V3 can't be changed. On PG16 that attribute only reaches roles the migration role holds `ADMIN OPTION` on (just `foliotrack_readonly`), but it can still create new, privilege-less roles. The app never uses this login.
- **`DB_READONLY_USER` must be `foliotrack_readonly`.** V3 hard-codes the name; the bootstrap script refuses anything else.
- **A fresh database logs a V3 warning.** Flyway prints `no privileges could be revoked for "set_config"` while applying V3 as the migration role. It is expected and harmless: the bootstrap already did that REVOKE as the superuser.
- **The frontend is outside Sonar's scope.** The scan covers `src/main` only, so all coverage numbers are backend-only. CI just checks that the frontend builds.
- **The Jenkinsfile is reference-only.** It has never been run. CI is GitHub Actions.
- **No refresh tokens.** A session lasts at most 30 minutes, then the user logs in again. The dashboard keeps the token in memory, so a page reload logs you out.
- **Logout is all-or-nothing.** It revokes every token of the account (all devices); logging out a single device would need a per-token denylist.
- **Rate limits are per instance and reset on restart.** Behind a reverse proxy every client would share the proxy's IP until the proxy is configured as trusted.
- **Registration reveals whether an email is taken** (409). Login does not. Hiding it would need email verification, which is out of scope.
- **Gemini's free tier may use prompts for training.** Questions and query results (portfolio data) are sent to Google. Use demo data only.
- **Newman's transitive dependencies aren't lockfile-pinned.** `newman@6.2.3` is pinned, but its dependency tree is resolved at install time.

## More

- [User stories](docs/USER_STORIES.md) with acceptance criteria and story points
- [Project specification](SPEC.md)
