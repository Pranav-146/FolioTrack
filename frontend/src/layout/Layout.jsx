import { useState } from 'react'
import { NavLink, Outlet } from 'react-router'
import { useAuth } from '../auth/AuthContext.jsx'
import SimulatedNotice from '../components/SimulatedNotice.jsx'
import { buttonSecondary } from '../components/ui.js'

export const NAV_LINKS = [
  { to: '/', label: 'Dashboard', end: true },
  { to: '/trade', label: 'Trade' },
  { to: '/orders', label: 'Orders' },
  { to: '/transactions', label: 'Transactions' },
  { to: '/instruments', label: 'Instruments' },
  { to: '/ask', label: 'Ask' },
]

// The frame around every logged-in page. NavLink marks the current page with aria-current="page".
export default function Layout() {
  const { user, isAdmin, signOut } = useAuth()
  const [loggingOut, setLoggingOut] = useState(false)

  async function handleLogout() {
    setLoggingOut(true)
    await signOut() // never throws; the session ends either way
  }

  return (
    <div className="min-h-screen bg-slate-50 text-slate-900">
      <a
        href="#main"
        className="sr-only focus:not-sr-only focus:absolute focus:left-2 focus:top-2 focus:z-10 focus:rounded focus:bg-white focus:px-3 focus:py-2"
      >
        Skip to content
      </a>
      <header className="bg-white shadow-sm">
        <div className="mx-auto flex max-w-6xl flex-wrap items-center justify-between gap-3 px-4 py-3">
          <span className="text-lg font-semibold">FolioTrack</span>
          <nav aria-label="Main">
            <ul className="flex flex-wrap gap-1">
              {NAV_LINKS.map((link) => (
                <li key={link.to}>
                  <NavLink
                    to={link.to}
                    end={link.end}
                    className={({ isActive }) =>
                      `block rounded-md px-3 py-1.5 text-sm font-medium focus-visible:outline-2 focus-visible:outline-indigo-700 ${
                        isActive ? 'bg-indigo-50 text-indigo-900' : 'text-slate-700 hover:bg-slate-100'
                      }`
                    }
                  >
                    {link.label}
                  </NavLink>
                </li>
              ))}
            </ul>
          </nav>
          <div className="flex items-center gap-3 text-sm">
            <span className="text-slate-700">
              Signed in as <span className="font-medium text-slate-900">{user.name}</span>
            </span>
            {isAdmin && (
              <span className="rounded bg-slate-800 px-2 py-0.5 text-xs font-semibold tracking-wide text-white">
                ADMIN
              </span>
            )}
            <button type="button" className={buttonSecondary} onClick={handleLogout} disabled={loggingOut}>
              Log out
            </button>
          </div>
        </div>
        <SimulatedNotice />
      </header>
      <main id="main" className="mx-auto max-w-6xl px-4 py-6">
        <Outlet />
      </main>
    </div>
  )
}
