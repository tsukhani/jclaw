import { describe, it, expect, vi, beforeEach, afterEach, afterAll } from 'vitest'
import { mockNuxtImport, mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { enableAutoUnmount, flushPromises, type VueWrapper } from '@vue/test-utils'
import { setResponseHeader, setResponseStatus } from 'h3'
import { createFetchError } from 'ofetch'
import Chat from '~/pages/chat.vue'
import ChatShell from '~/components/chat/shell/ChatShell.vue'
import type { ChatShellFrame } from '~/composables/useChatShell'
import type { BtwExchange } from '~/composables/useChatBtw'
import { research } from './background-work-fixtures'
import { serveConversation } from './conversation-endpoint'
import { fakeConversationStreams, serveTurnStart, streamOn } from './conversation-stream'
import { regionMarks, stubScrollBoxes } from './scroll-box'

/**
 * JF-213: `/btw` in Chat asks a side question the rail's By the way section answers, apart from the transcript; the
 * thread is the server's, so it shows again on a reload and in every tab, and Dismiss clears it there. JF-729: the
 * context meter counts what each side answer cost, read from the server, and keeps up as answers come.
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

// A request to one of these paths gets no response at all, as when JClaw is down.
const unreachable = vi.hoisted(() => new Set<string>())
// A request to one of these paths is still in flight when the test ends.
const unanswered = vi.hoisted(() => new Set<string>())
// A request to one of these paths waits for the test to answer it.
const gated = vi.hoisted(() => new Map<string, Promise<unknown>>())
mockNuxtImport('$fetch', () => (url: string, opts?: Record<string, unknown>) => {
  if (unanswered.has(url)) return new Promise(() => {})
  const gate = gated.get(url)
  if (gate) return gate.then(answer => structuredClone(answer))
  return unreachable.has(url)
    ? Promise.reject(createFetchError({ request: url, options: opts ?? {}, error: new TypeError('fetch failed') } as never))
    : (globalThis.$fetch as unknown as (u: string, o?: Record<string, unknown>) => Promise<unknown>)(url, opts)
})

enableAutoUnmount(afterEach)
afterAll(() => {
  for (const level of ['error', 'warn', 'log'] as const) vi.spyOn(console, level).mockImplementation(() => {})
})

const CONVO = 2130
const ASKED = 'which file are you editing right now?'
const ANSWER = 'None yet. I\'m still reading `bin/hooks/reload-nginx.sh`, and I **haven\'t** changed it.'
// LlmErrorTemplates' RATE_LIMITED, as forTurnFailure returns it for a classified provider failure.
const RATE_LIMITED = {
  code: 'llm_rate_limited',
  whatBroke: 'OpenRouter is rate-limiting calls for model anthropic/claude-sonnet-5.',
  whatToCheck: 'Not a fault in the request — the provider is throttling us. Every retry allowed for this call has already been spent.',
  howToRetry: 'Wait, then send again. If it keeps happening, check the rate limits on the plan behind the OpenRouter key.',
}

// ANSWER as renderMarkdown renders it.
const ANSWER_HTML = '<p>None yet. I\'m still reading <code>bin/hooks/reload-nginx.sh</code>, and I <strong>haven\'t</strong> changed it.</p>\n'

const exchange = (id: number, question: string, answer: string, askedAt = '2026-12-05T07:35:20Z'): BtwExchange =>
  ({ id, question, answer, askedAt, sideId: null })

/** What GET /api/conversations/{CONVO}/btw answers, as the test sets it, and how often it was read. */
let thread: { limit: number, exchanges: BtwExchange[] }
let threadReads: number
let dismissals: number
let dismissFails: boolean
/** What GET /api/conversations/{CONVO}/queue answers. */
let queue: { busy: boolean, queueSize: number, stoppable: boolean, pending: unknown[], channel?: string }
/** What GET /api/conversations/{CONVO}/btw/usage answers. */
let sideUsage: Array<{ id: number, usage: object }>

beforeEach(() => {
  fakeConversationStreams()
  bus.handlers.length = 0
  unreachable.clear()
  unanswered.clear()
  gated.clear()
  localStorage.clear()
  clearNuxtData()
  thread = { limit: 20, exchanges: [] }
  threadReads = 0
  dismissals = 0
  dismissFails = false
  queue = { busy: false, queueSize: 0, stoppable: false, pending: [] }
  sideUsage = []
  registerEndpoint(`/api/conversations/${CONVO}/btw/usage`, () => structuredClone(sideUsage))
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
  registerEndpoint('/api/conversations', () => [{ id: CONVO, agentId: 1, agentName: 'main', channelType: 'web',
    peerId: 'admin', messageCount: 2, preview: 'Plan the migration', createdAt: '2026-12-05T07:00:00Z', updatedAt: '2026-12-05T07:00:00Z' }])
  registerEndpoint('/api/subagent-runs', () => [])
  registerEndpoint('/api/mcp-servers/elicitations', () => [])
  registerEndpoint(`/api/conversations/${CONVO}/queue`, () => structuredClone(queue))
  serveConversation(CONVO, [
    { id: 1, role: 'user', content: 'Plan the migration in three steps.', createdAt: '2026-12-05T07:00:00Z' },
    { id: 2, role: 'assistant', content: 'Step one backs up the database.', createdAt: '2026-12-05T07:00:05Z' },
  ])
  registerEndpoint(`/api/conversations/${CONVO}/btw`, {
    method: 'GET',
    handler: () => {
      threadReads++
      return structuredClone(thread)
    },
  })
  registerEndpoint(`/api/conversations/${CONVO}/btw`, {
    method: 'DELETE',
    handler: (event) => {
      dismissals++
      if (dismissFails) {
        setResponseStatus(event, 500)
        return { type: 'error', code: 'internal_error', message: 'An unexpected error occurred.', template: null }
      }
      thread = { limit: thread.limit, exchanges: [] }
      return structuredClone(thread)
    },
  })
})

afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  localStorage.clear()
})

const frame = (c: VueWrapper) => (c.findComponent(ChatShell).vm as unknown as { shell: ChatShellFrame }).shell

/**
 * The chat page on CONVO, laid out as a 1440 px window measures it, so a rail with content docks, unless `width` gives
 * the page's own width.
 */
async function openChat(width = 1200): Promise<VueWrapper> {
  const component = await mountSuspended(Chat, { attachTo: document.body })
  await flushPromises()
  const shell = frame(component)
  shell.width.value = width
  shell.hostHeight.value = 600
  await (component.vm as unknown as { loadConversation: (id: number) => Promise<void> }).loadConversation(CONVO)
  await flushPromises()
  return component
}

async function send(component: VueWrapper, text: string) {
  await component.find<HTMLTextAreaElement>('#chat-message-input').setValue(text)
  await component.find('form').trigger('submit.prevent')
  await flushPromises()
}

const section = (c: VueWrapper) => c.find('[data-testid="chat-rail-section-btw"]')
const entries = (c: VueWrapper) => c.findAll('[data-testid="chat-btw-entry"]')
const text = (c: VueWrapper, selector: string) => c.find(selector).text().replace(/\s+/g, ' ').trim()
const announced = (c: VueWrapper) => text(c, '[data-testid="chat-progress-announcer"]')
/** Each text the page's live region takes from now on: what a screen reader hears is a change to it. */
function listen(c: VueWrapper): string[] {
  const said: string[] = []
  const region = c.find('[data-testid="chat-progress-announcer"]').element
  new MutationObserver(() => said.push((region.textContent ?? '').replace(/\s+/g, ' ').trim()))
    .observe(region, { childList: true, characterData: true, subtree: true })
  return said
}
const transcript = (c: VueWrapper) => text(c, '[data-testid="chat-messages-scroll"]')
/** The transcript's messages, as role and text, the live reply included. */
const shown = (c: VueWrapper) => (c.vm as unknown as { messages: Array<{ role: string, content: string | null }> }).messages
  .filter(m => m.content).map(m => `${m.role}: ${m.content}`)
const rail = (c: VueWrapper) => c.find<HTMLElement>('[data-testid="chat-rail"]').element
const describedAs = (el: Element) => document.getElementById(el.getAttribute('aria-describedby') ?? '')?.textContent ?? null

/** The rail column's scroll as the browser dispatches it once the column moved; jsdom neither lays out nor scrolls. */
async function scrollRail(c: VueWrapper) {
  rail(c).dispatchEvent(new Event('scroll'))
  await flushPromises()
}

/** A turn route that holds each `/btw` until the test answers it. */
function holdTurns() {
  const held: Array<(answer: object) => void> = []
  const bodies = serveTurnStart(() => new Promise<object>((resolve) => {
    held.push(resolve)
  }))
  return { bodies, held }
}

