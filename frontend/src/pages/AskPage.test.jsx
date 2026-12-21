import { screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { setAccessToken } from '../api.js'
import { authResponse, installFakeApi } from '../test/fakeApi.js'
import { logIn, renderApp } from '../test/renderApp.jsx'

const ANSWER = {
  question: 'Which holding gained most?',
  sql: 'SELECT symbol FROM v_my_holdings ORDER BY unrealized_pnl DESC',
  rowCount: 2,
  truncated: false,
  answer: 'AAPL gained the most.',
}

let api

beforeEach(() => {
  setAccessToken(null)
  api = installFakeApi({
    'POST /api/auth/login': { status: 200, body: authResponse() },
    'POST /api/me/ask': { status: 200, body: ANSWER },
  })
})

afterEach(() => vi.unstubAllGlobals())

async function openAsk() {
  const { user } = renderApp('/ask')
  await logIn(user, screen)
  await screen.findByRole('heading', { level: 1, name: 'Ask your portfolio' })
  return user
}

async function askQuestion(user, text = 'Which holding gained most?') {
  await user.type(screen.getByLabelText('Your question'), text)
  await user.click(screen.getByRole('button', { name: 'Ask' }))
}

describe('asking', () => {
  it('shows the answer, the SQL that ran and how many rows it used', async () => {
    const user = await openAsk()
    await askQuestion(user)
    expect(await screen.findByText('AAPL gained the most.')).toBeInTheDocument()
    expect(screen.getByText(ANSWER.sql)).toBeInTheDocument()
    expect(screen.getByText(/based on 2 rows/i)).toBeInTheDocument()
    expect(JSON.parse(api.callsTo('POST /api/me/ask')[0].body)).toEqual({ question: 'Which holding gained most?' })
  })

  // The answer comes from an LLM and can echo row values: it is text, never HTML
  it('renders a hostile answer as plain text', async () => {
    api.on('POST /api/me/ask', {
      status: 200,
      body: { ...ANSWER, answer: '<img src=x onerror="alert(1)"><b>bold</b>' },
    })
    const user = await openAsk()
    await askQuestion(user)
    expect(await screen.findByText('<img src=x onerror="alert(1)"><b>bold</b>')).toBeInTheDocument()
    expect(document.querySelector('main img')).toBeNull()
    expect(document.querySelector('main b')).toBeNull()
  })

  it('says when the answer is based on a cut-off result', async () => {
    api.on('POST /api/me/ask', { status: 200, body: { ...ANSWER, rowCount: 100, truncated: true } })
    const user = await openAsk()
    await askQuestion(user)
    expect(await screen.findByText(/based on part of the result/i)).toBeInTheDocument()
  })

  it('says when no query was run', async () => {
    api.on('POST /api/me/ask', { status: 200, body: { ...ANSWER, sql: null, rowCount: 0, answer: 'I can only answer questions about your portfolio.' } })
    const user = await openAsk()
    await askQuestion(user, 'What is the weather?')
    expect(await screen.findByText(/no query was run/i)).toBeInTheDocument()
  })

  it('limits the question to 500 characters and counts them', async () => {
    const user = await openAsk()
    const field = screen.getByLabelText('Your question')
    expect(field).toHaveAttribute('maxLength', '500')
    await user.type(field, 'Hello')
    expect(screen.getByText('5 / 500')).toBeInTheDocument()
  })

  it('disables the button while the assistant is thinking', async () => {
    let release
    api.on('POST /api/me/ask', () => new Promise((resolve) => (release = resolve)))
    const user = await openAsk()
    await askQuestion(user)
    expect(screen.getByRole('button', { name: /thinking/i })).toBeDisabled()
    release({ status: 200, body: ANSWER })
    expect(await screen.findByText('AAPL gained the most.')).toBeInTheDocument()
  })
})

describe('failures', () => {
  it('waits out a 429 for the Retry-After seconds, then allows asking again', async () => {
    api.on('POST /api/me/ask', { status: 429, body: { status: 429, message: 'Too many attempts.' }, headers: { 'Retry-After': '1' } })
    const user = await openAsk()
    await askQuestion(user)
    expect(await screen.findByRole('alert')).toHaveTextContent(/ask limit reached.*1 s/i)
    expect(screen.getByRole('button', { name: /wait/i })).toBeDisabled()
    expect(await screen.findByRole('button', { name: 'Ask' }, { timeout: 3000 })).toBeEnabled()
  })

  it('tells "unavailable" (503) apart from "unusable answer" (502)', async () => {
    api.on('POST /api/me/ask', { status: 503, body: { status: 503, message: 'x' } })
    const user = await openAsk()
    await askQuestion(user)
    expect(await screen.findByRole('alert')).toHaveTextContent(/assistant is unavailable right now/i)

    api.on('POST /api/me/ask', { status: 502, body: { status: 502, message: 'x' } })
    await user.click(screen.getByRole('button', { name: 'Ask' }))
    expect(await screen.findByRole('alert')).toHaveTextContent(/returned an unusable answer/i)
    expect(screen.getByRole('alert')).not.toHaveTextContent(/unavailable/i)
  })

  it("shows the server's generic message when the generated query is refused", async () => {
    api.on('POST /api/me/ask', {
      status: 422,
      body: { status: 422, message: 'The generated query was not safe to run; try rephrasing the question' },
    })
    const user = await openAsk()
    await askQuestion(user)
    expect(await screen.findByRole('alert')).toHaveTextContent('not safe to run; try rephrasing')
  })
})
