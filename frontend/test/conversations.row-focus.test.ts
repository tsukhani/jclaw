import { describe, it, expect, vi, beforeEach } from 'vitest'
import { nextTick } from 'vue'
import { mountSuspended, mockNuxtImport, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type DOMWrapper } from '@vue/test-utils'
import { getQuery, type H3Event } from 'h3'
import Conversations from '~/pages/conversations/index.vue'
import type { Conversation, ConversationGroup } from '~/types/api'

/**
 * The keyboard's row on the Conversations page (JF-1330): the arrow keys put focus on the row they reach, every table
 * keys its rows by conversation, so a live refresh leaves focus on the same conversation, hands it to the row that took
 * the place of one that left, or, when Running empties and unmounts, to the next table.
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
/** A turn ending somewhere, which makes the page read every section again. */
function turnEnded(conversationId: number) {
  for (const entry of bus.handlers) {
    if (entry.type === 'conversation.busy') entry.handler({ conversationId, busy: false }, 'conversation.busy')
  }
}

const { navigateToMock } = vi.hoisted(() => ({
  navigateToMock: vi.fn().mockResolvedValue(undefined),
}))
mockNuxtImport('navigateTo', () => navigateToMock)

const row = (id: number, preview: string, extra: Partial<Conversation> = {}): Conversation => ({
  id, agentId: 1, agentName: 'main', channelType: 'web', peerId: 'admin', messageCount: 2, preview,
  createdAt: '2026-12-16T03:00:00Z', updatedAt: '2026-12-16T03:30:00Z', ...extra,
})
const runningRow = (id: number, preview: string): Conversation =>
  row(id, preview, { running: true, runningSince: '2026-12-16T04:00:00Z' })

const sonar = runningRow(301, 'Sonar findings')
const poller = runningRow(302, 'Telegram poller retry')
const dentist = runningRow(303, 'Book the dentist')

/** What the server holds: each section's rows, as GET /api/conversations answers its three requests. */
let server: { list: Conversation[], pinned: Conversation[], running: Conversation[], groups: ConversationGroup[] }

registerEndpoint('/api/agents', () => [
  { id: 1, name: 'main', enabled: true, isMain: true, modelProvider: 'openrouter', modelId: 'gpt-4.1' },
])
// The auth middleware reads a 200 here as signed in; without it a route option lands on /login.
registerEndpoint('/api/config', () => ({ entries: [] }))
registerEndpoint('/api/conversations/tags', () => [])
registerEndpoint('/api/conversations/groups', () => server.groups)
registerEndpoint('/api/conversations', {
  method: 'GET',
  handler: (event: H3Event) => {
    const query = getQuery(event)
    if (query.active === 'true') return server.running
    if (query.pinned === 'true') return server.pinned
    event.node.res.setHeader('x-total-count', String(server.list.length))
    return server.list
  },
})

beforeEach(() => {
  bus.handlers.length = 0
  server = { list: [], pinned: [], running: [], groups: [] }
  navigateToMock.mockClear()
})

async function mountPage(route = '/conversations') {
  const page = await mountSuspended(Conversations, { route, attachTo: document.body })
  await flushPromises()
  return page
}

type Page = Awaited<ReturnType<typeof mountPage>>

/** What holds focus: a row by its conversation's title, a table's wrapper by its test id, or the body. */
function focused(): string {
  const el = document.activeElement as HTMLElement | null
  if (!el || el === document.body) return 'body'
  if (el.tagName === 'TR') return `row ${el.querySelector('[data-testid="conversation-title"]')?.textContent}`
  if (el.tabIndex === 0 && el.querySelector('table')) return `wrapper ${el.dataset.testid ?? ''}`.trim()
  return `${el.tagName.toLowerCase()} ${el.getAttribute('aria-label') ?? ''}`.trim()
}

/** The titles of one table's rows. */
function titles(page: Page, testid: string): string[] {
  return page.findAll(`[data-testid="${testid}"] [data-testid="conversation-title"]`).map((t: DOMWrapper<Element>) => t.text())
}

async function press(key: string) {
  document.activeElement!.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true }))
  await nextTick()
}

/** Tab into a table, as far as its wrapper, then ArrowDown `downs` times. */
async function arrowTo(wrapper: DOMWrapper<Element>, downs: number) {
  ;(wrapper.element as HTMLElement).focus()
  for (let i = 0; i < downs; i++) await press('ArrowDown')
}

