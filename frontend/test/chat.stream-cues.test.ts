import { describe, it, expect, vi, beforeEach, afterEach, afterAll } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { enableAutoUnmount, flushPromises, type VueWrapper } from '@vue/test-utils'
import { setResponseStatus } from 'h3'
import { defineComponent, h, ref } from 'vue'
import Chat from '~/pages/chat.vue'
import { useChatQueue, type UseChatQueue } from '~/composables/useChatQueue'
import { serveConversation } from './conversation-endpoint'
import { fakeConversationStreams, serveTurnStart, streamOn, type FakeEventSource } from './conversation-stream'
import { until } from './until'

// The SSE bus is mocked: what a test checks here reaches the page on the conversation stream alone (JF-208).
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

enableAutoUnmount(afterEach)
// A page's last reads can land after the file's environment closes, which vitest reports as a teardown error.
afterAll(() => {
  for (const level of ['error', 'warn', 'log'] as const) vi.spyOn(console, level).mockImplementation(() => {})
})

interface Row { id: number, role: string, content: string, createdAt: string }

function row(id: number, role: string, content: string): Row {
  return { id, role, content, createdAt: `2026-11-06T10:00:0${id}Z` }
}

/** The busy flag GET /api/conversations/{id}/queue answers per conversation, and how often each was read. */
let busy: Record<number, boolean>
let queueReads: Record<number, number>

function serveQueue(convoId: number, answer?: () => Promise<{ busy: boolean, queueSize: number }>) {
  registerEndpoint(`/api/conversations/${convoId}/queue`, () => {
    queueReads[convoId] = (queueReads[convoId] ?? 0) + 1
    return answer ? answer() : { busy: busy[convoId] === true, queueSize: 0 }
  })
}

beforeEach(() => {
  fakeConversationStreams()
  bus.handlers.length = 0
  bus.openHandlers.length = 0
  busy = {}
  queueReads = {}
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
  registerEndpoint('/api/mcp-servers/elicitations', () => [])
})

afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  vi.useRealTimers()
})

type ChatVm = { loadConversation: (id: number) => Promise<void> }

function vmOf(component: VueWrapper) {
  return component.vm as unknown as ChatVm
}

async function openConversation(convoId: number) {
  const component = await mountSuspended(Chat)
  await flushPromises()
  await vmOf(component).loadConversation(convoId)
  await flushPromises()
  return component
}

function announcer(component: VueWrapper) {
  return component.find('[data-testid="chat-progress-announcer"]')
}

function streamingProgress(component: VueWrapper) {
  return component.find('[data-testid="stream-progress"]')
}

function queuedTexts(component: VueWrapper) {
  return component.findAll('[data-testid="queued-message"]').map(r => r.find('.rounded-2xl').text())
}

