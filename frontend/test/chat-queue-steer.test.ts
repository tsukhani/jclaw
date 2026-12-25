import { describe, it, expect, afterEach, beforeEach, onTestFinished } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { readBody, setResponseStatus, type H3Event } from 'h3'
import { computed, defineComponent, h, ref } from 'vue'
import { TooltipProvider } from 'reka-ui'
import ChatQueueSection from '~/components/chat/queue/ChatQueueSection.vue'
import { STEER_MISSED_NOTE, STEER_NOT_YOURS_NOTE, startedByLine, useChatQueueActions } from '~/composables/useChatQueueActions'
import type { ConversationQueueStatus, QueuedMessageView, RunningRequestView } from '~/composables/useChatQueue'
import { until } from './until'

/**
 * Steer in the Queue panel (JF-205, M1-24): the menu's two forms, what each sends, what the item says once the server
 * reads it as steered, and each reason Steer is unavailable, against a fake of the server's line.
 */
const CONVO = 8
const BASE = `/api/conversations/${CONVO}/queue`
const TICKET = 'Then open a JF ticket for the cert-renewal hook so this can\'t recur'
const SUBJECT = 'Then open a JF ticket for…'

let requests: Array<{ path: string, body: unknown }>
let line: QueuedMessageView[]
let running: RunningRequestView | null
let announced: string[]
/** The answer the steer route gives instead of the fake's own. */
let refusal: ((event: H3Event) => unknown) | null
let unregister: Array<() => void> = []
/** Reads the queue as another tab's write, or the page's next read, would. */
let rereadNow: () => Promise<unknown>

function item(id: number, text: string, extra: Partial<QueuedMessageView> = {}): QueuedMessageView {
  return { id, text, attachmentNames: [], position: 1, paused: false, queuedAt: '2026-12-05T07:39:05Z', steer: null,
    steerRefusal: null, ...extra }
}

function status(): ConversationQueueStatus {
  return { busy: running != null, queueSize: line.length, stoppable: true, stopDropsQueue: false, pending: line,
    clears: 0, running, limit: 20, channel: 'web' }
}

function serveLine() {
  unregister.push(registerEndpoint(BASE, () => status()))
  for (const q of line) {
    unregister.push(registerEndpoint(`${BASE}/${q.id}/steer`, {
      method: 'POST',
      handler: async (event: H3Event) => {
        const body = await readBody(event) as { form: 'redirect' | 'ask' }
        requests.push({ path: event.path.replace(/^\/_/, ''), body })
        if (refusal) return refusal(event)
        line = line.map(x => (x.id === q.id ? { ...x, steer: body.form } : x))
        return { result: 'steered' }
      },
    }))
  }
}

function refuse(statusCode: number, code: string, message: string) {
  return (event: H3Event) => {
    setResponseStatus(event, statusCode)
    return { type: 'error', code, message }
  }
}

/** Holds the panel's actions as the chat page does, over the line its reread brings back. */
const Host = defineComponent({
  setup() {
    const shown = ref<ConversationQueueStatus>(status())
    async function reread() {
      try {
        shown.value = await $fetch<ConversationQueueStatus>(BASE)
        return shown.value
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
      limit: computed(() => 20),
      interrupted: computed(() => []),
      answered: computed(() => []),
      alwaysInterrupt: computed(() => false),
      reread,
      announce: text => announced.push(text),
    })
    return () => h(TooltipProvider, null, () => h(ChatQueueSection, { actions, running: shown.value.running ?? null,
      limit: 20 }))
  },
})

async function settle() {
  for (let i = 0; i < 20; i++) await flushPromises()
}

/** Attached to the document where a test follows focus, which jsdom tracks only for attached nodes. */
async function mountQueue({ attach = false } = {}) {
  serveLine()
  const wrapper = await mountSuspended(Host, attach ? { attachTo: document.body } : {})
  await settle()
  return wrapper
}

