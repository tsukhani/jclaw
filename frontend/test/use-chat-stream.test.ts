import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h, ref, shallowRef } from 'vue'
import type { ChecklistItem, Message } from '~/types/api'
import type { ConversationQueueStatus } from '~/composables/useChatQueue'
import { useChatStream, type UseChatStream, type UseChatStreamDeps } from '~/composables/useChatStream'
import ChatToolCalls from '~/components/chat/ChatToolCalls.vue'
import { fakeConversationStreams, FakeEventSource, openStreamsOn, serveTurnStart, streamOn } from './conversation-stream'

// The SSE bus is mocked so a test can reconnect it and deliver the server's events.
const bus = vi.hoisted(() => ({
  openHandlers: [] as Array<() => void>,
  handlers: [] as Array<{ type: string, handler: (data: unknown) => void }>,
}))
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

beforeEach(() => {
  fakeConversationStreams()
  bus.openHandlers.length = 0
  bus.handlers.length = 0
})

afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

const BUSY: ConversationQueueStatus = { busy: true, queueSize: 0, stoppable: true, pending: [] }
const IDLE: ConversationQueueStatus = { busy: false, queueSize: 0, stoppable: false, pending: [] }

function makeDeps(over: Partial<UseChatStreamDeps> = {}) {
  const messages = shallowRef<Message[]>([])
  const base: UseChatStreamDeps = {
    messages,
    selectedConvoId: ref<number | null>(null),
    subagentTranscript: ref(null),
    selectedAgentId: ref<number | null>(1),
    streaming: ref(false),
    streamReasoning: ref(''),
    followedConvoId: ref<number | null>(null),
    input: ref(''),
    chatInput: ref(null),
    attachedFiles: ref([]),
    attachError: ref<string | null>(null),
    attachmentPreviews: ref(new Map()),
    uploadAttachments: vi.fn(async () => []),
    scrollToBottom: vi.fn(),
    focusInput: vi.fn(),
    imageGenTurnKey: ref<string | null>(null),
    startImageProgressPolling: vi.fn(),
    browserSetupTurnKey: ref<string | null>(null),
    startBrowserSetupPolling: vi.fn(),
    startVideoPolling: vi.fn(),
    mergeSavedRows: vi.fn(async () => {}),
    readQueue: vi.fn(async () => BUSY),
    showQueued: vi.fn(),
    refreshConversations: vi.fn(),
    refreshAgents: vi.fn(),
    ...over,
  }
  return base
}

/** Deps open on conversation `id`, whose rows have loaded. */
function onConversation(id: number, over: Partial<UseChatStreamDeps> = {}) {
  return makeDeps({ selectedConvoId: ref<number | null>(id), followedConvoId: ref<number | null>(id), ...over })
}

async function mountStream(deps: UseChatStreamDeps) {
  let api!: UseChatStream
  const wrapper = await mountSuspended(
    defineComponent({
      setup() {
        api = useChatStream(deps)
        return () => h('div')
      },
    }),
  )
  return { wrapper, api }
}

async function send(api: UseChatStream, deps: UseChatStreamDeps, text: string) {
  deps.input.value = text
  await api.sendMessage()
  await flushPromises()
}

/** One whole turn on `stream`: init, the frames, then flushes. */
async function turn(stream: FakeEventSource, conversationId: number, ...frames: object[]) {
  stream.send({ type: 'init', conversationId, startedAt: '2026-11-07T10:00:00Z' })
  for (const f of frames) stream.send(f)
  await flushPromises()
}

const contents = (deps: UseChatStreamDeps) => deps.messages.value.map(m => [m.role, m.content])

