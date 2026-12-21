import { screen, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { setAccessToken } from '../api.js'
import { ADMIN, authResponse, installFakeApi, USER } from '../test/fakeApi.js'
import { logIn, renderApp } from '../test/renderApp.jsx'

const INSTRUMENTS_TEXT =
  '[{"symbol":"AAPL","name":"Apple Inc.","currentPrice":190.00,"updatedAt":"2026-12-20T10:00:00Z"},' +
  '{"symbol":"KO","name":"Coca-Cola","currentPrice":9999999999.99,"updatedAt":"2026-12-20T10:00:00Z"}]'

let api

function setUp(account) {
  api = installFakeApi({
    'POST /api/auth/login': { status: 200, body: authResponse(account) },
    'GET /api/instruments': { status: 200, body: INSTRUMENTS_TEXT },
    'PUT /api/instruments/AAPL/price': ({ body }) => ({
      status: 200,
      body: `{"symbol":"AAPL","name":"Apple Inc.","currentPrice":${JSON.parse(body).price === 123.45 ? '123.45' : '0'},"updatedAt":"2026-12-20T11:00:00Z"}`,
    }),
  })
}

beforeEach(() => setAccessToken(null))
afterEach(() => vi.unstubAllGlobals())

async function openInstruments() {
  const { user } = renderApp('/instruments')
  await logIn(user, screen)
  await screen.findByRole('heading', { level: 1, name: 'Instruments' })
  await screen.findByRole('table', { name: 'Instruments' })
  return user
}

const rowFor = (symbol) => within(screen.getByRole('table', { name: 'Instruments' })).getByRole('row', { name: new RegExp(symbol) })

describe('instruments for a regular user', () => {
  beforeEach(() => setUp(USER))

  it('lists every instrument with its exact price', async () => {
    await openInstruments()
    expect(rowFor('AAPL')).toHaveTextContent('$190.00')
    expect(rowFor('KO')).toHaveTextContent('$9,999,999,999.99')
  })

  // Hidden only as a convenience: the server refuses a non-admin with 403 whatever the UI does
  it('shows no price control and never calls the price endpoint', async () => {
    await openInstruments()
    expect(screen.queryByLabelText(/new price/i)).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /update/i })).not.toBeInTheDocument()
    expect(screen.queryByText('ADMIN')).not.toBeInTheDocument()
    expect(api.calls.some((c) => c.method === 'PUT')).toBe(false)
  })
})

describe('instruments for an admin', () => {
  beforeEach(() => setUp(ADMIN))

  it('marks the admin session', async () => {
    await openInstruments()
    expect(screen.getByText('ADMIN')).toBeInTheDocument()
  })

  it('updates a price, sending the typed text exactly', async () => {
    const user = await openInstruments()
    await user.type(within(rowFor('AAPL')).getByLabelText('New price for AAPL'), '123.45')
    await user.click(within(rowFor('AAPL')).getByRole('button', { name: 'Update AAPL price' }))

    expect(await screen.findByRole('status')).toHaveTextContent('AAPL is now $123.45')
    expect(api.callsTo('PUT /api/instruments/AAPL/price')[0].body).toBe('{"price":123.45}')
    expect(rowFor('AAPL')).toHaveTextContent('$123.45')
  })

  it.each(['1.234', '-5', 'abc', '12345678901'])('rejects %j in the browser without calling the server', async (text) => {
    const user = await openInstruments()
    const field = within(rowFor('AAPL')).getByLabelText('New price for AAPL')
    await user.type(field, text)
    await user.click(within(rowFor('AAPL')).getByRole('button', { name: 'Update AAPL price' }))
    expect(await screen.findByRole('alert')).toHaveTextContent(/up to 10 digits and 2 decimals/)
    expect(field).toHaveAttribute('aria-invalid', 'true')
    expect(api.callsTo('PUT /api/instruments/AAPL/price')).toHaveLength(0)
  })

  // E.g. the role was changed in the database since login: the server decides, the UI reports it
  it('reports a 403 from the server', async () => {
    const user = await openInstruments()
    api.on('PUT /api/instruments/AAPL/price', { status: 403, body: { status: 403, message: 'Access denied' } })
    await user.type(within(rowFor('AAPL')).getByLabelText('New price for AAPL'), '150')
    await user.click(within(rowFor('AAPL')).getByRole('button', { name: 'Update AAPL price' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('Access denied')
    expect(rowFor('AAPL')).toHaveTextContent('$190.00')
  })
})
