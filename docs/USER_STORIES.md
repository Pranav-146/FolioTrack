# User stories

Stories for the FolioTrack board, covering the original build and the upgrade (Addendum A in [SPEC.md](../SPEC.md)). Points use the Fibonacci scale (1, 2, 3, 5, 8, 13). **Total: 50 points, all done.**

A story is marked **Done** only where the proof below exists and passed in the Phase U8 run on 2026-12-23: `./mvnw verify` (663 unit and 132 integration tests), `npm test` (206 tests), and Newman against the compose stack. The manual scripts last ran in Phase U7 (see [testing.md](testing.md)). Paths are relative to the repository root.

| # | Story | Points | Status |
|---|---|---|---|
| 1 | [Portfolio and performance](#1-portfolio-and-performance) | 8 | Done |
| 2 | [Place market orders](#2-place-market-orders) | 5 | Done |
| 3 | [Reliable orders](#3-reliable-orders) | 8 | Done |
| 4 | [Order and transaction history](#4-order-and-transaction-history) | 3 | Done |
| 5 | [Simulate a price move](#5-simulate-a-price-move) | 2 | Done |
| 6 | [Ask your portfolio](#6-ask-your-portfolio) | 8 | Done |
| 7 | [Accounts and secure access](#7-accounts-and-secure-access) | 8 | Done |
| 8 | [Web app and containers](#8-web-app-and-containers) | 8 | Done |

The 12 earlier stories (57 points) were merged into these 8 in Phase U7 and re-estimated: cost basis is part of stories 1 and 2, concurrency and exactly-once orders form story 3, and story 8 covers the redesigned web app and the containers.

---

### 1. Portfolio and performance
**As an** investor, **I want** to see my cash, holdings, P&L and how my value changed over time, **so that** I know what my portfolio is worth and how it got there.

- `GET /api/me/portfolio` returns cash and, per holding, quantity, average cost, current price, market value, exact cost basis and unrealized P&L. It also returns totals, including realized P&L from all sales.
- All figures come from one consistent read (REPEATABLE READ), even while my orders or a price change commit.
- Money is `BigDecimal` / `NUMERIC` end to end. Each holding stores the exact money paid (`cost_basis`); average cost is derived from it to 4 decimals, and a database CHECK keeps the two consistent.
- A snapshot is recorded at registration, after each filled order, and when the price of an instrument I hold changes. Nothing is backfilled, and an unchanged value records nothing.
- `GET /api/me/portfolio/history?from=&to=&limit=` returns points oldest first (default last 30 days, 500 points, max 2000), the most recent ones with `truncated: true` if the window holds more. Bad parameters → `400`.
- Without a valid token → `401`; an account that no longer exists → `404`.

**Proof:** `PortfolioServiceTest`, `PortfolioControllerTest`, `CostBasisPropertyTest`, `HoldingTest`, `PortfolioConsistencyIT`, `PortfolioSnapshotIT`, `FinancialAccuracyIT`, `CostBasisMigrationIT` (all under `src/test/java/com/foliotrack/`); Postman folders "Portfolio" and "Portfolio history".

### 2. Place market orders
**As an** investor, **I want** to buy and sell at the current price, **so that** I can open, add to, reduce or close positions.

- `POST /api/me/orders` with `{symbol, side, quantity}` executes at the instrument's current price.
- BUY: cash goes down by price × quantity, the holding is created or increased, and the amount paid is added to its cost basis. Not enough cash → stored as `REJECTED` with a reason, nothing else changes.
- SELL: cash goes up, cost basis is released in proportion to the shares sold (half-up to cents; a full sale releases all of it), the holding shrinks or is deleted, and the order records its realized P&L. Selling more than I hold → `REJECTED`.
- A `FILLED` order writes one transaction; a `REJECTED` one writes none. Both return `201`.
- `quantity <= 0` or a missing field → `400`; unknown symbol → `404`.

**Proof:** `OrderServiceTest` (written before the implementation), `OrderControllerTest`, `HoldingTest`, `FinancialAccuracyIT`; Postman folder "Orders".

### 3. Reliable orders
**As an** investor, **I want** simultaneous or retried orders to be handled safely, **so that** I can never overspend, oversell or trade twice by accident.

- One `@Transactional` method per order. It locks the instrument (`FOR SHARE`), then my user row (`FOR UPDATE`); every multi-row lock follows instrument first, then users by ascending id, so orders and price changes can't deadlock.
- If any step fails, nothing from that order is saved.
- `Idempotency-Key` is required (1–64 characters of `A-Z a-z 0-9 . _ : -`, else `400`). It is checked after the user lock and before any money moves. The same key and order replay the original response; the same key with a different order → `422`. Keys are per user.
- Ten simultaneous requests with one key create exactly one order and get identical responses. A rolled-back order leaves no key, so a retry executes normally.

**Proof:** `ConcurrentOrdersIT`, `OrderIdempotencyIT`, `OrderRollbackIT`, `PortfolioSnapshotIT` (lock order), `OrderServiceTest`; `scripts/concurrency-check.sh` and `scripts/rollback-check.sh`, run in Phase U7 (results in [testing.md](testing.md)); Postman "Replay BUY" requests.

### 4. Order and transaction history
**As an** investor, **I want** to page through my orders and transactions, **so that** I can review what happened.

- `GET /api/me/orders` and `GET /api/me/transactions` are paginated (`page` default 0, `size` default 20, max 100), newest first.
- Orders include side, quantity, execution price, status, rejection reason and realized P&L.
- Invalid paging → `400`.

**Proof:** `OrderControllerTest`, `TransactionControllerTest`, `TransactionServiceTest`, `frontend/src/pages/HistoryPages.test.jsx`; Postman "Get order history" and "Get transaction history".

### 5. Simulate a price move
**As an** admin, **I want** to change an instrument's price, **so that** users see their P&L move in this simulated market.

- `GET /api/instruments` lists instruments and prices for any logged-in user.
- `PUT /api/instruments/{symbol}/price` with `{price}` is for `ADMIN` only (`USER` → `403`). The price must be ≥ 0.01 with at most 2 decimals (`400`); an unknown symbol → `404`.
- A price change snapshots every user holding that instrument, in the same transaction.

**Proof:** `InstrumentServiceTest`, `InstrumentControllerTest`, `SecurityConfigTest`, `PortfolioSnapshotIT`, `frontend/src/pages/InstrumentsPage.test.jsx`; Postman folder "Instruments".

### 6. Ask your portfolio
**As an** investor, **I want** to ask about my portfolio in plain English, **so that** I get answers without writing queries, using my data and only my data.

- `POST /api/me/ask` with `{question}` (1–500 characters, else `400`) returns the generated SQL, the row count, a `truncated` flag and an answer. The user comes only from the token.
- The LLM sees only the schema of the four `v_my_*` views and examples, from a versioned prompt file.
- The SQL is parsed and must pass a deny-by-default allowlist (one plain `SELECT`, only the views, their columns, allowlisted functions, casts and clauses, size limits). Anything else → `422`, never executed.
- It runs as a read-only role in a rolled-back read-only transaction with `SET LOCAL app.user_id`, 5 s server and 6 s client timeouts; the executor refuses any `;`.
- At most 100 rows and 32 KB reach the LLM (`truncated: true` beyond that). Each user may ask 10 times a minute and 100 times a day (`429` with `Retry-After`). LLM unavailable → `503`, unusable answer → `502`.
- Logs never contain the question, SQL, rows, prompts or keys.

**Proof:** `SqlValidatorTest`, `AskServiceTest`, `AskLoggingTest`, `AskRateLimiterTest`, `GeminiLlmClientTest`, `AskControllerTest`, `AskDatabaseGuardIT`, `AskSessionIsolationIT`, `AskEndToEndIT`, `ReadOnlyRoleIT`, `frontend/src/pages/AskPage.test.jsx`. A live Gemini answer depends on an API key and the provider; the Phase U7 attempt is shown in `docs/screenshots/ask.png`.

### 7. Accounts and secure access
**As an** investor, **I want** my own login, **so that** only I can see and trade my portfolio.

- `POST /api/auth/register` creates a `USER` with 100000.00 of simulated cash and returns a token. Emails are trimmed and lower-cased and must be unique (`409`). Passwords (8–72 characters) are stored only as BCrypt hashes.
- `POST /api/auth/login` returns a JWT (HS256, 30 minutes, with issuer and audience). Every failure gets the same `401` message. Seeded demo users have no password and cannot log in.
- User-scoped endpoints are under `/api/me/...` and take the user only from the token.
- Missing, malformed, tampered, expired or wrong-audience tokens → `401`; a missing role → `403`. Both use the standard error JSON. No response sets a cookie.
- `POST /api/auth/logout` → `204` and revokes all my tokens (`token_version`). My role is read from the database on every request.
- Login and registration are rate limited (`429` with `Retry-After`).
- The only `ADMIN` is created at startup from `ADMIN_EMAIL` / `ADMIN_PASSWORD`; an existing account is never promoted.

**Proof:** `AuthServiceTest`, `AuthControllerTest`, `SecurityConfigTest`, `TokenServiceTest`, `JwtPropertiesTest`, `AuthRateLimiterTest`, `AdminBootstrapTest`, `AuthFlowIT`, `CrossUserIsolationIT`, `DatabaseRoleModelIT`, `frontend/src/auth/auth.test.jsx`; Postman folder "Auth".

### 8. Web app and containers
**As an** investor, **I want** a web app I can start with one command, **so that** I can use FolioTrack without Postman or a toolchain.

- A React single-page app has login and registration, a dashboard with the performance chart, a trade form, order and transaction history, instruments with an admin-only price editor, and the ask page. Every page says it is simulated paper trading.
- Money stays exact text: the client never does arithmetic on it, and a contract test checks its list of money fields against the backend DTOs.
- The token lives in memory only; any `401` returns to login; the Log out button revokes the token on the server.
- Each new order gets a fresh `Idempotency-Key`; resubmitting the same unchanged order after an unknown outcome reuses it; a definite answer or an edit discards it.
- `docker compose up -d --build --wait` starts nginx (the only published port, 8080), the API and PostgreSQL, with healthchecks. nginx serves the app and the API on one origin, with security headers.

**Proof:** `frontend/src/pages/DashboardPage.test.jsx`, `TradePage.test.jsx`, `HistoryPages.test.jsx`, `InstrumentsPage.test.jsx`, `AskPage.test.jsx`, `frontend/src/auth/auth.test.jsx`, `frontend/src/money/moneyAllowlist.contract.test.js`, `frontend/src/test/sourceGuard.test.js`; the compose stack and Newman run through nginx in Phase U7, and the screenshots in [`screenshots/`](screenshots/).