describe('Chat page — what the conversation stream cues', () => {
  it('shows a busy conversation\'s turn once the stream begins it, and no line of its own before', async () => {
    serveConversation(5, [row(1, 'user', 'find the report')])
    busy[5] = true
    serveQueue(5)
    const component = await openConversation(5)
    await vi.waitFor(() => expect(queueReads[5]).toBe(1))
    for (let i = 0; i < 5; i++) await flushPromises()
    expect(streamingProgress(component).exists()).toBe(false)
    expect(announcer(component).text()).toBe('')

    const stream = streamOn(5)
    stream.send({ type: 'init', conversationId: 5 })
    stream.send({ type: 'token', content: 'Looking' })

    await vi.waitFor(() => expect(streamingProgress(component).exists()).toBe(true))
    expect(announcer(component).text()).toBe('Generating…')
  })

  it('says nothing while the open conversation is idle, or when its queue cannot be read', async () => {
    serveConversation(5, [row(1, 'user', 'hello')])
    serveQueue(5)
    const idle = await openConversation(5)
    expect(queueReads[5]).toBe(1)
    expect(streamingProgress(idle).exists()).toBe(false)
    expect(announcer(idle).text()).toBe('')
    idle.unmount()

    serveConversation(6, [row(1, 'user', 'hello')])
    registerEndpoint('/api/conversations/6/queue', (event) => {
      setResponseStatus(event, 500)
      return { error: 'queue unavailable' }
    })
    const unreadable = await openConversation(6)
    expect(streamingProgress(unreadable).exists()).toBe(false)
    expect(announcer(unreadable).text()).toBe('')
  })

  it('renders the rows a rows cue says were saved while no turn runs, with one read', async () => {
    const rows = [row(1, 'user', 'find the report')]
    const asked = serveConversation(5, rows)
    serveQueue(5)
    const component = await openConversation(5)
    const reads = asked.length

    rows.push(row(2, 'assistant', 'The report is ready.'))
    streamOn(5).cue('rows')

    await vi.waitFor(() => expect(component.text()).toContain('The report is ready.'))
    // No reply here is a minute old, so the read starts before the oldest row shown.
    expect(asked.slice(reads)).toEqual([{ after: '0', limit: '500' }])
    expect(component.text().split('The report is ready.')).toHaveLength(2)
  })

  it('shows a row once however many rows cues announce it', async () => {
    const rows = [row(1, 'user', 'hello')]
    serveConversation(5, rows)
    serveQueue(5)
    const component = await openConversation(5)

    rows.push(row(2, 'assistant', 'No provider is configured for this agent.'))
    streamOn(5).cue('rows')
    streamOn(5).cue('rows')

    await vi.waitFor(() => expect(component.text()).toContain('No provider is configured for this agent.'))
    for (let i = 0; i < 5; i++) await flushPromises()
    expect(component.text().split('No provider is configured for this agent.')).toHaveLength(2)
  })

  it('reads once more after the merge in flight, however many rows cues arrive meanwhile', async () => {
    const rows = [row(1, 'user', 'import the sheet')]
    let gate: Promise<void> | undefined
    const asked = serveConversation(5, rows, () => gate)
    serveQueue(5)
    const component = await openConversation(5)
    const reads = asked.length
    let release!: () => void
    gate = new Promise((resolve) => {
      release = resolve
    })

    rows.push(row(2, 'assistant', 'Read 40 rows.'))
    streamOn(5).cue('rows')
    await vi.waitFor(() => expect(asked).toHaveLength(reads + 1))
    rows.push(row(3, 'assistant', 'Wrote 40 rows.'))
    for (let i = 0; i < 4; i++) streamOn(5).cue('rows')
    gate = undefined
    release()

    await vi.waitFor(() => expect(component.text()).toContain('Wrote 40 rows.'))
    for (let i = 0; i < 5; i++) await flushPromises()
    expect(asked.slice(reads)).toEqual([{ after: '0', limit: '500' }, { after: '0', limit: '500' }])
    expect(component.text().split('Read 40 rows.')).toHaveLength(2)
    expect(component.text().split('Wrote 40 rows.')).toHaveLength(2)
  })

  // AC: a row already shown shows an attachment the server marks deleted as deleted, at a read that covers the row.
  it('shows a picture on a row already shown as deleted once a rows cue reads that row again', async () => {
    const picture = { uuid: 'pic-1', originalFilename: 'chart.png', mimeType: 'image/png', sizeBytes: 10, kind: 'IMAGE', generated: true }
    const rows: Array<Row & { attachments?: unknown[] }> = [
      row(1, 'user', 'draw the chart'),
      { ...row(2, 'assistant', 'Here is the chart.'), attachments: [picture] },
    ]
    serveConversation(5, rows)
    serveQueue(5)
    const component = await openConversation(5)
    await vi.waitFor(() => expect(component.text()).toContain('chart.png'))
    expect(component.text()).not.toContain('deleted from workspace')

    rows[1] = { ...rows[1]!, attachments: [{ ...picture, deleted: true }] }
    rows.push(row(3, 'assistant', 'The chart is saved.'))
    streamOn(5).cue('rows')

    await vi.waitFor(() => expect(component.text()).toContain('deleted from workspace'))
    expect(component.text().split('chart.png')).toHaveLength(2)
  })

  it('fetches nothing on a rows cue while a turn streams, and shows the cued row once the turn ends', async () => {
    const rows = [row(1, 'user', 'earlier')]
    const asked = serveConversation(5, rows)
    serveQueue(5)
    const component = await openConversation(5)
    const stream = streamOn(5)
    rows.push(row(2, 'user', 'the next question'))
    stream.send({ type: 'init', conversationId: 5 })
    stream.send({ type: 'token', content: 'Work' })
    await vi.waitFor(() => expect(component.text()).toContain('the next question'))
    for (let i = 0; i < 5; i++) await flushPromises()
    const reads = asked.length

    rows.push(row(3, 'system', 'A background task finished.'))
    stream.cue('rows')
    for (let i = 0; i < 5; i++) await flushPromises()
    expect(asked).toHaveLength(reads)

    rows.push(row(4, 'assistant', 'Working on it is done.'))
    stream.send({ type: 'complete', content: 'Working on it is done.' })
    await vi.waitFor(() => expect(component.text()).toContain('A background task finished.'))
    expect(component.text().split('Working on it is done.')).toHaveLength(2)
  })

  it('renders the rows saved while the conversation stream was away once it reopens', async () => {
    const rows = [row(1, 'user', 'hello')]
    serveConversation(5, rows)
    serveQueue(5)
    const component = await openConversation(5)

    rows.push(row(2, 'assistant', 'Written during the outage.'))
    streamOn(5).open()

    await vi.waitFor(() => expect(component.text()).toContain('Written during the outage.'))
    expect(queueReads[5]).toBe(2)
  })

  it('reads the queue once for each queue cue', async () => {
    serveConversation(5, [row(1, 'user', 'hello')])
    serveQueue(5)
    await openConversation(5)
    expect(queueReads[5]).toBe(1)

    streamOn(5).cue('queue')
    await vi.waitFor(() => expect(queueReads[5]).toBe(2))
    streamOn(5).cue('queue')
    await vi.waitFor(() => expect(queueReads[5]).toBe(3))
  })

  it('drops a queue read that lands after the operator switched conversations', async () => {
    serveConversation(5, [row(1, 'user', 'first conversation')])
    serveConversation(6, [row(1, 'user', 'second conversation')])
    let answer!: (status: { busy: boolean, queueSize: number }) => void
    serveQueue(5, () => new Promise((resolve) => {
      answer = resolve
    }))
    serveQueue(6)
    const component = await openConversation(5)
    await vi.waitFor(() => expect(answer).toBeTypeOf('function'))

    await vmOf(component).loadConversation(6)
    await flushPromises()
    const firstQueue = { busy: true, queueSize: 1, stoppable: true,
      pending: [{ text: 'queued in the first', attachmentNames: [], position: 1 }] }
    answer(firstQueue)
    await until(() => component.text().includes('second conversation') && queueReads[6] === 1)
    for (let i = 0; i < 5; i++) await flushPromises()

    expect(component.text()).toContain('second conversation')
    expect(queueReads[6]).toBe(1)
    expect(queuedTexts(component)).toEqual([])
    expect(component.find('[data-testid="chat-stop"]').exists()).toBe(false)
  })
})

