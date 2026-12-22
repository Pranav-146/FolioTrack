# Testing

How to run every test suite, the results of the latest local run, what each suite covers, and older evidence that was not repeated.

## How to run each suite

| Suite | Command | Needs |
|---|---|---|
| Backend unit and controller tests (surefire, `*Test`) | `./mvnw test` | Java 25 |
| Backend unit + integration tests (failsafe, `*IT`, PostgreSQL 16 via Testcontainers) and JaCoCo | `./mvnw verify` | Java 25, Docker |
| Frontend tests (Vitest + React Testing Library, jsdom) | `cd frontend && npm ci && npm test` | Node 22.22.2 or later (`frontend/.nvmrc` pins 22.24.0) |
| Frontend build and dependency audit | `npm run build`, `npm audit` | Node 22.22.2 or later |
| API smoke test (Postman via Newman) | `newman run postman/FolioTrack.postman_collection.json -e postman/FolioTrack.local.postman_environment.json --env-var adminPassword=<ADMIN_PASSWORD from .env>` | the compose stack on :8080, Newman 6.2.3 |
| Manual concurrency check | `scripts/concurrency-check.sh KO` | the compose stack, bash, curl |
| Manual rollback check | `scripts/rollback-check.sh KO` | the compose stack, bash, curl, docker |
| Ask through the web app with a real Gemini key (2 attempts, for the screenshots) | both returned 503 with the "unavailable" message: the first hit the 60 s read timeout, the second got HTTP 503 from Gemini on the first try and on the retry |

JaCoCo writes the merged (unit + integration) report to `target/site/jacoco/` and the unit-only report to `target/site/jacoco-unit/`. `QueryPlanIT` writes its `EXPLAIN` output to `target/query-plans/`.

The two manual scripts change the data of whatever stack they reach: run them only against a local, throwaway stack. They call `docker compose` without a project name, so set `COMPOSE_PROJECT_NAME` to that stack's project first and check with `docker compose ps` that it lists only that stack.

## Results of the latest local run

Run on 2026-12-22 on the `feature/docs` branch (Phase U7), on Windows 11 with Docker Desktop.

| What | Result |
|---|---|
| Backend unit + controller tests (`./mvnw verify`, surefire) | 579 tests, 0 failures, 0 errors, 0 skipped (the whole `./mvnw verify` took 3 min 08 s) |
| Backend integration tests (same run, failsafe, PostgreSQL 16 via Testcontainers) | 132 tests, 0 failures, 0 errors, 0 skipped |
| Frontend tests, Node 22.24.0 (the `.nvmrc` version, digest-pinned `node:22.24.0-alpine` image, sources copied into the container) | 156 tests in 14 files, 0 failures, 6 s |
| Frontend tests, Node v22.20.0 on the Windows host (below the 22.22.2 that jsdom declares; `npm ci` printed engine warnings) | 156 tests in 14 files, 0 failures |
| Frontend build (`npm run build`) | succeeds; one JS chunk of 711.27 kB (209.77 kB gzipped), so Vite prints its chunk-size warning |
| `npm audit` | `found 0 vulnerabilities` |
| Newman, through nginx on the compose stack | 48 requests, 183 assertions, 0 failures (6.6 s, no 429 responses) |
| `scripts/concurrency-check.sh KO` | PASS: 20 parallel BUYs → 14 FILLED, 6 REJECTED, cash never negative, 14 transactions; 10 parallel copies with one key → 1 order |
| `scripts/rollback-check.sh KO` | PASS: forced failure on the `transactions` insert → HTTP 500 with cash, holding and order count unchanged, trigger removed; the same-key retry → 201 FILLED, one order |

## Coverage

These come from two different tools and are not comparable with each other.

**JaCoCo, local** (`./mvnw verify` above, backend `src/main` only):

| Report | Instruction | Line | Branch |
|---|---|---|---|
| Unit + integration merged (`target/site/jacoco`) | 97.5 % (6261/6420) | 96.9 % (1240/1280) | 86.7 % (496/572) |
| Unit tests only (`target/site/jacoco-unit`) | 94.8 % (6085/6420) | 93.0 % (1191/1280) | 85.5 % (489/572) |

**SonarCloud, `main` branch** (read from its public API at 2026-12-22 06:40 UTC; analysis of commit `8d75c0f` from 2026-12-22 06:30 UTC). It is fed the merged JaCoCo XML by CI:

