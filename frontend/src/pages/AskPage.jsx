import { useEffect, useState } from 'react'
import { ask } from '../api.js'
import ErrorMessage from '../components/ErrorMessage.jsx'
import PageHeading from '../components/PageHeading.jsx'
import { buttonPrimary, card, input, label, sectionTitle } from '../components/ui.js'

const MAX_QUESTION = 500 // the server's @Size(max = 500)

// The failures with their own wording; anything else shows the server's (deliberately generic) message
function describeFailure(error) {
  if (error.status === 429) {
    const wait = error.retryAfterSeconds != null ? `in ${error.retryAfterSeconds} s` : 'later'
    return `Ask limit reached. You can ask again ${wait}.`
  }
  if (error.status === 503) return 'The AI assistant is unavailable right now. Please try again later.'
  if (error.status === 502) return 'The AI assistant returned an unusable answer. Please try asking again.'
  return null
}

export default function AskPage() {
  const [question, setQuestion] = useState('')
  const [response, setResponse] = useState(null)
  const [error, setError] = useState(null)
  const [loading, setLoading] = useState(false)
  // Seconds left before a rate-limited user may ask again (from Retry-After)
  const [waitSeconds, setWaitSeconds] = useState(0)

  useEffect(() => {
    if (waitSeconds <= 0) return undefined
    const timer = setTimeout(() => setWaitSeconds((s) => s - 1), 1000)
    return () => clearTimeout(timer)
  }, [waitSeconds])

  async function handleSubmit(event) {
    event.preventDefault()
    setLoading(true)
    setResponse(null)
    setError(null)
    try {
      setResponse(await ask(question))
    } catch (err) {
      setError(err)
      if (err.status === 429) setWaitSeconds(err.retryAfterSeconds ?? 60)
    } finally {
      setLoading(false)
    }
  }

  const failure = error && describeFailure(error)

  return (
    <>
      <PageHeading description="Ask a question in plain English. An AI model writes a read-only query over your own data and summarises the result. Answers can be wrong; check them against the dashboard.">
        Ask your portfolio
      </PageHeading>
      <section className={card}>
        <form className="space-y-3" onSubmit={handleSubmit}>
          <div>
            <label htmlFor="question" className={label}>
              Your question
            </label>
            <textarea
              id="question"
              className={input}
              value={question}
              onChange={(e) => setQuestion(e.target.value)}
              placeholder="Which holding has the biggest unrealized gain?"
              rows={3}
              maxLength={MAX_QUESTION}
              aria-describedby="question-count"
              required
            />
            <p id="question-count" className="mt-1 text-right text-xs text-slate-700">
              {question.length} / {MAX_QUESTION}
            </p>
          </div>
          <button type="submit" className={buttonPrimary} disabled={loading || waitSeconds > 0}>
            {loading ? 'Thinking…' : waitSeconds > 0 ? `Wait ${waitSeconds} s` : 'Ask'}
          </button>
        </form>

        {failure && (
          <div role="alert" className="mt-4 rounded-md border border-red-300 bg-red-50 p-3 text-sm text-red-900">
            {failure}
          </div>
        )}
        {error && !failure && <ErrorMessage error={error} />}

        {response && (
          <div className="mt-6 space-y-4" aria-live="polite">
            <div>
              <h2 className={sectionTitle}>Answer</h2>
              {/* Plain text: React escapes it. The answer comes from an LLM and may echo data, so never HTML. */}
              <p className="whitespace-pre-wrap text-slate-900">{response.answer}</p>
            </div>
            {response.truncated && (
              <p className="rounded-md border border-amber-300 bg-amber-50 p-3 text-sm text-amber-950">
                The result was cut off, so this answer is based on part of the result only. Try a narrower question.
              </p>
            )}
            <div>
              <h3 className="mb-1 text-sm font-semibold text-slate-900">Query that ran</h3>
              {response.sql ? (
                <>
                  <pre className="overflow-x-auto rounded-md bg-slate-100 p-3 text-xs text-slate-900">
                    <code>{response.sql}</code>
                  </pre>
                  <p className="mt-1 text-xs text-slate-700">
                    Based on {response.rowCount} row{response.rowCount === 1 ? '' : 's'}.
                  </p>
                </>
              ) : (
                <p className="text-sm text-slate-700">No query was run.</p>
              )}
            </div>
          </div>
        )}
      </section>
    </>
  )
}
