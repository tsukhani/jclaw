import type { Locator, Page, Route } from '@playwright/test'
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
 * nothing to it. The panels fill the slots from those answers as from the server's: requests waiting in the Queue and
 * subagents at work in the background dock the rail, and a transcript of 20 prompts or more, or three screens tall
 * (M1 D41), docks the outline. A change after the load reaches the page as a panel reads again: Running work and the
 * outline on every connect of its /api/events stream, the Queue on its conversation stream's open or `queue` cue. The
 * event sent on the connection moves nothing a check sees, so no case here covers a panel's handler for an event. The
 * load window's cases time a panel's answer.
 *
 * Reduced motion makes the slide-in instant, so a box is read where it ends; the one check that needs the slide turns
 * motion back on. Every check runs in light and in dark, the schemes M1's shots were taken in.
 */
/** An MCP server's question docks above the composer as a card, and 24 prompts put the outline past its threshold. */
const CONVERSATION_ID = 999_676_001
/** No question, so nothing docks above the composer: the 390×400 host alone is all the room an overlay has. */
const PLAIN_ID = 999_676_002
/** A transcript that scrolls at 1024×768, for where a slot docking mid-session leaves the reader. */
const LONG_ID = 999_676_003
/** The question too, and two prompts: under the outline's threshold. */
const SHORT_ID = 999_676_004
const NOW = '2026-12-05T07:40:00Z'
/** useChatShell's ARRIVAL_SETTLE_MS: reports this soon after the first one count as one load. */
const SETTLE_MS = 1000

type Slot = 'outline' | 'rail'
type Size = { width: number, height: number }

const agent = (id: number, name: string, isMain: boolean, modelId: string) => ({
  id, name, modelProvider: 'openrouter', modelId, enabled: true, isMain, providerConfigured: true, thinkingMode: null,
  compressionEnabled: false, acpAllowed: false, serviceAgent: false, createdAt: NOW, updatedAt: NOW,
})

type Row = { id: number, role: 'user' | 'assistant', content: string, createdAt: string, toolCalls: null, toolResults: null }

const ANSWER = 'the webhook answered 200 again once the token was rotated, and the guests who waited overnight got '
  + 'their replies within a minute of the fix.'
const ANSWER_THRICE = `${ANSWER} `.repeat(3)

/** `prompts` questions, each with its answer, the first row's id 1: a longer run starts with the same rows. */
const exchanges = (prompts: number): Row[] => Array.from({ length: prompts * 2 }, (_, i) => ({
  id: i + 1,
  role: i % 2 ? 'assistant' : 'user',
  content: i % 2 ? `Answer ${i}: ${ANSWER}` : `Question ${i / 2 + 1} about the overnight webhook outage`,
  createdAt: NOW, toolCalls: null, toolResults: null,
}))
// Each reply runs to several lines, so a column a docking slot narrows rewraps it and the transcript grows; past three
// screens in a window of common height, it shows the outline by its height; its 20 prompts show it in a taller one.
const longMessages: Row[] = Array.from({ length: 40 }, (_, i) => ({
  ...exchanges(1)[i % 2]!,
  id: 101 + i,
  content: i % 2
    ? `Answer ${i}: ${ANSWER_THRICE}`
    : `Question ${i + 1}: what happened to the webhook between two and four in the morning, and who noticed it first?`,
}))
const TRANSCRIPTS: Record<number, Row[]> = {
  [CONVERSATION_ID]: exchanges(24),
  [PLAIN_ID]: exchanges(24),
  [LONG_ID]: longMessages,
  [SHORT_ID]: exchanges(2),
}

// ApiConversationsController's row: the server leaves out `checklist` and `parentConversationId` when null.
const conversation = (id: number, rows: Row[]) => ({
  id, agentId: 1, agentName: 'main', channelType: 'web', peerId: null, createdAt: NOW, updatedAt: NOW,
  messageCount: rows.length, preview: 'Summarize last night’s webhook failures', starred: false, pinned: false,
  modelProviderOverride: null, modelIdOverride: null, thinkingModeOverride: null,
  compactionCount: 0, messageRowCount: rows.length, userPromptCount: rows.filter(m => m.role === 'user').length,
})

