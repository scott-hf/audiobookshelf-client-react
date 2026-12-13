import { useState } from 'react'
import { mergeClasses } from '@/lib/merge-classes'
import { usePlayer } from './PlayerProvider'
import { useCastAvailable } from './useCastAvailable'

/**
 * The player's Cast control (WI-3940 t2550, FND-00467): starts a Chromecast handoff with
 * `connectCast()` (which opens the system device picker) and, while casting, ends it with
 * `disconnectCast()`. Rendered only when the native Cast plugin reports itself available AND the
 * player says something castable is loaded -- `canCast()` is false for an offline download (a
 * receiver cannot read on-device files), when nothing is loaded and on the web preview -- so the
 * control is hidden, never shown and failing.
 */
export default function CastButton({ className }: { className?: string }) {
  const { connectCast, disconnectCast, isCasting, canCast } = usePlayer()
  const available = useCastAvailable()
  const [busy, setBusy] = useState(false)
  // `isCasting()` reads the handoff controller, not React state: this forces a re-read after a tap.
  const [, setTick] = useState(0)

  if (!available || !canCast()) return null

  const casting = isCasting()

  const onClick = async () => {
    if (busy) return
    setBusy(true)
    try {
      if (casting) await disconnectCast()
      else await connectCast()
    } finally {
      setBusy(false)
      setTick((tick) => tick + 1)
    }
  }

  return (
    <button
      type="button"
      data-testid="player-cast"
      onClick={() => void onClick()}
      disabled={busy}
      aria-pressed={casting}
      aria-label={casting ? 'Stop casting' : 'Cast to a device'}
      className={mergeClasses(
        'flex items-center gap-1 rounded-md border px-3 py-1.5 text-sm font-semibold transition-colors disabled:cursor-not-allowed disabled:opacity-50',
        casting ? 'bg-accent border-accent text-black-600' : 'bg-primary border-border text-foreground hover:bg-bg-hover',
        className
      )}
    >
      <span className="material-symbols text-base" aria-hidden="true">
        {casting ? 'cast_connected' : 'cast'}
      </span>
      {casting ? 'Casting' : 'Cast'}
    </button>
  )
}
