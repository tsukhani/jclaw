import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { getHeader, getQuery, setResponseHeader, setResponseStatus } from 'h3'
import { defineComponent, h, nextTick, ref } from 'vue'
import { useChatConversation, type UseChatConversation } from '~/composables/useChatConversation'
import { useChatScroll, type UseChatScroll } from '~/composables/useChatScroll'
import { FADE_MS, HOLD_MS, HOLD_STILL_MS, OUTLINE_FOLDED_KEY, OUTLINE_SHOWN_KEY, useChatOutline, type UseChatOutline } from '~/composables/useChatOutline'
import { createChatShell, type ChatShellFrame } from '~/composables/useChatShell'
import type { Agent, ConversationOutline, Message, OutlineTopic } from '~/types/api'

// The SSE bus is mocked so a test can deliver the server's events.
const bus = vi.hoisted(() => ({ handlers: [] as Array<{ type: string, handler: (data: unknown) => void }>, openHandlers: [] as Array<() => void> }))
vi.mock('~/composables/useEventBus', () => ({
  useEventBus: () => ({
    on: () => {},
    off: () => {},
    onEvent: (type: string, handler: (data: unknown) => void) => {
      bus.handlers.push({ type, handler })
    },
    onOpen: (handler: () => void) => {
      bus.openHandlers.push(handler)
    },
  }),
}))
function emitBus(type: string, data: unknown) {
  for (const entry of bus.handlers) {
    if (entry.type === type) entry.handler(data)
  }
}

const ID = 7
/** A second, short conversation, opened after the long one. */
const SHORT = 8
const AGENTS = [{ id: 1, name: 'main', isMain: true }] as unknown as Agent[]

// The server's side: the conversation's rows, answered as the messages and outline endpoints answer them.
interface Server {
  rows: Message[]
  outlineCalls: number
  outlineStatus: number
  gate: Promise<void> | null
  olderDown: boolean
  /** Holds every older page back while set. */
  olderGate: Promise<void> | null
  topics: OutlineTopic[]
  summarizing: boolean
  /** Whether each outline request said the outline shows. */
  asked: boolean[]
  /** The tag each outline request asked about, null for one that asked for the outline whatever it holds. */
  tags: Array<string | null>
  /** How many outline requests were answered 304, the outline unchanged since the tag they sent. */
  unchanged: number
}
let server: Server
/** A conversation that shows its outline is fetched on opening, then again saying it shows, which asks for headings. */
const OPENED = 2
/** ofetch sends a GET answered 500 once more before it fails. */
const FAILED_READ = 2
/** SHORT's rows, and a hold on its first page of rows. */
let short: { rows: Message[], rowsGate: Promise<void> | null }
/** A reply streams or runs in the background, as the chat page tells the outline. */
const running = ref(false)

/** `prompts` exchanges: odd ids are the operator's prompts, even ids the replies, a minute apart in 2024. */
function exchanges(prompts: number): Message[] {
  const rows: Message[] = []
  for (let i = 1; i <= prompts * 2; i++) {
    const createdAt = new Date(Date.UTC(2024, 11, 5, 1, i)).toISOString()
    rows.push(i % 2 ? { id: i, role: 'user', content: `Prompt ${i} about the webhook`, createdAt } : { id: i, role: 'assistant', content: `Answer ${i}`, createdAt })
  }
  return rows
}

function outlineOf(rows: Message[]): ConversationOutline {
  return {
    rows: rows.length,
    lastId: rows.reduce((max, r) => Math.max(max, r.id ?? 0), 0),
    timezone: 'UTC',
    prompts: rows.filter(r => r.role === 'user').map(r => ({
      id: r.id!, row: rows.indexOf(r) + 1, createdAt: r.createdAt, receivedAt: null, line: r.content!, text: r.content!, attachments: [],
    })),
    topics: [],
    summarizing: false,
    unavailable: null,
  }
}

// jsdom lays nothing out: rows stack at `rowPx` each under a `header`, in a scroller `client` tall, as a browser measures.
interface Layout { rowPx: number, client: number, header: number }
let layout: Layout
let scroller: HTMLElement | null = null

function rect(top: number, left: number, width: number, height: number): DOMRect {
  return { top, left, width, height, bottom: top + height, right: left + width, x: left, y: top, toJSON: () => ({}) } as DOMRect
}

function lay(el: HTMLElement) {
  let top = 0
  const height = () => layout.header + el.querySelectorAll('[data-message-id]').length * layout.rowPx
  Object.defineProperty(el, 'clientHeight', { configurable: true, get: () => layout.client })
  Object.defineProperty(el, 'scrollHeight', { configurable: true, get: () => Math.max(height(), layout.client) })
  Object.defineProperty(el, 'scrollTop', {
    configurable: true,
    get: () => top,
    set: (v: number) => {
      top = Math.max(0, Math.min(v, el.scrollHeight - layout.client))
    },
  })
}

let rafQueue: FrameRequestCallback[] = []
function flushRaf() {
  const pending = rafQueue
  rafQueue = []
  for (const cb of pending) cb(0)
}

/** The outline the server holds for ID now. */
const served = (): ConversationOutline => ({ ...outlineOf(server.rows), topics: server.topics, summarizing: server.summarizing })
/** The server's tag for each outline it has answered: the same outline, the same tag. */
let versions: Map<string, string>
function tagOf(outline: ConversationOutline) {
  const body = JSON.stringify(outline)
  if (!versions.has(body)) versions.set(body, `"v${versions.size + 1}"`)
  return versions.get(body)!
}

beforeEach(() => {
  server = { rows: [], outlineCalls: 0, outlineStatus: 200, gate: null, olderDown: false, olderGate: null, topics: [], summarizing: false, asked: [], tags: [], unchanged: 0 }
  versions = new Map()
  running.value = false
  bus.handlers.length = 0
  bus.openHandlers.length = 0
  layout = { rowPx: 100, client: 400, header: 0 }
  registerEndpoint(`/api/conversations/${ID}/messages`, async (event) => {
    const q = getQuery(event)
    if (server.olderGate && q.before != null) await server.olderGate
    if (server.olderDown && q.before != null) {
      setResponseStatus(event, 502)
      return { error: 'down' }
    }
    const older = q.before == null ? server.rows : server.rows.filter(r => r.id! < Number(q.before))
    return older.slice(-Number(q.limit))
  })
  registerEndpoint(`/api/conversations/${ID}/usage`, () => [])
  short = { rows: exchanges(2).map(m => ({ ...m, id: m.id! + 1000 })), rowsGate: null }
  registerEndpoint(`/api/conversations/${SHORT}/messages`, async (event) => {
    if (short.rowsGate) await short.rowsGate
    const q = getQuery(event)
    const older = q.before == null ? short.rows : short.rows.filter(r => r.id! < Number(q.before))
    return older.slice(-Number(q.limit))
  })
  registerEndpoint(`/api/conversations/${SHORT}/usage`, () => [])
  registerEndpoint(`/api/conversations/${SHORT}/outline`, () => outlineOf(short.rows))
  registerEndpoint(`/api/conversations/${ID}/outline`, async (event) => {
    server.outlineCalls++
    server.asked.push(getQuery(event).shown === 'true')
    const asked = getHeader(event, 'if-none-match') ?? null
    server.tags.push(asked)
    if (server.gate) await server.gate
    if (server.outlineStatus !== 200) {
      setResponseStatus(event, server.outlineStatus)
      return { error: 'down' }
    }
    const outline = served()
    const tag = tagOf(outline)
    setResponseHeader(event, 'etag', tag)
    if (asked === tag) {
      server.unchanged++
      setResponseStatus(event, 304)
      return null
    }
    return outline
  })
  localStorage.clear()
  rafQueue = []
  vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => rafQueue.push(cb))
  vi.stubGlobal('cancelAnimationFrame', () => {})
  vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (this: HTMLElement) {
    if (!scroller) return rect(0, 0, 0, 0)
    if (this === scroller) return rect(0, 0, 600, layout.client)
    const row = this.closest<HTMLElement>('[data-message-id]')
    if (!row || !scroller.contains(row)) return rect(0, 0, 0, 0)
    const i = [...scroller.querySelectorAll('[data-message-id]')].indexOf(row)
    const top = layout.header + i * layout.rowPx - scroller.scrollTop
    // The row spans the column and its bubble sits in the right half, as a user bubble does.
    return this === row ? rect(top, 0, 600, layout.rowPx) : rect(top, 300, 300, layout.rowPx)
  })
  vi.spyOn(console, 'error').mockImplementation(() => {})
})

