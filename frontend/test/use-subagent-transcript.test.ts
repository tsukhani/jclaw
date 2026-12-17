import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h, nextTick, ref, watch } from 'vue'
import type { Message, MessageAttachment } from '~/types/api'
import type { SubagentRunStatus } from '~/utils/subagent-status'
import { hydrateToolCalls } from '~/utils/tool-calls'
import { LOOKBACK_READ_PERIOD_MS, useSubagentTranscript, type UseSubagentTranscript } from '~/composables/useSubagentTranscript'
import { FakeEventSource, fakeConversationStreams } from './conversation-stream'

// The tab's /api/events client: the test hands it events and reconnects, as the server and the browser would.
const bus = vi.hoisted(() => ({
  handlers: [] as Array<{ type: string, handler: (data: unknown, type: string) => void }>,
  opens: [] as Array<() => void>,
}))
vi.mock('~/composables/useEventBus', async () => {
  const { getCurrentInstance, onUnmounted } = await import('vue')
  const removeOnUnmount = <T>(list: T[], item: T) => {
    if (getCurrentInstance()) onUnmounted(() => list.splice(list.indexOf(item), 1))
  }
  return {
    useEventBus: () => ({
      on: () => {},
      off: () => {},
      onEvent: (type: string, handler: (data: unknown, type: string) => void) => {
        const entry = { type, handler }
        bus.handlers.push(entry)
        removeOnUnmount(bus.handlers, entry)
      },
      onOpen: (handler: () => void) => {
        bus.opens.push(handler)
        removeOnUnmount(bus.opens, handler)
      },
    }),
  }
})

function emit(type: string, data: unknown) {
  for (const { type: on, handler } of [...bus.handlers]) if (on === type) handler(data, type)
}

/** The bus event the server sends each time rows commit in a running subagent's own conversation. */
function rowsSaved(childConversationId: number) {
  emit('subagentrun.rows', { runId: 7, childConversationId })
}