const QUESTION = 'Which Loki data source holds the nginx access logs?'
// ApiMcpServersController.elicitations: the one question waiting in a conversation, far from expiring.
const question = (conversationId: number) => ({
  id: `el-uat27-${conversationId}`, conversationId, toolCallId: 'call_grafana', server: 'grafana', message: QUESTION,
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
})
const ASKED = new Set([CONVERSATION_ID, SHORT_ID])

/** GET /messages as the server pages it: the newest page, or the rows after, before or from a cursor. */
function messagePage(rows: Row[], query: URLSearchParams): Row[] {
  const limit = Number(query.get('limit') ?? 100)
  const [after, before, offset] = ['after', 'before', 'offset'].map(cursor => query.get(cursor))
  if (after != null) return rows.filter(m => m.id > Number(after)).slice(0, limit)
  if (offset != null) return rows.slice(Number(offset), Number(offset) + limit)
  return (before == null ? rows : rows.filter(m => m.id < Number(before))).slice(-limit)
}

/** ConversationOutline as the server writes it: every prompt of the transcript, no topic summarized yet. */
const outlineAnswer = (rows: Row[]) => ({
  rows: rows.length, timezone: 'UTC', topics: [], summarizing: false, unavailable: null,
  prompts: rows.flatMap((m, i) => (m.role === 'user'
    ? [{ id: m.id, row: i + 1, createdAt: m.createdAt, receivedAt: null, line: m.content, text: m.content, attachments: [] }]
    : [])),
})

/**
 * ApiConversationsController.QueueStatusResponse for a web conversation that runs nothing: the requests waiting were
 * paused by the operator, so they hold their places.
 */
const queueAnswer = (waiting: number, clears: number) => ({
  busy: false, queueSize: waiting, stoppable: false, stopDropsQueue: false, clears, running: null, limit: 20,
  channel: 'web', timezone: 'UTC',
  pending: Array.from({ length: waiting }, (_, i) => ({
    id: 7001 + i, text: `Draft part ${i + 1} of the incident note`, attachmentNames: [], position: i + 1, paused: true,
    queuedAt: NOW, batch: null, fromChat: true,
  })),
})

/** BackgroundWork.Listing: `running` subagents at work for the conversation. */
const backgroundAnswer = (running: number) => ({
  asOf: NOW,
  ended: [],
  running: Array.from({ length: running }, (_, i) => ({
    kind: 'SUBAGENT', id: 8001 + i, name: `Check the webhook logs of region ${i + 1}`, agentName: 'main',
    status: 'RUNNING', recordedStatus: 'RUNNING', startedAt: NOW, endedAt: null, elapsedMs: 60_000, outcome: null,
    stopping: false, chatWaits: false, thinking: false, quietMs: null, childConversationId: null, childAgentId: null, taskId: null,
  })),
})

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
}

/** The panel reads a test can hold or slow, as their paths end. */
const PANELS = ['queue', 'background-work', 'outline'] as const
type Panel = typeof PANELS[number]

/** What a test asks of the server and the browser before the page opens. */
type Setup = {
  /** Requests waiting in the Queue. */
  waiting?: number
  /** Subagents at work in the background. */
  running?: number
  /** Panel reads the server leaves unanswered until the test calls `answer`. */
  held?: Panel[]
  /** Panel reads the server answers this many ms after they arrive, timed from the request, not from the test. */
  slowMs?: Partial<Record<Panel, number>>
  /** Slots the operator closed in an earlier session, which the frame keeps closed. */
  closed?: Slot[]
}

type Server = {
  /**
   * What the server holds: a change reaches the page once `publish` connects its event stream, or a `cue` goes out on
   * its conversation stream, and the panels read again.
   */
  state: { waiting: number, running: number, clears: number, transcripts: Record<number, Row[]> }
  /** Answers the held reads of `panel`, and each later one at once. */
  answer: (panel: Panel) => void
  /** Connects the page's /api/events stream with one event about `conversationId`, as NotificationBus writes it. */
  publish: (type: string, conversationId: number, data?: Record<string, unknown>) => Promise<void>
  /** Sends a cue on `conversationId`'s conversation stream, as ConversationTurnStream writes it, when the page next opens it. */
  cue: (conversationId: number, type: 'rows' | 'queue') => void
}