describe('Chat page — a message another tab queues', () => {
  it('shows it as a Queued row as soon as the queue cue the queueing sends arrives, and Stop, which keeps it, says only Stop generating', async () => {
    serveConversation(5, [row(1, 'user', 'long job')])
    let status: Record<string, unknown> = { busy: true, queueSize: 0, stoppable: true, stopDropsQueue: false, pending: [] }
    serveQueue(5, async () => structuredClone(status) as { busy: boolean, queueSize: number })
    const component = await openConversation(5)
    const stream = streamOn(5)
    stream.open()
    stream.send({ type: 'init', conversationId: 5 })
    const stop = () => component.find('[data-testid="chat-stop"]')
    await vi.waitFor(() => expect(stop().attributes('title')).toBe('Stop generating'))
    const reads = queueReads[5]!

    status = { ...status, queueSize: 1, pending: [{ text: 'sent from tab A', attachmentNames: [], position: 1 }] }
    streamOn(5).cue('queue')

    await vi.waitFor(() => expect(queuedTexts(component)).toEqual(['sent from tab A']))
    expect(queueReads[5]).toBe(reads + 1)
    expect(stop().attributes('title')).toBe('Stop generating')
    expect(stop().text()).toBe('')
  })

  it('reads a queue that does not say what Stop does as one Stop keeps', async () => {
    serveConversation(5, [row(1, 'user', 'long job')])
    serveQueue(5, async () => ({ busy: true, queueSize: 1, stoppable: true,
      pending: [{ text: 'sent from tab A', attachmentNames: [], position: 1 }] }))
    const component = await openConversation(5)
    const stream = streamOn(5)
    stream.open()
    stream.send({ type: 'init', conversationId: 5 })
    const stop = () => component.find('[data-testid="chat-stop"]')

    await vi.waitFor(() => expect(queuedTexts(component)).toEqual(['sent from tab A']))
    await vi.waitFor(() => expect(stop().exists()).toBe(true))
    expect(stop().attributes('aria-label')).toBe('Stop generating')
    expect(stop().text()).toBe('')
  })

  /** Conversation 5 with its turn streaming and two messages Queued behind it; `status` is what the queue answers. */
  async function streamingWithTwoQueued() {
    serveConversation(5, [row(1, 'user', 'long job')])
    const queue = { status: { busy: true, queueSize: 2, stoppable: true, stopDropsQueue: false, clears: 0, pending: [
      { text: 'second', attachmentNames: [], position: 1 },
      { text: 'third', attachmentNames: [], position: 2 },
    ] } as Record<string, unknown> }
    serveQueue(5, async () => structuredClone(queue.status) as { busy: boolean, queueSize: number })
    const component = await openConversation(5)
    const stream = streamOn(5)
    stream.open()
    stream.send({ type: 'init', conversationId: 5 })
    stream.send({ type: 'token', content: 'Half an answer' })
    // The init hides Stop until a read after it, the one the turn makes once its rows are in, says it may stop.
    await vi.waitFor(() => expect(component.find('[data-testid="chat-stop"]').exists()).toBe(true))
    await vi.waitFor(() => expect(queuedTexts(component)).toEqual(['second', 'third']))
    return { component, queue }
  }

  it('empties its Queued rows at once when a /queue clear drops them, while the turn streams on', async () => {
    const { component, queue } = await streamingWithTwoQueued()

    queue.status = { ...queue.status, queueSize: 0, pending: [], clears: 1 }
    streamOn(5).cue('queue')

    await vi.waitFor(() => expect(queuedTexts(component)).toEqual([]))
    expect(streamingProgress(component).exists()).toBe(true)
  })

  it('holds its Queued rows through a read that lists none while no clear has dropped them, as when a turn takes one', async () => {
    const { component, queue } = await streamingWithTwoQueued()
    const reads = queueReads[5]!

    queue.status = { ...queue.status, queueSize: 0, pending: [] }
    streamOn(5).cue('queue')

    await vi.waitFor(() => expect(queueReads[5]).toBe(reads + 1))
    for (let i = 0; i < 5; i++) await flushPromises()
    expect(queuedTexts(component)).toEqual(['second', 'third'])
  })

  it('holds its last Queued row through a hand-over after a clear, as it does before one', async () => {
    const { component, queue } = await streamingWithTwoQueued()
    queue.status = { ...queue.status, queueSize: 1, pending: [{ text: 'third', attachmentNames: [], position: 1 }],
      clears: 1 }
    streamOn(5).cue('queue')
    await vi.waitFor(() => expect(queuedTexts(component)).toEqual(['third']))
    const reads = queueReads[5]!

    queue.status = { ...queue.status, queueSize: 0, pending: [] }
    streamOn(5).cue('queue')

    await vi.waitFor(() => expect(queueReads[5]).toBe(reads + 1))
    for (let i = 0; i < 5; i++) await flushPromises()
    expect(queuedTexts(component)).toEqual(['third'])
  })

  it('typed /queue clear: the command answers, and the queue cue its clear sends empties the Queued rows', async () => {
    const bodies = serveTurnStart(() => ({ status: 'command', conversationId: 5, content: 'Dropped 2 waiting messages.',
      saved: false }))
    const { component, queue } = await streamingWithTwoQueued()

    await component.find<HTMLTextAreaElement>('textarea').setValue('/queue clear')
    await component.find('form').trigger('submit.prevent')
    await vi.waitFor(() => expect(component.text()).toContain('Dropped 2 waiting messages.'))
    queue.status = { ...queue.status, queueSize: 0, pending: [], clears: 1 }
    streamOn(5).cue('queue')

    await vi.waitFor(() => expect(queuedTexts(component)).toEqual([]))
    expect(bodies.map(b => b.message)).toEqual(['/queue clear'])
    expect(streamingProgress(component).exists()).toBe(true)
  })

  it('counts it on a voice conversation\'s Stop, which drops it', async () => {
    serveConversation(5, [row(1, 'user', 'long job')])
    let status: Record<string, unknown> = { busy: true, queueSize: 0, stoppable: true, stopDropsQueue: true, pending: [] }
    serveQueue(5, async () => structuredClone(status) as { busy: boolean, queueSize: number })
    const component = await openConversation(5)
    const stream = streamOn(5)
    stream.open()
    stream.send({ type: 'init', conversationId: 5 })
    const stop = () => component.find('[data-testid="chat-stop"]')
    await vi.waitFor(() => expect(stop().attributes('title')).toBe('Stop generating'))

    status = { ...status, queueSize: 1, pending: [{ text: 'said while it answered', attachmentNames: [], position: 1 }] }
    streamOn(5).cue('queue')

    await vi.waitFor(() => expect(stop().text()).toBe('Stop and drop 1 queued'))
  })
})

