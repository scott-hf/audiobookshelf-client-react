import type { AbsPlaybackSession } from '../types/abs'
import type { LocalManifest } from './offlineSource'

/** Presentation metadata for the Android media notification and lock screen -- distinct from
 * `AbsPlaybackSession`, which is the server's playback session (tracks, position). Native owns no
 * catalogue of its own, so this is the only way title/author/artwork reach it. Every field is
 * omitted rather than sent blank; native treats each as optional. */
export interface NowPlayingMetadata {
  title?: string
  author?: string
  narrator?: string
  /** Absolute http(s) URL, a `file://`/`content://` URI, or a server-relative `/api/...` path
   * (native prefixes it with `serverUrl`, as it does for track `contentUrl`s). */
  coverUrl?: string
}

/** Server-relative on purpose: native resolves it against `serverUrl` and authenticates the fetch
 * with an `Authorization: Bearer` header, so no `?token=` query param (a credential in a URL that
 * can end up in logs and cache keys) is appended. */
export function coverUrlForItem(itemId: string): string {
  return `/api/items/${encodeURIComponent(itemId)}/cover`
}

function present(value: string | undefined | null): string | undefined {
  return typeof value === 'string' && value.trim().length > 0 ? value : undefined
}

function compact(metadata: NowPlayingMetadata): NowPlayingMetadata {
  const result: NowPlayingMetadata = {}
  if (metadata.title) result.title = metadata.title
  if (metadata.author) result.author = metadata.author
  if (metadata.narrator) result.narrator = metadata.narrator
  if (metadata.coverUrl) result.coverUrl = metadata.coverUrl
  return result
}

/** What the notification shows for a streamed session. `displayTitle`/`displayAuthor` win because
 * the server composes them for display; `mediaMetadata` is the fallback for a response that only
 * carries the raw fields. */
export function streamNowPlayingMetadata(session: AbsPlaybackSession, itemId: string): NowPlayingMetadata {
  return compact({
    title: present(session.displayTitle) ?? present(session.mediaMetadata?.title),
    author: present(session.displayAuthor) ?? present(session.mediaMetadata?.authorName),
    narrator: present(session.mediaMetadata?.narratorName),
    // The session's own item id beats the caller's: it is what the server actually resolved.
    coverUrl: coverUrlForItem(present(session.libraryItemId) ?? itemId)
  })
}

/** What the notification shows for a downloaded item, taken from its manifest so it works with no
 * server at all. */
export function offlineNowPlayingMetadata(manifest: LocalManifest | null, itemId: string): NowPlayingMetadata {
  const storedCover = present(manifest?.coverPath)
  return compact({
    title: present(manifest?.title),
    author: present(manifest?.author),
    narrator: present(manifest?.narrator),
    // The real file URI, not `Capacitor.convertFileSrc` (see `localCoverSrc`): that rewrites a path
    // into a WebView-only `https://localhost/_capacitor_file_` URL native cannot open.
    // The server-relative fallback is for a download that stored no cover: offline means the server
    // MAY be unreachable, and native degrades to no artwork rather than throwing when the fetch fails.
    coverUrl: storedCover ? toFileUri(storedCover) : coverUrlForItem(itemId)
  })
}

function toFileUri(path: string): string {
  return path.startsWith('file://') || path.startsWith('content://') ? path : `file://${path}`
}
