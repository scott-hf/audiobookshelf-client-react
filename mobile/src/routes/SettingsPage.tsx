import { Capacitor } from '@capacitor/core'
import { ChangeEvent, ReactNode, useState } from 'react'
import { useTypeSafeTranslations } from '@/hooks/useTypeSafeTranslations'
import { useAuth } from '../auth/AuthProvider'
import SelectField from '../components/SelectField'
import Btn from '../components/ui/Btn'
import ToggleSwitch from '../components/ui/ToggleSwitch'
import { useDownloads } from '../downloads/DownloadProvider'
import { exportLogs } from '../logs/exportLogs'
import AbsFileSystemNative from '../native/absFileSystemPlugin'
import { useSettings } from '../settings/SettingsProvider'
import { DownloadDestination, ThemeOption } from '../settings/settingsTypes'

const JUMP_SECONDS_OPTIONS = [5, 10, 15, 30, 45, 60]
const RATE_OPTIONS = [0.75, 1, 1.25, 1.5, 1.75, 2]
const SLEEP_TIMER_OPTIONS: Array<{ label: string; ms: number }> = [
  { label: 'Off', ms: 0 },
  { label: '5 min', ms: 300000 },
  { label: '15 min', ms: 900000 },
  { label: '30 min', ms: 1800000 },
  { label: '60 min', ms: 3600000 }
]

function formatBytes(bytes: number): string {
  if (bytes <= 0) return '0 MB'
  const mb = bytes / (1024 * 1024)
  return mb >= 1024 ? `${(mb / 1024).toFixed(2)} GB` : `${mb.toFixed(1)} MB`
}

/** Readable name for a SAF tree URI such as `content://.../tree/primary%3AAudiobooks` -> `primary:Audiobooks`. */
function downloadFolderLabel(folderUri: string): string {
  const tree = folderUri.split('/tree/')[1] ?? folderUri
  try {
    return decodeURIComponent(tree)
  } catch {
    return tree
  }
}

function SettingsSection({ title, children }: { title: string; children: ReactNode }) {
  return (
    <section aria-label={title} className="mb-5">
      <h3 className="text-foreground-muted mb-1 text-xs font-semibold tracking-widest uppercase">{title}</h3>
      <div className="bg-primary border-border divide-border divide-y rounded-md border px-3">{children}</div>
    </section>
  )
}

