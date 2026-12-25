import { describe, it, expect, afterEach, beforeEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { readBody, setResponseStatus, type H3Event } from 'h3'
import { computed, defineComponent, h, ref } from 'vue'
import { TooltipProvider } from 'reka-ui'
import ChatQueueSection from '~/components/chat/queue/ChatQueueSection.vue'
import { useConfirm } from '~/composables/useConfirm'
import { useChatQueueActions } from '~/composables/useChatQueueActions'
import type {
  AnsweredRequestView,
  ConversationQueueStatus,
  InterruptedRequestView,
  QueuedMessageView,
} from '~/composables/useChatQueue'
import { until } from './until'

/**
 * The Queue section's Always interrupt, answered requests and Interrupted subpanel (JF-689) against a fake of the
 * server: each write goes to the route the server serves, and the reread after it brings the queue back through GET.
 */
const CONVO = 7
const BASE = `/api/conversations/${CONVO}/queue`

interface Request { method: string, path: string, body: unknown }
let requests: Request[]
let announced: string[]
let line: QueuedMessageView[]
let interrupted: InterruptedRequestView[]
let answered: AnsweredRequestView[]
let alwaysInterrupt: boolean
/** Per route, an answer that overrides the fake's own: a refusal. */
let override: Record<string, (event: H3Event) => unknown>
let unregister: Array<() => void> = []

function stopped(id: number, text: string, interruptedFor: string | null = null): InterruptedRequestView {
  return { id, text, attachmentNames: [], interruptedFor, interruptedAt: '2026-12-05T07:38:48Z', markerMessageId: null }
}

function done(id: number, text: string, answeredAt = '2026-12-05T07:31:10Z'): AnsweredRequestView {
  return { id, text, attachmentNames: [], answeredAt }
}

function waiting(id: number, text: string): QueuedMessageView {
  return { id, text, attachmentNames: [], position: line.length + 1, paused: false, queuedAt: '2026-12-05T07:39:05Z' }
}

function status(): ConversationQueueStatus {
  return { busy: false, queueSize: line.length, stoppable: false, stopDropsQueue: false, pending: line, clears: 0,
    running: null, limit: 20, channel: 'web', alwaysInterrupt, answered, answeredClearsInMs: null, interrupted }
}

function serve(path: string, method: 'POST' | 'DELETE', act: (body: unknown) => unknown) {
  unregister.push(registerEndpoint(path, {
    method,
    handler: async (event: H3Event) => {
      const body = method === 'POST' ? await readBody(event) : undefined
      requests.push({ method, path: event.path.replace(/^\/_/, ''), body })
      const refused = override[`${method} ${path}`]
      return refused ? refused(event) : act(body)
    },
  }))
}

function refuse(event: H3Event, status: number, code: string, message: string) {
  setResponseStatus(event, status)
  return { type: 'error', code, message }
}

function serveQueue() {
  unregister.push(registerEndpoint(BASE, () => status()))
  serve(`${BASE}/always-interrupt`, 'POST', (body) => {
    alwaysInterrupt = (body as { on: boolean }).on
    return { alwaysInterrupt }
  })
  serve(`${BASE}/answered`, 'DELETE', () => {
    const changed = answered.length
    answered = []
    return { changed }
  })
  // One registration per URL: Clear's DELETE and nothing else lives on it.
  serve(`${BASE}/interrupted`, 'DELETE', () => {
    const changed = interrupted.length
    interrupted = []
    return { changed }
  })
  for (const entry of [...interrupted]) {
    serve(`${BASE}/interrupted/${entry.id}/requeue`, 'POST', () => {
      interrupted = interrupted.filter(e => e.id !== entry.id)
      line = [...line, waiting(1000 + entry.id, entry.text)]
      return { result: 'queued' }
    })
    serve(`${BASE}/interrupted/${entry.id}`, 'DELETE', () => {
      interrupted = interrupted.filter(e => e.id !== entry.id)
      return { result: 'done' }
    })
  }
}

/** Holds the section's actions as the chat page does, over the queue its reread brings back. */
const Host = defineComponent({
  setup() {
    const shown = ref<ConversationQueueStatus>(status())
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
      running: null,
      limit: 20,
      timezone: 'UTC',
      answered: shown.value.answered ?? [],
      interrupted: shown.value.interrupted ?? [],
    }))
  },
})

