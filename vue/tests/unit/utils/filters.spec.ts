import { describe, expect, it } from 'vitest'
import { startCase } from '@/utils/filters'

describe('filters - startCase', () => {
  it('formats persisted backend Block.status values', () => {
    expect(startCase('pending')).toBe('Pending')
    expect(startCase('missed')).toBe('Missed')
    expect(startCase('completed')).toBe('Completed')
    expect(startCase('forged')).toBe('Forged')
    expect(startCase('orphaned')).toBe('Orphaned')
  })

  it('splits camelCase, PascalCase, acronyms, and digits while uppercasing only each word first character', () => {
    expect(startCase('fooBar')).toBe('Foo Bar')
    expect(startCase('fooBarBaz')).toBe('Foo Bar Baz')
    expect(startCase('HTTPRequest')).toBe('HTTP Request')
    expect(startCase('XMLHttpRequest')).toBe('XML Http Request')
    expect(startCase('SHA256Hash')).toBe('SHA 256 Hash')
    expect(startCase('get2HTTP2Responses')).toBe('Get 2 HTTP 2 Responses')
    expect(startCase('v2RayNode')).toBe('V 2 Ray Node')
  })

  it('splits snake_case and hyphenated strings while preserving uppercase acronyms', () => {
    expect(startCase('foo_bar')).toBe('Foo Bar')
    expect(startCase('__FOO_BAR__')).toBe('FOO BAR')
    expect(startCase('foo-bar')).toBe('Foo Bar')
    expect(startCase('--foo-bar--')).toBe('Foo Bar')
    expect(startCase('block_production-status')).toBe('Block Production Status')
  })

  it('strips straight and curly apostrophes and handles empty or whitespace strings', () => {
    expect(startCase("it's a test")).toBe('Its A Test')
    expect(startCase('don\u2019tStop')).toBe('Dont Stop')
    expect(startCase('déjà vu')).toBe('Deja Vu')
    expect(startCase('')).toBe('')
    expect(startCase('   ')).toBe('')
  })
})
