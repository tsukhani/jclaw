import { describe, it, expect, afterEach, beforeEach, onTestFinished, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { readBody, setResponseStatus, type H3Event } from 'h3'
import { computed, defineComponent, h, nextTick, ref } from 'vue'
import { TooltipProvider } from 'reka-ui'
import ChatQueueSection from '~/components/chat/queue/ChatQueueSection.vue'
import ChatQueueSideList from '~/components/chat/queue/ChatQueueSideList.vue'
import type { SideConversation } from '~/composables/useChatSides'
import { useConfirm } from '~/composables/useConfirm'
import { queuedStatus, queueWriteFailure, useChatQueueActions } from '~/composables/useChatQueueActions'
import type { AnsweredRequestView, ConversationQueueStatus, InterruptedRequestView, QueuedMessageView, RunningRequestView } from '~/composables/useChatQueue'
import { focusoutAsChromium } from './chromium-focusout'
import { clickWithPointer, stubFocusVisible } from './focus-visible'
import { until } from './until'

/**
 * The Queue section (JF-228) against a fake of the server's line: each write goes to the route the server serves, and
 * the section's own reread, as the chat page makes it, brings the line back through GET /queue.
 */
const CONVO = 7
const BASE = `/api/conversations/${CONVO}/queue`

interface Request { method: string, path: string, body: unknown }
let requests: Request[]
let line: QueuedMessageView[]
let running: RunningRequestView | null
let answered: AnsweredRequestView[]
let interrupted: InterruptedRequestView[]
let clears: number
let unregister: Array<() => void> = []
/** What the section handed the page's live region, in order. */
let announced: string[]
/** Reads the queue as another tab's write or the page's next read would. */
let rereadNow: () => Promise<unknown>
/** Per route, an answer that overrides the fake's own: a refusal or a held response. */
let override: Record<string, (event: H3Event) => unknown>
/** The zone the read says Settings shows times in. */
let zone: string | undefined

function item(id: number, text: string, extra: Partial<QueuedMessageView> = {}): QueuedMessageView {
  return { id, text, attachmentNames: [], position: 0, paused: false, queuedAt: '2026-12-05T07:39:05Z', ...extra }
}

function renumber() {
  line = line.map((q, i) => ({ ...q, position: i + 1 }))
}

function status(): ConversationQueueStatus {
  return { busy: running != null, queueSize: line.length, stoppable: true, stopDropsQueue: false,
    pending: line, clears, running, answered, interrupted, limit: 20, channel: 'web', ...(zone ? { timezone: zone } : {}) }
}

function serve(path: string, method: 'POST' | 'DELETE', act: (body: unknown, event: H3Event) => unknown) {
  const route = `${method} ${path}`
  unregister.push(registerEndpoint(path, {
    method,
    handler: async (event: H3Event) => {
      const body = method === 'POST' ? await readBody(event) : undefined
      // registerEndpoint serves under its own /_ prefix.
      requests.push({ method, path: event.path.replace(/^\/_/, ''), body })
      if (override[route]) return override[route](event)
      return act(body, event)
    },
  }))
}

function refuse(event: H3Event, code: 'queue_item_gone' | 'queue_line_changed') {
  setResponseStatus(event, 409)
  return { type: 'error', code, message: code === 'queue_item_gone'
    ? 'It\'s no longer waiting: it already ran or was canceled.'
    : 'The waiting messages are no longer in the order the move named.' }
}

/** A turn ended and the drain took the first request, which the page has not read yet. */
function drainFirst() {
  line = line.slice(1)
  renumber()
}

function find(id: number) {
  return line.find(q => q.id === id)
}

/** Registers the queue's routes for the items the line holds now. */
function serveLine() {
  serve(`${BASE}/pause`, 'POST', () => {
    const changed = line.filter(q => !q.paused).length
    line = line.map(q => ({ ...q, paused: true }))
    return { changed }
  })
  serve(`${BASE}/resume`, 'POST', () => {
    const changed = line.filter(q => q.paused).length
    line = line.map(q => ({ ...q, paused: false }))
    return { changed }
  })
  // One registration per URL: a second one for another method replaces the first.
  unregister.push(registerEndpoint(BASE, async (event: H3Event) => {
    if (event.method === 'GET') {
      const read = override[`GET ${BASE}`]
      return read ? read(event) : status()
    }
    requests.push({ method: event.method, path: BASE, body: undefined })
    const refused = override[`DELETE ${BASE}`]
    if (refused) return refused(event)
    const changed = line.length
    line = []
    clears++
    return { changed }
  }))
  for (const q of [...line]) {
    const id = q.id!
    serve(`${BASE}/${id}/pause`, 'POST', () => {
      find(id)!.paused = true
      return { result: 'done' }
    })
    serve(`${BASE}/${id}/resume`, 'POST', () => {
      find(id)!.paused = false
      return { result: 'done' }
    })
    serve(`${BASE}/${id}`, 'DELETE', () => {
      line = line.filter(x => x.id !== id)
      clears++
      renumber()
      return { result: 'done' }
    })
    serve(`${BASE}/${id}/move`, 'POST', (body, event) => {
      const { to, order } = body as { to: number, order: number[] }
      const moving = find(id)
      if (!moving) return refuse(event, 'queue_item_gone')
      if (order.join() !== line.map(q => q.id).join()) return refuse(event, 'queue_line_changed')
      line = line.filter(x => x.id !== id)
      line.splice(to, 0, moving)
      renumber()
      return { result: 'done' }
    })
    serve(`${BASE}/${id}/run`, 'POST', () => {
      const runs = find(id)!
      line = line.filter(x => x.id !== id)
      running = { turn: (running?.turn ?? 0) + 1, text: runs.text, attachmentNames: runs.attachmentNames,
        startedAt: '2026-12-05T07:40:00Z' }
      renumber()
      return { result: 'stopped' }
    })
  }
}

/** Holds the section's actions as the chat page does, over the line its reread brings back, and its sides when given. */
const Host = defineComponent({
  props: { sides: { type: Array as () => SideConversation[] | null, default: null } },
  setup(props) {
    const shown = ref<ConversationQueueStatus>(status())
    // As the page's readQueue: the server's answer, or null when the read failed.
    async function reread() {
      try {
        const read = await $fetch<ConversationQueueStatus>(BASE)
        shown.value = read
        return read
      }
      catch {
        return null
      }
    }
    rereadNow = reread
    const actions = useChatQueueActions({
      conversationId: ref(CONVO),
      line: computed(() => shown.value.pending ?? []),
      running: computed(() => shown.value.running ?? null),
      limit: computed(() => shown.value.limit ?? 20),
      interrupted: computed(() => shown.value.interrupted ?? []),
      answered: computed(() => shown.value.answered ?? []),
      alwaysInterrupt: computed(() => shown.value.alwaysInterrupt === true),
      reread,
      announce: text => announced.push(text),
    })
    return () => h(TooltipProvider, null, () => h(ChatQueueSection, {
      actions,
      running: shown.value.running ?? null,
      limit: shown.value.limit ?? 20,
      timezone: shown.value.timezone ?? null,
      answered: shown.value.answered ?? [],
      interrupted: shown.value.interrupted ?? [],
    }, props.sides ? { side: () => h(ChatQueueSideList, { sides: props.sides!, timezone: 'Asia/Singapore' }) } : undefined))
  },
})

/** A write and the reread after it each make a round trip through the in-process endpoint: a few ticks each. */
async function settle() {
  for (let i = 0; i < 20; i++) await flushPromises()
}

/** Attached to the document where a test follows focus, which jsdom tracks only for attached nodes. */
async function mountQueue({ attach = false, sides = null as SideConversation[] | null } = {}) {
  serveLine()
  const wrapper = await mountSuspended(Host, { props: { sides }, ...(attach ? { attachTo: document.body } : {}) })
  await settle()
  return wrapper
}

type Wrapper = Awaited<ReturnType<typeof mountQueue>>
const button = (w: Wrapper, name: string) => {
  const found = w.findAll('button').find(b => b.attributes('aria-label') === name)
  if (!found) throw new Error(`no button named ${name}: ${w.findAll('button').map(b => b.attributes('aria-label')).join(' | ')}`)
  return found
}
const texts = (w: Wrapper) => w.findAll('[data-item-id]').map(li => li.find('p').text())
const live = () => announced.at(-1)
const ids = (w: Wrapper) => w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))
const textOf = (w: Wrapper, selector: string) => {
  const found = w.find(selector)
  return found.exists() ? found.text() : null
}
const named = (w: Wrapper, name: string) => w.findAll('button').some(b => b.attributes('aria-label') === name)
const moveMenuItems = () => document.querySelectorAll('[data-testid="queue-move-menu"] [role="menuitem"]').length
const focusedOn = (selector: string) => document.activeElement?.matches(selector) === true

beforeEach(() => {
  focusoutAsChromium()
  localStorage.clear()
  requests = []
  announced = []
  clears = 0
  override = {}
  zone = undefined
  answered = []
  interrupted = []
  running = { turn: 41, text: 'Add the timeline as a table', attachmentNames: [], startedAt: '2026-12-05T07:38:48Z' }
  line = [
    item(42, 'Compare these two nginx configs and tell me which one dropped the webhook location block',
      { attachmentNames: ['nginx-before.conf', 'nginx-after.conf'] }),
    item(43, 'Draft a short apology for the guests whose questions went unanswered overnight', { paused: true }),
    item(44, 'Then open a JF ticket for the cert-renewal hook so this can\'t recur'),
  ]
  renumber()
})
afterEach(() => {
  unregister.forEach(off => off())
  unregister = []
  const { _state, _resolve } = useConfirm()
  if (_state.open) _resolve(false)
  vi.useRealTimers()
})

describe('ChatQueueSection: what it shows', () => {
  it('lists the running request, then the waiting ones numbered among those that will run, a paused one in words', async () => {
    const w = await mountQueue()

    expect(w.find('[data-testid="chat-rail-section-queue-count"]').text()).toBe('3 waiting · 1 paused3 waiting')
    expect(w.find('[data-testid="queue-limit"]').text()).toBe('3 of 20 waiting')
    expect(w.find('[data-testid="queue-queued-toggle"]').text()).toBe('Queued 4')
    expect(w.find('[data-testid="queue-running"] p').text()).toBe('Add the timeline as a table')
    expect(texts(w)).toEqual([
      'Compare these two nginx configs and tell me which one dropped the webhook location block',
      'Draft a short apology for the guests whose questions went unanswered overnight',
      'Then open a JF ticket for the cert-renewal hook so this can\'t recur',
    ])
    const marks = w.findAll('[data-item-id]').map(li => li.findAll('span').map(s => s.text()).find(t => /^(\d|Paused)/.test(t)))
    expect(marks).toEqual(['1Runs next.', 'Paused.', '2Runs in position 2.'])
    expect(w.find('[data-item-id="43"] [data-testid="queue-item-meta"]').text()).toBe('Paused')
    expect(button(w, 'Resume: Draft a short apology for the…').exists()).toBe(true)
    expect(button(w, 'Pause: Then open a JF ticket for…').exists()).toBe(true)
  })

  it('lists an included side answer, waiting or answering now, by the line naming its side, as M1 draws it (JF-692)', async () => {
    const side = 'Find which certbot hook reloads nginx'
    const included = `From side conversation “${side}”:\n\nOnly \`reload-nginx.sh\` reloads nginx:\n\n- **deploy** runs it`
    running = { turn: 41, text: included, attachmentNames: [], startedAt: '2026-12-05T07:38:48Z' }
    line = [
      item(45, included, { messageKind: 'side_answer', metadata: { sideId: 9306, title: side, text: 'Only…' } }),
      item(46, 'From side conversation “Hooks”: and the rest on one line'),
      item(47, 'From side conversation “Hooks”:\nno blank line after it'),
    ]
    renumber()
    const w = await mountQueue()

    expect(w.find('[data-testid="queue-running"] [data-testid="queue-item-text"]').text()).toBe(`From side conversation “${side}”`)
    expect(texts(w)).toEqual([
      `From side conversation “${side}”`,
      'From side conversation “Hooks”: and the rest on one line',
      'From side conversation “Hooks”:\nno blank line after it',
    ])
    expect(button(w, 'Cancel: From side conversation ‘Find which certbot…’').exists()).toBe(true)
  })

  // A side's title is its /side prompt, which may run over lines; the server's queue views send a waiting request's kind,
  // null for a plain one, so only the running and Interrupted views are read from the text.
  it('lists an included answer whose title runs over lines by its whole line, and a plain request opening with such a '
    + 'line by its own words (JF-692)', async () => {
    const side = 'Price the Agoda rooms\nfor 12–14 Dec'
    const included = `From side conversation “${side}”:\n\nThe **deluxe** room is cheapest.`
    running = { turn: 41, text: included, attachmentNames: [], startedAt: '2026-12-05T07:38:48Z' }
    line = [
      item(45, included, { messageKind: 'side_answer', metadata: { sideId: 9299, title: side, text: 'The **deluxe**…' } }),
      item(46, 'From side conversation “Hooks”:\n\nmy own words, typed', { messageKind: null, metadata: null }),
    ]
    renumber()
    const w = await mountQueue()

    expect(w.find('[data-testid="queue-running"] [data-testid="queue-item-text"]').text()).toBe(`From side conversation “${side}”`)
    expect(texts(w)).toEqual([
      `From side conversation “${side}”`,
      'From side conversation “Hooks”:\n\nmy own words, typed',
    ])
  })

  it('folds two or more attachments into one chip naming the first, its name listing every file', async () => {
    const w = await mountQueue()

    const chip = w.find('[data-item-id="42"] [data-testid="queue-item-attachments"]')
    expect(chip.text()).toBe('nginx-before.conf+1')
    // A name on a role-less span is prohibited (ARIA 1.2), and screen readers may drop it for the visible text.
    expect(chip.attributes('role')).toBe('img')
    expect(chip.attributes('aria-label')).toBe('2 attachments: nginx-before.conf, nginx-after.conf')
    expect(chip.attributes('tabindex')).toBe('0')
  })

  it('shows the empty state with Pause all and Clear all unavailable, and a press on them sends nothing', async () => {
    running = null
    line = []
    const w = await mountQueue()

    expect(w.find('[data-testid="queue-empty"]').text()).toBe('Nothing waiting. Messages you send while a reply runs wait here, '
      + 'in order, and you can run, pause, reorder or cancel each one.')
    expect(w.find('[data-testid="chat-rail-section-queue-count"]').exists()).toBe(false)
    expect(w.find('[data-testid="queue-limit"]').text()).toBe('0 of 20 waiting')
    for (const name of ['Pause all', 'Clear all']) {
      expect(button(w, name).attributes('aria-disabled')).toBe('true')
      expect(button(w, name).attributes('aria-description')).toBe('Unavailable: nothing is waiting')
      await button(w, name).trigger('click')
    }
    await settle()
    expect(requests).toEqual([])
  })

  it('says the limit in the warning color at 20 waiting, and not at 19', async () => {
    line = Array.from({ length: 19 }, (_, i) => item(100 + i, `Msg ${i + 1}`))
    renumber()
    const under = await mountQueue()
    expect(under.find('[data-testid="queue-limit"]').text()).toBe('19 of 20 waiting')
    expect(under.find('[data-testid="queue-limit"]').classes()).not.toContain('text-warning')
    under.unmount()
    unregister.forEach(off => off())
    unregister = []

    line = Array.from({ length: 20 }, (_, i) => item(100 + i, `Msg ${i + 1}`))
    renumber()
    const at = await mountQueue()
    expect(at.find('[data-testid="queue-limit"]').text())
      .toBe('20 of 20 waiting: the limit. A new message is refused until one runs or is canceled.')
    expect(at.find('[data-testid="queue-limit"]').classes()).toContain('text-warning')
  })

  it('folded, says what runs and what is next, and "All n paused" once every request is', async () => {
    localStorage.setItem('jclaw-chat-rail-sections', JSON.stringify({ queue: 'closed' }))
    const w = await mountQueue()

    expect(w.find('[data-testid="chat-rail-section-queue-summary"]').findAll('span').map(s => s.text())).toEqual([
      'Answering “Add the timeline as a table”',
      'Next: Compare these two nginx configs and tell me which one dropped the webhook location block',
    ])

    await button(w, 'Pause all').trigger('click')
    await until(() => textOf(w, '[data-testid="chat-rail-section-queue-count"]') === '3 paused')
    expect(w.find('[data-testid="chat-rail-section-queue-summary"]').findAll('span').map(s => s.text())).toEqual([
      'Answering “Add the timeline as a table”',
      'All 3 paused',
    ])
    expect(w.find('[data-testid="chat-rail-section-queue-count"]').text()).toBe('3 paused')
  })
})

