import type { APIRequestContext, Locator, Page } from '@playwright/test'
import { test, expect, gotoPage, blockApiWrites } from './helpers'

/**
 * UAT-18 — the chat's Running work section (JF-207): the open conversation's subagent runs, coding runs, scrapes and task
 * runs in the Activity rail, each with its status, ticking time and Stop.
 *
 * Runs against the operator's live instance, so the parent conversation, its background work, the child transcripts and
 * a coding run's steps are stubbed at the route level under 990xxx ids no real row carries, and every write is answered
 * in the page. The section reads its listing again when the event bus connects and when an event names the
 * conversation, so the page's /api/events EventSource is a stand-in: each case opens it once the conversation has
 * loaded, and an event a case publishes reaches the section's handler over that open bus, as the server's does when
 * work starts or ends, never as a reconnect's read.
 *
 * The cases that count seconds install the page's clock and pause it once the page has loaded: from then on each tick
 * of the section's one-second clock is one the test ran, so a time or the ten seconds an ended row shows is exact.
 */

const PARENT = 990100
/** A conversation no stub serves: an event naming it is another conversation's news. */
const OTHER = 990199
/** Any request naming one of these ids reaches a stub or is reported, never the instance. */
const STUBBED_ID = /(^|\D)990\d{3}(\D|$)/
const NOW = '2026-12-05T07:40:00Z'
const CLOCK_START = new Date(NOW)
/** Well past any page load, so pausing there jumps forward. */
const PAUSED_AT = new Date('2026-12-05T07:41:00Z')
/** useChatBackgroundWork's ENDED_ROW_SHOWN_MS. */
const ENDED_ROW_SHOWN_MS = 10_000

type Kind = 'SUBAGENT' | 'CODING' | 'SCRAPE' | 'TASK'
type Status = 'WAITING' | 'RUNNING' | 'PAUSED' | 'COMPLETED' | 'FAILED' | 'STOPPED' | 'TIMED_OUT'
const ENDED: ReadonlySet<Status> = new Set(['COMPLETED', 'FAILED', 'STOPPED', 'TIMED_OUT'])

/** services.BackgroundWork.Item as GET /api/conversations/{id}/background-work writes it, nulls included. */
interface Work {
  kind: Kind
  id: number
  name: string
  agentName: string | null
  status: Status
  recordedStatus: string
  startedAt: string
  endedAt: string | null
  elapsedMs: number
  outcome: string | null
  stopping: boolean
  chatWaits: boolean
  thinking: boolean
  quietMs: number | null
  childConversationId: number | null
  childAgentId: number | null
  taskId: number | null
}

const work = (over: Partial<Work> & Pick<Work, 'kind' | 'id' | 'name'>): Work => ({
  agentName: 'main', status: 'RUNNING', recordedStatus: 'RUNNING', startedAt: '2026-12-05T07:39:00Z', endedAt: null,
  elapsedMs: 60_000, outcome: null, stopping: false, chatWaits: false, thinking: false, quietMs: null, childConversationId: null, childAgentId: null, taskId: null, ...over,
})

const RESEARCH = work({ kind: 'SUBAGENT', id: 990501, name: 'e2e-uat research', agentName: 'e2e-uat-child-research',
  childConversationId: 990101, childAgentId: 990601 })
const HOOK = work({ kind: 'CODING', id: 990502, name: 'e2e-uat fix the reload hook', agentName: 'e2e-uat-child-coder',
  elapsedMs: 252_000, childConversationId: 990102, childAgentId: 990602 })
const LISTINGS = work({ kind: 'SCRAPE', id: 990503, name: 'https://www.e2e-uat.test/listings?page=2', elapsedMs: 2_000 })
const DIGEST = work({ kind: 'TASK', id: 990504, name: 'e2e-uat nightly digest', elapsedMs: 21_000, taskId: 990701 })
const ALL_KINDS = [RESEARCH, HOOK, LISTINGS, DIGEST]

/** What a row shows as its name: a scrape's address without its scheme and "www." (M1-54). */
const shownName = (w: Work) => (w.kind === 'SCRAPE' ? w.name.replace(/^https:\/\/www\./, '') : w.name)

