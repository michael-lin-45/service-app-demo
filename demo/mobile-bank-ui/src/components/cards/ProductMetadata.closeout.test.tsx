import { afterEach, expect, test } from 'vitest'
import { renderToStaticMarkup } from 'react-dom/server'
import { setActiveLocale } from '../../lib/locale'
import { splitContentAndCards } from '../../lib/richParse'
import { RichCardRenderer } from './RichCardRenderer'

afterEach(() => setActiveLocale('zh-CN'))

test('Code-derived system visual tags render in English without rewriting card data', () => {
  setActiveLocale('en-US')
  const cards = splitContentAndCards('- Renamed Cash Product: Code 001051, Annualized Return 3.0%, Low risk, Flexible subscription and redemption').cards
  const original = JSON.stringify(cards)
  const html = renderToStaticMarkup(<RichCardRenderer cards={cards} />)
  expect(html).toContain('001051')
  expect(html).toContain('Money market instruments')
  expect(html).not.toMatch(/[\u3400-\u9fff]/)
  expect(JSON.stringify(cards)).toBe(original)
})
