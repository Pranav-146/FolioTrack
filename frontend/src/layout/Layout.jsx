import { useState } from 'react'
import { Link, NavLink, Outlet, useLocation } from 'react-router'
import { useAuth } from '../auth/AuthContext.jsx'
import SimulatedNotice from '../components/SimulatedNotice.jsx'
import { buttonSecondary, linkStyle } from '../components/ui.js'
import { usePendingOrder } from '../trade/PendingOrder.jsx'
import PageBoundary from './PageBoundary.jsx'

// A confirmed logout discards the unresolved order: the next login may be someone else, and the key is only safe
// to reuse for the user it was sent for. The user is told to check the order history instead.
export const LOGOUT_WARNING =
  "An order's outcome is still unknown. Logging out discards its retry key, so after you log in again it can't be " +
  'retried safely: check your order history first. Log out anyway?'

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
  const { attempt, unresolved, forget } = usePendingOrder()
  const { pathname } = useLocation()

  async function handleLogout() {
    if (unresolved) {
      if (!window.confirm(LOGOUT_WARNING)) return
      forget()
    }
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
        {/* The trade form shows the order itself; every other page says it is waiting */}
        {attempt?.phase === 'unknown' && pathname !== '/trade' && (
          <div role="alert" className="mb-4 rounded-md border border-red-300 bg-red-50 p-3 text-sm text-red-900">
            <strong className="font-semibold">An order&apos;s outcome is unknown.</strong> Its retry key is kept until
            you resolve it.{' '}
            <Link to="/trade" className={linkStyle}>
              Review it on the Trade page
            </Link>
          </div>
        )}
        <PageBoundary key={pathname}>
          <Outlet />
        </PageBoundary>
      </main>
    </div>
  )
}