// A harness left mounted would go on reading the outline when a later test moves the shared `running`.
const mounted: Array<{ unmount: () => void }> = []

afterEach(() => {
  for (const wrapper of mounted.splice(0)) wrapper.unmount()
  scroller = null
  vi.useRealTimers()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  localStorage.clear()
})

/** The chat page's wiring of the outline: its conversation, its scroll and the frame, over a scroller of the rows. */
async function mountChat(open = true) {
  let conv!: UseChatConversation
  let scroll!: UseChatScroll
  let outline!: UseChatOutline
  let shell!: ChatShellFrame
  const announced: string[] = []
  const laid = new WeakSet<Element>()
  mounted.push(await mountSuspended(defineComponent({
    setup() {
      // As the chat page's followedConvoId: set once a conversation's rows have loaded, cleared before the next load.
      const rowsOf = ref<number | null>(null)
      conv = useChatConversation({
        agents: ref(AGENTS),
        selectedAgentId: ref<number | null>(null),
        hooks: {
          beforeLoad: () => (rowsOf.value = null),
          afterLoad: () => (rowsOf.value = conv.selectedConvoId.value),
        },
      })
      scroll = useChatScroll(ref(false), ref(''), conv.loadOlderMessages)
      shell = createChatShell({ settleMs: 0 })
      outline = useChatOutline({
        conversationId: conv.selectedConvoId,
        rowsOf,
        messages: conv.messages,
        messagesEl: scroll.messagesEl,
        hasOlderMessages: conv.hasOlderMessages,
        loadingOlder: conv.loadingOlder,
        loadOlderMessages: conv.loadOlderMessages,
        keepViewport: scroll.keepViewport,
        revealAt: scroll.revealAt,
        scrollToBottom: scroll.scrollToBottom,
        announce: text => announced.push(text),
        shell,
        running,
      })
      const setScroller = (el: unknown) => {
        if (el instanceof HTMLElement && !laid.has(el)) {
          laid.add(el)
          lay(el)
        }
        scroller = el instanceof HTMLElement ? el : null
        scroll.messagesEl.value = scroller
      }
      // As the chat page renders them: a TOOL row not at all, every other row, a card's too, by its message id.
      return () => h('div', { 'data-testid': 'scroller', 'ref': setScroller }, [
        h('div', conv.messages.value.filter(m => m.role !== 'tool').map(m => h('div',
          { 'key': m.id, 'data-message-id': m.id }, [h('div', m.content ?? '')]))),
      ])
    },
  })))
  if (open) await openConversation(conv)
  return { conv, scroll, outline, shell, announced }
}

async function openConversation(conv: UseChatConversation, id = ID) {
  await conv.loadConversation(id)
  await settle()
}

async function settle() {
  for (let i = 0; i < 5; i++) {
    await flushPromises()
    await nextTick()
  }
}

/**
 * Fakes the timers M1-52's highlight runs on, on a clock that moves only when a test advances it: a clock that also
 * followed wall time would move on during a slow settle(), and a step to one millisecond short of a boundary would cross
 * it. settle() goes through flushPromises, whose setImmediate stays real.
 */
function stillClock() {
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
}

async function scrollTo(scroll: UseChatScroll, top: number) {
  const el = scroll.messagesEl.value!
  el.scrollTop = top
  el.dispatchEvent(new Event('scroll'))
  flushRaf()
  await nextTick()
}