export default function SettingsPage() {
  const t = useTypeSafeTranslations()
  const { settings, update } = useSettings()
  const { state, logout } = useAuth()
  const { queue } = useDownloads()
  const [exportStatus, setExportStatus] = useState<string | null>(null)

  const storageUsageBytes = queue.filter((entry) => entry.state === 'complete').reduce((sum, entry) => sum + entry.bytesDownloaded, 0)

  /** Runs the OS folder picker and stores the chosen tree. A cancelled picker (`folderUri: null`) or
   * a failure changes nothing, so the destination stays what it was. */
  async function pickDownloadFolder() {
    try {
      const result = await AbsFileSystemNative.chooseDownloadFolder()
      const folderUri = result?.folderUri
      if (!folderUri) return
      update({ downloadDestination: 'saf', downloadFolderUri: folderUri })
    } catch (error) {
      console.error('Choosing the download folder failed', error)
    }
  }

  async function handleDownloadDestinationChange(event: ChangeEvent<HTMLSelectElement>) {
    const destination = event.target.value as DownloadDestination
    if (destination === 'saf' && Capacitor.isNativePlatform()) {
      await pickDownloadFolder()
      return
    }
    update({ downloadDestination: destination })
  }

  async function handleExportLogs() {
    try {
      const result = await exportLogs()
      setExportStatus(
        result.method === 'share' ? 'Logs shared.' : result.method === 'cancelled' ? 'Export cancelled.' : `Logs saved as ${result.fileName}.`
      )
    } catch (error) {
      console.error('Log export failed', error)
      setExportStatus('Could not export logs.')
    }
  }

  return (
    <div>
      <h2 className="text-foreground mb-3 text-lg font-semibold">Settings</h2>

      <SettingsSection title="Playback">
        <SelectField id="jumpBackSeconds" label="Jump back" value={settings.jumpBackSeconds} onChange={(event) => update({ jumpBackSeconds: Number(event.target.value) })}>
          {JUMP_SECONDS_OPTIONS.map((seconds) => (
            <option key={seconds} value={seconds}>
              {seconds}s
            </option>
          ))}
        </SelectField>

        <SelectField
          id="jumpForwardSeconds"
          label="Jump forward"
          value={settings.jumpForwardSeconds}
          onChange={(event) => update({ jumpForwardSeconds: Number(event.target.value) })}
        >
          {JUMP_SECONDS_OPTIONS.map((seconds) => (
            <option key={seconds} value={seconds}>
              {seconds}s
            </option>
          ))}
        </SelectField>

        <SelectField id="playbackRate" label="Default playback rate" value={settings.playbackRate} onChange={(event) => update({ playbackRate: Number(event.target.value) })}>
          {RATE_OPTIONS.map((rate) => (
            <option key={rate} value={rate}>
              {rate}x
            </option>
          ))}
        </SelectField>

        <SelectField
          id="sleepTimerDefaultMs"
          label="Sleep timer default"
          value={settings.sleepTimerDefaultMs}
          onChange={(event) => update({ sleepTimerDefaultMs: Number(event.target.value) })}
        >
          {SLEEP_TIMER_OPTIONS.map((option) => (
            <option key={option.ms} value={option.ms}>
              {option.label}
            </option>
          ))}
        </SelectField>

        <div className="py-1">
          <ToggleSwitch label={t('LabelSleepTimerShakeReset')} value={settings.sleepTimerShakeReset} onChange={(value) => update({ sleepTimerShakeReset: value })} />
        </div>
        <div className="py-1">
          <ToggleSwitch label={t('LabelSleepTimerActivityReset')} value={settings.sleepTimerActivityReset} onChange={(value) => update({ sleepTimerActivityReset: value })} />
        </div>
        <div className="py-1">
          <ToggleSwitch label={t('LabelSleepTimerFadeOut')} value={settings.sleepTimerFadeOut} onChange={(value) => update({ sleepTimerFadeOut: value })} />
        </div>
      </SettingsSection>

      <SettingsSection title="Downloads">
        <div className="py-1">
          <ToggleSwitch label="Wi-Fi downloads only" value={settings.wifiOnly} onChange={(value) => update({ wifiOnly: value })} />
        </div>

        <SelectField
          id="downloadDestination"
          label="Download destination"
          value={settings.downloadDestination}
          onChange={(event) => void handleDownloadDestinationChange(event)}
        >
          <option value="internal">App storage</option>
          <option value="saf">Choose folder…</option>
        </SelectField>

        {settings.downloadDestination === 'saf' && settings.downloadFolderUri && (
          <div className="flex items-center justify-between gap-3 py-3 text-sm">
            <span className="text-foreground min-w-0 truncate" data-testid="download-folder-label">
              {downloadFolderLabel(settings.downloadFolderUri)}
            </span>
            <Btn size="small" onClick={() => void pickDownloadFolder()}>
              Change folder
            </Btn>
          </div>
        )}

        <p className="text-foreground-subdued flex items-center justify-between py-3 text-sm">
          Local storage used
          <strong className="text-foreground tabular-nums">{formatBytes(storageUsageBytes)}</strong>
        </p>
      </SettingsSection>

      <SettingsSection title="Display">
        <SelectField id="theme" label="Theme" value={settings.theme} onChange={(event) => update({ theme: event.target.value as ThemeOption })}>
          <option value="dark">Dark</option>
          <option value="light">Light</option>
          <option value="black">Black (OLED)</option>
        </SelectField>
      </SettingsSection>

      <SettingsSection title="Connection">
        <p className="text-foreground-subdued flex items-center justify-between gap-3 py-3 text-sm">
          Server
          <span className="text-foreground min-w-0 truncate">{state.status === 'authenticated' ? state.serverUrl : 'Not connected'}</span>
        </p>
        <div className="py-3">
          <Btn size="small" color="bg-error" onClick={() => void logout()} className="w-full justify-center">
            Log out
          </Btn>
        </div>
      </SettingsSection>

      <SettingsSection title="Diagnostics">
        <div className="py-3">
          <Btn size="small" onClick={() => void handleExportLogs()} className="w-full justify-center">
            Export logs
          </Btn>
          {exportStatus && (
            <p role="status" className="text-foreground-subdued mt-2 text-center text-xs">
              {exportStatus}
            </p>
          )}
        </div>
      </SettingsSection>
    </div>
  )
}
