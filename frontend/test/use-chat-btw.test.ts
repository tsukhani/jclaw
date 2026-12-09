import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mockNuxtImport, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { effectScope, nextTick, ref, watch, type EffectScope } from 'vue'
import { createChatShell } from '~/composables/useChatShell'
import { useChatBtw, type BtwExchange, type BtwThread } from '~/composables/useChatBtw'

/**
 * JF-818: the By the way section's reports to the side-panel frame. The frame holds an outline out of view during a
 * chat's load until the rail has content or every section it waits for has read, since the rail goes first; so /btw
 * says nothing until its read of the open conversation has answered, as the Queue and Background do.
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

const FAILED = vi.hoisted(() => 'failed' as const)
type Answer = BtwThread | typeof FAILED
/** Each conversation's thread reads, waiting for the test to answer them, oldest first. */
const waiting = vi.hoisted(() => new Map<number, Array<(answer: unknown) => void>>())
mockNuxtImport('$fetch', () => (url: string, opts?: { method?: string }) => {
  const read = /^\/api\/conversations\/(\d+)\/btw$/.exec(url)
  if (!read || (opts?.method ?? 'GET') !== 'GET') {
    return (globalThis.$fetch as unknown as (u: string, o?: object) => Promise<unknown>)(url, opts)
  }
  return new Promise((resolve, reject) => {
    const id = Number(read[1])
    const queue = waiting.get(id) ?? []
    queue.push(answer => (answer === FAILED ? reject(new TypeError('fetch failed')) : resolve(answer)))
    waiting.set(id, queue)
  })
})

function serveThread(id: number) {
  registerEndpoint(`/api/conversations/${id}/btw`, { method: 'DELETE', handler: () => ({ limit: 20, exchanges: [] }) })
  registerEndpoint(`/api/conversations/${id}/btw/usage`, () => [])
}

/** Answers the oldest read of `id`'s thread still waiting, once a conversation that just opened has sent it. */
async function answer(id: number, thread: Answer) {
  await nextTick()
  const settle = waiting.get(id)?.shift()
  if (!settle) throw new Error(`no read of conversation ${id}'s thread is waiting`)
  settle(thread)
  await flushPromises()
}

const exchange = (id: number): BtwExchange => ({ id, question: `Question ${id}?`, answer: `Answer ${id}.`, askedAt: '2026-12-08T09:00:00Z', sideId: null })
const listing = (...ids: number[]): BtwThread => ({ limit: 20, exchanges: ids.map(exchange) })

const scopes: EffectScope[] = []

beforeEach(() => {
  bus.handlers.length = 0
  waiting.clear()
  serveThread(1)
  serveThread(2)
})

afterEach(async () => {
  for (const queue of waiting.values()) for (const settle of queue.splice(0)) settle(listing())
  await flushPromises()
  for (const scope of scopes.splice(0)) scope.stop()
})

/**
 * The page's inputs to the section and the real frame, at 784 px unless given, where the rail and the outline cannot
 * both dock. The frame forgets every report as another conversation opens, before any panel reports for it, as the
 * chat page has it. `others` stand for the rail sections the page also has the frame wait for.
 */
function setup({ width = 784, settleMs = 1000, others = ['queue', 'background'] } = {}) {
  const conversationId = ref<number | null>(1)
  const scope = effectScope()
  scopes.push(scope)
  return scope.run(() => {
    const shell = createChatShell({ settleMs })
    shell.width.value = width
    shell.hostHeight.value = 600
    for (const source of others) shell.expectReport('rail', source)
    watch(conversationId, () => shell.reset(), { flush: 'sync' })
    const btw = useChatBtw({ selectedConvoId: conversationId, selectedAgentId: ref(1), shell })
    return { conversationId, shell, btw }
  })!
}