/** Answers every /api request in the page: the conversations' own reads, the exact answers above, else an empty list or object. */
async function serveChat(page: Page, setup: Setup): Promise<Server> {
  const state = { waiting: setup.waiting ?? 0, running: setup.running ?? 0, clears: 0, transcripts: { ...TRANSCRIPTS } }
  const release = new Map<Panel, () => void>()
  const gates = new Map((setup.held ?? []).map(panel => [panel, new Promise<void>(resolve => release.set(panel, resolve))]))
  // Playwright answers a request whole, so a request for the event stream waits here until a test publishes. The
  // event arrives on the very response that opens the stream, and the panels' read on that open already shows the
  // change, so the event's own handler is never what a check sees.
  const streams: Route[] = []
  // Each conversation stream answer ends, so the browser opens the stream again, and a cue goes out on that answer;
  // the page's read on that open already shows the change, as the event stream's does above.
  const cues = new Map<number, string[]>()

  function conversationAnswer(url: URL): unknown {
    const own = /^\/api\/conversations\/(\d+)(\/.+)?$/.exec(url.pathname)
    const rows = own ? state.transcripts[Number(own[1])] : undefined
    if (!own || !rows) return undefined
    switch (own[2]) {
      case undefined: return conversation(Number(own[1]), rows)
      case '/messages': return messagePage(rows, url.searchParams)
      case '/outline': return outlineAnswer(rows)
      case '/queue': return queueAnswer(state.waiting, state.clears)
      case '/background-work': return backgroundAnswer(state.running)
      case '/btw': return { limit: 20, exchanges: [] }
      case '/btw/usage':
      case '/usage':
        return []
      default: return undefined
    }
  }

  await page.route(url => url.pathname.startsWith('/api/'), async (route) => {
    const request = route.request()
    const url = new URL(request.url())
    if (url.pathname === '/api/events') {
      streams.push(route)
      return
    }
    const streamOf = /^\/api\/conversations\/(\d+)\/stream$/.exec(url.pathname)
    if (streamOf) {
      const sent = (cues.get(Number(streamOf[1])) ?? []).splice(0).map(type => `data: ${JSON.stringify({ type })}\n\n`)
      return route.fulfill({ status: 200, contentType: 'text/event-stream', body: `: ok\n\n${sent.join('')}` })
    }
    if (request.method() !== 'GET') return route.fulfill({ status: 204 })
    const panel = PANELS.find(p => url.pathname.endsWith(`/${p}`))
    if (panel) {
      await gates.get(panel)
      const ms = setup.slowMs?.[panel]
      if (ms) await new Promise(resolve => setTimeout(resolve, ms))
    }
    const own = conversationAnswer(url)
    if (own !== undefined) return route.fulfill({ json: own })
    if (url.pathname === '/api/conversations') {
      return route.fulfill({ json: Object.entries(state.transcripts).map(([id, rows]) => conversation(Number(id), rows)) })
    }
    if (url.pathname === '/api/mcp-servers/elicitations') {
      const id = Number(url.searchParams.get('conversationId'))
      return route.fulfill({ json: ASKED.has(id) ? [question(id)] : [] })
    }
    if (url.pathname in ANSWERS) return route.fulfill({ json: ANSWERS[url.pathname] })
    const listy = /\/(notifications|elicitations|compactions|subagent-runs|tools|skills|prompts|channels|bindings|tasks|memories|mcp-servers)(\/|$)/
    return route.fulfill({ json: listy.test(url.pathname) ? [] : {} })
  })

  return {
    state,
    answer: panel => release.get(panel)?.(),
    publish: async (type, conversationId, data = {}) => {
      await expect.poll(() => streams.length, 'the page waits on the event stream').toBeGreaterThan(0)
      const body = `data: ${JSON.stringify({ type, data: { conversationId, ...data } })}\n\n`
      for (const stream of streams.splice(0)) await stream.fulfill({ status: 200, contentType: 'text/event-stream', body })
    },
    cue: (conversationId, type) => {
      cues.set(conversationId, [...cues.get(conversationId) ?? [], type])
    },
  }
}

