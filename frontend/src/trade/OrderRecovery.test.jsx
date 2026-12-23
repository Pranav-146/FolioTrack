import { fireEvent, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { setAccessToken } from '../api.js'
import { authResponse, installFakeApi, OTHER_USER, USER } from '../test/fakeApi.js'
import { logIn, renderApp } from '../test/renderApp.jsx'

// Phase U8 regression tests: an order whose outcome is unknown must keep its Idempotency-Key and payload until the
// user resolves it, and must never be presented as "not placed".

const INSTRUMENTS_TEXT =
  '[{"symbol":"AAPL","name":"Apple Inc.","currentPrice":190.00,"updatedAt":"2026-12-20T10:00:00Z"},' +
  '{"symbol":"KO","name":"Coca-Cola","currentPrice":60.00,"updatedAt":"2026-12-20T10:00:00Z"}]'
const FILLED = '{"id":11,"symbol":"AAPL","side":"BUY","quantity":3,"priceAtExecution":190.00,"status":"FILLED",' +
  '"rejectionReason":null,"createdAt":"2026-12-20T10:01:00Z","realizedPnl":null}'
const EMPTY_PAGE = { content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 }

let api

beforeEach(() => {
  setAccessToken(null)
  api = installFakeApi({
    'POST /api/auth/login': { status: 200, body: authResponse() },
    'POST /api/auth/logout': { status: 204 },
    'GET /api/instruments': { status: 200, body: INSTRUMENTS_TEXT },
    'GET /api/me/orders': { status: 200, body: EMPTY_PAGE },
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

async function fillOrder(user, { symbol = 'AAPL', quantity = '3' } = {}) {
  await user.selectOptions(screen.getByLabelText('Instrument'), symbol)
  await user.click(screen.getByRole('radio', { name: 'Buy' }))
  const qty = screen.getByLabelText('Quantity')
  await user.clear(qty)
  await user.type(qty, quantity)
}

const submit = (user) => user.click(screen.getByRole('button', { name: /place order/i }))
const orderCalls = () => api.callsTo('POST /api/me/orders')
const orderKeys = () => orderCalls().map((c) => c.headers['Idempotency-Key'])
const inputs = () => [
  screen.getByLabelText('Instrument'),
  screen.getByRole('radio', { name: 'Buy' }),
  screen.getByRole('radio', { name: 'Sell' }),
  screen.getByLabelText('Quantity'),
]

async function placeWithUnknownOutcome(user, failure = { status: 201, brokenBody: true }) {
  api.on('POST /api/me/orders', failure)
  await fillOrder(user)
  await submit(user)
  return screen.findByRole('alert')
}

async function navigate(user, name) {
  await user.click(within(screen.getByRole('navigation', { name: 'Main' })).getByRole('link', { name }))
}

describe('an answer that cannot be read is an unknown outcome', () => {
  it.each([
    ['a 201 whose body was cut off', { status: 201, brokenBody: true }],
    ['a 201 with malformed JSON', { status: 201, body: '{"id":11,"stat' }],
    ['a 201 with an empty body', { status: 201, body: '' }],
    ['a 201 with JSON that is not an order', { status: 201, body: '{"ok":true}' }],
    ['a 200 replay whose body was cut off', { status: 200, brokenBody: true }],
  ])('%s: says the outcome is unknown and retries with the same key and payload', async (_, failure) => {
    const user = await openTrade()
    const alert = await placeWithUnknownOutcome(user, failure)
    expect(alert).toHaveTextContent(/outcome is unknown/i)
    expect(alert).toHaveTextContent(/safe to retry/i)
    expect(screen.queryByText(/was not placed/i)).not.toBeInTheDocument()

    api.on('POST /api/me/orders', { status: 200, body: FILLED })
    await user.click(within(alert).getByRole('button', { name: 'Retry this order' }))
    expect(await screen.findByRole('status')).toHaveTextContent('Bought 3 AAPL at $190.00')

    const [first, retry] = orderCalls()
    expect(retry.headers['Idempotency-Key']).toBe(first.headers['Idempotency-Key'])
    expect(retry.body).toBe(first.body)
  })
})

describe('inputs are locked', () => {
  it('while the order is being sent', async () => {
    let release
    api.on('POST /api/me/orders', () => new Promise((resolve) => (release = resolve)))
    const user = await openTrade()
    await fillOrder(user)
    await submit(user)
    for (const field of inputs()) expect(field).toBeDisabled()
    release({ status: 201, body: FILLED })
    await screen.findByRole('status')
    for (const field of inputs()) expect(field).toBeEnabled()
  })

  it('sends one request when the form is submitted twice at once', async () => {
    let release
    api.on('POST /api/me/orders', () => new Promise((resolve) => (release = resolve)))
    const user = await openTrade()
    await fillOrder(user)
    const form = screen.getByRole('button', { name: /place order/i }).closest('form')
    fireEvent.submit(form)
    fireEvent.submit(form)
    await waitFor(() => expect(orderCalls()).toHaveLength(1))
    release({ status: 201, body: FILLED })
    await screen.findByRole('status')
    expect(orderCalls()).toHaveLength(1)
  })

  it('while the outcome is unknown, showing exactly the pending order', async () => {
    const user = await openTrade()
    await placeWithUnknownOutcome(user)
    for (const field of inputs()) expect(field).toBeDisabled()
    expect(screen.getByLabelText('Instrument')).toHaveValue('AAPL')
    expect(screen.getByLabelText('Quantity')).toHaveValue(3)
    expect(screen.getByRole('button', { name: /place order/i })).toBeDisabled()
  })
})

describe('discarding an unresolved order', () => {
  it('asks first; cancelling keeps the key', async () => {
    const confirm = vi.spyOn(window, 'confirm').mockReturnValue(false)
    const user = await openTrade()
    const alert = await placeWithUnknownOutcome(user)
    await user.click(within(alert).getByRole('button', { name: 'Discard this order' }))
    expect(confirm).toHaveBeenCalledTimes(1)
    expect(screen.getByRole('alert')).toHaveTextContent(/outcome is unknown/i)

    api.on('POST /api/me/orders', { status: 200, body: FILLED })
    await user.click(screen.getByRole('button', { name: 'Retry this order' }))
    await screen.findByRole('status')
    expect(orderKeys()[1]).toBe(orderKeys()[0])
  })

  it('once confirmed, unlocks the form and the next order gets a new key', async () => {
    vi.spyOn(window, 'confirm').mockReturnValue(true)
    const user = await openTrade()
    const alert = await placeWithUnknownOutcome(user)
    await user.click(within(alert).getByRole('button', { name: 'Discard this order' }))
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    for (const field of inputs()) expect(field).toBeEnabled()

    api.on('POST /api/me/orders', { status: 201, body: FILLED })
    await fillOrder(user, { quantity: '4' })
    await submit(user)
    await screen.findByRole('status')
    expect(orderKeys()[1]).not.toBe(orderKeys()[0])
  })
})

describe('a failed retry', () => {
  // The first attempt may have executed; a refusal of the SECOND request says nothing about the first
  it.each([
    [401, 'Authentication required'],
    [429, 'Too many requests'],
    [400, 'Validation failed'],
  ])('keeps the outcome unknown after a %i', async (status, message) => {
    const user = await openTrade()
    const alert = await placeWithUnknownOutcome(user, { networkError: true })

    api.on('POST /api/me/orders', { status, body: { status, message } })
    await user.click(within(alert).getByRole('button', { name: 'Retry this order' }))
    if (status === 401) {
      // The session is over: log back in as the same user and find the order still waiting
      await screen.findByRole('button', { name: 'Log in' })
      await logIn(user, screen)
      await screen.findByRole('heading', { level: 1, name: 'Trade' })
    }
    const after = await screen.findByRole('alert')
    expect(after).toHaveTextContent(/outcome is unknown/i)
    expect(screen.queryByText(/was not placed/i)).not.toBeInTheDocument()
    if (status !== 401) expect(after).toHaveTextContent(/does not show whether the first attempt executed/i)

    api.on('POST /api/me/orders', { status: 200, body: FILLED })
    await user.click(within(after).getByRole('button', { name: 'Retry this order' }))
    await screen.findByRole('status')
    expect(new Set(orderKeys()).size).toBe(1)
  })
})

describe('leaving the trade page', () => {
  it('keeps the order: other pages show a notice, and the retry still uses the same key', async () => {
    const user = await openTrade()
    await placeWithUnknownOutcome(user)
    await navigate(user, 'Orders')
    await screen.findByRole('heading', { level: 1, name: 'Orders' })
    expect(screen.getByText(/an order's outcome is unknown/i)).toBeInTheDocument()

    await user.click(screen.getByRole('link', { name: /review it on the trade page/i }))
    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent(/outcome is unknown/i)
    api.on('POST /api/me/orders', { status: 200, body: FILLED })
    await user.click(within(alert).getByRole('button', { name: 'Retry this order' }))
    await screen.findByRole('status')
    expect(orderKeys()[1]).toBe(orderKeys()[0])
  })

  it('warns before the page is reloaded or closed while the outcome is unknown, and not otherwise', async () => {
    const user = await openTrade()
    const idle = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(idle)
    expect(idle.defaultPrevented).toBe(false)

    await placeWithUnknownOutcome(user)
    const pending = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(pending)
    expect(pending.defaultPrevented).toBe(true)
  })

  it('warns before the page is reloaded while the order is still being sent', async () => {
    api.on('POST /api/me/orders', () => new Promise(() => {}))
    const user = await openTrade()
    await fillOrder(user)
    await submit(user)
    const event = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(event)
    expect(event.defaultPrevented).toBe(true)
  })
})

describe('the pending order belongs to one user', () => {
  it('a logout asks first; cancelling keeps the session and the order', async () => {
    const confirm = vi.spyOn(window, 'confirm').mockReturnValue(false)
    const user = await openTrade()
    await placeWithUnknownOutcome(user)
    await user.click(screen.getByRole('button', { name: 'Log out' }))
    expect(confirm).toHaveBeenCalledTimes(1)
    expect(api.callsTo('POST /api/auth/logout')).toHaveLength(0)
    expect(screen.getByText(/signed in as/i)).toBeInTheDocument()
    expect(screen.getByRole('alert')).toHaveTextContent(/outcome is unknown/i)
  })

  it('a confirmed logout discards it: the same user logging in again does not get it back', async () => {
    vi.spyOn(window, 'confirm').mockReturnValue(true)
    const user = await openTrade()
    await placeWithUnknownOutcome(user)
    await user.click(screen.getByRole('button', { name: 'Log out' }))
    await screen.findByRole('button', { name: 'Log in' })
    expect(api.callsTo('POST /api/auth/logout')).toHaveLength(1)

    await logIn(user, screen)
    await screen.findByRole('navigation', { name: 'Main' })
    await navigate(user, 'Trade')
    await screen.findByRole('option', { name: /AAPL/ })
    expect(screen.queryByText(/outcome is unknown/i)).not.toBeInTheDocument()
    for (const field of inputs()) expect(field).toBeEnabled()
  })

  it('a logout with nothing pending does not ask', async () => {
    const confirm = vi.spyOn(window, 'confirm')
    const user = await openTrade()
    await user.click(screen.getByRole('button', { name: 'Log out' }))
    await screen.findByRole('button', { name: 'Log in' })
    expect(confirm).not.toHaveBeenCalled()
  })

  it('survives an expired session for the same user', async () => {
    const user = await openTrade()
    await placeWithUnknownOutcome(user)
    api.on('GET /api/me/orders', { status: 401, body: { status: 401, message: 'Authentication required' } })
    await navigate(user, 'Orders')
    await screen.findByRole('button', { name: 'Log in' })

    api.on('GET /api/me/orders', { status: 200, body: EMPTY_PAGE })
    await logIn(user, screen)
    await screen.findByRole('heading', { level: 1, name: 'Orders' })
    expect(screen.getByText(/an order's outcome is unknown/i)).toBeInTheDocument()
  })

  // The kept key is lost on a reload whoever is (or isn't) logged in, so the warning must not depend on a user
  it('still warns before a reload of the login page after the session expired, showing nothing of the order', async () => {
    const user = await openTrade()
    await placeWithUnknownOutcome(user)
    api.on('GET /api/me/orders', { status: 401, body: { status: 401, message: 'Authentication required' } })
    await navigate(user, 'Orders')
    await screen.findByRole('button', { name: 'Log in' })

    const event = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(event)
    expect(event.defaultPrevented).toBe(true)
    expect(screen.queryByText(/outcome is unknown/i)).not.toBeInTheDocument()
    expect(screen.queryByText(/AAPL/)).not.toBeInTheDocument()
  })

  it('stops warning once a different user has logged in and the order was cleared', async () => {
    const user = await openTrade()
    await placeWithUnknownOutcome(user)
    api.on('GET /api/me/orders', { status: 401, body: { status: 401, message: 'Authentication required' } })
    await navigate(user, 'Orders')
    await screen.findByRole('button', { name: 'Log in' })
    api.on('GET /api/me/orders', { status: 200, body: EMPTY_PAGE })
    api.on('POST /api/auth/login', { status: 200, body: authResponse(OTHER_USER, 'token-2') })
    await logIn(user, screen, OTHER_USER.email)
    await screen.findByRole('heading', { level: 1, name: 'Orders' })

    const event = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(event)
    expect(event.defaultPrevented).toBe(false)
  })

  it('is never shown to a different user, and is cleared when one logs in', async () => {
    const user = await openTrade()
    await placeWithUnknownOutcome(user)
    api.on('GET /api/me/orders', { status: 401, body: { status: 401, message: 'Authentication required' } })
    await navigate(user, 'Orders')
    await screen.findByRole('button', { name: 'Log in' })

    // Someone else logs in on the same page
    api.on('GET /api/me/orders', { status: 200, body: EMPTY_PAGE })
    api.on('POST /api/auth/login', { status: 200, body: authResponse(OTHER_USER, 'token-2') })
    await logIn(user, screen, OTHER_USER.email)
    await screen.findByRole('heading', { level: 1, name: 'Orders' })
    expect(screen.queryByText(/outcome is unknown/i)).not.toBeInTheDocument()
    await navigate(user, 'Trade')
    await screen.findByRole('option', { name: /AAPL/ })
    expect(screen.queryByText(/outcome is unknown/i)).not.toBeInTheDocument()
    for (const field of inputs()) expect(field).toBeEnabled()

    // The other user leaves (nothing pending, so no prompt) and the first user returns: it is gone for good
    const confirm = vi.spyOn(window, 'confirm')
    await user.click(screen.getByRole('button', { name: 'Log out' }))
    await screen.findByRole('button', { name: 'Log in' })
    expect(confirm).not.toHaveBeenCalled()
    api.on('POST /api/auth/login', { status: 200, body: authResponse(USER, 'token-3') })
    await logIn(user, screen)
    await screen.findByRole('navigation', { name: 'Main' })
    await navigate(user, 'Trade')
    await screen.findByRole('option', { name: /AAPL/ })
    expect(screen.queryByText(/outcome is unknown/i)).not.toBeInTheDocument()
    // and nothing was ever sent with the first user's key under the other user's token
    expect(orderCalls()).toHaveLength(1)
  })
})
