import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type DOMWrapper } from '@vue/test-utils'
import { getQuery, type H3Event } from 'h3'
import Conversations from '~/pages/conversations/index.vue'
import type { Conversation, ConversationGroup } from '~/types/api'

/**
 * A conversation a turn is running in carries a Running badge (JF-1189), one whose background work is going an
 * "N in background" badge (JF-1193); either sits in the Running section above Pinned in the List view and nowhere below
 * it, and moves between the sections as its work starts and ends, on `conversation.busy` and
 * `conversation.background_work`.
 */

const bus = vi.hoisted(() => ({
  handlers: [] as Array<{ type: string, handler: (data: unknown, type: string) => void }>,
  opens: [] as Array<() => void>,
}))
vi.mock('~/composables/useEventBus', () => ({
  useEventBus: () => {
    const on = (type: string, handler: (data: unknown, type: string) => void) => {
      bus.handlers.push({ type, handler })
    }
    return { on, off: () => {}, onEvent: on, onOpen: (handler: () => void) => bus.opens.push(handler) }
  },
}))
function emitBus(type: string, data: unknown) {
  for (const entry of bus.handlers) {
    if (entry.type === type) entry.handler(data, type)
  }
}

const NOW = new Date('2026-12-16T04:01:05Z')

const row = (id: number, preview: string, extra: Partial<Conversation> = {}): Conversation => ({
  id, agentId: 1, agentName: 'main', channelType: 'web', peerId: 'admin', messageCount: 2, preview,
  createdAt: '2026-12-16T03:00:00Z', updatedAt: '2026-12-16T03:30:00Z', ...extra,
})
const runningRow = (id: number, preview: string, extra: Partial<Conversation> = {}): Conversation =>
  row(id, preview, { running: true, runningSince: '2026-12-16T04:00:00Z', ...extra })

/** What the server holds: each section's rows, as GET /api/conversations answers its three requests. */
let server: { list: Conversation[], pinned: Conversation[], running: Conversation[], groups: ConversationGroup[] }
let queries: Array<Record<string, unknown>>
/** While set, the paged list's read waits on it, so a test can look at the page mid-read. */
let holdList: Promise<void> | null

registerEndpoint('/api/agents', () => [
  { id: 1, name: 'main', enabled: true, isMain: true, modelProvider: 'openrouter', modelId: 'gpt-4.1' },
])
// The auth middleware reads a 200 here as signed in; without it a route option lands on /login.
registerEndpoint('/api/config', () => ({ entries: [] }))
registerEndpoint('/api/conversations/tags', () => [])
registerEndpoint('/api/conversations/groups', () => server.groups)
registerEndpoint('/api/conversations', {
  method: 'GET',
  handler: async (event: H3Event) => {
    const query = { ...getQuery(event) }
    queries.push(query)
    if (query.active === 'true') return server.running
    if (query.pinned === 'true') return server.pinned
    if (holdList) await holdList
    event.node.res.setHeader('x-total-count', String(server.list.length))
    return server.list
  },
})

beforeEach(() => {
  bus.handlers.length = 0
  bus.opens.length = 0
  server = { list: [], pinned: [], running: [], groups: [] }
  queries = []
  holdList = null
  // Date alone, so the badge's elapsed time is exact while the page's timers still run.
  vi.useFakeTimers({ toFake: ['Date'], now: NOW })
})
afterEach(() => {
  vi.useRealTimers()
})

async function mountPage(route = '/conversations') {
  const page = await mountSuspended(Conversations, { route })
  await flushPromises()
  return page
}

type Page = Awaited<ReturnType<typeof mountPage>>

/** Each row's name and the badges it has, in one section. */
function rows(page: Page, testid: string): string[] {
  const table = page.find(`[data-testid="${testid}"]`)
  if (!table.exists()) return []
  // The empty table's one row says so and names no conversation.
  return table.findAll('tbody tr').filter((tr: DOMWrapper<Element>) => tr.find('span.text-fg-primary.truncate').exists())
    .map((tr: DOMWrapper<Element>) => {
      const name = tr.find('span.text-fg-primary.truncate').text()
      const badges = tr.findAll('[data-testid="running-badge"], [data-testid="background-badge"]')
      return [name, ...badges.map((b: DOMWrapper<Element>) => b.text())].join(' | ')
    })
}

