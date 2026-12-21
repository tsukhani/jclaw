import { describe, it, expect, vi, beforeEach, afterEach, afterAll } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { readBody } from 'h3'
import Chat from '~/pages/chat.vue'
import type { JclawEditRequest, McpElicitation } from '~/types/api'
import { serveConversation } from './conversation-endpoint'
import { fakeConversationStreams, streamOn } from './conversation-stream'
import { clock, editRecord, editRequest, elicitation } from './self-edit-fixtures'

// The SSE bus is mocked so a test delivers the server's events to the handlers the page registers.
const bus = vi.hoisted(() => ({
  handlers: [] as Array<{ type: string, handler: (data: unknown, type: string) => void }>,
  openHandlers: [] as Array<() => void>,
}))

vi.mock('~/composables/useEventBus', () => ({
  useEventBus: () => {
    const on = (type: string, handler: (data: unknown, type: string) => void) => {
      bus.handlers.push({ type, handler })
    }
    return {
      on,
      off: () => {},
      onEvent: on,
      onOpen: (handler: () => void) => {
        bus.openHandlers.push(handler)
      },
    }
  },
}))

function emitBus(type: string, data: unknown) {
  for (const entry of bus.handlers) {
    if (entry.type === type) entry.handler(data, type)
  }
}

// A page's last reads can land after the file's environment closes, which vitest reports as a teardown error.
afterAll(() => {
  for (const level of ['error', 'warn', 'log'] as const) vi.spyOn(console, level).mockImplementation(() => {})
})

let waiting: JclawEditRequest[]
let forms: McpElicitation[]

beforeEach(() => {
  fakeConversationStreams()
  bus.handlers.length = 0
  bus.openHandlers.length = 0
  waiting = []
  forms = []
  clearNuxtData()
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
  registerEndpoint('/api/conversations', () => [])
  registerEndpoint('/api/subagent-runs', () => [])
  registerEndpoint('/api/conversations/5/queue', () => ({ busy: false, queueSize: 0 }))
  registerEndpoint('/api/mcp-servers/elicitations', () => forms)
  registerEndpoint('/api/subagents/jclaw-edits', { method: 'GET', handler: () => waiting })
})

afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

const USER = { id: 1, role: 'user', content: 'Rename the sandbox setting in JClaw.', createdAt: '2026-12-05T06:21:00Z' }
// Written when the request is raised, so its id sorts before the assistant row that holds the call.
const ASSISTANT = {
  id: 3,
  role: 'assistant',
  content: 'Starting a coding run for it.',
  toolCalls: [{ id: 'call-1', name: 'subagent_spawn', arguments: '{"edit_jclaw":true}' }],
  createdAt: '2026-12-05T06:22:00Z',
}

async function openConversation(rows: unknown[]) {
  serveConversation(5, rows as Array<{ id: number }>)
  const component = await mountSuspended(Chat)
  await flushPromises()
  await (component.vm as unknown as { loadConversation: (id: number) => Promise<void> }).loadConversation(5)
  await flushPromises()
  return component
}

const dock = (c: VueWrapper) => c.find('[data-testid="chat-question-dock"]')
const record = (c: VueWrapper) => c.find('[data-testid="chat-self-edit-record"]')
const recordLine = (c: VueWrapper) => c.find('[data-testid="chat-self-edit-record-line"]').text()
const status = (c: VueWrapper) => c.find('[data-testid="self-edit-approval-status"]').text()