describe('ChatQueueSection: its writes', () => {
  it('pauses one request, which then reads paused, and resumes it', async () => {
    const w = await mountQueue()

    await button(w, 'Pause: Then open a JF ticket for…').trigger('click')
    await until(() => textOf(w, '[data-item-id="44"] [data-testid="queue-item-meta"]') === 'Paused')

    expect(requests).toEqual([{ method: 'POST', path: `${BASE}/44/pause`, body: undefined }])
    expect(w.find('[data-item-id="44"] [data-testid="queue-item-meta"]').text()).toBe('Paused')
    expect(announced).toEqual(['Paused “Then open a JF ticket for…”'])

    await button(w, 'Resume: Then open a JF ticket for…').trigger('click')
    await until(() => textOf(w, '[data-item-id="44"] [data-testid="queue-item-meta"]') !== 'Paused')
    expect(requests.at(-1)).toEqual({ method: 'POST', path: `${BASE}/44/resume`, body: undefined })
    expect(w.find('[data-item-id="44"] [data-testid="queue-item-meta"]').text()).not.toBe('Paused')
    expect(announced).toEqual(['Paused “Then open a JF ticket for…”', 'Resumed “Then open a JF ticket for…”'])
  })

  it('Pause all becomes Resume all once every request is paused, and each says what it did', async () => {
    const w = await mountQueue()

    await button(w, 'Pause all').trigger('click')
    await until(() => named(w, 'Resume all'))
    expect(requests).toEqual([{ method: 'POST', path: `${BASE}/pause`, body: undefined }])
    expect(live()).toBe('Paused every waiting message.')

    await button(w, 'Resume all').trigger('click')
    await until(() => named(w, 'Pause all'))
    expect(requests.at(-1)).toEqual({ method: 'POST', path: `${BASE}/resume`, body: undefined })
    expect(live()).toBe('Resumed every paused message.')
    expect(button(w, 'Pause all').exists()).toBe(true)
  })

  it('Run now names the turn the page shows running, says "Sending…" until the server answers, then rereads', async () => {
    let answer!: () => void
    override[`POST ${BASE}/44/run`] = () => new Promise((resolve) => {
      answer = () => {
        line = line.filter(q => q.id !== 44)
        resolve({ result: 'stopped' })
      }
    })
    const w = await mountQueue()

    await button(w, 'Run now: Then open a JF ticket for…').trigger('click')
    await vi.waitFor(() => expect(requests).toHaveLength(1))

    expect(requests[0]).toEqual({ method: 'POST', path: `${BASE}/44/run`, body: { turn: 41 } })
    expect(w.find('[data-item-id="44"] [data-testid="queue-item-sending"]').text()).toBe('Sending…')
    const cancel = button(w, 'Cancel: Then open a JF ticket for…')
    expect(cancel.attributes('aria-description')).toBe('Unavailable: it’s being sent now')
    await cancel.trigger('click')
    await button(w, 'Run now: Then open a JF ticket for…').trigger('click')
    expect(requests).toHaveLength(1)

    expect(announced).toEqual([])

    answer()
    await until(() => !w.find('[data-item-id="44"]').exists())
    expect(w.find('[data-item-id="44"]').exists()).toBe(false)
    expect(announced).toEqual(['Running “Then open a JF ticket for…” now'])
  })

  it('Run now with nothing shown running names no turn', async () => {
    running = null
    const w = await mountQueue()

    await button(w, 'Run now: Then open a JF ticket for…').trigger('click')
    await until(() => live() === 'Running “Then open a JF ticket for…” now')

    expect(requests).toEqual([{ method: 'POST', path: `${BASE}/44/run`, body: {} }])
  })

  it('Run now whose named turn had already ended says the request runs next', async () => {
    override[`POST ${BASE}/44/run`] = () => {
      line = line.filter(q => q.id !== 44)
      line.unshift(item(44, 'Then open a JF ticket for the cert-renewal hook so this can\'t recur'))
      renumber()
      return { result: 'promoted' }
    }
    const w = await mountQueue()

    await button(w, 'Run now: Then open a JF ticket for…').trigger('click')
    await until(() => texts(w)[0] === 'Then open a JF ticket for the cert-renewal hook so this can\'t recur')

    expect(texts(w)[0]).toBe('Then open a JF ticket for the cert-renewal hook so this can\'t recur')
    expect(announced).toEqual(['“Then open a JF ticket for…” runs next'])
  })

  it('cancels one request without asking', async () => {
    const w = await mountQueue()

    await button(w, 'Cancel: Draft a short apology for the…').trigger('click')
    await until(() => ids(w).join() === '42,44')

    expect(useConfirm()._state.open).toBe(false)
    expect(requests).toEqual([{ method: 'DELETE', path: `${BASE}/43`, body: undefined }])
    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['42', '44'])
    expect(live()).toBe('Canceled “Draft a short apology for the…”')
  })

  // D8 and M1-09: two waiting is the fewest it asks for; the next test pins one, which it clears unasked.
  it('asks before Clear all when two wait, and canceling the confirmation clears nothing', async () => {
    line = [item(42, 'Compare these two nginx configs'), item(43, 'Draft a short apology', { paused: true })]
    renumber()
    const w = await mountQueue()

    await button(w, 'Clear all').trigger('click')
    await vi.waitFor(() => expect(useConfirm()._state.open).toBe(true))
    expect(useConfirm()._state.message).toBe('Clear 2 waiting messages? They won’t run.')
    useConfirm()._resolve(false)
    await settle()

    expect(requests).toEqual([])
    expect(w.findAll('[data-item-id]')).toHaveLength(2)

    await button(w, 'Clear all').trigger('click')
    await vi.waitFor(() => expect(useConfirm()._state.open).toBe(true))
    useConfirm()._resolve(true)
    await until(() => w.findAll('[data-item-id]').length === 0)

    expect(requests).toEqual([{ method: 'DELETE', path: BASE, body: undefined }])
    expect(w.find('[data-testid="queue-empty"]').exists()).toBe(false)
    expect(w.findAll('[data-item-id]')).toHaveLength(0)
    expect(live()).toBe('Cleared 2 waiting messages.')
  })

  it('asks before Clear all when three wait, naming all three', async () => {
    const w = await mountQueue()

    await button(w, 'Clear all').trigger('click')
    await vi.waitFor(() => expect(useConfirm()._state.open).toBe(true))
    expect(useConfirm()._state.message).toBe('Clear 3 waiting messages? They won’t run.')
    useConfirm()._resolve(true)
    await until(() => live() === 'Cleared 3 waiting messages.')

    expect(requests).toEqual([{ method: 'DELETE', path: BASE, body: undefined }])
    expect(live()).toBe('Cleared 3 waiting messages.')
  })

  it('clears a single waiting request without asking', async () => {
    line = [item(44, 'Then open a JF ticket')]
    renumber()
    const w = await mountQueue()

    await button(w, 'Clear all').trigger('click')
    await until(() => live() === 'Cleared 1 waiting message.')

    expect(useConfirm()._state.open).toBe(false)
    expect(requests).toEqual([{ method: 'DELETE', path: BASE, body: undefined }])
    expect(live()).toBe('Cleared 1 waiting message.')
  })
})

const menuLabel = (menu: HTMLElement) =>
  [...menu.querySelectorAll<HTMLElement>('*')].find(e => !e.children.length && e.textContent?.trim().startsWith('Move, now'))
    ?.textContent?.trim()

describe('ChatQueueSection: moving', () => {
  it('Alt+↓ on any control in an item moves it down one place, sending the line it saw, and announces it', async () => {
    const w = await mountQueue()

    await button(w, 'Pause: Compare these two nginx configs and…').trigger('keydown', { key: 'ArrowDown', altKey: true })
    await until(() => live() === 'Moved to position 2 of 3.')

    expect(requests).toEqual([{ method: 'POST', path: `${BASE}/42/move`, body: { to: 1, order: [42, 43, 44] } }])
    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['43', '42', '44'])
    // M1-14: the row it lands on, the paused request it moved behind counted, though it still runs next.
    expect(live()).toBe('Moved to position 2 of 3.')
  })

  it('Alt+↑ on the first request moves nothing', async () => {
    const w = await mountQueue()

    await button(w, 'Pause: Compare these two nginx configs and…').trigger('keydown', { key: 'ArrowUp', altKey: true })
    await settle()

    expect(requests).toEqual([])
  })

  it('runs two quick moves one after the other, the second against the line the first left', async () => {
    const w = await mountQueue()
    const pause = button(w, 'Pause: Then open a JF ticket for…')

    await pause.trigger('keydown', { key: 'ArrowUp', altKey: true })
    await button(w, 'Pause: Then open a JF ticket for…').trigger('keydown', { key: 'ArrowUp', altKey: true })
    await until(() => live() === 'Moved to position 1 of 3.')

    expect(requests.map(r => r.body)).toEqual([
      { to: 1, order: [42, 43, 44] },
      { to: 0, order: [42, 44, 43] },
    ])
    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['44', '42', '43'])
    expect(live()).toBe('Moved to position 1 of 3.')
  })

  it('a paused request moved says the row it lands on, as any other does', async () => {
    const w = await mountQueue()

    await button(w, 'Resume: Draft a short apology for the…').trigger('keydown', { key: 'ArrowUp', altKey: true })
    await until(() => live() === 'Moved to position 1 of 3.')

    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['43', '42', '44'])
    expect(live()).toBe('Moved to position 1 of 3.')
  })

  it('a move the drain overtook is sent once more against the line read back, ahead of the request it was put ahead of', async () => {
    const w = await mountQueue()
    drainFirst()

    await button(w, 'Pause: Then open a JF ticket for…').trigger('keydown', { key: 'ArrowUp', altKey: true })
    await until(() => live() === 'Moved to position 1 of 2.')

    expect(requests).toEqual([
      { method: 'POST', path: `${BASE}/44/move`, body: { to: 1, order: [42, 43, 44] } },
      { method: 'POST', path: `${BASE}/44/move`, body: { to: 0, order: [43, 44] } },
    ])
    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['44', '43'])
    expect(w.find('[data-testid="queue-item-note"]').exists()).toBe(false)
    expect(announced).toEqual(['Moved to position 1 of 2.'])
  })

  it('a move to the top the drain overtook goes to the top of the line read back', async () => {
    const w = await mountQueue()
    drainFirst()

    await w.find('[data-item-id="44"] [data-testid="queue-item-handle"]').trigger('click')
    await until(() => moveMenuItems() === 4)
    document.querySelector<HTMLElement>('[data-testid="queue-move-menu"] [role="menuitem"]')!.click()
    await until(() => live() === 'Moved to position 1 of 2.')

    expect(requests.map(r => r.body)).toEqual([{ to: 0, order: [42, 43, 44] }, { to: 0, order: [43, 44] }])
    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['44', '43'])
    expect(announced).toEqual(['Moved to position 1 of 2.'])
  })

  it('a move the line read back already holds where it was asked sends nothing more and says where it is', async () => {
    const w = await mountQueue()
    drainFirst()

    await button(w, 'Resume: Draft a short apology for the…').trigger('keydown', { key: 'ArrowUp', altKey: true })
    await until(() => live() === 'Moved to position 1 of 2.')

    expect(requests.map(r => r.body)).toEqual([{ to: 0, order: [42, 43, 44] }])
    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['43', '44'])
    expect(w.find('[data-testid="queue-item-note"]').exists()).toBe(false)
    expect(announced).toEqual(['Moved to position 1 of 2.'])
  })

  it('a move whose request left the line before the read back is not sent again, and says so under the header', async () => {
    override[`POST ${BASE}/44/move`] = (event) => {
      line = line.filter(q => q.id !== 42 && q.id !== 44)
      renumber()
      return refuse(event, 'queue_line_changed')
    }
    const w = await mountQueue()

    await button(w, 'Pause: Then open a JF ticket for…').trigger('keydown', { key: 'ArrowUp', altKey: true })
    await until(() => live() === 'Couldn’t move “Then open a JF ticket for…”: it’s no longer waiting: it already ran or was canceled')

    expect(requests).toEqual([{ method: 'POST', path: `${BASE}/44/move`, body: { to: 1, order: [42, 43, 44] } }])
    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['43'])
    const note = w.find('[data-testid="queue-bulk-note"]')
    expect(note.find('p').text())
      .toBe('Couldn’t move “Then open a JF ticket for…”: it’s no longer waiting: it already ran or was canceled. Nothing changed.')
    expect(note.find('button').exists()).toBe(false)
    expect(announced)
      .toEqual(['Couldn’t move “Then open a JF ticket for…”: it’s no longer waiting: it already ran or was canceled'])
  })

  it('a resend the line overtook again says the line kept changing, with no Retry, and claims no other tab', async () => {
    override[`POST ${BASE}/44/move`] = (event) => {
      drainFirst()
      return refuse(event, 'queue_line_changed')
    }
    const w = await mountQueue()

    await button(w, 'Pause: Then open a JF ticket for…').trigger('keydown', { key: 'ArrowUp', altKey: true })
    await until(() => ids(w).join() === '44')

    expect(requests.map(r => r.body)).toEqual([{ to: 1, order: [42, 43, 44] }, { to: 0, order: [43, 44] }])
    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['44'])
    expect(w.find('[data-item-id="44"] [data-testid="queue-item-note"]').text())
      .toBe('Couldn’t move it: the line kept changing. Nothing changed.')
    expect(w.find('[data-item-id="44"] [data-testid="queue-item-retry"]').exists()).toBe(false)
    // The move it shows at once is never said: the live region holds only the refusal.
    expect(announced).toEqual(['Couldn’t move “Then open a JF ticket for…”: the line kept changing'])
  })

  it('resends a refused move once, never again, however often the server refuses it', async () => {
    override[`POST ${BASE}/44/move`] = event => refuse(event, 'queue_line_changed')
    const w = await mountQueue()

    await button(w, 'Pause: Then open a JF ticket for…').trigger('keydown', { key: 'ArrowUp', altKey: true })
    await until(() => textOf(w, '[data-item-id="44"] [data-testid="queue-item-note"]') === 'Couldn’t move it: the line kept changing. Nothing changed.')
    await settle()

    expect(requests.map(r => r.body)).toEqual([{ to: 1, order: [42, 43, 44] }, { to: 1, order: [42, 43, 44] }])
    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['42', '43', '44'])
    expect(w.find('[data-item-id="44"] [data-testid="queue-item-note"]').text())
      .toBe('Couldn’t move it: the line kept changing. Nothing changed.')
  })

  it('a refused move whose line cannot be read back says JClaw didn\'t answer, offers Retry, and sends nothing more', async () => {
    override[`POST ${BASE}/44/move`] = (event) => {
      override[`GET ${BASE}`] = (read) => {
        setResponseStatus(read, 503)
        return { type: 'error', code: 'internal_error', message: 'Unavailable.' }
      }
      return refuse(event, 'queue_line_changed')
    }
    const w = await mountQueue()

    await button(w, 'Pause: Then open a JF ticket for…').trigger('keydown', { key: 'ArrowUp', altKey: true })
    await until(() => live() === 'Couldn’t move “Then open a JF ticket for…”: JClaw didn’t answer')

    expect(requests.map(r => r.body)).toEqual([{ to: 1, order: [42, 43, 44] }])
    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['42', '43', '44'])
    expect(w.find('[data-item-id="44"] [data-testid="queue-item-note"] p').text())
      .toBe('Couldn’t move it: JClaw didn’t answer. Nothing changed.')
    expect(w.find('[data-item-id="44"] [data-testid="queue-item-retry"]').exists()).toBe(true)
    expect(announced).toEqual(['Couldn’t move “Then open a JF ticket for…”: JClaw didn’t answer'])
  })

  it('a Retry after a failed drag moves it ahead of the request it was dropped ahead of, in the line as it stands then', async () => {
    override[`POST ${BASE}/44/move`] = (event) => {
      override = {}
      setResponseStatus(event, 503)
      return { type: 'error', code: 'internal_error', message: 'Unavailable.' }
    }
    const w = await mountQueue()
    w.findAll('[data-item-id]').forEach((row, i) => {
      vi.spyOn(row.element, 'getBoundingClientRect').mockReturnValue({ top: 100 + i * 70, height: 68, bottom: 168 + i * 70,
        left: 0, right: 280, width: 280, x: 0, y: 100 + i * 70, toJSON: () => ({}) } as DOMRect)
    })
    await w.find('[data-item-id="44"] [data-testid="queue-item-handle"]').trigger('pointerdown', { button: 0, clientY: 270 })
    window.dispatchEvent(new PointerEvent('pointermove', { clientY: 200 }))
    await until(() => w.find('[data-testid="queue-drop-line"]').exists())
    window.dispatchEvent(new PointerEvent('pointerup', { clientY: 200 }))
    await until(() => w.find('[data-item-id="44"] [data-testid="queue-item-retry"]').exists())
    expect(requests.map(r => r.body)).toEqual([{ to: 1, order: [42, 43, 44] }])
    drainFirst()
    await rereadNow()
    await until(() => ids(w).join() === '43,44')

    await w.find('[data-item-id="44"] [data-testid="queue-item-retry"]').trigger('click')
    await until(() => live() === 'Moved to position 1 of 2.')

    expect(requests.map(r => r.body)).toEqual([{ to: 1, order: [42, 43, 44] }, { to: 0, order: [43, 44] }])
    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['44', '43'])
    expect(w.find('[data-testid="queue-item-note"]').exists()).toBe(false)
    expect(live()).toBe('Moved to position 1 of 2.')
  })

  it('a Retry that finds it already where it was dropped sends nothing, clears the note and says where it is', async () => {
    override[`POST ${BASE}/44/move`] = (event) => {
      setResponseStatus(event, 503)
      return { type: 'error', code: 'internal_error', message: 'Unavailable.' }
    }
    const w = await mountQueue()
    w.findAll('[data-item-id]').forEach((row, i) => {
      vi.spyOn(row.element, 'getBoundingClientRect').mockReturnValue({ top: 100 + i * 70, height: 68, bottom: 168 + i * 70,
        left: 0, right: 280, width: 280, x: 0, y: 100 + i * 70, toJSON: () => ({}) } as DOMRect)
    })
    await w.find('[data-item-id="44"] [data-testid="queue-item-handle"]').trigger('pointerdown', { button: 0, clientY: 270 })
    window.dispatchEvent(new PointerEvent('pointermove', { clientY: 200 }))
    await until(() => w.find('[data-testid="queue-drop-line"]').exists())
    window.dispatchEvent(new PointerEvent('pointerup', { clientY: 200 }))
    await until(() => w.find('[data-item-id="44"] [data-testid="queue-item-retry"]').exists())
    line = line.filter(q => q.id !== 43)
    renumber()
    await rereadNow()
    await until(() => ids(w).join() === '42,44')

    await w.find('[data-item-id="44"] [data-testid="queue-item-retry"]').trigger('click')
    await until(() => live() === 'Moved to position 2 of 2.')

    expect(requests.map(r => r.body)).toEqual([{ to: 1, order: [42, 43, 44] }])
    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['42', '44'])
    expect(w.find('[data-testid="queue-item-note"]').exists()).toBe(false)
    expect(live()).toBe('Moved to position 2 of 2.')
  })

  it('says a move only once the server took it', async () => {
    let answer!: () => void
    override[`POST ${BASE}/44/move`] = () => new Promise((resolve) => {
      answer = () => resolve({ result: 'done' })
    })
    const w = await mountQueue()

    await button(w, 'Pause: Then open a JF ticket for…').trigger('keydown', { key: 'ArrowUp', altKey: true })
    await until(() => requests.length === 1)

    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['42', '44', '43'])
    expect(announced).toEqual([])

    answer()
    await until(() => announced.length === 1)

    expect(announced).toEqual(['Moved to position 2 of 3.'])
  })

  it('a move the server failed to save says only that, and offers Retry', async () => {
    override[`POST ${BASE}/44/move`] = (event) => {
      setResponseStatus(event, 503)
      return { type: 'error', code: 'internal_error', message: 'Unavailable.' }
    }
    const w = await mountQueue()

    await button(w, 'Pause: Then open a JF ticket for…').trigger('keydown', { key: 'ArrowUp', altKey: true })
    await until(() => live() === 'Couldn’t move “Then open a JF ticket for…”: JClaw couldn’t save it')

    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['42', '43', '44'])
    expect(announced).toEqual(['Couldn’t move “Then open a JF ticket for…”: JClaw couldn’t save it'])
    expect(w.find('[data-item-id="44"] [data-testid="queue-item-retry"]').exists()).toBe(true)
  })

  it('the Move menu says the row, offers only the moves that apply, and a choice moves it there', async () => {
    const w = await mountQueue()

    await w.find('[data-item-id="44"] [data-testid="queue-item-handle"]').trigger('click')
    await until(() => moveMenuItems() === 4)
    const menu = document.querySelector<HTMLElement>('[data-testid="queue-move-menu"]')!
    const entries = [...menu.querySelectorAll<HTMLElement>('[role="menuitem"]')]

    // M1-25: its row among every waiting request, the paused one ahead of it counted, as the moves count them.
    expect(menuLabel(menu))
      .toBe('Move, now 3 of 3')
    // M1-14: the menu covers part of its item, so the item it moves is ringed while it is open.
    const ringed = () => w.findAll('[data-item-id]').filter(li => li.classes('ring-1')).map(li => li.attributes('data-item-id'))
    expect(ringed()).toEqual(['44'])
    expect(entries.map(e => [e.textContent?.replace(/\s+/g, ' ').trim(), e.hasAttribute('data-disabled')])).toEqual([
      ['Move to top', false], ['Move up Alt+↑', false], ['Move down Alt+↓', true], ['Move to bottom', true],
    ])
    // jsdom matches no :focus-visible, so the ring itself is the review driver's to see; here, that each item has it.
    const ring = ['focus-visible:outline-solid', 'focus-visible:outline-2', 'focus-visible:outline-fg-strong']
    expect(entries.map(e => ring.every(c => e.classList.contains(c)))).toEqual([true, true, true, true])

    entries[0]!.click()
    await until(() => live() === 'Moved to position 1 of 3.' && ringed().length === 0)

    expect(requests).toEqual([{ method: 'POST', path: `${BASE}/44/move`, body: { to: 0, order: [42, 43, 44] } }])
    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['44', '42', '43'])
    expect(live()).toBe('Moved to position 1 of 3.')
    expect(ringed()).toEqual([])
  })

  it('the Move menu of a paused request says its row, as any other\'s does', async () => {
    const w = await mountQueue()

    await w.find('[data-item-id="43"] [data-testid="queue-item-handle"]').trigger('click')
    await until(() => moveMenuItems() === 4)
    const menu = document.querySelector<HTMLElement>('[data-testid="queue-move-menu"]')!

    expect(menuLabel(menu))
      .toBe('Move, now 2 of 3')
  })

  it('dragging the handle shows the drop line with the rank it would run at, and the drop moves it there', async () => {
    const w = await mountQueue()
    const rows = w.findAll('[data-item-id]')
    rows.forEach((row, i) => {
      vi.spyOn(row.element, 'getBoundingClientRect').mockReturnValue({ top: 100 + i * 70, height: 68, bottom: 168 + i * 70,
        left: 0, right: 280, width: 280, x: 0, y: 100 + i * 70, toJSON: () => ({}) } as DOMRect)
    })
    const handle = w.find('[data-item-id="44"] [data-testid="queue-item-handle"]')

    await handle.trigger('pointerdown', { button: 0, clientY: 270 })
    window.dispatchEvent(new PointerEvent('pointermove', { clientY: 272 }))
    await settle()
    expect(w.find('[data-testid="queue-drop-line"]').exists()).toBe(false)

    window.dispatchEvent(new PointerEvent('pointermove', { clientY: 120 }))
    await until(() => w.find('[data-testid="queue-drop-line"]').exists())
    const lineBefore = w.find('[data-testid="queue-drop-line"]')
    expect(lineBefore.exists()).toBe(true)
    expect(lineBefore.text()).toBe('1Then open a JF ticket for the cert-renewal hook so this can\'t recur')
    expect(w.findAll('li').map(li => li.attributes('data-testid')).filter(Boolean).slice(1, 3))
      .toEqual(['queue-drop-line', 'queue-item-42'])

    window.dispatchEvent(new PointerEvent('pointerup', { clientY: 120 }))
    // The item's handle is mounted again once the drag ends, and the click lands on that one before any timer runs, as
    // a browser's click follows its pointerup.
    await nextTick()
    await w.find('[data-item-id="44"] [data-testid="queue-item-handle"]').trigger('click')
    await until(() => live() === 'Moved to position 1 of 3.')

    expect(requests).toEqual([{ method: 'POST', path: `${BASE}/44/move`, body: { to: 0, order: [42, 43, 44] } }])
    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['44', '42', '43'])
    expect(document.querySelector('[data-testid="queue-move-menu"]')).toBeNull()
  })

  it('dragging past the last request shows the drop line at the end with the rank it would run at, and the drop moves it there', async () => {
    const w = await mountQueue()
    const rows = w.findAll('[data-item-id]')
    rows.forEach((row, i) => {
      vi.spyOn(row.element, 'getBoundingClientRect').mockReturnValue({ top: 100 + i * 70, height: 68, bottom: 168 + i * 70,
        left: 0, right: 280, width: 280, x: 0, y: 100 + i * 70, toJSON: () => ({}) } as DOMRect)
    })

    await w.find('[data-item-id="42"] [data-testid="queue-item-handle"]').trigger('pointerdown', { button: 0, clientY: 130 })
    window.dispatchEvent(new PointerEvent('pointermove', { clientY: 300 }))
    await until(() => w.find('[data-testid="queue-drop-line"]').exists())

    const drop = w.find('[data-testid="queue-drop-line"]')
    // Behind the paused 43 and 44, which runs next, it would run second.
    expect(drop.text()).toBe('2Compare these two nginx configs and tell me which one dropped the webhook location block')
    expect(w.findAll('li').map(li => li.attributes('data-testid')).filter(Boolean).at(-1)).toBe('queue-drop-line')

    window.dispatchEvent(new PointerEvent('pointerup', { clientY: 300 }))
    await until(() => live() === 'Moved to position 3 of 3.')

    expect(requests).toEqual([{ method: 'POST', path: `${BASE}/42/move`, body: { to: 2, order: [42, 43, 44] } }])
    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['43', '44', '42'])
  })

  it('Escape mid-drag puts the request back, and the release that follows moves nothing and opens no menu', async () => {
    const w = await mountQueue()
    const rows = w.findAll('[data-item-id]')
    rows.forEach((row, i) => {
      vi.spyOn(row.element, 'getBoundingClientRect').mockReturnValue({ top: 100 + i * 70, height: 68, bottom: 168 + i * 70,
        left: 0, right: 280, width: 280, x: 0, y: 100 + i * 70, toJSON: () => ({}) } as DOMRect)
    })
    const handle = w.find('[data-item-id="44"] [data-testid="queue-item-handle"]')
    const beyond = vi.fn()
    window.addEventListener('keydown', beyond)
    onTestFinished(() => window.removeEventListener('keydown', beyond))
    await handle.trigger('pointerdown', { button: 0, clientY: 270 })
    window.dispatchEvent(new PointerEvent('pointermove', { clientY: 120 }))
    await until(() => w.find('[data-testid="queue-drop-line"]').exists())
    expect(w.find('[data-testid="queue-drop-line"]').exists()).toBe(true)

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', cancelable: true }))
    await until(() => !w.find('[data-testid="queue-drop-line"]').exists())
    expect(w.find('[data-testid="queue-drop-line"]').exists()).toBe(false)
    expect(beyond).not.toHaveBeenCalled()

    window.dispatchEvent(new PointerEvent('pointerup', { clientY: 120 }))
    await w.find('[data-item-id="44"] [data-testid="queue-item-handle"]').trigger('click')
    await settle()
    expect(requests).toEqual([])
    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['42', '43', '44'])
    expect(document.querySelector('[data-testid="queue-move-menu"]')).toBeNull()
  })

  it('a drag Escape put back and the system then canceled leaves the next click on the handle opening its Move menu', async () => {
    const w = await mountQueue()
    const handle = w.find('[data-item-id="44"] [data-testid="queue-item-handle"]')
    await handle.trigger('pointerdown', { button: 0, clientY: 270 })
    window.dispatchEvent(new PointerEvent('pointermove', { clientY: 120 }))
    await until(() => w.find('[data-testid="queue-drop-line"]').exists())
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', cancelable: true }))
    window.dispatchEvent(new PointerEvent('pointercancel'))
    await until(() => !w.find('[data-testid="queue-drop-line"]').exists())

    window.dispatchEvent(new PointerEvent('pointerup', { clientY: 270 }))
    // The item's handle is mounted again once the drag ends.
    await w.find('[data-item-id="44"] [data-testid="queue-item-handle"]').trigger('click')
    await until(() => moveMenuItems() === 4)

    expect(menuLabel(document.querySelector<HTMLElement>('[data-testid="queue-move-menu"]')!)).toBe('Move, now 3 of 3')
    expect(requests).toEqual([])
  })

  it('Escape with no drag on is left to whatever else listens for it', async () => {
    await mountQueue()
    const beyond = vi.fn()
    window.addEventListener('keydown', beyond)
    onTestFinished(() => window.removeEventListener('keydown', beyond))

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', cancelable: true }))

    expect(beyond).toHaveBeenCalledTimes(1)
  })
})