describe('useChatOutline: when the outline shows (M1 D41)', () => {
  it('stays away under 20 prompts and three screens, and shows at 20', async () => {
    layout.rowPx = 10
    server.rows = exchanges(19)
    const under = await mountChat()
    expect(under.outline.prompts.value).toHaveLength(19)
    expect(under.outline.shown.value).toBe(false)
    expect(under.shell.outline.value.reachable).toBe(false)

    server.rows = exchanges(20)
    const at = await mountChat()
    expect(at.outline.shown.value).toBe(true)
    expect(at.shell.outline.value.reachable).toBe(true)
    expect(JSON.parse(localStorage.getItem(OUTLINE_SHOWN_KEY)!)).toEqual([ID])
  })

  it('shows for a transcript three screens tall, and not one pixel short of it', async () => {
    server.rows = exchanges(2)
    layout.rowPx = 299
    const short = await mountChat()
    expect(short.outline.shown.value).toBe(false)

    layout.rowPx = 300
    const tall = await mountChat()
    expect(tall.outline.shown.value).toBe(true)
    expect(tall.shell.outline.value.reachable).toBe(true)
  })

  it('docks a transcript three screens tall with its rows, loading, before its outline answers', async () => {
    server.rows = exchanges(2)
    layout.rowPx = 300
    let release!: () => void
    server.gate = new Promise(resolve => (release = resolve))
    const { outline, shell } = await mountChat()
    expect(outline.loading.value).toBe(true)
    expect(shell.outline.value.reachable).toBe(true)
    expect(JSON.parse(localStorage.getItem(OUTLINE_SHOWN_KEY)!)).toEqual([ID])
    expect(server.asked).toEqual([false])

    release()
    await settle()
    expect(outline.loading.value).toBe(false)
    expect(outline.prompts.value.map(p => p.id)).toEqual([1, 3])
    expect(shell.outline.value.reachable).toBe(true)
    // The first read did not say the outline shows, so a second asks for headings, with the first one's tag.
    expect(server.asked).toEqual([false, true])
    expect(server.unchanged).toBe(1)
  })

  it('reports nothing to the frame until its outline answers for 20 prompts under three screens', async () => {
    layout.rowPx = 10
    server.rows = exchanges(20)
    let release!: () => void
    server.gate = new Promise(resolve => (release = resolve))
    const { outline, shell } = await mountChat()
    expect(outline.loading.value).toBe(true)
    expect(shell.outline.value.reachable).toBe(false)

    release()
    await settle()
    expect(outline.loading.value).toBe(false)
    expect(shell.outline.value.reachable).toBe(true)
  })

  it('shows at once, loading, for a conversation whose outline showed before, and stays under the threshold', async () => {
    localStorage.setItem(OUTLINE_SHOWN_KEY, JSON.stringify([ID]))
    server.rows = exchanges(3)
    let release!: () => void
    server.gate = new Promise(resolve => (release = resolve))
    const { outline, shell } = await mountChat()
    expect(outline.loading.value).toBe(true)
    expect(shell.outline.value.reachable).toBe(true)

    release()
    await settle()
    expect(outline.loading.value).toBe(false)
    expect(outline.prompts.value).toHaveLength(3)
    expect(shell.outline.value.reachable).toBe(true)
  })

  it('stays once shown though a deleted prompt takes the conversation under 20', async () => {
    layout.rowPx = 10
    server.rows = exchanges(20)
    const { conv, outline, shell } = await mountChat()
    expect(outline.shown.value).toBe(true)

    server.rows = server.rows.filter(r => r.id !== 39 && r.id !== 40)
    conv.messages.value = conv.messages.value.filter(m => m.id !== 39 && m.id !== 40)
    await settle()
    expect(server.outlineCalls).toBe(OPENED + 1)
    expect(outline.prompts.value.map(p => p.id)).toEqual(Array.from({ length: 19 }, (_, i) => 2 * i + 1))
    expect(shell.outline.value.reachable).toBe(true)
  })

  it('stays away for a short conversation opened after a long one, though its outline answers before its rows', async () => {
    server.rows = exchanges(172)
    const { conv, outline, shell } = await mountChat()
    expect(outline.shown.value).toBe(true)

    let release!: () => void
    short.rowsGate = new Promise(resolve => (release = resolve))
    const opening = conv.loadConversation(SHORT)
    await settle()
    // The long conversation's rows are still on screen, under the short one's outline.
    expect(outline.prompts.value.map(p => p.id)).toEqual([1001, 1003])
    expect(outline.shown.value).toBe(false)

    release()
    await opening
    await settle()
    expect(conv.messages.value.map(m => m.id)).toEqual([1001, 1002, 1003, 1004])
    expect(outline.shown.value).toBe(false)
    expect(shell.outline.value.reachable).toBe(false)
    expect(JSON.parse(localStorage.getItem(OUTLINE_SHOWN_KEY)!)).toEqual([ID])
  })

  it('marks no prompt of a newly opened conversation while the last one\'s rows are still on screen', async () => {
    server.rows = exchanges(172)
    const { conv, scroll, outline } = await mountChat()
    await scrollTo(scroll, 1000)
    expect(outline.currentId.value).toBe(257)

    let release!: () => void
    short.rowsGate = new Promise(resolve => (release = resolve))
    const opening = conv.loadConversation(SHORT)
    await settle()
    await scrollTo(scroll, 1100)
    expect(outline.currentId.value).toBeNull()

    release()
    await opening
    await settle()
    await scrollTo(scroll, 0)
    expect(outline.currentId.value).toBe(1003)
  })

  it('keeps no slot for an outline that failed to load, even one that showed before', async () => {
    server.rows = exchanges(20)
    server.outlineStatus = 500
    const fresh = await mountChat()
    expect(fresh.outline.failed.value).toBe(true)
    expect(fresh.outline.loading.value).toBe(false)
    expect(fresh.shell.outline.value.reachable).toBe(false)

    localStorage.setItem(OUTLINE_SHOWN_KEY, JSON.stringify([ID]))
    const remembered = await mountChat()
    expect(remembered.outline.failed.value).toBe(true)
    expect(remembered.shell.outline.value.reachable).toBe(false)
  })
})

