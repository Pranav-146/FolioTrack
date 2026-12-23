import { render, screen, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { parseApiJson } from '../money/parseJson.js'
import AllocationChart from './AllocationChart.jsx'

// Weights exactly as the backend writes them (BigDecimal, 2 dp). They sum to 100.01: each is rounded on its own.
const PORTFOLIO = parseApiJson(
  '{"cashBalance":99438.70,"cashWeightPercent":98.84,"totalValue":100608.70,"holdings":[' +
    '{"symbol":"AAPL","name":"Apple Inc.","marketValue":570.00,"weightPercent":0.57},' +
    '{"symbol":"KO","name":"Coca-Cola","marketValue":600.00,"weightPercent":0.60}]}',
)

function rows() {
  return within(screen.getByRole('list', { name: 'Allocation' })).getAllByRole('listitem')
}

describe('allocation chart', () => {
  it('lists cash and every holding, largest share first, with the server weight and value', () => {
    render(<AllocationChart portfolio={PORTFOLIO} />)

    const items = rows()
    expect(items.map((item) => item.textContent)).toEqual([
      expect.stringMatching(/^Cash.*98\.84 %.*\$99,438\.70/),
      expect.stringMatching(/^KO.*0\.60 %.*\$600\.00/),
      expect.stringMatching(/^AAPL.*0\.57 %.*\$570\.00/),
    ])
  })

  it('draws each bar at exactly the server weight, with no client arithmetic', () => {
    render(<AllocationChart portfolio={PORTFOLIO} />)

    // The browser's CSS parser drops trailing zeros ("0.60%" -> "0.6%"): the same width, not a recalculated one
    const widths = rows().map((item) => item.querySelector('[data-bar]').style.width)
    expect(widths).toEqual(['98.84%', '0.6%', '0.57%'])
  })

  it('says the weights are rounded one by one instead of forcing them to 100', () => {
    render(<AllocationChart portfolio={PORTFOLIO} />)

    expect(screen.getByText(/rounded to 0\.01 % each, so together they can be a little over or under 100 %/i))
      .toBeInTheDocument()
  })

  it('hides the bars from screen readers, which read the names and figures instead', () => {
    render(<AllocationChart portfolio={PORTFOLIO} />)

    for (const item of rows()) {
      expect(item.querySelector('[data-bar]').closest('[aria-hidden="true"]')).not.toBeNull()
    }
  })

  it('shows no weights at all when the total value is zero', () => {
    const empty = parseApiJson('{"cashBalance":0.00,"cashWeightPercent":null,"totalValue":0.00,"holdings":[]}')
    render(<AllocationChart portfolio={empty} />)

    expect(screen.queryByRole('list', { name: 'Allocation' })).toBeNull()
    expect(screen.getByText(/total value is zero, so there is nothing to divide up/i)).toBeInTheDocument()
  })

  it('shows all cash as a single full bar', () => {
    const cashOnly = parseApiJson(
      '{"cashBalance":100000.00,"cashWeightPercent":100.00,"totalValue":100000.00,"holdings":[]}',
    )
    render(<AllocationChart portfolio={cashOnly} />)

    expect(rows()).toHaveLength(1)
    expect(rows()[0]).toHaveTextContent('100.00 %')
    expect(rows()[0].querySelector('[data-bar]').style.width).toBe('100%')
  })
})
