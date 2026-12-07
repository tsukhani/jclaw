import type { Locator, Page } from '@playwright/test'
import { test, expect } from './helpers'

/**
 * UAT-27 — Chat's side-panel frame (JF-676): the outline slot on the left, the Activity rail on the right, and their
 * overlays, laid out by Chromium at 1440, 1024 and 390, the widths M1's shell.md specifies them at.
 *
 * What only a browser can show: jsdom lays nothing out, so the unit tests (test/chat-shell.test.ts) feed the frame
 * the sizes a browser measures and cannot see what covers what. Here the hit tests read the element on top at each
 * point of the message box, the docked question and the composer's "/" list, and the geometry checks read each
 * slot's box against the conversation column.
 *
 * Every /api request is answered in the page, so the spec reads nothing from the instance it runs against and writes
 * nothing to it: one conversation with an MCP server's question, which docks above the composer as a card. No panel has landed
 * yet (JF-228, JF-232, JF-207 and JF-213 fill the slots), so the spec reports content for them through the frame's
 * own API, the calls those panels will make, and its init script puts placeholder rows into each slot body.
 *
 * Reduced motion makes the slide-in instant, so a box is read where it ends; the one check that needs the slide turns
 * motion back on. Every check runs in light and in dark, the schemes M1's shots were taken in.
 */
const CONVERSATION_ID = 999_676_001
/** No question, so nothing docks above the composer: the 390×400 host alone is all the room an overlay has. */
const PLAIN_ID = 999_676_002
/** A transcript that scrolls at 1024×768, for where a slot docking mid-session leaves the reader. */
const LONG_ID = 999_676_003
const NOW = '2026-12-05T07:40:00Z'

const agent = (id: number, name: string, isMain: boolean, modelId: string) => ({
  id, name, modelProvider: 'openrouter', modelId, enabled: true, isMain, providerConfigured: true, thinkingMode: null,
  compressionEnabled: false, acpAllowed: false, serviceAgent: false, createdAt: NOW, updatedAt: NOW,
})

// ApiConversationsController's row: the server leaves out `checklist` and `parentConversationId` when null.
const conversation = (id: number) => ({
  id, agentId: 1, agentName: 'main', channelType: 'web', peerId: null, createdAt: NOW, updatedAt: NOW,
  messageCount: 8, preview: 'Summarize last night’s webhook failures', starred: false, pinned: false,
  modelProviderOverride: null, modelIdOverride: null, thinkingModeOverride: null,
  compactionCount: 0, messageRowCount: 8, userPromptCount: 4,
})
const conversations: Record<number, ReturnType<typeof conversation>> = {
  [CONVERSATION_ID]: conversation(CONVERSATION_ID),
  [PLAIN_ID]: conversation(PLAIN_ID),
  [LONG_ID]: conversation(LONG_ID),
}

// ApiMcpServersController.elicitations: the one question waiting in CONVERSATION_ID, far from expiring.
const QUESTION = {
  id: 'el-uat27', conversationId: CONVERSATION_ID, server: 'grafana',
  message: 'Which Loki data source holds the nginx access logs?',
  requestedSchema: {
    type: 'object',
    properties: {
      datasource: {
        type: 'string', title: 'Data source',
        oneOf: [{ const: 'loki-edge', title: 'loki-edge (nginx)' }, { const: 'loki-prod', title: 'loki-prod (application logs)' }],
      },
    },
    required: ['datasource'],
  },
  expiresAt: '2099-01-01T00:00:00Z',
}

const messages = Array.from({ length: 8 }, (_, i) => ({
  id: i + 1,
  role: i % 2 ? 'assistant' : 'user',
  content: i % 2
    ? `Answer ${i}: the webhook answered 200 again once the token was rotated, and the guests who waited overnight `
    + 'got their replies within a minute of the fix.'
    : `Question ${i + 1} about the overnight webhook outage`,
  createdAt: NOW, toolCalls: null, toolResults: null,
}))
// Each reply runs to several lines, so a column a docking slot narrows rewraps it and the transcript grows.
const longMessages = Array.from({ length: 30 }, (_, i) => ({
  ...messages[i % 2]!,
  id: 101 + i,
  content: i % 2
    ? `Answer ${i}: ${'the webhook answered 200 again once the token was rotated, and the guests who waited overnight got their replies within a minute of the fix. '.repeat(3)}`
    : `Question ${i + 1}: what happened to the webhook between two and four in the morning, and who noticed it first?`,
}))
const transcripts: Record<number, typeof messages> = { [CONVERSATION_ID]: messages, [PLAIN_ID]: messages, [LONG_ID]: longMessages }

const MODELS = JSON.stringify([{ id: 'anthropic/claude-sonnet-5', name: 'Claude Sonnet 5', contextWindow: 200000 }])

const SLASH_COMMANDS = ['new', 'reset', 'compact', 'help', 'model', 'think', 'usage', 'stop', 'queue', 'subagent', 'prompt']
  .map(name => ({ literal: `/${name}`, name, description: `The ${name} command` }))

