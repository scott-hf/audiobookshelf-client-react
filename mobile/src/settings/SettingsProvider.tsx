import { createContext, ReactNode, useCallback, useContext, useEffect, useLayoutEffect, useState } from 'react'
import { installLogCapture, logAppEvent } from '../logs/logBuffer'
import { applyStoredThemeEarly, applyTheme, isThemeOption } from '../theme/applyTheme'
import { DefaultMobileSettings, localSettingsStorage, MobileSettings, SettingsStorage } from './settingsTypes'

// Module-import time == before React's first render == before first paint: apply the persisted
// theme class synchronously and start capturing warnings/errors for Settings -> Export logs.
applyStoredThemeEarly()
installLogCapture()

export interface SettingsContextValue {
  settings: MobileSettings
  update: (patch: Partial<MobileSettings>) => void
}

export const SettingsContext = createContext<SettingsContextValue | undefined>(undefined)

/**
 * Local device/playback preferences provider -- WI-1496 t900 Task 5, mirroring
 * `DownloadProvider`'s "context owns the live state" shape.
 *
 * SECURITY: this provider and its default `storage` (`localSettingsStorage`, plain
 * `localStorage`) never read from or write to `auth/vault.ts`'s `SessionVault` /
 * `native/secureSession.ts`'s encrypted token store -- it only ever sees the `MobileSettings`
 * shape (jump/rate/sleep-timer/Wi-Fi/destination/theme), which has no token/credential field to
 * leak in the first place. `storage` is injectable (defaulting to `localSettingsStorage`) purely
 * so tests can assert on a fake `write` mock without touching real `localStorage`.
 */
export function SettingsProvider({ children, storage = localSettingsStorage }: { children: ReactNode; storage?: SettingsStorage }) {
  const [settings, setSettings] = useState<MobileSettings>(DefaultMobileSettings)
  // The theme class is only (re)applied once the stored settings have been read, or the user
  // has changed the theme: until then the cold-start class set by `applyStoredThemeEarly()`
  // stays, so a persisted light/black theme never flashes the default dark one.
  const [hydrated, setHydrated] = useState(false)

  useEffect(() => {
    let cancelled = false
    void storage
      .read()
      .then((stored) => {
        if (!cancelled && stored) setSettings((prev) => ({ ...prev, ...stored }))
      })
      .catch(() => undefined)
      .finally(() => {
        if (!cancelled) setHydrated(true)
      })
    return () => {
      cancelled = true
    }
  }, [storage])

  useLayoutEffect(() => {
    if (hydrated && isThemeOption(settings.theme)) applyTheme(settings.theme)
  }, [hydrated, settings.theme])

  const update = useCallback(
    (patch: Partial<MobileSettings>) => {
      if (patch.theme) {
        logAppEvent('theme', patch.theme)
        setHydrated(true) // an explicit theme choice applies immediately
      }
      setSettings((prev) => {
        const next = { ...prev, ...patch }
        void storage.write(next)
        return next
      })
    },
    [storage]
  )

  return <SettingsContext.Provider value={{ settings, update }}>{children}</SettingsContext.Provider>
}

export function useSettings(): SettingsContextValue {
  const value = useContext(SettingsContext)
  if (!value) {
    throw new Error('useSettings must be used within a SettingsProvider')
  }
  return value
}
