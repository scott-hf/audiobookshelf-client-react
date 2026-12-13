import { beforeEach, describe, expect, it, vi } from 'vitest'

const native = vi.hoisted(() => ({ isNativePlatform: vi.fn(), shareTextFile: vi.fn() }))
vi.mock('@capacitor/core', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@capacitor/core')>()),
  Capacitor: { isNativePlatform: native.isNativePlatform }
}))
vi.mock('../native/absFileSystemPlugin', () => ({ default: { shareTextFile: native.shareTextFile } }))

import { exportLogs, formatLogReport } from './exportLogs'
import { appendLog, clearLogs, getLogEntries, LOG_STORAGE_KEY, logAppEvent, MAX_LOG_ENTRIES, redact, resetLogBufferForTests } from './logBuffer'

beforeEach(() => {
  window.localStorage.clear()
  resetLogBufferForTests()
  vi.restoreAllMocks()
  native.isNativePlatform.mockReset().mockReturnValue(false)
  native.shareTextFile.mockReset().mockResolvedValue({ shared: true })
})

describe('logBuffer', () => {
  it('keeps only the newest MAX_LOG_ENTRIES entries', () => {
    for (let i = 0; i < MAX_LOG_ENTRIES + 25; i += 1) appendLog('warn', `w${i}`, i)
    const entries = getLogEntries()
    expect(entries).toHaveLength(MAX_LOG_ENTRIES)
    expect(entries[0].message).toBe('w25')
    expect(entries.at(-1)?.message).toBe(`w${MAX_LOG_ENTRIES + 24}`)
  })

  it('persists to localStorage and restores after a reload', () => {
    logAppEvent('theme', 'light')
    expect(window.localStorage.getItem(LOG_STORAGE_KEY)).toContain('theme: light')
    resetLogBufferForTests()
    expect(getLogEntries().map((e) => e.message)).toEqual(['theme: light'])
  })

  it('redacts bearer tokens, token params and JWTs', () => {
    expect(redact('Authorization: Bearer abc.def-123')).not.toContain('abc.def-123')
    expect(redact('GET /x?token=s3cr3t&y=1')).toBe('GET /x?token=[redacted]&y=1')
    expect(redact('jwt eyJhbGciOiJIUzI1.eyJzdWIiOiIxMjM0.SflKxwRJSMeKKF2QT4')).toContain('[redacted-jwt]')
  })

  it('truncates very long messages', () => {
    appendLog('error', 'x'.repeat(5000))
    expect(getLogEntries()[0].message.length).toBeLessThan(1600)
  })

  it('clearLogs empties the buffer', () => {
    appendLog('warn', 'a')
    clearLogs()
    expect(getLogEntries()).toEqual([])
  })
})

describe('exportLogs', () => {
  it('formats a non-empty report even with no entries', () => {
    const text = formatLogReport(new Date('2026-01-02T03:04:05Z'))
    expect(text).toContain('Exported: 2026-01-02T03:04:05.000Z')
    expect(text).toContain('no warnings, errors or events recorded')
  })

  it('shares a non-empty text file when the WebView supports file sharing', async () => {
    appendLog('error', 'boom')
    const share = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'share', { value: share, configurable: true })
    Object.defineProperty(navigator, 'canShare', { value: () => true, configurable: true })

    const result = await exportLogs(new Date('2026-01-02T03:04:05Z'))

    expect(result.method).toBe('share')
    expect(result.bytes).toBeGreaterThan(0)
    const shared = share.mock.calls[0][0].files[0] as File
    expect(shared.name).toBe('abs-mobile-logs-2026-01-02T03-04-05-000Z.txt')
    const content = await new Promise<string>((resolve) => {
      const reader = new FileReader()
      reader.onload = () => resolve(String(reader.result))
      reader.readAsText(shared)
    })
    expect(content).toContain('[ERROR] boom')
  })

  it('reports a cancelled share without falling back to download', async () => {
    Object.defineProperty(navigator, 'share', { value: vi.fn().mockRejectedValue(new DOMException('x', 'AbortError')), configurable: true })
    Object.defineProperty(navigator, 'canShare', { value: () => true, configurable: true })
    const createUrl = vi.fn().mockReturnValue('blob:x')
    URL.createObjectURL = createUrl

    const result = await exportLogs()

    expect(result.method).toBe('cancelled')
    expect(createUrl).not.toHaveBeenCalled()
  })

  it('falls back to a blob download when file sharing is unavailable', async () => {
    Object.defineProperty(navigator, 'share', { value: undefined, configurable: true })
    Object.defineProperty(navigator, 'canShare', { value: undefined, configurable: true })
    let blob: Blob | undefined
    URL.createObjectURL = vi.fn((b: Blob | MediaSource) => {
      blob = b as Blob
      return 'blob:logs'
    })
    URL.revokeObjectURL = vi.fn()
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => undefined)

    const result = await exportLogs()

    expect(result.method).toBe('download')
    expect(click).toHaveBeenCalledTimes(1)
    expect(blob?.size).toBeGreaterThan(0)
    expect(result.bytes).toBe(blob?.size)
  })

  it('in the Android app shares through the native share sheet, never the WebView paths', async () => {
    native.isNativePlatform.mockReturnValue(true)
    appendLog('error', 'boom')
    const share = vi.fn()
    Object.defineProperty(navigator, 'share', { value: share, configurable: true })
    Object.defineProperty(navigator, 'canShare', { value: () => true, configurable: true })
    const createUrl = vi.fn().mockReturnValue('blob:x')
    URL.createObjectURL = createUrl

    const result = await exportLogs(new Date('2026-01-02T03:04:05Z'))

    expect(result.method).toBe('share')
    expect(native.shareTextFile).toHaveBeenCalledTimes(1)
    const options = native.shareTextFile.mock.calls[0][0] as { fileName: string; text: string; mimeType: string }
    expect(options.fileName).toBe('abs-mobile-logs-2026-01-02T03-04-05-000Z.txt')
    expect(options.mimeType).toBe('text/plain')
    expect(options.text).toContain('[ERROR] boom')
    expect(share).not.toHaveBeenCalled()
    expect(createUrl).not.toHaveBeenCalled()
  })

  it('in the Android app surfaces a native share failure instead of a silent download', async () => {
    native.isNativePlatform.mockReturnValue(true)
    native.shareTextFile.mockRejectedValue(new Error('No activity to show the share sheet'))
    const createUrl = vi.fn().mockReturnValue('blob:x')
    URL.createObjectURL = createUrl

    await expect(exportLogs()).rejects.toThrow('No activity')
    expect(createUrl).not.toHaveBeenCalled()
  })
})
