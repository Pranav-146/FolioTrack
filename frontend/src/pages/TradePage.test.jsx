import { screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { setAccessToken } from '../api.js'
import { authResponse, installFakeApi } from '../test/fakeApi.js'
import { logIn, renderApp } from '../test/renderApp.jsx'

const INSTRUMENTS_TEXT =
  '[{"symbol":"AAPL","name":"Apple Inc.","currentPrice":190.00,"updatedAt":"2026-12-20T10:00:00Z"},' +
  '{"symbol":"KO","name":"Coca-Cola","currentPrice":60.00,"updatedAt":"2026-12-20T10:00:00Z"}]'

const FILLED = '{"id":11,"symbol":"AAPL","side":"BUY","quantity":3,"priceAtExecution":190.00,"status":"FILLED",' +
  '"rejectionReason":null,"createdAt":"2026-12-20T10:01:00Z","realizedPnl":null}'
const REJECTED = '{"id":12,"symbol":"AAPL","side":"BUY","quantity":9999,"priceAtExecution":190.00,' +
  '"status":"REJECTED","rejectionReason":"Insufficient cash: need 1899810.00, have 100000.00",' +
  '"createdAt":"2026-12-20T10:02:00Z","realizedPnl":null}'
const SOLD = '{"id":13,"symbol":"KO","side":"SELL","quantity":2,"priceAtExecution":60.00,"status":"FILLED",' +
  '"rejectionReason":null,"createdAt":"2026-12-20T10:03:00Z","realizedPnl":-2.47}'

let api

beforeEach(() => {
  setAccessToken(null)
  api = installFakeApi({
    'POST /api/auth/login': { status: 200, body: authResponse() },
    'GET /api/instruments': { status: 200, body: INSTRUMENTS_TEXT },
    'POST /api/me/orders': { status: 201, body: FILLED },
  })
})

afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

async function openTrade() {
  const { user } = renderApp('/trade')
  await logIn(user, screen)
  await screen.findByRole('heading', { level: 1, name: 'Trade' })
  await screen.findByRole('option', { name: /AAPL/ })
  return user
}

async function fillOrder(user, { symbol = 'AAPL', side = 'BUY', quantity = '3' } = {}) {
  await user.selectOptions(screen.getByLabelText('Instrument'), symbol)
  await user.click(screen.getByRole('radio', { name: side === 'BUY' ? 'Buy' : 'Sell' }))
  const qty = screen.getByLabelText('Quantity')
  await user.clear(qty)
  await user.type(qty, quantity)
}

const submit = (user) => user.click(screen.getByRole('button', { name: /place order/i }))
const orderKeys = () => api.callsTo('POST /api/me/orders').map((c) => c.headers['Idempotency-Key'])

describe('placing an order', () => {
  it('sends the order with a fresh Idempotency-Key and shows the fill', async () => {
    const user = await openTrade()
    await fillOrder(user)
    await submit(user)

    const outcome = await screen.findByRole('status')
    expect(outcome).toHaveTextContent(/filled/i)
    expect(outcome).toHaveTextContent('Bought 3 AAPL at $190.00')
    const [call] = api.callsTo('POST /api/me/orders')
    expect(JSON.parse(call.body)).toEqual({ symbol: 'AAPL', side: 'BUY', quantity: 3 })
    expect(call.headers['Idempotency-Key']).toMatch(/^[0-9a-f-]{32,36}$/)
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })

  it('shows a sale with its realized P&L', async () => {
    api.on('POST /api/me/orders', { status: 201, body: SOLD })
    const user = await openTrade()
    await fillOrder(user, { symbol: 'KO', side: 'SELL', quantity: '2' })
    await submit(user)
    const outcome = await screen.findByRole('status')
    expect(outcome).toHaveTextContent('Sold 2 KO at $60.00')
    expect(outcome).toHaveTextContent('−$2.47')
  })

  // A rejection is a business outcome (the order is recorded), not an error
  it('shows a REJECTED order with its reason, distinct from an error', async () => {
    api.on('POST /api/me/orders', { status: 201, body: REJECTED })
    const user = await openTrade()
    await fillOrder(user, { quantity: '9999' })
    await submit(user)
    const outcome = await screen.findByRole('status')
    expect(outcome).toHaveTextContent(/rejected/i)
    expect(outcome).toHaveTextContent('Insufficient cash: need 1899810.00, have 100000.00')
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })

  it('disables the button while the order is in flight, so it is sent once', async () => {
    let release
    api.on('POST /api/me/orders', () => new Promise((resolve) => (release = resolve)))
    const user = await openTrade()
    await fillOrder(user)
    await submit(user)

    const button = screen.getByRole('button', { name: /placing/i })
    expect(button).toBeDisabled()
    await user.click(button)
    expect(api.callsTo('POST /api/me/orders')).toHaveLength(1)

    release({ status: 201, body: FILLED })
    expect(await screen.findByRole('status')).toHaveTextContent(/filled/i)
    expect(screen.getByRole('button', { name: /place order/i })).toBeEnabled()
  })
})

describe('the Idempotency-Key on retries', () => {
  it.each([
    ['no response arrived', { networkError: true }],
    ['the server failed', { status: 503, body: { status: 503, message: 'Service unavailable' } }],
  ])('reuses the same key when the retry follows a failure where %s', async (_, failure) => {
    api.on('POST /api/me/orders', failure)
    const user = await openTrade()
    await fillOrder(user)
    await submit(user)

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent(/safe to retry/i)

    api.on('POST /api/me/orders', { status: 201, body: FILLED })
    await user.click(within(alert).getByRole('button', { name: /retry/i }))
    expect(await screen.findByRole('status')).toHaveTextContent(/filled/i)

    const [first, second] = orderKeys()
    expect(second).toBe(first)
  })

  // U8: while the outcome is unknown the form is locked to the pending order; only "Retry" sends, with its key
  it('allows no new submission while the outcome is unknown, only the retry with the same key', async () => {
    api.on('POST /api/me/orders', { networkError: true })
    const user = await openTrade()
    await fillOrder(user)
    await submit(user)
    await screen.findByRole('alert')
    expect(screen.getByRole('button', { name: /place order/i })).toBeDisabled()
    await user.click(screen.getByRole('button', { name: 'Retry this order' }))
    await waitFor(() => expect(orderKeys()).toHaveLength(2))
    expect(orderKeys()[1]).toBe(orderKeys()[0])
  })

  // The server answers a replay with the original order (200, or 201 for the first execution): both are a final
  // answer, so the key is done with and the next order gets a new one
  it.each([200, 201])('treats a %i on the retry as the final answer and then starts a new key', async (status) => {
    api.on('POST /api/me/orders', { networkError: true })
    const user = await openTrade()
    await fillOrder(user)
    await submit(user)
    await screen.findByRole('alert')

    api.on('POST /api/me/orders', { status, body: FILLED })
    await user.click(screen.getByRole('button', { name: /retry/i }))
    expect(await screen.findByRole('status')).toHaveTextContent('Bought 3 AAPL at $190.00')
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()

    await submit(user)
    await waitFor(() => expect(orderKeys()).toHaveLength(3))
    const [first, retry, next] = orderKeys()
    expect(retry).toBe(first)
    expect(next).not.toBe(first)
  })

  it('uses a new key for every new order', async () => {
    const user = await openTrade()
    await fillOrder(user)
    await submit(user)
    await screen.findByRole('status')
    await submit(user)
    await waitFor(() => expect(orderKeys()).toHaveLength(2))
    expect(orderKeys()[1]).not.toBe(orderKeys()[0])
  })

  // U8: changing the order first needs an explicit, confirmed discard of the unresolved one
  it('uses a new key when the order is changed after a discarded failure', async () => {
    vi.spyOn(window, 'confirm').mockReturnValue(true)
    api.on('POST /api/me/orders', { networkError: true })
    const user = await openTrade()
    await fillOrder(user)
    await submit(user)
    await screen.findByRole('alert')
    await user.click(screen.getByRole('button', { name: 'Discard this order' }))

    await fillOrder(user, { quantity: '4' })
    await submit(user)
    await waitFor(() => expect(orderKeys()).toHaveLength(2))
    expect(orderKeys()[1]).not.toBe(orderKeys()[0])
  })

  // A 4xx is a definite "no": nothing was placed, so a retry would be a new attempt with a new key
  it('drops the key after a definite refusal and offers no retry', async () => {
    api.on('POST /api/me/orders', {
      status: 400,
      body: { status: 400, message: 'Validation failed', fieldErrors: [{ field: 'quantity', message: 'must be greater than 0' }] },
    })
    const user = await openTrade()
    await fillOrder(user)
    await submit(user)
    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('quantity: must be greater than 0')
    expect(within(alert).queryByRole('button', { name: /retry/i })).not.toBeInTheDocument()

    await submit(user)
    await waitFor(() => expect(orderKeys()).toHaveLength(2))
    expect(orderKeys()[1]).not.toBe(orderKeys()[0])
  })
})

describe('the trade page', () => {
  it('lists current simulated prices', async () => {
    await openTrade()
    const prices = screen.getByRole('table', { name: /current prices/i })
    expect(within(prices).getByRole('row', { name: /AAPL/ })).toHaveTextContent('$190.00')
  })

  it('explains when the instruments cannot be loaded', async () => {
    api.on('GET /api/instruments', { status: 500, body: { status: 500, message: 'Down' } })
    const { user } = renderApp('/trade')
    await logIn(user, screen)
    expect(await screen.findByRole('alert')).toHaveTextContent('Down')
    expect(screen.getByRole('button', { name: /place order/i })).toBeDisabled()
  })
})
