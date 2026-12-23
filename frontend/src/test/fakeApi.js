import { vi } from 'vitest'

// A fake backend behind the real api.js: tests register answers per "METHOD /path" (query string ignored) and
// inspect what the app actually sent. An answer is {status, body, headers} or a function of the request returning
// one (or a promise of one, to hold a request in flight). Unregistered routes answer 404 so a forgotten stub is
// visible instead of hanging.
export function installFakeApi(routes = {}) {
  const calls = []
  const handlers = { ...routes }

  const fetchMock = vi.fn(async (url, options = {}) => {
    const method = options.method ?? 'GET'
    const [path, query = ''] = url.split('?')
    const call = { method, path, query, headers: options.headers ?? {}, body: options.body }
    calls.push(call)
    const handler = handlers[`${method} ${path}`]
    let answer = typeof handler === 'function' ? await handler(call) : handler
    answer ??= { status: 404, body: { status: 404, message: `No fake for ${method} ${path}` } }
    if (answer.networkError) throw new TypeError('Failed to fetch')
    const { status = 200, body = null, headers = {} } = answer
    // The status line and headers arrived, then the connection dropped before the body was complete
    if (answer.brokenBody) {
      return {
        ok: status >= 200 && status < 300,
        status,
        headers: new Headers(headers),
        text: () => Promise.reject(new TypeError('network error')),
      }
    }
    const text = body === null ? null : typeof body === 'string' ? body : JSON.stringify(body)
    return new Response(status === 204 ? null : text, { status, headers })
  })
  vi.stubGlobal('fetch', fetchMock)

  return {
    calls,
    on(route, answer) {
      handlers[route] = answer
    },
    callsTo(route) {
      return calls.filter((c) => `${c.method} ${c.path}` === route)
    },
  }
}

export const USER = { id: 7, name: 'Dana Demo', email: 'dana@example.com', role: 'USER' }
export const OTHER_USER = { id: 8, name: 'Omar Other', email: 'omar@example.com', role: 'USER' }
export const ADMIN = { id: 1, name: 'Ada Admin', email: 'admin@example.com', role: 'ADMIN' }

export function authResponse(user = USER, token = 'token-1') {
  return { accessToken: token, tokenType: 'Bearer', expiresAt: '2026-12-21T12:30:00Z', user }
}

// Money exactly as the backend writes it: JSON numbers with their scale. Built as text so the scale survives.
export const EMPTY_PORTFOLIO_TEXT =
  '{"userId":7,"name":"Dana Demo","cashBalance":100000.00,"holdings":[],"totalMarketValue":0.00,' +
  '"totalCostBasis":0.00,"totalUnrealizedPnl":0.00,"totalValue":100000.00,"totalRealizedPnl":0.00,"cashWeightPercent":100.00}'

export const EMPTY_HISTORY = { from: '2026-11-20T12:00:00Z', to: '2026-12-20T12:00:00Z', truncated: false, points: [] }
