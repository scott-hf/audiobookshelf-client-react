import BookCover from './BookCover'
import { useTypeSafeTranslations } from '../hooks/useTypeSafeTranslations'

interface SeriesCardProps {
  /** Series name -- `series.name` (shelf) or `item.collapsedSeries.name` (collapsed library row). */
  name: string
  /** Number of books in the series -- `series.books?.length` or `item.collapsedSeries.numBooks`. */
  bookCount: number
  /** Cover of the series' first book, resolved by the caller (it owns the authorized URL). */
  coverUrl?: string | null
  /** Tap handler. Omit for a plain, non-interactive tile -- a tappable card that goes nowhere is
   * worse than a plain one, so a caller with no destination (e.g. the home shelf rail) just
   * leaves this out. */
  onSelect?: () => void
}

/** Lightweight series tile: the first book's cover over the series name and book count. */
export default function SeriesCard({ name, bookCount, coverUrl, onSelect }: SeriesCardProps) {
  const t = useTypeSafeTranslations()
  const content = (
    <>
      <BookCover title={name} coverUrl={coverUrl} />
      <span className="text-foreground mt-1.5 line-clamp-2 text-sm leading-snug font-semibold">{name}</span>
      {bookCount > 0 && <span className="text-foreground-subdued line-clamp-1 text-xs">{t('LabelMobileSeriesBookCount', { count: bookCount })}</span>}
    </>
  )

  if (!onSelect) return <div className="flex w-full flex-col text-left">{content}</div>

  return (
    <button
      type="button"
      className="group focus-visible:outline-foreground-muted flex w-full flex-col text-left focus-visible:outline-1 focus-visible:outline-offset-2"
      onClick={onSelect}
    >
      {content}
    </button>
  )
}
