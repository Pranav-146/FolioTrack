import { Navigate, Route, Routes } from 'react-router'
import RequireAuth from './auth/RequireAuth.jsx'
import Layout from './layout/Layout.jsx'
import AskPage from './pages/AskPage.jsx'
import DashboardPage from './pages/DashboardPage.jsx'
import InstrumentsPage from './pages/InstrumentsPage.jsx'
import LoginPage from './pages/LoginPage.jsx'
import OrdersPage from './pages/OrdersPage.jsx'
import TradePage from './pages/TradePage.jsx'
import TransactionsPage from './pages/TransactionsPage.jsx'
import { PendingOrderProvider } from './trade/PendingOrder.jsx'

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
