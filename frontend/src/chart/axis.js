import { formatDate, formatTime } from '../format/dates.js'

// Axis tick labels. Ticks are positions the chart picks, not data (exact values are in the tooltip and the table),
// but they must still tell neighbouring ticks apart and not suggest a precision or a range that isn't there.

const full = new Intl.NumberFormat('en-US', {
  style: 'currency',
  currency: 'USD',
  minimumFractionDigits: 0,
  maximumFractionDigits: 2,
})
const compact = new Intl.NumberFormat('en-US', {
  style: 'currency',
  currency: 'USD',
  notation: 'compact',
  maximumSignificantDigits: 6,
})

// In full up to a billion ("$101,500"); only bigger amounts are shortened ("$12.3457T"), to fit the axis
export function formatValueTick(value) {
  return Math.abs(value) >= 1e9 ? compact.format(value) : full.format(value)
}

const TWO_DAYS = 2 * 24 * 60 * 60 * 1000

// When every snapshot falls within two days, dates alone would label every tick the same: use the time of day
export function timeTickFormatter(spanMs) {
  const format = spanMs <= TWO_DAYS ? formatTime : formatDate
  return (time) => format(new Date(time).toISOString())
}