const ANSWERS: Record<string, unknown> = {
  '/api/auth/status': { passwordSet: true },
  // useAuth signs the page in on any 200 from here.
  '/api/config': { entries: [
    { key: 'provider.openrouter.apiKey', value: '****', updatedAt: NOW },
    { key: 'provider.openrouter.baseUrl', value: 'https://openrouter.ai/api/v1', updatedAt: NOW },
    { key: 'provider.openrouter.models', value: MODELS, updatedAt: NOW },
  ] },
  // Unanswered, the "server isn't responding" banner moves every row of the page.
  '/api/status': { status: 'ok', application: 'JClaw', mode: 'dev', productName: 'JClaw', applicationVersion: '1.0.0' },
  '/api/agents': [agent(1, 'main', true, 'anthropic/claude-sonnet-5')],
  '/api/onboarding/tour-status': { maxStepReached: 12, totalSteps: 12, shouldAutoShow: false },
  '/api/router/status': { classifierAlert: null },
  '/api/system/upgrade': { upgradeAvailable: false },
  '/api/slash-commands': SLASH_COMMANDS,
  '/api/conversations': Object.values(conversations),
}

/** One of the conversations' own reads: the row, its first page of messages or its idle queue; undefined for any other path. */
function conversationAnswer(url: URL): unknown {
  const own = /^\/api\/conversations\/(\d+)(\/[a-z-]+)?$/.exec(url.pathname)
  const convo = own ? conversations[Number(own[1])] : undefined
  if (!own || !convo) return undefined
  const part = own[2]
  if (!part) return convo
  if (part === '/messages') {
    const later = ['before', 'after', 'offset'].some(cursor => Number(url.searchParams.get(cursor) ?? 0) > 0)
    return later ? [] : transcripts[convo.id]
  }
  if (part === '/queue') return { busy: false, queueSize: 0, stoppable: false, pending: [] }
  return undefined
}

/** Answers every /api request in the page: the exact answers above, else an empty list or object. */
async function serveChat(page: Page) {
  await page.route(url => url.pathname.startsWith('/api/'), (route) => {
    const request = route.request()
    const url = new URL(request.url())
    if (url.pathname.endsWith('/stream') || url.pathname === '/api/events') {
      return route.fulfill({ status: 200, contentType: 'text/event-stream', body: ': ok\n\n' })
    }
    if (request.method() !== 'GET') return route.fulfill({ status: 204 })
    const own = conversationAnswer(url)
    if (own !== undefined) return route.fulfill({ json: own })
    if (url.pathname === '/api/mcp-servers/elicitations') {
      return route.fulfill({ json: Number(url.searchParams.get('conversationId')) === CONVERSATION_ID ? [QUESTION] : [] })
    }
    if (url.pathname in ANSWERS) return route.fulfill({ json: ANSWERS[url.pathname] })
    const listy = /\/(notifications|elicitations|compactions|subagent-runs|tools|skills|prompts|channels|bindings|tasks|memories|mcp-servers)(\/|$)/
    return route.fulfill({ json: listy.test(url.pathname) ? [] : {} })
  })
}

type ShellApi = {
  setAvailable: (slot: string, available: boolean, source?: string) => void
  setReachable: (slot: string, reachable: boolean, source?: string) => void
  setBadge: (source: string, count: number, label: string) => void
}
type VNodeLike = {
  component?: { type: { __name?: string }, subTree: VNodeLike, provides: object } | null
  suspense?: { activeBranch: VNodeLike | null } | null
  children?: unknown
}

/**
 * Runs before the page's scripts: a clean browser (no slot or section closed, no star nudge over the rail's header, no
 * stored theme, so the emulated color scheme decides it), `e2eChatShell()` to reach the frame the chat page provides,
 * and placeholder content in every slot body the frame mounts. The frame is found by walking the mounted tree from the
 * app's root to ChatShell and reading what its page provides under the `chat-shell` key: the built bundle keeps that
 * tree, while the element-to-component links a dev server adds are gone there.
 */
async function prepare(page: Page) {
  await page.addInitScript(() => {
    localStorage.setItem('jclaw-star-nudge-seen', '1')
    localStorage.removeItem('jclaw-theme')
    // The helpers live in here: Playwright sends this function to the page as source, without the module around it.
    const provided = (provides: object | null): ShellApi | undefined => {
      for (let p = provides; p; p = Object.getPrototypeOf(p)) {
        const key = Object.getOwnPropertySymbols(p).find(k => k.description === 'chat-shell')
        if (key) return (p as Record<symbol, ShellApi>)[key]
      }
      return undefined
    }
    const below = (vnode: VNodeLike): unknown[] => [
      vnode.component?.subTree,
      vnode.suspense?.activeBranch,
      ...(Array.isArray(vnode.children) ? vnode.children : []),
    ]
    const shell = () => {
      const app = (document.querySelector('#__nuxt') as unknown as { __vue_app__?: { _container: { _vnode: VNodeLike } } })?.__vue_app__
      const stack: unknown[] = [app?._container._vnode]
      const seen = new Set<unknown>()
      while (stack.length) {
        const vnode = stack.pop() as VNodeLike | null | undefined
        if (!vnode || typeof vnode !== 'object' || seen.has(vnode)) continue
        seen.add(vnode)
        const instance = vnode.component
        const api = instance?.type.__name === 'ChatShell' ? provided(instance.provides) : undefined
        if (api) return api
        stack.push(...below(vnode))
      }
      throw new Error('no ChatShell on the page')
    }
    Object.assign(window, { e2eChatShell: shell })

    const placeholder = (style: string, rows: number[]) => {
      const el = document.createElement('div')
      el.dataset.e2ePlaceholder = ''
      el.style.cssText = style
      for (const width of rows) {
        const row = document.createElement('div')
        row.style.cssText = `height:10px;width:${width}%;margin:8px 0;border-radius:4px;background:var(--muted)`
        el.append(row)
      }
      return el
    }
    const fill = () => {
      for (const body of document.querySelectorAll('[data-testid="chat-outline-body"], [data-testid="chat-rail"]')) {
        if (!body.querySelector('[data-e2e-placeholder]')) body.append(placeholder('padding:12px', [90, 70, 80, 55, 85, 60]))
      }
      for (const body of document.querySelectorAll('[data-testid="chat-outline-slim-body"]')) {
        if (!body.querySelector('[data-e2e-placeholder]')) body.append(placeholder('height:120px', []))
      }
    }
    new MutationObserver(fill).observe(document, { childList: true, subtree: true })
  })
  await serveChat(page)
}

