import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { AbsClient } from '../api/absClient'
import { AuthContext, type AuthContextValue } from '../auth/AuthProvider'
import { SettingsProvider, useSettings } from '../settings/SettingsProvider'
import type { SettingsStorage } from '../settings/settingsTypes'
import { withClientDefaults } from '../test/absClientMock'
import type { AbsLibraryItem } from '../types/abs'
import { DownloadProvider, useDownloads } from './DownloadProvider'

const enqueueMock = vi.fn()

vi.mock('@capacitor/core', async () => {
  const actual = await vi.importActual<typeof import('@capacitor/core')>('@capacitor/core')
  return { ...actual, Capacitor: { ...actual.Capacitor, isNativePlatform: () => true } }
})

vi.mock('../native/absDownloaderPlugin', () => ({
  default: {
    enqueue: (options: unknown) => enqueueMock(options),
    setWifiOnly: vi.fn().mockResolvedValue(undefined),
    listQueue: vi.fn().mockResolvedValue({ items: [] }),
    addListener: () => Promise.resolve({ remove: () => Promise.resolve() })
  }
}))

vi.mock('../native/absFileSystemPlugin', () => ({
  default: { listLocalItems: vi.fn().mockResolvedValue({ items: [] }) }
}))

const FOLDER = 'content://com.android.externalstorage.documents/tree/primary%3AAudiobooks'
const ITEM: AbsLibraryItem = { id: 'book-1', libraryId: 'lib1', media: { metadata: { title: 'Project Hail Mary' } } }

function Harness() {
  const { download } = useDownloads()
  const { settings } = useSettings()
  return (
    <>
      <span data-testid="dest">{settings.downloadDestination}</span>
      <button onClick={() => void download(ITEM)}>go</button>
    </>
  )
}

async function renderWith(stored: Record<string, unknown>) {
  const storage: SettingsStorage = { read: vi.fn().mockResolvedValue(stored), write: vi.fn().mockResolvedValue(undefined) }
  const client: Partial<AbsClient> = {
    getLibraryItem: vi.fn().mockResolvedValue(ITEM),
    startSession: vi.fn().mockResolvedValue({ id: 's1', currentTime: 0, audioTracks: [{ index: 0, contentUrl: '/api/items/book-1/file/f1', duration: 60 }] }),
    closeSession: vi.fn().mockResolvedValue(undefined),
    getAccessToken: () => 'token-1',
    getServerUrl: () => 'https://books.test'
  }
  const authValue: AuthContextValue = {
    state: { status: 'authenticated', serverUrl: 'https://books.test' },
    client: withClientDefaults(client),
    acquisitionClient: null,
    login: vi.fn(),
    logout: vi.fn()
  }
  render(
    <AuthContext.Provider value={authValue}>
      <SettingsProvider storage={storage}>
        <DownloadProvider>
          <Harness />
        </DownloadProvider>
      </SettingsProvider>
    </AuthContext.Provider>
  )
  await waitFor(() => expect(screen.getByTestId('dest')).toHaveTextContent(String(stored.downloadDestination ?? 'internal')))
}

describe('DownloadProvider SAF destination', () => {
  beforeEach(() => {
    enqueueMock.mockReset().mockResolvedValue({ id: 'book-1' })
    window.localStorage.clear()
  })

  it('passes the persisted folder URI on enqueue when the destination is saf', async () => {
    await renderWith({ downloadDestination: 'saf', downloadFolderUri: FOLDER })
    await userEvent.setup().click(screen.getByRole('button', { name: 'go' }))
    await waitFor(() => expect(enqueueMock).toHaveBeenCalledTimes(1))
    expect(enqueueMock.mock.calls[0][0].safFolderUri).toBe(FOLDER)
  })

  it('omits the folder URI for app storage even when one was remembered', async () => {
    await renderWith({ downloadDestination: 'internal', downloadFolderUri: FOLDER })
    await userEvent.setup().click(screen.getByRole('button', { name: 'go' }))
    await waitFor(() => expect(enqueueMock).toHaveBeenCalledTimes(1))
    expect(enqueueMock.mock.calls[0][0].safFolderUri).toBeUndefined()
  })

  it('omits the folder URI when saf was selected but no folder is stored', async () => {
    await renderWith({ downloadDestination: 'saf' })
    await userEvent.setup().click(screen.getByRole('button', { name: 'go' }))
    await waitFor(() => expect(enqueueMock).toHaveBeenCalledTimes(1))
    expect(enqueueMock.mock.calls[0][0].safFolderUri).toBeUndefined()
  })

  it('tells the user when the native side fell back to app storage', async () => {
    enqueueMock.mockResolvedValue({ id: 'book-1', notice: 'The chosen download folder is no longer available, so this book is being saved to app storage instead.' })
    await renderWith({ downloadDestination: 'saf', downloadFolderUri: FOLDER })
    const user = userEvent.setup()
    await user.click(screen.getByRole('button', { name: 'go' }))
    expect(await screen.findByTestId('download-notice')).toHaveTextContent('saved to app storage instead')

    await user.click(screen.getByRole('button', { name: 'Dismiss' }))
    expect(screen.queryByTestId('download-notice')).toBeNull()
  })
})