type Row = { id: number, role: 'user' | 'assistant', content: string, createdAt: string, toolCalls: null, toolResults: null }
const message = (id: number, role: Row['role'], content: string): Row =>
  ({ id, role, content, createdAt: NOW, toolCalls: null, toolResults: null })

/** A coding run's step as GET /api/subagent-runs/{id}/steps replays it. */
type Step = { seq: number, kind: string, text: string, tool: string | null }

interface Stub {
  work: Work[]
  /** Child conversations' rows, by id. */
  transcripts?: Record<number, Row[]>
  /** Coding runs' steps, by run id. */
  steps?: Record<number, Step[]>
}

/** The page's `/api/events` EventSource as the stand-in in `serve` gives it: useEventBus sets these handlers. */
type HeldBus = {
  readyState: number
  onopen: ((e: Event) => void) | null
  onmessage: ((e: MessageEvent) => void) | null
  onerror: ((e: Event) => void) | null
  close: () => void
}
type BusWindow = { e2eBus?: HeldBus }

interface Server {
  /** Requests naming a stubbed id that no stub answered. */
  unexpected: () => string[]
  /** The writes the guard answered, as `METHOD /path`. */
  writes: () => string[]
  /** The parent's background-work reads the stub has answered. */
  reads: () => number
  /** Ends `w` as the server lists it from then on. */
  end: (w: Work, status: Status, recordedStatus: string, outcome: string | null, elapsedMs: number) => void
  /** Opens the page's event bus, and resolves once the listing read its opening makes is answered. */
  connect: () => Promise<void>
  /** Writes a `conversation.background_work` event for `conversationId` to the open bus, as NotificationBus does. */
  publish: (conversationId?: number) => Promise<void>
}

// A stubbed parent owned by a real top-level agent opens normally, not as a read-only subagent transcript.
async function topLevelAgent(request: APIRequestContext): Promise<{ id: number, name: string }> {
  const res = await request.get('/api/agents')
  expect(res.ok(), 'GET /api/agents').toBeTruthy()
  const agents = await res.json() as Array<{ id: number, name: string, isMain: boolean }>
  const agent = agents.find(a => a.isMain) ?? agents[0]
  if (!agent) throw new Error('no top-level agent on this install')
  return agent
}

/** GET /messages as the server pages it: the newest page, or the rows after, before or from a cursor. */
function messagePage(rows: Row[], query: URLSearchParams): Row[] {
  const limit = Number(query.get('limit') ?? 100)
  const [after, before, offset] = ['after', 'before', 'offset'].map(cursor => query.get(cursor))
  if (after != null) return rows.filter(m => m.id > Number(after)).slice(0, limit)
  if (offset != null) return rows.slice(Number(offset), Number(offset) + limit)
  return (before == null ? rows : rows.filter(m => m.id < Number(before))).slice(-limit)
}

