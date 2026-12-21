import { formatSignedMoney, signOf } from '../money/format.js'

// A profit or loss: the sign is written out (+ or −), and colour only reinforces it. green-700 and red-700 both
// pass 4.5:1 contrast on white.
const COLOURS = { positive: 'text-green-700', negative: 'text-red-700', zero: 'text-slate-900', none: 'text-slate-700' }

export default function Pnl({ value, className = '' }) {
  return <span className={`tabular ${COLOURS[signOf(value)]} ${className}`}>{formatSignedMoney(value)}</span>
}