| Metric | Value |
|---|---|
| Coverage (SonarCloud's combined line + branch figure) | 93.7 % |
| Line coverage | 96.9 % |
| Branch coverage | 86.7 % |
| Quality gate | Passed |
| Bugs / vulnerabilities / code smells / duplicated lines | 0 / 0 / 0 / 0.0 % |
| Reliability / security / maintainability ratings | A / A / A |

SonarCloud has not analysed `feature/docs`: nothing from this branch has been pushed. The frontend is outside both tools; its tests run in CI but their coverage is not measured.

## What the backend tests cover

- **Service tests were written first** for order execution: buy, sell, insufficient cash or holdings, average cost, unknown symbol, invalid quantity. Repositories and the LLM client are mocked with Mockito.
- **Security tests** ([`SecurityConfigTest`](../src/test/java/com/foliotrack/web/SecurityConfigTest.java)) send real signed tokens through the real filter chain: missing, malformed, tampered, expired, wrong-key, wrong-issuer, wrong-audience, no-audience, no-`exp`, no-version and `alg: none` tokens all get 401, as do a token used after logout, a token for a deleted account and a signed token whose role claim says ADMIN for a USER. A USER gets 403 on the price update and an ADMIN gets 200. No response sets a cookie. Controller tests prove the user id comes only from the token.
- **Integration tests** ([`src/test/java/com/foliotrack/integration`](../src/test/java/com/foliotrack/integration)) run the whole app on a random port against one shared PostgreSQL 16 container that is set up exactly like a fresh compose volume (bootstrap script, Flyway as the migration role, app as the runtime role). Each test class deletes the users it created; none relies on the seeded users.
  - Accounts: register/login, the `lower(email)` index and the normalized-email CHECK, 8 concurrent registrations of one email (exactly one wins), logout revoking every token, a role changed in the database applying on the next request, an idempotent admin bootstrap.
  - Database roles: the privilege model of every login, and the app refusing to start as the migration or superuser login ([`DatabaseRoleModelIT`](../src/test/java/com/foliotrack/integration/DatabaseRoleModelIT.java)). [`ExistingDatabaseUpgradeIT`](../src/test/java/com/foliotrack/integration/ExistingDatabaseUpgradeIT.java) rebuilds an old-style database (V1–V5 applied by the superuser, with data), runs the upgrade twice, and checks data and Flyway history are unchanged before booting the app on it.
  - Orders: [`ConcurrentOrdersIT`](../src/test/java/com/foliotrack/integration/ConcurrentOrdersIT.java) (20 parallel BUYs fill exactly as many as the cash pays for; 20 parallel SELLs never sell more than is held), [`OrderIdempotencyIT`](../src/test/java/com/foliotrack/integration/OrderIdempotencyIT.java) (10 parallel same-key requests → one order and identical responses, replay, REJECTED replay, 422 conflict, per-user keys, a failed order leaves no key), [`OrderRollbackIT`](../src/test/java/com/foliotrack/integration/OrderRollbackIT.java) (a real database failure on the `transactions` or `portfolio_snapshots` insert leaves every row of the user unchanged, and the retry executes once).
  - Money: [`FinancialAccuracyIT`](../src/test/java/com/foliotrack/integration/FinancialAccuracyIT.java) (3 seeds × 80 random trades and price moves, checked to the cent against an independent BigDecimal oracle), [`CostBasisMigrationIT`](../src/test/java/com/foliotrack/integration/CostBasisMigrationIT.java) (V7's replay against an oracle, and a mismatch that stops the migration), [`PortfolioConsistencyIT`](../src/test/java/com/foliotrack/integration/PortfolioConsistencyIT.java) (the cash/basis/realized invariant under concurrent orders, readers and price changes).
  - Snapshots: [`PortfolioSnapshotIT`](../src/test/java/com/foliotrack/integration/PortfolioSnapshotIT.java) (counts, no duplicates, snapshot = portfolio, concurrent price changes and orders with no deadlock, a deterministic lock-order test, history window and truncation) and [`QueryPlanIT`](../src/test/java/com/foliotrack/integration/QueryPlanIT.java) (every hot query uses its index).
  - Isolation: [`CrossUserIsolationIT`](../src/test/java/com/foliotrack/integration/CrossUserIsolationIT.java) (user ids smuggled in query strings, bodies and old paths are ignored; revoked tokens can't trade), [`ReadOnlyRoleIT`](../src/test/java/com/foliotrack/integration/ReadOnlyRoleIT.java), [`AskSessionIsolationIT`](../src/test/java/com/foliotrack/integration/AskSessionIsolationIT.java) (one pooled connection shared by alternating users never leaks rows), [`AskDatabaseGuardIT`](../src/test/java/com/foliotrack/integration/AskDatabaseGuardIT.java) (hostile SQL sent straight to the executor with the validator bypassed), [`AskEndToEndIT`](../src/test/java/com/foliotrack/integration/AskEndToEndIT.java).
- **Rate limiter tests** ([`RateLimiterTest`](../src/test/java/com/foliotrack/security/RateLimiterTest.java), [`AuthRateLimiterTest`](../src/test/java/com/foliotrack/security/AuthRateLimiterTest.java), [`AskRateLimiterTest`](../src/test/java/com/foliotrack/security/AskRateLimiterTest.java)) drive a movable clock, so window resets and `Retry-After` values are exact without sleeping.
- **`SqlValidatorTest`** covers the deny-by-default AST walk. The positive cases accept every allowlisted function, cast type and clause, plus every few-shot example in `ask-sql-v2.txt` and `ask-sql-v3.txt`. The negative cases cover stacked statements, comments, quoting tricks, non-ASCII characters, other dialects' syntax, set-returning and admin functions, base tables and catalogs, CTEs, LATERAL, UNION, window functions, FILTER, FOR UPDATE, INTO, and size and nesting limits. One test feeds in constructs that are not on the allowlist, so a JSqlParser upgrade that adds new node types is caught.
- **Ask tests:** `AskServiceTest` (hostile generated SQL is never executed; the row and byte caps set `truncated`; the rate limit is checked first), `AskLoggingTest` (no question, SQL, row value, prompt or API key in any log line), `GeminiLlmClientTest` (a real local HTTP server: timeouts, 503 vs 502, a single retry).
- **Frontend tests** are described in [frontend.md](frontend.md).

## Older evidence, not re-run in Phase U7

These results were recorded in earlier phases and are kept for the record. They were **not** repeated for this document.

| Evidence | Recorded in | Result then |
|---|---|---|
| Flake loop: the 9 concurrency/isolation IT classes run in 10 separate Maven runs | Phase U3, PR #12 | 570 test executions, 0 failures |
| Flake loop: the 5 ask/isolation IT classes run 10 times | Phase U4, PR #13 | 530 test executions, 0 failures |
| Mutation checks on idempotency, V7 rounding, REPEATABLE READ, the instrument `FOR SHARE` | Phase U2, PR #11 | each mutation failed its test (details in [design-decisions.md](design-decisions.md)) |
| Mutation checks: user-row lock removed; snapshot after commit; basis rounded down; `app.user_id` left set | Phase U3, PR #12 | 20 of 20 SELLs filled against 10 shares; cash debited behind a 5xx; off by one cent; caught only when both `SET LOCAL` and the always-rollback were removed |
| Mutation checks on the ask path: function allowlist removed; expression and FROM-item `default -> reject` turned into accept; payload cap removed; the question logged | Phase U4, PR #13 | 29, 9, 9, 2 and 4 tests failed respectively |
| Real Gemini call latency | Phase U4, PR #13 | 23–42 s per call (the reason the read timeout is 60 s) |
| An unexplained frontend failure | Phase U6, PR #15 | one full `npm test` run failed with all 14 test files reporting no tests. The error text was not captured. It was never reproduced: the 9 runs after it passed. |

## Vitest worker start-up timeouts on a slow mount

In Phase U7, two runs of the frontend suite in the Node 22.24.0 container with the sources on a Windows bind mount each reported 13 files and 152 tests passed plus one error: `[vitest-pool]: Failed to start forks worker for test files …/axis.test.js`, caused by `Timeout waiting for worker to respond`. Those runs took about 110 s, mostly environment set-up. The same suite with the sources copied into the container's own filesystem passed all 14 files in 6 s. So the error was a worker that did not start in time, not a failing test. Whether the Phase U6 failure above had the same cause is not known, because its error text was not captured.
