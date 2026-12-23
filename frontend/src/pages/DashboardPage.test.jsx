import { screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { setAccessToken } from '../api.js'
import { authResponse, EMPTY_HISTORY, EMPTY_PORTFOLIO_TEXT, installFakeApi } from '../test/fakeApi.js'
import { logIn, renderApp } from '../test/renderApp.jsx'

// Exactly as the backend writes it (JSON numbers with their scale), including a loss and a four-decimal avg cost
const PORTFOLIO_TEXT =
  '{"userId":7,"name":"Dana Demo","cashBalance":99438.70,"holdings":[' +
  '{"symbol":"AAPL","name":"Apple Inc.","quantity":3,"avgCost":187.1000,"currentPrice":190.00,' +
  '"marketValue":570.00,"costBasis":561.30,"unrealizedPnl":8.70,"weightPercent":0.57},' +
  '{"symbol":"KO","name":"Coca-Cola","quantity":10,"avgCost":61.2345,"currentPrice":60.00,' +
  '"marketValue":600.00,"costBasis":612.35,"unrealizedPnl":-12.35,"weightPercent":0.60}],' +
  '"totalMarketValue":1170.00,"totalCostBasis":1173.65,"totalUnrealizedPnl":-3.65,' +
  '"totalValue":100608.70,"totalRealizedPnl":25.00,"cashWeightPercent":98.84}'

let api

beforeEach(() => {
  setAccessToken(null)
  api = installFakeApi({
    'POST /api/auth/login': { status: 200, body: authResponse() },
    'GET /api/me/portfolio': { status: 200, body: PORTFOLIO_TEXT },
    'GET /api/me/portfolio/history': { status: 200, body: EMPTY_HISTORY },
  })
})

afterEach(() => vi.unstubAllGlobals())

async function openDashboard() {
  const { user } = renderApp('/')
  await logIn(user, screen)
  await screen.findByRole('heading', { level: 1, name: 'Dashboard' })
  return user
}

describe('dashboard', () => {
  it('shows the server totals exactly, with signed P&L', async () => {
    await openDashboard()
    const summary = await screen.findByRole('region', { name: 'Summary' })
    expect(within(summary).getByText('$99,438.70')).toBeInTheDocument()
    expect(within(summary).getByText('$100,608.70')).toBeInTheDocument()
    expect(within(summary).getByText('−$3.65')).toBeInTheDocument()
    expect(within(summary).getByText('+$25.00')).toBeInTheDocument()
  })

  it('lists holdings with four-decimal average cost and signed unrealized P&L', async () => {
    await openDashboard()
    const table = await screen.findByRole('table', { name: 'Holdings' })
    const ko = within(table).getByRole('row', { name: /KO/ })
    expect(ko).toHaveTextContent('$61.2345')
    expect(ko).toHaveTextContent('−$12.35')
    const aapl = within(table).getByRole('row', { name: /AAPL/ })
    expect(aapl).toHaveTextContent('+$8.70')
    // Totals come from the server, not summed in the browser
    expect(within(table).getByRole('row', { name: /total/i })).toHaveTextContent('$1,173.65')
  })

  it('shows the allocation from the server weights, largest first', async () => {
    await openDashboard()
    const allocation = await screen.findByRole('list', { name: 'Allocation' })
    const items = within(allocation).getAllByRole('listitem')
    expect(items.map((item) => item.textContent)).toEqual([
      expect.stringContaining('98.84 %'),
      expect.stringContaining('0.60 %'),
      expect.stringContaining('0.57 %'),
    ])
  })

  it('invites a first trade when there are no holdings', async () => {
    api.on('GET /api/me/portfolio', { status: 200, body: EMPTY_PORTFOLIO_TEXT })
    await openDashboard()
    expect(await screen.findByText(/no holdings yet/i)).toBeInTheDocument()
    expect(screen.getByRole('link', { name: /place an order/i })).toHaveAttribute('href', '/trade')
  })

  it('keeps the portfolio visible when only the history fails', async () => {
    api.on('GET /api/me/portfolio/history', { status: 500, body: { status: 500, message: 'History unavailable' } })
    await openDashboard()
    expect(await screen.findByRole('table', { name: 'Holdings' })).toBeInTheDocument()
    expect(await screen.findByRole('alert')).toHaveTextContent('History unavailable')
  })

  it('shows loading states until the data arrives', async () => {
    let release
    api.on('GET /api/me/portfolio', () => new Promise((resolve) => (release = resolve)))
    await openDashboard()
    // The dashboard fetches in an effect, which can run after openDashboard resolves under load: wait for the
    // request to be made (release assigned) before answering it, instead of assuming it already happened
    await waitFor(() => expect(release).toBeTypeOf('function'))
    expect(screen.getByText(/loading portfolio/i)).toBeInTheDocument()
    release({ status: 200, body: PORTFOLIO_TEXT })
    expect(await screen.findByRole('table', { name: 'Holdings' })).toBeInTheDocument()
  })
})