describe('Conversations — the keyboard\'s row through a live refresh', () => {
  it('keeps focus on the same conversation when a refresh removes a row above it, and Enter opens that one', async () => {
    server.running = [sonar, poller, dentist]
    const page = await mountPage()
    await arrowTo(page.find('[data-testid="running-conversations"]'), 2)
    expect(focused()).toBe('row Telegram poller retry')

    server.running = [poller, dentist]
    server.list = [row(301, 'Sonar findings')]
    turnEnded(301)
    await vi.waitFor(() => expect(titles(page, 'running-conversations')).toEqual(['Telegram poller retry', 'Book the dentist']))

    expect(focused()).toBe('row Telegram poller retry')
    await press('Enter')
    expect(navigateToMock.mock.calls).toEqual([['/chat?conversation=302']])
  })

  it('moves focus to the row now at its place when a refresh removes the focused conversation', async () => {
    server.running = [sonar, poller, dentist]
    const page = await mountPage()
    await arrowTo(page.find('[data-testid="running-conversations"]'), 2)

    server.running = [sonar, dentist]
    server.list = [row(302, 'Telegram poller retry')]
    turnEnded(302)
    await vi.waitFor(() => expect(titles(page, 'running-conversations')).toEqual(['Sonar findings', 'Book the dentist']))

    expect(focused()).toBe('row Book the dentist')
    await press('Enter')
    expect(navigateToMock.mock.calls).toEqual([['/chat?conversation=303']])
  })

  it('moves focus to the last row when the removed conversation was the last of a table that got shorter', async () => {
    server.running = [sonar, poller]
    const page = await mountPage()
    await arrowTo(page.find('[data-testid="running-conversations"]'), 2)

    server.running = [sonar]
    server.list = [row(302, 'Telegram poller retry')]
    turnEnded(302)
    await vi.waitFor(() => expect(titles(page, 'running-conversations')).toEqual(['Sonar findings']))

    expect(focused()).toBe('row Sonar findings')
  })

  it('moves focus to Pinned\'s table when a refresh empties Running, which leaves the page', async () => {
    server.running = [poller]
    server.pinned = [row(201, 'Roadmap', { pinned: true })]
    const page = await mountPage()
    await arrowTo(page.find('[data-testid="running-conversations"]'), 1)

    server.running = []
    server.list = [row(302, 'Telegram poller retry')]
    turnEnded(302)
    await vi.waitFor(() => expect(page.find('[data-testid="running-conversations"]').exists()).toBe(false))
    await nextTick()

    expect(focused()).toBe('wrapper pinned-conversations')
    await press('Enter')
    expect(navigateToMock).not.toHaveBeenCalled()
  })

  it('gives Pinned\'s table focus with none of its rows reached when Running empties, though a row was reached there before', async () => {
    server.running = [poller]
    server.pinned = [row(201, 'Roadmap', { pinned: true }), row(202, 'Budget', { pinned: true })]
    const page = await mountPage()
    await arrowTo(page.find('[data-testid="pinned-conversations"]'), 2)
    expect(focused()).toBe('row Budget')
    await arrowTo(page.find('[data-testid="running-conversations"]'), 1)

    server.running = []
    server.list = [row(302, 'Telegram poller retry')]
    turnEnded(302)
    await vi.waitFor(() => expect(page.find('[data-testid="running-conversations"]').exists()).toBe(false))
    await nextTick()

    expect(focused()).toBe('wrapper pinned-conversations')
    await press('Enter')
    expect(navigateToMock).not.toHaveBeenCalled()
    await press('ArrowDown')
    expect(focused()).toBe('row Roadmap')
  })

  it('moves focus to All conversations\' table when a refresh empties Pinned, as its last conversation starts a turn', async () => {
    server.pinned = [row(201, 'Roadmap', { pinned: true })]
    server.list = [row(101, 'Invoices')]
    const page = await mountPage()
    await arrowTo(page.find('[data-testid="pinned-conversations"]'), 1)
    expect(focused()).toBe('row Roadmap')

    server.pinned = []
    server.running = [runningRow(201, 'Roadmap')]
    turnEnded(201)
    await vi.waitFor(() => expect(page.find('[data-testid="pinned-conversations"]').exists()).toBe(false))
    await nextTick()

    expect(focused()).toBe('wrapper conversation-list')
    await press('Enter')
    expect(navigateToMock).not.toHaveBeenCalled()
  })

  // The Linked groups view loads no Pinned half, as it draws no Running section, so neither handoff above happens there.
  it('draws no Pinned table in the Linked groups view, before or after a refresh, so none can empty there', async () => {
    server.pinned = [row(201, 'Roadmap', { pinned: true })]
    server.list = [row(101, 'Invoices')]
    server.groups = [{ label: 'Launch', size: 2, lastActivity: '2026-12-16T04:00:00Z',
      conversations: [row(7, 'Launch plan'), row(8, 'Launch retro')] }]
    const page = await mountPage('/conversations?view=groups')
    expect(page.find('[data-testid="pinned-conversations"]').exists()).toBe(false)
    expect(titles(page, 'conversation-group')).toEqual(['Launch plan', 'Launch retro'])
    expect(titles(page, 'conversation-list')).toEqual(['Invoices'])

    server.list = [row(102, 'Receipts'), row(101, 'Invoices')]
    turnEnded(102)
    await vi.waitFor(() => expect(titles(page, 'conversation-list')).toEqual(['Receipts', 'Invoices']))
    expect(page.find('[data-testid="pinned-conversations"]').exists()).toBe(false)
  })

  it('leaves focus on the page when Running empties while nothing has focus', async () => {
    server.running = [poller]
    server.pinned = [row(201, 'Roadmap', { pinned: true })]
    const page = await mountPage()
    ;(document.activeElement as HTMLElement | null)?.blur()
    expect(focused()).toBe('body')

    server.running = []
    server.list = [row(302, 'Telegram poller retry')]
    turnEnded(302)
    await vi.waitFor(() => expect(page.find('[data-testid="running-conversations"]').exists()).toBe(false))
    await nextTick()

    expect(focused()).toBe('body')
  })

  it('moves focus to All conversations\' table when Running empties and nothing is pinned', async () => {
    server.running = [poller]
    server.list = [row(101, 'Invoices')]
    const page = await mountPage()
    await arrowTo(page.find('[data-testid="running-conversations"]'), 1)

    server.running = []
    server.list = [row(302, 'Telegram poller retry'), row(101, 'Invoices')]
    turnEnded(302)
    await vi.waitFor(() => expect(page.find('[data-testid="running-conversations"]').exists()).toBe(false))
    await nextTick()

    expect(focused()).toBe('wrapper conversation-list')
  })

  it('leaves focus where it is when Running empties while focus is outside it', async () => {
    server.running = [poller]
    server.list = [row(101, 'Invoices')]
    const page = await mountPage()
    await arrowTo(page.find('[data-testid="running-conversations"]'), 1)
    ;(page.find('[data-testid="conversation-list"] [data-testid="star-toggle"]').element as HTMLElement).focus()
    expect(focused()).toBe('button Star this conversation')

    server.running = []
    server.list = [row(302, 'Telegram poller retry'), row(101, 'Invoices')]
    turnEnded(302)
    await vi.waitFor(() => expect(page.find('[data-testid="running-conversations"]').exists()).toBe(false))
    await nextTick()

    expect(focused()).toBe('button Star this conversation')
  })

  it('keys Pinned\'s and All conversations\' rows by conversation, so a refresh that reorders them keeps focus', async () => {
    server.pinned = [row(201, 'Roadmap', { pinned: true }), row(202, 'Budget', { pinned: true })]
    server.list = [row(101, 'Invoices'), row(102, 'Hiring'), row(103, 'Travel')]
    const page = await mountPage()

    await arrowTo(page.find('[data-testid="pinned-conversations"]'), 2)
    server.pinned = [row(202, 'Budget', { pinned: true }), row(201, 'Roadmap', { pinned: true })]
    turnEnded(999)
    await vi.waitFor(() => expect(titles(page, 'pinned-conversations')).toEqual(['Budget', 'Roadmap']))
    expect(focused()).toBe('row Budget')

    await arrowTo(page.find('[data-testid="conversation-list"]'), 2)
    server.list = [row(103, 'Travel'), row(101, 'Invoices'), row(102, 'Hiring')]
    turnEnded(999)
    await vi.waitFor(() => expect(titles(page, 'conversation-list')).toEqual(['Travel', 'Invoices', 'Hiring']))
    expect(focused()).toBe('row Hiring')
    await press('Enter')
    expect(navigateToMock.mock.calls).toEqual([['/chat?conversation=102']])
  })

  it('keys a linked group\'s rows by conversation in the Linked groups view', async () => {
    const group = (conversations: Conversation[]): ConversationGroup =>
      ({ label: 'Launch', size: conversations.length, lastActivity: '2026-12-16T04:00:00Z', conversations })
    server.groups = [group([row(7, 'Launch plan'), row(8, 'Launch retro'), row(9, 'Launch budget')])]
    const page = await mountPage('/conversations?view=groups')

    await arrowTo(page.find('[data-testid="conversation-group"] [tabindex="0"]'), 2)
    expect(focused()).toBe('row Launch retro')
    server.groups = [group([row(8, 'Launch retro'), row(7, 'Launch plan'), row(9, 'Launch budget')])]
    turnEnded(7)
    await vi.waitFor(() => expect(titles(page, 'conversation-group')).toEqual(['Launch retro', 'Launch plan', 'Launch budget']))

    expect(focused()).toBe('row Launch retro')
    await press('Enter')
    expect(navigateToMock.mock.calls).toEqual([['/chat?conversation=8']])
  })
})