type Wrapper = Awaited<ReturnType<typeof mountQueue>>
const steerButton = (w: Wrapper, id: number) => w.find(`[data-item-id="${id}"] [data-testid="queue-item-steer"]`)
const note = (w: Wrapper, id: number) => w.find(`[data-item-id="${id}"] [data-testid="queue-item-note"]`)
const noteText = (w: Wrapper, id: number) => (note(w, id).exists() ? note(w, id).text() : null)
const focusedOn = (selector: string) => document.activeElement?.matches(selector) === true

/** Opens the item's Steer menu and picks `form`. */
async function steer(w: Wrapper, id: number, form: 'redirect' | 'ask', landed?: () => boolean) {
  await steerButton(w, id).trigger('click')
  await until(() => document.querySelector(`[data-testid="queue-steer-${form}"]`) != null)
  document.querySelector<HTMLElement>(`[data-testid="queue-steer-${form}"]`)!.click()
  if (landed) await until(landed)
  else await settle()
}

beforeEach(() => {
  requests = []
  announced = []
  refusal = null
  running = { turn: 41, text: 'Add the timeline as a table', attachmentNames: [], startedAt: '2026-12-05T07:38:48Z' }
  line = [item(44, TICKET)]
})
afterEach(() => {
  unregister.forEach(off => off())
  unregister = []
})

describe('Steer: the menu and its two forms', () => {
  it('offers Redirect and Ask, each with its meaning, under the menu\'s label and above its footer', async () => {
    const w = await mountQueue()
    expect(steerButton(w, 44).attributes('aria-label')).toBe(`Steer: ${SUBJECT}`)
    expect(steerButton(w, 44).text()).toBe('Steer')

    await steerButton(w, 44).trigger('click')
    await until(() => document.querySelectorAll('[data-testid="queue-steer-menu"] [role="menuitem"]').length === 2)

    const menu = document.querySelector<HTMLElement>('[data-testid="queue-steer-menu"]')!
    expect([...menu.querySelectorAll('[role="menuitem"]')].map(i => [...i.querySelectorAll('span > span')].map(s => s.textContent)))
      .toEqual([['Redirect', 'Change what the reply is doing'], ['Ask', 'Answer this, then carry on with the task']])
    expect(menu.textContent).toContain('Steer into the running reply')
    expect(menu.textContent).toContain('Joins before the reply’s next model call.')
    expect(requests).toEqual([])
  })

  // WCAG 2.5.3: an item's name holds every word it shows, so it comes from its content, word first. Named by its word
  // alone beside its visible line, it is axe's label-content-name-mismatch, which the review driver runs in a browser.
  it('names each form from all it shows, its word first, and says the trigger opens a menu', async () => {
    const w = await mountQueue()
    expect(steerButton(w, 44).attributes('aria-haspopup')).toBe('menu')

    await steerButton(w, 44).trigger('click')
    await until(() => document.querySelectorAll('[data-testid="queue-steer-menu"] [role="menuitem"]').length === 2)

    const items = [...document.querySelectorAll('[data-testid="queue-steer-menu"] [role="menuitem"]')]
    expect(items.map(i => ['aria-label', 'aria-labelledby', 'aria-describedby'].map(a => i.getAttribute(a))))
      .toEqual([[null, null, null], [null, null, null]])
    expect(items.map(i => i.textContent)).toEqual(['RedirectChange what the reply is doing',
      'AskAnswer this, then carry on with the task'])
  })

  it('a Redirect sends its form and the turn the page shows, and the item then says it joins the reply', async () => {
    const w = await mountQueue()

    await steer(w, 44, 'redirect', () => noteText(w, 44) === 'Steered as a Redirect: it joins before the reply’s next model call.')

    expect(requests).toEqual([{ path: `${BASE}/44/steer`, body: { form: 'redirect', turn: 41 } }])
    expect(note(w, 44).text()).toBe('Steered as a Redirect: it joins before the reply’s next model call.')
    expect(note(w, 44).classes()).toContain('text-info')
    expect(announced).toEqual([`Redirected the reply with “${SUBJECT}”`])
  })

  it('an Ask sends its form and the turn the page shows, and the item then says it joins the reply', async () => {
    const w = await mountQueue()

    await steer(w, 44, 'ask', () => noteText(w, 44) === 'Steered as an Ask: it joins before the reply’s next model call.')

    expect(requests).toEqual([{ path: `${BASE}/44/steer`, body: { form: 'ask', turn: 41 } }])
    expect(note(w, 44).text()).toBe('Steered as an Ask: it joins before the reply’s next model call.')
    expect(announced).toEqual([`Asked “${SUBJECT}” during the reply`])
  })

  // The line holds the side's title in quote marks, which a cut to the first words left open inside the subject's own.
  it('names and announces an included answer by its side\'s first words in closed quote marks (JF-692)', async () => {
    const title = 'Find which certbot hook reloads nginx'
    line = [item(44, `From side conversation “${title}”:\n\nOnly the deploy hook reloads nginx.`,
      { messageKind: 'side_answer', metadata: { sideId: 9306, title, text: 'Only the deploy hook reloads nginx.' } })]
    const w = await mountQueue()
    expect(steerButton(w, 44).attributes('aria-label')).toBe('Steer: From side conversation ‘Find which certbot…’')

    await steer(w, 44, 'redirect', () => announced.length === 1)

    expect(announced).toEqual(['Redirected the reply with “From side conversation ‘Find which certbot…’”'])
  })

  it('names an included answer whose side\'s title is three words or fewer by the whole title', async () => {
    line = [item(44, 'From side conversation “Hooks”:\n\nOnly the deploy hook.',
      { messageKind: 'side_answer', metadata: { sideId: 9306, title: 'Hooks', text: 'Only the deploy hook.' } })]
    const w = await mountQueue()

    expect(steerButton(w, 44).attributes('aria-label')).toBe('Steer: From side conversation ‘Hooks’')
  })

  it('is hidden while no reply runs, since there is nothing to join', async () => {
    running = null
    const w = await mountQueue()

    expect(w.find('[data-item-id="44"]').exists()).toBe(true)
    expect(steerButton(w, 44).exists()).toBe(false)
  })
})