describe('Chat page — a send the server queues', () => {
  /** Sends `typed`, quoting `quote` when given, and lets a queue read list `listed` before the answer queues it. */
  async function readBeforeAnswer(typed: string, listed: string, quote?: string) {
    serveConversation(5, [row(1, 'user', 'long job')])
    let status: Record<string, unknown> = { busy: true, queueSize: 0, stoppable: true, pending: [] }
    serveQueue(5, async () => structuredClone(status) as { busy: boolean, queueSize: number })
    let answer!: () => void
    const answered = new Promise<void>((resolve) => {
      answer = resolve
    })
    serveTurnStart(async () => {
      await answered
      return { status: 'queued', conversationId: 5, position: 1 }
    })
    const component = await openConversation(5)
    if (quote) {
      await component.find('[data-testid="reply-message"]').trigger('click')
      expect(component.find('[data-testid="reply-quote"]').text()).toContain(quote)
    }
    await component.find<HTMLTextAreaElement>('textarea').setValue(typed)
    await component.find('form').trigger('submit.prevent')

    status = { ...status, queueSize: 1, pending: [{ id: 61, text: listed, attachmentNames: [], position: 1 }] }
    streamOn(5).cue('queue')
    const rows = () => component.findAll('[data-testid="queued-message"]').map(r => r.find('.rounded-2xl').text())
    await vi.waitFor(() => expect(rows()).toHaveLength(1))
    answer()
    await until(() => announcer(component).text() === 'Queued, position 1')
    return rows()
  }

  it('shows one Queued row when a queue read listed the message before the send\'s answer arrived', async () => {
    expect(await readBeforeAnswer('and then this', 'and then this')).toEqual(['and then this'])
  })

  it('shows one Queued row for a quoted reply a read listed with its quote before the answer arrived', async () => {
    const rows = await readBeforeAnswer('about that', '[Replying to your message]\n> long job\n\nabout that', 'long job')
    expect(rows).toEqual(['Replying to your messagelong jobabout that'])
  })
})