beforeEach(() => {
  fakeConversationStreams()
  bus.handlers.length = 0
  bus.opens.length = 0
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

type Row = Record<string, unknown> & { id: number }

function row(id: number, o: Record<string, unknown> = {}): Row {
  return { id, role: 'assistant', content: `reply ${id}`, createdAt: '2026-09-13T00:00:00Z', ...o }
}

function callRow(id: number, callId: string, o: Record<string, unknown> = {}): Row {
  return row(id, { content: null, toolCalls: [{ id: callId, function: { name: 'web_search', arguments: '{}' } }], ...o })
}

function resultRow(id: number, callId: string, o: Record<string, unknown> = {}): Row {
  return row(id, { role: 'tool', content: `${callId} result`, toolResults: callId, ...o })
}

/** `seconds` after the run began, as a row's createdAt. */
function at(seconds: number): string {
  return new Date(Date.parse('2026-09-13T00:00:00Z') + seconds * 1000).toISOString()
}

function image(uuid: string): MessageAttachment {
  return { uuid, originalFilename: `${uuid}.png`, mimeType: 'image/png', sizeBytes: 10, kind: 'IMAGE', generated: true }
}

// Each test serves its own conversation id: the transcript cache is module-level by design.
function serve(convoId: number, initial: Row[]) {
  const server = {
    rows: [...initial],
    asked: [] as string[],
    /** The ids each answered read carried, in the order of `asked`'s answered entries. */
    served: [] as number[][],
    /** When each request of `asked` arrived. */
    times: [] as number[],
    gate: null as Promise<void> | null,
    failing: false,
  }
  registerEndpoint(`/api/conversations/${convoId}/messages`, async (event) => {
    if (server.gate) await server.gate
    const { getQuery, setResponseStatus } = await import('h3')
    const query = getQuery(event) as Record<string, string>
    server.times.push(Date.now())
    if (server.failing) {
      server.asked.push(`failed ${query.after ?? query.offset}`)
      setResponseStatus(event, 500)
      return { type: 'error', code: 'internal', message: 'boom' }
    }
    // The endpoint's paging: 200 rows unless asked, 500 at most, oldest first, by offset or after a message id.
    const limit = Math.min(Number(query.limit) || 200, 500)
    const page = query.after != null
      ? server.rows.filter(r => r.id > Number(query.after)).slice(0, limit)
      : server.rows.slice(Number(query.offset) || 0, (Number(query.offset) || 0) + limit)
    server.asked.push(query.after != null ? `after ${query.after}` : `offset ${Number(query.offset) || 0}`)
    server.served.push(page.map(r => r.id))
    return structuredClone(page)
  })
  return server
}

/** Holds every read `server` answers from here on until the returned function is called. */
function hold(server: ReturnType<typeof serve>): () => void {
  let release!: () => void
  server.gate = new Promise((resolve) => {
    release = resolve
  })
  return () => {
    server.gate = null
    release()
  }
}

async function mountTranscript(convoId: number, initial: SubagentRunStatus) {
  const status = ref<SubagentRunStatus>(initial)
  let api!: UseSubagentTranscript
  const wrapper = await mountSuspended(defineComponent({
    setup() {
      api = useSubagentTranscript(convoId, status)
      return () => h('div')
    },
  }))
  return { wrapper, status, api }
}

function ids(api: UseSubagentTranscript) {
  return api.messages.value.map(m => m.id)
}

/** Each row that shows calls or attachments, as a reload hydrates them: its id, its calls' results, its attachments. */
function placed(rows: Message[]) {
  return rows.filter(m => m.toolCalls?.length || m.attachments?.length).map(m =>
    `${m.id}: ${(m.toolCalls ?? []).map(tc => `${tc.id}=${tc.resultText}`).join(', ')} | ${(m.attachments ?? []).map(a => a.uuid).join(', ')}`)
}

function reload(rows: Row[]): Message[] {
  const hydrated = structuredClone(rows) as unknown as Message[]
  hydrateToolCalls(hydrated as unknown as Array<Record<string, unknown>>)
  return hydrated
}

async function settle() {
  for (let i = 0; i < 5; i++) await flushPromises()
}

const START = Date.parse('2026-09-13T00:00:00Z')

/** Fake timers from the run's start, so a row saved now carries the time the panel's lookback reads measure from. */
function fakeClock() {
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'], now: START })
}

/** Lets `ms` pass on the fake clock, then lets every read it started finish. */
async function wait(ms: number) {
  await vi.advanceTimersByTimeAsync(ms)
  await settle()
}

function now(): string {
  return new Date().toISOString()
}

describe('useSubagentTranscript', () => {
  it('hydrates tool calls and applies the chat page\'s collapse defaults on first load', async () => {
    serve(101, [
      row(1, { role: 'user', content: 'go' }),
      callRow(2, 'c1'),
      row(3, { role: 'tool', content: 'found it', toolResults: 'c1' }),
      row(4, { content: 'done', reasoning: 'thinking hard' }),
    ])
    const { api, wrapper } = await mountTranscript(101, 'COMPLETED')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))

    const last = api.messages.value[3] as Message
    expect(last.toolCalls).toMatchObject([{ id: 'c1', name: 'web_search', resultText: 'found it', _expanded: true }])
    expect(last.toolCallsCollapsed).toBe(true)
    expect(last.thinkingCollapsed).toBe(true)
    wrapper.unmount()
  })

  // Each panel's own stream would hold one of the six connections a browser opens to a host over HTTP/1.1 for as long
  // as its run lasts: a few open panels and a chat tab would leave no connection for a fetch.
  it.each(['RUNNING', 'COMPLETED'] as const)('opens no connection of its own for a run that is %s', async (status) => {
    const convo = status === 'RUNNING' ? 102 : 1102
    serve(convo, [row(1)])
    const { api, wrapper } = await mountTranscript(convo, status)
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))

    expect(FakeEventSource.all).toEqual([])
    wrapper.unmount()
  })

  it('reads only the rows after the newest it shows when the bus says its child conversation saved rows, keeping the rows already shown', async () => {
    const server = serve(103, [row(1)])
    const { api, wrapper } = await mountTranscript(103, 'RUNNING')
    await vi.waitFor(() => expect(ids(api)).toEqual([1]))
    const first = api.messages.value[0]!
    first.thinkingCollapsed = false

    server.rows.push(callRow(2, 'c1'), resultRow(3, 'c1'))
    rowsSaved(103)

    await vi.waitFor(() => expect(ids(api)).toEqual([1, 2, 3]))
    expect(server.asked).toEqual(['offset 0', 'after 1'])
    expect(server.served).toEqual([[1], [2, 3]])
    expect(api.messages.value[0]).toBe(first)
    expect(first.thinkingCollapsed).toBe(false)
    wrapper.unmount()
  })

  it('reads nothing on rows another conversation saved, or on any other bus event', async () => {
    const server = serve(104, [row(1)])
    const { api, wrapper } = await mountTranscript(104, 'RUNNING')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))

    server.rows.push(row(2))
    rowsSaved(1104)
    emit('subagentrun.started', { runId: 7, childConversationId: 104 })
    emit('conversation.background_work', { conversationId: 104 })
    emit('subagentrun.rows', null)
    await settle()

    expect(server.asked).toEqual(['offset 0'])
    expect(ids(api)).toEqual([1])
    wrapper.unmount()
  })

  it('reads the rows saved while the bus was away once it connects again, while the run is running', async () => {
    const server = serve(106, [row(1)])
    const { api, status, wrapper } = await mountTranscript(106, 'RUNNING')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))

    server.rows.push(row(2))
    for (const reopen of bus.opens) reopen()
    await vi.waitFor(() => expect(ids(api)).toEqual([1, 2]))
    expect(server.asked).toEqual(['offset 0', 'after 0'])

    status.value = 'COMPLETED'
    await vi.waitFor(() => expect(server.asked).toHaveLength(3))
    // An ended run had its last read when it ended.
    for (const reopen of bus.opens) reopen()
    await settle()
    expect(server.asked).toEqual(['offset 0', 'after 0', 'offset 0'])
    wrapper.unmount()
  })

  it('reads once more after a read in flight, however many events arrived meanwhile', async () => {
    const server = serve(108, [row(1)])
    const { api, wrapper } = await mountTranscript(108, 'RUNNING')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))
    let release!: () => void
    server.gate = new Promise((resolve) => {
      release = resolve
    })

    server.rows.push(callRow(2, 'c1'))
    rowsSaved(108)
    await flushPromises()
    server.rows.push(resultRow(3, 'c1'), callRow(4, 'c2'), resultRow(5, 'c2'))
    for (let i = 0; i < 3; i++) rowsSaved(108)
    server.gate = null
    release()

    await vi.waitFor(() => expect(ids(api)).toEqual([1, 2, 3, 4, 5]))
    await settle()
    expect(server.asked).toEqual(['offset 0', 'after 1', 'after 5'])
    expect(server.served).toEqual([[1], [2, 3, 4, 5], []])
    wrapper.unmount()
  })

  it('runs a read asked just as the one in flight finishes, from a watcher that waits a tick on what that read changed', async () => {
    const server = serve(118, [row(1)])
    const status = ref<SubagentRunStatus>('RUNNING')
    let api!: UseSubagentTranscript
    let retried: Promise<void> | null = null
    const wrapper = await mountSuspended(defineComponent({
      setup() {
        api = useSubagentTranscript(118, status)
        watch(api.revision, async (now) => {
          if (now !== 2) return
          await Promise.resolve()
          server.rows.push(row(3))
          retried = api.retry()
        })
        return () => h('div')
      },
    }))
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))

    server.rows.push(row(2))
    rowsSaved(118)
    await vi.waitFor(() => expect(retried).not.toBeNull())
    await retried

    expect(server.asked).toEqual(['offset 0', 'after 1', 'offset 0'])
    expect(ids(api)).toEqual([1, 2, 3])
    wrapper.unmount()
  })

  // AC: every call and attachment shows once, on the row a reload shows it on, at every step of a running run.
  it('shows every call and attachment once, on the row a reload shows it on, at every step of a run', async () => {
    const server = serve(109, [row(1, { role: 'user', content: 'draw three things and describe them' })])
    const { api, wrapper } = await mountTranscript(109, 'RUNNING')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))
    // A turn of tool rounds alone, two of them saving an image on their call's row, then a reply that takes them all;
    // then a message sent into the child conversation and a second turn whose round has no reply yet.
    const steps: Row[][] = [
      [callRow(2, 'c1', { attachments: [image('a1')] })],
      [resultRow(3, 'c1')],
      [callRow(4, 'c2')],
      [resultRow(5, 'c2'), callRow(6, 'c3', { attachments: [image('a3')] })],
      [resultRow(7, 'c3')],
      [row(8, { content: 'Here are all three.' })],
      [row(9, { role: 'user', content: 'and one more' })],
      [callRow(10, 'c4', { attachments: [image('a4')] }), resultRow(11, 'c4')],
    ]

    for (const [i, saved] of steps.entries()) {
      server.rows.push(...saved)
      rowsSaved(109)
      await vi.waitFor(() => expect(ids(api)).toEqual(server.rows.map(r => r.id)))
      expect(placed(api.messages.value), `after step ${i + 1}`).toEqual(placed(reload(server.rows)))
    }

    expect(placed(api.messages.value)).toEqual([
      '8: c1=c1 result, c2=c2 result, c3=c3 result | a1, a3',
      '10: c4=c4 result | a4',
    ])
    expect(server.asked).toEqual(['offset 0', 'after 1', 'after 2', 'after 3', 'after 4', 'after 6', 'after 7', 'after 8', 'after 9'])
    expect(server.served.slice(1)).toEqual(steps.map(saved => saved.map(r => r.id)))
    wrapper.unmount()
  })

  it('reads, on a lookback, from the newest row a minute older than its newest, so a row that commits below one already read shows in its place', async () => {
    const server = serve(119, [
      row(1, { role: 'user', content: 'go', createdAt: at(0) }),
      callRow(2, 'c1', { createdAt: at(100) }),
      resultRow(3, 'c1', { createdAt: at(130) }),
      callRow(5, 'c2', { createdAt: at(160) }),
    ])
    const { api, wrapper } = await mountTranscript(119, 'RUNNING')
    await vi.waitFor(() => expect(ids(api)).toEqual([1, 2, 3, 5]))

    // Row 4 was saved before row 5 and committed after it, as a message sent into the child can race its own round.
    server.rows.splice(3, 0, row(4, { role: 'user', content: 'and this', createdAt: at(159) }))
    server.rows.push(resultRow(6, 'c2', { createdAt: at(170) }))
    for (const reopen of bus.opens) reopen()

    await vi.waitFor(() => expect(ids(api)).toEqual([1, 2, 3, 4, 5, 6]))
    expect(server.asked).toEqual(['offset 0', 'after 2'])
    expect(server.served[1]).toEqual([3, 4, 5, 6])
    expect(placed(api.messages.value)).toEqual(placed(reload(server.rows)))
    wrapper.unmount()
  })

  it.each([
    ['exactly a minute', 60_000, 'after 2'],
    ['a millisecond under a minute', 59_999, 'after 1'],
  ])('starts a lookback read at a row %s older than the newest, and not at a newer one', async (_, gap, asked) => {
    const convo = 120 + gap
    const newest = 100_000 + gap
    const server = serve(convo, [
      row(1, { createdAt: at(0) }),
      row(2, { createdAt: new Date(Date.parse(at(0)) + 100_000).toISOString() }),
      row(3, { createdAt: new Date(Date.parse(at(0)) + newest).toISOString() }),
    ])
    const { api, wrapper } = await mountTranscript(convo, 'RUNNING')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))

    for (const reopen of bus.opens) reopen()

    await vi.waitFor(() => expect(server.asked).toHaveLength(2))
    expect(server.asked[1]).toBe(asked)
    wrapper.unmount()
  })

  it('shows an attachment the server marks deleted as deleted on a row already shown, at the lookback read a period after the next round', async () => {
    fakeClock()
    const server = serve(110, [row(1, { role: 'user', content: 'draw a cat' }), row(2, { content: 'Here it is.', attachments: [image('cat')] })])
    const { api, wrapper } = await mountTranscript(110, 'RUNNING')
    await settle()
    const reply = api.messages.value[1]!
    const revision = api.revision.value

    server.rows[1] = { ...server.rows[1]!, attachments: [{ ...image('cat'), deleted: true }] }
    server.rows.push(callRow(3, 'c1'))
    rowsSaved(110)
    await settle()
    expect(ids(api)).toEqual([1, 2, 3])
    expect(reply.attachments).toEqual([image('cat')])
    expect(api.revision.value).toBe(revision + 1)

    await wait(LOOKBACK_READ_PERIOD_MS)
    expect(reply.attachments).toEqual([{ ...image('cat'), deleted: true }])
    expect(api.messages.value[1]).toBe(reply)
    expect(api.revision.value).toBe(revision + 2)
    expect(server.asked).toEqual(['offset 0', 'after 2', 'after 0'])
    wrapper.unmount()
  })

  it('shows an attachment the server marks deleted as deleted on a row already shown, once the run has ended', async () => {
    const server = serve(1110, [row(1, { role: 'user', content: 'draw a cat' }), row(2, { content: 'Here it is.', attachments: [image('cat')] })])
    const { api, status, wrapper } = await mountTranscript(1110, 'RUNNING')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))
    const reply = api.messages.value[1]!

    server.rows[1] = { ...server.rows[1]!, attachments: [{ ...image('cat'), deleted: true }] }
    status.value = 'COMPLETED'

    await vi.waitFor(() => expect(reply.attachments).toEqual([{ ...image('cat'), deleted: true }]))
    expect(api.messages.value[1]).toBe(reply)
    wrapper.unmount()
  })

  it('keeps the rows it shows when a read the bus asked for fails, says so, and reads again on the next event', async () => {
    const server = serve(121, [row(1), row(2)])
    const { api, wrapper } = await mountTranscript(121, 'RUNNING')
    await vi.waitFor(() => expect(ids(api)).toEqual([1, 2]))
    const shown = api.messages.value

    server.failing = true
    server.rows.push(row(3))
    rowsSaved(121)
    await vi.waitFor(() => expect(api.failed.value).toBe(true))
    expect(api.messages.value).toBe(shown)
    expect(ids(api)).toEqual([1, 2])
    expect(api.loaded.value).toBe(true)

    server.failing = false
    rowsSaved(121)
    await vi.waitFor(() => expect(ids(api)).toEqual([1, 2, 3]))
    expect(api.failed.value).toBe(false)
    // $fetch tries a GET that answers 500 once more before it throws.
    expect(server.asked).toEqual(['offset 0', 'failed 2', 'failed 2', 'after 2'])
    wrapper.unmount()
  })

  it('reads the whole transcript once more when the run ends', async () => {
    const server = serve(111, [row(1)])
    const { api, status, wrapper } = await mountTranscript(111, 'RUNNING')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))

    server.rows.push(row(2))
    status.value = 'COMPLETED'

    await vi.waitFor(() => expect(ids(api)).toEqual([1, 2]))
    expect(server.asked).toEqual(['offset 0', 'offset 0'])
    wrapper.unmount()
  })

  it('reads the whole transcript when the run ends during a read, though rows its last round saved are announced after it', async () => {
    const server = serve(122, [row(1), callRow(2, 'c1')])
    const { api, status, wrapper } = await mountTranscript(122, 'RUNNING')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))

    const release = hold(server)
    server.rows.push(row(4))
    rowsSaved(122)
    await flushPromises()
    // Row 3 commits below row 4: only the whole transcript brings it.
    server.rows.splice(2, 0, resultRow(3, 'c1'))
    status.value = 'COMPLETED'
    await nextTick()
    rowsSaved(122)
    release()

    await vi.waitFor(() => expect(server.asked).toHaveLength(3))
    await settle()
    expect(server.asked).toEqual(['offset 0', 'after 2', 'offset 0'])
    expect(ids(api)).toEqual([1, 2, 3, 4])
    expect(placed(api.messages.value)).toEqual(placed(reload(server.rows)))
    wrapper.unmount()
  })

  it('reads nothing once unmounted, whatever the bus says', async () => {
    const server = serve(112, [row(1)])
    const { api, wrapper } = await mountTranscript(112, 'RUNNING')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))
    const handler = bus.handlers.find(h => h.type === 'subagentrun.rows')!.handler

    wrapper.unmount()
    handler({ runId: 7, childConversationId: 112 }, 'subagentrun.rows')
    rowsSaved(112)
    await settle()

    expect(server.asked).toEqual(['offset 0'])
  })

  it('shows the cached transcript at once on remount, then catches up while RUNNING', async () => {
    const server = serve(113, [row(1)])
    const first = await mountTranscript(113, 'RUNNING')
    await vi.waitFor(() => expect(first.api.loaded.value).toBe(true))
    first.wrapper.unmount()

    server.rows.push(row(2))
    const second = await mountTranscript(113, 'RUNNING')
    expect(second.api.loaded.value).toBe(true)
    await vi.waitFor(() => expect(ids(second.api)).toEqual([1, 2]))
    server.rows.push(row(3))
    rowsSaved(113)
    await vi.waitFor(() => expect(ids(second.api)).toEqual([1, 2, 3]))
    second.wrapper.unmount()
  })

  it('refetches a finished run on every mount, so a reply a killed child persisted late still lands', async () => {
    const server = serve(114, [row(1)])
    const first = await mountTranscript(114, 'KILLED')
    await vi.waitFor(() => expect(first.api.loaded.value).toBe(true))
    first.wrapper.unmount()

    server.rows.push(row(2))
    const again = await mountTranscript(114, 'KILLED')
    expect(ids(again.api)).toEqual([1])
    await vi.waitFor(() => expect(ids(again.api)).toEqual([1, 2]))
    expect(server.asked).toEqual(['offset 0', 'offset 0'])
    again.wrapper.unmount()
  })

  it('reads every page of a long transcript and hydrates a turn that spans two pages', async () => {
    const rows = Array.from({ length: 1100 }, (_, i) => row(i + 1))
    rows[499] = callRow(500, 'c9')
    rows[500] = row(501, { role: 'tool', content: 'paged result', toolResults: 'c9' })
    const server = serve(115, rows)
    const { api, wrapper } = await mountTranscript(115, 'COMPLETED')

    await vi.waitFor(() => expect(api.messages.value).toHaveLength(1100))
    expect(server.asked).toEqual(['offset 0', 'offset 500', 'offset 1000'])
    expect(api.messages.value.at(-1)!.id).toBe(1100)
    const carrying = api.messages.value.filter(m => m.toolCalls?.some(tc => tc.id === 'c9'))
    expect(carrying.map(m => m.id)).toEqual([502])
    expect(carrying[0]!.toolCalls![0]!.resultText).toBe('paged result')
    wrapper.unmount()
  })

  it('sends no request queued behind an in-flight read once the panel has unmounted', async () => {
    const server = serve(116, [row(1)])
    let release!: () => void
    server.gate = new Promise((resolve) => {
      release = resolve
    })
    const { status, wrapper } = await mountTranscript(116, 'RUNNING')
    await flushPromises()

    status.value = 'COMPLETED'
    await nextTick()
    wrapper.unmount()
    release()
    await settle()
    await new Promise(resolve => setTimeout(resolve, 50))
    expect(server.asked).toEqual(['offset 0'])
  })

  it('requests no further page once the panel unmounts part way through a long transcript, and merges none of it', async () => {
    const server = serve(117, Array.from({ length: 700 }, (_, i) => row(i + 1)))
    let release!: () => void
    server.gate = new Promise((resolve) => {
      release = resolve
    })
    const { api, wrapper } = await mountTranscript(117, 'COMPLETED')
    await flushPromises()

    wrapper.unmount()
    release()
    await new Promise(resolve => setTimeout(resolve, 50))
    expect(server.asked).toEqual(['offset 0'])
    expect(api.messages.value).toHaveLength(0)
    expect(api.loaded.value).toBe(false)
  })
})

