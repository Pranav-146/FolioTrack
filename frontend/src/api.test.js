import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  ApiRequestError,
  ask,
  getInstruments,
  getOrders,
  getPortfolio,
  getPortfolioHistory,
  getTransactions,
  login,
  logout,
  placeOrder,
  register,
  setAccessToken,
  setUnauthorizedHandler,
  updateInstrumentPrice,
} from './api.js'

// fetch is replaced by a mock that answers with whatever the test queues; calls are inspected afterwards
let fetchMock

function reply(status, body = null, headers = {}) {
  const text = body === null ? '' : typeof body === 'string' ? body : JSON.stringify(body)
  fetchMock.mockResolvedValueOnce(new Response(status === 204 ? null : text, { status, headers }))
}

function lastCall() {
  const [url, options] = fetchMock.mock.calls.at(-1)
  return { url, options, headers: options.headers }
}

beforeEach(() => {
  fetchMock = vi.fn()
  vi.stubGlobal('fetch', fetchMock)
  setAccessToken(null)
  setUnauthorizedHandler(() => {})
})

afterEach(() => vi.unstubAllGlobals())

describe('requests', () => {
  // Same origin by default: in dev the Vite proxy forwards /api to the backend, so no host is hardcoded
  it('uses relative URLs', async () => {
    reply(200, [])
    await getInstruments()
    expect(lastCall().url).toBe('/api/instruments')
  })

  it('sends the token once logged in', async () => {
    setAccessToken('tok-1')
    reply(200, {})
    await getPortfolio()
    expect(lastCall().headers.Authorization).toBe('Bearer tok-1')
  })

  it('sends no token when there is none, and never to login or register', async () => {
    reply(200, {})
    await getPortfolio()
    expect(lastCall().headers.Authorization).toBeUndefined()

    setAccessToken('tok-1')
    reply(200, { accessToken: 'x' })
    await login('a@example.com', 'pw')
    expect(lastCall().headers.Authorization).toBeUndefined()
    reply(201, { accessToken: 'x' })
    await register('A', 'a@example.com', 'password1')
    expect(lastCall().headers.Authorization).toBeUndefined()
  })

  it('sends logout with the token and accepts 204', async () => {
    setAccessToken('tok-1')
    reply(204)
    await expect(logout()).resolves.toBeNull()
    expect(lastCall()).toMatchObject({ url: '/api/auth/logout', options: { method: 'POST' } })
    expect(lastCall().headers.Authorization).toBe('Bearer tok-1')
  })

  it('places an order with its Idempotency-Key header and a JSON body', async () => {
    reply(201, { id: 1, status: 'FILLED' })
    await placeOrder({ symbol: 'AAPL', side: 'BUY', quantity: 3 }, 'key-123')
    const { url, options, headers } = lastCall()
    expect(url).toBe('/api/me/orders')
    expect(options.method).toBe('POST')
    expect(headers['Idempotency-Key']).toBe('key-123')
    expect(JSON.parse(options.body)).toEqual({ symbol: 'AAPL', side: 'BUY', quantity: 3 })
  })

  it('asks pages of orders and transactions', async () => {
    reply(200, { content: [] })
    await getOrders(2, 20)
    expect(lastCall().url).toBe('/api/me/orders?page=2&size=20')
    reply(200, { content: [] })
    await getTransactions(0, 50)
    expect(lastCall().url).toBe('/api/me/transactions?page=0&size=50')
  })

  it('asks history with the window only when one is given', async () => {
    reply(200, { points: [] })
    await getPortfolioHistory()
    expect(lastCall().url).toBe('/api/me/portfolio/history')
    reply(200, { points: [] })
    await getPortfolioHistory({ from: '2026-12-01T00:00:00Z', to: '2026-12-20T00:00:00Z' })
    expect(lastCall().url).toBe(
      '/api/me/portfolio/history?from=2026-12-01T00%3A00%3A00Z&to=2026-12-20T00%3A00%3A00Z',
    )
  })

  it('posts the question to ask', async () => {
    reply(200, { answer: 'hi' })
    await ask('How much cash?')
    expect(JSON.parse(lastCall().options.body)).toEqual({ question: 'How much cash?' })
  })
})