describe('By the way (JF-213)', () => {
  it('shows a /btw as answering in the rail, then its answer, and leaves the transcript and the box\'s attachments alone', async () => {
    vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:test')
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
    const { bodies, held } = holdTurns()
    const component = await openChat()
    const before = transcript(component)
    expect(component.find('#chat-rail-panel').exists()).toBe(false)
    const vm = component.vm as unknown as { addAttachments: (files: File[]) => void, attachedFiles: File[] }
    vm.addAttachments([new File(['a'], 'notes.txt', { type: 'text/plain' })])
    await flushPromises()

    await send(component, `/btw ${ASKED}`)

    await vi.waitFor(() => expect(held).toHaveLength(1))
    expect(bodies).toEqual([{ agentId: 1, conversationId: CONVO, message: `/btw ${ASKED}` }])
    expect(component.find<HTMLTextAreaElement>('#chat-message-input').element.value).toBe('')
    expect(vm.attachedFiles.map(f => f.name)).toEqual(['notes.txt'])
    expect(component.find('aside#chat-rail-panel').exists()).toBe(true)
    expect(entries(component).map(e => e.attributes('data-state'))).toEqual(['pending'])
    expect(text(component, '[data-testid="chat-btw-question"]')).toBe(`You asked: ${ASKED}`)
    expect(text(component, '[data-testid="chat-btw-pending"]')).toBe('Answering…')
    expect(text(component, '[data-testid="chat-rail-section-btw-count"]')).toBe('1')

    thread = { limit: 20, exchanges: [exchange(41, ASKED, ANSWER)] }
    held[0]!({ status: 'command', conversationId: CONVO, content: `> Side answer\n\n${ANSWER}`, saved: false, btw: exchange(41, ASKED, ANSWER) })

    await vi.waitFor(() => expect(entries(component).map(e => e.attributes('data-state'))).toEqual(['answered']))
    expect(component.find('[data-testid="chat-btw-answer"]').element.innerHTML).toBe(ANSWER_HTML)
    expect(component.find('[data-testid="chat-btw-entry"] time').attributes('datetime')).toBe('2026-12-05T07:35:20Z')
    await vi.waitFor(() => expect(announced(component)).toBe('Side answer ready'))
    expect(transcript(component)).toBe(before)
  })

  it('answers a /btw sent while a turn streams in the rail, and leaves the live reply, the transcript and the queue as they were', async () => {
    queue = { busy: true, queueSize: 0, stoppable: true, pending: [] }
    const { bodies, held } = holdTurns()
    const component = await openChat()
    const stream = streamOn(CONVO)
    stream.open()
    stream.send({ type: 'init', conversationId: CONVO, startedAt: new Date().toISOString() })
    stream.send({ type: 'token', content: 'Step two moves the data' })
    // The progress line's clock is left out, since a second can pass while the side question is answered.
    const live = () => transcript(component).replace(/Generating…\d+:\d{2}$/, 'Generating…')
    const before = 'Plan the migration in three steps.Step one backs up the database. Step two moves the data Generating…'
    await vi.waitFor(() => expect(live()).toBe(before))
    const during = ['user: Plan the migration in three steps.', 'assistant: Step one backs up the database.', 'assistant: Step two moves the data']
    expect(shown(component)).toEqual(during)

    await send(component, `/btw ${ASKED}`)

    await vi.waitFor(() => expect(held).toHaveLength(1))
    expect(bodies).toEqual([{ agentId: 1, conversationId: CONVO, message: `/btw ${ASKED}` }])
    thread = { limit: 20, exchanges: [exchange(41, ASKED, ANSWER)] }
    held[0]!({ status: 'command', conversationId: CONVO, content: `> Side answer\n\n${ANSWER}`, saved: false, btw: exchange(41, ASKED, ANSWER) })
    await vi.waitFor(() => expect(entries(component).map(e => e.attributes('data-state'))).toEqual(['answered']))
    expect(text(component, '[data-testid="chat-btw-question"]')).toBe(`You asked: ${ASKED}`)
    expect(component.find('[data-testid="chat-btw-answer"]').element.innerHTML).toBe(ANSWER_HTML)
    expect(shown(component)).toEqual(during)
    expect(live()).toBe(before)
    expect(component.findAll('[data-testid="queued-message"]')).toHaveLength(0)
    expect(component.find('[data-testid="stream-progress"]').exists()).toBe(true)

    stream.send({ type: 'token', content: ', then step three checks it.' })
    await vi.waitFor(() => expect(shown(component)).toEqual([...during.slice(0, 2), 'assistant: Step two moves the data, then step three checks it.']))
    expect(entries(component).map(e => e.attributes('data-state'))).toEqual(['answered'])
  })

  it('lets an answer wider than the rail scroll in its own box, which the keyboard can reach, and leaves one that fits alone', async () => {
    // A four-column table measured 353 px in a 293 px answer box at 1440 (M1-35).
    const TABLE = '| Binding | Messages | Longest wait | Reloaded at |\n|---|---|---|---|\n| bookings-bot | 23 | 8 h 54 min | 10:52 am |'
    const stub = stubScrollBoxes(el => el.dataset.testid !== 'chat-btw-answer'
      ? undefined
      : el.querySelector('table') ? { scrollWidth: 353, clientWidth: 293 } : { scrollWidth: 293, clientWidth: 293 })
    try {
      thread = { limit: 20, exchanges: [exchange(7, 'which binding waited?', TABLE), exchange(8, 'and overnight?', 'Nine.')] }
      const component = await openChat()

      const answers = component.findAll('[data-testid="chat-btw-answer"]')
      expect(answers.map(a => regionMarks(a.element))).toEqual([['0', 'region', 'Side answer, scrolls sideways'], [null, null, null]])
      expect(answers.map(a => a.classes('overflow-x-auto'))).toEqual([true, true])
    }
    finally {
      stub.restore()
    }
  })

  it('shows the thread the server holds when the conversation opens, oldest first, with its cap', async () => {
    thread = { limit: 5, exchanges: [exchange(7, 'how many guests wrote in?', 'Fourteen.'), exchange(8, 'and overnight?', 'Nine.')] }

    const component = await openChat()

    expect(component.find('aside#chat-rail-panel').exists()).toBe(true)
    expect(entries(component).map(e => text(e as unknown as VueWrapper, '[data-testid="chat-btw-question"]')))
      .toEqual(['You asked: how many guests wrote in?', 'You asked: and overnight?'])
    expect(entries(component).map(e => text(e as unknown as VueWrapper, '[data-testid="chat-btw-answer"]'))).toEqual(['Fourteen.', 'Nine.'])
    expect(text(component, '[data-testid="chat-rail-section-btw-count"]')).toBe('2')
    expect(text(component, '[data-testid="chat-btw-cap"]'))
      .toBe('Keeps the last 5, for a day after the last question. Type /btw and a question to ask another.')
  })

  it('keeps the rail away while the conversation has no thread', async () => {
    const component = await openChat()

    expect(threadReads).toBe(1)
    expect(section(component).exists()).toBe(false)
    expect(component.find('#chat-rail-panel').exists()).toBe(false)
    expect(component.find('#chat-rail-toggle').exists()).toBe(false)
  })

  it('sends a /btw typed with a no-break space with a plain one, which the server reads as a side question', async () => {
    const { bodies, held } = holdTurns()
    const component = await openChat()

    await send(component, `/btw\u00A0${ASKED}`)

    await vi.waitFor(() => expect(held).toHaveLength(1))
    expect(bodies).toEqual([{ agentId: 1, conversationId: CONVO, message: `/btw ${ASKED}` }])
    expect(entries(component).map(e => e.attributes('data-state'))).toEqual(['pending'])
  })

  it('drops the pending entry, with no error and no Retry, when the server runs the message as a turn', async () => {
    const { held } = holdTurns()
    const component = await openChat()
    await send(component, `/btw ${ASKED}`)
    await vi.waitFor(() => expect(held).toHaveLength(1))

    held[0]!({ status: 'started', conversationId: CONVO })

    await vi.waitFor(() => expect(entries(component)).toHaveLength(0))
    expect(section(component).exists()).toBe(false)
    expect(component.find('[data-testid="chat-btw-retry"]').exists()).toBe(false)
  })

  it('lays out a failed /btw in the failed-turn template\'s parts, and Retry asks it again', async () => {
    const { bodies, held } = holdTurns()
    const component = await openChat()
    await send(component, `/btw ${ASKED}`)
    await vi.waitFor(() => expect(held).toHaveLength(1))
    held[0]!({ status: 'command', conversationId: CONVO, content: '**What broke** — …', saved: false, btwFailure: RATE_LIMITED })

    await vi.waitFor(() => expect(entries(component).map(e => e.attributes('data-state'))).toEqual(['error']))
    const error = component.find('[data-testid="chat-btw-error"]')
    expect(error.findAll('p').map(p => p.text())).toEqual([RATE_LIMITED.whatBroke, RATE_LIMITED.whatToCheck, RATE_LIMITED.howToRetry])
    await vi.waitFor(() => expect(announced(component)).toBe(`Side question not answered: ${RATE_LIMITED.whatBroke}`))
    const retry = component.find('[data-testid="chat-btw-retry"]')
    expect(retry.attributes('aria-label')).toBe(`Retry: ${ASKED}`)

    await retry.trigger('click')
    await flushPromises()
    expect(entries(component).map(e => e.attributes('data-state'))).toEqual(['pending'])
    await vi.waitFor(() => expect(held).toHaveLength(2))
    held[1]!({ status: 'command', conversationId: CONVO, content: `> Side answer\n\n${ANSWER}`, saved: false, btw: exchange(42, ASKED, ANSWER) })

    await vi.waitFor(() => expect(entries(component).map(e => e.attributes('data-state'))).toEqual(['answered']))
    expect(bodies.map(b => b.message)).toEqual([`/btw ${ASKED}`, `/btw ${ASKED}`])
  })

  it('announces a Retry that fails as the question did, though the live region still holds those words', async () => {
    const { held } = holdTurns()
    const component = await openChat()
    const failed = { status: 'command', conversationId: CONVO, content: '**What broke** — …', saved: false, btwFailure: RATE_LIMITED }
    const notAnswered = `Side question not answered: ${RATE_LIMITED.whatBroke}`
    await send(component, `/btw ${ASKED}`)
    await vi.waitFor(() => expect(held).toHaveLength(1))
    held[0]!(failed)
    await vi.waitFor(() => expect(announced(component)).toBe(notAnswered))
    const said = listen(component)

    await component.find('[data-testid="chat-btw-retry"]').trigger('click')
    await vi.waitFor(() => expect(held).toHaveLength(2))
    held[1]!(failed)

    await vi.waitFor(() => expect(said).toEqual(['', notAnswered]))
  })

  it('announces each of two answers, the second while the live region still says the first', async () => {
    const { held } = holdTurns()
    const component = await openChat()
    const said = listen(component)
    await send(component, `/btw ${ASKED}`)
    await send(component, '/btw which test covers it?')
    await vi.waitFor(() => expect(held).toHaveLength(2))

    held[0]!({ status: 'command', conversationId: CONVO, content: `> Side answer\n\n${ANSWER}`, saved: false, btw: exchange(41, ASKED, ANSWER) })
    await vi.waitFor(() => expect(said.filter(t => t === 'Side answer ready')).toHaveLength(1))
    held[1]!({ status: 'command', conversationId: CONVO, content: '> Side answer\n\nchat.btw.test.ts', saved: false,
      btw: exchange(42, 'which test covers it?', 'chat.btw.test.ts') })

    await vi.waitFor(() => expect(said.filter(t => t === 'Side answer ready')).toHaveLength(2))
    expect(entries(component).map(e => e.attributes('data-state'))).toEqual(['answered', 'answered'])
  })

  it('pulses the mascot while answering, never the words, which keep their contrast', async () => {
    const { held } = holdTurns()
    const component = await openChat()

    await send(component, `/btw ${ASKED}`)

    await vi.waitFor(() => expect(held).toHaveLength(1))
    const pending = component.find('[data-testid="chat-btw-pending"]')
    expect(pending.find('img').classes()).toContain('motion-safe:animate-pulse')
    expect(pending.classes()).not.toContain('motion-safe:animate-pulse')
    expect(pending.find('span').classes()).not.toContain('motion-safe:animate-pulse')
  })

  it('keeps focus in the entry while Retry asks again, and hands it back to Retry when that fails too', async () => {
    const { held } = holdTurns()
    const component = await openChat()
    await send(component, `/btw ${ASKED}`)
    await vi.waitFor(() => expect(held).toHaveLength(1))
    held[0]!({ status: 'command', conversationId: CONVO, content: '**What broke** — …', saved: false, btwFailure: RATE_LIMITED })
    await vi.waitFor(() => expect(component.find('[data-testid="chat-btw-retry"]').exists()).toBe(true))
    const entry = component.find('[data-testid="chat-btw-entry"]').element

    const retry = component.find<HTMLButtonElement>('[data-testid="chat-btw-retry"]')
    retry.element.focus()
    await retry.trigger('click')
    await flushPromises()

    expect(entries(component).map(e => e.attributes('data-state'))).toEqual(['pending'])
    expect(document.activeElement).toBe(entry)
    await vi.waitFor(() => expect(held).toHaveLength(2))
    held[1]!({ status: 'command', conversationId: CONVO, content: '**What broke** — …', saved: false, btwFailure: RATE_LIMITED })
    await vi.waitFor(() => expect(entries(component).map(e => e.attributes('data-state'))).toEqual(['error']))
    expect(document.activeElement).toBe(component.find('[data-testid="chat-btw-retry"]').element)
  })

  it('hands focus to the answer\'s entry when Retry gets one', async () => {
    const { held } = holdTurns()
    const component = await openChat()
    await send(component, `/btw ${ASKED}`)
    await vi.waitFor(() => expect(held).toHaveLength(1))
    held[0]!({ status: 'command', conversationId: CONVO, content: '**What broke** — …', saved: false, btwFailure: RATE_LIMITED })
    await vi.waitFor(() => expect(component.find('[data-testid="chat-btw-retry"]').exists()).toBe(true))

    const retry = component.find<HTMLButtonElement>('[data-testid="chat-btw-retry"]')
    retry.element.focus()
    await retry.trigger('click')
    await vi.waitFor(() => expect(held).toHaveLength(2))
    held[1]!({ status: 'command', conversationId: CONVO, content: `> Side answer\n\n${ANSWER}`, saved: false, btw: exchange(42, ASKED, ANSWER) })

    await vi.waitFor(() => expect(entries(component).map(e => e.attributes('data-state'))).toEqual(['answered']))
    expect(document.activeElement).toBe(component.find('[data-entry-key="x42"]').element)
  })

  it('leaves focus where the operator moved it while Retry was asking', async () => {
    const { held } = holdTurns()
    const component = await openChat()
    await send(component, `/btw ${ASKED}`)
    await vi.waitFor(() => expect(held).toHaveLength(1))
    held[0]!({ status: 'command', conversationId: CONVO, content: '**What broke** — …', saved: false, btwFailure: RATE_LIMITED })
    await vi.waitFor(() => expect(component.find('[data-testid="chat-btw-retry"]').exists()).toBe(true))

    const retry = component.find<HTMLButtonElement>('[data-testid="chat-btw-retry"]')
    retry.element.focus()
    await retry.trigger('click')
    await vi.waitFor(() => expect(held).toHaveLength(2))
    const box = component.find<HTMLTextAreaElement>('#chat-message-input').element
    box.focus()
    held[1]!({ status: 'command', conversationId: CONVO, content: '**What broke** — …', saved: false, btwFailure: RATE_LIMITED })

    await vi.waitFor(() => expect(entries(component).map(e => e.attributes('data-state'))).toEqual(['error']))
    expect(document.activeElement).toBe(box)
  })

  it('shows a reason of the server\'s own, with no template, as the failure\'s one line', async () => {
    const noProvider = 'No LLM provider is configured for this agent, so the side question was not answered. Add one in Settings.'
    serveTurnStart(() => ({ status: 'command', conversationId: CONVO, content: noProvider, saved: false }))
    const component = await openChat()

    await send(component, `/btw ${ASKED}`)

    await vi.waitFor(() => expect(component.find('[data-testid="chat-btw-error"]').exists()).toBe(true))
    const error = component.find('[data-testid="chat-btw-error"]')
    expect(error.findAll('p').map(p => p.text())).toEqual([noProvider, ''])
    expect(error.find('[data-testid="chat-btw-retry"]').exists()).toBe(true)
  })

  it('shows the template of a request the server refused', async () => {
    const template = { whatBroke: 'The request could not be handled.', whatToCheck: 'The log entry says why.', howToRetry: 'Send it again.' }
    registerEndpoint('/api/chat/turn', {
      method: 'POST',
      handler: (event) => {
        setResponseStatus(event, 500)
        return { type: 'error', code: 'internal_error', message: 'An unexpected error occurred.', template }
      },
    })
    const component = await openChat()

    await send(component, `/btw ${ASKED}`)

    await vi.waitFor(() => expect(component.find('[data-testid="chat-btw-error"]').exists()).toBe(true))
    expect(component.find('[data-testid="chat-btw-error"]').findAll('p').map(p => p.text()))
      .toEqual([template.whatBroke, template.whatToCheck, template.howToRetry])
  })

  it('says JClaw did not answer when the request never reached it', async () => {
    unreachable.add('/api/chat/turn')
    const component = await openChat()

    await send(component, `/btw ${ASKED}`)

    await vi.waitFor(() => expect(component.find('[data-testid="chat-btw-error"]').exists()).toBe(true))
    expect(component.find('[data-testid="chat-btw-error"]').findAll('p').map(p => p.text()))
      .toEqual(['JClaw didn\'t answer, so the side question was not asked.', ''])
  })

  it('dismisses the thread on the server, and the section and the rail go', async () => {
    thread = { limit: 20, exchanges: [exchange(7, 'how many guests wrote in?', 'Fourteen.')] }
    const component = await openChat()

    await component.find('[data-testid="chat-btw-dismiss"]').trigger('click')

    await vi.waitFor(() => expect(section(component).exists()).toBe(false))
    expect(dismissals).toBe(1)
    expect(component.find('#chat-rail-panel').exists()).toBe(false)
    await vi.waitFor(() => expect(announced(component)).toBe('Side answers dismissed'))
  })

  it('keeps the thread when the server refuses the dismissal, and says so', async () => {
    thread = { limit: 20, exchanges: [exchange(7, 'how many guests wrote in?', 'Fourteen.')] }
    dismissFails = true
    const component = await openChat()

    await component.find('[data-testid="chat-btw-dismiss"]').trigger('click')

    await vi.waitFor(() => expect(dismissals).toBe(1))
    await vi.waitFor(() => expect(announced(component)).not.toBe(''))
    expect(entries(component)).toHaveLength(1)
    expect(announced(component)).toBe('Couldn\'t dismiss the side answers: An unexpected error occurred.')
  })

  it('reads the thread again on its conversation\'s event only, and a collapsed section marks what arrived', async () => {
    localStorage.setItem('jclaw-chat-rail-sections', JSON.stringify({ btw: 'closed' }))
    thread = { limit: 20, exchanges: [exchange(7, 'how many guests wrote in?', 'Fourteen.')] }
    const component = await openChat()
    expect(threadReads).toBe(1)

    emitBus('conversation.btw', { conversationId: CONVO + 1 })
    await flushPromises()
    expect(threadReads).toBe(1)

    thread = { limit: 20, exchanges: [...thread.exchanges, exchange(8, 'asked in another tab', 'Answered there.')] }
    emitBus('conversation.btw', { conversationId: CONVO })

    await vi.waitFor(() => expect(text(component, '[data-testid="chat-rail-section-btw-count"]')).toBe('2'))
    expect(threadReads).toBe(2)
    expect(component.find('[data-testid="chat-rail-section-btw-toggle"]').attributes('aria-expanded')).toBe('false')
    expect(component.find('[data-testid="chat-rail-section-btw-unseen"]').exists()).toBe(true)
  })

  it('expands a collapsed section for an answer asked here', async () => {
    localStorage.setItem('jclaw-chat-rail-sections', JSON.stringify({ btw: 'closed' }))
    thread = { limit: 20, exchanges: [exchange(7, 'how many guests wrote in?', 'Fourteen.')] }
    serveTurnStart(() => ({ status: 'command', conversationId: CONVO, content: `> Side answer\n\n${ANSWER}`, saved: false, btw: exchange(41, ASKED, ANSWER) }))
    const component = await openChat()
    expect(component.find('[data-testid="chat-rail-section-btw-toggle"]').attributes('aria-expanded')).toBe('false')

    await send(component, `/btw ${ASKED}`)

    await vi.waitFor(() => expect(entries(component).map(e => e.attributes('data-state'))).toEqual(['answered', 'answered']))
    expect(component.find('[data-testid="chat-rail-section-btw-toggle"]').attributes('aria-expanded')).toBe('true')
  })

  it('copies the answer\'s Markdown, not its rendering', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    vi.stubGlobal('navigator', { ...navigator, clipboard: { writeText } })
    thread = { limit: 20, exchanges: [exchange(41, ASKED, ANSWER)] }
    const component = await openChat()

    await component.find('[data-testid="chat-btw-copy"]').trigger('click')
    await flushPromises()

    expect(writeText).toHaveBeenCalledWith(ANSWER)
    expect(component.find('[data-testid="chat-btw-copy"]').attributes('aria-label')).toBe('Copied')
  })

  it('describes Copy as Copied once it copied, as its tip shows', async () => {
    vi.stubGlobal('navigator', { ...navigator, clipboard: { writeText: vi.fn().mockResolvedValue(undefined) } })
    thread = { limit: 20, exchanges: [exchange(41, ASKED, ANSWER)] }
    const component = await openChat()
    const copy = component.find<HTMLButtonElement>('[data-testid="chat-btw-copy"]')
    copy.element.focus()
    await flushPromises()
    const description = () => document.getElementById(copy.attributes('aria-describedby') ?? '')?.textContent

    expect(description()).toBe('Copy answer as Markdown')
    await copy.trigger('click')
    await flushPromises()

    expect(description()).toBe('Copied')
  })

  it('keeps Copy\'s tip and description through the rail scroll its keyboard focus causes', async () => {
    thread = { limit: 20, exchanges: [exchange(41, ASKED, ANSWER)] }
    const component = await openChat()
    const copy = component.find<HTMLButtonElement>('[data-testid="chat-btw-copy"]')
    copy.element.focus()
    await flushPromises()

    await scrollRail(component)

    expect(copy.attributes('data-state')).toMatch(/^(delayed|instant)-open$/)
    expect(describedAs(copy.element)).toBe('Copy answer as Markdown')
  })

  it('keeps Dismiss\'s tip and description through the rail scroll its keyboard focus causes', async () => {
    thread = { limit: 20, exchanges: [exchange(41, ASKED, ANSWER)] }
    const component = await openChat()
    const dismiss = component.find<HTMLButtonElement>('[data-testid="chat-btw-dismiss"]')
    dismiss.element.focus()
    await flushPromises()

    await scrollRail(component)

    expect(dismiss.attributes('data-state')).toMatch(/^(delayed|instant)-open$/)
    expect(describedAs(dismiss.element)).toBe('Dismiss side answers (every tab)')
  })

  it('closes a kept tip on Escape, as any other', async () => {
    thread = { limit: 20, exchanges: [exchange(41, ASKED, ANSWER)] }
    const component = await openChat()
    const copy = component.find<HTMLButtonElement>('[data-testid="chat-btw-copy"]')
    copy.element.focus()
    await flushPromises()
    await scrollRail(component)

    await copy.trigger('keydown', { key: 'Escape' })
    await flushPromises()

    expect(copy.attributes('data-state')).toBe('closed')
    expect(copy.attributes('aria-describedby')).toBeUndefined()
    expect(document.activeElement).toBe(copy.element)
  })

  it('closes a focused Copy\'s tip once a scroll takes Copy out of the rail\'s view', async () => {
    thread = { limit: 20, exchanges: [exchange(41, ASKED, ANSWER)] }
    const component = await openChat()
    const copy = component.find<HTMLButtonElement>('[data-testid="chat-btw-copy"]')
    copy.element.focus()
    await flushPromises()
    vi.spyOn(rail(component), 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 100, 288, 400))
    vi.spyOn(copy.element, 'getBoundingClientRect').mockReturnValue(new DOMRect(240, 76, 24, 24))

    await scrollRail(component)

    expect(copy.attributes('data-state')).toBe('closed')
    expect(copy.attributes('aria-describedby')).toBeUndefined()
  })

  it('keeps a focused Copy\'s tip while a scroll leaves Copy in the rail\'s view', async () => {
    thread = { limit: 20, exchanges: [exchange(41, ASKED, ANSWER)] }
    const component = await openChat()
    const copy = component.find<HTMLButtonElement>('[data-testid="chat-btw-copy"]')
    copy.element.focus()
    await flushPromises()
    vi.spyOn(rail(component), 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 100, 288, 400))
    vi.spyOn(copy.element, 'getBoundingClientRect').mockReturnValue(new DOMRect(240, 100, 24, 24))

    await scrollRail(component)

    expect(describedAs(copy.element)).toBe('Copy answer as Markdown')
  })

  it('closes a tip the pointer opened when the rail scrolls', async () => {
    thread = { limit: 20, exchanges: [exchange(41, ASKED, ANSWER)] }
    const component = await openChat()
    const dismiss = component.find<HTMLButtonElement>('[data-testid="chat-btw-dismiss"]')
    dismiss.element.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerType: 'mouse' }))
    await vi.waitFor(() => expect(dismiss.attributes('data-state')).toBe('delayed-open'))

    await scrollRail(component)

    expect(dismiss.attributes('data-state')).toBe('closed')
  })

  it('sends a bare /btw to the server as a command, whose reply shows in the transcript as before', async () => {
    const usage = 'Put the question after the command, for example `/btw what are you working on?`.'
    const bodies = serveTurnStart(() => ({ status: 'command', conversationId: CONVO, content: usage, saved: false }))
    const component = await openChat()

    await send(component, '/btw')

    const vm = component.vm as unknown as { messages: Array<{ role: string, content: string | null }> }
    await vi.waitFor(() => expect(vm.messages.map(m => [m.role, m.content])).toEqual([
      ['user', 'Plan the migration in three steps.'], ['assistant', 'Step one backs up the database.'],
      ['user', '/btw'], ['assistant', usage],
    ]))
    expect(bodies.map(b => b.message)).toEqual(['/btw'])
    expect(section(component).exists()).toBe(false)
  })
})

