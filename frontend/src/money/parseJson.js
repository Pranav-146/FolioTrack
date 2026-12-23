// Money arrives from the API as JSON numbers (Jackson writes BigDecimal as 100000.00). JSON.parse would turn those
// into binary floats, which can't hold most decimals exactly and lose digits beyond about 15 significant ones; the
// snapshot columns are NUMERIC(18,2) and the server-computed totals have no bound at all.
//
// So before parsing, the value of every money field is put in quotes in the raw text, and it reaches the app as its
// exact decimal string ("100000.00"). One code path, the same in every browser.
//
// Why a text substitution is safe: inside a JSON string every quote is written \" , so the shape
// "<key>" <spaces> : <number> can only ever match a real key and its value, never text inside a string.
//
// MONEY_FIELDS must list every BigDecimal field of every response DTO; moneyAllowlist.contract.test.js reads the
// Java records and fails if one is missing (or listed here without existing). Two of them are not money but the
// allocation weights (percent, 2 dp): exact server decimals too, so they are kept as the server wrote them.
export const MONEY_FIELDS = Object.freeze([
  // PortfolioResponse
  'cashBalance',
  'totalMarketValue',
  'totalCostBasis',
  'totalUnrealizedPnl',
  'totalValue',
  'totalRealizedPnl',
  'cashWeightPercent',
  // HoldingResponse (avgCost has four decimals)
  'avgCost',
  'currentPrice',
  'marketValue',
  'costBasis',
  'unrealizedPnl',
  'weightPercent',
  // OrderResponse
  'priceAtExecution',
  'realizedPnl',
  // TransactionResponse
  'amount',
  // SnapshotPoint (also marketValue, costBasis, realizedPnl, totalValue)
  'cash',
])

// "<money key>" then optional whitespace, a colon, optional whitespace, then a complete JSON number
// (sign, integer part, optional fraction, optional exponent). null doesn't match, so it stays null.
const MONEY_VALUE = new RegExp(`("(?:${MONEY_FIELDS.join('|')})"\\s*:\\s*)(-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)`, 'g')

export function parseApiJson(text) {
  return JSON.parse(text.replace(MONEY_VALUE, '$1"$2"'))
}