async function settle() {
  for (let i = 0; i < 20; i++) await flushPromises()
}

async function mountQueue(attach = false) {
  serveQueue()
  const wrapper = await mountSuspended(Host, attach ? { attachTo: document.body } : {})
  await settle()
  return wrapper
}

type Wrapper = Awaited<ReturnType<typeof mountQueue>>
const button = (w: Wrapper, name: string) => {
  const found = w.findAll('button').find(b => b.attributes('aria-label') === name || b.text() === name)
  if (!found) throw new Error(`no button named ${name}`)
  return found
}
const checkbox = (w: Wrapper) => w.find<HTMLInputElement>('[data-testid="queue-always-interrupt"]')
const listed = (w: Wrapper) => w.findAll('[data-entry-id]').map(li =>
  `${li.find('[data-testid="queue-interrupted-text"]').text()} | ${li.find('[data-testid="queue-interrupted-reason"]').text()}`)
const live = () => announced.at(-1)
const focusedOn = (selector: string) => document.activeElement?.matches(selector) === true
const textOf = (w: Wrapper, selector: string) => {
  const found = w.find(selector)
  return found.exists() ? found.text() : null
}

beforeEach(() => {
  localStorage.clear()
  requests = []
  announced = []
  line = []
  interrupted = []
  answered = []
  alwaysInterrupt = false
  override = {}
})

afterEach(() => {
  unregister.forEach(off => off())
  unregister = []
  vi.restoreAllMocks()
  vi.useRealTimers()
  const { _state, _resolve } = useConfirm()
  if (_state.open) _resolve(false)
})

describe('Queue section — Always interrupt (M1-11)', () => {
  it('shows the conversation\'s setting, and ticking it turns it on for every tab through the server', async () => {
    const w = await mountQueue()
    expect(checkbox(w).element.checked).toBe(false)

    await checkbox(w).setValue(true)
    await until(() => live() === 'Always interrupt is on: each message you send stops the reply and runs at once.')

    expect(requests).toEqual([{ method: 'POST', path: `${BASE}/always-interrupt`, body: { on: true } }])
    expect(checkbox(w).element.checked).toBe(true)
    expect(live()).toBe('Always interrupt is on: each message you send stops the reply and runs at once.')
  })

  it('unticking it turns it off', async () => {
    alwaysInterrupt = true
    const w = await mountQueue()
    expect(checkbox(w).element.checked).toBe(true)

    await checkbox(w).setValue(false)
    await until(() => live() === 'Always interrupt is off: each message you send waits its turn.')

    expect(requests).toEqual([{ method: 'POST', path: `${BASE}/always-interrupt`, body: { on: false } }])
    expect(checkbox(w).element.checked).toBe(false)
    expect(live()).toBe('Always interrupt is off: each message you send waits its turn.')
  })

  it('goes back to what the server holds when the write fails, says so and offers Retry', async () => {
    const w = await mountQueue()
    override[`POST ${BASE}/always-interrupt`] = event => refuse(event, 500, 'internal_error', 'Boom.')

    await checkbox(w).setValue(true)
    await until(() => live() === 'Couldn’t turn Always interrupt on: JClaw couldn’t save it. Nothing changed.')

    expect(checkbox(w).element.checked).toBe(false)
    expect(w.find('[data-testid="queue-bulk-note"]').text())
      .toBe('Couldn’t turn Always interrupt on: JClaw couldn’t save it. Nothing changed. Retry')
    expect(live()).toBe('Couldn’t turn Always interrupt on: JClaw couldn’t save it. Nothing changed.')

    override = {}
    await w.find('[data-testid="queue-bulk-retry"]').trigger('click')
    await until(() => live() === 'Always interrupt is on: each message you send stops the reply and runs at once.')
    expect(checkbox(w).element.checked).toBe(true)
    expect(w.find('[data-testid="queue-bulk-note"]').exists()).toBe(false)
  })
})

