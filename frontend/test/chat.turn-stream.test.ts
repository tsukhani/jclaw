import { describe, it, expect, vi, beforeEach, afterEach, afterAll, onTestFinished } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import Chat from '~/pages/chat.vue'
import ChatMessage from '~/components/chat/ChatMessage.vue'
import type { ConversationQueueStatus, QueuedMessageView } from '~/composables/useChatQueue'
import type { Message } from '~/types/api'
import { serveConversation } from './conversation-endpoint'
import { fakeConversationStreams, FakeEventSource, openStreamsOn, serveTurnStart, streamOn } from './conversation-stream'
import { until } from './until'

/**
 * JF-202: the chat page renders every turn of the open conversation from its stream, the tab's own included — one
 * test per row of the spec's I/O matrix, driving the page as the operator does.
 */

// A page's last reads can land after the file's environment closes, which vitest reports as a teardown error.
afterAll(() => {
  for (const level of ['error', 'warn', 'log'] as const) vi.spyOn(console, level).mockImplementation(() => {})
})

interface Row { id: number, role: string, content: string | null, createdAt: string, messageKind?: string, toolCalls?: unknown[], toolResults?: string, roundText?: string, reasoning?: string }

function row(id: number, role: string, content: string | null, over: Partial<Row> = {}): Row {
  return { id, role, content, createdAt: `2026-11-07T10:00:${String(id).padStart(2, '0')}Z`, ...over }
}

/** What GET /api/conversations/{id}/queue answers, per conversation, as the test sets it. */
let queues: Record<number, ConversationQueueStatus>
let stops: number[]
/** The body of each stop, in order; undefined for one sent with none. */
let stopBodies: unknown[]

function serveQueue(convoId: number, status: Partial<ConversationQueueStatus> = {}) {
  queues[convoId] = { busy: false, queueSize: 0, stoppable: false, pending: [], ...status }
  registerEndpoint(`/api/conversations/${convoId}/queue`, () => structuredClone(queues[convoId]!))
}

function setQueue(convoId: number, status: Partial<ConversationQueueStatus>) {
  queues[convoId] = { ...queues[convoId]!, ...status }
}

/**
 * As the server stops a turn with nothing queued behind it, or a voice turn, whose queue it drops: empty the queue,
 * release the conversation, and end the turn on its stream, then answer.
 */
function serveStop(convoId: number, stopped = true, commit?: () => void) {
  registerEndpoint(`/api/conversations/${convoId}/stop`, {
    method: 'POST',
    handler: async (event) => {
      const { readBody } = await import('h3')
      stopBodies.push(await readBody(event))
      stops.push(convoId)
      if (stopped) {
        // What the stop saves, its marker, commits before its stopped frame.
        commit?.()
        setQueue(convoId, { busy: false, stoppable: false, pending: [], queueSize: 0 })
        for (const stream of openStreamsOn(convoId)) stream.send({ type: 'stopped' })
      }
      return { stopped }
    },
  })
}

function conversationEntry(id: number, channelType = 'web') {
  return { id, agentId: 1, agentName: 'main', channelType, peerId: 'admin', messageCount: 1, preview: 'demo',
    createdAt: '2026-11-07T10:00:00Z', updatedAt: '2026-11-07T10:00:00Z' }
}

beforeEach(() => {
  fakeConversationStreams()
  queues = {}
  stops = []
  stopBodies = []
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
  registerEndpoint('/api/conversations', () => [conversationEntry(5)])
  registerEndpoint('/api/subagent-runs', () => [])
  registerEndpoint('/api/mcp-servers/elicitations', () => [])
})

afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

type ChatVm = {
  loadConversation: (id: number) => Promise<void>
  messages: Message[]
}

const vmOf = (component: VueWrapper) => component.vm as unknown as ChatVm

/** The chat page with conversation `convoId` open and its stream connected. */
async function openConversation(convoId: number, attachTo?: HTMLElement): Promise<{ component: VueWrapper, stream: FakeEventSource }> {
  const before = new Set(openStreamsOn(convoId))
  const component = await mountSuspended(Chat, attachTo ? { attachTo } : {})
  await flushPromises()
  await vmOf(component).loadConversation(convoId)
  // The page opens its stream only once a load lands its rows, which a run under load had not done by here (fewer
  // streams open than tabs): this page's own, never the newest, which may be another tab's.
  const stream = await vi.waitFor(() => {
    const opened = openStreamsOn(convoId).find(s => !before.has(s))
    if (!opened) throw new Error(`the page opened no stream on conversation ${convoId}`)
    return opened
  })
  stream.open()
  await flushPromises()
  return { component, stream }
}

async function type(component: VueWrapper, text: string) {
  await component.find<HTMLTextAreaElement>('textarea').setValue(text)
  await component.find('form').trigger('submit.prevent')
  await flushPromises()
}

const textarea = (component: VueWrapper) => component.find<HTMLTextAreaElement>('textarea').element
const sendButton = (component: VueWrapper) => component.find('button[type="submit"]')
const stopButton = (component: VueWrapper) => component.find('[data-testid="chat-stop"]')
const progressLine = (component: VueWrapper) => component.find('[data-testid="stream-progress"]')
/** Each Queued row as its attachment names, its text and its label. */
const queuedRows = (component: VueWrapper) => component.findAll('[data-testid="queued-message"]').map(r =>
  [...r.findAll('span[title]').map(a => a.text()), r.find('.rounded-2xl').text(), r.find('[data-testid="queued-label"]').text()].join(' | '))
const shown = (component: VueWrapper) => vmOf(component).messages
  .filter(m => m.role !== 'tool' && (m.content || m.toolCalls?.length))
  .map(m => `${m.role}: ${m.content ?? ''}`)

const announcer = (component: VueWrapper) => component.find('[data-testid="chat-progress-announcer"]')

/** Each transcript row as it renders: its text, and whether it offers Delete. */
const rendered = (component: VueWrapper) => component.findAllComponents(ChatMessage)
  .map(c => `${c.text()}${c.find('button[title="Delete message"]').exists() ? ' [Delete]' : ''}`)

/** How often `text` shows on the page. */
const times = (component: VueWrapper, text: string) => component.text().split(text).length - 1

