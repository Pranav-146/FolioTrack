# Design decisions

The reasoning behind FolioTrack's main choices, with the alternatives considered. The [README](../README.md#design-decisions) has the one-paragraph versions. Evidence marked *recorded in Phase …, not re-run* comes from that phase's pull request and was not repeated for this document; everything else was checked in Phase U7.

## Stateless JWT with Spring's resource server

`/api/auth/login` checks the BCrypt hash and returns an HS256 token (30 min) carrying only the user id (`sub`), `role` and `token_version`. On every request Spring Security's OAuth2 resource-server filter verifies the signature, expiry, issuer and audience (`aud`), and requires `exp`. The algorithm is pinned, so `alg: none` is rejected. `JWT_SECRET` has no default: the app refuses to start without one of at least 32 bytes. Then `@CurrentUserId` hands the id to the controller ([`SecurityConfig`](../src/main/java/com/foliotrack/config/SecurityConfig.java)).

## Logout through a token version, not a denylist

Each user row has a `token_version`, copied into every token. After signature checks, [`TokenStateAuthenticationConverter`](../src/main/java/com/foliotrack/security/TokenStateAuthenticationConverter.java) loads the user's `token_version` and `role` by primary key and rejects the token (401) if the account is gone, the version differs or the role claim disagrees. `POST /api/auth/logout` increments the version in one `UPDATE`, so every token the user holds dies at once. The alternative, a denylist table of revoked token ids (`jti`), can log out one device while others stay signed in, but it grows with every logout, needs a cleanup job for expired entries, and still costs a lookup per request. The version is a single integer that never needs cleaning, at the cost of "log out everywhere" semantics. Either way the check is one indexed lookup per request: that is the price of revocation with stateless tokens.

## Roles come from the database

The same lookup supplies the authorities, so a forged `"role": "ADMIN"` claim gains nothing even if the signing key leaked, and a demoted admin loses access on the next request instead of when the token expires. A claim that disagrees with the database is rejected outright rather than silently corrected, so a stale or forged token fails loudly. Registration ignores any `role` in the body, and the only `ADMIN` comes from the environment.

## Rate limiting on login and register, in memory

