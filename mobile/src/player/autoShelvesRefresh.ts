import type { AutoBrowseShelves } from './autoBrowse'

/** Quiet period before a scheduled re-push runs: a burst of session closes / pauses (switching books,
 * scrubbing, backgrounding) collapses into one server round trip. */
export const AUTO_SHELVES_REFRESH_DEBOUNCE_MS = 4_000

export interface AutoShelvesRefresher {
  /** Pushes now (sign-in). Supersedes any pending debounced push. Never rejects. */
  pushNow: () => Promise<void>
  /** Debounced push for "the server's progress / Continue Listening changed". Never rejects. */
  schedule: () => void
  /** Drops the pending push and discards any in-flight build result (sign-out / unmount). */
  cancel: () => void
}

/**
 * Keeps Android Auto's server-backed shelves (Continue Listening, libraries) current by re-building
 * them and handing them to the native browse repository (FND-04017). Best-effort: a failed build or
 * push is swallowed -- Auto keeps the previous shelves -- and a result built before a newer push
 * started (or after `cancel`) is dropped so a slow older response never overwrites a newer one.
 */
export function createAutoShelvesRefresher(options: {
  build: () => Promise<AutoBrowseShelves>
  push: (shelves: AutoBrowseShelves) => Promise<void>
  debounceMs?: number
}): AutoShelvesRefresher {
  const debounceMs = options.debounceMs ?? AUTO_SHELVES_REFRESH_DEBOUNCE_MS
  let generation = 0
  let timer: ReturnType<typeof setTimeout> | null = null

  const clearTimer = () => {
    if (timer !== null) clearTimeout(timer)
    timer = null
  }

  const pushNow = async (): Promise<void> => {
    clearTimer()
    const mine = ++generation
    try {
      const shelves = await options.build()
      if (mine !== generation) return
      await options.push(shelves)
    } catch {
      // Best-effort; the next trigger retries.
    }
  }

  return {
    pushNow,
    schedule: () => {
      clearTimer()
      timer = setTimeout(() => {
        timer = null
        void pushNow()
      }, debounceMs)
    },
    cancel: () => {
      clearTimer()
      generation++
    }
  }
}
