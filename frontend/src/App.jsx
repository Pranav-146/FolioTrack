import { useEffect, useState } from 'react'
import { setAccessToken, setUnauthorizedHandler } from './api.js'
import LoginForm from './components/LoginForm.jsx'
import PortfolioTable from './components/PortfolioTable.jsx'
import OrderForm from './components/OrderForm.jsx'
import AskBox from './components/AskBox.jsx'

export default function App() {
  // The logged-in user ({id, name, email, role}) or null. The token itself stays inside api.js.
  const [user, setUser] = useState(null)
  // Bumped after a FILLED order so PortfolioTable refetches; plain lifted state, no state library needed
  const [refreshKey, setRefreshKey] = useState(0)

  function logOut() {
    setAccessToken(null)
    setUser(null)
  }

  // An expired or rejected token on any call sends the user back to the login form
  useEffect(() => setUnauthorizedHandler(logOut), [])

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
