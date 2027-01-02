import { describe, it, expect, vi, beforeEach, afterEach, onTestFinished } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { defineComponent, h, nextTick, provide, ref } from 'vue'
import { TooltipProvider } from 'reka-ui'
import { setResponseStatus } from 'h3'
import ConfirmDialog from '~/components/ConfirmDialog.vue'
import ChatBackgroundSection from '~/components/chat/background/ChatBackgroundSection.vue'
import ChatRailSection from '~/components/chat/shell/ChatRailSection.vue'
import { CHAT_SHELL, createChatShell } from '~/composables/useChatShell'
import { resetBackgroundWorkMemory, useChatBackgroundWork, type BackgroundItem } from '~/composables/useChatBackgroundWork'
import { bgEnded, bgItem, crawl, digest, hook, research } from './background-work-fixtures'
import { serveConversation } from './conversation-endpoint'
import { FakeEventSource, fakeConversationStreams } from './conversation-stream'
import { stubScrollBoxes } from './scroll-box'

/**
 * The Activity rail's Running work section (JF-207, M1-53..M1-58, M1-73), mounted on the real composable with GET
 * /api/conversations/601/background-work and each kind's Stop endpoint registered, as the chat page drives it.
 */

const bus = vi.hoisted(() => ({ handlers: [] as Array<{ type: string, handler: (data: unknown, type: string) => void }> }))
vi.mock('~/composables/useEventBus', () => ({
  useEventBus: () => ({
    on: () => {},
    off: () => {},
    onEvent: (type: string, handler: (data: unknown, type: string) => void) => bus.handlers.push({ type, handler }),
    onOpen: () => {},
  }),
}))

// The section counts an ended row's ten seconds only while the row is in view, which jsdom never reports by itself.
const observers: Array<{ callback: IntersectionObserverCallback, targets: Set<Element> }> = []
class IntersectionObserverStub {
  private readonly entry: { callback: IntersectionObserverCallback, targets: Set<Element> }
  constructor(callback: IntersectionObserverCallback) {
    this.entry = { callback, targets: new Set() }
    observers.push(this.entry)
  }

  observe(target: Element) {
    this.entry.targets.add(target)
  }

  unobserve(target: Element) {
    this.entry.targets.delete(target)
  }

  disconnect() {
    this.entry.targets.clear()
  }

  takeRecords() {
    return []
  }
}
async function setInView(el: Element, isIntersecting: boolean) {
  for (const { callback, targets } of observers) {
    if (targets.has(el)) callback([{ target: el, isIntersecting } as unknown as IntersectionObserverEntry], {} as IntersectionObserver)
  }
  await nextTick()
}

let listing: { running: BackgroundItem[], ended: BackgroundItem[] } = { running: [], ended: [] }
function serve(running: BackgroundItem[], ended: BackgroundItem[] = []) {
  listing = { running, ended }
}

async function mountSection({ rail = false } = {}) {
  const Host = defineComponent({
    setup() {
      const work = useChatBackgroundWork(ref(601))
      if (rail) provide(CHAT_SHELL, createChatShell())
      // ChatShell's, which the rail's sections render inside.
      return () => h(TooltipProvider, { delayDuration: 100 }, () => h('div', rail ? { id: 'chat-rail-panel' } : {}, [
        work.loadedFor.value === 601 ? h(ChatBackgroundSection, { work, conversationId: 601 }) : null,
        h(ConfirmDialog),
      ]))
    },
  })
  const wrapper = await mountSuspended(Host, { attachTo: document.body })
  await vi.waitFor(() => expect(wrapper.find('[data-testid="chat-rail-section-background"]').exists()).toBe(true))
  return wrapper
}

const row = (w: VueWrapper, key: string) => w.find(`[data-testid="chat-background-row-${key}"]`)
const rowKeys = (w: VueWrapper, list: 'running' | 'ended') =>
  w.findAll(`[data-testid="chat-background-${list}"] > li`).map(li => li.attributes('data-testid')!.replace('chat-background-row-', ''))
// Each part of a row's line as the eye reads it; .text() would run the spans together.
const parts = (el: Element) => Array.from(el.children).map(c => (c.textContent ?? '').trim()).filter(Boolean).join(' ')
const metaLine = (w: VueWrapper, key: string) => parts(row(w, key).find('.pl-6').element)
const count = (w: VueWrapper) => w.findComponent(ChatRailSection).props('count')

beforeEach(() => {
  // A frozen clock keeps each row's time at the server's figure; the tests that need it to run advance it.
  vi.useFakeTimers({ toFake: ['Date', 'setInterval', 'clearInterval'] })
  vi.stubGlobal('IntersectionObserver', IntersectionObserverStub)
  observers.length = 0
  bus.handlers.length = 0
  localStorage.clear()
  resetBackgroundWorkMemory()
  serve([])
  registerEndpoint('/api/conversations/601/background-work', () => ({ asOf: '2026-12-05T07:40:00Z', ...listing }))
})