describe('Chat page — a coding run waiting to edit JClaw', () => {
  it('docks the prompt above the message box and draws its record between the call that raised it and the reply', async () => {
    waiting = [editRequest({ recordId: 2 })]
    const c = await openConversation([USER, editRecord(2), ASSISTANT])
    await vi.waitFor(() => expect(dock(c).find('[data-testid="self-edit-approval"]').exists()).toBe(true))
    expect(recordLine(c)).toBe(`Approve or decline it below, by ${clock('2026-12-05T06:27:00Z')}.`)
    const reply = c.findAll('.prose-chat').find(p => p.text() === 'Starting a coding run for it.')!
    const calls = c.findAll('button[title$=" tool calls"]').at(-1)!
    expect(calls.element.compareDocumentPosition(record(c).element) & Node.DOCUMENT_POSITION_FOLLOWING, 'after the calls').toBeTruthy()
    expect(record(c).element.compareDocumentPosition(reply.element) & Node.DOCUMENT_POSITION_FOLLOWING, 'before the reply').toBeTruthy()
    expect(c.findAll('[data-testid="chat-self-edit-record"]')).toHaveLength(1)
    await vi.waitFor(() => expect(status(c)).toBe('main asks you to approve a coding run that edits JClaw.'))
  })

  it('posts a decline, closes the prompt, and says what came of it once the record moves on', async () => {
    waiting = [editRequest({ recordId: 2 })]
    const bodies: unknown[] = []
    registerEndpoint('/api/subagents/jclaw-edits/req-1', {
      method: 'POST',
      handler: async (event) => {
        bodies.push(await readBody(event))
        return { status: 'ok', action: 'decline' }
      },
    })
    const c = await openConversation([USER, editRecord(2), ASSISTANT])
    await vi.waitFor(() => expect(status(c)).toBe('main asks you to approve a coding run that edits JClaw.'))
    await c.find('[data-testid="self-edit-approval-decline"]').trigger('click')
    await vi.waitFor(() => expect(dock(c).exists()).toBe(false))
    expect(bodies).toEqual([{ action: 'decline' }])

    emitBus('codingrun.jclawedit.closed', { id: 'req-1', conversationId: 5, recordId: 2, action: 'decline' })
    emitBus('codingrun.jclawedit.record', {
      ...(editRecord(2).metadata as object), conversationId: 5, recordId: 2, state: 'declined', answeredAt: '2026-12-05T06:24:00Z',
    })
    await vi.waitFor(() => expect(recordLine(c)).toBe(`You declined it at ${clock('2026-12-05T06:24:00Z')}. Nothing started.`))
    await vi.waitFor(() => expect(status(c)).toBe('Declined. Nothing started.'))
  })

  it('docks a request announced while the conversation is open, and its record before the turn\'s rows are saved', async () => {
    const c = await openConversation([USER])
    expect(dock(c).exists()).toBe(false)
    emitBus('codingrun.jclawedit.record', { ...(editRecord(2).metadata as object), conversationId: 5, recordId: 2 })
    emitBus('codingrun.jclawedit', editRequest({ recordId: 2 }))
    await vi.waitFor(() => expect(dock(c).find('[data-testid="self-edit-approval"]').exists()).toBe(true))
    expect(c.findAll('[data-testid="chat-self-edit-record"]')).toHaveLength(1)
    expect(record(c).attributes('data-state')).toBe('pending')
  })

  it('shows and announces a request refused before asking, which docks nothing', async () => {
    const c = await openConversation([USER])
    emitBus('codingrun.jclawedit.record', {
      ...(editRecord(2).metadata as object), conversationId: 5, recordId: 2, state: 'not_asked', reason: 'outside_content',
    })
    await vi.waitFor(() => expect(record(c).attributes('data-state')).toBe('not_asked'))
    expect(recordLine(c)).toBe('This conversation has read outside content, so JClaw will not ask here. Start a new conversation to ask again.')
    expect(dock(c).exists()).toBe(false)
    await vi.waitFor(() => expect(status(c)).toBe('JClaw did not ask: this conversation has read outside content. Nothing started.'))
  })

  it('queues a request behind an older MCP question, and docks it once that is answered', async () => {
    waiting = [editRequest({ recordId: 2, raisedAt: '2026-12-05T06:22:00Z' })]
    forms = [elicitation('f1', { expiresAt: '2026-12-05T06:26:00Z' })]
    const c = await openConversation([USER, editRecord(2), ASSISTANT])
    await vi.waitFor(() => expect(dock(c).find('[data-testid="mcp-elicitation"]').exists()).toBe(true))
    expect(dock(c).find('[data-testid="self-edit-approval"]').exists()).toBe(false)
    expect(recordLine(c))
      .toBe(`Waiting: answer the question from jira below first. This one lapses at ${clock('2026-12-05T06:27:00Z')}.`)
    emitBus('mcp.elicitation.closed', { id: 'f1', conversationId: 5, action: 'cancel' })
    await vi.waitFor(() => expect(dock(c).find('[data-testid="self-edit-approval"]').exists()).toBe(true))
    expect(recordLine(c)).toBe(`Approve or decline it below, by ${clock('2026-12-05T06:27:00Z')}.`)
  })

  it('reads the records again on a reconnect while one is drawn pending, since the bus replays nothing', async () => {
    waiting = [editRequest({ recordId: 2 })]
    const c = await openConversation([USER, editRecord(2), ASSISTANT])
    await vi.waitFor(() => expect(record(c).attributes('data-state')).toBe('pending'))
    waiting = []
    const asked = serveConversation(5, [USER, editRecord(2, { state: 'lapsed', reason: 'restart' }), ASSISTANT] as Array<{ id: number }>)
    bus.openHandlers.forEach(handler => handler())
    await vi.waitFor(() => expect(record(c).attributes('data-state')).toBe('lapsed'))
    expect(recordLine(c)).toBe('JClaw restarted before you answered, so nothing started.')
    expect(dock(c).exists()).toBe(false)
    expect(asked.filter(q => q.after === '1'), 'one read from just before the oldest record drawn pending').toHaveLength(1)
  })

  // As ParallelToolExecutor sends them: the "Using tool" status, then a status whose content is the call's start or end.
  function callStarts(stream: ReturnType<typeof streamOn>, id: string, name: string, args = '{}') {
    stream.send({ type: 'status', content: `Using tool: ${name}` })
    stream.send({ type: 'status', content: JSON.stringify({ toolStart: { id, name, icon: 'wrench', arguments: args } }) })
  }
  function callEnds(stream: ReturnType<typeof streamOn>, id: string, resultText: string) {
    stream.send({ type: 'status', content: JSON.stringify({ toolEnd: { id, resultText } }) })
  }
  const progress = (c: VueWrapper) => c.find('[data-testid="stream-progress"] .animate-pulse').text()
  // An async spawn's result, as SubagentAsyncRunner acknowledges the run it started.
  const ACK_417 = '{"run_id":"417","conversation_id":"9130","status":"RUNNING"}'
  const ACK_418 = '{"run_id":"418","conversation_id":"9131","status":"RUNNING"}'

  async function openTurn(rows: unknown[] = [USER]) {
    const c = await openConversation(rows)
    const stream = streamOn(5)
    stream.open()
    stream.send({ type: 'init', conversationId: 5, turn: 1 })
    return { c, stream }
  }

  it('reads "Waiting for your approval…" while the round\'s only unfinished call waits on a request, and goes back once it ends', async () => {
    const { c, stream } = await openTurn()
    callStarts(stream, 'call-1', 'subagent_spawn')
    await flushPromises()
    expect(progress(c)).toBe('Generating…')
    emitBus('codingrun.jclawedit', editRequest({ recordId: 2, toolCallId: 'call-1' }))
    await vi.waitFor(() => expect(progress(c)).toBe('Waiting for your approval…'))
    callStarts(stream, 'call-2', 'jclaw_api')
    await vi.waitFor(() => expect(progress(c), 'another call of the round is working').toBe('Generating…'))
    callEnds(stream, 'call-2', 'HTTP 200')
    await vi.waitFor(() => expect(progress(c), 'that call ended, whatever it was').toBe('Waiting for your approval…'))
    emitBus('codingrun.jclawedit.closed', { id: 'req-1', conversationId: 5, recordId: 2, action: 'approve' })
    await vi.waitFor(() => expect(progress(c), 'approved, the spawn starts its run').toBe('Generating…'))
    callEnds(stream, 'call-1', ACK_418)
    stream.send({ type: 'tool_call', id: 'call-1', name: 'subagent_spawn', arguments: '{}', resultText: ACK_418 })
    stream.send({ type: 'tool_call', id: 'call-2', name: 'jclaw_api', arguments: '{}', resultText: 'HTTP 200' })
    callStarts(stream, 'call-3', 'subagent_spawn')
    await flushPromises()
    expect(progress(c), 'a spawn in the next round with no request').toBe('Generating…')
  })

  it('reads "Waiting for your approval…" once the round\'s other spawn has returned and only the request waits', async () => {
    const { c, stream } = await openTurn()
    callStarts(stream, 'call-faq', 'subagent_spawn')
    callStarts(stream, 'call-2', 'subagent_spawn')
    emitBus('codingrun.jclawedit', editRequest({ recordId: 2, toolCallId: 'call-2' }))
    await vi.waitFor(() => expect(c.find('[data-testid="chat-question-dock"]').exists()).toBe(true))
    expect(progress(c), 'the FAQ run\'s spawn is still starting it').toBe('Generating…')
    callEnds(stream, 'call-faq', ACK_417)
    await vi.waitFor(() => expect(progress(c)).toBe('Waiting for your approval…'))
  })

  it('reads "Waiting for your approval…" on a page opened while the request waits, from the turn\'s replayed frames', async () => {
    waiting = [editRequest({ id: 'req-2', recordId: 4, toolCallId: 'call-2', ordinal: 2 })]
    const { c, stream } = await openTurn([USER,
      editRecord(2, { state: 'approved', runId: 418, answeredAt: '2026-12-05T06:23:00Z' }),
      editRecord(4, { requestId: 'req-2', toolCallId: 'call-2', ordinal: 2 })])
    callStarts(stream, 'call-1', 'subagent_spawn')
    callStarts(stream, 'call-2', 'subagent_spawn')
    callEnds(stream, 'call-1', '{"run_id":"418","conversation_id":"9131","status":"RUNNING"}')

    await vi.waitFor(() => expect(progress(c)).toBe('Waiting for your approval…'))
    expect(c.find('[data-testid="chat-question-dock"]').exists()).toBe(true)
  })

  it('reads "Generating…" on a page opened while the request waits and the round\'s other spawn has not returned', async () => {
    waiting = [editRequest({ id: 'req-2', recordId: 4, toolCallId: 'call-2', ordinal: 2 })]
    const { c, stream } = await openTurn([USER,
      editRecord(2, { state: 'approved', runId: 418, answeredAt: '2026-12-05T06:23:00Z' }),
      editRecord(4, { requestId: 'req-2', toolCallId: 'call-2', ordinal: 2 })])
    callStarts(stream, 'call-1', 'subagent_spawn')
    callStarts(stream, 'call-2', 'subagent_spawn')

    await vi.waitFor(() => expect(c.find('[data-testid="chat-question-dock"]').exists()).toBe(true))
    expect(progress(c)).toBe('Generating…')
  })

  it('reads "Waiting for your answer…" while an MCP call waits on its form and a request waits behind it', async () => {
    const { c, stream } = await openTurn()
    callStarts(stream, 'call-jira', 'mcp_jira', '{"tool":"create_issue","args":{"summary":"Name clips"}}')
    callStarts(stream, 'call-1', 'subagent_spawn')
    emitBus('codingrun.jclawedit', editRequest({ recordId: 2, toolCallId: 'call-1', raisedAt: '2026-12-05T06:22:30Z' }))
    await flushPromises()
    expect(progress(c), 'the MCP call has asked nothing yet').toBe('Generating…')
    emitBus('mcp.elicitation', elicitation('f1', { toolCallId: 'call-jira', expiresAt: '2026-12-05T06:26:00Z' }))
    await vi.waitFor(() => expect(progress(c)).toBe('Waiting for your answer…'))
    emitBus('mcp.elicitation.closed', { id: 'f1', conversationId: 5, action: 'accept' })
    await vi.waitFor(() => expect(progress(c), 'the answered MCP call works on').toBe('Generating…'))
  })

  it('lists the round\'s calls in the streaming bubble as they start, the waiting one unfinished', async () => {
    const { c, stream } = await openTurn()
    callStarts(stream, 'call-faq', 'subagent_spawn', '{"label":"bookings-faq-draft"}')
    callStarts(stream, 'call-1', 'subagent_spawn', '{"label":"telegram-name-wrap"}')
    emitBus('codingrun.jclawedit', editRequest({ recordId: 2, toolCallId: 'call-1' }))
    callEnds(stream, 'call-faq', ACK_417)
    await vi.waitFor(() => expect(progress(c)).toBe('Waiting for your approval…'))

    const block = c.findAll('button[title$=" tool calls"]').at(-1)!
    expect(block.text()).toBe('2 tool calls')
    const rows = block.element.parentElement!.querySelectorAll('button[type="button"]:not([title$=" tool calls"])')
    expect([...rows].map(r => [r.textContent!.replace(/\s+/g, ' ').trim(), (r as HTMLButtonElement).disabled])).toEqual([
      ['Used tool: subagent_spawn · bookings-faq-draft', false],
      ['Used tool: subagent_spawn · telegram-name-wrap, still running', true],
    ])
    expect(rows[1]!.querySelector('.sr-only')!.textContent, 'only a screen reader hears it').toBe(', still running')
    expect(block.element.parentElement!.querySelector('pre'), 'a call that ended while another waits stays closed').toBeNull()

    emitBus('codingrun.jclawedit.closed', { id: 'req-1', conversationId: 5, recordId: 2, action: 'approve' })
    callEnds(stream, 'call-1', ACK_418)
    await vi.waitFor(() => expect(progress(c)).toBe('Generating…'))
    const after = block.element.parentElement!.querySelectorAll('button[type="button"]:not([title$=" tool calls"])')
    expect([...after].map(r => [r.textContent!.replace(/\s+/g, ' ').trim(), (r as HTMLButtonElement).disabled])).toEqual([
      ['Used tool: subagent_spawn · bookings-faq-draft', false],
      ['Used tool: subagent_spawn · telegram-name-wrap', false],
    ])
    // The last call of the round to end opens, its JSON result indented.
    expect(block.element.parentElement!.querySelector('pre')!.textContent).toBe(JSON.stringify(JSON.parse(ACK_418), null, 2))
  })

  it('draws the open round\'s text above its record and the record above the progress line, then the record under its call once the round is saved', async () => {
    const { c, stream } = await openTurn()
    callStarts(stream, 'call-1', 'subagent_spawn', '{"label":"telegram-name-wrap"}')
    stream.send({ type: 'token', content: 'Handing this to Claude Code.' })
    emitBus('codingrun.jclawedit.record', { ...(editRecord(2).metadata as object), conversationId: 5, recordId: 2 })
    emitBus('codingrun.jclawedit', editRequest({ recordId: 2, toolCallId: 'call-1' }))
    await vi.waitFor(() => expect(progress(c)).toBe('Waiting for your approval…'))
    const text = () => c.findAll('.prose-chat').find(p => p.text() === 'Handing this to Claude Code.')!.element
    await vi.waitFor(() => expect(text()).toBeTruthy())
    const calls = c.findAll('button[title$=" tool calls"]').at(-1)!.element
    const follows = (a: Element, b: Element) => !!(a.compareDocumentPosition(b) & Node.DOCUMENT_POSITION_FOLLOWING)
    const line = c.find('[data-testid="stream-progress"]').element
    expect(follows(calls, text()), 'the round\'s text under its calls').toBe(true)
    expect(follows(text(), record(c).element), 'the record under the text that explains it').toBe(true)
    expect(follows(record(c).element, line), 'the progress line under the record').toBe(true)

    emitBus('codingrun.jclawedit.closed', { id: 'req-1', conversationId: 5, recordId: 2, action: 'approve' })
    callEnds(stream, 'call-1', ACK_418)
    stream.send({ type: 'tool_call', id: 'call-1', name: 'subagent_spawn', arguments: '{}', resultText: ACK_418 })
    await vi.waitFor(() => expect(follows(record(c).element, text()), 'the saved round holds its record').toBe(true))
    expect(follows(calls, record(c).element)).toBe(true)
    expect(c.findAll('[data-testid="chat-self-edit-record"]')).toHaveLength(1)
  })

  it('fetches no rows on a reconnect while no record is drawn pending', async () => {
    const c = await openConversation([USER, editRecord(2, { state: 'declined' }), ASSISTANT])
    await vi.waitFor(() => expect(record(c).attributes('data-state')).toBe('declined'))
    const asked = serveConversation(5, [USER, editRecord(2, { state: 'declined' }), ASSISTANT] as Array<{ id: number }>)
    bus.openHandlers.forEach(handler => handler())
    await flushPromises()
    expect(asked.filter(q => q.after === '1')).toEqual([])
  })
})

