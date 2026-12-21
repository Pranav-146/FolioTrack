import { useState } from 'react'
import { getOrders } from '../api.js'
import ErrorMessage from '../components/ErrorMessage.jsx'
import PageHeading from '../components/PageHeading.jsx'
import Pager from '../components/Pager.jsx'
import Pnl from '../components/Pnl.jsx'
import { EmptyState, Loading } from '../components/states.jsx'
import { card } from '../components/ui.js'
import { formatDateTime } from '../format/dates.js'
import { useApi } from '../hooks/useApi.js'
import { formatMoney } from '../money/format.js'

export const PAGE_SIZE = 20

export default function OrdersPage() {
  const [page, setPage] = useState(0)
  const orders = useApi(() => getOrders(page, PAGE_SIZE), [page])
  const rows = orders.data?.content ?? []

  return (
    <>
      <PageHeading description="Every order you placed, newest first, including rejected ones.">Orders</PageHeading>
      {orders.loading && !orders.data && <Loading>Loading orders…</Loading>}
      <ErrorMessage error={orders.error} title="Orders could not be loaded: " />
      {orders.data && rows.length === 0 && (
        <EmptyState title="No orders yet.">Orders you place on the Trade page appear here.</EmptyState>
      )}
      {rows.length > 0 && (
        <section className={card} aria-busy={orders.loading}>
          <div className="overflow-x-auto">
            <table className="w-full min-w-[760px] text-left text-sm">
              <caption className="sr-only">Orders</caption>
              <thead>
                <tr className="border-b border-slate-200 text-slate-700">
                  <th scope="col" className="px-3 py-2 font-medium">Time</th>
                  <th scope="col" className="px-3 py-2 font-medium">Symbol</th>
                  <th scope="col" className="px-3 py-2 font-medium">Side</th>
                  <th scope="col" className="px-3 py-2 text-right font-medium">Qty</th>
                  <th scope="col" className="px-3 py-2 text-right font-medium">Price</th>
                  <th scope="col" className="px-3 py-2 font-medium">Status</th>
                  <th scope="col" className="px-3 py-2 text-right font-medium">Realized P&amp;L</th>
                </tr>
              </thead>
              <tbody>
                {rows.map((o) => (
                  <tr key={o.id} className="border-b border-slate-100 align-top">
                    <td className="px-3 py-2 whitespace-nowrap">
                      <time dateTime={o.createdAt}>{formatDateTime(o.createdAt)}</time>
                    </td>
                    <td className="px-3 py-2 font-semibold">{o.symbol}</td>
                    <td className="px-3 py-2">{o.side}</td>
                    <td className="tabular px-3 py-2 text-right">{o.quantity}</td>
                    <td className="tabular px-3 py-2 text-right">{formatMoney(o.priceAtExecution)}</td>
                    <td className="px-3 py-2">
                      <span
                        className={`rounded px-1.5 py-0.5 text-xs font-bold tracking-wide ${
                          o.status === 'FILLED' ? 'bg-green-100 text-green-900' : 'bg-amber-100 text-amber-950'
                        }`}
                      >
                        {o.status}
                      </span>
                      {o.rejectionReason && <p className="mt-1 text-slate-800">{o.rejectionReason}</p>}
                    </td>
                    <td className="px-3 py-2 text-right">
                      {o.realizedPnl != null ? <Pnl value={o.realizedPnl} /> : <span className="text-slate-700">—</span>}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <Pager data={orders.data} noun="order" onPage={setPage} busy={orders.loading} />
        </section>
      )}
    </>
  )
}
