import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createAbsClient } from '../api/absClient'
import { normalizeServerUrl, SessionStore } from './session'
import type { SessionVault } from './vault'
import { toVaultRefreshResult } from '../native/secureSession'

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } })
}

const loginResponse = { user: { id: 'u1', accessToken: 'access-1', refreshToken: 'refresh-1' } }
const refreshResponse = { user: { accessToken: 'new-access', refreshToken: 'new-refresh' } }
const librariesResponse = { libraries: [{ id: 'lib1', name: 'Books', mediaType: 'book' }] }

describe('normalizeServerUrl', () => {
  it('defaults to https and strips trailing slashes', () => {
    expect(normalizeServerUrl('books.test/')).toBe('https://books.test')
    expect(normalizeServerUrl('https://books.test//')).toBe('https://books.test')
  })

  it('preserves an explicit scheme and port', () => {
    expect(normalizeServerUrl('http://books.test:13378/')).toBe('http://books.test:13378')
  })
})

describe('SessionStore', () => {
  let vault: SessionVault
  let fetcher: ReturnType<typeof vi.fn>

  beforeEach(() => {
    vault = {
      read: vi.fn().mockResolvedValue(null),
      write: vi.fn().mockResolvedValue(undefined),
      clear: vi.fn().mockResolvedValue(undefined)
    }
    fetcher = vi.fn()
  })

  it('logs in, stores tokens, and retries one 401 after refresh', async () => {
    fetcher
      .mockResolvedValueOnce(json(loginResponse))
      .mockResolvedValueOnce(new Response('', { status: 401 }))
      .mockResolvedValueOnce(json(refreshResponse))
      .mockResolvedValueOnce(json(librariesResponse))

    const session = new SessionStore({ vault, fetcher: fetcher as unknown as typeof fetch })
    await session.login('https://books.test', 'scott', 'password')

    const client = createAbsClient({ session, fetcher: fetcher as unknown as typeof fetch })
    await expect(client.getLibraries()).resolves.toEqual(librariesResponse)

    expect(vault.write).toHaveBeenLastCalledWith(expect.objectContaining({ accessToken: 'new-access', refreshToken: 'new-refresh' }))
    expect(fetcher).toHaveBeenCalledTimes(4)
  })

  it('trims the server address and username it logs in with, but never the password', async () => {
    fetcher.mockResolvedValueOnce(json(loginResponse))

    const session = new SessionStore({ vault, fetcher: fetcher as unknown as typeof fetch })
    await session.login('  https://books.test/ \n', ' scott\t', ' pass word ')

    const [url, init] = fetcher.mock.calls[0] as [string, RequestInit]
    expect(url).toBe('https://books.test/login')
    expect(JSON.parse(String(init.body))).toEqual({ username: 'scott', password: ' pass word ' })
    expect(vault.write).toHaveBeenLastCalledWith(expect.objectContaining({ serverUrl: 'https://books.test' }))
  })

  it('surfaces the original 401 when refresh fails', async () => {
    fetcher.mockResolvedValueOnce(json(loginResponse)).mockResolvedValueOnce(new Response('', { status: 401 })).mockResolvedValueOnce(new Response('', { status: 401 }))

    const session = new SessionStore({ vault, fetcher: fetcher as unknown as typeof fetch })
    await session.login('https://books.test', 'scott', 'password')

    const client = createAbsClient({ session, fetcher: fetcher as unknown as typeof fetch })
    await expect(client.getLibraries()).rejects.toMatchObject({ status: 401 })
  })

  it('restores a persisted session from the vault without a network call', async () => {
    vault.read = vi.fn().mockResolvedValue({ serverUrl: 'https://books.test', accessToken: 'a', refreshToken: 'r' })
    const session = new SessionStore({ vault, fetcher: fetcher as unknown as typeof fetch })
    const state = await session.restore()
    expect(state).toEqual({ status: 'authenticated', serverUrl: 'https://books.test' })
    expect(fetcher).not.toHaveBeenCalled()
  })

  // A server restore rolled back the `sessions` table, so the phone's refresh token no longer
  // existed ("[TokenManager] Failed to refresh token. Session not found"). The app stayed
  // `authenticated` with a token the server would never honour and showed "Could not load
  // libraries." on every screen, with no route back in but finding Log out by hand.
  it('signs out when the server definitively rejects the refresh token', async () => {
    fetcher.mockResolvedValueOnce(json(loginResponse)).mockResolvedValueOnce(new Response('', { status: 404 }))

    const session = new SessionStore({ vault, fetcher: fetcher as unknown as typeof fetch })
    await session.login('https://books.test', 'scott', 'password')
    expect(session.getState().status).toBe('authenticated')

    await expect(session.refresh()).resolves.toBe(false)
    expect(session.getState()).toEqual({ status: 'unauthenticated', serverUrl: null })
    expect(vault.clear).toHaveBeenCalledTimes(1)
  })

  // The opposite case, and the one that must not sign anyone out: offline, or the server down.
  // Nothing has been learned about the session, and signing out would take the downloaded books
  // offline with the user.
  it.each([
    ['a network failure', () => Promise.reject(new TypeError('Failed to fetch'))],
    ['a server error', () => Promise.resolve(new Response('', { status: 503 }))]
  ])('keeps the session through %s', async (_label, outcome) => {
    fetcher.mockResolvedValueOnce(json(loginResponse)).mockImplementationOnce(outcome)

    const session = new SessionStore({ vault, fetcher: fetcher as unknown as typeof fetch })
    await session.login('https://books.test', 'scott', 'password')

    await expect(session.refresh()).resolves.toBe(false)
    expect(session.getState()).toEqual({ status: 'authenticated', serverUrl: 'https://books.test' })
    expect(vault.clear).not.toHaveBeenCalled()
  })

  it('clears the vault and session state on logout', async () => {
    fetcher.mockResolvedValueOnce(json(loginResponse))
    const session = new SessionStore({ vault, fetcher: fetcher as unknown as typeof fetch })
    await session.login('https://books.test', 'scott', 'password')
    await session.logout()
    expect(vault.clear).toHaveBeenCalledTimes(1)
    expect(session.getState()).toEqual({ status: 'unauthenticated', serverUrl: null })
  })

  it('never logs access or refresh tokens', async () => {
    const logSpy = vi.spyOn(console, 'log').mockImplementation(() => {})
    const errorSpy = vi.spyOn(console, 'error').mockImplementation(() => {})
    fetcher.mockResolvedValueOnce(json({ user: { id: 'u1', accessToken: 'secret-access', refreshToken: 'secret-refresh' } }))

    const session = new SessionStore({ vault, fetcher: fetcher as unknown as typeof fetch })
    await session.login('https://books.test', 'scott', 'password')

    const logged = [...logSpy.mock.calls, ...errorSpy.mock.calls].flat().join(' ')
    expect(logged).not.toContain('secret-access')
    expect(logged).not.toContain('secret-refresh')

    logSpy.mockRestore()
    errorSpy.mockRestore()
  })
})

