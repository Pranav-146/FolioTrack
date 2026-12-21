import { getInstruments } from '../api.js'
import ErrorMessage from '../components/ErrorMessage.jsx'
import PageHeading from '../components/PageHeading.jsx'
import { Loading } from '../components/states.jsx'
import { card, sectionTitle } from '../components/ui.js'
import { formatDateTime } from '../format/dates.js'
import { useApi } from '../hooks/useApi.js'
import { formatMoney } from '../money/format.js'
import OrderForm from '../trade/OrderForm.jsx'

export default function TradePage() {
  const instruments = useApi(getInstruments, [])
  const list = instruments.data ?? []

  return (
    <>
      <PageHeading description="Market orders fill immediately at the current simulated price, or are rejected with a reason.">
        Trade
      </PageHeading>
      <div className="grid gap-6 lg:grid-cols-2">
        <div>
          {instruments.loading && <Loading>Loading instruments…</Loading>}
          <ErrorMessage error={instruments.error} title="The instruments could not be loaded: " />
          <OrderForm instruments={list} disabled={!instruments.data} />
        </div>
        {instruments.data && (
          <section className={card} aria-labelledby="prices-title">
            <h2 id="prices-title" className={sectionTitle}>
              Current simulated prices
            </h2>
            <div className="overflow-x-auto">
              <table className="w-full text-left text-sm">
                <caption className="sr-only">Current prices</caption>
                <thead>
                  <tr className="border-b border-slate-200 text-slate-700">
                    <th scope="col" className="py-2 pr-3 font-medium">Symbol</th>
                    <th scope="col" className="py-2 pr-3 font-medium">Name</th>
                    <th scope="col" className="py-2 pr-3 text-right font-medium">Price</th>
                    <th scope="col" className="py-2 text-right font-medium">Updated</th>
                  </tr>
                </thead>
                <tbody>
                  {list.map((i) => (
                    <tr key={i.symbol} className="border-b border-slate-100">
                      <th scope="row" className="py-2 pr-3 font-semibold">{i.symbol}</th>
                      <td className="py-2 pr-3">{i.name}</td>
                      <td className="tabular py-2 pr-3 text-right">{formatMoney(i.currentPrice)}</td>
                      <td className="py-2 text-right text-slate-700">{formatDateTime(i.updatedAt)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </section>
        )}
      </div>
    </>
  )
}
