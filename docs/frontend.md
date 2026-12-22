# Frontend

A React 19 single-page app in [`frontend/`](../frontend/), built with Vite, Tailwind CSS 4, React Router and Recharts, and tested with Vitest and React Testing Library. It has no state library and no UI kit: one React context holds the session, and each page fetches its own data. A banner on every page says **"Simulated paper trading. No real money."**

| Route | Page |
|---|---|
| `/login`, `/register` | Log in or create an account (public) |
| `/` | Dashboard: cash, total value, unrealized and realized P&L, holdings with server totals, and the performance chart |
| `/trade` | Market order form and current prices |
| `/orders`, `/transactions` | Paginated history, 20 per page |
| `/instruments` | Instruments and prices. ADMINs also see a price editor on each row |
| `/ask` | Ask your portfolio |

## Money stays exact

The API sends money as JSON numbers, which `JSON.parse` would turn into binary floats. Some fields can't survive that, for example an 18-digit snapshot value (`NUMERIC(18,2)`). So [`parseApiJson`](../frontend/src/money/parseJson.js) reads every response as text and, before parsing, quotes the values of an explicit allowlist of money fields. Those fields arrive as their exact decimal strings in every browser.
- **One path for every browser.** There is no feature detection.
- **The allowlist is checked against the backend.** A contract test reads every `BigDecimal` field of the backend DTOs and fails if one is missing from the allowlist.
- **Formatting is pure string work.** [`format.js`](../frontend/src/money/format.js) uses fixed decimals: 2, or 4 for the average cost. It never rounds or does arithmetic.
- **Totals come from the server.**
- **The admin price is sent as validated decimal text,** never as a computed float.
- **The one `Number()` conversion is for the chart's pixel positions.** The chart's tooltips and its table show the exact strings.
- **A source-guard test enforces these rules.** It fails the build on `parseFloat`, `toFixed`, `Math.round` or stray `Number(` calls, and on any raw-HTML sink or web storage.

## Session


- **The JWT lives in memory only,** never in `localStorage` or a cookie. A page reload therefore logs you out: that is the tradeoff. A script injected later can't read a stored token, though one running during the session could still act. The app has no raw-HTML rendering at all, which keeps that risk small.
- **Any 401 ends the session** and returns you to the login page.
- **Logout** calls `POST /api/auth/logout`, which revokes every token of the account, and then clears memory. If that call fails, memory is still cleared, and the page says the session could not be revoked on the server and stays valid until it expires.

## Orders


- **Each new order gets a fresh `Idempotency-Key`.**
- **A retry reuses the key.** If the outcome is unknown (a network error or a 5xx), retrying the same order sends the same key, so the server replays the order instead of trading twice.
- **A definite answer discards the key.** That is a 200 or 201, or a 4xx. So does editing any field.
- **A REJECTED order is an outcome, not an error.** It is shown as such, with its reason.

## Chart

The chart comes only from `GET /api/me/portfolio/history`.
- **The header shows the window the server used.** It never implies all-time history.
- **It doesn't draw a line it doesn't have.** With 0 snapshots it shows an explanation; with 1 it shows the single value.
- **With 2 or more it draws a step line on a real time axis.** The value is constant between snapshots, so nothing is interpolated.
- **A truncated response is flagged.**
- **A table of every snapshot** serves as the text alternative.

## Ask


- **Answers and SQL are rendered as plain text.**
- **Error states:** a 429 shows a countdown from `Retry-After`. A 503 (assistant unavailable) and a 502 (unusable answer) get different messages, and truncated results are flagged.

## Admin price control

Hiding the editor from non-admins is a convenience only. The server enforces the ADMIN role and returns 403 to anyone else.

## Configuration

Nothing is hardcoded to a host, and the frontend holds no secrets.
- **Development:** the browser talks only to `:5173`, and Vite proxies `/api` to `VITE_DEV_API_TARGET` (default `http://localhost:8080`).
- **Production, same origin:** the frontend image (nginx) serves the built app and proxies `/api` to the API on the same origin, with no further config (see [DEPLOYMENT.md](../DEPLOYMENT.md)).
- **Production, separate origin:** build with `VITE_API_BASE_URL=https://api.example` and set `CORS_ALLOWED_ORIGIN` on the backend to the frontend's origin.

**Tests:** `npm test` (the count from the latest run is in [testing.md](testing.md)). They cover:
- the money parser, formatter and allowlist contract;
- the API client;
- the session: 401, logout and logout failure;
- the order key lifecycle;
- the chart states;
- admin visibility;
- the ask error states;
- the source guard.

They use a stubbed `fetch`, so no backend is needed.
