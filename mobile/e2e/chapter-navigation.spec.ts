import { expect, test, type Page } from '@playwright/test'

const FAKE_ABS_URL = `http://127.0.0.1:${process.env.FAKE_ABS_PORT || '4545'}`

/**
 * Exercises the player's previous/next chapter buttons, chapter toggle + list and the chapter-scoped
 * seek bar against the fixture books in e2e/support/fakeAbsServer.mjs:
 *
 *  - "The Chaptered Voyage" (abs_e2e_chaptered): one 840 s file, 8 embedded chapters starting at
 *    0 / 90 / 200 / 300 / 420 / 540 / 660 / 750.
 *  - "Three Part Harmony" (abs_e2e_multifile): three files (240 / 180 / 330 s), no chapters, so the
 *    one-chapter-per-file fallback applies: starts 0 / 240 / 420.
 *
 * The player runs in the plain Vite dev server here (not the Capacitor WebView), so playback goes
 * through the HTML audio adapter. Position is driven with the Seek range input rather than wall-clock
 * playback; the adapter reports exactly the seeked time until its 15 s sync tick, so every spec below
 * finishes well inside that window and the readout is deterministic.
 */

const CHAPTERS = [
  { title: 'Opening Credits', start: 0 },
  { title: 'Chapter 1: The Departure', start: 90 },
  { title: 'Chapter 2: Open Water', start: 200 },
  { title: 'Chapter 3: The Storm', start: 300 },
  { title: 'Chapter 4: Landfall', start: 420 },
  { title: 'Chapter 5: The Long Road', start: 540 },
  { title: 'Chapter 6: Homecoming', start: 660 },
  { title: 'Epilogue', start: 750 }
]

/** "The Chaptered Voyage" is 14 minutes; "Three Part Harmony" is 240 + 180 + 330 s. */
const CHAPTERED_DURATION = 840
const MULTIFILE_DURATION = 750

/** Same format as the page's formatTime(). */
function clock(seconds: number): string {
  const hours = Math.floor(seconds / 3600)
  const minutes = Math.floor((seconds % 3600) / 60)
  const secs = Math.floor(seconds % 60)
  if (hours > 0) return `${hours}:${String(minutes).padStart(2, '0')}:${String(secs).padStart(2, '0')}`
  return `${minutes}:${String(secs).padStart(2, '0')}`
}

/** Logs in and starts playing `title` through the UI. A full page.goto() would drop the in-memory
 * session (see vertical-slice.spec.ts), so every test starts here. */
async function openPlayer(page: Page, title: string) {
  await page.goto('/')
  await page.getByLabel('Server address').fill(FAKE_ABS_URL)
  await page.getByLabel('Username').fill('e2e-admin')
  await page.getByLabel('Password', { exact: true }).fill('password')
  await page.getByRole('button', { name: 'Sign in' }).click()

  await page.getByRole('link', { name: 'All books' }).first().click()
  await page.getByRole('button', { name: new RegExp(`^${title}`) }).click()
  await expect(page.getByRole('heading', { name: title })).toBeVisible()
  await page.getByRole('button', { name: 'Play' }).click()
  // Controls are disabled while the session loads; Pause appears once playback has started.
  await expect(page.getByRole('button', { name: 'Pause' })).toBeVisible({ timeout: 10_000 })
}

function controls(page: Page) {
  const dock = page.getByTestId('player-controls')
  return {
    toggle: page.getByTestId('player-chapter-toggle'),
    previous: dock.getByRole('button', { name: 'Previous Chapter' }),
    next: dock.getByRole('button', { name: 'Next Chapter' }),
    seekBar: dock.getByRole('slider', { name: 'Seek' }),
    /** Position within the current chapter (left of the bar, which spans that chapter). */
    chapterElapsed: page.getByTestId('player-chapter-elapsed'),
    /** What is left of the current chapter (right of the bar). */
    chapterRemaining: page.getByTestId('player-chapter-remaining'),
    /** Whole-book "position / duration" (in the middle, under the bar). */
    bookTime: page.getByTestId('player-book-time'),
    list: page.locator('#player-chapter-list')
  }
}

/** Whole-book position, read from the middle clock -- the two beside the bar are chapter-relative. */
async function expectPosition(page: Page, seconds: number, bookDuration: number) {
  await expect(controls(page).bookTime).toHaveText(`${clock(seconds)} / ${clock(bookDuration)}`)
}

/**
 * Moves to an absolute whole-book position. The seek bar only spans the chapter being played, so
 * getting anywhere else means jumping to its chapter from the list first; the input itself still
 * takes absolute seconds. React's onChange listens for the input event `fill` dispatches.
 */
