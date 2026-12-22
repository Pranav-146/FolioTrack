# FolioTrack

A full-stack portfolio and trade-management app: Spring Boot and PostgreSQL behind an nginx-served React frontend. Users hold cash and stocks, place market orders that stay correct under concurrency and retries, track P&L and performance, and ask questions about their portfolio in plain English through a guarded LLM-to-SQL pipeline.

> **Simulated paper trading.** FolioTrack is a learning project. Prices are set by an admin, every account starts with play money, and no real money, brokerage or market data is involved. There is no live demo or hosted deployment: it runs only on your own machine.

[![CI](https://github.com/Pranav-146/FolioTrack/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/Pranav-146/FolioTrack/actions/workflows/ci.yml)
[![Quality Gate Status](https://sonarcloud.io/api/project_badges/measure?project=Pranav-146_FolioTrack&metric=alert_status)](https://sonarcloud.io/summary/new_code?id=Pranav-146_FolioTrack)
[![Coverage](https://sonarcloud.io/api/project_badges/measure?project=Pranav-146_FolioTrack&metric=coverage)](https://sonarcloud.io/summary/new_code?id=Pranav-146_FolioTrack)

The badges show the `main` branch. The coverage badge is SonarCloud's combined figure for the backend (see [Testing](#testing)).

![FolioTrack dashboard with cash, total value, P&L, holdings and the performance chart](docs/screenshots/dashboard.png)

More screenshots: [login](docs/screenshots/login.png) · [filled order](docs/screenshots/trade-filled.png) · [rejected order](docs/screenshots/trade-rejected.png) · [order history](docs/screenshots/orders.png) · [instruments with the admin price control](docs/screenshots/instruments-admin.png) · [ask your portfolio](docs/screenshots/ask.png) (Gemini was unavailable when the screenshots were taken, so it shows the failure message)

## Contents

[Features](#features) · [Architecture](#architecture) · [Tech stack](#tech-stack) · [Quick start](#quick-start) · [Development](#development) · [API](#api) · [Design decisions](#design-decisions) · [Testing](#testing) · [CI/CD and Docker](#cicd-and-docker) · [Security and privacy](#security-and-privacy) · [Known limitations](#known-limitations) · [Project structure](#project-structure) · [Further docs](#further-docs)

## Features

- **Accounts:** register, log in and log out (BCrypt passwords, stateless 30-minute JWT). Logout revokes every token of the account. Login and registration are rate limited. User-scoped endpoints live under `/api/me` and take the user only from the token.
- **Orders:** BUY and SELL market orders at the current price, exactly once per `Idempotency-Key`. Orders that fail a business rule are stored as `REJECTED` with a reason.
- **Portfolio:** cash, holdings, exact cost basis, unrealized and realized P&L, read as one consistent snapshot.
- **Performance chart:** built only from real snapshots recorded after registration, filled orders and price changes. Nothing is backfilled.
- **History:** paginated orders and transactions.
- **Market simulation:** only an ADMIN can change a price.
- **Ask your portfolio:** a question becomes SQL (Google Gemini), which is validated, run read-only over the user's own views, and summarised in plain English.
- **Web app:** React single-page app with a dashboard, trade form, history, instruments and ask page, served by nginx on the same origin as the API.

## Architecture

```mermaid
flowchart LR
    BR["Browser"] -- "HTTP :8080" --> NG
    PM["Postman / Newman"] -- "HTTP :8080" --> NG

    NG["nginx (frontend image)<br/>serves the React app<br/>proxies /api, /actuator/health, Swagger"]

    subgraph App["Spring Boot 3.5 · Java 25 (port not published)"]
        SEC["Security filter chain<br/>JWT · token_version · role from DB"]
        API["REST controllers<br/>validation · ApiError JSON"]
        ORD["OrderService<br/>one transaction per order"]
        ASK["AskService<br/>SqlValidator · ReadOnlyQueryExecutor"]
    end

    subgraph PG["PostgreSQL 16, not published"]
        TBL[("tables")]
        VW[("v_my_* views")]
    end

    LLM["Google Gemini"]

    NG -- "X-Forwarded-For = client IP" --> SEC
    SEC --> API
    API --> ORD
    API --> ASK
    ORD -- "runtime role foliotrack_app" --> TBL
    ASK -- "read-only role foliotrack_readonly" --> VW
    VW -.-> TBL
    ASK -- "question, view schema, result rows" --> LLM
```

<details>
<summary><b>Data model</b> (from migrations V1–V9)</summary>

```mermaid
erDiagram
    users ||--o{ holdings : owns
    users ||--o{ orders : places
    users ||--o{ transactions : has
    users ||--o{ portfolio_snapshots : has
    instruments ||--o{ holdings : "held as"
    instruments ||--o{ orders : "traded in"
    orders ||--o| transactions : "settled by"

    users {
        bigint id PK
        varchar name
        varchar email UK "trimmed, lower-case (CHECK)"
        numeric cash_balance "15,2, at least 0"
        varchar password_hash "NULL for seeded demo users"
        varchar role "USER or ADMIN"
        int token_version "incremented on logout"
        timestamptz created_at
    }
    instruments {
        bigint id PK
        varchar symbol UK
        varchar name
        numeric current_price "12,2, above 0"
        timestamptz updated_at
    }
    holdings {
        bigint id PK
        bigint user_id FK "UNIQUE with instrument_id"
        bigint instrument_id FK
        int quantity "above 0"
        numeric cost_basis "15,2, exact money paid"
        numeric avg_cost "16,4, derived (CHECK)"
    }
    orders {
        bigint id PK
        bigint user_id FK
        bigint instrument_id FK
        varchar side "BUY or SELL"
        int quantity
        numeric price_at_execution "12,2"
        varchar status "FILLED or REJECTED"
        varchar rejection_reason
        numeric realized_pnl "FILLED SELL only"
        varchar idempotency_key "UNIQUE with user_id"
        varchar request_hash "SHA-256"
        timestamptz created_at
    }
    transactions {
        bigint id PK
        bigint user_id FK
        bigint order_id FK
        varchar type "BUY or SELL"
        numeric amount "15,2"
        timestamptz created_at
    }
    portfolio_snapshots {
        bigint id PK
        bigint user_id FK
        timestamptz taken_at
        numeric cash "18,2"
        numeric market_value "18,2"
        numeric cost_basis "18,2"
        numeric realized_pnl "18,2"
        numeric total_value "18,2"
    }
```

The ask feature reads four views over these tables (`v_my_account`, `v_my_holdings`, `v_my_orders`, `v_my_transactions`), each filtered to the current user.
</details>

<details>
<summary><b>Authentication and token lifecycle</b></summary>

```mermaid
sequenceDiagram
    participant B as Browser
    participant A as Spring Boot
    participant D as PostgreSQL
    B->>A: POST /api/auth/login (email, password)
    A->>A: rate limit per IP and per email (429 when over)
    A->>D: find user by normalized email
    A->>A: BCrypt check, one 401 message for every failure
    A-->>B: 200 accessToken (HS256, 30 min, sub, role, token_version, iss, aud)
    B->>A: GET /api/me/portfolio with Authorization Bearer
    A->>A: verify signature, exp, iss and aud
    A->>D: load token_version and role by user id
    alt account gone, version differs or role differs
        A-->>B: 401 ApiError
    else token matches the database
        A-->>B: 200
    end
    B->>A: POST /api/auth/logout
    A->>D: token_version = token_version + 1
    A-->>B: 204, every earlier token of the account now fails
```
</details>

<details>
<summary><b>Order flow: locks and idempotency</b></summary>

```mermaid
sequenceDiagram
    participant C as Client
    participant S as OrderService (one transaction)
    participant D as PostgreSQL
    C->>S: POST /api/me/orders with Idempotency-Key
    S->>D: lock the instrument FOR SHARE
    S->>D: lock the user row FOR UPDATE
    S->>D: look up the order with (user_id, key)
    alt key seen with the same request hash
        S-->>C: 201, the original order (replay)
    else key seen with a different request hash
        S-->>C: 422
    else new key
        S->>S: check cash (BUY) or shares (SELL)
        alt not enough
            S->>D: insert REJECTED order with reason and key
            S-->>C: 201 REJECTED
        else enough
            S->>D: update cash, holding and cost basis
            S->>D: insert FILLED order, transaction, snapshot
            S-->>C: 201 FILLED
        end
    end
    Note over S,D: any failure rolls back everything, the key included
```

Every transaction that locks more than one row takes the instrument first, then users by ascending id, so price changes and orders cannot deadlock.
</details>

<details>
<summary><b>Ask pipeline and its guardrails</b></summary>

```mermaid
flowchart TD
    Q["POST /api/me/ask<br/>user id from the token only"] --> RL{"per-user budget<br/>10 per minute, 100 per day"}
    RL -- "over" --> E429["429 with Retry-After"]
    RL -- "ok" --> G1["LLM call 1: prompt ask-sql-v3<br/>view schema and examples, returns SQL"]
    G1 -- "unreachable, timeout, 429, 5xx" --> E503["503"]
    G1 -- "empty, blocked or malformed" --> E502["502"]
    G1 --> V{"SqlValidator, deny by default<br/>text checks, one SELECT<br/>AST allowlists, size limits"}
    V -- "rejected" --> E422["422, generic message<br/>never executed"]
    V -- "accepted" --> W["wrapped: SELECT * FROM (query) q LIMIT 101"]
    W --> X["ReadOnlyQueryExecutor<br/>refuses any semicolon<br/>read-only role, read-only transaction<br/>SET LOCAL app.user_id<br/>5 s server and 6 s client timeouts<br/>always rolled back"]
    X --> VW[("v_my_* views<br/>security_barrier, filtered on app.user_id")]
    X -- "query error or timeout" --> E422
    X --> CAP["cap: 100 rows and 32 KB<br/>sets the truncated flag"]
    CAP --> G2["LLM call 2: prompt ask-answer-v2<br/>rows to a plain-English answer"]
    G2 --> R["200 with question, sql, rowCount, truncated, answer"]
```

Each LLM call has a 5 s connect and 60 s read timeout per attempt and at most one retry (only on HTTP 500, 502, 503 or 504, or a refused connection).
</details>

## Tech stack

| Area | Tools |
|---|---|
| Backend | Java 25, Spring Boot 3.5.16 (Web, Data JPA, Validation, Security, OAuth2 resource server), springdoc-openapi |
| Database | PostgreSQL 16, Flyway (V1–V9), `NUMERIC` money columns |
| GenAI | Google Gemini (model from `LLM_MODEL`), JSqlParser 5.3 for SQL validation |
| Frontend | React 19, React Router, Vite 8, Tailwind CSS 4, Recharts |
| Testing | JUnit 5, Mockito, MockMvc, Testcontainers, JaCoCo, Vitest, React Testing Library, Postman/Newman |
| DevOps | Docker (multi-stage, base images pinned by digest), nginx (unprivileged), Docker Compose, GitHub Actions, Dependabot, SonarCloud, reference Jenkinsfile |

## Quick start

Prerequisite: Docker.

```bash
cp .env.example .env              # set every password and JWT_SECRET (openssl rand -base64 48); LLM_API_KEY is optional
docker compose up -d --build --wait
```

Open http://localhost:8080 and register an account (it starts with 100000.00 of play money). Swagger UI is at http://localhost:8080/swagger-ui.html. The seeded demo users have no password and cannot log in. The admin is `ADMIN_EMAIL` / `ADMIN_PASSWORD` from `.env`. Without `LLM_API_KEY` the ask page answers 503.

Only nginx is published; the API and the database are not reachable from the host. [DEPLOYMENT.md](DEPLOYMENT.md) covers the environment variables, the database roles, backups, TLS and the single-instance limits.

### Upgrading an existing database

A `pgdata` volume from before the database role split needs a one-off, non-destructive bootstrap run (`docker/initdb/10-foliotrack-roles.sh`). The steps are in [DEPLOYMENT.md](DEPLOYMENT.md#upgrading-an-existing-database).

## Development

Needs Java 25 for the backend and Node 22.22.2 or later for the frontend (`frontend/.nvmrc` pins 22.24.0, which CI uses).

```bash
# API from source, against a database published on 127.0.0.1 by the dev override
docker compose -f docker-compose.yml -f docker-compose.dev.yml up -d db
./mvnw spring-boot:run

# frontend with hot reload on http://localhost:5173; Vite proxies /api to :8080
cd frontend && npm ci && npm run dev
```

How to run each test suite:

| Suite | Command |
|---|---|
| Backend unit + controller tests | `./mvnw test` |
| Backend unit + integration tests (Testcontainers, needs Docker) and JaCoCo | `./mvnw verify` |
| Frontend tests, build and audit | `cd frontend && npm test && npm run build && npm audit` |
| API smoke test through nginx | `newman run postman/FolioTrack.postman_collection.json -e postman/FolioTrack.local.postman_environment.json --env-var adminPassword=<ADMIN_PASSWORD>` |
| Manual concurrency and rollback checks (local throwaway stack only) | `scripts/concurrency-check.sh KO`, `scripts/rollback-check.sh KO` |

The manual scripts change data and call `docker compose` without a project name; [testing.md](docs/testing.md#how-to-run-each-suite) explains how to point them at the right stack.

## API

Interactive docs: http://localhost:8080/swagger-ui.html (log in, click **Authorize**, paste the `accessToken`). Every error has one JSON shape: `timestamp, status, error, message, path, fieldErrors`. Every endpoint except register and login needs `Authorization: Bearer <token>`.

| Method | Path | Access | Purpose | Success | Errors |
|---|---|---|---|---|---|
| `POST` | `/api/auth/register` | public | Create a USER `{name, email, password}` with 100000.00 cash, returns a token | 201 | 400, 409, 429 |
| `POST` | `/api/auth/login` | public | `{email, password}`, returns a token | 200 | 400, 401, 429 |
| `POST` | `/api/auth/logout` | user | Revoke all of the caller's tokens | 204 | 401 |
| `GET` | `/api/me/portfolio` | user | Cash, holdings, P&L, totals | 200 | 401, 404 |
| `GET` | `/api/me/portfolio/history?from=&to=&limit=` | user | Snapshots oldest first (default last 30 days, limit 500, max 2000), with `truncated` | 200 | 400, 401 |
| `POST` | `/api/me/orders` | user | Market order `{symbol, side, quantity}`; `Idempotency-Key` header required | 201 (`FILLED` or `REJECTED`; a replay returns the original) | 400, 401, 404, 422 |
| `GET` | `/api/me/orders?page=&size=` | user | Order history, newest first | 200 | 400, 401 |
| `GET` | `/api/me/transactions?page=&size=` | user | Transaction history, newest first | 200 | 400, 401 |
| `GET` | `/api/instruments` | user | Instruments and current prices | 200 | 401 |
| `PUT` | `/api/instruments/{symbol}/price` | ADMIN | Set a price `{price}` (simulated market) | 200 | 400, 401, 403, 404 |
| `POST` | `/api/me/ask` | user | `{question}` → `{question, sql, rowCount, truncated, answer}` | 200 | 400, 401, 422, 429, 502, 503 |
| `GET` | `/actuator/health` | public | `{"status":"UP"}` | 200 | — |

Paging: `page` defaults to 0, `size` to 20 (1–100).

## Design decisions

One line each; [docs/design-decisions.md](docs/design-decisions.md) has the full reasoning and the evidence.

- **Money is `NUMERIC` in PostgreSQL and `BigDecimal` in Java**, never `double`, with explicit `HALF_UP` rounding. A binary float cannot hold 0.10 exactly. The frontend keeps money as exact decimal text and does no money math. *Alternative:* integer cents (exact too, but every API and SQL value would need scaling).
- **Pessimistic lock on the user row** for every order (`SELECT … FOR UPDATE`), so cash and holdings checks can't go stale. *Alternative:* optimistic `@Version`, which fails exactly when one account gets many clicks and then needs a retry loop.
- **Lock order** is the instrument first, then users by ascending id, so price changes (which lock every holder) and orders can't deadlock.
- **Idempotency** is checked after the user lock and before any money moves, in the order's own transaction: a concurrent duplicate waits and then finds the first order, and a failed order leaves no key behind. *Alternatives:* a separate pending-key table, or Redis (new infrastructure, not atomic with the order).
- **Exact cost basis**: `holdings.cost_basis` stores the money actually paid, and `avg_cost` is derived from it. Migration V7 reconstructed existing data by replaying every filled order in `(created_at, id)` order and verifying the result, never from rounded `avg_cost × quantity`. *Alternative:* FIFO/LIFO lots (more precise for tax, more than this spec needs).
- **Database privilege model**: four logins. The superuser bootstraps only, the migration role runs Flyway, the runtime role has DML only, and the read-only role can SELECT the `v_my_*` views only. The app refuses to start as a privileged login. The shape came from an experiment on real PostgreSQL 16 (`PostgresPrivilegeExperimentIT`). *Alternative:* the app as superuser (simplest, unlimited blast radius).
- **Deny-by-default SQL validator**: the LLM's SQL is parsed into an AST, and anything not on an allowlist of views, columns, functions, casts and clauses is refused. The database role and views are a second line of defence. JSqlParser is pinned in `pom.xml`, and any upgrade must rerun `SqlValidatorTest`. *Alternative:* a keyword blocklist, which misses anything nobody thought to list.
- **Stateless JWT with `token_version`**: HS256 via Spring's OAuth2 resource server. Each request checks the token's version and role against the database, so logout and role changes apply immediately. *Alternative:* a denylist of token ids (per-device logout, but it grows and needs cleanup).

## Testing

Results of the Phase U7 run on 2026-12-22, on this branch. Details, the coverage of each suite and older evidence are in [docs/testing.md](docs/testing.md).

| Suite | Result |
|---|---|
| Backend unit + controller tests (surefire) | 579 tests, 0 failures |
| Backend integration tests (failsafe, PostgreSQL 16 via Testcontainers) | 132 tests, 0 failures |
| Frontend tests (Vitest) | 156 tests in 14 files, 0 failures |
| `npm audit` | 0 vulnerabilities |
| Newman through nginx on the compose stack | 48 requests, 183 assertions, 0 failures (6.6 s, no 429 responses) |

Coverage comes from two different tools; the numbers are not comparable.

| Tool | Scope | Instruction | Line | Branch |
|---|---|---|---|---|
| JaCoCo, local, unit + integration merged | backend `src/main` | 97.5 % (6261/6420) | 96.9 % (1240/1280) | 86.7 % (496/572) |
| JaCoCo, local, unit tests only | backend `src/main` | 94.8 % (6085/6420) | 93.0 % (1191/1280) | 85.5 % (489/572) |
| SonarCloud, `main` at `8d75c0f`, read 2026-12-22 06:40 UTC | backend | — | 96.9 % | 86.7 % |

SonarCloud's combined coverage figure for `main` is 93.7 %, its quality gate passed, and it reports 0 bugs, 0 vulnerabilities, 0 code smells and 0.0 % duplication. This branch has not been analysed by SonarCloud. The frontend is not part of either tool's coverage.

## CI/CD and Docker

[`.github/workflows/ci.yml`](.github/workflows/ci.yml) runs on every push and pull request to `main`. It builds and tests only: no image is pushed and nothing is deployed.

| Job | What it does |
|---|---|
| `backend` | `./mvnw verify` on Temurin 25 (unit tests, then Testcontainers integration tests), uploads the reports and the merged JaCoCo XML |
| `frontend` | `npm ci --ignore-scripts`, `npm test`, `npm run build`, `npm audit --audit-level=high` |
| `sonar` (needs `backend`) | SonarCloud scan with `sonar.qualitygate.wait=true`; skipped for fork and Dependabot PRs, which get no token |
| `smoke` (needs both) | builds both images, `docker compose up --wait`, runs the Postman collection with Newman through nginx, always `down -v` |

Actions are pinned to full commit SHAs, each job has `contents: read` only, checkouts don't keep the token, and Dependabot proposes weekly grouped updates.

**Docker.** Three services: `frontend` (nginx, the only published port, 8080), `app` (Spring Boot, non-root JRE image) and `db` (PostgreSQL 16). All have healthchecks, and the base images are pinned by digest. See [DEPLOYMENT.md](DEPLOYMENT.md).

**Jenkins (reference only, never run).** The [`Jenkinsfile`](Jenkinsfile) maps the same pipeline to Jenkins stages:

| Jenkins stage | GitHub Actions equivalent |
|---|---|
| Checkout | `actions/checkout` in each job |
| Backend build and tests (`./mvnw -B verify`, JUnit and JaCoCo archived) | `backend` |
| Frontend tests and build | `frontend` |
| SonarCloud analysis, then quality gate (`waitForQualityGate`) | `sonar` |
| Docker build (`docker compose build`, no push) | `smoke`, "Build images" step |
| *(not in the Jenkinsfile)* | the Newman smoke test |

## Security and privacy

- **Identity** comes only from the token. No endpoint accepts a user id. The only ADMIN is created from environment variables.
- **The database** is reached by least-privilege logins; the ask feature runs as a role that can only read the current user's views.
- **Secrets** come only from `.env` (gitignored) and are never logged. `JWT_SECRET` has no default, and the app refuses to start without one of at least 32 bytes.
- **nginx** sets a strict Content-Security-Policy and other security headers. It exposes only `/actuator/health` from Actuator and overwrites `X-Forwarded-For`, so clients can't forge their IP for the rate limits.
- **CSRF protection is off** because nothing is sent automatically: the API sets no cookies and the token travels only in the `Authorization` header.

### Privacy and the LLM

- **Sent to Google Gemini when you ask a question:**
  - the question as typed;
  - the prompt with the views' schema;
  - in the second call, the generated SQL and the result rows as JSON (at most 100 rows and 32 KB).

  The rows can include your holdings, orders, transactions, cash and account name, depending on the question.
- **Never sent:** passwords or hashes, email addresses, tokens, and other users' data. The views expose no email or password column, and the validator allows only the views' own columns.
- **At the provider:** its terms decide whether prompts are stored or used for training, and free tiers have generally allowed this. Use demo data only on a free tier. Leave `LLM_API_KEY` unset to turn the feature off.
- **Not logged by the app:** the question, the SQL, result rows, prompts, the LLM's response and the API key. Each ask logs one line with the user id, outcome, a hash prefix of the SQL, row count and timings.
- **Prompt injection:** values in the result rows could contain text written as instructions. The data is the user's own, instrument names are set by the admin, and the summary step has no tools, so at worst it writes a misleading sentence.

## Known limitations

- **Single instance.** Login, registration and ask rate limits are counted in memory: they reset on restart and would not be shared between instances.
- **Short, in-memory sessions.** The web app keeps the token in memory only, so a page refresh logs you out. There are no refresh tokens: a session lasts at most 30 minutes. Logout revokes every token of the account, not just one device.
- **The ask feature depends on Gemini's free tier,** which can be slow or unavailable (the page then shows a 503 or 502). The worst case for one ask, from the configured timeouts, is about 269 s; nginx allows 300 s for this endpoint only.
- **Two critical CVEs remain in `spring-webmvc` 6.2.19** (CVE-2026-47884 and CVE-2026-47890, found by a local Trivy scan in Phase U6). They are fixed only in Spring Framework 7.0.9, which needs Spring Boot 4, and the spec fixes Spring Boot 3.5.x. The same scan found 3 medium findings in the jar and none in either image's OS packages.
- **This branch has not run in CI.** `main` (with Phase U6) passed CI; this documentation branch is verified only locally until it is pushed.
- **The frontend is outside SonarCloud,** and its test coverage is not measured.
- **No deployment exists.** TLS, HSTS and any outer proxy are the operator's job. An extra proxy in front of nginx must be configured as trusted, or all clients share one rate-limit budget (see [DEPLOYMENT.md](DEPLOYMENT.md#reverse-proxy-and-tls)).
- **On Docker Desktop all host clients share one IP** (the Docker network gateway), so they share the login and registration budgets.
- **`SET` is blocked by the application, not the database.** The validator and the executor refuse stacked statements; `set_config()` is revoked in the database.
- **Registration reveals whether an email is taken** (409); login does not.
- **Idempotency keys never expire,** and snapshots are written inline (one row per holder on a price change): fine at this scale.
- **Average-cost basis,** not FIFO/LIFO tax lots.
- **Browsers:** the web app was checked in Chrome and Edge only.
- **The JavaScript bundle is one 711 kB chunk** (210 kB gzipped), so Vite prints a chunk-size warning.

## Project structure

```text
src/main/java/com/foliotrack/   config, domain, dto, exception, llm, repository, security, service, web
src/main/resources/             application.yml, db/migration (Flyway V1–V9), prompts (versioned LLM prompts)
src/test/java/com/foliotrack/   unit and controller tests (*Test), integration tests (integration/*IT)
frontend/                       React app, its Dockerfile and nginx config
docker/initdb/                  database role bootstrap script
postman/                        Postman collection and local environment
scripts/                        manual concurrency and rollback checks
docs/                           design decisions, testing, frontend, user stories, screenshots
```

## Further docs

- [DEPLOYMENT.md](DEPLOYMENT.md): running the stack, environment variables, database roles, backups, TLS
- [docs/design-decisions.md](docs/design-decisions.md): every design decision with its alternatives and evidence
- [docs/testing.md](docs/testing.md): how to run each suite, results, coverage, older evidence
- [docs/frontend.md](docs/frontend.md): the web app's money handling, session, orders and chart
- [docs/USER_STORIES.md](docs/USER_STORIES.md): user stories with acceptance criteria, points and proof
- [SPEC.md](SPEC.md): the project specification and its Addendum A
