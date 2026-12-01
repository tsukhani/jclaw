import type { Locator, Page } from '@playwright/test'
import { test, expect, gotoPage, blockApiWrites } from './helpers'

/**
 * UAT-25 — Chat visuals (JF-195).
 *
 * The conversation detail page renders a transcript answered inside the browser for a conversation id no
 * install has, so the spec reads no real transcript and, behind blockApiWrites, writes nothing. A live model
 * turn is left out on purpose: it costs tokens, depends on what the model writes, and would leave a real
 * conversation on the instance that this suite could not remove without deleting a transcript.
 *
 * What only a browser can show:
 * - the bounded-mount test: jsdom has no layout, so the unit tests can only prove that figures the
 *   IntersectionObserver reports get mounted;
 * - list markers (JF-240): jsdom never loads Tailwind's preflight, which removes them.
 * - structures (JCLAW-1321): the unit tests mock 3Dmol, so only a browser draws with the real one.
 */
const CONVERSATION_ID = 999_999_001

const fence = (spec: object) => '```visual\n' + JSON.stringify(spec) + '\n```'

const chart = (n: number) => ({
  kind: 'chart',
  title: `Sprint velocity ${n}`,
  caption: `Committed against delivered ${n}`,
  x: { label: 'Sprint' },
  y: { label: 'Points', unit: 'pts' },
  series: [
    { name: 'Committed', points: [[1, 34], [2, 38], [3, 41]] },
    { name: 'Delivered', points: [[1, 30], [2, 37], [3, 40]] },
  ],
})

const diagram = {
  kind: 'diagram',
  layout: 'flow',
  title: 'How a request becomes a reply',
  nodes: [{ id: 'in', label: 'Inbound message' }, { id: 'run', label: 'Agent run' }, { id: 'out', label: 'Outbound reply' }],
  edges: [{ from: 'in', to: 'run' }, { from: 'run', to: 'out' }],
  steps: [
    { title: 'Receive', body: 'The message is persisted first.', focus: ['in'] },
    { title: 'Run', body: 'The agent takes one turn.', focus: ['run'] },
  ],
}

const explore = {
  kind: 'explore',
  title: 'Compound interest',
  x: { label: 'Years' },
  y: { label: 'Balance', unit: 'RM' },
  params: [{ id: 'rate', label: 'Annual rate', unit: '%', min: 1, max: 10, step: 1, value: 5 }],
  frames: [
    { params: { rate: 1 }, points: [[0, 1000], [10, 1105], [20, 1220]] },
    { params: { rate: 10 }, points: [[0, 1000], [10, 2594], [20, 6727]] },
  ],
}

// Frame 2 carries a different x value from frame 1, which the validator refuses by name.
const malformed = {
  ...explore,
  title: 'Malformed',
  frames: [
    { params: { rate: 1 }, points: [[0, 1000], [1, 1010]] },
    { params: { rate: 10 }, points: [[0, 1000], [2, 1100]] },
  ],
}

/** One assistant message per entry, answered for the conversation and its messages. */
async function serveTranscript(page: Page, contents: string[]) {
  const conversation = {
    id: CONVERSATION_ID, agentId: 1, preview: 'visuals', channelType: 'web', agentName: 'main', peerId: null,
    messageCount: contents.length, createdAt: '2026-11-06T10:00:00Z', updatedAt: '2026-11-06T10:00:00Z', pinned: false,
  }
  const rows = contents.map((content, i) => ({
    id: i + 1, role: 'assistant', content, createdAt: '2026-11-06T10:00:00Z', toolCalls: null, toolResults: null,
  }))
  await page.route(url => url.pathname === `/api/conversations/${CONVERSATION_ID}`, route => route.fulfill({ json: conversation }))
  // The page pages by offset until a page comes back short, so everything past the first page is empty.
  await page.route(url => url.pathname === `/api/conversations/${CONVERSATION_ID}/messages`, (route) => {
    const offset = Number(new URL(route.request().url()).searchParams.get('offset') ?? 0)
    return route.fulfill({ json: offset === 0 ? rows : [] })
  })
  return await blockApiWrites(page)
}

const figures = (page: Page) => page.locator('figure.visual-view')

/** The figure drawn: scrolled near the viewport, which is when the directive mounts it. */
async function drawn(figure: Locator) {
  await figure.scrollIntoViewIfNeeded()
  await expect(figure.locator('.visual-host svg').first()).toBeVisible()
  return figure
}

const water = '```structure xyz Water\n3\nwater\nO 0 0 0.117\nH 0 0.757 -0.47\nH 0 -0.757 -0.47\n```'

/** Pixels of the structure's canvas that differ from its background corner; 0 while there is no canvas. */
const structurePixels = (viewer: Locator) => viewer.evaluate((el) => {
  const canvas = el.querySelector('canvas')
  if (!canvas?.width || !canvas.height) return 0
  const copy = document.createElement('canvas')
  copy.width = canvas.width
  copy.height = canvas.height
  const context = copy.getContext('2d')!
  context.drawImage(canvas, 0, 0)
  const { data } = context.getImageData(0, 0, copy.width, copy.height)
  let drawn = 0
  for (let i = 0; i < data.length; i += 4) {
    if (Math.abs(data[i]! - data[0]!) + Math.abs(data[i + 1]! - data[1]!) + Math.abs(data[i + 2]! - data[2]!) > 24) drawn++
  }
  return drawn
})