async function seekTo(page: Page, chapterTitle: string, seconds: number) {
  const { toggle, list, seekBar } = controls(page)
  await toggle.click()
  await list.getByRole('button').filter({ hasText: chapterTitle }).click()
  await expect(list).toHaveCount(0)
  await seekBar.fill(String(seconds))
}

test.describe('chaptered book (abs_e2e_chaptered)', () => {
  test.beforeEach(async ({ page }) => {
    await openPlayer(page, 'The Chaptered Voyage')
  })

  test('toggle shows the current chapter title and "N of 8"', async ({ page }) => {
    const { toggle } = controls(page)
    await expect(toggle).toContainText('Opening Credits')
    await expect(toggle).toContainText('1 of 8')
  })

  test('toggle opens the chapter list: all 8 titles in order, current one aria-current', async ({ page }) => {
    const { toggle, list } = controls(page)
    await expect(toggle).toHaveAttribute('aria-expanded', 'false')
    await toggle.click()
    await expect(toggle).toHaveAttribute('aria-expanded', 'true')

    const rows = list.getByRole('button')
    await expect(rows).toHaveCount(CHAPTERS.length)
    for (const [index, chapter] of CHAPTERS.entries()) {
      await expect(rows.nth(index)).toContainText(chapter.title)
      await expect(rows.nth(index)).toContainText(clock(chapter.start))
    }
    await expect(list.locator('[aria-current="true"]')).toHaveCount(1)
    await expect(rows.nth(0)).toHaveAttribute('aria-current', 'true')
    await expect(rows.nth(3)).not.toHaveAttribute('aria-current', 'true')

    // The marker follows the position: from inside chapter 5 it is the fifth row.
    await toggle.click() // close
    await expect(list).toHaveCount(0)
    await seekTo(page, 'Chapter 4: Landfall', 450)
    await toggle.click()
    await expect(list.locator('[aria-current="true"]')).toContainText('Chapter 4: Landfall')
    await expect(list.getByRole('button').nth(4)).toHaveAttribute('aria-current', 'true')
  })

  test('tapping a chapter in the list seeks to its start and closes the list', async ({ page }) => {
    const { toggle, list, chapterElapsed } = controls(page)
    await toggle.click()
    await list.getByRole('button').filter({ hasText: 'Chapter 3: The Storm' }).click()

    await expect(list).toHaveCount(0)
    await expect(toggle).toHaveAttribute('aria-expanded', 'false')
    await expect(toggle).toContainText('Chapter 3: The Storm')
    await expect(toggle).toContainText('4 of 8')
    await expectPosition(page, 300, CHAPTERED_DURATION) // 5:00 of 14:00
    await expect(chapterElapsed).toHaveText(clock(0)) // at the chapter's own start
  })

  test('the seek bar spans the chapter being played, not the whole book', async ({ page }) => {
    const { toggle, list, seekBar, chapterElapsed, chapterRemaining } = controls(page)

    // "Opening Credits" is 0-90, so that is the whole bar -- not 0-840.
    await expect(seekBar).toHaveAttribute('min', '0')
    await expect(seekBar).toHaveAttribute('max', '90')
    await expectPosition(page, 0, CHAPTERED_DURATION)

    await toggle.click()
    await list.getByRole('button').filter({ hasText: 'Chapter 3: The Storm' }).click()
    await expect(seekBar).toHaveAttribute('min', '300')
    await expect(seekBar).toHaveAttribute('max', '420')

    // The bar's own clocks are chapter-relative; the whole-book one still reads 5:30.
    await seekBar.fill('330')
    await expect(chapterElapsed).toHaveText(clock(30))
    await expect(chapterRemaining).toHaveText(`-${clock(90)}`)
    await expectPosition(page, 330, CHAPTERED_DURATION)
  })

  test('Next Chapter advances to the next chapter start; disabled in the last chapter', async ({ page }) => {
    const { toggle, next } = controls(page)
    await expect(next).toBeEnabled()

    await next.click()
    await expect(toggle).toContainText('Chapter 1: The Departure')
    await expect(toggle).toContainText('2 of 8')
    await expectPosition(page, 90, CHAPTERED_DURATION)

    await next.click()
    await expect(toggle).toContainText('Chapter 2: Open Water')
    await expectPosition(page, 200, CHAPTERED_DURATION)

    // Mid-chapter, Next still goes to the following chapter's start.
    await seekTo(page, 'Chapter 3: The Storm', 350)
    await next.click()
    await expect(toggle).toContainText('Chapter 4: Landfall')
    await expectPosition(page, 420, CHAPTERED_DURATION)

    // Last chapter: nothing to advance to.
    await seekTo(page, 'Epilogue', 760)
    await expect(toggle).toContainText('Epilogue')
    await expect(toggle).toContainText('8 of 8')
    await expect(next).toBeDisabled()
  })

  test('Previous Chapter restarts the chapter after 3 s, otherwise goes to the previous chapter', async ({ page }) => {
    const { toggle, previous } = controls(page)

    // 30 s into "Chapter 3: The Storm" (starts 300): restart it.
    await seekTo(page, 'Chapter 3: The Storm', 330)
    await expect(toggle).toContainText('Chapter 3: The Storm')
    await previous.click()
    await expect(toggle).toContainText('Chapter 3: The Storm')
    await expectPosition(page, 300, CHAPTERED_DURATION)

    // 1 s into it (within 3 s of the start): go to the previous chapter.
    await seekTo(page, 'Chapter 3: The Storm', 301)
    await expectPosition(page, 301, CHAPTERED_DURATION)
    await previous.click()
    await expect(toggle).toContainText('Chapter 2: Open Water')
    await expect(toggle).toContainText('3 of 8')
    await expectPosition(page, 200, CHAPTERED_DURATION)

    // Exactly at a chapter start also counts as within 3 s.
    await previous.click()
    await expect(toggle).toContainText('Chapter 1: The Departure')
    await expectPosition(page, 90, CHAPTERED_DURATION)

    // In the first chapter there is no earlier one: it restarts.
    await seekTo(page, 'Opening Credits', 40)
    await expect(toggle).toContainText('Opening Credits')
    await previous.click()
    await expect(toggle).toContainText('Opening Credits')
    await expectPosition(page, 0, CHAPTERED_DURATION)
  })
})