describe('Steer: unavailable, with its reason', () => {
  it.each([
    ['a request with attachments', { attachmentNames: ['floor-plan.pdf'], steerRefusal: 'attachments' as const },
      'a message with attachments can’t join a running reply'],
    ['a reply that did not start from the operator', { steerRefusal: 'not_yours' as const },
      'the running reply didn’t start from you'],
    ['a request whose Steer missed the last reply', { steer: 'missed' as const },
      'its Steer missed the last reply, so it runs as its own turn'],
  ])('%s: aria-disabled, says why, and a press sends nothing', async (_, extra, reason) => {
    line = [item(44, TICKET, extra)]
    const w = await mountQueue()

    const button = steerButton(w, 44)
    expect(button.attributes('aria-disabled')).toBe('true')
    expect(button.attributes('aria-haspopup')).toBe('menu')
    expect(button.attributes('aria-description')).toBe(`Unavailable: ${reason}`)
    await button.trigger('click')
    await settle()
    expect(document.querySelector('[data-testid="queue-steer-menu"]')).toBeNull()
    expect(requests).toEqual([])
  })

  it('a Steer the reply\'s last model call left behind says it runs as its own turn, once', async () => {
    line = [item(44, TICKET, { steer: 'ask' })]
    const w = await mountQueue()
    expect(announced).toEqual([])

    line = [item(44, TICKET, { steer: 'missed' })]
    await rereadNow()
    await until(() => announced.length === 1)
    await rereadNow()
    await settle()

    expect(note(w, 44).text()).toBe(STEER_MISSED_NOTE)
    expect(note(w, 44).classes()).toContain('text-info')
    expect(announced).toEqual([`“${SUBJECT}”: ${STEER_MISSED_NOTE}`])
  })
})

