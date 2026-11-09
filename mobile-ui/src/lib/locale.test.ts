import { describe, expect, it } from 'vitest'
import { detectLocale } from './locale'

describe('bank locale detection', () => {
  it('prefers a supported URL language over storage and the browser', () => {
    expect(detectLocale({
      urlLang: 'en-GB',
      stored: 'zh-CN',
      languages: ['zh-CN'],
    })).toBe('en-US')
  })

  it('keeps searching when an earlier candidate is unsupported', () => {
    expect(detectLocale({
      urlLang: 'fr-FR',
      stored: null,
      languages: ['fr-FR', 'en-GB'],
    })).toBe('en-US')
    expect(detectLocale({
      urlLang: null,
      stored: null,
      languages: ['zh-HK'],
    })).toBe('zh-CN')
  })

  it('falls back to Chinese when nothing is supported', () => {
    expect(detectLocale({ urlLang: 'fr-FR', stored: 'de-DE', languages: ['ja-JP'] })).toBe('zh-CN')
  })
})
