import { describe, expect, test } from 'vitest'
import { generateSessionId } from './useSession'

describe('generateSessionId', () => {
  test('creates a new non-default id each call', () => {
    const a = generateSessionId()
    const b = generateSessionId()
    expect(a).toMatch(/^s[0-9a-z]+$/i)
    expect(a).not.toBe('100888')
    expect(a).not.toBe(b)
  })
})
