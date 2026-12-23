# FolioTrack — Project Specification

## Goal
A small, time-boxed (2-day) portfolio and trade management backend in the finance domain. It covers Java/OOP, SQL and database concepts, REST web services, TDD and test automation, CI/CD (GitHub Actions, SonarCloud, with a Jenkins reference), Docker, a Git/GitHub workflow with user stories, a React front end, and GenAI with prompt engineering.

Scope discipline matters more than features. Code should be clean and idiomatic, not clever, and every key design decision should be explained as it is made. Explain Spring Boot concepts briefly when they first appear (dependency injection, @Transactional, JPA, etc.).

## Project: FolioTrack, a Portfolio & Trade Management Platform
A backend-first web app where a user holds cash and stocks, places buy/sell market orders, views holdings and P&L, sees transaction history, and asks natural-language questions about their portfolio through a GenAI feature.

## Tech stack (fixed, do not substitute)
- Java 25 (installed locally; use Temurin 25 in CI), Spring Boot 3.5.x (NOT 4.x), Maven (use the Maven wrapper)
- Spring Web, Spring Data JPA, Spring Validation
- PostgreSQL 16 (Docker), Flyway for schema migrations
- springdoc-openapi (Swagger UI) for API docs
- JUnit 5 + Mockito for unit tests; JaCoCo for coverage
- Docker + Docker Compose (app + db)
- GitHub Actions CI: build, test, JaCoCo report, SonarCloud scan
- LLM API (provider configurable via env var; key never committed)
- Optional on Day 2 only: minimal React (Vite) dashboard

## Domain model / schema (Flyway migrations)
- users (id, name, email, cash_balance NUMERIC(15,2), created_at)
- instruments (id, symbol UNIQUE, name, current_price NUMERIC(12,2), updated_at)
- holdings (id, user_id FK, instrument_id FK, quantity, avg_cost NUMERIC(12,2), UNIQUE(user_id, instrument_id))
- orders (id, user_id FK, instrument_id FK, side BUY/SELL, quantity, price_at_execution, status FILLED/REJECTED, rejection_reason, created_at)
- transactions (id, user_id FK, order_id FK, type, amount, created_at)
- Indexes on orders(user_id, created_at) and transactions(user_id, created_at)
- Seed data migration: 2-3 users, ~10 instruments with prices
- Use NUMERIC/BigDecimal for money everywhere, never double. Be ready to explain why.

## REST API
The `/api/users/{id}/...` paths below are the original design. Addendum A replaced them with `/api/me/...`, where the user comes from the token.
- GET    /api/users/{id}/portfolio       -> cash, holdings with current value, unrealized P&L per holding and total
- POST   /api/users/{id}/orders          -> body {symbol, side, quantity}; executes market order at current price
- GET    /api/users/{id}/orders          -> order history (paginated)
- GET    /api/users/{id}/transactions    -> transaction history (paginated)
- GET    /api/instruments                -> list instruments and prices
- PUT    /api/instruments/{symbol}/price -> update price (simulates market movement)
- POST   /api/users/{id}/ask             -> body {question}; GenAI feature (see below)
- Proper HTTP status codes, DTOs (never expose entities), Bean Validation on requests, a @RestControllerAdvice global exception handler returning a consistent error JSON.

## Order execution rules (the core business logic)
- Whole order execution runs in ONE @Transactional service method.
- BUY: reject if cash_balance < price * quantity; else deduct cash, upsert holding, recompute weighted avg_cost, insert order (FILLED) + transaction.
- SELL: reject if holding quantity < requested; else add cash, reduce/delete holding, insert order + transaction.
- Rejected orders are still recorded with status REJECTED and a reason.
- Quantity must be > 0. Unknown symbol -> 404.
- Handle concurrent orders on the same user safely (use pessimistic lock on the user row, or optimistic locking with @Version; pick one and explain the tradeoff).
- Demonstrate rollback: if any step fails mid-order, nothing is persisted.