describe('the queue read\'s hold on a message its turn took', () => {
  async function mountQueue(streamUp: boolean) {
    const pending = [{ text: 'and then this', attachmentNames: [], position: 1 }]
    let status: Record<string, unknown> = { busy: true, queueSize: 1, stoppable: true, pending }
    serveQueue(5, async () => structuredClone(status) as { busy: boolean, queueSize: number })
    let api!: UseChatQueue
    await mountSuspended(defineComponent({
      setup() {
        api = useChatQueue({ selectedConvoId: ref(5), streaming: ref(false), streamUp: ref(streamUp) })
        return () => h('div')
      },
    }))
    await vi.waitFor(() => expect(api.pending.value).toHaveLength(1))
    // Its turn takes it from the queue; the conversation stays busy with that turn.
    status = { ...status, queueSize: 0, pending: [] }
    return api
  }

  it('keeps the row while the stream is up, for the turn\'s init to replace with its saved row', async () => {
    const api = await mountQueue(true)
    await api.readQueue()
    expect(api.pending.value.map(p => p.text)).toEqual(['and then this'])
    await api.readQueue({ init: true })
    expect(api.pending.value).toEqual([])
  })

  it('drops the row at once while the stream is down, when no init will come', async () => {
    const api = await mountQueue(false)
    await api.readQueue()
    expect(api.pending.value).toEqual([])
  })
})

