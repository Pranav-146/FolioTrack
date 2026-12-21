import { describe, expect, it } from 'vitest'
import { MONEY_FIELDS, parseApiJson } from './parseJson.js'

// The backend writes BigDecimal as a JSON number (100000.00). A plain JSON.parse would turn it into a binary float
// before any of our code sees it, so these tests pin down that money fields arrive as their exact decimal text.
describe('parseApiJson', () => {
  it('keeps a money field as its exact decimal text, trailing zeros included', () => {
    expect(parseApiJson('{"cashBalance":100000.00}')).toEqual({ cashBalance: '100000.00' })
  })

  it('keeps an 18-digit value exact (a float would round it to ...568)', () => {
    const parsed = parseApiJson('{"totalValue":12345678901234567.89}')
    expect(parsed.totalValue).toBe('12345678901234567.89')
  })

  it('tolerates whitespace around the colon, negatives and exponents', () => {
    expect(parseApiJson('{"realizedPnl" :  -12.50, "amount":\n1E+3, "cash":0E-8}')).toEqual({
      realizedPnl: '-12.50',
      amount: '1E+3',
      cash: '0E-8',
    })
  })

  it('leaves a null money value null', () => {
    expect(parseApiJson('{"realizedPnl":null}')).toEqual({ realizedPnl: null })
  })

  it('leaves fields that are not on the allowlist as ordinary JSON', () => {
    expect(parseApiJson('{"id":7,"quantity":10,"page":0,"truncated":false,"rowCount":3}')).toEqual({
      id: 7,
      quantity: 10,
      page: 0,
      truncated: false,
      rowCount: 3,
    })
  })

  it('works inside nested objects and arrays (holdings, history points, pages)', () => {
    const text = JSON.stringify({
      holdings: [{ symbol: 'AAPL', quantity: 3, avgCost: 0, marketValue: 0 }],
      points: [{ takenAt: '2026-12-20T10:00:00Z', totalValue: 0, cash: 0 }],
      content: [{ id: 1, amount: 0 }],
    })
      // JSON.stringify can't write 2-decimal numbers, so put the exact server text in place
      .replace('"avgCost":0', '"avgCost":187.1234')
      .replace('"marketValue":0', '"marketValue":561.30')
      .replace('"totalValue":0', '"totalValue":100000.00')
      .replace('"cash":0', '"cash":99438.70')
      .replace('"amount":0', '"amount":561.30')
    expect(parseApiJson(text)).toEqual({
      holdings: [{ symbol: 'AAPL', quantity: 3, avgCost: '187.1234', marketValue: '561.30' }],
      points: [{ takenAt: '2026-12-20T10:00:00Z', totalValue: '100000.00', cash: '99438.70' }],
      content: [{ id: 1, amount: '561.30' }],
    })
  })

  // Inside a JSON string every quote is escaped (\"), so the key-then-quote-then-colon shape can't occur there
  it('does not alter a string value that contains the text of a money key', () => {
    const answer = 'You asked about "cashBalance": 5 and cashBalance:6'
    const parsed = parseApiJson(JSON.stringify({ answer, cashBalance: 1 }).replace('"cashBalance":1', '"cashBalance":1.00'))
    expect(parsed).toEqual({ answer, cashBalance: '1.00' })
  })

  it('does not touch a key that only starts or ends with a money key name', () => {
    expect(parseApiJson('{"cashBalanceX":1.5,"xamount":2.5}')).toEqual({ cashBalanceX: 1.5, xamount: 2.5 })
  })

  it('parses ordinary JSON (and primitives) unchanged', () => {
    expect(parseApiJson('[1,"a",null]')).toEqual([1, 'a', null])
  })

  it('has every money field once, all plain identifiers', () => {
    expect(new Set(MONEY_FIELDS).size).toBe(MONEY_FIELDS.length)
    for (const field of MONEY_FIELDS) expect(field).toMatch(/^[a-z][A-Za-z]*$/)
  })
})
