import { useRef, useState } from 'react'
import { Link } from 'react-router'
import { newIdempotencyKey, placeOrder } from '../api.js'
import ErrorMessage from '../components/ErrorMessage.jsx'
import Pnl from '../components/Pnl.jsx'
import { buttonPrimary, buttonSecondary, card, input, label, linkStyle, sectionTitle } from '../components/ui.js'
import { formatMoney } from '../money/format.js'

// The Idempotency-Key makes a retry safe: the server executes an order at most once per key and answers a repeat
// with the order it already has. So the key belongs to one INTENDED order, not to one HTTP request:
//  - a new key for each new order;
//  - the SAME key when the outcome is unknown (no response, or a 5xx) and the user retries that same order;
//  - the key is dropped after a definite answer (200/201: the order, filled or rejected; 4xx: a refusal, nothing
//    placed) or as soon as the order is changed.
function isOutcomeUnknown(error) {
  return error.status === 0 || error.status >= 500
}

export default function OrderForm({ instruments, disabled }) {
  const [symbol, setSymbol] = useState('')
  const [side, setSide] = useState('BUY')
  const [quantity, setQuantity] = useState('1')
  const [order, setOrder] = useState(null)
  const [error, setError] = useState(null)
  const [submitting, setSubmitting] = useState(false)
  // {key, request}: the key of the order whose outcome is still unknown, and exactly what was sent with it
  const pending = useRef(null)
  const inFlight = useRef(false)

  function edit(setter) {
    return (event) => {
      pending.current = null // a changed order is a new order
      setter(event.target.value)
    }
  }

  async function send() {
    if (inFlight.current) return
    const request = { symbol, side, quantity: Number(quantity) }
    const sameOrder = pending.current && JSON.stringify(pending.current.request) === JSON.stringify(request)
    if (!sameOrder) pending.current = { key: newIdempotencyKey(), request }

    inFlight.current = true
    setSubmitting(true)
    setError(null)
    setOrder(null)
    try {
      // Both FILLED and REJECTED are answers (201, or 200 when the server replays an order it already has)
      setOrder(await placeOrder(request, pending.current.key))
      pending.current = null
    } catch (err) {
      if (!isOutcomeUnknown(err)) pending.current = null
      setError(err)
    } finally {
      inFlight.current = false
      setSubmitting(false)
    }
  }

  function handleSubmit(event) {
    event.preventDefault()
    send()
  }

  const canRetry = error && pending.current !== null

  return (
    <section className={card} aria-labelledby="order-title">
      <h2 id="order-title" className={sectionTitle}>
        Place a market order
      </h2>
      <form className="space-y-4" onSubmit={handleSubmit}>
        <div>
          <label htmlFor="symbol" className={label}>
            Instrument
          </label>
          <select
            id="symbol"
            className={input}
            value={symbol}
            onChange={edit(setSymbol)}
            required
            disabled={disabled}
          >
            <option value="" disabled>
              Choose an instrument
            </option>
            {instruments.map((i) => (
              <option key={i.symbol} value={i.symbol}>
                {i.symbol} ({i.name}) at {formatMoney(i.currentPrice)}
              </option>
            ))}
          </select>
        </div>

        <fieldset>
          <legend className={label}>Side</legend>
          <div className="mt-1 flex gap-4">
            {[
              ['BUY', 'Buy'],
              ['SELL', 'Sell'],
            ].map(([value, text]) => (
              <label key={value} className="flex items-center gap-2 text-sm">
                <input
                  type="radio"
                  name="side"
                  value={value}
                  checked={side === value}
                  onChange={edit(setSide)}
                  className="h-4 w-4 accent-indigo-700"
                />
                {text}
              </label>
            ))}
          </div>
        </fieldset>

        <div>
          <label htmlFor="quantity" className={label}>
            Quantity
          </label>
          <input
            id="quantity"
            type="number"
            inputMode="numeric"
            min="1"
            step="1"
            className={input}
            value={quantity}
            onChange={edit(setQuantity)}
            aria-describedby="quantity-hint"
            required
          />
          <p id="quantity-hint" className="mt-1 text-xs text-slate-700">
            Whole shares. The order fills at the current simulated price.
          </p>
        </div>

        <button type="submit" className={buttonPrimary} disabled={submitting || disabled}>
          {submitting ? 'Placing…' : 'Place order'}
        </button>
      </form>

      {order && <OrderOutcome order={order} />}

      {error && canRetry && (
        <div role="alert" className="mt-4 rounded-md border border-red-300 bg-red-50 p-3 text-sm text-red-900">
          <p>
            <strong className="font-semibold">The order&apos;s outcome is unknown</strong>
            {error.status ? ` (HTTP ${error.status}).` : ' (no response from the server).'} It is safe to retry: the
            retry reuses this order&apos;s Idempotency-Key, so it can never be placed twice.
          </p>
          <button type="button" className={`${buttonSecondary} mt-2`} onClick={send} disabled={submitting}>
            Retry this order
          </button>
        </div>
      )}
      {error && !canRetry && <ErrorMessage error={error} title="The order was not placed: " />}
    </section>
  )
}

// The server's answer. A REJECTED order is a recorded business outcome (e.g. not enough cash), so it is a status
// card, not an error alert.
function OrderOutcome({ order }) {
  const filled = order.status === 'FILLED'
  const verb = order.side === 'BUY' ? (filled ? 'Bought' : 'Buy') : filled ? 'Sold' : 'Sell'
  return (
    <div
      role="status"
      className={`mt-4 rounded-md border p-3 text-sm ${
        filled ? 'border-green-300 bg-green-50 text-green-950' : 'border-amber-300 bg-amber-50 text-amber-950'
      }`}
    >
      <p>
        <span className="mr-2 rounded bg-white px-1.5 py-0.5 text-xs font-bold tracking-wide ring-1 ring-current">
          {order.status}
        </span>
        {verb} {order.quantity} {order.symbol} at {formatMoney(order.priceAtExecution)}
      </p>
      {order.realizedPnl != null && (
        <p className="mt-1">
          Realized P&amp;L on this sale: <Pnl value={order.realizedPnl} className="font-semibold" />
        </p>
      )}
      {order.rejectionReason && <p className="mt-1">Reason: {order.rejectionReason}</p>}
      {filled && (
        <p className="mt-1">
          <Link to="/" className={linkStyle}>
            See it on the dashboard
          </Link>
        </p>
      )}
    </div>
  )
}
