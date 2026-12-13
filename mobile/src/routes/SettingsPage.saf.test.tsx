import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { AuthContext, type AuthContextValue } from '../auth/AuthProvider'
import { DownloadProvider } from '../downloads/DownloadProvider'
import { SettingsProvider } from '../settings/SettingsProvider'
import type { SettingsStorage } from '../settings/settingsTypes'
import SettingsPage from './SettingsPage'

const chooseDownloadFolder = vi.fn()

vi.mock('@capacitor/core', async () => {
  const actual = await vi.importActual<typeof import('@capacitor/core')>('@capacitor/core')
  return { ...actual, Capacitor: { ...actual.Capacitor, isNativePlatform: () => true } }
})

vi.mock('../native/absDownloaderPlugin', () => ({
  default: {
    setWifiOnly: vi.fn().mockResolvedValue(undefined),
    listQueue: vi.fn().mockResolvedValue({ items: [] }),
    addListener: () => Promise.resolve({ remove: () => Promise.resolve() })
  }
}))

vi.mock('../native/absFileSystemPlugin', () => ({
  default: {
    listLocalItems: vi.fn().mockResolvedValue({ items: [] }),
    chooseDownloadFolder: () => chooseDownloadFolder()
  }
}))

const FOLDER = 'content://com.android.externalstorage.documents/tree/primary%3AAudiobooks'

function renderPage(stored: Record<string, unknown> | null) {
  const storage: SettingsStorage = { read: vi.fn().mockResolvedValue(stored), write: vi.fn().mockResolvedValue(undefined) }
  const authValue: AuthContextValue = {
    state: { status: 'authenticated', serverUrl: 'https://books.test' },
    client: {} as AuthContextValue['client'],
    acquisitionClient: null,
    login: vi.fn(),
    logout: vi.fn()
  }
  render(
    <AuthContext.Provider value={authValue}>
      <DownloadProvider>
        <SettingsProvider storage={storage}>
          <SettingsPage />
        </SettingsProvider>
      </DownloadProvider>
    </AuthContext.Provider>
  )
  return storage
}

beforeEach(() => {
  chooseDownloadFolder.mockReset()
  window.localStorage.clear()
})

describe('SettingsPage SAF download destination', () => {
  it('persists the picked folder URI together with the saf destination', async () => {
    chooseDownloadFolder.mockResolvedValue({ folderUri: FOLDER })
    const storage = renderPage(null)
    const user = userEvent.setup()
    await waitFor(() => expect(screen.getByLabelText('Download destination')).toHaveValue('internal'))

    await user.selectOptions(screen.getByLabelText('Download destination'), 'saf')

    await waitFor(() => expect(screen.getByLabelText('Download destination')).toHaveValue('saf'))
    expect(storage.write).toHaveBeenLastCalledWith(expect.objectContaining({ downloadDestination: 'saf', downloadFolderUri: FOLDER }))
    expect(screen.getByTestId('download-folder-label')).toHaveTextContent('primary:Audiobooks')
  })

  it('leaves the destination unchanged when the picker is cancelled', async () => {
    chooseDownloadFolder.mockResolvedValue({ folderUri: null })
    const storage = renderPage(null)
    const user = userEvent.setup()
    await waitFor(() => expect(screen.getByLabelText('Download destination')).toHaveValue('internal'))
    vi.mocked(storage.write).mockClear()

    await user.selectOptions(screen.getByLabelText('Download destination'), 'saf')

    await waitFor(() => expect(chooseDownloadFolder).toHaveBeenCalledTimes(1))
    expect(screen.getByLabelText('Download destination')).toHaveValue('internal')
    expect(storage.write).not.toHaveBeenCalled()
    expect(screen.queryByTestId('download-folder-label')).toBeNull()
  })

  it('leaves the destination unchanged when the picker fails', async () => {
    chooseDownloadFolder.mockRejectedValue(new Error('no activity'))
    const errorSpy = vi.spyOn(console, 'error').mockImplementation(() => undefined)
    renderPage(null)
    const user = userEvent.setup()
    await waitFor(() => expect(screen.getByLabelText('Download destination')).toHaveValue('internal'))

    await user.selectOptions(screen.getByLabelText('Download destination'), 'saf')

    await waitFor(() => expect(chooseDownloadFolder).toHaveBeenCalledTimes(1))
    expect(screen.getByLabelText('Download destination')).toHaveValue('internal')
    errorSpy.mockRestore()
  })

  it('lets the user pick a different folder and keeps app storage selectable', async () => {
    chooseDownloadFolder.mockResolvedValue({ folderUri: 'content://x/tree/primary%3AOther' })
    const storage = renderPage({ downloadDestination: 'saf', downloadFolderUri: FOLDER })
    const user = userEvent.setup()
    await waitFor(() => expect(screen.getByTestId('download-folder-label')).toHaveTextContent('primary:Audiobooks'))

    await user.click(screen.getByRole('button', { name: 'Change folder' }))
    await waitFor(() => expect(screen.getByTestId('download-folder-label')).toHaveTextContent('primary:Other'))

    await user.selectOptions(screen.getByLabelText('Download destination'), 'internal')
    expect(screen.getByLabelText('Download destination')).toHaveValue('internal')
    expect(storage.write).toHaveBeenLastCalledWith(expect.objectContaining({ downloadDestination: 'internal' }))
    expect(chooseDownloadFolder).toHaveBeenCalledTimes(1)
  })
})