Login allows 20 attempts per minute per client IP (password spraying) and 5 per minute per normalized email (a botnet guessing one account); registration allows 10 per minute per IP. Over the limit: 429 with `Retry-After` and the standard error JSON, before any password is hashed ([`AuthRateLimiter`](../src/main/java/com/foliotrack/security/AuthRateLimiter.java)). Fixed windows in a `ConcurrentHashMap`: simple and exact, at the cost of a possible 2x burst across a window boundary. The counters live in one JVM, so this is **single-instance only**; several instances would need a shared store, which is out of scope. In the compose stack the client IP comes from `X-Forwarded-For`: nginx overwrites it with the address that connected to it, and the app trusts it only from private-network proxies (`SERVER_FORWARD_HEADERS_STRATEGY=native`), so a client cannot forge it. See [DEPLOYMENT.md](../DEPLOYMENT.md#reverse-proxy-and-tls).

## CSRF is off because nothing is automatic

CSRF abuses credentials a browser attaches by itself (cookies, HTTP auth). This API keeps no session and sets no cookie (a test asserts no `Set-Cookie` on login, authenticated calls, 401 and 403); the token travels only in the `Authorization` header, which another site's page can't add. If auth ever moves to a cookie, CSRF protection must come back.

## Identity comes only from the token

Endpoints moved from `/api/users/{id}/…` to `/api/me/…`, so no client-supplied id can select another user. Access rules are URL-based in one place: auth, Swagger and health are public, the price update needs `ADMIN`, and everything else needs a login. 401/403 come back in the same ApiError JSON as every other error. Login returns one message for every failure and hashes even for unknown emails, so neither the text nor the timing reveals which accounts exist. Seeded demo users have no password and can't log in. The only `ADMIN` is bootstrapped from `ADMIN_EMAIL`/`ADMIN_PASSWORD`, and an existing account is never promoted.

## Three database logins, least privilege

The app no longer runs as the Postgres superuser:

| Login | Used by | Can |
|---|---|---|
| `POSTGRES_USER` (superuser) | the role bootstrap script and operators only | everything |
| `DB_MIGRATION_USER` | Flyway (`spring.flyway.user`) | owns the schema; DDL; `CREATEROLE` (needed by V3, see below) |
| `DB_APP_USER` | the application (`spring.datasource.username`) | `SELECT/INSERT/UPDATE/DELETE` on tables, `USAGE` on sequences; no DDL, owns nothing, no access to `flyway_schema_history` |
| `foliotrack_readonly` | the ask feature | `SELECT` on the four `v_my_*` views only (unchanged) |

A superuser step, [`docker/initdb/10-foliotrack-roles.sh`](../docker/initdb/10-foliotrack-roles.sh), creates the logins, moves ownership of existing objects to the migration role, grants the runtime privileges (plus `ALTER DEFAULT PRIVILEGES`, so tables from future migrations are usable by the app with no extra grant), and does the one REVOKE that only a superuser can. It is idempotent and never touches data or Flyway history. On a fresh volume the postgres image runs it automatically; on an existing volume you run it once (see [Upgrading an existing database](../DEPLOYMENT.md#upgrading-an-existing-database)). A Flyway `afterMigrate` callback keeps the runtime role off the history table, and [`DatabaseRoleGuard`](../src/main/java/com/foliotrack/config/DatabaseRoleGuard.java) stops the app from starting if its login is a superuser, has `CREATEROLE`/`CREATEDB`, can create in `public` or owns tables, so a config slip can't quietly hand the app DDL.

*Why this shape: an experiment, not a guess.* [`PostgresPrivilegeExperimentIT`](../src/test/java/com/foliotrack/integration/PostgresPrivilegeExperimentIT.java) runs the real V1–V3 on PostgreSQL 16 as weaker logins. Findings: a login with only `CREATEROLE` (with or without `CREATEDB`) can run all of V3, **except** `REVOKE EXECUTE ON FUNCTION pg_catalog.set_config FROM PUBLIC`, which doesn't fail: Postgres prints `WARNING: no privileges could be revoked for "set_config"` and moves on, so Flyway would record V3 as applied while every role could still call `set_config` (the function the ask feature's isolation depends on). Without `CREATEROLE`, or without `ADMIN OPTION` on the pre-created read-only role, V3 fails with `permission denied to alter role`. The REVOKE is per database. And Flyway itself calls `set_config('search_path', …)` when it connects, so the migration role must keep `EXECUTE` on it. Hence: a superuser does the REVOKE (and gives `set_config` back to the migration role only), and the migration role gets `CREATEROLE` plus `ADMIN OPTION` (without `INHERIT`/`SET`) on the read-only role. On PG16 `CREATEROLE` only lets it manage roles it holds `ADMIN OPTION` on. Alternatives considered: running Flyway as the superuser (simplest, but every migration then runs with unlimited power); a new migration to redo V3's REVOKE (impossible: it would run as the same non-superuser and hit the same silent no-op); editing V3 (forbidden: applied migrations are immutable).

## Pessimistic locking for concurrent orders

Every order locks the user row with `PESSIMISTIC_WRITE` (`SELECT … FOR UPDATE`, see [`UserRepository`](../src/main/java/com/foliotrack/repository/UserRepository.java)). Orders for the same user therefore run one at a time, and the cash and holdings checks can't go stale. It was chosen over optimistic `@Version` locking because many clicks on one account are exactly the case where optimistic locking fails and needs a retry loop. Orders for different users don't block each other. *Proof:* [`scripts/concurrency-check.sh`](../scripts/concurrency-check.sh) fires 20 parallel BUYs that only 14 can afford. Re-run in Phase U7 against the compose stack: 14 filled, 6 rejected, final cash exactly start − 14 × cost, no overspend; and 10 parallel copies of one order with one key made one order.

## One `@Transactional` method per order, with rollback

Debiting cash, upserting the holding, saving the order (with its idempotency key) and its transaction, and the snapshot all happen in one transaction, so if any step fails nothing is saved. *Proof:* [`scripts/rollback-check.sh`](../scripts/rollback-check.sh) installs a temporary trigger that makes the `transactions` insert fail. Re-run in Phase U7: the API returned 500, the user's cash, holding and order count were unchanged, and retrying with the same key after the trigger was gone filled the order once.

## BigDecimal end to end

Money is `NUMERIC(15,2)` / `NUMERIC(12,2)` in Postgres and `BigDecimal` in Java, and never a `double`. Every rounding is an explicit `HALF_UP` at a stated scale (cents for money, 4 dp for the derived average cost). The frontend does **no money math** and never turns money into a JavaScript number, because JavaScript numbers are binary floats. It keeps every money value as its exact decimal text and only formats it (see [Frontend](frontend.md)).

## Idempotent orders: the key is checked under the user lock

`POST /api/me/orders` requires an `Idempotency-Key` header (1–64 of `A-Z a-z 0-9 . _ : -`; missing or malformed → 400). V6 stores it on the order with a `request_hash` (SHA-256 of the normalized `SYMBOL|SIDE|quantity`) under `UNIQUE (user_id, idempotency_key)`. [`OrderService`](../src/main/java/com/foliotrack/service/OrderService.java) runs, in one transaction:

1. lock the instrument (`FOR SHARE`), then the user row (`FOR UPDATE`);
2. look up `(user, key)`. If it was seen with the same hash, return that order unchanged (same status, same body, `REJECTED` included). With a different hash, return **422** with the standard error JSON;
3. only then validate funds and move money; the order row, carrying the key, commits with it.

Because the lookup happens *after* the lock, a concurrent duplicate waits for the first request to commit and then finds its order: ten simultaneous requests with one key produce one order and ten identical responses. Because the key is written in the same transaction as the money, a request that fails mid-way leaves no key, and the retry executes normally. *Mutation check (recorded in Phase U2, PR #11, not re-run):* moving the lookup above the lock makes `OrderIdempotencyIT` fail (losers hit the unique constraint and get 409) in 3 of 3 runs. Alternatives: a separate idempotency table with a "pending" state (needed when the work spans services; here one transaction covers it), or keys in Redis (new infrastructure, and not atomic with the order). 422 rather than 409 follows the IETF `Idempotency-Key` draft: the request is well-formed but reuses a key for different content. Order `createdAt` is truncated to microseconds in Java, so the replayed body is byte-identical to the first response even though Postgres stores microseconds. Keys don't expire; that is fine for a demo but would need a retention job at scale.

## Exact cost basis, derived average cost, realized P&L

Before U2 a holding stored only `avg_cost` at 2 dp, so 3 shares bought for 10.00 had a "cost basis" of 3 × 3.33 = 9.99. Now `holdings.cost_basis` (`NUMERIC(15,2)`) is the money actually paid and the source of truth ([`Holding`](../src/main/java/com/foliotrack/domain/Holding.java)):

| Event | Rule |
|---|---|
| BUY | `basis += price × qty` (exact) |
| Partial SELL | `released = basis × sold / held`, HALF_UP to cents; `basis −= released` |
| Full SELL | `released = basis` (a closed position leaves no residue) |
| Realized P&L | `price × sold − released`, stored on the FILLED SELL (`orders.realized_pnl`; NULL for BUYs and rejections, enforced by a CHECK) |

`avg_cost` stays for display but is derived: `NUMERIC(16,4)` = `cost_basis / quantity` HALF_UP to 4 dp, assigned in exactly one private method, and enforced by a database CHECK (`avg_cost = half_up_div(cost_basis, quantity, 4)`), so the two can never disagree. Every cent is conserved: `released + remaining = original basis` on every sale, so `cash + Σ cost_basis − Σ realized_pnl` always equals the starting cash. [`CostBasisPropertyTest`](../src/test/java/com/foliotrack/domain/CostBasisPropertyTest.java) checks this on 2,000 random sequences (fixed seed), and [`PortfolioConsistencyIT`](../src/test/java/com/foliotrack/integration/PortfolioConsistencyIT.java) checks it on live concurrent reads. The basis also stays ≥ 0.01 per share, because a proportional release never takes more than the sold shares' share of it, so `CHECK (cost_basis > 0)` can't reject a legitimate order. Alternatives: FIFO/LIFO lots (more precise for tax, but a lots table and more rules than this spec needs), or average cost only (the old behaviour, loses cents).

## History reconstruction, not estimation

Migration V7 computes `cost_basis` and `realized_pnl` for existing data by replaying every FILLED order per (user, instrument) in `(created_at, id)` order with the same rules, never from the rounded `avg_cost × quantity`. It does the HALF_UP division in exact integer arithmetic (`half_up_div`), because PostgreSQL's numeric division rounds to an internal scale first. Then it **verifies** the result: replayed quantity must equal `holdings.quantity`, no sale may exceed the shares held at that point, and every FILLED order must have exactly one transaction of the right type and amount, with none for REJECTED ones. Any mismatch raises an exception naming the user, instrument and order, and the whole migration rolls back. [`CostBasisMigrationIT`](../src/test/java/com/foliotrack/integration/CostBasisMigrationIT.java) builds a V5 database with realistic history (partial sales, re-buys after a full sale, same-timestamp orders, 33.33 prices), migrates it, and compares every value with an independent BigDecimal oracle. It also checks that corrupted data stops the migration. *Mutation check (recorded in Phase U2, PR #11, not re-run):* using truncation instead of HALF_UP in V7 fails the oracle test (`3.33` vs `3.34`).

## Consistent portfolio reads: REPEATABLE READ

`GET /api/me/portfolio` runs several queries (user, holdings, realized total). Under the default READ COMMITTED each statement sees the latest commit, so an order committing between two of them could produce a response with the new cash but the old holdings. The read now runs in one `@Transactional(readOnly = true, isolation = REPEATABLE_READ)`, so every statement sees the same snapshot. It takes no locks and never blocks writers (MVCC), and a read-only transaction can't hit a serialization failure. The alternative, locking the user row for reads, would queue every page view behind orders. *Mutation check (recorded in Phase U2, PR #11, not re-run):* removing the isolation level makes `PortfolioConsistencyIT` (4 writers × 40 orders against 4 reader loops) find mixed reads in 3 of 3 runs.

## Portfolio snapshots, and why there is no backfill

[`portfolio_snapshots`](../src/main/resources/db/migration/V8__portfolio_snapshots.sql) gets one row (cash, market value, cost basis, realized P&L, total value) in the same transaction as each event that changes a user's value: registration, every FILLED order (not REJECTED ones, not replays), and every price change, once per user holding that instrument. A single set-based `INSERT … SELECT` computes the values in SQL ([`PortfolioSnapshotRepository`](../src/main/java/com/foliotrack/repository/PortfolioSnapshotRepository.java)) and skips any user whose values equal their latest snapshot; an unchanged price writes nothing at all. There is no backfill: past prices were never stored, so any earlier point would be invented, and the chart starts at the user's first event after this release. `GET /api/me/portfolio/history` returns the most recent `limit` points of the window (default the last 30 days, 500 points, max 2000) oldest first, with `truncated: true` when the window held more. *Cost:* one extra insert per filled order; a price change costs O(holders): it locks and snapshots every holder, served by the new `holdings(instrument_id)` index. With thousands of holders per instrument that write would be the bottleneck, and snapshots would move to a periodic job or a queue (out of scope).

## Lock order: why price changes and orders can't deadlock

Every transaction that locks more than one row takes them in one global order: **the instrument first, then users in ascending id.**

| Operation | Locks, in order |
|---|---|
| Order | instrument `FOR SHARE` → its user `FOR UPDATE` |
| Price change | instrument `FOR NO KEY UPDATE` → every holder `FOR UPDATE ORDER BY id` → update the price → insert snapshots |
| Registration, logout, reads | at most one row each, or none |

A deadlock needs a cycle: A holds X and waits for Y while B holds Y and waits for X. Here no transaction ever waits for an instrument while holding a user (instruments always come first), and users are always taken in ascending id order, so no cycle can form. Each lock has a reason:

- The order's `FOR SHARE` on the instrument lets orders on one instrument run in parallel, but makes a price change wait for in-flight orders and vice versa. Without it, an order could create a new holding just after the price change chose its holders, and that user would get no snapshot at the new price.
- `FOR NO KEY UPDATE` instead of `FOR UPDATE` doesn't conflict with the foreign-key `KEY SHARE` locks that inserting orders and holdings take.

[`PortfolioSnapshotIT`](../src/test/java/com/foliotrack/integration/PortfolioSnapshotIT.java) runs concurrent price changes and orders on shared users and instruments 5 times (no deadlock, no lost snapshot, the latest snapshot equals the portfolio). It also has a deterministic test that holds an order open with an advisory lock and proves the price change waits for it. *Mutation check (recorded in Phase U2, PR #11, not re-run):* dropping the instrument `FOR SHARE` fails that test. The random test alone did not catch it, which is why the deterministic test exists.

## Query plans

[`QueryPlanIT`](../src/test/java/com/foliotrack/integration/QueryPlanIT.java) seeds 50,000 orders, 50,000 snapshots and 2,005 holdings, runs `VACUUM ANALYZE` and `EXPLAIN (ANALYZE, BUFFERS)` on every hot query, fails if one stops using its index, and writes the plans to `target/query-plans/phase2-explain.txt`. Summary from the Phase U7 run of `./mvnw verify` (PostgreSQL 16 in Testcontainers on Docker Desktop; timings vary between runs):

| Query | Plan | Execution time |
|---|---|---|
| Order history page | Index Scan `idx_orders_user_created` + Incremental Sort (tie-break on id within one timestamp only) | 0.252 ms |
| Snapshot history window (`LIMIT 501` of ~18k rows) | Index Scan `idx_portfolio_snapshots_user_taken`, no sort | 0.202 ms |
| Latest snapshot (dedup check) | Index Scan `idx_portfolio_snapshots_user_taken`, `LIMIT 1` | 0.085 ms |
| Total realized P&L | Index Only Scan `idx_orders_user_realized_pnl` (partial, `INCLUDE realized_pnl`), 55 heap fetches | 1.316 ms (7,143 rows) |
| Idempotency lookup | Index Scan `orders_user_idempotency_key_unique` | 0.160 ms |
| Price change: lock holders | Bitmap Index Scan `idx_holdings_instrument` → Bitmap Heap Scan | 0.357 ms |
| V7 replay (one-off) | Seq Scan + HashAggregate for the position list; per position, Bitmap Scan on the `user_id`-leading unique index + Sort | 10.5 ms + 6.2 ms per position |

V1's order-history index was kept (the incremental sort touches only the 20-odd rows on the page). The replay runs once at migration time, so it gets no index of its own.

## A rejected order returns `201`

A BUY you can't afford still creates and stores an order resource, with `status: REJECTED` and a reason. That is a business outcome, not a client error. `4xx` is reserved for bad input (`400`) and unknown users or symbols (`404`).

## GenAI defense in depth

The LLM writes SQL, so every layer assumes the one before it can fail. Each layer below is tested with the layers before it bypassed.
1. **Prompt:** a versioned template ([`ask-sql-v3.txt`](../src/main/resources/prompts/ask-sql-v3.txt); v1 and v2 are kept for reference) shows the LLM only the user-scoped views, the functions it may use, and few-shot examples. V9 recreated the views with the new `realized_pnl` columns, keeping `security_barrier`, the `app.user_id` filter and the read-only grants (a dropped view loses its grants, so they are re-granted in the same migration and tested).
2. **Validator, deny by default:** [`SqlValidator`](../src/main/java/com/foliotrack/service/SqlValidator.java) parses the query with JSqlParser and accepts only what is on an allowlist:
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
3. **Executor guard:** [`ReadOnlyQueryExecutor`](../src/main/java/com/foliotrack/repository/ReadOnlyQueryExecutor.java) refuses any `;` itself.
   - *Measured, not assumed:* the PostgreSQL JDBC driver splits `a; b` on the client and runs both statements, through a `PreparedStatement` too. With the validator bypassed, a stacked `SET statement_timeout = 0` let a 10 s `pg_sleep` run in full, and a stacked `SET app.user_id = …` switched the user inside the transaction. The rows never came back, because the driver then fails on "no results", but the statements ran. `AskDatabaseGuardIT` pins this behaviour.
   - Two independent timeouts: the server's 5 s `statement_timeout` (`SET LOCAL` on every run) and a 6 s client-side JDBC query timeout, which cancels even if the server setting were changed.
4. **Database:** the query runs on a separate `foliotrack_readonly` role ([V3 migration](../src/main/resources/db/migration/V3__ask_views_and_readonly_role.sql)).
   - The role has `SELECT` on the `v_my_*` views only. The views are `security_barrier` and filter on `current_setting('app.user_id')`.
   - The executor sets `app.user_id` with `SET LOCAL` inside a read-only transaction that is always rolled back.
   - `set_config` is revoked from `PUBLIC`.
5. **Limits:**
   - a per-user ask budget (10 per minute, 100 per day, then `429` with `Retry-After`);
   - questions of at most 500 characters (`400`);
   - at most 100 rows;
   - at most 32 KB of result JSON passed on to the summary call. The cut is made at whole rows, the response says `truncated: true`, and the answer prompt must say the answer covers part of the data. If not even one row fits, the request gets `422`.
6. **LLM failures:** explicit connect (5 s) and read (60 s) timeouts per HTTP attempt. They are set in whole seconds through `LLM_CONNECT_TIMEOUT_SECONDS` and `LLM_READ_TIMEOUT_SECONDS`. The app refuses to start on 0, a negative value, or a read timeout above 120 s. The read timeout is 60 s because real Gemini calls were measured at 23–42 s in Phase U4 (PR #13, not re-measured), so a 30 s limit turned many asks into `503`.
   - Unreachable, timeout, `429`, `4xx` or `5xx` → `503`. A malformed, empty or safety-blocked answer → `502`. Both use fixed messages.
   - One retry with 200–600 ms of jitter, only on `500/502/503/504` and refused connections. Never on a read timeout, `429` or other `4xx`.
7. **Logging:** one line per ask: user id, outcome (with the rejection rule or SQLSTATE), a SHA-256 prefix and the length of the SQL, rows, `truncated`, and timings. Never logged: the question, the SQL, result rows, database error text, the prompts, the LLM's response body or the API key. `AskLoggingTest` asserts this on the success, rejection, DB-error and LLM-failure paths.

*Worst-case latency of one ask, from these settings:*
- One HTTP attempt to the LLM takes at most 5 (connect) + 60 (read) = 65 s.
- Each LLM call is at most 65 (attempt) + 0.6 (largest retry delay) + 65 (retry) = 130.6 s. That needs the first attempt to end in a retryable error (a 5xx or a connect failure) at the last moment, and the retry to hang. A read timeout itself is never retried.
- One ask = SQL-generation call (≤ 130.6 s) + validator parse (≤ 2 s parser timeout) + query (≤ 6 s; the server cancels at 5 s, the client at 6 s) + summary call (≤ 130.6 s) = 269.2 s.

That is **about 269 s (4.5 min)** in theory. A typical ask is two LLM calls and a millisecond query. In general the worst case is 2 × (2 × (connect + read) + 0.6) + 8 s, so the 120 s read-timeout ceiling would allow about 509 s.

*Superseded in Phase U8:* the sum above is no longer the bound. One deadline per ask (`ASK_DEADLINE_SECONDS`, 120 s) now covers both LLM calls, their retries and the query, and each step gets only the time left: every HTTP attempt's connect and read timeouts, and the query's `statement_timeout` and JDBC timeout, are cut to it. A retry needs 5 s left; with under 1 s left the ask stops with `503`. 120 s comes from the measured 23–42 s per call: 2 × 42 s plus a few seconds for the query is about 90 s. At startup the app checks the deadline is at least 10 s below nginx's timeout for `/api/me/ask`, now 150 s instead of 300 s. A stub that sends headers and then stalls the body is cut off at the deadline (`GeminiLlmClientTest`).

*JSqlParser is pinned* (`jsqlparser.version` in `pom.xml`). The validator's safety depends on how it parses SQL, so **any upgrade must rerun the full `SqlValidatorTest`**. Its deny-by-default guard test feeds constructs that are not on the allowlist and expects each to be refused: if a new parser version makes one of them pass, the upgrade has allowed something by default.

## CORS allowlist

Only the dashboard origin (`http://localhost:5173`, configurable) can call the API from a browser, with `GET`/`POST`/`PUT` and the `Content-Type`, `Authorization` and `Idempotency-Key` headers. Spring Security's CORS filter answers preflights before authentication ([`CorsConfig`](../src/main/java/com/foliotrack/config/CorsConfig.java)). In the compose stack the web app and the API share nginx's origin, so CORS doesn't come into play there; a foreign `Origin` is still refused (403).

## Supply-chain hardening

- Exact npm versions (`save-exact`) with a committed `package-lock.json`.
- CI installs with `npm ci --ignore-scripts`, and [`.npmrc`](../frontend/.npmrc) disables install scripts.
- Newman is pinned to `6.2.3`, installed with `--ignore-scripts` and run without `npx`.
- Maven plugin versions are pinned.
- The CI token has `contents: read` only.
- Secrets live in `.env`, which is gitignored; only `.env.example` is committed.