describe('the answered requests a read lists (JF-689)', () => {
  const answered = [{ id: 81, text: 'Summarize', attachmentNames: [], answeredAt: '2026-12-05T07:31:10Z' }]
  let status: Record<string, unknown>

  async function mountReader() {
    serveQueue(5, async () => structuredClone(status) as { busy: boolean, queueSize: number })
    let api!: UseChatQueue
    await mountSuspended(defineComponent({
      setup() {
        api = useChatQueue({ selectedConvoId: ref(5), streaming: ref(false) })
        return () => h('div')
      },
    }))
    await vi.waitFor(() => expect(api.answered.value).toEqual(answered))
    return api
  }

  it('reads the queue again once their time is up, which nothing else cues, and drops them as that read says', async () => {
    status = { busy: false, queueSize: 0, pending: [], answered, answeredClearsInMs: 200, alwaysInterrupt: true }
    const api = await mountReader()
    expect(api.alwaysInterrupt.value).toBe(true)
    const reads = queueReads[5]
    status = { ...status, answered: [], answeredClearsInMs: null }

    await vi.waitFor(() => expect(api.answered.value).toEqual([]), { timeout: 3000 })
    expect(queueReads[5]).toBe(reads! + 1)
  })

  it('waits out the time the server says is left, whatever the browser clock reads, rather than polling', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
    // An hour ahead of the server's clock, whose answeredAt above is 07:31.
    vi.setSystemTime(new Date('2026-12-05T08:40:00Z'))
    status = { busy: false, queueSize: 0, pending: [], answered, answeredClearsInMs: 600_000 }
    const api = await mountReader()
    const reads = queueReads[5]!

    await vi.advanceTimersByTimeAsync(600_000)
    expect(queueReads[5]).toBe(reads)
    status = { ...status, answered: [], answeredClearsInMs: null }
    await vi.advanceTimersByTimeAsync(1_000)

    await vi.waitFor(() => expect(api.answered.value).toEqual([]))
    expect(queueReads[5]).toBe(reads + 1)
  })
})

describe('Chat page — the turns the conversation stream reports', () => {
  /** Sends a message the server starts in conversation `convoId`, saving it to `rows` first, and opens its turn on the stream. */
  async function sendAndStart(component: VueWrapper, convoId: number, rows: Row[]): Promise<FakeEventSource> {
    serveTurnStart(() => {
      rows.push(row(2, 'user', 'hello'))
      return { status: 'started', conversationId: convoId }
    })
    await component.find<HTMLTextAreaElement>('textarea').setValue('hello')
    await component.find('form').trigger('submit.prevent')
    const stream = streamOn(convoId)
    stream.send({ type: 'init', conversationId: convoId })
    stream.send({ type: 'token', content: 'Hel' })
    await vi.waitFor(() => expect(component.find('[data-testid="stream-progress"]').exists()).toBe(true))
    return stream
  }

  it('reads the queue on a queue cue during a turn the stream reports, keeps its progress, and says nothing once it ends', async () => {
    const rows = [row(1, 'user', 'earlier')]
    serveConversation(5, rows)
    serveQueue(5)
    const component = await openConversation(5)
    const stream = await sendAndStart(component, 5, rows)
    const reads = queueReads[5]!

    busy[5] = true
    stream.cue('queue')
    await vi.waitFor(() => expect(queueReads[5]).toBe(reads + 1))
    for (let i = 0; i < 5; i++) await flushPromises()
    expect(streamingProgress(component).exists()).toBe(true)
    expect(announcer(component).text()).toBe('Generating…')

    busy[5] = false
    stream.send({ type: 'complete', content: 'Hello' })
    await vi.waitFor(() => expect(streamingProgress(component).exists()).toBe(false))
    for (let i = 0; i < 5; i++) await flushPromises()
    expect(announcer(component).text()).toBe('')
  })

  it('shows nothing from a turn\'s end until the queued message\'s init, then the turn the stream begins', async () => {
    const rows = [row(1, 'user', 'earlier')]
    serveConversation(5, rows)
    serveQueue(5)
    const component = await openConversation(5)
    const stream = await sendAndStart(component, 5, rows)

    busy[5] = true
    rows.push(row(3, 'assistant', 'Hello'))
    stream.send({ type: 'complete', content: 'Hello' })
    await vi.waitFor(() => expect(streamingProgress(component).exists()).toBe(false))
    for (let i = 0; i < 5; i++) await flushPromises()
    expect(announcer(component).text()).toBe('')

    rows.push(row(4, 'user', 'the queued follow-up'))
    stream.send({ type: 'init', conversationId: 5 })
    await vi.waitFor(() => expect(streamingProgress(component).exists()).toBe(true))
    await vi.waitFor(() => expect(component.text()).toContain('the queued follow-up'))
    expect(component.text().split('hello')).toHaveLength(2)
  })
})

