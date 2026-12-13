import type { AbsClient } from '../api/absClient'
import type { AbsLibraryItem } from '../types/abs'

/** One playable book row in the Android Auto browse tree. */
export interface AutoBrowseBook {
  id: string
  title: string
  author?: string
}

/** Payload of `AbsAudioPlayerPlugin.setBrowseShelves` (parsed by `ShelfBrowseRepository.fromJson`
 * in BrowseTree.kt). Downloads are not part of it: native lists those from its own offline catalog. */
export interface AutoBrowseShelves {
  continueListening: AutoBrowseBook[]
  libraries: { id: string; title: string; books: AutoBrowseBook[] }[]
}

/** The `playRequested` event payload: Android Auto resolved a tap / voice search to this book. */
export interface AutoPlayRequest {
  libraryItemId: string
  mediaId?: string
}

/** Books listed per library in Auto. Car head units cap long lists anyway, and this is fetched on
 * every sign-in, so it stays one bounded page per library (title order, like the library screen). */
export const AUTO_BROWSE_BOOKS_PER_LIBRARY = 100

const CONTINUE_LISTENING_SHELF_ID = 'continue-listening'

export function toAutoBrowseBook(item: AbsLibraryItem): AutoBrowseBook | null {
  if (!item?.id) return null
  const metadata = item.media?.metadata
  const title = metadata?.title?.trim() || item.id
  const author = metadata?.authorName?.trim()
  return author ? { id: item.id, title, author } : { id: item.id, title }
}

function toBooks(items: unknown): AutoBrowseBook[] {
  if (!Array.isArray(items)) return []
  return items.map((item) => toAutoBrowseBook(item as AbsLibraryItem)).filter((book): book is AutoBrowseBook => book !== null)
}

/**
 * Builds the Auto shelves from the server: every book library (podcast libraries are skipped --
 * the native player has no episode model), its first [AUTO_BROWSE_BOOKS_PER_LIBRARY] books, and
 * the Continue Listening shelf of each, merged without duplicates. A library whose requests fail
 * is listed with what did load (or no books) rather than failing the whole push; only the library
 * list itself failing rejects.
 */
export async function buildAutoBrowseShelves(client: Pick<AbsClient, 'getLibraries' | 'getLibraryItems' | 'getLibraryPersonalized'>): Promise<AutoBrowseShelves> {
  const { libraries } = await client.getLibraries()
  const bookLibraries = (libraries ?? []).filter((library) => library.mediaType === 'book')

  const perLibrary = await Promise.all(
    bookLibraries.map(async (library) => {
      const [items, shelves] = await Promise.all([
        client.getLibraryItems(library.id, { limit: AUTO_BROWSE_BOOKS_PER_LIBRARY }).catch(() => null),
        client.getLibraryPersonalized(library.id).catch(() => null)
      ])
      const continueShelf = Array.isArray(shelves) ? shelves.find((shelf) => shelf?.id === CONTINUE_LISTENING_SHELF_ID) : undefined
      return {
        library: { id: library.id, title: library.name || library.id, books: toBooks(items?.results) },
        continueListening: toBooks(continueShelf?.entities)
      }
    })
  )

  const seen = new Set<string>()
  const continueListening = perLibrary
    .flatMap((entry) => entry.continueListening)
    .filter((book) => (seen.has(book.id) ? false : (seen.add(book.id), true)))
  return { continueListening, libraries: perLibrary.map((entry) => entry.library) }
}

/** What an Auto play request should do given what the player holds: the book already loaded (and
 * not failed/idle) just resumes; anything else goes through a full `play()`. */
export function autoPlayAction(requestedItemId: string, loadedItemId: string | null, status: string): 'resume' | 'play' {
  return loadedItemId === requestedItemId && status !== 'idle' && status !== 'error' ? 'resume' : 'play'
}
