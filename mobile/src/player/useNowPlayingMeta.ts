import { useEffect, useState } from 'react'
import { useAuth } from '../auth/AuthProvider'
import { useDownloads } from '../downloads/DownloadProvider'
import type { AbsLibraryItem } from '../types/abs'
import { localCoverSrc, parseLocalManifest, type LocalManifest } from './offlineSource'

export interface NowPlayingMeta {
  title?: string
  authorName?: string | null
  /** Resolved authorized/local URL, or null when there is nothing to show (no live item and no
   * downloaded cover) -- same fallback BookCover already treats as "show the typographic tile". */
  coverUrl: string | null
  /** The live server item, when reachable; null while loading, offline, or for an unknown id.
   * Exposed (not just title/cover/author) so a caller that needs more -- PlayerPage's chapters --
   * can read it without a second `getLibraryItem` lookup. */
  item: AbsLibraryItem | null
  /** Parsed download manifest for this item, or null when it was never downloaded. */
  offline: LocalManifest | null
}

/**
 * Title/author/cover (and the raw item/offline manifest) for `itemId`, live-server-first with an
 * offline fallback. Shared by PlayerPage (full player) and NowPlayingBanner (mini player) so the
 * two never disagree about what is "now playing".
 *
 * The live server item wins when reachable; otherwise a downloaded book falls back to the
 * metadata and cover its manifest captured at download time. A failed/absent lookup silently
 * degrades rather than erroring -- the offline route (/downloads/:itemId/play) may have no
 * reachable server at all.
 */
export function useNowPlayingMeta(itemId: string | null | undefined): NowPlayingMeta {
  const { client } = useAuth()
  const { localItems } = useDownloads()
  const [item, setItem] = useState<AbsLibraryItem | null>(null)

  useEffect(() => {
    setItem(null)
    if (!itemId) return
    let cancelled = false
    client
      .getLibraryItem(itemId)
      .then((result) => {
        if (!cancelled) setItem(result)
      })
      .catch(() => {
        /* offline or unreachable -- fallback metadata is used instead */
      })
    return () => {
      cancelled = true
    }
  }, [client, itemId])

  const offline = itemId ? parseLocalManifest(localItems.find((entry) => entry.libraryItemId === itemId)) : null
  const title = item?.media.metadata.title ?? offline?.title
  const authorName = item?.media.metadata.authorName ?? offline?.author
  const coverUrl = !itemId ? null : item ? client.authorizedStreamUrl(`/api/items/${encodeURIComponent(itemId)}/cover`) : localCoverSrc(offline?.coverPath)

  return { title, authorName, coverUrl, item, offline }
}
