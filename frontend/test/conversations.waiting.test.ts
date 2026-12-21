import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type DOMWrapper } from '@vue/test-utils'
import { getQuery, setResponseStatus, type H3Event } from 'h3'
import Conversations from '~/pages/conversations/index.vue'
import type { Conversation, ConversationGroup } from '~/types/api'
import { clock } from './self-edit-fixtures'

/**
 * The "waiting for you" mark (JF-715, mockup M5): a conversation where a self-edit request or an MCP server's form waits
 * on the operator carries it on its row wherever the page lists it, the heading of the section holding it counts it, and
 * a polite status says when a row gains or loses it while the page is open. The page reads every section again on the
 * four question events and trusts the rows the server answers, so a fresh load draws the mark from the server's state.
 */

const bus = vi.hoisted(() => ({
  handlers: [] as Array<{ type: string, handler: (data: unknown, type: string) => void }>,
}))
vi.mock('~/composables/useEventBus', () => ({
  useEventBus: () => {
    const on = (type: string, handler: (data: unknown, type: string) => void) => {
      bus.handlers.push({ type, handler })
    }
    return { on, off: () => {}, onEvent: on, onOpen: () => {} }
  },
}))
function emitBus(type: string, data: unknown) {
  for (const entry of bus.handlers) {
    if (entry.type === type) entry.handler(data, type)
  }
}

const NOW = new Date('2026-12-21T09:01:05Z')
// As the server writes them: Instant.toString, the soonest deadline among the conversation's questions.
const UNTIL = '2026-12-21T09:05:00Z'
const LATER = '2026-12-21T09:10:00Z'

const row = (id: number, preview: string | null, extra: Partial<Conversation> = {}): Conversation => ({
  id, agentId: 1, agentName: 'main', channelType: 'web', peerId: 'admin', messageCount: 2, preview,
  createdAt: '2026-12-21T08:00:00Z', updatedAt: '2026-12-21T08:30:00Z', backgroundGoing: 0, ...extra,
})
const runningRow = (id: number, preview: string | null, extra: Partial<Conversation> = {}): Conversation =>
  row(id, preview, { running: true, runningSince: '2026-12-21T09:00:00Z', ...extra })
const waiting = (count: number, until: string | null = UNTIL): Partial<Conversation> =>
  until ? { questionsWaiting: count, waitingUntil: until } : { questionsWaiting: count }

/**
 * What the server holds. `running` answers active=true, `unlinkedActive` active=true&linked=false, and `pages` the paged
 * list by offset, its total in x-total-count. `groupsDown` answers the groups route with a 500, and while `holding` each
 * list request waits in `held` until the test releases it.
 */
let server: {
  running: Conversation[]
  unlinkedActive: Conversation[]
  pinned: Conversation[]
  pages: Record<string, Conversation[]>
  total: number
  groups: ConversationGroup[]
  groupsDown: boolean
  holding: boolean
  held: Array<{ query: Record<string, unknown>, release: () => void }>
}
let queries: Array<Record<string, unknown>>

registerEndpoint('/api/agents', () => [
  { id: 1, name: 'main', enabled: true, isMain: true, modelProvider: 'openrouter', modelId: 'gpt-4.1' },
])
// The auth middleware reads a 200 here as signed in; without it a route option lands on /login.
registerEndpoint('/api/config', () => ({ entries: [] }))
registerEndpoint('/api/conversations/tags', () => [])
registerEndpoint('/api/conversations/groups', (event: H3Event) => {
  if (!server.groupsDown) return server.groups
  setResponseStatus(event, 500)
  return { code: 'internal_error', message: 'Database unavailable', template: null }
})
registerEndpoint('/api/conversations', {
  method: 'GET',
  handler: async (event: H3Event) => {
    const query = { ...getQuery(event) }
    queries.push(query)
    if (server.holding) await new Promise<void>(release => server.held.push({ query, release }))
    // The name and starred filters, as the server narrows each section by them.
    const narrowed = (rows: Conversation[]) => rows.filter(c => (!query.name || c.preview?.includes(String(query.name)))
      && (query.starred === undefined || String(c.starred ?? false) === query.starred))
    if (query.active === 'true') return narrowed(query.linked === 'false' ? server.unlinkedActive : server.running)
    if (query.pinned === 'true') return narrowed(server.pinned)
    event.node.res.setHeader('x-total-count', String(server.total))
    return narrowed(server.pages[String(query.offset)] ?? [])
  },
})

beforeEach(() => {
  bus.handlers.length = 0
  server = { running: [], unlinkedActive: [], pinned: [], pages: {}, total: 0, groups: [], groupsDown: false, holding: false, held: [] }
  queries = []
  // Date alone, so the Running badge's elapsed time is exact while the page's timers still run.
  vi.useFakeTimers({ toFake: ['Date'], now: NOW })
})
afterEach(() => {
  // A jsdom timer armed on a fake clock and dropped with it never fires again in this file.
  vi.runOnlyPendingTimers()
  vi.useRealTimers()
})