describe('useChatOutline: keeping the outline current', () => {
  it('fetches it again for every row saved after the newest, and not for older rows loading or a reply still streaming', async () => {
    server.rows = exchanges(200)
    const { conv, outline } = await mountChat()
    expect(server.outlineCalls).toBe(OPENED)
    expect(outline.outline.value!.rows).toBe(400)

    await conv.loadOlderMessages()
    await settle()
    expect(conv.messages.value[0]!.id).toBeLessThan(247)
    expect(server.outlineCalls).toBe(OPENED)

    // A turn's prompt lands as it starts and its reply only at its end: Latest's range and End count both (D44).
    const prompt: Message = { id: 401, role: 'user', content: 'One more question', createdAt: '2024-12-05T08:00:00Z' }
    server.rows = [...server.rows, prompt]
    conv.messages.value = [...conv.messages.value, prompt]
    await settle()
    expect(server.outlineCalls).toBe(OPENED + 1)
    expect(outline.prompts.value.at(-1)!.id).toBe(401)
    expect(outline.outline.value!.rows).toBe(401)

    const bubble: Message = { _key: 'streaming', role: 'assistant', content: 'A reply on its way', createdAt: '2024-12-05T08:00:30Z' }
    conv.messages.value = [...conv.messages.value, bubble]
    await settle()
    expect(server.outlineCalls).toBe(OPENED + 1)

    const reply: Message = { id: 402, role: 'assistant', content: 'A reply on its way', createdAt: '2024-12-05T08:00:30Z' }
    server.rows = [...server.rows, reply]
    conv.messages.value = [...conv.messages.value.filter(m => m !== bubble), reply]
    await settle()
    expect(server.outlineCalls).toBe(OPENED + 2)
    expect(outline.outline.value!.rows).toBe(402)
  })

  it('fetches it again for a deleted reply, which moves every later prompt up a row (D37), and for a deleted prompt', async () => {
    server.rows = exchanges(200)
    const { conv, outline } = await mountChat()
    expect(outline.prompts.value.find(p => p.id === 399)!.row).toBe(399)

    server.rows = server.rows.filter(r => r.id !== 396)
    conv.messages.value = conv.messages.value.filter(m => m.id !== 396)
    await settle()
    expect(server.outlineCalls).toBe(OPENED + 1)
    expect(outline.outline.value!.rows).toBe(399)
    expect(outline.prompts.value.find(p => p.id === 397)!.row).toBe(396)
    expect(outline.prompts.value.at(-1)!.row).toBe(398)

    server.rows = server.rows.filter(r => r.id !== 397)
    conv.messages.value = conv.messages.value.filter(m => m.id !== 397)
    await settle()
    expect(server.outlineCalls).toBe(OPENED + 2)
    expect(outline.prompts.value.map(p => p.id).slice(-2)).toEqual([395, 399])
    expect(outline.outline.value!.rows).toBe(398)
  })

  it('fetches it twice for a turn, at its prompt and at its end, though its rounds land one at a time while it runs, then once per summary event', async () => {
    server.rows = exchanges(200)
    const { conv, outline } = await mountChat()
    expect(server.outlineCalls).toBe(OPENED)

    running.value = true
    land(conv, turnRows[0]!)
    await settle()
    expect(server.outlineCalls).toBe(OPENED + 1)
    expect(outline.prompts.value.at(-1)!.id).toBe(401)

    // As merges bring a turn's rounds while the stream is away.
    for (const row of turnRows.slice(1, -1)) {
      land(conv, row)
      await settle()
    }
    expect(server.outlineCalls).toBe(OPENED + 1)

    // The reply is saved before the turn ends, and the page's last merge brings it after.
    server.rows = [...server.rows, turnRows.at(-1)!]
    running.value = false
    await settle()
    conv.messages.value = [...conv.messages.value, turnRows.at(-1)!]
    await settle()
    expect(server.outlineCalls).toBe(OPENED + 2)
    expect(outline.outline.value).toEqual(served())
    expect(outline.outline.value!.rows).toBe(406)

    server.summarizing = true
    emitBus('conversation.outline', { conversationId: ID, summarizing: true })
    await settle()
    server.topics = [topic(9, 'Webhook 404s', 1, 406)]
    emitBus('conversation.outline', { conversationId: ID, summarizing: true })
    await settle()
    server.summarizing = false
    emitBus('conversation.outline', { conversationId: ID, summarizing: false })
    await settle()
    expect(server.outlineCalls).toBe(OPENED + 5)
    expect(outline.outline.value).toEqual(served())
  })

  it('fetches it at once for a request steered into the running reply, a prompt of the operator\'s, as for a turn\'s own', async () => {
    server.rows = exchanges(200)
    const { conv } = await mountChat()
    running.value = true
    land(conv, turnRows[0]!)
    await settle()
    land(conv, turnRows[1]!, turnRows[2]!)
    await settle()
    expect(server.outlineCalls).toBe(OPENED + 1)

    land(conv, { id: 407, role: 'user', messageKind: 'steer_ask', metadata: { text: 'Is staging among them?' },
      content: 'Question: Is staging among them?', createdAt: '2024-12-05T08:00:07Z' } as Message)
    await settle()

    expect(server.outlineCalls).toBe(OPENED + 2)
  })

  it('fetches nothing at once for a side\'s answer steered into the running reply, which is no prompt of the operator\'s (JF-692)', async () => {
    server.rows = exchanges(200)
    const { conv } = await mountChat()
    running.value = true
    land(conv, turnRows[0]!)
    await settle()
    land(conv, turnRows[1]!, turnRows[2]!)
    await settle()
    expect(server.outlineCalls).toBe(OPENED + 1)

    land(conv, { id: 407, role: 'user', messageKind: 'steer_redirect',
      metadata: { sideId: 9306, title: 'Find the hook', text: 'The deploy hook.' },
      content: 'From side conversation “Find the hook”:\n\nThe deploy hook.', createdAt: '2024-12-05T08:00:07Z' } as Message)
    await settle()

    expect(server.outlineCalls).toBe(OPENED + 1)
  })

  it('fetches it twice for a turn whose rows all land after its end, as the conversation stream brings them', async () => {
    server.rows = exchanges(200)
    const { conv, outline } = await mountChat()

    running.value = true
    land(conv, turnRows[0]!)
    await settle()
    server.rows = [...server.rows, ...turnRows.slice(1)]
    running.value = false
    await settle()
    expect(server.outlineCalls).toBe(OPENED + 1)

    conv.messages.value = [...conv.messages.value, ...turnRows.slice(1)]
    await settle()
    expect(server.outlineCalls).toBe(OPENED + 2)
    expect(outline.outline.value).toEqual(served())
  })

  it('fetches nothing at a turn\'s end when the last read already counted every row it wrote', async () => {
    server.rows = exchanges(200)
    const { conv, outline } = await mountChat()
    running.value = true
    land(conv, turnRows[0]!)
    await settle()
    land(conv, turnRows[1]!)
    await settle()

    // A summary's end read the outline after the reply was saved, and before the page merged it.
    server.rows = [...server.rows, ...turnRows.slice(2)]
    emitBus('conversation.outline', { conversationId: ID, summarizing: false })
    await settle()
    running.value = false
    await settle()
    conv.messages.value = [...conv.messages.value, ...turnRows.slice(2)]
    await settle()

    expect(server.outlineCalls).toBe(OPENED + 2)
    expect(outline.outline.value).toEqual(served())
  })

  it('fetches an outline that failed to load at a turn\'s prompt and as its rows land, and not at its end besides', async () => {
    localStorage.setItem(OUTLINE_SHOWN_KEY, JSON.stringify([ID]))
    server.rows = exchanges(200)
    server.outlineStatus = 500
    const { conv, outline } = await mountChat()
    expect(server.outlineCalls).toBe(FAILED_READ)

    running.value = true
    land(conv, turnRows[0]!)
    await settle()
    server.rows = [...server.rows, ...turnRows.slice(1)]
    running.value = false
    await settle()
    expect(server.outlineCalls).toBe(2 * FAILED_READ)

    server.outlineStatus = 200
    conv.messages.value = [...conv.messages.value, ...turnRows.slice(1)]
    await settle()
    expect(server.outlineCalls).toBe(2 * FAILED_READ + 1)
    expect(outline.outline.value).toEqual(served())
    expect(outline.failed.value).toBe(false)
  })

  it('fetches it at a turn\'s end when the read its prompt made failed', async () => {
    server.rows = exchanges(200)
    const { conv, outline } = await mountChat()
    running.value = true
    server.outlineStatus = 500
    land(conv, turnRows[0]!)
    await settle()
    expect(server.outlineCalls).toBe(OPENED + FAILED_READ)
    expect(outline.failed.value).toBe(true)

    server.outlineStatus = 200
    server.rows = [...server.rows, ...turnRows.slice(1)]
    running.value = false
    await settle()
    conv.messages.value = [...conv.messages.value, ...turnRows.slice(1)]
    await settle()
    expect(server.outlineCalls).toBe(OPENED + FAILED_READ + 1)
    expect(outline.outline.value).toEqual(served())
    expect(outline.failed.value).toBe(false)
  })

  it('fetches it at once for a row deleted while a reply runs, which moves every later prompt up a row (D37)', async () => {
    server.rows = exchanges(200)
    const { conv, outline } = await mountChat()
    running.value = true
    await settle()

    server.rows = server.rows.filter(r => r.id !== 396)
    conv.messages.value = conv.messages.value.filter(m => m.id !== 396)
    await settle()

    expect(server.outlineCalls).toBe(OPENED + 1)
    expect(outline.prompts.value.find(p => p.id === 397)!.row).toBe(396)
  })

  it('asks whether the outline changed since its last read, and keeps the one it holds when it has not', async () => {
    server.rows = exchanges(20)
    const { outline } = await mountChat()
    // Its first read did not say it shows; the second, which does, finds it unchanged.
    expect(server.tags).toEqual([null, '"v1"'])
    expect(server.unchanged).toBe(1)
    const held = outline.outline.value

    for (const handler of bus.openHandlers) handler()
    await settle()
    expect(server.tags.at(-1)).toBe('"v1"')
    expect(server.unchanged).toBe(2)
    expect(outline.outline.value).toBe(held)
    expect(outline.failed.value).toBe(false)

    server.topics = [topic(3, 'Webhook 404s', 1, 10)]
    for (const handler of bus.openHandlers) handler()
    await settle()
    expect(server.tags.at(-1)).toBe('"v1"')
    expect(server.unchanged).toBe(2)
    expect(outline.outline.value).toEqual(served())

    for (const handler of bus.openHandlers) handler()
    await settle()
    expect(server.tags.at(-1)).toBe('"v2"')
    expect(server.unchanged).toBe(3)
  })

  it('asks a conversation opened next for its whole outline, never with the last one\'s tag', async () => {
    server.rows = exchanges(20)
    const { conv } = await mountChat()
    let sent: string | null | undefined
    registerEndpoint(`/api/conversations/${SHORT}/outline`, (event) => {
      sent = getHeader(event, 'if-none-match') ?? null
      return outlineOf(short.rows)
    })

    await openConversation(conv, SHORT)

    expect(sent).toBeNull()
  })
})

