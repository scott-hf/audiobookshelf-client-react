import { beforeEach, describe, expect, it } from 'vitest'
import { applyStoredThemeEarly, applyTheme } from './applyTheme'

beforeEach(() => {
  window.localStorage.clear()
  document.documentElement.className = ''
})

describe('applyTheme', () => {
  it('keeps exactly one theme class on the root', () => {
    applyTheme('light')
    applyTheme('black')
    expect([...document.documentElement.classList]).toEqual(['theme-black'])
    expect(document.documentElement.style.colorScheme).toBe('dark')
    applyTheme('light')
    expect(document.documentElement.style.colorScheme).toBe('light')
  })

  it('applies the persisted theme synchronously at cold start', () => {
    window.localStorage.setItem('shelfdroid.settings', JSON.stringify({ theme: 'light' }))
    expect(applyStoredThemeEarly()).toBe('light')
    expect(document.documentElement).toHaveClass('theme-light')
  })

  it('falls back to dark on a missing or corrupt value', () => {
    window.localStorage.setItem('shelfdroid.settings', '{not json')
    expect(applyStoredThemeEarly()).toBe('dark')
    window.localStorage.setItem('shelfdroid.settings', JSON.stringify({ theme: 'neon' }))
    expect(applyStoredThemeEarly()).toBe('dark')
    expect(document.documentElement).toHaveClass('theme-dark')
  })
})
