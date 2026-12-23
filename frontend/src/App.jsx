import { lazy } from 'react'
import { Navigate, Route, Routes } from 'react-router'
import RequireAuth from './auth/RequireAuth.jsx'
import Layout from './layout/Layout.jsx'
import LoginPage from './pages/LoginPage.jsx'
import { PendingOrderProvider } from './trade/PendingOrder.jsx'

// Each page behind the login is its own file, fetched the first time it is opened (Layout shows a loading line
// meanwhile), so the first screen doesn't wait for the chart library or pages not visited yet. The login page is
// in the main bundle: it is the first thing almost everyone sees.
const DashboardPage = lazy(() => import('./pages/DashboardPage.jsx'))
const TradePage = lazy(() => import('./pages/TradePage.jsx'))
const OrdersPage = lazy(() => import('./pages/OrdersPage.jsx'))
const TransactionsPage = lazy(() => import('./pages/TransactionsPage.jsx'))
const InstrumentsPage = lazy(() => import('./pages/InstrumentsPage.jsx'))
const AskPage = lazy(() => import('./pages/AskPage.jsx'))

// Every URL of the app. main.jsx wraps this in a BrowserRouter; tests use a MemoryRouter.
// PendingOrderProvider sits above the routes so an order whose outcome is unknown survives moving between pages.
export function AppRoutes() {
  return (
    <PendingOrderProvider>
      <Routes>
        <Route path="/login" element={<LoginPage mode="login" />} />
        <Route path="/register" element={<LoginPage mode="register" />} />
        <Route
          element={
            <RequireAuth>
              <Layout />
            </RequireAuth>
          }
        >
          <Route index element={<DashboardPage />} />
          <Route path="trade" element={<TradePage />} />
          <Route path="orders" element={<OrdersPage />} />
          <Route path="transactions" element={<TransactionsPage />} />
          <Route path="instruments" element={<InstrumentsPage />} />
          <Route path="ask" element={<AskPage />} />
        </Route>
        <Route path="*" element={<Navigate to="/" replace />} />
      </Routes>
    </PendingOrderProvider>
  )
}