describe('ChatQueueSection: tooltips during a drag', () => {
  const hover = async (el: Element, landed?: () => boolean) => {
    el.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerType: 'mouse' }))
    await new Promise(resolve => setTimeout(resolve, 150))
    if (landed) await until(landed)
    else await settle()
  }
  const tooltips = () => [...document.querySelectorAll('[role="tooltip"]')].map(t => t.textContent?.trim())

  it('a hover on a handle with no drag opens its tooltip', async () => {
    const w = await mountQueue()

    await hover(w.find('[data-item-id="43"] [data-testid="queue-item-handle"]').element,
      () => tooltips().join() === 'Drag to reorder, or click for Move')

    expect(tooltips()).toEqual(['Drag to reorder, or click for Move'])
  })

  it('a handle the drag passes over keeps its tooltip shut, so nothing covers the drop line', async () => {
    const w = await mountQueue()
    await w.find('[data-item-id="44"] [data-testid="queue-item-handle"]').trigger('pointerdown', { button: 0, clientY: 270 })
    window.dispatchEvent(new PointerEvent('pointermove', { clientY: 120 }))
    await until(() => w.find('[data-testid="queue-drop-line"]').exists())
    expect(w.find('[data-testid="queue-drop-line"]').exists()).toBe(true)

    await hover(w.find('[data-item-id="43"] [data-testid="queue-item-handle"]').element)

    expect(tooltips()).toEqual([])
    window.dispatchEvent(new PointerEvent('pointerup', { clientY: 120 }))
    await settle()
  })

  it('follows the pointer across a header tooltip open under it, whose box keeps its moves from reka', async () => {
    const w = await mountQueue()
    w.findAll('[data-item-id]').forEach((row, i) => {
      vi.spyOn(row.element, 'getBoundingClientRect').mockReturnValue({ top: 100 + i * 70, height: 68, bottom: 168 + i * 70,
        left: 0, right: 280, width: 280, x: 0, y: 100 + i * 70, toJSON: () => ({}) } as DOMRect)
    })
    await w.find('[data-item-id="44"] [data-testid="queue-item-handle"]').trigger('pointerdown', { button: 0, clientY: 270 })
    window.dispatchEvent(new PointerEvent('pointermove', { clientY: 120 }))
    await until(() => w.find('[data-testid="queue-drop-line"]').exists())
    await hover(w.find('[data-testid="queue-clear-all"]').element,
      () => tooltips().join() === 'Clear all waiting (asks first when two or more wait)')
    expect(tooltips()).toEqual(['Clear all waiting (asks first when two or more wait)'])
    const tipBox = document.querySelector('[role="tooltip"]')!.closest('[data-side]')!.firstElementChild!

    tipBox.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, clientY: 200, pointerType: 'mouse' }))
    await until(() => w.find('[data-testid="queue-drop-line"] + [data-testid="queue-item-43"]').exists())
    window.dispatchEvent(new PointerEvent('pointerup', { clientY: 200 }))
    await until(() => live() === 'Moved to position 2 of 3.')

    expect(requests).toEqual([{ method: 'POST', path: `${BASE}/44/move`, body: { to: 1, order: [42, 43, 44] } }])
  })
})

describe('ChatQueueSection: a write that fails', () => {
  it('a request that ran meanwhile says so under it, with no Retry, and is announced with the reason', async () => {
    override[`POST ${BASE}/43/resume`] = (event) => {
      setResponseStatus(event, 409)
      return { type: 'error', code: 'queue_item_gone', message: 'It\'s no longer waiting: it already ran or was canceled.' }
    }
    const w = await mountQueue()

    await button(w, 'Resume: Draft a short apology for the…').trigger('click')
    await until(() => live() === 'Couldn’t resume “Draft a short apology for the…”: it’s no longer waiting: it already ran or was canceled')

    expect(w.find('[data-item-id="43"] [data-testid="queue-item-note"]').text())
      .toBe('Couldn’t resume it: it’s no longer waiting: it already ran or was canceled. Nothing changed.')
    expect(w.find('[data-item-id="43"] [data-testid="queue-item-retry"]').exists()).toBe(false)
    expect(w.find('[data-testid="queue-bulk-note"]').exists()).toBe(false)
    expect(live()).toBe('Couldn’t resume “Draft a short apology for the…”: it’s no longer waiting: it already ran or was canceled')
  })

  it('once the request it concerns leaves the line, its note stays in view under the header until the next write', async () => {
    override[`POST ${BASE}/43/resume`] = (event) => {
      line = line.filter(q => q.id !== 43)
      renumber()
      setResponseStatus(event, 409)
      return { type: 'error', code: 'queue_item_gone', message: 'It\'s no longer waiting: it already ran or was canceled.' }
    }
    const w = await mountQueue()

    await button(w, 'Resume: Draft a short apology for the…').trigger('click')
    await until(() => !w.find('[data-item-id="43"]').exists() && w.find('[data-testid="queue-bulk-note"]').exists())

    expect(w.find('[data-item-id="43"]').exists()).toBe(false)
    const note = w.find('[data-testid="queue-bulk-note"]')
    expect(note.find('p').text())
      .toBe('Couldn’t resume “Draft a short apology for the…”: it’s no longer waiting: it already ran or was canceled. Nothing changed.')
    expect(note.find('button').exists()).toBe(false)

    await button(w, 'Pause: Then open a JF ticket for…').trigger('click')
    await until(() => live() === 'Paused “Then open a JF ticket for…”')
    expect(w.find('[data-testid="queue-bulk-note"]').exists()).toBe(false)
  })

  it('a request that left the line after a write failed for another reason takes that note with it', async () => {
    override[`POST ${BASE}/44/pause`] = (event) => {
      setResponseStatus(event, 500)
      return { type: 'error', code: 'internal_error', message: 'boom' }
    }
    const w = await mountQueue()
    await button(w, 'Pause: Then open a JF ticket for…').trigger('click')
    await until(() => w.find('[data-item-id="44"] [data-testid="queue-item-note"]').exists())
    expect(w.find('[data-item-id="44"] [data-testid="queue-item-note"]').exists()).toBe(true)

    line = line.filter(q => q.id !== 44)
    await rereadNow()
    await until(() => !w.find('[data-testid="queue-item-note"]').exists())

    expect(w.find('[data-testid="queue-item-note"]').exists()).toBe(false)
    expect(w.find('[data-testid="queue-bulk-note"]').exists()).toBe(false)
  })

  it('a write the server failed to save offers Retry, which sends it again and clears the note', async () => {
    let failures = 1
    override[`POST ${BASE}/44/pause`] = (event) => {
      if (failures-- > 0) {
        setResponseStatus(event, 500)
        return { type: 'error', code: 'internal_error', message: 'boom' }
      }
      find(44)!.paused = true
      return { result: 'done' }
    }
    const w = await mountQueue()

    await button(w, 'Pause: Then open a JF ticket for…').trigger('click')
    await until(() => live() === 'Couldn’t pause “Then open a JF ticket for…”: JClaw couldn’t save it')
    expect(w.find('[data-item-id="44"] [data-testid="queue-item-note"] p').text())
      .toBe('Couldn’t pause it: JClaw couldn’t save it. Nothing changed.')
    expect(w.find('[data-item-id="44"] [data-testid="queue-item-retry"]').attributes('aria-label'))
      .toBe('Retry: Then open a JF ticket for…')
    expect(live()).toBe('Couldn’t pause “Then open a JF ticket for…”: JClaw couldn’t save it')

    await w.find('[data-item-id="44"] [data-testid="queue-item-retry"]').trigger('click')
    await until(() => textOf(w, '[data-item-id="44"] [data-testid="queue-item-meta"]') === 'Paused')

    expect(requests.map(r => r.path)).toEqual([`${BASE}/44/pause`, `${BASE}/44/pause`])
    expect(w.find('[data-item-id="44"] [data-testid="queue-item-note"]').exists()).toBe(false)
    expect(w.find('[data-item-id="44"] [data-testid="queue-item-meta"]').text()).toBe('Paused')
  })

  it('a failed Run now ends "Sending…" and says why under the request', async () => {
    override[`POST ${BASE}/42/run`] = (event) => {
      setResponseStatus(event, 503)
      return { type: 'error', code: 'unavailable', message: 'down' }
    }
    const w = await mountQueue()

    await button(w, 'Run now: Compare these two nginx configs and…').trigger('click')
    await until(() => textOf(w, '[data-item-id="42"] [data-testid="queue-item-note"] p') === 'Couldn’t run it: JClaw couldn’t save it. Nothing changed.')

    expect(w.find('[data-item-id="42"] [data-testid="queue-item-sending"]').exists()).toBe(false)
    expect(w.find('[data-item-id="42"] [data-testid="queue-item-note"] p').text())
      .toBe('Couldn’t run it: JClaw couldn’t save it. Nothing changed.')
    expect(w.find('[data-item-id="42"] [data-testid="queue-item-retry"]').exists()).toBe(true)
  })
})

