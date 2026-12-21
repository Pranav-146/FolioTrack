import { Navigate, useLocation } from 'react-router'
import { useAuth } from './AuthContext.jsx'

// Pages behind login. A logged-out visitor goes to /login, which brings them back here afterwards.
// This only decides what the browser shows: every API call is still authorised by the server.
export default function RequireAuth({ children }) {
  const { user } = useAuth()
  const location = useLocation()
  if (!user) return <Navigate to="/login" replace state={{ from: location.pathname + location.search }} />
  return children
}
