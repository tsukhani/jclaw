import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h, nextTick, ref } from 'vue'
import type { Message, MessageAttachment } from '~/types/api'
import type { SubagentRunStatus } from '~/utils/subagent-status'
import { hydrateToolCalls } from '~/utils/tool-calls'
import { useSubagentTranscript, type UseSubagentTranscript } from '~/composables/useSubagentTranscript'
import { fakeConversationStreams, openStreamsOn, streamOn } from './conversation-stream'

beforeEach(() => {
  fakeConversationStreams()
})

afterEach(() => {
  vi.unstubAllGlobals()
})

type Row = Record<string, unknown> & { id: number }

function row(id: number, o: Record<string, unknown> = {}): Row {
  return { id, role: 'assistant', content: `reply ${id}`, createdAt: '2026-09-13T00:00:00Z', ...o }
}

function callRow(id: number, callId: string, o: Record<string, unknown> = {}): Row {
  return row(id, { content: null, toolCalls: [{ id: callId, function: { name: 'web_search', arguments: '{}' } }], ...o })
}

function resultRow(id: number, callId: string): Row {
  return row(id, { role: 'tool', content: `${callId} result`, toolResults: callId })
}

function image(uuid: string): MessageAttachment {
  return { uuid, originalFilename: `${uuid}.png`, mimeType: 'image/png', sizeBytes: 10, kind: 'IMAGE', generated: true }
}

