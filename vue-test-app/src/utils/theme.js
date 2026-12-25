export const SMARTDOC_THEME_KEY = 'smartdoc_ui_theme'
export const SMARTDOC_THEME_MIGRATION_KEY = 'smartdoc_ui_theme_migrated_cyan_blue'

const THEMES = new Set(['cyan-blue', 'sage', 'lavender'])

export function setSmartDocTheme(theme) {
  const nextTheme = THEMES.has(theme) ? theme : 'cyan-blue'
  document.documentElement.dataset.smartdocTheme = nextTheme
  localStorage.setItem(SMARTDOC_THEME_KEY, nextTheme)
  return nextTheme
}

export function initializeSmartDocTheme() {
  const savedTheme = localStorage.getItem(SMARTDOC_THEME_KEY)
  const migrated = localStorage.getItem(SMARTDOC_THEME_MIGRATION_KEY) === '1'
  let targetTheme = THEMES.has(savedTheme) ? savedTheme : 'cyan-blue'

  if (!migrated && (!savedTheme || savedTheme === 'sage')) {
    targetTheme = 'cyan-blue'
    localStorage.setItem(SMARTDOC_THEME_MIGRATION_KEY, '1')
  } else if (!migrated) {
    localStorage.setItem(SMARTDOC_THEME_MIGRATION_KEY, '1')
  }

  const activeTheme = setSmartDocTheme(targetTheme)

  // Expose a browser-console switch so the saved color scheme can be rolled back quickly.
  window.SmartDocTheme = {
    current: () => document.documentElement.dataset.smartdocTheme,
    useCyanBlue: () => setSmartDocTheme('cyan-blue'),
    useSage: () => setSmartDocTheme('sage'),
    useLavender: () => setSmartDocTheme('lavender')
  }

  return activeTheme
}
