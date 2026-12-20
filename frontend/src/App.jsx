import { useEffect, useState } from 'react'
import { logout, setAccessToken, setUnauthorizedHandler } from './api.js'
import LoginForm from './components/LoginForm.jsx'
import PortfolioTable from './components/PortfolioTable.jsx'
import OrderForm from './components/OrderForm.jsx'
import AskBox from './components/AskBox.jsx'

export default function App() {
  // The logged-in user ({id, name, email, role}) or null. The token itself stays inside api.js.
  const [user, setUser] = useState(null)
  // Bumped after a FILLED order so PortfolioTable refetches; plain lifted state, no state library needed
  const [refreshKey, setRefreshKey] = useState(0)

  // Forget the session locally: back to the login form
  function clearSession() {
    setAccessToken(null)
    setUser(null)
  }

  // The Log out button: revoke the token on the server first, then clear locally. If the server call fails
  // (offline, token already expired) the user is still logged out of this page.
  async function logOut() {
    try {
      await logout()
    } catch {
      // nothing more to do: the local session is cleared below either way
    }
    clearSession()
  }

  // An expired or rejected token on any call sends the user back to the login form.
  // clearSession, not logOut: the token was just refused, so there is nothing to revoke.
  useEffect(() => setUnauthorizedHandler(clearSession), [])

  function handleLoggedIn(auth) {
    setAccessToken(auth.accessToken)
    setUser(auth.user)
  }

  if (!user) {
    return (
      <main>
        <header>
          <h1>FolioTrack</h1>
        </header>
        <LoginForm onLoggedIn={handleLoggedIn} />
      </main>
    )
  }

  return (
    <main>
      <header>
        <h1>FolioTrack</h1>
        <div className="session">
          Signed in as <strong>{user.name}</strong>
          {user.role === 'ADMIN' && <span className="badge">ADMIN</span>}
          <button type="button" onClick={logOut}>
            Log out
          </button>
        </div>
      </header>
      <PortfolioTable refreshKey={refreshKey} />
      <div className="columns">
        {/* key={user.id} resets each form's state when a different user logs in */}
        <OrderForm key={`order-${user.id}`} onFilled={() => setRefreshKey((k) => k + 1)} />
        <AskBox key={`ask-${user.id}`} />
      </div>
    </main>
  )
}
