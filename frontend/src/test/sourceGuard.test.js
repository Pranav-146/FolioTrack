import { readdirSync, readFileSync } from 'node:fs'
import { join, relative } from 'node:path'
import { describe, expect, it } from 'vitest'

// Rules that are easy to break by accident and hard to spot in review, checked on every test run.
// It reads the application source (not tests) as text, so a forbidden call fails the build wherever it appears.
// npm test runs from frontend/, so src is resolved from there (jsdom's URL can't make file paths)
const SRC = join(process.cwd(), 'src')

function sourceFiles(dir = SRC) {
  return readdirSync(dir, { withFileTypes: true }).flatMap((entry) => {
    const path = join(dir, entry.name)
    if (entry.isDirectory()) return entry.name === 'test' ? [] : sourceFiles(path)
    return /\.jsx?$/.test(entry.name) && !/\.test\.jsx?$/.test(entry.name) ? [path] : []
  })
}

function offendingLines(pattern, allowed = () => false) {
  return sourceFiles().flatMap((file) => {
    const name = relative(SRC, file).replaceAll('\\', '/')
    return readFileSync(file, 'utf8')
      .split('\n')
      .map((line, i) => ({ name, line: line.trim(), number: i + 1 }))
      .filter(({ line }) => !line.startsWith('//') && pattern.test(line))
      .filter((hit) => !allowed(hit))
      .map(({ name, number, line }) => `${name}:${number}: ${line}`)
  })
}

describe('source guard', () => {
  it('finds the application source', () => {
    expect(sourceFiles().length).toBeGreaterThan(3)
  })

  // Answers and names come from users and the LLM: they are rendered as text, never as HTML
  it('never renders raw HTML', () => {
    expect(offendingLines(/dangerouslySetInnerHTML|\.innerHTML\b|\.outerHTML\b|insertAdjacentHTML/)).toEqual([])
  })

  // The access token lives in memory only: nothing persistent for an injected script to read later
  it('never uses web storage', () => {
    expect(offendingLines(/\blocalStorage\b|\bsessionStorage\b|document\.cookie/)).toEqual([])
  })

  // Money stays an exact decimal string from the API to the screen. Converting it to a JS number would make it a
  // binary float, so these conversions are banned outright...
  it('never parses money into floats', () => {
    // One exception: the money formatter reads a BigDecimal's EXPONENT (the "+2" of "1.5E+2") as a small integer,
    // which is exact; the digits themselves stay a string.
    const exponent = ({ name, line }) => name === 'money/format.js' && /parseInt\(exponentText, 10\)/.test(line)
    expect(offendingLines(/\bparseFloat\b|\bparseInt\b|\.toFixed\(|Math\.round/, exponent)).toEqual([])
  })

  // ...and Number() is allowed only where a number is genuinely needed and is not money: chart pixel positions
  // (chart/), the whole-share quantity the user types, and a 429's Retry-After seconds. Money keeps its string.
  it('converts to Number only for chart positions, share quantities and Retry-After seconds', () => {
    const allowed = ({ name, line }) =>
      name.startsWith('chart/') ||
      /Number\(quantity\)/.test(line) ||
      (name === 'api.js' && /Number\(value\.trim\(\)\)/.test(line))
    expect(offendingLines(/\bNumber\(/, allowed)).toEqual([])
  })
})
