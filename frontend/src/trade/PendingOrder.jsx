import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState } from 'react'
import { ApiRequestError, newIdempotencyKey, placeOrder } from '../api.js'
import { useAuth } from '../auth/AuthContext.jsx'

// The order the user is placing, and above all one whose outcome is UNKNOWN, kept for the whole app rather than
// inside the trade form. The Idempotency-Key makes a retry safe: the server executes an order at most once per key
// and answers a repeat with the order it already has. So the key belongs to one INTENDED order, not to one request,
// and must outlive the form: leaving the Trade page and coming back must not lose it.
//
// Phases of the current attempt:
//  - sending: one request in flight; nothing else can be sent.
//  - unknown: the answer does not tell whether the order executed (no response, a 5xx, or a 2xx whose body was cut
//    off or is not an order: api.js flags these with outcomeUnknown). The key and the exact payload are kept, the
//    form is locked to them, and "retry" reuses both. An error on a RETRY keeps the outcome unknown, whatever its
//    status: a 401 or 429 refuses the second request and says nothing about the first.
//  - done: the server's answer, the order itself (FILLED or REJECTED; both are recorded outcomes).
//  - refused: a definite refusal of the FIRST attempt (a 4xx): nothing was placed.
//
// Memory only, like the token (nothing an injected script could read later), and bound to the user it was sent
// for. A different user logging in never sees it and clears it. An expired session keeps it, so the same user can
// log back in and retry. A confirmed logout discards it (see Layout). A reload or a closed tab loses it; the page
// warns first (beforeunload), and README "Order idempotency" lists what no browser page can protect.
const PendingOrderContext = createContext(null)

export const DISCARD_WARNING =
  'Discard this order? Its outcome is unknown: it may already have been placed. A new order gets a new key, so ' +
  'placing it again could buy or sell twice. Check your order history first.'

export function PendingOrderProvider({ children }) {
  const { user } = useAuth()
  const userId = user?.id ?? null
  const [attempt, setAttempt] = useState(null)
  // The same value, readable synchronously: two submits in one tick must not both start a request
  const current = useRef(null)

  const update = useCallback((next) => {
    current.current = next
    setAttempt(next)
  }, [])

  // Someone else logged in: the previous user's order is not theirs to see, retry or discard
  useEffect(() => {
    if (userId !== null && current.current && current.current.userId !== userId) update(null)
  }, [userId, update])

  // Shown only to the user it belongs to (also during the render before the effect above has run)
  const visible = attempt && attempt.userId === userId ? attempt : null
  const unresolved = visible?.phase === 'sending' || visible?.phase === 'unknown'
  // Kept in memory, whoever is logged in now (after a session expired, nobody is). Used only for the reload warning,
  // whose text is the browser's own and says nothing about the order.
  const kept = attempt?.phase === 'sending' || attempt?.phase === 'unknown'

  // A reload or closing the tab would lose the key: let the browser ask first. This depends on the kept order, not
  // on the visible one: after a session expired, a reload of the login page would otherwise lose it silently.
  useEffect(() => {
    if (!kept) return undefined
    const warn = (event) => {
      event.preventDefault()
      event.returnValue = '' // older browsers need this to show their prompt
    }
    window.addEventListener('beforeunload', warn)
    return () => window.removeEventListener('beforeunload', warn)
  }, [kept])

  // A new order, or (when the outcome is unknown) the retry of the pending one with its own key and payload
  const submit = useCallback(
    async (request) => {
      const previous = current.current
      if (userId === null || previous?.phase === 'sending') return
      const retrying = previous?.phase === 'unknown' && previous.userId === userId
      const sending = {
        userId,
        phase: 'sending',
        key: retrying ? previous.key : newIdempotencyKey(),
        request: retrying ? previous.request : request,
        retried: retrying,
      }
      update(sending)
      try {
        const order = await placeOrder(sending.request, sending.key)
        // Cleared or replaced meanwhile (logout, another user): the answer belongs to no one on screen now
        if (current.current === sending) update({ userId, phase: 'done', order })
      } catch (error) {
        if (current.current !== sending) return
        const unknown = !(error instanceof ApiRequestError) || error.outcomeUnknown || sending.retried
        update(
          unknown
            ? { ...sending, phase: 'unknown', error }
            : { userId, phase: 'refused', request: sending.request, error },
        )
      }
    },
    [userId, update],
  )

  const retry = useCallback(() => submit(current.current?.request), [submit])

  // Asks first; true when the order was discarded
  const discard = useCallback(() => {
    if (!window.confirm(DISCARD_WARNING)) return false
    update(null)
    return true
  }, [update])

  // Forget it without asking: after a confirmed logout, or to clear a finished outcome
  const forget = useCallback(() => update(null), [update])

  // Clears a finished outcome (done or refused) when the user starts a new order; never an unresolved one
  const clearOutcome = useCallback(() => {
    const phase = current.current?.phase
    if (phase === 'done' || phase === 'refused') update(null)
  }, [update])

  const value = useMemo(
    () => ({ attempt: visible, unresolved, submit, retry, discard, forget, clearOutcome }),
    [visible, unresolved, submit, retry, discard, forget, clearOutcome],
  )
  return <PendingOrderContext.Provider value={value}>{children}</PendingOrderContext.Provider>
}

export function usePendingOrder() {
  const context = useContext(PendingOrderContext)
  if (!context) throw new Error('usePendingOrder must be used inside <PendingOrderProvider>')
  return context
}