/**
 * From here the page's timers run on the test's clock too, so a test steps past the status's rewrite rather than sleeping
 * through it; vi.waitFor moves that clock as it polls.
 */
function holdTimers() {
  vi.useFakeTimers({ toFake: ['Date', 'setTimeout', 'clearTimeout'], now: Date.now() })
}

async function mountPage(route = '/conversations') {
  const page = await mountSuspended(Conversations, { route })
  await flushPromises()
  return page
}

type Page = Awaited<ReturnType<typeof mountPage>>

/** Each row's name and its badges in the order drawn, in every table under `selector`. */
function rows(page: Page, selector: string): string[] {
  return page.findAll(`${selector} tbody tr`).filter((tr: DOMWrapper<Element>) => tr.find('[data-testid="conversation-title"]').exists())
    .map((tr: DOMWrapper<Element>) => {
      const name = tr.find('[data-testid="conversation-title"]').text()
      const badges = tr.findAll('[data-testid="waiting-badge"], [data-testid="running-badge"], [data-testid="background-badge"]')
      return [name, ...badges.map((b: DOMWrapper<Element>) => b.text())].join(' | ')
    })
}

/** Each row's name, in every table under `selector`. */
function titles(page: Page, selector: string): string[] {
  return page.findAll(`${selector} [data-testid="conversation-title"]`).map((t: DOMWrapper<Element>) => t.text())
}

function marks(page: Page): string[] {
  return page.findAll('[data-testid="waiting-badge"]').map((b: DOMWrapper<Element>) => b.attributes('title')!)
}

function textOf(page: Page, testid: string): string | null {
  const el = page.find(`[data-testid="${testid}"]`)
  return el.exists() ? el.text() : null
}

/** What the polite status says once its 150 ms rewrite has run. */
async function heard(page: Page, expected: string) {
  await vi.waitFor(() => expect(textOf(page, 'waiting-status')).toBe(expected))
}

/** What the polite status says once every timer the page has armed has run: a rewrite it owed has been made. */
async function statusOnceRewritten(page: Page) {
  await vi.runOnlyPendingTimersAsync()
  return textOf(page, 'waiting-status')
}

async function filterBy(page: Page, text: string) {
  const input = page.find('input[aria-label="Filter query"]')
  await input.setValue(text)
  await input.trigger('keydown', { key: 'Enter' })
}

/** A live refresh that reads every list section, settled. */
async function refreshedBy(type: string, data: unknown, sections = ['false/false', 'true/false', 'undefined/true']) {
  queries = []
  emitBus(type, data)
  await vi.waitFor(() => expect(queries.map(q => `${q.pinned}/${q.active}`).sort()).toEqual(sections))
  await flushPromises()
}

// What a screen reader reads: the text without its aria-hidden parts, spaces collapsed, no space before a comma.
function spoken(el: Element): string {
  const copy = el.cloneNode(true) as Element
  copy.querySelectorAll('[aria-hidden="true"]').forEach(n => n.remove())
  return (copy.textContent ?? '').replace(/\s+/g, ' ').replace(/ ,/g, ',').trim()
}

