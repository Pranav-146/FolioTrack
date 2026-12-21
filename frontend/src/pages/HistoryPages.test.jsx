import { screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { setAccessToken } from '../api.js'
import { authResponse, installFakeApi } from '../test/fakeApi.js'
import { logIn, renderApp } from '../test/renderApp.jsx'

const ORDER_ROW =
  '{"id":13,"symbol":"KO","side":"SELL","quantity":2,"priceAtExecution":60.00,"status":"FILLED",' +
  '"rejectionReason":null,"createdAt":"2026-12-20T10:03:00Z","realizedPnl":-2.47}'
const REJECTED_ROW =
  '{"id":12,"symbol":"AAPL","side":"BUY","quantity":9999,"priceAtExecution":190.00,"status":"REJECTED",' +
  '"rejectionReason":"Insufficient cash","createdAt":"2026-12-20T10:02:00Z","realizedPnl":null}'
const TX_ROW = '{"id":5,"orderId":13,"type":"SELL","amount":120.00,"createdAt":"2026-12-20T10:03:00Z"}'

function page(rows, number, totalPages, totalElements) {
  return `{"content":[${rows.join(',')}],"page":${number},"size":20,"totalElements":${totalElements},"totalPages":${totalPages}}`
}

let api

beforeEach(() => {
  setAccessToken(null)
  api = installFakeApi({
    'POST /api/auth/login': { status: 200, body: authResponse() },
    'GET /api/me/orders': ({ query }) => {
      const number = Number(new URLSearchParams(query).get('page'))
      return { status: 200, body: page(number === 0 ? [ORDER_ROW, REJECTED_ROW] : [ORDER_ROW], number, 3, 41) }
    },
    'GET /api/me/transactions': { status: 200, body: page([TX_ROW], 0, 1, 1) },
  })
})

afterEach(() => vi.unstubAllGlobals())

async function open(path, heading) {
  const { user } = renderApp(path)
  await logIn(user, screen)
  await screen.findByRole('heading', { level: 1, name: heading })
  return user
}

describe('order history', () => {
  it('lists orders with status, reason and realized P&L, exact amounts', async () => {
    await open('/orders', 'Orders')
    const table = await screen.findByRole('table', { name: 'Orders' })
    const sale = within(table).getAllByRole('row')[1]
    expect(sale).toHaveTextContent('KO')
    expect(sale).toHaveTextContent('SELL')
    expect(sale).toHaveTextContent('$60.00')
    expect(sale).toHaveTextContent('FILLED')
    expect(sale).toHaveTextContent('−$2.47')
    const rejected = within(table).getAllByRole('row')[2]
    expect(rejected).toHaveTextContent('REJECTED')
    expect(rejected).toHaveTextContent('Insufficient cash')
  })

  it('pages through the history, 20 at a time', async () => {
    const user = await open('/orders', 'Orders')
    expect(await screen.findByText('Page 1 of 3 (41 orders)')).toBeInTheDocument()
    expect(api.callsTo('GET /api/me/orders')[0].query).toBe('page=0&size=20')
    expect(screen.getByRole('button', { name: /previous/i })).toBeDisabled()

    await user.click(screen.getByRole('button', { name: /next/i }))
    expect(await screen.findByText('Page 2 of 3 (41 orders)')).toBeInTheDocument()
    expect(api.callsTo('GET /api/me/orders').at(-1).query).toBe('page=1&size=20')
    expect(screen.getByRole('button', { name: /previous/i })).toBeEnabled()

    await user.click(screen.getByRole('button', { name: /next/i }))
    expect(await screen.findByText('Page 3 of 3 (41 orders)')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: /next/i })).toBeDisabled()
  })

  it('has an empty state', async () => {
    api.on('GET /api/me/orders', { status: 200, body: page([], 0, 0, 0) })
    await open('/orders', 'Orders')
    expect(await screen.findByText(/no orders yet/i)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /next/i })).not.toBeInTheDocument()
  })

  it('shows an error', async () => {
    api.on('GET /api/me/orders', { status: 500, body: { status: 500, message: 'Database down' } })
    await open('/orders', 'Orders')
    expect(await screen.findByRole('alert')).toHaveTextContent('Database down')
  })
})

describe('transaction history', () => {
  it('lists cash movements exactly, linked to their order', async () => {
    await open('/transactions', 'Transactions')
    const row = within(await screen.findByRole('table', { name: 'Transactions' })).getAllByRole('row')[1]
    expect(row).toHaveTextContent('SELL')
    expect(row).toHaveTextContent('$120.00')
    expect(row).toHaveTextContent('#13')
    expect(screen.getByText('Page 1 of 1 (1 transaction)')).toBeInTheDocument()
  })

  it('has an empty state', async () => {
    api.on('GET /api/me/transactions', { status: 200, body: page([], 0, 0, 0) })
    await open('/transactions', 'Transactions')
    expect(await screen.findByText(/no transactions yet/i)).toBeInTheDocument()
  })

  it('is reachable from the main navigation', async () => {
    const user = await open('/orders', 'Orders')
    const nav = screen.getByRole('navigation', { name: 'Main' })
    expect(within(nav).getByRole('link', { name: 'Orders' })).toHaveAttribute('aria-current', 'page')
    await user.click(within(nav).getByRole('link', { name: 'Transactions' }))
    await waitFor(() => expect(screen.getByRole('heading', { level: 1, name: 'Transactions' })).toBeInTheDocument())
  })
})