describe('Queue section — answered requests (M1-17, M1-18)', () => {
  it('lists them grayed out after the line, newest first, under their count', async () => {
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(new Date('2026-12-05T12:00:00Z'))
    line = [waiting(51, 'Then open a ticket')]
    answered = [done(39, 'Summarize last night’s webhook failures'), done(38, 'Which guest messages arrived?', '2026-12-05T07:21:40Z')]
    const w = await mountQueue()

    const rows = w.findAll('[data-testid="queue-answered"]')
    expect(rows.map(r => r.find('p').text())).toEqual(['Answered: Summarize last night’s webhook failures',
      'Answered: Which guest messages arrived?'])
    expect(rows.map(r => r.find('time').text())).toEqual(['7:31 am', '7:21 am'])
    expect(rows[0]!.find('p').classes()).toContain('line-through')
    expect(w.text()).toContain('Answered · 2')
  })

  it('takes the empty line\'s note away while any are shown', async () => {
    answered = [done(39, 'Summarize')]
    const w = await mountQueue()

    expect(w.find('[data-testid="queue-empty"]').exists()).toBe(false)
    expect(w.findAll('[data-testid="queue-answered"]')).toHaveLength(1)
  })

  it('Remove answered clears them without asking (D8)', async () => {
    answered = [done(39, 'Summarize'), done(38, 'Which guests')]
    const w = await mountQueue()

    await w.find('[data-testid="queue-remove-answered"]').trigger('click')
    await until(() => w.findAll('[data-testid="queue-answered"]').length === 0)

    expect(useConfirm()._state.open).toBe(false)
    expect(requests).toEqual([{ method: 'DELETE', path: `${BASE}/answered`, body: undefined }])
    expect(w.findAll('[data-testid="queue-answered"]')).toHaveLength(0)
    expect(w.find('[data-testid="queue-empty"]').exists()).toBe(true)
    expect(live()).toBe('Removed 2 answered requests.')
  })

  /** The note's place in the panel: under the Answered group's label, or in the header's notice. */
  const notePlace = (w: Wrapper) => {
    const note = w.find('[data-testid="queue-bulk-note"]').element
    return note.closest('ol') ? note.closest('li')!.previousElementSibling!.textContent!.trim() : 'header'
  }

  it('says a failed Remove answered under its button and offers Retry', async () => {
    answered = [done(39, 'Summarize'), done(38, 'Which guests')]
    override[`DELETE ${BASE}/answered`] = event => refuse(event, 500, 'internal_error', 'Down.')
    const w = await mountQueue()

    await w.find('[data-testid="queue-remove-answered"]').trigger('click')
    await until(() => live() === 'Couldn’t remove them: JClaw couldn’t save them. Nothing changed.')

    expect(w.find('[data-testid="queue-bulk-note"]').text())
      .toBe('Couldn’t remove them: JClaw couldn’t save them. Nothing changed. Retry')
    expect(notePlace(w)).toBe('Answered · 2 Remove answered')
    expect(w.findAll('[data-testid="queue-answered"]')).toHaveLength(2)
    expect(live()).toBe('Couldn’t remove them: JClaw couldn’t save them. Nothing changed.')
    override = {}
    await w.find('[data-testid="queue-bulk-retry"]').trigger('click')
    await until(() => w.findAll('[data-testid="queue-answered"]').length === 0)
    expect(w.findAll('[data-testid="queue-answered"]')).toHaveLength(0)
    expect(w.find('[data-testid="queue-bulk-note"]').exists()).toBe(false)
  })

  it('says a failed Remove answered in the header once the requests it concerns have gone', async () => {
    answered = [done(39, 'Summarize')]
    override[`DELETE ${BASE}/answered`] = (event) => {
      answered = []
      return refuse(event, 500, 'internal_error', 'Down.')
    }
    const w = await mountQueue()

    await w.find('[data-testid="queue-remove-answered"]').trigger('click')
    await until(() => w.findAll('[data-testid="queue-answered"]').length === 0)

    expect(w.findAll('[data-testid="queue-answered"]')).toHaveLength(0)
    expect(notePlace(w)).toBe('header')
    expect(w.find('[data-testid="queue-bulk-note"]').text())
      .toBe('Couldn’t remove them: JClaw couldn’t save them. Nothing changed. Retry')
  })
})

