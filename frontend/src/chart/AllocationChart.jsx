import { card, sectionTitle } from '../components/ui.js'
import { formatMoney } from '../money/format.js'

// How the portfolio's total value splits between cash and each holding. Every weight is the server's
// (PortfolioService, BigDecimal, 2 dp): the browser neither divides nor sums. Ranked horizontal bars, one hue, on one
// baseline, so close shares can be told apart, which a pie can't do.
//
// The bar width IS the server's decimal text used as a CSS percentage ("56.57" -> width: 56.57%), so no number is
// computed from it. Each weight is rounded on its own, so the shares may add up to 99.99 or 100.01; that is said,
// not hidden by nudging one of them.

// Largest share first. Number() only to ORDER the rows: the weights are percentages with 2 decimals, not money,
// and every figure shown is still the server's text. Array.sort is stable, so ties keep cash, then holding order.
function bySizeDescending(a, b) {
  return Number(b.weight) - Number(a.weight)
}

export default function AllocationChart({ portfolio }) {
  const hasWeights = portfolio.cashWeightPercent !== null && portfolio.cashWeightPercent !== undefined
  const slices = hasWeights
    ? [
        { key: 'cash', label: 'Cash', detail: 'Simulated cash', weight: portfolio.cashWeightPercent, value: portfolio.cashBalance },
        ...portfolio.holdings.map((h) => ({
          key: h.symbol,
          label: h.symbol,
          detail: h.name,
          weight: h.weightPercent,
          value: h.marketValue,
        })),
      ].sort(bySizeDescending)
    : []

  return (
    <section aria-labelledby="allocation-title" className={card}>
      <h2 id="allocation-title" className={sectionTitle}>
        Allocation
      </h2>

      {!hasWeights ? (
        <p className="rounded-md border border-dashed border-slate-300 p-6 text-center text-sm text-slate-700">
          The total value is zero, so there is nothing to divide up yet.
        </p>
      ) : (
        <>
          <p className="mb-4 text-sm text-slate-700">
            Each line&apos;s share of the total value of {formatMoney(portfolio.totalValue)}, calculated by the server.
          </p>
          <ul aria-label="Allocation" className="space-y-3">
            {slices.map((slice) => (
              <li key={slice.key} className="grid grid-cols-[minmax(4.5rem,auto)_1fr] items-center gap-x-3 gap-y-1 sm:grid-cols-[8rem_1fr_auto]">
                <span className="text-sm">
                  <span className="font-semibold text-slate-900">{slice.label}</span>
                  <span className="sr-only"> ({slice.detail})</span>
                </span>
                <span className="tabular text-right text-sm text-slate-900 sm:order-last">
                  <span className="font-semibold">{slice.weight} %</span>
                  <span className="text-slate-700"> · {formatMoney(slice.value)}</span>
                </span>
                {/* Decorative: the name and figure above carry the same information as text */}
                <div aria-hidden="true" className="col-span-2 h-3 rounded-full bg-slate-100 sm:col-span-1" title={`${slice.label}: ${slice.weight} %`}>
                  <div data-bar className="h-3 rounded-full bg-indigo-700" style={{ width: `${slice.weight}%` }} />
                </div>
              </li>
            ))}
          </ul>
          <p className="mt-4 text-xs text-slate-700">
            Shares are rounded to 0.01 % each, so together they can be a little over or under 100 %.
          </p>
        </>
      )}
    </section>
  )
}
