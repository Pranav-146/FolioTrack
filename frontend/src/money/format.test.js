import { describe, expect, it } from 'vitest'
import { formatAvgCost, formatMoney, formatSignedMoney, signOf } from './format.js'

// Oracle: Node's Intl.NumberFormat formats STRING input as an exact decimal (no float on the way). Our formatter
// must agree with it on every fixture, while doing nothing but string manipulation itself, so the result is the
// same in every browser.
const intl2 = new Intl.NumberFormat('en-US', { style: 'currency', currency: 'USD', minimumFractionDigits: 2 })
const intl4 = new Intl.NumberFormat('en-US', {
  style: 'currency',
  currency: 'USD',
  minimumFractionDigits: 4,
  maximumFractionDigits: 4,
})

const FIXTURES = [
  '0.00',
  '0',
  '1',
  '0.5',
  '12.30',
  '999.99',
  '1000.00',
  '100000.00',
  '1234567.89',
  '-1234567.89',
  '-0.01',
  '9999999999.99',
  '12345678901234567.89',
  '-9999999999999999.99',
  '1E+3',
  '1.5E+2',
  '0E-8',
  '-2.50E+1',
  '1234.5E-1',
]

describe('formatMoney', () => {
  it.each(FIXTURES)('formats %s exactly like Intl does with string input', (value) => {
    expect(formatMoney(value)).toBe(intl2.format(value))
  })

  it('renders the 18-digit fixture exactly, where the float path is wrong', () => {
    expect(formatMoney('12345678901234567.89')).toBe('$12,345,678,901,234,567.89')
    expect(intl2.format(Number('12345678901234567.89'))).not.toBe('$12,345,678,901,234,567.89')
  })

  it('always shows two decimals, whatever the scale the server sent', () => {
    expect(formatMoney('100000')).toBe('$100,000.00')
    expect(formatMoney('7.5')).toBe('$7.50')
  })

  // Rounding would hide information; the API never sends more than its scale, but if it did we'd show it all
  it('never rounds: extra non-zero decimals are shown', () => {
    expect(formatMoney('1.005')).toBe('$1.005')
    expect(formatMoney('1.0050')).toBe('$1.005')
  })

  it('shows a dash for a missing value', () => {
    expect(formatMoney(null)).toBe('—')
    expect(formatMoney(undefined)).toBe('—')
  })

  it('refuses something that is not a decimal', () => {
    expect(() => formatMoney('12abc')).toThrow(/not a decimal/)
    expect(() => formatMoney('')).toThrow(/not a decimal/)
  })
})

describe('formatAvgCost', () => {
  it.each(['187.1234', '0.0001', '1234567890123.4567', '100.5', '42'])('formats %s with four decimals', (value) => {
    expect(formatAvgCost(value)).toBe(intl4.format(value))
  })
})

describe('signOf and formatSignedMoney', () => {
  it.each([
    ['12.50', 'positive'],
    ['-0.01', 'negative'],
    ['0.00', 'zero'],
    ['-0.00', 'zero'],
    ['0E-8', 'zero'],
    ['-1E+3', 'negative'],
    [null, 'none'],
  ])('signOf(%s) is %s', (value, sign) => {
    expect(signOf(value)).toBe(sign)
  })

  // A sign character, not only colour, tells a gain from a loss
  it('prefixes gains with + and losses with −', () => {
    expect(formatSignedMoney('12.50')).toBe('+$12.50')
    expect(formatSignedMoney('-1234.5')).toBe('−$1,234.50')
    expect(formatSignedMoney('0.00')).toBe('$0.00')
    expect(formatSignedMoney(null)).toBe('—')
  })
})
