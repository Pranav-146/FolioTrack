# FolioTrack

A full-stack portfolio and trade-management app: Spring Boot and PostgreSQL behind an nginx-served React frontend. Users hold cash and stocks, place market orders that stay correct under concurrency and retries, track P&L and performance, and ask questions about their portfolio in plain English through a guarded LLM-to-SQL pipeline.

> **Simulated paper trading.** FolioTrack is a learning project. Prices are set by an admin, every account starts with play money, and no real money, brokerage or market data is involved. There is no live demo or hosted deployment: it runs only on your own machine.

[![CI](https://github.com/Pranav-146/FolioTrack/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/Pranav-146/FolioTrack/actions/workflows/ci.yml)
[![Quality Gate Status](https://sonarcloud.io/api/project_badges/measure?project=Pranav-146_FolioTrack&metric=alert_status)](https://sonarcloud.io/summary/new_code?id=Pranav-146_FolioTrack)
[![Coverage](https://sonarcloud.io/api/project_badges/measure?project=Pranav-146_FolioTrack&metric=coverage)](https://sonarcloud.io/summary/new_code?id=Pranav-146_FolioTrack)

The badges show the `main` branch. The coverage badge is SonarCloud's combined figure for the backend (see [Testing](#testing)).

## Demo

https://github.com/user-attachments/assets/cd3dd743-ce51-48e9-8cbf-7f0c19b7c676

An 81-second silent, captioned video, recorded against the app running locally: creating an account, filled and rejected orders, a partial sell with realized P&L, the allocation and performance chart, order history, and a real Gemini answer with the query that ran (the wait for it is shortened). Nothing needs to be cloned or run to watch it.

More screenshots: [dashboard](docs/screenshots/dashboard.png) · [login](docs/screenshots/login.png) · [filled order](docs/screenshots/trade-filled.png) · [rejected order](docs/screenshots/trade-rejected.png) · [order history](docs/screenshots/orders.png) · [instruments with the admin price control](docs/screenshots/instruments-admin.png) · [ask your portfolio](docs/screenshots/ask.png) (a real Gemini answer, Phase U8)

## Contents

[Demo](#demo) · [Features](#features) · [Architecture](#architecture) · [Tech stack](#tech-stack) · [Quick start](#quick-start) · [Development](#development) · [API](#api) · [Design decisions](#design-decisions) · [Testing](#testing) · [CI/CD and Docker](#cicd-and-docker) · [Security and privacy](#security-and-privacy) · [Known limitations](#known-limitations) · [Project structure](#project-structure) · [Further docs](#further-docs)

## Features

- **Accounts:** register, log in and log out (BCrypt passwords, stateless 30-minute JWT). Logout revokes every token of the account. Login and registration are rate limited. User-scoped endpoints live under `/api/me` and take the user only from the token.
- **Orders:** BUY and SELL market orders at the current price, exactly once per `Idempotency-Key`. Orders that fail a business rule are stored as `REJECTED` with a reason.
- **Portfolio:** cash, holdings, exact cost basis, unrealized and realized P&L, read as one consistent snapshot. The allocation (each holding's and the cash's share of the total) is computed by the server.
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
- **Allocation weights come from the server** (`BigDecimal`, 2 dp, each rounded on its own). They are not nudged to make exactly 100 %, so they can add up to 99.99 or 100.01, and a zero total has no weights at all. *Alternative:* largest-remainder rounding (sums to 100, but shows some holding a share it doesn't have).
- **Stateless JWT with `token_version`**: HS256 via Spring's OAuth2 resource server. Each request checks the token's version and role against the database, so logout and role changes apply immediately. *Alternative:* a denylist of token ids (per-device logout, but it grows and needs cleanup).

### Order idempotency

One `Idempotency-Key` belongs to one intended order, not to one request.

- **Server:** the key is checked after the user row lock and before any money moves, in the order's own transaction. A repeat with the same payload gets the original order back; a different payload under the same key gets 422. A key never expires.
- **Browser** (`frontend/src/trade/PendingOrder.jsx`): an order whose outcome is unknown keeps its key and exact payload, so "Retry" is safe. Unknown means no response, a 5xx, or a 2xx whose body is cut off or is not an order (decided by an explicit flag and a shape check, never by the status alone). While it is unknown:
  - the order form is locked to that order, and the only actions are Retry and Discard (Discard warns that the order may already have been placed);
  - it survives moving between pages, and a banner on the other pages points back to it;
  - an error on a retry never claims the first attempt did not execute;
  - it belongs to the user it was sent for: a different user logging in never sees it, and it is cleared. An expired session keeps it, so the same user can log back in and retry. A confirmed logout discards it.
- **What no web page can protect:** the key lives in memory only, like the token. A reload, a closed tab or a crash loses it. The page warns before a reload or close while an order is being sent or unknown, whoever is logged in, but the browser can skip that warning. The order history then shows whether the order executed.

## Testing

Results of the Phase U8 run on 2026-12-23, run locally. Details, the coverage of each suite and older evidence are in [docs/testing.md](docs/testing.md).

| Suite | Result |
|---|---|
| Backend unit + controller tests (surefire) | 663 tests, 0 failures |
| Backend integration tests (failsafe, PostgreSQL 16 via Testcontainers) | 132 tests, 0 failures |
| Frontend tests (Vitest) | 206 tests in 17 files, 0 failures |
| `npm audit` | 0 vulnerabilities |
| Newman through nginx on the compose stack | 48 requests, 184 assertions, 0 failures (5.2 s, no 429 responses) |

Coverage comes from two different tools; the numbers are not comparable.

| Tool | Scope | Instruction | Line | Branch |
|---|---|---|---|---|
| JaCoCo, local (Phase U8), unit + integration merged | backend `src/main` | 96.8 % (7137/7373) | 96.1 % (1436/1495) | 85.1 % (572/672) |
| JaCoCo, local (Phase U8), unit tests only | backend `src/main` | 94.1 % (6940/7373) | 92.5 % (1383/1495) | 83.8 % (563/672) |
| SonarCloud, `main` at `815935b`, analysed 2026-12-23 10:42 UTC (Phase U8) | backend | — | 96.1 % | 85.1 % |

The JaCoCo rows come from the local `./mvnw verify`. CI's run on `main` at `815935b` also passed: 663 unit and controller tests and 132 integration tests, 0 failures, plus 206 frontend tests, `npm audit` with 0 vulnerabilities, and the Newman smoke test with 184 assertions and 0 failures.

The SonarCloud row comes from SonarCloud's analysis of that commit, fed with CI's merged JaCoCo XML:
- quality gate passed;
- combined coverage 92.7 %;
- 0 bugs, vulnerabilities, code smells and security hotspots, and 0.0 % duplication.

See [docs/testing.md](docs/testing.md#coverage). The frontend is not part of either tool's coverage.

## CI/CD and Docker

[`.github/workflows/ci.yml`](.github/workflows/ci.yml) runs on every push and pull request to `main`. It builds and tests only: no image is pushed and nothing is deployed.

| Job | What it does |
|---|---|
| `backend` | `./mvnw verify` on Temurin 25 (unit tests, then Testcontainers integration tests), uploads the reports and the merged JaCoCo XML |
| `frontend` | `npm ci --ignore-scripts`, `npm test`, `npm run build`, `npm audit --audit-level=high` |
| `sonar` (needs `backend`) | SonarCloud scan with `sonar.qualitygate.wait=true`; skipped for fork and Dependabot PRs, which get no token |
| `smoke` (needs both) | builds both images, `docker compose up --wait`, runs the Postman collection with Newman through nginx, always `down -v` |

Actions are pinned to full commit SHAs, each job has `contents: read` only, checkouts don't keep the token, and Dependabot proposes weekly grouped updates.

**Docker.** Three services: `frontend` (nginx, the only published port: 8080 on `127.0.0.1` unless `APP_BIND_ADDRESS` says otherwise), `app` (Spring Boot, non-root JRE image) and `db` (PostgreSQL 16). All have healthchecks, and the base images are pinned by digest. See [DEPLOYMENT.md](DEPLOYMENT.md).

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

### Rate limits

All counted in memory, per instance (see [Known limitations](#known-limitations)). Over a limit: 429 with `Retry-After` and the standard error JSON.

| Limit | Default | Key |
|---|---|---|
| Login | 20 per minute; 5 per minute | client IP; normalized email |
| Register | 10 per minute | client IP |
| Ask | 10 per minute and 100 per day | user id |

**Guarantees** (`RateLimiter`, tested under 32 threads):
- **Exact:** never more than the limit in a window, also under concurrency. The clock is read inside the lock and never goes backwards.
- **Bounded memory:** each limiter tracks at most 10 000 keys (`RATE_LIMIT_MAX_TRACKED_KEYS`, `ASK_RATE_LIMIT_MAX_TRACKED_USERS`). Expired entries are removed in amortised constant time. An active entry is never evicted, since evicting one would reset someone's limit.
- **When a table is full of active entries, new keys are refused** (429 until the oldest window ends), while keys already tracked are counted as usual. This is the trade-off: whoever fills a table blocks new clients for up to one window. Letting new keys through untracked would instead give whoever fills it unlimited attempts. Filling an auth table takes 10 000 distinct IPs or emails within one minute. The per-day ask table holds a user for 24 hours, so filling it (10 000 different accounts that each asked that day) would block users who haven't asked yet for up to 24 hours.

### Limits on the ask feature

Shared by all users, beside the per-user limits above:
- **At most 4 asks at once** (`ASK_MAX_CONCURRENT`) and **500 per 24 hours** (`ASK_GLOBAL_PER_DAY`). Over either: 503 with `Retry-After`. A request already refused by its user's own limit costs nothing from the global budget.
- **One deadline per ask, 120 s** (`ASK_DEADLINE_SECONDS`), over both LLM calls, their retries and the query. Each step gets only the time left: the HTTP connect and read timeouts, the query's `statement_timeout` and its JDBC timeout. A timeout is never 0, which would mean unlimited; with under 1 s left, the ask stops with 503. A retry needs 5 s left.
- **Measured:** a stub that sends the response headers and then stalls is cut off at the deadline (1.5 s in the test), and is reported as a timeout (503), not as a bad answer.
- **Checked at startup:** the deadline must be at least 10 s below nginx's 150 s timeout for this endpoint (`ASK_PROXY_READ_TIMEOUT_SECONDS`), so nginx never gives up before the app answers.
- **Permits are released on every path** (answer, LLM error, deadline, many concurrent asks); the tests check that every permit comes back after each.

### Dependency advisories

Checked against Spring's own advisories (spring.io/security) and a Trivy 0.77.0 scan of `docker save` tarballs of both images, on 2026-12-23. Spring Boot 3.5.16 is the newest open-source 3.5.x, and Spring publishes fixes for Spring Framework 6.2.x and Spring Boot 3.5.x for enterprise support only. So these stay in the scan results; none is suppressed. Spring Boot 4 is out of scope (SPEC).

| Advisory | Trivy / Spring rating | Affected | Applies here? |
|---|---|---|---|
| CVE-2026-47884, XsltView SSRF/RCE | critical / medium | Framework ≤ 6.2.19 | **No.** Needs `XsltView` and a `/**` mapping that renders a view without an explicit view name. The app renders no views: every endpoint is a `@RestController` returning JSON. |
| CVE-2026-47890, SSE view fragments | critical / low | Framework 6.2.0–6.2.19 | **No.** Needs view fragments streamed over Server-Sent Events. The app has no SSE. |
| CVE-2026-59414, trailing-slash bypass | critical / critical | Boot 3.5.0–3.5.17 | **No.** Concerns matchers built with `EndpointRequest` or `PathRequest`, which the app doesn't use. Tests pin that trailing and doubled slashes never get past an access rule. |
| CVE-2026-47889, SameSite on Jetty WebFlux | high / medium | Framework 6.2.0–6.2.19 | **No.** WebFlux on Jetty 12 only. The app is Spring MVC on Tomcat and sets no cookies. |
| CVE-2026-59281, XSS via `EscapedErrors` | medium / medium | Framework ≤ 6.2.19 | **No.** Needs an HTML-escaping `Errors` rendered into a page. Validation errors here are returned as JSON, and the web app renders them as text. |
| CVE-2026-123889, -123896, -123897, -59451 (published 2026-12-17) | not in the scan / medium–high | Framework 6.2.0–6.2.21 | **No.** They need `AbstractPdfStamperView`, FreeMarker's `SpringTemplateLoader`, a `DataBinder` with direct field access, or a content-versioned static resource chain. The app uses none of these. |
| Six Spring Security advisories (2026-12-17) | not in the scan | Spring Security 7.0–7.2 | **No.** The app uses 6.5.11. |
| CVE-2026-49844 (log4j-api), CVE-2025-48924 (commons-lang3) | medium | 2.24.3; 3.17.0 | **Fixed.** Not reachable here, but patched to 2.25.6 and 3.18.0 in `pom.xml`. |

**Image OS packages:** 0 findings in both images.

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
- **The ask feature depends on Gemini's free tier,** which can be slow or unavailable (the page then shows a 503 or 502). One ask takes at most its 120 s deadline; nginx allows 150 s for this endpoint only.
- **Open scanner findings in Spring Framework 6.2.19 and Spring Boot 3.5.16** (Trivy: 3 critical, 1 high, 1 medium). None applies to this app ([Dependency advisories](#dependency-advisories)), but they stay open: their fixes are in Spring Boot 4, or in releases for enterprise support only.
- **A full rate-limit table refuses new clients** (fail closed) for up to one window, or up to 24 hours for the per-day ask limit ([Rate limits](#rate-limits)).
- **The frontend is outside SonarCloud,** and its test coverage is not measured.
- **No deployment exists.** TLS, HSTS and any outer proxy are the operator's job. Placeholder secrets are refused only in production mode (`FOLIOTRACK_PRODUCTION=true`, [DEPLOYMENT.md](DEPLOYMENT.md#production-mode)), so a copied `.env.example` still runs locally. An extra proxy in front of nginx must be configured as trusted, or all clients share one rate-limit budget (see [DEPLOYMENT.md](DEPLOYMENT.md#reverse-proxy-and-tls)).
- **On Docker Desktop all host clients share one IP** (the Docker network gateway), so they share the login and registration budgets.
- **`SET` is blocked by the application, not the database.** The validator and the executor refuse stacked statements; `set_config()` is revoked in the database.
- **Registration reveals whether an email is taken** (409); login does not.
- **Idempotency keys never expire,** and snapshots are written inline (one row per holder on a price change): fine at this scale.
- **Average-cost basis,** not FIFO/LIFO tax lots.
- **Browsers:** the web app was checked in Chrome and Edge only.
- **The dashboard's chunk is 423 kB** (120 kB gzipped) because it carries the chart library; it loads right after login. The other pages are loaded on demand, and the main bundle is 263 kB (84 kB gzipped).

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
