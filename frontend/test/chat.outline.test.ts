import { describe, it, expect, vi, afterEach, afterAll, beforeEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { enableAutoUnmount, flushPromises, type VueWrapper } from '@vue/test-utils'
import Chat from '~/pages/chat.vue'
import ChatShell from '~/components/chat/shell/ChatShell.vue'
import { FADE_MS, HOLD_MS, OUTLINE_SHOWN_KEY } from '~/composables/useChatOutline'
import { SLOT_STORAGE_KEY, type ChatShellFrame } from '~/composables/useChatShell'
import type { ConversationOutline, Message } from '~/types/api'
import { serveConversation } from './conversation-endpoint'
import { fakeConversationStreams, streamOn } from './conversation-stream'
import { until } from './until'

/**
 * JF-232 on the chat page itself: the outline lists the open conversation's prompts, and a jump finds its row by the
 * message id ChatMessage marks it with, wraps it in the page's highlight and says where it went in the page's live
 * region.
 */

enableAutoUnmount(afterEach)
afterAll(() => {
  for (const level of ['error', 'warn', 'log'] as const) vi.spyOn(console, level).mockImplementation(() => {})
})
// Jenkins runs this file under coverage beside 12 backend test JVMs, about six times slower than a dev machine,
// and a test here ran out of vitest's default 5 s there (JF-984).
vi.setConfig({ testTimeout: 15_000 })

const ID = 5
/** A short conversation: two exchanges, an outline of two prompts. */
const SHORT = 6
const SHORT_ROWS: Message[] = [
  { id: 101, role: 'user', content: 'Short question', createdAt: '2024-12-06T01:00:00Z' },
  { id: 102, role: 'assistant', content: 'Short answer', createdAt: '2024-12-06T01:01:00Z' },
  { id: 103, role: 'user', content: 'One more', createdAt: '2024-12-06T01:02:00Z' },
  { id: 104, role: 'assistant', content: 'Done', createdAt: '2024-12-06T01:03:00Z' },
]
/** Holds SHORT's rows back while set. */
let shortRows: Promise<void> | null = null
/** A prompt of one file and no words, which the web chat saves with empty content. */
const FILES_ONLY = 11
/** 20 exchanges: odd ids are the operator's prompts, even ids the replies, a minute apart in 2024. */
const ROWS: Array<Message & { id: number }> = Array.from({ length: 40 }, (_, i) => {
  const id = i + 1
  const createdAt = new Date(Date.UTC(2024, 11, 5, 1, id)).toISOString()
  if (id === FILES_ONLY) {
    return { id, role: 'user', content: '', createdAt, attachments: [
      { uuid: 'att-11', originalFilename: 'guest-faq-notes.md', mimeType: 'text/markdown', sizeBytes: 42, kind: 'FILE' },
    ] }
  }
  return id % 2
    ? { id, role: 'user', content: `Prompt ${id} about the webhook`, createdAt }
    : { id, role: 'assistant', content: `Answer ${id}`, createdAt }
})
/**
 * The zone set in Settings, which the outline endpoint names. Its evening of 4 Dec is 5 Dec in UTC and at +08, the zones
 * the suite runs in, so a time read in the browser's zone instead shows the wrong day.
 */
const ZONE = 'America/New_York'
/** The outline the server answers for `rows`: each prompt with its 1-based row among them. */
function outlineOf(rows: Array<Message & { id: number }>): ConversationOutline {
  return {
    rows: rows.length,
    lastId: rows.reduce((max, r) => Math.max(max, r.id), 0),
    timezone: ZONE,
    prompts: rows.filter(r => r.role === 'user').map(r => ({
      id: r.id, row: rows.indexOf(r) + 1, createdAt: r.createdAt, receivedAt: null, line: r.content!, text: r.content!,
      attachments: (r.attachments ?? []).map(a => a.originalFilename),
    })),
    topics: [],
    summarizing: false,
    unavailable: null,
  }
}
const OUTLINE = outlineOf(ROWS)
/** 110 exchanges, 220 rows: the page opens on the newest 100 and loads the older ones a page at a time. */
const LONG = 7
const LONG_ROWS: Array<Message & { id: number }> = Array.from({ length: 220 }, (_, i) => {
  const id = 1001 + i
  const createdAt = new Date(Date.UTC(2024, 11, 5, 1, i + 1)).toISOString()
  return i % 2 ? { id, role: 'assistant', content: `Long answer ${i + 1}`, createdAt } : { id, role: 'user', content: `Long prompt ${i + 1}`, createdAt }
})
/** An unfinished checklist on LONG's row, which docks the Activity rail ahead of the outline. */
let longChecklist: object[] | undefined

// jsdom lays nothing out: every row is ROW_PX tall, stacked in a scroller VIEW_PX tall and COLUMN_PX wide.
const ROW_PX = 100
const VIEW_PX = 400
const COLUMN_PX = 600

function rect(top: number, left: number, width: number, height: number): DOMRect {
  return { top, left, width, height, bottom: top + height, right: left + width, x: left, y: top, toJSON: () => ({}) } as DOMRect
}

function layOut(scroller: HTMLElement) {
  let top = 0
  const rows = () => [...scroller.querySelectorAll<HTMLElement>('[data-message-id]')]
  Object.defineProperty(scroller, 'clientHeight', { configurable: true, get: () => VIEW_PX })
  Object.defineProperty(scroller, 'scrollHeight', { configurable: true, get: () => Math.max(rows().length * ROW_PX, VIEW_PX) })
  Object.defineProperty(scroller, 'scrollTop', {
    configurable: true,
    get: () => top,
    set: (v: number) => {
      top = Math.max(0, Math.min(v, scroller.scrollHeight - VIEW_PX))
    },
  })
  vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (this: HTMLElement) {
    if (this === scroller) return rect(0, 0, COLUMN_PX, VIEW_PX)
    const i = rows().indexOf(this)
    return i < 0 ? rect(0, 0, 0, 0) : rect(i * ROW_PX - scroller.scrollTop, 0, COLUMN_PX, ROW_PX)
  })
}