/** Installs the stubs and the write guard before the page opens. */
async function serve(page: Page, request: APIRequestContext, stub: Stub): Promise<Server> {
  const agent = await topLevelAgent(request)
  const listed = stub.work.map(w => ({ ...w }))
  const children = new Map(listed.flatMap(w => (w.childConversationId == null ? [] : [[w.childConversationId, w] as const])))
  const transcripts: Record<number, Row[]> = {
    [PARENT]: [message(990901, 'user', 'e2e-uat parent prompt'), message(990902, 'assistant', 'e2e-uat parent reply')],
    ...stub.transcripts,
  }
  const unexpected: string[] = []
  let reads = 0

  // ApiConversationsController's row; the server leaves out parentConversationId when null.
  const conversation = (id: number, rows: Row[]) => {
    const child = children.get(id)
    return {
      id, agentId: child ? child.childAgentId : agent.id, agentName: child ? child.agentName : agent.name,
      channelType: child ? 'subagent' : 'web', peerId: null, createdAt: NOW, updatedAt: NOW, messageCount: rows.length,
      preview: rows[0]?.content ?? null, starred: false, pinned: false, modelProviderOverride: null, modelIdOverride: null,
      thinkingModeOverride: null, compactionCount: 0, messageRowCount: rows.length,
      userPromptCount: rows.filter(m => m.role === 'user').length,
      ...(child ? { parentConversationId: PARENT } : {}),
    }
  }

  // Registered first, so consulted last: whatever names a stubbed id and no stub below answered.
  await page.route(url => url.pathname.startsWith('/api/') && STUBBED_ID.test(url.pathname + url.search), (route) => {
    const url = new URL(route.request().url())
    unexpected.push(`${route.request().method()} ${url.pathname}${url.search}`)
    return route.fulfill({ status: 404, json: { error: 'not stubbed' } })
  })

  // No event of the instance's reaches the page, and none reaches it as a reconnect: the bus opens and hears only what a
  // case writes to it.
  await page.addInitScript(() => {
    const RealEventSource = window.EventSource
    function StandIn(url: string | URL, init?: EventSourceInit) {
      if (String(url) !== '/api/events') return new RealEventSource(url, init)
      const bus: HeldBus = {
        readyState: 0, onopen: null, onmessage: null, onerror: null,
        close: () => {
          bus.readyState = 2
        },
      }
      ;(window as unknown as BusWindow).e2eBus = bus
      return bus
    }
    window.EventSource = StandIn as unknown as typeof EventSource
  })

  await page.route(url => /^\/api\/conversations\/990\d{3}(\/|$)/.test(url.pathname), (route) => {
    const url = new URL(route.request().url())
    const [, rawId, suffix] = /^\/api\/conversations\/(\d+)(\/.+)?$/.exec(url.pathname) ?? []
    const id = Number(rawId)
    const rows = transcripts[id]
    if (route.request().method() !== 'GET' || !rows) return route.fallback()
    switch (suffix) {
      case undefined: return route.fulfill({ json: conversation(id, rows) })
      case '/messages': return route.fulfill({ json: messagePage(rows, url.searchParams) })
      case '/background-work': {
        if (id === PARENT) reads++
        const own = id === PARENT ? listed : []
        return route.fulfill({ json: {
          asOf: NOW,
          running: own.filter(w => !ENDED.has(w.status)),
          ended: own.filter(w => ENDED.has(w.status)),
        } })
      }
      // ApiConversationsController.QueueStatusResponse for a conversation that runs nothing and holds no request.
      case '/queue': return route.fulfill({ json: { busy: false, queueSize: 0, stoppable: false, stopDropsQueue: false,
        clears: 0, running: null, limit: 20, channel: children.has(id) ? 'subagent' : 'web', timezone: 'UTC', pending: [] } })
      // ConversationOutline with every prompt and no topic summarized yet: two prompts are under its threshold.
      case '/outline': return route.fulfill({ json: { rows: rows.length, timezone: 'UTC', topics: [], summarizing: false,
        unavailable: null, prompts: rows.flatMap((m, i) => (m.role === 'user'
          ? [{ id: m.id, row: i + 1, createdAt: m.createdAt, receivedAt: null, line: m.content, text: m.content, attachments: [] }]
          : [])) } })
      // No turn runs, and the browser waits an hour before it opens the conversation's stream again.
      case '/stream': return route.fulfill({ status: 200, contentType: 'text/event-stream', body: 'retry: 3600000\n\n' })
      case '/btw': return route.fulfill({ json: { limit: 20, exchanges: [] } })
      case '/compactions':
      case '/deleted-attachments':
      case '/sides':
      case '/usage':
      case '/btw/usage':
        return route.fulfill({ json: [] })
      default: return route.fallback()
    }
  })

  await page.route(url => /^\/api\/subagent-runs\/990\d{3}\/steps$/.test(url.pathname), (route) => {
    const id = Number(new URL(route.request().url()).pathname.split('/')[3])
    const steps = stub.steps?.[id]
    return steps && route.request().method() === 'GET' ? route.fulfill({ json: steps }) : route.fallback()
  })

  // The conversation's own lists that other panels read by query: its MCP questions and its coding runs waiting for
  // approval, none of either.
  await page.route(url => ['/api/mcp-servers/elicitations', '/api/subagents/jclaw-edits'].includes(url.pathname), (route) => {
    const id = Number(new URL(route.request().url()).searchParams.get('conversationId'))
    return transcripts[id] && route.request().method() === 'GET' ? route.fulfill({ json: [] }) : route.fallback()
  })

  const writes = await blockApiWrites(page)
  return {
    unexpected: () => unexpected,
    writes,
    reads: () => reads,
    end: (w, status, recordedStatus, outcome, elapsedMs) => {
      const item = listed.find(l => l.kind === w.kind && l.id === w.id)
      if (!item) throw new Error(`${w.kind}#${w.id} is not listed`)
      Object.assign(item, { status, recordedStatus, outcome, elapsedMs, endedAt: NOW })
    },
    connect: async () => {
      await page.waitForFunction(() => (window as unknown as BusWindow).e2eBus != null)
      const before = reads
      await page.evaluate(() => {
        const bus = (window as unknown as BusWindow).e2eBus!
        bus.readyState = 1
        bus.onopen?.(new Event('open'))
      })
      await expect.poll(() => reads, 'the listing read as the bus opens').toBe(before + 1)
    },
    publish: async (conversationId = PARENT) => {
      const event = JSON.stringify({ type: 'conversation.background_work', data: { conversationId } })
      await page.evaluate((data) => {
        const bus = (window as unknown as BusWindow).e2eBus
        if (bus?.readyState !== 1) throw new Error('the event bus is not open')
        bus.onmessage?.(new MessageEvent('message', { data }))
      }, event)
    },
  }
}