describe('ChatQueueSection: where focus goes after a write (WCAG 2.4.3)', () => {
  const handle = (w: Wrapper, id: number) => w.find(`[data-item-id="${id}"] [data-testid="queue-item-handle"]`).element
  async function pressFocused(w: Wrapper, name: string, landed: (pressed: Element) => boolean) {
    const el = button(w, name)
    ;(el.element as HTMLElement).focus()
    await el.trigger('click')
    await until(() => landed(el.element))
    return el.element
  }

  it('Pause turns into Resume on the button pressed, which keeps focus, and back', async () => {
    const w = await mountQueue({ attach: true })

    const pressed = await pressFocused(w, 'Pause: Then open a JF ticket for…',
      el => el.getAttribute('aria-label') === 'Resume: Then open a JF ticket for…')
    expect(document.activeElement).toBe(pressed)
    expect(pressed.getAttribute('aria-label')).toBe('Resume: Then open a JF ticket for…')

    await pressFocused(w, 'Resume: Then open a JF ticket for…', el => el.getAttribute('aria-label') === 'Pause: Then open a JF ticket for…')
    expect(document.activeElement).toBe(pressed)
    expect(pressed.getAttribute('aria-label')).toBe('Pause: Then open a JF ticket for…')
  })

  it.each(['include', 'handle'])('the last side deleted with focus on its %s hands focus to the Queued toggle', async (action) => {
    const w = await mountQueue({ attach: true, sides: [
      { id: 9306, title: 'Find which certbot hook reloads nginx on this host', state: 'answered', at: '2026-12-05T07:34:12Z', reason: null },
    ] })
    ;(w.find(`[data-side-id="9306"] [data-action="${action}"]`).element as HTMLElement).focus()

    await w.setProps({ sides: [] })
    await settle()

    expect(document.activeElement).toBe(w.find('[data-testid="queue-queued-toggle"]').element)
  })

  it('a side dragged from its focused handle leaves focus off the Queued handles while the line is read, and gets it back on Escape', async () => {
    const sides: SideConversation[] = [
      { id: 9306, title: 'Find which certbot hook reloads nginx on this host', state: 'answered', at: '2026-12-05T07:34:12Z', reason: null },
      { id: 9299, title: 'Price the Agoda rooms for 12–14 Dec', state: 'failed', at: '2026-12-05T07:26:40Z', reason: 'It stopped.' },
    ]
    const w = await mountQueue({ attach: true, sides })
    const sideHandle = () => w.find('[data-side-id="9306"] [data-testid="queue-item-handle"]')
    ;(sideHandle().element as HTMLElement).focus()

    await sideHandle().trigger('pointerdown', { button: 0, clientY: 100 })
    window.dispatchEvent(new PointerEvent('pointermove', { clientY: 200 }))
    await flushPromises()
    await rereadNow()
    await settle()
    expect(document.activeElement).toBe(document.body)

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await until(() => focusedOn('[data-side-id="9306"] [data-testid="queue-item-handle"]'))
    expect(document.activeElement).toBe(sideHandle().element)
    window.dispatchEvent(new PointerEvent('pointerup', { clientY: 200 }))
    await settle()
    expect(document.activeElement).toBe(sideHandle().element)
  })

  it('Pause all turns into Resume all on the button pressed, which keeps focus', async () => {
    const w = await mountQueue({ attach: true })

    const pressed = await pressFocused(w, 'Pause all', el => el.getAttribute('aria-label') === 'Resume all')

    expect(document.activeElement).toBe(pressed)
    expect(pressed.getAttribute('aria-label')).toBe('Resume all')
    expect(pressed.getAttribute('data-testid')).toBe('queue-resume-all')
  })

  it('a canceled request hands focus to the next one\'s handle', async () => {
    const w = await mountQueue({ attach: true })

    await pressFocused(w, 'Cancel: Draft a short apology for the…', () => focusedOn('[data-item-id="44"] [data-testid="queue-item-handle"]'))

    expect(document.activeElement).toBe(handle(w, 44))
  })

  it('a request that leaves together with the next one hands focus to the nearest still in the line', async () => {
    const w = await mountQueue({ attach: true })
    ;(handle(w, 42) as HTMLElement).focus()

    line = line.filter(q => q.id === 44)
    renumber()
    await rereadNow()
    await settle()

    expect(document.activeElement).toBe(handle(w, 44))
  })

  it('a request another tab moves keeps focus on its Retry', async () => {
    override[`POST ${BASE}/44/pause`] = (event) => {
      setResponseStatus(event, 500)
      return { type: 'error', code: 'internal_error', message: 'boom' }
    }
    const w = await mountQueue({ attach: true })
    await button(w, 'Pause: Then open a JF ticket for…').trigger('click')
    await until(() => named(w, 'Retry: Then open a JF ticket for…'))
    const retry = button(w, 'Retry: Then open a JF ticket for…').element as HTMLElement
    retry.focus()

    line = [find(44)!, find(42)!, find(43)!]
    renumber()
    await rereadNow()
    await until(() => ids(w).join() === '44,42,43')
    await settle()

    expect(document.activeElement).toBe(retry)
  })

  it('the last request canceled hands focus to the one before it', async () => {
    const w = await mountQueue({ attach: true })

    await pressFocused(w, 'Cancel: Then open a JF ticket for…', () => focusedOn('[data-item-id="43"] [data-testid="queue-item-handle"]'))

    expect(document.activeElement).toBe(handle(w, 43))
  })

  it('the only request canceled hands focus to the Queued toggle', async () => {
    line = [item(44, 'Then open a JF ticket')]
    renumber()
    const w = await mountQueue({ attach: true })

    await pressFocused(w, 'Cancel: Then open a JF ticket', () => w.findAll('[data-item-id]').length === 0
      && focusedOn('[data-testid="queue-queued-toggle"]'))

    expect(w.findAll('[data-item-id]')).toHaveLength(0)
    expect(document.activeElement).toBe(w.find('[data-testid="queue-queued-toggle"]').element)
  })

  it('a request Run now started hands focus to its neighbor\'s handle', async () => {
    const w = await mountQueue({ attach: true })

    await pressFocused(w, 'Run now: Compare these two nginx configs and…', () => textOf(w, '[data-testid="queue-running"] p')
      === 'Compare these two nginx configs and tell me which one dropped the webhook location block'
      && focusedOn('[data-item-id="43"] [data-testid="queue-item-handle"]'))

    expect(w.find('[data-testid="queue-running"] p').text())
      .toBe('Compare these two nginx configs and tell me which one dropped the webhook location block')
    expect(document.activeElement).toBe(handle(w, 43))
  })

  it('a Retry that worked hands focus to the control whose write it repeated', async () => {
    let failures = 1
    override[`POST ${BASE}/44/pause`] = (event) => {
      if (failures-- > 0) {
        setResponseStatus(event, 500)
        return { type: 'error', code: 'internal_error', message: 'boom' }
      }
      find(44)!.paused = true
      return { result: 'done' }
    }
    const w = await mountQueue({ attach: true })
    const pause = await pressFocused(w, 'Pause: Then open a JF ticket for…',
      () => w.find('[data-item-id="44"] [data-testid="queue-item-note"]').exists())
    expect(document.activeElement).toBe(pause)

    await pressFocused(w, 'Retry: Then open a JF ticket for…',
      () => pause.getAttribute('aria-label') === 'Resume: Then open a JF ticket for…' && document.activeElement === pause)

    expect(w.find('[data-item-id="44"] [data-testid="queue-item-note"]').exists()).toBe(false)
    expect(document.activeElement).toBe(pause)
    expect(pause.getAttribute('aria-label')).toBe('Resume: Then open a JF ticket for…')
  })

  it('a move that changed nothing leaves focus where the operator takes it next, through later reads', async () => {
    const w = await mountQueue({ attach: true })
    const first = button(w, 'Cancel: Compare these two nginx configs and…').element as HTMLElement
    first.focus()
    await button(w, 'Cancel: Compare these two nginx configs and…').trigger('keydown', { key: 'ArrowUp', altKey: true })
    await settle()
    expect(requests).toEqual([])
    const next = button(w, 'Cancel: Draft a short apology for the…').element as HTMLElement
    next.focus()

    find(44)!.paused = true
    await rereadNow()
    await until(() => textOf(w, '[data-item-id="44"] [data-testid="queue-item-meta"]') === 'Paused')

    expect(w.find('[data-item-id="44"] [data-testid="queue-item-meta"]').text()).toBe('Paused')
    expect(document.activeElement).toBe(next)
  })

  it('a move that changed nothing takes no focus back on a later read once focus is on no control', async () => {
    const w = await mountQueue({ attach: true })
    const first = button(w, 'Cancel: Compare these two nginx configs and…')
    ;(first.element as HTMLElement).focus()
    await first.trigger('keydown', { key: 'ArrowUp', altKey: true })
    await settle()
    ;(first.element as HTMLElement).blur()

    find(44)!.paused = true
    await rereadNow()
    await until(() => textOf(w, '[data-item-id="44"] [data-testid="queue-item-meta"]') === 'Paused')

    expect([focusAt(), requests]).toEqual(['BODY', []])
  })

  it('focus the operator took out of the section stays where they put it', async () => {
    const w = await mountQueue({ attach: true })
    const elsewhere = document.createElement('button')
    document.body.appendChild(elsewhere)
    ;(button(w, 'Cancel: Draft a short apology for the…').element as HTMLElement).focus()
    elsewhere.focus()
    await settle()

    await button(w, 'Cancel: Draft a short apology for the…').trigger('click')
    await until(() => !w.find('[data-item-id="43"]').exists())

    expect(document.activeElement).toBe(elsewhere)
    elsewhere.remove()
  })
})

const HANDLE = '[data-testid="queue-item-handle"]'
/** Requests 42, 43 and 44 laid out 70 px apart, their middles at 134, 204 and 274. */
async function mountRows(sides: SideConversation[] | null = null) {
  const w = await mountQueue({ attach: true, sides })
  w.findAll('[data-item-id]').forEach((row, i) => {
    vi.spyOn(row.element, 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 100 + i * 70, 280, 68))
  })
  return w
}
const pointer = (type: string, clientY = 0) => window.dispatchEvent(new PointerEvent(type, { clientY }))
/** Presses a request's handle and drags it to `to`. A mouse's press focuses the handle; a finger's moves no focus. */
async function drag(w: Wrapper, id: number, to: number, by: 'mouse' | 'finger' = 'mouse') {
  const handle = w.find(`[data-item-id="${id}"] ${HANDLE}`)
  if (by === 'mouse') (handle.element as HTMLElement).focus()
  await handle.trigger('pointerdown', { button: 0, clientY: 134 + (id - 42) * 70 })
  pointer('pointermove', to)
  await until(() => w.find('[data-testid="queue-drop-line"]').exists())
}
const SIDES: SideConversation[] = [
  { id: 9306, title: 'Find which certbot hook reloads nginx on this host', state: 'answered', at: '2026-12-05T07:34:12Z', reason: null },
  { id: 9302, title: 'List the cron jobs on this host', state: 'included', at: '2026-12-05T07:29:05Z', reason: null },
  { id: 9299, title: 'Price the Agoda rooms for 12–14 Dec', state: 'failed', at: '2026-12-05T07:26:40Z', reason: 'It stopped.' },
]
/** As `drag`, for a side: jsdom lays none out, so the drop line shows at the list's end. */
async function dragSide(w: Wrapper, id: number, by: 'mouse' | 'finger') {
  const handle = w.find(`[data-side-id="${id}"] ${HANDLE}`)
  if (by === 'mouse') (handle.element as HTMLElement).focus()
  await handle.trigger('pointerdown', { button: 0, clientY: 400 })
  pointer('pointermove', 420)
  await until(() => w.find('[data-testid="queue-drop-line"]').exists())
}
async function reread() {
  await rereadNow()
  await settle()
}
/**
 * A mouse's press as a browser runs it with a menu open: the pointerdown closes the menu, which is gone from the page
 * before the mousedown moves focus, to `on` or to no control.
 */
async function pressOutsideMenu(el: Element, on: HTMLElement | null) {
  el.dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, cancelable: true, pointerType: 'mouse', button: 0, clientY: 274 }))
  await until(() => document.querySelector('[data-menu-for]') === null)
  if (on) on.focus()
  else (document.activeElement as HTMLElement | null)?.blur()
}
const openMoveMenu = (w: Wrapper, row: string) => openMenu(w, `${row} ${HANDLE}`)
async function openMenu(w: Wrapper, trigger: string) {
  await w.find(trigger).trigger('click')
  await until(() => document.activeElement?.getAttribute('role') === 'menuitem')
  // reka listens for a press outside from the task after the menu opens.
  await new Promise(resolve => setTimeout(resolve, 0))
}
/** The request or side whose control has focus and that control, or the element focus is on outside both lists. */
const focusAt = () => {
  const el = document.activeElement as HTMLElement
  const row = el.closest<HTMLElement>('[data-item-id], [data-side-id]')
  return row ? `${row.dataset.itemId ?? `side ${row.dataset.sideId}`} ${el.dataset.action}` : el.dataset.testid ?? el.tagName
}

