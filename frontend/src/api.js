// Thin fetch wrapper for the FolioTrack API. Every failure becomes an ApiRequestError built from the
// backend's ApiError JSON ({status, error, message, path, fieldErrors}), so components handle errors one way.
const API_BASE = import.meta.env.VITE_API_BASE_URL ?? 'http://localhost:8080'

export class ApiRequestError extends Error {
  constructor(status, message, fieldErrors = []) {
    super(message)
    this.status = status
    this.fieldErrors = fieldErrors
  }
}

// The access token lives in memory only, so a page reload logs the user out. That is deliberate for now:
// nothing persistent for an injected script to read. Phase 5 revisits storage along with the UI redesign.
let accessToken = null
let onUnauthorized = () => {}

export function setAccessToken(token) {
  accessToken = token
}

// App registers a callback that logs out when an authenticated call comes back 401 (expired or invalid token)
export function setUnauthorizedHandler(handler) {
  onUnauthorized = handler
}

async function request(path, options = {}) {
  const headers = { 'Content-Type': 'application/json', ...options.headers }
  // Login and register hand out tokens, so they never get one (a stale token there would only cause trouble).
  // Everything else, logout included, sends it.
  const isTokenRequest = path === '/api/auth/login' || path === '/api/auth/register'
  if (accessToken && !isTokenRequest) headers.Authorization = `Bearer ${accessToken}`

  let response
  try {
    response = await fetch(API_BASE + path, { ...options, headers })
  } catch {
    // fetch only rejects when no response arrived at all (server down, CORS blocked, offline)
    throw new ApiRequestError(0, `Cannot reach the API at ${API_BASE}. Is the backend running?`)
  }

  if (response.ok) {
    // 204 No Content (logout) has no body to parse
    return response.status === 204 ? null : response.json()
  }

  // Not every failure comes from our handler (e.g. a proxy's HTML error page), so parse defensively
  const body = await response.json().catch(() => null)
  const error = new ApiRequestError(
    response.status,
    body?.message ?? `Request failed with HTTP ${response.status}`,
    body?.fieldErrors ?? [],
  )
  // A 401 from login is just "wrong password"; from anything else it means the session is over
  if (response.status === 401 && !isTokenRequest) onUnauthorized()
  throw error
}

export function login(email, password) {
  return request('/api/auth/login', { method: 'POST', body: JSON.stringify({ email, password }) })
}

export function register(name, email, password) {
  return request('/api/auth/register', { method: 'POST', body: JSON.stringify({ name, email, password }) })
}

// Revokes the token on the server (every token of this user, in fact), so a copy of it can't be reused
export function logout() {
  return request('/api/auth/logout', { method: 'POST' })
}

// No user id anywhere below: the backend takes the user from the token
export function getPortfolio() {
  return request('/api/me/portfolio')
}

// One key per order the user means to place. Sending the same order again with the SAME key (a retry after a
// timeout) can never execute it twice: the server answers with the order it already has. The form makes a new key
// for every submit, so two deliberate identical orders are still two orders.
export function newIdempotencyKey() {
  if (globalThis.crypto?.randomUUID) return crypto.randomUUID()
  // randomUUID only exists in secure contexts (https or localhost); getRandomValues works everywhere
  return Array.from(crypto.getRandomValues(new Uint8Array(16)), (b) => b.toString(16).padStart(2, '0')).join('')
}

export function placeOrder(order, idempotencyKey) {
  return request('/api/me/orders', {
    method: 'POST',
    headers: { 'Idempotency-Key': idempotencyKey },
    body: JSON.stringify(order),
  })
}

export function ask(question) {
  return request('/api/me/ask', { method: 'POST', body: JSON.stringify({ question }) })
}