type Report = 'outline' | 'outline-none' | 'rail' | 'rail-reachable' | 'rail-emptied' | 'pause'

/**
 * Reports in one call land in one tick: one load, which the frame orders rail first. A `pause` waits 300 ms in the page,
 * well inside the frame's 1 s load window however slowly the test drives the page.
 */
async function report(page: Page, ...what: Report[]) {
  await page.evaluate(async (what) => {
    const shell = (window as unknown as { e2eChatShell: () => ShellApi }).e2eChatShell()
    for (const w of what) {
      if (w === 'pause') await new Promise(resolve => setTimeout(resolve, 300))
      if (w === 'outline') shell.setAvailable('outline', true, 'e2e')
      if (w === 'outline-none') shell.setAvailable('outline', false, 'e2e')
      if (w === 'rail') {
        shell.setAvailable('rail', true, 'queue')
        shell.setBadge('queue', 2, '2 waiting')
        shell.setAvailable('rail', true, 'background')
        shell.setBadge('background', 3, '3 running')
      }
      if (w === 'rail-reachable') shell.setReachable('rail', true, 'queue')
      if (w === 'rail-emptied') {
        shell.setAvailable('rail', false, 'queue')
        shell.setBadge('queue', 0, '')
        shell.setAvailable('rail', false, 'background')
        shell.setBadge('background', 0, '')
      }
    }
  }, what)
}

async function openChat(page: Page, size: { width: number, height: number }, ...reports: Report[]) {
  await openConversation(page, CONVERSATION_ID, size, ...reports)
}

async function openConversation(page: Page, id: number, size: { width: number, height: number }, ...reports: Report[]) {
  await page.setViewportSize(size)
  await prepare(page)
  await page.goto(`/chat?conversation=${id}`)
  await expect(page.locator('[data-testid="chat-messages-scroll"]')).toBeVisible()
  expect(await page.evaluate(() => document.documentElement.classList.contains('dark')), 'the page follows the emulated color scheme')
    .toBe(await page.evaluate(() => matchMedia('(prefers-color-scheme: dark)').matches))
  if (id === CONVERSATION_ID) await expect(dock(page)).toContainText(QUESTION.message)
  if (reports.length) await report(page, ...reports)
}

type Box = { top: number, bottom: number, left: number, right: number, width: number, height: number }
async function box(locator: Locator): Promise<Box> {
  return await locator.evaluate((el) => {
    const b = el.getBoundingClientRect()
    return { top: Math.round(b.top), bottom: Math.round(b.bottom), left: Math.round(b.left), right: Math.round(b.right),
      width: Math.round(b.width), height: Math.round(b.height) }
  })
}

/**
 * The points of `target` where something else is on top: a grid over its box, each read with elementFromPoint. An
 * empty list means every point hits the target or something inside it.
 */
async function coveredPoints(target: Locator, rows = [0.15, 0.5, 0.85]): Promise<string[]> {
  return await target.evaluate((el, rows) => {
    const b = el.getBoundingClientRect()
    const out: string[] = []
    for (const fx of [0.04, 0.2, 0.35, 0.5, 0.65, 0.8, 0.96]) {
      for (const fy of rows) {
        const at = document.elementFromPoint(b.left + b.width * fx, b.top + b.height * fy)
        if (at && !el.contains(at)) out.push(at.closest('[id]')?.id || (at as HTMLElement).dataset.testid || at.tagName)
      }
    }
    return out
  }, rows)
}

const composer = (page: Page) => page.locator('[data-testid="chat-composer"] form')
const dock = (page: Page) => page.locator('[data-testid="chat-dock"]')
const host = (page: Page) => page.locator('[data-testid="chat-overlay-host"]')
const shellRoot = (page: Page) => page.locator('[data-testid="chat-shell"]')
const overlay = (page: Page, slot: 'outline' | 'rail') => page.locator(`#chat-${slot}-panel-overlay`)
const docked = (page: Page, slot: 'outline' | 'rail') => page.locator(`#chat-${slot}-panel`)
const toggle = (page: Page, slot: 'outline' | 'rail') => page.locator(`#chat-${slot}-toggle`)
const headerRow = (slot: Locator) => slot.locator(':scope > :first-child')

