export type AppLocale = 'zh-CN' | 'en-US'

const STORAGE_KEY = 'bank.locale'

export function canonicalizeLocale(raw: string | null | undefined): AppLocale | null {
  if (!raw) return null
  const token = raw.trim().replace('_', '-').toLowerCase()
  if (token.startsWith('zh')) return 'zh-CN'
  if (token.startsWith('en')) return 'en-US'
  return null
}

export function detectLocale(input: {
  urlLang?: string | null
  stored?: string | null
  languages?: readonly string[]
}): AppLocale {
  const chain = [input.urlLang, input.stored, ...(input.languages ?? [])]
  for (const candidate of chain) {
    const mapped = canonicalizeLocale(candidate)
    if (mapped) return mapped
  }
  return 'zh-CN'
}

export function readStoredLocale(storage: Pick<Storage, 'getItem'> | null = safeStorage()): string | null {
  try {
    return storage?.getItem(STORAGE_KEY) ?? null
  } catch {
    return null
  }
}

export function writeStoredLocale(locale: AppLocale, storage: Pick<Storage, 'setItem'> | null = safeStorage()): boolean {
  try {
    storage?.setItem(STORAGE_KEY, locale)
    return true
  } catch {
    return false
  }
}

export function localeFromLocation(search = typeof window === 'undefined' ? '' : window.location.search): string | null {
  return new URLSearchParams(search).get('lang')
}

export function browserLanguages(): string[] {
  if (typeof navigator === 'undefined') return []
  const list = navigator.languages?.length ? navigator.languages : [navigator.language]
  return list.filter((item): item is string => Boolean(item))
}

let activeLocale: AppLocale = 'zh-CN'

export function setActiveLocale(locale: AppLocale): void {
  activeLocale = locale
}

export function getActiveLocale(): AppLocale {
  return activeLocale
}

export function applyDocumentLocale(locale: AppLocale): void {
  if (typeof document !== 'undefined') {
    document.documentElement.lang = locale
  }
}

function safeStorage(): Storage | null {
  try {
    return typeof localStorage === 'undefined' ? null : localStorage
  } catch {
    return null
  }
}

export const BANK_LOCALE_KEY = STORAGE_KEY
