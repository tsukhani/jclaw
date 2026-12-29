import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { beforeAll, describe, expect, it, vi } from 'vitest'
import { MOVED_ANCHORS, resolveGuideAnchor } from '~/components/guide/moved-anchors'
import { sections } from '~/components/guide/sections'
import Guide from '~/pages/guide.vue'
// Every heading link the guide had before its pages were split (JF-1670): what an operator may have bookmarked.
import bookmarked from './fixtures/guide-bookmarked-anchors.json'

registerEndpoint('/api/config', () => ({ entries: [] }))

const GUIDE_LINK = /\/guide#([\w-]+)/g

function vueSources(): { file: string, text: string }[] {
  return ['components', 'pages', 'layouts'].flatMap(dir =>
    readdirSync(join(process.cwd(), dir), { recursive: true, encoding: 'utf8' })
      .filter(file => file.endsWith('.vue') && !file.endsWith('guide.vue'))
      .map(file => ({ file: `${dir}/${file}`, text: readFileSync(join(process.cwd(), dir, file), 'utf8') })))
}

describe('links into the User Guide', () => {
  let ids: Set<string>

  beforeAll(async () => {
    const guide = await mountSuspended(Guide)
    await flushPromises()
    ids = new Set(guide.findAll('[id]').map(el => el.attributes('id')!))
    guide.unmount()
  })

  const missing = (links: { from: string, to: string }[]) =>
    links.filter(l => !ids.has(l.to)).map(l => `${l.from} → #${l.to}`)

  it('lead to a heading that exists, from every page of the guide', () => {
    const links = sections.flatMap(s =>
      [...s.content.matchAll(GUIDE_LINK)].map(m => ({ from: `${s.id}.md`, to: m[1]! })))
    expect(links.length).toBeGreaterThan(50)
    expect(missing(links)).toEqual([])
  })

  it('lead to a heading that exists, from the app itself', () => {
    const links = vueSources().flatMap(({ file, text }) =>
      [...text.matchAll(GUIDE_LINK)].map(m => ({ from: file, to: m[1]! })))
    expect(links.map(l => l.from)).toContain('components/settings/SettingsDecisionProvidersPanel.vue')
    expect(missing(links)).toEqual([])
  })

  it('still lead somewhere when they were bookmarked before the pages were split', () => {
    expect(missing(bookmarked.map(from => ({ from, to: resolveGuideAnchor(from) })))).toEqual([])
  })

  it('are redirected only where the old heading is gone', () => {
    expect(Object.keys(MOVED_ANCHORS).filter(old => ids.has(old))).toEqual([])
  })

  it('scroll to the new place of a heading that moved, and highlight its page', async () => {
    const scrolled: string[] = []
    const scrollIntoView = vi.fn(function (this: Element) {
      scrolled.push(this.id)
    })
    const original = Element.prototype.scrollIntoView
    Element.prototype.scrollIntoView = scrollIntoView
    try {
      const guide = await mountSuspended(Guide, { route: '/guide#settings-tool-approvals', attachTo: document.body })
      await flushPromises()
      expect(scrolled).toEqual(['settings-security-tool-approvals'])
      expect(guide.findAll('[aria-current="true"]').map(el => el.attributes('data-testid')))
        .toEqual(['guide-toc-item-settings-security'])
      guide.unmount()
    }
    finally {
      Element.prototype.scrollIntoView = original
    }
  })
})