/** A turn's rows: its prompt, two rounds of a call and its result, and its reply. */
const turnRows: Message[] = [
  { id: 401, role: 'user', content: 'One more question', createdAt: '2024-12-05T08:00:00Z' },
  { id: 402, role: 'assistant', content: 'Let me look', createdAt: '2024-12-05T08:00:05Z' },
  { id: 403, role: 'tool', content: '{"status":404}', createdAt: '2024-12-05T08:00:06Z' },
  { id: 404, role: 'assistant', content: 'And again', createdAt: '2024-12-05T08:00:10Z' },
  { id: 405, role: 'tool', content: '{"status":200}', createdAt: '2024-12-05T08:00:11Z' },
  { id: 406, role: 'assistant', content: 'It answers now', createdAt: '2024-12-05T08:00:20Z' },
]

/** Rows the server saved and a merge then brought to the page. */
function land(conv: UseChatConversation, ...rows: Message[]) {
  server.rows = [...server.rows, ...rows]
  conv.messages.value = [...conv.messages.value, ...rows]
}

describe('useChatOutline: the prompt in view (scroll-spy)', () => {
  it('is the last prompt whose row starts above the reading line', async () => {
    server.rows = exchanges(172)
    const { scroll, outline } = await mountChat()
    // The window opens at 247, so row i of the scroller is message 247 + i.
    await scrollTo(scroll, 1000)
    expect(outline.currentId.value).toBe(257)
    await scrollTo(scroll, 1050)
    expect(outline.currentId.value).toBe(257)
    await scrollTo(scroll, 1150)
    expect(outline.currentId.value).toBe(259)
  })

  it('is the last prompt in view once the reader is at the bottom', async () => {
    server.rows = exchanges(172)
    const { scroll, outline } = await mountChat()
    await scrollTo(scroll, 9400)
    expect(outline.currentId.value).toBe(343)
  })

  it('is the prompt before the loaded rows while none has reached the reading line', async () => {
    layout.header = 200
    server.rows = exchanges(172)
    const { scroll, outline } = await mountChat()
    await scrollTo(scroll, 0)
    expect(outline.currentId.value).toBe(245)
  })
})

describe('useChatOutline: jumping (M1 D38, M1-52)', () => {
  it('loads the older pages up to a prompt, puts it at the top, stops following and says where it went', async () => {
    server.rows = exchanges(172)
    const { conv, scroll, outline, announced } = await mountChat()
    const target = outline.prompts.value.find(p => p.id === 151)!

    await outline.jump(target)
    await settle()

    // Row 151 arrived with the first page, 400 px down a 400 px view, so a second page loaded to keep it a screen clear
    // of the top, where older rows would load under it.
    expect(conv.messages.value[0]!.id).toBe(47)
    const at = (151 - 47) * 100
    expect(scroll.messagesEl.value!.scrollTop).toBe(at - 24)
    expect(scroll.scrolledAway.value).toBe(true)
    expect(outline.currentId.value).toBe(151)
    // M1-52 wraps the whole row as the mockup does (-mx-3 px-3 py-2): 12 px past each side of the column, 8 px above and below.
    expect(outline.highlight.value).toEqual({ top: at - 8, left: -12, width: 624, height: 116, fading: false })
    expect(announced).toEqual(['', 'Showing: Prompt 151 about the webhook, 5 Dec 2024'])
    expect(server.outlineCalls).toBe(OPENED)
  })

  it('announces a prompt sent on the hour with its minutes, and its day when that is not today', async () => {
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(new Date('2024-12-05T06:00:00Z'))
    const onTheHour: Record<number, string> = { 149: '2024-12-04T15:00:00Z', 151: '2024-12-05T03:00:00Z' }
    server.rows = exchanges(172).map(m => ({ ...m, createdAt: onTheHour[m.id!] ?? m.createdAt }))
    const { outline, announced } = await mountChat()

    await outline.jump(outline.prompts.value.find(p => p.id === 151)!)
    await settle()
    expect(announced).toEqual(['', 'Showing: Prompt 151 about the webhook, 3:00 am'])

    await outline.jump(outline.prompts.value.find(p => p.id === 149)!)
    await settle()
    expect(announced.slice(2)).toEqual(['', 'Showing: Prompt 149 about the webhook, 4 Dec, 3:00 pm'])
  })

  it('stops loading at a prompt deleted since the outline loaded, says it is gone and fetches the outline again', async () => {
    server.rows = exchanges(172)
    const { conv, scroll, outline, announced } = await mountChat()
    const target = outline.prompts.value.find(p => p.id === 151)!
    server.rows = server.rows.filter(r => r.id !== 151 && r.id !== 152)
    expect(scroll.messagesEl.value!.scrollTop).toBe(0)

    await outline.jump(target)
    await settle()

    // One older page reaches past row 151, so no page older than it loads, and the view stays on row 247.
    expect(conv.messages.value[0]!.id).toBe(145)
    expect(conv.hasOlderMessages.value).toBe(true)
    expect(scroll.messagesEl.value!.scrollTop).toBe(conv.messages.value.findIndex(m => m.id === 247) * 100)
    expect(outline.highlight.value).toBeNull()
    expect(announced).toEqual(['', 'That prompt is no longer in this conversation'])
    expect(server.outlineCalls).toBe(OPENED + 1)
    expect(outline.prompts.value.map(p => p.id).filter(id => id >= 149 && id <= 155)).toEqual([149, 153, 155])
  })

  it('says nothing and keeps its outline when the older pages fail to load', async () => {
    server.rows = exchanges(172)
    const { conv, scroll, outline, announced } = await mountChat()
    const first = conv.messages.value[0]!.id
    const top = scroll.messagesEl.value!.scrollTop
    server.olderDown = true

    await outline.jump(outline.prompts.value.find(p => p.id === 151)!)
    await settle()

    expect(conv.messages.value[0]!.id).toBe(first)
    expect(conv.hasOlderMessages.value).toBe(true)
    expect(scroll.messagesEl.value!.scrollTop).toBe(top)
    expect(outline.highlight.value).toBeNull()
    expect(announced).toEqual([])
    expect(server.outlineCalls).toBe(OPENED)
  })

  it('puts a target a screen clear of the older-row band, so the scroll its reveal fires loads nothing under it', async () => {
    // jsdom has no ResizeObserver, and useChatScroll listens for scrolls only beside one.
    vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} })
    layout.rowPx = 101
    server.rows = exchanges(172)
    const { conv, scroll, outline } = await mountChat()

    await outline.jump(outline.prompts.value.find(p => p.id === 151)!)
    await settle()
    const first = conv.messages.value[0]!.id!
    const el = scroll.messagesEl.value!
    el.dispatchEvent(new Event('scroll'))
    await settle()

    expect(conv.messages.value[0]!.id).toBe(first)
    const at = (151 - first) * 101
    expect(el.scrollTop).toBe(at - 24)
    expect(el.scrollTop).toBeGreaterThan(400)
    expect(outline.highlight.value!.top).toBe(at - 8)
  })

  it('keeps the highlight on its row when older rows load above it', async () => {
    server.rows = exchanges(172)
    const { conv, scroll, outline } = await mountChat()
    await outline.jump(outline.prompts.value.find(p => p.id === 151)!)
    await settle()
    expect(conv.messages.value[0]!.id).toBe(47)

    await conv.loadOlderMessages(scroll.keepViewport)
    await settle()

    expect(conv.messages.value[0]!.id).toBe(1)
    expect(outline.highlight.value).toEqual({ top: 150 * 100 - 8, left: -12, width: 624, height: 116, fading: false })
  })

  it('holds the highlight, fades it, then takes it away', async () => {
    server.rows = exchanges(172)
    const { outline } = await mountChat()
    stillClock()
    await outline.jump(outline.prompts.value.at(-2)!)
    await settle()
    expect(outline.highlight.value?.fading).toBe(false)

    vi.advanceTimersByTime(HOLD_MS)
    expect(outline.highlight.value?.fading).toBe(true)
    vi.advanceTimersByTime(FADE_MS - 1)
    expect(outline.highlight.value?.fading).toBe(true)
    vi.advanceTimersByTime(1)
    expect(outline.highlight.value).toBeNull()
  })

  it('holds the highlight still under reduced motion, then takes it away', async () => {
    vi.stubGlobal('matchMedia', (query: string) => ({ matches: query === '(prefers-reduced-motion: reduce)' }))
    server.rows = exchanges(172)
    const { outline } = await mountChat()
    stillClock()
    await outline.jump(outline.prompts.value.at(-2)!)
    await settle()

    vi.advanceTimersByTime(HOLD_STILL_MS - 1)
    expect(outline.highlight.value?.fading).toBe(false)
    vi.advanceTimersByTime(1)
    expect(outline.highlight.value).toBeNull()
  })

  it('goes to Latest\'s first row, its first prompt, every page loaded, puts it at the top and highlights it', async () => {
    // A header above the rows, so row 1 at the top of the view is not the scroller's own top.
    layout.header = 40
    server.rows = exchanges(172)
    const { conv, scroll, outline, announced } = await mountChat()
    expect(conv.messages.value[0]!.id).toBeGreaterThan(1)

    await outline.jumpToHeading()
    await settle()

    expect(conv.messages.value[0]!.id).toBe(1)
    expect(conv.hasOlderMessages.value).toBe(false)
    expect(scroll.messagesEl.value!.scrollTop).toBe(40 - 24)
    expect(scroll.scrolledAway.value).toBe(true)
    expect(outline.currentId.value).toBe(1)
    expect(outline.highlight.value).toEqual({ top: 40 - 8, left: -12, width: 624, height: 116, fading: false })
    expect(announced).toEqual(['', 'Showing: Prompt 1 about the webhook, 5 Dec 2024'])
  })

  it('goes to Latest\'s first row when the conversation opens with a row that is no prompt', async () => {
    layout.header = 40
    server.rows = exchanges(172).map(m => (m.id === 1 ? { ...m, role: 'assistant', content: 'Welcome back' } : m))
    const { conv, scroll, outline, announced } = await mountChat()
    expect(outline.prompts.value[0]!.row).toBe(3)

    await outline.jumpToHeading()
    await settle()

    expect(conv.messages.value[0]!.id).toBe(1)
    expect(scroll.messagesEl.value!.scrollTop).toBe(40 - 24)
    expect(scroll.scrolledAway.value).toBe(true)
    expect(outline.highlight.value).toEqual({ top: 40 - 8, left: -12, width: 624, height: 116, fading: false })
    expect(announced).toEqual(['', 'Showing: the beginning of the conversation'])
  })

  it('stays put and says nothing for Latest or Beginning when the older pages fail to load', async () => {
    server.rows = exchanges(172)
    const { conv, scroll, outline, announced } = await mountChat()
    const first = conv.messages.value[0]!.id
    await scrollTo(scroll, 2000)
    server.olderDown = true

    await outline.jumpToHeading()
    await settle()
    await outline.jumpToStart()
    await settle()

    expect(conv.messages.value[0]!.id).toBe(first)
    expect(conv.hasOlderMessages.value).toBe(true)
    expect(scroll.messagesEl.value!.scrollTop).toBe(2000)
    expect(outline.highlight.value).toBeNull()
    expect(announced).toEqual([])
  })

  it('goes to the very top for Beginning, every page loaded, highlights row 1, and back to following for End', async () => {
    layout.header = 40
    server.rows = exchanges(172)
    const { conv, scroll, outline, announced } = await mountChat()

    await outline.jumpToStart()
    await settle()
    expect(conv.messages.value[0]!.id).toBe(1)
    expect(conv.hasOlderMessages.value).toBe(false)
    expect(scroll.messagesEl.value!.scrollTop).toBe(0)
    expect(scroll.scrolledAway.value).toBe(true)
    expect(outline.highlight.value).toEqual({ top: 40 - 8, left: -12, width: 624, height: 116, fading: false })
    expect(announced).toEqual(['', 'Showing: the beginning of the conversation'])

    outline.jumpToEnd()
    flushRaf()
    await settle()
    expect(scroll.messagesEl.value!.scrollTop).toBe(40 + 344 * 100 - 400)
    expect(scroll.scrolledAway.value).toBe(false)
    expect(announced.at(-1)).toBe('Showing: the latest message')
  })
})

