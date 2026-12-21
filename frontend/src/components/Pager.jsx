import { buttonSecondary } from './ui.js'

// Previous / next over a server PageResponse {page, totalPages, totalElements}. Pages are 0-based in the API and
// 1-based on screen.
export default function Pager({ data, noun, onPage, busy }) {
  if (!data || data.totalPages <= 0) return null
  const count = `${data.totalElements} ${data.totalElements === 1 ? noun : `${noun}s`}`
  return (
    <nav aria-label={`${noun} pages`} className="mt-4 flex flex-wrap items-center justify-between gap-3 text-sm">
      <p className="text-slate-700" aria-live="polite">
        Page {data.page + 1} of {data.totalPages} ({count})
      </p>
      <div className="flex gap-2">
        <button
          type="button"
          className={buttonSecondary}
          onClick={() => onPage(data.page - 1)}
          disabled={busy || data.page === 0}
        >
          Previous
        </button>
        <button
          type="button"
          className={buttonSecondary}
          onClick={() => onPage(data.page + 1)}
          disabled={busy || data.page + 1 >= data.totalPages}
        >
          Next
        </button>
      </div>
    </nav>
  )
}