describe('the rail\'s word to the frame while a chat opens (JF-818)', () => {
  it('holds an outline for the rail while By the way, the Queue and Background have not read the conversation', async () => {
    for (const part of ['btw', 'queue', 'background-work']) unanswered.add(`/api/conversations/${CONVO}/${part}`)
    const component = await openChat(784)

    frame(component).setAvailable('outline', true, 'outline')
    await flushPromises()

    expect(frame(component).outline.value).toMatchObject({ reachable: true, mode: 'overlay', shown: false })
    expect(component.find('#chat-outline-panel').exists()).toBe(false)
    expect(component.find('#chat-rail-toggle').exists()).toBe(false)
  })

  /** Holds the open conversation's read of `part` until the test answers it, or fails it as when JClaw is down. */
  function hold(part: 'queue' | 'background-work' | 'btw') {
    const url = `/api/conversations/${CONVO}/${part}`
    let answer!: (body: unknown) => void
    let fail!: () => void
    gated.set(url, new Promise((resolve, reject) => {
      answer = resolve
      fail = () => reject(createFetchError({ request: url, options: {}, error: new TypeError('fetch failed') } as never))
    }))
    return {
      answer: async (body: unknown) => {
        answer(body)
        await flushPromises()
      },
      fail: async () => {
        fail()
        await flushPromises()
      },
    }
  }
  const idleWebQueue = { busy: false, queueSize: 0, stoppable: false, stopDropsQueue: false, pending: [], clears: 0,
    running: null, limit: 20, channel: 'web' }
  const noWork = { asOf: '2026-12-05T07:40:00Z', running: [], ended: [] }
  const noThread = { limit: 20, exchanges: [] }
  const held = { reachable: true, mode: 'overlay', shown: false }

  /**
   * The chat page at 784 px, where the rail and the outline cannot both dock, with its rail sections' reads held and
   * the outline reported first. The outline's own read never answers, so the load window opens at that report.
   */
  async function openWithOutline() {
    const reads = { queue: hold('queue'), work: hold('background-work'), btw: hold('btw') }
    unanswered.add(`/api/conversations/${CONVO}/outline`)
    const component = await openChat(784)
    frame(component).setAvailable('outline', true, 'outline')
    await flushPromises()
    expect(frame(component).outline.value).toMatchObject(held)
    return { component, reads }
  }

  it('docks the rail for a By the way thread read after the Queue and Background read empty, ahead of the held outline', async () => {
    const { component, reads } = await openWithOutline()

    await reads.queue.answer(idleWebQueue)
    await reads.work.answer(noWork)
    expect(frame(component).outline.value).toMatchObject(held)
    expect(frame(component).rail.value).toMatchObject({ reachable: true, mode: 'overlay', shown: false })

    await reads.btw.answer({ limit: 20, exchanges: [exchange(9, ASKED, ANSWER)] })

    expect(frame(component).rail.value).toMatchObject({ reachable: true, mode: 'docked', shown: true })
    expect(frame(component).outline.value).toMatchObject(held)
    expect(entries(component)).toHaveLength(1)
  })

  it('docks the rail for background work read after the Queue and By the way read empty, ahead of the held outline', async () => {
    const { component, reads } = await openWithOutline()

    await reads.queue.answer(idleWebQueue)
    await reads.btw.answer(noThread)
    expect(frame(component).outline.value).toMatchObject(held)

    await reads.work.answer({ ...noWork, running: [research] })

    expect(frame(component).rail.value).toMatchObject({ reachable: true, mode: 'docked', shown: true })
    expect(frame(component).outline.value).toMatchObject(held)
  })

  it('docks the rail for a request the Queue reads after By the way and Background read empty, ahead of the held outline', async () => {
    const { component, reads } = await openWithOutline()

    await reads.btw.answer(noThread)
    await reads.work.answer(noWork)
    expect(frame(component).outline.value).toMatchObject(held)
    expect(frame(component).rail.value).toMatchObject({ reachable: false, mode: 'hidden', shown: false })

    await reads.queue.answer({ ...idleWebQueue, queueSize: 1, pending: [
      { id: 51, text: 'Compare these two configs', attachmentNames: [], position: 1, paused: false, queuedAt: '2026-12-05T07:39:05Z' },
    ] })

    expect(frame(component).rail.value).toMatchObject({ reachable: true, mode: 'docked', shown: true })
    expect(frame(component).outline.value).toMatchObject(held)
    expect(component.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['51'])
  })

  it('docks the held outline as soon as the Queue, Background and By the way have all read empty', async () => {
    const { component, reads } = await openWithOutline()

    await reads.queue.answer(idleWebQueue)
    await reads.btw.answer(noThread)
    expect(frame(component).outline.value).toMatchObject(held)

    await reads.work.answer(noWork)

    expect(frame(component).outline.value).toMatchObject({ reachable: true, mode: 'docked', shown: true })
    expect(frame(component).rail.value).toMatchObject({ reachable: true, mode: 'overlay', shown: false })
  })

  it('keeps the outline held when Background could not read the conversation, though the Queue and By the way read empty', async () => {
    const { component, reads } = await openWithOutline()

    await reads.work.fail()
    await reads.queue.answer(idleWebQueue)
    await reads.btw.answer(noThread)

    expect(frame(component).outline.value).toMatchObject(held)
    expect(component.find('#chat-outline-panel').exists()).toBe(false)
  })
})

