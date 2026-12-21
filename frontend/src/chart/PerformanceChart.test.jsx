import { render, screen, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { formatDateTime } from '../format/dates.js'
import PerformanceChart from './PerformanceChart.jsx'

const WINDOW = { from: '2026-11-20T12:00:00Z', to: '2026-12-20T12:00:00Z' }

function history(points, truncated = false) {
  return { ...WINDOW, truncated, points }
}

const P1 = { takenAt: '2026-12-01T09:00:00Z', totalValue: '100000.00' }
const P2 = { takenAt: '2026-12-01T09:05:00Z', totalValue: '99990.50' }
const P3 = { takenAt: '2026-12-19T16:30:00Z', totalValue: '12345678901234567.89' }

describe('PerformanceChart', () => {
  // The header says which window the data covers, so it never reads as all-time history
  it('shows the window the server actually used', () => {
    render(<PerformanceChart history={history([P1, P2])} />)
    expect(screen.getByText(new RegExp(`${escape(formatDateTime(WINDOW.from))}.*${escape(formatDateTime(WINDOW.to))}`)))
      .toBeInTheDocument()
  })

  it('explains an empty window instead of drawing anything', () => {
    render(<PerformanceChart history={history([])} />)
    expect(screen.getByText(/no snapshots in this window/i)).toBeInTheDocument()
    expect(screen.getByText(/recorded when you register, after each filled order and when a price changes/i))
      .toBeInTheDocument()
    expect(screen.queryByRole('img')).not.toBeInTheDocument()
  })

  // One point is not a trend: no line is drawn, the single value is stated
  it('states a single snapshot instead of drawing a line', () => {
    render(<PerformanceChart history={history([P1])} />)
    expect(screen.getByText(/only one snapshot/i)).toBeInTheDocument()
    expect(screen.getByText('$100,000.00')).toBeInTheDocument()
    expect(screen.getByText(formatDateTime(P1.takenAt))).toBeInTheDocument()
    expect(screen.queryByRole('img')).not.toBeInTheDocument()
  })

  it('draws two or more snapshots, with a text alternative listing every point exactly', () => {
    render(<PerformanceChart history={history([P1, P2, P3])} />)
    expect(screen.getByRole('img', { name: /portfolio value.*3 snapshots/i })).toBeInTheDocument()

    const table = screen.getByRole('table', { name: /snapshots/i })
    const rows = within(table).getAllByRole('row').slice(1) // skip the header row
    expect(rows).toHaveLength(3)
    expect(rows[2]).toHaveTextContent('$12,345,678,901,234,567.89')
    expect(rows[2]).toHaveTextContent(formatDateTime(P3.takenAt))
  })

  it('says when the window held more snapshots than were sent', () => {
    render(<PerformanceChart history={history([P1, P2], true)} />)
    expect(screen.getByText(/only the most recent 2 snapshots/i)).toBeInTheDocument()
  })

  it('has no truncation notice otherwise', () => {
    render(<PerformanceChart history={history([P1, P2])} />)
    expect(screen.queryByText(/most recent/i)).not.toBeInTheDocument()
  })
})

function escape(text) {
  return text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
}
