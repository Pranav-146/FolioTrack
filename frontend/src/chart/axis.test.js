import { describe, expect, it } from 'vitest'
import { formatDate, formatTime } from '../format/dates.js'
import { formatValueTick, timeTickFormatter } from './axis.js'

describe('value axis labels', () => {
  // Labels must tell ticks apart: compact "$101K" twice for 101,000 and 101,500 would mislead
  it('writes ordinary amounts in full, so neighbouring ticks differ', () => {
    expect(formatValueTick(101000)).toBe('$101,000')
    expect(formatValueTick(101500)).toBe('$101,500')
    expect(formatValueTick(100000.25)).toBe('$100,000.25')
  })

  it('shortens only very large amounts, keeping six significant digits', () => {
    expect(formatValueTick(12345678901234)).toBe('$12.3457T')
    expect(formatValueTick(2500000000)).toBe('$2.5B')
  })
})

describe('time axis labels', () => {
  const DAY = 24 * 60 * 60 * 1000
  const at = Date.parse('2026-12-21T13:57:00Z')

  it('shows the time of day when all snapshots fall within two days', () => {
    expect(timeTickFormatter(DAY)(at)).toBe(formatTime(new Date(at).toISOString()))
  })

  it('shows dates for longer spans', () => {
    expect(timeTickFormatter(10 * DAY)(at)).toBe(formatDate(new Date(at).toISOString()))
  })
})
