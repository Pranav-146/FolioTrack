import { useState } from 'react'
import { getTransactions } from '../api.js'
import ErrorMessage from '../components/ErrorMessage.jsx'
import PageHeading from '../components/PageHeading.jsx'
import Pager from '../components/Pager.jsx'
import { EmptyState, Loading } from '../components/states.jsx'
import { card } from '../components/ui.js'
import { formatDateTime } from '../format/dates.js'
import { useApi } from '../hooks/useApi.js'
import { formatMoney } from '../money/format.js'
import { PAGE_SIZE } from './OrdersPage.jsx'

// Cash movements: one per filled order (a BUY spends cash, a SELL brings it in)
export default function TransactionsPage() {
  const [page, setPage] = useState(0)
  const transactions = useApi(() => getTransactions(page, PAGE_SIZE), [page])
  const rows = transactions.data?.content ?? []

  return (
    <>
      <PageHeading description="Simulated cash movements from filled orders, newest first.">Transactions</PageHeading>
      {transactions.loading && !transactions.data && <Loading>Loading transactions…</Loading>}
      <ErrorMessage error={transactions.error} title="Transactions could not be loaded: " />
      {transactions.data && rows.length === 0 && (
        <EmptyState title="No transactions yet.">Each filled order records one cash movement here.</EmptyState>
      )}
      {rows.length > 0 && (
        <section className={card} aria-busy={transactions.loading}>
          <div className="overflow-x-auto">
            <table className="w-full min-w-[560px] text-left text-sm">
              <caption className="sr-only">Transactions</caption>
              <thead>
                <tr className="border-b border-slate-200 text-slate-700">
                  <th scope="col" className="px-3 py-2 font-medium">Time</th>
                  <th scope="col" className="px-3 py-2 font-medium">Type</th>
                  <th scope="col" className="px-3 py-2 text-right font-medium">Amount</th>
                  <th scope="col" className="px-3 py-2 font-medium">Order</th>
                </tr>
              </thead>
              <tbody>
                {rows.map((t) => (
                  <tr key={t.id} className="border-b border-slate-100">
                    <td className="px-3 py-2 whitespace-nowrap">
                      <time dateTime={t.createdAt}>{formatDateTime(t.createdAt)}</time>
                    </td>
                    <td className="px-3 py-2">{t.type}</td>
                    <td className="tabular px-3 py-2 text-right">{formatMoney(t.amount)}</td>
                    <td className="px-3 py-2 text-slate-800">#{t.orderId}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <Pager data={transactions.data} noun="transaction" onPage={setPage} busy={transactions.loading} />
        </section>
      )}
    </>
  )
}