describe('ChatQueueSection: focus through a drag whose line is reread (JF-957)', () => {
  it('a reread mid-drag leaves focus off every other request, and Escape puts it back on the dragged one\'s handle', async () => {
    const w = await mountRows()
    await drag(w, 44, 200)

    await reread()
    await reread()
    expect(focusAt()).toBe('BODY')

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', cancelable: true }))
    await settle()
    expect(focusAt()).toBe('44 handle')
    pointer('pointerup', 200)
    await settle()
    expect([focusAt(), ids(w), requests]).toEqual(['44 handle', ['42', '43', '44'], []])
  })

  it.each([
    ['a drop where it was', () => pointer('pointerup', 290)],
    ['a drag the system canceled', () => pointer('pointercancel')],
  ])('%s puts focus back on its handle after a reread, and moves nothing', async (_, end) => {
    const w = await mountRows()
    await drag(w, 44, 290)
    await reread()
    expect(focusAt()).toBe('BODY')

    end()
    await settle()

    expect([focusAt(), ids(w), requests]).toEqual(['44 handle', ['42', '43', '44'], []])
  })

  it('a drop in place puts focus back on the handle with no reread at all', async () => {
    const w = await mountRows()
    await drag(w, 43, 210)

    pointer('pointerup', 210)
    await settle()

    expect([focusAt(), requests]).toEqual(['43 handle', []])
  })

  it('a drop that moves the request after a reread leaves focus on its handle in its new place', async () => {
    const w = await mountRows()
    await drag(w, 44, 120)
    await reread()

    pointer('pointerup', 120)
    await until(() => live() === 'Moved to position 1 of 3.')
    await settle()

    expect([focusAt(), ids(w)]).toEqual(['44 handle', ['44', '42', '43']])
    expect(requests).toEqual([{ method: 'POST', path: `${BASE}/44/move`, body: { to: 0, order: [42, 43, 44] } }])
  })

  it.each([
    ['the release', () => pointer('pointerup', 120)],
    ['Escape', () => window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', cancelable: true }))],
  ])('a dragged request that left the line meanwhile hands focus to the next one\'s handle on %s, not before', async (_, end) => {
    const w = await mountRows()
    await drag(w, 43, 120)
    line = line.filter(q => q.id !== 43)
    renumber()

    await reread()
    await reread()
    expect([focusAt(), ids(w)]).toEqual(['BODY', ['42', '44']])

    end()
    await settle()

    expect([focusAt(), requests]).toEqual(['44 handle', []])
  })

  it('a drop ahead of a request that left the line meanwhile moves nothing and puts focus back on the handle', async () => {
    const w = await mountRows()
    await drag(w, 44, 200)
    line = line.filter(q => q.id !== 43)
    renumber()
    await reread()

    pointer('pointerup', 200)
    await settle()

    expect([focusAt(), ids(w), requests]).toEqual(['44 handle', ['42', '44'], []])
  })

  it('focus the operator takes elsewhere mid-drag stays there through the reread and the release', async () => {
    const w = await mountRows()
    await drag(w, 44, 290)
    const elsewhere = document.createElement('button')
    elsewhere.dataset.testid = 'elsewhere'
    document.body.appendChild(elsewhere)
    onTestFinished(() => elsewhere.remove())
    elsewhere.focus()

    await reread()
    expect(focusAt()).toBe('elsewhere')
    pointer('pointerup', 290)
    await settle()

    expect([focusAt(), requests]).toEqual(['elsewhere', []])
  })

  it('focus put on another request mid-drag, which then leaves the line, is on no control until the release', async () => {
    const w = await mountRows()
    await drag(w, 44, 290)
    ;(w.find('[data-item-id="42"] [data-action="cancel"]').element as HTMLElement).focus()
    drainFirst()

    await reread()
    expect([focusAt(), ids(w)]).toEqual(['BODY', ['43', '44']])
    pointer('pointerup', 290)
    await settle()

    expect([focusAt(), requests]).toEqual(['44 handle', []])
  })

  it('a drag of a request that left the line before it began gives focus back to the control that had it', async () => {
    const w = await mountRows()
    const handle = w.find(`[data-item-id="42"] ${HANDLE}`)
    ;(handle.element as HTMLElement).focus()
    await handle.trigger('pointerdown', { button: 0, clientY: 134 })
    drainFirst()
    await reread()
    expect([focusAt(), ids(w)]).toEqual(['43 handle', ['43', '44']])
    pointer('pointermove', 154)
    drainFirst()
    await reread()
    expect([focusAt(), ids(w)]).toEqual(['BODY', ['44']])

    pointer('pointerup', 154)
    await settle()

    expect([focusAt(), requests]).toEqual(['44 handle', []])
  })

  it('a drag begun with focus on no control leaves focus where it was', async () => {
    const w = await mountRows()
    const handle = w.find(`[data-item-id="44"] ${HANDLE}`)
    await handle.trigger('pointerdown', { button: 0, clientY: 274 })
    pointer('pointermove', 290)
    await until(() => w.find('[data-testid="queue-drop-line"]').exists())
    await reread()

    pointer('pointerup', 290)
    await settle()

    expect([focusAt(), requests]).toEqual(['BODY', []])
  })

  it('once the drag is over, a reread that takes a focused request away hands focus to its neighbor again', async () => {
    const w = await mountRows()
    await drag(w, 44, 290)
    await reread()
    pointer('pointerup', 290)
    await settle()
    expect(focusAt()).toBe('44 handle')
    line = line.filter(q => q.id !== 44)
    renumber()

    await reread()

    expect([focusAt(), ids(w)]).toEqual(['43 handle', ['42', '43']])
  })
})

describe('ChatQueueSection: focus through a drag while the other list changes (JF-1293)', () => {
  const side = SIDES[0]!

  it.each(['mouse', 'finger'] as const)('a side whose focused Include leaves mid-drag puts focus on no control until the %s drag ends, then on the dragged request\'s handle', async (by) => {
    const w = await mountRows([side])
    ;(w.find('[data-side-id="9306"] [data-action="include"]').element as HTMLElement).focus()
    await drag(w, 44, 290, by)

    await w.setProps({ sides: [{ ...side, state: 'included' }] })
    await settle()
    expect([focusAt(), w.find('[data-side-id="9306"] [data-action="include"]').exists()]).toEqual(['BODY', false])

    pointer('pointerup', 290)
    await settle()
    expect([focusAt(), ids(w), requests]).toEqual(['44 handle', ['42', '43', '44'], []])
  })

  it.each([
    ['a request\'s Pause', '[data-item-id="42"] [data-action="pause"]', drainFirst],
    ['Remove answered', '[data-testid="queue-remove-answered"]', () => {
      answered = []
    }],
    ['an interrupted request\'s Queue again', '[data-entry-id="61"] [data-action="requeue"]', () => {
      interrupted = []
    }],
    ['Clear interrupted', '[data-testid="queue-interrupted-clear"]', () => {
      interrupted = []
    }],
  ])('%s that leaves with focus while a side is dragged with a finger puts focus on no control until the drag ends, then on the side\'s handle', async (_, control, leave) => {
    answered = [{ id: 202, text: 'Which guest messages arrived after 2 am?', attachmentNames: [], answeredAt: '2026-12-05T07:30:00Z' }]
    interrupted = [{ id: 61, text: 'Rewrite the incident note in a less technical tone', attachmentNames: [], interruptedFor: null,
      interruptedAt: '2026-12-05T07:38:48Z', markerMessageId: null }]
    const w = await mountRows([side])
    ;(w.find(control).element as HTMLElement).focus()
    await dragSide(w, 9306, 'finger')

    leave()
    await reread()
    expect([focusAt(), w.find(control).exists()]).toEqual(['BODY', false])

    pointer('pointerup', 420)
    await settle()
    expect(focusAt()).toBe('side 9306 handle')
  })

  it.each(['mouse', 'finger'] as const)('a side\'s move shown while a request is dragged with a %s takes no focus until that drag ends', async (by) => {
    const w = await mountRows(SIDES)
    ;(w.find('[data-side-id="9302"] [data-action="handle"]').element as HTMLElement).focus()
    document.activeElement!.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowUp', altKey: true, bubbles: true, cancelable: true }))
    await drag(w, 44, 290, by)

    await w.setProps({ sides: [SIDES[1]!, SIDES[0]!, SIDES[2]!] })
    await settle()
    expect(focusAt()).toBe('BODY')

    pointer('pointerup', 290)
    await settle()
    expect([focusAt(), requests]).toEqual(['44 handle', []])
  })

  it('a side that leaves with focus in its Move menu while a request is dragged with a finger puts focus on no control until the drag ends, then on the request\'s handle', async () => {
    const w = await mountRows(SIDES)
    await w.find(`[data-side-id="9306"] ${HANDLE}`).trigger('click')
    await until(() => document.activeElement?.getAttribute('role') === 'menuitem')
    await drag(w, 44, 290, 'finger')

    await w.setProps({ sides: SIDES.slice(1) })
    await settle()
    expect([focusAt(), moveMenuItems()]).toEqual(['BODY', 0])

    pointer('pointerup', 290)
    await settle()
    expect([focusAt(), requests]).toEqual(['44 handle', []])
  })

  it.each([
    ['a side\'s', (w: Wrapper) => dragSide(w, 9299, 'finger'), 420],
    ['a request\'s', (w: Wrapper) => drag(w, 44, 290, 'finger'), 290],
  ] as const)('focus outside the section stays there through %s drag with a finger that moves nothing', async (_, start, at) => {
    const w = await mountRows(SIDES)
    const outside = document.createElement('textarea')
    outside.dataset.testid = 'composer'
    document.body.appendChild(outside)
    onTestFinished(() => outside.remove())
    outside.focus()

    await start(w)
    expect(focusAt()).toBe('composer')
    pointer('pointerup', at)
    await settle()

    expect([focusAt(), requests]).toEqual(['composer', []])
  })

  it('a finger\'s drag brings focus along, and its drop that waits for another move puts it on the handle, without scrolling the rail', async () => {
    let answer = () => {}
    override[`POST ${BASE}/42/move`] = () => new Promise((resolve) => {
      answer = () => resolve({ result: 'done' })
    })
    const w = await mountRows()
    ;(w.find('[data-item-id="42"] [data-action="handle"]').element as HTMLElement).focus()
    document.activeElement!.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', altKey: true, bubbles: true, cancelable: true }))
    await until(() => ids(w).join() === '43,42,44' && requests.length === 1)
    await settle()
    const focus = vi.spyOn(HTMLElement.prototype, 'focus')
    onTestFinished(() => focus.mockRestore())

    await drag(w, 44, 120, 'finger')
    pointer('pointerup', 120)
    await settle()

    expect([focusAt(), ids(w)]).toEqual(['44 handle', ['43', '42', '44']])
    expect(focus.mock.calls).toEqual([[{ preventScroll: true }], [{ preventScroll: true }]])
    answer()
    await until(() => requests.length === 2)
    await settle()
  })

  it('a finger\'s drag begun with focus on another control of the same request puts focus back on that control', async () => {
    const w = await mountRows()
    ;(w.find('[data-item-id="44"] [data-action="cancel"]').element as HTMLElement).focus()
    await drag(w, 44, 290, 'finger')
    expect(focusAt()).toBe('BODY')

    pointer('pointerup', 290)
    await settle()

    expect([focusAt(), requests]).toEqual(['44 cancel', []])
  })

  it('a side\'s Move menu closed by the press that drags a request leaves focus on no control while another side changes, then on the request\'s handle', async () => {
    const w = await mountRows(SIDES)
    await openMoveMenu(w, '[data-side-id="9306"]')
    const handle = w.find(`[data-item-id="44"] ${HANDLE}`).element as HTMLElement
    await pressOutsideMenu(handle, handle)
    pointer('pointermove', 290)
    await until(() => w.find('[data-testid="queue-drop-line"]').exists())

    await w.setProps({ sides: [SIDES[0]!, { ...SIDES[1]!, state: 'answered' }, SIDES[2]!] })
    await settle()
    expect(focusAt()).toBe('BODY')

    pointer('pointerup', 290)
    await settle()
    expect([focusAt(), requests]).toEqual(['44 handle', []])
  })

  it.each(['mouse', 'finger'] as const)('a side that left while it was dragged takes no focus during a request\'s drag with a %s that follows', async (by) => {
    const w = await mountRows(SIDES)
    await dragSide(w, 9306, 'mouse')
    await w.setProps({ sides: SIDES.slice(1) })
    await settle()
    pointer('pointerup', 420)
    await settle()
    await drag(w, 44, 290, by)

    await w.setProps({ sides: [{ ...SIDES[1]!, state: 'answered' }, SIDES[2]!] })
    await settle()
    expect(focusAt()).toBe('BODY')

    pointer('pointerup', 290)
    await settle()
    expect([focusAt(), requests]).toEqual(['44 handle', []])
  })

  it('the last side deleted while it is dragged hands focus to the Queued toggle on the release, and the section keeps focus through changes after it', async () => {
    const w = await mountRows([SIDES[0]!])
    ;(w.find('[data-side-id="9306"] [data-action="handle"]').element as HTMLElement).focus()
    await dragSide(w, 9306, 'mouse')
    await w.setProps({ sides: [] })
    await settle()
    expect(focusAt()).toBe('BODY')
    pointer('pointerup', 420)
    await settle()
    expect(focusAt()).toBe('queue-queued-toggle')
    ;(w.find('[data-item-id="42"] [data-action="cancel"]').element as HTMLElement).focus()

    drainFirst()
    await reread()
    await settle()

    expect([focusAt(), ids(w)]).toEqual(['43 handle', ['43', '44']])
  })

  it.each(['mouse', 'finger'] as const)('a side dropped where its move still waits takes no focus during a request\'s drag with a %s', async (by) => {
    const w = await mountRows(SIDES)
    // The Host lists the sides as given, so the drop's move stays unshown, as one that waits behind an earlier move does.
    await dragSide(w, 9306, 'mouse')
    pointer('pointerup', 420)
    await settle()
    await drag(w, 44, 290, by)

    await w.setProps({ sides: [SIDES[0]!, { ...SIDES[1]!, state: 'answered' }, SIDES[2]!] })
    await settle()
    expect(focusAt()).toBe('BODY')

    pointer('pointerup', 290)
    await settle()
    expect([focusAt(), requests]).toEqual(['44 handle', []])
  })
})

describe('ChatQueueSection: a menu closed by a press outside it (JF-1293)', () => {
  it.each([
    ['a request\'s Move menu', '[data-item-id="43"]'],
    ['a side\'s Move menu', '[data-side-id="9306"]'],
  ])('%s gives no control focus on the next read of either list', async (_, row) => {
    const w = await mountRows(SIDES)
    await openMoveMenu(w, row)
    await pressOutsideMenu(document.body, null)

    find(44)!.paused = true
    await reread()
    await w.setProps({ sides: [SIDES[0]!, { ...SIDES[1]!, state: 'answered' }, SIDES[2]!] })
    await settle()

    expect([focusAt(), textOf(w, '[data-item-id="44"] [data-testid="queue-item-meta"]')]).toEqual(['BODY', 'Paused'])
  })

  it('a request that leaves the line after its menu was closed so gives no control focus', async () => {
    const w = await mountRows()
    await openMoveMenu(w, '[data-item-id="43"]')
    await pressOutsideMenu(document.body, null)

    line = line.filter(q => q.id !== 43)
    renumber()
    await reread()

    expect([focusAt(), ids(w)]).toEqual(['BODY', ['42', '44']])
  })
})

describe('ChatQueueSection: a menu open or closing while the lists change (JF-1293)', () => {
  const escape = () => document.activeElement!
    .dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }))
  const openMenus = () => document.querySelectorAll('[data-menu-for]').length
  /** The menu has left the page and no task has run since. */
  async function closing() {
    for (let i = 0; i < 20 && openMenus() > 0; i++) await Promise.resolve()
    expect(openMenus()).toBe(0)
  }
  /** A finger's press, which closes an open menu only at the click that a drag never makes. */
  async function fingerDrag(w: Wrapper, row: string, from: number) {
    w.find(`${row} ${HANDLE}`).element.dispatchEvent(
      new PointerEvent('pointerdown', { bubbles: true, cancelable: true, pointerType: 'touch', button: 0, clientY: from }))
    pointer('pointermove', from + 10)
    await until(() => w.find('[data-testid="queue-drop-line"]').exists())
  }

  it.each([
    ['a request', '[data-item-id="42"]', 134, '[data-item-id="43"]', '43 handle'],
    ['a side', '[data-side-id="9299"]', 400, '[data-side-id="9306"]', 'side 9306 handle'],
  ])('%s dragged with a finger and let go in place leaves focus in another row\'s open menu, which Escape then closes', async (_, row, from, other, handle) => {
    const w = await mountRows(SIDES)
    await openMoveMenu(w, other)
    const inMenu = document.activeElement

    await fingerDrag(w, row, from)
    expect(document.activeElement).toBe(inMenu)
    pointer('pointerup', from + 10)
    await settle()
    expect(document.activeElement).toBe(inMenu)

    escape()
    await until(() => openMenus() === 0)
    await settle()
    expect([focusAt(), requests]).toEqual([handle, []])
  })

  it.each([
    ['Escape', escape],
    ['a choice', () => (document.activeElement as HTMLElement).click()],
  ])('a side that leaves the list as its menu closes by %s hands focus to the next side', async (_, close) => {
    const w = await mountRows(SIDES)
    await openMoveMenu(w, '[data-side-id="9306"]')

    close()
    await closing()
    await w.setProps({ sides: SIDES.slice(1) })
    await settle()

    expect(focusAt()).toBe('side 9302 handle')
  })

  it('a menu closed by Escape leaves focus where the operator put it with a finger while the menu was open', async () => {
    const w = await mountRows()
    await openMoveMenu(w, '[data-item-id="43"]')
    const cancel = w.find('[data-item-id="42"] [data-action="cancel"]').element as HTMLElement
    cancel.dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, cancelable: true, pointerType: 'touch', button: 0 }))
    cancel.focus()

    escape()
    await until(() => openMenus() === 0)
    await new Promise(resolve => setTimeout(resolve, 0))

    expect(focusAt()).toBe('42 cancel')
  })

  it('a menu closed by a press and opened again gives its handle focus on Escape', async () => {
    const w = await mountRows()
    await openMoveMenu(w, '[data-item-id="43"]')
    await pressOutsideMenu(document.body, null)
    await openMoveMenu(w, '[data-item-id="43"]')

    escape()
    await closing()

    expect(focusAt()).toBe('43 handle')
  })

  it.each([
    ['a request\'s Move', '[data-item-id="43"] [data-action="handle"]'],
    ['a request\'s Steer', '[data-item-id="43"] [data-action="steer"]'],
    ['a side\'s Move', '[data-side-id="9306"] [data-action="handle"]'],
  ])('%s menu closed by a finger\'s tap outside it leaves focus on no control', async (_, trigger) => {
    const w = await mountRows(SIDES)
    await openMenu(w, trigger)

    // Focus leaves at the tap's mousedown, and the menu closes only at its click.
    document.body.dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, cancelable: true, pointerType: 'touch', button: 0 }))
    ;(document.activeElement as HTMLElement).blur()
    document.body.click()
    await until(() => openMenus() === 0)
    await new Promise(resolve => setTimeout(resolve, 0))

    expect(focusAt()).toBe('BODY')
  })
})

describe('ChatQueueSection: the rail\'s scroll when a row with focus moves (JF-1293)', () => {
  /** Whether the focused control shows in the rail, which jsdom lays out nowhere. */
  function shows(inSight: boolean) {
    document.elementFromPoint = () => (inSight ? document.activeElement : document.body)
    onTestFinished(() => {
      Reflect.deleteProperty(document, 'elementFromPoint')
    })
  }

  it.each([
    ['scrolled out of view keeps focus and leaves the rail where it is', false, [{ preventScroll: true }]],
    ['in view brings the rail along', true, [{ preventScroll: false }]],
  ])('a request that another tab moves while it is %s', async (_, inSight, options) => {
    const w = await mountRows()
    const pause = w.find('[data-item-id="44"] [data-action="pause"]').element as HTMLElement
    pause.focus()
    shows(inSight)
    const focus = vi.spyOn(HTMLElement.prototype, 'focus')
    onTestFinished(() => focus.mockRestore())

    line = [find(44)!, find(42)!, find(43)!]
    renumber()
    await reread()

    expect([ids(w), document.activeElement]).toEqual([['44', '42', '43'], pause])
    expect(focus.mock.calls).toEqual([options])
  })

  it('a request that leaves the line while it is scrolled out of view brings the rail to the next one', async () => {
    const w = await mountRows()
    ;(w.find('[data-item-id="42"] [data-action="pause"]').element as HTMLElement).focus()
    shows(false)
    const focus = vi.spyOn(HTMLElement.prototype, 'focus')
    onTestFinished(() => focus.mockRestore())

    drainFirst()
    await reread()

    expect(focusAt()).toBe('43 handle')
    expect(focus.mock.calls).toEqual([[{ preventScroll: false }]])
  })

  it.each([
    ['a request', '[data-item-id="43"] [data-action="cancel"]'],
    ['a side', '[data-side-id="9302"] [data-action="handle"]'],
  ])('Alt+arrow on %s scrolled out of view brings the rail to it', async (_, sel) => {
    const w = await mountRows(SIDES)
    const el = w.find(sel).element as HTMLElement
    el.focus()
    const scrolled = vi.spyOn(Element.prototype, 'scrollIntoView')
    onTestFinished(() => scrolled.mockRestore())

    el.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowUp', altKey: true, bubbles: true, cancelable: true }))
    await settle()

    expect(scrolled.mock.contexts).toEqual([el])
    expect(scrolled.mock.calls).toEqual([[{ block: 'nearest' }]])
    expect(document.activeElement).toBe(el)
  })
})

describe('ChatQueueSection: a request that joins the line during a drag held at its end (JF-1293)', () => {
  /** An included side answer joins behind every waiting request. */
  async function join(id = 45) {
    line.push(item(id, 'From side conversation “Find which certbot hook reloads nginx on this host”:\n\nThe deploy hook.'))
    renumber()
    await reread()
  }
  const dropLine = (w: Wrapper) => w.findAll('[data-item-id], [data-testid="queue-drop-line"]')
    .map(li => li.attributes('data-item-id') ?? `line ${li.find('span.rounded-full.border').text()}`)

  it('leaves the drop line where it was, and a release with the last request held in place sends nothing', async () => {
    const w = await mountRows()
    await drag(w, 44, 290)
    expect(dropLine(w)).toEqual(['42', '43', '44', 'line 2'])

    await join()
    expect([focusAt(), dropLine(w)]).toEqual(['BODY', ['42', '43', '44', 'line 2', '45']])
    // Still above its line, as at the end: below it, the copy could fall past the rail's end.
    expect(w.find('[data-testid="queue-drop-line"] > div').classes('bottom-1.5')).toBe(true)

    pointer('pointerup', 290)
    await settle()
    expect([focusAt(), ids(w), requests]).toEqual(['44 handle', ['42', '43', '44', '45'], []])
  })

  it('drops a request held at the end ahead of the one that joined, where the drop line shows', async () => {
    const w = await mountRows()
    await drag(w, 42, 300)

    await join()
    expect(dropLine(w)).toEqual(['42', '43', '44', 'line 2', '45'])
    pointer('pointerup', 300)
    await until(() => live() === 'Moved to position 3 of 4.')

    expect([focusAt(), ids(w)]).toEqual(['42 handle', ['43', '44', '42', '45']])
    expect(requests).toEqual([{ method: 'POST', path: `${BASE}/42/move`, body: { to: 2, order: [42, 43, 44, 45] } }])
  })

  it('goes back to the end when the one that joined leaves again, and the drop moves it there', async () => {
    const w = await mountRows()
    await drag(w, 42, 300)
    await join()
    line = line.filter(q => q.id !== 45)
    await reread()
    expect(dropLine(w)).toEqual(['42', '43', '44', 'line 2'])

    pointer('pointerup', 300)
    await until(() => live() === 'Moved to position 3 of 3.')

    expect(requests).toEqual([{ method: 'POST', path: `${BASE}/42/move`, body: { to: 2, order: [42, 43, 44] } }])
  })

  it('leaves the drop line where it was when two join and the first of them leaves again', async () => {
    const w = await mountRows()
    await drag(w, 44, 290)
    await join()
    await join(46)
    expect(dropLine(w)).toEqual(['42', '43', '44', 'line 2', '45', '46'])

    line = line.filter(q => q.id !== 45)
    await reread()
    expect(dropLine(w)).toEqual(['42', '43', '44', 'line 2', '46'])

    pointer('pointerup', 290)
    await settle()
    expect([ids(w), requests]).toEqual([['42', '43', '44', '46'], []])
  })

  it('keeps the lifted copy above the drop line while the pointer stays over the gap, and puts it below once the line moves up', async () => {
    const w = await mountRows()
    const copyAbove = () => w.find('[data-testid="queue-drop-line"] > div').classes('bottom-1.5')
    await drag(w, 44, 290)
    await join()
    vi.spyOn(w.find('[data-item-id="45"]').element, 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 310, 280, 68))

    pointer('pointermove', 291)
    await settle()
    expect([dropLine(w), copyAbove()]).toEqual([['42', '43', '44', 'line 2', '45'], true])

    pointer('pointermove', 200)
    await settle()
    expect([dropLine(w), copyAbove()]).toEqual([['42', 'line 2', '43', '44', '45'], false])

    await join(46)
    expect(dropLine(w)).toEqual(['42', 'line 2', '43', '44', '45', '46'])
  })

  it('drops it behind the one that joined once the pointer moves past that one', async () => {
    const w = await mountRows()
    await drag(w, 44, 290)
    await join()
    vi.spyOn(w.find('[data-item-id="45"]').element, 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 310, 280, 68))

    pointer('pointermove', 360)
    await settle()
    expect(dropLine(w)).toEqual(['42', '43', '44', '45', 'line 3'])
    pointer('pointerup', 360)
    await until(() => live() === 'Moved to position 4 of 4.')

    expect(requests).toEqual([{ method: 'POST', path: `${BASE}/44/move`, body: { to: 3, order: [42, 43, 44, 45] } }])
  })

  it('leaves the drop line ahead of the request it was held ahead of', async () => {
    const w = await mountRows()
    await drag(w, 44, 200)

    await join()

    expect(dropLine(w)).toEqual(['42', 'line 2', '43', '44', '45'])
  })
})

