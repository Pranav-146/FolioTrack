// Thin fetch wrapper for the FolioTrack API. Every failure becomes an ApiRequestError built from the backend's
// ApiError JSON ({status, error, message, path, fieldErrors}), so pages handle errors one way.
import { parseApiJson } from './money/parseJson.js'

// Same origin by default: in dev, Vite proxies /api to the backend (vite.config.js), so the browser never needs the
// backend's address. A deployment that serves the API from another origin sets VITE_API_BASE_URL at build time
// (and lists the frontend's origin in the backend's CORS_ALLOWED_ORIGIN).
const API_BASE = import.meta.env.VITE_API_BASE_URL ?? ''

export class ApiRequestError extends Error {
  constructor(status, message, { fieldErrors = [], retryAfterSeconds = null, outcomeUnknown = false } = {}) {
    super(message)
    this.status = status
    this.fieldErrors = fieldErrors
    // From a 429's Retry-After header, in whole seconds; null when absent
    this.retryAfterSeconds = retryAfterSeconds
    // True when this error does not tell whether the server carried the request out: no response at all, a 5xx, or
    // a 2xx whose body was cut off, unreadable or not the expected shape. For an order this means "it may have been
    // placed". Callers decide from this flag, never from the status alone (a 201 can be an unknown outcome too).
    this.outcomeUnknown = outcomeUnknown
  }
}

// The access token lives in this module's memory only: never localStorage or sessionStorage (the source guard test
// enforces that). A page reload therefore logs the user out; in exchange, an injected script finds no stored token
// to steal and reuse later.
let accessToken = null
let onUnauthorized = () => {}

export function setAccessToken(token) {
  accessToken = token
}

// The auth provider registers a callback that ends the session when an authenticated call comes back 401
export function setUnauthorizedHandler(handler) {
  onUnauthorized = handler
}

const TOKEN_REQUESTS = new Set(['/api/auth/login', '/api/auth/register'])

// Retry-After is sent as whole seconds by this API; the HTTP-date form isn't used, so anything else is ignored
function retryAfterSeconds(response) {
  const value = response.headers.get('Retry-After')
  return value && /^\d{1,6}$/.test(value.trim()) ? Number(value.trim()) : null
}

const CUT_OFF = 'The connection was lost before the response was complete.'
const UNREADABLE = 'The server answered, but the answer could not be read.'

// `expect`, when given, checks the parsed body of a 2xx (null for an empty one): a body it refuses is an unknown
// outcome, just like a body that could not be read or parsed.
async function request(path, { method = 'GET', body, headers = {}, expect } = {}) {
  const allHeaders = { Accept: 'application/json', ...headers }
  if (body !== undefined) allHeaders['Content-Type'] = 'application/json'
  // Login and register hand out tokens, so they never get one (a stale token there would only cause trouble).
  // Everything else, logout included, sends it.
  const isTokenRequest = TOKEN_REQUESTS.has(path)
  if (accessToken && !isTokenRequest) allHeaders.Authorization = `Bearer ${accessToken}`

  let response
  try {
    // A string body is sent exactly as given (the price update builds its own exact JSON); objects are serialised
    const payload = body === undefined || typeof body === 'string' ? body : JSON.stringify(body)
    response = await fetch(API_BASE + path, { method, headers: allHeaders, body: payload })
  } catch {
    // fetch only rejects when no response arrived (server down, proxy down, offline), or when the connection failed
    // before one did, so the request may or may not have reached the server
    throw new ApiRequestError(0, 'Cannot reach the API. Is the backend running?', { outcomeUnknown: true })
  }

  // Reading the body is network I/O too: the status line can arrive and the connection drop mid-body.
  // Read as text and parse ourselves, so money fields stay exact decimal strings (see money/parseJson.js)
  let text = ''
  let cutOff = false
  try {
    text = response.status === 204 ? '' : await response.text()
  } catch {
    cutOff = true
  }

  if (response.ok) {
    // A 2xx means the server did the work, but if its answer can't be read we don't know WHAT it did
    if (cutOff) throw new ApiRequestError(response.status, CUT_OFF, { outcomeUnknown: true })
    let data
    try {
      data = text ? parseApiJson(text) : null
    } catch {
      throw new ApiRequestError(response.status, UNREADABLE, { outcomeUnknown: true })
    }
    if (expect && !expect(data)) throw new ApiRequestError(response.status, UNREADABLE, { outcomeUnknown: true })
    return data
  }

  // Not every failure comes from our handler (e.g. a proxy's HTML error page, or a body cut off), so parse
  // defensively. The status is still the server's answer.
  let errorBody = null
  try {
    errorBody = text ? parseApiJson(text) : null
  } catch {
    errorBody = null
  }
  const error = new ApiRequestError(response.status, errorBody?.message ?? `Request failed with HTTP ${response.status}`, {
    fieldErrors: errorBody?.fieldErrors ?? [],
    retryAfterSeconds: retryAfterSeconds(response),
    // A 5xx may come after the work was done (the commit succeeded, then something failed), or from a proxy that
    // gave up waiting. A 4xx is a refusal of THIS request.
    outcomeUnknown: response.status >= 500,
  })
  // A 401 from login is just "wrong password"; from anything else it means the session is over
  if (response.status === 401 && !isTokenRequest) onUnauthorized()
  throw error
}