/** Opens the parent, and its event bus once the listing read as it opens is answered, so no read is left in flight. */
async function openParent(page: Page, server: Server, size: { width: number, height: number }) {
  await page.setViewportSize(size)
  await gotoPage(page, `/chat?conversation=${PARENT}`)
  await expect(page.getByText('e2e-uat parent reply')).toBeVisible()
  await expect.poll(() => server.reads(), 'the listing read as the conversation opens').toBe(1)
  await server.connect()
}

const section = (page: Page) => page.getByTestId('chat-rail-section-background')
const rowOf = (page: Page, w: Work) => page.getByTestId(`chat-background-row-${w.kind}#${w.id}`)
const railDocked = (page: Page) => page.locator('#chat-rail-panel')
/** An ended row's time, the span after its outcome word, which carries no test id of its own. */
const endedTime = (row: Locator) => row.locator('[data-testid="chat-background-outcome-word"] + span')

/** "m:ss", as the row shows a time under an hour. */
const clockText = (seconds: number) => `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`
const secondsOf = (text: string) => text.split(':').reduce((total, part) => total * 60 + Number(part), 0)

/** Resolves once `row` has been reported to IntersectionObservers, the section's own among them, which was made first. */
async function observed(row: Locator) {
  await row.evaluate(el => new Promise<void>((resolve) => {
    const io = new IntersectionObserver(() => {
      io.disconnect()
      resolve()
    })
    io.observe(el)
  }))
}

function expectNoLeaks(server: Server, writes: string[] = []) {
  expect(server.unexpected(), 'requests about a stubbed id that no stub answered').toEqual([])
  expect(server.writes(), 'writes the guard answered').toEqual(writes)
}