describe('ChatQueueSection: focus after a move the server refuses (JF-1293)', () => {
  const REFUSED = 'Couldn’t move it: JClaw couldn’t save it. Nothing changed.'
  /** Lets the oldest held move go, refused. */
  let refuseNext: () => void
  beforeEach(() => {
    const held: Array<() => void> = []
    refuseNext = () => held.shift()!()
    for (const id of [42, 43, 44]) {
      override[`POST ${BASE}/${id}/move`] = async (event) => {
        await new Promise<void>(resolve => held.push(resolve))
        setResponseStatus(event, 500)
        return { type: 'error', code: 'internal_error', message: 'boom' }
      }
    }
  })
  const shown = (w: Wrapper, order: string[]) => until(() => ids(w).join() === order.join())
  const noteOf = (w: Wrapper, id: number) => textOf(w, `[data-item-id="${id}"] [data-testid="queue-item-note"] p`)
  async function refuse(w: Wrapper, id: number) {
    await until(() => requests.length > 0)
    await settle()
    refuseNext()
    await until(() => noteOf(w, id) === REFUSED)
    await settle()
  }
  const focusOn = (w: Wrapper, id: number, action: string) =>
    (w.find(`[data-item-id="${id}"] [data-action="${action}"]`).element as HTMLElement).focus()
  const alt = (key: 'ArrowUp' | 'ArrowDown') =>
    document.activeElement!.dispatchEvent(new KeyboardEvent('keydown', { key, altKey: true, bubbles: true, cancelable: true }))

  it('a refused drop puts focus back on the request\'s handle in its old place, and so does a Retry refused again', async () => {
    const w = await mountRows()
    await drag(w, 44, 120)
    pointer('pointerup', 120)
    await shown(w, ['44', '42', '43'])
    await settle()
    expect(focusAt()).toBe('44 handle')

    await refuse(w, 44)
    expect([focusAt(), ids(w), noteOf(w, 44)]).toEqual(['44 handle', ['42', '43', '44'], REFUSED])

    focusOn(w, 44, 'retry')
    ;(document.activeElement as HTMLElement).click()
    await shown(w, ['44', '42', '43'])
    await refuse(w, 44)
    expect([focusAt(), ids(w), noteOf(w, 44)]).toEqual(['44 handle', ['42', '43', '44'], REFUSED])
  })

  it.each([
    [44, 'ArrowUp', ['42', '44', '43']],
    [43, 'ArrowDown', ['42', '44', '43']],
  ] as const)('a refused Alt+arrow on %i\'s handle (%s) leaves focus there', async (id, key, order) => {
    const w = await mountRows()
    focusOn(w, id, 'handle')
    alt(key)
    await shown(w, [...order])

    await refuse(w, id)

    expect([focusAt(), ids(w)]).toEqual([`${id} handle`, ['42', '43', '44']])
  })

  // Alt+Up moves the request's own row and its refusal the other's; Alt+Down the other way about.
  it.each([
    [44, 'ArrowUp'],
    [43, 'ArrowDown'],
  ] as const)('a refused Alt+arrow pressed on %i\'s Cancel (%s) leaves focus on that control, before the refusal and after it', async (id, key) => {
    const w = await mountRows()
    focusOn(w, id, 'cancel')
    alt(key)
    await shown(w, ['42', '44', '43'])
    await settle()
    expect(focusAt()).toBe(`${id} cancel`)

    await refuse(w, id)

    expect([focusAt(), ids(w)]).toEqual([`${id} cancel`, ['42', '43', '44']])
  })

  it('a refused choice from the Move menu puts focus on the request\'s handle', async () => {
    const w = await mountRows()
    focusOn(w, 44, 'handle')
    await w.find(`[data-item-id="44"] ${HANDLE}`).trigger('keydown', { key: 'Enter' })
    await until(() => moveMenuItems() === 4)
    document.querySelector<HTMLElement>('[data-testid="queue-move-menu"] [role="menuitem"]')!.click()
    await shown(w, ['44', '42', '43'])

    await refuse(w, 44)

    expect([focusAt(), ids(w), requests]).toEqual(['44 handle', ['42', '43', '44'],
      [{ method: 'POST', path: `${BASE}/44/move`, body: { to: 0, order: [42, 43, 44] } }]])
  })

  function elsewhere() {
    const el = document.createElement('textarea')
    el.dataset.testid = 'composer'
    document.body.appendChild(el)
    onTestFinished(() => el.remove())
    return el
  }

  it('focus taken out of the section before the refusal stays where it was put', async () => {
    const w = await mountRows()
    await drag(w, 44, 120)
    pointer('pointerup', 120)
    await shown(w, ['44', '42', '43'])
    await settle()
    elsewhere().focus()

    await refuse(w, 44)

    expect([focusAt(), ids(w)]).toEqual(['composer', ['42', '43', '44']])
  })

  it('focus taken to another request before the refusal stays on its control, though the refusal moves that row', async () => {
    const w = await mountRows()
    focusOn(w, 44, 'handle')
    alt('ArrowUp')
    await shown(w, ['42', '44', '43'])
    await settle()
    focusOn(w, 43, 'pause')

    await refuse(w, 44)

    expect([focusAt(), ids(w)]).toEqual(['43 pause', ['42', '43', '44']])
  })

  it('focus taken out of the section while a second move waits for the first stays there when both are refused', async () => {
    const w = await mountRows()
    await drag(w, 44, 120)
    pointer('pointerup', 120)
    await shown(w, ['44', '42', '43'])
    await settle()
    focusOn(w, 43, 'handle')
    alt('ArrowUp')
    elsewhere().focus()

    await refuse(w, 44)
    expect(focusAt()).toBe('composer')
    await until(() => requests.length === 2)
    await refuse(w, 43)

    expect([focusAt(), ids(w), requests.map(r => r.path)]).toEqual(['composer', ['42', '43', '44'],
      [`${BASE}/44/move`, `${BASE}/43/move`]])
  })

  it('a read of the line that moves nothing leaves its focused control alone, so the rail stays where it was scrolled', async () => {
    const w = await mountRows()
    focusOn(w, 44, 'handle')
    const focus = vi.spyOn(document.activeElement as HTMLElement, 'focus')

    await reread()

    expect([focusAt(), focus.mock.calls.length]).toEqual(['44 handle', 0])
  })

  it.each(['mouse', 'finger'] as const)('a refusal that arrives during the next drag, made with a %s, leaves focus on no control until that drag ends', async (by) => {
    const w = await mountRows()
    focusOn(w, 44, 'handle')
    alt('ArrowUp')
    await shown(w, ['42', '44', '43'])
    focusOn(w, 43, 'handle')
    alt('ArrowUp')
    await drag(w, 42, 150, by)

    await refuse(w, 44)
    expect(focusAt()).toBe('BODY')

    pointer('pointercancel')
    await settle()
    expect(focusAt()).toBe('42 handle')
  })

  it('a drop refused during a next drag with a finger that is then let go in place ends with focus on the dragged request\'s handle', async () => {
    const w = await mountRows()
    await drag(w, 43, 300, 'finger')
    pointer('pointerup', 300)
    await shown(w, ['42', '44', '43'])
    await settle()
    expect(focusAt()).toBe('43 handle')
    await drag(w, 42, 150, 'finger')

    await refuse(w, 43)
    expect([focusAt(), ids(w)]).toEqual(['BODY', ['42', '43', '44']])

    pointer('pointermove', 151)
    pointer('pointerup', 151)
    await settle()
    expect([focusAt(), requests.map(r => r.path)]).toEqual(['42 handle', [`${BASE}/43/move`]])
  })

  it('a drop made with a finger puts focus on the request\'s handle though the press left it in the composer', async () => {
    const w = await mountRows()
    elsewhere().focus()
    await drag(w, 44, 120, 'finger')
    expect(focusAt()).toBe('composer')

    pointer('pointerup', 120)
    await shown(w, ['44', '42', '43'])
    await settle()
    expect(focusAt()).toBe('44 handle')
    await refuse(w, 44)

    expect([focusAt(), ids(w)]).toEqual(['44 handle', ['42', '43', '44']])
  })

  it.each(['mouse', 'finger'] as const)('a request\'s move shown while a side is dragged with a %s takes no focus until that drag ends', async (by) => {
    const w = await mountRows(SIDES)
    focusOn(w, 44, 'handle')
    alt('ArrowUp')
    await shown(w, ['42', '44', '43'])
    focusOn(w, 43, 'handle')
    alt('ArrowUp')
    await dragSide(w, 9306, by)

    await refuse(w, 44)
    expect(focusAt()).toBe('BODY')

    pointer('pointercancel')
    await settle()
    expect(focusAt()).toBe('side 9306 handle')
  })

  it.each(['mouse', 'finger'] as const)('a drop that waits behind a move the server refuses takes no focus while a side is dragged with a %s', async (by) => {
    const w = await mountRows(SIDES)
    focusOn(w, 44, 'handle')
    alt('ArrowUp')
    await shown(w, ['42', '44', '43'])
    await drag(w, 42, 300, 'mouse')
    pointer('pointerup', 300)
    await settle()
    await dragSide(w, 9306, by)

    await refuse(w, 44)
    expect(focusAt()).toBe('BODY')

    pointer('pointercancel')
    await settle()
    expect(focusAt()).toBe('side 9306 handle')
  })

  it('a drop that waits behind another move leaves focus on its request\'s handle meanwhile, and once it is shown', async () => {
    const w = await mountRows()
    focusOn(w, 44, 'handle')
    alt('ArrowUp')
    await shown(w, ['42', '44', '43'])
    await drag(w, 42, 300)
    pointer('pointerup', 300)
    await settle()
    expect([focusAt(), ids(w)]).toEqual(['42 handle', ['42', '44', '43']])

    await refuse(w, 44)
    await shown(w, ['43', '44', '42'])
    await settle()

    expect(focusAt()).toBe('42 handle')
  })
})

describe('ChatQueueSection: a header action that fails', () => {
  it('a Pause all the server failed to save says so under the header, with a Retry that sends it again', async () => {
    let failures = 1
    override[`POST ${BASE}/pause`] = (event) => {
      if (failures-- > 0) {
        setResponseStatus(event, 503)
        return { type: 'error', code: 'unavailable', message: 'down' }
      }
      line = line.map(q => ({ ...q, paused: true }))
      return { changed: 2 }
    }
    const w = await mountQueue({ attach: true })

    await button(w, 'Pause all').trigger('click')
    await until(() => live() === 'Couldn’t pause them: JClaw couldn’t save them. Nothing changed.')

    const note = w.find('[data-testid="queue-bulk-note"]')
    expect(note.find('p').text()).toBe('Couldn’t pause them: JClaw couldn’t save them. Nothing changed.')
    expect(live()).toBe('Couldn’t pause them: JClaw couldn’t save them. Nothing changed.')
    const retry = w.find('[data-testid="queue-bulk-retry"]')
    expect(retry.attributes('aria-label')).toBe('Retry: Pause all')

    ;(retry.element as HTMLElement).focus()
    await retry.trigger('click')
    await until(() => focusedOn('button[aria-label="Resume all"]'))

    expect(requests.map(r => r.path)).toEqual([`${BASE}/pause`, `${BASE}/pause`])
    expect(w.find('[data-testid="queue-bulk-note"]').exists()).toBe(false)
    expect(live()).toBe('Paused every waiting message.')
    expect(document.activeElement).toBe(button(w, 'Resume all').element)
  })

  it('a Clear all pressed on the folded section shows its failure, which folding never hides, with no Retry for a refusal', async () => {
    localStorage.setItem('jclaw-chat-rail-sections', JSON.stringify({ queue: 'closed' }))
    line = [item(44, 'Then open a JF ticket')]
    renumber()
    override[`DELETE ${BASE}`] = (event) => {
      setResponseStatus(event, 400)
      return { type: 'error', code: 'invalid_request', message: 'A telegram conversation’s waiting messages are its senders’.' }
    }
    const w = await mountQueue({ attach: true })
    expect(w.find('#chat-rail-queue-body').isVisible()).toBe(false)

    await button(w, 'Clear all').trigger('click')
    await until(() => textOf(w, '[data-testid="queue-bulk-note"] p')
      === 'Couldn’t clear them: a telegram conversation’s waiting messages are its senders’. Nothing changed.')

    const note = w.find('[data-testid="queue-bulk-note"]')
    expect(note.isVisible()).toBe(true)
    expect(note.find('p').text()).toBe('Couldn’t clear them: a telegram conversation’s waiting messages are its senders’. Nothing changed.')
    expect(w.find('[data-testid="queue-bulk-retry"]').exists()).toBe(false)
  })

  it('a Clear all that worked on the folded section is announced, and leaves no note', async () => {
    localStorage.setItem('jclaw-chat-rail-sections', JSON.stringify({ queue: 'closed' }))
    line = [item(44, 'Then open a JF ticket')]
    renumber()
    const w = await mountQueue()

    await button(w, 'Clear all').trigger('click')
    await until(() => announced.length === 1)

    expect(announced).toEqual(['Cleared 1 waiting message.'])
    expect(w.find('[data-testid="queue-bulk-note"]').exists()).toBe(false)
  })
})

describe('ChatQueueSection: while a Run now is being sent (M1-77, F24)', () => {
  async function sendingRunNow() {
    let answer!: () => void
    override[`POST ${BASE}/44/run`] = () => new Promise((resolve) => {
      answer = () => resolve({ result: 'stopped' })
    })
    const w = await mountQueue({ attach: true })
    await button(w, 'Run now: Then open a JF ticket for…').trigger('click')
    await vi.waitFor(() => expect(requests).toHaveLength(1))
    return { w, answer: () => answer() }
  }

  it('its sent time gives way to Sending with focus on it, which goes to its handle', async () => {
    let answer!: () => void
    override[`POST ${BASE}/44/run`] = () => new Promise((resolve) => {
      answer = () => resolve({ result: 'stopped' })
    })
    const w = await mountQueue({ attach: true })
    const row = '[data-item-id="44"]'
    ;(w.find(`${row} [data-testid="queue-item-meta"]`).element as HTMLElement).focus()

    // Pressed as assistive technology does, which moves no focus.
    await button(w, 'Run now: Then open a JF ticket for…').trigger('click')
    await until(() => w.find(`${row} [data-testid="queue-item-sending"]`).exists())

    expect(document.activeElement).toBe(w.find(`${row} [data-testid="queue-item-handle"]`).element)
    await until(() => requests.length === 1)
    answer()
    await until(() => !w.find(`${row} [data-testid="queue-item-sending"]`).exists())
  })

  it('its handle says why it can\'t move and opens no Move menu', async () => {
    const { w, answer } = await sendingRunNow()
    const handle = w.find('[data-item-id="44"] [data-testid="queue-item-handle"]')

    expect(handle.attributes('aria-disabled')).toBe('true')
    expect(handle.attributes('aria-description')).toBe('Unavailable: it’s being sent now')
    await handle.trigger('click')
    await until(() => document.querySelector('[role="tooltip"]')?.textContent?.trim() === 'Reorder: it’s being sent now')

    expect(document.querySelector('[data-testid="queue-move-menu"]')).toBeNull()
    expect([...document.querySelectorAll('[role="tooltip"]')].map(t => t.textContent?.trim()))
      .toEqual(['Reorder: it’s being sent now'])
    answer()
    await until(() => !w.find('[data-item-id="44"] [data-testid="queue-item-sending"]').exists())
  })

  it('Alt+↑ on it moves nothing, while the request beside it still moves', async () => {
    const { w, answer } = await sendingRunNow()

    await button(w, 'Cancel: Then open a JF ticket for…').trigger('keydown', { key: 'ArrowUp', altKey: true })
    await settle()
    expect(requests.map(r => r.path)).toEqual([`${BASE}/44/run`])

    await button(w, 'Pause: Compare these two nginx configs and…').trigger('keydown', { key: 'ArrowDown', altKey: true })
    await until(() => live() === 'Moved to position 2 of 3.')
    expect(requests.map(r => r.path)).toEqual([`${BASE}/44/run`, `${BASE}/42/move`])
    answer()
    await until(() => !w.find('[data-item-id="44"] [data-testid="queue-item-sending"]').exists())
  })
})

