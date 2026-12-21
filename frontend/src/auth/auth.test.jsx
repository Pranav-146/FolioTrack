import { screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { setAccessToken } from '../api.js'
import { authResponse, EMPTY_HISTORY, EMPTY_PORTFOLIO_TEXT, installFakeApi, USER } from '../test/fakeApi.js'
import { logIn, renderApp } from '../test/renderApp.jsx'

let api

beforeEach(() => {
  setAccessToken(null)
  api = installFakeApi({
    'POST /api/auth/login': { status: 200, body: authResponse() },
    'POST /api/auth/register': { status: 201, body: authResponse() },
    'POST /api/auth/logout': { status: 204 },
    'GET /api/me/portfolio': { status: 200, body: EMPTY_PORTFOLIO_TEXT },
    'GET /api/me/portfolio/history': { status: 200, body: EMPTY_HISTORY },
    'GET /api/instruments': { status: 200, body: [] },
  })
})

afterEach(() => vi.unstubAllGlobals())

describe('login and the simulated notice', () => {
  it('says plainly that this is simulated, before and after login', async () => {
    const { user } = renderApp('/login')
    expect(screen.getByText(/simulated paper trading/i)).toBeInTheDocument()
    expect(screen.getAllByText(/no real money/i).length).toBeGreaterThan(0)

    await logIn(user, screen)
    expect(await screen.findByRole('heading', { level: 1, name: 'Dashboard' })).toBeInTheDocument()
    expect(screen.getByText(/simulated paper trading/i)).toBeInTheDocument()
  })

  it('sends the token it received on the following requests', async () => {
    const { user } = renderApp('/')
    await logIn(user, screen)
    await screen.findByRole('heading', { level: 1, name: 'Dashboard' })
    await waitFor(() => expect(api.callsTo('GET /api/me/portfolio')).toHaveLength(1))
    expect(api.callsTo('GET /api/me/portfolio')[0].headers.Authorization).toBe('Bearer token-1')
  })

  it('shows a wrong password as an error and stays on the login page', async () => {
    api.on('POST /api/auth/login', { status: 401, body: { status: 401, message: 'Invalid email or password' } })
    const { user } = renderApp('/login')
    await logIn(user, screen, 'dana@example.com', 'wrong')
    expect(await screen.findByRole('alert')).toHaveTextContent('Invalid email or password')
    expect(screen.getByRole('heading', { level: 1, name: 'Log in' })).toBeInTheDocument()
  })

  it('registers a new account and logs straight in', async () => {
    const { user } = renderApp('/register')
    await user.type(screen.getByLabelText('Name'), 'Dana Demo')
    await user.type(screen.getByLabelText('Email'), 'dana@example.com')
    await user.type(screen.getByLabelText('Password'), 'correct-horse-9')
    await user.click(screen.getByRole('button', { name: 'Create account' }))

    expect(await screen.findByRole('heading', { level: 1, name: 'Dashboard' })).toBeInTheDocument()
    expect(JSON.parse(api.callsTo('POST /api/auth/register')[0].body)).toEqual({
      name: 'Dana Demo',
      email: 'dana@example.com',
      password: 'correct-horse-9',
    })
    expect(screen.getByText(USER.name)).toBeInTheDocument()
  })
})

describe('protected pages', () => {
  it('sends a logged-out visitor to login, then back to the page they asked for', async () => {
    const { user } = renderApp('/trade')
    expect(screen.getByRole('heading', { level: 1, name: 'Log in' })).toBeInTheDocument()
    await logIn(user, screen)
    expect(await screen.findByRole('heading', { level: 1, name: 'Trade' })).toBeInTheDocument()
  })

  // Keyboard and screen-reader users land on the new page's heading, not wherever focus happened to be
  it('moves focus to the page heading after navigation', async () => {
    const { user } = renderApp('/')
    await logIn(user, screen)
    const heading = await screen.findByRole('heading', { level: 1, name: 'Dashboard' })
    await waitFor(() => expect(heading).toHaveFocus())
  })

  it('ends the session on a 401 from any call and says why', async () => {
    api.on('GET /api/me/portfolio', { status: 401, body: { status: 401, message: 'Authentication required' } })
    const { user } = renderApp('/')
    await logIn(user, screen)
    expect(await screen.findByRole('heading', { level: 1, name: 'Log in' })).toBeInTheDocument()
    expect(screen.getByRole('status')).toHaveTextContent(/session has ended/i)
  })
})

describe('logout', () => {
  it('revokes the token on the server, then forgets it', async () => {
    const { user } = renderApp('/')
    await logIn(user, screen)
    await user.click(await screen.findByRole('button', { name: 'Log out' }))

    expect(await screen.findByRole('heading', { level: 1, name: 'Log in' })).toBeInTheDocument()
    const [logoutCall] = api.callsTo('POST /api/auth/logout')
    expect(logoutCall.headers.Authorization).toBe('Bearer token-1')
    expect(screen.getByRole('status')).toHaveTextContent(/logged out/i)

    // The old token is gone from memory: the next request carries none
    const before = api.calls.length
    await logIn(user, screen)
    await screen.findByRole('heading', { level: 1, name: 'Dashboard' })
    expect(api.calls[before].headers.Authorization).toBeUndefined() // the login request itself
  })

  // The next person to log in may not be the one who logged out: they start at the dashboard, not on the previous
  // user's last page
  it('starts the next login at the dashboard, not on the page the previous user left', async () => {
    const { user } = renderApp('/trade')
    await logIn(user, screen)
    await screen.findByRole('heading', { level: 1, name: 'Trade' })
    await user.click(screen.getByRole('button', { name: 'Log out' }))
    await screen.findByRole('heading', { level: 1, name: 'Log in' })

    await logIn(user, screen)
    expect(await screen.findByRole('heading', { level: 1, name: 'Dashboard' })).toBeInTheDocument()
  })

  it('does return to the page after a session expired (likely the same person)', async () => {
    const { user } = renderApp('/orders')
    api.on('GET /api/me/orders', { status: 401, body: { status: 401, message: 'Authentication required' } })
    await logIn(user, screen)
    await screen.findByRole('heading', { level: 1, name: 'Log in' })

    api.on('GET /api/me/orders', {
      status: 200,
      body: { content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 },
    })
    await logIn(user, screen)
    expect(await screen.findByRole('heading', { level: 1, name: 'Orders' })).toBeInTheDocument()
  })

  it.each([
    ['the server is unreachable', { networkError: true }],
    ['the server fails', { status: 500, body: { status: 500, message: 'boom' } }],
  ])('still logs out locally when %s, and says the session was not revoked', async (_, answer) => {
    api.on('POST /api/auth/logout', answer)
    const { user } = renderApp('/')
    await logIn(user, screen)
    await user.click(await screen.findByRole('button', { name: 'Log out' }))

    expect(await screen.findByRole('heading', { level: 1, name: 'Log in' })).toBeInTheDocument()
    expect(screen.getByRole('status')).toHaveTextContent(/could not be revoked on the server/i)
  })
})
