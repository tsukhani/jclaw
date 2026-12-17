import { describe, it, expect, vi, beforeEach, afterEach, afterAll } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { enableAutoUnmount, flushPromises, type VueWrapper } from '@vue/test-utils'
import { setResponseStatus, type H3Event } from 'h3'
import Chat from '~/pages/chat.vue'
import ChatShell from '~/components/chat/shell/ChatShell.vue'
import type { ConversationQueueStatus, QueuedMessageView } from '~/composables/useChatQueue'
import type { ChatShellFrame } from '~/composables/useChatShell'
import { serveConversation } from './conversation-endpoint'
import { fakeConversationStreams } from './conversation-stream'

/** The chat page's Queue section (JF-228): where the rail shows it, and what the rail's toggle says about it. */
vi.mock('~/composables/useEventBus', () => ({
  useEventBus: () => ({ on: () => {}, off: () => {}, onEvent: () => {}, onOpen: () => {} }),
}))

// jsdom lays nothing out, so the frame's ResizeObserver is fed the sizes a browser would measure.
const observers: Array<{ callback: ResizeObserverCallback, targets: Element[] }> = []
class ResizeObserverStub {
  private readonly entry: { callback: ResizeObserverCallback, targets: Element[] }
  constructor(callback: ResizeObserverCallback) {
    this.entry = { callback, targets: [] }
    observers.push(this.entry)
  }

  observe(target: Element) {
    this.entry.targets.push(target)
  }

  unobserve() {}
  disconnect() {
    this.entry.targets = []
  }
}

async function resize(width: number) {
  for (const { callback, targets } of observers) {
    const entries = targets.map((target) => {
      const rect = (target as HTMLElement).dataset.testid === 'chat-shell' ? { width, height: 800 } : { width, height: 600 }
      return { target, contentRect: rect } as unknown as ResizeObserverEntry
    })
    callback(entries, {} as ResizeObserver)
  }
  await flushPromises()
}

enableAutoUnmount(afterEach)
afterAll(() => {
  for (const level of ['error', 'warn', 'log'] as const) vi.spyOn(console, level).mockImplementation(() => {})
})

/** `position` is its place in the server's line, which counts a subagent result it lists no row for. */
function waiting(id: number, text: string, position = 1): QueuedMessageView {
  return { id, text, attachmentNames: [], position, paused: false, queuedAt: '2026-12-05T07:39:05Z' }
}

function serveQueue(convoId: number, status: Partial<ConversationQueueStatus>) {
  registerEndpoint(`/api/conversations/${convoId}/queue`, () => ({
    busy: false, queueSize: 0, stoppable: false, stopDropsQueue: false, pending: [], clears: 0, running: null, limit: 20,
    channel: 'web', ...status,
  }))
}

beforeEach(() => {
  vi.stubGlobal('ResizeObserver', ResizeObserverStub)
  fakeConversationStreams()
  localStorage.clear()
  clearNuxtData()
  registerEndpoint('/api/agents', () => [
    { id: 1, name: 'main', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5',
      enabled: true, isMain: true, thinkingMode: null, providerConfigured: true },
  ])
  registerEndpoint('/api/config', () => ({ entries: [] }))
  registerEndpoint('/api/conversations', () => [])
  registerEndpoint('/api/subagent-runs', () => [])
  registerEndpoint('/api/mcp-servers/elicitations', () => [])
})