describe('SessionStore with a native refresh owner (vault.refresh)', () => {
  const stored = { serverUrl: 'https://books.test', accessToken: 'a1', refreshToken: 'r1' }
  let vault: SessionVault & { refresh: ReturnType<typeof vi.fn> }
  let fetcher: ReturnType<typeof vi.fn>

  async function restored() {
    const session = new SessionStore({ vault, fetcher: fetcher as unknown as typeof fetch })
    await session.restore()
    return session
  }

  beforeEach(() => {
    vault = {
      read: vi.fn().mockResolvedValue(stored),
      write: vi.fn().mockResolvedValue(undefined),
      clear: vi.fn().mockResolvedValue(undefined),
      refresh: vi.fn()
    }
    fetcher = vi.fn()
  })

  it('adopts the tokens native refreshed (and wrote) without its own /auth/refresh call', async () => {
    vault.refresh.mockResolvedValue({ status: 'refreshed', session: { ...stored, accessToken: 'a2', refreshToken: 'r2' } })
    const session = await restored()
    await expect(session.refresh()).resolves.toBe(true)
    expect(vault.refresh).toHaveBeenCalledWith('https://books.test', 'a1')
    expect(session.getAccessToken()).toBe('a2')
    expect(fetcher).not.toHaveBeenCalled()
    expect(vault.write).not.toHaveBeenCalled()
  })

  it('signs out on a rejected refresh and keeps the session when native is unavailable', async () => {
    vault.refresh.mockResolvedValueOnce({ status: 'unavailable' }).mockResolvedValueOnce({ status: 'rejected' })
    const session = await restored()
    await expect(session.refresh()).resolves.toBe(false)
    expect(session.getState().status).toBe('authenticated')
    await expect(session.refresh()).resolves.toBe(false)
    expect(session.getState().status).toBe('unauthenticated')
    expect(vault.clear).toHaveBeenCalled()
    expect(fetcher).not.toHaveBeenCalled()
  })

  it('falls back to its own refresh when the vault cannot refresh', async () => {
    vault.refresh.mockResolvedValue({ status: 'unsupported' })
    fetcher.mockResolvedValueOnce(json(refreshResponse))
    const session = await restored()
    await expect(session.refresh()).resolves.toBe(true)
    expect(fetcher).toHaveBeenCalledWith('https://books.test/auth/refresh', expect.objectContaining({ method: 'POST' }))
    expect(session.getAccessToken()).toBe('new-access')
  })
})

describe('toVaultRefreshResult', () => {
  it('maps native replies, treating a missing bridge or an empty store as "refresh in JS"', async () => {
    const session = { serverUrl: 'https://books.test', accessToken: 'a2', refreshToken: 'r2' }
    await expect(toVaultRefreshResult(async () => ({ status: 'refreshed', session }))).resolves.toEqual({ status: 'refreshed', session })
    await expect(toVaultRefreshResult(async () => ({ status: 'rejected', httpStatus: 401 }))).resolves.toEqual({ status: 'rejected' })
    await expect(toVaultRefreshResult(async () => ({ status: 'unavailable' }))).resolves.toEqual({ status: 'unavailable' })
    await expect(toVaultRefreshResult(async () => ({ status: 'nosession' }))).resolves.toEqual({ status: 'unsupported' })
    await expect(toVaultRefreshResult(() => Promise.reject(new Error('not implemented')))).resolves.toEqual({ status: 'unsupported' })
  })
})
