import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { AuthContext, type AuthContextValue } from '../auth/AuthProvider'
import { DownloadProvider } from '../downloads/DownloadProvider'
import { resetLogBufferForTests } from '../logs/logBuffer'
import { SettingsProvider } from '../settings/SettingsProvider'
import type { SettingsStorage } from '../settings/settingsTypes'
import SettingsPage from './SettingsPage'

function renderPage(storage: SettingsStorage) {
  const authValue: AuthContextValue = {
    state: { status: 'authenticated', serverUrl: 'https://books.test' },
    client: {} as AuthContextValue['client'],
    acquisitionClient: null,
    login: vi.fn(),
    logout: vi.fn()
  }
  return render(
    <AuthContext.Provider value={authValue}>
      <DownloadProvider>
        <SettingsProvider storage={storage}>
          <SettingsPage />
        </SettingsProvider>
      </DownloadProvider>
    </AuthContext.Provider>
  )
}

function storageWith(stored: Record<string, unknown> | null): SettingsStorage {
  return { read: vi.fn().mockResolvedValue(stored), write: vi.fn().mockResolvedValue(undefined) }
}

beforeEach(() => {
  window.localStorage.clear()
  resetLogBufferForTests()
  document.documentElement.className = ''
})

describe('SettingsPage theme', () => {
  it('restyles the app and persists the chosen theme', async () => {
    const storage = storageWith(null)
    const user = userEvent.setup()
    renderPage(storage)
    await waitFor(() => expect(document.documentElement).toHaveClass('theme-dark'))

    await user.selectOptions(screen.getByLabelText('Theme'), 'light')
    expect(document.documentElement).toHaveClass('theme-light')
    expect(document.documentElement).not.toHaveClass('theme-dark')
    expect(storage.write).toHaveBeenLastCalledWith(expect.objectContaining({ theme: 'light' }))

    await user.selectOptions(screen.getByLabelText('Theme'), 'black')
    expect(document.documentElement).toHaveClass('theme-black')
    expect(document.documentElement).not.toHaveClass('theme-light')
  })

  it('applies a stored theme after hydration', async () => {
    renderPage(storageWith({ theme: 'black' }))
    await waitFor(() => expect(document.documentElement).toHaveClass('theme-black'))
    expect(screen.getByLabelText('Theme')).toHaveValue('black')
  })
})

describe('SettingsPage export logs', () => {
  it('exports a real non-empty file instead of alerting', async () => {
    const alert = vi.spyOn(window, 'alert').mockImplementation(() => undefined)
    let blob: Blob | undefined
    Object.defineProperty(navigator, 'share', { value: undefined, configurable: true })
    Object.defineProperty(navigator, 'canShare', { value: undefined, configurable: true })
    URL.createObjectURL = vi.fn((b: Blob | MediaSource) => {
      blob = b as Blob
      return 'blob:logs'
    })
    URL.revokeObjectURL = vi.fn()
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => undefined)
    const user = userEvent.setup()
    renderPage(storageWith(null))

    await user.click(screen.getByRole('button', { name: 'Export logs' }))

    await waitFor(() => expect(screen.getByRole('status')).toHaveTextContent(/Logs saved as abs-mobile-logs-.*\.txt/))
    expect(blob?.size).toBeGreaterThan(0)
    expect(alert).not.toHaveBeenCalled()
  })
})