afterEach(() => {
  const { _state, _resolve } = useConfirm()
  if (_state.open) _resolve(false)
  document.body.querySelectorAll('[role="dialog"]').forEach(el => el.remove())
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('ChatBackgroundSection — the list', () => {
  it('lists a subagent run and a scrape job, each with its kind, status, time and Stop (the AC)', async () => {
    serve([research, crawl])
    const w = await mountSection()

    expect(w.find('h3').text()).toContain('Running work')
    expect(count(w)).toBe('2')
    expect(w.find('[data-testid="chat-rail-section-background-count"]').text()).toBe('2')
    expect(w.find('[data-testid="chat-background-running"]').attributes('aria-label')).toBe('Running work')
    expect(rowKeys(w, 'running')).toEqual(['SUBAGENT#41', 'SCRAPE#7'])
    expect(row(w, 'SUBAGENT#41').find('[data-testid="chat-background-name"]').text()).toBe('research')
    // No hover-only text: a native title has no focus or touch path to it.
    expect(row(w, 'SUBAGENT#41').find('[data-testid="chat-background-name"]').attributes('title')).toBeUndefined()
    expect(metaLine(w, 'SUBAGENT#41')).toBe('Subagent · Running 0:48 Stop')
    expect(metaLine(w, 'SCRAPE#7')).toBe('Scrape · Running 0:02 Stop')
    expect(row(w, 'SCRAPE#7').find('[data-testid="chat-background-stop"]').attributes('aria-label')).toBe('Stop held.test')
    expect(w.find('[data-testid="chat-background-ended"]').exists()).toBe(false)
  })

  it('stops only the chosen work, and lists it under Just ended with how it ended once the server says so (the AC)', async () => {
    const posts: string[] = []
    registerEndpoint('/api/scrape-jobs/7/cancel', { method: 'POST', handler: () => {
      posts.push('/api/scrape-jobs/7/cancel')
      serve([research], [bgEnded(crawl, 'STOPPED', 'CANCELLED', 'stopped on request')])
      return { id: 7, status: 'CANCELLED' }
    } })
    registerEndpoint('/api/subagent-runs/41/kill', { method: 'POST', handler: () => {
      posts.push('/api/subagent-runs/41/kill')
      return {}
    } })
    serve([research, crawl])
    const w = await mountSection()

    await row(w, 'SCRAPE#7').find('[data-testid="chat-background-stop"]').trigger('click')
    await vi.waitFor(() => expect(rowKeys(w, 'ended')).toEqual(['SCRAPE#7']))

    expect(posts).toEqual(['/api/scrape-jobs/7/cancel'])
    expect(rowKeys(w, 'running')).toEqual(['SUBAGENT#41'])
    expect(w.find('h4').text()).toBe('Just ended')
    expect(w.find('[data-testid="chat-background-ended"]').attributes('aria-label')).toBe('Work that just ended')
    const ended = row(w, 'SCRAPE#7')
    expect(ended.find('[data-testid="chat-background-name"]').text()).toBe('Scrape: held.test')
    expect(ended.find('[data-testid="chat-background-outcome-word"]').text()).toBe('Stopped')
    expect(parts(ended.find('p').element)).toBe('Stopped · 1:37')
    expect(ended.find('[data-testid="chat-background-outcome"]').text()).toBe('stopped on request')
    expect(ended.find('[data-testid="chat-background-stop"]').exists()).toBe(false)
    expect(count(w)).toBe('1 · 1 just ended')
  })

  it('says that the chat is waiting on the run it waits for, until the wait ends, and on no other row', async () => {
    serve([{ ...hook, chatWaits: true }, research])
    const w = await mountSection()
    const line = (key: string) => row(w, key).find('[data-testid="chat-background-chat-waits"]')

    expect(line('CODING#418').text()).toBe('Chat is waiting')
    expect(metaLine(w, 'CODING#418')).toBe('Coding run · Running 4:12 Stop')
    expect(line('SUBAGENT#41').exists()).toBe(false)

    serve([hook, research])
    bus.handlers.filter(b => b.type === 'conversation.background_work').forEach(b => b.handler({ conversationId: 601 }, b.type))
    await vi.waitFor(() => expect(line('CODING#418').exists()).toBe(false))
    expect(rowKeys(w, 'running')).toEqual(['CODING#418', 'SUBAGENT#41'])
  })

  it('says that a coding run thinks, and how long it has sent nothing once that is two minutes', async () => {
    serve([{ ...hook, thinking: true, quietMs: 119_000 }])
    const w = await mountSection()
    const quiet = () => row(w, 'CODING#418').find('[data-testid="chat-background-quiet"]')
    expect(metaLine(w, 'CODING#418')).toBe('Coding run · Thinking 4:12 Stop')
    expect(quiet().exists()).toBe(false)

    vi.advanceTimersByTime(1_000)
    await nextTick()
    expect(metaLine(w, 'CODING#418')).toBe('Coding run · Running 4:13 Stop')
    expect(quiet().text()).toBe('No update for 2:00')

    bus.handlers.filter(b => b.type === 'codingrun.step').forEach(b => b.handler({ runId: 418, kind: 'thought' }, b.type))
    await nextTick()
    expect(metaLine(w, 'CODING#418')).toBe('Coding run · Thinking 4:13 Stop')
    expect(quiet().exists()).toBe(false)
  })

  it('names each outcome in its own word', async () => {
    serve([], [
      bgEnded(research, 'COMPLETED', 'COMPLETED', '23 messages in 9 hours'),
      bgEnded(digest, 'TIMED_OUT', 'CANCELLED', 'Stopped at its time limit'),
      bgEnded(crawl, 'FAILED', 'FAILED', 'Blocked by a captcha after 3 pages'),
      bgEnded(hook, 'STOPPED', 'KILLED', 'Stopped from the chat'),
    ])
    const w = await mountSection()

    expect(w.findAll('[data-testid="chat-background-outcome-word"]').map(s => s.text()))
      .toEqual(['Completed', 'Timed out', 'Failed', 'Stopped'])
    expect(count(w)).toBe('4 just ended')
    expect(w.find('[data-testid="chat-background-running"]').exists()).toBe(false)
  })

  it('counts running and ended work in the header, with a shorter form for the narrow rail', async () => {
    serve([research, crawl, digest, hook], [
      bgEnded(bgItem({ kind: 'SUBAGENT', id: 42, name: 'a' }), 'COMPLETED', 'COMPLETED', null),
      bgEnded(bgItem({ kind: 'SUBAGENT', id: 43, name: 'b' }), 'COMPLETED', 'COMPLETED', null),
      bgEnded(bgItem({ kind: 'SUBAGENT', id: 44, name: 'c' }), 'FAILED', 'FAILED', 'boom'),
    ])
    const w = await mountSection()
    const section = w.findComponent(ChatRailSection)

    expect(section.props('count')).toBe('4 · 3 just ended')
    expect(section.props('countShort')).toBe('4 · 3 ended')
  })

  it('shows work that waits or is paused as such, and a scrape winding down as stopping, with no Stop', async () => {
    serve([
      // Only a scrape job not yet started waits (BackgroundWork.statusOf).
      bgItem({ kind: 'SCRAPE', id: 9, name: 'https://queued.test/', status: 'WAITING', recordedStatus: 'PENDING', elapsedMs: 0 }),
      // A pause carries no outcome; one restarts interrupted says why, as BackgroundWork words it.
      bgItem({ kind: 'SCRAPE', id: 8, name: 'https://paused.test/', status: 'PAUSED', recordedStatus: 'PAUSED', elapsedMs: 61_000 }),
      bgItem({ kind: 'SCRAPE', id: 10, name: 'https://interrupted.test/', status: 'PAUSED', recordedStatus: 'INTERRUPTED', elapsedMs: 5_000,
        outcome: 'Stopped by 3 restarts while it ran; resume it on the Scrapes page' }),
      { ...crawl, stopping: true },
    ])
    const w = await mountSection()

    expect(count(w)).toBe('1 · 1 waiting · 2 paused')
    expect(metaLine(w, 'SCRAPE#9')).toBe('Scrape · Waiting Stop')
    expect(row(w, 'SCRAPE#9').find('[data-testid="chat-background-elapsed"]').exists()).toBe(false)
    expect(metaLine(w, 'SCRAPE#8')).toBe('Scrape · Paused 1:01 Stop')
    expect(row(w, 'SCRAPE#8').find('[data-testid="chat-background-paused-reason"]').exists()).toBe(false)
    expect(metaLine(w, 'SCRAPE#10')).toBe('Scrape · Paused 0:05 Stop')
    expect(row(w, 'SCRAPE#10').find('[data-testid="chat-background-paused-reason"]').text())
      .toBe('Stopped by 3 restarts while it ran; resume it on the Scrapes page')
    expect(metaLine(w, 'SCRAPE#7')).toBe('Scrape · Stopping… 0:02')
    expect(row(w, 'SCRAPE#7').find('[data-testid="chat-background-stop"]').exists()).toBe(false)
  })

  it('counts only the work that is running as running, leaving out a status no row has', async () => {
    serve([
      bgItem({ kind: 'SCRAPE', id: 8, name: 'https://paused.test/', status: 'PAUSED', recordedStatus: 'PAUSED', elapsedMs: 61_000 }),
      bgItem({ kind: 'SCRAPE', id: 9, name: 'https://interrupted.test/', status: 'PAUSED', recordedStatus: 'INTERRUPTED', elapsedMs: 5_000 }),
    ], [bgEnded(research, 'COMPLETED', 'COMPLETED', null)])
    const w = await mountSection()
    const section = w.findComponent(ChatRailSection)

    expect(section.props('count')).toBe('2 paused · 1 just ended')
    expect(section.props('countShort')).toBe('2 paused · 1 ended')
  })

  // F26: in the 288 px rail the full count ran past the title's room ("3 · 1 waiting · …"), and each row
  // still says Waiting or Paused, as the Queue's narrow count drops "· 1 paused".
  it('counts only the first way open work stands in the narrow rail', async () => {
    const queued = bgItem({ kind: 'SCRAPE', id: 9, name: 'https://queued.test/', status: 'WAITING', recordedStatus: 'PENDING', elapsedMs: 0 })
    const paused = bgItem({ kind: 'SCRAPE', id: 8, name: 'https://paused.test/', status: 'PAUSED', recordedStatus: 'PAUSED', elapsedMs: 61_000 })
    const done = bgEnded(research, 'COMPLETED', 'COMPLETED', null)
    const counts = async (open: BackgroundItem[], ended: BackgroundItem[]) => {
      serve(open, ended)
      const section = (await mountSection()).findComponent(ChatRailSection)
      return [section.props('count'), section.props('countShort')]
    }

    expect(await counts([crawl, digest, hook, queued, paused], [])).toEqual(['3 · 1 waiting · 1 paused', '3'])
    expect(await counts([crawl, queued, paused], [done])).toEqual(['1 · 1 waiting · 1 paused · 1 just ended', '1 · 1 ended'])
    expect(await counts([queued, paused], [])).toEqual(['1 waiting · 1 paused', '1 waiting'])
    expect(await counts([paused], [])).toEqual(['1 paused', undefined])
    expect(await counts([crawl, digest], [])).toEqual(['2', undefined])
  })

  // jsdom lays nothing out, so this pins the classes the review's browser run measured: in the 288 px rail under
  // WCAG 1.4.12's text spacing, an unwrapped 'Subagent · Running 0:50 Stop' ran 11 px past the edge and cut Stop.
  it('lets a row\'s status line wrap, so its Stop moves to the next line rather than past the rail\'s edge', async () => {
    serve([research, crawl, hook])
    const w = await mountSection()

    for (const key of ['SUBAGENT#41', 'SCRAPE#7', 'CODING#418']) {
      const meta = row(w, key).find('.pl-6')
      expect(meta.classes()).toEqual(expect.arrayContaining(['flex', 'flex-wrap']))
      const stop = meta.find('[data-testid="chat-background-stop"]')
      expect(stop.element).toBe(meta.element.lastElementChild)
      expect(stop.classes()).toContain('ml-auto')
    }
  })

  it('links each kind\'s own page, the subagent runs filtered to this conversation', async () => {
    serve([research])
    const w = await mountSection()

    const links = w.findAll('[data-testid="chat-background-view-all"] a')
    expect(w.find('[data-testid="chat-background-view-all"]').text().replace(/\s+/g, ' ').replace(/ ,/g, ',')).toBe('View all: Subagents, Scrapes, Tasks')
    expect(links.map(a => a.attributes('href'))).toEqual(['/subagents?parentConversationId=601', '/scrapes', '/tasks'])
  })
})

describe('ChatBackgroundSection — Stop', () => {
  it('shows why a Stop failed under its row and offers Stop again', async () => {
    registerEndpoint('/api/task-runs/12/cancel', { method: 'POST', handler: (event) => {
      setResponseStatus(event, 500)
      return { type: 'error', code: 'internal', message: 'boom' }
    } })
    serve([digest])
    const w = await mountSection()

    await row(w, 'TASK#12').find('[data-testid="chat-background-stop"]').trigger('click')
    await vi.waitFor(() => expect(row(w, 'TASK#12').find('[data-testid="chat-background-stop-error"]').exists()).toBe(true))

    expect(row(w, 'TASK#12').find('[data-testid="chat-background-stop-error"]').text()).toBe('Couldn\'t stop it: JClaw hit an error.')
    expect(row(w, 'TASK#12').find('[data-testid="chat-background-stop"]').exists()).toBe(true)
  })

  it('puts focus back on a Stop that comes back refused, from the heading its press sent focus to', async () => {
    let answer!: () => void
    registerEndpoint('/api/task-runs/12/cancel', { method: 'POST', handler: event => new Promise((resolve) => {
      answer = () => {
        setResponseStatus(event, 500)
        resolve({ type: 'error', code: 'internal', message: 'boom' })
      }
    }) })
    serve([digest])
    const w = await mountSection()
    const stop = row(w, 'TASK#12').find('[data-testid="chat-background-stop"]')
    ;(stop.element as HTMLButtonElement).focus()

    await stop.trigger('click')
    await vi.waitFor(() => expect(metaLine(w, 'TASK#12')).toBe('Task · Stopping… 0:21'))
    await flushPromises()
    expect(document.activeElement).toBe(w.find('[data-testid="chat-rail-section-background-toggle"]').element)

    answer()
    await vi.waitFor(() => expect(row(w, 'TASK#12').find('[data-testid="chat-background-stop-error"]').exists()).toBe(true))

    expect(document.activeElement).toBe(row(w, 'TASK#12').find('[data-testid="chat-background-stop"]').element)
  })

  it('leaves focus where the operator moved it while a Stop was on its way, when that Stop comes back refused', async () => {
    let answer!: () => void
    registerEndpoint('/api/task-runs/12/cancel', { method: 'POST', handler: event => new Promise((resolve) => {
      answer = () => {
        setResponseStatus(event, 500)
        resolve({ type: 'error', code: 'internal', message: 'boom' })
      }
    }) })
    serve([digest, research])
    const w = await mountSection()
    const stop = row(w, 'TASK#12').find('[data-testid="chat-background-stop"]')
    ;(stop.element as HTMLButtonElement).focus()
    await stop.trigger('click')
    await vi.waitFor(() => expect(metaLine(w, 'TASK#12')).toBe('Task · Stopping… 0:21'))
    await flushPromises()

    const other = row(w, 'SUBAGENT#41').find('[data-testid="chat-background-stop"]').element as HTMLButtonElement
    other.focus()
    answer()
    await vi.waitFor(() => expect(row(w, 'TASK#12').find('[data-testid="chat-background-stop-error"]').exists()).toBe(true))

    expect(document.activeElement).toBe(other)
  })

  it('kills a coding run only once the operator confirms, and a canceled confirmation leaves it running', async () => {
    const posts: unknown[] = []
    registerEndpoint('/api/subagent-runs/418/kill', { method: 'POST', handler: async (event) => {
      const { readBody } = await import('h3')
      posts.push(await readBody(event))
      return {}
    } })
    serve([hook])
    const w = await mountSection()
    const answer = (text: string) => Array.from(document.body.querySelectorAll<HTMLButtonElement>('button'))
      .find(b => b.textContent?.trim() === text)!.click()

    await row(w, 'CODING#418').find('[data-testid="chat-background-stop"]').trigger('click')
    await flushPromises()
    answer('Cancel')
    await flushPromises()
    expect(posts).toEqual([])
    expect(metaLine(w, 'CODING#418')).toBe('Coding run · Running 4:12 Stop')

    await row(w, 'CODING#418').find('[data-testid="chat-background-stop"]').trigger('click')
    await flushPromises()
    answer('Kill run')
    await vi.waitFor(() => expect(posts).toEqual([{ reason: 'Stopped from the chat' }]))
  })

  it('moves focus to the section\'s heading when the pressed Stop goes, rather than dropping it on the page', async () => {
    registerEndpoint('/api/subagent-runs/41/kill', { method: 'POST', handler: () => new Promise(() => {}) })
    serve([research])
    const w = await mountSection()
    const stop = row(w, 'SUBAGENT#41').find('[data-testid="chat-background-stop"]')
    ;(stop.element as HTMLButtonElement).focus()

    await stop.trigger('click')
    await vi.waitFor(() => expect(metaLine(w, 'SUBAGENT#41')).toBe('Subagent · Stopping… 0:48'))
    await flushPromises()

    expect(document.activeElement).toBe(w.find('[data-testid="chat-rail-section-background-toggle"]').element)
  })

  it('puts focus back on a coding run\'s Stop when its confirmation is canceled, and on the heading once the kill is sent', async () => {
    registerEndpoint('/api/subagent-runs/418/kill', { method: 'POST', handler: () => new Promise(() => {}) })
    serve([hook])
    const w = await mountSection()
    const stop = () => row(w, 'CODING#418').find('[data-testid="chat-background-stop"]')
    const dialogButton = (text: string) => Array.from(document.body.querySelectorAll<HTMLButtonElement>('[role="dialog"] button'))
      .find(b => b.textContent?.trim() === text)!
    // Past the dialog's leave transition, when a focus its trap held would have dropped to <body>.
    const closed = () => new Promise(resolve => setTimeout(resolve, 250))

    ;(stop().element as HTMLButtonElement).focus()
    await stop().trigger('click')
    await flushPromises()
    expect(document.activeElement).toBe(dialogButton('Cancel'))
    dialogButton('Cancel').click()
    await closed()
    expect(document.activeElement).toBe(stop().element)

    await stop().trigger('click')
    await flushPromises()
    dialogButton('Kill run').click()
    await closed()
    expect(metaLine(w, 'CODING#418')).toBe('Coding run · Stopping… 4:12')
    expect(document.activeElement).toBe(w.find('[data-testid="chat-rail-section-background-toggle"]').element)
  })
})

describe('ChatBackgroundSection — how an ended row leaves', () => {
  async function mountWithEnded() {
    serve([], [bgEnded(crawl, 'FAILED', 'FAILED', 'Blocked by a captcha after 3 pages')])
    const w = await mountSection()
    return { w, li: row(w, 'SCRAPE#7').element }
  }
  async function tick(seconds: number) {
    for (let i = 0; i < seconds; i++) {
      vi.advanceTimersByTime(1000)
      await nextTick()
    }
    await flushPromises()
  }

  it('leaves once it has been in view for ten seconds, and not a second before', async () => {
    const { w, li } = await mountWithEnded()
    await setInView(li, true)

    await tick(9)
    expect(rowKeys(w, 'ended')).toEqual(['SCRAPE#7'])
    await tick(1)
    expect(w.find('[data-testid="chat-background-ended"]').exists()).toBe(false)
  })

  it('counts no time while the row is scrolled out of view', async () => {
    const { w, li } = await mountWithEnded()

    await tick(12)
    expect(rowKeys(w, 'ended')).toEqual(['SCRAPE#7'])

    await setInView(li, true)
    await tick(10)
    expect(w.find('[data-testid="chat-background-ended"]').exists()).toBe(false)
  })

  it('holds the clock while the pointer is in the section, and runs it on once the pointer leaves', async () => {
    const { w, li } = await mountWithEnded()
    await setInView(li, true)
    const section = w.find('[data-testid="chat-rail-section-background"]')

    await tick(5)
    await section.trigger('pointerenter')
    await tick(20)
    expect(rowKeys(w, 'ended')).toEqual(['SCRAPE#7'])

    await section.trigger('pointerleave')
    await tick(4)
    expect(rowKeys(w, 'ended')).toEqual(['SCRAPE#7'])
    await tick(1)
    expect(w.find('[data-testid="chat-background-ended"]').exists()).toBe(false)
  })

  it('counts no time while the tab is hidden, and runs on once it shows again', async () => {
    const { w, li } = await mountWithEnded()
    await setInView(li, true)
    let hidden = true
    Object.defineProperty(document, 'hidden', { configurable: true, get: () => hidden })
    try {
      await tick(12)
      expect(rowKeys(w, 'ended')).toEqual(['SCRAPE#7'])

      hidden = false
      await tick(9)
      expect(rowKeys(w, 'ended')).toEqual(['SCRAPE#7'])
      await tick(1)
      expect(w.find('[data-testid="chat-background-ended"]').exists()).toBe(false)
    }
    finally {
      Reflect.deleteProperty(document, 'hidden')
    }
  })

  it('counts a tick the browser held back, as it does while the machine sleeps, as a second and a half', async () => {
    const { w, li } = await mountWithEnded()
    await setInView(li, true)

    for (let held = 0; held < 2; held++) {
      vi.setSystemTime(Date.now() + 5000)
      await tick(1)
    }
    await tick(6)
    expect(rowKeys(w, 'ended')).toEqual(['SCRAPE#7'])
    await tick(1)
    expect(w.find('[data-testid="chat-background-ended"]').exists()).toBe(false)
  })

  it('holds the clock while focus is in the section', async () => {
    const { w, li } = await mountWithEnded()
    await setInView(li, true)
    const toggle = w.find('[data-testid="chat-rail-section-background-toggle"]')

    ;(toggle.element as HTMLButtonElement).focus()
    await toggle.trigger('focusin')
    await tick(15)
    expect(rowKeys(w, 'ended')).toEqual(['SCRAPE#7'])

    ;(toggle.element as HTMLButtonElement).blur()
    await toggle.trigger('focusout', { relatedTarget: null })
    await tick(10)
    expect(w.find('[data-testid="chat-background-ended"]').exists()).toBe(false)
  })
})

describe('ChatBackgroundSection — a row\'s latest lines', () => {
  it('expands a subagent run that has its own conversation to its transcript, and folds it again', async () => {
    serveConversation(603, [{ id: 1, role: 'user', content: 'Find the outage window', createdAt: '2026-12-05T07:39:12Z' }])
    serve([research])
    const w = await mountSection()
    const chevron = () => row(w, 'SUBAGENT#41').find('[data-testid="chat-background-expand"]')

    expect(chevron().attributes('aria-label')).toBe('Show transcript of research')
    expect(chevron().attributes('aria-expanded')).toBe('false')
    expect(chevron().attributes('aria-controls')).toBeUndefined()

    await chevron().trigger('click')
    expect(chevron().attributes('aria-label')).toBe('Hide transcript of research')
    expect(chevron().attributes('aria-expanded')).toBe('true')
    expect(chevron().attributes('aria-controls')).toBe('chat-background-detail-SUBAGENT-41')
    expect(row(w, 'SUBAGENT#41').find('#chat-background-detail-SUBAGENT-41').exists()).toBe(true)

    await chevron().trigger('click')
    expect(row(w, 'SUBAGENT#41').find('[data-testid="chat-background-detail"]').exists()).toBe(false)
  })

  // Over HTTP/1.1 a browser opens six connections to a host, and a chat tab holds two for as long as it is open.
  it('holds no connection open for the transcripts of running subagents it shows, and reads one only when the bus names its conversation', async () => {
    fakeConversationStreams()
    const at = '2026-12-05T07:39:30Z'
    const firstAsked = serveConversation(6031, [{ id: 1, role: 'assistant', content: 'Searching.', createdAt: at }])
    const secondRows = [{ id: 1, role: 'assistant', content: 'Reading.', createdAt: at }]
    const secondAsked = serveConversation(6051, secondRows)
    serve([{ ...research, childConversationId: 6031 },
      bgItem({ kind: 'SUBAGENT', id: 42, name: 'summarize', childConversationId: 6051, childAgentId: 93 })])
    const w = await mountSection()
    const linesOf = (key: string) => row(w, key).findAll('[data-testid="chat-background-detail"] ol > li')
      .map(li => li.findAll('span').map(s => s.text()))

    await row(w, 'SUBAGENT#41').find('[data-testid="chat-background-expand"]').trigger('click')
    await row(w, 'SUBAGENT#42').find('[data-testid="chat-background-expand"]').trigger('click')
    await vi.waitFor(() => expect([linesOf('SUBAGENT#41'), linesOf('SUBAGENT#42')])
      .toEqual([[['Reply', 'Searching.']], [['Reply', 'Reading.']]]))
    expect(FakeEventSource.all).toEqual([])

    secondRows.push({ id: 2, role: 'assistant', content: 'Found it.', createdAt: at })
    for (const { type, handler } of bus.handlers) {
      if (type === 'subagentrun.rows') handler({ runId: 42, childConversationId: 6051 }, type)
    }

    await vi.waitFor(() => expect(linesOf('SUBAGENT#42')).toEqual([['Reply', 'Reading.'], ['Reply', 'Found it.']]))
    expect(linesOf('SUBAGENT#41')).toEqual([['Reply', 'Searching.']])
    expect(firstAsked.map(q => q.offset)).toEqual(['0'])
    expect(secondAsked.map(q => q.after ?? `offset ${q.offset}`)).toEqual(['offset 0', '1'])
    expect(FakeEventSource.all).toEqual([])
  })

  it('expands a coding run to its steps', async () => {
    registerEndpoint('/api/subagent-runs/418/steps', () => [{ seq: 1, kind: 'token', text: 'The hook runs before the reload.' }])
    serve([hook])
    const w = await mountSection()
    const chevron = () => row(w, 'CODING#418').find('[data-testid="chat-background-expand"]')
    expect(chevron().attributes('aria-label')).toBe('Show steps of Fix the cert-renewal hook')

    await chevron().trigger('click')

    expect(chevron().attributes('aria-expanded')).toBe('true')
    expect(chevron().attributes('aria-label')).toBe('Hide steps of Fix the cert-renewal hook')
    expect(chevron().attributes('aria-controls')).toBe('chat-background-detail-CODING-418')
    const detail = row(w, 'CODING#418').find('#chat-background-detail-CODING-418')
    expect(detail.attributes('data-testid')).toBe('chat-background-detail')
    await vi.waitFor(() => expect(detail.findAll('ol > li').map(li => li.findAll('span').map(s => s.text())))
      .toEqual([['Message', 'The hook runs before the reload.']]))
    expect(detail.find('ol').attributes('aria-label')).toBe('Latest steps of Fix the cert-renewal hook')
    expect(detail.find('[data-testid="chat-background-open-run"]').attributes('href')).toBe('/chat?conversation=604')
  })

  // jsdom lays nothing out, so this pins what the browser run measured: one line beside the toggle, its foot on the
  // toggle's, covers no row's toggle or Stop at a 288 or 320 px rail, where the row's name in it made it two lines or
  // more and reached the Stops (JF-1296).
  it.each([
    { kind: 'a coding run', item: hook, words: ['Show steps', 'Hide steps'] },
    { kind: 'a subagent run', item: research, words: ['Show transcript', 'Hide transcript'] },
    { kind: 'a run named with as many characters as a label holds', item: { ...hook, name: 'x'.repeat(255) }, words: ['Show steps', 'Hide steps'] },
  ])('says what the toggle of $kind does in a one-line tip beside it, as it is pressed too, and names the run to a screen reader', async ({ item, words }) => {
    registerEndpoint('/api/subagent-runs/418/steps', () => [])
    serveConversation(603, [])
    serve([item])
    const w = await mountSection()
    const chevron = row(w, `${item.kind}#${item.id}`).find('[data-testid="chat-background-expand"]')
    const tip = () => {
      const said = document.body.querySelector('[role="tooltip"]')
      const placed = said?.closest('[data-side]')
      return [said?.textContent?.trim(), placed?.getAttribute('data-side'), placed?.getAttribute('data-align')]
    }

    chevron.element.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerType: 'mouse' }))
    await vi.waitFor(() => expect(tip()).toEqual([words[0], 'left', 'end']))
    expect(chevron.attributes('aria-label')).toBe(`${words[0]} of ${item.name}`)

    await chevron.trigger('click')
    await vi.waitFor(() => expect(tip()).toEqual([words[1], 'left', 'end']))
    expect(chevron.attributes('aria-label')).toBe(`${words[1]} of ${item.name}`)
  })

  // Near the rail's bottom edge the tip is held 8 px inside it, which beside the toggle puts it on the Stop above. jsdom
  // lays nothing out, so every size here is the browser's at the 288 px rail.
  const TOGGLE_LEFT = 250
  const STOP_LEFT = 218
  it.each([
    { where: '30 px above the rail\'s bottom edge', below: 30, right: TOGGLE_LEFT, foot: 738 },
    { where: '8 px above it', below: 8, right: TOGGLE_LEFT, foot: 760 },
    { where: '7 px above it', below: 7, right: STOP_LEFT, foot: 760 },
    { where: 'on it', below: 0, right: STOP_LEFT, foot: 760 },
    { where: 'cut by it', below: -12, right: STOP_LEFT, foot: 760 },
    { where: 'cut by it, under a row whose lines are between', below: -12, right: TOGGLE_LEFT, foot: 760, above: 'expanded' },
    { where: 'cut by it, under a row that is stopping', below: -12, right: TOGGLE_LEFT, foot: 760, above: 'stopping' },
    { where: 'cut by it, under no other row', below: -12, right: TOGGLE_LEFT, foot: 760, above: 'none' },
  ])('ends the tip of a toggle $where at $right px across and $foot px down, clear of the Stop above', async ({ below, right, foot, above }) => {
    registerEndpoint('/api/subagent-runs/418/steps', () => [])
    const upper = { ...hook, stopping: above === 'stopping' }
    serve(above === 'none' ? [research] : [upper, research])
    const w = await mountSection({ rail: true })
    if (above === 'expanded') await row(w, 'CODING#418').find('[data-testid="chat-background-expand"]').trigger('click')
    const toggle = row(w, 'SUBAGENT#41').find('[data-testid="chat-background-expand"]').element
    const top = 768 - below - 24
    const rail = new DOMRect(0, 0, 288, 768)
    const tip = new DOMRect(0, 0, 115, 34)
    const boxes = new Map<Element, DOMRect>([
      [document.documentElement, rail],
      [document.querySelector('#chat-rail-panel')!, rail],
      [toggle, new DOMRect(TOGGLE_LEFT, top, 24, 24)],
    ])
    const stopAbove = document.querySelector('[data-testid="chat-background-row-CODING#418"] [data-testid="chat-background-stop"]')
    if (stopAbove) boxes.set(stopAbove, new DOMRect(STOP_LEFT, top - 36, 56, 24))
    const boxOf = (el: Element) => boxes.get(el) ?? (el.matches('[data-reka-popper-content-wrapper]') ? tip : new DOMRect())
    const spies = [
      vi.spyOn(Element.prototype, 'getBoundingClientRect').mockImplementation(function (this: Element) {
        return boxOf(this)
      }),
      vi.spyOn(Element.prototype, 'clientWidth', 'get').mockImplementation(function (this: Element) {
        return boxOf(this).width
      }),
      vi.spyOn(Element.prototype, 'clientHeight', 'get').mockImplementation(function (this: Element) {
        return boxOf(this).height
      }),
      vi.spyOn(HTMLElement.prototype, 'offsetWidth', 'get').mockImplementation(function (this: HTMLElement) {
        return boxOf(this).width
      }),
      vi.spyOn(HTMLElement.prototype, 'offsetHeight', 'get').mockImplementation(function (this: HTMLElement) {
        return boxOf(this).height
      }),
    ]
    onTestFinished(() => spies.forEach(spy => spy.mockRestore()))

    toggle.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerType: 'mouse' }))

    await vi.waitFor(() => {
      const placed = document.body.querySelector('[role="tooltip"]')?.closest<HTMLElement>('[data-reka-popper-content-wrapper]')
      expect(placed?.style.transform).toBe(`translate(${right - tip.width}px, ${foot - tip.height}px)`)
    })
  })

  it('opens its icon-only chevron\'s tip on keyboard focus', async () => {
    registerEndpoint('/api/subagent-runs/418/steps', () => [])
    serve([hook])
    const w = await mountSection()
    const chevron = row(w, 'CODING#418').find('[data-testid="chat-background-expand"]')

    ;(chevron.element as HTMLButtonElement).focus()
    await chevron.trigger('focus')

    await vi.waitFor(() => expect(document.body.querySelector('[role="tooltip"]')?.textContent?.trim()).toBe('Show steps'))
  })

  it('offers no expansion for a scrape, a task run, or a subagent run that writes into this conversation', async () => {
    serve([crawl, digest, bgItem({ kind: 'SUBAGENT', id: 46, name: 'inline', childConversationId: 601 })])
    const w = await mountSection()

    expect(w.findAll('[data-testid="chat-background-expand"]')).toHaveLength(0)
  })
})

