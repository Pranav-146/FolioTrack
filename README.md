# FolioTrack

A portfolio and trade-management REST API in Spring Boot and PostgreSQL. You can hold cash and stocks, place market orders safely under concurrency, track P&L and history, and ask questions about your portfolio in plain English through a guarded GenAI SQL pipeline.

[![CI](https://github.com/Pranav-146/FolioTrack/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/Pranav-146/FolioTrack/actions/workflows/ci.yml)
[![Quality Gate Status](https://sonarcloud.io/api/project_badges/measure?project=Pranav-146_FolioTrack&metric=alert_status)](https://sonarcloud.io/summary/new_code?id=Pranav-146_FolioTrack)
[![Coverage](https://sonarcloud.io/api/project_badges/measure?project=Pranav-146_FolioTrack&metric=coverage)](https://sonarcloud.io/summary/new_code?id=Pranav-146_FolioTrack)

![FolioTrack dashboard showing a portfolio with an unrealized gain on AAPL and a loss on KO](docs/screenshots/dashboard.png)

More screenshots: [filled order](docs/screenshots/order-filled.png) · [rejected order](docs/screenshots/order-rejected.png) · [ask your portfolio](docs/screenshots/ask.png) · [error handling](docs/screenshots/error.png)

## Features

- **Accounts:** register, log in and log out with email and password (BCrypt). Stateless JWT (HS256, 30 min) in the `Authorization` header; logout revokes every token of the account. Login and registration are rate limited. Every user-scoped endpoint lives under `/api/me` and takes the user from the token, never from the request.
- **Portfolio:** cash, holdings, market value, exact cost basis and unrealized P&L per holding and in total, plus total realized P&L, read as one consistent snapshot.
- **Performance history:** real portfolio snapshots (at registration, after each filled order, after each price change of a held instrument) served as a time series for a chart. Nothing backfilled.
- **Orders:** BUY/SELL market orders at the current price. Exactly once per `Idempotency-Key`: a retried request returns the original order instead of trading again. Each SELL records its realized P&L. Orders that fail a business rule (not enough cash or shares) are stored as `REJECTED` with a reason.
- **History:** paginated order and transaction history, newest first.
- **Ask your portfolio:** a plain-English question goes to the LLM, which writes SQL. The SQL is validated and run read-only, scoped to your data, and the result comes back as a plain-English answer (Google Gemini).
- **React dashboard:** login and registration, a dashboard with a performance chart, a trade form, paginated orders and transactions, an instruments list with an admin-only price control, and the ask page (Vite, in [`frontend/`](frontend/); see [Frontend](#frontend)).
- **Market simulation:** an ADMIN moves prices with `PUT /api/instruments/{symbol}/price`, so P&L changes. FolioTrack is a simulated paper-trading platform, not a brokerage.

## Architecture

```mermaid
flowchart LR
    subgraph Client
        BR["Browser"]
        PM["Postman / Newman"]
    end

    NG["nginx (frontend image) · :8080<br/>React app · proxies /api, health, Swagger"]

    subgraph App["Spring Boot 3.5 · Java 25 · not published"]
        SEC["Security filter chain<br/>JWT (HS256) · roles"]
        API["REST controllers<br/>Bean Validation + global error handler"]
        ORD["OrderService<br/>one @Transactional per order"]
        ASK["AskService"]
        VAL["SqlValidator<br/>JSqlParser + allowlist"]
        RO["ReadOnlyQueryExecutor<br/>read-only tx · SET LOCAL app.user_id"]
    end

    subgraph PG["PostgreSQL 16 · Flyway"]
        TBL[("tables<br/>users · instruments · holdings<br/>orders · transactions · portfolio_snapshots")]
        VW[("v_my_* views<br/>security_barrier<br/>filter on app.user_id")]
    end

    LLM["Google Gemini"]

    BR -- "same origin · JSON + Bearer token" --> NG
    PM --> NG
    NG -- "X-Forwarded-For = client IP" --> SEC
    SEC --> API
    API --> ORD
    API --> ASK
    ORD -- "app role · JPA<br/>instrument FOR SHARE → user FOR UPDATE" --> TBL
    ASK -- "1 question → SQL<br/>4 rows → answer" --> LLM
    ASK -- "2 validate" --> VAL
    ASK -- "3 run" --> RO
    RO -- "foliotrack_readonly role<br/>SELECT on views only · 5 s timeout" --> VW
    VW -.-> TBL

    subgraph CI["GitHub Actions"]
        direction LR
        C1["backend: mvnw verify<br/>tests + JaCoCo"] --> C3["sonar: SonarCloud<br/>quality gate"]
        C2["frontend: npm test,<br/>build, audit"]
        C1 --> C5["smoke: build both images,<br/>compose up + Newman"]
        C2 --> C5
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
| DevOps | Docker (multi-stage, base images pinned by digest), nginx (unprivileged), Docker Compose, GitHub Actions (actions pinned by SHA), Dependabot, SonarCloud, reference Jenkinsfile |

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

**Pessimistic locking for concurrent orders.** Every order locks the user row with `PESSIMISTIC_WRITE` (`SELECT … FOR UPDATE`, see [`UserRepository`](src/main/java/com/foliotrack/repository/UserRepository.java)). Orders for the same user therefore run one at a time, and the cash and holdings checks can't go stale. It was chosen over optimistic `@Version` locking because many clicks on one account are exactly the case where optimistic locking fails and needs a retry loop. Orders for different users don't block each other. *Proof:* [`scripts/concurrency-check.sh`](scripts/concurrency-check.sh) fires 20 parallel BUYs that only 14 can afford. Result: 14 filled, 6 rejected, final cash exactly start − 14 × cost, no overspend.

**One `@Transactional` method per order, with rollback.** Debiting cash, upserting the holding, saving the order (with its idempotency key) and its transaction, and the snapshot all happen in one transaction, so if any step fails nothing is saved. *Proof:* [`scripts/rollback-check.sh`](scripts/rollback-check.sh) installs a temporary trigger that makes the `transactions` insert fail. The API returned 500, and the user's cash, holding and order count were unchanged. Retrying with the same key after the trigger is gone then filled the order once.

**BigDecimal end to end.** Money is `NUMERIC(15,2)` / `NUMERIC(12,2)` in Postgres and `BigDecimal` in Java, and never a `double`. Every rounding is an explicit `HALF_UP` at a stated scale (cents for money, 4 dp for the derived average cost). The frontend does **no money math** and never turns money into a JavaScript number, because JavaScript numbers are binary floats. It keeps every money value as its exact decimal text and only formats it (see [Frontend](#frontend)).

**Idempotent orders: the key is checked under the user lock.** `POST /api/me/orders` requires an `Idempotency-Key` header (1–64 of `A-Z a-z 0-9 . _ : -`; missing or malformed → 400). V6 stores it on the order with a `request_hash` (SHA-256 of the normalized `SYMBOL|SIDE|quantity`) under `UNIQUE (user_id, idempotency_key)`. [`OrderService`](src/main/java/com/foliotrack/service/OrderService.java) runs, in one transaction:

1. lock the instrument (`FOR SHARE`), then the user row (`FOR UPDATE`);
2. look up `(user, key)`. If it was seen with the same hash, return that order unchanged (same status, same body, `REJECTED` included). With a different hash, return **422** with the standard error JSON;
3. only then validate funds and move money; the order row, carrying the key, commits with it.

Because the lookup happens *after* the lock, a concurrent duplicate waits for the first request to commit and then finds its order: ten simultaneous requests with one key produce one order and ten identical responses. Because the key is written in the same transaction as the money, a request that fails mid-way leaves no key, and the retry executes normally. *Mutation check:* moving the lookup above the lock makes `OrderIdempotencyIT` fail (losers hit the unique constraint and get 409) in 3 of 3 runs. Alternatives: a separate idempotency table with a "pending" state (needed when the work spans services; here one transaction covers it), or keys in Redis (new infrastructure, and not atomic with the order). 422 rather than 409 follows the IETF `Idempotency-Key` draft: the request is well-formed but reuses a key for different content. Order `createdAt` is truncated to microseconds in Java, so the replayed body is byte-identical to the first response even though Postgres stores microseconds. Keys don't expire; that is fine for a demo but would need a retention job at scale.

**Exact cost basis, derived average cost, realized P&L.** Before U2 a holding stored only `avg_cost` at 2 dp, so 3 shares bought for 10.00 had a "cost basis" of 3 × 3.33 = 9.99. Now `holdings.cost_basis` (`NUMERIC(15,2)`) is the money actually paid and the source of truth ([`Holding`](src/main/java/com/foliotrack/domain/Holding.java)):

| Event | Rule |
|---|---|
| BUY | `basis += price × qty` (exact) |
| Partial SELL | `released = basis × sold / held`, HALF_UP to cents; `basis −= released` |
| Full SELL | `released = basis` (a closed position leaves no residue) |
| Realized P&L | `price × sold − released`, stored on the FILLED SELL (`orders.realized_pnl`; NULL for BUYs and rejections, enforced by a CHECK) |

`avg_cost` stays for display but is derived: `NUMERIC(16,4)` = `cost_basis / quantity` HALF_UP to 4 dp, assigned in exactly one private method, and enforced by a database CHECK (`avg_cost = half_up_div(cost_basis, quantity, 4)`), so the two can never disagree. Every cent is conserved: `released + remaining = original basis` on every sale, so `cash + Σ cost_basis − Σ realized_pnl` always equals the starting cash. [`CostBasisPropertyTest`](src/test/java/com/foliotrack/domain/CostBasisPropertyTest.java) checks this on 2,000 random sequences (fixed seed), and [`PortfolioConsistencyIT`](src/test/java/com/foliotrack/integration/PortfolioConsistencyIT.java) checks it on live concurrent reads. The basis also stays ≥ 0.01 per share, because a proportional release never takes more than the sold shares' share of it, so `CHECK (cost_basis > 0)` can't reject a legitimate order. Alternatives: FIFO/LIFO lots (more precise for tax, but a lots table and more rules than this spec needs), or average cost only (the old behaviour, loses cents).

**History reconstruction, not estimation.** Migration V7 computes `cost_basis` and `realized_pnl` for existing data by replaying every FILLED order per (user, instrument) in `(created_at, id)` order with the same rules, never from the rounded `avg_cost × quantity`. It does the HALF_UP division in exact integer arithmetic (`half_up_div`), because PostgreSQL's numeric division rounds to an internal scale first. Then it **verifies** the result: replayed quantity must equal `holdings.quantity`, no sale may exceed the shares held at that point, and every FILLED order must have exactly one transaction of the right type and amount, with none for REJECTED ones. Any mismatch raises an exception naming the user, instrument and order, and the whole migration rolls back. [`CostBasisMigrationIT`](src/test/java/com/foliotrack/integration/CostBasisMigrationIT.java) builds a V5 database with realistic history (partial sales, re-buys after a full sale, same-timestamp orders, 33.33 prices), migrates it, and compares every value with an independent BigDecimal oracle. It also checks that corrupted data stops the migration. *Mutation check:* using truncation instead of HALF_UP in V7 fails the oracle test (`3.33` vs `3.34`).

**Consistent portfolio reads: REPEATABLE READ.** `GET /api/me/portfolio` runs several queries (user, holdings, realized total). Under the default READ COMMITTED each statement sees the latest commit, so an order committing between two of them could produce a response with the new cash but the old holdings. The read now runs in one `@Transactional(readOnly = true, isolation = REPEATABLE_READ)`, so every statement sees the same snapshot. It takes no locks and never blocks writers (MVCC), and a read-only transaction can't hit a serialization failure. The alternative, locking the user row for reads, would queue every page view behind orders. *Mutation check:* removing the isolation level makes `PortfolioConsistencyIT` (4 writers × 40 orders against 4 reader loops) find mixed reads in 3 of 3 runs.

**Portfolio snapshots, and why there is no backfill.** [`portfolio_snapshots`](src/main/resources/db/migration/V8__portfolio_snapshots.sql) gets one row (cash, market value, cost basis, realized P&L, total value) in the same transaction as each event that changes a user's value: registration, every FILLED order (not REJECTED ones, not replays), and every price change, once per user holding that instrument. A single set-based `INSERT … SELECT` computes the values in SQL ([`PortfolioSnapshotRepository`](src/main/java/com/foliotrack/repository/PortfolioSnapshotRepository.java)) and skips any user whose values equal their latest snapshot; an unchanged price writes nothing at all. There is no backfill: past prices were never stored, so any earlier point would be invented, and the chart starts at the user's first event after this release. `GET /api/me/portfolio/history` returns the most recent `limit` points of the window (default the last 30 days, 500 points, max 2000) oldest first, with `truncated: true` when the window held more. *Cost:* one extra insert per filled order; a price change costs O(holders): it locks and snapshots every holder, served by the new `holdings(instrument_id)` index. With thousands of holders per instrument that write would be the bottleneck, and snapshots would move to a periodic job or a queue (out of scope).

**Lock order: why price changes and orders can't deadlock.** Every transaction that locks more than one row takes them in one global order: **the instrument first, then users in ascending id.**

| Operation | Locks, in order |
|---|---|
| Order | instrument `FOR SHARE` → its user `FOR UPDATE` |
| Price change | instrument `FOR NO KEY UPDATE` → every holder `FOR UPDATE ORDER BY id` → update the price → insert snapshots |
| Registration, logout, reads | at most one row each, or none |

A deadlock needs a cycle: A holds X and waits for Y while B holds Y and waits for X. Here no transaction ever waits for an instrument while holding a user (instruments always come first), and users are always taken in ascending id order, so no cycle can form. Each lock has a reason:

- The order's `FOR SHARE` on the instrument lets orders on one instrument run in parallel, but makes a price change wait for in-flight orders and vice versa. Without it, an order could create a new holding just after the price change chose its holders, and that user would get no snapshot at the new price.
- `FOR NO KEY UPDATE` instead of `FOR UPDATE` doesn't conflict with the foreign-key `KEY SHARE` locks that inserting orders and holdings take.

[`PortfolioSnapshotIT`](src/test/java/com/foliotrack/integration/PortfolioSnapshotIT.java) runs concurrent price changes and orders on shared users and instruments 5 times (no deadlock, no lost snapshot, the latest snapshot equals the portfolio). It also has a deterministic test that holds an order open with an advisory lock and proves the price change waits for it. *Mutation check:* dropping the instrument `FOR SHARE` fails that test. The random test alone did not catch it, which is why the deterministic test exists.

**Query plans.** [`QueryPlanIT`](src/test/java/com/foliotrack/integration/QueryPlanIT.java) seeds 50,000 orders, 50,000 snapshots and 2,005 holdings, runs `VACUUM ANALYZE` and `EXPLAIN (ANALYZE, BUFFERS)` on every hot query, fails if one stops using its index, and writes the plans to `target/query-plans/phase2-explain.txt`. Summary (PostgreSQL 16, local Docker):

| Query | Plan | Time |
|---|---|---|
| Order history page | Index Scan `idx_orders_user_created` + Incremental Sort (tie-break on id within one timestamp only) | 0.21 ms |
| Snapshot history window (`LIMIT 501` of ~18k rows) | Index Scan `idx_portfolio_snapshots_user_taken`, no sort | 0.19 ms |
| Latest snapshot (dedup check) | Index Scan `idx_portfolio_snapshots_user_taken`, `LIMIT 1` | 0.09 ms |
| Total realized P&L | Index Only Scan `idx_orders_user_realized_pnl` (partial, `INCLUDE realized_pnl`), 0 heap fetches | 1.08 ms (7,143 rows) |
| Idempotency lookup | Index Scan `orders_user_idempotency_key_unique` | 0.10 ms |
| Price change: lock holders | Index Scan `idx_holdings_instrument` | 0.24 ms |
| V7 replay (one-off) | Seq Scan + HashAggregate for the position list; per position, Bitmap Scan on the `user_id`-leading unique index + Sort | 9.0 ms + 4.9 ms per position |

V1's order-history index was kept (the incremental sort touches only the 20-odd rows on the page). The replay runs once at migration time, so it gets no index of its own.

**A rejected order returns `201`.** A BUY you can't afford still creates and stores an order resource, with `status: REJECTED` and a reason. That is a business outcome, not a client error. `4xx` is reserved for bad input (`400`) and unknown users or symbols (`404`).

**GenAI defense in depth.** The LLM writes SQL, so every layer assumes the one before it can fail. Each layer below is tested with the layers before it bypassed.
1. **Prompt:** a versioned template ([`ask-sql-v3.txt`](src/main/resources/prompts/ask-sql-v3.txt); v1 and v2 are kept for reference) shows the LLM only the user-scoped views, the functions it may use, and few-shot examples. V9 recreated the views with the new `realized_pnl` columns, keeping `security_barrier`, the `app.user_id` filter and the read-only grants (a dropped view loses its grants, so they are re-granted in the same migration and tested).
2. **Validator, deny by default:** [`SqlValidator`](src/main/java/com/foliotrack/service/SqlValidator.java) parses the query with JSqlParser and accepts only what is on an allowlist:
   - **Text checks, before parsing:**
     - at most 1000 characters, printable ASCII only;
     - none of `"` `\` `$` `` ` `` `{` `}` `?`, which rule out quoted identifiers, escapes, dollar quoting and JDBC escapes;
     - no `;`, `--` or `/*`;
     - parentheses nested at most 8 deep;
     - the query must start with `SELECT`.
   - **One plain `SELECT`:** no `WITH`, `UNION`, `VALUES`. `FROM`/`JOIN` may only name the four views (bare, unqualified names) or a subquery over them.
   - **Allowed contents:**
     - only the views' own columns and the query's own aliases (this also keeps out `current_user` and other special values);
     - a fixed set of operators and of cast types;
     - 22 functions (aggregates, `coalesce`/`nullif`, rounding, `lower`/`upper`, `date_trunc`, `now`, …).
   - **How deny-by-default is enforced:**
     - The walk over expressions and `FROM` items is a pattern-matching `switch` ending in `default -> reject`.
     - `SELECT`, tables, joins and function calls are rebuilt from only their allowed parts and compared with the original. So `FOR UPDATE`, `INTO`, `WINDOW`, `FILTER`, `LATERAL`, window functions and function tables are refused without being listed one by one.
   - **Size caps:** 250 AST nodes, depth 20, 3 joins.
   - **Wrapping:** the query becomes `SELECT * FROM (<query>) q LIMIT 101`; the extra row shows when the result was cut off.
   - **Rejections:** a rejected query returns `422` with one generic message, never says which rule fired, and never runs.
3. **Executor guard:** [`ReadOnlyQueryExecutor`](src/main/java/com/foliotrack/repository/ReadOnlyQueryExecutor.java) refuses any `;` itself.
   - *Measured, not assumed:* the PostgreSQL JDBC driver splits `a; b` on the client and runs both statements, through a `PreparedStatement` too. With the validator bypassed, a stacked `SET statement_timeout = 0` let a 10 s `pg_sleep` run in full, and a stacked `SET app.user_id = …` switched the user inside the transaction. The rows never came back, because the driver then fails on "no results", but the statements ran. `AskDatabaseGuardIT` pins this behaviour.
   - Two independent timeouts: the server's 5 s `statement_timeout` (`SET LOCAL` on every run) and a 6 s client-side JDBC query timeout, which cancels even if the server setting were changed.
4. **Database:** the query runs on a separate `foliotrack_readonly` role ([V3 migration](src/main/resources/db/migration/V3__ask_views_and_readonly_role.sql)).
   - The role has `SELECT` on the `v_my_*` views only. The views are `security_barrier` and filter on `current_setting('app.user_id')`.
   - The executor sets `app.user_id` with `SET LOCAL` inside a read-only transaction that is always rolled back.
   - `set_config` is revoked from `PUBLIC`.
5. **Limits:**
   - a per-user ask budget (10 per minute, 100 per day, then `429` with `Retry-After`);
   - questions of at most 500 characters (`400`);
   - at most 100 rows;
   - at most 32 KB of result JSON passed on to the summary call. The cut is made at whole rows, the response says `truncated: true`, and the answer prompt must say the answer covers part of the data. If not even one row fits, the request gets `422`.
6. **LLM failures:** explicit connect (5 s) and read (60 s) timeouts per HTTP attempt. They are set in whole seconds through `LLM_CONNECT_TIMEOUT_SECONDS` and `LLM_READ_TIMEOUT_SECONDS`. The app refuses to start on 0, a negative value, or a read timeout above 120 s. The read timeout is 60 s because real Gemini calls were measured at 23–42 s, so a 30 s limit turned many asks into `503`.
   - Unreachable, timeout, `429`, `4xx` or `5xx` → `503`. A malformed, empty or safety-blocked answer → `502`. Both use fixed messages.
   - One retry with 200–600 ms of jitter, only on `500/502/503/504` and refused connections. Never on a read timeout, `429` or other `4xx`.
7. **Logging:** one line per ask: user id, outcome (with the rejection rule or SQLSTATE), a SHA-256 prefix and the length of the SQL, rows, `truncated`, and timings. Never logged: the question, the SQL, result rows, database error text, the prompts, the LLM's response body or the API key. `AskLoggingTest` asserts this on the success, rejection, DB-error and LLM-failure paths.

*Worst-case latency of one ask, from these settings:*
- One HTTP attempt to the LLM takes at most 5 (connect) + 60 (read) = 65 s.
- Each LLM call is at most 65 (attempt) + 0.6 (largest retry delay) + 65 (retry) = 130.6 s. That needs the first attempt to end in a retryable error (a 5xx or a connect failure) at the last moment, and the retry to hang. A read timeout itself is never retried.
- One ask = SQL-generation call (≤ 130.6 s) + validator parse (≤ 2 s parser timeout) + query (≤ 6 s; the server cancels at 5 s, the client at 6 s) + summary call (≤ 130.6 s) = 269.2 s.

That is **about 269 s (4.5 min)** in theory. A typical ask is two LLM calls and a millisecond query. In general the worst case is 2 × (2 × (connect + read) + 0.6) + 8 s, so the 120 s read-timeout ceiling would allow about 509 s.

*JSqlParser is pinned* (`jsqlparser.version` in `pom.xml`). The validator's safety depends on how it parses SQL, so **any upgrade must rerun the full `SqlValidatorTest`**. Its deny-by-default guard test feeds constructs that are not on the allowlist and expects each to be refused: if a new parser version makes one of them pass, the upgrade has allowed something by default.

**CORS allowlist.** Only the dashboard origin (`http://localhost:5173`, configurable) can call the API from a browser, with `GET`/`POST`/`PUT` and the `Content-Type`, `Authorization` and `Idempotency-Key` headers. Spring Security's CORS filter answers preflights before authentication ([`CorsConfig`](src/main/java/com/foliotrack/config/CorsConfig.java)). In the compose stack the web app and the API share nginx's origin, so CORS doesn't come into play there; a foreign `Origin` is still refused (403).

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
| Unit + controller tests (surefire, `*Test`, no DB) | **579 tests**, 0 failures |
| Integration tests (failsafe, `*IT`, PostgreSQL 16 via Testcontainers) | **132 tests**, 0 failures (whole `./mvnw verify`: about 3–4 min locally) |
| Flake check: the 9 concurrency/isolation IT classes run 10 times in a row (Phase 3) | **570 test executions, 0 failures** |
| Flake check: the 5 ask/isolation IT classes run 10 times in a row (Phase U4) | **530 test executions, 0 failures** |
| Local JaCoCo, unit + IT merged (`target/site/jacoco`) | **97.5 %** instruction (6261/6420), **96.9 %** line (1240/1280), **86.7 %** branch (496/572) |
| Local JaCoCo, unit tests only (`target/site/jacoco-unit`) | **94.8 %** instruction (6085/6420), **93.0 %** line (1191/1280), **85.5 %** branch (489/572) |
| SonarCloud quality gate | **Passed**. Ratings A / A / A (reliability, security, maintainability) |
| SonarCloud coverage (its combined line + branch figure, backend only) | **90.3 %** line, **89.4 %** branch (last SonarCloud run, before the auth upgrade) |
| Bugs / vulnerabilities / code smells / duplication | **0 / 0 / 0 / 0 %** |
| Frontend tests (`npm test`: Vitest + React Testing Library, jsdom; in CI since Phase U6) | **156 tests** in 14 files, 0 failures |
| Postman collection via Newman (in CI against docker compose, through nginx) | **48 requests, 183 assertions**, 0 failures (also run on a fresh volume and on an upgraded V1–V5 volume) |

- **Service tests were written first** for order execution: buy, sell, insufficient cash or holdings, average cost, unknown symbol, invalid quantity. Repositories and the LLM client are mocked with Mockito.
- **Security tests** ([`SecurityConfigTest`](src/test/java/com/foliotrack/web/SecurityConfigTest.java)) send real signed tokens through the real filter chain: missing, malformed, tampered, expired, wrong-key, wrong-issuer, wrong-audience, no-audience, no-`exp`, no-version and `alg: none` tokens all get 401, as do a token used after logout, a token for a deleted account and a signed token whose role claim says ADMIN for a USER. A USER gets 403 on the price update and an ADMIN gets 200. No response sets a cookie. Controller tests prove the user id comes only from the token.
- **Integration tests** ([`src/test/java/com/foliotrack/integration`](src/test/java/com/foliotrack/integration)) run the whole app on a random port against one shared PostgreSQL 16 container that is set up exactly like a fresh compose volume (bootstrap script, Flyway as the migration role, app as the runtime role). They cover register/login, the `lower(email)` index and the normalized-email CHECK, 8 concurrent registrations of one email (exactly one wins, the rest get 409), logout revoking every token, a role changed in the database applying on the next request, cross-user isolation on portfolio, orders, transactions and ask, USER 403 / ADMIN 200 on the price update, an idempotent admin bootstrap, the privilege model of every login, and the app refusing to start as the migration or superuser login. [`ExistingDatabaseUpgradeIT`](src/test/java/com/foliotrack/integration/ExistingDatabaseUpgradeIT.java) rebuilds an old-style database (V1–V5 applied by the superuser, with data), runs the upgrade twice, and checks data and Flyway history are byte-for-byte unchanged before booting the app on it. Phase U2 adds [`OrderIdempotencyIT`](src/test/java/com/foliotrack/integration/OrderIdempotencyIT.java) (10 parallel same-key requests → one order and identical responses, replay, REJECTED replay, 422 conflict, per-user keys, a forced mid-order failure that leaves no key and a retry that succeeds), `CostBasisMigrationIT` (V5 history vs an independent oracle, and a mismatch that stops the migration), `PortfolioConsistencyIT` (the cash/basis/realized invariant under concurrent orders and readers), `PortfolioSnapshotIT` (counts, no duplicates, snapshot = portfolio, repeated concurrent price changes and orders with no deadlock, a deterministic lock-order test, history window and truncation) and `QueryPlanIT`. Phase 3 completed the suite against ten required scenarios:
  - [`ConcurrentOrdersIT`](src/test/java/com/foliotrack/integration/ConcurrentOrdersIT.java): 20 parallel BUYs fill exactly as many as the cash pays for, and 20 parallel SELLs never sell more than is held.
  - [`OrderRollbackIT`](src/test/java/com/foliotrack/integration/OrderRollbackIT.java): a real database failure on the `transactions` or `portfolio_snapshots` insert, for every order path, leaves every row of the user byte-identical, and the retry with the same key executes once.
  - [`FinancialAccuracyIT`](src/test/java/com/foliotrack/integration/FinancialAccuracyIT.java): 3 seeds × 80 random trades and price moves, checked to the cent against an independent BigDecimal oracle.
  - `CrossUserIsolationIT`: user ids smuggled in query strings, bodies and old paths are ignored; another user's activity never changes your data; revoked tokens can't trade.
  - [`ReadOnlyRoleIT`](src/test/java/com/foliotrack/integration/ReadOnlyRoleIT.java): live read-only sessions, the 5 s timeout really cancelling, no catalog secrets, server files or other sessions' SQL, and an exact privilege inventory.
  - [`AskSessionIsolationIT`](src/test/java/com/foliotrack/integration/AskSessionIsolationIT.java): with the read-only pool shrunk to one connection, users alternate on the same PostgreSQL session, including after errors and timeouts, without ever seeing each other's rows; between requests the session has no user and every view is empty.
  - `PortfolioConsistencyIT`: now also runs price changes during the concurrent orders.

  Key tests were mutation-checked:
  - Removing the user-row lock lets 20 of 20 SELLs fill against 10 shares.
  - Moving the snapshot after commit leaves cash debited behind a 5xx.
  - Rounding the released basis down is off by one cent at the first affected sale.
  - Leaving `app.user_id` set across requests is caught. `SET LOCAL` and the always-rollback each prevent that leak on their own, so the test fails only when both are removed.

Each test class deletes the users it created; none relies on the seeded users.
- **Rate limiter tests** ([`RateLimiterTest`](src/test/java/com/foliotrack/security/RateLimiterTest.java), [`AuthRateLimiterTest`](src/test/java/com/foliotrack/security/AuthRateLimiterTest.java)) drive a movable clock, so window resets and `Retry-After` values are exact without sleeping.
- **`SqlValidator` tests** (270) cover the deny-by-default AST walk. The positive cases accept every allowlisted function, cast type and clause, plus every few-shot example in `ask-sql-v2.txt` and `ask-sql-v3.txt`. The negative cases cover stacked statements, comments, quoting tricks, non-ASCII characters, other dialects' syntax, set-returning and admin functions, base tables and catalogs, CTEs, LATERAL, UNION, window functions, FILTER, FOR UPDATE, INTO, and size and nesting limits. One test feeds in constructs that are not on the allowlist, so that a JSqlParser upgrade that adds new node types is caught.
- **Ask hardening tests (Phase U4):**
  - `AskServiceTest`: hostile generated SQL is never executed; the row and byte caps set the `truncated` flag; the rate limit is checked first.
  - `AskLoggingTest`: no question, SQL, row value, prompt or API key appears in any log line.
  - `GeminiLlmClientTest`: runs against a real local HTTP server, covering real timeouts, 503 vs 502, and a single retry.
  - [`AskDatabaseGuardIT`](src/test/java/com/foliotrack/integration/AskDatabaseGuardIT.java): sends hostile SQL straight to the executor as the read-only role, with the validator bypassed. It also pins the measured fact that pgjdbc runs both halves of `a; b`.
  - [`AskEndToEndIT`](src/test/java/com/foliotrack/integration/AskEndToEndIT.java): the whole `/api/me/ask` flow, including the 429 response.

  These tests were mutation-checked; each mutation broke at least one test:
  - removing the function allowlist: 29 tests failed;
  - turning the expression `default -> reject` into accept: 9 failed;
  - the same change for FROM items: 9 failed;
  - removing the payload cap: 2 failed;
  - logging the question: all 4 logging tests failed.
- **Manual checks** run against a local dev stack, not in CI, and both pass. They need bash (Git Bash on Windows) and the running `docker compose` stack. Both change the dev data, so don't run them anywhere else.
  ```bash
  scripts/concurrency-check.sh KO   # [SYMBOL]; registers a throwaway user for the run
  scripts/rollback-check.sh KO      # always drops its trigger on exit, even on failure
  ```

## CI/CD

[`.github/workflows/ci.yml`](.github/workflows/ci.yml) runs on every push and pull request to `main`. It builds and tests; it never pushes an image and deploys nothing.

| Job | Steps |
|---|---|
| `backend` | Temurin 25 → **`./mvnw verify`** (unit tests, then integration tests on PostgreSQL 16 via Testcontainers, merged and unit-only JaCoCo) → upload the reports, and the classes plus the merged `jacoco.xml` for Sonar |
| `frontend` | Node from `frontend/.nvmrc` → `npm ci --ignore-scripts` → **`npm test`** → `npm run build` → **`npm audit --audit-level=high`** (high and critical fail the job). The full repository is checked out, because the money allowlist contract test reads the backend DTOs; if they were missing that test would fail, not skip |
| `sonar` (needs `backend`) | **SonarCloud scan** of the backend job's classes and merged coverage, with `sonar.qualitygate.wait=true` (a failed gate fails the run) |
| `smoke` (needs `backend`, `frontend`) | `docker compose build` (the build check for **both images**, no push) → `docker compose up --wait` (every healthcheck) → **Newman** runs the Postman collection through nginx → upload the results → always `down -v` |

**Hardening:**
- **Pinned actions.** Every action is pinned to a full commit SHA, with its release in a comment. Each SHA was checked against the GitHub API, `git ls-remote` and the release.
- **Least privilege.** The workflow grants no permissions by default; each job gets `contents: read` only.
- **No leftover credentials.** Checkouts don't persist the Git token (`persist-credentials: false`).
- **Superseded runs are cancelled.** A new push to a PR cancels that PR's older run; runs on `main` always finish.
- **Dependabot** ([`.github/dependabot.yml`](.github/dependabot.yml)) proposes weekly, grouped updates for Maven, npm, GitHub Actions and the Docker base images. Spring Boot, Java, Node and PostgreSQL majors are excluded, because the spec fixes them.

**Who gets the Sonar token.** `SONAR_TOKEN` exists only in the `sonar` job, and that job runs only for pushes to `main` and PRs from this repository's own branches. For PRs from forks and for Dependabot PRs it is skipped, not failed; GitHub wouldn't hand them the secret anyway. The separate job keeps the token out of the JVM that runs the tests. It does **not** isolate the token from a PR's code: the job still runs Maven from the checked-out `pom.xml`, which is why forks never reach it.

**Jenkins mapping.** [`Jenkinsfile`](Jenkinsfile) is a **reference only and has never been run**. It shows the same pipeline as Jenkins stages:

| Jenkins stage | GitHub Actions equivalent |
|---|---|
| Checkout | `actions/checkout` in each job |
| Backend build and tests (`./mvnw -B verify`, JUnit and JaCoCo archived; the agent needs Docker for the `*IT` tests) | `backend` job |
| Frontend tests and build (`npm ci`, `npm test`, `npm run build`, `npm audit --audit-level=high`) | `frontend` job |
| SonarCloud analysis | `sonar` job |
| Quality gate (`waitForQualityGate`) | `-Dsonar.qualitygate.wait=true` |
| Docker build (`docker compose build`, no push) | `smoke` job, "Build images" step |
| *(not in the Jenkinsfile)* | the Newman smoke test |

## API

Interactive docs: **http://localhost:8080/swagger-ui.html** (log in, click **Authorize**, paste the `accessToken`). Every error uses one JSON shape: `timestamp, status, error, message, path, fieldErrors`. Every endpoint except register and login needs `Authorization: Bearer <token>`; without a valid one it returns 401.

| Method | Path | Access | Purpose | Success | Errors |
|---|---|---|---|---|---|
| `POST` | `/api/auth/register` | public | Create a USER `{name, email, password}` with 100000.00 cash → `{accessToken, tokenType, expiresAt, user}` | 201 | 400, 409, 429 |
| `POST` | `/api/auth/login` | public | `{email, password}` → same as register | 200 | 400, 401, 429 |
| `POST` | `/api/auth/logout` | user | Revoke all of the caller's tokens | 204 | 401 |
| `GET` | `/api/me/portfolio` | user | Cash, holdings, P&L, totals | 200 | 401, 404 |
| `GET` | `/api/me/portfolio/history?from=&to=&limit=` | user | Snapshots oldest → newest (default last 30 days, limit 500, max 2000) → `{from, to, truncated, points}` | 200 | 400, 401 |
| `POST` | `/api/me/orders` | user | Market order `{symbol, side, quantity}`, header `Idempotency-Key` required; a SELL returns `realizedPnl` | 201 (`FILLED` or `REJECTED`; a replay returns the original) | 400, 401, 404, 422 (key reused with a different order) |
| `GET` | `/api/me/orders?page=&size=` | user | Order history, newest first | 200 | 400, 401 |
| `GET` | `/api/me/transactions?page=&size=` | user | Transaction history, newest first | 200 | 400, 401 |
| `GET` | `/api/instruments` | user | Instruments and current prices | 200 | 401 |
| `PUT` | `/api/instruments/{symbol}/price` | ADMIN | Set price `{price}` (simulate market) | 200 | 400, 401, 403, 404 |
| `POST` | `/api/me/ask` | user | Ask a question `{question}` → `{question, sql, rowCount, truncated, answer}` | 200 | 400, 401, 422 (unsafe SQL, query failed, or result too large), 429 (ask budget, with `Retry-After`), 502 (unusable LLM answer), 503 (LLM unavailable) |
| `GET` | `/actuator/health` | public | Liveness (`{"status":"UP"}`) | 200 | — |

Paging: `page` defaults to 0, `size` defaults to 20 (1–100).

## Frontend

A React 19 single-page app in [`frontend/`](frontend/), built with Vite, Tailwind CSS 4, React Router and Recharts, and tested with Vitest and React Testing Library. It has no state library and no UI kit: one React context holds the session, and each page fetches its own data. A banner on every page says **"Simulated paper trading. No real money."**

| Route | Page |
|---|---|
| `/login`, `/register` | Log in or create an account (public) |
| `/` | Dashboard: cash, total value, unrealized and realized P&L, holdings with server totals, and the performance chart |
| `/trade` | Market order form and current prices |
| `/orders`, `/transactions` | Paginated history, 20 per page |
| `/instruments` | Instruments and prices. ADMINs also see a price editor on each row |
| `/ask` | Ask your portfolio |

**Money stays exact.** The API sends money as JSON numbers, which `JSON.parse` would turn into binary floats. Some fields can't survive that, for example an 18-digit snapshot value (`NUMERIC(18,2)`). So [`parseApiJson`](frontend/src/money/parseJson.js) reads every response as text and, before parsing, quotes the values of an explicit allowlist of money fields. Those fields arrive as their exact decimal strings in every browser.
- **One path for every browser.** There is no feature detection.
- **The allowlist is checked against the backend.** A contract test reads every `BigDecimal` field of the backend DTOs and fails if one is missing from the allowlist.
- **Formatting is pure string work.** [`format.js`](frontend/src/money/format.js) uses fixed decimals: 2, or 4 for the average cost. It never rounds or does arithmetic.
- **Totals come from the server.**
- **The admin price is sent as validated decimal text,** never as a computed float.
- **The one `Number()` conversion is for the chart's pixel positions.** The chart's tooltips and its table show the exact strings.
- **A source-guard test enforces these rules.** It fails the build on `parseFloat`, `toFixed`, `Math.round` or stray `Number(` calls, and on any raw-HTML sink or web storage.

**Session.**
- **The JWT lives in memory only,** never in `localStorage` or a cookie. A page reload therefore logs you out: that is the tradeoff. A script injected later can't read a stored token, though one running during the session could still act. The app has no raw-HTML rendering at all, which keeps that risk small.
- **Any 401 ends the session** and returns you to the login page.
- **Logout** calls `POST /api/auth/logout`, which revokes every token of the account, and then clears memory. If that call fails, memory is still cleared, and the page says the session could not be revoked on the server and stays valid until it expires.

**Orders.**
- **Each new order gets a fresh `Idempotency-Key`.**
- **A retry reuses the key.** If the outcome is unknown (a network error or a 5xx), retrying the same order sends the same key, so the server replays the order instead of trading twice.
- **A definite answer discards the key.** That is a 200 or 201, or a 4xx. So does editing any field.
- **A REJECTED order is an outcome, not an error.** It is shown as such, with its reason.

**Chart.** The chart comes only from `GET /api/me/portfolio/history`.
- **The header shows the window the server used.** It never implies all-time history.
- **It doesn't draw a line it doesn't have.** With 0 snapshots it shows an explanation; with 1 it shows the single value.
- **With 2 or more it draws a step line on a real time axis.** The value is constant between snapshots, so nothing is interpolated.
- **A truncated response is flagged.**
- **A table of every snapshot** serves as the text alternative.

**Ask.**
- **Answers and SQL are rendered as plain text.**
- **Error states:** a 429 shows a countdown from `Retry-After`. A 503 (assistant unavailable) and a 502 (unusable answer) get different messages, and truncated results are flagged.

**Admin price control.** Hiding the editor from non-admins is a convenience only. The server enforces the ADMIN role and returns 403 to anyone else.

**Configuration.** Nothing is hardcoded to a host, and the frontend holds no secrets.
- **Development:** the browser talks only to `:5173`, and Vite proxies `/api` to `VITE_DEV_API_TARGET` (default `http://localhost:8080`).
- **Production, same origin:** the frontend image (nginx) serves the built app and proxies `/api` to the API on the same origin, with no further config (see [DEPLOYMENT.md](DEPLOYMENT.md)).
- **Production, separate origin:** build with `VITE_API_BASE_URL=https://api.example` and set `CORS_ALLOWED_ORIGIN` on the backend to the frontend's origin.

**Tests:** `npm test`, 156 tests. They cover:
- the money parser, formatter and allowlist contract;
- the API client;
- the session: 401, logout and logout failure;
- the order key lifecycle;
- the chart states;
- admin visibility;
- the ask error states;
- the source guard.

They use a stubbed `fetch`, so no backend is needed.

## Run locally

Prerequisites: Docker. Node 22.22.2 or later only for frontend development (jsdom and React Router declare that minimum; older 22.x installs with an engine warning), Java 25 only to build or test outside Docker.

```bash
cp .env.example .env              # set all the passwords and JWT_SECRET (openssl rand -base64 48); LLM_API_KEY is optional
docker compose up -d --build --wait
# http://localhost:8080: the web app, the API under /api, Swagger UI (Flyway seeds 3 users, 10 instruments)
```

Only nginx is published. The API and the database aren't reachable from the host. [DEPLOYMENT.md](DEPLOYMENT.md) covers the environment variables, the database roles, backups, TLS and the single-instance limits.

Frontend development with hot reload (against the stack above, or against the API run from source):

```bash
cd frontend
npm ci                            # .npmrc already disables install scripts
npm run dev                       # http://localhost:5173, proxies /api to :8080
npm test                          # Vitest + Testing Library, no backend needed
```

Other commands:
- Run tests: `./mvnw verify`.
- Run the API from source: `docker compose -f docker-compose.yml -f docker-compose.dev.yml up -d db` (publishes PostgreSQL on 127.0.0.1), then `./mvnw spring-boot:run`.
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

- **`SET` is not blocked by the database.** Any role may run `SET app.user_id = …` or `SET statement_timeout = 0`, and the JDBC driver would run one stacked after another statement (measured: see *GenAI defense in depth*). Those statements are stopped only by the application:
  - the validator rejects `;` and anything that isn't a `SELECT`;
  - the executor refuses any `;`;
  - a lone `SET` returns no rows and is undone by the always-rolled-back transaction, which `AskDatabaseGuardIT` checks.

  `set_config()`, by contrast, *is* revoked at the database level. So user isolation for the ask feature depends on the database (role and views) **and** on these two application checks, not on the database alone. Likewise, the 5 s `statement_timeout` can only be lifted by a stacked `SET`, which both checks refuse, and the client-side JDBC timeout would still cancel the query.
- **The migration role has `CREATEROLE`.** Migration V3 creates and alters the read-only role, and V3 can't be changed. On PG16 that attribute only reaches roles the migration role holds `ADMIN OPTION` on (just `foliotrack_readonly`), but it can still create new, privilege-less roles. The app never uses this login.
- **`DB_READONLY_USER` must be `foliotrack_readonly`.** V3 hard-codes the name; the bootstrap script refuses anything else.
- **A fresh database logs a V3 warning.** Flyway prints `no privileges could be revoked for "set_config"` while applying V3 as the migration role. It is expected and harmless: the bootstrap already did that REVOKE as the superuser.
- **The frontend is outside Sonar's scope.** The scan covers `src/main` only, so all coverage numbers are backend-only. CI runs the frontend tests and audit, but it doesn't measure their coverage.
- **Known dependency vulnerabilities.** A local Trivy scan found 2 critical CVEs in `spring-webmvc` 6.2.19, which is fixed only in Spring Framework 7 (Spring Boot 4; the spec fixes 3.5.x). The OS packages of both images and the other jar dependencies have no critical or high findings: Tomcat, Jackson and pgjdbc are overridden to patched releases in `pom.xml`. The details are in [DEPLOYMENT.md](DEPLOYMENT.md).
- **The stack is single-instance, and TLS terminates outside it.** See [DEPLOYMENT.md](DEPLOYMENT.md). No deployment has been performed.
- **The frontend bundle is one 711 kB chunk (210 kB gzipped), mostly Recharts,** so Vite prints a chunk-size warning. Splitting the chart into a lazy-loaded chunk would remove it; at this scale it isn't worth the extra code.
- **The frontend has been checked in Chrome and Edge only.** Firefox and Safari weren't tested. The money parsing doesn't depend on browser-specific JSON features, so they should behave the same.
- **The README screenshots show the old dashboard.** They predate the Phase U5 redesign.
- **The Jenkinsfile is reference-only.** It has never been run. CI is GitHub Actions.
- **No refresh tokens.** A session lasts at most 30 minutes, then the user logs in again. The dashboard keeps the token in memory, so a page reload logs you out.
- **Logout is all-or-nothing.** It revokes every token of the account (all devices); logging out a single device would need a per-token denylist.
- **Rate limits are per instance and reset on restart.** This applies to the login/register limits and to the per-user ask budget. Several instances would each count separately (a shared store would be needed). Behind a reverse proxy, every client would share the proxy's IP for the auth limits until the proxy is configured as trusted.
- **Registration reveals whether an email is taken** (409). Login does not. Hiding it would need email verification, which is out of scope.
- **The ask feature sends portfolio data to an external LLM.** See [Privacy and the LLM](#privacy-and-the-llm).
- **Idempotency keys never expire.** They live on the order row forever; a real system would allow reuse after a retention period.
- **Snapshots are written inline.** A price change writes one row per holder in its own transaction: fine for this scale, a bottleneck with very many holders per instrument. Users that existed before U2 have no snapshots until their next event (no backfill by design).
- **The cost-basis method is average cost.** No FIFO/LIFO lots, so realized P&L is not tax-lot accurate.
- **Newman's transitive dependencies aren't lockfile-pinned.** `newman@6.2.3` is pinned, but its dependency tree is resolved at install time.

## Privacy and the LLM

These are limitations of the ask feature, not guarantees.

- **What is sent to the LLM provider (Google Gemini):**
  - the question as typed;
  - the generated SQL;
  - the result rows of that query, as JSON, in the second (summary) call.

  The rows can include holdings, orders, transactions, cash and the account's name, depending on the question. At most 100 rows and 32 KB are sent per ask.
- **What is never sent:** passwords or password hashes, email addresses, tokens, and other users' data. The views expose no email or password column, and the validator only allows the views' own columns.
- **What the provider does with it:** the provider's terms decide whether prompts are stored or used to improve its models. Free tiers have generally allowed this. Check the provider's current terms before using real data. Once data is sent, this app can't guarantee it is deleted at the provider.
- **Indirect prompt injection:** values from the result rows go into the summary call and could contain text written as instructions. Examples are the account name, instrument names, and rejection reasons.
  - The risk is low: the data is the user's own (no other user's text can reach their prompt), and instrument names are set by the admin.
  - The summary step has no tools and can't run anything; at worst it writes a misleading sentence. Its prompt says to treat rows as data, not instructions.
- **Recommended mitigations:**
  - use demo data only on a free tier;
  - for real data, use a paid tier or an agreement with no training on, or retention of, your data;
  - keep the result cap small;
  - leave `LLM_API_KEY` unset to turn the feature off (the endpoint then returns `503`).

## More

- [User stories](docs/USER_STORIES.md) with acceptance criteria and story points
- [Project specification](SPEC.md)
