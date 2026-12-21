import { useEffect, useRef } from 'react'

// The page's <h1>. It takes focus when the page mounts, so after a route change keyboard and screen-reader users
// start at the new page's title instead of wherever focus was left. tabIndex -1: focusable by script, not by Tab.
export default function PageHeading({ children, description }) {
  const ref = useRef(null)
  useEffect(() => ref.current?.focus(), [])
  return (
    <div className="mb-6">
      <h1 ref={ref} tabIndex={-1} className="text-2xl font-semibold text-slate-900 focus:outline-none">
        {children}
      </h1>
      {description && <p className="mt-1 text-sm text-slate-700">{description}</p>}
    </div>
  )
}