describe('the admin price update', () => {
  // The price goes out as the exact decimal text the admin typed, never via a JS float
  it('sends the typed text as an exact JSON number', async () => {
    reply(200, { symbol: 'AAPL' })
    await updateInstrumentPrice('AAPL', '9999999999.99')
    const { url, options } = lastCall()
    expect(url).toBe('/api/instruments/AAPL/price')
    expect(options.method).toBe('PUT')
    expect(options.body).toBe('{"price":9999999999.99}')
  })

  it('encodes the symbol in the path', async () => {
    reply(200, {})
    await updateInstrumentPrice('BRK/B', '1.5')
    expect(lastCall().url).toBe('/api/instruments/BRK%2FB/price')
  })

  it.each(['', '1.234', '1e3', '-1', '12345678901', '1,000', ' 5', '.5', '5.'])(
    'refuses %j without calling the server',
    async (text) => {
      await expect(updateInstrumentPrice('AAPL', text)).rejects.toThrow(/price/i)
      expect(fetchMock).not.toHaveBeenCalled()
    },
  )
})

describe('responses', () => {
  it('keeps money exact', async () => {
    reply(200, '{"cashBalance":100000.00,"totalValue":12345678901234567.89,"holdings":[]}')
    const portfolio = await getPortfolio()
    expect(portfolio.cashBalance).toBe('100000.00')
    expect(portfolio.totalValue).toBe('12345678901234567.89')
  })

  it('turns an API error into an ApiRequestError with the server message and field errors', async () => {
    reply(400, { status: 400, message: 'Validation failed', fieldErrors: [{ field: 'quantity', message: 'must be > 0' }] })
    const error = await placeOrder({}, 'k').catch((e) => e)
    expect(error).toBeInstanceOf(ApiRequestError)
    expect(error).toMatchObject({ status: 400, message: 'Validation failed' })
    expect(error.fieldErrors).toEqual([{ field: 'quantity', message: 'must be > 0' }])
  })

  it('carries Retry-After seconds on a 429', async () => {
    reply(429, { status: 429, message: 'Too many attempts.' }, { 'Retry-After': '42' })
    const error = await ask('q').catch((e) => e)
    expect(error).toMatchObject({ status: 429, retryAfterSeconds: 42 })
  })

  it('has no Retry-After when the header is missing or not whole seconds', async () => {
    reply(429, { status: 429, message: 'x' })
    expect((await ask('q').catch((e) => e)).retryAfterSeconds).toBeNull()
    reply(429, { status: 429, message: 'x' }, { 'Retry-After': 'Wed, 21 Oct 2026 07:28:00 GMT' })
    expect((await ask('q').catch((e) => e)).retryAfterSeconds).toBeNull()
  })

  it.each([503, 502])('keeps the status of a %i so the UI can tell them apart', async (status) => {
    reply(status, { status, message: 'from server' })
    await expect(ask('q')).rejects.toMatchObject({ status, message: 'from server' })
  })

  it('explains a non-JSON error body instead of crashing', async () => {
    reply(502, '<html>Bad gateway</html>')
    await expect(getPortfolio()).rejects.toMatchObject({ status: 502, message: 'Request failed with HTTP 502' })
  })

  it('reports status 0 when no response arrived at all', async () => {
    fetchMock.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    await expect(getPortfolio()).rejects.toMatchObject({ status: 0, message: expect.stringMatching(/reach the API/) })
  })
})

// A response whose status line and headers arrived but whose body did not (the connection dropped mid-body)
function replyWithBrokenBody(status) {
  fetchMock.mockResolvedValueOnce({
    ok: status >= 200 && status < 300,
    status,
    headers: new Headers(),
    text: () => Promise.reject(new TypeError('network error')),
  })
}