describe('useChatOutline: a jump cut short by another conversation', () => {
  const jumps: Array<[string, (outline: UseChatOutline) => Promise<void>]> = [
    ['a prompt', outline => outline.jump(outline.prompts.value.find(p => p.id === 151)!)],
    ['Latest', outline => outline.jumpToHeading()],
    ['Beginning', outline => outline.jumpToStart()],
  ]
  // The abandoned page answers once the next conversation's first page has (or before it has): its rows, its view and
  // the page's live region are the next conversation's, and a jump made in the last one touches none of them.
  for (const [target, start] of jumps) {
    for (const nextAnswersFirst of [true, false]) {
      it(`ends a jump to ${target} when another conversation opens while an older page is on its way, the next one's rows answering ${nextAnswersFirst ? 'first' : 'last'}`, async () => {
        server.rows = exchanges(172)
        // A reply of two rows at its end, so its first page does not hold as many rows as the first one's: a jump still
        // running would read the same count as no page loaded, and stop.
        const followUp: Message = { id: 401, role: 'assistant', content: 'A follow-up', createdAt: '2024-12-05T08:00:00Z' }
        short.rows = [...exchanges(200), followUp].map(m => ({ ...m, id: m.id! + 1000 }))
        const { conv, scroll, outline, announced } = await mountChat()
        await scrollTo(scroll, 2000)
        let releaseOlder!: () => void
        server.olderGate = new Promise(resolve => (releaseOlder = resolve))
        const jumping = start(outline)
        await settle()

        let releaseNext!: () => void
        short.rowsGate = new Promise(resolve => (releaseNext = resolve))
        const opening = conv.loadConversation(SHORT)
        await settle()
        if (nextAnswersFirst) {
          releaseNext()
          await opening
          await settle()
        }
        releaseOlder()
        await settle()
        releaseNext()
        await opening
        await jumping
        await settle()

        expect(conv.messages.value[0]!.id).toBe(1303)
        expect(conv.messages.value.at(-1)!.id).toBe(1401)
        expect(scroll.messagesEl.value!.scrollTop).toBe(2000)
        expect(scroll.scrolledAway.value).toBe(false)
        expect(outline.highlight.value).toBeNull()
        expect(announced).toEqual([])
      })
    }
  }
})

/** A topic over rows `from` to `to`, whose message ids are their row numbers here. */
const topic = (id: number, heading: string, from: number, to: number): OutlineTopic => ({ id, heading, from, to, firstId: from, lastId: to })

