# User stories

Stories for the FolioTrack board, each matching what was built. Points use the Fibonacci scale (1, 2, 3, 5, 8). **Total: 57 points.**

| # | Story | Points |
|---|---|---|
| 1 | [View portfolio and P&L](#1-view-portfolio-and-pl) | 3 |
| 2 | [Buy at market](#2-buy-at-market) | 5 |
| 3 | [Sell at market](#3-sell-at-market) | 3 |
| 4 | [Safe concurrent orders](#4-safe-concurrent-orders) | 5 |
| 5 | [Order and transaction history](#5-order-and-transaction-history) | 3 |
| 6 | [Simulate a price move](#6-simulate-a-price-move) | 2 |
| 7 | [Ask your portfolio](#7-ask-your-portfolio) | 8 |
| 8 | [Web dashboard](#8-web-dashboard) | 5 |
| 9 | [Accounts and secure access](#9-accounts-and-secure-access) | 8 |
| 10 | [Exactly-once orders](#10-exactly-once-orders) | 5 |
| 11 | [Exact cost basis and realized P&L](#11-exact-cost-basis-and-realized-pl) | 5 |
| 12 | [Portfolio performance history](#12-portfolio-performance-history) | 5 |

---

### 1. View portfolio and P&L
**As an** investor, **I want** to see my cash, holdings and unrealized P&L, **so that** I know what my portfolio is worth right now.

- `GET /api/me/portfolio` returns my cash, plus one row per holding with quantity, average cost, current price, market value, cost basis and unrealized P&L.
- It also returns totals for market value, cost basis, unrealized P&L, realized P&L (all my sales so far) and overall value (cash + market value).
- All figures come from one consistent snapshot of the database, even while my orders or a price change commit.
- All money is computed with `BigDecimal` and returned with 2 decimals.
- Without a valid token it returns `401`. If my account no longer exists it returns `404`. Both use the standard error JSON.

### 2. Buy at market
**As an** investor, **I want** to buy shares at the current price, **so that** I can open or add to a position.

- `POST /api/me/orders` with `{symbol, side: "BUY", quantity}` executes at the instrument's current price.
- On success: cash goes down by price × quantity, the holding is created or increased, and the exact amount paid is added to the holding's cost basis (average cost = cost basis / quantity). A `FILLED` order and a transaction are recorded.
- If cash is insufficient, the order is stored as `REJECTED` with a reason, and nothing else changes.
- Both outcomes return `201` (an order resource was created either way).
- `quantity <= 0` or a missing field returns `400`. An unknown symbol returns `404`.

### 3. Sell at market
**As an** investor, **I want** to sell shares at the current price, **so that** I can take profits or cut losses.

- On success, cash goes up by price × quantity and the holding shrinks. A holding that reaches 0 is deleted.
- Selling more than I hold (or a stock I don't hold) is stored as `REJECTED` with a reason.
- A `FILLED` order and a transaction are recorded. A rejected order writes no transaction.

### 4. Safe concurrent orders
**As an** investor, **I want** simultaneous orders to be processed safely, **so that** I can never spend more cash or sell more shares than I have.

- An order runs in one `@Transactional` method. It locks the instrument for share, then the user row with a pessimistic write lock (`SELECT … FOR UPDATE`), so concurrent orders for one user run one after another and can never deadlock with a price change.
- If any step fails mid-order, nothing from that order is persisted.
- Verified by `OrderServiceTest` (lock is used) and the manual scripts `scripts/concurrency-check.sh` (20 parallel BUYs, no overspend) and `scripts/rollback-check.sh` (forced failure, state unchanged).

### 5. Order and transaction history
**As an** investor, **I want** to page through my orders and transactions, **so that** I can review what happened.

- `GET /api/me/orders` and `GET /api/me/transactions` are paginated (`page` default 0, `size` default 20, max 100) and sorted newest first.
- Orders include side, quantity, execution price, status and rejection reason.
- Invalid paging values return `400`.

### 6. Simulate a price move
**As an** admin, **I want** to change an instrument's price, **so that** users can see P&L move.

- `GET /api/instruments` lists all instruments with current prices, for any logged-in user.
- `PUT /api/instruments/{symbol}/price` with `{price}` updates it. Only an `ADMIN` may call it; a `USER` gets `403`. The price must be ≥ 0.01 with at most 2 decimals, otherwise `400`. An unknown symbol returns `404`.

### 7. Ask your portfolio
**As an** investor, **I want** to ask questions about my portfolio in plain English, **so that** I get answers without writing queries. My data, and only my data, should be used.

- `POST /api/me/ask` with `{question}` (1–500 chars, otherwise `400`) returns the generated SQL, the row count, a `truncated` flag and a plain-English answer. The user comes only from the token.
- The LLM only sees the schema of the user-scoped views (`v_my_account`, `v_my_holdings`, `v_my_orders`, `v_my_transactions`) and the functions it may use. The prompt is a versioned resource file.
- Generated SQL is checked against an allowlist before running. It must be a single plain `SELECT` with no comments or semicolons, and use only the four views, their columns, allowlisted functions, casts and clauses. Size limits apply. Anything else (unknown constructs included) returns `422` with a generic message and is never executed. It is wrapped in `LIMIT 101` so a cut-off result can be detected.
- Queries run on a separate read-only DB role, in a read-only transaction that is always rolled back, with `SET LOCAL app.user_id`, a 5 s statement timeout and a 6 s client-side timeout. The executor itself refuses any `;`.
- At most 100 rows and 32 KB of result data reach the LLM. Anything more is cut off, `truncated` is `true`, and the answer says it covers part of the data.
- Each user may ask 10 times a minute and 100 times a day; beyond that, `429` with `Retry-After`.
- If the LLM is unreachable, times out or refuses, the endpoint returns `503`. If it answers with nothing usable (malformed, empty or safety-blocked), it returns `502`. Neither leaks the provider's response.
- Logs contain the user id, outcome, a SQL hash and timings, never the question, SQL, rows or keys.

### 8. Web dashboard
**As an** investor, **I want** a simple web page, **so that** I can use the app without Postman.

- A React (Vite) page has a login/register form, a portfolio table with gains in green and losses in red, an order form showing filled/rejected results, and an ask box.
- API errors are shown using the backend's error message.
- The frontend only formats money and never does arithmetic on it.
- The backend allows CORS only from the dev server origin.
- The token is sent as `Authorization: Bearer …` on every call. A `401` sends me back to the login form.

### 9. Accounts and secure access
**As an** investor, **I want** my own login, **so that** only I can see and trade my portfolio.

- `POST /api/auth/register` with `{name, email, password}` creates a `USER` with 100000.00 simulated cash and returns a token. Email is case-insensitive and must be unique (`409` otherwise). The password needs 8–72 characters (at most 72 bytes) and is stored only as a BCrypt hash.
- `POST /api/auth/login` returns a JWT (HS256, valid 30 minutes) plus my id, name, email and role. A wrong password, an unknown email and a password-less account all return the same `401` message.
- All user-scoped endpoints are under `/api/me/...` and identify me only from the token. A user id in the path, query or body is never used.
- A missing, malformed, tampered or expired token returns `401`; a valid token without the needed role returns `403`. Both use the standard error JSON.
- `POST /api/auth/logout` returns `204` and revokes all my tokens: any of them used afterwards gets `401`. The dashboard has a Log out button that does this.
- Emails are trimmed and lower-cased, so `A@x.com` and ` a@x.com ` are the same account (`409` on the second).
- Too many login or registration attempts return `429` with a `Retry-After` header and the standard error JSON.
- My role is read from the database on each request; a token claiming a different role is rejected (`401`), and registration ignores any `role` field.
- Seeded demo users have no password and cannot log in.
- An `ADMIN` is created at startup from `ADMIN_EMAIL`/`ADMIN_PASSWORD` if set and not already registered. An existing account is never promoted.
- Swagger UI, the OpenAPI docs, `/actuator/health` and the auth endpoints are public.

### 10. Exactly-once orders
**As an** investor, **I want** a retried order request to never execute twice, **so that** a timeout or a double click can't buy or sell more than I meant to.

- `POST /api/me/orders` requires an `Idempotency-Key` header: 1–64 characters of `A-Z a-z 0-9 . _ : -` (a UUID works). Missing, blank, too long or other characters → `400`.
- Sending the same key with the same order again returns the original order: same status code, same body, nothing executed. A `REJECTED` order replays as `REJECTED`.
- The same key with a different symbol, side or quantity → `422` with the standard error JSON. Keys are per user: two users can use the same key.
- Ten simultaneous requests with one key create exactly one order (at most one transaction) and all get the identical response.
- If an order fails mid-way and rolls back, its key is not kept, so retrying with that key executes the order.
- The dashboard makes a new key for each submit.

### 11. Exact cost basis and realized P&L
**As an** investor, **I want** my cost basis and realized profit to be exact to the cent, **so that** gains and losses add up.

- Each holding stores the exact money paid for it (`cost_basis`). Average cost is derived from it to 4 decimals and is always consistent with it (a database CHECK enforces this).
- A partial sale releases cost basis in proportion to the shares sold, rounded half-up to cents; the remainder stays on the holding. A full sale releases everything, so a closed position leaves no residue.
- Every filled SELL records its realized P&L (proceeds − released basis) and shows it in the order response. BUYs and rejected orders have none.
- Existing data is converted by replaying every filled order in time order. The migration stops with a clear error if the history disagrees with the stored holdings or cash.
- After every order, cash + total cost basis − total realized P&L equals the starting cash.

### 12. Portfolio performance history
**As an** investor, **I want** to see how my portfolio's value changed over time, **so that** I can chart my performance.

- A snapshot (cash, market value, cost basis, realized P&L, total value) is recorded when I register, after each filled order, and when the price of an instrument I hold changes. Rejected orders, replays and unchanged prices record nothing, and a snapshot equal to my latest one is skipped.
- History is real: nothing is backfilled for activity before this feature existed.
- `GET /api/me/portfolio/history?from=&to=&limit=` returns points oldest to newest. Defaults: the last 30 days, 500 points; at most 2000. If the window holds more, the most recent points are returned with `truncated: true`.
- `from` must be before `to`; a limit outside 1–2000 → `400`.
