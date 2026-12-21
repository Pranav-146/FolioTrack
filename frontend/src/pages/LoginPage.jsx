import { useState } from 'react'
import { Link, Navigate, useLocation } from 'react-router'
import { login, register } from '../api.js'
import { useAuth } from '../auth/AuthContext.jsx'
import ErrorMessage from '../components/ErrorMessage.jsx'
import PageHeading from '../components/PageHeading.jsx'
import SimulatedNotice from '../components/SimulatedNotice.jsx'
import { buttonPrimary, card, input, label, linkStyle } from '../components/ui.js'

// /login and /register. The seeded demo users have no password, so a new visitor registers first; every new account
// starts with 100,000.00 of simulated cash.
export default function LoginPage({ mode }) {
  const { user, notice, signIn } = useAuth()
  const location = useLocation()
  const from = location.state?.from ?? '/'
  const isRegister = mode === 'register'

  const [name, setName] = useState('')
  const [email, setEmail] = useState('')
  const [password, setPassword] = useState('')
  const [error, setError] = useState(null)
  const [submitting, setSubmitting] = useState(false)

  if (user) return <Navigate to={from} replace />

  async function handleSubmit(event) {
    event.preventDefault()
    setSubmitting(true)
    setError(null)
    try {
      signIn(isRegister ? await register(name, email, password) : await login(email, password))
    } catch (err) {
      setError(err)
      setSubmitting(false)
    }
  }

  return (
    <div className="min-h-screen bg-slate-50 text-slate-900">
      <header className="bg-white shadow-sm">
        <p className="mx-auto max-w-6xl px-4 py-3 text-lg font-semibold">FolioTrack</p>
        <SimulatedNotice />
      </header>
      <main id="main" className="mx-auto max-w-md px-4 py-10">
        <PageHeading description="A practice portfolio: new accounts start with $100,000.00 of simulated cash. No real money is involved.">
          {isRegister ? 'Create an account' : 'Log in'}
        </PageHeading>
        {notice && (
          <p role="status" className="mb-4 rounded-md border border-slate-300 bg-white p-3 text-sm text-slate-800">
            {notice}
          </p>
        )}
        <form className={`${card} space-y-4`} onSubmit={handleSubmit} noValidate={false}>
          {isRegister && (
            <div>
              <label htmlFor="name" className={label}>
                Name
              </label>
              <input
                id="name"
                className={input}
                value={name}
                onChange={(e) => setName(e.target.value)}
                autoComplete="name"
                maxLength={100}
                required
              />
            </div>
          )}
          <div>
            <label htmlFor="email" className={label}>
              Email
            </label>
            <input
              id="email"
              type="email"
              className={input}
              value={email}
              onChange={(e) => setEmail(e.target.value)}
              autoComplete="email"
              required
            />
          </div>
          <div>
            <label htmlFor="password" className={label}>
              Password
            </label>
            <input
              id="password"
              type="password"
              className={input}
              value={password}
              onChange={(e) => setPassword(e.target.value)}
              autoComplete={isRegister ? 'new-password' : 'current-password'}
              minLength={isRegister ? 8 : undefined}
              maxLength={72}
              aria-describedby={isRegister ? 'password-hint' : undefined}
              required
            />
            {isRegister && (
              <p id="password-hint" className="mt-1 text-xs text-slate-700">
                8 to 72 characters.
              </p>
            )}
          </div>
          <button type="submit" className={`${buttonPrimary} w-full`} disabled={submitting}>
            {submitting ? 'Please wait…' : isRegister ? 'Create account' : 'Log in'}
          </button>
          <ErrorMessage error={error} />
        </form>
        <p className="mt-4 text-center text-sm text-slate-700">
          {isRegister ? 'Already have an account? ' : 'New here? '}
          <Link to={isRegister ? '/login' : '/register'} state={location.state} className={linkStyle}>
            {isRegister ? 'Log in' : 'Create an account'}
          </Link>
        </p>
      </main>
    </div>
  )
}