beforeEach(() => {
  fakeConversationStreams()
  clearNuxtData()
  localStorage.clear()
  registerEndpoint('/api/agents', () => [
    { id: 1, name: 'main', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5',
      enabled: true, isMain: true, thinkingMode: null, providerConfigured: true },
  ])
  registerEndpoint('/api/config', () => ({
    entries: [
      { key: 'provider.ollama-cloud.baseUrl', value: 'https://ollama.com/v1' },
      { key: 'provider.ollama-cloud.models', value: '[{"id":"kimi-k2.5","name":"Kimi K2.5","supportsThinking":false}]' },
    ],
  }))
  longChecklist = undefined
  registerEndpoint('/api/conversations', () => [ID, SHORT, LONG].map(id => ({ id, agentId: 1, channelType: 'web', compactionCount: 0,
    ...(id === LONG && longChecklist ? { checklist: longChecklist } : {}) })))
  for (const id of [ID, SHORT, LONG]) {
    registerEndpoint(`/api/conversations/${id}/queue`, () => ({ busy: false, queueSize: 0 }))
    registerEndpoint(`/api/conversations/${id}/compactions`, () => [])
  }
  registerEndpoint(`/api/conversations/${ID}/outline`, () => OUTLINE)
  shortRows = null
  registerEndpoint(`/api/conversations/${SHORT}/messages`, async () => {
    if (shortRows) await shortRows
    return structuredClone(SHORT_ROWS)
  })
  registerEndpoint(`/api/conversations/${SHORT}/usage`, () => [])
  registerEndpoint(`/api/conversations/${SHORT}/outline`, () => ({
    rows: 4,
    timezone: 'UTC',
    prompts: [101, 103].map(id => ({ id, row: id - 100, createdAt: SHORT_ROWS[id - 101]!.createdAt, receivedAt: null,
      line: SHORT_ROWS[id - 101]!.content!, text: SHORT_ROWS[id - 101]!.content!, attachments: [] })),
    topics: [],
    summarizing: false,
    unavailable: null,
  }))
  registerEndpoint('/api/subagent-runs', () => [])
  registerEndpoint('/api/mcp-servers/elicitations', () => [])
  serveConversation(ID, ROWS)
  registerEndpoint(`/api/conversations/${LONG}/outline`, () => outlineOf(LONG_ROWS))
  serveConversation(LONG, LONG_ROWS)
})

afterEach(() => {
  vi.restoreAllMocks()
  localStorage.clear()
})

const load = (component: VueWrapper, id: number) => (component.vm as unknown as { loadConversation: (id: number) => Promise<void> }).loadConversation(id)

/**
 * Mounts the page with `id` open. The frame is given the width a 1440 px window measures, where the outline docks,
 * W 968, where it takes the slim column beside a rail that docked first, or a phone's 390, where it opens as a drawer.
 * Vue Test Utils stubs `<Transition>` unless `realTransition` asks for the one the browser runs, under which a closed
 * drawer stays on the page until its slide-out ends.
 */
