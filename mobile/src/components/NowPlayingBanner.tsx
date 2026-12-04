import { useLocation, useNavigate } from 'react-router-dom'
import { useTypeSafeTranslations } from '../hooks/useTypeSafeTranslations'
import { usePlayer } from '../player/PlayerProvider'
import { useNowPlayingMeta } from '../player/useNowPlayingMeta'

/**
 * Persistent "now playing" mini-player, mounted above the tab bar (see App.tsx) so Library/
 * Downloads/Settings browsing keeps a one-tap way back to playback -- the Spotify/Audible-style
 * mini player, which the app had no equivalent of at all.
 *
 * Visible whenever the player has an item loaded, INCLUDING while paused: a mini player that
 * disappears on pause loses the "tap to return" affordance exactly when it is most useful.
 * Hidden on the full player screen itself (reached at both `/library/:id/item/:id/play` and
 * `/downloads/:id/play`, hence the path-suffix check rather than a route match) so the two never
 * stack.
 */
export default function NowPlayingBanner() {
  const t = useTypeSafeTranslations()
  const location = useLocation()
  const navigate = useNavigate()
  const { state, pause, resume } = usePlayer()
  const { itemId, status, playWhenReady } = state
  const { title, coverUrl } = useNowPlayingMeta(itemId)

  if (!itemId || status === 'idle' || location.pathname.endsWith('/play')) return null

  // Mirrors PlayerPage's own showPause logic: buffering with intent to play shows Pause, since a
  // tap should pause rather than call resume() on an already-playing-intent player.
  const showPause = status === 'playing' || (status === 'buffering' && playWhenReady)

  return (
    <div data-testid="now-playing-banner" className="bg-primary border-border box-shadow-md-up z-10 flex shrink-0 items-center gap-3 border-t px-3 py-2">
      <button
        type="button"
        className="flex min-w-0 flex-1 items-center gap-3 text-left"
        onClick={() => navigate(`/downloads/${encodeURIComponent(itemId)}/play`)}
        aria-label={t('LabelMobileNowPlayingBanner', { title: title ?? '' })}
      >
        <span className="bg-black-500 flex size-10 shrink-0 items-center justify-center overflow-hidden rounded-md" aria-hidden="true">
          {coverUrl ? (
            <img src={coverUrl} alt="" className="h-full w-full object-cover" />
          ) : (
            <span className="material-symbols text-foreground-subdued/50 text-xl">book_2</span>
          )}
        </span>
        <span className="text-foreground min-w-0 flex-1 truncate text-sm font-semibold">{title}</span>
      </button>
      <button
        type="button"
        onClick={() => {
          if (showPause) pause()
          else void resume()
        }}
        aria-label={showPause ? t('ButtonPause') : t('ButtonPlay')}
        className="text-foreground flex size-9 shrink-0 items-center justify-center"
      >
        <span className="material-symbols fill text-2xl" aria-hidden="true">
          {showPause ? 'pause' : 'play_arrow'}
        </span>
      </button>
    </div>
  )
}
