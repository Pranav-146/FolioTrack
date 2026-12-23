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

Run on 2026-12-23 on the `feature/stabilization` branch (Phase U8), on Windows 11 with Docker Desktop.

**CI on the same commit** (`7d265d6`, pull request #25, [run 51310707341](https://github.com/Pranav-146/FolioTrack/actions/runs/51310707341), 2026-12-23): all four jobs passed.

| Job | Result |
|---|---|
| Backend tests and coverage (2 min 51 s) | 663 unit and controller tests and 132 integration tests, 0 failures, 0 errors, 0 skipped |
| Frontend tests, build and audit (30 s) | 206 tests in 17 files passed; `npm audit`: 0 vulnerabilities |
| SonarCloud analysis (51 s) | quality gate passed (see Coverage) |
| Docker images and API smoke test (1 min 32 s) | Newman: 48 requests, 184 assertions, 0 failures |

The local results follow.

| What | Result |
|---|---|
| Backend unit + controller tests (`./mvnw verify`, surefire) | 663 tests, 0 failures, 0 errors, 0 skipped (the whole `./mvnw verify` took 1 min 52 s) |
| Backend integration tests (same run, failsafe, PostgreSQL 16 via Testcontainers) | 132 tests, 0 failures, 0 errors, 0 skipped |
| Frontend tests, Node v22.20.0 on the Windows host (below the `.nvmrc` 22.24.0; not re-run in the Node 22.24.0 container) | 206 tests in 17 files, 0 failures |
| Frontend build (`npm run build`) | succeeds with no chunk-size warning: main chunk 262.72 kB (83.68 kB gzipped), dashboard chunk 423.24 kB (120.23 kB gzipped, the chart library), the other pages 2–7 kB each |
| `npm audit` | `found 0 vulnerabilities` |
| Newman, through nginx on a fresh compose stack | 48 requests, 184 assertions, 0 failures (5.2 s, no 429 responses) |
| Newman on an existing volume upgraded from `main` (`66607d0`) | 48 requests, 183 assertions, 0 failures (before the allocation weight was added) |
| Production mode on compose stacks | placeholder secrets keep the database down; an existing volume switched to production with `--live`, password rotation and an admin rotation (see [DEPLOYMENT.md](../DEPLOYMENT.md#production-mode)) |
| Trivy 0.77.0 on `docker save` tarballs | 0 findings in both images' OS packages; 6 in the app jar (5 advisories), none applicable (see the README, "Dependency advisories") |

**Running `npm test` from Git Bash on Windows** can fail with every test file reporting no tests and `Vitest failed to find the current suite` in `src/test/setup.js`. The same tree passed through `npx vitest run` and through `npm test` from PowerShell, so it is the shell, not the tests. This matches the unexplained Phase U6 failure below. Run the frontend suite from PowerShell or cmd.

## Coverage

These come from two different tools and are not comparable with each other.

**JaCoCo, local** (`./mvnw verify` above, backend `src/main` only):

| Report | Instruction | Line | Branch |
|---|---|---|---|
| Unit + integration merged (`target/site/jacoco`) | 96.8 % (7137/7373) | 96.1 % (1436/1495) | 85.1 % (572/672) |
| Unit tests only (`target/site/jacoco-unit`) | 94.1 % (6940/7373) | 92.5 % (1383/1495) | 83.8 % (563/672) |

**SonarCloud, `main` branch, Phase U7** (read from its public API at 2026-12-22 06:40 UTC; analysis of commit `8d75c0f` from 2026-12-22 06:30 UTC). It is fed the merged JaCoCo XML by CI:

| Metric | Value |
|---|---|
| Coverage (SonarCloud's combined line + branch figure) | 93.7 % |
| Line coverage | 96.9 % |
| Branch coverage | 86.7 % |
| Quality gate | Passed |
| Bugs / vulnerabilities / code smells / duplicated lines | 0 / 0 / 0 / 0.0 % |
| Reliability / security / maintainability ratings | A / A / A |

**SonarCloud, pull request #25, Phase U8.** This is the analysis of commit `7d265d6` at 2026-12-23 10:37 UTC, read from SonarCloud's public API at 10:40 UTC. "New code" means the pull request's changes against `main`.

| Metric | Value |
|---|---|
| Quality gate | Passed |
| Coverage, whole project (SonarCloud's combined line + branch figure) | 92.7 % |
| Line / branch coverage, whole project | 96.1 % / 85.1 % |
| Coverage on new code (gate threshold 80 %) | 88.9 % |
| Line / branch coverage on new code | 92.8 % / 80.2 % |
| New bugs / vulnerabilities / code smells / security hotspots | 0 / 0 / 0 / 0 |
| Duplicated lines on new code | 0.0 % |
| Reliability / security / maintainability rating on new code | A / A / A |

The Phase U7 SonarCloud figures above are for `main` and are kept for comparison. The frontend is outside both tools; its tests run in CI but their coverage is not measured.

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

## Older evidence, not re-run in Phase U8

These results were recorded in earlier phases and are kept for the record. They were **not** repeated for this document.

| Evidence | Recorded in | Result then |
|---|---|---|
| Frontend tests in the digest-pinned `node:22.24.0-alpine` image (the `.nvmrc` version) | Phase U7 | 156 tests in 14 files, 0 failures, 6 s |
| `scripts/concurrency-check.sh KO` | Phase U7 | PASS: 20 parallel BUYs → 14 FILLED, 6 REJECTED, cash never negative, 14 transactions; 10 parallel copies with one key → 1 order |
| `scripts/rollback-check.sh KO` | Phase U7 | PASS: forced failure on the `transactions` insert → HTTP 500 with cash, holding and order count unchanged, trigger removed; the same-key retry → 201 FILLED, one order |
| Flake loop: the 9 concurrency/isolation IT classes run in 10 separate Maven runs | Phase U3, PR #12 | 570 test executions, 0 failures |
| Flake loop: the 5 ask/isolation IT classes run 10 times | Phase U4, PR #13 | 530 test executions, 0 failures |
| Mutation checks on idempotency, V7 rounding, REPEATABLE READ, the instrument `FOR SHARE` | Phase U2, PR #11 | each mutation failed its test (details in [design-decisions.md](design-decisions.md)) |
| Mutation checks: user-row lock removed; snapshot after commit; basis rounded down; `app.user_id` left set | Phase U3, PR #12 | 20 of 20 SELLs filled against 10 shares; cash debited behind a 5xx; off by one cent; caught only when both `SET LOCAL` and the always-rollback were removed |
| Mutation checks on the ask path: function allowlist removed; expression and FROM-item `default -> reject` turned into accept; payload cap removed; the question logged | Phase U4, PR #13 | 29, 9, 9, 2 and 4 tests failed respectively |
| Real Gemini call latency | Phase U4, PR #13 | 23–42 s per call (the reason the read timeout is 60 s) |
| An unexplained frontend failure | Phase U6, PR #15 | one full `npm test` run failed with all 14 test files reporting no tests. The error text was not captured. It was never reproduced: the 9 runs after it passed. Phase U8 reproduced the same symptom with `npm test` from Git Bash (see above). |

## Vitest worker start-up timeouts on a slow mount

In Phase U7, two runs of the frontend suite in the Node 22.24.0 container with the sources on a Windows bind mount each reported 13 files and 152 tests passed plus one error: `[vitest-pool]: Failed to start forks worker for test files …/axis.test.js`, caused by `Timeout waiting for worker to respond`. Those runs took about 110 s, mostly environment set-up. The same suite with the sources copied into the container's own filesystem passed all 14 files in 6 s. So the error was a worker that did not start in time, not a failing test. Whether the Phase U6 failure above had the same cause is not known, because its error text was not captured.