const mountedCount = (page: Page) =>
  page.evaluate(() => [...document.querySelectorAll('.visual-host')].filter(h => h.childElementCount > 0).length)

test.describe('UAT-25 chat visuals', () => {
  test('a chart, a diagram and an explorer draw inline with their JSON hidden and the caption below', async ({ page }) => {
    const blocked = await serveTranscript(page, [fence(chart(1)), fence(diagram), fence(explore)])
    await gotoPage(page, `/conversations/${CONVERSATION_ID}`)

    await expect(figures(page)).toHaveCount(3)
    for (let i = 0; i < 3; i++) {
      const figure = await drawn(figures(page).nth(i))
      await expect(figure.locator(':scope > .code-block')).toBeHidden()
      await expect(figure.locator('svg').first()).toHaveAttribute('role', 'img')
    }
    await expect(figures(page).first().locator('figcaption')).toHaveText('Committed against delivered 1')
    expect(blocked(), 'the staged page wrote to the instance').toEqual([])
  })

  test('moving an explorer slider redraws the curve without a request', async ({ page }) => {
    await serveTranscript(page, [fence(explore)])
    await gotoPage(page, `/conversations/${CONVERSATION_ID}`)
    const figure = await drawn(figures(page).first())

    const curve = () => figure.locator('.visual-host svg path').evaluateAll(paths => paths.map(p => p.getAttribute('d')).join('|'))
    const before = await curve()
    const requests: string[] = []
    page.on('request', req => requests.push(new URL(req.url()).pathname))

    const slider = figure.getByRole('slider', { name: 'Annual rate' })
    await slider.fill('10')
    await expect(figure).toContainText('10 %')
    await expect.poll(curve).not.toBe(before)
    expect(requests.filter(p => p.startsWith('/api/')), 'a slider move asked the server for something').toEqual([])
  })

  test('stepping a diagram shows the step\'s text', async ({ page }) => {
    await serveTranscript(page, [fence(diagram)])
    await gotoPage(page, `/conversations/${CONVERSATION_ID}`)
    const figure = await drawn(figures(page).first())

    // Nothing is selected until the first Next, and the first step has no step before it.
    await expect(figure.getByRole('button', { name: 'Previous' })).toBeDisabled()
    await figure.getByRole('button', { name: 'Next' }).click()
    await expect(figure).toContainText('The message is persisted first.')
    await expect(figure.getByRole('button', { name: 'Previous' })).toBeDisabled()
    await figure.getByRole('button', { name: 'Next' }).click()
    await expect(figure).toContainText('The agent takes one turn.')
    await expect(figure.getByRole('button', { name: 'Previous' })).toBeEnabled()
  })

  test('a malformed spec keeps its JSON and names what is wrong', async ({ page }) => {
    await serveTranscript(page, [`A refused one:\n\n${fence(malformed)}\n\nStill renders.`])
    await gotoPage(page, `/conversations/${CONVERSATION_ID}`)

    await expect(page.locator('p.visual-error')).toHaveText('Frame 2 does not carry the same x values as frame 1.')
    await expect(page.locator('.code-block', { hasText: '"title":"Malformed"' })).toBeVisible()
    await expect(page.getByText('Still renders.')).toBeVisible()
    await expect(page.locator('.visual-host')).toHaveCount(0)
  })

  test('reduced motion turns playback off and leaves manual stepping', async ({ page }) => {
    await page.emulateMedia({ reducedMotion: 'reduce' })
    await serveTranscript(page, [fence(diagram)])
    await gotoPage(page, `/conversations/${CONVERSATION_ID}`)
    const figure = await drawn(figures(page).first())

    await expect(figure.getByRole('button', { name: 'Play' })).toBeDisabled()
    await figure.getByRole('button', { name: 'Next' }).click()
    await expect(figure).toContainText('The message is persisted first.')
  })

  test('twenty figures never have more than four drawn at once', async ({ page }) => {
    const twenty = Array.from({ length: 20 }, (_, i) => fence(chart(i + 1)))
    await serveTranscript(page, twenty)
    await gotoPage(page, `/conversations/${CONVERSATION_ID}`)
    await expect(figures(page)).toHaveCount(20)

    let most = 0
    for (let i = 0; i < 20; i++) {
      await drawn(figures(page).nth(i))
      most = Math.max(most, await mountedCount(page))
    }
    // A harness that counted nothing would pass the bound below, so the floor comes first.
    expect(most, 'no figure was ever counted as drawn').toBeGreaterThan(0)
    expect(most, 'figures drawn at once while scrolling twenty').toBeLessThanOrEqual(4)
  })

  test('turning visual.enabled off leaves the spec as plain JSON', async ({ page }) => {
    await serveTranscript(page, [fence(chart(1))])
    // Read-through: the real config with the one entry replaced, never written back.
    await page.route(url => url.pathname === '/api/config', async (route) => {
      const response = await route.fetch()
      const body = await response.json() as { entries?: Array<{ key: string, value: string }> }
      const others = (body.entries ?? []).filter(e => e.key !== 'visual.enabled')
      return route.fulfill({ response, json: { ...body, entries: [...others, { key: 'visual.enabled', value: 'false' }] } })
    })
    await gotoPage(page, `/conversations/${CONVERSATION_ID}`)

    await expect(page.locator('.code-block', { hasText: '"kind":"chart"' })).toBeVisible()
    await expect(page.locator('figure.visual-view')).toHaveCount(0)
    await expect(page.locator('.visual-host')).toHaveCount(0)
  })

  // Tailwind's preflight sets list-style: none on every list, which jsdom never loads, so only a browser shows it.
  test('a reply\'s lists show their numbers and bullets, while a task list and a visual\'s legend and steps show none', async ({ page }) => {
    const lists = [
      '1. alpha',
      '2. second',
      '   1. beta',
      '',
      '- gamma',
      '  - delta',
      '    - epsilon',
      '',
      'Steps:',
      '',
      '1. zeta',
      '   - eta',
      '     - theta',
      '',
      'Tasks:',
      '',
      '- [ ] open task',
      '- [x] done task',
      '',
      'Loose tasks:',
      '',
      '- [ ] loose one',
      '',
      '- [ ] loose two',
      '',
      'Count:',
      '',
      ...Array.from({ length: 12 }, (_, i) => `${i + 1}. n${i + 1}`),
    ].join('\n')
    const blocked = await serveTranscript(page, [lists, fence(chart(1)), fence(diagram)])
    await gotoPage(page, `/conversations/${CONVERSATION_ID}`)
    const item = (start: RegExp) => page.locator('.prose-chat li').filter({ hasText: start })
    const marker = (li: Locator) => li.evaluate(el => getComputedStyle(el).listStyleType)

    expect(await marker(item(/^alpha/))).toBe('decimal')
    expect(await marker(item(/^beta/))).toBe('decimal')
    expect(await marker(item(/^gamma/))).toBe('disc')
    expect(await marker(item(/^delta/))).toBe('circle')
    expect(await marker(item(/^epsilon/))).toBe('square')
    // A bulleted list inside a numbered one steps down as a browser's own styles do.
    expect(await marker(item(/^eta/))).toBe('circle')
    expect(await marker(item(/^theta/))).toBe('square')
    const tasks = page.locator('.prose-chat li', { has: page.locator('input[type="checkbox"]') })
    await expect(tasks).toHaveCount(4)
    expect(await tasks.evaluateAll(els => els.map(el => getComputedStyle(el).listStyleType)))
      .toEqual(['none', 'none', 'none', 'none'])
    // The list's own gutter holds a two-digit marker: Chat's reply box has no padding and clips what sticks out.
    const gutter = await item(/^n10$/).evaluate((li) => {
      const context = document.createElement('canvas').getContext('2d')!
      context.font = getComputedStyle(li).font
      return { room: li.getBoundingClientRect().left - li.parentElement!.getBoundingClientRect().left,
        marker: context.measureText('10. ').width }
    })
    expect(gutter.room, `the "10. " marker needs ${gutter.marker}px`).toBeGreaterThanOrEqual(gutter.marker)

    await drawn(figures(page).nth(0))
    await drawn(figures(page).nth(1))
    expect(await page.locator('.visual-legend li').evaluateAll(els => els.map(el => getComputedStyle(el).listStyleType)))
      .toEqual(['none', 'none'])
    expect(await page.locator('.visual-step-list li').evaluateAll(els => els.map(el => getComputedStyle(el).listStyleType)))
      .toEqual(['none', 'none'])
    expect(blocked(), 'the staged page wrote to the instance').toEqual([])
  })

  test('a structure draws again after leaving the page and coming back', async ({ page }) => {
    const blocked = await serveTranscript(page, [water])
    await gotoPage(page, `/conversations/${CONVERSATION_ID}`)
    const viewer = page.locator('.structure-viewer')
    await viewer.scrollIntoViewIfNeeded()
    await expect(viewer.getByRole('toolbar', { name: '3D view controls' })).toBeVisible()
    const first = await structurePixels(viewer)
    expect(first, 'the structure drew something').toBeGreaterThan(0)

    // A full load would start a fresh viewer pool, and the pooled viewer is the one a leave can kill.
    await page.evaluate(() => Object.assign(window, { sameDocument: true }))
    await page.getByRole('link', { name: 'Memories', exact: true }).click()
    await page.waitForURL('**/memories')
    await expect(viewer).toHaveCount(0)
    await page.goBack()
    await page.waitForURL(`**/conversations/${CONVERSATION_ID}`)

    await expect(viewer.getByRole('toolbar', { name: '3D view controls' }), 'the structure is drawn again').toBeVisible()
    await expect.poll(() => structurePixels(viewer)).toBe(first)
    expect(await page.evaluate(() => 'sameDocument' in window), 'the document was not reloaded').toBe(true)
    expect(blocked(), 'the staged page wrote to the instance').toEqual([])
  })
})