describe('Chat page — every turn renders from the conversation stream (JF-202)', () => {
  it('own turn: renders the reply live and keeps one reply row once the turn has saved it', async () => {
    const rows = [row(1, 'user', 'earlier')]
    serveConversation(5, rows)
    serveQueue(5)
    const bodies = serveTurnStart(() => {
      rows.push(row(2, 'user', 'hello there'))
      setQueue(5, { busy: true, stoppable: true })
      return { status: 'started', conversationId: 5 }
    })
    const { component, stream } = await openConversation(5)

    await type(component, 'hello there')
    expect(bodies).toEqual([{ agentId: 1, conversationId: 5, message: 'hello there', attachments: [] }])
    stream.send({ type: 'init', conversationId: 5, startedAt: new Date().toISOString() })
    stream.send({ type: 'token', content: 'Hi ' })
    await vi.waitFor(() => expect(component.text()).toContain('Hi'))
    expect(progressLine(component).exists()).toBe(true)
    await vi.waitFor(() => expect(stopButton(component).exists()).toBe(true))

    rows.push(row(3, 'assistant', 'Hi back'))
    setQueue(5, { busy: false, stoppable: false })
    stream.send({ type: 'token', content: 'back' })
    stream.send({ type: 'complete', content: 'Hi back' })
    await vi.waitFor(() => expect(vmOf(component).messages.map(m => m.id)).toEqual([1, 2, 3]))

    expect(shown(component)).toEqual(['user: earlier', 'user: hello there', 'assistant: Hi back'])
    expect(times(component, 'Hi back')).toBe(1)
    expect(progressLine(component).exists()).toBe(false)
    expect(stopButton(component).exists()).toBe(false)
  })

  it('trimmed turn: a card by the composer says how many earlier messages the agent did not read, and the next turn clears it', async () => {
    serveConversation(5, [row(1, 'user', 'earlier')])
    serveQueue(5, { busy: true, stoppable: true })
    const { component, stream } = await openConversation(5)
    expect(component.find('[data-testid="chat-trim-notice"]').exists()).toBe(false)

    stream.send({ type: 'status', content: '{"contextTrim":{"dropped":4}}' })
    stream.send({ type: 'init', conversationId: 5, startedAt: new Date().toISOString() })
    await flushPromises()

    expect(component.get('[data-testid="trim-notice-detail"]').text()).toBe('4 earlier messages were left out of what '
      + 'the agent read for this reply, to fit the model\'s context window. They are still saved in this conversation.')
    expect(component.text()).not.toContain('contextTrim')

    stream.send({ type: 'complete', content: 'Done.' })
    stream.send({ type: 'init', conversationId: 5, startedAt: new Date().toISOString() })
    await flushPromises()
    expect(component.find('[data-testid="chat-trim-notice"]').exists()).toBe(false)
  })

  it('new chat: the answer\'s id selects the conversation and opens its stream, from which the turn renders', async () => {
    const rows: Row[] = []
    serveConversation(42, rows)
    serveQueue(42, { busy: true, stoppable: true })
    serveTurnStart(() => {
      rows.push(row(1, 'user', 'first question'))
      return { status: 'started', conversationId: 42 }
    })
    const component = await mountSuspended(Chat)
    await flushPromises()

    await type(component, 'first question')
    await vi.waitFor(() => expect(useRouter().currentRoute.value.query.conversation).toBe('42'))
    const stream = streamOn(42)
    expect(stream.url).toBe('/api/conversations/42/stream?caughtUp=true')
    stream.open()
    stream.send({ type: 'init', conversationId: 42 })
    stream.send({ type: 'token', content: 'An answer' })
    await vi.waitFor(() => expect(component.text()).toContain('An answer'))
    expect(times(component, 'first question')).toBe(1)
  })

  it('new chat: a turn already over when the stream opens loads its rows', async () => {
    const rows: Row[] = []
    serveConversation(42, rows)
    serveQueue(42)
    serveTurnStart(() => {
      rows.push(row(1, 'user', 'quick one'), row(2, 'assistant', 'Quick answer.'))
      return { status: 'started', conversationId: 42 }
    })
    const component = await mountSuspended(Chat)
    await flushPromises()

    await type(component, 'quick one')
    await vi.waitFor(() => expect(openStreamsOn(42)).toHaveLength(1))
    streamOn(42).open()

    await vi.waitFor(() => expect(shown(component)).toEqual(['user: quick one', 'assistant: Quick answer.']))
    expect(progressLine(component).exists()).toBe(false)
  })

  it('background turn: a drained message renders its progress line and tool calls live, with Stop, and its reply at the end', async () => {
    const rows = [row(1, 'user', 'earlier'), row(2, 'user', 'the drained message')]
    serveConversation(5, rows)
    serveQueue(5, { busy: true, stoppable: true })
    const { component, stream } = await openConversation(5)

    stream.send({ type: 'init', conversationId: 5, startedAt: new Date(Date.now() - 65_000).toISOString() })
    stream.send({ type: 'status', content: 'Using tool: web_fetch' })
    stream.send({ type: 'tool_call', id: 'tc1', name: 'web_fetch', arguments: '{"url":"https://example.com"}', resultText: 'page text' })
    await vi.waitFor(() => expect(component.find('button[title$="tool calls"]').exists()).toBe(true))
    expect(progressLine(component).exists()).toBe(true)
    // Timed from the turn's start, not from when this page saw it.
    expect(progressLine(component).find('[aria-hidden="true"]').text()).toMatch(/^1:0\d$/)
    await vi.waitFor(() => expect(stopButton(component).exists()).toBe(true))
    expect(sendButton(component).exists()).toBe(true)

    rows.push(row(3, 'assistant', 'Fetched the page.'))
    setQueue(5, { busy: false })
    stream.send({ type: 'complete', content: 'Fetched the page.' })
    await vi.waitFor(() => expect(vmOf(component).messages.map(m => m.id)).toEqual([1, 2, 3]))
    expect(times(component, 'Fetched the page.')).toBe(1)
  })

  it('late stream: a drained turn whose reply was saved before its frames came shows that reply once, in its bubble until the turn ends (JF-942)', async () => {
    const rows = [row(1, 'user', 'earlier'), row(2, 'assistant', 'Earlier reply.')]
    serveConversation(5, rows)
    serveQueue(5, { busy: true, stoppable: true })
    const { component, stream } = await openConversation(5)

    rows.push(row(3, 'user', 'the drained message'), row(4, 'assistant', 'Drained reply.'))
    stream.send({ type: 'init', conversationId: 5, startedAt: new Date().toISOString(), messageId: 3 })
    stream.send({ type: 'token', content: 'Drained reply.' })
    await vi.waitFor(() => expect(vmOf(component).messages.map(m => m.id)).toEqual([1, 2, 3, undefined]))
    await vi.waitFor(() => expect(times(component, 'Drained reply.')).toBe(1))

    setQueue(5, { busy: false, stoppable: false })
    stream.send({ type: 'complete', content: 'Drained reply.' })
    await vi.waitFor(() => expect(vmOf(component).messages.map(m => m.id)).toEqual([1, 2, 3, 4]))
    expect(shown(component)).toEqual(['user: earlier', 'assistant: Earlier reply.', 'user: the drained message',
      'assistant: Drained reply.'])
    expect(times(component, 'Drained reply.')).toBe(1)
  })

  it('late stream: a reply bubble whose turn and the next one both ended before its frames came keeps its own reply, and the next turn shows its reply once (JF-942)', async () => {
    const rows = [row(1, 'user', 'earlier')]
    serveConversation(5, rows)
    serveQueue(5)
    serveTurnStart(() => {
      rows.push(row(2, 'user', 'ONE'))
      setQueue(5, { busy: true, stoppable: true })
      return { status: 'started', conversationId: 5 }
    })
    const { component, stream } = await openConversation(5)
    const ids = () => vmOf(component).messages.map(m => m.id)

    await type(component, 'ONE')
    rows.push(row(3, 'assistant', 'One.'), row(4, 'user', 'TWO'), row(5, 'assistant', 'Two.'))
    stream.send({ type: 'init', conversationId: 5, startedAt: new Date().toISOString(), messageId: 2 })
    stream.send({ type: 'token', content: 'One.' })
    await vi.waitFor(() => expect(ids()).toEqual([1, 2, 4, 5, undefined]))
    stream.send({ type: 'complete', content: 'One.' })
    await vi.waitFor(() => expect(ids()).toEqual([1, 2, 3, 4, 5]))
    const transcript = ['user: earlier', 'user: ONE', 'assistant: One.', 'user: TWO', 'assistant: Two.']
    expect(shown(component)).toEqual(transcript)

    stream.send({ type: 'init', conversationId: 5, startedAt: new Date().toISOString(), messageId: 4 })
    stream.send({ type: 'token', content: 'Two.' })
    await vi.waitFor(() => expect(progressLine(component).exists()).toBe(true))
    // The reply TWO's late frames replay is already shown, so its bubble steps aside rather than show it again.
    await vi.waitFor(() => expect(ids()).toEqual([1, 2, 3, 4, 5]))
    expect(times(component, 'Two.')).toBe(1)
    setQueue(5, { busy: false, stoppable: false })
    stream.send({ type: 'complete', content: 'Two.' })
    await vi.waitFor(() => expect(ids()).toEqual([1, 2, 3, 4, 5]))
    expect(shown(component)).toEqual(transcript)
    expect(times(component, 'Two.')).toBe(1)
  })

  it('late stream: a turn a notice woke behind ONE, both saved before their frames came, shows each reply once, ONE\'s in ONE\'s bubble (JF-1472)', async () => {
    const rows = [row(1, 'user', 'earlier')]
    serveConversation(5, rows)
    serveQueue(5)
    serveTurnStart(() => {
      rows.push(row(2, 'user', 'ONE'))
      setQueue(5, { busy: true, stoppable: true })
      return { status: 'started', conversationId: 5 }
    })
    const { component, stream } = await openConversation(5)
    const ids = () => vmOf(component).messages.map(m => m.id)

    await type(component, 'ONE')
    // A task's notice saved while ONE ran, ONE's reply, then the reply of the turn the notice woke.
    rows.push(row(3, 'system', 'A task reported in.', { messageKind: 'task_run_result' }), row(4, 'assistant', 'One.'),
      row(5, 'assistant', 'The task finished.'))
    stream.send({ type: 'init', conversationId: 5, startedAt: new Date().toISOString(), messageId: 2 })
    stream.send({ type: 'token', content: 'One.' })
    await vi.waitFor(() => expect(ids()).toEqual([1, 2, 3, 5, undefined]))
    await vi.waitFor(() => expect(times(component, 'One.')).toBe(1))
    stream.send({ type: 'complete', content: 'One.' })
    await vi.waitFor(() => expect(ids()).toEqual([1, 2, 3, 4, 5]))
    expect(times(component, 'One.')).toBe(1)

    // The woken turn saved no request: its init names the row its rows come after, ONE's reply.
    stream.send({ type: 'init', conversationId: 5, startedAt: new Date().toISOString(), after: 4 })
    stream.send({ type: 'token', content: 'The task finished.' })
    await vi.waitFor(() => expect(progressLine(component).exists()).toBe(true))
    await vi.waitFor(() => expect(ids()).toEqual([1, 2, 3, 4, 5]))
    expect(times(component, 'The task finished.')).toBe(1)
    setQueue(5, { busy: false, stoppable: false })
    stream.send({ type: 'complete', content: 'The task finished.' })
    await vi.waitFor(() => expect(ids()).toEqual([1, 2, 3, 4, 5]))
    expect(times(component, 'One.')).toBe(1)
    expect(times(component, 'The task finished.')).toBe(1)
  })

  it('channel turn: a Telegram conversation opened in Chat renders live, without Stop', async () => {
    serveConversation(8, [row(1, 'user', 'from telegram')])
    serveQueue(8, { busy: true, stoppable: false })
    const { component, stream } = await openConversation(8)

    stream.send({ type: 'init', conversationId: 8 })
    stream.send({ type: 'token', content: 'Replying on Telegram' })
    await vi.waitFor(() => expect(component.text()).toContain('Replying on Telegram'))
    for (let i = 0; i < 5; i++) await flushPromises()
    expect(progressLine(component).exists()).toBe(true)
    expect(stopButton(component).exists()).toBe(false)
  })

  it('other tab: a turn another tab sends on this conversation renders here too', async () => {
    const rows = [row(1, 'user', 'earlier')]
    serveConversation(5, rows)
    serveQueue(5)
    const bodies = serveTurnStart(() => {
      rows.push(row(2, 'user', 'sent from tab B'))
      return { status: 'started', conversationId: 5 }
    })
    const tabA = await openConversation(5)
    const tabB = await openConversation(5)

    await type(tabB.component, 'sent from tab B')
    for (const { stream } of [tabA, tabB]) {
      stream.send({ type: 'init', conversationId: 5 })
      stream.send({ type: 'token', content: 'Both tabs see this' })
    }

    for (const tab of [tabA, tabB]) {
      await vi.waitFor(() => expect(tab.component.text()).toContain('Both tabs see this'))
      await vi.waitFor(() => expect(times(tab.component, 'sent from tab B')).toBe(1))
    }
    expect(bodies).toHaveLength(1)
  })

  it('reload mid-turn: a new page shows the reply so far, then live', async () => {
    serveConversation(5, [row(1, 'user', 'write a long story')])
    serveQueue(5, { busy: true, stoppable: true })
    const { component, stream } = await openConversation(5)
    expect(stream.url).toBe('/api/conversations/5/stream?caughtUp=true')

    // The server replays the turn to a subscriber that names no last id: its init, then its text merged.
    stream.send({ type: 'init', conversationId: 5 }, '100')
    stream.send({ type: 'token', content: 'Once upon a time, ' }, '150')
    await vi.waitFor(() => expect(component.text()).toContain('Once upon a time,'))
    stream.send({ type: 'token', content: 'there was a parser.' }, '151')
    await vi.waitFor(() => expect(component.text()).toContain('Once upon a time, there was a parser.'))
    await vi.waitFor(() => expect(stopButton(component).exists()).toBe(true))
  })

  it('reload mid-turn, resync: the rows reload and the turn rebuilds from the frames after it', async () => {
    const rows = [row(1, 'user', 'write a long story')]
    serveConversation(5, rows)
    serveQueue(5, { busy: true, stoppable: true })
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5 }, '100')
    stream.send({ type: 'token', content: 'Stale text' }, '101')
    await vi.waitFor(() => expect(component.text()).toContain('Stale text'))

    rows.push(row(2, 'system', 'A task reported in.', { messageKind: 'task_run_result' }))
    stream.send({ type: 'init', conversationId: 5 }, '100')
    stream.send({ type: 'resync' }, '120')
    stream.send({ type: 'token', content: 'The whole story so far' }, '130')

    await vi.waitFor(() => expect(vmOf(component).messages.map(m => m.id ?? 'bubble')).toEqual([1, 2, 'bubble']))
    await vi.waitFor(() => expect(component.text()).toContain('The whole story so far'))
    expect(component.text()).not.toContain('Stale text')
  })

  it('send mid-turn: the box stays enabled, Enter sends without stopping the turn, and the message waits as Queued until it drains', async () => {
    const rows = [row(1, 'user', 'long job')]
    serveConversation(5, rows)
    serveQueue(5, { busy: true, stoppable: true })
    serveStop(5)
    const bodies = serveTurnStart(() => {
      setQueue(5, { pending: [{ id: 61, text: 'and one more thing', attachmentNames: [], position: 1 }], queueSize: 1 })
      return { status: 'queued', conversationId: 5, position: 1 }
    })
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5 })
    stream.send({ type: 'token', content: 'Working on the long job' })
    await vi.waitFor(() => expect(progressLine(component).exists()).toBe(true))

    expect(textarea(component).disabled).toBe(false)
    expect(sendButton(component).exists()).toBe(true)
    await vi.waitFor(() => expect(stopButton(component).exists()).toBe(true))
    await component.find<HTMLTextAreaElement>('textarea').setValue('and one more thing')
    await component.find('textarea').trigger('keydown.enter')

    await vi.waitFor(() => expect(queuedRows(component)).toEqual(['and one more thing | Queued · next']))
    expect(announcer(component).text()).toBe('Queued, position 1')
    expect(bodies.map(b => b.message)).toEqual(['and one more thing'])
    expect(stops).toEqual([])
    expect(progressLine(component).exists()).toBe(true)
    expect(shown(component)).toEqual(['user: long job', 'assistant: Working on the long job'])

    // It drains: the first turn ends, and the message's own turn starts with its row saved.
    rows.push(row(2, 'assistant', 'Working on the long job'), row(3, 'user', 'and one more thing'))
    stream.send({ type: 'complete', content: 'Working on the long job' })
    setQueue(5, { pending: [], queueSize: 0, stoppable: false })
    stream.send({ type: 'init', conversationId: 5 })
    await vi.waitFor(() => expect(queuedRows(component)).toEqual([]))
    expect(times(component, 'and one more thing')).toBe(1)
    expect(vmOf(component).messages.filter(m => m.role === 'user').map(m => m.content)).toEqual(['long job', 'and one more thing'])
    // The drained message's turn replaces where the send went with what the turn is doing.
    expect(announcer(component).text()).toBe('Generating…')
  })

  it('send mid-turn with Always interrupt: the message stays where it was sent and runs next, and nothing says it waits', async () => {
    const stopped = 'Working on the long job\n\n(Stopped by the user before finishing this reply.)'
    const rows = [row(1, 'user', 'long job')]
    serveConversation(5, rows)
    serveQueue(5, { busy: true, stoppable: true, alwaysInterrupt: true })
    const bodies = serveTurnStart(() => {
      // As the server answers under Always interrupt: the stop has saved the running reply's marker and ended its turn,
      // and the send runs next, its row saved before its turn's init.
      rows.push(row(2, 'assistant', stopped, { messageKind: 'stop_marker' }), row(3, 'user', 'and one more thing'))
      for (const open of openStreamsOn(5)) open.send({ type: 'stopped' })
      return { status: 'interrupting', conversationId: 5 }
    })
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5 })
    stream.send({ type: 'token', content: 'Working on the long job' })
    await vi.waitFor(() => expect(progressLine(component).exists()).toBe(true))

    await type(component, 'and one more thing')

    expect(bodies.map(b => b.message)).toEqual(['and one more thing'])
    await vi.waitFor(() => expect(progressLine(component).exists()).toBe(false))
    expect(announcer(component).text()).toBe('')
    expect(queuedRows(component)).toEqual([])
    await vi.waitFor(() => expect(shown(component)).toEqual(['user: long job', `assistant: ${stopped}`,
      'user: and one more thing']))

    stream.send({ type: 'init', conversationId: 5 })
    stream.send({ type: 'token', content: 'Here it is' })
    await vi.waitFor(() => expect(announcer(component).text()).toBe('Generating…'))
    expect(times(component, 'and one more thing')).toBe(1)
    expect(vmOf(component).messages.map(m => m.id ?? m.role)).toEqual([1, 2, 3, 'assistant'])
  })

  it('a send refused because 20 wait is said above the message box, which keeps its text, and is shown nowhere else', async () => {
    const twenty = Array.from({ length: 20 }, (_, k) => ({ id: 100 + k, text: `Waiting ${k + 1}`, attachmentNames: [],
      position: k + 1 }))
    serveConversation(5, [row(1, 'user', 'long job')])
    serveQueue(5, { busy: true, stoppable: true, pending: twenty, queueSize: 20, limit: 20, channel: 'web' })
    const bodies: unknown[] = []
    let full = true
    registerEndpoint('/api/chat/turn', {
      method: 'POST',
      handler: async (event) => {
        const { readBody, setResponseStatus } = await import('h3')
        bodies.push(await readBody(event))
        if (!full) return { status: 'queued', conversationId: 5, position: 20 }
        setResponseStatus(event, 409)
        return { code: 'queue_full', message: 'Not queued: 20 messages are waiting. Cancel or run one first.' }
      },
    })
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5 })
    stream.send({ type: 'token', content: 'Working on the long job' })
    await vi.waitFor(() => expect(queuedRows(component)).toHaveLength(20))
    expect(component.find('[data-testid="chat-queue-full-notice"]').exists()).toBe(false)

    await type(component, 'one too many')

    await vi.waitFor(() => expect(component.find('[data-testid="chat-queue-full-notice"]').exists()).toBe(true))
    expect(component.find('[data-testid="queue-full-title"]').text()).toBe('Not queued: 20 messages are waiting')
    expect(component.find('[data-testid="queue-full-detail"]').text()).toBe('Cancel or run one first. Your message is still in the box.')
    expect(textarea(component).value).toBe('one too many')
    await vi.waitFor(() => expect(announcer(component).text()).toBe('Not queued: 20 messages are waiting.'))
    expect(bodies).toHaveLength(1)
    expect(shown(component)).toEqual(['user: long job', 'assistant: Working on the long job'])
    expect(queuedRows(component)).toHaveLength(20)
    expect(queuedRows(component).some(r => r.includes('one too many'))).toBe(false)

    // Another tab canceled one, which this page has not read yet: the next send queues, and the notice goes with it.
    full = false
    await component.find('form').trigger('submit.prevent')
    await flushPromises()
    expect(bodies).toHaveLength(2)
    await vi.waitFor(() => expect(component.find('[data-testid="chat-queue-full-notice"]').exists()).toBe(false))
    expect(textarea(component).value).toBe('')
  })

  it('a send the line had room for queues with no notice above the message box', async () => {
    const nineteen = Array.from({ length: 19 }, (_, k) => ({ id: 100 + k, text: `Waiting ${k + 1}`, attachmentNames: [],
      position: k + 1 }))
    serveConversation(5, [row(1, 'user', 'long job')])
    serveQueue(5, { busy: true, stoppable: true, pending: nineteen, queueSize: 19, limit: 20, channel: 'web' })
    serveTurnStart(() => {
      setQueue(5, { pending: [...nineteen, { id: 119, text: 'the twentieth', attachmentNames: [], position: 20 }], queueSize: 20 })
      return { status: 'queued', conversationId: 5, position: 20 }
    })
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5 })
    await vi.waitFor(() => expect(queuedRows(component)).toHaveLength(19))

    await type(component, 'the twentieth')

    await vi.waitFor(() => expect(queuedRows(component)).toHaveLength(20))
    expect(queuedRows(component)[19]).toBe('the twentieth | Queued · 20th')
    expect(textarea(component).value).toBe('')
    expect(component.find('[data-testid="chat-queue-full-notice"]').exists()).toBe(false)
  })

  it('a send queued behind a paused request is announced, and numbered, by its place among those that will run', async () => {
    const held = { id: 61, text: 'held back', attachmentNames: [], position: 1, paused: true }
    serveConversation(5, [row(1, 'user', 'long job')])
    serveQueue(5, { busy: true, stoppable: true, queueSize: 1, pending: [held] })
    // Answered before any read lists it: the row shown is the send's own.
    serveTurnStart(() => ({ status: 'queued', conversationId: 5, position: 2 }))
    const { component } = await openConversation(5)
    await vi.waitFor(() => expect(queuedRows(component)).toEqual(['held back | Paused']))

    await type(component, 'and one more thing')

    await vi.waitFor(() => expect(queuedRows(component)).toEqual(['held back | Paused', 'and one more thing | Queued · next']))
    expect(announcer(component).text()).toBe('Queued, position 1')
  })

  it('a send a read listed before its answer came is announced by that row\'s place among those that will run', async () => {
    const held = { id: 61, text: 'held back', attachmentNames: [], position: 1, paused: true }
    serveConversation(5, [row(1, 'user', 'long job')])
    serveQueue(5, { busy: true, stoppable: true, queueSize: 1, pending: [held] })
    serveTurnStart(() => {
      setQueue(5, { queueSize: 2, pending: [held, { id: 62, text: 'and one more thing', attachmentNames: [], position: 2 }] })
      return { status: 'queued', conversationId: 5, position: 2 }
    })
    const { component } = await openConversation(5)
    await vi.waitFor(() => expect(queuedRows(component)).toEqual(['held back | Paused']))

    await type(component, 'and one more thing')

    await vi.waitFor(() => expect(queuedRows(component)).toEqual(['held back | Paused', 'and one more thing | Queued · next']))
    expect(announcer(component).text()).toBe('Queued, position 1')
  })

  it('clears the announcement of a queued send when the operator switches conversations', async () => {
    serveConversation(5, [row(1, 'user', 'long job')])
    serveConversation(6, [row(1, 'user', 'the other one')])
    // Busy with a turn this page has not seen open, so no bubble's end clears the announcement.
    serveQueue(5, { busy: true, stoppable: true })
    serveQueue(6)
    serveTurnStart(() => ({ status: 'queued', conversationId: 5, position: 1 }))
    const { component } = await openConversation(5)
    await type(component, 'second')
    await vi.waitFor(() => expect(announcer(component).text()).toBe('Queued, position 1'))

    await vmOf(component).loadConversation(6)
    await flushPromises()

    expect(announcer(component).text()).toBe('')
  })

  it('shows none of a conversation\'s Queued rows after switching to one that queues nothing', async () => {
    serveConversation(5, [row(1, 'user', 'long job')])
    serveConversation(6, [row(1, 'user', 'the other one')])
    serveQueue(5, { busy: true, stoppable: true, queueSize: 2, pending: [
      { id: 61, text: 'second', attachmentNames: [], position: 1 },
      { id: 62, text: 'third', attachmentNames: [], position: 2 },
    ] })
    // 6's queue reads land once its stream is up, where a shorter list is otherwise held for an init.
    let answerReads!: () => void
    const readsHeld = new Promise<void>((resolve) => {
      answerReads = resolve
    })
    registerEndpoint('/api/conversations/6/queue', async () => {
      await readsHeld
      return { busy: true, queueSize: 0, stoppable: false, pending: [] }
    })
    const { component } = await openConversation(5)
    await vi.waitFor(() => expect(queuedRows(component)).toHaveLength(2))

    await vmOf(component).loadConversation(6)
    await flushPromises()
    streamOn(6).open()
    answerReads()
    for (let i = 0; i < 5; i++) await flushPromises()

    expect(queuedRows(component)).toEqual([])
  })

  /** Holds the first send's answer (conversation 42) and answers every later send as started in conversation 43. */
  function holdFirstNewChatSend() {
    serveConversation(42, [])
    serveConversation(43, [])
    serveQueue(42)
    serveQueue(43)
    let answer!: () => void
    const answered = new Promise<void>((resolve) => {
      answer = resolve
    })
    const bodies = serveTurnStart(async (body) => {
      if (body.message !== 'first question') return { status: 'started', conversationId: 43 }
      await answered
      return { status: 'started', conversationId: 42 }
    })
    return { bodies, answer }
  }

  const sentTo = (bodies: Array<Record<string, unknown>>) => bodies.map(b => [b.message, b.agentId, b.conversationId])

  it('places nothing from a New Chat send whose answer lands after New Chat was clicked again, and sends the next one anew', async () => {
    const { bodies, answer } = holdFirstNewChatSend()
    const component = await mountSuspended(Chat)
    await flushPromises()
    await type(component, 'first question')

    await component.find('button[title="New conversation"]').trigger('click')
    await type(component, 'second question')
    await vi.waitFor(() => expect(sentTo(bodies)).toEqual([['first question', 1, null], ['second question', 1, null]]))
    answer()
    for (let i = 0; i < 5; i++) await flushPromises()

    await vi.waitFor(() => expect(useRouter().currentRoute.value.query.conversation).toBe('43'))
    expect(openStreamsOn(42)).toEqual([])
    expect(shown(component)).toEqual(['user: second question'])
  })

  it('places nothing from a New Chat send whose answer lands after the operator picked another agent, and sends the next one as that agent', async () => {
    registerEndpoint('/api/agents', () => [
      { id: 1, name: 'main', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5',
        enabled: true, isMain: true, thinkingMode: null, providerConfigured: true },
      { id: 2, name: 'helper', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5',
        enabled: true, isMain: false, thinkingMode: null, providerConfigured: true },
    ])
    const { bodies, answer } = holdFirstNewChatSend()
    const component = await mountSuspended(Chat)
    await flushPromises()
    await type(component, 'first question')

    await component.find('select').setValue('2')
    await flushPromises()
    await type(component, 'second question')
    await vi.waitFor(() => expect(sentTo(bodies)).toEqual([['first question', 1, null], ['second question', 2, null]]))
    answer()
    for (let i = 0; i < 5; i++) await flushPromises()

    await vi.waitFor(() => expect(useRouter().currentRoute.value.query.conversation).toBe('43'))
    expect(openStreamsOn(42)).toEqual([])
    expect(shown(component)).toEqual(['user: second question'])
  })

  it('sends a second New Chat message as the agent it was typed under, though the operator picked another before the first answer', async () => {
    registerEndpoint('/api/agents', () => [
      { id: 1, name: 'main', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5',
        enabled: true, isMain: true, thinkingMode: null, providerConfigured: true },
      { id: 2, name: 'helper', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5',
        enabled: true, isMain: false, thinkingMode: null, providerConfigured: true },
    ])
    const { bodies, answer } = holdFirstNewChatSend()
    const component = await mountSuspended(Chat)
    await flushPromises()
    await type(component, 'first question')
    await type(component, 'second question')

    await component.find('select').setValue('2')
    await flushPromises()
    answer()

    await vi.waitFor(() => expect(sentTo(bodies)).toEqual([['first question', 1, null], ['second question', 1, 42]]))
    for (let i = 0; i < 5; i++) await flushPromises()
    expect(shown(component)).toEqual([])
  })

  it('shows why a second New Chat message was refused, after the first one\'s /new opened its conversation', async () => {
    serveQueue(5)
    serveConversation(5, [row(1, 'assistant', 'What would you like to discuss?')])
    let answerFirst!: () => void
    const firstHeld = new Promise<void>((resolve) => {
      answerFirst = resolve
    })
    const bodies: Array<Record<string, unknown>> = []
    registerEndpoint('/api/chat/turn', {
      method: 'POST',
      handler: async (event) => {
        const { readBody, setResponseStatus } = await import('h3')
        const body = await readBody<Record<string, unknown>>(event)
        bodies.push(body)
        if (body.message === '/new') {
          await firstHeld
          return { status: 'command', conversationId: 5, content: 'What would you like to discuss?', saved: true }
        }
        setResponseStatus(event, 500)
        return { code: 'internal_error', message: 'The turn could not start.' }
      },
    })
    const component = await mountSuspended(Chat)
    await flushPromises()
    await type(component, '/new')
    await type(component, 'second question')

    answerFirst()

    await vi.waitFor(() => expect(component.text()).toContain('Error: The turn could not start.'))
    expect(sentTo(bodies)).toEqual([['/new', 1, null], ['second question', 1, 5]])
    expect(shown(component)).toEqual(['assistant: What would you like to discuss?', 'user: second question',
      'assistant: Error: The turn could not start.'])
  })

  /**
   * Fails every read of conversation `convoId`'s rows while `failing()` holds, retry included; once it does not, a
   * merge's read, after a cursor, finds the /new greeting saved there.
   */
  function failLoadsOf(convoId: number, failing: () => boolean = () => false) {
    registerEndpoint(`/api/conversations/${convoId}/messages`, async (event) => {
      const { getQuery, setResponseStatus } = await import('h3')
      if (getQuery(event).after != null && !failing()) return [row(1, 'assistant', 'What would you like to discuss?')]
      setResponseStatus(event, 500)
      return { code: 'internal_error', message: 'The conversation could not load.' }
    })
  }

  it('shows a New Chat /new\'s saved reply once, from its stream and rows, then why its conversation failed to load', async () => {
    failLoadsOf(5)
    serveQueue(5)
    serveTurnStart(() => ({ status: 'command', conversationId: 5, content: 'What would you like to discuss?', saved: true }))
    const component = await mountSuspended(Chat)
    await flushPromises()

    await type(component, '/new')

    await vi.waitFor(() => expect(shown(component)).toEqual(['user: /new', 'assistant: What would you like to discuss?',
      'assistant: Error: The conversation could not load.']))
    // The row's id comes from the merge read after the failed load, which lands after the text above.
    await vi.waitFor(() => expect(vmOf(component).messages[1]!.id).toBe(1))
    expect(times(component, 'What would you like to discuss?')).toBe(1)
    expect(openStreamsOn(5)).toHaveLength(1)
  })

  it('drops the rows of the conversation a /new was typed in when the conversation it made fails to load', async () => {
    serveConversation(5, [row(1, 'user', 'earlier'), row(2, 'assistant', 'An earlier reply.')])
    serveQueue(5)
    failLoadsOf(77)
    serveQueue(77)
    serveTurnStart(() => ({ status: 'command', conversationId: 77, content: 'What would you like to discuss?', saved: true }))
    const { component } = await openConversation(5)

    await type(component, '/new')

    await vi.waitFor(() => expect(useRouter().currentRoute.value.query.conversation).toBe('77'))
    const ownRows = ['user: /new', 'assistant: What would you like to discuss?', 'assistant: Error: The conversation could not load.']
    await vi.waitFor(() => expect(shown(component)).toEqual(ownRows))
    // The row's id comes from the merge read after the failed load, which lands after the text above.
    await vi.waitFor(() => expect(vmOf(component).messages[1]!.id).toBe(1))
    expect(shown(component)).toEqual(ownRows)
    expect(openStreamsOn(5)).toEqual([])
  })

  it('shows a /new\'s saved reply though its conversation\'s rows cannot be read, and pairs it with them once they can', async () => {
    let failing = true
    failLoadsOf(5, () => failing)
    serveQueue(5)
    serveTurnStart(() => ({ status: 'command', conversationId: 5, content: 'What would you like to discuss?', saved: true }))
    const component = await mountSuspended(Chat)
    await flushPromises()

    await type(component, '/new')

    await vi.waitFor(() => expect(shown(component)).toEqual(['user: /new', 'assistant: What would you like to discuss?',
      'assistant: Error: The conversation could not load.']))
    expect(vmOf(component).messages[1]!.id).toBeUndefined()
    failing = false
    streamOn(5).open()
    await vi.waitFor(() => expect(vmOf(component).messages[1]!.id).toBe(1))
    expect(shown(component)).toEqual(['user: /new', 'assistant: What would you like to discuss?',
      'assistant: Error: The conversation could not load.'])
    expect(times(component, 'What would you like to discuss?')).toBe(1)
  })

  const PICKABLE = '[{"id":"kimi-k2.5","name":"Kimi K2.5","supportsThinking":false},'
    + '{"id":"glm-5","name":"GLM 5","supportsThinking":false}]'

  /** The config's one provider offering `models`; the agent's own is kimi-k2.5. */
  function serveModels(models = PICKABLE) {
    registerEndpoint('/api/config', () => ({
      entries: [
        { key: 'provider.ollama-cloud.baseUrl', value: 'https://ollama.com/v1' },
        { key: 'provider.ollama-cloud.models', value: models },
      ],
    }))
  }

  type Pick = { of: 'model' | 'thinking', modelProvider: string | null, modelId: string | null, thinkingMode: string | null }
  const modelPick = (modelId: string | null): Pick =>
    ({ of: 'model', modelProvider: modelId && 'ollama-cloud', modelId, thinkingMode: null })
  const thinkingPick = (thinkingMode: string | null): Pick => ({ of: 'thinking', modelProvider: null, modelId: null, thinkingMode })

  /** Answers each command `picks` names with its pick, once `held` resolves, and any other message as started in 42. */
  function servePicks(picks: Record<string, Pick>, held: Promise<void> = Promise.resolve()) {
    serveConversation(42, [])
    serveQueue(42)
    return serveTurnStart(async (body) => {
      const pick = picks[body.message as string]
      if (!pick) return { status: 'started', conversationId: 42 }
      await held
      return { status: 'command', conversationId: null, content: 'Picked.', saved: false, pick }
    })
  }

  /** Each message sent, with the picks it carried. */
  const carried = (bodies: Array<Record<string, unknown>>) =>
    bodies.map(b => [b.message, b.modelProvider ?? null, b.modelId ?? null, b.thinkingMode ?? null])

  async function typeInNewConversation(...messages: string[]) {
    const component = await mountSuspended(Chat)
    await flushPromises()
    for (const message of messages) await type(component, message)
    return component
  }

  it('sends a message typed before a New conversation /model answer with the model it picked', async () => {
    serveModels()
    let answer!: () => void
    const held = new Promise<void>((resolve) => {
      answer = resolve
    })
    const bodies = servePicks({ '/model ollama-cloud/glm-5': modelPick('glm-5') }, held)
    await typeInNewConversation('/model ollama-cloud/glm-5', 'hello')

    answer()

    await vi.waitFor(() => expect(carried(bodies)).toEqual([['/model ollama-cloud/glm-5', null, null, null],
      ['hello', 'ollama-cloud', 'glm-5', null]]))
  })

  it('sends every message typed behind a New conversation command to the one conversation the first of them makes', async () => {
    let answer!: () => void
    const held = new Promise<void>((resolve) => {
      answer = resolve
    })
    serveConversation(42, [])
    serveQueue(42)
    const bodies = serveTurnStart(async (body) => {
      if (body.message !== '/help') return { status: 'started', conversationId: 42 }
      await held
      return { status: 'command', conversationId: null, content: 'Commands.', saved: false }
    })
    await typeInNewConversation('/help', 'first', 'second')

    answer()

    await vi.waitFor(() => expect(sentTo(bodies)).toEqual([['/help', 1, null], ['first', 1, null], ['second', 1, 42]]))
  })

  it('clears a New conversation\'s model pick on /model reset, so the first message carries none', async () => {
    serveModels()
    const bodies = servePicks({ '/model ollama-cloud/glm-5': modelPick('glm-5'), '/model reset': modelPick(null) })
    const component = await typeInNewConversation('/model ollama-cloud/glm-5')
    const picker = () => component.findComponent({ name: 'ChatModelCombobox' }).props('modelKey')
    await vi.waitFor(() => expect(picker()).toBe('ollama-cloud::glm-5'))

    await type(component, '/model reset')
    await vi.waitFor(() => expect(picker()).toBe('ollama-cloud::kimi-k2.5'))
    await type(component, 'hello')

    await vi.waitFor(() => expect(carried(bodies).at(-1)).toEqual(['hello', null, null, null]))
  })

  it('holds /think off in a New conversation as the Think pill would, and the first message carries it', async () => {
    serveModels('[{"id":"kimi-k2.5","name":"Kimi K2.5","supportsThinking":true,"thinkingLevels":["low","high"]}]')
    const bodies = servePicks({ '/think off': thinkingPick('off') })

    await typeInNewConversation('/think off', 'hello')

    await vi.waitFor(() => expect(carried(bodies)).toEqual([['/think off', null, null, null], ['hello', null, null, 'off']]))
  })

  it('holds a /think level in a New conversation, which the Think pill turns off and back on, and the first message carries it', async () => {
    serveModels('[{"id":"kimi-k2.5","name":"Kimi K2.5","supportsThinking":true,"thinkingLevels":["low","high"]}]')
    const bodies = servePicks({ '/think high': thinkingPick('high') })

    const component = await typeInNewConversation('/think high')
    const pill = () => component.find('button[title^="Thinking "]')
    await vi.waitFor(() => expect(pill().attributes('title')).toBe('Thinking on — click to turn off, or hover to pick a level'))
    await pill().trigger('click')
    await vi.waitFor(() => expect(pill().attributes('title')).toBe('Thinking off — click to turn on'))
    await pill().trigger('click')
    await type(component, 'hello')

    await vi.waitFor(() => expect(carried(bodies)).toEqual([['/think high', null, null, null], ['hello', null, null, 'high']]))
  })

  it('offers in the thinking menu exactly the levels the model lists, in its order', async () => {
    serveModels('[{"id":"kimi-k2.5","name":"Kimi K2.5","supportsThinking":true,"thinkingLevels":["low","high","xhigh"]}]')
    servePicks({ '/think high': thinkingPick('high') })

    const component = await typeInNewConversation('/think high')
    const pill = component.find('button[title^="Thinking "]')
    await vi.waitFor(() => expect(pill.attributes('title')).toBe('Thinking on — click to turn off, or hover to pick a level'))
    await pill.trigger('mouseenter')

    await vi.waitFor(() => expect([...document.querySelectorAll('[role="menu"] [role="menuitem"]')].map(i => i.textContent?.trim()))
      .toEqual(['Low', 'High', 'Xhigh']))
  })

  it('holds a /think level the server accepted though the page\'s model list says the model does not think', async () => {
    serveModels()
    const bodies = servePicks({ '/think high': thinkingPick('high') })

    await typeInNewConversation('/think high', 'hello')

    await vi.waitFor(() => expect(carried(bodies)).toEqual([['/think high', null, null, null], ['hello', null, null, 'high']]))
  })

  it('turns thinking off when /model reset leaves a level the agent\'s own model does not offer', async () => {
    serveModels('[{"id":"kimi-k2.5","name":"Kimi K2.5","supportsThinking":false},'
      + '{"id":"glm-5","name":"GLM 5","supportsThinking":true,"thinkingLevels":["low","high"]}]')
    const bodies = servePicks({ '/model ollama-cloud/glm-5': modelPick('glm-5'), '/think high': thinkingPick('high'),
      '/model reset': modelPick(null) })

    await typeInNewConversation('/model ollama-cloud/glm-5', '/think high', '/model reset', 'hello')

    await vi.waitFor(() => expect(carried(bodies).at(-1)).toEqual(['hello', null, null, 'off']))
  })

  it('places nothing from a message waiting behind a New conversation command once the operator opened another, nor makes the next New conversation wait on it', async () => {
    serveConversation(5, [row(1, 'user', 'earlier')])
    serveQueue(5)
    serveConversation(43, [])
    serveQueue(43)
    serveConversation(44, [])
    serveQueue(44)
    let answerHelp!: () => void
    const helpHeld = new Promise<void>((resolve) => {
      answerHelp = resolve
    })
    let answerFirst!: () => void
    const firstHeld = new Promise<void>((resolve) => {
      answerFirst = resolve
    })
    const bodies = serveTurnStart(async (body) => {
      if (body.message === '/help') {
        await helpHeld
        return { status: 'command', conversationId: null, content: 'Commands.', saved: false }
      }
      if (body.message === 'first') {
        await firstHeld
        return { status: 'started', conversationId: 43 }
      }
      return { status: 'started', conversationId: 44 }
    })
    const component = await typeInNewConversation('/help', 'first')

    await vmOf(component).loadConversation(5)
    await vi.waitFor(() => expect(useRouter().currentRoute.value.query.conversation).toBe('5'))
    await component.find('button[title="New conversation"]').trigger('click')
    await vi.waitFor(() => expect(useRouter().currentRoute.value.query.conversation).toBeUndefined())
    answerHelp()
    await vi.waitFor(() => expect(sentTo(bodies)).toEqual([['/help', 1, null], ['first', 1, null]]))
    await type(component, 'later')
    answerFirst()

    await vi.waitFor(() => expect(sentTo(bodies)).toEqual([['/help', 1, null], ['first', 1, null], ['later', 1, null]]))
    expect(shown(component)).toEqual(['user: later'])
  })

  it('sends every message waiting behind a New conversation command to the one conversation the first makes, though the operator left that chat', async () => {
    serveConversation(5, [row(1, 'user', 'earlier')])
    serveQueue(5)
    serveConversation(43, [])
    serveQueue(43)
    let answerHelp!: () => void
    const helpHeld = new Promise<void>((resolve) => {
      answerHelp = resolve
    })
    let answerFirst!: () => void
    const firstHeld = new Promise<void>((resolve) => {
      answerFirst = resolve
    })
    const bodies = serveTurnStart(async (body) => {
      if (body.message === '/help') {
        await helpHeld
        return { status: 'command', conversationId: null, content: 'Commands.', saved: false }
      }
      if (body.message === 'first') await firstHeld
      return { status: 'started', conversationId: 43 }
    })
    const component = await typeInNewConversation('/help', 'first', 'second')

    await vmOf(component).loadConversation(5)
    await vi.waitFor(() => expect(useRouter().currentRoute.value.query.conversation).toBe('5'))
    answerHelp()
    await vi.waitFor(() => expect(sentTo(bodies)).toEqual([['/help', 1, null], ['first', 1, null]]))
    for (let i = 0; i < 5; i++) await flushPromises()
    expect(sentTo(bodies)).toEqual([['/help', 1, null], ['first', 1, null]])
    answerFirst()

    await vi.waitFor(() => expect(sentTo(bodies)).toEqual([['/help', 1, null], ['first', 1, null], ['second', 1, 43]]))
    for (let i = 0; i < 5; i++) await flushPromises()
    expect(useRouter().currentRoute.value.query.conversation).toBe('5')
    expect(shown(component)).toEqual(['user: earlier'])
  })

  it('clears a New conversation\'s thinking pick on /think reset, so the first message carries none', async () => {
    serveModels('[{"id":"kimi-k2.5","name":"Kimi K2.5","supportsThinking":true,"thinkingLevels":["low","high"]}]')
    const bodies = servePicks({ '/think off': thinkingPick('off'), '/think reset': thinkingPick(null) })

    await typeInNewConversation('/think off', '/think reset', 'hello')

    await vi.waitFor(() => expect(carried(bodies).at(-1)).toEqual(['hello', null, null, null]))
  })

  it('pairs no saved row with a send still unanswered, so a queued answer removes only its own row', async () => {
    const rows = [row(1, 'user', 'long job')]
    serveConversation(5, rows)
    serveQueue(5, { busy: true, stoppable: true })
    let answer!: () => void
    const answered = new Promise<void>((resolve) => {
      answer = resolve
    })
    serveTurnStart(async () => {
      await answered
      setQueue(5, { queueSize: 1, pending: [{ id: 61, text: 'mine', attachmentNames: [], position: 1 }] })
      return { status: 'queued', conversationId: 5, position: 1 }
    })
    const { component } = await openConversation(5)
    await type(component, 'mine')

    // Another tab's message is saved meanwhile, and a merge brings it in.
    rows.push(row(2, 'user', 'from another tab'))
    streamOn(5).cue('rows')
    await vi.waitFor(() => expect(component.text()).toContain('from another tab'))
    answer()

    await vi.waitFor(() => expect(queuedRows(component)).toEqual(['mine | Queued · next']))
    expect(shown(component)).toEqual(['user: long job', 'user: from another tab'])
  })

  it('shows a saved message with a waiting send\'s text once that send is answered as queued', async () => {
    const rows = [row(1, 'user', 'long job')]
    const asked = serveConversation(5, rows)
    serveQueue(5, { busy: true, stoppable: true })
    let answer!: () => void
    const answered = new Promise<void>((resolve) => {
      answer = resolve
    })
    serveTurnStart(async () => {
      await answered
      setQueue(5, { queueSize: 1, pending: [{ id: 61, text: 'again', attachmentNames: [], position: 1 }] })
      return { status: 'queued', conversationId: 5, position: 1 }
    })
    const { component } = await openConversation(5)
    await type(component, 'again')

    // Another tab sent the same words first; until this send is answered, that row may be its saved copy.
    rows.push(row(2, 'user', 'again'))
    const reads = asked.length
    streamOn(5).cue('rows')
    await vi.waitFor(() => expect(asked).toHaveLength(reads + 1))
    for (let i = 0; i < 5; i++) await flushPromises()
    expect(shown(component)).toEqual(['user: long job', 'user: again'])
    answer()

    await vi.waitFor(() => expect(queuedRows(component)).toEqual(['again | Queued · next']))
    await vi.waitFor(() => expect(vmOf(component).messages.map(m => m.id)).toEqual([1, 2]))
    expect(shown(component)).toEqual(['user: long job', 'user: again'])
  })

  it('shows a saved command reply typed mid-turn once, where the server saved it, a later round after it', async () => {
    const rows = [row(1, 'user', 'long job')]
    serveConversation(5, rows)
    serveQueue(5, { busy: true, stoppable: true })
    serveTurnStart(() => {
      rows.push(row(2, 'assistant', 'Model set to kimi-k2.5.'))
      return { status: 'command', conversationId: 5, content: 'Model set to kimi-k2.5.', saved: true }
    })
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5 })
    stream.send({ type: 'token', content: 'Working' })
    await vi.waitFor(() => expect(component.text()).toContain('Working'))

    await type(component, '/model kimi-k2.5')
    await vi.waitFor(() => expect(times(component, 'Model set to kimi-k2.5.')).toBe(1))
    rows.push(row(3, 'assistant', 'A round of the running turn.', {
      toolCalls: [{ id: 'tc1', type: 'function', function: { name: 'exec', arguments: '{}' } }] }))
    rows.push(row(4, 'tool', 'ok', { toolResults: 'tc1' }))
    stream.send({ type: 'complete', content: 'Working, done.' })

    await vi.waitFor(() => expect(vmOf(component).messages.filter(m => m.role !== 'tool').map(m => m.id ?? m.content))
      .toEqual([1, '/model kimi-k2.5', 2, 3]))
    expect(times(component, 'Model set to kimi-k2.5.')).toBe(1)
  })

  it('keeps a Queued row its turn took from the queue, saying it is being sent, until that turn\'s init brings its saved row', async () => {
    const rows = [row(1, 'user', 'long job')]
    serveConversation(5, rows)
    serveQueue(5, { busy: true, stoppable: true, queueSize: 1,
      pending: [{ id: 61, text: 'and then this', attachmentNames: [], position: 1 }] })
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5 })
    await vi.waitFor(() => expect(queuedRows(component)).toEqual(['and then this | Queued · next']))

    // The first turn ends and hands the conversation to the queued message, which leaves the queue first.
    setQueue(5, { pending: [], queueSize: 0, stoppable: false })
    rows.push(row(2, 'assistant', 'Done with the long job.'))
    stream.send({ type: 'complete', content: 'Done with the long job.' })
    await vi.waitFor(() => expect(progressLine(component).exists()).toBe(false))
    await until(() => queuedRows(component).join() === 'and then this | Sending…')
    expect(queuedRows(component)).toEqual(['and then this | Sending…'])

    rows.push(row(3, 'user', 'and then this'))
    stream.send({ type: 'init', conversationId: 5 })
    await vi.waitFor(() => expect(queuedRows(component)).toEqual([]))
    expect(times(component, 'and then this')).toBe(1)
  })

  it('places nothing from a send whose answer lands after the operator opened another conversation', async () => {
    serveConversation(5, [row(1, 'user', 'long job')])
    serveConversation(6, [row(1, 'user', 'the other conversation')])
    serveQueue(5, { busy: true, stoppable: true })
    serveQueue(6)
    let answer!: () => void
    const answered = new Promise<void>((resolve) => {
      answer = resolve
    })
    serveTurnStart(async () => {
      await answered
      return { status: 'queued', conversationId: 5, position: 1 }
    })
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5 })
    await type(component, 'sent from 5')

    // The answer lands while conversation 6 is still loading.
    let loaded!: () => void
    const loading = new Promise<void>((resolve) => {
      loaded = resolve
    })
    registerEndpoint('/api/conversations/6/messages', async () => {
      await loading
      return [row(1, 'user', 'the other conversation')]
    })
    const switching = vmOf(component).loadConversation(6)
    await flushPromises()
    answer()
    for (let i = 0; i < 5; i++) await flushPromises()
    loaded()
    await switching
    for (let i = 0; i < 5; i++) await flushPromises()

    expect(queuedRows(component)).toEqual([])
    expect(shown(component)).toEqual(['user: the other conversation'])
  })

  it('typed /stop: on a stoppable turn the turn ends stopped, its reply never pairs, and the queued message runs next', async () => {
    const rows = [row(1, 'user', 'long job')]
    serveConversation(5, rows)
    serveQueue(5, { busy: true, stoppable: true, stopDropsQueue: false, queueSize: 1,
      pending: [{ id: 61, text: 'second', attachmentNames: [], position: 1 }] })
    serveTurnStart(() => {
      // The stop commits its marker, hands the conversation to the queued message, ends the turn on the stream, then answers.
      setQueue(5, { busy: true, stoppable: true, pending: [], queueSize: 0 })
      rows.push(row(2, 'assistant', 'Half an answer'))
      for (const open of openStreamsOn(5)) open.send({ type: 'stopped' })
      return { status: 'command', conversationId: 5, content: 'Stopped.', saved: false }
    })
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5 })
    stream.send({ type: 'token', content: 'Half an answer' })
    await vi.waitFor(() => expect(stopButton(component).exists()).toBe(true))
    expect(stopButton(component).attributes('title')).toBe('Stop generating')
    expect(stopButton(component).text()).toBe('')

    await type(component, '/stop')

    await vi.waitFor(() => expect(component.text()).toContain('(stopped)'))
    expect(progressLine(component).exists()).toBe(false)
    // The stopped bubble takes the saved row's id; the command and its reply stay where they were sent, unpaired.
    await vi.waitFor(() => expect(vmOf(component).messages.map(m => m.id ?? m.content)).toEqual([1, 2, '/stop', 'Stopped.']))
    await vi.waitFor(() => expect(queuedRows(component)).toEqual(['second | Sending…']))

    rows.push(row(3, 'user', 'second'))
    stream.send({ type: 'init', conversationId: 5 })

    await vi.waitFor(() => expect(queuedRows(component)).toEqual([]))
    expect(progressLine(component).exists()).toBe(true)
  })

  it('typed /stop: a turn chat cannot stop runs on, and an idle conversation says there is nothing to stop', async () => {
    serveConversation(5, [row(1, 'user', 'drained job')])
    serveQueue(5, { busy: true, stoppable: false })
    serveTurnStart(() => queues[5]!.busy
      ? { status: 'command', conversationId: 5, content: 'This turn can\'t be stopped.', saved: false }
      : { status: 'command', conversationId: 5, content: 'Nothing to stop.', saved: false })
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5 })
    await vi.waitFor(() => expect(progressLine(component).exists()).toBe(true))

    await type(component, '/stop')
    await vi.waitFor(() => expect(component.text()).toContain('This turn can\'t be stopped.'))
    expect(progressLine(component).exists()).toBe(true)

    setQueue(5, { busy: false })
    stream.send({ type: 'complete', content: 'Finished anyway.' })
    await type(component, '/stop')
    await vi.waitFor(() => expect(component.text()).toContain('Nothing to stop.'))
  })

  it('voice, subagent result waiting: Stop counts the result it would drop, with no Queued row for it', async () => {
    serveConversation(5, [row(1, 'user', 'long job')])
    serveQueue(5, { busy: true, stoppable: true, stopDropsQueue: true, queueSize: 1, pending: [] })
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5 })

    await vi.waitFor(() => expect(stopButton(component).text()).toBe('Stop and drop 1 queued'))
    expect(stopButton(component).attributes('aria-label')).toBe('Stop and drop 1 queued')
    expect(queuedRows(component)).toEqual([])
  })

  it('shows a queued quoted reply\'s quote as a quote, not the raw block the server folded into it', async () => {
    serveConversation(5, [row(1, 'user', 'first message')])
    serveQueue(5, { busy: true, stoppable: true, queueSize: 1, pending: [
      { id: 61, text: '[Replying to your message]\n> first message\n\nabout that', attachmentNames: [], position: 1 },
    ] })
    const { component } = await openConversation(5)

    await vi.waitFor(() => expect(component.findAll('[data-testid="queued-message"]')).toHaveLength(1))
    const queued = component.find('[data-testid="queued-message"]')
    expect(queued.find('[data-testid="message-quote"]').text()).toBe('Replying to your messagefirst message')
    expect(queued.text()).not.toContain('[Replying to')
    expect(queued.find('[data-testid="queued-label"]').text()).toBe('Queued · next')
  })

  it('loads earlier rows during an open turn, keeping its bubble last and streaming', async () => {
    const rows = Array.from({ length: 150 }, (_, i) => row(i + 1, i % 2 ? 'assistant' : 'user', `message ${i + 1}`))
    for (const r of rows) r.createdAt = `2026-11-07T10:${String(Math.floor(r.id / 60)).padStart(2, '0')}:${String(r.id % 60).padStart(2, '0')}Z`
    serveConversation(5, rows)
    serveQueue(5, { busy: true, stoppable: true })
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5 })
    stream.send({ type: 'token', content: 'Still writing' })
    await vi.waitFor(() => expect(component.text()).toContain('Still writing'))
    const before = vmOf(component).messages.length

    await component.find('[data-testid="chat-load-older"]').trigger('click')

    await vi.waitFor(() => expect(vmOf(component).messages.length).toBeGreaterThan(before))
    expect(vmOf(component).messages.at(-1)!.content).toBe('Still writing')
    expect(vmOf(component).messages[0]!.id).toBe(1)
    expect(progressLine(component).exists()).toBe(true)
    stream.send({ type: 'token', content: ', and more' })
    await vi.waitFor(() => expect(component.text()).toContain('Still writing, and more'))
  })

  it('leaves a reader who scrolled up during a turn where they are while its frames arrive', async () => {
    // jsdom has neither: the page's scroll tracking needs a ResizeObserver, and frames run when the test says.
    vi.stubGlobal('ResizeObserver', class {
      observe() {}
      unobserve() {}
      disconnect() {}
    })
    let frames: FrameRequestCallback[] = []
    vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => frames.push(cb))
    vi.stubGlobal('cancelAnimationFrame', () => {})
    const runFrames = () => {
      const due = frames
      frames = []
      for (const cb of due) cb(0)
    }
    serveConversation(5, [row(1, 'user', 'write a long story')])
    serveQueue(5, { busy: true, stoppable: true })
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5 })
    stream.send({ type: 'token', content: 'Once upon a time' })
    await vi.waitFor(() => expect(component.text()).toContain('Once upon a time'))
    runFrames()

    const list = component.find('[data-testid="chat-messages-scroll"]').element as HTMLElement
    const layout = (box: Record<string, number>) => {
      for (const [key, value] of Object.entries(box)) {
        Object.defineProperty(list, key, { configurable: true, writable: true, value })
      }
    }
    layout({ scrollTop: 800, scrollHeight: 1000, clientHeight: 200 })
    list.dispatchEvent(new Event('scroll'))
    // The reader's own wheel: only their input says they scrolled away (JF-229).
    list.dispatchEvent(new WheelEvent('wheel', { deltaY: -40 }))
    layout({ scrollTop: 300 })
    list.dispatchEvent(new Event('scroll'))
    stream.send({ type: 'reasoning', content: 'and then' })
    stream.send({ type: 'token', content: ', there was a parser.' })
    stream.send({ type: 'tool_call', id: 'tc1', name: 'exec', arguments: '{}', resultText: 'ok' })
    await flushPromises()
    runFrames()

    expect(list.scrollTop).toBe(300)
  })

  // A turn streaming in conversation 5, mounted in the document so focus can move, with the list's layout set by hand.
  async function openStreamingTurnAtBottom() {
    vi.stubGlobal('ResizeObserver', class {
      observe() {}
      unobserve() {}
      disconnect() {}
    })
    let frames: FrameRequestCallback[] = []
    vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => frames.push(cb))
    vi.stubGlobal('cancelAnimationFrame', () => {})
    const runFrames = () => {
      const due = frames
      frames = []
      for (const cb of due) cb(0)
    }
    serveConversation(5, [row(1, 'user', 'write a long story')])
    serveQueue(5, { busy: true, stoppable: true })
    const host = document.body.appendChild(document.createElement('div'))
    onTestFinished(() => host.remove())
    const { component, stream } = await openConversation(5, host)
    stream.send({ type: 'init', conversationId: 5 })
    stream.send({ type: 'token', content: 'Once upon a time' })
    await vi.waitFor(() => expect(component.text()).toContain('Once upon a time'))
    runFrames()
    const list = component.find('[data-testid="chat-messages-scroll"]').element as HTMLElement
    const layout = (box: Record<string, number>) => {
      for (const [key, value] of Object.entries(box)) {
        Object.defineProperty(list, key, { configurable: true, writable: true, value })
      }
    }
    layout({ scrollTop: 800, scrollHeight: 1000, clientHeight: 200 })
    list.dispatchEvent(new Event('scroll'))
    await flushPromises()
    const readerScrolls = async (deltaY: number, scrollTop: number) => {
      list.dispatchEvent(new WheelEvent('wheel', { deltaY }))
      layout({ scrollTop })
      list.dispatchEvent(new Event('scroll'))
      await flushPromises()
    }
    const jumpButton = () => component.find('[data-testid="chat-jump-latest"]')
    return { component, stream, list, layout, runFrames, readerScrolls, jumpButton }
  }

  it('shows Jump to latest while the reader has scrolled up, and a keyboard press brings the view back, following again, with focus in the message box', async () => {
    const { component, stream, list, layout, runFrames, readerScrolls, jumpButton } = await openStreamingTurnAtBottom()
    expect(jumpButton().exists()).toBe(false)

    await readerScrolls(-40, 300)
    const jump = jumpButton()
    expect(jump.element.tagName).toBe('BUTTON')
    expect(jump.attributes('type')).toBe('button')
    expect(jump.text()).toBe('Jump to latest')

    // A keyboard user tabs to it and presses it.
    ;(jump.element as HTMLElement).focus()
    expect(document.activeElement).toBe(jump.element)
    await jump.trigger('click')
    runFrames()
    await flushPromises()
    expect(document.activeElement).toBe(component.find('textarea').element)
    expect(list.scrollTop).toBe(1000)
    expect(jumpButton().exists()).toBe(false)

    layout({ scrollHeight: 1200 })
    stream.send({ type: 'token', content: ', there was a parser.' })
    await flushPromises()
    runFrames()
    expect(list.scrollTop).toBe(1200)
  })

  it('leaves focus where it is when Jump to latest shows or is clicked with the mouse, and hides it once the reader scrolls back down', async () => {
    const { component, list, runFrames, readerScrolls, jumpButton } = await openStreamingTurnAtBottom()
    const box = component.find('textarea').element as HTMLTextAreaElement
    box.focus()

    await readerScrolls(-40, 300)
    expect(jumpButton().exists()).toBe(true)
    expect(document.activeElement).toBe(box)
    await jumpButton().trigger('mousedown')
    await jumpButton().trigger('click')
    runFrames()
    await flushPromises()
    expect(document.activeElement).toBe(box)
    expect(list.scrollTop).toBe(1000)

    // With focus nowhere in particular, a click moves none either.
    box.blur()
    await readerScrolls(-40, 300)
    await jumpButton().trigger('click')
    runFrames()
    await flushPromises()
    expect(document.activeElement).toBe(document.body)

    await readerScrolls(-40, 300)
    expect(jumpButton().exists()).toBe(true)
    await readerScrolls(500, 800)
    expect(jumpButton().exists()).toBe(false)
  })

  it('pads the bottom of the message list, so a link Tab scrolls up from below stops above Jump to latest', async () => {
    const { list } = await openStreamingTurnAtBottom()

    // jsdom lays nothing out, so pin the scroll padding a browser honours when Tab scrolls a link into view.
    expect(list.classList.contains('scroll-pb-16')).toBe(true)
  })

  it('drops a Queued row the queue no longer lists once the stream gives up, when no init will come', async () => {
    serveConversation(5, [row(1, 'user', 'long job')])
    serveQueue(5, { busy: true, stoppable: true, queueSize: 1,
      pending: [{ id: 61, text: 'and then this', attachmentNames: [], position: 1 }] })
    const { component, stream } = await openConversation(5)
    await vi.waitFor(() => expect(queuedRows(component)).toEqual(['and then this | Queued · next']))

    // Its turn takes it from the queue while the stream is failing; the turn's init will never arrive here.
    setQueue(5, { queueSize: 0, pending: [] })
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    try {
      stream.fail()
      for (const delay of [5, 10, 20, 40, 60, 60, 60, 60, 60, 60]) {
        await vi.advanceTimersByTimeAsync(delay * 1000)
        streamOn(5).fail()
      }
    }
    finally {
      vi.useRealTimers()
    }

    await vi.waitFor(() => expect(queuedRows(component)).toEqual([]))
    expect(openStreamsOn(5)).toEqual([])
  })

  it('queued, reloaded: a page opened while messages wait shows them as Queued rows, with their places', async () => {
    serveConversation(5, [row(1, 'user', 'long job')])
    const pending: QueuedMessageView[] = [
      { id: 61, text: 'second', attachmentNames: [], position: 1 },
      { id: 62, text: 'third', attachmentNames: ['notes.pdf'], position: 2 },
    ]
    serveQueue(5, { busy: true, stoppable: true, pending, queueSize: 2 })
    const { component } = await openConversation(5)

    await vi.waitFor(() => expect(queuedRows(component)).toEqual(['second | Queued · next', 'notes.pdf | third | Queued · 2nd']))
    // No assistant bubble waits under a queued message.
    expect(vmOf(component).messages.map(m => m.role)).toEqual(['user'])
  })

  it('stop: Stop on a stoppable turn posts the stop, and the turn ends stopped', async () => {
    serveConversation(5, [row(1, 'user', 'long job')])
    serveQueue(5, { busy: true, stoppable: true })
    serveStop(5)
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5 })
    stream.send({ type: 'token', content: 'Half an answer' })
    await vi.waitFor(() => expect(stopButton(component).exists()).toBe(true))
    expect(stopButton(component).attributes('title')).toBe('Stop generating')
    expect(stopButton(component).attributes('aria-label')).toBe('Stop generating')
    expect(stopButton(component).text()).toBe('')

    await stopButton(component).trigger('click')
    await vi.waitFor(() => expect(stops).toEqual([5]))

    await vi.waitFor(() => expect(stopButton(component).exists()).toBe(false))
    expect(component.text()).toContain('Half an answer')
    expect(component.text()).toContain('(stopped)')
    expect(progressLine(component).exists()).toBe(false)
  })

  describe('stop: the stopped reply shows the row its stop saved, live as after a reload (JF-217)', () => {
    const STOPPED_NOTE = '(Stopped by the user before finishing this reply.)'

    /** Each transcript row as it renders with every tool-calls block open, which a reload starts closed. */
    async function renderedOpen(component: VueWrapper): Promise<string[]> {
      for (const toggle of component.findAll('button[title="Expand tool calls"]')) await toggle.trigger('click')
      return rendered(component)
    }

    const tokens = (...parts: string[]) => (stream: FakeEventSource) => {
      for (const content of parts) stream.send({ type: 'token', content })
    }

    /**
     * Run `turn` on the stream, whose rows it commits to `rows` as the server does, then Stop, which saves `saved`;
     * return the rows as they render once the stop has merged, and as a reload renders them.
     */
    async function stopAndReload(saved: Row, turn: (stream: FakeEventSource, rows: Row[]) => void):
    Promise<{ live: string[], reloaded: string[] }> {
      const rows = [row(1, 'user', 'long job')]
      serveConversation(5, rows)
      serveQueue(5, { busy: true, stoppable: true })
      serveStop(5, true, () => rows.push(saved))
      const { component, stream } = await openConversation(5)
      stream.send({ type: 'init', conversationId: 5 })
      turn(stream, rows)
      await vi.waitFor(() => expect(stopButton(component).exists()).toBe(true))

      await stopButton(component).trigger('click')
      await vi.waitFor(() => expect(vmOf(component).messages.some(m => m.id === saved.id && m.role === 'assistant'))
        .toBe(true))
      await flushPromises()
      const live = await renderedOpen(component)
      component.unmount()
      const reload = await openConversation(5)
      return { live, reloaded: await renderedOpen(reload.component) }
    }

    it('the text streamed before the stop stays, with the stopped note, on the marker row', async () => {
      const { live, reloaded } = await stopAndReload(
        row(2, 'assistant', `Half an answer\n\n${STOPPED_NOTE}`, { messageKind: 'stop_marker' }), tokens('Half an ', 'answer'))

      expect(live).toEqual(['long job [Delete]', `Half an answer\n${STOPPED_NOTE} [Delete]`])
      expect(reloaded).toEqual(live)
    })

    it('a stop before any text shows the bare marker note, which offers no Delete', async () => {
      const { live, reloaded } = await stopAndReload(
        row(2, 'assistant', '(Stopped by the user before replying.)', { messageKind: 'stop_marker' }), tokens())

      expect(live).toEqual(['long job [Delete]', '(stopped before any response)'])
      expect(reloaded).toEqual(live)
    })

    it('a reply saved before the stop landed shows as saved, with no stopped note', async () => {
      const { live, reloaded } = await stopAndReload(row(2, 'assistant', 'The whole answer.'), tokens('The whole answer.'))

      expect(live).toEqual(['long job [Delete]', 'The whole answer. [Delete]'])
      expect(reloaded).toEqual(live)
    })

    it('the reasoning streamed before the stop shows the thinking card the saved row gives it', async () => {
      vi.useFakeTimers({ toFake: ['Date'] })
      try {
        const { live, reloaded } = await stopAndReload(
          row(2, 'assistant', `Noon\n\n${STOPPED_NOTE}`, { messageKind: 'stop_marker', reasoning: 'Which clock?' }),
          (stream) => {
            stream.send({ type: 'reasoning', content: 'Which clock?' })
            vi.advanceTimersByTime(3_200)
            stream.send({ type: 'token', content: 'Noon' })
          })

        expect(live).toEqual(['long job [Delete]', `ThinkingCopyNoon\n${STOPPED_NOTE} [Delete]`])
        expect(reloaded).toEqual(live)
      }
      finally {
        vi.useRealTimers()
      }
    })

    it('a round saved before the stop shows its call and text above the text streamed since, on the marker', async () => {
      const call = { id: 'tc1', type: 'function', function: { name: 'exec', arguments: '{}' } }
      const { live, reloaded } = await stopAndReload(
        row(4, 'assistant', `It is no\n\n${STOPPED_NOTE}`, { messageKind: 'stop_marker' }),
        (stream, rows) => {
          stream.send({ type: 'token', content: 'Let me check.' })
          // The round's rows commit before its tool_call frame goes out.
          rows.push(row(2, 'assistant', null, { toolCalls: [call], roundText: 'Let me check.' }))
          rows.push(row(3, 'tool', 'ok', { toolResults: 'tc1' }))
          stream.send({ type: 'tool_call', id: 'tc1', name: 'exec', arguments: '{}', resultText: 'ok' })
          stream.send({ type: 'token', content: 'It is no' })
        })

      expect(live).toEqual(['long job [Delete]',
        `1 tool callLet me check.Used tool: execokIt is no\n${STOPPED_NOTE} [Delete]`])
      expect(reloaded).toEqual(live)
    })
  })

  it('stop: when the turn ended first, its own terminal frame settles the bubble', async () => {
    serveConversation(5, [row(1, 'user', 'quick job')])
    serveQueue(5, { busy: true, stoppable: true })
    serveStop(5, false)
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5 })
    await vi.waitFor(() => expect(stopButton(component).exists()).toBe(true))

    await stopButton(component).trigger('click')
    await vi.waitFor(() => expect(stops).toEqual([5]))
    for (let i = 0; i < 5; i++) await flushPromises()
    expect(progressLine(component).exists()).toBe(true)

    stream.send({ type: 'complete', content: 'Done before the stop.' })
    await vi.waitFor(() => expect(progressLine(component).exists()).toBe(false))
    expect(component.text()).toContain('Done before the stop.')
    expect(component.text()).not.toContain('(stopped)')
  })

  it('stop names its turn: Stop posts the id the turn\'s init carried, as a page opened mid-turn has it from the replay', async () => {
    serveConversation(5, [row(1, 'user', 'long job')])
    serveQueue(5, { busy: true, stoppable: true })
    serveStop(5)
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5, startedAt: new Date().toISOString(), turn: 41 })
    stream.send({ type: 'token', content: 'Half an answer' })
    await vi.waitFor(() => expect(stopButton(component).exists()).toBe(true))

    await stopButton(component).trigger('click')

    await vi.waitFor(() => expect(stopBodies).toEqual([{ turn: 41 }]))
    await vi.waitFor(() => expect(component.text()).toContain('(stopped)'))
  })

  it('stop names no turn when the turn\'s init carried no id, so it stops whatever runs, as before', async () => {
    serveConversation(5, [row(1, 'user', 'long job')])
    serveQueue(5, { busy: true, stoppable: true })
    serveStop(5)
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5 })
    await vi.waitFor(() => expect(stopButton(component).exists()).toBe(true))

    await stopButton(component).trigger('click')

    await vi.waitFor(() => expect(stopBodies).toEqual([undefined]))
  })

  it('typed /stop names the turn the page shows; once that turn has ended it stops nothing and the page shows the turn running on', async () => {
    serveConversation(5, [row(1, 'user', 'long job')])
    serveQueue(5, { busy: true, stoppable: true })
    // As the server answers a /stop naming a turn that has already handed the conversation on.
    const bodies = serveTurnStart(() => ({ status: 'command', conversationId: 5, content: 'Nothing to stop.', saved: false }))
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5, turn: 41 })
    await vi.waitFor(() => expect(progressLine(component).exists()).toBe(true))

    await type(component, '/stop')

    await vi.waitFor(() => expect(component.text()).toContain('Nothing to stop.'))
    expect(bodies).toEqual([{ agentId: 1, conversationId: 5, message: '/stop', attachments: [], stopTurn: 41 }])
    expect(progressLine(component).exists()).toBe(true)
  })

  it('typed /stop after the shown reply ended, before the next turn\'s init, names the turn that ended', async () => {
    serveConversation(5, [row(1, 'user', 'long job')])
    serveQueue(5, { busy: true, stoppable: true })
    const bodies = serveTurnStart(() => ({ status: 'command', conversationId: 5, content: 'Nothing to stop.', saved: false }))
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5, turn: 41 })
    await vi.waitFor(() => expect(progressLine(component).exists()).toBe(true))
    stream.send({ type: 'complete', content: 'Done.' })
    await vi.waitFor(() => expect(progressLine(component).exists()).toBe(false))

    await type(component, '/stop')

    await vi.waitFor(() => expect(component.text()).toContain('Nothing to stop.'))
    expect(bodies).toEqual([{ agentId: 1, conversationId: 5, message: '/stop', attachments: [], stopTurn: 41 }])
  })

  it('typed /stop while a Stop is still answering names the turn shown as it was typed, not the one that runs next', async () => {
    serveConversation(5, [row(1, 'user', 'long job')])
    serveQueue(5, { busy: true, stoppable: true, stopDropsQueue: false })
    let release!: () => void
    const gate = new Promise<void>((resolve) => {
      release = resolve
    })
    registerEndpoint('/api/conversations/5/stop', {
      method: 'POST',
      handler: async () => {
        stops.push(5)
        await gate
        return { stopped: true }
      },
    })
    const bodies = serveTurnStart(() => ({ status: 'command', conversationId: 5, content: 'Nothing to stop.', saved: false }))
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5, turn: 41 })
    await vi.waitFor(() => expect(stopButton(component).exists()).toBe(true))

    await stopButton(component).trigger('click')
    await vi.waitFor(() => expect(stops).toEqual([5]))
    await type(component, '/stop')
    stream.send({ type: 'stopped' })
    stream.send({ type: 'init', conversationId: 5, turn: 42 })
    await flushPromises()
    release()

    await vi.waitFor(() => expect(bodies).toEqual([
      { agentId: 1, conversationId: 5, message: '/stop', attachments: [], stopTurn: 41 },
    ]))
  })

  it('only a /stop names the turn: another message typed mid-turn carries no id', async () => {
    serveConversation(5, [row(1, 'user', 'long job')])
    serveQueue(5, { busy: true, stoppable: true })
    const bodies = serveTurnStart(body => String(body.message).startsWith('/STOP')
      ? { status: 'command', conversationId: 5, content: 'Stopped.', saved: false }
      : { status: 'queued', conversationId: 5, position: 1 })
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5, turn: 41 })
    await vi.waitFor(() => expect(progressLine(component).exists()).toBe(true))

    await type(component, '/stopwatch please')
    await type(component, '/STOP@jclaw now')

    await vi.waitFor(() => expect(bodies.map(b => [b.message, b.stopTurn ?? null]))
      .toEqual([['/stopwatch please', null], ['/STOP@jclaw now', 41]]))
  })

  it('stop, voice conversation, messages queued: Stop says it drops them, and after it no Queued row remains', async () => {
    serveConversation(5, [row(1, 'user', 'long job')])
    serveQueue(5, { busy: true, stoppable: true, stopDropsQueue: true, queueSize: 2, pending: [
      { id: 61, text: 'second', attachmentNames: [], position: 1 },
      { id: 62, text: 'third', attachmentNames: [], position: 2 },
    ] })
    serveStop(5)
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5 })
    await vi.waitFor(() => expect(stopButton(component).text()).toBe('Stop and drop 2 queued'))
    expect(stopButton(component).attributes('title')).toBe('Stop and drop 2 queued')
    expect(stopButton(component).attributes('aria-label')).toBe('Stop and drop 2 queued')
    expect(queuedRows(component)).toHaveLength(2)

    await stopButton(component).trigger('click')

    await vi.waitFor(() => expect(queuedRows(component)).toEqual([]))
    expect(stopButton(component).exists()).toBe(false)
  })

  it('stop, web or channel conversation: Stop keeps the queue, says only Stop generating, and the next message runs', async () => {
    serveConversation(5, [row(1, 'user', 'long job')])
    serveQueue(5, { busy: true, stoppable: true, stopDropsQueue: false, queueSize: 2, pending: [
      { id: 61, text: 'second', attachmentNames: [], position: 1 },
      { id: 62, text: 'third', attachmentNames: [], position: 2 },
    ] })
    // As the server stops any turn but a voice one: the next message takes the conversation.
    registerEndpoint('/api/conversations/5/stop', {
      method: 'POST',
      handler: () => {
        stops.push(5)
        setQueue(5, { pending: [{ id: 62, text: 'third', attachmentNames: [], position: 1 }], queueSize: 1 })
        for (const stream of openStreamsOn(5)) stream.send({ type: 'stopped' })
        return { stopped: true }
      },
    })
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5 })
    await vi.waitFor(() => expect(stopButton(component).exists()).toBe(true))
    expect(stopButton(component).attributes('title')).toBe('Stop generating')
    expect(stopButton(component).attributes('aria-label')).toBe('Stop generating')
    expect(stopButton(component).text()).toBe('')

    await stopButton(component).trigger('click')
    await vi.waitFor(() => expect(stops).toEqual([5]))
    stream.send({ type: 'init', conversationId: 5 })

    await vi.waitFor(() => expect(queuedRows(component)).toEqual(['third | Queued · next']))
    expect(stopButton(component).attributes('title')).toBe('Stop generating')
  })

  it('slash command: a command\'s reply renders, and /new switches to the conversation it made', async () => {
    const rows = [row(1, 'user', 'earlier')]
    serveConversation(5, rows)
    serveConversation(77, [row(1, 'assistant', 'New conversation started.')])
    serveQueue(5)
    serveQueue(77)
    // Each reply commits before its answer, which says so.
    serveTurnStart((body) => {
      if (body.message === '/new') return { status: 'command', conversationId: 77, content: 'New conversation started.', saved: true }
      rows.push(row(2, 'assistant', 'Model set to kimi-k2.5.'))
      return { status: 'command', conversationId: 5, content: 'Model set to kimi-k2.5.', saved: true }
    })
    const { component } = await openConversation(5)

    await type(component, '/model kimi-k2.5')
    await vi.waitFor(() => expect(component.text()).toContain('Model set to kimi-k2.5.'))
    expect(shown(component)).toEqual(['user: earlier', 'user: /model kimi-k2.5', 'assistant: Model set to kimi-k2.5.'])

    await type(component, '/new')
    await vi.waitFor(() => expect(useRouter().currentRoute.value.query.conversation).toBe('77'))
    expect(shown(component)).toEqual(['assistant: New conversation started.'])
    expect(openStreamsOn(5)).toEqual([])
    expect(openStreamsOn(77)).toHaveLength(1)
  })

  it('late row: a row that commits below a shown one renders in server order, as after a reload', async () => {
    const rows = [row(1, 'user', 'go'), row(3, 'assistant', 'Done.')]
    serveConversation(5, rows)
    serveQueue(5)
    const { component } = await openConversation(5)

    rows.splice(1, 0, row(2, 'system', 'A task reported in.', { messageKind: 'task_run_result' }))
    streamOn(5).cue('rows')

    await vi.waitFor(() => expect(vmOf(component).messages.map(m => m.id)).toEqual([1, 2, 3]))
    const live = component.findAll('[data-testid]').map(e => e.attributes('data-testid'))
    component.unmount()
    const { component: reloaded } = await openConversation(5)
    expect(vmOf(reloaded).messages.map(m => m.id)).toEqual([1, 2, 3])
    expect(reloaded.findAll('[data-testid]').map(e => e.attributes('data-testid'))).toEqual(live)
  })

  it('leave: switching, New Chat and unmount each close the stream, and the turn keeps running', async () => {
    serveConversation(5, [row(1, 'user', 'long job')])
    serveConversation(6, [row(1, 'user', 'another')])
    serveQueue(5, { busy: true, stoppable: true })
    serveQueue(6)
    serveStop(5)
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5 })
    await vi.waitFor(() => expect(progressLine(component).exists()).toBe(true))

    await vmOf(component).loadConversation(6)
    await flushPromises()
    expect(stream.closed).toBe(true)
    expect(progressLine(component).exists()).toBe(false)
    expect(streamOn(6).url).toBe('/api/conversations/6/stream?caughtUp=true')

    await component.find('button[title="New conversation"]').trigger('click')
    await flushPromises()
    expect(openStreamsOn(6)).toEqual([])

    await vmOf(component).loadConversation(5)
    // Its stream opens once the conversation's fetches land, which under load is after more than one flush.
    await vi.waitFor(() => expect(openStreamsOn(5)).toHaveLength(1))
    const again = streamOn(5)
    component.unmount()
    expect(again.closed).toBe(true)
    await flushPromises()
    expect(stops).toEqual([])
    // Only the conversations' streams: the app-wide /api/events stream outlives a page, and opens in whichever test
    // mounts the page first.
    expect(FakeEventSource.all.filter(s => s.url.startsWith('/api/conversations/')).map(s => [s.url, s.closed])).toEqual([
      ['/api/conversations/5/stream?caughtUp=true', true],
      ['/api/conversations/6/stream?caughtUp=true', true],
      ['/api/conversations/5/stream?caughtUp=true', true],
    ])
  })

  // A page's own address change can reach the route after the page has moved on. router.afterEach runs after the
  // route changes and before the page's watchers do, the gap a loaded run leaves (JF-474).
  it('a conversation opened as New Chat\'s address change lands stays open, with its stream and its address', async () => {
    serveConversation(5, [row(1, 'user', 'kept open')])
    serveConversation(6, [row(1, 'user', 'left')])
    serveQueue(5)
    serveQueue(6)
    const { component } = await openConversation(6)
    await vi.waitFor(() => expect(useRouter().currentRoute.value.query.conversation).toBe('6'))
    let opening: Promise<void> | undefined
    onTestFinished(useRouter().afterEach((to) => {
      if (to.query.conversation === undefined && !opening) opening = vmOf(component).loadConversation(5)
    }))

    await component.find('button[title="New conversation"]').trigger('click')
    await vi.waitFor(() => expect(opening).toBeDefined())
    await opening
    await flushPromises()

    expect(vmOf(component).messages.map(m => m.content)).toEqual(['kept open'])
    expect(openStreamsOn(5).map(s => s.url)).toEqual(['/api/conversations/5/stream?caughtUp=true'])
    await vi.waitFor(() => expect(useRouter().currentRoute.value.query.conversation).toBe('5'))
  })

  it('New Chat clicked as a conversation\'s address change lands stays a new chat', async () => {
    serveConversation(5, [row(1, 'user', 'left behind')])
    serveConversation(6, [row(1, 'user', 'first')])
    serveQueue(5)
    serveQueue(6)
    const { component } = await openConversation(6)
    await vi.waitFor(() => expect(useRouter().currentRoute.value.query.conversation).toBe('6'))
    let clicked: Promise<void> | undefined
    onTestFinished(useRouter().afterEach((to) => {
      if (to.query.conversation === '5' && !clicked) clicked = component.find('button[title="New conversation"]').trigger('click')
    }))

    await vmOf(component).loadConversation(5)
    await vi.waitFor(() => expect(clicked).toBeDefined())
    await clicked
    await flushPromises()

    await vi.waitFor(() => expect(useRouter().currentRoute.value.query.conversation).toBeUndefined())
    await flushPromises()
    expect(vmOf(component).messages).toEqual([])
    expect(openStreamsOn(5)).toEqual([])
  })
})

