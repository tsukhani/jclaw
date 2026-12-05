import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { getQuery, setResponseStatus } from 'h3'
import { defineComponent, h, nextTick, ref } from 'vue'
import { useChatConversation, type UseChatConversation } from '~/composables/useChatConversation'
import { useChatScroll, type UseChatScroll } from '~/composables/useChatScroll'
import { FADE_MS, HOLD_MS, HOLD_STILL_MS, OUTLINE_SHOWN_KEY, useChatOutline, type UseChatOutline } from '~/composables/useChatOutline'
import { createChatShell, type ChatShellFrame } from '~/composables/useChatShell'
import type { Agent, ConversationOutline, Message } from '~/types/api'

const ID = 7
const AGENTS = [{ id: 1, name: 'main', isMain: true }] as unknown as Agent[]

// The server's side: the conversation's rows, answered as the messages and outline endpoints answer them.
interface Server { rows: Message[], outlineCalls: number, outlineStatus: number, gate: Promise<void> | null }
let server: Server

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
    timezone: 'UTC',
    prompts: rows.filter(r => r.role === 'user').map(r => ({
      id: r.id!, row: rows.indexOf(r) + 1, createdAt: r.createdAt, receivedAt: null, line: r.content!, text: r.content!, attachments: [],
    })),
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

beforeEach(() => {
  server = { rows: [], outlineCalls: 0, outlineStatus: 200, gate: null }
  layout = { rowPx: 100, client: 400, header: 0 }
  registerEndpoint(`/api/conversations/${ID}/messages`, (event) => {
    const q = getQuery(event)
    const older = q.before == null ? server.rows : server.rows.filter(r => r.id! < Number(q.before))
    return older.slice(-Number(q.limit))
  })
  registerEndpoint(`/api/conversations/${ID}/usage`, () => [])
  registerEndpoint(`/api/conversations/${ID}/outline`, async (event) => {
    server.outlineCalls++
    if (server.gate) await server.gate
    if (server.outlineStatus !== 200) {
      setResponseStatus(event, server.outlineStatus)
      return { error: 'down' }
    }
    return outlineOf(server.rows)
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

afterEach(() => {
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
  await mountSuspended(defineComponent({
    setup() {
      conv = useChatConversation({ agents: ref(AGENTS), selectedAgentId: ref<number | null>(null), hooks: {} })
      scroll = useChatScroll(ref(false), ref(''), conv.loadOlderMessages)
      shell = createChatShell({ settleMs: 0 })
      outline = useChatOutline({
        conversationId: conv.selectedConvoId,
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
      })
      const setScroller = (el: unknown) => {
        if (el instanceof HTMLElement && !laid.has(el)) {
          laid.add(el)
          lay(el)
        }
        scroller = el instanceof HTMLElement ? el : null
        scroll.messagesEl.value = scroller
      }
      return () => h('div', { 'data-testid': 'scroller', 'ref': setScroller }, [
        h('div', conv.messages.value.map(m => h('div', { 'key': m.id, 'data-message-id': m.id }, [h('div', m.content ?? '')]))),
      ])
    },
  }))
  if (open) await openConversation(conv)
  return { conv, scroll, outline, shell, announced }
}

async function openConversation(conv: UseChatConversation) {
  await conv.loadConversation(ID)
  await settle()
}

async function settle() {
  for (let i = 0; i < 5; i++) {
    await flushPromises()
    await nextTick()
  }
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

  it('reports nothing to the frame until its outline answers', async () => {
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
    expect(server.outlineCalls).toBe(2)
    expect(outline.prompts.value.map(p => p.id)).not.toContain(39)
    expect(outline.prompts.value).toHaveLength(19)
    expect(shell.outline.value.reachable).toBe(true)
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
  it('fetches it again for a new prompt and a deleted one, and not for a reply or older rows loading', async () => {
    server.rows = exchanges(200)
    const { conv, outline } = await mountChat()
    expect(server.outlineCalls).toBe(1)

    await conv.loadOlderMessages()
    await settle()
    expect(conv.messages.value[0]!.id).toBeLessThan(247)
    expect(server.outlineCalls).toBe(1)

    conv.messages.value = [...conv.messages.value, { id: 401, role: 'assistant', content: 'A late reply', createdAt: '2024-12-05T08:00:00Z' }]
    await settle()
    expect(server.outlineCalls).toBe(1)

    const prompt: Message = { id: 403, role: 'user', content: 'One more question', createdAt: '2024-12-05T08:01:00Z' }
    server.rows = [...server.rows, prompt]
    conv.messages.value = [...conv.messages.value, prompt]
    await settle()
    expect(server.outlineCalls).toBe(2)
    expect(outline.prompts.value.at(-1)!.id).toBe(403)

    conv.messages.value = conv.messages.value.filter(m => m.id !== 399)
    await settle()
    expect(server.outlineCalls).toBe(3)
  })
})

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
    expect(scroll.messagesEl.value!.scrollTop).toBe(at - 16)
    expect(scroll.scrolledAway.value).toBe(true)
    expect(outline.currentId.value).toBe(151)
    // M1-52 wraps the whole row as the mockup does (-mx-3 px-3 py-2): 12 px past each side of the column, 8 px above and below.
    expect(outline.highlight.value).toEqual({ top: at - 8, left: -12, width: 624, height: 116, fading: false })
    expect(announced).toEqual(['', 'Showing: Prompt 151 about the webhook, 5 Dec 2024'])
    expect(server.outlineCalls).toBe(1)
  })

  it('holds the highlight, fades it, then takes it away', async () => {
    server.rows = exchanges(172)
    const { outline } = await mountChat()
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'], shouldAdvanceTime: true })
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
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'], shouldAdvanceTime: true })
    await outline.jump(outline.prompts.value.at(-2)!)
    await settle()

    vi.advanceTimersByTime(HOLD_STILL_MS - 1)
    expect(outline.highlight.value?.fading).toBe(false)
    vi.advanceTimersByTime(1)
    expect(outline.highlight.value).toBeNull()
  })

  it('goes to the first row for Beginning, every page loaded, and back to following for End', async () => {
    server.rows = exchanges(172)
    const { conv, scroll, outline, announced } = await mountChat()

    await outline.jumpToStart()
    await settle()
    expect(conv.messages.value[0]!.id).toBe(1)
    expect(conv.hasOlderMessages.value).toBe(false)
    expect(scroll.messagesEl.value!.scrollTop).toBe(0)
    expect(scroll.scrolledAway.value).toBe(true)
    expect(announced.at(-1)).toBe('Showing: the beginning of the conversation')

    outline.jumpToEnd()
    flushRaf()
    await settle()
    expect(scroll.messagesEl.value!.scrollTop).toBe(344 * 100 - 400)
    expect(scroll.scrolledAway.value).toBe(false)
    expect(announced.at(-1)).toBe('Showing: the latest message')
  })
})
