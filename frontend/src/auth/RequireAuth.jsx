import { Navigate, useLocation } from 'react-router'
import { useAuth } from './AuthContext.jsx'

// Pages behind login. A logged-out visitor goes to /login, which normally brings them back here afterwards.
// This only decides what the browser shows: every API call is still authorised by the server.
export default function RequireAuth({ children }) {
  const { user, loggedOut } = useAuth()
  const location = useLocation()
  if (!user) {
    // After an explicit logout the next login starts at the dashboard; otherwise (never logged in, or the session
    // expired) it returns here
    const state = loggedOut ? undefined : { from: location.pathname + location.search }
    return <Navigate to="/login" replace state={state} />
  }
  return children
}
