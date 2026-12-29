import { describe, expect, it } from 'vitest'
import { sections } from '~/components/guide/sections'

// The guide had grown to nine hours of reading (JF-1670). jclaw_docs shows an agent this many characters of a section.
const SECTION_CHARS = 1800
const SECTION_WORDS = 300
// About 10 minutes at 200 words a minute.
const PAGE_WORDS = 2000

const words = (text: string) => text.match(/[A-Z0-9][\w'’/-]*/gi)?.length ?? 0

/** A page cut at each heading, as UserGuideTool cuts it. */
function parts(page: string): { heading: string, body: string }[] {
  return page.split(/^(?=#{1,6}\s)/m).map((part) => {
    const [heading = '', ...rest] = part.split('\n')
    return { heading, body: rest.join('\n').trim() }
  })
}

describe('the length of the User Guide', () => {
  it('keeps every section short enough to scan, and to reach an agent whole', () => {
    const long = sections.flatMap(s => parts(s.content)
      .filter(p => words(p.body) > SECTION_WORDS || p.body.length > SECTION_CHARS)
      .map(p => `${s.id}.md "${p.heading}": ${words(p.body)} words, ${p.body.length} characters`))
    expect(long).toEqual([])
  })

  it('keeps every page to about 10 minutes of reading', () => {
    const long = sections
      .filter(s => words(s.content) > PAGE_WORDS)
      .map(s => `${s.id}.md: ${words(s.content)} words`)
    expect(long).toEqual([])
  })
})