// A subagent run inline in a conversation nothing owns saves its rounds with no turn on the stream, cueing each (JF-208).
describe('Chat page — tool calls rows cues bring in', () => {
  type ToolRow = { id: number, role: string, content: string | null, createdAt: string, reasoning?: string, toolCalls?: unknown[], toolResults?: string }

  const at = (id: number) => `2026-11-06T10:00:${String(id).padStart(2, '0')}Z`

  function said(id: number, role: string, content: string): ToolRow {
    return { id, role, content, createdAt: at(id) }
  }

  /** The assistant row a round saves first, carrying the call. */
  function callRow(id: number, callId: string): ToolRow {
    return { id, role: 'assistant', content: null, createdAt: at(id),
      toolCalls: [{ id: callId, type: 'function', function: { name: 'exec', arguments: `{"command":"run ${callId}"}` } }] }
  }

  /** The tool row that saves the call's result. */
  function resultRow(id: number, callId: string): ToolRow {
    return { id, role: 'tool', content: `${callId} done`, createdAt: at(id), toolResults: callId }
  }

  /** One saved round: the call, then its result. */
  function round(id: number, callId: string): ToolRow[] {
    return [callRow(id, callId), resultRow(id + 1, callId)]
  }

  /** The tool-calls blocks the page shows, oldest first, each as its header text and whether it is open. */
  function blocks(component: VueWrapper) {
    return component.findAll('button[title$="tool calls"]').map(b =>
      `${b.text().replace(/\s+/g, ' ').trim()}, ${b.attributes('title') === 'Collapse tool calls' ? 'open' : 'closed'}`)
  }

  /** The results of the calls shown expanded, oldest first. */
  function openResults(component: VueWrapper) {
    return component.findAll('pre').map(p => p.text())
  }

  async function openWith(rows: ToolRow[]) {
    serveConversation(5, rows)
    serveQueue(5)
    return openConversation(5)
  }

  function commit(rows: ToolRow[], ...added: ToolRow[]) {
    rows.push(...added)
    streamOn(5).cue('rows')
  }

  function finish(rows: ToolRow[], reply: ToolRow) {
    commit(rows, reply)
  }

  it('shows each call once, on one collapsed block that grows, and the block a reload shows once the reply lands', async () => {
    const rows = [said(1, 'user', 'run it three times')]
    const component = await openWith(rows)

    commit(rows, ...round(2, 'call_a'))
    await vi.waitFor(() => expect(blocks(component)).toEqual(['1 tool call, closed']))
    commit(rows, ...round(4, 'call_b'))
    await vi.waitFor(() => expect(blocks(component)).toEqual(['2 tool calls, closed']))
    commit(rows, ...round(6, 'call_c'))
    await vi.waitFor(() => expect(blocks(component)).toEqual(['3 tool calls, closed']))

    finish(rows, said(8, 'assistant', 'All three runs are done.'))
    await vi.waitFor(() => expect(component.text()).toContain('All three runs are done.'))
    expect(blocks(component)).toEqual(['3 tool calls, closed'])
    component.unmount()

    const reloaded = await openConversation(5)
    expect(blocks(reloaded)).toEqual(['3 tool calls, closed'])
  })

  it('keeps a block the operator opened open on the row that takes its calls, through a round and the reply', async () => {
    const rows = [said(1, 'user', 'run it twice'), ...round(2, 'call_a')]
    const component = await openWith(rows)
    await component.find('button[title="Expand tool calls"]').trigger('click')
    await vi.waitFor(() => expect(blocks(component)).toEqual(['1 tool call, open']))

    commit(rows, ...round(4, 'call_b'))
    await vi.waitFor(() => expect(blocks(component)).toEqual(['2 tool calls, open']))

    finish(rows, said(6, 'assistant', 'Both runs are done.'))
    await vi.waitFor(() => expect(component.text()).toContain('Both runs are done.'))
    expect(blocks(component)).toEqual(['2 tool calls, open'])
  })

  it('keeps each call open or closed as the operator left it when its block moves', async () => {
    const rows = [said(1, 'user', 'run it three times'), ...round(2, 'call_a'), ...round(4, 'call_b')]
    const component = await openWith(rows)
    await component.find('button[title="Expand tool calls"]').trigger('click')
    await vi.waitFor(() => expect(openResults(component)).toEqual(['call_b done']))
    await component.find('button[title="Expand this call"]').trigger('click')
    await vi.waitFor(() => expect(openResults(component)).toEqual(['call_a done', 'call_b done']))
    await component.findAll('button[title="Collapse this call"]')[1]!.trigger('click')
    await vi.waitFor(() => expect(openResults(component)).toEqual(['call_a done']))

    commit(rows, ...round(6, 'call_c'))
    await vi.waitFor(() => expect(blocks(component)).toEqual(['3 tool calls, open']))
    expect(openResults(component)).toEqual(['call_a done', 'call_c done'])
  })

  it('opens no new block for a block the operator opened on an earlier reply', async () => {
    const rows = [
      said(1, 'user', 'run it'), ...round(2, 'call_a'), said(4, 'assistant', 'The run is done.'),
      said(5, 'user', 'run it again'),
    ]
    const component = await openWith(rows)
    await component.find('button[title="Expand tool calls"]').trigger('click')
    await vi.waitFor(() => expect(blocks(component)).toEqual(['1 tool call, open']))

    commit(rows, ...round(6, 'call_b'))
    await vi.waitFor(() => expect(blocks(component)).toEqual(['1 tool call, open', '1 tool call, closed']))
  })

  it('shows a call\'s result when it commits after the call', async () => {
    const rows = [said(1, 'user', 'run it'), callRow(2, 'call_a')]
    const component = await openWith(rows)
    await component.find('button[title="Expand tool calls"]').trigger('click')
    await vi.waitFor(() => expect(blocks(component)).toEqual(['1 tool call, open']))
    expect(openResults(component)).toEqual([])

    commit(rows, resultRow(3, 'call_a'))
    await vi.waitFor(() => expect(openResults(component)).toEqual(['call_a done']))
    expect(blocks(component)).toEqual(['1 tool call, open'])
  })

  it('keeps a reasoning card the operator opened open across a merge', async () => {
    const rows = [said(1, 'user', 'run it'), { ...said(2, 'assistant', 'Starting on it.'), reasoning: 'Plan the run first.' }]
    const component = await openWith(rows)
    await component.find('button[title="Expand reasoning"]').trigger('click')
    await vi.waitFor(() => expect(component.find('[data-reasoning-body]').exists()).toBe(true))

    commit(rows, ...round(3, 'call_a'))
    await vi.waitFor(() => expect(blocks(component)).toEqual(['1 tool call, closed']))
    expect(component.find('button[title="Collapse reasoning"]').exists()).toBe(true)
    expect(component.find('[data-reasoning-body]').text()).toBe('Plan the run first.')
  })
})