describe('Queue section — Interrupted (M1-19, M1-20, M1-69)', () => {
  it('lists each with what it was interrupted for, or Stopped for a plain Stop', async () => {
    interrupted = [stopped(41, 'Rewrite the incident note in a less technical tone for the owners',
      'Add the timeline as a table and keep it short'), stopped(40, 'Check the hook')]
    const w = await mountQueue()

    expect(listed(w)).toEqual([
      'Rewrite the incident note in a less technical tone for the owners | Interrupted for “Add the timeline as a…”',
      'Check the hook | Stopped',
    ])
    expect(w.find('[data-testid="queue-interrupted-toggle"]').text()).toBe('Interrupted 2')
  })

  it('lists a stopped included side answer by the line naming its side, as M1 draws it (JF-692)', async () => {
    interrupted = [stopped(61, 'From side conversation “Find which certbot hook reloads nginx”:\n\nOnly the deploy hook reloads nginx.')]
    const w = await mountQueue()

    expect(listed(w)).toEqual(['From side conversation “Find which certbot hook reloads nginx” | Stopped'])
    expect(button(w, 'Queue again: From side conversation ‘Find which certbot…’').exists()).toBe(true)
  })

  it('says a request was interrupted for an included answer by its side\'s first words, in closed quote marks (JF-692)', async () => {
    interrupted = [stopped(62, 'Rewrite the note',
      'From side conversation “Find which certbot hook reloads nginx”:\n\nOnly the deploy hook reloads nginx.')]
    const w = await mountQueue()

    expect(listed(w)).toEqual(['Rewrite the note | Interrupted for “From side conversation ‘Find which…’”'])
  })

  it('shows no Interrupted subpanel while none is listed', async () => {
    const w = await mountQueue()

    expect(w.find('[data-testid="queue-interrupted-toggle"]').exists()).toBe(false)
  })

  it('Queue again puts it back at the end of the line and takes it off the list', async () => {
    line = [waiting(51, 'Compare these two configs')]
    interrupted = [stopped(41, 'Rewrite the note', 'Add the timeline')]
    const w = await mountQueue()

    await button(w, 'Queue again: Rewrite the note').trigger('click')
    await until(() => listed(w).length === 0)

    expect(requests).toEqual([{ method: 'POST', path: `${BASE}/interrupted/41/requeue`, body: undefined }])
    expect(listed(w)).toEqual([])
    expect(w.findAll('[data-item-id]').map(li => li.find('p').text())).toEqual(['Compare these two configs', 'Rewrite the note'])
    expect(live()).toBe('Queued “Rewrite the note” again, at the end of the line')
  })

  it('says on the item why a Queue again was refused at the limit, offers no Retry, and keeps it listed (M1-69)', async () => {
    interrupted = [stopped(41, 'Rewrite the note')]
    override[`POST ${BASE}/interrupted/41/requeue`] = event => refuse(event, 409, 'queue_full', '20 messages are waiting.')
    const w = await mountQueue()

    await button(w, 'Queue again: Rewrite the note').trigger('click')
    await until(() => live() === 'Couldn’t queue “Rewrite the note” again: 20 messages are waiting. Cancel or run one first')

    expect(w.find('[data-testid="queue-interrupted-item-note"]').text())
      .toBe('Couldn’t queue it again: 20 messages are waiting. Cancel or run one first.')
    expect(w.find('[data-testid="queue-interrupted-item-retry"]').exists()).toBe(false)
    expect(listed(w)).toEqual(['Rewrite the note | Stopped'])
    expect(live()).toBe('Couldn’t queue “Rewrite the note” again: 20 messages are waiting. Cancel or run one first')
  })

  it('says on the item which file kept a Queue again from going, offers no Retry, and keeps it listed', async () => {
    interrupted = [stopped(41, 'Rewrite the note')]
    override[`POST ${BASE}/interrupted/41/requeue`] = event =>
      refuse(event, 422, 'queue_file_missing', 'Its file “notes.txt” can no longer be found.')
    const w = await mountQueue()

    await button(w, 'Queue again: Rewrite the note').trigger('click')
    await until(() => live() === 'Couldn’t queue “Rewrite the note” again: its file “notes.txt” can no longer be found')

    expect(w.find('[data-testid="queue-interrupted-item-note"]').text())
      .toBe('Couldn’t queue it again: its file “notes.txt” can no longer be found. Nothing changed.')
    expect(w.find('[data-testid="queue-interrupted-item-retry"]').exists()).toBe(false)
    expect(w.find('[data-testid="queue-interrupted-note"]').exists()).toBe(false)
    expect(listed(w)).toEqual(['Rewrite the note | Stopped'])
    expect(live()).toBe('Couldn’t queue “Rewrite the note” again: its file “notes.txt” can no longer be found')
  })

  it('offers Retry on a Queue again JClaw never answered', async () => {
    interrupted = [stopped(41, 'Rewrite the note')]
    override[`POST ${BASE}/interrupted/41/requeue`] = event => refuse(event, 503, 'unavailable', 'Down.')
    const w = await mountQueue()

    await button(w, 'Queue again: Rewrite the note').trigger('click')
    await until(() => textOf(w, '[data-testid="queue-interrupted-item-note"]')
      === 'Couldn’t queue it again: JClaw couldn’t save it. Nothing changed. Retry')

    expect(w.find('[data-testid="queue-interrupted-item-note"]').text())
      .toBe('Couldn’t queue it again: JClaw couldn’t save it. Nothing changed. Retry')
    override = {}
    await w.find('[data-testid="queue-interrupted-item-retry"]').trigger('click')
    await until(() => listed(w).length === 0)
    expect(listed(w)).toEqual([])
  })

  /** The server's answer once another tab has queued {@code id} again or dismissed it: gone from its list too. */
  function takenByAnotherTab(id: number) {
    return (event: H3Event) => {
      interrupted = interrupted.filter(e => e.id !== id)
      return refuse(event, 409, 'queue_item_gone', 'It\'s no longer listed: it was queued again or dismissed.')
    }
  }

  it('Dismiss takes it off, and one another tab already took is said under the header', async () => {
    interrupted = [stopped(41, 'Rewrite the note'), stopped(40, 'Check the hook'), stopped(39, 'Count the retries')]
    override[`DELETE ${BASE}/interrupted/40`] = takenByAnotherTab(40)
    const w = await mountQueue()

    await button(w, 'Dismiss: Rewrite the note').trigger('click')
    await until(() => listed(w).length === 2)
    expect(requests.at(-1)).toEqual({ method: 'DELETE', path: `${BASE}/interrupted/41`, body: undefined })
    expect(listed(w)).toEqual(['Check the hook | Stopped', 'Count the retries | Stopped'])
    expect(live()).toBe('Dismissed “Rewrite the note”')

    await button(w, 'Dismiss: Check the hook').trigger('click')
    await until(() => listed(w).length === 1)
    expect(listed(w)).toEqual(['Count the retries | Stopped'])
    expect(w.find('[data-testid="queue-interrupted-note"]').text()).toBe(
      'Couldn’t dismiss “Check the hook”: it’s no longer listed: it was queued again or dismissed. Nothing changed.')
  })

  it('a Queue again on the last one, which another tab took, still says why once the subpanel has gone', async () => {
    interrupted = [stopped(41, 'Rewrite the note')]
    override[`POST ${BASE}/interrupted/41/requeue`] = takenByAnotherTab(41)
    const w = await mountQueue()

    await button(w, 'Queue again: Rewrite the note').trigger('click')
    await until(() => !w.find('[data-testid="queue-interrupted-toggle"]').exists())

    expect(w.find('[data-testid="queue-interrupted-toggle"]').exists()).toBe(false)
    expect(w.find('[data-testid="queue-interrupted-note"]').text()).toBe(
      'Couldn’t queue “Rewrite the note” again: it’s no longer listed: it was queued again or dismissed. Nothing changed.')
    expect(live()).toBe(
      'Couldn’t queue “Rewrite the note” again: it’s no longer listed: it was queued again or dismissed')
  })

  it('Clear dismisses one listed without asking', async () => {
    interrupted = [stopped(41, 'Rewrite the note')]
    const w = await mountQueue()

    await button(w, 'Clear interrupted requests').trigger('click')
    await until(() => !w.find('[data-testid="queue-interrupted-toggle"]').exists())

    expect(useConfirm()._state.open).toBe(false)
    expect(requests).toEqual([{ method: 'DELETE', path: `${BASE}/interrupted`, body: undefined }])
    expect(w.find('[data-testid="queue-interrupted-toggle"]').exists()).toBe(false)
    expect(live()).toBe('Dismissed 1 interrupted request.')
  })

  it('Clear asks first when two or more are listed, and dismisses them once confirmed', async () => {
    interrupted = [stopped(41, 'Rewrite the note'), stopped(40, 'Check the hook')]
    const w = await mountQueue()

    await button(w, 'Clear interrupted requests').trigger('click')
    await vi.waitFor(() => expect(useConfirm()._state.open).toBe(true))
    expect([useConfirm()._state.title, useConfirm()._state.message, useConfirm()._state.confirmText])
      .toEqual(['Clear interrupted', 'Dismiss 2 interrupted requests? They won’t run.', 'Clear'])
    expect(requests).toEqual([])
    useConfirm()._resolve(true)
    await until(() => live() === 'Dismissed 2 interrupted requests.')

    expect(requests).toEqual([{ method: 'DELETE', path: `${BASE}/interrupted`, body: undefined }])
    expect(live()).toBe('Dismissed 2 interrupted requests.')
  })

  it('cancelling Clear\'s confirmation dismisses nothing', async () => {
    interrupted = [stopped(41, 'Rewrite the note'), stopped(40, 'Check the hook')]
    const w = await mountQueue()

    await button(w, 'Clear interrupted requests').trigger('click')
    await vi.waitFor(() => expect(useConfirm()._state.open).toBe(true))
    useConfirm()._resolve(false)
    await settle()

    expect(requests).toEqual([])
    expect(listed(w)).toEqual(['Rewrite the note | Stopped', 'Check the hook | Stopped'])
  })
})