async function openConversation(id = ID, width = 1200, { realTransition = false } = {}): Promise<VueWrapper> {
  const component = await mountSuspended(Chat, { attachTo: document.body, ...(realTransition ? { global: { stubs: { transition: false } } } : {}) })
  await flushPromises()
  const shell = (component.findComponent(ChatShell).vm as unknown as { shell: ChatShellFrame }).shell
  shell.width.value = width
  shell.hostHeight.value = 600
  await load(component, id)
  await flushPromises()
  layOut(component.get('[data-testid="chat-messages-scroll"]').element as HTMLElement)
  return component
}

const announcement = (component: VueWrapper) => component.find('[data-testid="chat-outline-announcer"]').text()

const shownRows = (component: VueWrapper) => component.findAll('[data-testid="chat-messages-scroll"] [data-message-id]')
  .map(r => Number(r.attributes('data-message-id')))

// Loading every older page of the long conversation takes 2.2 s alone and 4.7 to 6.5 s beside the other chat test
// files, past vitest's 5 s default.
const EVERY_PAGE_MS = 15_000

describe('Chat page — the outline (JF-232)', () => {
  it('lists the open conversation\'s prompts beside it once it holds 20', async () => {
    const component = await openConversation()

    const lines = component.findAll('#chat-outline-panel [data-testid="chat-outline-prompt-line"]').map(l => l.text())
    expect(lines).toEqual(OUTLINE.prompts.map(p => (p.id === FILES_ONLY ? '1 attachment' : p.line)))
  })

  it('gives each prompt\'s time in the zone set in Settings, on its line and in its full date and time', async () => {
    const component = await openConversation()

    // Prompt 21 was sent at 01:21 UTC on 5 Dec 2024: 8:21 pm the evening before in New York.
    const item = component.get('#chat-outline-panel [data-testid="chat-outline-prompt"][data-prompt-id="21"]')
    expect(item.get('[data-testid="chat-outline-prompt-time"] .pointer-coarse\\:hidden').text()).toBe('8:21 pm')
    expect(item.get('[data-testid="chat-outline-prompt-time"] .pointer-coarse\\:inline').text()).toBe('4 Dec 2024')
    expect(document.getElementById(item.attributes('aria-describedby')!)!.textContent).toBe('Wed 4 Dec 2024 · 8:21 pm')
    expect(component.get('#chat-outline-panel [data-testid="chat-outline-latest-meta"] > span').text()).toBe('4 Dec 2024 ·')
  })

  it('jumps to a prompt\'s row on a click, wraps that row in the highlight and says where it went', async () => {
    const component = await openConversation()

    await component.get('#chat-outline-panel [data-testid="chat-outline-prompt"][data-prompt-id="21"]').trigger('click')
    await flushPromises()

    // Row 21 is the 21st row down: the view puts it 24 px down, and the highlight wraps it 8 px above and below and
    // 12 px past each side of the column.
    const scroller = component.get('[data-testid="chat-messages-scroll"]').element as HTMLElement
    expect(scroller.scrollTop).toBe(20 * ROW_PX - 24)
    const highlight = component.get('[data-testid="chat-jump-highlight"]').element as HTMLElement
    expect([highlight.style.top, highlight.style.left, highlight.style.width, highlight.style.height])
      .toEqual([`${20 * ROW_PX - 8}px`, '-12px', `${COLUMN_PX + 24}px`, `${ROW_PX + 16}px`])
    expect(highlight.getAttribute('aria-hidden')).toBe('true')
    expect(component.get('[data-testid="chat-outline-announcer"]').text()).toBe('Showing: Prompt 21 about the webhook, 4 Dec 2024')
    expect(component.get('#chat-outline-panel [data-prompt-id="21"]').attributes('aria-current')).toBe('location')
  })

  it('jumps to a prompt of attachments alone, whose row shows its file', async () => {
    const component = await openConversation()
    expect(component.get(`[data-message-id="${FILES_ONLY}"] a[href="/api/attachments/att-11"] .truncate`).text()).toBe('guest-faq-notes.md')

    await component.get(`#chat-outline-panel [data-testid="chat-outline-prompt"][data-prompt-id="${FILES_ONLY}"]`).trigger('click')
    await flushPromises()

    const scroller = component.get('[data-testid="chat-messages-scroll"]').element as HTMLElement
    expect(scroller.scrollTop).toBe(10 * ROW_PX - 24)
    const highlight = component.get('[data-testid="chat-jump-highlight"]').element as HTMLElement
    expect([highlight.style.top, highlight.style.left, highlight.style.width, highlight.style.height])
      .toEqual([`${10 * ROW_PX - 8}px`, '-12px', `${COLUMN_PX + 24}px`, `${ROW_PX + 16}px`])
    expect(component.get('[data-testid="chat-outline-announcer"]').text()).toBe('Showing: 1 attachment, 4 Dec 2024')
    expect(component.get(`#chat-outline-panel [data-prompt-id="${FILES_ONLY}"]`).attributes('aria-current')).toBe('location')
  })

  it('jumps to Latest\'s first row on a click, every older page loaded, wraps it in the highlight and says where it went', async () => {
    const component = await openConversation(LONG)
    expect(shownRows(component)).not.toContain(1001)

    await component.get('#chat-outline-panel [data-testid="chat-outline-latest"]').trigger('click')
    await until(() => announcement(component) === 'Showing: Long prompt 1, 4 Dec 2024')

    // Row 1 is the first prompt: the view puts it at the top, and the highlight wraps it as a prompt's jump does.
    expect(shownRows(component)).toEqual(LONG_ROWS.map(r => r.id))
    const scroller = component.get('[data-testid="chat-messages-scroll"]').element as HTMLElement
    expect(scroller.scrollTop).toBe(0)
    const highlight = component.get('[data-testid="chat-jump-highlight"]').element as HTMLElement
    expect([highlight.style.top, highlight.style.left, highlight.style.width, highlight.style.height])
      .toEqual(['-8px', '-12px', `${COLUMN_PX + 24}px`, `${ROW_PX + 16}px`])
    expect(component.get('[data-testid="chat-outline-announcer"]').text()).toBe('Showing: Long prompt 1, 4 Dec 2024')
    expect(component.get('#chat-outline-panel [data-prompt-id="1001"]').attributes('aria-current')).toBe('location')
    expect(component.get('#chat-outline-panel [data-testid="chat-outline-latest"]').attributes('aria-current')).toBe('location')
  }, EVERY_PAGE_MS)

  it('jumps to Latest\'s first row on Enter on its mark in the slim column beside a docked rail', async () => {
    longChecklist = [{ content: 'Run tests', status: 'in_progress', activeForm: 'Running tests' }]
    const component = await openConversation(LONG, 968)
    expect(component.find('aside#chat-rail-panel').exists()).toBe(true)
    const mark = component.get('nav#chat-outline-panel [data-testid="chat-outline-slim-mark"]')
    expect(shownRows(component)).not.toContain(1001)

    await mark.trigger('keydown', { key: 'Enter' })
    await until(() => announcement(component) === 'Showing: Long prompt 1, 4 Dec 2024')

    expect(shownRows(component)).toEqual(LONG_ROWS.map(r => r.id))
    const scroller = component.get('[data-testid="chat-messages-scroll"]').element as HTMLElement
    expect(scroller.scrollTop).toBe(0)
    const highlight = component.get('[data-testid="chat-jump-highlight"]').element as HTMLElement
    expect([highlight.style.top, highlight.style.left, highlight.style.width, highlight.style.height])
      .toEqual(['-8px', '-12px', `${COLUMN_PX + 24}px`, `${ROW_PX + 16}px`])
    expect(component.get('[data-testid="chat-outline-announcer"]').text()).toBe('Showing: Long prompt 1, 4 Dec 2024')
    expect(mark.attributes('aria-current')).toBe('location')
  }, EVERY_PAGE_MS)

  it('goes to the beginning on a click of Beginning, every older page loaded, and highlights row 1', async () => {
    const component = await openConversation(LONG)

    await component.get('#chat-outline-panel [data-testid="chat-outline-beginning"]').trigger('click')
    await until(() => announcement(component) === 'Showing: the beginning of the conversation')

    expect(shownRows(component)).toEqual(LONG_ROWS.map(r => r.id))
    const scroller = component.get('[data-testid="chat-messages-scroll"]').element as HTMLElement
    expect(scroller.scrollTop).toBe(0)
    const highlight = component.get('[data-testid="chat-jump-highlight"]').element as HTMLElement
    expect([highlight.style.top, highlight.style.left, highlight.style.width, highlight.style.height])
      .toEqual(['-8px', '-12px', `${COLUMN_PX + 24}px`, `${ROW_PX + 16}px`])
    expect(component.get('[data-testid="chat-outline-announcer"]').text()).toBe('Showing: the beginning of the conversation')
  }, EVERY_PAGE_MS)

  it('counts a turn\'s prompt in Latest\'s rows as the turn starts, and its reply once it ends (D44)', async () => {
    const rows = structuredClone(ROWS)
    serveConversation(ID, rows)
    registerEndpoint(`/api/conversations/${ID}/outline`, () => outlineOf(rows))
    const component = await openConversation()
    const range = () => component.get('#chat-outline-panel [data-testid="chat-outline-latest-meta"] > span:last-child').text()
    expect(range()).toBe('rows 1– to 40')

    const stream = streamOn(ID)
    stream.open()
    rows.push({ id: 41, role: 'user', content: 'Prompt 41 about the webhook', createdAt: '2024-12-05T01:41:00Z' })
    stream.send({ type: 'init', conversationId: ID })
    await vi.waitFor(() => expect(range()).toBe('rows 1– to 41'))

    rows.push({ id: 42, role: 'assistant', content: 'Answer 42', createdAt: '2024-12-05T01:42:00Z' })
    stream.send({ type: 'complete', content: 'Answer 42' })
    await vi.waitFor(() => expect(range()).toBe('rows 1– to 42'))
  })

  it('shows no outline for a short conversation opened next, though its outline answers while the last one\'s rows show', async () => {
    const component = await openConversation()
    expect(component.find('#chat-outline-panel').exists()).toBe(true)

    let release!: () => void
    shortRows = new Promise(resolve => (release = resolve))
    const opening = load(component, SHORT)
    await flushPromises()
    // The long conversation's 40 rows, ten screens, are still on screen.
    expect(component.findAll('[data-testid="chat-messages-scroll"] [data-message-id]')).toHaveLength(40)

    release()
    await opening
    await flushPromises()
    expect(component.findAll('[data-testid="chat-messages-scroll"] [data-message-id]').map(r => r.attributes('data-message-id')))
      .toEqual(['101', '102', '103', '104'])
    expect(component.find('#chat-outline-panel').exists()).toBe(false)
    expect(component.find('#chat-outline-toggle').exists()).toBe(false)
    expect(JSON.parse(localStorage.getItem(OUTLINE_SHOWN_KEY)!)).toEqual([ID])
  })
})