const ORDER_TEXT = '{"id":11,"symbol":"AAPL","side":"BUY","quantity":3,"priceAtExecution":190.00,"status":"FILLED"}'

// U8 regression: an order whose answer could not be read must never look like "not placed"
describe('order outcomes', () => {
  const ORDER = { symbol: 'AAPL', side: 'BUY', quantity: 3 }

  it('accepts a complete order answer', async () => {
    reply(201, ORDER_TEXT)
    await expect(placeOrder(ORDER, 'k')).resolves.toMatchObject({ id: 11, status: 'FILLED' })
  })

  it('marks a 2xx whose body was cut off as an unknown outcome, keeping the status', async () => {
    replyWithBrokenBody(201)
    const error = await placeOrder(ORDER, 'k').catch((e) => e)
    expect(error).toBeInstanceOf(ApiRequestError)
    expect(error).toMatchObject({ status: 201, outcomeUnknown: true })
  })

  it.each([
    ['malformed JSON', '{"id":11,"status":"FIL'],
    ['an empty body', ''],
    ['JSON that is not an order', '{"hello":"world"}'],
    ['an order without an id', '{"status":"FILLED"}'],
    ['an order with an unknown status', '{"id":11,"status":"PENDING"}'],
    ['a JSON array', '[{"id":11,"status":"FILLED"}]'],
    ['JSON null', 'null'],
  ])('marks a 201 with %s as an unknown outcome', async (_, text) => {
    reply(201, text)
    const error = await placeOrder(ORDER, 'k').catch((e) => e)
    expect(error).toBeInstanceOf(ApiRequestError)
    expect(error).toMatchObject({ status: 201, outcomeUnknown: true })
  })

  it.each([
    ['no response', () => fetchMock.mockRejectedValueOnce(new TypeError('Failed to fetch'))],
    ['a 500', () => reply(500, { status: 500, message: 'Boom' })],
    ['a 503 with a cut-off body', () => replyWithBrokenBody(503)],
  ])('marks %s as an unknown outcome', async (_, answer) => {
    answer()
    await expect(placeOrder(ORDER, 'k')).rejects.toMatchObject({ outcomeUnknown: true })
  })

  it.each([400, 401, 404, 422])('marks a %i as a definite answer, even when its body is cut off', async (status) => {
    reply(status, { status, message: 'No' })
    await expect(placeOrder(ORDER, 'k')).rejects.toMatchObject({ status, outcomeUnknown: false, message: 'No' })
    replyWithBrokenBody(status)
    await expect(placeOrder(ORDER, 'k')).rejects.toMatchObject({ status, outcomeUnknown: false })
  })

  // Other calls keep their behaviour: a GET may answer with an empty body
  it('still lets other calls return null for an empty 2xx', async () => {
    reply(200, '')
    await expect(getPortfolio()).resolves.toBeNull()
  })

  it('turns a cut-off body on any call into an ApiRequestError instead of a raw TypeError', async () => {
    replyWithBrokenBody(200)
    await expect(getPortfolio()).rejects.toBeInstanceOf(ApiRequestError)
  })
})

describe('a 401', () => {
  it('ends the session when an authenticated call is refused', async () => {
    const onUnauthorized = vi.fn()
    setUnauthorizedHandler(onUnauthorized)
    setAccessToken('expired')
    reply(401, { status: 401, message: 'Authentication required' })
    await expect(getPortfolio()).rejects.toMatchObject({ status: 401 })
    expect(onUnauthorized).toHaveBeenCalledTimes(1)
  })

  it('is only "wrong credentials" on login', async () => {
    const onUnauthorized = vi.fn()
    setUnauthorizedHandler(onUnauthorized)
    reply(401, { status: 401, message: 'Invalid email or password' })
    await expect(login('a@example.com', 'bad')).rejects.toMatchObject({ status: 401 })
    expect(onUnauthorized).not.toHaveBeenCalled()
  })
})
