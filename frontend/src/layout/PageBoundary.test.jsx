import { render, screen } from '@testing-library/react'
import { lazy } from 'react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import PageBoundary from './PageBoundary.jsx'

afterEach(() => vi.restoreAllMocks())

describe('page boundary', () => {
  it('says the page is loading while its file is fetched, then shows it', async () => {
    let finish
    const Page = lazy(() => new Promise((resolve) => (finish = resolve)))
    render(<PageBoundary><Page /></PageBoundary>)

    expect(await screen.findByText('Loading page…')).toBeInTheDocument()
    finish({ default: () => <p>Loaded page</p> })
    expect(await screen.findByText('Loaded page')).toBeInTheDocument()
  })

  it('shows an error in the page area, instead of unmounting the app, when the file cannot be fetched', async () => {
    vi.spyOn(console, 'error').mockImplementation(() => {})
    const Page = lazy(() => Promise.reject(new TypeError('Failed to fetch dynamically imported module')))
    render(
      <>
        <nav>Menu stays</nav>
        <PageBoundary><Page /></PageBoundary>
      </>,
    )

    expect(await screen.findByRole('alert')).toHaveTextContent('This page could not be loaded.')
    expect(screen.getByText('Menu stays')).toBeInTheDocument()
  })
})