describe('Conversations — the mark on a waiting row', () => {
  it('gives a screen reader a pause between Running and its count', async () => {
    server.running = [runningRow(302, 'Telegram poller retry', waiting(1))]

    const page = await mountPage()

    expect(spoken(page.find('[data-testid="running-waiting"]').element.closest('h2')!)).toBe('Running, 1 waiting for you')
  })

  it('marks the conversation where a question waits, ahead of its Running badge, and counts it in Running\'s heading', async () => {
    server.running = [runningRow(301, 'Sonar findings'), runningRow(302, 'Telegram poller retry', waiting(1))]

    const page = await mountPage()

    expect(rows(page, '[data-testid="running-conversations"]')).toEqual([
      'Sonar findings | Running 1:05',
      'Telegram poller retry | Waiting for you | Running 1:05',
    ])
    expect(marks(page)).toEqual([`A question waits for your answer. Open the conversation to answer it by ${clock(UNTIL)}.`])
    expect(page.find('h2 [data-testid="running-waiting"]').text()).toBe('1 waiting for you')
    expect(page.find('[data-testid="waiting-badge"] svg').attributes('aria-hidden')).toBe('true')
  })

  it('draws one mark for one question or several, and the heading counts conversations, not questions', async () => {
    server.running = [
      runningRow(302, 'Telegram poller retry', { ...waiting(2), backgroundGoing: 1 }),
      runningRow(303, 'Book the dentist', waiting(1, LATER)),
    ]

    const page = await mountPage()

    expect(rows(page, '[data-testid="running-conversations"]')).toEqual([
      'Telegram poller retry | Waiting for you | Running 1:05 | 1 in background',
      'Book the dentist | Waiting for you | Running 1:05',
    ])
    expect(marks(page)).toEqual([
      `2 questions wait for your answer. Open the conversation to answer them. One lapses at ${clock(UNTIL)}.`,
      `A question waits for your answer. Open the conversation to answer it by ${clock(LATER)}.`,
    ])
    expect(textOf(page, 'running-waiting')).toBe('2 waiting for you')
  })

  it('leaves the time out of the tooltip when the server sends no deadline', async () => {
    server.running = [runningRow(302, 'Telegram poller retry', waiting(1, null)), runningRow(303, 'Book the dentist', waiting(2, null))]

    const page = await mountPage()

    expect(marks(page)).toEqual([
      'A question waits for your answer. Open the conversation to answer it.',
      '2 questions wait for your answer. Open the conversation to answer them.',
    ])
  })

  it('shows no mark and no heading count while no question waits, the count absent or 0', async () => {
    server.running = [runningRow(301, 'Sonar findings'), runningRow(302, 'Telegram poller retry', { questionsWaiting: 0 })]

    const page = await mountPage()

    expect(rows(page, '[data-testid="running-conversations"]')).toEqual(['Sonar findings | Running 1:05', 'Telegram poller retry | Running 1:05'])
    expect(textOf(page, 'running-waiting')).toBeNull()
  })

  it('draws the mark from the server\'s rows on a fresh load, as after a reload, and says nothing', async () => {
    server.running = [runningRow(302, 'Telegram poller retry', waiting(1))]
    holdTimers()

    const page = await mountPage()

    expect(rows(page, '[data-testid="running-conversations"]')).toEqual(['Telegram poller retry | Waiting for you | Running 1:05'])
    expect(await statusOnceRewritten(page)).toBe('')
    expect(page.find('[data-testid="waiting-status"]').attributes('role')).toBe('status')
  })
})