/** An overlay in place: Vue's Transition drops its slide's start class two frames after it mounts, motion or none. */
async function expectOpen(open: Locator) {
  await expect(open).toBeVisible()
  await expect(open).not.toHaveClass(/(^|\s)-?translate-x-full(\s|$)/)
}

/** The message box and the docked question are on top at every point, and nothing scrolls sideways. */
async function expectComposerAndCardsUncovered(page: Page, { sheet = false } = {}) {
  expect(await coveredPoints(composer(page)), 'points of the message box under something else').toEqual([])
  if (!sheet && (await box(dock(page))).height > 0) {
    expect(await coveredPoints(dock(page)), 'points of the docked question under something else').toEqual([])
  }
  expect(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), 'the page scrolls sideways').toBe(false)
}

/** The composer's "/" list rises over the transcript; with an overlay open it must stay on top and leave it open. */
async function expectCommandListUncovered(page: Page, open: Locator) {
  const input = page.locator('#chat-message-input')
  await input.click()
  await page.keyboard.type('/')
  const list = page.locator('[data-testid="composer-completer"]')
  await expect(list).toBeVisible()
  expect(await coveredPoints(list, [0.05, 0.3, 0.5, 0.7, 0.95]), 'points of the "/" list under something else').toEqual([])
  await expect(open).toBeVisible()
  await input.fill('')
}

/** Typing lands in the message box, and the overlay stays open: it is not modal. */
async function expectComposerTakesTyping(page: Page, open: Locator) {
  const input = page.locator('#chat-message-input')
  await input.click()
  await page.keyboard.type('check')
  await expect(input).toHaveValue('check')
  await expect(open).toBeVisible()
  await input.fill('')
}

const scroller = (page: Page) => page.locator('[data-testid="chat-messages-scroll"]')

type ReaderPlace = { first: number, offset: number, fromBottom: number, height: number }
/**
 * Where the reader is: the first transcript row in view (the rows are the scroller's first child's children, as
 * useChatScroll observes them), its top's offset from the scroller's top, the distance from the bottom and the
 * transcript's height. Read until two frames agree, so a wheel's smooth scroll or a resize has settled.
 */
async function readerPlace(page: Page): Promise<ReaderPlace> {
  const read = () => scroller(page).evaluate(async (el): Promise<ReaderPlace> => {
    await new Promise(resolve => requestAnimationFrame(resolve))
    const top = el.getBoundingClientRect().top
    const rows = [...(el.firstElementChild?.children ?? [])]
    const first = rows.findIndex(row => row.getBoundingClientRect().bottom > top)
    return {
      first,
      offset: Math.round(rows[first]!.getBoundingClientRect().top - top),
      fromBottom: Math.round(el.scrollHeight - el.scrollTop - el.clientHeight),
      height: el.scrollHeight,
    }
  })
  let last = await read()
  for (let i = 0; i < 60; i++) {
    const next = await read()
    if (JSON.stringify(next) === JSON.stringify(last)) return next
    last = next
  }
  throw new Error(`the transcript never settled: ${JSON.stringify(last)}`)
}