describe('Steer: refused or failed', () => {
  it('a reply that did not start from the operator: says, as information, that it runs as its own turn', async () => {
    refusal = refuse(409, 'steer_not_yours',
      'The running reply didn\'t start from you, so it can\'t take your message. It runs as its own turn.')
    const w = await mountQueue()

    await steer(w, 44, 'ask', () => noteText(w, 44) === STEER_NOT_YOURS_NOTE)

    expect(note(w, 44).text()).toBe(STEER_NOT_YOURS_NOTE)
    expect(note(w, 44).classes()).toContain('text-info')
    expect(note(w, 44).find('[data-testid="queue-item-retry"]').exists()).toBe(false)
    expect(announced).toEqual([`“${SUBJECT}”: ${STEER_NOT_YOURS_NOTE}`])
  })

  it('a save that failed says so with Retry, and Retry sends the same form again', async () => {
    refusal = refuse(500, 'internal_error', 'boom')
    const w = await mountQueue()

    await steer(w, 44, 'ask', () => noteText(w, 44) === 'Couldn’t steer it: JClaw couldn’t save it. Nothing changed. Retry')

    expect(note(w, 44).text()).toBe('Couldn’t steer it: JClaw couldn’t save it. Nothing changed. Retry')
    expect(note(w, 44).classes()).toContain('text-danger')
    refusal = null
    await note(w, 44).find('[data-testid="queue-item-retry"]').trigger('click')
    await until(() => noteText(w, 44) === 'Steered as an Ask: it joins before the reply’s next model call.')
    expect(requests.map(r => r.body)).toEqual([{ form: 'ask', turn: 41 }, { form: 'ask', turn: 41 }])
    expect(note(w, 44).text()).toBe('Steered as an Ask: it joins before the reply’s next model call.')
  })

  it('a reply that ended before the Steer reached it says so, with no Retry', async () => {
    refusal = refuse(409, 'steer_no_turn', 'No reply is running, or another one runs now: nothing was steered.')
    const w = await mountQueue()

    await steer(w, 44, 'redirect', () => noteText(w, 44) === 'Couldn’t steer it: the reply it was for has ended. Nothing changed.')

    expect(note(w, 44).text()).toBe('Couldn’t steer it: the reply it was for has ended. Nothing changed.')
    expect(note(w, 44).find('[data-testid="queue-item-retry"]').exists()).toBe(false)
  })

  it('a request that left the line says it is no longer waiting, with no Retry', async () => {
    refusal = refuse(409, 'queue_item_gone', 'It\'s no longer waiting: it already ran or was canceled.')
    const w = await mountQueue()

    await steer(w, 44, 'redirect',
      () => noteText(w, 44) === 'Couldn’t steer it: it’s no longer waiting: it already ran or was canceled. Nothing changed.')

    expect(note(w, 44).text()).toBe('Couldn’t steer it: it’s no longer waiting: it already ran or was canceled. Nothing changed.')
    expect(note(w, 44).find('[data-testid="queue-item-retry"]').exists()).toBe(false)
  })
})

describe('Steer: pressed twice before its answer', () => {
  it('sends one Steer and says so once, as Enter then a click would', async () => {
    let answer!: () => void
    const held = new Promise<void>((resolve) => {
      answer = resolve
    })
    refusal = async () => {
      await held
      line = line.map(x => (x.id === 44 ? { ...x, steer: 'redirect' as const } : x))
      return { result: 'steered' }
    }
    const w = await mountQueue()

    await steer(w, 44, 'redirect', () => requests.length === 1)
    await steer(w, 44, 'redirect')
    answer()
    await until(() => announced.length === 1)

    expect(requests).toEqual([{ path: `${BASE}/44/steer`, body: { form: 'redirect', turn: 41 } }])
    expect(announced).toEqual([`Redirected the reply with “${SUBJECT}”`])
  })
})