afterEach(() => {
  observers.length = 0
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

async function openConversation(convoId: number, width: number,
  { attach = false, rows = [{ id: 1, role: 'user', content: 'hello', createdAt: '2026-12-05T07:30:00Z' }] }:
  { attach?: boolean, rows?: Array<{ id: number, role: string, content: string, createdAt: string, messageKind?: string }> } = {}) {
  serveConversation(convoId, rows)
  const page = await mountSuspended(Chat, attach ? { attachTo: document.body } : {})
  await flushPromises()
  await (page.vm as unknown as { loadConversation: (id: number) => Promise<void> }).loadConversation(convoId)
  await flushPromises()
  await resize(width)
  return page
}

const queueSection = (page: VueWrapper) => page.find('[data-testid="chat-rail-section-queue"]')
const railToggle = (page: VueWrapper) => page.find('[data-testid="chat-rail-toggle"]')
const named = (page: VueWrapper, name: string) => page.findAll('button').find(b => b.attributes('aria-label') === name)!

describe('Chat page — the Queue section', () => {
  it('docks the rail by itself once a request waits on a web conversation, its Queue listing what waits', async () => {
    serveQueue(5, {
      busy: true,
      queueSize: 2,
      pending: [waiting(51, 'Compare these two configs'), waiting(52, 'Then open a ticket', 2)],
      running: { turn: 9, text: 'Add the timeline as a table', attachmentNames: [], startedAt: '2026-12-05T07:38:48Z' },
    })

    const page = await openConversation(5, 1440)

    await vi.waitFor(() => expect(queueSection(page).exists()).toBe(true), { timeout: 3000 })
    expect(page.find('[data-testid="chat-rail-section-queue-count"]').text()).toBe('2 waiting')
    expect(page.find('[data-testid="queue-running"] p').text()).toBe('Add the timeline as a table')
    expect(page.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['51', '52'])
  })

  it('badges the closed rail\'s toggle with the requests waiting', async () => {
    serveQueue(5, { busy: true, queueSize: 2, pending: [waiting(51, 'One'), waiting(52, 'Two', 2)] })

    const page = await openConversation(5, 700)

    await vi.waitFor(() => expect(page.find('[data-testid="chat-rail-badge"]').exists()).toBe(true), { timeout: 3000 })
    expect(page.find('[data-testid="chat-rail-badge"]').text()).toBe('2')
    expect(railToggle(page).attributes('aria-label')).toBe('Show activity: 2 waiting')
  })

  it('keeps the rail\'s toggle on an idle web conversation without docking it, and the toggle opens the empty Queue', async () => {
    serveQueue(5, {})

    const page = await openConversation(5, 1440)
    await vi.waitFor(() => expect(railToggle(page).exists()).toBe(true), { timeout: 3000 })
    await new Promise(resolve => setTimeout(resolve, 1100))
    await flushPromises()
    expect(queueSection(page).exists()).toBe(false)
    expect(page.find('[data-testid="chat-rail-badge"]').exists()).toBe(false)

    await railToggle(page).trigger('click')
    await flushPromises()

    expect(queueSection(page).exists()).toBe(true)
    expect(page.find('[data-testid="queue-empty"]').exists()).toBe(true)
  })

  it('says what a folded Queue\'s Clear all did through the page\'s live region, which folding never hides', async () => {
    localStorage.setItem('jclaw-chat-rail-sections', JSON.stringify({ queue: 'closed' }))
    let pending = [waiting(51, 'Compare these two configs')]
    const deletes: string[] = []
    registerEndpoint('/api/conversations/5/queue', (event) => {
      if (event.method === 'DELETE') {
        deletes.push(event.path)
        const changed = pending.length
        pending = []
        return { changed }
      }
      return { busy: true, queueSize: pending.length, stoppable: true, stopDropsQueue: false, pending, clears: 0,
        running: { turn: 9, text: 'Add the timeline as a table', attachmentNames: [], startedAt: '2026-12-05T07:38:48Z' },
        limit: 20, channel: 'web' }
    })
    const page = await openConversation(5, 1440)
    await vi.waitFor(() => expect(queueSection(page).exists()).toBe(true), { timeout: 3000 })
    expect(page.find('#chat-rail-queue-body').attributes('style')).toBe('display: none;')

    await page.findAll('button').find(b => b.attributes('aria-label') === 'Clear all')!.trigger('click')

    const announcer = page.find('[data-testid="chat-progress-announcer"]')
    await vi.waitFor(() => expect(announcer.text()).toBe('Cleared 1 waiting message.'), { timeout: 3000 })
    expect(deletes).toHaveLength(1)
    expect(announcer.attributes('role')).toBe('status')
    expect(announcer.element.closest('[style*="display: none"]')).toBeNull()
  })

  it('labels a paused request Paused under the reply, and numbers the rest among those that will run', async () => {
    serveQueue(5, {
      busy: true,
      queueSize: 3,
      pending: [waiting(51, 'One'), { ...waiting(52, 'Two', 2), paused: true }, waiting(53, 'Three', 3)],
      running: { turn: 9, text: 'Add the timeline as a table', attachmentNames: [], startedAt: '2026-12-05T07:38:48Z' },
    })

    const page = await openConversation(5, 1440)

    await vi.waitFor(() => expect(page.findAll('[data-testid="queued-label"]')).toHaveLength(3), { timeout: 3000 })
    expect(page.findAll('[data-testid="queued-label"]').map(l => l.text()))
      .toEqual(['Queued · next', 'Paused', 'Queued · 2nd'])
  })

  it('counts a subagent result waiting ahead, which it lists no row for, in each row\'s place', async () => {
    serveQueue(5, {
      busy: true,
      queueSize: 4,
      pending: [{ ...waiting(52, 'Two', 2), paused: true }, waiting(53, 'Three', 3), waiting(54, 'Four', 4)],
      running: { turn: 9, text: 'Add the timeline as a table', attachmentNames: [], startedAt: '2026-12-05T07:38:48Z' },
    })

    const page = await openConversation(5, 1440)

    await vi.waitFor(() => expect(page.findAll('[data-testid="queued-label"]')).toHaveLength(3), { timeout: 3000 })
    expect(page.findAll('[data-testid="queued-label"]').map(l => l.text()))
      .toEqual(['Paused', 'Queued · 2nd', 'Queued · 3rd'])
  })

  it('keeps the rail it docked while the request Run now started runs, though nothing waits', async () => {
    let status: Partial<ConversationQueueStatus> = {
      busy: true, queueSize: 1, pending: [waiting(51, 'Compare these two configs')],
      running: { turn: 9, text: 'Add the timeline as a table', attachmentNames: [], startedAt: '2026-12-05T07:38:48Z' },
    }
    registerEndpoint('/api/conversations/5/queue', () => ({ stoppable: true, stopDropsQueue: false, clears: 0, limit: 20,
      channel: 'web', ...status }))
    registerEndpoint('/api/conversations/5/queue/51/run', {
      method: 'POST',
      handler: () => {
        status = { busy: true, queueSize: 0, pending: [],
          running: { turn: 10, text: 'Compare these two configs', attachmentNames: [], startedAt: '2026-12-05T07:40:00Z' } }
        return { result: 'stopped' }
      },
    })
    const page = await openConversation(5, 1440)
    await vi.waitFor(() => expect(queueSection(page).exists()).toBe(true), { timeout: 3000 })

    await page.findAll('button').find(b => b.attributes('aria-label') === 'Run now: Compare these two configs')!.trigger('click')

    await vi.waitFor(() => expect(page.find('[data-testid="queue-running"] p').text()).toBe('Compare these two configs'),
      { timeout: 3000 })
    await new Promise(resolve => setTimeout(resolve, 100))
    await flushPromises()
    expect(queueSection(page).exists()).toBe(true)
    expect(page.find('[data-testid="chat-progress-announcer"]').text()).toBe('Running “Compare these two configs” now')
  })

  it('lets the rail it docked go once nothing waits and nothing runs', async () => {
    let pending = [waiting(51, 'Compare these two configs')]
    registerEndpoint('/api/conversations/5/queue', () => ({ busy: false, queueSize: pending.length, stoppable: false,
      stopDropsQueue: false, pending, clears: 0, running: null, limit: 20, channel: 'web' }))
    registerEndpoint('/api/conversations/5/queue/51', {
      method: 'DELETE',
      handler: () => {
        pending = []
        return { result: 'done' }
      },
    })
    const page = await openConversation(5, 1440)
    await vi.waitFor(() => expect(queueSection(page).exists()).toBe(true), { timeout: 3000 })

    await page.findAll('button').find(b => b.attributes('aria-label') === 'Cancel: Compare these two configs')!.trigger('click')

    await vi.waitFor(() => expect(queueSection(page).exists()).toBe(false), { timeout: 3000 })
  })

  // The section unmounts with the rail, so what its writes owe the operator lives with the page.
  it('shows a write\'s failure that lands while the rail is closed once it opens again, and says it as it lands', async () => {
    serveQueue(5, { busy: true, queueSize: 2, pending: [waiting(51, 'Compare these two configs'), waiting(52, 'Then open a ticket', 2)],
      running: { turn: 9, text: 'Add the timeline as a table', attachmentNames: [], startedAt: '2026-12-05T07:38:48Z' } })
    let answer!: () => void
    registerEndpoint('/api/conversations/5/queue/52/pause', {
      method: 'POST',
      handler: (event: H3Event) => new Promise((resolve) => {
        answer = () => {
          setResponseStatus(event, 500)
          resolve({ type: 'error', code: 'internal_error', message: 'boom' })
        }
      }),
    })
    const page = await openConversation(5, 1440)
    await vi.waitFor(() => expect(queueSection(page).exists()).toBe(true), { timeout: 3000 })

    await named(page, 'Pause: Then open a ticket').trigger('click')
    await flushPromises()
    await railToggle(page).trigger('click')
    await flushPromises()
    expect(queueSection(page).exists()).toBe(false)

    answer()
    const announcer = page.find('[data-testid="chat-progress-announcer"]')
    await vi.waitFor(() => expect(announcer.text()).toBe('Couldn’t pause “Then open a ticket”: JClaw couldn’t save it'),
      { timeout: 3000 })

    await railToggle(page).trigger('click')
    await flushPromises()
    expect(page.find('[data-item-id="52"] [data-testid="queue-item-note"] p').text())
      .toBe('Couldn’t pause it: JClaw couldn’t save it. Nothing changed.')
    expect(page.find('[data-item-id="52"] [data-testid="queue-item-retry"]').attributes('aria-label'))
      .toBe('Retry: Then open a ticket')
  })

  it('says what a write that lands while the rail is closed did', async () => {
    serveQueue(5, { busy: true, queueSize: 1, pending: [waiting(51, 'Compare these two configs')],
      running: { turn: 9, text: 'Add the timeline as a table', attachmentNames: [], startedAt: '2026-12-05T07:38:48Z' } })
    let answer!: () => void
    registerEndpoint('/api/conversations/5/queue/51/pause', {
      method: 'POST',
      handler: () => new Promise((resolve) => {
        answer = () => resolve({ result: 'done' })
      }),
    })
    const page = await openConversation(5, 1440)
    await vi.waitFor(() => expect(queueSection(page).exists()).toBe(true), { timeout: 3000 })

    await named(page, 'Pause: Compare these two configs').trigger('click')
    await flushPromises()
    await railToggle(page).trigger('click')
    await flushPromises()
    answer()

    await vi.waitFor(() => expect(page.find('[data-testid="chat-progress-announcer"]').text())
      .toBe('Paused “Compare these two configs”'), { timeout: 3000 })
  })

  it('keeps "Sending…" on a Run now still unanswered when the rail closes and opens again, and a second press sends nothing', async () => {
    serveQueue(5, { busy: true, queueSize: 1, pending: [waiting(51, 'Compare these two configs')],
      running: { turn: 9, text: 'Add the timeline as a table', attachmentNames: [], startedAt: '2026-12-05T07:38:48Z' } })
    const writes: string[] = []
    let answer!: () => void
    for (const verb of ['run', 'pause', 'move']) {
      registerEndpoint(`/api/conversations/5/queue/51/${verb}`, {
        method: 'POST',
        handler: () => {
          writes.push(verb)
          if (verb !== 'run') return { result: 'done' }
          return new Promise((resolve) => {
            answer = () => resolve({ result: 'stopped' })
          })
        },
      })
    }
    const page = await openConversation(5, 1440)
    await vi.waitFor(() => expect(queueSection(page).exists()).toBe(true), { timeout: 3000 })

    await named(page, 'Run now: Compare these two configs').trigger('click')
    await vi.waitFor(() => expect(writes).toEqual(['run']), { timeout: 3000 })
    await railToggle(page).trigger('click')
    await flushPromises()
    expect(queueSection(page).exists()).toBe(false)
    await railToggle(page).trigger('click')
    await flushPromises()

    expect(page.find('[data-item-id="51"] [data-testid="queue-item-sending"]').text()).toBe('Sending…')
    for (const verb of ['Run now', 'Pause', 'Cancel']) {
      expect(named(page, `${verb}: Compare these two configs`).attributes('aria-description'))
        .toBe('Unavailable: it’s being sent now')
    }
    await named(page, 'Run now: Compare these two configs').trigger('click')
    await named(page, 'Pause: Compare these two configs').trigger('click')
    await flushPromises()
    expect(writes).toEqual(['run'])
    answer()
  })

  it('shows the Interrupts chip while Always interrupt is on, and the chip opens the rail with focus on Always interrupt', async () => {
    serveQueue(5, { alwaysInterrupt: true })

    const page = await openConversation(5, 1440, { attach: true })
    const chip = () => page.find('[data-testid="chat-interrupts-chip"]')
    await vi.waitFor(() => expect(chip().exists()).toBe(true), { timeout: 3000 })
    expect(chip().attributes('aria-label')).toBe('Interrupts: Always interrupt is on. Show the queue.')
    expect(queueSection(page).exists()).toBe(false)

    await chip().trigger('click')
    await vi.waitFor(() => expect(queueSection(page).exists()).toBe(true), { timeout: 3000 })
    await flushPromises()

    const box = page.find<HTMLInputElement>('[data-testid="queue-always-interrupt"]')
    expect(box.element.checked).toBe(true)
    expect(document.activeElement).toBe(box.element)
  })

  it('shows no Interrupts chip while Always interrupt is off', async () => {
    serveQueue(5, { alwaysInterrupt: false })

    const page = await openConversation(5, 1440)
    await vi.waitFor(() => expect(railToggle(page).exists()).toBe(true), { timeout: 3000 })

    expect(page.find('[data-testid="chat-interrupts-chip"]').exists()).toBe(false)
  })

  it('says under a stop marker that it stopped for an included answer by its side\'s first words, quote marks closed (JF-692)', async () => {
    serveQueue(5, { interrupted: [{ id: 91, text: 'Rewrite the note', attachmentNames: [],
      interruptedFor: 'From side conversation “Find which certbot hook reloads nginx”:\n\nOnly the deploy hook reloads nginx.',
      interruptedAt: '2026-12-05T07:38:50Z', markerMessageId: 2 }] })

    const page = await openConversation(5, 1440, { rows: [
      { id: 1, role: 'user', content: 'Rewrite the note', createdAt: '2026-12-05T07:38:00Z' },
      { id: 2, role: 'assistant', content: 'Half a note\n\n(Stopped by the user before finishing this reply.)',
        messageKind: 'stop_marker', createdAt: '2026-12-05T07:38:50Z' },
    ] })

    await vi.waitFor(() => expect(page.findAll('[data-testid="chat-interrupted-marker"]')).toHaveLength(1), { timeout: 3000 })
    expect(page.find('[data-testid="chat-interrupted-marker"]').text())
      .toBe('Stopped to answer “From side conversation ‘Find which certbot…’” first. It’s in Queue › Interrupted.')
  })

  it('says under a stop marker where its request went while it is listed under Interrupted', async () => {
    const stoppedRow = { id: 2, role: 'assistant', content: 'Half a note\n\n(Stopped by the user before finishing this reply.)',
      messageKind: 'stop_marker', createdAt: '2026-12-05T07:38:50Z' }
    const plainStop = { id: 4, role: 'assistant', content: '(Stopped by the user before replying.)', messageKind: 'stop_marker',
      createdAt: '2026-12-05T07:40:00Z' }
    const unlisted = { id: 6, role: 'assistant', content: 'Half a summary\n\n(Stopped by the user before finishing this reply.)',
      messageKind: 'stop_marker', createdAt: '2026-12-05T07:41:00Z' }
    serveQueue(5, { interrupted: [
      { id: 92, text: 'Check the hook', attachmentNames: [], interruptedFor: null, interruptedAt: '2026-12-05T07:40:00Z',
        markerMessageId: 4 },
      { id: 91, text: 'Rewrite the note', attachmentNames: [], interruptedFor: 'Add the timeline as a table',
        interruptedAt: '2026-12-05T07:38:50Z', markerMessageId: 2 },
    ] })

    const page = await openConversation(5, 1440, { rows: [
      { id: 1, role: 'user', content: 'Rewrite the note', createdAt: '2026-12-05T07:38:00Z' }, stoppedRow,
      { id: 3, role: 'user', content: 'Check the hook', createdAt: '2026-12-05T07:39:00Z' }, plainStop,
      { id: 5, role: 'user', content: 'Something else', createdAt: '2026-12-05T07:40:30Z' }, unlisted,
    ] })

    await vi.waitFor(() => expect(page.findAll('[data-testid="chat-interrupted-marker"]')).toHaveLength(2), { timeout: 3000 })
    expect(page.findAll('[data-testid="chat-interrupted-marker"]').map(p => p.text())).toEqual([
      'Stopped to answer “Add the timeline as a table” first. It’s in Queue › Interrupted.',
      'Stopped. It’s in Queue › Interrupted.',
    ])
    // F10: the line stands directly under the partial reply, in place of the note stored with it.
    const reply = (id: number) => page.find(`[data-message-id="${id}"] .prose-chat`).text()
    expect(reply(2)).toBe('Half a note')
    expect(reply(6)).toBe('Half a summary\n(Stopped by the user before finishing this reply.)')
    // Above the reply's action row, which would otherwise stand between the two.
    const above = (id: number) => page.find(`[data-message-id="${id}"] [data-testid="chat-interrupted-marker"]`)
      .element.previousElementSibling
    expect(above(2)?.classList.contains('prose-chat')).toBe(true)
    expect(above(4)?.getAttribute('data-testid')).toBe('stop-marker')
  })

  it('never docks the rail for interrupted or answered requests alone (D10)', async () => {
    serveQueue(5, {
      answered: [{ id: 81, text: 'Summarize', attachmentNames: [], answeredAt: '2026-12-05T07:31:10Z' }],
      answeredClearsInMs: 600_000,
      interrupted: [{ id: 91, text: 'Rewrite the note', attachmentNames: [], interruptedFor: null,
        interruptedAt: '2026-12-05T07:38:50Z', markerMessageId: null }],
    })

    const page = await openConversation(5, 1440)
    await vi.waitFor(() => expect(railToggle(page).exists()).toBe(true), { timeout: 3000 })
    await new Promise(resolve => setTimeout(resolve, 1100))
    await flushPromises()

    expect(queueSection(page).exists()).toBe(false)
    await railToggle(page).trigger('click')
    await flushPromises()
    expect(page.findAll('[data-testid="queue-answered"]')).toHaveLength(1)
    expect(page.findAll('[data-entry-id]')).toHaveLength(1)
  })

  it.each(['voice', 'app'])('offers no Queue and no rail toggle for it on a conversation from %s (D51)', async (channel) => {
    serveQueue(6, { busy: true, queueSize: 1, pending: [{ ...waiting(61, 'said while it answered'), fromChat: false }],
      running: { turn: 9, text: 'what is on today', attachmentNames: [], startedAt: '2026-12-05T07:38:48Z' }, channel })

    const page = await openConversation(6, 1440)
    await new Promise(resolve => setTimeout(resolve, 1100))
    await flushPromises()

    expect(railToggle(page).exists()).toBe(false)
    expect(queueSection(page).exists()).toBe(false)
  })
})

describe('Chat page — a Telegram, Slack or WhatsApp conversation\'s Queue (JF-690)', () => {
  const telegramLine = {
    busy: true,
    queueSize: 3,
    pending: [
      { ...waiting(61, 'Hi, is the pool open on Sunday?'), batch: 1, fromChat: false },
      { ...waiting(62, 'Can I move my booking to the 14th?', 2), batch: 2, fromChat: false },
      { ...waiting(63, 'Tell Mei Lin the pool closes at 9 pm on Sundays', 3), batch: 3, fromChat: true },
    ],
    running: { turn: 9, text: 'Yes please, hold it under Mei Lin Tan', attachmentNames: [], startedAt: '2026-12-05T07:38:48Z' },
    channel: 'telegram',
  }

  it('docks the rail by itself with the read-only Queue, one group per reply, and badges the toggle', async () => {
    serveQueue(6, telegramLine)

    const page = await openConversation(6, 1440)

    await vi.waitFor(() => expect(queueSection(page).exists()).toBe(true), { timeout: 3000 })
    expect(page.find('[data-testid="queue-channel"]').exists()).toBe(true)
    expect(page.find('[data-testid="chat-rail-section-queue-count"]').text()).toBe('3 waiting')
    expect(page.findAll('[data-testid="queue-channel"] section h4').map(h4 => h4.text()))
      .toEqual(['Next reply · 1 message', 'Then · 1 message', 'You, from Chat · runs as its own turn'])
    expect(page.find('[data-testid="queue-limit"]').exists()).toBe(false)
    expect(named(page, 'Pause all')).toBeUndefined()
    await railToggle(page).trigger('click')
    await flushPromises()
    expect(page.find('[data-testid="chat-rail-badge"]').text()).toBe('3')
  })

  it('names the bot and each group\'s sender the queue read gives (JF-889)', async () => {
    serveQueue(6, { ...telegramLine, bot: 'HarbourBookingsBot', pending: [
      { ...telegramLine.pending[0]!, senderName: 'Mei Lin Tan' },
      { ...telegramLine.pending[1]!, senderName: 'Arjun Nair' },
      { ...telegramLine.pending[2]!, senderName: null },
    ] })

    const page = await openConversation(6, 1440)

    await vi.waitFor(() => expect(queueSection(page).exists()).toBe(true), { timeout: 3000 })
    expect(page.find('[data-testid="queue-channel"] > p').text()).toBe('Waiting on Telegram for @HarbourBookingsBot')
    expect(page.findAll('[data-testid="queue-channel"] section h4').map(h4 => h4.text())).toEqual([
      'Next reply · 1 message from Mei Lin Tan', 'Then · 1 message from Arjun Nair', 'You, from Chat · runs as its own turn'])
  })

  it('shows only the operator\'s own waiting message in the transcript, saying it runs after the guests\' replies', async () => {
    serveQueue(6, telegramLine)

    const page = await openConversation(6, 1440)

    await vi.waitFor(() => expect(page.findAll('[data-testid="queued-message"]')).toHaveLength(1), { timeout: 3000 })
    expect(page.find('[data-testid="queued-bubble"]').text()).toBe('Tell Mei Lin the pool closes at 9 pm on Sundays')
    expect(page.find('[data-testid="queued-label"]').text()).toBe('Queued · runs as its own turn, after the guests’ replies')
  })

  it('says only that the operator\'s message runs as its own turn when no guest\'s waits ahead of it', async () => {
    serveQueue(6, { ...telegramLine, queueSize: 2, pending: [
      { ...waiting(63, 'Tell Mei Lin the pool closes at 9 pm on Sundays'), batch: 1, fromChat: true },
      { ...waiting(61, 'Hi, is the pool open on Sunday?', 2), batch: 2, fromChat: false },
    ] })

    const page = await openConversation(6, 1440)

    await vi.waitFor(() => expect(page.findAll('[data-testid="queued-label"]')).toHaveLength(1), { timeout: 3000 })
    expect(page.find('[data-testid="queued-label"]').text()).toBe('Queued · runs as its own turn')
  })

  it('leaves the rail closed and offers no toggle for it on a channel conversation with nothing waiting', async () => {
    serveQueue(6, { channel: 'whatsapp' })

    const page = await openConversation(6, 1440)
    await new Promise(resolve => setTimeout(resolve, 1100))
    await flushPromises()

    expect(railToggle(page).exists()).toBe(false)
    expect(queueSection(page).exists()).toBe(false)
  })

  it('docks the rail for a request its first read lists inside the load window, ahead of an outline held for it (JF-818)', async () => {
    let answer!: () => void
    const answered = new Promise<void>((resolve) => {
      answer = resolve
    })
    registerEndpoint('/api/conversations/5/queue', async () => {
      await answered
      return { busy: false, queueSize: 1, stoppable: false, stopDropsQueue: false, pending: [waiting(51, 'Compare these two configs')],
        clears: 0, running: null, limit: 20, channel: 'web' }
    })
    // Background still reading, so the Queue alone decides the rail.
    registerEndpoint('/api/conversations/5/background-work', () => new Promise(() => {}))
    const page = await openConversation(5, 784)
    const frame = (page.findComponent(ChatShell).vm as unknown as { shell: ChatShellFrame }).shell

    frame.setAvailable('outline', true, 'outline')
    await flushPromises()
    expect(frame.outline.value).toMatchObject({ reachable: true, mode: 'overlay', shown: false })
    expect(railToggle(page).exists()).toBe(false)

    answer()

    await vi.waitFor(() => expect(frame.rail.value).toMatchObject({ reachable: true, mode: 'docked', shown: true }))
    expect(frame.outline.value).toMatchObject({ reachable: true, mode: 'overlay', shown: false })
    expect(page.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['51'])
  })

  it('says nothing to the frame when its read fails, so an outline held for the rail waits on (JF-818)', async () => {
    registerEndpoint('/api/conversations/5/queue', (event: H3Event) => {
      setResponseStatus(event, 500)
      return { type: 'error', code: 'internal_error', message: 'An unexpected error occurred.', template: null }
    })
    // The rail's other sections read empty, so only the Queue's silence can hold the outline.
    registerEndpoint('/api/conversations/5/background-work', () => ({ asOf: '2026-12-05T07:40:00Z', running: [], ended: [] }))
    registerEndpoint('/api/conversations/5/btw', () => ({ limit: 20, exchanges: [] }))
    const page = await openConversation(5, 784)
    const frame = (page.findComponent(ChatShell).vm as unknown as { shell: ChatShellFrame }).shell

    frame.setAvailable('outline', true, 'outline')
    await flushPromises()

    expect(frame.outline.value).toMatchObject({ reachable: true, mode: 'overlay', shown: false })
    expect(railToggle(page).exists()).toBe(false)
  })
})
