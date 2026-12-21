// Display only. Money reaches the UI as exact decimal strings (see parseJson.js) and is formatted by string
// manipulation alone: no Number(), no parseFloat, no Intl on a float. That keeps every digit of an 18-digit total
// exact in every browser. The frontend never does arithmetic on money; totals come from the server.

const DECIMAL = /^(-?)(\d+)(?:\.(\d+))?(?:[eE]([+-]?\d+))?$/

// "-1.5E+2" -> { negative: true, whole: "150", fraction: "" }. Shifting the decimal point is done on the digit
// string, so exponent forms are exact too (the backend doesn't send them today, but BigDecimal can).
function toParts(value) {
  const match = DECIMAL.exec(String(value).trim())
  if (!match) throw new TypeError(`Money value is not a decimal: ${JSON.stringify(value)}`)
  const [, sign, intDigits, fracDigits = '', exponentText = '0'] = match
  const digits = intDigits + fracDigits
  const point = intDigits.length + Number.parseInt(exponentText, 10) // where the decimal point lands in `digits`

  let whole
  let fraction
  if (point <= 0) {
    whole = '0'
    fraction = '0'.repeat(-point) + digits
  } else if (point >= digits.length) {
    whole = digits + '0'.repeat(point - digits.length)
    fraction = ''
  } else {
    whole = digits.slice(0, point)
    fraction = digits.slice(point)
  }
  whole = whole.replace(/^0+(?=\d)/, '')
  const isZero = /^0*$/.test(whole + fraction)
  return { negative: sign === '-' && !isZero, whole, fraction, isZero }
}

function format(value, decimals, positiveSign = '', negativeSign = '-') {
  if (value === null || value === undefined) return '—'
  const { negative, whole, fraction, isZero } = toParts(value)
  // Pad to the fixed number of decimals. Extra digits beyond that are kept, never rounded away: trailing zeros are
  // dropped (exact), anything else is shown as is.
  let shown = fraction.replace(/0+$/, '')
  if (shown.length < decimals) shown = shown.padEnd(decimals, '0')
  const grouped = whole.replace(/\B(?=(\d{3})+(?!\d))/g, ',')
  const sign = negative ? negativeSign : isZero ? '' : positiveSign
  return `${sign}$${grouped}${shown ? `.${shown}` : ''}`
}

// Money in the API has two decimals; avg_cost has four (NUMERIC(16,4))
export function formatMoney(value) {
  return format(value, 2)
}

export function formatAvgCost(value) {
  return format(value, 4)
}

// P&L: an explicit + or − (a real minus sign), so a gain and a loss differ in text, not only in colour
export function formatSignedMoney(value) {
  return format(value, 2, '+', '−')
}

// 'positive' | 'negative' | 'zero' | 'none', read from the string itself, never by numeric comparison
export function signOf(value) {
  if (value === null || value === undefined) return 'none'
  const { negative, isZero } = toParts(value)
  if (isZero) return 'zero'
  return negative ? 'negative' : 'positive'
}