export function login(email, password) {
  return request('/api/auth/login', { method: 'POST', body: { email, password } })
}

export function register(name, email, password) {
  return request('/api/auth/register', { method: 'POST', body: { name, email, password } })
}

// Revokes the token on the server (every token of this user, in fact), so a copy of it can't be reused
export function logout() {
  return request('/api/auth/logout', { method: 'POST' })
}

// No user id anywhere below: the backend takes the user from the token
export function getPortfolio() {
  return request('/api/me/portfolio')
}

// from/to are ISO-8601 instants; left out, the server uses its default window (the last 30 days) and says which
// window it used in the response
export function getPortfolioHistory({ from, to } = {}) {
  const params = new URLSearchParams()
  if (from) params.set('from', from)
  if (to) params.set('to', to)
  const query = params.toString()
  return request(`/api/me/portfolio/history${query ? `?${query}` : ''}`)
}

export function getOrders(page = 0, size = 20) {
  return request(`/api/me/orders?page=${page}&size=${size}`)
}

export function getTransactions(page = 0, size = 20) {
  return request(`/api/me/transactions?page=${page}&size=${size}`)
}

export function getInstruments() {
  return request('/api/instruments')
}

// The same limits as the server's @Digits(integer = 10, fraction = 2): up to 10 whole digits and up to 2 decimals.
// (The server also requires at least 0.01.)
export const PRICE_TEXT = /^\d{1,10}(\.\d{1,2})?$/

// ADMIN only: the server answers 403 to anyone else, whatever the UI shows. The price is sent as the exact decimal
// text the admin typed, spliced into the JSON as a number literal ({"price":123.45}), the same shape the Postman
// collection sends. No JS float is ever made from it, and the text is validated first so nothing else can be
// spliced in.
export async function updateInstrumentPrice(symbol, priceText) {
  if (!PRICE_TEXT.test(priceText)) {
    throw new ApiRequestError(400, 'Enter a price such as 123.45 (up to 10 digits and 2 decimals)')
  }
  return request(`/api/instruments/${encodeURIComponent(symbol)}/price`, {
    method: 'PUT',
    body: `{"price":${priceText}}`,
  })
}

// One key per order the user means to place. Sending the same order again with the SAME key (a retry after a
// network failure) can never execute it twice: the server answers with the order it already has.
export function newIdempotencyKey() {
  if (globalThis.crypto?.randomUUID) return crypto.randomUUID()
  // randomUUID only exists in secure contexts (https or localhost); getRandomValues works everywhere
  return Array.from(crypto.getRandomValues(new Uint8Array(16)), (b) => b.toString(16).padStart(2, '0')).join('')
}

// What every answer to an order placement looks like: the order itself, filled or rejected. Anything else (an
// empty body, a proxy's page, some other JSON) does not say what happened to the order.
function isOrder(data) {
  return (
    data !== null &&
    typeof data === 'object' &&
    !Array.isArray(data) &&
    Number.isSafeInteger(data.id) &&
    data.id > 0 &&
    (data.status === 'FILLED' || data.status === 'REJECTED')
  )
}

export function placeOrder(order, idempotencyKey) {
  return request('/api/me/orders', {
    method: 'POST',
    headers: { 'Idempotency-Key': idempotencyKey },
    body: order,
    expect: isOrder,
  })
}

export function ask(question) {
  return request('/api/me/ask', { method: 'POST', body: { question } })
}