/** The page's three list reads, as `pinned/running` pairs. */
function sectionsAsked(): string[] {
  return queries.map(q => `${q.pinned}/${q.active}`).sort()
}

describe('Conversations — the Running section', () => {
  it('lists running conversations above Pinned, each with a Running badge and how long its turn has run', async () => {
    server = {
      list: [row(101, 'Invoices')],
      pinned: [row(201, 'Roadmap', { pinned: true })],
      running: [runningRow(301, 'Migration plan'), runningRow(302, 'Telegram support', { channelType: 'telegram' })],
      groups: [],
    }

    const page = await mountPage()

    expect(rows(page, 'running-conversations')).toEqual([
      'Migration plan | Running 1:05',
      'Telegram support | Running 1:05',
    ])
    expect(page.find('[data-testid="running-count"]').text()).toBe('2')
    expect(rows(page, 'pinned-conversations')).toEqual(['Roadmap'])
    expect(rows(page, 'conversation-list')).toEqual(['Invoices'])
    const html = page.html()
    expect(html.indexOf('data-testid="running-conversations"')).toBeLessThan(html.indexOf('data-testid="pinned-conversations"'))
  })

  it('asks Pinned and the paged list to leave running conversations out, and the Running section for them alone', async () => {
    await mountPage()

    expect(queries.map(q => ({ pinned: q.pinned, active: q.active, limit: q.limit, offset: q.offset }))
      .sort((a, b) => `${a.pinned}/${a.active}`.localeCompare(`${b.pinned}/${b.active}`)))
      .toEqual([
        { pinned: 'false', active: 'false', limit: '20', offset: '0' },
        { pinned: 'true', active: 'false', limit: '10', offset: undefined },
        { pinned: undefined, active: 'true', limit: '500', offset: undefined },
      ])
  })

  it('shows Running with no time for a conversation a restart\'s notice holds, which has no turn to time', async () => {
    server.running = [row(301, 'Migration plan', { running: true })]

    const page = await mountPage()

    expect(rows(page, 'running-conversations')).toEqual(['Migration plan | Running'])
  })

  it('shows the Running section, not the first-run landing, when every conversation is running', async () => {
    server.running = [runningRow(301, 'Migration plan')]

    const page = await mountPage()

    expect(page.text()).not.toContain('No conversations yet')
    expect(rows(page, 'running-conversations')).toEqual(['Migration plan | Running 1:05'])
    expect(rows(page, 'conversation-list')).toEqual([])
  })
})

describe('Conversations — background work', () => {
  it('lists a conversation whose background work is going in Running, with how many items, beside Running when a turn runs too', async () => {
    server.running = [
      runningRow(301, 'Migration plan', { backgroundGoing: 2 }),
      row(302, 'Nightly scrape', { backgroundGoing: 1 }),
    ]

    const page = await mountPage()

    expect(rows(page, 'running-conversations')).toEqual([
      'Migration plan | Running 1:05 | 2 in background',
      'Nightly scrape | 1 in background',
    ])
    expect(page.findAll('[data-testid="background-badge"]').map((b: DOMWrapper<Element>) => b.attributes('title'))).toEqual([
      '2 background jobs are still going. Chat lists them under Running work.',
      '1 background job is still going. Chat lists it under Running work.',
    ])
    expect(page.find('[data-testid="running-count"]').text()).toBe('2')
  })

  it('shows no background badge on a row whose count is 0', async () => {
    server.list = [row(101, 'Invoices', { backgroundGoing: 0 })]

    const page = await mountPage()

    expect(rows(page, 'conversation-list')).toEqual(['Invoices'])
  })

  it('moves a row into Running when background work starts in it, and out again when the work ends', async () => {
    server.list = [row(101, 'Invoices'), row(102, 'Roadmap')]
    const page = await mountPage()
    server.running = [row(101, 'Invoices', { backgroundGoing: 1 })]
    server.list = [row(102, 'Roadmap')]

    emitBus('conversation.background_work', { conversationId: 101, kind: 'SCRAPE', id: 9, status: 'RUNNING' })

    await vi.waitFor(() => expect(rows(page, 'running-conversations')).toEqual(['Invoices | 1 in background']))
    expect(rows(page, 'conversation-list')).toEqual(['Roadmap'])

    server.running = []
    server.list = [row(101, 'Invoices'), row(102, 'Roadmap')]
    emitBus('conversation.background_work', { conversationId: 101, kind: 'SCRAPE', id: 9, status: 'COMPLETED' })

    await vi.waitFor(() => expect(rows(page, 'conversation-list')).toEqual(['Invoices', 'Roadmap']))
    expect(page.find('[data-testid="running-conversations"]').exists()).toBe(false)
  })
})