describe('Chat page — topic headings (JF-691)', () => {
  // LONG's row r is message 1000 + r: two topics of 100 rows each, then Latest's last 20.
  const LONG_TOPICS = [
    { id: 31, heading: 'Long topic one', from: 1, to: 100, firstId: 1001, lastId: 1100 },
    { id: 32, heading: 'Long topic two', from: 101, to: 200, firstId: 1101, lastId: 1200 },
  ]
  beforeEach(() => {
    registerEndpoint(`/api/conversations/${LONG}/outline`, () => ({ ...outlineOf(LONG_ROWS), topics: LONG_TOPICS }))
  })
  const topicRow = (component: VueWrapper, id: number) => component.get(`#chat-outline-panel [data-testid="chat-outline-topic"][data-topic-id="${id}"]`)

  it('lists the topics, then Latest, and jumps to a topic\'s first row on a click of its heading, saying its heading', async () => {
    const component = await openConversation(LONG)
    expect(component.findAll('#chat-outline-panel [data-testid="chat-outline-heading"]').map(h => h.text()))
      .toEqual(['Long topic one', 'Long topic two', 'Latest (not yet summarized)'])
    expect(shownRows(component)).not.toContain(1101)

    await topicRow(component, 32).trigger('click')
    await until(() => announcement(component) === 'Showing: Long topic two')

    const scroller = component.get('[data-testid="chat-messages-scroll"]').element as HTMLElement
    const index = shownRows(component).indexOf(1101)
    expect(index).toBeGreaterThan(0)
    expect(scroller.scrollTop).toBe(index * ROW_PX - 24)
    const highlight = component.get('[data-testid="chat-jump-highlight"]').element as HTMLElement
    expect(highlight.style.top).toBe(`${index * ROW_PX - 8}px`)
    expect(component.get('[data-testid="chat-outline-announcer"]').text()).toBe('Showing: Long topic two')
    expect(topicRow(component, 32).attributes('aria-current')).toBe('location')
  })

  it('lands a jump to a topic that opens with an announce card on the card, the topic\'s first row the transcript shows', async () => {
    // A subagent's card, which the agent saves as a USER row of its own kind, posted once the first topic's part had
    // closed, opens the next topic's stretch; it is no prompt of the operator's.
    const withCard = LONG_ROWS.map(r => (r.id === 1101
      ? { id: r.id, role: 'user', messageKind: 'subagent_announce', content: 'Webhook check finished', createdAt: r.createdAt,
          metadata: { runId: 7, label: 'Webhook check', status: 'COMPLETED', reply: 'The webhook answers again.' } }
      : r)) as Array<Message & { id: number }>
    serveConversation(LONG, withCard)
    const outline = outlineOf(withCard)
    registerEndpoint(`/api/conversations/${LONG}/outline`,
      () => ({ ...outline, prompts: outline.prompts.filter(p => p.id !== 1101), topics: LONG_TOPICS }))
    const component = await openConversation(LONG)

    await topicRow(component, 32).trigger('click')
    await until(() => announcement(component) === 'Showing: Long topic two')

    const scroller = component.get('[data-testid="chat-messages-scroll"]').element as HTMLElement
    const index = shownRows(component).indexOf(1101)
    expect(component.get('[data-message-id="1101"]').attributes('data-testid')).toBe('subagent-announce-card')
    expect(scroller.scrollTop).toBe(index * ROW_PX - 24)
    const highlight = component.get('[data-testid="chat-jump-highlight"]').element as HTMLElement
    expect(highlight.style.top).toBe(`${index * ROW_PX - 8}px`)
    expect(component.get('[data-testid="chat-outline-announcer"]').text()).toBe('Showing: Long topic two')
  })

  // Every prompt under a topic, the last topic ending a row short of the conversation's last, and a summary running,
  // which keeps Latest listed with no prompt.
  const COVERED = [LONG_TOPICS[0]!, { id: 33, heading: 'Long topic three', from: 101, to: 219, firstId: 1101, lastId: 1219 }]
  const summarizingPastTopics = () => registerEndpoint(`/api/conversations/${LONG}/outline`,
    () => ({ ...outlineOf(LONG_ROWS), topics: COVERED, summarizing: true }))

  it('jumps from a Latest holding no prompt to the row after the last topic on a click, loading no older page', async () => {
    summarizingPastTopics()
    const component = await openConversation(LONG)
    const latest = component.get('#chat-outline-panel [data-testid="chat-outline-latest"]')
    expect(latest.text()).toContain('Summarizing…')
    const before = shownRows(component)

    await latest.trigger('click')
    await until(() => announcement(component) === 'Showing: Latest (not yet summarized)')

    expect(shownRows(component)).toEqual(before)
    const scroller = component.get('[data-testid="chat-messages-scroll"]').element as HTMLElement
    expect(scroller.scrollTop).toBe(scroller.scrollHeight - VIEW_PX)
    const highlight = component.get('[data-testid="chat-jump-highlight"]').element as HTMLElement
    expect(highlight.style.top).toBe(`${before.indexOf(1220) * ROW_PX - 8}px`)
    expect(component.get('[data-testid="chat-outline-announcer"]').text()).toBe('Showing: Latest (not yet summarized)')
  })

  it('jumps from a Latest holding no prompt to the row after the last topic on Enter on its slim mark', async () => {
    summarizingPastTopics()
    longChecklist = [{ content: 'Run tests', status: 'in_progress', activeForm: 'Running tests' }]
    const component = await openConversation(LONG, 968)
    const mark = component.get('nav#chat-outline-panel [data-testid="chat-outline-slim-mark"][data-mark="latest"]')
    const before = shownRows(component)

    ;(mark.element as HTMLElement).focus()
    await mark.trigger('keydown', { key: 'Enter' })
    await until(() => announcement(component) === 'Showing: Latest (not yet summarized)')

    expect(shownRows(component)).toEqual(before)
    const scroller = component.get('[data-testid="chat-messages-scroll"]').element as HTMLElement
    expect(scroller.scrollTop).toBe(scroller.scrollHeight - VIEW_PX)
    const highlight = component.get('[data-testid="chat-jump-highlight"]').element as HTMLElement
    expect(highlight.style.top).toBe(`${before.indexOf(1220) * ROW_PX - 8}px`)
    expect(component.get('[data-testid="chat-outline-announcer"]').text()).toBe('Showing: Latest (not yet summarized)')
    expect(document.activeElement).toBe(mark.element)
  })

  it('keeps a topic folded when its conversation opens again (D42)', async () => {
    const component = await openConversation(LONG)

    await topicRow(component, 31).get('[data-testid="chat-outline-chevron"]').trigger('click')
    expect(topicRow(component, 31).attributes('aria-expanded')).toBe('false')
    expect(component.find('#chat-outline-panel [data-prompt-id="1001"]').exists()).toBe(false)

    await load(component, ID)
    await flushPromises()
    await load(component, LONG)
    await flushPromises()
    expect(topicRow(component, 31).attributes('aria-expanded')).toBe('false')
    expect(topicRow(component, 32).attributes('aria-expanded')).toBe('true')
    expect(component.find('#chat-outline-panel [data-prompt-id="1001"]').exists()).toBe(false)
  })
})

