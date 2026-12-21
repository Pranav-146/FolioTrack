import { createContext, useCallback, useContext, useEffect, useMemo, useState } from 'react'
import { logout, setAccessToken, setUnauthorizedHandler } from '../api.js'
import { formatDateTime } from '../format/dates.js'

// Who is logged in, for the whole app. Plain React context: one small piece of shared state needs no library.
// The token itself never enters React state; it stays inside api.js, in memory only.
const AuthContext = createContext(null)

const SESSION_ENDED = 'Your session has ended. Please log in again.'
const LOGGED_OUT = 'You have been logged out.'

export function AuthProvider({ children }) {
  // {id, name, email, role} or null
  const [user, setUser] = useState(null)
  // When the current token expires (from the login response); used to tell the user how long an unrevoked one lives
  const [expiresAt, setExpiresAt] = useState(null)
  // A message for the login page: why the user is there now
  const [notice, setNotice] = useState(null)
  // True when the session ended by an explicit logout. The next login may be someone else, so it starts at the
  // dashboard instead of returning to the page the previous user left (see RequireAuth).
  const [loggedOut, setLoggedOut] = useState(false)

  const endSession = useCallback((message, byLogout = false) => {
    setAccessToken(null)
    setUser(null)
    setExpiresAt(null)
    setNotice(message)
    setLoggedOut(byLogout)
  }, [])

  // A 401 on any authenticated call means the token was refused (expired, revoked, role changed): forget it
  useEffect(() => {
    setUnauthorizedHandler(() => endSession(SESSION_ENDED))
    return () => setUnauthorizedHandler(() => {})
  }, [endSession])

  const signIn = useCallback((auth) => {
    setAccessToken(auth.accessToken)
    setExpiresAt(auth.expiresAt)
    setNotice(null)
    setLoggedOut(false)
    setUser(auth.user)
  }, [])

  // Revoke on the server first, so a copy of the token can't be reused. If that fails (offline, server error), the
  // user is still logged out of this page, and is told the old token stays valid until it expires.
  const signOut = useCallback(async () => {
    try {
      await logout()
      endSession(LOGGED_OUT, true)
    } catch (error) {
      if (error.status === 401) {
        // The server already refused the token, so there is nothing left to revoke
        endSession(LOGGED_OUT, true)
      } else {
        const until = expiresAt ? ` It stays valid until ${formatDateTime(expiresAt)}.` : ''
        endSession(
          `You are logged out on this device, but the session could not be revoked on the server.${until} ` +
            'Log in and out again later to revoke it.',
          true,
        )
      }
    }
  }, [endSession, expiresAt])

  const value = useMemo(
    () => ({ user, isAdmin: user?.role === 'ADMIN', notice, loggedOut, signIn, signOut }),
    [user, notice, loggedOut, signIn, signOut],
  )
  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>
}

export function useAuth() {
  const context = useContext(AuthContext)
  if (!context) throw new Error('useAuth must be used inside <AuthProvider>')
  return context
}
