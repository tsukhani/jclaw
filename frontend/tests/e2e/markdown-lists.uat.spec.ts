import type { Locator, Page } from '@playwright/test'
import { test, expect, gotoPage, blockApiWrites } from './helpers'

/**
 * UAT-26 — Markdown lists outside Chat (JF-243).
 *
 * The agent editor's preview, the skills page and the guide render one staged Markdown file, and Chromium reads
 * each item's marker and a "10." marker's room, as visuals.uat.spec.ts reads Chat's: jsdom never loads Tailwind's
 * preflight, which removes the markers, and has no layout to measure. Only the staged file's reads are answered in
 * the browser, and blockApiWrites keeps every page from writing.
 */
const MARKDOWN = [
  'Nested bullets:',
  '',
  '- disc level',
  '  - circle level',
  '    - square level',
  '',
  'Bullets inside a numbered list:',
  '',
  '1. numbered level',
  '   - circle under number',
  '     - square under number',
  '',
  'Tight tasks:',
  '',
  '- [ ] tight open',
  '- [x] tight done',
  '',
  'Loose tasks:',
  '',
  '- [ ] loose open',
  '',
  '- [x] loose done',
  '',
  'Count:',
  '',
  ...Array.from({ length: 12 }, (_, i) => `${i + 1}. item ${i + 1}`),
].join('\n')

const EXPECTED = {
  'disc level': 'disc',
  'circle level': 'circle',
  'square level': 'square',
  'numbered level': 'decimal',
  'circle under number': 'circle',
  'square under number': 'square',
  'tight open': 'none',
  'tight done': 'none',
  'loose open': 'none',
  'loose done': 'none',
  ...Object.fromEntries(Array.from({ length: 12 }, (_, i) => [`item ${i + 1}`, 'decimal'])),
}

/** The surface holding the staged file, once it has rendered. */
async function staged(page: Page, selector: string): Promise<Locator> {
  const root = page.locator(selector).filter({ hasText: 'square level' })
  await expect(root).toBeVisible()
  return root
}

async function expectListsLikeChat(root: Locator) {
  // Keyed by an item's own text, without the lists nested in it.
  const markers = await root.evaluate(el => Object.fromEntries([...el.querySelectorAll('li')].map(li => [
    [...li.childNodes].filter(n => n.nodeType === Node.TEXT_NODE || n.nodeName === 'P').map(n => n.textContent).join('').trim(),
    getComputedStyle(li).listStyleType,
  ])))
  expect(markers).toEqual(EXPECTED)

  const gutter = await root.locator('li').filter({ hasText: /^item 10$/ }).evaluate((li) => {
    const context = document.createElement('canvas').getContext('2d')!
    context.font = getComputedStyle(li).font
    return { room: li.getBoundingClientRect().left - li.parentElement!.getBoundingClientRect().left,
      marker: context.measureText('10. ').width }
  })
  expect(gutter.room, `the "10. " marker needs ${gutter.marker}px`).toBeGreaterThanOrEqual(gutter.marker)
}

test.describe('UAT-26 Markdown lists outside Chat', () => {
  test('the agent editor\'s preview steps its bullets, hides a task item\'s and fits "10."', async ({ page }) => {
    await page.route(url => /^\/api\/agents\/\d+\/workspace\/AGENT\.md$/.test(url.pathname), route => route.fulfill({ json: { content: MARKDOWN } }))
    // The real file's findings would mark offsets in the staged one.
    await page.route(url => /^\/api\/agents\/\d+\/workspace-scan$/.test(url.pathname), route => route.fulfill({ json: { files: [] } }))
    const blocked = await blockApiWrites(page)
    await gotoPage(page, '/agents/main')

    await expectListsLikeChat(await staged(page, '.md-preview'))
    expect(blocked(), 'the staged page wrote to the instance').toEqual([])
  })

  test('the skills page steps its bullets, hides a task item\'s and fits "10."', async ({ page }) => {
    const skill = { name: 'e2e-uat-lists', folderName: 'e2e-uat-lists', description: 'Staged lists', version: '1.0.0' }
    await page.route(url => url.pathname === '/api/skills', route => route.fulfill({ json: [skill] }))
    await page.route(url => url.pathname === `/api/skills/${skill.folderName}/files`,
      route => route.fulfill({ json: { files: [{ path: 'SKILL.md', isText: true }], tools: [], commands: [], author: '' } }))
    await page.route(url => url.pathname === `/api/skills/${skill.folderName}/files/SKILL.md`, route => route.fulfill({ json: { content: MARKDOWN } }))
    const blocked = await blockApiWrites(page)
    await gotoPage(page, `/skills/${skill.folderName}`)

    await expectListsLikeChat(await staged(page, '.prose-skill'))
    expect(blocked(), 'the staged page wrote to the instance').toEqual([])
  })

  test('the guide steps its bullets, hides a task item\'s and fits "10."', async ({ page }) => {
    let staging = false
    const guidePage = `# Getting started\n\n${MARKDOWN}\n`
    // The dev server serves each `?raw` import as a module of its own; a production bundle has the guide compiled in.
    await page.route(url => url.pathname.endsWith('/user-guide/getting-started.md') && url.search.includes('raw'), (route) => {
      staging = true
      return route.fulfill({ contentType: 'text/javascript', body: `export default ${JSON.stringify(guidePage)}` })
    })
    const blocked = await blockApiWrites(page)
    await gotoPage(page, '/guide')
    await expect(page.locator('.guide-section').first()).toBeVisible()
    test.skip(!staging, 'the production bundle compiles the guide\'s Markdown in, so only the dev server can stage it')

    await expectListsLikeChat(await staged(page, '.guide-section'))
    expect(blocked(), 'the staged page wrote to the instance').toEqual([])
  })
})
