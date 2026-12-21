import { useState } from 'react'
import { getInstruments, PRICE_TEXT, updateInstrumentPrice } from '../api.js'
import { useAuth } from '../auth/AuthContext.jsx'
import ErrorMessage from '../components/ErrorMessage.jsx'
import PageHeading from '../components/PageHeading.jsx'
import { EmptyState, Loading } from '../components/states.jsx'
import { buttonSecondary, card } from '../components/ui.js'
import { formatDateTime } from '../format/dates.js'
import { useApi } from '../hooks/useApi.js'
import { formatMoney } from '../money/format.js'

export default function InstrumentsPage() {
  const { isAdmin } = useAuth()
  const instruments = useApi(getInstruments, [])
  // Instruments the admin just repriced, as the server returned them, shown in place of the loaded row
  const [updated, setUpdated] = useState({})
  const [announcement, setAnnouncement] = useState(null)
  const rows = (instruments.data ?? []).map((i) => updated[i.symbol] ?? i)

  function handleUpdated(instrument) {
    setUpdated((previous) => ({ ...previous, [instrument.symbol]: instrument }))
    setAnnouncement(`${instrument.symbol} is now ${formatMoney(instrument.currentPrice)}.`)
  }

  return (
    <>
      <PageHeading
        description={
          isAdmin
            ? 'Simulated prices. As an administrator you can set a new price; holders get a new portfolio snapshot.'
            : 'Simulated prices, set by an administrator to simulate market movement.'
        }
      >
        Instruments
      </PageHeading>
      {instruments.loading && <Loading>Loading instruments…</Loading>}
      <ErrorMessage error={instruments.error} title="Instruments could not be loaded: " />
      {instruments.data && rows.length === 0 && <EmptyState title="No instruments are listed." />}
      {announcement && (
        <p role="status" className="mb-4 rounded-md border border-green-300 bg-green-50 p-3 text-sm text-green-950">
          {announcement}
        </p>
      )}
      {rows.length > 0 && (
        <section className={card}>
          <div className="overflow-x-auto">
            <table className="w-full min-w-[560px] text-left text-sm">
              <caption className="sr-only">Instruments</caption>
              <thead>
                <tr className="border-b border-slate-200 text-slate-700">
                  <th scope="col" className="px-3 py-2 font-medium">Symbol</th>
                  <th scope="col" className="px-3 py-2 font-medium">Name</th>
                  <th scope="col" className="px-3 py-2 text-right font-medium">Price</th>
                  <th scope="col" className="px-3 py-2 font-medium">Updated</th>
                  {isAdmin && (
                    <th scope="col" className="px-3 py-2 font-medium">
                      Set price
                    </th>
                  )}
                </tr>
              </thead>
              <tbody>
                {rows.map((i) => (
                  <tr key={i.symbol} className="border-b border-slate-100 align-top">
                    <th scope="row" className="px-3 py-2 font-semibold">{i.symbol}</th>
                    <td className="px-3 py-2">{i.name}</td>
                    <td className="tabular px-3 py-2 text-right">{formatMoney(i.currentPrice)}</td>
                    <td className="px-3 py-2 text-slate-700">{formatDateTime(i.updatedAt)}</td>
                    {/* Admin-only, and only as a convenience: the server enforces the ADMIN role (a USER gets 403)
                        whatever the browser shows. Non-admins never get this control. */}
                    {isAdmin && (
                      <td className="px-3 py-2">
                        <PriceEditor symbol={i.symbol} onUpdated={handleUpdated} />
                      </td>
                    )}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </section>
      )}
    </>
  )
}

// The price is kept as the typed text and sent exactly (see updateInstrumentPrice); it is never made a JS number
function PriceEditor({ symbol, onUpdated }) {
  const [text, setText] = useState('')
  const [error, setError] = useState(null)
  const [saving, setSaving] = useState(false)
  const id = `price-${symbol}`

  async function handleSubmit(event) {
    event.preventDefault()
    const value = text.trim()
    if (!PRICE_TEXT.test(value)) {
      setError({ message: 'Enter a price such as 123.45 (up to 10 digits and 2 decimals).' })
      return
    }
    setSaving(true)
    setError(null)
    try {
      onUpdated(await updateInstrumentPrice(symbol, value))
      setText('')
    } catch (err) {
      setError(err)
    } finally {
      setSaving(false)
    }
  }

  return (
    <form className="flex flex-wrap items-start gap-2" onSubmit={handleSubmit} noValidate>
      <label htmlFor={id} className="sr-only">
        New price for {symbol}
      </label>
      <input
        id={id}
        type="text"
        inputMode="decimal"
        autoComplete="off"
        placeholder="e.g. 123.45"
        className="w-28 rounded-md border border-slate-400 px-2 py-1 text-sm focus:outline-2 focus:outline-indigo-700 aria-[invalid=true]:border-red-700"
        value={text}
        onChange={(e) => setText(e.target.value)}
        aria-invalid={error ? 'true' : 'false'}
        aria-describedby={error ? `${id}-error` : undefined}
      />
      <button type="submit" className={buttonSecondary} disabled={saving} aria-label={`Update ${symbol} price`}>
        {saving ? 'Saving…' : 'Update'}
      </button>
      {error && (
        <p id={`${id}-error`} role="alert" className="w-full text-xs text-red-800">
          {error.status ? `Error ${error.status}: ` : ''}
          {error.message}
        </p>
      )}
    </form>
  )
}