## GenAI feature: "Ask your portfolio" (with security guardrails)
Flow: question -> LLM generates SQL -> validate -> execute read-only -> LLM summarizes result in plain English.
- Prompt template gives the LLM ONLY the schema of user-scoped views (e.g. v_my_holdings, v_my_orders, v_my_transactions) and few-shot examples. Keep the prompt in a versioned resource file.
- The views filter by current_setting('app.user_id'); set it per request with SET LOCAL inside a transaction, so the LLM can never see another user's data.
- Execute using a SEPARATE read-only Postgres role that only has SELECT on those views.
- Validator: single statement only, must start with SELECT, reject ; -- /* and keywords like INSERT/UPDATE/DELETE/DROP/ALTER/GRANT/COPY, only allowlisted views may be referenced, wrap as SELECT * FROM (<query>) q LIMIT 100, statement timeout.
- If validation fails, return a safe error and do not execute.
- Unit-test the validator heavily, including injection attempts.
- LLM client is behind an interface so tests can mock it.

## Testing (TDD where practical)
- Write service-layer tests FIRST for order execution: successful buy, successful sell, insufficient cash, insufficient holdings, avg_cost calculation, unknown symbol, invalid quantity.
- Mockito for repositories and the LLM client.
- Controller tests with @WebMvcTest + MockMvc.
- SQL validator tests (allowed queries, injection attempts, forbidden keywords, non-allowlisted tables).
- Export a Postman collection with tests for the main endpoints into /postman.
- Report the REAL coverage number from JaCoCo. Never invent metrics.

## DevOps
- Multi-stage Dockerfile for the app.
- docker-compose.yml: postgres + app, healthcheck on db, env vars via .env (.env.example committed, .env gitignored).
- GitHub Actions workflow on push/PR: setup Java, mvn verify, JaCoCo, SonarCloud scan (token from repo secrets).
- Include a short note in the README on how this maps to a Jenkins pipeline (stages: checkout, build, test, Sonar quality gate, docker build), as a reference for Jenkins users.

## Process / GitHub hygiene
- 6-8 user stories with acceptance criteria and story-point estimates for a GitHub Projects board.
- Small, meaningful commits; feature branches; PRs into main.

## Build plan (follow this order, stop after each phase for review before moving on)
DAY 1 - Core backend
  Phase 1: Project skeleton, Docker Compose Postgres, Flyway schema + seed data, app boots, Swagger UI works.
  Phase 2: Entities, repositories, DTOs, instrument + portfolio endpoints.
  Phase 3: Order execution service written test-first (tests then implementation), concurrency handling, order/transaction history endpoints, global exception handler.
  Phase 4: Controller tests, Postman collection.
DAY 2 - Features and polish
  Phase 5: GenAI ask feature: views, read-only role, validator + tests, LLM client interface + implementation, summarization.
  Phase 6: Dockerfile, full docker-compose, GitHub Actions + JaCoCo + SonarCloud.
  Phase 7 (only if time): minimal React dashboard (portfolio table, order form, ask box). Built in Phase 7; replaced by the Phase U5 redesign.
  Phase 8: README (overview, architecture diagram in Mermaid, setup, API table, design decisions, testing, CI, screenshots), user stories, final cleanup.

## After each phase, provide
1. What was built and the files changed
2. 2-3 key design decisions and WHY (concise explanations)
3. How to run/verify it
4. 2-3 likely review questions about this phase with short answers

## Constraints
- If something is taking too long, flag it and suggest what to cut. Protect phases 1-6.
- No unnecessary abstractions, no features beyond this spec.
- Never hardcode secrets.

---

## Addendum A: Upgrade (approved after the original 8 phases)
This addendum extends the spec above. Where the two disagree, this addendum wins. FolioTrack remains a
**simulated paper-trading platform**: prices are set by an admin, no real money or brokerage is involved.
The "no features beyond this spec" rule still applies, now to this spec plus this addendum.

### Locked decisions
- **Authentication:** stateless JWT, HS256, 30-minute lifetime, sent in the `Authorization: Bearer` header,
  no refresh tokens (logout revokes through `token_version`; see the U1 amendment). Issued and validated with `spring-boot-starter-oauth2-resource-server`
  (Nimbus), not a hand-rolled filter or jjwt. The signing secret comes from the `JWT_SECRET` env var.
- **Identity:** user-scoped endpoints move from `/api/users/{id}/...` to `/api/me/...`. The user id comes
  only from the authenticated token, never from the client (no user id in paths, params or bodies).
- **Accounts:** `POST /api/auth/register` creates a `USER` with 100000.00 starting cash.
  `POST /api/auth/login` returns a token. Passwords are BCrypt-hashed. The login error never reveals
  whether the email exists.
- **Seeded demo users** keep a NULL password hash and cannot log in.
- **Admin:** one `ADMIN` is bootstrapped at startup from `ADMIN_EMAIL` / `ADMIN_PASSWORD` if set and not
  already present. Only an ADMIN may call `PUT /api/instruments/{symbol}/price`.
- **Idempotency:** an `Idempotency-Key` header is required on `POST /api/me/orders`.
- **Performance chart:** built only from real portfolio snapshots recorded after filled orders and price
  changes. No backfill and no fabricated history.
- **Rate limiting:** in-memory, per user.
- **Out of scope:** Kafka, Kubernetes, Redis, microservices or any other new infrastructure.

### Rules carried over
- Schema changes only through new Flyway migrations; applied migrations (V1 onwards) are never edited.
- BigDecimal for money, TDD for business logic, secrets only from env vars and never logged.

### Upgrade phases
Each phase is delivered on its own branch with the same phase summary as above.
- **Phase U1: Authentication and authorization.** Security and resource-server starters. Migration V4 adds
  `users.password_hash`, `users.role` (USER/ADMIN, CHECK) and a unique index on `lower(email)`. Register
  and login endpoints. Admin bootstrap. `/api/me/...` endpoints. Access rules: auth endpoints, Swagger UI,
  the OpenAPI docs and `/actuator/health` are public; `GET /api/instruments` needs any logged-in user;
  the price update needs ADMIN; everything else needs a logged-in user. 401 and 403 return the standard
  ApiError JSON. CORS allows the `Authorization` and `Idempotency-Key` headers and `PUT`. Swagger has a
  bearer scheme. The Postman collection, frontend API client and user stories are updated.
- **Phase U1 amendment (approved before U1 was finished).** Tokens also carry and must match an audience
  (`aud`); issuer and audience are configurable. Logout: `POST /api/auth/logout` increments a new
  `users.token_version` (migration V5), which every token carries and every request checks, so all of the
  user's tokens die. Roles are read from the database on each request, and a token whose role claim disagrees
  is rejected. V5 also adds a CHECK that stored emails are trimmed and lower-cased. In-memory rate limiting on
  login (per client IP and per normalized email) and register (per IP): 429 with `Retry-After` and the standard
  error JSON; single instance only. CSRF stays disabled only because the API is stateless and bearer-only (a
  test asserts no `Set-Cookie`). The dashboard gets a logout button that revokes the token.

- **Phase U1b: Testcontainers and the database privilege model.** Testcontainers (PostgreSQL 16) integration
  tests (`*IT`, failsafe) with merged JaCoCo coverage. The app stops running as the superuser: a superuser
  bootstrap script (`docker/initdb`, idempotent) creates a migration role (owns the schema, runs Flyway only),
  a least-privilege runtime role (DML only) and the existing read-only role, and performs V3's `set_config`
  REVOKE, which is a silent no-op for non-superusers. The same script is the documented, non-destructive
  upgrade path for existing volumes. V1-V5 are unchanged; no new versioned migration is needed.

### Rule updates (approved after U1 started; they win over the locked decisions above)
- JWT: `JWT_SECRET` env var only, at least 32 bytes, fail fast at startup, no default. Validate `exp`, `iss`
  and `aud`. Short-lived access token. Logout is required.
- Email uniqueness is on the normalized email (trim + lowercase), enforced in the database and the service.
- Idempotency is checked AFTER acquiring the user row lock and BEFORE any financial change, in the same
  transaction as the order, so the key and the order are atomic.
- The cost basis and realized P&L migration RECONSTRUCTS history by replaying FILLED orders in
  `(created_at, id)` order. Never rounded `avg_cost * quantity`.
- Portfolio snapshots: one at registration, one after each FILLED order, and one per affected user when an
  instrument price changes. No fabricated history; skip a snapshot when nothing changed.
- Coverage is reported as JaCoCo instruction, line and branch coverage separately, and the SonarCloud number
  separately, saying which is which.
- The frontend keeps working at every phase. Minimal auth UI in U1; the full redesign only in U5.
- No pushing, merging or deploying without explicit approval.

- **Phase U2: Financial correctness.** Migrations V6-V9.
  - Idempotency: `Idempotency-Key` is required on order placement, stored with a request hash and `UNIQUE(user_id, key)`. It is checked after the user row lock. A replay returns the original order; a different payload gets 422.
  - Cost basis: an exact `holdings.cost_basis`, reconstructed by replaying history (with verification). `avg_cost` is derived, `NUMERIC(16,4)` with a CHECK.
  - Realized P&L: `orders.realized_pnl` on FILLED SELLs, and a total in the portfolio.
  - The portfolio is read in one REPEATABLE READ read-only transaction.
  - Portfolio snapshots and `GET /api/me/portfolio/history` (from/to; default 500 points, max 2000; most recent N, oldest first, with a `truncated` flag).
  - A global lock order: instrument, then users by ascending id.
  - Extra CHECKs and indexes, with EXPLAIN evidence.
  - Recreated `v_my_*` views and `ask-sql-v2.txt`.
- **Phase U3: Integration test suite.** Test code and README only; no production change. Testcontainers ITs for
  ten scenarios: concurrent BUYs never overspend and SELLs never oversell; same-key duplicates and replay; full
  rollback after a real database failure on every order path, then a single retry; seeded random trading checked to
  the cent against an independent oracle; cross-user access ignored; the read-only role probed live; `app.user_id`
  isolation on a pooled connection; consistent portfolio reads while prices move; no deadlock between price changes
  and orders. Key tests mutation-checked; a flake loop over the concurrency and isolation classes.
- **Phase U4: AI and database security hardening.**
  - Identity only from the token on `/api/me/ask`.
  - A deny-by-default `SqlValidator` over the parsed AST: function, cast, clause and column allowlists; size, nesting and AST limits.
  - The executor refuses stacked statements and adds a client-side query timeout.
  - A result payload cap with a `truncated` flag.
  - A per-user ask rate limit (in memory, single instance).
  - Gemini timeouts, with 503/502 mapping and at most one retry.
  - No sensitive data in logs.
  - Adversarial unit and Testcontainers tests, including the database with the validator bypassed.
  - A README privacy section. New prompt files `ask-sql-v3.txt` and `ask-answer-v2.txt`.
- **Phase U5: Frontend redesign.** A routed React single-page app (login and register, dashboard with the
  performance chart, trade, orders, transactions, instruments with an admin-only price editor, ask), Tailwind CSS.
  - Money stays exact decimal text in the client: an allowlist of money fields, checked by a contract test against
    the backend DTOs, and no client-side money arithmetic.
  - The chart shows only real snapshots, says which window it covers, and never interpolates.
  - The token is kept in memory only; logout revokes it on the server.
  - Order keys: a fresh `Idempotency-Key` per new order, reused when the same order is retried after an unknown
    outcome.
  - A simulated-trading notice on every page.
- **Phase U6: DevOps.** No deployment, registry push or cloud resource.
  - An nginx (unprivileged) frontend image serves the app and proxies the API; it is the only published port.
    Database and app ports are not published; a dev override publishes the database on 127.0.0.1.
  - Healthchecks, a memory limit and a restart policy in compose; the client IP forwarded by nginx and trusted only
    from the private network.
  - Base images and GitHub Actions pinned by digest and commit SHA; least-privilege CI jobs; frontend tests and
    `npm audit` in CI; SonarCloud in its own job; a compose smoke test with Newman; Dependabot.
  - The Jenkinsfile reference updated; `DEPLOYMENT.md`.
- **Phase U7: Documentation and final cleanup.** Documentation, screenshots and housekeeping only; no code,
  migration or behaviour change.
  - A README that says near the top that the platform is simulated, with Mermaid diagrams validated by rendering,
    and only numbers produced or read in that phase. Older evidence is labelled with the phase it came from.
  - Fresh screenshots of the current UI; user stories merged to 8, each with its proof; superseded statements in
    this specification annotated.
  - A link and anchor check, a secret and personal-data scan of the tracked files and the branch history, and
    `.gitignore` cleanup.
- **Phase U8: Stabilization.** Targeted fixes after an independent review of `main` at `66607d0`; no rewrite.
  Delivered in two stages, each with a summary.
  - Stage A, order idempotency (frontend): an interrupted body, a malformed or empty 2xx, or a 2xx that is not an
    order is an unknown outcome, decided by an explicit flag or shape check, never by the status alone. The key and
    payload are kept while the outcome is unknown, in memory, bound to the user id, and survive in-app navigation; a
    different user never sees them. Inputs are locked while sending and while unknown; discarding, logging out and
    leaving the page warn first. An error on a retry never claims that the first attempt did not execute. The
    backend idempotency mechanism is unchanged.
  - Stage A, rate limiter: a strict, concurrency-safe maximum of tracked keys, expired entries removed in amortised
    constant time, active entries never evicted, counters that cannot overflow, unchanged `Retry-After`. When the
    table is full of active entries, new keys are refused (429) and the trade-off is documented.
  - Stage B, `/api/me/ask`: a configurable global concurrency limit and global daily budget beside the per-user
    limits (a per-user refusal costs no global budget), one overall deadline over both LLM calls, their retries and
    the query, checked at startup against the proxy timeout, and permits released on every path.
  - Stage B, deployment: the published port bound to 127.0.0.1 by default; placeholder secrets refused only in an
    explicit production mode (`FOLIOTRACK_PRODUCTION`).
  - Stage B: dependency and container scans with applicability of the open Spring advisories; a portfolio allocation
    chart from backend-computed weights; route-level lazy loading; documentation refreshed from real results.