// jsdom lays nothing out, so the chat column and its parts report the heights Chromium measured (the JF-716 review
// driver): a 49 px chat header, a 154 px message box and jira's one-question form, whose footer takes two rows at
// 844 × 390, where the docked outline narrows the column, and one at 1440 × 900.
interface Layout { column: number, parts: Record<string, number> }
const PARTS = {
  'chat-header': 49,
  'chat-composer': 154,
  'mcp-elicitation-head': 56,
  'mcp-elicitation-field-project': 49,
}
const SIDEWAYS = { column: 334, parts: { ...PARTS, 'mcp-elicitation-foot': 85 }, floor: 56 + 16 + 49 + 85 + 8 + 2 + 8 }
const DESKTOP = { column: 844, parts: { ...PARTS, 'mcp-elicitation-foot': 47 }, floor: 56 + 16 + 49 + 47 + 8 + 2 + 8 }

describe('Chat page — an MCP server\'s question on a short screen (JF-716)', () => {
  const restore: Array<() => void> = []
  afterEach(() => {
    while (restore.length) restore.pop()!()
  })

  /** Lays the chat column out as Chromium did: the viewport less the 56 px top bar, and the parts in it. */
  function layOut({ column, parts }: Layout) {
    const offset = Object.getOwnPropertyDescriptor(HTMLElement.prototype, 'offsetHeight')!
    const client = Object.getOwnPropertyDescriptor(Element.prototype, 'clientHeight')!
    Object.defineProperty(HTMLElement.prototype, 'offsetHeight', {
      configurable: true,
      get(this: HTMLElement) {
        return this.style.display === 'none' ? 0 : parts[this.dataset.testid ?? ''] ?? 0
      },
    })
    Object.defineProperty(Element.prototype, 'clientHeight', {
      configurable: true,
      get(this: Element) {
        return this.querySelector(':scope > [data-testid="chat-overlay-host"]') ? column : 0
      },
    })
    restore.push(() => {
      Object.defineProperty(HTMLElement.prototype, 'offsetHeight', offset)
      Object.defineProperty(Element.prototype, 'clientHeight', client)
    })
  }

  const DRAFT = 'Also check the WhatsApp page for the same clipping.'

  /** The operator is typing the next message when jira's question arrives on the bus. */
  async function askWhileTyping(
    size: Layout,
    before?: () => void,
    settled?: (c: VueWrapper) => Promise<void>,
    question: McpElicitation = elicitation('f1', { expiresAt: '2026-12-05T06:26:00Z' }),
  ) {
    layOut(size)
    serveConversation(5, [USER] as Array<{ id: number }>)
    const c = await mountSuspended(Chat, { attachTo: document.body })
    await flushPromises()
    await (c.vm as unknown as { loadConversation: (id: number) => Promise<void> }).loadConversation(5)
    await flushPromises()
    const input = c.find('#chat-message-input')
    await input.setValue(DRAFT)
    ;(input.element as HTMLTextAreaElement).focus()
    if (before) {
      before()
      await settled?.(c)
    }
    // Raised at 06:21, before the prompt's request: the older question docks first (D26).
    emitBus('mcp.elicitation', question)
    await vi.waitFor(() => expect(dock(c).find('[data-testid="mcp-elicitation"]').exists()).toBe(true))
    await flushPromises()
    return { c, input: input.element as HTMLTextAreaElement }
  }

  const composer = (c: VueWrapper) => c.find('[data-testid="chat-composer"]').element as HTMLElement

  it('hides the message box on a phone held sideways and gives the form the height under the header', async () => {
    const { c } = await askWhileTyping(SIDEWAYS)
    await vi.waitFor(() => expect(dock(c).attributes('data-fit')).toBe('short'))
    expect(composer(c).style.display).toBe('none')
    const style = (dock(c).element as HTMLElement).style
    expect([style.minHeight, style.maxHeight]).toEqual(['285px', '285px'])
    expect((c.find('[data-testid="mcp-elicitation"]').element as HTMLElement).style.minHeight).toBe(`${SIDEWAYS.floor}px`)
  })

  it('moves focus from the hidden message box to the question\'s heading, never into a field Enter would submit', async () => {
    const { c } = await askWhileTyping(SIDEWAYS)
    await vi.waitFor(() => expect(document.activeElement).toBe(c.find('[data-testid="mcp-elicitation"] h2').element))
  })

  it('leaves the message box in view on a desktop, the dock held at the form\'s floor', async () => {
    const { c, input } = await askWhileTyping(DESKTOP)
    await vi.waitFor(() => expect(dock(c).attributes('data-fit')).toBe('normal'))
    expect(composer(c).style.display).toBe('')
    expect((dock(c).element as HTMLElement).style.minHeight).toBe(`${DESKTOP.floor}px`)
    expect(document.activeElement, 'focus stays where the operator is typing').toBe(input)
  })

  it('shows the message box again once the question is answered, with the draft as it was', async () => {
    const bodies: unknown[] = []
    registerEndpoint('/api/mcp-servers/elicitations/f1', {
      method: 'POST',
      handler: async (event) => {
        bodies.push(await readBody(event))
        return { status: 'ok', action: 'accept' }
      },
    })
    const { c, input } = await askWhileTyping(SIDEWAYS)
    await vi.waitFor(() => expect(composer(c).style.display).toBe('none'))
    await c.find('[data-testid="mcp-elicitation-field-project"] input').setValue('JF')
    await c.find('[data-testid="mcp-elicitation-submit"]').trigger('click')
    await vi.waitFor(() => expect(dock(c).exists()).toBe(false))
    expect(bodies).toEqual([{ action: 'accept', content: { project: 'JF' } }])
    await flushPromises()
    expect(composer(c).style.display).toBe('')
    expect(input.value).toBe(DRAFT)
    await vi.waitFor(() => expect(document.activeElement, 'focus goes back to the message box').toBe(input))
  })

  // A 30-line message: the heading block is its 36 px above the message and 600 px of message.
  const LONG_MESSAGE = { ...DESKTOP, parts: { ...DESKTOP.parts, 'mcp-elicitation-head': 636, 'mcp-elicitation-message': 600 } }

  it('leaves the message box in view on a desktop for a long message, counting two lines of it', async () => {
    const { c, input } = await askWhileTyping(LONG_MESSAGE)
    await vi.waitFor(() => expect(dock(c).attributes('data-fit')).toBe('normal'))
    expect(composer(c).style.display).toBe('')
    const style = (dock(c).element as HTMLElement).style
    expect([style.minHeight, style.maxHeight]).toEqual(['206px', 'min(50dvh, 593px)'])
    expect((c.find('[data-testid="mcp-elicitation"]').element as HTMLElement).style.minHeight, 'the dock scrolls the rest')
      .toBe('766px')
    expect(document.activeElement).toBe(input)
  })

  it('leaves the message box in view on a desktop for a first field taller than its region', async () => {
    const { c } = await askWhileTyping({ ...DESKTOP, parts: { ...DESKTOP.parts, 'mcp-elicitation-field-project': 618 } })
    await vi.waitFor(() => expect(dock(c).attributes('data-fit')).toBe('normal'))
    expect(composer(c).style.display).toBe('')
    expect((dock(c).element as HTMLElement).style.minHeight).toBe(`${56 + 320 + 47 + 8 + 2 + 8}px`)
  })

  it('pads the dock\'s foot by the form\'s sticky footer, so Tab scrolls a field\'s ring clear of it', async () => {
    const { c } = await askWhileTyping(SIDEWAYS)
    await vi.waitFor(() => expect((dock(c).element as HTMLElement).style.scrollPaddingBottom).toBe(`${85 + 8}px`))
  })

  it('moves focus to the heading, not a field, when an older question takes the place of a prompt short mode focused', async () => {
    // The prompt's floor, its heading block and 70 px of the rest, is past the room the message box leaves.
    const { c } = await askWhileTyping({ ...SIDEWAYS, parts: { ...SIDEWAYS.parts, 'self-edit-approval-head': 150 } }, () => {
      emitBus('codingrun.jclawedit', editRequest({ recordId: 2, raisedAt: '2026-12-05T06:22:00Z' }))
    }, async (c) => {
      await vi.waitFor(() => expect(document.activeElement).toBe(c.find('[data-testid="self-edit-approval-details"]').element))
    })
    await vi.waitFor(() => expect(dock(c).attributes('data-fit')).toBe('short'))
    await flushPromises()
    expect(document.activeElement, 'never a field the operator\'s next keys would fill')
      .toBe(c.find('[data-testid="mcp-elicitation"] h2').element)
  })

  it('moves focus to the heading of an older question that displaces a prompt the operator was working in', async () => {
    const { c } = await askWhileTyping({ ...SIDEWAYS, parts: { ...SIDEWAYS.parts, 'self-edit-approval-head': 150 } }, () => {
      emitBus('codingrun.jclawedit', editRequest({ recordId: 2, raisedAt: '2026-12-05T06:22:00Z' }))
    }, async (c) => {
      await vi.waitFor(() => expect(document.activeElement).toBe(c.find('[data-testid="self-edit-approval-details"]').element))
      ;(c.find('[data-testid="self-edit-approval-decline"]').element as HTMLButtonElement).focus()
    })
    await vi.waitFor(() => expect(dock(c).attributes('data-fit')).toBe('short'))
    await flushPromises()
    expect(document.activeElement).toBe(c.find('[data-testid="mcp-elicitation"] h2').element)
  })

  it('gives focus back to the message box when an older question that fits beside it displaces a prompt short mode focused', async () => {
    // A prompt past the room the message box leaves at 1440 × 900; jira's question fits beside it.
    const { c, input } = await askWhileTyping({ ...DESKTOP, parts: { ...DESKTOP.parts, 'self-edit-approval-head': 600 } }, () => {
      emitBus('codingrun.jclawedit', editRequest({ recordId: 2, raisedAt: '2026-12-05T06:22:00Z' }))
    }, async (c) => {
      await vi.waitFor(() => expect(document.activeElement).toBe(c.find('[data-testid="self-edit-approval-details"]').element))
      expect(composer(c).style.display).toBe('none')
    })
    await vi.waitFor(() => expect((dock(c).element as HTMLElement).style.minHeight).toBe(`${DESKTOP.floor}px`))
    await flushPromises()
    expect(dock(c).attributes('data-fit')).toBe('normal')
    expect(composer(c).style.display).toBe('')
    expect(document.activeElement, 'where the operator was typing before the prompt docked').toBe(input)
    expect(input.value).toBe(DRAFT)
  })

  it('moves focus to the heading, not back to the message box, when the operator moved within the prompt that an older question that fits beside it displaces', async () => {
    const { c, input } = await askWhileTyping({ ...DESKTOP, parts: { ...DESKTOP.parts, 'self-edit-approval-head': 600 } }, () => {
      emitBus('codingrun.jclawedit', editRequest({ recordId: 2, raisedAt: '2026-12-05T06:22:00Z' }))
    }, async (c) => {
      await vi.waitFor(() => expect(document.activeElement).toBe(c.find('[data-testid="self-edit-approval-details"]').element))
      ;(c.find('[data-testid="self-edit-approval-decline"]').element as HTMLButtonElement).focus()
    })
    await vi.waitFor(() => expect((dock(c).element as HTMLElement).style.minHeight).toBe(`${DESKTOP.floor}px`))
    await flushPromises()
    expect(dock(c).attributes('data-fit')).toBe('normal')
    expect(composer(c).style.display).toBe('')
    expect(document.activeElement, 'the operator took focus from where short mode put it').toBe(c.find('[data-testid="mcp-elicitation"] h2').element)
    expect(input.value).toBe(DRAFT)
  })

  it('drops the form\'s scroll padding from the dock once an approval request that waited behind it docks', async () => {
    const { c } = await askWhileTyping(SIDEWAYS, () => {
      emitBus('codingrun.jclawedit', editRequest({ recordId: 2, raisedAt: '2026-12-05T06:22:00Z' }))
    })
    await vi.waitFor(() => expect((dock(c).element as HTMLElement).style.scrollPaddingBottom).toBe(`${85 + 8}px`))
    emitBus('mcp.elicitation.closed', { id: 'f1', conversationId: 5, action: 'cancel' })
    await vi.waitFor(() => expect(dock(c).find('[data-testid="self-edit-approval"]').exists()).toBe(true))
    await flushPromises()
    expect((dock(c).element as HTMLElement).style.scrollPaddingBottom).toBe('')
  })

  const PROJECTS = {
    type: 'object',
    properties: { project: { type: 'string', title: 'Project', oneOf: [{ const: 'JF', title: 'JClaw (JF)' }, { const: 'OPS', title: 'Operations (OPS)' }] } },
    required: ['project'],
  }

  it('moves focus from a question that closes to the next one\'s first field while the message box shows (D27)', async () => {
    const { c } = await askWhileTyping(DESKTOP)
    emitBus('mcp.elicitation', elicitation('f2', { expiresAt: '2026-12-05T06:28:00Z', requestedSchema: PROJECTS }))
    await flushPromises()
    const first = c.find('[data-testid="mcp-elicitation-field-project"] input')
    expect(first.exists(), 'the older question holds the dock').toBe(true)
    ;(first.element as HTMLInputElement).focus()
    emitBus('mcp.elicitation.closed', { id: 'f1', conversationId: 5, action: 'cancel' })
    await vi.waitFor(() => expect(c.find('[data-testid="mcp-elicitation-field-project"] select').exists()).toBe(true))
    await flushPromises()
    expect(composer(c).style.display).toBe('')
    expect(document.activeElement).toBe(c.find('[data-testid="mcp-elicitation-field-project"] select').element)
  })

  it('takes a refused Submit to its field under the sticky footer and scrolls the problem clear of it', async () => {
    const scrolled: Array<[Element, unknown]> = []
    vi.spyOn(Element.prototype, 'scrollIntoView').mockImplementation(function (this: Element, options?: unknown) {
      scrolled.push([this, options])
    })
    const message = Array.from({ length: 30 }, (_, i) => `Line ${i + 1} of the server's notes.`).join('\n')
    const { c } = await askWhileTyping(
      { ...SIDEWAYS, parts: { ...SIDEWAYS.parts, 'mcp-elicitation-head': 636, 'mcp-elicitation-message': 600 } },
      undefined, undefined,
      elicitation('f1', { expiresAt: '2026-12-05T06:26:00Z', message, requestedSchema: PROJECTS }),
    )
    await vi.waitFor(() => expect(dock(c).attributes('data-fit')).toBe('short'))
    scrolled.length = 0
    await c.find('[data-testid="mcp-elicitation-submit"]').trigger('click')
    await flushPromises()
    const field = c.find('[data-testid="mcp-elicitation-field-project"]')
    const problem = field.find('[data-testid="mcp-elicitation-problem"]')
    expect(problem.text()).toBe('Required.')
    expect(document.activeElement).toBe(field.find('select').element)
    expect(scrolled.filter(([el]) => dock(c).element.contains(el))).toEqual([[problem.element, { block: 'nearest' }]])
  })
})