describe('Conversations — following turns as they start and end', () => {
  it('moves a row into Running when its turn starts, keeping the rows on screen while it reads, with no skeleton', async () => {
    server.list = [row(101, 'Invoices'), row(102, 'Roadmap')]
    const page = await mountPage()
    let release!: () => void
    holdList = new Promise<void>((resolve) => {
      release = resolve
    })
    server.running = [runningRow(101, 'Invoices')]
    server.list = [row(102, 'Roadmap')]
    queries = []

    emitBus('conversation.busy', { conversationId: 101, busy: true })
    await vi.waitFor(() => expect(sectionsAsked()).toEqual(['false/false', 'true/false', 'undefined/true']))

    expect(rows(page, 'conversation-list')).toEqual(['Invoices', 'Roadmap'])
    expect(page.find('[data-testid="conversation-list"] .animate-pulse').exists()).toBe(false)
    release()
    await vi.waitFor(() => expect(rows(page, 'conversation-list')).toEqual(['Roadmap']))
    expect(rows(page, 'running-conversations')).toEqual(['Invoices | Running 1:05'])
  })

  it('moves the row back out of Running when its turn ends', async () => {
    server.running = [runningRow(101, 'Invoices')]
    server.list = [row(102, 'Roadmap')]
    const page = await mountPage()
    server.running = []
    server.list = [row(101, 'Invoices'), row(102, 'Roadmap')]

    emitBus('conversation.busy', { conversationId: 101, busy: false })

    await vi.waitFor(() => expect(rows(page, 'conversation-list')).toEqual(['Invoices', 'Roadmap']))
    expect(page.find('[data-testid="running-conversations"]').exists()).toBe(false)
  })

  it('shows what the server answers, not what the event says, since two turns can announce out of order', async () => {
    server.running = [runningRow(101, 'Invoices')]
    const page = await mountPage()
    queries = []

    emitBus('conversation.busy', { conversationId: 101, busy: false })
    await vi.waitFor(() => expect(sectionsAsked()).toEqual(['false/false', 'true/false', 'undefined/true']))
    await flushPromises()

    expect(rows(page, 'running-conversations')).toEqual(['Invoices | Running 1:05'])
  })

  it('reads every section once for a burst of events', async () => {
    await mountPage()
    queries = []

    for (const id of [101, 102, 103]) emitBus('conversation.busy', { conversationId: id, busy: true })
    await vi.waitFor(() => expect(sectionsAsked()).toEqual(['false/false', 'true/false', 'undefined/true']))
    await new Promise(resolve => setTimeout(resolve, 400))

    expect(sectionsAsked()).toEqual(['false/false', 'true/false', 'undefined/true'])
  })

  it('goes on updating while events keep coming', async () => {
    const page = await mountPage()
    server.running = [runningRow(101, 'Invoices')]

    const events = setInterval(() => emitBus('conversation.busy', { conversationId: 102, busy: true }), 100)
    try {
      // The name alone: each check of this wait moves the faked date on, and the badge's time with it.
      await vi.waitFor(() => expect(rows(page, 'running-conversations').map(r => r.split(' | ')[0])).toEqual(['Invoices']), 3500)
    }
    finally {
      clearInterval(events)
    }
  })

  it('reads every section again when the event stream reconnects, since it replays nothing missed', async () => {
    const page = await mountPage()
    server.running = [runningRow(101, 'Invoices')]
    queries = []

    for (const open of bus.opens) open()

    await vi.waitFor(() => expect(rows(page, 'running-conversations')).toEqual(['Invoices | Running 1:05']))
    expect(sectionsAsked()).toEqual(['false/false', 'true/false', 'undefined/true'])
  })

  it('waits for an open rename to end before reading again, keeping what the operator typed', async () => {
    server.list = [row(101, 'Invoices'), row(102, 'Roadmap')]
    const page = await mountPage()
    await page.find('[data-testid="rename-button"]').trigger('click')
    const input = page.find<HTMLInputElement>('[data-testid="rename-input"]')
    input.element.value = 'Invoices Q4'
    server.running = [runningRow(102, 'Roadmap')]
    server.list = [row(101, 'Invoices')]
    queries = []

    emitBus('conversation.busy', { conversationId: 102, busy: true })
    await new Promise(resolve => setTimeout(resolve, 400))

    expect(queries).toEqual([])
    expect(page.find<HTMLInputElement>('[data-testid="rename-input"]').element.value).toBe('Invoices Q4')

    await page.find('[data-testid="rename-input"]').trigger('keydown', { key: 'Escape' })
    await vi.waitFor(() => expect(rows(page, 'running-conversations')).toEqual(['Roadmap | Running 1:05']))
    expect(rows(page, 'conversation-list')).toEqual(['Invoices'])
  })

  it('drops a selected row that moved into Running from the selection, so Delete counts only rows in sight', async () => {
    server.list = [row(101, 'Invoices'), row(102, 'Roadmap'), row(103, 'Hiring')]
    const page = await mountPage()
    const boxes = page.findAll('[data-testid="conversation-list"] input[name="select-conversation"]')
    await boxes[0]!.setValue(true)
    await boxes[1]!.setValue(true)
    expect(page.findAll('button').find(b => b.text().startsWith('Delete'))!.text()).toBe('Delete 2')
    server.running = [runningRow(101, 'Invoices')]
    server.list = [row(102, 'Roadmap'), row(103, 'Hiring')]

    emitBus('conversation.busy', { conversationId: 101, busy: true })

    await vi.waitFor(() => expect(rows(page, 'running-conversations')).toEqual(['Invoices | Running 1:05']))
    expect(page.findAll('button').find(b => b.text().startsWith('Delete'))!.text()).toBe('Delete 1')
    const kept = page.findAll<HTMLInputElement>('[data-testid="conversation-list"] input[name="select-conversation"]')
    expect(kept.map(box => box.element.checked)).toEqual([true, false])
  })
})

describe('Conversations — the Linked groups view', () => {
  it('keeps a running conversation, or one with background work, in its group with its badge, and draws no Running section', async () => {
    server.groups = [{
      label: 'Launch', size: 2, lastActivity: '2026-12-16T04:00:00Z',
      conversations: [runningRow(7, 'Launch plan'), row(9, 'Launch retro', { backgroundGoing: 1 })],
    }]
    server.list = [row(12, 'Invoices')]

    const page = await mountPage('/conversations?view=groups')

    expect(page.find('[data-testid="running-conversations"]').exists()).toBe(false)
    expect(rows(page, 'conversation-group')).toEqual(['Launch plan | Running 1:05', 'Launch retro | 1 in background'])
    // Not linked's running rows are read for its waiting count (JF-715), and drawn nowhere.
    expect(queries.map(q => `${q.linked}/${q.pinned}/${q.active}`).sort()).toEqual(['false/undefined/true', 'false/undefined/undefined'])
  })
})