test.describe('UAT-18 chat Running work section', () => {
  test('at 1440 the rail docks by itself with a subagent run, a coding run, a scrape and a task run, each with its kind, status, ticking time and Stop', async ({ page, request }) => {
    await page.clock.install({ time: CLOCK_START })
    const server = await serve(page, request, { work: ALL_KINDS })
    await openParent(page, server, { width: 1440, height: 900 })

    await expect(railDocked(page)).toBeVisible()
    await expect(page.locator('#chat-rail-panel-overlay')).toHaveCount(0)
    await expect(section(page).getByTestId('chat-rail-section-background-count')).toHaveText('4')
    await expect(page.getByTestId('chat-background-running').getByTestId('chat-background-name'))
      .toHaveText(ALL_KINDS.map(shownName))
    const kindWords: Array<[Work, string]> = [[RESEARCH, 'Subagent'], [HOOK, 'Coding run'], [LISTINGS, 'Scrape'], [DIGEST, 'Task']]
    for (const [w, kind] of kindWords) {
      const row = rowOf(page, w)
      await expect(row.getByText(kind, { exact: true })).toBeVisible()
      await expect(row.getByTestId('chat-background-status')).toHaveText('Running')
      await expect(row.getByRole('button', { name: `Stop ${shownName(w)}`, exact: true })).toBeVisible()
    }

    await page.clock.pauseAt(PAUSED_AT)
    const elapsed = (w: Work) => rowOf(page, w).getByTestId('chat-background-elapsed')
    // Each row adds the same client time to its own server figure, so one row's reading gives every row's.
    let passed = secondsOf(await elapsed(RESEARCH).innerText()) - RESEARCH.elapsedMs / 1000
    expect(passed, 'seconds since the listing was read').toBeGreaterThanOrEqual(0)
    for (const seconds of [0, 1, 59]) {
      await page.clock.runFor(seconds * 1000)
      passed += seconds
      for (const w of ALL_KINDS) await expect(elapsed(w)).toHaveText(clockText(w.elapsedMs / 1000 + passed))
    }
    expectNoLeaks(server)
  })

  test('a scrape\'s name is a tab stop whose tip gives the whole address (JF-798)', async ({ page, request }) => {
    const server = await serve(page, request, { work: [LISTINGS] })
    await openParent(page, server, { width: 1440, height: 900 })

    await rowOf(page, LISTINGS).getByTestId('chat-background-name').focus()
    await expect(page.getByTestId('chat-background-address')).toHaveText(LISTINGS.name)
    expectNoLeaks(server)
  })

  test('at 1440 a conversation with no background work leaves the rail undocked, its toggle offered', async ({ page, request }) => {
    const server = await serve(page, request, { work: [] })
    await openParent(page, server, { width: 1440, height: 900 })

    await expect(page.locator('#chat-rail-toggle')).toBeVisible()
    await expect(railDocked(page)).toHaveCount(0)
    await expect(page.locator('#chat-rail-panel-overlay')).toHaveCount(0)
    expectNoLeaks(server)
  })

  test('a Stop the write guard answers shows Stopping…, and the conversation\'s event re-reads the listing, which moves the run under Just ended with its outcome and reason, announced, while another conversation\'s event reads nothing', async ({ page, request }) => {
    const server = await serve(page, request, { work: [RESEARCH, DIGEST] })
    await openParent(page, server, { width: 1440, height: 900 })
    const row = rowOf(page, RESEARCH)
    const answered = server.reads()

    const kill = page.waitForRequest(r => r.method() === 'POST' && new URL(r.url()).pathname === `/api/subagent-runs/${RESEARCH.id}/kill`)
    await row.getByRole('button', { name: `Stop ${RESEARCH.name}`, exact: true }).click()
    expect((await kill).postDataJSON()).toEqual({ reason: 'Stopped from the chat' })
    await expect(row.getByTestId('chat-background-status')).toHaveText('Stopping…')
    // Answered before the run ends here, so only the event's read can list it ended.
    await expect.poll(() => server.reads(), 'the listing read once the kill is answered').toBe(answered + 1)
    await expect(row.getByTestId('chat-background-stop')).toHaveCount(0)
    await expect(rowOf(page, DIGEST).getByTestId('chat-background-status')).toHaveText('Running')

    server.end(RESEARCH, 'STOPPED', 'KILLED', 'Stopped from the chat', 75_000)
    const read = server.reads()
    await server.publish(OTHER)
    await server.publish()
    await expect(page.getByTestId('chat-background-running').getByTestId('chat-background-name')).toHaveText([DIGEST.name])
    const ended = page.getByTestId('chat-background-ended')
    await expect(section(page).getByRole('heading', { name: 'Just ended', exact: true })).toBeVisible()
    await expect(ended.getByTestId('chat-background-name')).toHaveText([`Subagent: ${RESEARCH.name}`])
    await expect(ended.getByTestId('chat-background-outcome-word')).toHaveText(['Stopped'])
    await expect(ended.getByTestId('chat-background-outcome')).toHaveText(['Stopped from the chat'])
    await expect(endedTime(row)).toHaveText('· 1:15')
    await expect(page.getByTestId('chat-progress-announcer')).toHaveText(`${RESEARCH.name} stopped`)
    expect(server.reads(), 'listing reads for an event naming another conversation, then one naming this one').toBe(read + 1)
    expectNoLeaks(server, [`POST /api/subagent-runs/${RESEARCH.id}/kill`])
  })

  test('a coding run\'s Stop asks first: Cancel sends nothing, and Kill run sends the kill and shows Stopping…', async ({ page, request }) => {
    const server = await serve(page, request, { work: [HOOK] })
    await openParent(page, server, { width: 1440, height: 900 })
    const row = rowOf(page, HOOK)
    const stop = row.getByRole('button', { name: `Stop ${HOOK.name}`, exact: true })
    const dialog = page.getByRole('dialog', { name: 'Kill coding run' })

    await stop.click()
    await expect(dialog).toHaveAccessibleDescription(`Stop coding run "${HOOK.name}"? The external harness will be force-terminated.`)
    await dialog.getByRole('button', { name: 'Cancel', exact: true }).click()
    await expect(dialog).toHaveCount(0)
    await expect(row.getByTestId('chat-background-status')).toHaveText('Running')
    await expect(stop).toBeFocused()
    expect(server.writes()).toEqual([])

    const answered = server.reads()
    await stop.click()
    await dialog.getByRole('button', { name: 'Kill run', exact: true }).click()
    // Stopping… shows from the click, so only a check after the kill's answer shows it stays.
    await expect.poll(() => server.reads(), 'the listing read once the kill is answered').toBe(answered + 1)
    await expect(row.getByTestId('chat-background-status')).toHaveText('Stopping…')
    await expect(row.getByTestId('chat-background-stop')).toHaveCount(0)
    expectNoLeaks(server, [`POST /api/subagent-runs/${HOOK.id}/kill`])
  })

  test('an ended row leaves after 10 s in view, and stays while the pointer is over the section', async ({ page, request }) => {
    await page.clock.install({ time: CLOCK_START })
    const server = await serve(page, request, { work: [RESEARCH, DIGEST] })
    await openParent(page, server, { width: 1440, height: 900 })
    await expect(rowOf(page, RESEARCH).getByTestId('chat-background-status')).toHaveText('Running')
    await page.clock.pauseAt(PAUSED_AT)

    server.end(RESEARCH, 'COMPLETED', 'COMPLETED', 'e2e-uat found three causes', 75_000)
    await server.publish()
    const ended = rowOf(page, RESEARCH)
    await expect(ended.getByTestId('chat-background-outcome-word')).toHaveText('Completed')
    await expect(ended.getByTestId('chat-background-outcome')).toHaveText('e2e-uat found three causes')
    await observed(ended)

    await section(page).hover()
    await page.clock.runFor(ENDED_ROW_SHOWN_MS + 5_000)
    await expect(ended).toBeVisible()

    // Outside the rail, over the conversation.
    await page.mouse.move(700, 450)
    await page.clock.runFor(ENDED_ROW_SHOWN_MS - 1_000)
    await expect(ended).toBeVisible()
    await page.clock.runFor(1_000)
    await expect(ended).toHaveCount(0)
    await expect(page.getByTestId('chat-background-ended')).toHaveCount(0)
    await expect(rowOf(page, DIGEST).getByTestId('chat-background-status')).toHaveText('Running')
    expectNoLeaks(server)
  })

  test('a subagent row expands to its child conversation\'s latest lines, a coding row to its steps, and Open full run opens the child conversation', async ({ page, request }) => {
    const server = await serve(page, request, {
      work: ALL_KINDS,
      transcripts: {
        [RESEARCH.childConversationId!]: [
          message(990911, 'user', 'e2e-uat child task'),
          message(990912, 'assistant', 'e2e-uat checked the webhook logs'),
          message(990913, 'assistant', 'e2e-uat found three causes\nThe first is the token.'),
        ],
      },
      steps: {
        [HOOK.id]: [
          { seq: 1, kind: 'tool_call', text: 'Read bin/hooks/reload-nginx.sh (completed)', tool: null },
          { seq: 2, kind: 'tool_call', text: 'Edit bin/hooks/reload-nginx.sh (in_progress)', tool: null },
          { seq: 3, kind: 'text', text: 'The hook reloads nginx only on success.', tool: null },
        ],
      },
    })
    await openParent(page, server, { width: 1440, height: 900 })
    for (const w of [LISTINGS, DIGEST]) await expect(rowOf(page, w).getByTestId('chat-background-expand')).toHaveCount(0)
    const lines = (detail: Locator) => [detail.locator('li > span:first-child'), detail.locator('li > span:last-child')] as const

    const hook = rowOf(page, HOOK)
    const showSteps = hook.getByRole('button', { name: `Show steps of ${HOOK.name}`, exact: true })
    await expect(showSteps).toHaveAttribute('aria-expanded', 'false')
    await showSteps.click()
    const steps = hook.getByTestId('chat-background-detail')
    const [stepLabels, stepTexts] = lines(steps)
    await expect(stepLabels).toHaveText(['Read', 'Edit', 'Message'])
    await expect(stepTexts).toHaveText(['bin/hooks/reload-nginx.sh', 'bin/hooks/reload-nginx.sh (in progress)',
      'The hook reloads nginx only on success.'])
    await expect(steps.getByRole('link', { name: 'Open full run' })).toHaveAttribute('href', `/chat?conversation=${HOOK.childConversationId}`)
    const hideSteps = hook.getByRole('button', { name: `Hide steps of ${HOOK.name}`, exact: true })
    await expect(hideSteps).toHaveAttribute('aria-expanded', 'true')
    await hideSteps.click()
    await expect(steps).toHaveCount(0)

    // The pointer is still on the coding row's toggle. Nothing may come between its open tip and the click on the toggle
    // above, not even a trial click, which moves the pointer too (JF-1296).
    await expect(page.getByRole('tooltip')).toHaveText('Show steps')
    // The task the subagent was given is the row's name, so its lines start at its first reply.
    const research = rowOf(page, RESEARCH)
    await research.getByRole('button', { name: `Show transcript of ${RESEARCH.name}`, exact: true }).click()
    const transcript = research.getByTestId('chat-background-detail')
    const [replyLabels, replyTexts] = lines(transcript)
    await expect(replyLabels).toHaveText(['Reply', 'Reply'])
    await expect(replyTexts).toHaveText(['e2e-uat checked the webhook logs', 'e2e-uat found three causes'])

    const open = transcript.getByRole('link', { name: 'Open full run' })
    await expect(open).toHaveAttribute('href', `/chat?conversation=${RESEARCH.childConversationId}`)
    await open.click()
    await expect(page).toHaveURL(`/chat?conversation=${RESEARCH.childConversationId}`)
    await expect(page.getByTestId('subagent-transcript-banner').locator('span', { has: page.locator('strong') }))
      .toHaveText(`Subagent transcript for ${RESEARCH.agentName}`)
    await expect(page.getByText('e2e-uat checked the webhook logs')).toBeVisible()
    expectNoLeaks(server)
  })

  test('an open toggle tip takes no click meant for its row\'s Stop or the Stop above, at the rail\'s bottom edge too, and stays open under the pointer (JF-1296)', async ({ page, request }) => {
    const runs = Array.from({ length: 14 }, (_, i) => work({ kind: 'SUBAGENT', id: 990510 + i, name: `e2e-uat run ${i + 1}`,
      childConversationId: 990110 + i, childAgentId: 990610 + i }))
    const server = await serve(page, request, { work: runs })
    await openParent(page, server, { width: 1024, height: 768 })
    const tip = page.getByRole('tooltip')
    const middle = async (target: Locator) => {
      const { x, y, width, height } = (await target.boundingBox())!
      return [x + width / 2, y + height / 2] as const
    }
    /** Opens the tip of `run`'s toggle once the rail has scrolled its foot `above` px over the rail's edge, or past it. */
    const openTip = async (run: Work, above: number) => {
      await page.mouse.move(100, 400)
      await expect(tip).toHaveCount(0)
      const toggle = rowOf(page, run).getByTestId('chat-background-expand')
      await toggle.evaluate((el, px) => new Promise<void>((resolve) => {
        const rail = el.closest('[data-testid="chat-rail"]')!
        rail.scrollTop += el.getBoundingClientRect().bottom - rail.getBoundingClientRect().bottom + px
        // Two frames on, the scroll's own event is past, which would close a tip opened before it.
        requestAnimationFrame(() => requestAnimationFrame(() => resolve()))
      }), above)
      const { x, y } = (await toggle.boundingBox())!
      await page.mouse.move(x + 12, y + 4)
      await expect(tip).toHaveText('Show transcript')
    }
    // The mouse itself, since a click on a locator that finds the tip in its way scrolls the rail, which closes the tip.
    const stop = async (run: Work) => {
      await page.mouse.click(...await middle(rowOf(page, run).getByTestId('chat-background-stop')))
      await expect(rowOf(page, run).getByTestId('chat-background-status')).toHaveText('Stopping…')
    }

    await openTip(runs[6]!, 100)
    await stop(runs[6]!)
    await openTip(runs[4]!, 100)
    await stop(runs[3]!)

    // Here the tip stands off its toggle, and the pointer crosses the gap: from near the toggle's top, then on its way up
    // past the toggle's top left corner.
    const onTip = () => middle(page.locator('[data-side]', { has: tip }))
    await openTip(runs[9]!, 0)
    await page.mouse.move(...await onTip(), { steps: 10 })
    await expect(tip).toHaveText('Show transcript')
    await openTip(runs[9]!, -12)
    const { x, y } = (await rowOf(page, runs[9]!).getByTestId('chat-background-expand').boundingBox())!
    const there = await onTip()
    await page.mouse.move(x + 8, y + 1)
    await page.mouse.move(x + 3, y - 1)
    await page.mouse.move(...there, { steps: 10 })
    await expect(tip).toHaveText('Show transcript')
    await openTip(runs[9]!, -12)
    await stop(runs[8]!)
    expectNoLeaks(server, [6, 3, 8].map(i => `POST /api/subagent-runs/${runs[i]!.id}/kill`))
  })

  test('a click on the end of a run\'s name, beside its toggle, does not expand the row while the toggle\'s tip is closed (JF-1296)', async ({ page, request }) => {
    const server = await serve(page, request, { work: [RESEARCH] })
    await openParent(page, server, { width: 1024, height: 768 })
    const toggle = rowOf(page, RESEARCH).getByTestId('chat-background-expand')
    await expect(page.getByRole('tooltip')).toHaveCount(0)
    // 20 px left of the toggle, inside the 40 px it reaches there while its tip is open. The mouse itself, since a
    // locator's click waits for whatever covers its target to go.
    const { x, y, height } = (await toggle.boundingBox())!
    await page.mouse.click(x - 20, y + height / 2)
    await expect(toggle).toHaveAttribute('aria-expanded', 'false')
    expectNoLeaks(server)
  })

  test('at 700 the rail stays closed, and its toggle carries the running count and names it', async ({ page, request }) => {
    const server = await serve(page, request, { work: ALL_KINDS })
    await openParent(page, server, { width: 700, height: 800 })
    const toggle = page.locator('#chat-rail-toggle')

    await expect(page.getByTestId('chat-rail-badge')).toHaveText('4')
    await expect(toggle).toHaveAttribute('aria-label', 'Show activity: 4 running')
    await expect(railDocked(page)).toHaveCount(0)

    await toggle.click()
    await expect(page.locator('#chat-rail-panel-overlay').getByTestId('chat-background-name')).toHaveText(ALL_KINDS.map(shownName))
    expectNoLeaks(server)
  })

  test('View all links the conversation\'s subagents, the scrapes and the tasks', async ({ page, request }) => {
    const server = await serve(page, request, { work: [RESEARCH] })
    await openParent(page, server, { width: 1440, height: 900 })
    const viewAll = page.getByTestId('chat-background-view-all')

    await expect(viewAll.getByRole('link', { name: 'Subagents', exact: true }))
      .toHaveAttribute('href', `/subagents?parentConversationId=${PARENT}`)
    await expect(viewAll.getByRole('link', { name: 'Scrapes', exact: true })).toHaveAttribute('href', '/scrapes')
    await expect(viewAll.getByRole('link', { name: 'Tasks', exact: true })).toHaveAttribute('href', '/tasks')
    expectNoLeaks(server)
  })
})
