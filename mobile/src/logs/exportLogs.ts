import { Capacitor } from '@capacitor/core'
import AbsFileSystemNative from '../native/absFileSystemPlugin'
import { getLogEntries, logAppEvent } from './logBuffer'

export type ExportLogsMethod = 'share' | 'download' | 'cancelled'

export interface ExportLogsResult {
  method: ExportLogsMethod
  fileName: string
  bytes: number
}

/** Renders the ring buffer as plain text with a short environment header (so the file is
 * never empty, even when nothing has been logged yet). */
export function formatLogReport(now: Date = new Date()): string {
  const entries = getLogEntries()
  const header = [
    'Audiobookshelf+ mobile log export',
    `Exported: ${now.toISOString()}`,
    `User agent: ${typeof navigator !== 'undefined' ? navigator.userAgent : 'unknown'}`,
    `Entries: ${entries.length}`,
    ''
  ]
  const lines = entries.map((e) => `${new Date(e.t).toISOString()} [${e.level.toUpperCase()}] ${e.message}`)
  return [...header, ...(lines.length ? lines : ['(no warnings, errors or events recorded)']), ''].join('\n')
}

export function logFileName(now: Date = new Date()): string {
  return `abs-mobile-logs-${now.toISOString().replace(/[:.]/g, '-')}.txt`
}

/**
 * Builds the log file and hands it to the OS. In the Android app the native
 * `AbsFileSystem.shareTextFile` opens the system share sheet: Android System WebView implements
 * neither `navigator.share({ files })` nor blob-anchor downloads, so neither browser path below
 * would do anything there. A native failure is thrown (the caller reports it), never turned into a
 * download that silently does nothing. In a browser (dev preview): the Web Share API with a file
 * when supported, else a blob download.
 */
export async function exportLogs(now: Date = new Date()): Promise<ExportLogsResult> {
  const text = formatLogReport(now)
  const fileName = logFileName(now)
  const file = new File([text], fileName, { type: 'text/plain' })
  logAppEvent('export-logs', `${file.size} bytes`)

  if (Capacitor.isNativePlatform()) {
    await AbsFileSystemNative.shareTextFile({ fileName, text, mimeType: 'text/plain', title: 'Audiobookshelf+ logs' })
    return { method: 'share', fileName, bytes: file.size }
  }

  const nav = navigator as Navigator & { canShare?: (data: ShareData) => boolean }
  if (typeof nav.share === 'function' && typeof nav.canShare === 'function' && nav.canShare({ files: [file] })) {
    try {
      await nav.share({ files: [file], title: 'Audiobookshelf+ logs' })
      return { method: 'share', fileName, bytes: file.size }
    } catch (error) {
      if (error instanceof DOMException && error.name === 'AbortError') return { method: 'cancelled', fileName, bytes: file.size }
      // Share failed for another reason -> fall through to the download fallback.
    }
  }

  const url = URL.createObjectURL(file)
  try {
    const anchor = document.createElement('a')
    anchor.href = url
    anchor.download = fileName
    anchor.style.display = 'none'
    document.body.appendChild(anchor)
    anchor.click()
    anchor.remove()
  } finally {
    setTimeout(() => URL.revokeObjectURL(url), 10_000)
  }
  return { method: 'download', fileName, bytes: file.size }
}