test.describe('multi-file book without chapters (abs_e2e_multifile)', () => {
  test.beforeEach(async ({ page }) => {
    await openPlayer(page, 'Three Part Harmony')
  })

  test('falls back to one chapter per file, labelled Track 1..3', async ({ page }) => {
    const { toggle, list } = controls(page)
    await expect(toggle).toContainText('Track 1')
    await expect(toggle).toContainText('1 of 3')

    await toggle.click()
    const rows = list.getByRole('button')
    await expect(rows).toHaveCount(3)
    for (const [index, start] of [0, 240, 420].entries()) {
      await expect(rows.nth(index)).toContainText(`Track ${index + 1}`)
      await expect(rows.nth(index)).toContainText(clock(start))
    }
    await expect(rows.nth(0)).toHaveAttribute('aria-current', 'true')
  })

  test('the whole book is one timeline: the duration is the sum of the three files', async ({ page }) => {
    const { toggle, list, seekBar, bookTime } = controls(page)
    // 240 + 180 + 330 = 750 s. The HTML audio adapter used to load only the first file, so this
    // read 4:00 and nothing past 240 s was reachable (see htmlAudioPlayer's trackTimeline).
    await expect(bookTime).toHaveText(`${clock(0)} / ${clock(MULTIFILE_DURATION)}`) // 12:30
    // The bar itself spans the track being played -- here the first file, 0-240.
    await expect(seekBar).toHaveAttribute('max', '240')

    // The last file still ends at the book's end, which is what proves the one timeline.
    await toggle.click()
    await list.getByRole('button').filter({ hasText: 'Track 3' }).click()
    await expect(seekBar).toHaveAttribute('min', '420')
    await expect(seekBar).toHaveAttribute('max', String(MULTIFILE_DURATION))
  })

  test('Next from the start goes to 240; Previous from just past the third file start goes back to 240', async ({ page }) => {
    const { toggle, previous, next } = controls(page)

    await next.click()
    await expect(toggle).toContainText('Track 2')
    await expect(toggle).toContainText('2 of 3')
    await expectPosition(page, 240, MULTIFILE_DURATION)

    await next.click()
    await expect(toggle).toContainText('Track 3')
    await expect(toggle).toContainText('3 of 3')
    await expectPosition(page, 420, MULTIFILE_DURATION)
    await expect(next).toBeDisabled()

    // Just past the third file's start (within the 3 s restart window), so Previous goes back a
    // whole track rather than restarting Track 3. Only reachable now that the player runs the
    // files as one timeline instead of stopping at the first file's 240 s.
    await seekTo(page, 'Track 3', 421)
    await expect(toggle).toContainText('Track 3')
    await expectPosition(page, 421, MULTIFILE_DURATION)

    await previous.click()
    await expect(toggle).toContainText('Track 2')
    await expect(toggle).toContainText('2 of 3')
    await expectPosition(page, 240, MULTIFILE_DURATION)
  })
})