describe('Chat page — a jump from the outline\'s drawer (JF-1100)', () => {
  // Vue's Transition takes a closed drawer off the page two frames into its slide-out where, as in jsdom, no CSS
  // transition runs. Held, the drawer stays on the page, covering the transcript, until a test runs them.
  let frames: FrameRequestCallback[] = []
  function holdFrames() {
    frames = []
    vi.spyOn(window, 'requestAnimationFrame').mockImplementation(cb => frames.push(cb))
  }
  async function runFrames() {
    for (let i = 0; i < 4 && frames.length; i++) {
      const due = frames
      frames = []
      for (const cb of due) cb(performance.now())
    }
    await flushPromises()
  }
  // jsdom (31.1+) runs every animation frame and focus fixup off one shared timer, armed by any DOM change while an
  // element holds focus. Armed on the fake clock and dropped with it, it never fires again in this file's window.
  afterEach(() => {
    if (vi.isFakeTimers()) vi.runOnlyPendingTimers()
    vi.useRealTimers()
  })

  const drawer = () => document.getElementById('chat-outline-panel-overlay')
  const inDrawer = (selector: string) => `#chat-outline-panel-overlay ${selector}`
  const highlightOf = (component: VueWrapper) => component.find('[data-testid="chat-jump-highlight"]')
  const scrollerOf = (component: VueWrapper) => component.get('[data-testid="chat-messages-scroll"]').element as HTMLElement

  /** A tap on `opener`, which takes focus as a tap on a button does, opens the drawer. */
  async function openDrawer(component: VueWrapper, opener = '#chat-outline-toggle') {
    const button = component.get(opener)
    ;(button.element as HTMLElement).focus()
    await button.trigger('click')
    await flushPromises()
    expect(drawer()).not.toBeNull()
    expect(document.activeElement?.id).toBe('chat-outline-title-overlay')
  }

  it('closes the drawer on a click of a prompt, focus back on Show outline, and starts the highlight once the drawer has gone', async () => {
    const component = await openConversation(ID, 390, { realTransition: true })
    expect(component.find('#chat-outline-panel').exists()).toBe(false)
    await openDrawer(component)
    holdFrames()
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

    await component.get(inDrawer('[data-testid="chat-outline-prompt"][data-prompt-id="21"]')).trigger('click')
    await flushPromises()
    await vi.advanceTimersByTimeAsync(HOLD_MS + FADE_MS)

    // Closed and still sliding out: the view has landed on row 21, which the drawer covers, so no highlight yet.
    expect(component.get('#chat-outline-toggle').attributes('aria-expanded')).toBe('false')
    expect(document.activeElement?.id).toBe('chat-outline-toggle')
    expect(scrollerOf(component).scrollTop).toBe(20 * ROW_PX - 24)
    expect(drawer()).not.toBeNull()
    expect(highlightOf(component).exists()).toBe(false)

    await runFrames()

    expect(drawer()).toBeNull()
    const highlight = highlightOf(component).element as HTMLElement
    expect([highlight.style.top, highlight.style.left, highlight.style.width, highlight.style.height])
      .toEqual([`${20 * ROW_PX - 8}px`, '-12px', `${COLUMN_PX + 24}px`, `${ROW_PX + 16}px`])
    expect(component.get('[data-testid="chat-outline-announcer"]').text()).toBe('Showing: Prompt 21 about the webhook, 4 Dec 2024')
    expect(document.activeElement?.id).toBe('chat-outline-toggle')

    // M1-52's hold counts from the moment the row showed.
    await vi.advanceTimersByTimeAsync(HOLD_MS - 1)
    expect(highlight.classList.contains('opacity-100')).toBe(true)
    await vi.advanceTimersByTimeAsync(1)
    expect(highlight.classList.contains('opacity-0')).toBe(true)
  })

  it.each([
    ['Enter on Latest\'s heading', '[data-testid="chat-outline-latest"]', 'Showing: Prompt 1 about the webhook, 4 Dec 2024'],
    ['a click of Beginning', '[data-testid="chat-outline-beginning"]', 'Showing: the beginning of the conversation'],
  ])('closes the drawer on %s, focus back on Show outline, and highlights row 1 once the drawer has gone', async (how, selector, said) => {
    const component = await openConversation(ID, 390, { realTransition: true })
    await openDrawer(component)
    holdFrames()

    const control = component.get(inDrawer(selector))
    if (how.startsWith('Enter')) {
      ;(control.element as HTMLElement).focus()
      await control.trigger('keydown', { key: 'Enter' })
    }
    else {
      await control.trigger('click')
    }
    await flushPromises()

    expect(document.activeElement?.id).toBe('chat-outline-toggle')
    expect(scrollerOf(component).scrollTop).toBe(0)
    expect(drawer()).not.toBeNull()
    expect(highlightOf(component).exists()).toBe(false)

    await runFrames()

    expect(drawer()).toBeNull()
    expect((highlightOf(component).element as HTMLElement).style.top).toBe('-8px')
    expect(component.get('[data-testid="chat-outline-announcer"]').text()).toBe(said)
  })

  it('closes the drawer on End, focus back on Show outline, and goes to the newest row with no highlight', async () => {
    const component = await openConversation(ID, 390, { realTransition: true })
    scrollerOf(component).scrollTop = 0
    await openDrawer(component)
    holdFrames()

    await component.get(inDrawer('[data-testid="chat-outline-end"]')).trigger('click')
    await flushPromises()
    expect(document.activeElement?.id).toBe('chat-outline-toggle')
    expect(component.get('#chat-outline-toggle').attributes('aria-expanded')).toBe('false')

    await runFrames()

    expect(drawer()).toBeNull()
    expect(scrollerOf(component).scrollTop).toBe(ROWS.length * ROW_PX - VIEW_PX)
    expect(highlightOf(component).exists()).toBe(false)
    expect(component.get('[data-testid="chat-outline-announcer"]').text()).toBe('Showing: the latest message')
  })

  it('closes the full outline Expand opened over the slim column, focus back on Expand, and highlights once it has gone', async () => {
    longChecklist = [{ content: 'Run tests', status: 'in_progress', activeForm: 'Running tests' }]
    const component = await openConversation(LONG, 968, { realTransition: true })
    expect(component.find('aside#chat-rail-panel').exists()).toBe(true)
    await openDrawer(component, '#chat-outline-expand')
    holdFrames()

    await component.get(inDrawer('[data-testid="chat-outline-prompt"][data-prompt-id="1201"]')).trigger('click')
    await flushPromises()

    const index = shownRows(component).indexOf(1201)
    expect(index).toBeGreaterThan(0)
    expect(document.activeElement?.id).toBe('chat-outline-expand')
    expect(scrollerOf(component).scrollTop).toBe(index * ROW_PX - 24)
    expect(drawer()).not.toBeNull()
    expect(highlightOf(component).exists()).toBe(false)

    await runFrames()

    expect(drawer()).toBeNull()
    expect(component.find('nav#chat-outline-panel [data-testid="chat-outline-slim-body"]').exists()).toBe(true)
    expect((highlightOf(component).element as HTMLElement).style.top).toBe(`${index * ROW_PX - 8}px`)
    expect(component.get('[data-testid="chat-outline-announcer"]').text()).toBe('Showing: Long prompt 201, 4 Dec 2024')
  })

  it('takes no second press on the drawer while it slides out, and the outline still opens from Show outline after', async () => {
    const component = await openConversation(ID, 390, { realTransition: true })
    await openDrawer(component)
    holdFrames()

    await component.get(inDrawer('[data-testid="chat-outline-prompt"][data-prompt-id="21"]')).trigger('click')
    await flushPromises()
    await component.get(inDrawer('[data-testid="chat-outline-prompt"][data-prompt-id="23"]')).trigger('click')
    await flushPromises()
    await runFrames()

    expect((highlightOf(component).element as HTMLElement).style.top).toBe(`${20 * ROW_PX - 8}px`)
    expect(component.get('[data-testid="chat-outline-announcer"]').text()).toBe('Showing: Prompt 21 about the webhook, 4 Dec 2024')
    expect(localStorage.getItem(SLOT_STORAGE_KEY.outline)).toBe('open')
    await openDrawer(component)
  })

  it('leaves focus on the prompt and highlights at once on Enter in the outline docked beside the chat', async () => {
    const component = await openConversation(ID, 1200, { realTransition: true })
    holdFrames()
    const prompt = component.get('#chat-outline-panel [data-testid="chat-outline-prompt"][data-prompt-id="21"]')
    ;(prompt.element as HTMLElement).focus()

    await prompt.trigger('keydown', { key: 'Enter' })
    await flushPromises()

    expect(document.activeElement).toBe(prompt.element)
    expect(component.get('#chat-outline-toggle').attributes('aria-expanded')).toBe('true')
    expect(component.find('#chat-outline-panel').exists()).toBe(true)
    expect(scrollerOf(component).scrollTop).toBe(20 * ROW_PX - 24)
    expect((highlightOf(component).element as HTMLElement).style.top).toBe(`${20 * ROW_PX - 8}px`)
    expect(component.get('[data-testid="chat-outline-announcer"]').text()).toBe('Showing: Prompt 21 about the webhook, 4 Dec 2024')
  })
})