// A reply: 100,000 × $1.00/M + 1,000 × $2.00/M = $0.102. A side answer the agent's fallback gave, on the fallback's
// prices: 10,000 × $3.00/M + 500 × $6.00/M = $0.033.
const REPLY_USAGE = { prompt: 100_000, completion: 1_000, total: 101_000, cached: 0, reasoning: 0, durationMs: 4_000,
  promptPrice: 1.0, completionPrice: 2.0, modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5' }
const SIDE_USAGE = { prompt: 10_000, completion: 500, total: 10_500, cached: 0, reasoning: 0, durationMs: 2_000,
  promptPrice: 3.0, completionPrice: 6.0, modelProvider: 'fallback', modelId: 'other-model' }

describe('the context meter counts side answers (JF-729)', () => {
  beforeEach(() => {
    serveConversation(CONVO, [
      { id: 1, role: 'user', content: 'Plan the migration in three steps.', createdAt: '2026-12-05T07:00:00Z' },
      { id: 2, role: 'assistant', content: 'Step one backs up the database.', createdAt: '2026-12-05T07:00:05Z', usage: REPLY_USAGE },
      { id: 3, role: 'user', content: 'And step two?', createdAt: '2026-12-05T07:01:00Z' },
      { id: 4, role: 'assistant', content: 'Step two moves the data.', createdAt: '2026-12-05T07:01:05Z', usage: REPLY_USAGE },
    ])
  })

  /** The meter's So far in this conversation rows as label → value, its card opened. */
  async function meterTotals(c: VueWrapper): Promise<Record<string, string | undefined>> {
    await c.findComponent({ name: 'ChatContextMeter' }).find('button').trigger('mouseenter')
    await flushPromises()
    const heading = [...document.body.querySelectorAll('p')].find(p => p.textContent?.trim() === 'So far in this conversation')
    return Object.fromEntries([...heading?.parentElement?.querySelectorAll('dl > div') ?? []]
      .map(row => [row.querySelector('dt')?.textContent?.trim(), row.querySelector('dd')?.textContent?.trim()]))
  }

  it('counts the conversation\'s side answer in the tokens processed and the cost, beside its two replies', async () => {
    sideUsage = [{ id: 5, usage: SIDE_USAGE }]

    const component = await openChat()

    expect(await meterTotals(component)).toMatchObject({
      'Replies': '2', 'Side answers': '1', 'Tokens processed': '212,500', 'Cost': '$0.2370',
    })
  })

  it('counts the replies alone, with no side-answer row, in a conversation with no side answer', async () => {
    const component = await openChat()

    const totals = await meterTotals(component)
    expect(totals).toMatchObject({ 'Replies': '2', 'Tokens processed': '202,000', 'Cost': '$0.2040' })
    expect(totals['Side answers']).toBeUndefined()
  })

  it('counts a side answer another tab asked once its conversation.btw event comes, without a reload', async () => {
    const component = await openChat()
    expect((await meterTotals(component))['Side answers']).toBeUndefined()

    sideUsage = [{ id: 5, usage: SIDE_USAGE }]
    emitBus('conversation.btw', { conversationId: CONVO })

    await vi.waitFor(async () => expect(await meterTotals(component)).toMatchObject({
      'Side answers': '1', 'Tokens processed': '212,500', 'Cost': '$0.2370',
    }))
  })

  it('counts a side answer this tab asked once it is answered, with no event on the bus', async () => {
    const { held } = holdTurns()
    const component = await openChat()
    await send(component, `/btw ${ASKED}`)
    await vi.waitFor(() => expect(held).toHaveLength(1))

    sideUsage = [{ id: 5, usage: SIDE_USAGE }]
    thread = { limit: 20, exchanges: [exchange(41, ASKED, ANSWER)] }
    held[0]!({ status: 'command', conversationId: CONVO, content: `> Side answer\n\n${ANSWER}`, saved: false, btw: exchange(41, ASKED, ANSWER) })

    await vi.waitFor(async () => expect(await meterTotals(component)).toMatchObject({
      'Side answers': '1', 'Tokens processed': '212,500', 'Cost': '$0.2370',
    }))
  })

  it('keeps the side answers it counted when they cannot be read again, rather than dropping them', async () => {
    sideUsage = [{ id: 5, usage: SIDE_USAGE }]
    const component = await openChat()
    expect((await meterTotals(component))['Side answers']).toBe('1')

    unreachable.add(`/api/conversations/${CONVO}/btw/usage`)
    emitBus('conversation.btw', { conversationId: CONVO })
    await flushPromises()

    expect(await meterTotals(component)).toMatchObject({ 'Side answers': '1', 'Cost': '$0.2370' })
  })

  it('leaves the meter alone on another conversation\'s conversation.btw event', async () => {
    const component = await openChat()

    sideUsage = [{ id: 5, usage: SIDE_USAGE }]
    emitBus('conversation.btw', { conversationId: CONVO + 1 })
    await flushPromises()

    expect((await meterTotals(component))['Side answers']).toBeUndefined()
  })
})

describe('Continue as a side conversation (JF-693)', () => {
  const SIDE = 9306
  const CONTINUE = `/api/conversations/${CONVO}/btw/41/side`
  // SideConversations.NOT_HELD and NOT_CHATS_OWN, as the server sends them.
  const NOT_HELD = 'This side answer is no longer kept, so no side conversation started.'
  const NOT_CHATS_OWN = 'A side conversation starts only from one of Chat\'s own conversations, and this one began outside Chat.'
  const OTHER = 'how many guests wrote in overnight?'

  let continues: number
  /** Holds each continuation until it settles, when set. */
  let continueHold: Promise<void> | null
  /** What the next continuation answers instead of the side, when set: the API's envelope, or `page`'s HTML as is. */
  let refusal: { status: number, code?: string, message?: string, page?: string } | null
  /** Another tab dismissed the thread while the next continuation forked, so its mark finds nothing to mark. */
  let dismissedMeanwhile: boolean
  let sideList: Array<{ id: number, title: string, state: string, at: string, reason: string | null }>
  let sideReads: number

  beforeEach(() => {
    continues = 0
    continueHold = null
    refusal = null
    dismissedMeanwhile = false
    sideList = []
    sideReads = 0
    queue = { ...queue, channel: 'web' }
    thread = { limit: 20, exchanges: [exchange(40, OTHER, 'Fourteen.'), exchange(41, ASKED, ANSWER)] }
    registerEndpoint(`/api/conversations/${CONVO}/sides`, () => {
      sideReads++
      return structuredClone(sideList)
    })
    registerEndpoint(CONTINUE, {
      method: 'POST',
      handler: async (event) => {
        continues++
        if (continueHold) await continueHold
        if (refusal) {
          setResponseStatus(event, refusal.status)
          if (refusal.page != null) {
            setResponseHeader(event, 'content-type', 'text/html; charset=utf-8')
            return refusal.page
          }
          return { type: 'error', code: refusal.code, message: refusal.message, template: null }
        }
        // ApiConversationsController answers Continued with the thread as SideThreads.of reads it after the mark.
        thread = dismissedMeanwhile
          ? { limit: 20, exchanges: [] }
          : { limit: 20, exchanges: [exchange(40, OTHER, 'Fourteen.'), { ...exchange(41, ASKED, ANSWER), sideId: SIDE }] }
        sideList = [...sideList, { id: SIDE, title: ASKED, state: 'answered', at: '2026-12-05T07:35:20Z', reason: null }]
        return { sideId: SIDE, thread: structuredClone(thread) }
      },
    })
  })

  const entry = (c: VueWrapper, id: number) => c.find(`[data-entry-key="x${id}"]`)
  const continueButton = (c: VueWrapper, id: number) => entry(c, id).find<HTMLButtonElement>('[data-testid="chat-btw-continue"]')
  const sideLink = (c: VueWrapper, id: number) => entry(c, id).find<HTMLAnchorElement>('[data-testid="chat-btw-side-link"]')
  const retryButton = (c: VueWrapper, id: number) => entry(c, id).find<HTMLButtonElement>('[data-testid="chat-btw-continue-retry"]')
  const failureLine = (c: VueWrapper, id: number) => entry(c, id).find('[data-testid="chat-btw-continue-failure"]')
  const words = (el: { text: () => string }) => el.text().replace(/\s+/g, ' ').trim()
  const UNANSWERED = 'JClaw didn\'t answer, so no side conversation started.'
  const NOT_SAVED = 'JClaw couldn\'t save it, so no side conversation started.'
  // app/views/errors/500.html and 404.html as Play renders them outside DEV: a fork that throws answers with the first.
  const PLAY_500 = '<!DOCTYPE html>\n<html><head><title>Application error</title></head><body><h1>Oops, an error occurred</h1>'
    + '<p>This exception has been logged with id <strong>8a1c0f3e2</strong>.</p></body></html>'
  const PLAY_404 = '<!DOCTYPE html>\n<html><head><title>Not found</title></head><body><h1>Not found</h1>'
    + '<p>POST /api/conversations/2130/btw/41/side</p></body></html>'

  /** Each element the page scrolled into view from now on, with the options it gave; jsdom scrolls nothing itself. */
  function watchScrolls(): Array<{ el: Element, options: unknown }> {
    const scrolled: Array<{ el: Element, options: unknown }> = []
    vi.spyOn(Element.prototype, 'scrollIntoView').mockImplementation(function (this: Element, options?: unknown) {
      scrolled.push({ el: this, options })
    })
    return scrolled
  }

  it('continues an answered exchange as a side conversation, keeps it in the thread linked to the side, and lists the side', async () => {
    const component = await openChat()
    expect(words(continueButton(component, 41))).toBe('Continue as a side conversation')
    const readsBefore = sideReads

    await continueButton(component, 41).trigger('click')
    await flushPromises()

    expect(continues).toBe(1)
    expect(words(sideLink(component, 41))).toBe('Continued as a side conversation (opens in a new tab)')
    expect(sideLink(component, 41).attributes('href')).toBe(`/chat?conversation=${SIDE}`)
    expect(sideLink(component, 41).attributes('target')).toBe('_blank')
    expect(continueButton(component, 41).exists()).toBe(false)
    expect(words(continueButton(component, 40))).toBe('Continue as a side conversation')
    expect(sideLink(component, 40).exists()).toBe(false)
    expect(entries(component).map(e => e.attributes('data-entry-key'))).toEqual(['x40', 'x41'])
    await vi.waitFor(() => expect(component.find('[data-testid="queue-side-link"]').exists()).toBe(true))
    expect(component.find('[data-testid="queue-side-link"]').attributes('href')).toBe(`/chat?conversation=${SIDE}`)
    expect(sideReads).toBe(readsBefore + 1)
    await vi.waitFor(() => expect(announced(component)).toBe('Continued as a side conversation'))
  })

  it('hands the focus of the pressed Continue to the link that takes its place', async () => {
    const component = await openChat()
    continueButton(component, 41).element.focus()

    await continueButton(component, 41).trigger('click')
    await flushPromises()

    expect(document.activeElement).toBe(sideLink(component, 41).element)
  })

  it('reads Continuing… while the side starts, unavailable with its reason, and a second press starts no other', async () => {
    let release!: () => void
    continueHold = new Promise((resolve) => {
      release = resolve
    })
    const component = await openChat()
    const button = continueButton(component, 41)
    expect(button.attributes('aria-disabled')).toBeUndefined()
    expect(button.attributes('aria-description')).toBeUndefined()

    await button.trigger('click')
    await vi.waitFor(() => expect(continues).toBe(1))
    await flushPromises()
    expect(words(continueButton(component, 41))).toBe('Continuing…')
    expect(continueButton(component, 41).element).toBe(button.element)
    expect(button.attributes('aria-disabled')).toBe('true')
    expect(button.attributes('aria-description')).toBe('Unavailable: it’s being started now')
    expect(button.find('[data-testid="chat-btw-continuing-spinner"]').classes()).toContain('motion-reduce:animate-none')
    expect(continueButton(component, 40).attributes('aria-disabled')).toBeUndefined()
    await button.trigger('click')
    await flushPromises()
    release()

    await vi.waitFor(() => expect(sideLink(component, 41).exists()).toBe(true))
    expect(continues).toBe(1)
  })

  it('keeps the link, and its focus, when a read of the thread begun before the Continue answered comes back unmarked', async () => {
    let release!: () => void
    continueHold = new Promise((resolve) => {
      release = resolve
    })
    const component = await openChat()
    continueButton(component, 41).element.focus()
    await continueButton(component, 41).trigger('click')
    await vi.waitFor(() => expect(continues).toBe(1))
    let answerRead!: () => void
    const unmarked = structuredClone(thread)
    gated.set(`/api/conversations/${CONVO}/btw`, new Promise((resolve) => {
      answerRead = () => resolve(unmarked)
    }))
    emitBus('conversation.btw', { conversationId: CONVO })
    await flushPromises()

    release()
    await vi.waitFor(() => expect(sideLink(component, 41).exists()).toBe(true))
    await flushPromises()
    expect(document.activeElement).toBe(sideLink(component, 41).element)
    answerRead()
    await flushPromises()

    expect(sideLink(component, 41).exists()).toBe(true)
    expect(continueButton(component, 41).exists()).toBe(false)
    expect(document.activeElement).toBe(sideLink(component, 41).element)
  })

  it('shows the conversation opened while a Continue was out with its own thread, and says nothing once the Continue answers', async () => {
    const OPENED = 2131
    let release!: () => void
    continueHold = new Promise((resolve) => {
      release = resolve
    })
    serveConversation(OPENED, [
      { id: 11, role: 'user', content: 'Check the mail queue.', createdAt: '2026-12-05T08:00:00Z' },
      { id: 12, role: 'assistant', content: 'It is empty.', createdAt: '2026-12-05T08:00:05Z' },
    ])
    registerEndpoint(`/api/conversations/${OPENED}/queue`, () => structuredClone(queue))
    registerEndpoint(`/api/conversations/${OPENED}/btw`, () => ({ limit: 20, exchanges: [exchange(50, 'and the spam folder?', 'Three.')] }))
    registerEndpoint(`/api/conversations/${OPENED}/btw/usage`, () => [])
    registerEndpoint(`/api/conversations/${OPENED}/sides`, () => [])
    const component = await openChat()
    await continueButton(component, 41).trigger('click')
    await vi.waitFor(() => expect(continues).toBe(1))
    await (component.vm as unknown as { loadConversation: (id: number) => Promise<void> }).loadConversation(OPENED)
    await vi.waitFor(() => expect(entries(component).map(e => e.attributes('data-entry-key'))).toEqual(['x50']))
    const said = listen(component)

    release()
    await vi.waitFor(() => expect(sideList).toHaveLength(1))
    // Past the 100 ms the section waits before it fills the live region.
    await new Promise(resolve => setTimeout(resolve, 300))
    await flushPromises()

    expect(entries(component).map(e => e.attributes('data-entry-key'))).toEqual(['x50'])
    expect(said).toEqual([])
  })

  it('says under the exchange why no side conversation started, keeps Continue, and clears the reason on the next press', async () => {
    refusal = { status: 409, code: 'conflict', message: NOT_CHATS_OWN }
    const component = await openChat()
    const said = listen(component)
    const readsBefore = sideReads

    await continueButton(component, 41).trigger('click')
    await flushPromises()

    expect(text(component, '[data-entry-key="x41"] [data-testid="chat-btw-continue-failure"]')).toBe(NOT_CHATS_OWN)
    expect(retryButton(component, 41).exists()).toBe(false)
    expect(words(continueButton(component, 41))).toBe('Continue as a side conversation')
    expect(sideLink(component, 41).exists()).toBe(false)
    expect(entry(component, 40).find('[data-testid="chat-btw-continue-failure"]').exists()).toBe(false)
    expect(sideReads).toBe(readsBefore)
    await vi.waitFor(() => expect(said).toContain(NOT_CHATS_OWN))

    refusal = null
    await continueButton(component, 41).trigger('click')
    await flushPromises()

    expect(sideLink(component, 41).exists()).toBe(true)
    expect(entry(component, 41).find('[data-testid="chat-btw-continue-failure"]').exists()).toBe(false)
  })

  it('keeps an exchange the server no longer keeps, its reason under it and focus on its Continue, until the thread is read again', async () => {
    refusal = { status: 404, code: 'not_found', message: NOT_HELD }
    const component = await openChat()
    const said = listen(component)
    // Past its day while this tab still showed it.
    thread = { limit: 20, exchanges: [] }
    const readsBefore = threadReads
    continueButton(component, 41).element.focus()

    await continueButton(component, 41).trigger('click')
    await vi.waitFor(() => expect(said).toContain(NOT_HELD))
    await flushPromises()

    expect(threadReads).toBe(readsBefore)
    expect(entries(component).map(e => e.attributes('data-entry-key'))).toEqual(['x40', 'x41'])
    expect(text(component, '[data-entry-key="x41"] [data-testid="chat-btw-continue-failure"]')).toBe(NOT_HELD)
    expect(retryButton(component, 41).exists()).toBe(false)
    expect(document.activeElement).toBe(continueButton(component, 41).element)
    expect(continueButton(component, 41).attributes('aria-disabled')).toBeUndefined()

    emitBus('conversation.btw', { conversationId: CONVO })

    await vi.waitFor(() => expect(entries(component)).toHaveLength(0))
  })

  it('hands focus to the exchange now in its place when a reread drops the one being continued', async () => {
    let release!: () => void
    continueHold = new Promise((resolve) => {
      release = resolve
    })
    refusal = { status: 404, code: 'not_found', message: NOT_HELD }
    const component = await openChat()
    continueButton(component, 41).element.focus()
    await continueButton(component, 41).trigger('click')
    await vi.waitFor(() => expect(continues).toBe(1))

    // Another tab's question pushed it past the thread's limit.
    thread = { limit: 20, exchanges: [exchange(40, OTHER, 'Fourteen.')] }
    emitBus('conversation.btw', { conversationId: CONVO })
    await vi.waitFor(() => expect(entries(component)).toHaveLength(1))
    await flushPromises()

    expect(document.activeElement).toBe(entry(component, 40).element)
    release()
    await flushPromises()
    expect(document.activeElement).toBe(entry(component, 40).element)
  })

  const LATER = exchange(43, 'did the backup run?', 'Yes, at 02:00.', '2026-12-05T07:40:00Z')

  /** Presses x41's Continue from the keyboard and waits until the refusal is shown and said, focus kept on Continue. */
  async function refuseContinue(component: VueWrapper, answer: NonNullable<typeof refusal> = { status: 404, code: 'not_found', message: NOT_HELD },
    reason = NOT_HELD) {
    refusal = answer
    const said = listen(component)
    continueButton(component, 41).element.focus()
    await continueButton(component, 41).trigger('click')
    await vi.waitFor(() => expect(said).toContain(reason))
    await flushPromises()
    expect(document.activeElement).toBe(continueButton(component, 41).element)
  }

  /**
   * Answers the next read of the thread with `exchanges`, as a conversation.btw event brings it, and waits until the
   * section shows them, so `exchanges` must differ from what it shows.
   */
  async function rereadThread(component: VueWrapper, exchanges: BtwExchange[]) {
    thread = { limit: 20, exchanges }
    emitBus('conversation.btw', { conversationId: CONVO })
    await vi.waitFor(() => expect(entries(component).map(e => e.attributes('data-entry-key')))
      .toEqual(exchanges.map(x => `x${x.id}`)))
    await flushPromises()
  }

  it('hands focus from a refused Continue to the exchange now in its place once a later read drops its exchange', async () => {
    const after = exchange(42, 'and the staging box?', 'Untouched.')
    thread = { limit: 20, exchanges: [exchange(40, OTHER, 'Fourteen.'), exchange(41, ASKED, ANSWER), after] }
    const component = await openChat()
    await refuseContinue(component)

    // A read that still holds the exchange, here one bringing another tab's question, leaves focus where it was.
    await rereadThread(component, [exchange(40, OTHER, 'Fourteen.'), exchange(41, ASKED, ANSWER), after, LATER])
    expect(document.activeElement).toBe(continueButton(component, 41).element)
    expect(text(component, '[data-entry-key="x41"] [data-testid="chat-btw-continue-failure"]')).toBe(NOT_HELD)

    // Past its day by the next read.
    await rereadThread(component, [exchange(40, OTHER, 'Fourteen.'), after, LATER])

    expect(document.activeElement).toBe(entry(component, 42).element)
  })

  it('hands focus from a refused Continue to the exchange before it when a later read drops the last one', async () => {
    const component = await openChat()
    await refuseContinue(component)

    await rereadThread(component, [exchange(40, OTHER, 'Fourteen.')])

    expect(document.activeElement).toBe(entry(component, 40).element)
  })

  it('hands focus from a Continue that failed to the link once a later read shows the exchange continued in another tab', async () => {
    const component = await openChat()
    await refuseContinue(component, { status: 500, page: PLAY_500 }, NOT_SAVED)
    thread = { limit: 20, exchanges: [exchange(40, OTHER, 'Fourteen.'), { ...exchange(41, ASKED, ANSWER), sideId: SIDE }] }

    emitBus('conversation.btw', { conversationId: CONVO })
    await vi.waitFor(() => expect(sideLink(component, 41).exists()).toBe(true))
    await flushPromises()

    expect(failureLine(component, 41).exists()).toBe(false)
    expect(document.activeElement).toBe(sideLink(component, 41).element)
  })

  it.each([
    ['went unanswered', UNANSWERED, () => unreachable.add(CONTINUE)],
    ['failed on the server', NOT_SAVED, () => {
      refusal = { status: 500, page: PLAY_500 }
    }],
  ])('offers Continue again with no reason once the side a Continue that %s left started elsewhere is deleted', async (_, reason, fail) => {
    fail()
    const component = await openChat()
    await continueButton(component, 41).trigger('click')
    await flushPromises()
    expect(words(failureLine(component, 41))).toBe(`${reason} Retry`)
    unreachable.clear()
    refusal = null

    await rereadThread(component, [exchange(40, OTHER, 'Fourteen.'), exchange(41, ASKED, ANSWER), LATER])
    expect(words(failureLine(component, 41))).toBe(`${reason} Retry`)
    await rereadThread(component, [{ ...exchange(41, ASKED, ANSWER), sideId: SIDE }, LATER])
    expect(failureLine(component, 41).exists()).toBe(false)
    // SideThreads.sidesDeleted unmarks it, so it can be continued again.
    await rereadThread(component, [exchange(41, ASKED, ANSWER), LATER, exchange(44, 'and the certs?', 'Renewed.', '2026-12-05T07:45:00Z')])

    expect(failureLine(component, 41).exists()).toBe(false)
    expect(retryButton(component, 41).exists()).toBe(false)
    expect(words(continueButton(component, 41))).toBe('Continue as a side conversation')
    expect(continueButton(component, 41).attributes('aria-disabled')).toBeUndefined()
  })

  it('leaves focus where the operator moved it from a refused Continue when a later read drops its exchange', async () => {
    const component = await openChat()
    await refuseContinue(component)
    const box = component.find<HTMLTextAreaElement>('#chat-message-input').element
    box.focus()

    await rereadThread(component, [exchange(40, OTHER, 'Fourteen.')])

    expect(document.activeElement).toBe(box)
  })

  it('hands focus on from a refused exchange the operator left and came back to before a later read dropped it', async () => {
    const component = await openChat()
    await refuseContinue(component)
    component.find<HTMLTextAreaElement>('#chat-message-input').element.focus()
    await rereadThread(component, [exchange(40, OTHER, 'Fourteen.'), exchange(41, ASKED, ANSWER), LATER])
    entry(component, 41).find<HTMLButtonElement>('[data-testid="chat-btw-copy"]').element.focus()

    await rereadThread(component, [exchange(40, OTHER, 'Fourteen.'), LATER])

    expect(document.activeElement).toBe(entry(component, 43).element)
  })

  const RAILS = [
    ['docked', 1200, false, '#chat-rail-title'],
    ['an overlay', 390, true, '#chat-rail-title-overlay'],
  ] as const

  /** The chat page at `width` with its rail in view, which stays for a side the Queue lists from an earlier /btw. */
  async function openChatWithListedSide(width: number, opens: boolean): Promise<VueWrapper> {
    sideList = [{ id: SIDE - 1, title: 'what changed in nginx overnight?', state: 'answered', at: '2026-12-05T07:30:00Z', reason: null }]
    const component = await openChat(width)
    if (opens) {
      await component.find('#chat-rail-toggle').trigger('click')
      await flushPromises()
    }
    await vi.waitFor(() => expect(component.find('[data-testid="queue-side-link"]').exists()).toBe(true))
    expect(section(component).exists()).toBe(true)
    return component
  }

  /** Answers the next read of the thread with none, as after a Dismiss in another tab, and waits for the section to go. */
  async function rereadThreadGone(component: VueWrapper) {
    thread = { limit: 20, exchanges: [] }
    emitBus('conversation.btw', { conversationId: CONVO })
    await vi.waitFor(() => expect(section(component).exists()).toBe(false))
    await flushPromises()
  }

  it.each(RAILS)('hands focus from a refused Continue to the rail\'s title when a later read finds the whole thread gone and the rail, %s, stays for a listed side', async (_, width, opens, title) => {
    const component = await openChatWithListedSide(width, opens)
    await refuseContinue(component)

    await rereadThreadGone(component)

    expect(component.find('[data-testid="queue-side-link"]').exists()).toBe(true)
    expect(document.activeElement).toBe(component.find(title).element)
  })

  it.each(RAILS)('hands focus from a Continue still starting to the rail\'s title when a read finds the whole thread gone and the rail, %s, stays for a listed side', async (_, width, opens, title) => {
    let release!: () => void
    continueHold = new Promise((resolve) => {
      release = resolve
    })
    dismissedMeanwhile = true
    const component = await openChatWithListedSide(width, opens)
    continueButton(component, 41).element.focus()
    await continueButton(component, 41).trigger('click')
    await vi.waitFor(() => expect(continues).toBe(1))
    await flushPromises()
    expect(document.activeElement).toBe(continueButton(component, 41).element)

    await rereadThreadGone(component)

    expect(document.activeElement).toBe(component.find(title).element)
    release()
    await vi.waitFor(() => expect(component.findAll('[data-testid="queue-side-link"]')).toHaveLength(2))
    await flushPromises()
    expect(section(component).exists()).toBe(false)
    expect(document.activeElement).toBe(component.find(title).element)
  })

  it('says JClaw did not answer when the request goes unanswered, with Retry beside it', async () => {
    unreachable.add(CONTINUE)
    const component = await openChat()
    const said = listen(component)

    await continueButton(component, 41).trigger('click')
    await flushPromises()

    expect(words(failureLine(component, 41))).toBe(`${UNANSWERED} Retry`)
    expect(retryButton(component, 41).attributes('aria-label')).toBe(`Retry: ${ASKED}`)
    expect(words(continueButton(component, 41))).toBe('Continue as a side conversation')
    await vi.waitFor(() => expect(said).toContain(UNANSWERED))
  })

  it.each([
    ['Play\'s HTML error page', { status: 500, page: PLAY_500 }],
    ['the API\'s own error envelope', { status: 500, code: 'internal_error', message: 'An unexpected error occurred.' }],
    ['a gateway\'s 502', { status: 502, page: '<html><body>Bad Gateway</body></html>' }],
  ])('says JClaw couldn\'t save it, with Retry, on a 5xx carrying %s, and never the request or the transport\'s words', async (_, answer) => {
    refusal = answer
    const component = await openChat()
    const said = listen(component)

    await continueButton(component, 41).trigger('click')
    await flushPromises()

    expect(words(failureLine(component, 41))).toBe(`${NOT_SAVED} Retry`)
    expect(retryButton(component, 41).attributes('aria-label')).toBe(`Retry: ${ASKED}`)
    await vi.waitFor(() => expect(said).toContain(NOT_SAVED))
    const everything = `${text(component, '[data-testid="chat-rail-section-btw"]')} ${said.join(' ')}`
    for (const transport of ['/api/', 'POST', 'Internal Server Error', 'Bad Gateway', 'Oops', 'unexpected', `${answer.status}`]) {
      expect(everything).not.toContain(transport)
    }
  })

  it('starts the side on Retry after a 5xx, and the reason and Retry go with the link that takes their place', async () => {
    refusal = { status: 500, page: PLAY_500 }
    const component = await openChat()
    await continueButton(component, 41).trigger('click')
    await flushPromises()
    refusal = null

    await retryButton(component, 41).trigger('click')
    await flushPromises()

    expect(continues).toBe(2)
    expect(sideLink(component, 41).attributes('href')).toBe(`/chat?conversation=${SIDE}`)
    expect(failureLine(component, 41).exists()).toBe(false)
    expect(retryButton(component, 41).exists()).toBe(false)
  })

  it('keeps focus on the exchange through a Retry: on Continue while it starts, back on Retry when it fails again, then on the link', async () => {
    let release!: () => void
    refusal = { status: 503, page: PLAY_500 }
    const component = await openChat()
    await continueButton(component, 41).trigger('click')
    await flushPromises()
    retryButton(component, 41).element.focus()
    continueHold = new Promise((resolve) => {
      release = resolve
    })

    await retryButton(component, 41).trigger('click')
    await vi.waitFor(() => expect(continues).toBe(2))
    await flushPromises()

    expect(words(continueButton(component, 41))).toBe('Continuing…')
    expect(document.activeElement).toBe(continueButton(component, 41).element)
    release()
    await vi.waitFor(() => expect(retryButton(component, 41).exists()).toBe(true))
    await flushPromises()
    expect(document.activeElement).toBe(retryButton(component, 41).element)

    continueHold = null
    refusal = null
    await retryButton(component, 41).trigger('click')
    await flushPromises()

    expect(document.activeElement).toBe(sideLink(component, 41).element)
  })

  it('says JClaw refused it, with no Retry, for a refusal that carries no reason of the server\'s', async () => {
    refusal = { status: 404, page: PLAY_404 }
    const component = await openChat()

    await continueButton(component, 41).trigger('click')
    await flushPromises()

    expect(words(failureLine(component, 41))).toBe('JClaw refused it, so no side conversation started.')
    expect(retryButton(component, 41).exists()).toBe(false)
  })

  it.each([
    ['goes unanswered', () => unreachable.add(CONTINUE)],
    ['fails on the server', () => {
      refusal = { status: 500, page: PLAY_500 }
    }],
    ['is refused as no longer kept', () => {
      refusal = { status: 404, code: 'not_found', message: NOT_HELD }
    }],
  ])('scrolls the reason into view when a Continue %s, as the rail does an entry it reveals', async (_, fail) => {
    fail()
    const component = await openChat()
    const scrolled = watchScrolls()

    await continueButton(component, 41).trigger('click')
    await flushPromises()

    expect(scrolled.at(-1)).toEqual({ el: failureLine(component, 41).element, options: { block: 'nearest' } })
  })

  it('scrolls nothing when a Continue starts the side', async () => {
    const component = await openChat()
    const scrolled = watchScrolls()

    await continueButton(component, 41).trigger('click')
    await flushPromises()

    expect(sideLink(component, 41).exists()).toBe(true)
    expect(scrolled).toEqual([])
  })

  it('offers Continue unavailable, with its reason, on a conversation that began outside Chat', async () => {
    queue = { ...queue, channel: 'telegram' }
    const component = await openChat()
    const button = continueButton(component, 41)

    expect(button.attributes('aria-disabled')).toBe('true')
    expect(button.attributes('aria-description')).toBe('Unavailable: this conversation began outside Chat')
    await button.trigger('click')
    await flushPromises()

    expect(continues).toBe(0)
    await vi.waitFor(() => expect(describedAs(button.element))
      .toBe('Continue as a side conversation: this conversation began outside Chat'))
  })

  it('offers Continue unavailable on a service agent\'s conversation, whose thread can be dismissed but takes no new question (JF-1168)', async () => {
    registerEndpoint('/api/agents', () => [
      { id: 1, name: 'desk', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5',
        enabled: true, isMain: false, thinkingMode: null, providerConfigured: true, serviceAgent: true },
    ])
    const component = await openChat()
    const button = continueButton(component, 41)

    await button.trigger('click')
    await flushPromises()

    expect(continues).toBe(0)
    expect(button.attributes('aria-description'))
      .toBe('Unavailable: this is a service agent, so its side conversations are read-only')
    expect(text(component, '[data-testid="chat-btw-cap"]'))
      .toBe('Keeps the last 20, for a day after the last question. A service agent takes no new side question.')
    expect(component.find('[data-testid="chat-btw-dismiss"]').exists()).toBe(true)
  })

  it('shows an exchange another tab continued as its link once the thread is read again', async () => {
    const component = await openChat()
    thread = { limit: 20, exchanges: [exchange(40, OTHER, 'Fourteen.'), { ...exchange(41, ASKED, ANSWER), sideId: SIDE }] }

    emitBus('conversation.btw', { conversationId: CONVO })

    await vi.waitFor(() => expect(sideLink(component, 41).exists()).toBe(true))
    expect(sideLink(component, 41).attributes('href')).toBe(`/chat?conversation=${SIDE}`)
    expect(continueButton(component, 41).exists()).toBe(false)
    expect(continues).toBe(0)
  })
})
