import type { ThemeOption } from '../settings/settingsTypes'

/** Class names defined in `theme/themes.css`; exactly one is kept on the document root. */
export const THEME_CLASSES: Record<ThemeOption, string> = {
  dark: 'theme-dark',
  light: 'theme-light',
  black: 'theme-black'
}

/** Same key `localSettingsStorage` (settings/settingsTypes.ts) persists under. */
const SETTINGS_STORAGE_KEY = 'shelfdroid.settings'

export function isThemeOption(value: unknown): value is ThemeOption {
  return value === 'dark' || value === 'light' || value === 'black'
}

/** Sets the `theme-*` class for `theme` on `<html>` (removing the other theme classes) and the
 * matching `color-scheme` so native form controls/scrollbars follow the theme. */
export function applyTheme(theme: ThemeOption, root: HTMLElement = document.documentElement): void {
  for (const className of Object.values(THEME_CLASSES)) root.classList.remove(className)
  root.classList.add(THEME_CLASSES[theme])
  root.style.colorScheme = theme === 'light' ? 'light' : 'dark'
}

/**
 * Cold-start theme: synchronously reads the persisted theme from `localStorage` and applies it.
 * Called at module-import time (before React's first render, hence before first paint) so a
 * persisted light/black theme never flashes the default dark one. Falls back to dark on any
 * missing/corrupt value or storage failure.
 */
export function applyStoredThemeEarly(): ThemeOption {
  let theme: ThemeOption = 'dark'
  try {
    const raw = window.localStorage.getItem(SETTINGS_STORAGE_KEY)
    const parsed = raw ? (JSON.parse(raw) as { theme?: unknown }) : null
    if (parsed && isThemeOption(parsed.theme)) theme = parsed.theme
  } catch {
    // Unreadable storage -> default theme.
  }
  if (typeof document !== 'undefined') applyTheme(theme)
  return theme
}
