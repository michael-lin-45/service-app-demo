import { createContext, useContext, useEffect, useMemo, useState, type ReactNode } from 'react'
import {
  applyDocumentLocale,
  browserLanguages,
  detectLocale,
  getActiveLocale,
  localeFromLocation,
  readStoredLocale,
  setActiveLocale,
  writeStoredLocale,
  type AppLocale,
} from '../lib/locale'
import { messages, type MessageKey } from '../locales'

interface I18nContextValue {
  locale: AppLocale
  setLocale: (locale: AppLocale) => void
  t: (key: MessageKey, vars?: Record<string, string | number>) => string
}

const I18nContext = createContext<I18nContextValue | null>(null)

function initialLocale(): AppLocale {
  return detectLocale({
    urlLang: localeFromLocation(),
    stored: readStoredLocale(),
    languages: browserLanguages(),
  })
}

export function I18nProvider({ children }: { children: ReactNode }) {
  const [locale, setLocaleState] = useState<AppLocale>(initialLocale)

  useEffect(() => {
    const detected = initialLocale()
    setLocaleState(detected)
    setActiveLocale(detected)
    applyDocumentLocale(detected)
    writeStoredLocale(detected)
  }, [])

  const setLocale = (next: AppLocale) => {
    setLocaleState(next)
    setActiveLocale(next)
    applyDocumentLocale(next)
    writeStoredLocale(next)
    if (typeof window !== 'undefined') {
      const url = new URL(window.location.href)
      if (url.searchParams.has('lang')) {
        url.searchParams.set('lang', next)
        window.history.replaceState(window.history.state, '', url)
      }
    }
  }

  const value = useMemo<I18nContextValue>(() => ({
    locale,
    setLocale,
    t: (key, vars) => interpolate(messages[locale][key] ?? messages['zh-CN'][key] ?? key, vars),
  }), [locale])

  return <I18nContext.Provider value={value}>{children}</I18nContext.Provider>
}

export function useI18n(): I18nContextValue {
  const ctx = useContext(I18nContext)
  if (!ctx) {
    return {
      locale: getActiveLocale(),
      setLocale: () => undefined,
      t: (key, vars) => interpolate(messages[getActiveLocale()][key] ?? key, vars),
    }
  }
  return ctx
}

function interpolate(template: string, vars?: Record<string, string | number>): string {
  if (!vars) return template
  return template.replace(/\{(\w+)\}/g, (_, name: string) => String(vars[name] ?? ''))
}
