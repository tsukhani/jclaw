import { describe, it, expect, vi, beforeEach, afterEach, afterAll, onTestFinished } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { enableAutoUnmount, flushPromises, type VueWrapper } from '@vue/test-utils'
import { readBody, setResponseStatus, type H3Event } from 'h3'
import Chat from '~/pages/chat.vue'
import type { ConversationQueueStatus, QueuedMessageView, RunningRequestView } from '~/composables/useChatBackgroundTurn'
import { serveConversation } from './conversation-endpoint'
import { fakeConversationStreams, streamOn } from './conversation-stream'
import { clickWithPointer, stubFocusVisible } from './focus-visible'

/**
 * JF-688: a request waiting in a web conversation shows as the operator's bubble at the end of the chat (M1-59..M1-61),
 * with Send now and Cancel acting on the Queue's line, and a send past the limit is refused above the message box (M1-75).
 * The fixtures are shaped as ApiConversationQueueControllerTest pins the server's answers.
 */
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

function waiting(id: number, text: string, position: number, extra: Partial<QueuedMessageView> = {}): QueuedMessageView {
  return { id, text, attachmentNames: [], position, paused: false, queuedAt: '2026-12-05T07:39:05Z', ...extra }
}
const RUNNING: RunningRequestView = { turn: 9, text: 'Add the timeline as a table', attachmentNames: [], startedAt: '2026-12-05T07:38:48Z' }

interface Line { pending: QueuedMessageView[], running?: RunningRequestView | null, channel?: string, clears?: number }

/**
 * GET /api/conversations/5/queue, answering whatever `line` holds when it is read. `clears` counts the requests a Cancel
 * dropped, as the server's read does: a read listing fewer with it unmoved is a turn taking the first.
 */
function serveLine(line: Line) {
  registerEndpoint('/api/conversations/5/queue', (): ConversationQueueStatus => ({
    busy: line.running !== null, queueSize: line.pending.length, stoppable: line.running !== null, stopDropsQueue: false,
    pending: line.pending, clears: line.clears ?? 0, running: line.running === undefined ? RUNNING : line.running, limit: 20,
    channel: line.channel ?? 'web', timezone: 'Asia/Singapore',
  }))
}

/** As the server drops a canceled request: out of the line, the rest renumbered, and `clears` moved. */
function cancelIn(line: Line, id: number) {
  line.pending = line.pending.filter(q => q.id !== id).map((q, k) => ({ ...q, position: k + 1 }))
  line.clears = (line.clears ?? 0) + 1
}

/** The conversation stream, open, so a turn's `init` reaches the page as it would once a request starts running. */
function openStream() {
  const stream = streamOn(5)
  stream.open()
  return stream
}

/** One queue write's route; `answer` is called with each request's body. */
function serveWrite(path: string, method: 'POST' | 'DELETE', answer: (body: unknown, event: H3Event) => unknown) {
  const bodies: unknown[] = []
  registerEndpoint(`/api/conversations/5/queue${path}`, {
    method,
    handler: async (event: H3Event) => {
      const body = method === 'POST' ? await readBody(event) : undefined
      bodies.push(body)
      return answer(body, event)
    },
  })
  return bodies
}

