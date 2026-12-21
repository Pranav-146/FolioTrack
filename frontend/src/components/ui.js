// Shared Tailwind class lists, so every page's controls look and behave the same (focus rings included).
// The palette is deliberately neutral (slate with an indigo accent): FolioTrack is a simulation and should not look
// like a real brokerage.
const focusRing = 'focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-indigo-700'

export const buttonPrimary =
  'inline-flex items-center justify-center rounded-md bg-indigo-700 px-4 py-2 text-sm font-medium text-white ' +
  `hover:bg-indigo-800 disabled:cursor-not-allowed disabled:opacity-60 ${focusRing}`

export const buttonSecondary =
  'inline-flex items-center justify-center rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm ' +
  `font-medium text-slate-800 hover:bg-slate-100 disabled:cursor-not-allowed disabled:opacity-60 ${focusRing}`

export const linkStyle = `font-medium text-indigo-700 underline underline-offset-2 hover:text-indigo-900 ${focusRing}`

export const input =
  'mt-1 block w-full rounded-md border border-slate-400 bg-white px-3 py-2 text-sm text-slate-900 ' +
  'focus:border-indigo-700 focus:outline-2 focus:outline-indigo-700 aria-[invalid=true]:border-red-700'

export const label = 'block text-sm font-medium text-slate-800'

export const card = 'rounded-lg border border-slate-200 bg-white p-4 shadow-sm sm:p-6'

export const sectionTitle = 'mb-3 text-lg font-semibold text-slate-900'