for (const scheme of ['light', 'dark'] as const) test.describe(`UAT-27 Chat side-panel frame, ${scheme}`, () => {
  test.use({ reducedMotion: 'reduce', colorScheme: scheme })

  test.beforeEach(async ({ page }) => {
    expect(await page.evaluate(() => matchMedia('(prefers-color-scheme: dark)').matches)).toBe(scheme === 'dark')
  })

  test('with no panel content the conversation takes the whole page, with no slot and no toggle', async ({ page }) => {
    await openChat(page, { width: 1440, height: 900 })

    const shell = await box(shellRoot(page))
    expect((await box(host(page))).width).toBe(shell.width)
    for (const absent of ['#chat-outline-toggle', '#chat-rail-toggle', '#chat-outline-panel', '#chat-rail-panel', '[data-testid="chat-shell-scrim"]']) {
      await expect(page.locator(absent), absent).toHaveCount(0)
    }
    await expectComposerAndCardsUncovered(page)
  })

  test('at 1440 both slots dock, 256 · 624 · 320, one 49 px line runs across the page, and the composer takes typing (§10.6)', async ({ page }) => {
    await openChat(page, { width: 1440, height: 900 }, 'rail', 'outline')
    await expect(docked(page, 'rail')).toBeVisible()

    const W = (await box(shellRoot(page))).width
    expect(W).toBe(1200)
    expect((await box(docked(page, 'outline'))).width).toBe(256)
    expect((await box(docked(page, 'rail'))).width).toBe(320)
    expect((await box(host(page))).width).toBe(624)
    expect((await box(headerRow(docked(page, 'outline')))).height).toBe(49)
    expect((await box(headerRow(docked(page, 'rail')))).height).toBe(49)
    expect((await box(page.locator('[data-testid="chat-header"]'))).height).toBe(49)
    await expect(page.locator('[data-testid="chat-shell-scrim"]')).toHaveCount(0)
    await expectComposerAndCardsUncovered(page)
    await expectComposerTakesTyping(page, docked(page, 'rail'))
    await expect(docked(page, 'outline')).toBeVisible()
  })

  test('at 1440 a docked slot\'s toggle hides and shows it with focus kept on the toggle (shell.md §10.1)', async ({ page }) => {
    await openChat(page, { width: 1440, height: 900 }, 'rail', 'outline')
    await expect(docked(page, 'rail')).toBeVisible()

    await toggle(page, 'rail').focus()
    await page.keyboard.press('Enter')
    await expect(docked(page, 'rail')).toHaveCount(0)
    await expect(toggle(page, 'rail')).toBeFocused()
    await expect(toggle(page, 'rail')).toHaveAttribute('aria-label', 'Show activity: 5 items (2 waiting, 3 running)')

    await page.keyboard.press('Enter')
    await expect(docked(page, 'rail')).toBeVisible()
    await expect(toggle(page, 'rail')).toBeFocused()
  })

  test('at 1440 a slot closed with the pointer from its own button leaves focus on its toggle and no tooltip, and closed from the keyboard the toggle\'s tooltip (WCAG 1.4.13, JF-823)', async ({ page }) => {
    await openChat(page, { width: 1440, height: 900 }, 'rail', 'outline')
    const close = docked(page, 'outline').getByTestId('chat-outline-close')

    await close.click()
    await expect(docked(page, 'outline')).toHaveCount(0)
    await expect(toggle(page, 'outline')).toBeFocused()
    await expect(page.getByRole('tooltip')).toHaveCount(0)

    await page.keyboard.press('Enter')
    await expect(docked(page, 'outline')).toBeVisible()
    await close.focus()
    await page.keyboard.press('Enter')
    await expect(docked(page, 'outline')).toHaveCount(0)
    await expect(toggle(page, 'outline')).toBeFocused()
    await expect(page.getByRole('tooltip')).toHaveText('Show outline')
  })

  test('at 1024 the rail docks at 288 and the outline opens over the transcript only, the composer still on top (§10.2, §10.6)', async ({ page }) => {
    await openChat(page, { width: 1024, height: 768 }, 'outline', 'rail')
    await expect(docked(page, 'rail')).toBeVisible()
    expect((await box(shellRoot(page))).width).toBe(784)
    expect((await box(docked(page, 'rail'))).width).toBe(288)
    await expect(docked(page, 'outline')).toHaveCount(0)

    await toggle(page, 'outline').press('Enter')
    await expectOpen(overlay(page, 'outline'))
    await expect(page.locator('#chat-outline-title-overlay')).toBeFocused()
    await expect(docked(page, 'rail')).toBeVisible()

    const hostBox = await box(host(page))
    const outlineBox = await box(overlay(page, 'outline'))
    expect(outlineBox.width).toBe(256)
    expect([outlineBox.top, outlineBox.bottom, outlineBox.left]).toEqual([hostBox.top, hostBox.bottom, hostBox.left])
    expect(hostBox.bottom).toBe((await box(dock(page).locator(':scope > :first-child'))).top)
    expect((await box(headerRow(overlay(page, 'outline')))).height).toBe(49)
    await expectComposerAndCardsUncovered(page)
    await expectComposerTakesTyping(page, overlay(page, 'outline'))
    await expectCommandListUncovered(page, overlay(page, 'outline'))

    await page.locator('#chat-outline-title-overlay').focus()
    await page.keyboard.press('Escape')
    await expect(overlay(page, 'outline')).toHaveCount(0)
    await expect(toggle(page, 'outline')).toBeFocused()
  })

  test('at 1024 a rail reported within 1 s of the outline counts as the same load and docks first (all-panels)', async ({ page }) => {
    await openChat(page, { width: 1024, height: 768 }, 'outline', 'pause', 'rail')

    await expect(docked(page, 'rail')).toBeVisible()
    expect((await box(docked(page, 'rail'))).width).toBe(288)
    await expect(docked(page, 'outline')).toHaveCount(0)
    await expect(toggle(page, 'outline')).toHaveAttribute('aria-label', 'Show outline')
  })

  test('at 1024 a rail reported after the load is a newcomer: the docked outline keeps its place, and the rail waits behind its badged toggle without taking focus (dock-newcomer)', async ({ page }) => {
    await openChat(page, { width: 1024, height: 768 }, 'outline')
    // The load window closes 1 s after the first report, and the outline it held for the rail docks then.
    await page.waitForTimeout(1200)
    expect(await docked(page, 'outline').count()).toBe(1)
    const input = page.locator('#chat-message-input')
    await input.focus()

    await report(page, 'rail')

    await expect(toggle(page, 'rail')).toHaveAttribute('aria-label', 'Show activity: 5 items (2 waiting, 3 running)')
    await expect(docked(page, 'rail')).toHaveCount(0)
    await expect(overlay(page, 'rail')).toHaveCount(0)
    expect((await box(docked(page, 'outline'))).width).toBe(256)
    await expect(input).toBeFocused()
  })

  test('an overlay\'s heading, focused from the keyboard, paints its 2 px focus ring', async ({ page }) => {
    await openChat(page, { width: 1024, height: 768 }, 'rail', 'outline')
    await toggle(page, 'outline').press('Enter')
    const heading = page.locator('#chat-outline-title-overlay')
    await expect(heading).toBeFocused()

    expect(await heading.evaluate((el) => {
      const style = getComputedStyle(el)
      return { focusVisible: el.matches(':focus-visible'), outline: `${style.outlineStyle} ${style.outlineWidth}` }
    })).toEqual({ focusVisible: true, outline: 'solid 2px' })
  })

  test('focus inside the docked rail moves to its toggle when the rail empties by itself (WCAG 2.4.3)', async ({ page }) => {
    await openChat(page, { width: 1440, height: 900 }, 'rail-reachable', 'rail')
    await expect(docked(page, 'rail')).toBeVisible()
    await page.locator('#chat-rail-title').focus()

    await report(page, 'rail-emptied')

    await expect(docked(page, 'rail')).toHaveCount(0)
    await expect(toggle(page, 'rail')).toBeFocused()
    await expect(toggle(page, 'rail')).toHaveAttribute('aria-label', 'Show activity')
  })

  test('focus inside the docked outline moves to its toggle as narrower windows slim it and then leave it no room', async ({ page }) => {
    await openChat(page, { width: 1440, height: 900 }, 'rail', 'outline')
    await expect(docked(page, 'outline')).toBeVisible()
    await page.locator('#chat-outline-title').focus()

    // W 960 leaves 192 px beside the 288 px rail: the slim column's room, not the outline's.
    await page.setViewportSize({ width: 1200, height: 900 })
    await expect.poll(async () => (await box(docked(page, 'outline'))).width).toBe(48)
    await expect(toggle(page, 'outline')).toBeFocused()

    await page.locator('#chat-outline-expand').focus()
    await page.setViewportSize({ width: 1024, height: 768 })
    await expect(docked(page, 'outline')).toHaveCount(0)
    await expect(toggle(page, 'outline')).toBeFocused()
  })

  test('an outline that crosses its threshold after a short conversation loaded gets the newcomer dot', async ({ page }) => {
    await openChat(page, { width: 390, height: 844 }, 'rail-reachable', 'outline-none')
    // The load window closes 1 s after the first report, a report of nothing included.
    await page.waitForTimeout(1200)

    await report(page, 'outline')

    await expect(page.locator('[data-testid="chat-outline-dot"]')).toBeVisible()
    await expect(toggle(page, 'outline')).toHaveAttribute('aria-label', 'Show outline, updated')
  })

  test('at 1024 with the nav collapsed the outline slims to 48 beside the 288 rail, and Expand opens it (§10.3)', async ({ page }) => {
    await openChat(page, { width: 1024, height: 768 })
    await page.getByTitle('Collapse sidebar').click()
    await expect.poll(async () => (await box(shellRoot(page))).width).toBe(968)
    await report(page, 'rail', 'outline')
    await expect(docked(page, 'rail')).toBeVisible()

    expect((await box(docked(page, 'outline'))).width).toBe(48)
    expect((await box(docked(page, 'rail'))).width).toBe(288)
    expect((await box(host(page))).width).toBe(632)
    expect((await box(headerRow(docked(page, 'rail')))).height).toBe(49)
    expect((await box(headerRow(docked(page, 'outline')))).height).toBe(49)
    expect((await box(page.locator('[data-testid="chat-header"]'))).height).toBe(49)
    await expectComposerAndCardsUncovered(page)

    const expand = page.locator('#chat-outline-expand')
    await expand.focus()
    await page.keyboard.press('Enter')
    await expect(page.locator('#chat-outline-title-overlay')).toBeFocused()
    await expect(docked(page, 'rail')).toBeVisible()
    await page.keyboard.press('Escape')
    await expect(overlay(page, 'outline')).toHaveCount(0)
    await expect(expand).toBeFocused()
  })

  test('an overlay opened from Expand returns focus to the outline toggle once a narrower window took Expand away', async ({ page }) => {
    await openChat(page, { width: 1024, height: 768 })
    await page.getByTitle('Collapse sidebar').click()
    await expect.poll(async () => (await box(shellRoot(page))).width).toBe(968)
    await report(page, 'rail', 'outline')
    await page.locator('#chat-outline-expand').click()
    await expect(page.locator('#chat-outline-title-overlay')).toBeFocused()

    // Under 1024 the nav leaves the page, so W is 800: 32 px beside the 288 px rail, too few for the slim column.
    await page.setViewportSize({ width: 800, height: 768 })
    await expect(page.locator('#chat-outline-expand')).toHaveCount(0)
    await expect(overlay(page, 'outline')).toBeVisible()
    await page.keyboard.press('Escape')

    await expect(overlay(page, 'outline')).toHaveCount(0)
    await expect(toggle(page, 'outline')).toBeFocused()
  })

  test('a sliding overlay never paints over the slot beside the overlay host', async ({ page }) => {
    await openChat(page, { width: 1024, height: 768 })
    await page.emulateMedia({ reducedMotion: 'no-preference' })
    await page.getByTitle('Collapse sidebar').click()
    await expect.poll(async () => (await box(shellRoot(page))).width).toBe(968)
    await report(page, 'rail', 'outline')
    const slim = await box(docked(page, 'outline'))

    await page.locator('#chat-outline-expand').click()
    // Frozen where the slide starts: the outline sits a full width left of the host, over the slim column.
    // Tailwind's translate utilities set the `translate` property, not `transform`.
    await page.waitForFunction(() => document.getAnimations().some(a => (a as CSSTransition).transitionProperty === 'translate'))
    await page.evaluate(() => {
      for (const a of document.getAnimations()) {
        a.pause()
        a.currentTime = 0
      }
    })
    const at = await page.evaluate(({ x, y }) => {
      const el = document.elementFromPoint(x, y)
      return el?.closest('[id]')?.id ?? el?.tagName
    }, { x: slim.left + slim.width / 2, y: slim.top + slim.height / 2 })

    expect(at).toBe('chat-outline-panel')
  })

  test('at 390 each slot opens as a drawer over the transcript only, one at a time, and closes back to its opener (§10.4, §10.5)', async ({ page }) => {
    await openChat(page, { width: 390, height: 844 }, 'rail', 'outline')
    await expect(toggle(page, 'rail')).toHaveAttribute('aria-label', 'Show activity: 5 items (2 waiting, 3 running)')
    await expect(docked(page, 'rail')).toHaveCount(0)
    await expect(docked(page, 'outline')).toHaveCount(0)

    await toggle(page, 'rail').click()
    await expectOpen(overlay(page, 'rail'))
    await expect(page.locator('#chat-rail-title-overlay')).toBeFocused()
    const hostBox = await box(host(page))
    const drawer = await box(overlay(page, 'rail'))
    const scrim = await box(page.locator('[data-testid="chat-shell-scrim"]'))
    expect(drawer.width).toBe(320)
    expect([drawer.top, drawer.bottom, drawer.right]).toEqual([hostBox.top, hostBox.bottom, hostBox.right])
    expect(scrim).toEqual(hostBox)
    expect(hostBox.top).toBe((await box(page.locator('[data-testid="chat-header"]'))).bottom)
    expect(hostBox.bottom).toBe((await box(dock(page).locator(':scope > :first-child'))).top)
    expect((await box(headerRow(overlay(page, 'rail')))).height).toBe(49)
    await expectComposerAndCardsUncovered(page)
    await expectComposerTakesTyping(page, overlay(page, 'rail'))
    await expectCommandListUncovered(page, overlay(page, 'rail'))

    await toggle(page, 'outline').click()
    await expectOpen(overlay(page, 'outline'))
    await expect(overlay(page, 'rail')).toHaveCount(0)
    await expect(page.locator('#chat-outline-title-overlay')).toBeFocused()
    await expect(page.locator('[data-testid="chat-shell-scrim"]')).toHaveCount(1)

    // The scrim's uncovered strip is right of the outline drawer.
    await page.locator('[data-testid="chat-shell-scrim"]').click({ position: { x: scrim.width - 20, y: 20 } })
    await expect(overlay(page, 'outline')).toHaveCount(0)
    await expect(toggle(page, 'outline')).toBeFocused()

    await toggle(page, 'rail').click()
    await expect(page.locator('#chat-rail-title-overlay')).toBeFocused()
    await page.keyboard.press('Escape')
    await expect(overlay(page, 'rail')).toHaveCount(0)
    await expect(toggle(page, 'rail')).toBeFocused()
  })

  test('at 390 Enter on the rail toggle with the outline drawer open swaps one drawer for the other (§10.4)', async ({ page }) => {
    await openChat(page, { width: 390, height: 844 }, 'rail', 'outline')
    await toggle(page, 'outline').press('Enter')
    await expectOpen(overlay(page, 'outline'))
    await expect(page.locator('#chat-outline-title-overlay')).toBeFocused()

    await toggle(page, 'rail').press('Enter')

    await expectOpen(overlay(page, 'rail'))
    await expect(overlay(page, 'outline')).toHaveCount(0)
    await expect(page.locator('#chat-rail-title-overlay')).toBeFocused()
    await expect(page.locator('[data-testid="chat-shell-scrim"]')).toHaveCount(1)
    await page.keyboard.press('Escape')
    await expect(overlay(page, 'rail')).toHaveCount(0)
    await expect(toggle(page, 'rail')).toBeFocused()
  })

  test('at 390 the first Escape on a drawer button closes only the tooltip its focus opened, and the second the drawer (WCAG 1.4.13)', async ({ page }) => {
    await openChat(page, { width: 390, height: 844 }, 'rail')
    await toggle(page, 'rail').click()
    await expectOpen(overlay(page, 'rail'))
    const close = overlay(page, 'rail').locator('[data-testid="chat-rail-close"]')
    await page.keyboard.press('Tab')
    await expect(close).toBeFocused()
    await expect(page.getByRole('tooltip')).toHaveText('Hide activity')

    await page.keyboard.press('Escape')

    // First: a drawer on its way out is still visible for a frame, while focus on its button means it stayed.
    await expect(close).toBeFocused()
    await expect(overlay(page, 'rail')).toBeVisible()
    await expect(page.getByRole('tooltip')).toHaveCount(0)

    await page.keyboard.press('Escape')

    await expect(overlay(page, 'rail')).toHaveCount(0)
    await expect(toggle(page, 'rail')).toBeFocused()
  })

  test('the drawer is 85% of the host until that passes 320 px', async ({ page }) => {
    const drawerWidth = () => overlay(page, 'rail').evaluate(el => el.getBoundingClientRect().width)
    await openChat(page, { width: 360, height: 800 }, 'rail')
    await toggle(page, 'rail').click()
    await expectOpen(overlay(page, 'rail'))
    expect(await drawerWidth()).toBe(306)

    await page.setViewportSize({ width: 377, height: 800 })
    await expect.poll(drawerWidth).toBe(320)
  })

  test('focus entering the transcript an overlay covers closes it, leaving focus there', async ({ page }) => {
    await openChat(page, { width: 390, height: 844 }, 'rail')
    await toggle(page, 'rail').click()
    await expect(overlay(page, 'rail')).toBeVisible()

    await page.locator('[data-testid="chat-messages-scroll"]').focus()

    await expect(overlay(page, 'rail')).toHaveCount(0)
    await expect(page.locator('[data-testid="chat-messages-scroll"]')).toBeFocused()
  })

  test('at 1024×600 the host is under 200 px, so the outline runs on over the docked question to the composer\'s top as a sheet (§10.14)', async ({ page }) => {
    await openChat(page, { width: 1024, height: 600 }, 'rail', 'outline')
    await expect(docked(page, 'rail')).toBeVisible()
    expect((await box(host(page))).height).toBeLessThan(200)

    await toggle(page, 'outline').click()
    const sheet = overlay(page, 'outline')
    await expectOpen(sheet)
    await expect(sheet).toHaveAttribute('data-sheet', '')
    const sheetBox = await box(sheet)
    const cardsTop = (await box(dock(page))).top
    const composerTop = (await box(composer(page))).top
    expect(sheetBox.bottom).toBeGreaterThan(cardsTop)
    expect(sheetBox.bottom).toBeLessThanOrEqual(composerTop)
    expect((await box(page.locator('[data-testid="chat-shell-scrim"]'))).bottom).toBe(sheetBox.bottom)
    await expectComposerAndCardsUncovered(page, { sheet: true })

    await dock(page).locator('button').first().focus()
    await expect(sheet).toHaveCount(0)
  })

  test('at 390×400 no overlay fits: the toggle is aria-disabled and says why, and a taller window opens it (§10.14)', async ({ page }) => {
    const reason = 'the window is too short to open it here. Make it taller, or close the keyboard.'
    await openConversation(page, PLAIN_ID, { width: 390, height: 400 }, 'outline')
    const outlineToggle = toggle(page, 'outline')
    await expect(outlineToggle).toHaveAttribute('aria-disabled', 'true')
    await expect(outlineToggle).toHaveAttribute('aria-description', `Unavailable: ${reason}`)

    await outlineToggle.press('Enter')
    await expect(page.getByRole('tooltip').first()).toContainText(`Show outline: ${reason}`)
    await expect(overlay(page, 'outline')).toHaveCount(0)
    await expectComposerAndCardsUncovered(page)

    await page.setViewportSize({ width: 390, height: 844 })
    await expect(outlineToggle).not.toHaveAttribute('aria-disabled', 'true')
    await outlineToggle.click()
    await expect(overlay(page, 'outline')).toBeVisible()
  })

  // Each dock narrows the conversation column, so every reply rewraps: 784 to 496 px at 1024, and 880 to 624 at 1440.
  const midSession = [
    { slot: 'rail', size: { width: 1024, height: 768 }, before: [] },
    { slot: 'outline', size: { width: 1440, height: 900 }, before: ['rail'] },
  ] as const

  for (const { slot, size, before } of midSession) {
    test(`at ${size.width} the ${slot} docking mid-session leaves a reader at the bottom at the bottom (§4 keepViewport)`, async ({ page }) => {
      await openConversation(page, LONG_ID, size, ...before)
      for (const docks of before) await expect(docked(page, docks)).toBeVisible()
      const start = await readerPlace(page)
      expect(start.fromBottom).toBe(0)

      await report(page, slot)
      await expect(docked(page, slot)).toBeVisible()

      await expect.poll(async () => (await readerPlace(page)).height, 'the rewrapped transcript').toBeGreaterThan(start.height)
      expect((await readerPlace(page)).fromBottom).toBe(0)
    })

    test(`at ${size.width} the ${slot} docking mid-session keeps the first message in view at its offset for a reader mid-transcript (§4 keepViewport)`, async ({ page }) => {
      await openConversation(page, LONG_ID, size, ...before)
      for (const docks of before) await expect(docked(page, docks)).toBeVisible()
      const view = await box(scroller(page))
      await page.mouse.move(view.left + view.width / 2, view.top + view.height / 2)
      await page.mouse.wheel(0, -1000)
      const start = await readerPlace(page)
      expect(start.fromBottom, 'the wheel took the reader up the transcript').toBeGreaterThan(500)

      await report(page, slot)
      await expect(docked(page, slot)).toBeVisible()

      await expect.poll(async () => (await readerPlace(page)).height, 'the rewrapped transcript').toBeGreaterThan(start.height)
      const end = await readerPlace(page)
      expect({ first: end.first, offset: end.offset }).toEqual({ first: start.first, offset: start.offset })
    })
  }
})
