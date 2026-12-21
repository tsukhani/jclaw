import { describe, it, expect, vi, beforeEach, afterEach, afterAll } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { setResponseStatus } from 'h3'
import Chat from '~/pages/chat.vue'
import { serveConversation } from './conversation-endpoint'
import { fakeConversationStreams, streamOn } from './conversation-stream'

// The tab's /api/events client: the test hands it the events and reconnects the server and the browser would (JF-934).
const bus = vi.hoisted(() => ({
  handlers: [] as Array<{ type: string, handler: (data: unknown, type: string) => void }>,
  opens: [] as Array<() => void>,
}))
vi.mock('~/composables/useEventBus', async () => {
  const { getCurrentInstance, onUnmounted } = await import('vue')
  const removeOnUnmount = <T>(list: T[], item: T) => {
    if (getCurrentInstance()) onUnmounted(() => list.splice(list.indexOf(item), 1))
  }
  const onEvent = (type: string, handler: (data: unknown, type: string) => void) => {
    const entry = { type, handler }
    bus.handlers.push(entry)
    removeOnUnmount(bus.handlers, entry)
  }
  return {
    useEventBus: () => ({
      on: onEvent,
      off: () => {},
      onEvent,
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

function reconnectBus() {
  for (const handler of [...bus.opens]) handler()
}

// A page's last reads can land after the file's environment closes, which vitest reports as a teardown error.
afterAll(() => {
  for (const level of ['error', 'warn', 'log'] as const) vi.spyOn(console, level).mockImplementation(() => {})
})

interface Row { id: number, role: string, content: string, createdAt: string, attachments?: unknown[] }

function row(id: number, role: string, content: string, createdAt: string, attachments?: unknown[]): Row {
  return { id, role, content, createdAt, ...attachments ? { attachments } : {} }
}

function picture(uuid: string) {
  return { uuid, originalFilename: `${uuid}.png`, mimeType: 'image/png', sizeBytes: 10, kind: 'IMAGE', generated: true }
}

/** A conversation whose two pictures sit on a row an hour older than its newest, well before any merge's window. */
function oldPictures(): Row[] {
  return [
    row(1, 'user', 'draw two charts', '2026-11-06T10:00:00Z'),
    row(2, 'assistant', 'Here are the charts.', '2026-11-06T10:00:05Z', [picture('pic-1'), picture('pic-2')]),
    row(3, 'user', 'thanks', '2026-11-06T11:00:00Z'),
    row(4, 'assistant', 'You are welcome.', '2026-11-06T11:00:03Z'),
  ]
}

/** How often GET /api/conversations/5/deleted-attachments was read, and what it answers. */
let deletedReads: number
let deletedAnswer: () => string[] | 'fail'

beforeEach(() => {
  fakeConversationStreams()
  bus.handlers.length = 0
  bus.opens.length = 0
  deletedReads = 0
  deletedAnswer = () => []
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
  registerEndpoint('/api/conversations/5/queue', () => ({ busy: false, queueSize: 0 }))
  registerEndpoint('/api/conversations/5/deleted-attachments', (event) => {
    deletedReads++
    const answer = deletedAnswer()
    if (answer !== 'fail') return answer
    setResponseStatus(event, 500)
    return { type: 'error', code: 'internal', message: 'boom' }
  })
})

afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

interface ChatVm {
  loadConversation: (id: number) => Promise<void>
  loadOlderMessages: () => Promise<void>
}

async function openConversation(convoId: number) {
  const component = await mountSuspended(Chat)
  await flushPromises()
  await (component.vm as unknown as ChatVm).loadConversation(convoId)
  await flushPromises()
  return component
}

/** The pictures the page previews, by the address each one's bytes are read from. */
function previews(component: VueWrapper): string[] {
  return component.findAll('img').map(img => img.attributes('src') ?? '').filter(src => src.startsWith('/api/attachments/'))
}

function deletedMarks(component: VueWrapper): number {
  return component.text().split('deleted from workspace').length - 1
}

async function settle() {
  for (let i = 0; i < 5; i++) await flushPromises()
}

describe('Chat page — an attachment deleted in another view (JF-934)', () => {
  it('shows the picture another tab deleted as deleted at once, however old its row, reading no row again', async () => {
    const asked = serveConversation(5, oldPictures())
    const component = await openConversation(5)
    await vi.waitFor(() => expect(previews(component)).toEqual(['/api/attachments/pic-1', '/api/attachments/pic-2']))
    expect(deletedMarks(component)).toBe(0)
    const reads = asked.length

    emit('attachment.deleted', { conversationId: 5, uuid: 'pic-1' })

    await vi.waitFor(() => expect(previews(component)).toEqual(['/api/attachments/pic-2']))
    expect(deletedMarks(component)).toBe(1)
    await settle()
    expect(asked).toHaveLength(reads)
  })

  it('changes nothing for a delete in another conversation, or of an attachment no row here holds', async () => {
    serveConversation(5, oldPictures())
    const component = await openConversation(5)
    await vi.waitFor(() => expect(previews(component)).toHaveLength(2))
    const html = component.html()

    emit('attachment.deleted', { conversationId: 6, uuid: 'pic-1' })
    emit('attachment.deleted', { conversationId: 5, uuid: 'pic-9' })
    emit('attachment.deleted', { conversationId: 5 })
    await settle()

    expect(component.html()).toBe(html)
    expect(previews(component)).toEqual(['/api/attachments/pic-1', '/api/attachments/pic-2'])
  })

  it('reads the conversation\'s deleted attachments when the bus reconnects, so a delete it missed shows', async () => {
    serveConversation(5, oldPictures())
    const component = await openConversation(5)
    await vi.waitFor(() => expect(previews(component)).toHaveLength(2))
    const before = deletedReads
    deletedAnswer = () => ['pic-0', 'pic-2']

    reconnectBus()

    await vi.waitFor(() => expect(previews(component)).toEqual(['/api/attachments/pic-1']))
    expect(deletedMarks(component)).toBe(1)
    expect(deletedReads).toBe(before + 1)
  })

  it('changes nothing when the read on reconnect fails or finds no attachment deleted', async () => {
    serveConversation(5, oldPictures())
    const component = await openConversation(5)
    await vi.waitFor(() => expect(previews(component)).toHaveLength(2))
    const html = component.html()
    const errors = vi.spyOn(console, 'error').mockImplementation(() => {})

    deletedAnswer = () => 'fail'
    reconnectBus()
    await vi.waitFor(() => expect(errors.mock.calls.map(call => call[0]))
      .toContain('Failed to read the deleted attachments:'))
    await settle()
    expect(component.html()).toBe(html)

    const afterFailure = deletedReads
    deletedAnswer = () => []
    reconnectBus()
    await vi.waitFor(() => expect(deletedReads).toBe(afterFailure + 1))
    await settle()
    expect(component.html()).toBe(html)
  })

  it('keeps the picture deleted when a read begun before the delete lands after it', async () => {
    const rows = [
      row(1, 'user', 'draw the chart', '2026-11-06T10:00:00Z'),
      row(2, 'assistant', 'Here is the chart.', '2026-11-06T10:00:05Z', [picture('pic-1')]),
    ]
    let gate: Promise<void> | undefined
    const asked = serveConversation(5, rows, () => gate)
    const component = await openConversation(5)
    await vi.waitFor(() => expect(previews(component)).toEqual(['/api/attachments/pic-1']))
    const reads = asked.length
    let release!: () => void
    gate = new Promise((resolve) => {
      release = resolve
    })
    rows.push(row(3, 'assistant', 'The chart is saved.', '2026-11-06T10:00:09Z'))
    streamOn(5).cue('rows')
    await vi.waitFor(() => expect(asked).toHaveLength(reads + 1))

    emit('attachment.deleted', { conversationId: 5, uuid: 'pic-1' })
    await vi.waitFor(() => expect(previews(component)).toEqual([]))
    gate = undefined
    release()

    await vi.waitFor(() => expect(component.text()).toContain('The chart is saved.'))
    await settle()
    expect(previews(component)).toEqual([])
    expect(deletedMarks(component)).toBe(1)
  })

  it('shows the picture deleted when it is deleted while the conversation\'s first read is in flight', async () => {
    let release!: () => void
    const gate = new Promise<void>((resolve) => {
      release = resolve
    })
    const asked = serveConversation(5, oldPictures(), () => gate)
    const component = await mountSuspended(Chat)
    await flushPromises()
    const load = (component.vm as unknown as ChatVm).loadConversation(5)
    await vi.waitFor(() => expect(asked).toHaveLength(1))

    emit('attachment.deleted', { conversationId: 5, uuid: 'pic-1' })
    release()
    await load

    await vi.waitFor(() => expect(previews(component)).toEqual(['/api/attachments/pic-2']))
    expect(deletedMarks(component)).toBe(1)
  })

  // The app's bus is already open when a tab lands on a conversation's address, so the page hears no open and makes no
  // read of the deleted attachments: the event alone tells it of a delete that commits during its first read.
  it('shows the picture deleted when another view deletes it while a tab opened at the conversation\'s address waits for its first read', async () => {
    registerEndpoint('/api/conversations', () => [
      { id: 5, agentId: 1, agentName: 'main', channelType: 'web', peerId: null, preview: 'draw two charts',
        messageCount: 4, createdAt: '2026-11-06T10:00:00Z', updatedAt: '2026-11-06T11:00:03Z' },
    ])
    let release!: () => void
    const firstRead = new Promise<void>((resolve) => {
      release = resolve
    })
    const asked = serveConversation(5, oldPictures(), () => firstRead)
    const component = await mountSuspended(Chat, { route: '/chat?conversation=5' })
    await vi.waitFor(() => expect(asked).toEqual([{ latest: 'true', limit: '100' }]))

    emit('attachment.deleted', { conversationId: 5, uuid: 'pic-1' })
    deletedAnswer = () => ['pic-1']
    release()

    await vi.waitFor(() => expect(component.text()).toContain('Here are the charts.'))
    await settle()
    expect(previews(component)).toEqual(['/api/attachments/pic-2'])
    expect(deletedMarks(component)).toBe(1)
  })

  it.each([
    { heard: 'the event names it', hear: () => emit('attachment.deleted', { conversationId: 5, uuid: 'pic-1' }) },
    { heard: 'the read on reconnect lists it', hear: async () => {
      deletedAnswer = () => ['pic-1']
      const before = deletedReads
      reconnectBus()
      await vi.waitFor(() => expect(deletedReads).toBe(before + 1))
      await settle()
    } },
  ])('shows a picture deleted on a row fetched but not yet shown, once that row shows, when $heard', async ({ hear }) => {
    // The newest page, rows 2 to 101, opens at row 3, the first turn it holds whole, so row 2 waits for the next step back.
    const rows = oldPictures().slice(0, 2)
    for (let id = 3; id <= 101; id++) {
      rows.push(row(id, id % 2 ? 'user' : 'assistant', `turn ${id}.`, new Date(Date.UTC(2026, 10, 6, 11, 0, id)).toISOString()))
    }
    const asked = serveConversation(5, rows)
    const component = await openConversation(5)
    await vi.waitFor(() => expect(component.text()).toContain('turn 101.'))
    expect(component.text()).not.toContain('Here are the charts.')

    await hear()
    await (component.vm as unknown as ChatVm).loadOlderMessages()

    await vi.waitFor(() => expect(component.text()).toContain('Here are the charts.'))
    expect(previews(component)).toEqual(['/api/attachments/pic-2'])
    expect(deletedMarks(component)).toBe(1)
    expect(asked).toEqual([{ latest: 'true', limit: '100' }, { before: '2', limit: '100' }])
  })
})