// Each test serves its own conversation id: the transcript cache is module-level by design.
function serve(convoId: number, initial: Row[]) {
  const server = { rows: [...initial], asked: [] as string[], gate: null as Promise<void> | null }
  registerEndpoint(`/api/conversations/${convoId}/messages`, async (event) => {
    if (server.gate) await server.gate
    const { getQuery } = await import('h3')
    const query = getQuery(event) as Record<string, string>
    // The endpoint's paging: 200 rows unless asked, 500 at most, oldest first, by offset or after a message id.
    const limit = Math.min(Number(query.limit) || 200, 500)
    if (query.after != null) {
      server.asked.push(`after ${query.after}`)
      return structuredClone(server.rows.filter(r => r.id > Number(query.after)).slice(0, limit))
    }
    const offset = Number(query.offset) || 0
    server.asked.push(`offset ${offset}`)
    return structuredClone(server.rows.slice(offset, offset + limit))
  })
  return server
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

  it('opens no stream for a run that has ended', async () => {
    serve(102, [row(1)])
    const { api, wrapper } = await mountTranscript(102, 'COMPLETED')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))

    expect(openStreamsOn(102)).toEqual([])
    wrapper.unmount()
  })

  it('reads the rows saved since the last read on a frame that follows a save, keeping the rows already shown', async () => {
    const server = serve(103, [row(1)])
    const { api, wrapper } = await mountTranscript(103, 'RUNNING')
    await vi.waitFor(() => expect(ids(api)).toEqual([1]))
    const first = api.messages.value[0]!
    first.thinkingCollapsed = false

    server.rows.push(callRow(2, 'c1'), resultRow(3, 'c1'))
    streamOn(103).send({ type: 'tool_call', id: 'c1', name: 'web_search', arguments: '{}', resultText: 'c1 result' })

    await vi.waitFor(() => expect(ids(api)).toEqual([1, 2, 3]))
    expect(server.asked).toEqual(['offset 0', 'after 1'])
    expect(api.messages.value[0]).toBe(first)
    expect(first.thinkingCollapsed).toBe(false)
    wrapper.unmount()
  })

  it.each(['init', 'complete', 'error', 'stopped', 'rows'])('reads the rows saved since the last read on a %s frame', async (type) => {
    const convo = 104 + ['init', 'complete', 'error', 'stopped', 'rows'].indexOf(type) * 1000
    const server = serve(convo, [row(1)])
    const { api, wrapper } = await mountTranscript(convo, 'RUNNING')
    await vi.waitFor(() => expect(ids(api)).toEqual([1]))

    server.rows.push(row(2))
    streamOn(convo).send({ type })

    await vi.waitFor(() => expect(ids(api)).toEqual([1, 2]))
    expect(server.asked).toEqual(['offset 0', 'after 1'])
    wrapper.unmount()
  })

  it('reads nothing on a frame no save precedes', async () => {
    const server = serve(105, [row(1)])
    const { api, wrapper } = await mountTranscript(105, 'RUNNING')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))

    for (const type of ['token', 'reasoning', 'status', 'queue']) streamOn(105).send({ type, content: 'x' })
    await settle()

    expect(server.asked).toEqual(['offset 0'])
    wrapper.unmount()
  })

  it('reads the rows saved while the stream was away once it opens again', async () => {
    const server = serve(106, [row(1)])
    const { api, wrapper } = await mountTranscript(106, 'RUNNING')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))

    server.rows.push(row(2))
    streamOn(106).open()

    await vi.waitFor(() => expect(ids(api)).toEqual([1, 2]))
    expect(server.asked).toEqual(['offset 0', 'after 1'])
    wrapper.unmount()
  })

  it('reads the whole transcript again on a resync, which says frames were lost', async () => {
    const server = serve(107, [row(1)])
    const { api, wrapper } = await mountTranscript(107, 'RUNNING')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))

    server.rows.push(row(2))
    streamOn(107).send({ type: 'resync' })

    await vi.waitFor(() => expect(ids(api)).toEqual([1, 2]))
    expect(server.asked).toEqual(['offset 0', 'offset 0'])
    wrapper.unmount()
  })

  it('reads once more after a read in flight, however many frames arrived meanwhile', async () => {
    const server = serve(108, [row(1)])
    const { api, wrapper } = await mountTranscript(108, 'RUNNING')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))
    let release!: () => void
    server.gate = new Promise((resolve) => {
      release = resolve
    })

    server.rows.push(callRow(2, 'c1'))
    streamOn(108).send({ type: 'tool_call', id: 'c1', name: 'web_search', arguments: '{}', resultText: null })
    await flushPromises()
    server.rows.push(resultRow(3, 'c1'), callRow(4, 'c2'), resultRow(5, 'c2'))
    for (let i = 0; i < 3; i++) streamOn(108).send({ type: 'tool_call', id: 'c2', name: 'web_search', arguments: '{}', resultText: null })
    server.gate = null
    release()

    await vi.waitFor(() => expect(ids(api)).toEqual([1, 2, 3, 4, 5]))
    await settle()
    expect(server.asked).toEqual(['offset 0', 'after 1', 'after 5'])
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
      streamOn(109).send(i === 5 ? { type: 'complete', content: 'Here are all three.' } : { type: 'tool_call' })
      await vi.waitFor(() => expect(ids(api)).toEqual(server.rows.map(r => r.id)))
      expect(placed(api.messages.value), `after step ${i + 1}`).toEqual(placed(reload(server.rows)))
    }

    expect(placed(api.messages.value)).toEqual([
      '8: c1=c1 result, c2=c2 result, c3=c3 result | a1, a3',
      '10: c4=c4 result | a4',
    ])
    expect(server.asked).toEqual(['offset 0', ...steps.map((_, i) => `after ${steps.slice(0, i).flat().at(-1)?.id ?? 1}`)])
    wrapper.unmount()
  })

  it('shows an attachment the server marks deleted as deleted on a row already shown, once a read brings it', async () => {
    const server = serve(110, [row(1, { role: 'user', content: 'draw a cat' }), row(2, { content: 'Here it is.', attachments: [image('cat')] })])
    const { api, status, wrapper } = await mountTranscript(110, 'RUNNING')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))
    const reply = api.messages.value[1]!
    const revision = api.revision.value

    server.rows[1] = { ...server.rows[1]!, attachments: [{ ...image('cat'), deleted: true }] }
    status.value = 'COMPLETED'

    await vi.waitFor(() => expect(reply.attachments).toEqual([{ ...image('cat'), deleted: true }]))
    expect(api.messages.value[1]).toBe(reply)
    expect(api.revision.value).toBe(revision + 1)
    wrapper.unmount()
  })

  it('reads the whole transcript once more when the run ends, and closes the stream', async () => {
    const server = serve(111, [row(1)])
    const { api, status, wrapper } = await mountTranscript(111, 'RUNNING')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))
    const stream = streamOn(111)

    server.rows.push(row(2))
    status.value = 'COMPLETED'

    await vi.waitFor(() => expect(ids(api)).toEqual([1, 2]))
    expect(server.asked).toEqual(['offset 0', 'offset 0'])
    expect(stream.closed).toBe(true)
    expect(openStreamsOn(111)).toEqual([])
    wrapper.unmount()
  })

  it('closes the stream on unmount, and reads nothing after', async () => {
    const server = serve(112, [row(1)])
    const { api, wrapper } = await mountTranscript(112, 'RUNNING')
    await vi.waitFor(() => expect(api.loaded.value).toBe(true))
    const stream = streamOn(112)

    wrapper.unmount()
    stream.send({ type: 'tool_call' })
    await settle()

    expect(stream.closed).toBe(true)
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
    expect(openStreamsOn(113)).toHaveLength(1)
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
