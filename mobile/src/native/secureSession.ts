import { registerPlugin } from '@capacitor/core'
import type { SessionVault, StoredSession, VaultRefreshResult } from '../auth/vault'

interface SecureSessionNativeApi {
  read(): Promise<{ value: string | null }>
  write(options: { value: string }): Promise<void>
  clear(): Promise<void>
  refresh(options: { serverUrl: string; accessToken: string }): Promise<NativeRefreshResult>
}

export type NativeRefreshResult =
  | { status: 'refreshed'; session: StoredSession }
  | { status: 'rejected'; httpStatus?: number }
  | { status: 'unavailable' }
  | { status: 'nosession' }

/** Native bridge to android/app/.../SecureSessionPlugin.kt (AndroidX Security encrypted
 * SharedPreferences). No web implementation is registered -- secureVault below treats any
 * failure (e.g. running the Vite dev preview outside the Capacitor WebView) as "no session"
 * rather than throwing, since the only real target for stored auth tokens is the Android app. */
const SecureSessionNative = registerPlugin<SecureSessionNativeApi>('SecureSession')

export const secureVault: SessionVault = {
  async read(): Promise<StoredSession | null> {
    try {
      const { value } = await SecureSessionNative.read()
      if (!value) return null
      return JSON.parse(value) as StoredSession
    } catch {
      return null
    }
  },
  async write(session: StoredSession): Promise<void> {
    try {
      await SecureSessionNative.write({ value: JSON.stringify(session) })
    } catch {
      // No native implementation outside the Android app (e.g. `vite dev` preview) --
      // tokens simply aren't persisted there, which is the safe failure mode.
    }
  },
  async clear(): Promise<void> {
    try {
      await SecureSessionNative.clear()
    } catch {
      // See write() above.
    }
  },
  /** Routes the refresh through SessionTokenRefresher.kt, the single refresh owner shared with the
   * playback service's background progress sync (see its doc comment for the scheme). */
  async refresh(serverUrl: string, failedAccessToken: string): Promise<VaultRefreshResult> {
    return toVaultRefreshResult(() => SecureSessionNative.refresh({ serverUrl, accessToken: failedAccessToken }))
  }
}

/** Maps the native reply; any bridge failure (no native side, an older APK without `refresh`)
 * means "refresh in JS". Exported for tests. */
export async function toVaultRefreshResult(call: () => Promise<NativeRefreshResult>): Promise<VaultRefreshResult> {
  try {
    const result = await call()
    switch (result.status) {
      case 'refreshed':
        return result.session?.accessToken ? { status: 'refreshed', session: result.session } : { status: 'unavailable' }
      case 'rejected':
        return { status: 'rejected' }
      case 'unavailable':
        return { status: 'unavailable' }
      default:
        return { status: 'unsupported' }
    }
  } catch {
    return { status: 'unsupported' }
  }
}

export default SecureSessionNative
