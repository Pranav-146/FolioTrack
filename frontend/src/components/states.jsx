// Shared loading and empty states, so every page says what is happening instead of showing a blank area

export function Loading({ children }) {
  return (
    <p className="py-6 text-sm text-slate-700" aria-live="polite">
      {children}
    </p>
  )
}

export function EmptyState({ title, children }) {
  return (
    <div className="rounded-md border border-dashed border-slate-300 p-6 text-center text-sm text-slate-700">
      <p className="font-medium text-slate-900">{title}</p>
      {children && <div className="mt-1">{children}</div>}
    </div>
  )
}
