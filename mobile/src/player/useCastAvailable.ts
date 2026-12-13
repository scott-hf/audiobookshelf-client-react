import { useEffect, useState } from 'react'
import CastNative from '../native/castPlugin'

/**
 * Whether the native Cast plugin reports Chromecast as usable on this device (WI-3940 t2550).
 * `false` until the bridge answers, and on any failure: on the web/dev preview no `Cast` plugin is
 * registered, so `isAvailable()` rejects ("not implemented") -- a Cast control must stay hidden
 * then, never shown and failing.
 */
export function useCastAvailable(): boolean {
  const [available, setAvailable] = useState(false)

  useEffect(() => {
    let cancelled = false
    const probe = async () => {
      try {
        const result = await CastNative.isAvailable()
        if (!cancelled) setAvailable(result?.available === true)
      } catch {
        if (!cancelled) setAvailable(false)
      }
    }
    void probe()
    return () => {
      cancelled = true
    }
  }, [])

  return available
}