/** ApiResponses.error's envelope for a 500, as the queue's writes answer one. */
function failed(event: H3Event) {
  setResponseStatus(event, 500)
  return { type: 'error', code: 'internal_error', message: 'An unexpected error occurred.' }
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

async function openConversation(width = 1440) {
  serveConversation(5, [{ id: 1, role: 'user', content: 'hello', createdAt: '2026-12-05T07:30:00Z' }])
  const page = await mountSuspended(Chat, { attachTo: document.body })
  await flushPromises()
  await (page.vm as unknown as { loadConversation: (id: number) => Promise<void> }).loadConversation(5)
  await flushPromises()
  await resize(width)
  return page
}

const bubbles = (page: VueWrapper) => page.findAll('[data-testid="queued-message"]')
const bubbleText = (page: VueWrapper) => bubbles(page).map(b => b.find('[data-testid="queued-bubble"]').text())
const statuses = (page: VueWrapper) => bubbles(page).map(b => b.find('[data-testid="queued-label"]').text())
/** Each bubble's buttons, by the names they are announced with. */
const bubbleButtons = (page: VueWrapper) => bubbles(page).map(b => b.findAll('button').map(x => x.attributes('aria-label')))
const bubbleFor = (page: VueWrapper, text: string) => bubbles(page).find(b => b.find('[data-testid="queued-bubble"]').text() === text)!
const announcer = (page: VueWrapper) => page.find('[data-testid="chat-progress-announcer"]')

describe('Chat page — a waiting request as the operator\'s bubble (JF-688)', () => {
  it('shows each waiting request at the end of the chat with its place, Send now and Cancel, and lists the same requests in the Queue', async () => {
    serveLine({ pending: [waiting(51, 'Compare these two configs', 1), waiting(52, 'Then open a ticket', 2)] })

    const page = await openConversation()

    await vi.waitFor(() => expect(bubbles(page)).toHaveLength(2), { timeout: 3000 })
    expect(bubbleText(page)).toEqual(['Compare these two configs', 'Then open a ticket'])
    expect(statuses(page)).toEqual(['Queued · next', 'Queued · 2nd'])
    expect(bubbleButtons(page)).toEqual([
      ['Send now: Compare these two configs', 'Cancel: Compare these two configs'],
      ['Send now: Then open a ticket', 'Cancel: Then open a ticket'],
    ])
    const transcript = page.find('#chat-transcript').text()
    expect(transcript.indexOf('hello')).toBeLessThan(transcript.indexOf('Compare these two configs'))
    await vi.waitFor(() => expect(page.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['51', '52']),
      { timeout: 3000 })
  })

  it('Send now is the Queue\'s Run now: it names the running turn, shows Sending… in place of its actions until answered, then says it runs', async () => {
    const line: Line = { pending: [waiting(51, 'Compare these two configs', 1), waiting(52, 'Then open a ticket', 2)] }
    serveLine(line)
    let answer!: () => void
    const runs = serveWrite('/51/run', 'POST', () => new Promise((resolve) => {
      answer = () => {
        line.pending = [waiting(52, 'Then open a ticket', 1)]
        line.running = { turn: 10, text: 'Compare these two configs', attachmentNames: [], startedAt: '2026-12-05T07:40:00Z' }
        resolve({ result: 'stopped' })
      }
    }))
    const page = await openConversation()
    const stream = openStream()
    await vi.waitFor(() => expect(bubbles(page)).toHaveLength(2), { timeout: 3000 })

    await bubbleFor(page, 'Compare these two configs').find('[data-testid="queued-send-now"]').trigger('click')

    await vi.waitFor(() => expect(runs).toEqual([{ turn: 9 }]), { timeout: 3000 })
    await flushPromises()
    expect(statuses(page)).toEqual(['Sending…', 'Queued · 2nd'])
    expect(bubbleButtons(page)[0]).toEqual([])
    expect(page.find('[data-item-id="51"] [data-testid="queue-item-sending"]').text()).toBe('Sending…')

    answer()
    await vi.waitFor(() => expect(announcer(page).text()).toBe('Running “Compare these two configs” now'), { timeout: 3000 })
    await vi.waitFor(() => expect(page.find('[data-testid="queue-running"] p').text()).toBe('Compare these two configs'),
      { timeout: 3000 })
    expect(runs).toHaveLength(1)

    // Its turn starts: the request leaves the end of the chat, and the one behind it is next.
    stream.send({ type: 'init', conversationId: 5 })
    await vi.waitFor(() => expect(bubbleText(page)).toEqual(['Then open a ticket']), { timeout: 3000 })
    expect(statuses(page)).toEqual(['Queued · next'])
  })

  it('outlines a paused request\'s bubble with no fill, says Paused, and still offers Send now, which runs it', async () => {
    serveLine({ pending: [waiting(51, 'One', 1), waiting(52, 'Held back', 2, { paused: true }), waiting(53, 'Three', 3)] })
    const runs = serveWrite('/52/run', 'POST', () => ({ result: 'stopped' }))
    const page = await openConversation()
    await vi.waitFor(() => expect(bubbles(page)).toHaveLength(3), { timeout: 3000 })

    expect(statuses(page)).toEqual(['Queued · next', 'Paused', 'Queued · 2nd'])
    const held = bubbleFor(page, 'Held back')
    expect(held.find('[data-testid="queued-bubble"]').classes()).toEqual(expect.arrayContaining(['border', 'border-dashed', 'border-input', 'text-fg-primary']))
    expect(held.find('[data-testid="queued-bubble"]').classes()).not.toContain('bg-muted')
    expect(bubbleFor(page, 'One').find('[data-testid="queued-bubble"]').classes()).toEqual(expect.arrayContaining(['bg-muted', 'text-fg-strong']))
    expect(held.findAll('button').map(b => b.attributes('aria-label'))).toEqual(['Send now: Held back', 'Cancel: Held back'])

    await held.find('[data-testid="queued-send-now"]').trigger('click')

    await vi.waitFor(() => expect(runs).toEqual([{ turn: 9 }]), { timeout: 3000 })
  })

  it('leaves a Send now the server failed to save under its bubble with Retry, which sends it again', async () => {
    serveLine({ pending: [waiting(51, 'Compare these two configs', 1)] })
    let fail = true
    const runs = serveWrite('/51/run', 'POST', (_, event) => (fail ? failed(event) : { result: 'stopped' }))
    const page = await openConversation()
    await vi.waitFor(() => expect(bubbles(page)).toHaveLength(1), { timeout: 3000 })

    await page.find('[data-testid="queued-send-now"]').trigger('click')

    await vi.waitFor(() => expect(page.find('[data-testid="queued-note"]').exists()).toBe(true), { timeout: 3000 })
    expect(page.find('[data-testid="queued-note"] p').text()).toBe('Couldn’t run it: JClaw couldn’t save it. Nothing changed.')
    expect(statuses(page)).toEqual(['Queued · next'])
    expect(announcer(page).text()).toBe('Couldn’t run “Compare these two configs”: JClaw couldn’t save it')
    const retry = page.find('[data-testid="queued-retry"]')
    expect(retry.attributes('aria-label')).toBe('Retry: Compare these two configs')

    fail = false
    await retry.trigger('click')

    await vi.waitFor(() => expect(runs).toHaveLength(2), { timeout: 3000 })
    await vi.waitFor(() => expect(announcer(page).text()).toBe('Running “Compare these two configs” now'), { timeout: 3000 })
    expect(page.find('[data-testid="queued-note"]').exists()).toBe(false)
  })

  it('says a Send now on a request another tab canceled, which no Retry can change, and the bubble goes with the request', async () => {
    const line: Line = { pending: [waiting(51, 'Compare these two configs', 1)] }
    serveLine(line)
    serveWrite('/51/run', 'POST', (_, event) => {
      cancelIn(line, 51)
      setResponseStatus(event, 409)
      return { type: 'error', code: 'queue_item_gone', message: 'It\'s no longer waiting: it already ran or was canceled.' }
    })
    const page = await openConversation()
    await vi.waitFor(() => expect(bubbles(page)).toHaveLength(1), { timeout: 3000 })

    await page.find('[data-testid="queued-send-now"]').trigger('click')

    await vi.waitFor(() => expect(announcer(page).text())
      .toBe('Couldn’t run “Compare these two configs”: it’s no longer waiting: it already ran or was canceled'), { timeout: 3000 })
    await vi.waitFor(() => expect(bubbles(page)).toHaveLength(0), { timeout: 3000 })
  })

  it('Cancel removes the request from the line and the chat; a Cancel that failed leaves its line under the bubble', async () => {
    const line: Line = { pending: [waiting(51, 'Compare these two configs', 1), waiting(52, 'Then open a ticket', 2)] }
    serveLine(line)
    const cancels = serveWrite('/51', 'DELETE', () => {
      cancelIn(line, 51)
      return { result: 'done' }
    })
    serveWrite('/52', 'DELETE', (_, event) => failed(event))
    const page = await openConversation()
    await vi.waitFor(() => expect(bubbles(page)).toHaveLength(2), { timeout: 3000 })

    await bubbleFor(page, 'Compare these two configs').find('[data-testid="queued-cancel"]').trigger('click')

    await vi.waitFor(() => expect(bubbleText(page)).toEqual(['Then open a ticket']), { timeout: 3000 })
    expect(cancels).toHaveLength(1)
    expect(statuses(page)).toEqual(['Queued · next'])
    expect(announcer(page).text()).toBe('Canceled “Compare these two configs”')

    await page.find('[data-testid="queued-cancel"]').trigger('click')

    await vi.waitFor(() => expect(page.find('[data-testid="queued-note"] p').text())
      .toBe('Couldn’t cancel it: JClaw couldn’t save it. Nothing changed.'), { timeout: 3000 })
    expect(bubbleText(page)).toEqual(['Then open a ticket'])
  })

  it('puts no line under the bubble for a Pause the Queue failed to save, a control the bubble does not offer', async () => {
    serveLine({ pending: [waiting(51, 'Compare these two configs', 1)] })
    serveWrite('/51/pause', 'POST', (_, event) => failed(event))
    const page = await openConversation()
    await vi.waitFor(() => expect(page.find('[data-item-id="51"]').exists()).toBe(true), { timeout: 3000 })

    await page.findAll('button').find(b => b.attributes('aria-label') === 'Pause: Compare these two configs')!.trigger('click')

    await vi.waitFor(() => expect(page.find('[data-item-id="51"] [data-testid="queue-item-note"]').exists()).toBe(true),
      { timeout: 3000 })
    expect(page.find('[data-testid="queued-note"]').exists()).toBe(false)
  })

  it('shows only the operator\'s own waiting message on a channel conversation, whose line is its senders\', with nothing to act on', async () => {
    serveLine({ pending: [
      waiting(50, 'Hi, is the pool open on Sunday?', 1, { batch: 1, fromChat: false }),
      waiting(51, 'Tell Mei Lin the pool closes at 9 pm', 2, { batch: 2, fromChat: true }),
    ], channel: 'telegram' })

    const page = await openConversation()

    await vi.waitFor(() => expect(bubbles(page)).toHaveLength(1), { timeout: 3000 })
    expect(bubbleText(page)).toEqual(['Tell Mei Lin the pool closes at 9 pm'])
    expect(statuses(page)).toEqual(['Queued · runs as its own turn, after the guests’ replies'])
    expect(bubbleButtons(page)).toEqual([[]])
  })

  it('shows a send that queued at once, with nothing to act on until the Queue\'s read lists it, then Send now and Cancel', async () => {
    const line: Line = { pending: [] }
    let held: Promise<void> | null = null
    let release!: () => void
    let reads = 0
    registerEndpoint('/api/conversations/5/queue', async (): Promise<ConversationQueueStatus> => {
      reads++
      if (held) await held
      return { busy: true, queueSize: line.pending.length, stoppable: true, stopDropsQueue: false, pending: line.pending,
        clears: 0, running: RUNNING, limit: 20, channel: 'web', timezone: 'Asia/Singapore' }
    })
    registerEndpoint('/api/chat/turn', {
      method: 'POST',
      handler: () => {
        held = new Promise((resolve) => {
          release = resolve
        })
        line.pending = [waiting(51, 'Compare these two configs', 1)]
        return { status: 'queued', conversationId: 5, position: 1 }
      },
    })
    const page = await openConversation()
    await vi.waitFor(() => expect(reads).toBeGreaterThan(0), { timeout: 3000 })
    await flushPromises()

    await page.find<HTMLTextAreaElement>('textarea').setValue('Compare these two configs')
    await page.find('form').trigger('submit.prevent')

    await vi.waitFor(() => expect(bubbleText(page)).toEqual(['Compare these two configs']), { timeout: 3000 })
    expect(statuses(page)).toEqual(['Queued · next'])
    expect(bubbleButtons(page)).toEqual([[]])

    release()
    await vi.waitFor(() => expect(bubbleButtons(page)).toEqual([['Send now: Compare these two configs', 'Cancel: Compare these two configs']]),
      { timeout: 3000 })
    expect(bubbles(page)).toHaveLength(1)
  })

  it('shows a Reply\'s quote above its words, and the files sent with it one chip each', async () => {
    const folded = '[Replying to an earlier reply from you]\n> Three guests waited over six hours.\n\nSend each of them the apology'
    serveLine({ pending: [waiting(51, folded, 1, { attachmentNames: ['guests.csv', 'apology.md'] })] })

    const page = await openConversation()

    await vi.waitFor(() => expect(bubbles(page)).toHaveLength(1), { timeout: 3000 })
    expect(page.find('[data-testid="queued-message"] [data-testid="message-quote"]').text())
      .toBe('Replying to an earlier reply from youThree guests waited over six hours.')
    expect(page.find('[data-testid="queued-message"] span[title="guests.csv"]').text()).toBe('guests.csv')
    expect(page.findAll('[data-testid="queued-message"] span[title]').map(s => s.text())).toEqual(['guests.csv', 'apology.md'])
    expect(bubbleButtons(page)).toEqual([['Send now: Send each of them the apology', 'Cancel: Send each of them the apology']])
  })

  describe('focus (WCAG 2.4.3)', () => {
    it('moves from Send now to "Sending…" while it is out, and to the message box once the request runs and its bubble leaves', async () => {
      const line: Line = { pending: [waiting(51, 'Compare these two configs', 1)] }
      serveLine(line)
      let answer!: () => void
      serveWrite('/51/run', 'POST', () => new Promise((resolve) => {
        answer = () => {
          line.pending = []
          resolve({ result: 'stopped' })
        }
      }))
      const page = await openConversation()
      const stream = openStream()
      await vi.waitFor(() => expect(bubbles(page)).toHaveLength(1), { timeout: 3000 })
      const send = page.find<HTMLButtonElement>('[data-testid="queued-send-now"]')
      send.element.focus()

      await send.trigger('click')
      await vi.waitFor(() => expect(statuses(page)).toEqual(['Sending…']), { timeout: 3000 })
      await flushPromises()
      expect(document.activeElement).toBe(page.find('[data-testid="queued-label"]').element)

      answer()
      await vi.waitFor(() => expect(announcer(page).text()).toBe('Running “Compare these two configs” now'), { timeout: 3000 })
      expect(document.activeElement).toBe(page.find('[data-testid="queued-label"]').element)
      stream.send({ type: 'init', conversationId: 5 })
      await vi.waitFor(() => expect(bubbles(page)).toHaveLength(0), { timeout: 3000 })
      await vi.waitFor(() => expect(document.activeElement?.id).toBe('chat-message-input'), { timeout: 3000 })
    })

    it('leaves focus where a pointer\'s Cancel put it once the bubble goes, so a tap raises no keyboard in the message box', async () => {
      const line: Line = { pending: [waiting(51, 'Compare these two configs', 1)] }
      serveLine(line)
      serveWrite('/51', 'DELETE', () => {
        cancelIn(line, 51)
        return { result: 'done' }
      })
      onTestFinished(stubFocusVisible())
      const page = await openConversation()
      await vi.waitFor(() => expect(bubbles(page)).toHaveLength(1), { timeout: 3000 })

      clickWithPointer(page.find('[data-testid="queued-cancel"]').element)

      await vi.waitFor(() => expect(bubbles(page)).toHaveLength(0), { timeout: 3000 })
      await flushPromises()
      expect(document.activeElement?.id).not.toBe('chat-message-input')
    })

    it('goes back to Cancel when a Retry of a failed Cancel leaves with its note', async () => {
      serveLine({ pending: [waiting(51, 'Compare these two configs', 1)] })
      let answer!: () => void
      let calls = 0
      serveWrite('/51', 'DELETE', (_, event) => {
        calls++
        if (calls === 1) return failed(event)
        return new Promise((resolve) => {
          answer = () => resolve(failed(event))
        })
      })
      const page = await openConversation()
      await vi.waitFor(() => expect(bubbles(page)).toHaveLength(1), { timeout: 3000 })
      await page.find('[data-testid="queued-cancel"]').trigger('click')
      await vi.waitFor(() => expect(page.find('[data-testid="queued-retry"]').exists()).toBe(true), { timeout: 3000 })
      const retry = page.find<HTMLButtonElement>('[data-testid="queued-retry"]')
      retry.element.focus()

      await retry.trigger('click')
      await flushPromises()

      expect(page.find('[data-testid="queued-retry"]').exists()).toBe(false)
      expect(document.activeElement).toBe(page.find('[data-testid="queued-cancel"]').element)
      answer()
      await vi.waitFor(() => expect(page.find('[data-testid="queued-retry"]').exists()).toBe(true), { timeout: 3000 })
    })
  })

  describe('a send past the limit (M1-75)', () => {
    it('is refused above the message box, which keeps the text, until a Cancel on a bubble frees a place', async () => {
      const line: Line = { pending: Array.from({ length: 20 }, (_, k) => waiting(100 + k, `Waiting ${k + 1}`, k + 1)) }
      serveLine(line)
      const sends: unknown[] = []
      registerEndpoint('/api/chat/turn', {
        method: 'POST',
        handler: async (event: H3Event) => {
          sends.push(await readBody(event))
          setResponseStatus(event, 409)
          return { type: 'error', code: 'queue_full', message: 'Not queued: 20 messages are waiting. Cancel or run one first.' }
        },
      })
      serveWrite('/100', 'DELETE', () => {
        cancelIn(line, 100)
        return { result: 'done' }
      })
      const page = await openConversation()
      await vi.waitFor(() => expect(bubbles(page)).toHaveLength(20), { timeout: 3000 })

      await page.find<HTMLTextAreaElement>('textarea').setValue('Also check the Slack binding')
      await page.find('form').trigger('submit.prevent')

      await vi.waitFor(() => expect(page.find('[data-testid="chat-queue-full-notice"]').exists()).toBe(true), { timeout: 3000 })
      expect(sends).toHaveLength(1)
      expect(page.find('[data-testid="queue-full-title"]').text()).toBe('Not queued: 20 messages are waiting')
      expect(page.find<HTMLTextAreaElement>('textarea').element.value).toBe('Also check the Slack binding')
      expect(bubbles(page)).toHaveLength(20)
      await vi.waitFor(() => expect(announcer(page).text()).toBe('Not queued: 20 messages are waiting.'), { timeout: 3000 })

      await bubbleFor(page, 'Waiting 1').find('[data-testid="queued-cancel"]').trigger('click')

      await vi.waitFor(() => expect(bubbles(page)).toHaveLength(19), { timeout: 3000 })
      expect(page.find('[data-testid="chat-queue-full-notice"]').exists()).toBe(false)
      expect(page.find<HTMLTextAreaElement>('textarea').element.value).toBe('Also check the Slack binding')
    })
  })
})