describe('ChatQueueSection: the Move menu from a click', () => {
  it('opens on its first enabled move, as Enter does', async () => {
    const w = await mountQueue({ attach: true })

    await w.find('[data-item-id="42"] [data-testid="queue-item-handle"]').trigger('click')
    await until(() => document.activeElement?.getAttribute('role') === 'menuitem')

    expect(document.activeElement?.getAttribute('role')).toBe('menuitem')
    expect(document.activeElement?.textContent?.replace(/\s+/g, ' ').trim()).toBe('Move down Alt+↓')
  })

  const tab = async (landed: () => boolean, shiftKey = false) => {
    const from = document.activeElement!
    const press = new KeyboardEvent('keydown', { key: 'Tab', shiftKey, bubbles: true, cancelable: true })
    from.dispatchEvent(press)
    await until(landed)
    return press.defaultPrevented
  }

  it('Tab closes it and goes on to the control after the handle, not to the page\'s start', async () => {
    const w = await mountQueue({ attach: true })
    await w.find('[data-item-id="42"] [data-testid="queue-item-handle"]').trigger('click')
    await until(() => document.activeElement?.getAttribute('role') === 'menuitem')
    expect(document.activeElement?.getAttribute('role')).toBe('menuitem')

    expect(await tab(() => document.querySelector('[data-testid="queue-move-menu"]') === null
      && focusedOn('[data-item-id="42"] [data-testid="queue-item-attachments"]'))).toBe(true)

    expect(document.querySelector('[data-testid="queue-move-menu"]')).toBeNull()
    expect(document.activeElement).toBe(w.find('[data-item-id="42"] [data-testid="queue-item-attachments"]').element)
  })

  it('Tab from the menu of a request with no file goes on to its sent time', async () => {
    const w = await mountQueue({ attach: true })
    await w.find('[data-item-id="44"] [data-testid="queue-item-handle"]').trigger('click')
    await until(() => document.activeElement?.getAttribute('role') === 'menuitem')

    await tab(() => document.querySelector('[data-testid="queue-move-menu"]') === null
      && focusedOn('[data-item-id="44"] [data-testid="queue-item-meta"]'))

    expect(document.querySelector('[data-testid="queue-move-menu"]')).toBeNull()
    expect(document.activeElement).toBe(w.find('[data-item-id="44"] [data-testid="queue-item-meta"]').element)
  })

  it('Shift+Tab closes it and goes back to the handle', async () => {
    const w = await mountQueue({ attach: true })
    const handle = w.find('[data-item-id="42"] [data-testid="queue-item-handle"]')
    await handle.trigger('click')
    await until(() => document.activeElement?.getAttribute('role') === 'menuitem')

    expect(await tab(() => document.querySelector('[data-testid="queue-move-menu"]') === null
      && document.activeElement === handle.element, true)).toBe(true)

    expect(document.querySelector('[data-testid="queue-move-menu"]')).toBeNull()
    expect(document.activeElement).toBe(handle.element)
  })

  it('goes to the next request\'s handle when a read takes its request from the line while it is open', async () => {
    const w = await mountQueue({ attach: true })
    await w.find('[data-item-id="42"] [data-testid="queue-item-handle"]').trigger('click')
    await until(() => document.activeElement?.getAttribute('role') === 'menuitem')
    expect(document.activeElement?.getAttribute('role')).toBe('menuitem')

    line = line.filter(q => q.id !== 42)
    renumber()
    await rereadNow()
    await until(() => document.querySelector('[data-testid="queue-move-menu"]') === null
      && focusedOn('[data-item-id="43"] [data-testid="queue-item-handle"]'))

    expect(document.querySelector('[data-testid="queue-move-menu"]')).toBeNull()
    expect(document.activeElement).toBe(w.find('[data-item-id="43"] [data-testid="queue-item-handle"]').element)
  })

  it('Escape still closes it onto the handle', async () => {
    const w = await mountQueue({ attach: true })
    const handle = w.find('[data-item-id="42"] [data-testid="queue-item-handle"]')
    await handle.trigger('click')
    await until(() => document.activeElement?.getAttribute('role') === 'menuitem')

    document.activeElement!.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }))
    await until(() => document.querySelector('[data-testid="queue-move-menu"]') === null && document.activeElement === handle.element)
    await new Promise(resolve => setTimeout(resolve, 0))

    expect(document.querySelector('[data-testid="queue-move-menu"]')).toBeNull()
    expect(document.activeElement).toBe(handle.element)
  })
})

describe('ChatQueueSection: a subagent result waiting in line', () => {
  // The server lists no item for it, but its positions count it: here it waits first, in place 1.
  beforeEach(() => {
    line = [item(42, 'Compare these two configs', { position: 2 }), item(44, 'Then open a ticket', { position: 3 })]
  })

  it('numbers each request by the place it runs in, the result counted ahead of them', async () => {
    const w = await mountQueue()

    const marks = w.findAll('[data-item-id]').map(li => li.findAll('span').map(s => s.text()).find(t => /^\d/.test(t)))
    expect(marks).toEqual(['2Runs in position 2.', '3Runs in position 3.'])
  })

  it('folded, says the result runs next rather than the first request', async () => {
    localStorage.setItem('jclaw-chat-rail-sections', JSON.stringify({ queue: 'closed' }))
    const w = await mountQueue()

    expect(w.find('[data-testid="chat-rail-section-queue-summary"]').findAll('span').map(s => s.text())).toEqual([
      'Answering “Add the timeline as a table”',
      'Next: a result the agent was waiting for',
    ])
  })

  it('leaves a paused request unnumbered and numbers the next behind both', async () => {
    line = [item(42, 'Compare these two configs', { position: 2, paused: true }), item(44, 'Then open a ticket', { position: 3 })]
    const w = await mountQueue()

    const marks = w.findAll('[data-item-id]').map(li => li.findAll('span').map(s => s.text()).find(t => /^(\d|Paused)/.test(t)))
    expect(marks).toEqual(['Paused.', '2Runs in position 2.'])
  })

  it('numbers a request moved here before the server\'s next read by the place it moved to', async () => {
    let answer!: () => void
    override[`POST ${BASE}/44/move`] = () => new Promise((resolve) => {
      answer = () => resolve({ result: 'done' })
    })
    const w = await mountQueue()

    await button(w, 'Pause: Then open a ticket').trigger('keydown', { key: 'ArrowUp', altKey: true })
    await until(() => ids(w).join() === '44,42' && requests.length === 1)

    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['44', '42'])
    const marks = w.findAll('[data-item-id]').map(li => li.findAll('span').map(s => s.text()).find(t => /^\d/.test(t)))
    expect(marks).toEqual(['2Runs in position 2.', '3Runs in position 3.'])
    answer()
    await until(() => live() === 'Moved to position 1 of 2.')
  })
})

describe('ChatQueueSection: a running turn with no text', () => {
  it('describes it, folded and open, without quoting it as a request', async () => {
    running = { turn: 41, text: null, attachmentNames: [], startedAt: '2026-12-05T07:38:48Z' }
    localStorage.setItem('jclaw-chat-rail-sections', JSON.stringify({ queue: 'closed' }))
    const w = await mountQueue()

    expect(w.find('[data-testid="chat-rail-section-queue-summary"] span').text())
      .toBe('Answering a result the agent was waiting for')
    expect(w.find('[data-testid="queue-running"] p').text()).toBe('A result the agent was waiting for')
  })

  // fg-muted on the running item's blue tint measures 4.08:1 in the dark drawer, under 1.4.3's 4.5:1.
  it('says it in the primary text color, which holds 4.5:1 on the running item\'s tint', async () => {
    running = { turn: 41, text: null, attachmentNames: [], startedAt: '2026-12-05T07:38:48Z' }
    const w = await mountQueue()

    const said = w.find('[data-testid="queue-running"] p')
    expect(said.classes()).toContain('text-fg-primary')
    expect(said.classes()).not.toContain('text-fg-muted')
  })
})

describe('ChatQueueSection: a request that replies to a message', () => {
  // As QuotedReply.fold stores a Reply sent while a turn runs: the quote block first, the operator's words last.
  const reply = (words: string) => `[Replying to the agent]\n> Sure, here is the plan for the rollout\n> in two steps\n\n${words}`
  const QUOTE = 'Replying to the agent: Sure, here is the plan for the rollout in two steps'

  it('shows the operator\'s own words, the quote on a line under them, and names its controls and outcomes by those words', async () => {
    line = [item(45, reply('Ship the first step tonight')), item(46, reply('Hold the second step until Monday'))]
    renumber()
    const w = await mountQueue()

    expect(texts(w)).toEqual(['Ship the first step tonight', 'Hold the second step until Monday'])
    expect(w.findAll('[data-testid="queue-item-quote"]').map(q => q.text())).toEqual([QUOTE, QUOTE])
    for (const verb of ['Run now', 'Pause', 'Cancel', 'Reorder']) {
      expect(button(w, `${verb}: Ship the first step tonight`).exists()).toBe(true)
      expect(button(w, `${verb}: Hold the second step until Monday`).exists()).toBe(true)
    }

    await button(w, 'Pause: Ship the first step tonight').trigger('click')
    await until(() => live() === 'Paused “Ship the first step tonight”')
    expect(announced).toEqual(['Paused “Ship the first step tonight”'])
  })

  it('shows a quoted running request and a quoted next one by their own words, folded and open', async () => {
    localStorage.setItem('jclaw-chat-rail-sections', JSON.stringify({ queue: 'closed' }))
    running = { turn: 41, text: reply('Ship the first step tonight'), attachmentNames: [], startedAt: '2026-12-05T07:38:48Z' }
    line = [item(46, reply('Hold the second step until Monday'))]
    renumber()
    const w = await mountQueue()

    expect(w.find('[data-testid="chat-rail-section-queue-summary"]').findAll('span').map(s => s.text())).toEqual([
      'Answering “Ship the first step tonight”',
      'Next: Hold the second step until Monday',
    ])
    expect(w.find('[data-testid="queue-running"] [data-testid="queue-item-text"]').text()).toBe('Ship the first step tonight')
    expect(w.find('[data-testid="queue-running"] [data-testid="queue-item-quote"]').text()).toBe(QUOTE)
  })

  it('with no words of its own, is named by its first attachment and shows only the quote', async () => {
    line = [item(47, '[Replying to the agent]\n> The occupancy chart', { attachmentNames: ['chart.png'] })]
    renumber()
    const w = await mountQueue()

    expect(w.find('[data-item-id="47"] [data-testid="queue-item-text"]').exists()).toBe(false)
    expect(w.find('[data-item-id="47"] [data-testid="queue-item-quote"]').text())
      .toBe('Replying to the agent: The occupancy chart')
    expect(button(w, 'Pause: chart.png').exists()).toBe(true)
  })

  it('shows a running request sent with only a file by the file\'s name', async () => {
    running = { turn: 41, text: '', attachmentNames: ['floorplan.pdf'], startedAt: '2026-12-05T07:38:48Z' }
    const w = await mountQueue()

    expect(w.find('[data-testid="queue-running"] [data-testid="queue-item-text"]').text()).toBe('floorplan.pdf')
    expect(w.find('[data-testid="queue-running"] [data-testid="queue-item-quote"]').exists()).toBe(false)
  })

  it('leaves a request that only looks like a quote as it was typed', async () => {
    line = [item(48, '[Replying to the agent] is how a quote starts')]
    renumber()
    const w = await mountQueue()

    expect(texts(w)).toEqual(['[Replying to the agent] is how a quote starts'])
    expect(w.find('[data-testid="queue-item-quote"]').exists()).toBe(false)
  })
})

describe('ChatQueueSection: the sent time', () => {
  it('is a tab stop on a waiting and on a paused request, as only its tooltip gives the full time', async () => {
    const w = await mountQueue()

    expect(w.findAll('[data-testid="queue-item-meta"]').map(m => [m.element.tagName, m.attributes('tabindex'), m.text()]))
      .toEqual([['TIME', '0', expect.any(String)], ['SPAN', '0', 'Paused'], ['TIME', '0', expect.any(String)]])
  })

  const hoverTip = async (el: Element) => {
    el.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerType: 'mouse' }))
    await new Promise(resolve => setTimeout(resolve, 150))
    await settle()
    return [...document.querySelectorAll('[role="tooltip"]')].map(t => t.textContent?.trim())
  }

  // 07:39:05 UTC on 5 Dec is 3:39 pm in Kuala Lumpur and 2:39 am in New York: one browser zone cannot show both.
  it.each([
    ['Asia/Kuala_Lumpur', '3:39 pm', 'Sent Sat 5 Dec 2026 · 3:39:05 pm'],
    ['America/New_York', '2:39 am', 'Sent Sat 5 Dec 2026 · 2:39:05 am'],
  ])('shows it, and its tooltip the full time, in the zone Settings sets (%s)', async (setZone, compact, full) => {
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(new Date('2026-12-05T12:00:00Z'))
    zone = setZone
    const w = await mountQueue()
    const time = w.find('[data-item-id="44"] [data-testid="queue-item-meta"]')

    expect(time.text()).toBe(compact)
    expect(await hoverTip(time.element)).toEqual([full])
  })
})

describe('ChatQueueSection: its tooltips', () => {
  const described = (el: Element) => document.getElementById(el.getAttribute('aria-describedby') ?? '')?.textContent?.trim()
  const focusTip = async (el: Element) => {
    ;(el as HTMLElement).focus()
    await until(() => described(el) !== undefined)
  }

  // reka copies a tip's text into the span aria-describedby names once, as it opens, and that description outranks
  // aria-description, so a control that changes under focus would still be described by what it was.
  it('a focused Pause that turns into Resume is described by its new tip', async () => {
    const w = await mountQueue({ attach: true })
    const pause = button(w, 'Pause: Then open a JF ticket for…')
    await focusTip(pause.element)
    expect(described(pause.element)).toBe('Pause')

    await pause.trigger('click')
    await until(() => described(pause.element) === 'Resume')

    expect(pause.attributes('aria-label')).toBe('Resume: Then open a JF ticket for…')
    expect(described(pause.element)).toBe('Resume')
  })

  it('a focused Pause all that turns into Resume all is described by its new tip', async () => {
    const w = await mountQueue({ attach: true })
    const all = button(w, 'Pause all')
    await focusTip(all.element)

    await all.trigger('click')
    await until(() => described(all.element) === 'Resume all')

    expect(described(all.element)).toBe('Resume all')
  })

  it('a focused Run now, and its item\'s handle, say why they wait while it is being sent', async () => {
    let answer!: () => void
    override[`POST ${BASE}/44/run`] = () => new Promise((resolve) => {
      answer = () => resolve({ result: 'stopped' })
    })
    const w = await mountQueue({ attach: true })
    const run = button(w, 'Run now: Then open a JF ticket for…')
    await focusTip(run.element)
    expect(described(run.element)).toBe('Run now (stops the current reply)')

    await run.trigger('click')
    await vi.waitFor(() => expect(requests).toHaveLength(1))
    await until(() => described(run.element) === 'Run now (stops the current reply): it’s being sent now')

    expect(described(run.element)).toBe('Run now (stops the current reply): it’s being sent now')
    const handle = w.find('[data-item-id="44"] [data-testid="queue-item-handle"]').element
    await focusTip(handle)
    expect(described(handle)).toBe('Reorder: it’s being sent now')
    answer()
    await until(() => !w.find('[data-item-id="44"] [data-testid="queue-item-sending"]').exists())
  })

  /**
   * reka 2.11 closes a tip once the pointer over it also lies over another tooltip's trigger, so a tip covering its
   * neighbor's (the handle's over the item above, Run now's over the attachment chip) left under the pointer (1.4.13).
   * jsdom lays nothing out, so the trigger under the tip is what elementsFromPoint answers.
   */
  async function moveOverTip(text: string, under: Element) {
    const holder = [...document.querySelectorAll('[data-reka-popper-content-wrapper] *')]
      .find(el => [...el.childNodes].some(n => n.nodeType === Node.TEXT_NODE && n.textContent?.trim() === text))!
    Object.defineProperty(document, 'elementsFromPoint', { configurable: true, value: () => [holder, under] })
    onTestFinished(() => {
      delete (document as { elementsFromPoint?: unknown }).elementsFromPoint
    })
    holder.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerType: 'mouse', clientX: 5, clientY: 5 }))
    await settle()
  }
  const open = () => [...document.querySelectorAll('[role="tooltip"]')].map(t => t.textContent?.trim())

  it('Run now\'s tip stays open while the pointer moves over it above the attachment chip', async () => {
    const w = await mountQueue({ attach: true })
    await focusTip(button(w, 'Run now: Compare these two nginx configs and…').element)

    await moveOverTip('Run now (stops the current reply)', w.find('[data-item-id="42"] [data-testid="queue-item-attachments"]').element)

    expect(open()).toEqual(['Run now (stops the current reply)'])
  })

  it('the handle\'s tip stays open while the pointer moves over it above the sent time of the request before it', async () => {
    const w = await mountQueue({ attach: true })
    await focusTip(w.find('[data-item-id="44"] [data-testid="queue-item-handle"]').element)

    await moveOverTip('Drag to reorder, or click for Move', w.find('[data-item-id="43"] [data-testid="queue-item-meta"]').element)

    expect(open()).toEqual(['Drag to reorder, or click for Move'])
  })
})

describe('ChatQueueSection: a handle\'s tip when focus comes back to it (JF-823)', () => {
  const tips = () => [...document.querySelectorAll('[role="tooltip"]')].map(t => t.textContent?.trim())
  const handle = (w: Wrapper, id: number) => w.find(`[data-item-id="${id}"] [data-testid="queue-item-handle"]`).element as HTMLElement
  const firstMove = () => document.querySelector<HTMLElement>('[data-testid="queue-move-menu"] [role="menuitem"]')!
  let restoreFocusVisible: () => void
  beforeEach(() => {
    restoreFocusVisible = stubFocusVisible()
  })
  afterEach(() => restoreFocusVisible())

  async function press(key: string, landed?: () => boolean) {
    document.activeElement!.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true }))
    if (landed) await until(landed)
    else await settle()
  }
  async function tabTo(el: HTMLElement) {
    await press('Tab')
    el.focus()
    await until(() => el.hasAttribute('aria-describedby'))
  }

  it('a move picked with the pointer hands focus back to the handle with no tip open', async () => {
    const w = await mountQueue({ attach: true })
    clickWithPointer(handle(w, 44))
    await until(() => document.querySelector('[data-testid="queue-move-menu"] [role="menuitem"]')?.textContent?.trim() === 'Move to top')
    expect(firstMove().textContent?.trim()).toBe('Move to top')

    clickWithPointer(firstMove())
    await until(() => live() === 'Moved to position 1 of 3.' && focusedOn('[data-item-id="44"] [data-testid="queue-item-handle"]'))

    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['44', '42', '43'])
    expect(document.activeElement).toBe(handle(w, 44))
    expect(tips()).toEqual([])
  })

  it('a move picked from the keyboard hands focus back to the handle with its tip open', async () => {
    const w = await mountQueue({ attach: true })
    await tabTo(handle(w, 44))
    await press('Enter', () => document.activeElement === firstMove())
    expect(document.activeElement).toBe(firstMove())

    await press('Enter', () => live() === 'Moved to position 1 of 3.' && focusedOn('[data-item-id="44"] [data-testid="queue-item-handle"]')
      && tips().join() === 'Drag to reorder, or click for Move')

    expect(w.findAll('[data-item-id]').map(li => li.attributes('data-item-id'))).toEqual(['44', '42', '43'])
    expect(document.activeElement).toBe(handle(w, 44))
    expect(tips()).toEqual(['Drag to reorder, or click for Move'])
  })

  it('a request canceled with the pointer hands focus to the next one\'s handle with no tip open', async () => {
    const w = await mountQueue({ attach: true })

    clickWithPointer(button(w, 'Cancel: Draft a short apology for the…').element)
    await until(() => focusedOn('[data-item-id="44"] [data-testid="queue-item-handle"]'))

    expect(document.activeElement).toBe(handle(w, 44))
    expect(tips()).toEqual([])
  })

  it('a request canceled from the keyboard hands focus to the next one\'s handle with its tip open', async () => {
    const w = await mountQueue({ attach: true })
    const cancel = button(w, 'Cancel: Draft a short apology for the…').element as HTMLElement
    await tabTo(cancel)
    expect(tips()).toEqual(['Cancel'])

    await press('Enter')
    cancel.click()
    await until(() => focusedOn('[data-item-id="44"] [data-testid="queue-item-handle"]') && tips().join() === 'Drag to reorder, or click for Move')

    expect(document.activeElement).toBe(handle(w, 44))
    expect(tips()).toEqual(['Drag to reorder, or click for Move'])
  })
})