describe('Steer: the open menu and focus', () => {
  const tab = async (landed: () => boolean, shiftKey = false) => {
    const press = new KeyboardEvent('keydown', { key: 'Tab', shiftKey, bubbles: true, cancelable: true })
    document.activeElement!.dispatchEvent(press)
    await until(landed)
    return press.defaultPrevented
  }

  it('Tab closes it and goes on to the control after Steer, not to the page\'s start', async () => {
    const w = await mountQueue({ attach: true })
    await steerButton(w, 44).trigger('click')
    await until(() => document.activeElement?.getAttribute('data-testid') === 'queue-steer-redirect')
    expect(document.activeElement?.getAttribute('data-testid')).toBe('queue-steer-redirect')

    expect(await tab(() => document.querySelector('[data-testid="queue-steer-menu"]') === null
      && focusedOn('[data-item-id="44"] [data-action="cancel"]'))).toBe(true)

    expect(document.querySelector('[data-testid="queue-steer-menu"]')).toBeNull()
    expect(document.activeElement).toBe(w.find('[data-item-id="44"] [data-action="cancel"]').element)
  })

  it('Shift+Tab closes it and goes back to Steer', async () => {
    const w = await mountQueue({ attach: true })
    await steerButton(w, 44).trigger('click')
    await until(() => document.activeElement?.getAttribute('data-testid') === 'queue-steer-redirect')

    expect(await tab(() => document.querySelector('[data-testid="queue-steer-menu"]') === null
      && focusedOn('[data-item-id="44"] [data-testid="queue-item-steer"]'), true)).toBe(true)

    expect(document.querySelector('[data-testid="queue-steer-menu"]')).toBeNull()
    expect(document.activeElement).toBe(steerButton(w, 44).element)
  })

  it('rings the item it acts on while it is open, and only then', async () => {
    line = [item(44, TICKET), item(45, 'Also check the staging cert', { position: 2 })]
    const w = await mountQueue({ attach: true })
    const ringed = () => [44, 45].filter(id => w.find(`[data-item-id="${id}"]`).classes().includes('ring-1'))

    await steerButton(w, 44).trigger('click')
    await until(() => ringed().join() === '44')
    expect(ringed()).toEqual([44])

    document.activeElement!.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }))
    await until(() => document.querySelector('[data-testid="queue-steer-menu"]') === null && ringed().length === 0)
    expect(document.querySelector('[data-testid="queue-steer-menu"]')).toBeNull()
    expect(ringed()).toEqual([])
  })
})

describe('Steer: made unavailable while its menu is open', () => {
  it('closes the menu and drops the ring, and offering Steer again does not reopen it or move focus', async () => {
    line = [item(44, TICKET), item(45, 'Also check the staging cert', { position: 2 })]
    const w = await mountQueue({ attach: true })
    const ringed = () => [44, 45].filter(id => w.find(`[data-item-id="${id}"]`).classes().includes('ring-1'))
    await steerButton(w, 44).trigger('click')
    await until(() => ringed().join() === '44')
    expect(ringed()).toEqual([44])

    line = [item(44, TICKET, { steerRefusal: 'not_yours' }), item(45, 'Also check the staging cert', { position: 2 })]
    await rereadNow()
    await until(() => document.querySelector('[data-testid="queue-steer-menu"]') === null && ringed().length === 0)

    expect(document.querySelector('[data-testid="queue-steer-menu"]')).toBeNull()
    expect(steerButton(w, 44).attributes('aria-disabled')).toBe('true')
    expect(ringed()).toEqual([])

    line = [item(44, TICKET), item(45, 'Also check the staging cert', { position: 2 })]
    await rereadNow()
    await until(() => steerButton(w, 44).exists() && steerButton(w, 44).attributes('aria-disabled') === undefined)

    expect(steerButton(w, 44).attributes('aria-disabled')).toBeUndefined()
    expect(steerButton(w, 44).attributes('aria-expanded')).toBe('false')
    expect(document.querySelector('[data-testid="queue-steer-menu"]')).toBeNull()
    expect(document.activeElement?.getAttribute('data-testid')).not.toBe('queue-steer-redirect')
    expect(ringed()).toEqual([])
  })
})

