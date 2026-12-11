/** One persisted ABS session: server + both tokens. Never written anywhere except a
 * SessionVault implementation -- see native/secureSession.ts for the production (Android
 * encrypted SharedPreferences) implementation. */
export interface StoredSession {
  serverUrl: string
  accessToken: string
  refreshToken: string
}

/** Result of a vault-side token refresh (see SessionVault.refresh). */
export type VaultRefreshResult =
  /** New tokens, already written to the vault by its owner. */
  | { status: 'refreshed'; session: StoredSession }
  /** The server refused the refresh token: only a new login helps. */
  | { status: 'rejected' }
  /** Offline / server down: says nothing about the session's validity. */
  | { status: 'unavailable' }
  /** The vault cannot refresh (no native side, empty store, other server): refresh in JS. */
  | { status: 'unsupported' }

export interface SessionVault {
  read(): Promise<StoredSession | null>
  write(session: StoredSession): Promise<void>
  clear(): Promise<void>
  /** Optional single-owner refresh: on Android the native SessionTokenRefresher owns every token
   * refresh (JS and the background playback service alike), so a rotating refresh token is never
   * spent twice. `failedAccessToken` is the token that just got a 401; when the vault already holds
   * a newer one, it is returned without a network call. */
  refresh?(serverUrl: string, failedAccessToken: string): Promise<VaultRefreshResult>
}
