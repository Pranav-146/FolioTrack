import { useState } from 'react'
import { login, register } from '../api.js'
import ErrorMessage from './ErrorMessage.jsx'

// Minimal sign-in / sign-up. The seeded demo users have no password, so a new visitor registers first
// (every new account starts with 100,000.00 of simulated cash).
export default function LoginForm({ onLoggedIn }) {
  const [mode, setMode] = useState('login')
  const [name, setName] = useState('')
  const [email, setEmail] = useState('')
  const [password, setPassword] = useState('')
  const [error, setError] = useState(null)
  const [submitting, setSubmitting] = useState(false)
  const isRegister = mode === 'register'

  async function handleSubmit(e) {
    e.preventDefault()
    setSubmitting(true)
    setError(null)
    try {
      onLoggedIn(isRegister ? await register(name, email, password) : await login(email, password))
    } catch (err) {
      setError(err)
    } finally {
      setSubmitting(false)
    }
  }

  return (
    <section className="card login">
      <h2>{isRegister ? 'Create an account' : 'Log in'}</h2>
      <form className="login-form" onSubmit={handleSubmit}>
        {isRegister && (
          <label>
            Name
            <input value={name} onChange={(e) => setName(e.target.value)} autoComplete="name" required />
          </label>
        )}
        <label>
          Email
          <input type="email" value={email} onChange={(e) => setEmail(e.target.value)} autoComplete="email" required />
        </label>
        <label>
          Password
          <input
            type="password"
            value={password}
            onChange={(e) => setPassword(e.target.value)}
            autoComplete={isRegister ? 'new-password' : 'current-password'}
            minLength={isRegister ? 8 : undefined}
            required
          />
        </label>
        <button type="submit" disabled={submitting}>
          {submitting ? 'Please wait…' : isRegister ? 'Create account' : 'Log in'}
        </button>
      </form>
      <button
        type="button"
        className="link"
        onClick={() => {
          setMode(isRegister ? 'login' : 'register')
          setError(null)
        }}
      >
        {isRegister ? 'Already have an account? Log in' : 'New here? Create an account'}
      </button>
      <ErrorMessage error={error} />
    </section>
  )
}
