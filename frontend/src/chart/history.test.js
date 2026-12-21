import { describe, expect, it } from 'vitest'
import { toChartPoints } from './history.js'

const POINTS = [
  { takenAt: '2026-12-01T09:00:00Z', totalValue: '100000.00', cash: '100000.00' },
  { takenAt: '2026-12-01T09:05:00Z', totalValue: '99990.50', cash: '99438.70' },
  { takenAt: '2026-12-19T16:30:00Z', totalValue: '12345678901234567.89', cash: '1.00' },
]

describe('toChartPoints', () => {
  // One chart point per real snapshot: nothing added, dropped, resampled or interpolated
  it('maps each snapshot to exactly one point, in the same order', () => {
    const chart = toChartPoints(POINTS)
    expect(chart).toHaveLength(POINTS.length)
    expect(chart.map((p) => p.takenAt)).toEqual(POINTS.map((p) => p.takenAt))
  })

  // The x position is the snapshot's real time, so a 5-minute gap and an 18-day gap look different
  it('places each point at its real timestamp', () => {
    expect(toChartPoints(POINTS).map((p) => p.time)).toEqual(POINTS.map((p) => Date.parse(p.takenAt)))
  })

  // The number is only for the pixel position; what the user reads is the exact server string
  it('keeps the exact value text next to the plotting number', () => {
    const [, , last] = toChartPoints(POINTS)
    expect(last.totalValue).toBe('12345678901234567.89')
    expect(typeof last.y).toBe('number')
  })

  it('returns nothing for no snapshots', () => {
    expect(toChartPoints([])).toEqual([])
  })
})