describe('Chat page — a long tool-only turn (JF-208)', () => {
  const at = (i: number) => new Date(Date.UTC(2026, 11, 9, 10, 0, 0) + i * 1000).toISOString()
  const ROUNDS = 137

  it('fetches no rows for any round of a 275-row tool-only turn, and reads the saved rows once at its end', async () => {
    const rows: Row[] = [{ id: 1, role: 'user', content: `run it ${ROUNDS} times`, createdAt: at(0) }]
    const asked = serveConversation(5, rows)
    serveQueue(5, { busy: true, stoppable: true })
    const { component, stream } = await openConversation(5)
    stream.send({ type: 'init', conversationId: 5 })
    await vi.waitFor(() => expect(progressLine(component).exists()).toBe(true))
    for (let i = 0; i < 5; i++) await flushPromises()
    const reads = asked.length

    for (let r = 0; r < ROUNDS; r++) {
      const callId = `call_${r}`
      // As the server saves a round before its frame goes out: the call's row, then its result's.
      rows.push(
        { id: 2 + 2 * r, role: 'assistant', content: null, createdAt: at(1 + 2 * r),
          toolCalls: [{ id: callId, type: 'function', function: { name: 'exec', arguments: '{}' } }] },
        { id: 3 + 2 * r, role: 'tool', content: `${callId} done`, createdAt: at(2 + 2 * r), toolResults: callId })
      stream.send({ type: 'tool_call', id: callId, name: 'exec', arguments: '{}', resultText: `${callId} done` })
      await flushPromises()
    }
    for (let i = 0; i < 5; i++) await flushPromises()

    expect(rows).toHaveLength(275)
    expect(asked).toHaveLength(reads)
    expect(component.findAll('button[title$="tool calls"]').map(b => b.text().replace(/\s+/g, ' ').trim()))
      .toEqual([`${ROUNDS} tool calls`])

    rows.push({ id: 276, role: 'assistant', content: 'All runs are done.', createdAt: at(276) })
    setQueue(5, { busy: false })
    stream.send({ type: 'complete', content: 'All runs are done.' })

    await vi.waitFor(() => expect(vmOf(component).messages.at(-1)?.id).toBe(276))
    // No reply is shown yet, so the read starts before the oldest row shown.
    expect(asked.slice(reads)).toEqual([{ after: '0', limit: '500' }])
    expect(component.findAll('button[title$="tool calls"]').map(b => b.text().replace(/\s+/g, ' ').trim()))
      .toEqual([`${ROUNDS} tool calls`])
    expect(times(component, 'All runs are done.')).toBe(1)
  })
})