describe('ChatBackgroundSection — a scrape\'s whole address (JF-798)', () => {
  const PENANG = 'https://www.agoda.com/search?city=penang&checkIn=2026-12-12&checkOut=2026-12-14'
  const penang = bgItem({ kind: 'SCRAPE', id: 7, name: PENANG, agentName: 'bwapi', elapsedMs: 2_000 })
  const nameOf = (w: VueWrapper, key: string) => row(w, key).find('[data-testid="chat-background-name"]')
  const nameParts = (w: VueWrapper, key: string) => nameOf(w, key).findAll('[data-part]').map(p => [p.attributes('data-part'), p.text()])
  const tips = () => [...document.querySelectorAll('[role="tooltip"]')].map(t => t.textContent?.trim())
  async function settleTip() {
    await new Promise(resolve => setTimeout(resolve, 150))
    for (let i = 0; i < 20; i++) await flushPromises()
  }

  // jsdom lays nothing out, so this pins the parts and the classes that cut them, not what shows at each rail width.
  it('cuts a scrape\'s name in the middle: its site whole, the rest\'s first half giving way at its end and its second half at its start', async () => {
    serve([penang])
    const w = await mountSection()
    const name = nameOf(w, 'SCRAPE#7')

    expect(name.text()).toBe('agoda.com/search?city=penang&checkIn=2026-12-12&checkOut=2026-12-14')
    expect(nameParts(w, 'SCRAPE#7')).toEqual([
      ['site', 'agoda.com'],
      ['head', '/search?city=penang&checkIn=2'],
      ['tail', '026-12-12&checkOut=2026-12-14'],
    ])
    expect(name.classes()).toEqual(expect.arrayContaining(['flex', 'min-w-0']))
    expect(name.find('[data-part="site"]').classes()).toEqual(expect.arrayContaining(['shrink-0', 'max-w-full', 'truncate']))
    expect(name.find('[data-part="head"]').classes()).toEqual(expect.arrayContaining(['min-w-0', 'truncate']))
    expect(name.find('[data-part="tail"]').classes()).toEqual(expect.arrayContaining(['flex', 'min-w-0', 'justify-end', 'overflow-hidden']))
    expect(name.find('[data-part="tail"] > span').classes()).toEqual(expect.arrayContaining(['shrink-0', 'whitespace-nowrap']))
    expect(row(w, 'SCRAPE#7').find('[data-testid="chat-background-stop"]').attributes('aria-label'))
      .toBe('Stop agoda.com/search?city=penang&checkIn=2026-12-12&checkOut=2026-12-14')
  })

  it('keeps the end of each query, so two scrapes of one site that differ only there read apart', async () => {
    serve([penang, bgItem({ kind: 'SCRAPE', id: 8, name: PENANG.replace('2026-12-14', '2026-12-16'), elapsedMs: 1_000 })])
    const w = await mountSection()

    expect([nameParts(w, 'SCRAPE#7')[2], nameParts(w, 'SCRAPE#8')[2]])
      .toEqual([['tail', '026-12-12&checkOut=2026-12-14'], ['tail', '026-12-12&checkOut=2026-12-16']])
  })

  it('makes a scrape\'s name a tab stop whose tooltip gives its whole address on keyboard focus', async () => {
    serve([penang])
    const w = await mountSection()
    const name = nameOf(w, 'SCRAPE#7')
    expect([(name.element as HTMLElement).tabIndex, name.attributes('title')]).toEqual([0, undefined])

    ;(name.element as HTMLElement).focus()
    await name.trigger('focus')

    await vi.waitFor(() => expect(tips()).toEqual([PENANG]))
  })

  it('gives the whole address on mouse hover', async () => {
    serve([penang])
    const w = await mountSection()

    nameOf(w, 'SCRAPE#7').element.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerType: 'mouse' }))
    await settleTip()

    expect(tips()).toEqual([PENANG])
  })

  it('gives the whole address on a tap, since a touch neither hovers nor focuses', async () => {
    serve([penang])
    const w = await mountSection()

    nameOf(w, 'SCRAPE#7').element.dispatchEvent(new PointerEvent('click', { bubbles: true, pointerType: 'touch' }))
    await settleTip()

    expect(tips()).toEqual([PENANG])
  })

  describe('an address taller than the room beside its row', () => {
    // ScrapeJob.url holds 2,048 characters.
    const LONG = `${PENANG}&tracking=`.padEnd(2048, 'x')
    const tipText = () => document.querySelector<HTMLElement>('[data-testid="chat-background-address"]')!

    async function focusedTip(scrollHeight: number, clientHeight: number) {
      const boxes = stubScrollBoxes(el => el.dataset.testid === 'chat-background-address' ? { scrollHeight, clientHeight } : undefined)
      onTestFinished(() => boxes.restore())
      serve([{ ...penang, name: LONG }])
      const name = nameOf(await mountSection(), 'SCRAPE#7')
      ;(name.element as HTMLElement).focus()
      await name.trigger('focus')
      await vi.waitFor(() => expect(tips()).toEqual([LONG]))
      const press = (key: string) => {
        const event = new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true })
        name.element.dispatchEvent(event)
        return [event.defaultPrevented, tipText().scrollTop]
      }
      return { press }
    }

    it('scrolls inside its tip with the arrow keys, since a keyboard reader has no wheel', async () => {
      const { press } = await focusedTip(1140, 300)

      expect([tipText().textContent?.trim(), tipText().className.split(' ')])
        .toEqual([LONG, ['max-h-[calc(var(--reka-tooltip-content-available-height)-1.25rem)]', 'overflow-y-auto']])
      expect([press('ArrowDown'), press('ArrowDown'), press('ArrowUp')]).toEqual([[true, 40], [true, 80], [true, 40]])
    })

    it('takes the arrow keys once one pixel of the address is out of sight, and no other key', async () => {
      const { press } = await focusedTip(301, 300)

      expect([press('PageDown'), press('ArrowDown')]).toEqual([[false, 0], [true, 40]])
    })

    it('leaves the arrow keys to the rail while the whole address shows', async () => {
      const { press } = await focusedTip(300, 300)

      expect([press('ArrowDown'), press('ArrowUp')]).toEqual([[false, 0], [false, 0]])
    })
  })

  it('leaves the arrow keys to the rail while the tip is closed', async () => {
    serve([penang])
    const w = await mountSection()
    const event = new KeyboardEvent('keydown', { key: 'ArrowDown', bubbles: true, cancelable: true })

    nameOf(w, 'SCRAPE#7').element.dispatchEvent(event)

    expect([tips(), event.defaultPrevented]).toEqual([[], false])
  })

  it('does the same for a scrape that just ended, its kind still read first', async () => {
    serve([], [bgEnded(penang, 'FAILED', 'FAILED', 'Blocked by a captcha after 3 pages')])
    const w = await mountSection()
    const name = nameOf(w, 'SCRAPE#7')

    expect(name.text()).toBe('Scrape: agoda.com/search?city=penang&checkIn=2026-12-12&checkOut=2026-12-14')
    expect(nameParts(w, 'SCRAPE#7')).toEqual([
      ['site', 'agoda.com'],
      ['head', '/search?city=penang&checkIn=2'],
      ['tail', '026-12-12&checkOut=2026-12-14'],
    ])
    expect((name.element as HTMLElement).tabIndex).toBe(0)

    ;(name.element as HTMLElement).focus()
    await name.trigger('focus')

    await vi.waitFor(() => expect(tips()).toEqual([PENANG]))
  })

  it('shows a scrape named by its site alone whole, with nothing after it to cut', async () => {
    serve([crawl])
    const w = await mountSection()

    expect(nameParts(w, 'SCRAPE#7')).toEqual([['site', 'held.test']])
    expect((nameOf(w, 'SCRAPE#7').element as HTMLElement).tabIndex).toBe(0)
  })

  it('leaves every other kind\'s name as it was: cut at its end, no tab stop and no tip', async () => {
    serve([research, digest], [bgEnded(hook, 'STOPPED', 'KILLED', 'Stopped from the chat')])
    const w = await mountSection()

    for (const key of ['SUBAGENT#41', 'TASK#12', 'CODING#418']) {
      const name = nameOf(w, key)
      expect([key, (name.element as HTMLElement).tabIndex, name.findAll('[data-part]').length, name.classes('truncate')])
        .toEqual([key, -1, 0, true])
    }
    nameOf(w, 'TASK#12').element.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerType: 'mouse' }))
    await settleTip()
    expect(tips()).toEqual([])
  })
})