/**
 * Runs before the page's scripts: a clean browser (no section closed, no star nudge over the rail's header, no stored
 * theme, so the emulated color scheme decides it), with only the slots `closed` names closed.
 */
async function prepare(page: Page, setup: Setup): Promise<Server> {
  await page.addInitScript((closed) => {
    localStorage.setItem('jclaw-star-nudge-seen', '1')
    localStorage.removeItem('jclaw-theme')
    // useChatShell's SLOT_STORAGE_KEY.
    for (const slot of closed) localStorage.setItem(`jclaw-chat-${slot}`, 'closed')
  }, setup.closed ?? [])
  return await serveChat(page, setup)
}

/** Two requests the operator paused in the Queue and three subagents at work: the rail's badge counts five. */
const BUSY = { waiting: 2, running: 3 } as const
const BUSY_LABEL = 'Show activity: 5 items (2 waiting, 3 running)'

async function openChat(page: Page, size: Size, setup: Setup = {}): Promise<Server> {
  return await openConversation(page, CONVERSATION_ID, size, setup)
}

async function openConversation(page: Page, id: number, size: Size, setup: Setup = {}): Promise<Server> {
  await page.setViewportSize(size)
  const server = await prepare(page, setup)
  await page.goto(`/chat?conversation=${id}`)
  await expect(page.locator('[data-testid="chat-messages-scroll"]')).toBeVisible()
  expect(await page.evaluate(() => document.documentElement.classList.contains('dark')), 'the page follows the emulated color scheme')
    .toBe(await page.evaluate(() => matchMedia('(prefers-color-scheme: dark)').matches))
  if (ASKED.has(id)) await expect(dock(page)).toContainText(QUESTION)
  return server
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
const overlay = (page: Page, slot: Slot) => page.locator(`#chat-${slot}-panel-overlay`)
const docked = (page: Page, slot: Slot) => page.locator(`#chat-${slot}-panel`)
const toggle = (page: Page, slot: Slot) => page.locator(`#chat-${slot}-toggle`)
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

type MidSession = { slot: Slot, size: Size, setup: Setup, already?: Slot, arrive: (server: Server) => Promise<void> }
// Each dock narrows the conversation column, so every reply rewraps: 784 to 496 px at 1024, and 880 to 624 at 1440.
const midSession: MidSession[] = [
  {
    slot: 'rail',
    size: { width: 1024, height: 768 },
    // The outline, which this transcript's height shows, stays closed from an earlier session: at 1024 it would
    // otherwise dock first and leave the rail no room.
    setup: { closed: ['outline'] },
    arrive: async (server) => {
      server.state.running = 1
      await server.publish('conversation.background_work', LONG_ID, { kind: 'SUBAGENT', id: 8001, status: 'RUNNING' })
    },
  },
  {
    slot: 'outline',
    // Under three screens in so tall a window, so the outline waits for its read to count the prompts: by its height it
    // would dock with the messages. Background work docks the rail as the conversation opens.
    size: { width: 1440, height: 3000 },
    setup: { running: 3, held: ['outline'] },
    already: 'rail',
    arrive: (server) => {
      server.answer('outline')
      return Promise.resolve()
    },
  },
]

for (const scheme of ['light', 'dark'] as const) test.describe(`UAT-27 Chat side-panel frame, ${scheme}`, () => {
  test.use({ reducedMotion: 'reduce', colorScheme: scheme })

  test.beforeEach(async ({ page }) => {
    expect(await page.evaluate(() => matchMedia('(prefers-color-scheme: dark)').matches)).toBe(scheme === 'dark')
  })

  test('with no panel content the conversation takes the whole page, with no slot and only the rail\'s toggle, for the empty Queue (M1 D10)', async ({ page }) => {
    await openConversation(page, SHORT_ID, { width: 1440, height: 900 })
    await expect(toggle(page, 'rail')).toHaveAttribute('aria-label', 'Show activity')
    // By now every panel has read, and the load window the first report opened has closed.
    await page.waitForTimeout(SETTLE_MS + 200)
    await expect(toggle(page, 'rail')).toHaveAttribute('aria-label', 'Show activity')

    const shell = await box(shellRoot(page))
    expect((await box(host(page))).width).toBe(shell.width)
    for (const absent of ['#chat-outline-toggle', '#chat-outline-panel', '#chat-rail-panel', '[data-testid="chat-shell-scrim"]']) {
      await expect(page.locator(absent), absent).toHaveCount(0)
    }
    await expectComposerAndCardsUncovered(page)
  })

  test('at 1440 both slots dock, 256 · 624 · 320, one 49 px line runs across the page, and the composer takes typing (§10.6)', async ({ page }) => {
    await openChat(page, { width: 1440, height: 900 }, BUSY)
    await expect(docked(page, 'rail')).toBeVisible()
    await expect(docked(page, 'outline')).toBeVisible()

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
    await openChat(page, { width: 1440, height: 900 }, BUSY)
    await expect(docked(page, 'rail')).toBeVisible()

    await toggle(page, 'rail').focus()
    await page.keyboard.press('Enter')
    await expect(docked(page, 'rail')).toHaveCount(0)
    await expect(toggle(page, 'rail')).toBeFocused()
    await expect(toggle(page, 'rail')).toHaveAttribute('aria-label', BUSY_LABEL)

    await page.keyboard.press('Enter')
    await expect(docked(page, 'rail')).toBeVisible()
    await expect(toggle(page, 'rail')).toBeFocused()
  })

  test('at 1440 a slot closed with the pointer from its own button leaves focus on its toggle and no tooltip, and closed from the keyboard the toggle\'s tooltip (WCAG 1.4.13, JF-823)', async ({ page }) => {
    await openChat(page, { width: 1440, height: 900 }, BUSY)
    await expect(docked(page, 'outline')).toBeVisible()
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
    await openChat(page, { width: 1024, height: 768 }, BUSY)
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

  test('at 1024 a rail whose reads answer 300 ms after the outline\'s counts as the same load and docks first (all-panels)', async ({ page }) => {
    // 300 ms after its own request, so well inside the 1 s window the first reports open, however slowly the test runs.
    await openChat(page, { width: 1024, height: 768 }, { ...BUSY, slowMs: { 'queue': 300, 'background-work': 300 } })

    await expect(docked(page, 'rail')).toBeVisible()
    expect((await box(docked(page, 'rail'))).width).toBe(288)
    await expect(docked(page, 'outline')).toHaveCount(0)
    await expect(toggle(page, 'outline')).toHaveAttribute('aria-label', 'Show outline')
  })

  test('at 1024 a rail whose reads answer after the load is a newcomer: the docked outline keeps its place, and the rail waits behind its badged toggle without taking focus (dock-newcomer)', async ({ page }) => {
    const server = await openChat(page, { width: 1024, height: 768 }, { ...BUSY, held: ['queue', 'background-work'] })
    // Held for the rail's word, the outline docks only as the 1 s load window closes.
    await expect(docked(page, 'outline')).toBeVisible()
    const input = page.locator('#chat-message-input')
    await input.focus()

    server.answer('queue')
    server.answer('background-work')

    await expect(toggle(page, 'rail')).toHaveAttribute('aria-label', BUSY_LABEL)
    await expect(docked(page, 'rail')).toHaveCount(0)
    await expect(overlay(page, 'rail')).toHaveCount(0)
    expect((await box(docked(page, 'outline'))).width).toBe(256)
    await expect(input).toBeFocused()
  })

  test('an overlay\'s heading, focused from the keyboard, paints its 2 px focus ring', async ({ page }) => {
    await openChat(page, { width: 1024, height: 768 }, BUSY)
    await expect(docked(page, 'rail')).toBeVisible()
    await toggle(page, 'outline').press('Enter')
    const heading = page.locator('#chat-outline-title-overlay')
    await expect(heading).toBeFocused()

    expect(await heading.evaluate((el) => {
      const style = getComputedStyle(el)
      return { focusVisible: el.matches(':focus-visible'), outline: `${style.outlineStyle} ${style.outlineWidth}` }
    })).toEqual({ focusVisible: true, outline: 'solid 2px' })
  })

  test('focus inside the docked rail moves to its toggle when the rail empties by itself (WCAG 2.4.3)', async ({ page }) => {
    const server = await openConversation(page, SHORT_ID, { width: 1440, height: 900 }, { waiting: 2 })
    await expect(docked(page, 'rail')).toBeVisible()
    await page.locator('#chat-rail-title').focus()

    // Another tab cancels both requests; the Queue's read on the conversation stream's queue cue finds none.
    server.state.waiting = 0
    server.state.clears = 2
    server.cue(SHORT_ID, 'queue')

    await expect(docked(page, 'rail')).toHaveCount(0)
    await expect(toggle(page, 'rail')).toBeFocused()
    await expect(toggle(page, 'rail')).toHaveAttribute('aria-label', 'Show activity')
  })

  test('focus inside the docked outline moves to its toggle as narrower windows slim it and then leave it no room', async ({ page }) => {
    // At 1440 both fit, so whichever arrives first docks first, and a narrower window keeps the first one's dock: the
    // outline slims only beside a rail that was there before it. In so tall a window the transcript is under three
    // screens, so the outline waits for its read.
    const server = await openChat(page, { width: 1440, height: 3000 }, { ...BUSY, held: ['outline'] })
    await expect(docked(page, 'rail')).toBeVisible()
    server.answer('outline')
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
    const server = await openConversation(page, SHORT_ID, { width: 390, height: 844 })
    await expect(toggle(page, 'rail')).toBeVisible()
    // The load window closes 1 s after the first report, the outline's report of nothing included.
    await page.waitForTimeout(SETTLE_MS + 200)
    await expect(toggle(page, 'outline')).toHaveCount(0)

    // Turns another tab ran meanwhile saved 22 more prompts, which the outline's read as the event stream connects finds.
    server.state.transcripts[SHORT_ID] = exchanges(24)
    await server.publish('conversation.outline', SHORT_ID)

    await expect(page.locator('[data-testid="chat-outline-dot"]')).toBeVisible()
    await expect(toggle(page, 'outline')).toHaveAttribute('aria-label', 'Show outline, updated')
  })

  test('at 1024 with the nav collapsed the outline slims to 48 beside the 288 rail, and Expand opens it (§10.3)', async ({ page }) => {
    await openChat(page, { width: 1024, height: 768 }, BUSY)
    await expect(docked(page, 'rail')).toBeVisible()
    await page.getByTitle('Collapse sidebar').click()
    await expect.poll(async () => (await box(shellRoot(page))).width).toBe(968)
    await expect.poll(async () => (await box(docked(page, 'outline'))).width).toBe(48)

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
    await openChat(page, { width: 1024, height: 768 }, BUSY)
    await expect(docked(page, 'rail')).toBeVisible()
    await page.getByTitle('Collapse sidebar').click()
    await expect.poll(async () => (await box(shellRoot(page))).width).toBe(968)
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
    await openChat(page, { width: 1024, height: 768 }, BUSY)
    await expect(docked(page, 'rail')).toBeVisible()
    await page.emulateMedia({ reducedMotion: 'no-preference' })
    await page.getByTitle('Collapse sidebar').click()
    await expect.poll(async () => (await box(shellRoot(page))).width).toBe(968)
    await expect.poll(async () => (await box(docked(page, 'outline'))).width).toBe(48)
    const slim = await box(docked(page, 'outline'))

    // Frozen where the slide starts: the outline sits a full width left of the host, over the slim column. Frozen before
    // the click, because on a busy machine the click returns after the 200 ms slide has ended.
    const cdp = await page.context().newCDPSession(page)
    await cdp.send('Animation.enable')
    await cdp.send('Animation.setPlaybackRate', { playbackRate: 0 })
    await page.locator('#chat-outline-expand').click()
    // Tailwind's translate utilities set the `translate` property, not `transform`.
    await page.waitForFunction(() => document.getAnimations().some(a => (a as CSSTransition).transitionProperty === 'translate'))
    const at = await page.evaluate(({ x, y }) => {
      const el = document.elementFromPoint(x, y)
      return el?.closest('[id]')?.id ?? el?.tagName
    }, { x: slim.left + slim.width / 2, y: slim.top + slim.height / 2 })

    expect(at).toBe('chat-outline-panel')
  })

  test('at 390 each slot opens as a drawer over the transcript only, one at a time, and closes back to its opener (§10.4, §10.5)', async ({ page }) => {
    await openChat(page, { width: 390, height: 844 }, BUSY)
    await expect(toggle(page, 'rail')).toHaveAttribute('aria-label', BUSY_LABEL)
    await expect(toggle(page, 'outline')).toBeVisible()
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
    await openChat(page, { width: 390, height: 844 }, BUSY)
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
    await openChat(page, { width: 390, height: 844 }, BUSY)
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
    await openChat(page, { width: 360, height: 800 }, BUSY)
    await toggle(page, 'rail').click()
    await expectOpen(overlay(page, 'rail'))
    expect(await drawerWidth()).toBe(306)

    await page.setViewportSize({ width: 377, height: 800 })
    await expect.poll(drawerWidth).toBe(320)
  })

  test('focus entering the transcript an overlay covers closes it, leaving focus there', async ({ page }) => {
    await openChat(page, { width: 390, height: 844 }, BUSY)
    await toggle(page, 'rail').click()
    await expect(overlay(page, 'rail')).toBeVisible()

    await page.locator('[data-testid="chat-messages-scroll"]').focus()

    await expect(overlay(page, 'rail')).toHaveCount(0)
    await expect(page.locator('[data-testid="chat-messages-scroll"]')).toBeFocused()
  })

  test('at 1024×600 the host is under 200 px, so the outline runs on over the docked question to the composer\'s top as a sheet (§10.14)', async ({ page }) => {
    await openChat(page, { width: 1024, height: 600 }, BUSY)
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
    await openConversation(page, PLAIN_ID, { width: 390, height: 400 })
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

  for (const { slot, size, setup, already, arrive } of midSession) {
    test(`at ${size.width} the ${slot} docking mid-session leaves a reader at the bottom at the bottom (§4 keepViewport)`, async ({ page }) => {
      const server = await openConversation(page, LONG_ID, size, setup)
      if (already) await expect(docked(page, already)).toBeVisible()
      const start = await readerPlace(page)
      expect(start.fromBottom).toBe(0)

      await arrive(server)
      await expect(docked(page, slot)).toBeVisible()

      await expect.poll(async () => (await readerPlace(page)).height, 'the rewrapped transcript').toBeGreaterThan(start.height)
      expect((await readerPlace(page)).fromBottom).toBe(0)
    })

    test(`at ${size.width} the ${slot} docking mid-session keeps the first message in view at its offset for a reader mid-transcript (§4 keepViewport)`, async ({ page }) => {
      const server = await openConversation(page, LONG_ID, size, setup)
      if (already) await expect(docked(page, already)).toBeVisible()
      const view = await box(scroller(page))
      await page.mouse.move(view.left + view.width / 2, view.top + view.height / 2)
      await page.mouse.wheel(0, -1000)
      const start = await readerPlace(page)
      expect(start.fromBottom, 'the wheel took the reader up the transcript').toBeGreaterThan(500)

      await arrive(server)
      await expect(docked(page, slot)).toBeVisible()

      await expect.poll(async () => (await readerPlace(page)).height, 'the rewrapped transcript').toBeGreaterThan(start.height)
      const end = await readerPlace(page)
      expect({ first: end.first, offset: end.offset }).toEqual({ first: start.first, offset: start.offset })
    })
  }
})