describe('useChatStream', () => {
  describe('sendMessage guards', () => {
    it('does nothing in a read-only subagent transcript', async () => {
      const bodies = serveTurnStart(() => ({ status: 'started', conversationId: 42 }))
      const deps = makeDeps({ subagentTranscript: ref({ agentId: 9, agentName: 'x' }) })
      const { api } = await mountStream(deps)
      await send(api, deps, 'hi')
      expect(bodies).toEqual([])
      expect(deps.messages.value).toEqual([])
    })

    it('does nothing with no text and no attachments', async () => {
      const bodies = serveTurnStart(() => ({ status: 'started', conversationId: 42 }))
      const deps = makeDeps()
      const { api } = await mountStream(deps)
      await send(api, deps, '   ')
      expect(bodies).toEqual([])
    })
  })

  it('says the stream is replaying the running turn\'s past until the server\'s caught_up frame, which is no frame of the turn', async () => {
    vi.useFakeTimers()
    try {
      const streamReplaying = ref(false)
      const deps = onConversation(42, { streamReplaying })
      await mountStream(deps)
      const stream = streamOn(42)
      expect(streamReplaying.value).toBe(true)

      stream.send({ type: 'init', conversationId: 42, startedAt: '2026-11-07T10:00:00Z' }, '7')
      stream.send({ type: 'token', content: 'Hi ' }, '8')
      expect(streamReplaying.value).toBe(true)
      stream.send({ type: 'caught_up' }, '')
      stream.send({ type: 'complete', content: 'Hi back' }, '9')
      await flushPromises()

      expect(streamReplaying.value).toBe(false)
      expect(contents(deps)).toEqual([['assistant', 'Hi back']])

      // A reopen after a drop resumes from the last id: what it replays is what the drop missed, not the turn's past.
      stream.fail()
      await vi.advanceTimersByTimeAsync(5000)
      expect(openStreamsOn(42).map(s => s.url)).toEqual(['/api/conversations/42/stream?caughtUp=true&lastEventId=9'])
      expect(streamReplaying.value).toBe(false)
    }
    finally {
      vi.useRealTimers()
    }
  })

  it('sends through POST /api/chat/turn and renders the turn once, from the stream', async () => {
    const bodies = serveTurnStart(() => ({ status: 'started', conversationId: 42 }))
    const deps = onConversation(42)
    const { api } = await mountStream(deps)
    const stream = streamOn(42)
    expect(stream.url).toBe('/api/conversations/42/stream?caughtUp=true')

    await send(api, deps, 'hello there')
    expect(bodies).toEqual([{ agentId: 1, conversationId: 42, message: 'hello there', attachments: [] }])
    expect(contents(deps)).toEqual([['user', 'hello there']])
    expect(deps.streaming.value).toBe(false)
    expect(deps.input.value).toBe('')

    stream.send({ type: 'init', conversationId: 42, startedAt: '2026-11-07T10:00:00Z' })
    expect(deps.streaming.value).toBe(true)
    stream.send({ type: 'token', content: 'Hi ' })
    stream.send({ type: 'token', content: 'back' })
    stream.send({ type: 'complete', content: 'Hi back' })
    await flushPromises()

    expect(contents(deps)).toEqual([['user', 'hello there'], ['assistant', 'Hi back']])
    expect(deps.streaming.value).toBe(false)
    expect(deps.refreshConversations).toHaveBeenCalled()
    expect(deps.refreshAgents).toHaveBeenCalled()
  })

  it('takes the turn\'s start time from its init, for the progress timer', async () => {
    const deps = onConversation(42)
    const { api } = await mountStream(deps)
    streamOn(42).send({ type: 'init', conversationId: 42, startedAt: '2026-11-07T10:00:00Z' })
    expect(api.streamStartedAt.value).toBe(Date.parse('2026-11-07T10:00:00Z'))
    streamOn(42).send({ type: 'complete', content: 'done' })
    expect(api.streamStartedAt.value).toBeNull()
  })

  it('fetches the turn\'s saved rows on init before it reads the queue, so a drained message shows before its Queued row goes', async () => {
    const order: string[] = []
    const deps = onConversation(42, {
      mergeSavedRows: vi.fn(async () => {
        order.push('rows')
      }),
      readQueue: vi.fn(async (opts?: { init?: boolean }) => {
        order.push(opts?.init ? 'queue at init' : 'queue')
        return BUSY
      }),
    })
    await mountStream(deps)
    streamOn(42).send({ type: 'init', conversationId: 42 })
    await flushPromises()

    expect(order).toEqual(['rows', 'queue at init'])
    const [opts] = (deps.mergeSavedRows as ReturnType<typeof vi.fn>).mock.calls[0]! as [{ pairable: (m: Message) => boolean }]
    const bubble = deps.messages.value.at(-1)!
    expect(opts.pairable(bubble)).toBe(false)
    expect(opts.pairable({ role: 'user', content: 'drained', createdAt: '' })).toBe(true)
  })

  it('waits for its own send\'s answer before fetching rows on the init that answer started', async () => {
    let answer!: () => void
    const answered = new Promise<void>((resolve) => {
      answer = resolve
    })
    serveTurnStart(async () => {
      await answered
      return { status: 'started', conversationId: 42 }
    })
    const deps = onConversation(42)
    const { api } = await mountStream(deps)
    deps.input.value = 'hello'
    const sending = api.sendMessage()
    await flushPromises()

    streamOn(42).send({ type: 'init', conversationId: 42 })
    await flushPromises()
    expect(deps.mergeSavedRows).not.toHaveBeenCalled()

    answer()
    await sending
    await flushPromises()
    expect(deps.mergeSavedRows).toHaveBeenCalledTimes(1)
  })

  it('reconciles with the saved rows on the terminal frame, since every engine commits the reply before it', async () => {
    const deps = onConversation(42)
    await mountStream(deps)
    streamOn(42).send({ type: 'init', conversationId: 42 })
    await flushPromises()
    expect(deps.mergeSavedRows).toHaveBeenCalledTimes(1)

    streamOn(42).send({ type: 'complete', content: 'done' })
    expect(deps.mergeSavedRows).toHaveBeenCalledTimes(2)
    expect(deps.refreshConversations).toHaveBeenCalledTimes(1)
  })

  it('leaves the bubble open when a merge runs unpaired, the merge the turn before it started included', async () => {
    const deps = onConversation(42)
    await mountStream(deps)
    const stream = streamOn(42)
    stream.send({ type: 'init', conversationId: 42 })
    await flushPromises()
    stream.send({ type: 'complete', content: 'first reply' })
    const first = deps.messages.value[0]!
    // A drained message's turn opens while the first one's terminal merge is still fetching.
    stream.send({ type: 'init', conversationId: 42 })
    const second = deps.messages.value[1]!
    await flushPromises()

    const calls = (deps.mergeSavedRows as ReturnType<typeof vi.fn>).mock.calls as Array<[{ pairable: (m: Message) => boolean }]>
    expect(calls).toHaveLength(3)
    for (const [opts] of calls) {
      expect(opts.pairable(second)).toBe(false)
      expect(opts.pairable(first)).toBe(true)
    }
  })

  it('drops an init\'s row fetch when a newer turn opened while it waited on a send\'s answer', async () => {
    let answer!: () => void
    const answered = new Promise<void>((resolve) => {
      answer = resolve
    })
    serveTurnStart(async () => {
      await answered
      return { status: 'queued', conversationId: 42, position: 1 }
    })
    const deps = onConversation(42)
    const { api } = await mountStream(deps)
    deps.input.value = 'hello'
    const sending = api.sendMessage()
    await flushPromises()
    streamOn(42).send({ type: 'init', conversationId: 42 }, '1')
    streamOn(42).send({ type: 'init', conversationId: 42 }, '2')
    answer()
    await sending
    await flushPromises()

    // Only the newer turn fetches its rows and makes its init read.
    expect(deps.mergeSavedRows).toHaveBeenCalledTimes(1)
    expect((deps.readQueue as ReturnType<typeof vi.fn>).mock.calls.filter(([opts]) => opts?.init)).toHaveLength(1)
  })

  it('hides Stop as each turn starts, until that turn\'s own queue read says it applies', async () => {
    const clearStoppable = vi.fn()
    const deps = onConversation(42, { clearStoppable })
    await mountStream(deps)
    streamOn(42).send({ type: 'init', conversationId: 42 })
    expect(clearStoppable).toHaveBeenCalledTimes(1)
  })

  it('ends a turn whose round 1 was retried after it streamed with the complete frame\'s reply alone (JF-1389)', async () => {
    const deps = onConversation(42)
    await mountStream(deps)
    const stream = streamOn(42)
    // A round 1 that streamed its start and failed with a 5xx is asked again, and the retry's tokens follow the first.
    await turn(stream, 42, { type: 'token', content: 'Partial answer' },
      { type: 'token', content: 'Partial answer, and the rest of it.' })

    stream.send({ type: 'complete', content: 'Partial answer, and the rest of it.' })
    await flushPromises()

    expect(contents(deps)).toEqual([['assistant', 'Partial answer, and the rest of it.']])
  })

  it('renders a turn it did not send — a drained message, another tab\'s, a channel\'s — the same way', async () => {
    const deps = onConversation(42)
    await mountStream(deps)
    await turn(streamOn(42), 42, { type: 'status', content: 'Using tool: web_fetch' },
      { type: 'tool_call', id: 'tc1', name: 'web_fetch', arguments: '{}', resultText: 'page' },
      { type: 'complete', content: 'Fetched it.' })

    expect(contents(deps)).toEqual([['assistant', 'Fetched it.']])
    expect(deps.messages.value[0]!.toolCalls!.map(tc => tc.name)).toEqual(['web_fetch'])
  })

  it('opens a new chat\'s conversation from the answer, and sends its picks with the first message only (JCLAW-1196)', async () => {
    const bodies = serveTurnStart(() => ({ status: 'started', conversationId: 42 }))
    const pending = ref<{ modelProvider?: string, modelId?: string, thinkingMode?: string } | null>(
      { modelProvider: 'anthropic', modelId: 'opus', thinkingMode: 'high' })
    const deps = makeDeps({ pendingOverrides: pending })
    const { api } = await mountStream(deps)
    expect(FakeEventSource.all).toEqual([])

    await send(api, deps, 'first')
    expect(bodies[0]).toEqual({ agentId: 1, conversationId: null, message: 'first', attachments: [],
      modelProvider: 'anthropic', modelId: 'opus', thinkingMode: 'high' })
    expect(deps.selectedConvoId.value).toBe(42)
    expect(deps.followedConvoId.value).toBe(42)
    await turn(streamOn(42), 42, { type: 'complete', content: 'ok' })
    expect(contents(deps)).toEqual([['user', 'first'], ['assistant', 'ok']])

    await send(api, deps, 'second')
    expect(bodies[1]).toEqual({ agentId: 1, conversationId: 42, message: 'second', attachments: [] })
  })

  it('loads the rows of a new chat whose turn ended before its stream opened', async () => {
    serveTurnStart(() => ({ status: 'started', conversationId: 42 }))
    const deps = makeDeps({ readQueue: vi.fn(async () => IDLE) })
    const { api } = await mountStream(deps)
    await send(api, deps, 'quick one')

    streamOn(42).open()
    await flushPromises()

    expect(deps.mergeSavedRows).toHaveBeenCalledTimes(1)
    expect(deps.streaming.value).toBe(false)
  })

  it('moves a send the server queued to the Queued rows, with its place in line and its attachments\' names', async () => {
    serveTurnStart(() => ({ status: 'queued', conversationId: 42, position: 2 }))
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
    const deps = onConversation(42, {
      attachedFiles: ref([new File(['%PDF'], 'notes.pdf', { type: 'application/pdf' })]),
      uploadAttachments: vi.fn(async () => [{ attachmentId: 'a1', originalFilename: 'notes.pdf', mimeType: 'application/pdf',
        sizeBytes: 4, kind: 'FILE' as const }]),
    })
    const { api } = await mountStream(deps)
    await turn(streamOn(42), 42, { type: 'token', content: 'working' })

    await send(api, deps, 'and then this')

    expect(contents(deps)).toEqual([['assistant', 'working']])
    expect(deps.showQueued).toHaveBeenCalledWith({ text: 'and then this', attachmentNames: ['notes.pdf'], position: 2 })
    expect(deps.readQueue).toHaveBeenLastCalledWith()
    expect(deps.streaming.value).toBe(true)
  })

  describe('a send the full line refused (JF-688, M1-75)', () => {
    /** As ApiConversationQueueControllerTest pins /api/chat/turn's refusal with 20 waiting. */
    function serveTurnRefused(status: number, body: object) {
      const bodies: unknown[] = []
      registerEndpoint('/api/chat/turn', {
        method: 'POST',
        handler: async (event) => {
          const { readBody, setResponseStatus } = await import('h3')
          bodies.push(await readBody(event))
          setResponseStatus(event, status)
          return body
        },
      })
      return bodies
    }
    const QUEUE_FULL = { code: 'queue_full', message: 'Not queued: 20 messages are waiting. Cancel or run one first.' }
    const pdf = () => new File(['%PDF'], 'notes.pdf', { type: 'application/pdf' })
    const uploaded = [{ attachmentId: 'a1', originalFilename: 'notes.pdf', mimeType: 'application/pdf', sizeBytes: 4, kind: 'FILE' as const }]

    it('gives the box back its text, quote and files, their previews kept, and shows nothing of the send in the chat', async () => {
      const bodies = serveTurnRefused(409, QUEUE_FULL)
      const revoke = vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
      const file = pdf()
      const quote = { kind: 'assistant' as const, text: 'Three guests waited over six hours.' }
      const deps = onConversation(42, {
        attachedFiles: ref([file]),
        attachmentPreviews: ref(new Map([[file, 'blob:notes']])),
        uploadAttachments: vi.fn(async () => uploaded),
        quote: ref(quote),
      })
      const { api } = await mountStream(deps)
      await turn(streamOn(42), 42, { type: 'token', content: 'working' })

      await send(api, deps, 'one too many')

      expect(bodies).toHaveLength(1)
      expect(api.queueFull.value).toBe(true)
      expect(contents(deps)).toEqual([['assistant', 'working']])
      expect(deps.input.value).toBe('one too many')
      expect(deps.quote!.value).toEqual(quote)
      expect(deps.attachedFiles.value).toEqual([file])
      expect(deps.attachmentPreviews.value.get(file)).toBe('blob:notes')
      expect(revoke).not.toHaveBeenCalled()
      expect(deps.showQueued).not.toHaveBeenCalled()
    })

    it('puts the refused text ahead of what was typed while the send was out', async () => {
      let answer!: () => void
      const answered = new Promise<void>((resolve) => {
        answer = resolve
      })
      const bodies: unknown[] = []
      registerEndpoint('/api/chat/turn', {
        method: 'POST',
        handler: async (event) => {
          const { readBody, setResponseStatus } = await import('h3')
          bodies.push(await readBody(event))
          await answered
          setResponseStatus(event, 409)
          return QUEUE_FULL
        },
      })
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      await turn(streamOn(42), 42, { type: 'token', content: 'working' })
      deps.input.value = 'one too many'
      const sending = api.sendMessage()
      await vi.waitFor(() => expect(bodies).toHaveLength(1))
      expect(deps.input.value).toBe('')
      deps.input.value = 'and this'

      answer()
      await sending
      await flushPromises()

      expect(deps.input.value).toBe('one too many\nand this')
      expect(api.queueFull.value).toBe(true)
    })

    it('leaves any other refusal as the chat shows a failed send, its files gone with their previews', async () => {
      serveTurnRefused(500, { code: 'internal_error', message: 'The turn could not start.' })
      const revoke = vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
      const file = pdf()
      const deps = onConversation(42, {
        attachedFiles: ref([file]),
        attachmentPreviews: ref(new Map([[file, 'blob:notes']])),
        uploadAttachments: vi.fn(async () => uploaded),
      })
      const { api } = await mountStream(deps)

      await send(api, deps, 'hello')

      expect(api.queueFull.value).toBe(false)
      expect(contents(deps)).toEqual([['user', 'hello'], ['assistant', 'Error: The turn could not start.']])
      expect(deps.input.value).toBe('')
      expect(deps.attachedFiles.value).toEqual([])
      expect(revoke).toHaveBeenCalledWith('blob:notes')
    })

    it('is cleared by the next send, and by leaving the conversation', async () => {
      serveTurnRefused(409, QUEUE_FULL)
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      await turn(streamOn(42), 42, { type: 'token', content: 'working' })
      await send(api, deps, 'one too many')
      expect(api.queueFull.value).toBe(true)

      serveTurnStart(() => ({ status: 'queued', conversationId: 42, position: 20 }))
      await send(api, deps, 'one too many')
      expect(api.queueFull.value).toBe(false)

      serveTurnRefused(409, QUEUE_FULL)
      await send(api, deps, 'again')
      expect(api.queueFull.value).toBe(true)
      api.leaveView()
      expect(api.queueFull.value).toBe(false)
    })

    it('is cleared when the operator opens another conversation', async () => {
      serveTurnRefused(409, QUEUE_FULL)
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      await turn(streamOn(42), 42, { type: 'token', content: 'working' })
      await send(api, deps, 'one too many')
      expect(api.queueFull.value).toBe(true)

      deps.selectedConvoId.value = 43
      deps.followedConvoId.value = 43
      await flushPromises()

      expect(api.queueFull.value).toBe(false)
    })
  })

  describe('a send whose files are still uploading (JF-936, JF-937)', () => {
    const note = () => new File(['a note'], 'note.txt', { type: 'text/plain' })
    const handles = [{ attachmentId: 'a1', originalFilename: 'note.txt', mimeType: 'text/plain', sizeBytes: 6, kind: 'FILE' as const }]

    /** POST /api/chat/upload held open until the test answers or refuses it, as a slow upload is. */
    function heldUpload() {
      let answer!: (files: typeof handles) => void
      let refuse!: (e: Error) => void
      const answered = new Promise<typeof handles>((resolve, reject) => {
        answer = resolve
        refuse = reject
      })
      return {
        upload: vi.fn((_agentId: number, _files: File[]) => answered),
        answer: () => answer(handles),
        refuse: (message: string) => refuse(Object.assign(new Error(message), { data: { message } })),
      }
    }

    it('sends once when Enter is pressed again during the upload, the file uploaded once', async () => {
      const bodies = serveTurnStart(() => ({ status: 'started', conversationId: 42 }))
      const held = heldUpload()
      const file = note()
      const deps = onConversation(42, { attachedFiles: ref([file]), uploadAttachments: held.upload })
      const { api } = await mountStream(deps)

      deps.input.value = 'Summarize the attached note in one line.'
      const first = api.sendMessage()
      expect(deps.input.value).toBe('')
      expect(deps.attachedFiles.value).toEqual([])
      await api.sendMessage()
      held.answer()
      await first
      await flushPromises()

      expect(held.upload.mock.calls).toEqual([[1, [file]]])
      expect(bodies).toEqual([{ agentId: 1, conversationId: 42, message: 'Summarize the attached note in one line.', attachments: handles }])
      expect(contents(deps)).toEqual([['user', 'Summarize the attached note in one line.']])
    })

    it('shows the message in the chat at Enter, its file chips joining it once the upload answers', async () => {
      serveTurnStart(() => ({ status: 'started', conversationId: 42 }))
      const held = heldUpload()
      const deps = onConversation(42, { attachedFiles: ref([note()]), uploadAttachments: held.upload })
      const { api } = await mountStream(deps)

      deps.input.value = 'Summarize the attached note.'
      const sending = api.sendMessage()
      expect(contents(deps)).toEqual([['user', 'Summarize the attached note.']])
      expect(deps.messages.value[0]!.attachments).toBeUndefined()

      held.answer()
      await sending
      await flushPromises()

      expect(deps.messages.value.map(m => m.attachments)).toEqual([[{ uuid: 'a1', originalFilename: 'note.txt', mimeType: 'text/plain', sizeBytes: 6, kind: 'FILE' }]])
    })

    it('shows the message again when a load replaces the rows during its upload', async () => {
      serveTurnStart(() => ({ status: 'started', conversationId: 42 }))
      const held = heldUpload()
      const deps = onConversation(42, { attachedFiles: ref([note()]), uploadAttachments: held.upload })
      const { api } = await mountStream(deps)

      deps.input.value = 'Summarize the attached note.'
      const sending = api.sendMessage()
      deps.messages.value = [{ id: 7, role: 'assistant', content: 'Earlier reply', createdAt: '2026-12-09T09:00:00Z' }]
      held.answer()
      await sending
      await flushPromises()

      expect(contents(deps)).toEqual([['assistant', 'Earlier reply'], ['user', 'Summarize the attached note.']])
    })

    it('keeps what is typed during the upload in the box once the message goes out', async () => {
      const bodies = serveTurnStart(() => ({ status: 'started', conversationId: 42 }))
      const held = heldUpload()
      const deps = onConversation(42, { attachedFiles: ref([note()]), uploadAttachments: held.upload })
      const { api } = await mountStream(deps)

      deps.input.value = 'Summarize the attached note in one line.'
      const sending = api.sendMessage()
      deps.input.value = 'Change of plan'
      held.answer()
      await sending
      await flushPromises()

      expect(bodies.map(b => b.message)).toEqual(['Summarize the attached note in one line.'])
      expect(deps.input.value).toBe('Change of plan')
    })

    it('posts a message sent during an earlier one\'s upload after that one', async () => {
      const bodies = serveTurnStart(() => ({ status: 'started', conversationId: 42 }))
      const held = heldUpload()
      const deps = onConversation(42, { attachedFiles: ref([note()]), uploadAttachments: held.upload })
      const { api } = await mountStream(deps)

      deps.input.value = 'Summarize the attached note.'
      const first = api.sendMessage()
      deps.input.value = 'Then list its dates.'
      const second = api.sendMessage()
      await flushPromises()
      expect(bodies).toEqual([])
      expect(contents(deps)).toEqual([['user', 'Summarize the attached note.'], ['user', 'Then list its dates.']])

      held.answer()
      await Promise.all([first, second])
      await flushPromises()

      expect(held.upload).toHaveBeenCalledTimes(1)
      expect(bodies.map(b => [b.message, b.attachments])).toEqual([['Summarize the attached note.', handles], ['Then list its dates.', []]])
      expect(contents(deps)).toEqual([['user', 'Summarize the attached note.'], ['user', 'Then list its dates.']])
    })

    it('gives the box back its text, quote and files with their previews, ahead of what was typed since, when the upload fails', async () => {
      const bodies = serveTurnStart(() => ({ status: 'started', conversationId: 42 }))
      const revoke = vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
      const held = heldUpload()
      const file = note()
      const quote = { kind: 'assistant' as const, text: 'Three guests waited over six hours.' }
      const deps = onConversation(42, {
        attachedFiles: ref([file]),
        attachmentPreviews: ref(new Map([[file, 'blob:note']])),
        uploadAttachments: held.upload,
        quote: ref(quote),
      })
      const { api } = await mountStream(deps)

      deps.input.value = 'Summarize the attached note.'
      const sending = api.sendMessage()
      expect(deps.quote!.value).toBeNull()
      expect(contents(deps)).toEqual([['user', 'Summarize the attached note.']])
      deps.input.value = 'and its dates'
      held.refuse('The file is larger than 25 MB.')
      await sending
      await flushPromises()

      expect(bodies).toEqual([])
      expect(deps.attachError.value).toBe('Upload failed: The file is larger than 25 MB.')
      expect(deps.input.value).toBe('Summarize the attached note.\nand its dates')
      expect(deps.quote!.value).toEqual(quote)
      expect(deps.attachedFiles.value).toEqual([file])
      expect(deps.attachmentPreviews.value.get(file)).toBe('blob:note')
      expect(revoke).not.toHaveBeenCalled()
      expect(contents(deps)).toEqual([])
    })

    it('gives the box back its text and files but not its quote when the upload fails after another conversation opened (JF-784)', async () => {
      const bodies = serveTurnStart(() => ({ status: 'started', conversationId: 42 }))
      const held = heldUpload()
      const file = note()
      const deps = onConversation(42, {
        attachedFiles: ref([file]),
        uploadAttachments: held.upload,
        quote: ref({ kind: 'assistant' as const, text: 'Three guests waited over six hours.', conversationId: 42 }),
      })
      const { api } = await mountStream(deps)

      deps.input.value = 'Summarize the attached note.'
      const sending = api.sendMessage()
      deps.selectedConvoId.value = 43
      deps.followedConvoId.value = 43
      deps.messages.value = []
      held.refuse('The file is larger than 25 MB.')
      await sending
      await flushPromises()

      expect(bodies).toEqual([])
      expect(deps.input.value).toBe('Summarize the attached note.')
      expect(deps.attachedFiles.value).toEqual([file])
      expect(deps.quote!.value).toBeNull()
    })

    it('lets a message held behind a failed upload go out', async () => {
      const bodies = serveTurnStart(() => ({ status: 'started', conversationId: 42 }))
      const held = heldUpload()
      const deps = onConversation(42, { attachedFiles: ref([note()]), uploadAttachments: held.upload })
      const { api } = await mountStream(deps)

      deps.input.value = 'Summarize the attached note.'
      const first = api.sendMessage()
      deps.input.value = 'Then list its dates.'
      const second = api.sendMessage()
      held.refuse('Upload refused.')
      await Promise.all([first, second])
      await flushPromises()

      expect(bodies.map(b => b.message)).toEqual(['Then list its dates.'])
      expect(deps.input.value).toBe('Summarize the attached note.')
      expect(contents(deps)).toEqual([['user', 'Then list its dates.']])
    })
    it('posts to the conversation it was typed in when another opens during its upload, and shows it only there', async () => {
      const bodies = serveTurnStart(() => ({ status: 'started', conversationId: 42 }))
      const held = heldUpload()
      const deps = onConversation(42, { attachedFiles: ref([note()]), uploadAttachments: held.upload })
      const { api } = await mountStream(deps)

      deps.input.value = 'Summarize the attached note.'
      const sending = api.sendMessage()
      deps.selectedConvoId.value = 43
      deps.followedConvoId.value = 43
      deps.messages.value = []
      held.answer()
      await sending
      await flushPromises()

      expect(bodies.map(b => [b.message, b.conversationId])).toEqual([['Summarize the attached note.', 42]])
      expect(deps.selectedConvoId.value).toBe(43)
      expect(contents(deps)).toEqual([])
    })

    it('sends a New Chat message whose upload outlasts the chat\'s first answer to the conversation that answer made', async () => {
      const bodies = serveTurnStart(() => ({ status: 'started', conversationId: 45 }))
      const held = heldUpload()
      const deps = makeDeps({ uploadAttachments: held.upload })
      const { api } = await mountStream(deps)

      deps.input.value = 'first'
      const first = api.sendMessage()
      deps.attachedFiles.value = [note()]
      deps.input.value = 'Summarize the attached note.'
      const second = api.sendMessage()
      await first
      await flushPromises()
      expect(deps.selectedConvoId.value).toBe(45)
      held.answer()
      await second
      await flushPromises()

      expect(bodies.map(b => [b.message, b.conversationId])).toEqual([['first', null], ['Summarize the attached note.', 45]])
      expect(contents(deps)).toEqual([['user', 'first'], ['user', 'Summarize the attached note.']])
    })

    it('sends a New Chat message to the conversation the chat\'s first message made though the operator left the chat during its upload', async () => {
      let answerFirst!: () => void
      const firstHeld = new Promise<void>((resolve) => {
        answerFirst = resolve
      })
      const bodies = serveTurnStart(async (body) => {
        if (body.message === 'first') await firstHeld
        return { status: 'started', conversationId: 45 }
      })
      const held = heldUpload()
      const deps = makeDeps({ uploadAttachments: held.upload })
      const { api } = await mountStream(deps)

      deps.input.value = 'first'
      const first = api.sendMessage()
      deps.attachedFiles.value = [note()]
      deps.input.value = 'Summarize the attached note.'
      const second = api.sendMessage()
      await vi.waitFor(() => expect(bodies).toHaveLength(1))
      deps.selectedConvoId.value = 42
      deps.followedConvoId.value = 42
      deps.messages.value = []
      answerFirst()
      await first
      await flushPromises()
      expect(deps.selectedConvoId.value).toBe(42)
      held.answer()
      await second
      await flushPromises()

      expect(bodies.map(b => [b.message, b.conversationId])).toEqual([['first', null], ['Summarize the attached note.', 45]])
      expect(contents(deps)).toEqual([])
    })
  })

  describe('compaction card', () => {
    const frame = (body: object) => ({ type: 'status', content: JSON.stringify({ compaction: body }) })

    it('opens at the start frame, ahead of the turn\'s init, fills with the rows summarized and ends with the token counts', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      const stream = streamOn(42)

      stream.send(frame({ phase: 'start', tokensBefore: 182345, rows: 90 }))
      await flushPromises()
      expect(api.compaction.value).toEqual({ phase: 'start', tokensBefore: 182345, done: 0, total: 90 })

      stream.send(frame({ phase: 'progress', done: 45, total: 90 }))
      await flushPromises()
      expect(api.compaction.value).toEqual({ phase: 'start', tokensBefore: 182345, done: 45, total: 90 })

      stream.send(frame({ phase: 'done', tokensBefore: 182345, tokensAfter: 41000, ms: 14200 }))
      await flushPromises()
      expect(api.compaction.value).toEqual({ phase: 'done', tokensBefore: 182345, tokensAfter: 41000, ms: 14200, done: 90, total: 90 })
    })

    it('clears itself ten seconds after it ends', async () => {
      vi.useFakeTimers()
      try {
        const deps = onConversation(42)
        const { api } = await mountStream(deps)
        streamOn(42).send(frame({ phase: 'start', tokensBefore: 1000, rows: 4 }))
        streamOn(42).send(frame({ phase: 'done', tokensBefore: 1000, tokensAfter: 300, ms: 900 }))
        await flushPromises()
        expect(api.compaction.value?.phase).toBe('done')
        vi.advanceTimersByTime(9_999)
        expect(api.compaction.value?.phase).toBe('done')
        vi.advanceTimersByTime(1)
        expect(api.compaction.value).toBeNull()
      }
      finally {
        vi.useRealTimers()
      }
    })

    it('keeps a compaction that stored nothing on the card with its reason for ten seconds', async () => {
      vi.useFakeTimers()
      try {
        const deps = onConversation(42)
        const { api } = await mountStream(deps)
        const stream = streamOn(42)
        stream.send(frame({ phase: 'start', tokensBefore: 1000, rows: 4 }))
        stream.send(frame({ phase: 'skipped', reason: 'The summary model did not answer.' }))
        await flushPromises()
        expect(api.compaction.value).toEqual({ phase: 'skipped', tokensBefore: 1000, reason: 'The summary model did not answer.' })

        vi.advanceTimersByTime(9_999)
        expect(api.compaction.value?.phase).toBe('skipped')
        vi.advanceTimersByTime(1)
        expect(api.compaction.value).toBeNull()
      }
      finally {
        vi.useRealTimers()
      }
    })

    it('keeps a skipped card with no reason when the frame names none', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      const stream = streamOn(42)
      stream.send(frame({ phase: 'start', tokensBefore: 1000, rows: 4 }))
      stream.send(frame({ phase: 'skipped' }))
      await flushPromises()
      expect(api.compaction.value).toEqual({ phase: 'skipped', tokensBefore: 1000 })
    })

    it('shows nothing for a status frame that is no compaction', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      streamOn(42).send({ type: 'status', content: '{"contextTokens":5}' })
      await flushPromises()
      expect(api.compaction.value).toBeNull()
    })

    it('opens a card the moment a /compact is sent and replaces it with the counts its answer carries', async () => {
      let release: () => void = () => {}
      const held = new Promise<void>((resolve) => {
        release = resolve
      })
      serveTurnStart(async () => {
        await held
        return { status: 'command', conversationId: 42, content: 'Compacted.', saved: true,
          compaction: { tokensBefore: 90000, tokensAfter: 12000, ms: 8200 } }
      })
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      deps.input.value = '/compact'
      const sending = api.sendMessage()
      await flushPromises()
      expect(api.compaction.value).toEqual({ phase: 'start', tokensBefore: null })

      release()
      await sending
      await flushPromises()
      expect(api.compaction.value).toEqual({ phase: 'done', tokensBefore: 90000, tokensAfter: 12000, ms: 8200 })
    })

    it('closes the /compact card when nothing was compacted', async () => {
      serveTurnStart(() => ({ status: 'command', conversationId: 42, content: 'Nothing to compact.', saved: true }))
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      await send(api, deps, '/compact')
      expect(api.compaction.value).toBeNull()
    })

    it('opens no card for another command', async () => {
      serveTurnStart(() => ({ status: 'command', conversationId: 42, content: 'Stopped.', saved: false }))
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      await send(api, deps, '/compactor')
      expect(api.compaction.value).toBeNull()
    })

    it('says when it merges the earlier summaries, once the rows are summarized, and ends as before', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      const stream = streamOn(42)
      stream.send(frame({ phase: 'start', tokensBefore: 40000, rows: 11 }))
      stream.send(frame({ phase: 'progress', done: 11, total: 11 }))
      stream.send(frame({ phase: 'progress', stage: 'merging', summaries: 2 }))
      await flushPromises()
      expect(api.compaction.value).toEqual({ phase: 'start', tokensBefore: 40000, done: 11, total: 11, stage: 'merging',
        summaries: 2 })

      stream.send(frame({ phase: 'done', tokensBefore: 40000, tokensAfter: 9000, ms: 1200 }))
      await flushPromises()
      expect(api.compaction.value).toEqual({ phase: 'done', tokensBefore: 40000, tokensAfter: 9000, ms: 1200, done: 11,
        total: 11 })
    })

    describe('a /compact whose answer never comes (JF-429)', () => {
      const onBus = (conversationId: number, compaction: object) =>
        emitBus('conversation.compaction', { conversationId, compaction })

      it('follows the command on the bus to its end, and holds up no later turn', async () => {
        serveTurnStart(() => new Promise<object>(() => {}))
        const deps = onConversation(42)
        const { api } = await mountStream(deps)
        deps.input.value = '/compact'
        void api.sendMessage()
        await flushPromises()
        expect(api.compaction.value).toEqual({ phase: 'start', tokensBefore: null })
        expect(deps.messages.value.map(m => [m.content, m._sending, m._local])).toEqual([['/compact', true, true]])

        onBus(43, { phase: 'start', tokensBefore: 70000, rows: 30 })
        expect(api.compaction.value).toEqual({ phase: 'start', tokensBefore: null })

        onBus(42, { phase: 'start', tokensBefore: 40000, rows: 11 })
        expect(api.compaction.value).toEqual({ phase: 'start', tokensBefore: 40000, done: 0, total: 11 })
        onBus(42, { phase: 'progress', done: 11, total: 11 })
        onBus(42, { phase: 'progress', stage: 'merging', summaries: 2 })
        expect(api.compaction.value).toEqual({ phase: 'start', tokensBefore: 40000, done: 11, total: 11,
          stage: 'merging', summaries: 2 })

        onBus(42, { phase: 'done', tokensBefore: 40000, tokensAfter: 9000, ms: 557786 })
        await flushPromises()
        expect(api.compaction.value).toEqual({ phase: 'done', tokensBefore: 40000, tokensAfter: 9000, ms: 557786,
          done: 11, total: 11 })
        expect(deps.messages.value.map(m => [m.content, m._sending])).toEqual([['/compact', undefined]])
        expect(deps.refreshConversations).toHaveBeenCalledTimes(1)

        // A turn's rows wait on every send still unanswered; the lost /compact is no longer one.
        await turn(streamOn(42), 42)
        await vi.waitFor(() => expect(deps.readQueue).toHaveBeenCalledWith({ init: true }))
      })

      it('shows no error when the request fails after the bus has ended the command', async () => {
        let fail: () => void = () => {}
        const failing = new Promise<void>((resolve) => {
          fail = resolve
        })
        registerEndpoint('/api/chat/turn', {
          method: 'POST',
          handler: async (event) => {
            await failing
            const { setResponseStatus } = await import('h3')
            setResponseStatus(event, 502)
            return { code: 'bad_gateway', message: 'The connection closed.' }
          },
        })
        vi.spyOn(console, 'error').mockImplementation(() => {})
        const deps = onConversation(42)
        const { api } = await mountStream(deps)
        deps.input.value = '/compact'
        const sending = api.sendMessage()
        await flushPromises()

        onBus(42, { phase: 'start', tokensBefore: 40000, rows: 11 })
        onBus(42, { phase: 'skipped', reason: 'The summary failed on 4 tries.' })
        fail()
        await sending
        await flushPromises()

        expect(contents(deps)).toEqual([['user', '/compact']])
        expect(api.compaction.value).toEqual({ phase: 'skipped', tokensBefore: 40000,
          reason: 'The summary failed on 4 tries.' })
      })

      it('keeps the card the bus ended when the answer comes after all', async () => {
        let release: () => void = () => {}
        const held = new Promise<void>((resolve) => {
          release = resolve
        })
        serveTurnStart(async () => {
          await held
          return { status: 'command', conversationId: 42, content: 'Compacted.', saved: true,
            compaction: { tokensBefore: 40000, tokensAfter: 9000, ms: 557786 } }
        })
        const deps = onConversation(42)
        const { api } = await mountStream(deps)
        deps.input.value = '/compact'
        const sending = api.sendMessage()
        await flushPromises()

        onBus(42, { phase: 'start', tokensBefore: 40000, rows: 11 })
        onBus(42, { phase: 'done', tokensBefore: 40000, tokensAfter: 9000, ms: 557786 })
        release()
        await sending
        await flushPromises()

        expect(api.compaction.value).toEqual({ phase: 'done', tokensBefore: 40000, tokensAfter: 9000, ms: 557786,
          done: 11, total: 11 })
        expect(deps.mergeSavedRows).toHaveBeenCalled()
      })
    })
  })

  describe('context trim', () => {
    const trimFrame = (dropped: unknown) => ({ type: 'status', content: JSON.stringify({ contextTrim: { dropped } }) })

    it('shows the count a trim ahead of the init sends, and keeps it through the turn it opens', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      const stream = streamOn(42)

      stream.send(trimFrame(7))
      await flushPromises()
      expect(api.contextTrim.value).toBe(7)

      await turn(stream, 42, { type: 'token', content: 'Hi' }, { type: 'complete', content: 'Hi' })
      expect(api.contextTrim.value).toBe(7)
    })

    it('takes a resend\'s total mid-turn and keeps the frame out of the bubble and the status line', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      const stream = streamOn(42)
      stream.send(trimFrame(7))
      await turn(stream, 42, { type: 'status', content: 'Processing results (round 2)...' })

      stream.send(trimFrame(9))
      await flushPromises()

      expect(api.contextTrim.value).toBe(9)
      expect(api.streamStatus.value).toBe('Processing results (round 2)...')
      expect(contents(deps)).toEqual([['assistant', '']])
    })

    it('shows a count first sent mid-turn, by a resend of a request the prologue did not trim', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      const stream = streamOn(42)
      await turn(stream, 42)

      stream.send(trimFrame(1))
      await flushPromises()

      expect(api.contextTrim.value).toBe(1)
    })

    it('clears the count when the next turn opens without a trim, and shows the next trim\'s own', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      const stream = streamOn(42)
      stream.send(trimFrame(7))
      await turn(stream, 42, { type: 'complete', content: 'One' })

      await turn(stream, 42)
      expect(api.contextTrim.value).toBeNull()
      stream.send({ type: 'complete', content: 'Two' })

      stream.send(trimFrame(3))
      await turn(stream, 42)
      expect(api.contextTrim.value).toBe(3)
    })

    it('keeps the count when a reconnect replays the turn from before its init', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      const stream = streamOn(42)
      stream.send(trimFrame(7), '99')
      stream.send({ type: 'init', conversationId: 42 }, '100')
      stream.send(trimFrame(9), '101')
      await flushPromises()

      stream.send(trimFrame(7), '99')
      stream.send({ type: 'init', conversationId: 42 }, '100')
      stream.send(trimFrame(9), '101')
      await flushPromises()

      expect(api.contextTrim.value).toBe(9)
    })

    it('clears the count when the operator opens another conversation', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      streamOn(42).send(trimFrame(7))
      await flushPromises()

      deps.selectedConvoId.value = 43
      deps.followedConvoId.value = 43
      await flushPromises()

      expect(api.contextTrim.value).toBeNull()
    })

    it('clears the count when the operator leaves the view', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      streamOn(42).send(trimFrame(7))
      await flushPromises()

      api.leaveView()

      expect(api.contextTrim.value).toBeNull()
    })

    it('ignores a trim frame that counts nothing or cannot be read, and never shows it as the status line', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      const stream = streamOn(42)
      await turn(stream, 42)

      stream.send(trimFrame(0))
      stream.send(trimFrame('seven'))
      stream.send({ type: 'status', content: '{"contextTrim":' })
      await flushPromises()

      expect(api.contextTrim.value).toBeNull()
      expect(api.streamStatus.value).toBe('')
    })
  })

  it('shows an unsaved slash command reply as a row that pairs with nothing, and merges a saved one in', async () => {
    serveTurnStart(body => body.message === '/model kimi'
      ? { status: 'command', conversationId: 42, content: 'Model set.', saved: true }
      : { status: 'command', conversationId: 42, content: 'Stopped.', saved: false })
    const deps = onConversation(42)
    const { api } = await mountStream(deps)
    await send(api, deps, '/model kimi')
    // The saved reply committed before the answer: the merge brings it, so no copy is added here.
    expect(contents(deps)).toEqual([['user', '/model kimi']])
    expect(deps.mergeSavedRows).toHaveBeenCalledTimes(1)

    await send(api, deps, '/stop')
    expect(contents(deps)).toEqual([['user', '/model kimi'], ['user', '/stop'], ['assistant', 'Stopped.']])
    expect(deps.messages.value.map(m => m._local)).toEqual([true, true, true])
    expect(deps.mergeSavedRows).toHaveBeenCalledTimes(1)
  })

  it('opens the conversation a New Chat\'s command ran in as a load does, instead of following it with no rows', async () => {
    serveTurnStart(() => ({ status: 'command', conversationId: 5, content: 'Context cleared.', saved: false }))
    const openConversation = vi.fn(async (id: number) => {
      deps.selectedConvoId.value = id
      deps.messages.value = [{ id: 1, role: 'user', content: 'earlier', createdAt: '' }]
      deps.followedConvoId.value = id
    })
    const deps = makeDeps({ openConversation })
    const { api } = await mountStream(deps)

    await send(api, deps, '/reset')

    expect(openConversation).toHaveBeenCalledWith(5)
    expect(contents(deps)).toEqual([['user', 'earlier'], ['user', '/reset'], ['assistant', 'Context cleared.']])
    expect(deps.messages.value.map(m => m._local)).toEqual([undefined, true, true])
  })

  it('drops a new chat\'s answer when the operator opened another conversation meanwhile', async () => {
    let answer!: () => void
    const answered = new Promise<void>((resolve) => {
      answer = resolve
    })
    serveTurnStart(async () => {
      await answered
      return { status: 'started', conversationId: 42 }
    })
    const deps = makeDeps()
    const { api } = await mountStream(deps)
    deps.input.value = 'first'
    const sending = api.sendMessage()
    await flushPromises()

    // The operator picks conversation 7; its rows are still loading, so its stream is not open yet.
    deps.selectedConvoId.value = 7
    answer()
    await sending
    await flushPromises()

    expect(deps.selectedConvoId.value).toBe(7)
    expect(FakeEventSource.all).toEqual([])
  })

  it('opens the stream of a conversation whose load never did, once a send there starts a turn', async () => {
    serveTurnStart(() => ({ status: 'started', conversationId: 5 }))
    const deps = makeDeps({ selectedConvoId: ref<number | null>(5) })
    const { api } = await mountStream(deps)
    expect(openStreamsOn(5)).toEqual([])

    await send(api, deps, 'hello')

    expect(deps.followedConvoId.value).toBe(5)
    expect(streamOn(5).url).toBe('/api/conversations/5/stream?caughtUp=true')
  })

  it('switches to the conversation /new made, showing what it holds (JCLAW-26)', async () => {
    serveTurnStart(() => ({ status: 'command', conversationId: 77, content: 'New conversation started.', saved: true }))
    const openConversation = vi.fn(async (id: number) => {
      deps.selectedConvoId.value = id
      deps.messages.value = [{ id: 900, role: 'assistant', content: 'New conversation started.', createdAt: '' }]
      deps.followedConvoId.value = id
    })
    const deps = onConversation(42, { openConversation })
    deps.messages.value = [{ id: 1, role: 'user', content: 'old', createdAt: '' }]
    const { api } = await mountStream(deps)
    await send(api, deps, '/new')

    expect(openConversation).toHaveBeenCalledWith(77)
    expect(contents(deps)).toEqual([['assistant', 'New conversation started.']])
    expect(openStreamsOn(42)).toEqual([])
    expect(streamOn(77).url).toBe('/api/conversations/77/stream?caughtUp=true')
  })

  it('places nothing from a command when the operator opens another conversation while its conversation loads', async () => {
    serveTurnStart(() => ({ status: 'command', conversationId: 5, content: 'Context cleared.', saved: false }))
    let loaded!: () => void
    const openConversation = vi.fn((id: number) => {
      deps.selectedConvoId.value = id
      // A load another one superseded writes no rows, as useChatConversation's does.
      return new Promise<void>((resolve) => {
        loaded = resolve
      })
    })
    const deps = makeDeps({ openConversation })
    const { api } = await mountStream(deps)
    deps.input.value = '/reset'
    const sending = api.sendMessage()
    await vi.waitFor(() => expect(openConversation).toHaveBeenCalledWith(5))

    deps.selectedConvoId.value = 9
    deps.messages.value = [{ id: 90, role: 'user', content: 'conversation nine', createdAt: '' }]
    loaded()
    await sending

    expect(contents(deps)).toEqual([['user', 'conversation nine']])
  })

  /** Deps whose load of a command's conversation fails, after `during` runs while it loads. */
  function failingLoad(during: (deps: UseChatStreamDeps) => void = () => {}) {
    vi.spyOn(console, 'error').mockImplementation(() => {})
    const deps = makeDeps({ openConversation: vi.fn(async (id: number) => {
      deps.selectedConvoId.value = id
      during(deps)
      throw new Error('load failed')
    }) })
    return deps
  }

  it('shows a saved /new reply for the merge to pair with its row when its conversation fails to load, and says why', async () => {
    serveTurnStart(() => ({ status: 'command', conversationId: 5, content: 'What would you like to discuss?', saved: true }))
    const deps = failingLoad()
    const { api } = await mountStream(deps)

    await expect(send(api, deps, '/new')).resolves.toBeUndefined()

    expect(contents(deps)).toEqual([['user', '/new'], ['assistant', 'What would you like to discuss?'],
      ['assistant', 'Error: load failed']])
    expect(deps.messages.value.map(m => !!m._local)).toEqual([true, false, true])
    expect(deps.mergeSavedRows).toHaveBeenCalledTimes(1)
    expect(console.error).toHaveBeenCalledWith('Failed to open the conversation a command ran in:', expect.any(Error))
  })

  it('opens the stream of a conversation whose load failed, since the view selected it', async () => {
    serveTurnStart(() => ({ status: 'command', conversationId: 5, content: 'What would you like to discuss?', saved: true }))
    const deps = failingLoad()
    const { api } = await mountStream(deps)

    await send(api, deps, '/new')

    expect(deps.followedConvoId.value).toBe(5)
    expect(openStreamsOn(5)).toHaveLength(1)
  })

  it('drops the rows shown before a /new whose conversation failed to load, keeping those added during the load', async () => {
    serveTurnStart(body => body.message === '/new'
      ? { status: 'command', conversationId: 5, content: 'Started.', saved: false }
      : { status: 'queued', conversationId: 5, position: 1 })
    const deps = failingLoad((d) => {
      d.messages.value = [...d.messages.value, { _key: 'later', role: 'user', content: 'later', createdAt: '', _local: true }]
    })
    deps.messages.value = [{ id: 1, role: 'user', content: 'from the conversation before', createdAt: '' }]
    const { api } = await mountStream(deps)

    await send(api, deps, '/new')

    expect(contents(deps)).toEqual([['user', '/new'], ['assistant', 'Started.'], ['assistant', 'Error: load failed'],
      ['user', 'later']])
  })

  it('places an unsaved reply and why its conversation failed right after its own message', async () => {
    serveTurnStart(body => body.message === '/new'
      ? { status: 'command', conversationId: 5, content: 'Started.', saved: false }
      : { status: 'queued', conversationId: 5, position: 1 })
    const deps = failingLoad((d) => {
      d.messages.value = [...d.messages.value, { _key: 'later', role: 'user', content: 'later', createdAt: '', _local: true }]
    })
    const { api } = await mountStream(deps)

    await send(api, deps, '/new')

    expect(contents(deps)).toEqual([['user', '/new'], ['assistant', 'Started.'], ['assistant', 'Error: load failed'],
      ['user', 'later']])
  })

  it('ends the turn a typed /stop ended when its stopped frame never comes', async () => {
    serveTurnStart(() => ({ status: 'command', conversationId: 42, content: 'Stopped.', saved: false }))
    const queue = { status: BUSY }
    const deps = onConversation(42, { readQueue: vi.fn(async () => queue.status) })
    const { api } = await mountStream(deps)
    await turn(streamOn(42), 42, { type: 'token', content: 'long task' })

    queue.status = IDLE
    await send(api, deps, '/stop')

    expect(deps.streaming.value).toBe(false)
    expect(contents(deps)).toEqual([['user', '/stop'], ['assistant', 'Stopped.']])
  })

  it('keeps a message left waiting behind a New Chat command out of the next New Chat, whose later message follows its own first', async () => {
    let answerHelp!: () => void
    const helpHeld = new Promise<void>((resolve) => {
      answerHelp = resolve
    })
    let answerX!: () => void
    const xHeld = new Promise<void>((resolve) => {
      answerX = resolve
    })
    const bodies = serveTurnStart(async (body) => {
      if (body.message === '/help') {
        await helpHeld
        return { status: 'command', conversationId: null, content: 'Commands.', saved: false }
      }
      if (body.message === 'x') {
        await xHeld
        return { status: 'started', conversationId: 44 }
      }
      return { status: 'started', conversationId: body.message === 'first' ? 45 : 44 }
    })
    const deps = makeDeps()
    const { api } = await mountStream(deps)
    const sending = (text: string) => {
      deps.input.value = text
      return api.sendMessage()
    }
    const all = [sending('/help'), sending('first')]
    await flushPromises()

    api.leaveView()
    all.push(sending('x'))
    await vi.waitFor(() => expect(bodies.map(b => b.message)).toEqual(['/help', 'x']))
    answerHelp()
    await vi.waitFor(() => expect(bodies.map(b => b.message)).toEqual(['/help', 'x', 'first']))
    all.push(sending('y'))
    answerX()
    await Promise.all(all)

    expect(bodies.map(b => [b.message, b.conversationId])).toEqual([['/help', null], ['x', null], ['first', null], ['y', 44]])
  })

  it('marks a send unpairable until its answer comes, so no merge can give a queued message a saved row\'s id', async () => {
    let answer!: () => void
    const answered = new Promise<void>((resolve) => {
      answer = resolve
    })
    serveTurnStart(async () => {
      await answered
      return { status: 'started', conversationId: 42 }
    })
    const deps = onConversation(42)
    const { api } = await mountStream(deps)
    deps.input.value = 'hello'
    const sending = api.sendMessage()
    await flushPromises()
    expect(deps.messages.value[0]!._sending).toBe(true)

    answer()
    await sending
    expect(deps.messages.value[0]!._sending).toBeUndefined()
  })

  it('sends a second New Chat message to the conversation the first one\'s answer creates', async () => {
    let answer!: () => void
    const answered = new Promise<void>((resolve) => {
      answer = resolve
    })
    const bodies = serveTurnStart(async (body) => {
      if (body.message === 'first') await answered
      return { status: body.message === 'first' ? 'started' : 'queued', conversationId: 42, position: 1 }
    })
    const deps = makeDeps()
    const { api } = await mountStream(deps)
    deps.input.value = 'first'
    const first = api.sendMessage()
    await flushPromises()
    deps.input.value = 'second'
    const second = api.sendMessage()
    await flushPromises()
    expect(bodies.map(b => b.message)).toEqual(['first'])

    answer()
    await first
    await second
    await flushPromises()

    expect(bodies.map(b => [b.message, b.conversationId])).toEqual([['first', null], ['second', 42]])
    expect(deps.showQueued).toHaveBeenCalledWith({ text: 'second', attachmentNames: [], position: 1 })
  })

  it('places nothing from a New Chat\'s answer after the operator left it for another New Chat', async () => {
    let answer!: () => void
    const answered = new Promise<void>((resolve) => {
      answer = resolve
    })
    serveTurnStart(async () => {
      await answered
      return { status: 'started', conversationId: 42 }
    })
    const deps = makeDeps()
    const { api } = await mountStream(deps)
    deps.input.value = 'first'
    const sending = api.sendMessage()
    await flushPromises()

    api.leaveView()
    answer()
    await sending
    await flushPromises()

    expect(deps.selectedConvoId.value).toBeNull()
    expect(FakeEventSource.all).toEqual([])
  })

  it('scrolls for the operator\'s own send whatever the reader\'s place, and for a turn\'s frames only at the bottom', async () => {
    serveTurnStart(() => ({ status: 'started', conversationId: 42 }))
    const followToBottom = vi.fn()
    const deps = onConversation(42, { followToBottom })
    const { api } = await mountStream(deps)
    await send(api, deps, 'hello')
    expect(deps.scrollToBottom).toHaveBeenCalledTimes(1)

    await turn(streamOn(42), 42,
      { type: 'reasoning', content: 'Thinking it over' },
      { type: 'token', content: 'Hi' },
      { type: 'tool_call', id: 'tc1', name: 'exec', arguments: '{}', resultText: 'ok' },
      { type: 'status', content: JSON.stringify({ usage: { prompt: 10, completion: 2, total: 12 } }) },
      { type: 'complete', content: 'Hi' })
    await flushPromises()
    expect(deps.scrollToBottom).toHaveBeenCalledTimes(1)
    // init, reasoning, token, tool_call, usage, complete, the end of the turn, and its saved rows once merged.
    expect(followToBottom).toHaveBeenCalledTimes(8)
  })

  it('follows the turn\'s saved rows once they have merged, not before', async () => {
    serveTurnStart(() => ({ status: 'started', conversationId: 42 }))
    const followToBottom = vi.fn()
    let hold = false
    let release!: () => void
    const mergeSavedRows = vi.fn(() => {
      if (!hold) return Promise.resolve()
      return new Promise<void>((resolve) => {
        release = resolve
      })
    })
    const deps = onConversation(42, { followToBottom, mergeSavedRows })
    const { api } = await mountStream(deps)
    await send(api, deps, 'hello')
    const stream = streamOn(42)
    stream.send({ type: 'init', conversationId: 42, startedAt: '2026-11-07T10:00:00Z' })
    stream.send({ type: 'token', content: 'Hi' })
    await flushPromises()
    hold = true
    stream.send({ type: 'complete', content: 'Hi' })
    await flushPromises()
    // init, token, complete and the end of the turn; the merge is still in flight.
    expect(followToBottom).toHaveBeenCalledTimes(4)

    release()
    await flushPromises()
    await nextTick()
    expect(followToBottom).toHaveBeenCalledTimes(5)
  })

  it('shows why a send was refused on a reply row that pairs with nothing', async () => {
    registerEndpoint('/api/chat/turn', {
      method: 'POST',
      handler: async (event) => {
        const { setResponseStatus } = await import('h3')
        setResponseStatus(event, 500)
        return { code: 'internal_error', message: 'The turn could not start.' }
      },
    })
    vi.spyOn(console, 'error').mockImplementation(() => {})
    const deps = onConversation(42)
    const { api } = await mountStream(deps)
    await send(api, deps, 'go')

    expect(contents(deps)).toEqual([['user', 'go'], ['assistant', 'Error: The turn could not start.']])
    expect(deps.messages.value.map(m => m._local)).toEqual([true, true])
    expect(deps.streaming.value).toBe(false)
  })

  it('starts browser-setup polling on the turn that calls the browser, before the call finishes', async () => {
    const deps = onConversation(42)
    await mountStream(deps)
    await turn(streamOn(42), 42,
      { type: 'status', content: 'Using tool: web_fetch' },
      { type: 'status', content: 'Using tool: browser' },
      { type: 'complete', content: 'done' })

    // Once, for the browser status only — web_fetch never downloads a browser.
    expect(deps.startBrowserSetupPolling).toHaveBeenCalledTimes(1)
    expect(deps.browserSetupTurnKey.value).toBe(deps.messages.value[0]!._key)
  })

  it('takes the router\'s route frame onto the reply instead of showing it as status text (JCLAW-1222)', async () => {
    const deps = onConversation(42)
    await mountStream(deps)
    const route = { class: 'chat', provider: 'ollama-cloud', model: 'glm-5.3-flash', reason: 'no task markers' }
    await turn(streamOn(42), 42,
      { type: 'status', content: JSON.stringify({ route }) },
      { type: 'status', content: JSON.stringify({ route: { ...route, provider: 'openrouter', failover: true } }) },
      { type: 'token', content: 'hi' },
      { type: 'complete', content: 'hi' })

    expect(deps.messages.value[0]!._route).toEqual({ ...route, provider: 'openrouter', failover: true })
  })

  it('takes each context frame onto the reply so the meter moves before the turn ends', async () => {
    const deps = onConversation(42)
    await mountStream(deps)
    await turn(streamOn(42), 42,
      { type: 'status', content: '{"contextTokens":116155}' },
      { type: 'status', content: '{"contextTokens":131072}' },
      { type: 'complete', content: 'hi' })

    expect(deps.messages.value[0]!._contextTokens).toBe(131072)
  })

  it('stamps the reasoning→content transition (collapses the thinking card once)', async () => {
    const deps = onConversation(42)
    await mountStream(deps)
    await turn(streamOn(42), 42,
      { type: 'reasoning', content: 'let me think' },
      { type: 'token', content: 'answer' },
      { type: 'complete', content: 'answer' })

    const assistant = deps.messages.value[0]!
    expect(assistant.reasoning).toBe('let me think')
    expect(assistant.content).toBe('answer')
    expect(assistant.thinkingCollapsed).toBe(true)
  })

  describe('text across tool rounds', () => {
    const token = (content: string) => ({ type: 'token', content })
    const call = (id: string) => ({ type: 'tool_call', id, name: 'exec', arguments: '{}', resultText: 'ok' })

    it.each([
      ['the text after a tool call starts a new paragraph', [token('Reused downstream.'), call('tc1'), token('Inputs '), token('validate cleanly.')], 'Reused downstream.\n\nInputs validate cleanly.'],
      ['one break however many calls ran between', [token('Checked.'), call('tc1'), call('tc2'), token('Now Medium.'), call('tc3'), token('Medium verified.')], 'Checked.\n\nNow Medium.\n\nMedium verified.'],
      ['nothing before the first text, when a call came first', [call('tc1'), token('Done.')], 'Done.'],
      ['nothing within one round', [token('Hi '), token('back')], 'Hi back'],
      ['nothing after text that already ends a paragraph', [token('One.\n\n'), call('tc1'), token('Two.')], 'One.\n\nTwo.'],
      ['the missing newline after text ending one line', [token('One.\n'), call('tc1'), token('Two.')], 'One.\n\nTwo.'],
      ['nothing before text that starts with whitespace', [token('One.'), call('tc1'), token(' Two.')], 'One. Two.'],
    ])('%s', async (_case, frames, shown) => {
      const deps = onConversation(42)
      await mountStream(deps)
      await turn(streamOn(42), 42, ...frames)

      expect(deps.messages.value[0]!.content).toBe(shown)
    })
  })

  it('starts image-gen progress polling when a generate_image tool call fires', async () => {
    const deps = onConversation(42)
    await mountStream(deps)
    await turn(streamOn(42), 42,
      { type: 'tool_call', id: 'tc1', name: 'generate_image', arguments: '{}' },
      { type: 'complete', content: 'done' })

    expect(deps.startImageProgressPolling).toHaveBeenCalledTimes(1)
    expect(deps.messages.value[0]!.toolCalls!.map(tc => tc.name)).toEqual(['generate_image'])
  })

  it('draws the view a live tool_call frame carries', async () => {
    const deps = onConversation(42)
    await mountStream(deps)
    const mcpApp = { server: 'serpapi', tool: 'search_table', resourceUri: 'ui://prefab/tool/583d325b0e9c/renderer.html',
      arguments: { params: { q: 'cats' } }, result: { content: [{ type: 'text', text: '3 results' }], isError: false } }
    await turn(streamOn(42), 42,
      { type: 'tool_call', id: 'tc1', name: 'mcp_serpapi', icon: 'plug', arguments: '{"tool":"search_table"}',
        resultText: '3 results', resultStructured: { mcpApp } },
      { type: 'complete', content: 'Here is the table.' })

    const calls = deps.messages.value[0]!.toolCalls!
    expect(calls[0]!.resultStructured).toEqual({ mcpApp })
    const card = await mountSuspended(ChatToolCalls, { props: { toolCalls: calls, collapsed: false, mcpApps: true } })
    expect(card.findAll('[data-testid="mcp-app-frame"] iframe').map(f => f.attributes('src')))
      .toEqual(['/api/mcp-servers/view?server=serpapi&uri=ui%3A%2F%2Fprefab%2Ftool%2F583d325b0e9c%2Frenderer.html'])
  })

  it('leaves a call a joined turn already shows on a saved row off its bubble', async () => {
    const deps = onConversation(42)
    deps.messages.value = [{ id: 5, role: 'assistant', content: null, createdAt: '',
      toolCalls: [{ id: 'tc1', name: 'exec', icon: 'wrench', arguments: '{}', resultText: 'ok', resultStructured: null }] }]
    await mountStream(deps)
    await turn(streamOn(42), 42,
      { type: 'tool_call', id: 'tc1', name: 'exec', arguments: '{}', resultText: 'ok' },
      { type: 'tool_call', id: 'tc2', name: 'exec', arguments: '{}', resultText: 'ok' })

    expect(deps.messages.value[1]!.toolCalls!.map(tc => tc.id)).toEqual(['tc2'])
  })

  it('takes the live checklist from a successful checklist call and drops it when the next turn starts', async () => {
    const liveChecklist = ref<ChecklistItem[] | null>(null)
    const deps = onConversation(42, { liveChecklist })
    await mountStream(deps)
    const items = [{ content: 'Run tests', status: 'in_progress', activeForm: 'Running tests' }]
    await turn(streamOn(42), 42,
      { type: 'tool_call', id: 'tc1', name: 'checklist', arguments: JSON.stringify({ items }),
        resultText: 'Checklist updated successfully (1 items).' },
      { type: 'complete', content: 'done' })
    expect(liveChecklist.value).toEqual(items)

    streamOn(42).send({ type: 'init', conversationId: 42 })
    expect(liveChecklist.value).toBeNull()
  })

  it('leaves the live checklist alone when the tool refused the call', async () => {
    const liveChecklist = ref<ChecklistItem[] | null>(null)
    const deps = onConversation(42, { liveChecklist })
    await mountStream(deps)
    await turn(streamOn(42), 42,
      { type: 'tool_call', id: 'tc1', name: 'checklist', arguments: '{"items":[]}',
        resultText: 'Error: At most one item may be in_progress. Found 2.' },
      { type: 'complete', content: 'done' })
    expect(liveChecklist.value).toBeNull()
  })

  describe('a checklist closed after the reply (JF-974)', () => {
    const open: ChecklistItem[] = [
      { content: 'Synthesize the scenarios', status: 'in_progress', activeForm: 'Synthesizing the scenarios' },
      { content: 'Document the sources', status: 'pending', activeForm: 'Documenting the sources' },
    ]

    async function afterTurnWithOpenList() {
      const liveChecklist = ref<ChecklistItem[] | null>(null)
      await mountStream(onConversation(42, { liveChecklist }))
      await turn(streamOn(42), 42,
        { type: 'tool_call', id: 'tc1', name: 'checklist', arguments: JSON.stringify({ items: open }),
          resultText: 'Checklist updated successfully (2 items).' },
        { type: 'complete', content: 'Six scenarios, with sources.' })
      return liveChecklist
    }

    it('takes the list the checklist cue carries, the items the reply finished done', async () => {
      const liveChecklist = await afterTurnWithOpenList()
      const closed = open.map(item => ({ ...item, status: 'completed' }))

      streamOn(42).cue('checklist', { items: closed })

      expect(liveChecklist.value).toEqual(closed)
    })

    it('keeps the list it has when a checklist cue carries no list of steps', async () => {
      const liveChecklist = await afterTurnWithOpenList()

      streamOn(42).cue('checklist', {})
      streamOn(42).cue('checklist', { items: [{ content: 'Synthesize the scenarios', status: 'done' }] })

      expect(liveChecklist.value).toEqual(open)
    })
  })

  it('marks what streamed as stopped when the turn ends stopped', async () => {
    const deps = onConversation(42)
    await mountStream(deps)
    await turn(streamOn(42), 42, { type: 'token', content: 'Half an answer' }, { type: 'stopped' })
    expect(contents(deps)).toEqual([['assistant', 'Half an answer\n\n_(stopped)_']])
    expect(deps.streaming.value).toBe(false)

    await turn(streamOn(42), 42, { type: 'stopped' })
    expect(contents(deps).at(-1)).toEqual(['assistant', '_(stopped before any response)_'])
  })

  /** The saved row of a round that ran call `callId`, which hydration hangs the call on. */
  const savedRound = (id: number, callId: string): Message => ({ id, role: 'assistant', content: null, createdAt: '',
    toolCalls: [{ id: callId, name: 'exec', icon: 'wrench', arguments: '{}', resultText: 'ok', resultStructured: null }] })

  it('drops the calls an errored bubble streamed once a merge shows them on their saved rows', async () => {
    let failed = false
    const deps = onConversation(42, {
      mergeSavedRows: vi.fn(async () => {
        if (failed) deps.messages.value = [savedRound(5, 'tc1'), ...deps.messages.value]
      }),
    })
    await mountStream(deps)
    await turn(streamOn(42), 42, { type: 'tool_call', id: 'tc1', name: 'exec', arguments: '{}', resultText: 'ok' })
    failed = true
    streamOn(42).send({ type: 'error', content: '**Provider error** — try again.' })
    await flushPromises()

    const bubble = deps.messages.value.at(-1)!
    expect(bubble._local).toBe(true)
    expect(bubble.toolCalls).toEqual([])
  })

  it('drops the calls an open bubble streamed once a merge brings in the rows of the rounds that made them', async () => {
    let release!: () => void
    const deps = onConversation(42, {
      mergeSavedRows: vi.fn(() => new Promise<void>((resolve) => {
        release = () => {
          deps.messages.value = [savedRound(5, 'tc1'), ...deps.messages.value]
          resolve()
        }
      })),
    })
    await mountStream(deps)
    const stream = streamOn(42)
    stream.send({ type: 'init', conversationId: 42 })
    await flushPromises()
    stream.send({ type: 'tool_call', id: 'tc1', name: 'exec', arguments: '{}', resultText: 'ok' })
    stream.send({ type: 'tool_call', id: 'tc2', name: 'exec', arguments: '{}', resultText: 'ok' })
    release()
    await flushPromises()

    expect(deps.messages.value.at(-1)!.toolCalls!.map(tc => tc.id)).toEqual(['tc2'])
    expect(deps.streaming.value).toBe(true)
  })

  describe('each call of a round as it starts and ends (JF-713)', () => {
    const SPAWN_ARGS = '{"runtime":"acp","label":"telegram-name-wrap","edit_jclaw":true}'
    // As ParallelToolExecutor sends them: a status whose content is the call's start or end.
    const started = (id: string, name: string, args = '{}', icon = 'wrench') =>
      ({ type: 'status', content: JSON.stringify({ toolStart: { id, name, icon, arguments: args } }) })
    const ended = (id: string, resultText?: string) =>
      ({ type: 'status', content: JSON.stringify({ toolEnd: resultText === undefined ? { id } : { id, resultText } }) })
    const saved = (id: string, name: string, resultText: string) =>
      ({ type: 'tool_call', id, name, icon: 'wrench', arguments: '{}', resultText })

    it('lists the round\'s calls as they start, each unfinished until it ends with its result', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      await turn(streamOn(42), 42, started('c1', 'subagent_spawn', SPAWN_ARGS, 'users'), started('c2', 'jclaw_api'))

      expect(deps.messages.value[0]!.toolCalls).toEqual([
        { id: 'c1', name: 'subagent_spawn', icon: 'users', arguments: SPAWN_ARGS, resultText: null, resultStructured: null, _expanded: false, _running: true, _unsaved: true },
        { id: 'c2', name: 'jclaw_api', icon: 'wrench', arguments: '{}', resultText: null, resultStructured: null, _expanded: false, _running: true, _unsaved: true },
      ])
      expect(deps.messages.value[0]!.toolCallsCollapsed).toBe(false)
      expect(api.unfinishedCalls.value).toEqual(['c1', 'c2'])
      expect(api.streamStatus.value, 'a call\'s start is no status text').toBe('')

      streamOn(42).send(ended('c2', 'HTTP 200'))
      await flushPromises()
      expect(deps.messages.value[0]!.toolCalls).toEqual([
        { id: 'c1', name: 'subagent_spawn', icon: 'users', arguments: SPAWN_ARGS, resultText: null, resultStructured: null, _expanded: false, _running: true, _unsaved: true },
        { id: 'c2', name: 'jclaw_api', icon: 'wrench', arguments: '{}', resultText: 'HTTP 200', resultStructured: null, _expanded: false, _unsaved: true },
      ])
      expect(deps.messages.value[0]!.toolCalls![1], 'closed while c1 runs').not.toHaveProperty('_running')
      expect(api.unfinishedCalls.value).toEqual(['c1'])

      streamOn(42).send(ended('c1', 'started'))
      await flushPromises()
      expect(deps.messages.value[0]!.toolCalls!.map(tc => [tc.id, tc.resultText, tc._expanded]), 'the last call to end opens')
        .toEqual([['c1', 'started', true], ['c2', 'HTTP 200', false]])
    })

    it('carries a structured result the end brings, and leaves a row as it was for an end frame with no result', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      const results = { results: [{ title: 'A', url: 'https://a.example' }] }
      await turn(streamOn(42), 42, started('c1', 'web_search'), started('c2', 'exec'),
        { type: 'status', content: JSON.stringify({ toolEnd: { id: 'c1', resultText: 'found 1', resultStructured: results } }) },
        ended('c2'))

      const [search, exec] = deps.messages.value[0]!.toolCalls!
      expect(search!.resultStructured).toEqual(results)
      expect(search!._expanded, 'it ended while exec ran').toBe(false)
      expect(exec!.resultText).toBeNull()
      expect(exec!._expanded).toBe(false)
      expect(exec!._running, 'an end with no result still ends the call').toBeUndefined()
      expect(api.unfinishedCalls.value).toEqual([])
    })

    it('keeps one row per call once the round\'s tool_call frames come, with what they carry', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      await turn(streamOn(42), 42, started('c1', 'exec'), started('c2', 'exec'), ended('c2', 'two'), ended('c1', 'one'),
        saved('c1', 'exec', 'one, saved'), saved('c2', 'exec', 'two, saved'))

      expect(deps.messages.value[0]!.toolCalls!.map(tc => [tc.id, tc.resultText, tc._expanded, tc._unsaved]))
        .toEqual([['c1', 'one, saved', true, undefined], ['c2', 'two, saved', false, undefined]])
      expect(api.unfinishedCalls.value).toEqual([])
    })

    it('drops the calls of a round the stop left unsaved, as a reload shows the turn, and keeps a saved round\'s', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      await turn(streamOn(42), 42, started('c0', 'exec'), ended('c0', 'zero'), saved('c0', 'exec', 'zero'),
        started('c1', 'exec'), started('c2', 'exec'), ended('c2', 'two'), { type: 'stopped' })

      const bubble = deps.messages.value[0]!
      expect(bubble._stopped).toBe(true)
      expect(bubble.toolCalls!.map(tc => tc.id)).toEqual(['c0'])
      expect(api.unfinishedCalls.value).toEqual([])
    })

    it('ends a call only by its own end or tool_call frame, not by another\'s', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      await turn(streamOn(42), 42, started('c1', 'subagent_spawn'), started('c2', 'exec'),
        // A coding run's harness reports its own steps as tool_call frames with no id (SubagentAcpRunner).
        { type: 'tool_call', id: null, name: 'Edit', icon: 'harness', arguments: '{}', resultText: '' },
        { type: 'status', content: 'Using tool: exec' })
      expect(api.unfinishedCalls.value).toEqual(['c1', 'c2'])

      streamOn(42).send(saved('c2', 'exec', 'ok'))
      await flushPromises()
      expect(api.unfinishedCalls.value).toEqual(['c1'])
      const exec = deps.messages.value[0]!.toolCalls!.find(tc => tc.id === 'c2')!
      expect(exec.resultText).toBe('ok')
      expect(exec, 'its tool_call frame ends it when no end came').not.toHaveProperty('_running')
    })

    it('gives each call of a round its own row when their ids are blank, as Ollama\'s native API sends them', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      await turn(streamOn(42), 42, started('', 'exec'), started('', 'web_fetch'))
      expect(deps.messages.value[0]!.toolCalls, 'a start with no id could be any call of its round').toBeUndefined()
      expect(api.unfinishedCalls.value).toEqual([])

      streamOn(42).send(ended('', 'one'))
      streamOn(42).send(saved('', 'exec', 'one'))
      streamOn(42).send(saved('', 'web_fetch', 'two'))
      await flushPromises()
      expect(deps.messages.value[0]!.toolCalls!.map(tc => [tc.name, tc.resultText, tc._expanded]))
        .toEqual([['exec', 'one', false], ['web_fetch', 'two', true]])
      expect(api.unfinishedCalls.value).toEqual([])
    })

    it('keeps two calls of a turn apart when they share an id, as an inline child\'s and its parent\'s can', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      await turn(streamOn(42), 42, started('call_0', 'subagent_spawn'), started('call_0', 'exec'))
      expect(api.unfinishedCalls.value).toEqual(['call_0', 'call_0'])

      streamOn(42).send(ended('call_0', 'child done'))
      streamOn(42).send(saved('call_0', 'exec', 'child done, saved'))
      await flushPromises()
      const rows = () => deps.messages.value[0]!.toolCalls!.map(tc => [tc.name, tc.resultText])
      expect(rows()).toEqual([['subagent_spawn', null], ['exec', 'child done, saved']])
      expect(api.unfinishedCalls.value, 'the parent\'s call still runs').toEqual(['call_0'])

      streamOn(42).send(ended('call_0', 'spawn done'))
      streamOn(42).send(saved('call_0', 'subagent_spawn', 'spawn done, saved'))
      await flushPromises()
      expect(rows()).toEqual([['subagent_spawn', 'spawn done, saved'], ['exec', 'child done, saved']])
      expect(api.unfinishedCalls.value).toEqual([])
    })

    it('gives a later round\'s call its own row when its id repeats a saved round\'s', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      await turn(streamOn(42), 42, started('c1', 'exec'), ended('c1', 'one'), saved('c1', 'exec', 'one'),
        started('c1', 'web_fetch'), ended('c1', 'two'))

      expect(deps.messages.value[0]!.toolCalls!.map(tc => [tc.name, tc.resultText, tc._expanded]))
        .toEqual([['exec', 'one', false], ['web_fetch', 'two', true]])
      expect(api.unfinishedCalls.value).toEqual([])
    })

    it('lists a call whose id an earlier turn\'s saved row holds, unfinished until its round is saved', async () => {
      const deps = onConversation(42)
      const earlier = savedRound(5, 'c1')
      deps.messages.value = [{ id: 4, role: 'user', content: 'run it', createdAt: '' }, earlier,
        { id: 6, role: 'user', content: 'now fetch the page', createdAt: '' }]
      const { api } = await mountStream(deps)
      const stream = streamOn(42)
      stream.send({ type: 'init', conversationId: 42, messageId: 6 })
      stream.send(started('c1', 'web_fetch'))
      await flushPromises()

      const bubble = deps.messages.value.at(-1)!
      expect(bubble.toolCalls).toEqual([
        { id: 'c1', name: 'web_fetch', icon: 'wrench', arguments: '{}', resultText: null, resultStructured: null, _expanded: false, _running: true, _unsaved: true },
      ])
      expect(api.unfinishedCalls.value).toEqual(['c1'])

      stream.send(ended('c1', 'fetched'))
      stream.send(saved('c1', 'web_fetch', 'fetched, saved'))
      await flushPromises()
      expect(bubble.toolCalls!.map(tc => [tc.id, tc.name, tc.resultText, tc._expanded, tc._running, tc._unsaved]))
        .toEqual([['c1', 'web_fetch', 'fetched, saved', true, undefined, undefined]])
      expect(earlier.toolCalls!.map(tc => [tc.id, tc.name, tc.resultText])).toEqual([['c1', 'exec', 'ok']])
      expect(earlier.toolCallsCollapsed, 'the earlier turn\'s row took no call from the bubble').toBeUndefined()
      expect(api.unfinishedCalls.value).toEqual([])
    })

    it('leaves a replayed call off the bubble when a saved row of its own turn shows it, a request steered in since included', async () => {
      const deps = onConversation(42)
      deps.messages.value = [{ id: 6, role: 'user', content: 'fetch the page', createdAt: '' }, savedRound(7, 'c1'),
        { id: 8, role: 'user', content: 'the second page too', createdAt: '', messageKind: 'steer_redirect' }]
      const { api } = await mountStream(deps)
      const stream = streamOn(42)
      stream.send({ type: 'init', conversationId: 42, messageId: 6 })
      stream.send(started('c1', 'exec'))
      stream.send(ended('c1', 'ok'))
      stream.send(saved('c1', 'exec', 'ok'))
      stream.send(started('c2', 'web_fetch'))
      await flushPromises()

      expect(deps.messages.value.at(-1)!.toolCalls!.map(tc => [tc.id, tc.name, tc._running])).toEqual([['c2', 'web_fetch', true]])
      expect(api.unfinishedCalls.value).toEqual(['c2'])
    })

    it('lists a round\'s calls from the frames after a resync, which leaves no row the starts before it listed', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      const stream = streamOn(42)
      stream.send({ type: 'init', conversationId: 42 }, '100')
      stream.send(started('c1', 'exec'), '101')
      stream.send(started('c2', 'web_fetch'), '102')
      await flushPromises()

      stream.send({ type: 'resync' }, '99')
      stream.send(ended('c1', 'one'), '110')
      stream.send(ended('c2', 'two'), '111')
      stream.send(saved('c1', 'exec', 'one'), '112')
      stream.send(saved('c2', 'web_fetch', 'two'), '113')
      await flushPromises()

      expect(deps.messages.value[0]!.toolCalls!.map(tc => [tc.id, tc.name, tc.resultText])).toEqual([
        ['c1', 'exec', 'one'],
        ['c2', 'web_fetch', 'two'],
      ])
      expect(api.unfinishedCalls.value).toEqual([])
    })

    it('counts no call between turns', async () => {
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      await turn(streamOn(42), 42, started('c1', 'exec'), { type: 'complete', content: 'done' })

      expect(api.unfinishedCalls.value).toEqual([])
    })
  })

  it('shows the error frame\'s text in a bubble that keeps its place, since no saved row matches it', async () => {
    const deps = onConversation(42)
    await mountStream(deps)
    await turn(streamOn(42), 42, { type: 'error', content: '**Provider error** — try again.' })
    expect(contents(deps)).toEqual([['assistant', '**Provider error** — try again.']])
    expect(deps.messages.value[0]!._local).toBe(true)
    expect(deps.streaming.value).toBe(false)
  })

  describe('resync and reconnect', () => {
    it('reloads the rows on a resync and rebuilds the turn from the frames after it', async () => {
      const deps = onConversation(42)
      await mountStream(deps)
      const stream = streamOn(42)
      stream.send({ type: 'init', conversationId: 42 }, '100')
      stream.send({ type: 'token', content: 'stale' }, '101')
      await flushPromises()
      ;(deps.mergeSavedRows as ReturnType<typeof vi.fn>).mockClear()

      // A reconnect whose last id was merged away: the init again, the resync, then what the server kept.
      stream.send({ type: 'init', conversationId: 42 }, '100')
      stream.send({ type: 'resync' }, '99')
      stream.send({ type: 'token', content: 'The whole reply so far' }, '104')
      await flushPromises()

      expect(deps.mergeSavedRows).toHaveBeenCalledWith(expect.objectContaining({ full: true }))
      expect(contents(deps)).toEqual([['assistant', 'The whole reply so far']])
      expect(deps.streaming.value).toBe(true)
    })

    it('keeps the same bubble through the server\'s resync then init, rebuilt from the frames after them', async () => {
      const liveChecklist = ref<ChecklistItem[] | null>(null)
      const deps = onConversation(42, { liveChecklist })
      await mountStream(deps)
      const stream = streamOn(42)
      const items = [{ content: 'Write it', status: 'in_progress', activeForm: 'Writing it' }]
      stream.send({ type: 'init', conversationId: 42 }, '100')
      stream.send({ type: 'token', content: 'stale' }, '101')
      stream.send({ type: 'tool_call', id: 'tc1', name: 'checklist', arguments: JSON.stringify({ items }),
        resultText: 'Checklist updated successfully (1 items).' }, '102')
      await flushPromises()
      const bubble = deps.messages.value.at(-1)!

      // The resync stands first when nothing before the init was dropped.
      stream.send({ type: 'resync' }, '99')
      stream.send({ type: 'init', conversationId: 42 }, '100')
      stream.send({ type: 'token', content: 'The whole reply' }, '130')
      await flushPromises()

      expect(deps.messages.value).toEqual([bubble])
      expect(bubble.content).toBe('The whole reply')
      expect(liveChecklist.value).toEqual(items)
      expect(deps.streaming.value).toBe(true)
    })

    it('drops the replayed calls that the resync\'s reload shows on their saved rows', async () => {
      const deps = onConversation(42)
      let finishReload!: () => void
      deps.mergeSavedRows = vi.fn(async (opts?: { full?: boolean }) => {
        if (!opts?.full) return
        await new Promise<void>((resolve) => {
          finishReload = resolve
        })
        deps.messages.value = [{ id: 5, role: 'assistant', content: null, createdAt: '',
          toolCalls: [{ id: 'tc1', name: 'exec', icon: 'wrench', arguments: '{}', resultText: 'ok', resultStructured: null }] },
        ...deps.messages.value]
      })
      await mountStream(deps)
      const stream = streamOn(42)
      stream.send({ type: 'init', conversationId: 42 }, '100')
      await flushPromises()

      stream.send({ type: 'resync' }, '99')
      stream.send({ type: 'tool_call', id: 'tc1', name: 'exec', arguments: '{}', resultText: 'ok' }, '110')
      stream.send({ type: 'tool_call', id: 'tc2', name: 'exec', arguments: '{}', resultText: 'ok' }, '111')
      expect(deps.messages.value.at(-1)!.toolCalls!.map(tc => tc.id)).toEqual(['tc1', 'tc2'])
      finishReload()
      await flushPromises()

      expect(deps.messages.value.at(-1)!.toolCalls!.map(tc => tc.id)).toEqual(['tc2'])
    })

    it('leaves a turn whose init arrived while the open read was out, whatever that read says', async () => {
      let release!: (status: ConversationQueueStatus) => void
      const deps = onConversation(42, {
        readQueue: vi.fn(() => new Promise<ConversationQueueStatus>((resolve) => {
          release = resolve
        })),
      })
      await mountStream(deps)
      const stream = streamOn(42)
      stream.open()
      stream.send({ type: 'init', conversationId: 42 })
      stream.send({ type: 'token', content: 'Started after the read' })
      release(IDLE)
      await flushPromises()

      expect(contents(deps)).toEqual([['assistant', 'Started after the read']])
      expect(deps.streaming.value).toBe(true)
    })

    it('drops a turn that ended while the stream was away and loads its saved rows instead', async () => {
      const queue = { status: BUSY }
      const deps = onConversation(42, { readQueue: vi.fn(async () => queue.status) })
      await mountStream(deps)
      const stream = streamOn(42)
      await turn(stream, 42, { type: 'token', content: 'Half' })
      ;(deps.mergeSavedRows as ReturnType<typeof vi.fn>).mockClear()

      queue.status = IDLE
      stream.open()
      await flushPromises()

      expect(deps.messages.value).toEqual([])
      expect(deps.streaming.value).toBe(false)
      expect(deps.mergeSavedRows).toHaveBeenCalledTimes(1)
    })

    it('drops an open turn whose terminal it missed when the next turn\'s init arrives', async () => {
      const deps = onConversation(42)
      await mountStream(deps)
      const stream = streamOn(42)
      stream.send({ type: 'init', conversationId: 42 }, '1')
      stream.send({ type: 'token', content: 'Half' }, '2')
      stream.send({ type: 'init', conversationId: 42 }, '9')
      stream.send({ type: 'token', content: 'Next' }, '10')
      await flushPromises()

      expect(contents(deps)).toEqual([['assistant', 'Next']])
    })

    it('reopens a stream the browser gave up on with the last id it got, backing off 5 s doubling to 60 s, ten times', async () => {
      vi.useFakeTimers()
      try {
        const deps = onConversation(42)
        await mountStream(deps)
        const first = streamOn(42)
        first.open()
        first.send({ type: 'init', conversationId: 42 }, '1700000000000001')
        first.send({ type: 'token', content: 'Half' }, '1700000000000002')
        await vi.advanceTimersByTimeAsync(0)
        first.fail()

        const delays: number[] = []
        for (const delay of [5, 10, 20, 40, 60, 60, 60, 60, 60, 60]) {
          await vi.advanceTimersByTimeAsync(delay * 1000 - 1)
          expect(openStreamsOn(42)).toEqual([])
          await vi.advanceTimersByTimeAsync(1)
          const retry = streamOn(42)
          expect(retry.url).toBe('/api/conversations/42/stream?caughtUp=true&lastEventId=1700000000000002')
          delays.push(delay)
          retry.fail()
        }
        expect(delays).toHaveLength(10)

        await vi.advanceTimersByTimeAsync(600_000)
        expect(FakeEventSource.all).toHaveLength(11)
        expect(openStreamsOn(42)).toEqual([])
        // Given up: the turn is dropped, and its saved rows show in its place.
        expect(deps.streaming.value).toBe(false)
        expect(deps.messages.value).toEqual([])
        expect(deps.mergeSavedRows).toHaveBeenLastCalledWith({ pairable: expect.any(Function) })
      }
      finally {
        vi.useRealTimers()
      }
    })
  })

  describe('cues (JF-208)', () => {
    it('reads the queue once on a queue cue, and merges no rows', async () => {
      const deps = onConversation(42)
      await mountStream(deps)
      await flushPromises()
      const reads = (deps.readQueue as ReturnType<typeof vi.fn>).mock.calls.length
      const merges = (deps.mergeSavedRows as ReturnType<typeof vi.fn>).mock.calls.length

      streamOn(42).cue('queue')
      await flushPromises()

      expect((deps.readQueue as ReturnType<typeof vi.fn>).mock.calls.slice(reads)).toEqual([[]])
      expect(deps.mergeSavedRows).toHaveBeenCalledTimes(merges)
    })

    it('merges the saved rows once on a rows cue while no turn runs', async () => {
      const deps = onConversation(42)
      await mountStream(deps)
      await flushPromises()
      const merges = (deps.mergeSavedRows as ReturnType<typeof vi.fn>).mock.calls.length

      streamOn(42).cue('rows')
      await flushPromises()

      expect((deps.mergeSavedRows as ReturnType<typeof vi.fn>).mock.calls.slice(merges))
        .toEqual([[{ pairable: expect.any(Function) }]])
    })

    it('leaves a rows cue during a turn to the merge its terminal frame runs, and opens no bubble for it', async () => {
      const deps = onConversation(42)
      await mountStream(deps)
      streamOn(42).send({ type: 'init', conversationId: 42 })
      streamOn(42).send({ type: 'token', content: 'Work' })
      await flushPromises()
      const merges = (deps.mergeSavedRows as ReturnType<typeof vi.fn>).mock.calls.length

      streamOn(42).cue('rows')
      streamOn(42).cue('rows')
      await flushPromises()
      expect(deps.mergeSavedRows).toHaveBeenCalledTimes(merges)
      expect(deps.messages.value.map(m => m.content)).toEqual(['Work'])

      streamOn(42).send({ type: 'complete', content: 'Work done.' })
      await flushPromises()
      expect(deps.mergeSavedRows).toHaveBeenCalledTimes(merges + 1)
    })
  })

  describe('a stream that gave up', () => {
    /** Fails the stream on 42 and each of its ten retries, as an error status would. */
    async function giveUp() {
      streamOn(42).fail()
      for (const delay of [5, 10, 20, 40, 60, 60, 60, 60, 60, 60]) {
        await vi.advanceTimersByTimeAsync(delay * 1000)
        streamOn(42).fail()
      }
      expect(openStreamsOn(42)).toEqual([])
    }

    it('starts its backoff over once a retry opens', async () => {
      vi.useFakeTimers()
      try {
        const deps = onConversation(42)
        await mountStream(deps)
        streamOn(42).fail()
        await vi.advanceTimersByTimeAsync(5000)
        streamOn(42).open()
        streamOn(42).fail()

        await vi.advanceTimersByTimeAsync(4999)
        expect(openStreamsOn(42)).toEqual([])
        await vi.advanceTimersByTimeAsync(1)
        expect(openStreamsOn(42)).toHaveLength(1)
      }
      finally {
        vi.useRealTimers()
      }
    })

    it('opens again when a send there is answered', async () => {
      vi.useFakeTimers()
      try {
        serveTurnStart(() => ({ status: 'started', conversationId: 42 }))
        const streamUp = ref(false)
        const deps = onConversation(42, { streamUp })
        const { api } = await mountStream(deps)
        expect(streamUp.value).toBe(true)
        await giveUp()
        expect(streamUp.value).toBe(false)

        deps.input.value = 'hello?'
        await api.sendMessage()
        await vi.advanceTimersByTimeAsync(0)

        expect(openStreamsOn(42)).toHaveLength(1)
        expect(streamUp.value).toBe(true)
      }
      finally {
        vi.useRealTimers()
      }
    })

    it('opens again when the event bus reconnects', async () => {
      vi.useFakeTimers()
      try {
        const deps = onConversation(42)
        await mountStream(deps)
        await giveUp()

        for (const handler of bus.openHandlers) handler()

        expect(openStreamsOn(42)).toHaveLength(1)
      }
      finally {
        vi.useRealTimers()
      }
    })
  })

  describe('a stream a restart cut off (JF-1187)', () => {
    it('reconnects as soon as the event bus does, mid-backoff, and drops the turn the restart ended', async () => {
      vi.useFakeTimers()
      try {
        const readQueue = vi.fn(async () => BUSY)
        const deps = onConversation(42, { readQueue })
        await mountStream(deps)
        const first = streamOn(42)
        first.open()
        first.send({ type: 'init', conversationId: 42 }, '7')
        first.send({ type: 'token', content: 'Restart requested and accepted' }, '8')
        await vi.advanceTimersByTimeAsync(0)
        expect(deps.streaming.value).toBe(true)

        // The restart narrator's 503: the browser gives up, and the stream waits 5 s before its next try.
        first.fail()
        await vi.advanceTimersByTimeAsync(1000)
        expect(openStreamsOn(42)).toEqual([])

        readQueue.mockResolvedValue(IDLE)
        for (const handler of bus.openHandlers) handler()
        const back = streamOn(42)
        expect(back.url).toBe('/api/conversations/42/stream?caughtUp=true&lastEventId=8')
        back.open()
        await vi.advanceTimersByTimeAsync(0)

        expect(deps.streaming.value).toBe(false)
        expect(deps.messages.value).toEqual([])
        await vi.advanceTimersByTimeAsync(60_000)
        expect(FakeEventSource.all.filter(s => s.url.startsWith('/api/conversations/42/'))).toEqual([first, back])
      }
      finally {
        vi.useRealTimers()
      }
    })

    it('stays closed when the event bus reconnects after the page left the conversation', async () => {
      vi.useFakeTimers()
      try {
        const deps = onConversation(42)
        await mountStream(deps)
        streamOn(42).fail()
        deps.selectedConvoId.value = null
        deps.followedConvoId.value = null
        await vi.advanceTimersByTimeAsync(0)

        for (const handler of bus.openHandlers) handler()
        await vi.advanceTimersByTimeAsync(60_000)

        expect(FakeEventSource.all.filter(s => s.url.startsWith('/api/conversations/42/'))).toHaveLength(1)
      }
      finally {
        vi.useRealTimers()
      }
    })
  })

  describe('leaving and Stop', () => {
    it('closes the stream on a switch and on unmount, without stopping the turn', async () => {
      const stopped = vi.fn(() => ({ stopped: true }))
      registerEndpoint('/api/conversations/42/stop', { method: 'POST', handler: stopped })
      const deps = onConversation(42)
      const { wrapper } = await mountStream(deps)
      await turn(streamOn(42), 42, { type: 'token', content: 'working' })

      deps.selectedConvoId.value = 7
      expect(openStreamsOn(42)).toEqual([])
      expect(deps.streaming.value).toBe(false)

      deps.followedConvoId.value = 7
      const seven = streamOn(7)
      wrapper.unmount()
      expect(seven.closed).toBe(true)
      await flushPromises()
      expect(stopped).not.toHaveBeenCalled()
    })

    it('posts the stop endpoint of the conversation the stream runs in, and the stopped frame ends the bubble', async () => {
      // As the server does: the stopped frame is published before the stop answers.
      const stopped = vi.fn(() => {
        streamOn(42).send({ type: 'stopped' })
        return { stopped: true }
      })
      registerEndpoint('/api/conversations/42/stop', { method: 'POST', handler: stopped })
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      await turn(streamOn(42), 42, { type: 'token', content: 'long task' })

      api.stopStreaming()
      await vi.waitFor(() => expect(deps.readQueue).toHaveBeenLastCalledWith())
      expect(stopped).toHaveBeenCalledTimes(1)
      expect(deps.focusInput).toHaveBeenCalled()
      expect(deps.streaming.value).toBe(false)
      expect(contents(deps)).toEqual([['assistant', 'long task\n\n_(stopped)_']])
    })

    it('ends the turn stopped when the stop answers that it stopped and its frame has not come', async () => {
      registerEndpoint('/api/conversations/42/stop', { method: 'POST', handler: () => ({ stopped: true }) })
      const deps = onConversation(42, { readQueue: vi.fn(async () => BUSY) })
      const { api } = await mountStream(deps)
      await turn(streamOn(42), 42, { type: 'token', content: 'long task' })

      api.stopStreaming()

      await vi.waitFor(() => expect(deps.streaming.value).toBe(false))
      expect(contents(deps)).toEqual([['assistant', 'long task\n\n_(stopped)_']])
      streamOn(42).send({ type: 'stopped' })
      expect(contents(deps)).toEqual([['assistant', 'long task\n\n_(stopped)_']])
    })

    it('drops the turn after a stop that found it already over, when its terminal frame never comes', async () => {
      registerEndpoint('/api/conversations/42/stop', { method: 'POST', handler: () => ({ stopped: false }) })
      const queue = { status: BUSY }
      const deps = onConversation(42, { readQueue: vi.fn(async () => queue.status) })
      const { api } = await mountStream(deps)
      await turn(streamOn(42), 42, { type: 'token', content: 'long task' })

      queue.status = IDLE
      api.stopStreaming()

      await vi.waitFor(() => expect(deps.streaming.value).toBe(false))
      expect(deps.messages.value).toEqual([])
      expect(deps.mergeSavedRows).toHaveBeenLastCalledWith({ pairable: expect.any(Function) })
    })

    it('is a no-op when no turn is open', async () => {
      const stopped = vi.fn(() => ({ stopped: true }))
      registerEndpoint('/api/conversations/42/stop', { method: 'POST', handler: stopped })
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      api.stopStreaming()
      await flushPromises()
      expect(stopped).not.toHaveBeenCalled()
      expect(deps.focusInput).not.toHaveBeenCalled()
    })

    it('makes a send after Stop wait for the stop to finish', async () => {
      let release!: () => void
      const gate = new Promise<void>((resolve) => {
        release = resolve
      })
      registerEndpoint('/api/conversations/42/stop', {
        method: 'POST',
        handler: async () => {
          await gate
          return { stopped: true }
        },
      })
      const bodies = serveTurnStart(() => ({ status: 'started', conversationId: 42 }))
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      await turn(streamOn(42), 42, { type: 'token', content: 'long task' })

      api.stopStreaming()
      deps.input.value = 'next'
      const sent = api.sendMessage()
      await flushPromises()
      expect(bodies).toEqual([])
      release()
      await sent
      await flushPromises()
      expect(bodies.map(b => b.message)).toEqual(['next'])
    })

    it('still sends when the stop POST fails', async () => {
      registerEndpoint('/api/conversations/42/stop', {
        method: 'POST',
        handler: () => {
          throw new Error('boom')
        },
      })
      vi.spyOn(console, 'error').mockImplementation(() => {})
      const bodies = serveTurnStart(() => ({ status: 'started', conversationId: 42 }))
      const deps = onConversation(42)
      const { api } = await mountStream(deps)
      await turn(streamOn(42), 42, { type: 'token', content: 'long task' })

      api.stopStreaming()
      await send(api, deps, 'next')
      expect(bodies.map(b => b.message)).toEqual(['next'])
    })
  })
})