describe('Conversations — following questions as they are asked and closed', () => {
  it.each([
    ['a self-edit request', 'codingrun.jclawedit'],
    ['an MCP server\'s form', 'mcp.elicitation'],
  ])('marks the row when %s is asked, says so, and takes the mark away when it is declined', async (_kind, asked) => {
    server.running = [runningRow(301, 'Sonar findings'), runningRow(302, 'Telegram poller retry')]
    const page = await mountPage()

    server.running = [runningRow(301, 'Sonar findings'), runningRow(302, 'Telegram poller retry', waiting(1))]
    await refreshedBy(asked, { conversationId: 302 })

    expect(rows(page, '[data-testid="running-conversations"]')).toEqual([
      'Sonar findings | Running 1:05',
      'Telegram poller retry | Waiting for you | Running 1:05',
    ])
    expect(textOf(page, 'running-waiting')).toBe('1 waiting for you')
    await heard(page, 'A question waits for you in “Telegram poller retry”.')

    server.running = [runningRow(301, 'Sonar findings'), runningRow(302, 'Telegram poller retry')]
    await refreshedBy(`${asked}.closed`, { conversationId: 302 })

    expect(rows(page, '[data-testid="running-conversations"]')).toEqual(['Sonar findings | Running 1:05', 'Telegram poller retry | Running 1:05'])
    expect(textOf(page, 'running-waiting')).toBeNull()
    await heard(page, '“Telegram poller retry” no longer waits for you.')
  })

  it('takes the mark away when the turn is stopped, as the row leaves Running for All conversations', async () => {
    server.running = [runningRow(301, 'Sonar findings'), runningRow(302, 'Telegram poller retry', waiting(1))]
    const page = await mountPage()

    server.running = [runningRow(301, 'Sonar findings')]
    server.pages = { 0: [row(302, 'Telegram poller retry')] }
    server.total = 1
    await refreshedBy('conversation.busy', { conversationId: 302, busy: false })

    expect(rows(page, '[data-testid="conversation-list"]')).toEqual(['Telegram poller retry'])
    expect(marks(page)).toEqual([])
    await heard(page, '“Telegram poller retry” no longer waits for you.')
  })

  it('says every change one refresh read in one message, and nothing for a refresh that changed no mark', async () => {
    server.running = [runningRow(302, 'Telegram poller retry', waiting(1)), runningRow(303, 'Book the dentist'), runningRow(304, null)]
    const page = await mountPage()

    server.running = [runningRow(302, 'Telegram poller retry'), runningRow(303, 'Book the dentist', waiting(1)), runningRow(304, null, waiting(1))]
    await refreshedBy('mcp.elicitation', { conversationId: 303 })
    await heard(page, '“Telegram poller retry” no longer waits for you. A question waits for you in “Book the dentist”. '
    + 'A question waits for you in “Untitled”.')
    holdTimers()
    // The same words written again would leave the same text, but emptying and rewriting the region reads them again.
    const status = page.find('[data-testid="waiting-status"]').element
    const written: string[] = []
    const writes = new MutationObserver(() => written.push(status.textContent ?? ''))
    writes.observe(status, { childList: true, characterData: true, subtree: true })

    await refreshedBy('conversation.busy', { conversationId: 301, busy: true })

    expect(await statusOnceRewritten(page)).toBe('“Telegram poller retry” no longer waits for you. A question waits for you in '
      + '“Book the dentist”. A question waits for you in “Untitled”.')
    await flushPromises()
    writes.disconnect()
    expect(written).toEqual([])
  })

  it('says nothing when a filter hides a waiting row, nor at the next refresh, which finds it still waiting', async () => {
    server.running = [runningRow(302, 'Telegram poller retry', waiting(1)), runningRow(303, 'Book the dentist')]
    const page = await mountPage()
    holdTimers()

    await filterBy(page, 'name:dentist')
    await vi.waitFor(() => expect(titles(page, '[data-testid="running-conversations"]')).toEqual(['Book the dentist']))
    expect(await statusOnceRewritten(page)).toBe('')
    await refreshedBy('conversation.busy', { conversationId: 303, busy: true })

    expect(await statusOnceRewritten(page)).toBe('')
  })

  it('says nothing when a filter is applied as a live refresh is about to read, the filter\'s reads landing first', async () => {
    server.running = [runningRow(302, 'Telegram poller retry', waiting(1)), runningRow(303, 'Book the dentist')]
    const page = await mountPage()
    server.holding = true

    emitBus('conversation.busy', { conversationId: 303, busy: true })
    await filterBy(page, 'name:dentist')
    await vi.waitFor(() => expect(server.held).toHaveLength(3))
    // The refresh reads after its 300 ms wait, overtaking the filter's three reads.
    await vi.waitFor(() => expect(server.held).toHaveLength(6))
    holdTimers()
    for (const read of server.held.splice(0, 3)) read.release()
    await flushPromises()
    // Each of the refresh's reads answers a row of its own, so the page shows when all three have landed.
    server.pinned = [row(306, 'Pinned dentist note', { pinned: true })]
    server.pages = { 0: [row(307, 'Old dentist invoices')] }
    for (const read of server.held.splice(0)) read.release()
    await vi.waitFor(() => expect([
      titles(page, '[data-testid="running-conversations"]'),
      titles(page, '[data-testid="pinned-conversations"]'),
      titles(page, '[data-testid="conversation-list"]'),
    ]).toEqual([['Book the dentist'], ['Pinned dentist note'], ['Old dentist invoices']]))
    server.holding = false

    expect(await statusOnceRewritten(page)).toBe('')
    await refreshedBy('conversation.busy', { conversationId: 303, busy: false })
    expect(await statusOnceRewritten(page)).toBe('')
  })

  function releaseHeld(which: (query: Record<string, unknown>) => boolean) {
    const read = server.held.find(r => which(r.query))!
    server.held.splice(server.held.indexOf(read), 1)
    read.release()
  }

  // A question waits only on a running turn, so its row is in Running, never on a page of All conversations.
  it.each([
    ['its Running read lands, then the turned page\'s, then its others', 'running'],
    ['its page read lands before the turn, its others after the turned page\'s', 'page'],
    ['the turned page\'s read lands before any of its own', 'turned'],
  ] as const)('says a question asked as a live refresh reads when the operator turns the page meanwhile: %s',
    async (_order, first) => {
      server.running = [runningRow(302, 'Telegram poller retry'), runningRow(303, 'Book the dentist')]
      server.pages = { 0: [row(401, 'Invoices')], 20: [row(380, 'Older chat')] }
      server.total = 41
      const page = await mountPage()
      const list = () => titles(page, '[data-testid="conversation-list"]')
      server.holding = true

      server.running = [runningRow(302, 'Telegram poller retry', waiting(1)), runningRow(303, 'Book the dentist')]
      server.pages[0] = [row(402, 'Fresh chat'), row(401, 'Invoices')]
      emitBus('mcp.elicitation', { conversationId: 302 })
      await vi.waitFor(() => expect(server.held).toHaveLength(3))
      holdTimers()
      if (first === 'page') {
        releaseHeld(q => q.offset === '0')
        await vi.waitFor(() => expect(list()).toEqual(['Fresh chat', 'Invoices']))
      }
      await page.findAll('button').find(b => b.text() === 'Next')!.trigger('click')
      await vi.waitFor(() => expect(server.held.map(r => r.query.offset)).toContain('20'))
      if (first === 'running') {
        releaseHeld(q => q.active === 'true')
        await vi.waitFor(() => expect(marks(page)).toHaveLength(1))
      }
      releaseHeld(q => q.offset === '20')
      await vi.waitFor(() => expect(list()).toEqual(['Older chat']))
      server.holding = false
      for (const read of server.held.splice(0)) read.release()

      await heard(page, 'A question waits for you in “Telegram poller retry”.')
      expect(list()).toEqual(['Older chat'])
      expect(marks(page)).toEqual([`A question waits for your answer. Open the conversation to answer it by ${clock(UNTIL)}.`])
      server.running = [runningRow(302, 'Telegram poller retry'), runningRow(303, 'Book the dentist')]
      await refreshedBy('mcp.elicitation.closed', { conversationId: 302 })
      await heard(page, '“Telegram poller retry” no longer waits for you.')
    })

  it('says nothing at a star\'s reload that reads a question asked meanwhile, and says it at the refresh its event brings',
    async () => {
      server.running = [runningRow(302, 'Telegram poller retry'), runningRow(303, 'Book the dentist')]
      registerEndpoint('/api/conversations/303/star', { method: 'PUT', handler: () => ({ starred: true }) })
      const page = await mountPage()
      holdTimers()

      server.running = [runningRow(302, 'Telegram poller retry', waiting(1)), runningRow(303, 'Book the dentist', { starred: true })]
      await page.findAll('[data-testid="running-conversations"] [data-testid="star-toggle"]')[1]!.trigger('click')
      await vi.waitFor(() => expect(marks(page)).toHaveLength(1))

      expect(await statusOnceRewritten(page)).toBe('')
      await refreshedBy('mcp.elicitation', { conversationId: 302 })
      expect(await statusOnceRewritten(page)).toBe('A question waits for you in “Telegram poller retry”.')
    })

  it('says a question asked while a live refresh reads, when a star\'s reload overtakes that refresh', async () => {
    server.running = [runningRow(302, 'Telegram poller retry'), runningRow(303, 'Book the dentist')]
    registerEndpoint('/api/conversations/303/star', { method: 'PUT', handler: () => ({ starred: true }) })
    const page = await mountPage()
    server.holding = true

    server.running = [runningRow(302, 'Telegram poller retry', waiting(1)), runningRow(303, 'Book the dentist')]
    emitBus('mcp.elicitation', { conversationId: 302 })
    await vi.waitFor(() => expect(server.held).toHaveLength(3))
    server.running = [runningRow(302, 'Telegram poller retry', waiting(1)), runningRow(303, 'Book the dentist', { starred: true })]
    await page.findAll('[data-testid="running-conversations"] [data-testid="star-toggle"]')[1]!.trigger('click')
    await vi.waitFor(() => expect(server.held).toHaveLength(6))
    holdTimers()
    server.holding = false
    for (const read of server.held.splice(0)) read.release()
    await vi.waitFor(() => expect(marks(page)).toHaveLength(1))

    expect(await statusOnceRewritten(page)).toBe('A question waits for you in “Telegram poller retry”.')
  })

  it('says nothing when unstarring a waiting row takes it out of a starred filter, nor of a later refresh', async () => {
    server.running = [
      runningRow(302, 'Telegram poller retry', { ...waiting(1), starred: true }),
      runningRow(303, 'Book the dentist', { starred: true }),
    ]
    registerEndpoint('/api/conversations/302/star', { method: 'DELETE', handler: () => ({ starred: false }) })
    const page = await mountPage()
    holdTimers()
    await filterBy(page, 'starred:true')
    await vi.waitFor(() => expect(queries.some(q => q.starred === 'true')).toBe(true))
    await flushPromises()

    server.running = [runningRow(302, 'Telegram poller retry', waiting(1)), runningRow(303, 'Book the dentist', { starred: true })]
    await page.findAll('[data-testid="running-conversations"] [data-testid="star-toggle"]')[0]!.trigger('click')
    await vi.waitFor(() => expect(titles(page, '[data-testid="running-conversations"]')).toEqual(['Book the dentist']))

    expect(await statusOnceRewritten(page)).toBe('')
    await refreshedBy('conversation.busy', { conversationId: 303, busy: true })
    expect(await statusOnceRewritten(page)).toBe('')
  })

  async function starredOnly(running: Conversation[]) {
    server.running = running
    for (const id of [302, 303]) {
      registerEndpoint(`/api/conversations/${id}/star`, { method: 'DELETE', handler: () => ({ starred: false }) })
    }
    const page = await mountPage()
    await filterBy(page, 'starred:true')
    await vi.waitFor(() => expect(queries.some(q => q.starred === 'true')).toBe(true))
    await flushPromises()
    return page
  }

  const starToggle = (page: Page, title: string) => page.findAll('[data-testid="running-conversations"] tbody tr')
    .find((tr: DOMWrapper<Element>) => tr.find('[data-testid="conversation-title"]').text() === title)!
    .find('[data-testid="star-toggle"]')
  const unstar = (page: Page, title: string) => starToggle(page, title).trigger('click')

  /** Stars Running's waiting row 302 with no filter on, so the star moves it nowhere, and waits for the reload. */
  async function starredWhileWaiting() {
    server.running = [runningRow(302, 'Telegram poller retry', waiting(1)), runningRow(303, 'Book the dentist')]
    registerEndpoint('/api/conversations/302/star', { method: 'PUT', handler: () => ({ starred: true }) })
    const page = await mountPage()
    server.running = [runningRow(302, 'Telegram poller retry', { ...waiting(1), starred: true }), runningRow(303, 'Book the dentist')]
    await starToggle(page, 'Telegram poller retry').trigger('click')
    await vi.waitFor(() => expect(starToggle(page, 'Telegram poller retry').attributes('aria-pressed')).toBe('true'))
    return page
  }

  it('says when a row starred while it waits stops waiting, as the refresh still reads the row', async () => {
    const page = await starredWhileWaiting()

    server.running = [runningRow(302, 'Telegram poller retry', { starred: true }), runningRow(303, 'Book the dentist')]
    await refreshedBy('mcp.elicitation.closed', { conversationId: 302 })

    await heard(page, '“Telegram poller retry” no longer waits for you.')
  })

  it('says when a row starred while it waits is deleted with its question, once a live refresh has taken the set since',
    async () => {
      const page = await starredWhileWaiting()
      holdTimers()
      await refreshedBy('conversation.busy', { conversationId: 303, busy: true })
      expect(await statusOnceRewritten(page)).toBe('')

      server.running = [runningRow(303, 'Book the dentist')]
      await refreshedBy('mcp.elicitation.closed', { conversationId: 302 })

      await heard(page, '“Telegram poller retry” no longer waits for you.')
    })

  it('says nothing when a live refresh overtakes the reload that follows unstarring a waiting row out of a starred filter',
    async () => {
      const page = await starredOnly([
        runningRow(302, 'Telegram poller retry', { ...waiting(1), starred: true }),
        runningRow(303, 'Book the dentist', { starred: true }),
      ])
      server.running = [runningRow(302, 'Telegram poller retry', waiting(1)), runningRow(303, 'Book the dentist', { starred: true })]
      server.holding = true

      await unstar(page, 'Telegram poller retry')
      await vi.waitFor(() => expect(server.held).toHaveLength(3))
      emitBus('conversation.busy', { conversationId: 999, busy: true })
      await vi.waitFor(() => expect(server.held).toHaveLength(6))
      holdTimers()
      server.holding = false
      for (const read of server.held.splice(0)) read.release()
      await vi.waitFor(() => expect(titles(page, '[data-testid="running-conversations"]')).toEqual(['Book the dentist']))

      expect(await statusOnceRewritten(page)).toBe('')
      await refreshedBy('conversation.busy', { conversationId: 303, busy: false })
      expect(await statusOnceRewritten(page)).toBe('')
    })

  it('says nothing when two waiting rows are unstarred out of a starred filter, the second reload overtaking the first',
    async () => {
      const page = await starredOnly([
        runningRow(302, 'Telegram poller retry', { ...waiting(1), starred: true }),
        runningRow(303, 'Book the dentist', { ...waiting(1), starred: true }),
        runningRow(304, 'Sonar findings', { starred: true }),
      ])
      server.running = [runningRow(302, 'Telegram poller retry', waiting(1)), runningRow(303, 'Book the dentist', waiting(1)),
        runningRow(304, 'Sonar findings', { starred: true })]
      server.holding = true

      await unstar(page, 'Telegram poller retry')
      await vi.waitFor(() => expect(server.held).toHaveLength(3))
      await unstar(page, 'Book the dentist')
      await vi.waitFor(() => expect(server.held).toHaveLength(6))
      holdTimers()
      server.holding = false
      for (const read of server.held.splice(0)) read.release()
      await vi.waitFor(() => expect(titles(page, '[data-testid="running-conversations"]')).toEqual(['Sonar findings']))

      expect(await statusOnceRewritten(page)).toBe('')
      await refreshedBy('conversation.busy', { conversationId: 304, busy: false })
      expect(await statusOnceRewritten(page)).toBe('')
    })
})

