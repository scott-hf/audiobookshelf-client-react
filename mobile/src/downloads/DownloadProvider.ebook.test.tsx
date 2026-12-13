import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { AbsClient } from '../api/absClient'
import { AuthContext, type AuthContextValue } from '../auth/AuthProvider'
import { withClientDefaults } from '../test/absClientMock'
import type { AbsLibraryItem } from '../types/abs'
import { DownloadProvider, useDownloads } from './DownloadProvider'

const enqueueMock = vi.fn().mockResolvedValue({ id: 'book-1' })

vi.mock('@capacitor/core', async () => {
  const actual = await vi.importActual<typeof import('@capacitor/core')>('@capacitor/core')
  return { ...actual, Capacitor: { ...actual.Capacitor, isNativePlatform: () => true } }
})

vi.mock('../native/absDownloaderPlugin', () => ({
  default: {
    enqueue: (options: unknown) => enqueueMock(options),
    pause: vi.fn().mockResolvedValue(undefined),
    resume: vi.fn().mockResolvedValue(undefined),
    cancel: vi.fn().mockResolvedValue(undefined),
    remove: vi.fn().mockResolvedValue(undefined),
    setWifiOnly: vi.fn().mockResolvedValue(undefined),
    listQueue: vi.fn().mockResolvedValue({ items: [] }),
    addListener: () => Promise.resolve({ remove: () => Promise.resolve() })
  }
}))

vi.mock('../native/absFileSystemPlugin', () => ({
  default: {
    listLocalItems: vi.fn().mockResolvedValue({ items: [] }),
    chooseDownloadFolder: vi.fn().mockResolvedValue(null),
    deleteLocalItem: vi.fn().mockResolvedValue(undefined)
  }
}))

function book(media: Record<string, unknown> = {}): AbsLibraryItem {
  return { id: 'book-1', libraryId: 'lib1', media: { metadata: { title: 'Project Hail Mary' }, ...media } }
}

function DownloadButton({ item }: { item: AbsLibraryItem }) {
  const { download } = useDownloads()
  return <button onClick={() => void download(item)}>go</button>
}

function renderWith(item: AbsLibraryItem, expanded: AbsLibraryItem) {
  const client: Partial<AbsClient> = {
    getLibraryItem: vi.fn().mockResolvedValue(expanded),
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
  return render(
    <AuthContext.Provider value={authValue}>
      <DownloadProvider>
        <DownloadButton item={item} />
      </DownloadProvider>
    </AuthContext.Provider>
  )
}

describe('DownloadProvider ebook enqueue', () => {
  beforeEach(() => enqueueMock.mockClear())

  it('passes ebookPath when the library item has an ebook', async () => {
    renderWith(book({ ebookFormat: 'epub' }), book({ ebookFile: { ino: '9', ebookFormat: 'epub' } }))
    await userEvent.setup().click(screen.getByRole('button', { name: 'go' }))
    await waitFor(() => expect(enqueueMock).toHaveBeenCalledTimes(1))
    expect(enqueueMock).toHaveBeenCalledWith(expect.objectContaining({ coverPath: '/api/items/book-1/cover', ebookPath: '/api/items/book-1/ebook' }))
  })

  it('omits ebookPath for an audio-only item', async () => {
    renderWith(book(), book())
    await userEvent.setup().click(screen.getByRole('button', { name: 'go' }))
    await waitFor(() => expect(enqueueMock).toHaveBeenCalledTimes(1))
    expect(enqueueMock.mock.calls[0][0].ebookPath).toBeUndefined()
  })
})
