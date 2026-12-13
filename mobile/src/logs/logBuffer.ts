/**
 * Bounded diagnostic log ring buffer behind Settings -> "Export logs". Captures `console.warn` /
 * `console.error`, uncaught errors / unhandled rejections and explicit app events
 * (`logAppEvent`). Persisted to `localStorage` (best-effort) so a crash-then-restart export still
 * includes the previous session. Never stores credentials: values matching bearer/token/password
 * shapes are redacted before they enter the buffer.
 */

export type LogLevel = 'warn' | 'error' | 'event'

export interface LogEntry {
  /** Epoch milliseconds. */
  t: number
  level: LogLevel
  message: string
}

export const LOG_STORAGE_KEY = 'shelfdroid.logs'
export const MAX_LOG_ENTRIES = 300
export const MAX_MESSAGE_CHARS = 1500

let entries: LogEntry[] = []
let loaded = false
let installed = false

const REDACTIONS: Array<[RegExp, string]> = [
  [/\bBearer\s+[A-Za-z0-9._~+/=-]+/gi, 'Bearer [redacted]'],
  [/\b(token|access_token|refresh_token|accessToken|refreshToken|password|apikey|api_key|authorization)(["']?\s*[:=]\s*["']?)[^\s"'&,}]+/gi, '$1$2[redacted]'],
  [/\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}/g, '[redacted-jwt]']
]

export function redact(text: string): string {
  return REDACTIONS.reduce((out, [pattern, replacement]) => out.replace(pattern, replacement), text)
}

function formatArg(arg: unknown): string {
  if (typeof arg === 'string') return arg
  if (arg instanceof Error) return arg.stack || `${arg.name}: ${arg.message}`
  try {
    return JSON.stringify(arg) ?? String(arg)
  } catch {
    return String(arg)
  }
}

function load(): void {
  if (loaded) return
  loaded = true
  try {
    const raw = window.localStorage.getItem(LOG_STORAGE_KEY)
    const parsed = raw ? (JSON.parse(raw) as unknown) : null
    if (Array.isArray(parsed)) {
      entries = (parsed as LogEntry[])
        .filter((e) => e && typeof e.t === 'number' && typeof e.message === 'string')
        .slice(-MAX_LOG_ENTRIES)
    }
  } catch {
    entries = []
  }
}

function persist(): void {
  try {
    window.localStorage.setItem(LOG_STORAGE_KEY, JSON.stringify(entries))
  } catch {
    // Best-effort (quota/unavailable): the in-memory buffer still works.
  }
}

export function appendLog(level: LogLevel, message: string, now: number = Date.now()): void {
  load()
  const clean = redact(message)
  const message_ = clean.length > MAX_MESSAGE_CHARS ? `${clean.slice(0, MAX_MESSAGE_CHARS)}…[truncated]` : clean
  entries.push({ t: now, level, message: message_ })
  if (entries.length > MAX_LOG_ENTRIES) entries = entries.slice(-MAX_LOG_ENTRIES)
  persist()
}

/** Records an app event (e.g. `logAppEvent('theme', 'light')`). */
export function logAppEvent(name: string, detail?: string): void {
  appendLog('event', detail ? `${name}: ${detail}` : name)
}

export function getLogEntries(): LogEntry[] {
  load()
  return [...entries]
}

export function clearLogs(): void {
  entries = []
  loaded = true
  persist()
}

/** Test hook: forget in-memory state so the next access re-reads storage. */
export function resetLogBufferForTests(): void {
  entries = []
  loaded = false
}

/** Wraps `console.warn`/`console.error` and hooks window `error`/`unhandledrejection`.
 * Idempotent; the original console methods are still called. */
export function installLogCapture(): void {
  if (installed || typeof window === 'undefined') return
  installed = true

  for (const level of ['warn', 'error'] as const) {
    const original = console[level].bind(console)
    console[level] = (...args: unknown[]) => {
      try {
        appendLog(level, args.map(formatArg).join(' '))
      } catch {
        // Capture must never break the caller's logging.
      }
      original(...args)
    }
  }

  window.addEventListener('error', (event) => {
    appendLog('error', `Uncaught: ${event.message}${event.filename ? ` (${event.filename}:${event.lineno})` : ''}`)
  })
  window.addEventListener('unhandledrejection', (event) => {
    appendLog('error', `Unhandled rejection: ${formatArg((event as PromiseRejectionEvent).reason)}`)
  })
}