// A round's rows commit as one tool round does, a call row then its result; the server sends one event for each commit.
describe('useSubagentTranscript lookback reads', () => {
  /** Round `k` of a tool-only child run, saved now: a call row and its result row, after `others` rows no round saved. */
  function round(k: number, others = 0): Row[] {
    const id = 2 * k + others
    return [callRow(id, `c${k}`, { createdAt: now() }), resultRow(id + 1, `c${k}`, { createdAt: now() })]
  }

  function commitLate(server: ReturnType<typeof serve>, late: Row) {
    server.rows.push(late)
    server.rows.sort((a, b) => a.id - b.id)
  }

  /** Each request with the second of the run it arrived at. */
  function timeline(server: ReturnType<typeof serve>) {
    return server.asked.map((asked, i) => `${(server.times[i]! - START) / 1000}s ${asked}`)
  }

  it('reads on each round of a long tool-only run only the rows it lacks, and shows the whole transcript at every step', async () => {
    fakeClock()
    const server = serve(140, [row(1, { role: 'user', content: 'search thirty things' })])
    const { api, wrapper } = await mountTranscript(140, 'RUNNING')
    await settle()

    for (let k = 1; k <= 30; k++) {
      await wait(4000)
      const before = server.asked.length
      server.rows.push(...round(k))
      rowsSaved(140)
      await settle()
      expect(server.asked.slice(before), `round ${k}`).toEqual([`after ${2 * k - 1}`])
      expect(server.served.at(-1), `round ${k}`).toEqual([2 * k, 2 * k + 1])
      expect(ids(api), `round ${k}`).toEqual(server.rows.map(r => r.id))
      expect(placed(api.messages.value), `round ${k}`).toEqual(placed(reload(server.rows)))
    }
    wrapper.unmount()
  })

  it('reads the last minute again at most once a period while rounds go on, once more after the last round, then nothing while the run is quiet', async () => {
    fakeClock()
    const server = serve(141, [row(1, { role: 'user', content: 'search thirty things' })])
    const { wrapper } = await mountTranscript(141, 'RUNNING')
    await settle()

    for (let k = 1; k <= 30; k++) {
      await wait(4000)
      server.rows.push(...round(k))
      rowsSaved(141)
      await settle()
    }
    await wait(5 * LOOKBACK_READ_PERIOD_MS)

    // Each lookback runs a period after the first round since the one before, and starts a minute behind the newest row
    // shown at that round: round 1 is a minute behind the one at 64 s, round 9 behind the one at 96 s.
    const lookbacks = [[34, 'after 0'], [66, 'after 0'], [98, 'after 3'], [130, 'after 19']] as const
    const rounds = Array.from({ length: 30 }, (_, i) => [4 * (i + 1), `after ${2 * i + 1}`] as const)
    expect(timeline(server)).toEqual(['0s offset 0', ...[...lookbacks, ...rounds].sort((a, b) => a[0] - b[0]).map(([t, q]) => `${t}s ${q}`)])
    wrapper.unmount()
  })

  it('sends its first lookback read one period after a round, and not a millisecond sooner', async () => {
    fakeClock()
    const server = serve(142, [row(1)])
    const { wrapper } = await mountTranscript(142, 'RUNNING')
    await settle()

    server.rows.push(row(2, { createdAt: now() }))
    rowsSaved(142)
    await settle()
    await wait(LOOKBACK_READ_PERIOD_MS - 1)
    expect(server.asked).toEqual(['offset 0', 'after 1'])

    await wait(1)
    expect(server.asked).toEqual(['offset 0', 'after 1', 'after 0'])
    expect(server.served.at(-1)).toEqual([1, 2])
    wrapper.unmount()
  })

  it.each([
    ['with an event of its own', 143, true],
    ['with no event of its own', 1143, false],
  ])('shows a row that commits below one it shows, %s, in its place within one period, while the run still runs', async (_, convo, ownEvent) => {
    fakeClock()
    const server = serve(convo, [row(1, { role: 'user', content: 'go' }), callRow(2, 'c1'), resultRow(3, 'c1'), callRow(5, 'c2')])
    const { api, status, wrapper } = await mountTranscript(convo, 'RUNNING')
    await settle()

    await wait(1000)
    server.rows.push(resultRow(6, 'c2', { createdAt: now() }))
    rowsSaved(convo)
    await settle()
    // Row 4 was saved before row 5 and commits after both, as a message sent into the child can race its own round.
    await wait(1000)
    server.rows.splice(3, 0, row(4, { role: 'user', content: 'and this' }))
    if (ownEvent) rowsSaved(convo)
    await settle()
    expect(ids(api)).toEqual([1, 2, 3, 5, 6])

    await wait(LOOKBACK_READ_PERIOD_MS - 1000)
    expect(ids(api)).toEqual([1, 2, 3, 4, 5, 6])
    expect(placed(api.messages.value)).toEqual(placed(reload(server.rows)))
    expect(status.value).toBe('RUNNING')
    expect(timeline(server)).toEqual(['0s offset 0', '1s after 5', ...(ownEvent ? ['2s after 6'] : []), '31s after 0'])
    wrapper.unmount()
  })

  it.each([
    ['44 s', 88, 150],
    ['a whole minute', 72, 151],
  ])('shows a row that commits %s after it was saved, just after a lookback, at the next lookback while rounds go on', async (_, savedAt, convo) => {
    fakeClock()
    const server = serve(convo, [row(1, { role: 'user', content: 'search forty things' })])
    const { api, status, wrapper } = await mountTranscript(convo, 'RUNNING')
    await settle()

    let late: Row | undefined
    for (let k = 1; k <= 40; k++) {
      await wait(4000)
      if (4 * k === savedAt) late = row(2 * k, { role: 'user', content: 'and this', createdAt: now() })
      server.rows.push(...round(k, late ? 1 : 0))
      if (4 * k === 132) commitLate(server, late!)
      rowsSaved(convo)
      await settle()
    }
    const all = server.rows.map(r => r.id)
    expect(ids(api)).toEqual(all.filter(id => id !== late!.id))

    await wait(2000)
    expect(timeline(server).filter(t => /^(130|162)s/.test(t))).toEqual(['130s after 19', '162s after 35'])
    expect(ids(api)).toEqual(all)
    expect(placed(api.messages.value)).toEqual(placed(reload(server.rows)))
    expect(status.value).toBe('RUNNING')
    wrapper.unmount()
  })

  it('runs a lookback that comes due during a read as soon as that read ends, though another round commits meanwhile', async () => {
    fakeClock()
    const server = serve(152, [
      row(1, { role: 'user', content: 'go', createdAt: at(-120) }),
      callRow(2, 'c1', { createdAt: at(-70) }),
      resultRow(3, 'c1', { createdAt: at(-1) }),
      callRow(5, 'c2', { createdAt: at(0) }),
    ])
    const { api, wrapper } = await mountTranscript(152, 'RUNNING')
    await settle()
    await wait(1000)
    commitLate(server, row(4, { role: 'user', content: 'and this', createdAt: at(0) }))
    rowsSaved(152)
    await wait(29_000)
    expect(ids(api)).toEqual([1, 2, 3, 5])

    const release = hold(server)
    server.rows.push(resultRow(6, 'c2', { createdAt: now() }))
    rowsSaved(152)
    await wait(1000)
    server.rows.push(callRow(7, 'c3', { createdAt: now() }))
    rowsSaved(152)
    release()
    await settle()

    expect(timeline(server)).toEqual(['0s offset 0', '1s after 5', '31s after 5', '31s after 2'])
    expect(ids(api)).toEqual([1, 2, 3, 4, 5, 6, 7])
    expect(placed(api.messages.value)).toEqual(placed(reload(server.rows)))
    wrapper.unmount()
  })

  it('starts the lookback for a round that commits during the first read a minute behind the rows that read brought', async () => {
    fakeClock()
    const server = serve(153, [
      row(1, { role: 'user', content: 'go', createdAt: at(-120) }),
      callRow(2, 'c1', { createdAt: at(-70) }),
      resultRow(3, 'c1', { createdAt: at(0) }),
    ])
    const release = hold(server)
    const { api, wrapper } = await mountTranscript(153, 'RUNNING')
    await flushPromises()
    rowsSaved(153)
    release()
    await settle()
    expect(ids(api)).toEqual([1, 2, 3])

    await wait(LOOKBACK_READ_PERIOD_MS)
    expect(timeline(server)).toEqual(['0s offset 0', '0s after 3', '30s after 2'])
    wrapper.unmount()
  })

  it('tries a lookback read that failed again a period later, keeping the rows it shows meanwhile', async () => {
    fakeClock()
    const server = serve(144, [row(1)])
    const { api, wrapper } = await mountTranscript(144, 'RUNNING')
    await settle()
    server.rows.push(row(2, { createdAt: now() }))
    rowsSaved(144)
    await settle()

    server.failing = true
    await wait(LOOKBACK_READ_PERIOD_MS)
    expect(api.failed.value).toBe(true)
    expect(ids(api)).toEqual([1, 2])

    server.failing = false
    await wait(LOOKBACK_READ_PERIOD_MS - 1)
    // $fetch tries a GET that answers 500 once more before it throws.
    expect(server.asked).toEqual(['offset 0', 'after 1', 'failed 0', 'failed 0'])
    await wait(1)
    expect(server.asked).toEqual(['offset 0', 'after 1', 'failed 0', 'failed 0', 'after 0'])
    expect(api.failed.value).toBe(false)

    await wait(3 * LOOKBACK_READ_PERIOD_MS)
    expect(server.asked).toHaveLength(5)
    wrapper.unmount()
  })

  it('tries a failed lookback read again from where it began, though rounds went on since', async () => {
    fakeClock()
    const server = serve(154, [row(1, { role: 'user', content: 'search forty things' })])
    const { api, wrapper } = await mountTranscript(154, 'RUNNING')
    await settle()

    let late: Row | undefined
    for (let k = 1; k <= 39; k++) {
      await wait(2000)
      server.failing = false
      await wait(2000)
      if (k === 11) late = row(22, { role: 'user', content: 'and this', createdAt: now() })
      server.rows.push(...round(k, late ? 1 : 0))
      // The lookback at 98 s is past, so the one at 130 s, which fails, is the first to look for it.
      if (k === 25) commitLate(server, late!)
      rowsSaved(154)
      await settle()
      server.failing = k === 32
    }
    expect(ids(api)).not.toContain(22)

    await wait(4000)
    expect(timeline(server).filter(t => /^(130|160)s/.test(t))).toEqual(['130s failed 19', '130s failed 19', '160s after 19'])
    expect(ids(api)).toEqual(server.rows.map(r => r.id))
    expect(api.failed.value).toBe(false)
    wrapper.unmount()
  })

  it('starts a lookback a minute behind the newest row, not at the first, after failed reads put off loading the transcript', async () => {
    fakeClock()
    const server = serve(155, [row(1, { createdAt: at(-120) }), row(2, { createdAt: at(-60) }), row(3, { createdAt: at(0) })])
    server.failing = true
    const { api, wrapper } = await mountTranscript(155, 'RUNNING')
    await settle()
    for (const reopen of bus.opens) reopen()
    await settle()
    expect(api.loaded.value).toBe(false)

    server.failing = false
    await wait(LOOKBACK_READ_PERIOD_MS)
    expect(ids(api)).toEqual([1, 2, 3])

    await wait(300_000)
    server.rows.push(row(4, { createdAt: now() }))
    rowsSaved(155)
    await settle()
    await wait(LOOKBACK_READ_PERIOD_MS)
    expect(timeline(server)).toEqual([...Array<string>(4).fill('0s failed 0'), '30s offset 0', '330s after 3', '360s after 2'])
    expect(ids(api)).toEqual([1, 2, 3, 4])
    wrapper.unmount()
  })

  it('sends no owed lookback read once a retry has read the whole transcript', async () => {
    fakeClock()
    const server = serve(156, [row(1), row(2)])
    const { api, wrapper } = await mountTranscript(156, 'RUNNING')
    await settle()
    server.rows.push(row(3, { createdAt: now() }))
    rowsSaved(156)
    await settle()

    await wait(10_000)
    await api.retry()
    await wait(3 * LOOKBACK_READ_PERIOD_MS)
    expect(timeline(server)).toEqual(['0s offset 0', '0s after 2', '10s offset 0'])
    wrapper.unmount()
  })

  it('reads an owed lookback at once when the bus connects again, and not again when it was due', async () => {
    fakeClock()
    const server = serve(157, [row(1)])
    const { wrapper } = await mountTranscript(157, 'RUNNING')
    await settle()
    server.rows.push(row(2, { createdAt: now() }))
    rowsSaved(157)
    await settle()

    await wait(10_000)
    for (const reopen of bus.opens) reopen()
    await settle()
    await wait(3 * LOOKBACK_READ_PERIOD_MS)
    expect(timeline(server)).toEqual(['0s offset 0', '0s after 1', '10s after 0'])
    wrapper.unmount()
  })

  it('sends no lookback read once the run ends, its last read being the whole transcript', async () => {
    fakeClock()
    const server = serve(145, [row(1)])
    const { status, wrapper } = await mountTranscript(145, 'RUNNING')
    await settle()
    server.rows.push(row(2, { createdAt: now() }))
    rowsSaved(145)
    await settle()

    status.value = 'COMPLETED'
    await settle()
    await wait(3 * LOOKBACK_READ_PERIOD_MS)
    expect(server.asked).toEqual(['offset 0', 'after 1', 'offset 0'])
    wrapper.unmount()
  })

  it('tries no lookback read again that failed once the run had ended, though its last read of the whole transcript fails too', async () => {
    fakeClock()
    const server = serve(158, [row(1, { createdAt: at(-120) }), row(2, { createdAt: at(-60) }), row(3, { createdAt: at(0) })])
    const { api, status, wrapper } = await mountTranscript(158, 'RUNNING')
    await settle()
    server.rows.push(row(4, { createdAt: now() }))
    rowsSaved(158)
    await settle()

    const release = hold(server)
    await wait(LOOKBACK_READ_PERIOD_MS)
    status.value = 'COMPLETED'
    await nextTick()
    server.failing = true
    release()
    await settle()
    await wait(3 * LOOKBACK_READ_PERIOD_MS)
    expect(timeline(server)).toEqual(['0s offset 0', '0s after 3', '30s failed 2', '30s failed 2', '30s failed 0', '30s failed 0'])
    expect(api.failed.value).toBe(true)
    expect(ids(api)).toEqual([1, 2, 3, 4])
    wrapper.unmount()
  })

  it('sends no lookback read once unmounted', async () => {
    fakeClock()
    const server = serve(146, [row(1)])
    const { wrapper } = await mountTranscript(146, 'RUNNING')
    await settle()
    server.rows.push(row(2, { createdAt: now() }))
    rowsSaved(146)
    await settle()

    wrapper.unmount()
    await wait(3 * LOOKBACK_READ_PERIOD_MS)
    expect(server.asked).toEqual(['offset 0', 'after 1'])
  })

  it('reads the rows an ended run saved after its newest when the bus says so, and no lookback after them', async () => {
    fakeClock()
    const server = serve(147, [row(1)])
    const { api, wrapper } = await mountTranscript(147, 'COMPLETED')
    await settle()

    server.rows.push(row(2, { createdAt: now() }))
    rowsSaved(147)
    await settle()
    await wait(3 * LOOKBACK_READ_PERIOD_MS)
    expect(server.asked).toEqual(['offset 0', 'after 1'])
    expect(ids(api)).toEqual([1, 2])
    wrapper.unmount()
  })
})