describe('Conversations — the Linked groups view', () => {
  const group = (label: string, conversations: Conversation[]): ConversationGroup =>
    ({ label, size: conversations.length, lastActivity: '2026-12-21T09:00:00Z', conversations })
  const release = () => group('Release checklist', [row(377, 'Release checklist'), runningRow(409, 'Sonar findings')])
  const poller = (questions: Partial<Conversation> = waiting(1)) => group('Telegram poller drops updates', [
    row(352, 'Telegram poller drops updates'), runningRow(412, 'Telegram poller retry', questions),
  ])

  function groupHeadings(page: Page): string[] {
    return page.findAll('[data-testid="conversation-group"] h2 button').map((b: DOMWrapper<Element>) =>
      [b.find('[data-testid="group-label"]').text(), b.find('[data-testid="group-waiting"]').exists()
        ? b.find('[data-testid="group-waiting"]').text()
        : '-', b.attributes('aria-expanded')].join(' | '))
  }

  it('marks the waiting member in its group and counts it on that group\'s heading, open or collapsed', async () => {
    server.groups = [release(), poller()]

    const page = await mountPage('/conversations?view=groups')

    expect(rows(page, '[data-testid="conversation-group"]')).toEqual([
      'Release checklist',
      'Sonar findings | Running 1:05',
      'Telegram poller drops updates',
      'Telegram poller retry | Waiting for you | Running 1:05',
    ])
    expect(groupHeadings(page)).toEqual(['Release checklist | - | true', 'Telegram poller drops updates | 1 waiting for you | true'])

    await page.findAll('[data-testid="conversation-group"] h2 button')[1]!.trigger('click')

    expect(rows(page, '[data-testid="conversation-group"]')).toEqual(['Release checklist', 'Sonar findings | Running 1:05'])
    expect(groupHeadings(page)).toEqual(['Release checklist | - | true', 'Telegram poller drops updates | 1 waiting for you | false'])
  })

  it('gives a screen reader a pause between each heading\'s title and its counts', async () => {
    server.groups = [release(), poller()]
    server.unlinkedActive = [runningRow(303, 'Book the dentist', waiting(1))]
    server.pages = { 0: [row(401, 'Invoices')] }
    server.total = 41

    const page = await mountPage('/conversations?view=groups')

    expect(page.findAll('[data-testid="conversation-group"] h2 button').map((b: DOMWrapper<Element>) => spoken(b.element)))
      .toEqual(['Release checklist, 2 conversations', 'Telegram poller drops updates, 1 waiting for you, 2 conversations'])
    expect(spoken(page.find('[data-testid="unlinked-waiting"]').element.closest('h2')!))
      .toBe('Not linked, 1 waiting for you, not on this page')
  })

  it('reads the unlinked active rows with the page\'s filters for Not linked\'s count, and draws no Running section', async () => {
    server.unlinkedActive = [runningRow(303, 'Book the dentist', waiting(1))]
    server.pages = { 0: [row(401, 'Invoices')] }
    server.total = 1

    const page = await mountPage('/conversations?view=groups')

    expect(queries.map(q => `${q.linked}/${q.active}/${q.limit}/${q.offset}`).sort()).toEqual(['false/true/500/undefined', 'false/undefined/20/0'])
    expect(queries.every(q => q.pinned === undefined)).toBe(true)
    expect(page.find('[data-testid="running-conversations"]').exists()).toBe(false)
    expect(marks(page)).toEqual([])
    queries = []

    const input = page.find('input[aria-label="Filter query"]')
    await input.setValue('name:dentist')
    await input.trigger('keydown', { key: 'Enter' })
    await flushPromises()

    expect(queries.filter(q => q.active === 'true').map(q => [q.name, q.linked, q.limit])).toEqual([['dentist', 'false', '500']])
    expect(page.find('[data-testid="running-conversations"]').exists()).toBe(false)
  })

  it.each([
    ['none waits', [], [row(401, 'Invoices')], null],
    ['its one waiting row is on the page', [303], [runningRow(303, 'Book the dentist', waiting(1)), row(401, 'Invoices')], '1 waiting for you'],
    ['its one waiting row is on another page', [303], [row(401, 'Invoices')], '1 waiting for you, not on this page'],
    ['one of two is on the page', [303, 305], [runningRow(303, 'Book the dentist', waiting(1)), row(401, 'Invoices')],
      '2 waiting for you, 1 not on this page'],
  ] as const)('counts Not linked\'s waiting rows on every page when %s', async (_case, waitingIds, onPage, expected) => {
    server.unlinkedActive = [303, 305].map(id => runningRow(id, `Conversation ${id}`, (waitingIds as readonly number[]).includes(id) ? waiting(1) : {}))
    server.pages = { 0: [...onPage] }
    server.total = 41

    const page = await mountPage('/conversations?view=groups')

    expect(textOf(page, 'unlinked-waiting')).toBe(expected)
    expect(page.find('h2 [data-testid="unlinked-waiting"]').exists()).toBe(expected !== null)
  })

  it('keeps Not linked\'s count and says nothing when the operator turns to a page without the waiting row', async () => {
    server.groups = [poller()]
    server.unlinkedActive = [runningRow(303, 'Book the dentist', waiting(1))]
    server.pages = { 0: [runningRow(303, 'Book the dentist', waiting(1)), row(401, 'Invoices')], 20: [row(380, 'Older chat')] }
    server.total = 41
    const page = await mountPage('/conversations?view=groups')
    expect(textOf(page, 'unlinked-waiting')).toBe('1 waiting for you')
    holdTimers()

    await page.findAll('button').find(b => b.text() === 'Next')!.trigger('click')
    await vi.waitFor(() => expect(rows(page, '[data-testid="conversation-list"]')).toEqual(['Older chat']))
    expect(await statusOnceRewritten(page)).toBe('')
    await refreshedBy('conversation.busy', { conversationId: 409, busy: true }, ['undefined/true', 'undefined/undefined'])

    expect(textOf(page, 'unlinked-waiting')).toBe('1 waiting for you, not on this page')
    expect(await statusOnceRewritten(page)).toBe('')
  })

  it('says nothing while the groups cannot be read, nor once they can and the member still waits', async () => {
    server.groups = [poller()]
    server.pages = { 0: [row(401, 'Invoices')] }
    server.total = 1
    const page = await mountPage('/conversations?view=groups')
    holdTimers()

    server.groupsDown = true
    await refreshedBy('conversation.busy', { conversationId: 409, busy: true }, ['undefined/true', 'undefined/undefined'])
    await vi.waitFor(() => expect(page.text()).toContain('Database unavailable'))

    expect(await statusOnceRewritten(page)).toBe('')

    server.groupsDown = false
    await refreshedBy('conversation.busy', { conversationId: 409, busy: false }, ['undefined/true', 'undefined/undefined'])
    await vi.waitFor(() => expect(groupHeadings(page)).toEqual(['Telegram poller drops updates | 1 waiting for you | true']))

    expect(await statusOnceRewritten(page)).toBe('')
  })

  it('says a question that closed while the groups could not be read once they can be read again', async () => {
    server.groups = [poller()]
    server.pages = { 0: [row(401, 'Invoices')] }
    server.total = 1
    const page = await mountPage('/conversations?view=groups')

    server.groupsDown = true
    await refreshedBy('conversation.busy', { conversationId: 409, busy: true }, ['undefined/true', 'undefined/undefined'])
    await vi.waitFor(() => expect(page.text()).toContain('Database unavailable'))

    server.groupsDown = false
    server.groups = [poller({})]
    await refreshedBy('codingrun.jclawedit.closed', { conversationId: 412 }, ['undefined/true', 'undefined/undefined'])

    await heard(page, '“Telegram poller retry” no longer waits for you.')
  })

  it('reads every section in silence when the page turns after a filter\'s groups read failed, and says a question asked next',
    async () => {
      server.groups = [poller({})]
      server.pages = { 0: [row(401, 'Invoices')], 20: [row(380, 'Older chat')] }
      server.total = 41
      const page = await mountPage('/conversations?view=groups')
      holdTimers()

      server.groupsDown = true
      await filterBy(page, 'starred:false')
      await vi.waitFor(() => expect(page.text()).toContain('Database unavailable'))
      server.groupsDown = false
      await page.findAll('button').find(b => b.text() === 'Next')!.trigger('click')
      await vi.waitFor(() => expect(rows(page, '[data-testid="conversation-list"]')).toEqual(['Older chat']))
      await vi.waitFor(() => expect(page.text()).not.toContain('Database unavailable'))
      expect(await statusOnceRewritten(page)).toBe('')

      server.groups = [poller()]
      await refreshedBy('codingrun.jclawedit', { conversationId: 412 }, ['undefined/true', 'undefined/undefined'])

      await heard(page, 'A question waits for you in “Telegram poller retry”.')
    })

  it('says when a waiting row on another Not linked page, or in a collapsed group, stops waiting', async () => {
    server.groups = [poller()]
    server.unlinkedActive = [runningRow(303, 'Book the dentist', waiting(1))]
    server.pages = { 0: [row(401, 'Invoices')] }
    server.total = 41
    const page = await mountPage('/conversations?view=groups')
    await page.find('[data-testid="conversation-group"] h2 button').trigger('click')

    server.groups = [poller({})]
    server.unlinkedActive = [runningRow(303, 'Book the dentist')]
    await refreshedBy('codingrun.jclawedit.closed', { conversationId: 412 }, ['undefined/true', 'undefined/undefined'])

    expect(textOf(page, 'unlinked-waiting')).toBeNull()
    expect(page.find('[data-testid="group-waiting"]').exists()).toBe(false)
    await heard(page, '“Telegram poller retry” no longer waits for you. “Book the dentist” no longer waits for you.')
  })
})
