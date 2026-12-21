import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { describe, expect, it } from 'vitest'
import { MONEY_FIELDS } from './parseJson.js'

// Contract between the backend's DTOs and the frontend's money allowlist. Every BigDecimal in a RESPONSE record is
// money the browser must keep exact, so it must be on MONEY_FIELDS; a field missing from the list would silently
// arrive as a float. The test reads the Java records straight from the repo (npm test runs from frontend/).
const DTO_DIR = join(process.cwd(), '..', 'src', 'main', 'java', 'com', 'foliotrack', 'dto')

function bigDecimalFields(predicate) {
  const fields = new Map()
  for (const file of readdirSync(DTO_DIR).filter((name) => name.endsWith('.java') && predicate(name))) {
    for (const [, name] of readFileSync(join(DTO_DIR, file), 'utf8').matchAll(/\bBigDecimal\s+([a-z]\w*)/g)) {
      fields.set(name, [...(fields.get(name) ?? []), file.replace('.java', '')])
    }
  }
  return fields
}

// Requests are sent, not parsed; the price update is sent as exact decimal text (see api.js)
const responseFields = bigDecimalFields((name) => !name.endsWith('Request.java'))
const requestFields = bigDecimalFields((name) => name.endsWith('Request.java'))

describe('money allowlist contract', () => {
  it('finds the backend DTOs', () => {
    expect(responseFields.size).toBeGreaterThan(10)
  })

  it('covers every BigDecimal field of every response DTO', () => {
    const missing = [...responseFields.keys()].filter((name) => !MONEY_FIELDS.includes(name))
    expect(missing, `BigDecimal response fields not on MONEY_FIELDS: ${missing}`).toEqual([])
  })

  it('lists nothing that no response DTO has', () => {
    const unknown = MONEY_FIELDS.filter((name) => !responseFields.has(name))
    expect(unknown, `MONEY_FIELDS entries with no BigDecimal DTO field: ${unknown}`).toEqual([])
  })

  // The generic names are checked against the DTOs they really come from, so a future non-money "amount" elsewhere
  // shows up here
  it('maps the generic names to the DTOs they come from', () => {
    expect(responseFields.get('amount')).toEqual(['TransactionResponse'])
    expect(responseFields.get('cash')).toEqual(['SnapshotPoint'])
  })

  it('knows the only money value the browser sends', () => {
    expect(Object.fromEntries(requestFields)).toEqual({ price: ['UpdatePriceRequest'] })
  })
})