// JF-934: a delete made in the chat, or in another tab, reaches the panel on the bus, whatever its row's age.
describe('useSubagentTranscript — an attachment deleted elsewhere', () => {
  /** A child conversation whose pictures sit on a row ten minutes older than its newest, before any read's window. */
  function oldPictures(): Row[] {
    return [
      row(1, { role: 'user', content: 'draw a cat and a dog', createdAt: at(0) }),
      row(2, { content: 'Here they are.', createdAt: at(1), attachments: [image('cat'), { ...image('dog'), deleted: true }] }),
      callRow(3, 'c1', { createdAt: at(600) }),
      resultRow(4, 'c1', { createdAt: at(605) }),
    ]
  }

  function serveDeleted(convoId: number, answer: () => string[] | 'fail') {
    const reads = { count: 0 }
    registerEndpoint(`/api/conversations/${convoId}/deleted-attachments`, async (event) => {
      reads.count++
      const result = answer()
      if (result !== 'fail') return result
      const { setResponseStatus } = await import('h3')
      setResponseStatus(event, 500)
      return { type: 'error', code: 'internal', message: 'boom' }
    })
    return reads
  }

  it('shows it deleted at once on a running panel, though no read would cover its row, and reads no row', async () => {
    const server = serve(130, oldPictures())
    const { api, wrapper } = await mountTranscript(130, 'RUNNING')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))
    const reply = api.messages.value[1]!
    const revision = api.revision.value

    emit('attachment.deleted', { conversationId: 130, uuid: 'cat' })

    expect(reply.attachments).toEqual([{ ...image('cat'), deleted: true }, { ...image('dog'), deleted: true }])
    expect(api.messages.value[1]).toBe(reply)
    expect(api.revision.value).toBe(revision + 1)
    await settle()
    expect(server.asked).toEqual(['offset 0'])
    wrapper.unmount()
  })

  it('changes nothing for a delete in another conversation, of an attachment it does not hold, or of one already deleted', async () => {
    serve(131, oldPictures())
    const { api, wrapper } = await mountTranscript(131, 'RUNNING')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))
    const revision = api.revision.value

    emit('attachment.deleted', { conversationId: 1131, uuid: 'cat' })
    emit('attachment.deleted', { conversationId: 131, uuid: 'owl' })
    emit('attachment.deleted', { conversationId: 131, uuid: 'dog' })
    emit('attachment.deleted', null)

    expect(api.messages.value[1]!.attachments).toEqual([image('cat'), { ...image('dog'), deleted: true }])
    expect(api.revision.value).toBe(revision)
    wrapper.unmount()
  })

  it('reads the deletes it missed when the bus reconnects, which its rows read does not reach', async () => {
    const server = serve(132, oldPictures())
    const reads = serveDeleted(132, () => ['dog', 'cat'])
    const { api, wrapper } = await mountTranscript(132, 'RUNNING')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))
    const reply = api.messages.value[1]!

    for (const open of [...bus.opens]) open()

    await vi.waitFor(() => expect(reply.attachments).toEqual([{ ...image('cat'), deleted: true }, { ...image('dog'), deleted: true }]))
    expect(reads.count).toBe(1)
    await settle()
    expect(server.asked).toEqual(['offset 0', 'after 2'])
    wrapper.unmount()
  })

  it('changes nothing when the read on reconnect fails', async () => {
    serve(133, oldPictures())
    serveDeleted(133, () => 'fail')
    const errors = vi.spyOn(console, 'error').mockImplementation(() => {})
    const { api, wrapper } = await mountTranscript(133, 'COMPLETED')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))
    const revision = api.revision.value

    for (const open of [...bus.opens]) open()

    await vi.waitFor(() => expect(errors.mock.calls.map(call => call[0])).toContain('Failed to read the deleted attachments:'))
    await settle()
    expect(api.messages.value[1]!.attachments).toEqual([image('cat'), { ...image('dog'), deleted: true }])
    expect(api.revision.value).toBe(revision)
    errors.mockRestore()
    wrapper.unmount()
  })
})
