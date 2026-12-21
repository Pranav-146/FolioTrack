import { CartesianGrid, Line, LineChart, ResponsiveContainer, Tooltip, XAxis, YAxis } from 'recharts'
import { card, sectionTitle } from '../components/ui.js'
import { formatDate, formatDateTime } from '../format/dates.js'
import { formatMoney } from '../money/format.js'
import { toChartPoints } from './history.js'

// Portfolio value over time, drawn ONLY from GET /api/me/portfolio/history: real snapshots recorded at
// registration, after each filled order and when a price changes. No backfill, no invented points.
//
// The line is a step (stepAfter): a snapshot is taken whenever the value changes, so between two snapshots the
// value really was flat. A sloped line would claim values that never existed.

// Axis ticks are positions Recharts picks, not data, so a compact rounded label is fine there; the exact values
// are in the tooltip and the table.
const compact = new Intl.NumberFormat('en-US', { style: 'currency', currency: 'USD', notation: 'compact' })

function SnapshotTooltip({ active, payload }) {
  if (!active || !payload?.length) return null
  const point = payload[0].payload
  return (
    <div className="rounded-md border border-slate-300 bg-white px-3 py-2 text-sm shadow">
      <p className="text-slate-700">{formatDateTime(point.takenAt)}</p>
      <p className="tabular font-semibold">{formatMoney(point.totalValue)}</p>
    </div>
  )
}

export default function PerformanceChart({ history }) {
  const { from, to, truncated, points } = history
  const chartPoints = toChartPoints(points)

  return (
    <section aria-labelledby="performance-title" className={card}>
      <h2 id="performance-title" className={sectionTitle}>
        Portfolio value
      </h2>
      <p className="mb-4 text-sm text-slate-700">
        Snapshots from {formatDateTime(from)} to {formatDateTime(to)}.
      </p>

      {truncated && (
        <p className="mb-4 rounded-md border border-amber-300 bg-amber-50 p-3 text-sm text-amber-950">
          This window holds more snapshots than can be shown at once: only the most recent {points.length} snapshots
          are plotted.
        </p>
      )}

      {points.length === 0 && (
        <div className="rounded-md border border-dashed border-slate-300 p-6 text-center text-sm text-slate-700">
          <p className="font-medium text-slate-900">No snapshots in this window yet.</p>
          <p className="mt-1">
            Snapshots are recorded when you register, after each filled order and when a price changes. The chart
            appears once there are at least two.
          </p>
        </div>
      )}

      {points.length === 1 && (
        <div className="rounded-md border border-dashed border-slate-300 p-6 text-center text-sm text-slate-700">
          <p className="font-medium text-slate-900">Only one snapshot so far, so there is no trend to draw yet.</p>
          <p className="mt-2">
            <span className="tabular text-lg font-semibold text-slate-900">{formatMoney(points[0].totalValue)}</span>
            {' at '}
            <time dateTime={points[0].takenAt}>{formatDateTime(points[0].takenAt)}</time>
          </p>
        </div>
      )}

      {points.length >= 2 && (
        <>
          <div
            role="img"
            aria-label={`Portfolio value from ${formatDateTime(points[0].takenAt)} to ${formatDateTime(
              points.at(-1).takenAt,
            )}, ${points.length} snapshots. The exact values are in the table below.`}
            className="h-72 w-full"
          >
            <ResponsiveContainer width="100%" height="100%" initialDimension={{ width: 600, height: 288 }}>
              <LineChart data={chartPoints} margin={{ top: 8, right: 16, bottom: 8, left: 8 }}>
                <CartesianGrid stroke="#e2e8f0" strokeDasharray="3 3" />
                {/* A real time axis: points sit at their timestamps, not at evenly spaced categories */}
                <XAxis
                  dataKey="time"
                  type="number"
                  scale="time"
                  domain={['dataMin', 'dataMax']}
                  tickFormatter={(time) => formatDate(new Date(time).toISOString())}
                  tick={{ fill: '#334155', fontSize: 12 }}
                />
                <YAxis
                  dataKey="y"
                  domain={['auto', 'auto']}
                  width={72}
                  tickFormatter={(value) => compact.format(value)}
                  tick={{ fill: '#334155', fontSize: 12 }}
                />
                <Tooltip content={<SnapshotTooltip />} />
                <Line
                  type="stepAfter"
                  dataKey="y"
                  stroke="#4338ca"
                  strokeWidth={2}
                  dot={{ r: 3, fill: '#4338ca' }}
                  isAnimationActive={false}
                />
              </LineChart>
            </ResponsiveContainer>
          </div>
          <details className="mt-4 text-sm">
            <summary className="cursor-pointer font-medium text-indigo-700">View the snapshots as a table</summary>
            <div className="mt-2 max-h-64 overflow-auto">
              <table className="w-full text-left">
                <caption className="sr-only">Portfolio value snapshots</caption>
                <thead>
                  <tr className="border-b border-slate-200 text-slate-700">
                    <th scope="col" className="py-1 pr-4 font-medium">
                      Time
                    </th>
                    <th scope="col" className="py-1 text-right font-medium">
                      Total value
                    </th>
                  </tr>
                </thead>
                <tbody>
                  {points.map((point) => (
                    <tr key={point.takenAt} className="border-b border-slate-100">
                      <td className="py-1 pr-4">
                        <time dateTime={point.takenAt}>{formatDateTime(point.takenAt)}</time>
                      </td>
                      <td className="tabular py-1 text-right">{formatMoney(point.totalValue)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </details>
        </>
      )}
    </section>
  )
}
