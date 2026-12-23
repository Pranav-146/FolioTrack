import { Link } from 'react-router'
import { getPortfolio, getPortfolioHistory } from '../api.js'
import AllocationChart from '../chart/AllocationChart.jsx'
import PerformanceChart from '../chart/PerformanceChart.jsx'
import ErrorMessage from '../components/ErrorMessage.jsx'
import PageHeading from '../components/PageHeading.jsx'
import Pnl from '../components/Pnl.jsx'
import { EmptyState, Loading } from '../components/states.jsx'
import { card, linkStyle, sectionTitle } from '../components/ui.js'
import { useApi } from '../hooks/useApi.js'
import { formatAvgCost, formatMoney } from '../money/format.js'

// Every figure here is the server's own (BigDecimal); the browser only formats it. Nothing is summed in JS.
export default function DashboardPage() {
  const portfolio = useApi(getPortfolio, [])
  const history = useApi(getPortfolioHistory, [])

  return (
    <>
      <PageHeading description="Your simulated cash and holdings, valued at the current simulated prices.">
        Dashboard
      </PageHeading>
      <div className="space-y-6">
        {portfolio.loading && <Loading>Loading portfolio…</Loading>}
        <ErrorMessage error={portfolio.error} title="The portfolio could not be loaded: " />
        {portfolio.data && <Summary portfolio={portfolio.data} />}
        {portfolio.data && <Holdings portfolio={portfolio.data} />}
        {portfolio.data && <AllocationChart portfolio={portfolio.data} />}

        {history.loading && <Loading>Loading history…</Loading>}
        <ErrorMessage error={history.error} title="The value history could not be loaded: " />
        {history.data && <PerformanceChart history={history.data} />}
      </div>
    </>
  )
}

function Summary({ portfolio }) {
  const figures = [
    { label: 'Cash', value: <span className="tabular">{formatMoney(portfolio.cashBalance)}</span> },
    { label: 'Total value', value: <span className="tabular">{formatMoney(portfolio.totalValue)}</span> },
    { label: 'Unrealized P&L', value: <Pnl value={portfolio.totalUnrealizedPnl} /> },
    { label: 'Realized P&L', value: <Pnl value={portfolio.totalRealizedPnl} /> },
  ]
  return (
    <section aria-label="Summary">
      <dl className="grid grid-cols-1 gap-4 sm:grid-cols-2 lg:grid-cols-4">
        {figures.map(({ label, value }) => (
          <div key={label} className={card}>
            <dt className="text-sm text-slate-700">{label}</dt>
            <dd className="mt-1 text-xl font-semibold">{value}</dd>
          </div>
        ))}
      </dl>
      <p className="mt-2 text-xs text-slate-700">
        Total value is cash plus the market value of your holdings, as calculated by the server.
      </p>
    </section>
  )
}

function Holdings({ portfolio }) {
  if (portfolio.holdings.length === 0) {
    return (
      <EmptyState title="No holdings yet.">
        <Link to="/trade" className={linkStyle}>
          Place an order
        </Link>{' '}
        to buy your first shares with simulated cash.
      </EmptyState>
    )
  }
  const numeric = 'tabular px-3 py-2 text-right'
  return (
    <section className={card} aria-labelledby="holdings-title">
      <h2 id="holdings-title" className={sectionTitle}>
        Holdings
      </h2>
      <div className="overflow-x-auto">
        <table className="w-full min-w-[720px] text-left text-sm">
          <caption className="sr-only">Holdings</caption>
          <thead>
            <tr className="border-b border-slate-200 text-slate-700">
              <th scope="col" className="px-3 py-2 font-medium">Symbol</th>
              <th scope="col" className="px-3 py-2 font-medium">Name</th>
              <th scope="col" className="px-3 py-2 text-right font-medium">Qty</th>
              <th scope="col" className="px-3 py-2 text-right font-medium">Avg cost</th>
              <th scope="col" className="px-3 py-2 text-right font-medium">Price</th>
              <th scope="col" className="px-3 py-2 text-right font-medium">Market value</th>
              <th scope="col" className="px-3 py-2 text-right font-medium">Cost basis</th>
              <th scope="col" className="px-3 py-2 text-right font-medium">Unrealized P&amp;L</th>
            </tr>
          </thead>
          <tbody>
            {portfolio.holdings.map((h) => (
              <tr key={h.symbol} className="border-b border-slate-100">
                <th scope="row" className="px-3 py-2 font-semibold">{h.symbol}</th>
                <td className="px-3 py-2">{h.name}</td>
                <td className={numeric}>{h.quantity}</td>
                <td className={numeric}>{formatAvgCost(h.avgCost)}</td>
                <td className={numeric}>{formatMoney(h.currentPrice)}</td>
                <td className={numeric}>{formatMoney(h.marketValue)}</td>
                <td className={numeric}>{formatMoney(h.costBasis)}</td>
                <td className={numeric}>
                  <Pnl value={h.unrealizedPnl} />
                </td>
              </tr>
            ))}
          </tbody>
          <tfoot>
            <tr className="font-semibold">
              <th scope="row" colSpan={5} className="px-3 py-2">
                Total
              </th>
              <td className={numeric}>{formatMoney(portfolio.totalMarketValue)}</td>
              <td className={numeric}>{formatMoney(portfolio.totalCostBasis)}</td>
              <td className={numeric}>
                <Pnl value={portfolio.totalUnrealizedPnl} />
              </td>
            </tr>
          </tfoot>
        </table>
      </div>
    </section>
  )
}