describe('Queue section — where focus goes after an Interrupted write (WCAG 2.4.3)', () => {
  const action = (w: Wrapper, id: number, name: string) =>
    w.find(`[data-entry-id="${id}"] [data-action="${name}"]`).element
  async function pressFocused(w: Wrapper, name: string, landed: () => boolean) {
    const el = button(w, name)
    ;(el.element as HTMLElement).focus()
    await el.trigger('click')
    await until(landed)
  }

  it('a dismissed request hands focus to the next one\'s Queue again', async () => {
    interrupted = [stopped(41, 'Rewrite the note'), stopped(40, 'Check the hook'), stopped(39, 'Count the retries')]
    const w = await mountQueue(true)

    await pressFocused(w, 'Dismiss: Check the hook',
      () => listed(w).length === 2 && focusedOn('[data-entry-id="39"] [data-action="requeue"]'))

    expect(listed(w)).toEqual(['Rewrite the note | Stopped', 'Count the retries | Stopped'])
    expect(document.activeElement).toBe(action(w, 39, 'requeue'))
  })

  it('a request queued again from the end of the list hands focus to the one before it', async () => {
    interrupted = [stopped(41, 'Rewrite the note'), stopped(40, 'Check the hook')]
    const w = await mountQueue(true)

    await pressFocused(w, 'Queue again: Check the hook',
      () => listed(w).length === 1 && focusedOn('[data-entry-id="41"] [data-action="requeue"]'))

    expect(listed(w)).toEqual(['Rewrite the note | Stopped'])
    expect(document.activeElement).toBe(action(w, 41, 'requeue'))
  })

  it('the only one dismissed hands focus to the Queued toggle, the Interrupted one having gone with it', async () => {
    interrupted = [stopped(41, 'Rewrite the note')]
    const w = await mountQueue(true)

    await pressFocused(w, 'Dismiss: Rewrite the note', () => !w.find('[data-testid="queue-interrupted-toggle"]').exists()
      && focusedOn('[data-testid="queue-queued-toggle"]'))

    expect(w.find('[data-testid="queue-interrupted-toggle"]').exists()).toBe(false)
    expect(document.activeElement).toBe(w.find('[data-testid="queue-queued-toggle"]').element)
  })

  it.each([
    ['a Queue again', 'Queue again: Rewrite the note', `POST ${BASE}/interrupted/41/requeue`, 'Retry: Rewrite the note'],
    ['Clear', 'Clear interrupted requests', `DELETE ${BASE}/interrupted`, 'Retry: Clear interrupted'],
  ])('a Retry of %s hands focus to that button as it goes, before the server answers', async (_, pressed, route, retry) => {
    interrupted = [stopped(41, 'Rewrite the note')]
    override[route] = event => refuse(event, 503, 'unavailable', 'Down.')
    const w = await mountQueue(true)
    await button(w, pressed).trigger('click')
    await until(() => w.findAll('button').some(b => b.attributes('aria-label') === retry))
    let answer = () => {}
    override[route] = event => new Promise((resolve) => {
      answer = () => resolve(refuse(event, 503, 'unavailable', 'Down.'))
    })
    const sent = requests.length

    await pressFocused(w, retry, () => requests.length > sent)

    expect(document.activeElement).toBe(button(w, pressed).element)
    answer()
    await until(() => w.findAll('button').some(b => b.attributes('aria-label') === retry))
    expect(document.activeElement).toBe(button(w, pressed).element)
  })

  it.each([
    ['Clear', 'Clear interrupted requests'],
    ['Remove answered', 'Remove answered'],
  ])('%s hands focus to the Queued toggle, since it goes with the requests it removes', async (_, pressed) => {
    interrupted = pressed === 'Remove answered' ? [] : [stopped(41, 'Rewrite the note')]
    answered = [done(39, 'Count the retries')]
    const w = await mountQueue(true)

    await pressFocused(w, pressed, () => !w.findAll('button').some(b => b.attributes('aria-label') === pressed || b.text() === pressed))

    expect(document.activeElement).toBe(w.find('[data-testid="queue-queued-toggle"]').element)
  })

  it('the only one dismissed as another is interrupted hands focus to the Interrupted toggle', async () => {
    interrupted = [stopped(41, 'Rewrite the note')]
    override[`DELETE ${BASE}/interrupted/41`] = () => {
      interrupted = [stopped(45, 'Check the hook')]
      return { result: 'done' }
    }
    const w = await mountQueue(true)

    await pressFocused(w, 'Dismiss: Rewrite the note', () => listed(w)[0] === 'Check the hook | Stopped')

    expect(document.activeElement).toBe(w.find('[data-testid="queue-interrupted-toggle"]').element)
  })

  it('a refused Queue again keeps focus on the button pressed', async () => {
    interrupted = [stopped(41, 'Rewrite the note'), stopped(40, 'Check the hook')]
    override[`POST ${BASE}/interrupted/41/requeue`] = event => refuse(event, 409, 'queue_full', '20 messages are waiting.')
    const w = await mountQueue(true)

    await pressFocused(w, 'Queue again: Rewrite the note',
      () => live() === 'Couldn’t queue “Rewrite the note” again: 20 messages are waiting. Cancel or run one first')

    expect(document.activeElement).toBe(action(w, 41, 'requeue'))
  })
})
