import { useEffect, useState } from 'react'
import { Link } from 'react-router'
import ErrorMessage from '../components/ErrorMessage.jsx'
import Pnl from '../components/Pnl.jsx'
import { buttonPrimary, buttonSecondary, card, input, label, linkStyle, sectionTitle } from '../components/ui.js'
import { formatMoney } from '../money/format.js'
import { usePendingOrder } from './PendingOrder.jsx'

// The form only edits and shows; the order being placed lives in PendingOrder.jsx, which keeps its Idempotency-Key
// for as long as its outcome is unknown. While an order is being sent, or its outcome is unknown, every input is
// locked to exactly what was sent: an edit would be a different order, and must not silently drop the key of one
// that may have executed. The user either retries it (same key, same payload) or discards it after a warning.
export default function OrderForm({ instruments, disabled }) {
  const { attempt, submit, retry, discard, clearOutcome } = usePendingOrder()
  const sending = attempt?.phase === 'sending'
  const unknown = attempt?.phase === 'unknown'
  const locked = sending || unknown

  // Coming back to the page with an unresolved order shows that order
  const initial = locked ? attempt.request : null
  const [symbol, setSymbol] = useState(initial?.symbol ?? '')
  const [side, setSide] = useState(initial?.side ?? 'BUY')
  const [quantity, setQuantity] = useState(initial ? String(initial.quantity) : '1')

  // A finished outcome belongs to this visit of the page; an unresolved order stays until it is resolved
  useEffect(() => clearOutcome, [clearOutcome])

  const shown = locked
    ? { symbol: attempt.request.symbol, side: attempt.request.side, quantity: String(attempt.request.quantity) }
    : { symbol, side, quantity }

  function edit(setter) {
    return (event) => {
      clearOutcome() // a new order: the previous answer no longer applies
      setter(event.target.value)
    }
  }

  function handleSubmit(event) {
    event.preventDefault()
    if (locked) return
    submit({ symbol, side, quantity: Number(quantity) })
  }

  function handleDiscard() {
    const { request } = attempt
    if (discard()) {
      // Start the next order from what was there, now editable
      setSymbol(request.symbol)
      setSide(request.side)
      setQuantity(String(request.quantity))
    }
  }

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
            value={shown.symbol}
            onChange={edit(setSymbol)}
            required
            disabled={disabled || locked}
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
                  checked={shown.side === value}
                  onChange={edit(setSide)}
                  disabled={locked}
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
            value={shown.quantity}
            onChange={edit(setQuantity)}
            aria-describedby="quantity-hint"
            required
            disabled={locked}
          />
          <p id="quantity-hint" className="mt-1 text-xs text-slate-700">
            Whole shares. The order fills at the current simulated price.
          </p>
        </div>

        <button type="submit" className={buttonPrimary} disabled={locked || disabled}>
          {sending ? 'Placing…' : 'Place order'}
        </button>
      </form>

      {attempt?.phase === 'done' && <OrderOutcome order={attempt.order} />}
      {unknown && <UnknownOutcome attempt={attempt} onRetry={retry} onDiscard={handleDiscard} />}
      {attempt?.phase === 'refused' && <ErrorMessage error={attempt.error} title="The order was not placed: " />}
    </section>
  )
}

// What the last answer was, in words. Only for the "unknown" case: a definite answer is shown as it is.
function describe(error) {
  if (!error.status) return 'no response from the server'
  if (error.status < 300) return `HTTP ${error.status}, but ${lowerFirst(error.message)}`
  return `HTTP ${error.status}`
}

const lowerFirst = (text) => text.charAt(0).toLowerCase() + text.slice(1)

// The order may or may not have executed. Never "not placed": the user gets the safe actions and the facts.
function UnknownOutcome({ attempt, onRetry, onDiscard }) {
  const { error, retried } = attempt
  // A refusal of the retry itself (401: the session ended; 429: too many requests; any other 4xx)
  const retryRefused = retried && error.status >= 400 && error.status < 500
  return (
    <div role="alert" className="mt-4 rounded-md border border-red-300 bg-red-50 p-3 text-sm text-red-900">
      <p>
        <strong className="font-semibold">The order&apos;s outcome is unknown</strong> (
        {retryRefused ? 'the first attempt got no readable answer' : describe(error)}). It may or may not have been
        placed.
      </p>
      {retryRefused && (
        <p className="mt-1">
          The retry was refused (HTTP {error.status}: {error.message}
          {error.retryAfterSeconds != null ? `; wait ${error.retryAfterSeconds} s` : ''}). That refusal does not show
          whether the first attempt executed.
        </p>
      )}
      <p className="mt-1">
        It is safe to retry: the retry sends the same order with the same Idempotency-Key, so it can never be placed
        twice. You can also check your{' '}
        <Link to="/orders" className={linkStyle}>
          order history
        </Link>{' '}
        first.
      </p>
      <div className="mt-2 flex flex-wrap gap-2">
        <button type="button" className={buttonSecondary} onClick={onRetry}>
          Retry this order
        </button>
        <button type="button" className={buttonSecondary} onClick={onDiscard}>
          Discard this order
        </button>
      </div>
    </div>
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
