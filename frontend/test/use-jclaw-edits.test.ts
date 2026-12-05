import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h, ref } from 'vue'
import { useJclawEdits, type LiveSelfEditRecord } from '~/composables/useJclawEdits'
import type { JclawEditRequest } from '~/types/api'
import { editRequest } from './self-edit-fixtures'

const bus = vi.hoisted(() => ({
  handlers: [] as Array<{ type: string, handler: (data: unknown, type: string) => void }>,
  openHandlers: [] as Array<() => void | Promise<void>>,
}))

vi.mock('~/composables/useEventBus', () => ({
  useEventBus: () => ({
    on: vi.fn(),
    off: vi.fn(),
    onEvent: (type: string, handler: (data: unknown, type: string) => void) => {
      bus.handlers.push({ type, handler })
    },
    onOpen: (handler: () => void) => {
      bus.openHandlers.push(handler)
    },
  }),
}))

function emitBus(type: string, data: unknown) {
  for (const entry of bus.handlers) {
    if (entry.type === type) entry.handler(data, type)
  }
}

const mounted: Array<{ unmount: () => void }> = []
beforeEach(() => {
  bus.handlers.length = 0
  bus.openHandlers.length = 0
})
afterEach(() => {
  while (mounted.length) mounted.pop()!.unmount()
})

/** Serves the waiting list per conversation, recording each conversation asked for. */
function serveWaiting(byConversation: Record<number, JclawEditRequest[]>) {
  const asked: number[] = []
  registerEndpoint('/api/subagents/jclaw-edits', (event) => {
    const url = new URL(String(event.node?.req?.url ?? event.path ?? ''), 'http://localhost')
    const id = Number(url.searchParams.get('conversationId'))
    asked.push(id)
    return byConversation[id] ?? []
  })
  return asked
}

async function mountEdits(convoId: number | null, refetch: () => Promise<LiveSelfEditRecord[]> | undefined = () => undefined) {
  const selected = ref<number | null>(convoId)
  let api!: ReturnType<typeof useJclawEdits>
  mounted.push(await mountSuspended(defineComponent({
    setup() {
      api = useJclawEdits(selected, refetch)
      return () => h('div')
    },
  })))
  await flushPromises()
  return { selected, api: () => api }
}

const ids = (api: ReturnType<typeof useJclawEdits>) => api.requests.value.map(r => r.id)