describe('useChatBtw: what the frame hears (JF-818)', () => {
  it('says nothing to the frame while its read has not answered, so an outline the frame holds for the rail stays held', async () => {
    const t = setup({ others: [] })
    await flushPromises()

    t.shell.setAvailable('outline', true, 'outline')
    await nextTick()

    expect(t.shell.rail.value.reachable).toBe(false)
    expect(t.shell.outline.value).toMatchObject({ reachable: true, mode: 'overlay', shown: false })
  })

  it('docks the rail ahead of the held outline when its read lists a thread inside the load window', async () => {
    const t = setup()
    t.shell.setAvailable('outline', true, 'outline')
    await nextTick()

    await answer(1, listing(1, 2))

    expect(t.btw.entries.value.map(e => e.key)).toEqual(['x1', 'x2'])
    expect(t.shell.rail.value).toMatchObject({ reachable: true, mode: 'docked', shown: true })
    expect(t.shell.outline.value).toMatchObject({ reachable: true, mode: 'overlay', shown: false })
  })

  it('reports no thread once its read finds it empty: the held outline docks when the other sections have read empty too', async () => {
    const t = setup()
    t.shell.setAvailable('outline', true, 'outline')
    await nextTick()

    await answer(1, listing())
    expect(t.shell.rail.value.reachable).toBe(false)
    expect(t.shell.outline.value).toMatchObject({ reachable: true, mode: 'overlay', shown: false })

    t.shell.setAvailable('rail', false, 'queue')
    t.shell.setAvailable('rail', false, 'background')
    await nextTick()

    expect(t.shell.outline.value).toMatchObject({ mode: 'docked', shown: true })
  })

  it('docks the held outline once its empty read answers last, the other sections having read empty first', async () => {
    const t = setup()
    t.shell.setAvailable('outline', true, 'outline')
    t.shell.setAvailable('rail', false, 'queue')
    t.shell.setAvailable('rail', false, 'background')
    await nextTick()
    expect(t.shell.outline.value.shown).toBe(false)

    await answer(1, listing())

    expect(t.shell.outline.value).toMatchObject({ mode: 'docked', shown: true })
  })

  it('says nothing when its read fails, since a thread it could not read is not an empty one', async () => {
    const t = setup()
    t.shell.setAvailable('outline', true, 'outline')
    t.shell.setAvailable('rail', false, 'queue')
    t.shell.setAvailable('rail', false, 'background')
    await nextTick()

    await answer(1, FAILED)

    expect(t.btw.entries.value).toEqual([])
    expect(t.shell.rail.value.reachable).toBe(false)
    expect(t.shell.outline.value).toMatchObject({ reachable: true, mode: 'overlay', shown: false })
  })

  it('reports a thread arriving after the load as the rail\'s newcomer: the docked outline keeps its place', async () => {
    const t = setup({ settleMs: 0 })
    await answer(1, listing())
    t.shell.setAvailable('outline', true, 'outline')
    await vi.waitFor(() => expect(t.shell.outline.value).toMatchObject({ mode: 'docked', shown: true }))

    emitBus('conversation.btw', { conversationId: 1 })
    await answer(1, listing(3))

    expect(t.btw.entries.value.map(e => e.key)).toEqual(['x3'])
    expect(t.shell.rail.value).toMatchObject({ reachable: true, mode: 'overlay', shown: false })
    expect(t.shell.outline.value).toMatchObject({ mode: 'docked', shown: true })
  })

  it('takes the rail back from the frame once the thread it reported is dismissed', async () => {
    const t = setup({ width: 1200 })
    await answer(1, listing(1))
    expect(t.shell.rail.value).toMatchObject({ reachable: true, mode: 'docked', shown: true })

    await t.btw.dismiss()
    await flushPromises()

    expect(t.btw.entries.value).toEqual([])
    expect(t.shell.rail.value.reachable).toBe(false)
  })

  it('says nothing for the next conversation before its read, though it reported a thread in the last, then reports what its read lists', async () => {
    const t = setup({ others: [] })
    await answer(1, listing(1))
    expect(t.shell.rail.value).toMatchObject({ reachable: true, mode: 'docked', shown: true })

    t.conversationId.value = 2
    await nextTick()
    t.shell.setAvailable('outline', true, 'outline')
    await nextTick()
    expect(t.shell.rail.value.reachable).toBe(false)
    expect(t.shell.outline.value).toMatchObject({ reachable: true, mode: 'overlay', shown: false })

    await answer(2, listing(5))
    expect(t.btw.entries.value.map(e => e.key)).toEqual(['x5'])
    expect(t.shell.rail.value).toMatchObject({ reachable: true, mode: 'docked', shown: true })
    expect(t.shell.outline.value).toMatchObject({ reachable: true, mode: 'overlay', shown: false })
  })

  it('says nothing for a conversation opened again while the one between never answered its read', async () => {
    const t = setup({ others: [] })
    await answer(1, listing(1))
    t.conversationId.value = 2
    await nextTick()

    t.conversationId.value = 1
    await nextTick()
    t.shell.setAvailable('outline', true, 'outline')
    await nextTick()

    expect(t.shell.rail.value.reachable).toBe(false)
    expect(t.shell.outline.value).toMatchObject({ reachable: true, mode: 'overlay', shown: false })
  })

  it('says nothing for a conversation opened again before its read answers, though it reported a thread there before', async () => {
    const t = setup({ others: [] })
    await answer(1, listing(1))
    t.conversationId.value = 2
    await answer(2, listing())

    t.conversationId.value = 1
    await nextTick()
    t.shell.setAvailable('outline', true, 'outline')
    await nextTick()

    expect(t.shell.rail.value.reachable).toBe(false)
    expect(t.shell.outline.value.shown).toBe(false)
  })
})
