import { useCallback, useEffect, useState } from 'react'

// Load something from the API when a page mounts (or when `deps` change), with loading and error state.
// A response that arrives after the page has moved on is ignored. reload() fetches again.
export function useApi(load, deps) {
  const [state, setState] = useState({ data: null, error: null, loading: true })
  const [attempt, setAttempt] = useState(0)

  useEffect(() => {
    let cancelled = false
    setState((previous) => ({ ...previous, error: null, loading: true }))
    load()
      .then((data) => !cancelled && setState({ data, error: null, loading: false }))
      .catch((error) => !cancelled && setState({ data: null, error, loading: false }))
    return () => {
      cancelled = true
    }
    // The caller lists what `load` depends on in `deps` (load itself is usually a new function every render)
  }, [...deps, attempt])

  const reload = useCallback(() => setAttempt((n) => n + 1), [])
  return { ...state, reload }
}