describe('useChatOutline: topic headings (JF-691)', () => {
  it('asks for headings once the outline shows, and from the first load of one that showed before', async () => {
    server.rows = exchanges(20)
    await mountChat()
    expect(server.asked).toEqual([false, true])

    server.asked = []
    await mountChat()
    expect(server.asked).toEqual([true])
  })

  it('never asks for headings for a conversation whose outline does not show', async () => {
    layout.rowPx = 10
    server.rows = exchanges(19)
    const { outline } = await mountChat()
    expect(outline.shown.value).toBe(false)
    expect(server.asked).toEqual([false])
  })

  it('fetches the outline again when a summary starts or ends in the open conversation, and not in another', async () => {
    server.rows = exchanges(20)
    const { outline } = await mountChat()
    server.topics = [topic(3, 'Webhook 404s', 1, 10)]

    emitBus('conversation.outline', { conversationId: SHORT, summarizing: true })
    await settle()
    expect(server.outlineCalls).toBe(OPENED)

    emitBus('conversation.outline', { conversationId: ID, summarizing: false })
    await settle()
    expect(server.outlineCalls).toBe(OPENED + 1)
    expect(outline.outline.value!.topics).toEqual([topic(3, 'Webhook 404s', 1, 10)])
  })

  it('fetches the outline again each time the event stream reconnects, for a summary\'s end it missed', async () => {
    server.rows = exchanges(20)
    const { outline } = await mountChat()
    server.topics = [topic(3, 'Webhook 404s', 1, 10)]

    for (const handler of bus.openHandlers) handler()
    await settle()

    expect(server.outlineCalls).toBe(OPENED + 1)
    expect(outline.outline.value!.topics).toEqual([topic(3, 'Webhook 404s', 1, 10)])
  })

  it('places the reader in the topic holding the row in view, its last row included, and in Latest past the last topic', async () => {
    server.rows = exchanges(172)
    server.topics = [topic(3, 'One', 1, 250), topic(4, 'Two', 251, 300)]
    const { scroll, outline } = await mountChat()

    // The window opens at 247, so row i of the scroller is message 247 + i, and the reading line is 96 px down.
    await scrollTo(scroll, 0)
    expect(outline.currentGroup.value).toBe('t-3')
    await scrollTo(scroll, 300)
    expect([outline.currentId.value, outline.currentGroup.value]).toEqual([249, 't-3'])
    await scrollTo(scroll, 400)
    expect([outline.currentId.value, outline.currentGroup.value]).toEqual([251, 't-4'])
    await scrollTo(scroll, 5300)
    expect(outline.currentGroup.value).toBe('t-4')
    await scrollTo(scroll, 5400)
    expect([outline.currentId.value, outline.currentGroup.value]).toEqual([301, 'latest'])
  })

  it('remembers each conversation\'s folds in this browser, and forgets the oldest conversation past 200 (D42)', async () => {
    server.rows = exchanges(20)
    server.topics = [topic(3, 'One', 1, 20)]
    localStorage.setItem(OUTLINE_FOLDED_KEY, JSON.stringify(Array.from({ length: 200 }, (_, i) => [5000 + i, ['latest']])))
    const first = await mountChat()
    expect(first.outline.folded.value).toEqual([])

    first.outline.setFolded('t-3', true)
    first.outline.setFolded('latest', true)
    first.outline.setFolded('t-3', false)
    expect(first.outline.folded.value).toEqual(['latest'])
    const kept = JSON.parse(localStorage.getItem(OUTLINE_FOLDED_KEY)!) as Array<[number, string[]]>
    expect([kept.length, kept[0], kept.at(-1)]).toEqual([200, [5001, ['latest']], [ID, ['latest']]])

    const again = await mountChat()
    expect(again.outline.folded.value).toEqual(['latest'])
    await openConversation(again.conv, SHORT)
    expect(again.outline.folded.value).toEqual([])
  })

  it('keeps no entry for a conversation once nothing in it is folded', async () => {
    server.rows = exchanges(20)
    const { outline } = await mountChat()

    outline.setFolded('latest', true)
    expect(JSON.parse(localStorage.getItem(OUTLINE_FOLDED_KEY)!)).toEqual([[ID, ['latest']]])
    outline.setFolded('latest', false)
    expect(JSON.parse(localStorage.getItem(OUTLINE_FOLDED_KEY)!)).toEqual([])
  })

  it('jumps to a topic\'s first row, loading the older pages up to it, and says its heading', async () => {
    server.rows = exchanges(172)
    server.topics = [topic(3, 'Telegram webhook 404s', 1, 150), topic(4, 'Rotating the bot token', 151, 300)]
    const { conv, scroll, outline, announced } = await mountChat()

    await outline.jumpToGroup('t-4')
    await settle()

    expect(conv.messages.value[0]!.id).toBe(47)
    const at = (151 - 47) * 100
    expect(scroll.messagesEl.value!.scrollTop).toBe(at - 24)
    expect(scroll.scrolledAway.value).toBe(true)
    expect(outline.highlight.value).toEqual({ top: at - 8, left: -12, width: 624, height: 116, fading: false })
    expect(announced).toEqual(['', 'Showing: Rotating the bot token'])
  })

  it('jumps to the first topic with every page loaded, and to Latest\'s first prompt once topics have come', async () => {
    layout.header = 40
    server.rows = exchanges(172)
    server.topics = [topic(3, 'Telegram webhook 404s', 1, 150), topic(4, 'Rotating the bot token', 151, 300)]
    const { conv, scroll, outline, announced } = await mountChat()

    await outline.jumpToGroup('t-3')
    await settle()
    expect(conv.messages.value[0]!.id).toBe(1)
    expect(conv.hasOlderMessages.value).toBe(false)
    expect(scroll.messagesEl.value!.scrollTop).toBe(40 - 24)
    expect(announced).toEqual(['', 'Showing: Telegram webhook 404s'])

    await outline.jumpToGroup('latest')
    await settle()
    expect(scroll.messagesEl.value!.scrollTop).toBe(40 + 300 * 100 - 24)
    expect(outline.currentId.value).toBe(301)
    expect(announced.slice(2)).toEqual(['', 'Showing: Prompt 301 about the webhook, 5 Dec 2024'])
  })

  it('places the reader in Latest past the last topic while a reply runs, though Latest holds no prompt', async () => {
    server.rows = [...exchanges(172), { id: 345, role: 'assistant', content: 'A background result, read', createdAt: '2024-12-06T01:00:00Z' }]
    server.topics = [topic(3, 'One', 1, 250), topic(4, 'Two', 251, 344)]
    const { scroll, outline } = await mountChat()

    await scrollTo(scroll, 1_000_000)
    expect(outline.currentGroup.value).toBe('t-4')

    running.value = true
    await nextTick()
    expect(outline.currentGroup.value).toBe('latest')
  })

  it('goes from a Latest holding no prompt to the first row past the last topic, loading no older page', async () => {
    server.rows = [...exchanges(172), { id: 345, role: 'assistant', content: 'A background result, read', createdAt: '2024-12-06T01:00:00Z' }]
    server.topics = [topic(3, 'One', 1, 250), topic(4, 'Two', 251, 344)]
    const { conv, scroll, outline, announced } = await mountChat()
    running.value = true
    await nextTick()
    const first = conv.messages.value[0]!.id

    await outline.jumpToGroup('latest')
    await settle()

    // Row 345 is the last: the view goes as far down as it can, and the highlight wraps the row.
    expect(conv.messages.value[0]!.id).toBe(first)
    const at = conv.messages.value.findIndex(m => m.id === 345) * 100
    const el = scroll.messagesEl.value!
    expect(el.scrollTop).toBe(el.scrollHeight - 400)
    expect(outline.highlight.value).toEqual({ top: at - 8, left: -12, width: 624, height: 116, fading: false })
    expect(announced).toEqual(['', 'Showing: Latest (not yet summarized)'])
  })

  it('goes from a Latest holding no prompt and no row yet to the newest row, following again', async () => {
    server.rows = exchanges(172)
    server.topics = [topic(3, 'One', 1, 250), topic(4, 'Two', 251, 344)]
    const { conv, scroll, outline, announced } = await mountChat()
    running.value = true
    await nextTick()
    const first = conv.messages.value[0]!.id
    await scrollTo(scroll, 0)

    await outline.jumpToGroup('latest')
    flushRaf()
    await settle()

    expect(conv.messages.value[0]!.id).toBe(first)
    const el = scroll.messagesEl.value!
    expect(el.scrollTop).toBe(el.scrollHeight - 400)
    expect(scroll.scrolledAway.value).toBe(false)
    expect(announced).toEqual(['', 'Showing: the latest message'])
  })

  for (const [opener, row, lands] of [
    ['an announce card, which the transcript shows as a row, opens it, to that card', { id: 151, role: 'user', messageKind: 'subagent_announce', content: 'Subagent finished' }, '151'],
    ['a tool row, which no row of the transcript shows, opens it, to its first row shown', { id: 151, role: 'tool', content: '{"ok":true}' }, '152'],
  ] as const) {
    it(`jumps to a topic that ${opener}`, async () => {
      server.rows = exchanges(172).map(m => (m.id === 151 ? { ...row, createdAt: m.createdAt } as Message : m))
      server.topics = [topic(3, 'Telegram webhook 404s', 1, 150), topic(4, 'Rotating the bot token', 151, 300)]
      const { scroll, outline, announced } = await mountChat()

      await outline.jumpToGroup('t-4')
      await settle()

      const el = scroll.messagesEl.value!
      const at = [...el.querySelectorAll<HTMLElement>('[data-message-id]')].findIndex(r => r.dataset.messageId === lands) * 100
      expect(at).toBeGreaterThan(0)
      expect(el.scrollTop).toBe(at - 24)
      expect(outline.highlight.value).toEqual({ top: at - 8, left: -12, width: 624, height: 116, fading: false })
      expect(announced).toEqual(['', 'Showing: Rotating the bot token'])
      expect(server.outlineCalls).toBe(OPENED)
    })
  }

  it('goes to the newest row, following again, for a last topic of rows no row of the transcript shows', async () => {
    server.rows = [...exchanges(172), { id: 345, role: 'tool', content: '{"ok":true}', createdAt: '2024-12-06T01:00:00Z' }]
    server.topics = [topic(3, 'One', 1, 344), topic(4, 'A tool call', 345, 345)]
    const { scroll, outline, announced } = await mountChat()
    await scrollTo(scroll, 0)

    await outline.jumpToGroup('t-4')
    flushRaf()
    await settle()

    const el = scroll.messagesEl.value!
    expect(el.scrollTop).toBe(el.scrollHeight - 400)
    expect(scroll.scrolledAway.value).toBe(false)
    expect(announced).toEqual(['', 'Showing: the latest message'])
    expect(server.outlineCalls).toBe(OPENED)
  })

  it('jumps to the row left first in a topic whose first row was deleted since it loaded, and fetches the outline again', async () => {
    server.rows = exchanges(172)
    server.topics = [topic(3, 'One', 1, 150), topic(4, 'Two', 151, 300)]
    const { scroll, outline, announced } = await mountChat()
    server.rows = server.rows.filter(r => r.id !== 151)

    await outline.jumpToGroup('t-4')
    await settle()

    const el = scroll.messagesEl.value!
    const at = [...el.querySelectorAll<HTMLElement>('[data-message-id]')].findIndex(r => r.dataset.messageId === '152') * 100
    expect(el.scrollTop).toBe(at - 24)
    expect(outline.highlight.value).toEqual({ top: at - 8, left: -12, width: 624, height: 116, fading: false })
    expect(announced).toEqual(['', 'Showing: Two'])
    expect(server.outlineCalls).toBe(OPENED + 1)
  })

  it('fetches the outline again, moving nothing and saying the topic changed, for a topic whose rows were all deleted since it loaded', async () => {
    server.rows = exchanges(172)
    server.topics = [topic(3, 'One', 1, 150), topic(4, 'Two', 151, 152), topic(5, 'Three', 153, 300)]
    const { conv, scroll, outline, announced } = await mountChat()
    server.rows = server.rows.filter(r => r.id !== 151 && r.id !== 152)
    expect(scroll.messagesEl.value!.scrollTop).toBe(0)

    await outline.jumpToGroup('t-4')
    await settle()

    // One older page reaches past row 151, so no page older than it loads, and the view stays on row 247.
    expect(conv.messages.value[0]!.id).toBe(145)
    expect(scroll.messagesEl.value!.scrollTop).toBe(conv.messages.value.findIndex(m => m.id === 247) * 100)
    expect(outline.highlight.value).toBeNull()
    expect(announced).toEqual(['', 'That topic has changed; the outline is updated'])
    expect(server.outlineCalls).toBe(OPENED + 1)
  })

  it('fetches the outline again, moving nothing and saying the topic changed, for a first topic whose rows were all deleted since it loaded', async () => {
    server.rows = exchanges(172)
    server.topics = [topic(3, 'One', 1, 2), topic(4, 'Two', 3, 300)]
    const { conv, scroll, outline, announced } = await mountChat()
    server.rows = server.rows.filter(r => r.id !== 1 && r.id !== 2)

    await outline.jumpToGroup('t-3')
    await settle()

    expect(conv.messages.value[0]!.id).toBe(3)
    expect(conv.hasOlderMessages.value).toBe(false)
    expect(scroll.messagesEl.value!.scrollTop).toBe(conv.messages.value.findIndex(m => m.id === 247) * 100)
    expect(outline.highlight.value).toBeNull()
    expect(announced).toEqual(['', 'That topic has changed; the outline is updated'])
    expect(server.outlineCalls).toBe(OPENED + 1)
  })

  it('jumps to the row left first in a first topic whose first row was deleted since it loaded, and fetches the outline again', async () => {
    server.rows = exchanges(172)
    server.topics = [topic(3, 'One', 1, 150), topic(4, 'Two', 151, 300)]
    const { conv, scroll, outline, announced } = await mountChat()
    server.rows = server.rows.filter(r => r.id !== 1)

    await outline.jumpToGroup('t-3')
    await settle()

    expect(conv.messages.value[0]!.id).toBe(2)
    expect(scroll.messagesEl.value!.scrollTop).toBe(0)
    expect(outline.highlight.value).toEqual({ top: -8, left: -12, width: 624, height: 116, fading: false })
    expect(announced).toEqual(['', 'Showing: One'])
    expect(server.outlineCalls).toBe(OPENED + 1)
  })
})