describe('useJclawEdits — the requests waiting in the open conversation', () => {
  it('fetches the requests waiting in the open conversation, so a reloaded page docks them again', async () => {
    const asked = serveWaiting({ 5: [editRequest({ id: 'w1' }), editRequest({ id: 'w2', ordinal: 2 })] })
    const { api } = await mountEdits(5)
    await vi.waitFor(() => expect(ids(api())).toEqual(['w1', 'w2']))
    expect(asked).toEqual([5])
    api().remove('w1')
    expect(ids(api())).toEqual(['w2'])
  })

  it('adds a request announced for the open conversation once, and drops it for good when it closes', async () => {
    serveWaiting({})
    const { api } = await mountEdits(5)
    emitBus('codingrun.jclawedit', editRequest({ id: 'other', conversationId: 9 }))
    expect(ids(api())).toEqual([])
    emitBus('codingrun.jclawedit', editRequest({ id: 'e1' }))
    emitBus('codingrun.jclawedit', editRequest({ id: 'e1' }))
    expect(ids(api())).toEqual(['e1'])
    emitBus('codingrun.jclawedit.closed', { id: 'e1', conversationId: 5, recordId: 101, action: 'lapse' })
    expect(ids(api())).toEqual([])
    emitBus('codingrun.jclawedit', editRequest({ id: 'e1' }))
    expect(ids(api())).toEqual([])
  })

  it('keeps a request announced while the fetch was in flight, and drops one that closed meanwhile', async () => {
    let answer!: (rows: JclawEditRequest[]) => void
    registerEndpoint('/api/subagents/jclaw-edits', () => new Promise<JclawEditRequest[]>((resolve) => {
      answer = resolve
    }))
    const { api } = await mountEdits(5)
    await vi.waitFor(() => expect(answer).toBeTypeOf('function'))
    emitBus('codingrun.jclawedit', editRequest({ id: 'late' }))
    emitBus('codingrun.jclawedit.closed', { id: 'gone', conversationId: 5, recordId: 1, action: 'decline' })
    answer([editRequest({ id: 'gone' }), editRequest({ id: 'early' })])
    await vi.waitFor(() => expect(ids(api())).toEqual(['early', 'late']))
  })

  it('keeps each record\'s latest fields for the open conversation only', async () => {
    serveWaiting({})
    const { api } = await mountEdits(5)
    emitBus('codingrun.jclawedit.record', { conversationId: 9, recordId: 7, state: 'pending' })
    emitBus('codingrun.jclawedit.record', { conversationId: 5, recordId: 101, state: 'pending', requestId: 'req-1' })
    emitBus('codingrun.jclawedit.record', { conversationId: 5, recordId: 101, state: 'approved', requestId: 'req-1', runId: 418 })
    expect([...api().liveRecords.value.values()]).toEqual([
      { recordId: 101, metadata: { state: 'approved', requestId: 'req-1', runId: 418 } },
    ])
  })

  it('on a reconnect fetches the requests again, and takes the records as the server now holds them', async () => {
    const waiting: Record<number, JclawEditRequest[]> = {}
    const asked = serveWaiting(waiting)
    let fetched!: (rows: LiveSelfEditRecord[]) => void
    const refetch = vi.fn(() => new Promise<LiveSelfEditRecord[]>((resolve) => {
      fetched = resolve
    }))
    const { api } = await mountEdits(5, refetch)
    emitBus('codingrun.jclawedit.record', { conversationId: 5, recordId: 101, state: 'pending' })
    emitBus('codingrun.jclawedit.record', { conversationId: 5, recordId: 102, state: 'pending' })
    waiting[5] = [editRequest({ id: 'r1' })]
    bus.openHandlers.forEach(handler => void handler())
    await vi.waitFor(() => expect(ids(api())).toEqual(['r1']))
    expect(asked).toEqual([5, 5])
    expect(refetch).toHaveBeenCalledTimes(1)
    // Heard while the read was in flight, so newer than what it returns.
    emitBus('codingrun.jclawedit.record', { conversationId: 5, recordId: 102, state: 'approved', runId: 418 })
    fetched([
      { recordId: 101, metadata: { state: 'lapsed', reason: 'restart' } },
      { recordId: 102, metadata: { state: 'pending' } },
    ])
    await vi.waitFor(() => expect(api().liveRecords.value.get(101)?.metadata).toEqual({ state: 'lapsed', reason: 'restart' }))
    expect(api().liveRecords.value.get(102)?.metadata).toEqual({ state: 'approved', runId: 418 })
  })

  it('keeps what it heard when the reconnect\'s read fails', async () => {
    serveWaiting({})
    const { api } = await mountEdits(5, () => Promise.reject(new Error('offline')))
    emitBus('codingrun.jclawedit.record', { conversationId: 5, recordId: 101, state: 'pending' })
    bus.openHandlers.forEach(handler => void handler())
    await flushPromises()
    expect(api().liveRecords.value.get(101)?.metadata).toEqual({ state: 'pending' })
  })

  it('keeps what it heard on a reconnect the caller had nothing to fetch for', async () => {
    serveWaiting({})
    const { api } = await mountEdits(5, () => undefined)
    emitBus('codingrun.jclawedit.record', { conversationId: 5, recordId: 101, state: 'not_asked', reason: 'sandbox' })
    bus.openHandlers.forEach(handler => void handler())
    await flushPromises()
    expect(api().liveRecords.value.get(101)?.metadata).toEqual({ state: 'not_asked', reason: 'sandbox' })
  })

  it('switching conversation shows only the new one\'s requests and forgets the old one\'s records', async () => {
    const asked = serveWaiting({ 5: [editRequest({ id: 's1' })], 6: [editRequest({ id: 's2', conversationId: 6 })] })
    const { selected, api } = await mountEdits(5)
    await vi.waitFor(() => expect(ids(api())).toEqual(['s1']))
    emitBus('codingrun.jclawedit.record', { conversationId: 5, recordId: 101, state: 'pending' })
    selected.value = 6
    await vi.waitFor(() => expect(ids(api())).toEqual(['s2']))
    expect(api().liveRecords.value.size).toBe(0)
    selected.value = null
    await flushPromises()
    expect(ids(api())).toEqual([])
    expect(asked).toEqual([5, 6])
  })
})