describe('ChatQueueSection: a focused control\'s tip through a rail scroll (JF-733, JF-1106)', () => {
  const HANDLE_TIP = 'Drag to reorder, or click for Move'
  const SENT_TIP = 'Sent Sat 5 Dec 2026 · 3:39:05 pm'
  const tips = () => [...document.querySelectorAll('[role="tooltip"]')].map(t => t.textContent?.trim())
  const described = (el: Element) => document.getElementById(el.getAttribute('aria-describedby') ?? '')?.textContent?.trim()
  const handle = (w: Wrapper, id: number) => w.find(`[data-item-id="${id}"] [data-testid="queue-item-handle"]`).element as HTMLElement
  const runNow = (w: Wrapper) => button(w, 'Run now: Then open a JF ticket for…').element as HTMLElement
  const sentTime = (w: Wrapper) => w.find('[data-item-id="44"] [data-testid="queue-item-meta"]').element as HTMLElement
  const column = () => document.querySelector<HTMLElement>('[data-testid="chat-rail-section-queue"]')!
  let restoreFocusVisible: () => void
  beforeEach(() => {
    restoreFocusVisible = stubFocusVisible()
  })
  afterEach(() => restoreFocusVisible())

  async function press(key: string, init: KeyboardEventInit = {}, landed?: () => boolean) {
    document.activeElement!.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true, ...init }))
    if (landed) await until(landed)
    else await settle()
  }
  async function tabTo(el: HTMLElement, init: KeyboardEventInit = {}) {
    await press('Tab', init)
    el.focus()
    await until(() => el.hasAttribute('aria-describedby'))
  }
  /** The rail's scroll as the browser dispatches it once the column moved; jsdom neither lays out nor scrolls. */
  async function scrollRail(landed?: () => boolean) {
    column().dispatchEvent(new Event('scroll'))
    if (landed) await until(landed)
    else await settle()
  }
  /** Places the column's box and the element's, as the browser would lay them out. */
  function layOut(el: Element, top: number) {
    vi.spyOn(column(), 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 100, 288, 400))
    vi.spyOn(el, 'getBoundingClientRect').mockReturnValue(new DOMRect(8, top, 24, 24))
  }

  it('a handle reached by Tab keeps its tip and description through the scroll that brings it into view', async () => {
    const w = await mountQueue({ attach: true })
    await tabTo(handle(w, 44))
    expect(tips()).toEqual([HANDLE_TIP])

    await scrollRail()

    expect(tips()).toEqual([HANDLE_TIP])
    expect(described(handle(w, 44))).toBe(HANDLE_TIP)
  })

  it('Run now reached by Tab keeps its tip through the scroll that brings it into view', async () => {
    const w = await mountQueue({ attach: true })
    await tabTo(runNow(w))

    await scrollRail()

    expect(tips()).toEqual(['Run now (stops the current reply)'])
    expect(described(runNow(w))).toBe('Run now (stops the current reply)')
  })

  it('keeps the tip of a handle the scroll leaves on the column\'s bottom edge, and closes it a pixel past', async () => {
    const w = await mountQueue({ attach: true })
    await tabTo(handle(w, 44))
    layOut(handle(w, 44), 476)

    await scrollRail()
    expect(tips()).toEqual([HANDLE_TIP])

    layOut(handle(w, 44), 477)
    await scrollRail(() => tips().length === 0)
    expect(tips()).toEqual([])
    expect(document.activeElement).toBe(handle(w, 44))
  })

  it('Escape closes a handle\'s kept tip, which stays shut through a later scroll until focus leaves and comes back', async () => {
    const w = await mountQueue({ attach: true })
    await tabTo(handle(w, 44))
    await scrollRail()
    expect(tips()).toEqual([HANDLE_TIP])

    await press('Escape', {}, () => tips().length === 0)
    expect(tips()).toEqual([])
    expect(handle(w, 44).getAttribute('aria-describedby')).toBeNull()
    expect(document.activeElement).toBe(handle(w, 44))

    await scrollRail()
    expect(tips()).toEqual([])

    await tabTo(w.find('[data-item-id="44"] [data-testid="queue-item-meta"]').element as HTMLElement)
    await tabTo(handle(w, 44), { shiftKey: true })
    expect(tips()).toEqual([HANDLE_TIP])
  })

  it('a wheel that scrolls the rail closes the focused handle\'s tip, and focus stays', async () => {
    const w = await mountQueue({ attach: true })
    await tabTo(handle(w, 44))
    await scrollRail()
    expect(tips()).toEqual([HANDLE_TIP])

    column().dispatchEvent(new WheelEvent('wheel', { bubbles: true, deltaY: 40 }))
    await scrollRail(() => tips().length === 0)

    expect(tips()).toEqual([])
    expect(document.activeElement).toBe(handle(w, 44))
  })

  it('a wheel that scrolls the rail closes a focused Run now\'s tip, and focus stays', async () => {
    const w = await mountQueue({ attach: true })
    await tabTo(runNow(w))
    await scrollRail()
    expect(tips()).toEqual(['Run now (stops the current reply)'])

    column().dispatchEvent(new WheelEvent('wheel', { bubbles: true, deltaY: 40 }))
    await scrollRail(() => tips().length === 0)

    expect(tips()).toEqual([])
    expect(document.activeElement).toBe(runNow(w))
  })

  it('a touch that scrolls the rail closes a focused Run now\'s tip', async () => {
    const w = await mountQueue({ attach: true })
    await tabTo(runNow(w))

    w.find('[data-item-id="44"] [data-testid="queue-item-text"]').element
      .dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, pointerType: 'touch' }))
    await scrollRail(() => tips().length === 0)

    expect(tips()).toEqual([])
  })

  it.each(['PageUp', 'PageDown', 'ArrowUp', 'ArrowDown', 'Home', 'End', ' '])('%j scrolling the rail with a focused sent time left in view keeps its tip', async (key) => {
    zone = 'Asia/Kuala_Lumpur'
    const w = await mountQueue({ attach: true })
    await tabTo(sentTime(w))
    layOut(sentTime(w), 300)

    await press(key)
    await scrollRail()

    expect(tips()).toEqual([SENT_TIP])
    expect(described(sentTime(w))).toBe(SENT_TIP)
    expect(document.activeElement).toBe(sentTime(w))
  })

  // Space presses a button rather than scrolling, so Run now's list and the handle's leave it out.
  it.each(['PageUp', 'PageDown', 'ArrowUp', 'ArrowDown', 'Home', 'End'])('%s scrolling the rail with a focused Run now left in view keeps its tip', async (key) => {
    const w = await mountQueue({ attach: true })
    await tabTo(runNow(w))
    layOut(runNow(w), 300)

    await press(key)
    await scrollRail()

    expect(tips()).toEqual(['Run now (stops the current reply)'])
    expect(described(runNow(w))).toBe('Run now (stops the current reply)')
  })

  // ArrowDown on a handle opens its Move menu rather than scrolling.
  it.each(['PageUp', 'PageDown', 'ArrowUp', 'Home', 'End'])('%s scrolling the rail with a focused handle left in view keeps its tip', async (key) => {
    const w = await mountQueue({ attach: true })
    await tabTo(handle(w, 44))
    layOut(handle(w, 44), 300)

    await press(key)
    await scrollRail()

    expect(tips()).toEqual([HANDLE_TIP])
    expect(described(handle(w, 44))).toBe(HANDLE_TIP)
  })

  it.each([
    { key: 'PageDown', top: 100, kept: true },
    { key: 'PageDown', top: 99, kept: false },
    { key: 'PageUp', top: 476, kept: true },
    { key: 'PageUp', top: 477, kept: false },
  ])('$key leaving a focused Run now at top $top of the rail\'s 100 to 500 keeps its tip: $kept', async ({ key, top, kept }) => {
    const w = await mountQueue({ attach: true })
    await tabTo(runNow(w))
    layOut(runNow(w), top)

    await press(key)
    await scrollRail(kept ? undefined : () => tips().length === 0)

    expect(tips()).toEqual(kept ? ['Run now (stops the current reply)'] : [])
    expect(document.activeElement).toBe(runNow(w))
  })

  it('Escape closes a tip a scroll key kept, which stays shut through the next key\'s scroll', async () => {
    const w = await mountQueue({ attach: true })
    await tabTo(runNow(w))
    layOut(runNow(w), 300)
    await press('PageDown')
    await scrollRail()
    expect(tips()).toEqual(['Run now (stops the current reply)'])

    await press('Escape', {}, () => tips().length === 0)
    expect(tips()).toEqual([])
    expect(runNow(w).getAttribute('aria-describedby')).toBeNull()
    expect(document.activeElement).toBe(runNow(w))

    await press('PageDown')
    await scrollRail()
    expect(tips()).toEqual([])
  })

  it('a wheel after a scroll key closes a focused Run now\'s tip on the scroll it makes', async () => {
    const w = await mountQueue({ attach: true })
    await tabTo(runNow(w))
    layOut(runNow(w), 300)
    await press('PageDown')
    await scrollRail()
    expect(tips()).toEqual(['Run now (stops the current reply)'])

    column().dispatchEvent(new WheelEvent('wheel', { bubbles: true, deltaY: 40 }))
    await scrollRail(() => tips().length === 0)

    expect(tips()).toEqual([])
    expect(document.activeElement).toBe(runNow(w))
  })

  it('a touch on the rail closes a focused Run now\'s tip on the scroll it makes', async () => {
    const w = await mountQueue({ attach: true })
    await tabTo(runNow(w))
    layOut(runNow(w), 300)

    column().dispatchEvent(new TouchEvent('touchstart', { bubbles: true }))
    await scrollRail(() => tips().length === 0)

    expect(tips()).toEqual([])
    expect(document.activeElement).toBe(runNow(w))
  })

  it('a pointer press on the rail\'s scrollbar closes a focused Run now\'s tip on the scroll it makes', async () => {
    const w = await mountQueue({ attach: true })
    await tabTo(runNow(w))
    layOut(runNow(w), 300)

    column().dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, pointerType: 'mouse' }))
    await scrollRail(() => tips().length === 0)

    expect(tips()).toEqual([])
    expect(document.activeElement).toBe(runNow(w))
  })

  it('ArrowDown on a focused handle still opens its Move menu on its first move, and the arrows still move through it', async () => {
    const w = await mountQueue({ attach: true })
    await tabTo(handle(w, 44))
    expect(tips()).toEqual([HANDLE_TIP])
    const current = () => document.activeElement?.textContent?.replace(/\s+/g, ' ').trim()

    await press('ArrowDown', {}, () => current() === 'Move to top' && tips().length === 0)
    expect(document.querySelector('[data-testid="queue-move-menu"]')).not.toBeNull()
    expect(current()).toBe('Move to top')
    expect(tips()).toEqual([])

    await press('ArrowDown', {}, () => current() === 'Move up Alt+↑')
    expect(current()).toBe('Move up Alt+↑')

    await press('ArrowUp', {}, () => current() === 'Move to top')
    expect(current()).toBe('Move to top')
  })

  it('a handle\'s tip the pointer opened closes when the rail scrolls', async () => {
    const w = await mountQueue({ attach: true })
    handle(w, 44).dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerType: 'mouse' }))
    await vi.waitFor(() => expect(tips()).toEqual([HANDLE_TIP]))

    await scrollRail(() => tips().length === 0)

    expect(tips()).toEqual([])
  })

  it.each([
    { name: 'Shift', key: 'Shift' },
    { name: 'Ctrl+C', key: 'c', ctrlKey: true },
  ])('a key that scrolls nothing, $name, leaves a focused Run now\'s tip open through a later scroll that keeps it in view', async ({ key, ctrlKey }) => {
    const w = await mountQueue({ attach: true })
    await tabTo(runNow(w))
    layOut(runNow(w), 300)

    await press(key, { ctrlKey })
    await scrollRail()

    expect(tips()).toEqual(['Run now (stops the current reply)'])
    expect(described(runNow(w))).toBe('Run now (stops the current reply)')
  })

  it('a handle the pointer opened loses its tip to a rail scroll while focus sits on Run now', async () => {
    const w = await mountQueue({ attach: true })
    await tabTo(runNow(w))
    handle(w, 44).dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerType: 'mouse' }))
    await vi.waitFor(() => expect(tips()).toEqual([HANDLE_TIP]))

    await scrollRail(() => tips().length === 0)

    expect(tips()).toEqual([])
    expect(document.activeElement).toBe(runNow(w))
  })

  it('a handle a script focused after a pointer press loses the tip the pointer then opened to a rail scroll', async () => {
    const w = await mountQueue({ attach: true })
    w.find('[data-item-id="44"] [data-testid="queue-item-text"]').element
      .dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, pointerType: 'mouse' }))
    handle(w, 44).focus()
    await settle()
    expect(tips()).toEqual([])
    handle(w, 44).dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerType: 'mouse' }))
    await vi.waitFor(() => expect(tips()).toEqual([HANDLE_TIP]))

    await scrollRail(() => tips().length === 0)

    expect(tips()).toEqual([])
    expect(document.activeElement).toBe(handle(w, 44))
  })
})

describe('ChatQueueSection: its clock', () => {
  /** Each Intl.DateTimeFormat made while `act` runs: a list redrawn each second makes 2 to 4 per item. */
  async function formattersMadeWhile(act: () => Promise<void>) {
    const Real = Intl.DateTimeFormat
    let made = 0
    const Counting = function (this: unknown, ...args: ConstructorParameters<typeof Intl.DateTimeFormat>) {
      made++
      return new Real(...args)
    } as unknown as typeof Intl.DateTimeFormat
    Object.assign(Counting, Real)
    Intl.DateTimeFormat = Counting
    try {
      await act()
    }
    finally {
      Intl.DateTimeFormat = Real
    }
    return made
  }

  it('counts the running request\'s time each second without formatting the sent times again', async () => {
    vi.useFakeTimers({ toFake: ['Date', 'setInterval', 'clearInterval'] })
    vi.setSystemTime(new Date('2026-12-05T07:39:05Z'))
    running = { turn: 41, text: 'Add the timeline as a table', attachmentNames: [], startedAt: '2026-12-05T07:38:48Z' }
    const w = await mountQueue()
    const elapsed = () => w.find('[data-testid="queue-running"] .tabular-nums').text()
    expect(elapsed()).toBe('0:17')

    const made = await formattersMadeWhile(async () => {
      vi.advanceTimersByTime(5000)
      await settle()
    })

    expect(elapsed()).toBe('0:22')
    expect(made).toBe(0)
  })

  it('keeps no clock by the second while nothing runs, so it formats nothing within the minute', async () => {
    vi.useFakeTimers({ toFake: ['Date', 'setInterval', 'clearInterval'] })
    vi.setSystemTime(new Date('2026-12-05T07:39:05Z'))
    running = null
    await mountQueue()

    const made = await formattersMadeWhile(async () => {
      vi.advanceTimersByTime(5000)
      await settle()
    })

    expect(made).toBe(0)
  })

  it('moves a sent time from the clock to the date once the day turns', async () => {
    vi.useFakeTimers({ toFake: ['Date', 'setInterval', 'clearInterval'] })
    vi.setSystemTime(new Date('2026-12-05T15:59:00Z'))
    running = null
    zone = 'Asia/Singapore'
    const w = await mountQueue()
    const time = () => w.find('[data-item-id="44"] [data-testid="queue-item-meta"]').text()
    expect(time()).toBe('3:39 pm')

    vi.advanceTimersByTime(120_000)
    await settle()

    expect(time()).toBe('5 Dec, 3:39 pm')
  })
})

describe('queuedStatus', () => {
  it('says the first place to run is next and counts every other one in English ordinals, the teens included', () => {
    expect([1, 2, 3, 4, 10, 11, 12, 13, 14, 20, 21, 22, 23, 24].map(queuedStatus)).toEqual([
      'Queued · next', 'Queued · 2nd', 'Queued · 3rd', 'Queued · 4th', 'Queued · 10th', 'Queued · 11th', 'Queued · 12th',
      'Queued · 13th', 'Queued · 14th', 'Queued · 20th', 'Queued · 21st', 'Queued · 22nd', 'Queued · 23rd', 'Queued · 24th',
    ])
  })
})

describe('queueWriteFailure', () => {
  const details = (status: number | null, code: string | null = null, message = '') =>
    ({ status, code, message, template: null, field: null })

  it('offers Retry only where a second try can succeed', () => {
    expect(queueWriteFailure(details(null), 'pause')).toEqual({ reason: 'JClaw didn’t answer', retry: true, gone: false })
    expect(queueWriteFailure(details(500), 'pause')).toEqual({ reason: 'JClaw couldn’t save it', retry: true, gone: false })
    expect(queueWriteFailure(details(503), 'run')).toEqual({ reason: 'JClaw couldn’t save it', retry: true, gone: false })
    expect(queueWriteFailure(details(409, 'queue_item_gone'), 'cancel'))
      .toEqual({ reason: 'it’s no longer waiting: it already ran or was canceled', retry: false, gone: true })
    expect(queueWriteFailure(details(404), 'resume'))
      .toEqual({ reason: 'it’s no longer waiting: it already ran or was canceled', retry: false, gone: true })
    expect(queueWriteFailure(details(409, 'queue_line_changed'), 'move'))
      .toEqual({ reason: 'the line kept changing', retry: false, gone: false })
    expect(queueWriteFailure(details(400, 'invalid_request', 'A telegram conversation’s waiting messages are its senders’.'), 'pause'))
      .toEqual({ reason: 'a telegram conversation’s waiting messages are its senders’', retry: false, gone: false })
  })
})
