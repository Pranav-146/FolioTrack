import { Component, Suspense } from 'react'
import { Loading } from '../components/states.jsx'

// Pages are loaded on demand (React.lazy in App.jsx). While one loads, the layout and navigation stay and this says
// so. If its file can't be fetched (offline, or a new deployment replaced it), only the page area shows an error:
// the app stays mounted, so an order whose outcome is unknown is kept, and moving to another page tries again.
class PageLoadError extends Component {
  state = { failed: false }

  static getDerivedStateFromError() {
    return { failed: true }
  }

  render() {
    if (this.state.failed) {
      return (
        <div role="alert" className="rounded-md border border-red-300 bg-red-50 p-4 text-sm text-red-900">
          <p className="font-medium">This page could not be loaded.</p>
          <p className="mt-1">Check your connection, then open the page again from the menu.</p>
        </div>
      )
    }
    return this.props.children
  }
}

// Keyed by path in Layout, so a new page starts with a clean boundary
export default function PageBoundary({ children }) {
  return (
    <PageLoadError>
      <Suspense fallback={<Loading>Loading page…</Loading>}>{children}</Suspense>
    </PageLoadError>
  )
}