describe('Steer: focus when a read takes it away while its menu is open (WCAG 2.4.3)', () => {
  const handle = (w: Wrapper, id: number) => w.find(`[data-item-id="${id}"] [data-testid="queue-item-handle"]`).element

  async function openMenu() {
    line = [item(44, TICKET), item(45, 'Also check the staging cert', { position: 2 })]
    const w = await mountQueue({ attach: true })
    await steerButton(w, 44).trigger('click')
    await until(() => document.activeElement?.getAttribute('data-testid') === 'queue-steer-redirect')
    expect(document.activeElement?.getAttribute('data-testid')).toBe('queue-steer-redirect')
    return w
  }

  async function reread(landed: () => boolean) {
    await rereadNow()
    await until(landed)
  }

  it('goes to its Steer, now unavailable, when a task\'s result reply takes over', async () => {
    const w = await openMenu()

    running = { turn: 42, text: null, attachmentNames: [], startedAt: '2026-12-05T07:40:02Z',
      startedBy: { kind: 'task', name: 'Hourly occupancy digest' } }
    line = [item(44, TICKET, { steerRefusal: 'not_yours' }),
      item(45, 'Also check the staging cert', { position: 2, steerRefusal: 'not_yours' })]
    await reread(() => document.querySelector('[data-testid="queue-steer-menu"]') === null
      && focusedOn('[data-item-id="44"] [data-testid="queue-item-steer"]'))

    expect(document.querySelector('[data-testid="queue-steer-menu"]')).toBeNull()
    expect(document.activeElement).toBe(steerButton(w, 44).element)
    expect(steerButton(w, 44).attributes('aria-disabled')).toBe('true')
  })

  it('goes back to its Steer once a form is picked and the reply takes it', async () => {
    const w = await openMenu()

    document.querySelector<HTMLElement>('[data-testid="queue-steer-redirect"]')!.click()
    await until(() => noteText(w, 44) === 'Steered as a Redirect: it joins before the reply’s next model call.')
    await settle()

    expect(document.activeElement).toBe(steerButton(w, 44).element)
  })

  it('goes to its handle when the reply ends and Steer is hidden', async () => {
    const w = await openMenu()

    running = null
    await reread(() => !steerButton(w, 44).exists() && focusedOn('[data-item-id="44"] [data-testid="queue-item-handle"]'))

    expect(steerButton(w, 44).exists()).toBe(false)
    expect(document.activeElement).toBe(handle(w, 44))
  })

  it('goes to the next request\'s handle when the request leaves the line', async () => {
    const w = await openMenu()

    line = [item(45, 'Also check the staging cert')]
    await reread(() => !w.find('[data-item-id="44"]').exists() && focusedOn('[data-item-id="45"] [data-testid="queue-item-handle"]'))

    expect(w.find('[data-item-id="44"]').exists()).toBe(false)
    expect(document.activeElement).toBe(handle(w, 45))
  })

  it('stays where the operator took it out of the menu, through later reads', async () => {
    const w = await openMenu()
    const elsewhere = document.createElement('button')
    document.body.appendChild(elsewhere)
    onTestFinished(() => elsewhere.remove())
    elsewhere.focus()
    await until(() => document.querySelector('[data-testid="queue-steer-menu"]') === null)

    running = null
    await reread(() => !steerButton(w, 44).exists())

    expect(steerButton(w, 44).exists()).toBe(false)
    expect(document.activeElement).toBe(elsewhere)
  })
})

describe('The running reply: who started it (M1-13)', () => {
  const startedBy = (w: Wrapper) => w.find('[data-testid="queue-running-started-by"]')

  it.each([
    [{ kind: 'task' as const, name: 'Hourly occupancy digest' }, 'Started by the task “Hourly occupancy digest”, not by you'],
    [{ kind: 'task' as const, name: null }, 'Started by a task, not by you'],
    [{ kind: 'subagent' as const, name: 'cert audit' }, 'Started by the subagent “cert audit”, not by you'],
    [{ kind: 'subagent' as const, name: null }, 'Started by a subagent, not by you'],
    [{ kind: 'scrape' as const, name: 'https://example.com/rates' }, 'Started by the scrape of https://example.com/rates, not by you'],
    [{ kind: 'scrape' as const, name: null }, 'Started by a scrape, not by you'],
  ])('a reply answering %o says so under it', async (origin, said) => {
    running = { turn: 41, text: null, attachmentNames: [], startedAt: '2026-12-05T07:38:48Z', startedBy: origin }
    line = [item(44, TICKET, { steerRefusal: 'not_yours' })]
    const w = await mountQueue()

    expect(startedByLine(origin)).toBe(said)
    expect(startedBy(w).text()).toBe(said)
    expect(steerButton(w, 44).attributes('aria-description')).toBe('Unavailable: the running reply didn’t start from you')
  })

  it('the operator\'s own request names no one else', async () => {
    const w = await mountQueue()

    expect(startedBy(w).exists()).toBe(false)
  })
})
