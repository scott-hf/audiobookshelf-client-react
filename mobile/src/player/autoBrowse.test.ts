import { describe, expect, it, vi } from 'vitest'
import { AUTO_BROWSE_BOOKS_PER_LIBRARY, autoPlayAction, buildAutoBrowseShelves, toAutoBrowseBook } from './autoBrowse'
import type { AbsLibraryItem } from '../types/abs'

const item = (id: string, title: string, authorName?: string | null): AbsLibraryItem =>
  ({ id, libraryId: 'lib', media: { metadata: { title, authorName } } }) as AbsLibraryItem

describe('autoBrowse', () => {
  it('maps a library item to a browse book, falling back to the id for a blank title', () => {
    expect(toAutoBrowseBook(item('b1', 'Title', 'Author'))).toEqual({ id: 'b1', title: 'Title', author: 'Author' })
    expect(toAutoBrowseBook(item('b2', '  ', null))).toEqual({ id: 'b2', title: 'b2' })
    expect(toAutoBrowseBook({} as AbsLibraryItem)).toBeNull()
  })

  it('builds book libraries with a bounded page and de-duplicated continue listening', async () => {
    const client = {
      getLibraries: vi.fn().mockResolvedValue({
        libraries: [
          { id: 'l1', name: 'Books', mediaType: 'book' },
          { id: 'p1', name: 'Pods', mediaType: 'podcast' },
          { id: 'l2', name: 'More', mediaType: 'book' }
        ]
      }),
      getLibraryItems: vi.fn().mockImplementation((id: string) =>
        id === 'l2' ? Promise.reject(new Error('down')) : Promise.resolve({ results: [item('a', 'A')], total: 1 })
      ),
      getLibraryPersonalized: vi.fn().mockResolvedValue([
        { id: 'recently-added', entities: [item('x', 'X')] },
        { id: 'continue-listening', entities: [item('c', 'C')] }
      ])
    }

    const shelves = await buildAutoBrowseShelves(client as never)

    expect(client.getLibraryItems).toHaveBeenCalledWith('l1', { limit: AUTO_BROWSE_BOOKS_PER_LIBRARY })
    expect(client.getLibraryItems).not.toHaveBeenCalledWith('p1', expect.anything())
    expect(shelves).toEqual({
      continueListening: [{ id: 'c', title: 'C' }],
      libraries: [
        { id: 'l1', title: 'Books', books: [{ id: 'a', title: 'A' }] },
        { id: 'l2', title: 'More', books: [] }
      ]
    })
  })

  it('rejects only when the library list itself fails', async () => {
    await expect(buildAutoBrowseShelves({ getLibraries: () => Promise.reject(new Error('offline')) } as never)).rejects.toThrow('offline')
  })

  it('resumes the already-loaded book and plays anything else', () => {
    expect(autoPlayAction('b1', 'b1', 'paused')).toBe('resume')
    expect(autoPlayAction('b1', 'b1', 'error')).toBe('play')
    expect(autoPlayAction('b1', 'b1', 'idle')).toBe('play')
    expect(autoPlayAction('b1', 'b2', 'playing')).toBe('play')
    expect(autoPlayAction('b1', null, 'idle')).toBe('play')
  })
})
