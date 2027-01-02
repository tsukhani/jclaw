import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mockNuxtImport, mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h, ref, watch, type Ref } from 'vue'
import { setResponseStatus } from 'h3'
import { createFetchError } from 'ofetch'
import ConfirmDialog from '~/components/ConfirmDialog.vue'
import {
  ENDED_ROW_SHOWN_MS,
  formatElapsed,
  resetBackgroundWorkMemory,
  scrapeNameParts,
  useChatBackgroundWork,
  type BackgroundItem,
  type ChatBackgroundWork,
} from '~/composables/useChatBackgroundWork'
import { bgEnded, crawl, digest, hook, research } from './background-work-fixtures'

/**
 * useChatBackgroundWork (JF-207): the open conversation's background work as GET
 * /api/conversations/{id}/background-work lists it, re-read on each conversation.background_work event, with each
 * kind's Stop, the client's elapsed tick, the arrivals that light the unseen dot, the live region's line per ending and
 * the ten seconds an ended row shows.
 */

const bus = vi.hoisted(() => ({
  handlers: [] as Array<{ type: string, handler: (data: unknown) => void }>,
  opens: [] as Array<() => void>,
}))
vi.mock('~/composables/useEventBus', () => ({
  useEventBus: () => ({
    on: () => {},
    off: () => {},
    onEvent: (type: string, handler: (data: unknown) => void) => bus.handlers.push({ type, handler }),
    onOpen: (handler: () => void) => bus.opens.push(handler),
  }),
}))
function emit(type: string, data: unknown) {
  for (const h of bus.handlers) if (h.type === type) h.handler(data)
}
/** The bus connecting again after it was down, which replays none of the events it missed. */
function reconnect() {
  for (const handler of bus.opens) handler()
}

// A request that never gets a response. The in-process test server always answers, and the composable's $fetch is
// bound when Nuxt's #build/fetch.mjs loads, so a later stub of the global never reaches it.
const unreachable = vi.hoisted(() => new Set<string>())
mockNuxtImport('$fetch', () => (url: string, opts?: Record<string, unknown>) =>
  unreachable.has(url) ? Promise.reject(noResponseTo(url, opts)) : untypedFetch(url, opts))

// Nitro types $fetch per route; a plain string URL sends vue-tsc past its stack depth.
function untypedFetch(url: string, opts?: Record<string, unknown>) {
  return (globalThis.$fetch as unknown as (u: string, o?: Record<string, unknown>) => Promise<unknown>)(url, opts)
}

function noResponseTo(url: string, opts?: Record<string, unknown>) {
  return createFetchError({ request: url, options: opts ?? {}, error: new TypeError('fetch failed') } as never)
}

const listings = new Map<number, { running: BackgroundItem[], ended: BackgroundItem[] }>()
const reads = new Map<number, number>()
function serve(convo: number, running: BackgroundItem[], ended: BackgroundItem[] = []) {
  listings.set(convo, { running, ended })
}
function serveEndpoint(convo: number) {
  registerEndpoint(`/api/conversations/${convo}/background-work`, () => {
    reads.set(convo, (reads.get(convo) ?? 0) + 1)
    return { asOf: '2026-12-05T07:40:00Z', ...(listings.get(convo) ?? { running: [], ended: [] }) }
  })
}

async function mountWork(convo: Ref<number | null>, railShown?: Ref<boolean>) {
  let api!: ChatBackgroundWork
  const Host = defineComponent({
    setup() {
      api = useChatBackgroundWork(convo, railShown)
      return () => h('div', [h(ConfirmDialog)])
    },
  })
  const wrapper = await mountSuspended(Host)
  await flushPromises()
  return { wrapper, api }
}

const keys = (rows: { key: string }[]) => rows.map(r => r.key)

beforeEach(() => {
  bus.handlers.length = 0
  bus.opens.length = 0
  unreachable.clear()
  listings.clear()
  reads.clear()
  resetBackgroundWorkMemory()
  for (const convo of [601, 602]) serveEndpoint(convo)
})

afterEach(() => {
  const { _state, _resolve } = useConfirm()
  if (_state.open) _resolve(false)
  document.body.querySelectorAll('[role="dialog"]').forEach(el => el.remove())
  vi.useRealTimers()
  vi.restoreAllMocks()
})

describe('useChatBackgroundWork — the list', () => {
  it('lists the open conversation\'s running and ended work as the server answers it', async () => {
    serve(601, [research, crawl], [bgEnded(digest, 'COMPLETED', 'COMPLETED', 'Digest sent to 3 channels')])
    const { api } = await mountWork(ref(601))

    expect(keys(api.running.value)).toEqual(['SUBAGENT#41', 'SCRAPE#7'])
    expect(keys(api.ended.value)).toEqual(['TASK#12'])
    expect(api.ended.value[0]!.outcome).toBe('Digest sent to 3 channels')
    expect(api.loadedFor.value).toBe(601)
  })

  it('names a scrape by its address without the scheme or a leading www., and every other item as the server does', async () => {
    serve(601, [
      { ...crawl, name: 'https://www.agoda.com/search?city=17193&checkIn=2026-12-12' },
      { ...crawl, id: 8, name: 'http://held.test/' },
      { ...crawl, id: 9, name: 'https://wwwhotels.test/www.listing' },
      { ...crawl, id: 10, name: 'not a url' },
      { ...research, name: 'https://research.test/' },
    ])
    const { api } = await mountWork(ref(601))

    expect(api.running.value.map(r => r.name)).toEqual([
      'agoda.com/search?city=17193&checkIn=2026-12-12',
      'held.test',
      'wwwhotels.test/www.listing',
      'not a url',
      'https://research.test/',
    ])
  })

  it('keeps a scrape\'s whole address, scheme and "www." included, beside its shown name, and none for any other kind', async () => {
    const agoda = 'https://www.agoda.com/search?city=penang&checkIn=2026-12-12'
    serve(601, [{ ...crawl, name: agoda }, research, digest, hook], [bgEnded({ ...crawl, id: 6, name: 'http://held.test/' }, 'FAILED', 'FAILED', 'Blocked')])
    const { api } = await mountWork(ref(601))

    expect(api.running.value.map(r => [r.key, r.name, r.address])).toEqual([
      ['SCRAPE#7', 'agoda.com/search?city=penang&checkIn=2026-12-12', agoda],
      ['SUBAGENT#41', 'research', null],
      ['TASK#12', 'nightly-digest', null],
      ['CODING#418', 'Fix the cert-renewal hook', null],
    ])
    expect(api.ended.value.map(r => [r.key, r.name, r.address])).toEqual([['SCRAPE#6', 'held.test', 'http://held.test/']])
  })

  it('lists nothing and reads nothing while no conversation is open', async () => {
    const { api } = await mountWork(ref(null))

    expect(api.running.value).toEqual([])
    expect(api.loadedFor.value).toBeNull()
    expect([...reads.values()]).toEqual([])
  })

  it('leaves the conversation unread when its read fails, since work it could not read is not no work', async () => {
    const failed = vi.spyOn(console, 'error').mockImplementation(() => {})
    registerEndpoint('/api/conversations/601/background-work', (event) => {
      setResponseStatus(event, 500)
      return { type: 'error', code: 'internal', message: 'boom' }
    })
    const { api } = await mountWork(ref(601))

    await vi.waitFor(() => expect(failed).toHaveBeenCalledWith('Failed to load background work:', expect.anything()))
    await flushPromises()
    expect(api.loadedFor.value).toBeNull()
    expect(api.running.value).toEqual([])
  })

  it('reads the list again on its own conversation\'s event and not on another\'s', async () => {
    serve(601, [research])
    const { api } = await mountWork(ref(601))
    expect(reads.get(601)).toBe(1)

    serve(601, [research, crawl])
    emit('conversation.background_work', { conversationId: 602, kind: 'SCRAPE', id: 7, status: 'RUNNING' })
    await flushPromises()
    expect(reads.get(601)).toBe(1)

    emit('conversation.background_work', { conversationId: 601, kind: 'SCRAPE', id: 7, status: 'RUNNING' })
    await vi.waitFor(() => expect(keys(api.running.value)).toEqual(['SUBAGENT#41', 'SCRAPE#7']))
    expect(reads.get(601)).toBe(2)
  })

  it('reads the list again when the bus reconnects, so work that ended while it was down leaves the running list', async () => {
    serve(601, [research])
    const { api } = await mountWork(ref(601))

    // Its end event went out while the bus was down, and the bus replays nothing.
    serve(601, [], [bgEnded(research, 'COMPLETED', 'COMPLETED', '23 messages in 9 hours')])
    reconnect()
    await vi.waitFor(() => expect(api.running.value).toEqual([]))
    await flushPromises()

    expect(keys(api.ended.value)).toEqual(['SUBAGENT#41'])
    expect(api.ended.value[0]!.outcome).toBe('23 messages in 9 hours')
    expect(api.announcement.value).toBe('research completed')
  })

  it('shows the conversation that opened, not a read of the last one that answers late', async () => {
    let release!: () => void
    const held = new Promise<void>((resolve) => {
      release = resolve
    })
    let lateAnswered = false
    registerEndpoint('/api/conversations/601/background-work', async () => {
      await held
      lateAnswered = true
      return { asOf: '2026-12-05T07:40:00Z', running: [research], ended: [] }
    })
    serve(602, [crawl])
    const convo = ref<number | null>(601)
    const { api } = await mountWork(convo)

    convo.value = 602
    await vi.waitFor(() => expect(api.loadedFor.value).toBe(602))
    release()
    await vi.waitFor(() => expect(lateAnswered).toBe(true))
    await new Promise(resolve => setTimeout(resolve, 50))

    expect(api.loadedFor.value).toBe(602)
    expect(keys(api.running.value)).toEqual(['SCRAPE#7'])
  })
})

describe('useChatBackgroundWork — elapsed time', () => {
  it('ticks a running item\'s time on from the server\'s figure and holds a paused or ended one', async () => {
    vi.useFakeTimers({ toFake: ['Date', 'setInterval', 'clearInterval'] })
    const paused = { ...crawl, status: 'PAUSED' as const, recordedStatus: 'PAUSED', outcome: 'paused by the operator' }
    serve(601, [research, paused], [bgEnded(digest, 'FAILED', 'FAILED', 'No answer from the PMS API in 5 min')])
    const { api } = await mountWork(ref(601))

    vi.advanceTimersByTime(3_000)

    expect(api.elapsedMs(api.running.value[0]!)).toBe(51_000)
    expect(formatElapsed(api.elapsedMs(api.running.value[0]!))).toBe('0:51')
    expect(api.elapsedMs(api.running.value[1]!)).toBe(2_000)
    expect(api.elapsedMs(api.ended.value[0]!)).toBe(97_000)
  })

  it('counts how long a coding run has sent nothing, from the server\'s figure and then from its latest step', async () => {
    vi.useFakeTimers({ toFake: ['Date', 'setInterval', 'clearInterval'] })
    serve(601, [{ ...hook, quietMs: 30_000 }, research])
    const { api } = await mountWork(ref(601))
    const coding = () => api.running.value[0]!
    expect(api.quietMs(coding())).toBe(30_000)
    expect(api.quietMs(api.running.value[1]!)).toBeNull()

    vi.advanceTimersByTime(5_000)
    expect(api.quietMs(coding())).toBe(35_000)

    emit('codingrun.step', { runId: 999, kind: 'thought' })
    expect([api.quietMs(coding()), coding().thinking]).toEqual([35_000, false])

    emit('codingrun.step', { runId: hook.id, kind: 'thought' })
    expect([api.quietMs(coding()), coding().thinking]).toEqual([0, true])
    vi.advanceTimersByTime(3_000)
    expect(api.quietMs(coding())).toBe(3_000)

    emit('codingrun.step', { runId: hook.id, kind: 'tool_call' })
    expect([api.quietMs(coding()), coding().thinking]).toEqual([0, false])

    serve(601, [{ ...hook, quietMs: 70_000, thinking: true }, research])
    emit('conversation.background_work', { conversationId: 601 })
    await vi.waitFor(() => expect([api.quietMs(coding()), coding().thinking]).toEqual([70_000, true]))
  })

  it('writes minutes and seconds, and hours past the hour', () => {
    expect(formatElapsed(0)).toBe('0:00')
    expect(formatElapsed(59_999)).toBe('0:59')
    expect(formatElapsed(60_000)).toBe('1:00')
    expect(formatElapsed(3_599_000)).toBe('59:59')
    expect(formatElapsed(3_600_000)).toBe('1:00:00')
    expect(formatElapsed(3_723_000)).toBe('1:02:03')
  })
})

describe('useChatBackgroundWork — arrivals and announcements', () => {
  it('counts no arrival and announces nothing for the conversation\'s first read', async () => {
    serve(601, [research], [bgEnded(digest, 'FAILED', 'FAILED', 'boom')])
    const { api } = await mountWork(ref(601))

    expect(api.arrivals.value).toBe(0)
    expect(api.announcement.value).toBe('')
  })

  it('counts no arrival and announces nothing for the first read that answers after a failed one', async () => {
    let fail = true
    registerEndpoint('/api/conversations/601/background-work', (event) => {
      if (fail) {
        setResponseStatus(event, 500)
        return { type: 'error', code: 'internal', message: 'boom' }
      }
      return { asOf: '2026-12-05T07:40:00Z', ...listings.get(601)! }
    })
    const failed = vi.spyOn(console, 'error').mockImplementation(() => {})
    const { api } = await mountWork(ref(601))
    await vi.waitFor(() => expect(failed).toHaveBeenCalledWith('Failed to load background work:', expect.anything()))

    // JClaw was restarting when the conversation opened; the work and its endings predate the operator's look.
    fail = false
    serve(601, [research], [bgEnded(digest, 'FAILED', 'FAILED', 'No answer from the PMS API in 5 min')])
    reconnect()
    await vi.waitFor(() => expect(keys(api.running.value)).toEqual(['SUBAGENT#41']))
    await flushPromises()

    expect(keys(api.ended.value)).toEqual(['TASK#12'])
    expect(api.arrivals.value).toBe(0)
    expect(api.announcement.value).toBe('')

    // What changes after that read is news.
    serve(601, [], [bgEnded(research, 'COMPLETED', 'COMPLETED', null), bgEnded(digest, 'FAILED', 'FAILED', 'No answer from the PMS API in 5 min')])
    await api.refresh()
    await flushPromises()

    expect(api.arrivals.value).toBe(1)
    expect(api.announcement.value).toBe('research completed')
  })

  it('counts work that starts as an arrival, and announces nothing for it', async () => {
    serve(601, [research])
    const { api } = await mountWork(ref(601))

    serve(601, [research, crawl])
    await api.refresh()
    await flushPromises()

    expect(api.arrivals.value).toBe(1)
    expect(api.announcement.value).toBe('')
  })

  it('announces each ending in one line, a failure with its reason', async () => {
    serve(601, [research, crawl, digest])
    const { api } = await mountWork(ref(601))

    serve(601, [digest], [
      bgEnded(crawl, 'FAILED', 'FAILED', 'Blocked by a captcha after 3 pages'),
      bgEnded(research, 'COMPLETED', 'COMPLETED', '23 messages in 9 hours'),
    ])
    await api.refresh()
    await flushPromises()

    expect(api.arrivals.value).toBe(1)
    expect(api.announcement.value)
      .toBe('held.test failed: Blocked by a captcha after 3 pages. research completed')
  })

  it('announces work that started and ended between two reads, and names a stop and a time limit', async () => {
    serve(601, [research])
    const { api } = await mountWork(ref(601))

    serve(601, [], [bgEnded(digest, 'TIMED_OUT', 'CANCELLED', 'Stopped at its time limit'), bgEnded(research, 'STOPPED', 'KILLED', 'Stopped from the chat')])
    await api.refresh()
    await flushPromises()

    expect(api.announcement.value).toBe('nightly-digest timed out. research stopped')
  })

  it('says nothing for an ended row it already listed', async () => {
    serve(601, [research], [bgEnded(digest, 'COMPLETED', 'COMPLETED', null)])
    const { api } = await mountWork(ref(601))

    await api.refresh()
    await flushPromises()

    expect(api.arrivals.value).toBe(0)
    expect(api.announcement.value).toBe('')
  })

  // A task run's fire can finish after the operator's cancel closed it, and overwrite STOPPED (TaskRunSink).
  it('says nothing when an ended row it already listed is read again with another outcome, and shows the new one', async () => {
    serve(601, [], [bgEnded(digest, 'STOPPED', 'CANCELLED', 'Canceled by operator')])
    const { api } = await mountWork(ref(601))

    serve(601, [], [bgEnded(digest, 'COMPLETED', 'COMPLETED', 'Digest sent to 3 channels')])
    await api.refresh()
    await flushPromises()

    expect(api.arrivals.value).toBe(0)
    expect(api.announcement.value).toBe('')
    expect(api.ended.value.map(r => `${r.key} ${r.status} ${r.outcome}`)).toEqual(['TASK#12 COMPLETED Digest sent to 3 channels'])
  })
})

describe('useChatBackgroundWork — what arrives while the rail is out of view', () => {
  it('marks work that starts while the rail is hidden, until the rail shows again', async () => {
    serve(601, [research])
    const railShown = ref(false)
    const { api } = await mountWork(ref(601), railShown)
    expect(api.arrivedWhileHidden.value).toBe(false)

    serve(601, [research, crawl])
    await api.refresh()
    await flushPromises()
    expect(api.arrivedWhileHidden.value).toBe(true)

    railShown.value = true
    await flushPromises()
    expect(api.arrivedWhileHidden.value).toBe(false)
  })

  it('marks work that ends while the rail is hidden', async () => {
    serve(601, [research, crawl])
    const { api } = await mountWork(ref(601), ref(false))

    serve(601, [research], [bgEnded(crawl, 'FAILED', 'FAILED', 'Blocked by a captcha after 3 pages')])
    await api.refresh()
    await flushPromises()

    expect(api.arrivals.value).toBe(1)
    expect(api.arrivedWhileHidden.value).toBe(true)
  })

  it('marks nothing for a change made while the rail shows, nor for a read that changes nothing while it is hidden', async () => {
    serve(601, [research])
    const railShown = ref(true)
    const { api } = await mountWork(ref(601), railShown)

    serve(601, [research, crawl])
    await api.refresh()
    await flushPromises()
    expect(api.arrivals.value).toBe(1)
    expect(api.arrivedWhileHidden.value).toBe(false)

    railShown.value = false
    await api.refresh()
    await flushPromises()
    expect(api.arrivals.value).toBe(1)
    expect(api.arrivedWhileHidden.value).toBe(false)
  })

  it('marks nothing for a conversation\'s first read, and forgets the mark when another conversation opens', async () => {
    serve(601, [research])
    serve(602, [crawl], [bgEnded(digest, 'FAILED', 'FAILED', 'boom')])
    const convo = ref<number | null>(601)
    const { api } = await mountWork(convo, ref(false))
    serve(601, [research, crawl])
    await api.refresh()
    await flushPromises()
    expect(api.arrivedWhileHidden.value).toBe(true)

    convo.value = 602
    await vi.waitFor(() => expect(api.loadedFor.value).toBe(602))

    expect(api.arrivedWhileHidden.value).toBe(false)
  })
})

describe('useChatBackgroundWork — Stop', () => {
  function serveStops() {
    const posts: Array<{ url: string, body: unknown }> = []
    for (const url of ['/api/subagent-runs/41/kill', '/api/subagent-runs/418/kill', '/api/scrape-jobs/7/cancel', '/api/task-runs/12/cancel']) {
      registerEndpoint(url, {
        method: 'POST',
        handler: async (event) => {
          const { readBody } = await import('h3')
          posts.push({ url, body: await readBody(event) })
          return {}
        },
      })
    }
    return posts
  }

  it('stops a subagent run through its kill, saying where, and a scrape and a task run through their cancels', async () => {
    const posts = serveStops()
    serve(601, [research, crawl, digest])
    const { api } = await mountWork(ref(601))
    const [r, c, d] = api.running.value

    await api.stop(r!)
    await api.stop(c!)
    await api.stop(d!)

    expect(posts).toEqual([
      { url: '/api/subagent-runs/41/kill', body: { reason: 'Stopped from the chat' } },
      { url: '/api/scrape-jobs/7/cancel', body: {} },
      { url: '/api/task-runs/12/cancel', body: {} },
    ])
  })

  it('asks before it kills a coding run, and kills it once confirmed', async () => {
    const posts = serveStops()
    serve(601, [hook])
    const { api } = await mountWork(ref(601))

    const stopping = api.stop(api.running.value[0]!)
    await flushPromises()
    expect(document.body.textContent).toContain('Stop coding run "Fix the cert-renewal hook"? The external harness will be force-terminated.')
    expect(posts).toEqual([])
    Array.from(document.body.querySelectorAll<HTMLButtonElement>('button')).find(b => b.textContent?.trim() === 'Kill run')!.click()
    await stopping

    expect(posts).toEqual([{ url: '/api/subagent-runs/418/kill', body: { reason: 'Stopped from the chat' } }])
  })

  it('sends nothing when the coding run\'s confirmation is canceled', async () => {
    const posts = serveStops()
    serve(601, [hook])
    const { api } = await mountWork(ref(601))

    const stopping = api.stop(api.running.value[0]!)
    await flushPromises()
    Array.from(document.body.querySelectorAll<HTMLButtonElement>('button')).find(b => b.textContent?.trim() === 'Cancel')!.click()
    await stopping

    expect(posts).toEqual([])
    expect(api.isStopping(api.running.value[0]!)).toBe(false)
  })

  it('shows the row stopping from the press until its work leaves the running list', async () => {
    let answer!: () => void
    const answered = new Promise<void>((resolve) => {
      answer = resolve
    })
    registerEndpoint('/api/subagent-runs/41/kill', { method: 'POST', handler: async () => {
      await answered
      return { killed: true, status: 'KILLED', message: 'killed' }
    } })
    serve(601, [research])
    const { api } = await mountWork(ref(601))

    const stopping = api.stop(api.running.value[0]!)
    await flushPromises()
    expect(api.isStopping(api.running.value[0]!)).toBe(true)

    // Until a read lists it ended, the row keeps saying so.
    answer()
    await stopping
    expect(api.isStopping(api.running.value[0]!)).toBe(true)

    serve(601, [], [bgEnded(research, 'STOPPED', 'KILLED', 'Stopped from the chat')])
    await api.refresh()
    expect(api.running.value).toEqual([])
    expect(api.ended.value[0]!.outcome).toBe('Stopped from the chat')
  })

  it('shows a scrape stopping on the server\'s word alone, as another tab sees it', async () => {
    serve(601, [{ ...crawl, stopping: true }])
    const { api } = await mountWork(ref(601))

    expect(api.isStopping(api.running.value[0]!)).toBe(true)
  })

  it('says why a Stop failed, announces it, and offers Stop again', async () => {
    registerEndpoint('/api/subagent-runs/41/kill', { method: 'POST', handler: (event) => {
      setResponseStatus(event, 500)
      return { type: 'error', code: 'internal', message: 'boom' }
    } })
    serve(601, [research])
    const { api } = await mountWork(ref(601))

    await api.stop(api.running.value[0]!)
    await flushPromises()

    expect(api.isStopping(api.running.value[0]!)).toBe(false)
    expect(api.stopError(api.running.value[0]!)).toBe('Couldn\'t stop it: JClaw hit an error.')
    expect(api.announcement.value).toBe('Couldn\'t stop research: JClaw hit an error.')
  })

  it('says JClaw didn\'t answer a Stop that got no response, and announces it', async () => {
    unreachable.add('/api/task-runs/12/cancel')
    serve(601, [digest])
    const { api } = await mountWork(ref(601))
    const said = heard(api)

    await api.stop(api.running.value[0]!)
    await flushPromises()

    expect(keys(api.running.value)).toEqual(['TASK#12'])
    expect(api.isStopping(api.running.value[0]!)).toBe(false)
    expect(api.stopError(api.running.value[0]!)).toBe('Couldn\'t stop it: JClaw didn\'t answer.')
    expect(said).toEqual(['Couldn\'t stop nightly-digest: JClaw didn\'t answer.'])
  })

  it('gives the server\'s reason for a refused Stop', async () => {
    registerEndpoint('/api/scrape-jobs/7/cancel', { method: 'POST', handler: (event) => {
      setResponseStatus(event, 403)
      return { type: 'error', code: 'agent_scope', message: 'Scrape job 7 belongs to another agent.' }
    } })
    serve(601, [crawl])
    const { api } = await mountWork(ref(601))

    await api.stop(api.running.value[0]!)
    await flushPromises()

    expect(api.stopError(api.running.value[0]!)).toBe('Couldn\'t stop it: Scrape job 7 belongs to another agent.')
  })

  // POST /api/task-runs/{id}/cancel answers a run that is no longer RUNNING with Play's bare badRequest(): a 400
  // whose body is the framework's text, not an ApiResponses envelope (ApiTasksControllerCancelRunTest).
  function refuseTaskRunCancelAsPlayDoes(onRefusal: () => void = () => {}) {
    registerEndpoint('/api/task-runs/12/cancel', { method: 'POST', handler: (event) => {
      onRefusal()
      setResponseStatus(event, 400)
      return 'Bad request'
    } })
  }

  function heard(api: ChatBackgroundWork): string[] {
    const said: string[] = []
    watch(api.announcement, (text) => {
      if (text) said.push(text)
    }, { flush: 'sync' })
    return said
  }

  it('treats a refused Stop on work that had already ended as no failure, and shows how it ended', async () => {
    refuseTaskRunCancelAsPlayDoes(() => serve(601, [], [bgEnded(digest, 'COMPLETED', 'COMPLETED', 'Digest sent')]))
    serve(601, [digest])
    const { api } = await mountWork(ref(601))
    const said = heard(api)

    await api.stop(api.running.value[0]!)
    await flushPromises()

    expect(api.running.value).toEqual([])
    expect(keys(api.ended.value)).toEqual(['TASK#12'])
    expect(api.stopError(api.ended.value[0]!)).toBeNull()
    expect(said).toEqual(['nightly-digest completed'])
  })

  it('says JClaw refused a Stop whose refusal carries no reason, while the work still runs', async () => {
    refuseTaskRunCancelAsPlayDoes()
    serve(601, [digest])
    const { api } = await mountWork(ref(601))
    const said = heard(api)

    await api.stop(api.running.value[0]!)
    await flushPromises()

    expect(keys(api.running.value)).toEqual(['TASK#12'])
    expect(api.isStopping(api.running.value[0]!)).toBe(false)
    expect(api.stopError(api.running.value[0]!)).toBe('Couldn\'t stop it: JClaw refused it (400).')
    expect(said).toEqual(['Couldn\'t stop nightly-digest: JClaw refused it (400).'])
  })

  it('reads the list again before it says a Stop failed', async () => {
    registerEndpoint('/api/scrape-jobs/7/cancel', { method: 'POST', handler: (event) => {
      serve(601, [], [bgEnded(crawl, 'COMPLETED', 'SUCCEEDED', 'Scraped 3 pages')])
      setResponseStatus(event, 409)
      return { type: 'error', code: 'conflict', message: 'Scrape job 7 has already finished.' }
    } })
    serve(601, [crawl])
    const { api } = await mountWork(ref(601))
    const said = heard(api)
    const before = reads.get(601)!

    await api.stop(api.running.value[0]!)
    await flushPromises()

    expect(reads.get(601)).toBe(before + 1)
    expect(api.stopError(api.ended.value[0]!)).toBeNull()
    expect(said).toEqual(['held.test completed'])
  })

  it('lets a read an event began after a refused Stop decide it, when that read supersedes the Stop\'s own', async () => {
    const held: Array<() => void> = []
    let hold = false
    registerEndpoint('/api/conversations/601/background-work', async () => {
      if (hold) await new Promise<void>(resolve => held.push(resolve))
      return { asOf: '2026-12-05T07:40:00Z', ...listings.get(601)! }
    })
    // The run ended just before its cancel arrived, and its end event reaches the page after the refusal does.
    refuseTaskRunCancelAsPlayDoes(() => {
      serve(601, [], [bgEnded(digest, 'COMPLETED', 'COMPLETED', 'Digest sent')])
      hold = true
    })
    serve(601, [digest])
    const { api } = await mountWork(ref(601))
    const said = heard(api)

    const stopping = api.stop(api.running.value[0]!)
    await vi.waitFor(() => expect(held).toHaveLength(1))
    emit('conversation.background_work', { conversationId: 601, kind: 'TASK', id: 12, status: 'COMPLETED' })
    await vi.waitFor(() => expect(held).toHaveLength(2))
    // The Stop's own read answers first, and is discarded as older than the event's.
    held[0]!()
    await new Promise(resolve => setTimeout(resolve, 50))
    held[1]!()
    await stopping
    await vi.waitFor(() => expect(api.running.value).toEqual([]))
    await flushPromises()

    expect(keys(api.ended.value)).toEqual(['TASK#12'])
    expect(api.stopError(api.ended.value[0]!)).toBeNull()
    expect(said).toEqual(['nightly-digest completed'])
  })
})

describe('useChatBackgroundWork — how an ended row leaves', () => {
  it('keeps an ended row until it has been seen for ten seconds', async () => {
    serve(601, [], [bgEnded(research, 'FAILED', 'FAILED', 'boom')])
    const { api } = await mountWork(ref(601))
    const row = api.ended.value[0]!

    api.seen(row, ENDED_ROW_SHOWN_MS - 1)
    expect(keys(api.ended.value)).toEqual(['SUBAGENT#41'])

    api.seen(row, 1)
    expect(api.ended.value).toEqual([])
  })

  it('keeps a row it dropped gone when its conversation opens again', async () => {
    serve(601, [], [bgEnded(research, 'FAILED', 'FAILED', 'boom')])
    serve(602, [crawl])
    const convo = ref<number | null>(601)
    const { api } = await mountWork(convo)
    api.seen(api.ended.value[0]!, ENDED_ROW_SHOWN_MS)

    convo.value = 602
    await vi.waitFor(() => expect(api.loadedFor.value).toBe(602))
    convo.value = 601
    await vi.waitFor(() => expect(api.loadedFor.value).toBe(601))

    expect(api.ended.value).toEqual([])
  })

  it('counts each conversation\'s rows apart', async () => {
    serve(601, [], [bgEnded(research, 'FAILED', 'FAILED', 'boom')])
    serve(602, [], [bgEnded(research, 'FAILED', 'FAILED', 'boom')])
    const convo = ref<number | null>(601)
    const { api } = await mountWork(convo)
    api.seen(api.ended.value[0]!, ENDED_ROW_SHOWN_MS)

    convo.value = 602
    await vi.waitFor(() => expect(api.loadedFor.value).toBe(602))

    expect(keys(api.ended.value)).toEqual(['SUBAGENT#41'])
  })

  it('forgets a dropped row once the server no longer lists it', async () => {
    serve(601, [], [bgEnded(research, 'FAILED', 'FAILED', 'boom')])
    const { api } = await mountWork(ref(601))
    api.seen(api.ended.value[0]!, ENDED_ROW_SHOWN_MS)

    serve(601, [])
    await api.refresh()
    serve(601, [], [bgEnded(research, 'FAILED', 'FAILED', 'boom')])
    await api.refresh()

    expect(keys(api.ended.value)).toEqual(['SUBAGENT#41'])
  })

  it('keeps a row it dropped gone after the page reloads in the same tab, and the rows it did not drop listed', async () => {
    serve(601, [], [bgEnded(research, 'FAILED', 'FAILED', 'boom'), bgEnded(crawl, 'COMPLETED', 'COMPLETED', null)])
    const first = await mountWork(ref(601))
    first.api.seen(first.api.ended.value[0]!, ENDED_ROW_SHOWN_MS)
    first.wrapper.unmount()
    resetBackgroundWorkMemory('page')

    const { api } = await mountWork(ref(601))

    expect(keys(api.ended.value)).toEqual(['SCRAPE#7'])
  })

  it('forgets after a reload a dropped row the server stopped listing before it', async () => {
    serve(601, [], [bgEnded(research, 'FAILED', 'FAILED', 'boom')])
    const first = await mountWork(ref(601))
    first.api.seen(first.api.ended.value[0]!, ENDED_ROW_SHOWN_MS)
    serve(601, [])
    await first.api.refresh()
    first.wrapper.unmount()
    resetBackgroundWorkMemory('page')

    serve(601, [], [bgEnded(research, 'FAILED', 'FAILED', 'boom')])
    const { api } = await mountWork(ref(601))

    expect(keys(api.ended.value)).toEqual(['SUBAGENT#41'])
  })

  it('lists every ended row after a reload when what the tab kept is unreadable', async () => {
    serve(601, [], [bgEnded(research, 'FAILED', 'FAILED', 'boom')])
    const first = await mountWork(ref(601))
    first.api.seen(first.api.ended.value[0]!, ENDED_ROW_SHOWN_MS)
    first.wrapper.unmount()
    resetBackgroundWorkMemory('page')
    for (let i = 0; i < sessionStorage.length; i++) sessionStorage.setItem(sessionStorage.key(i)!, '{"not": "a list"')

    const { api } = await mountWork(ref(601))

    expect(keys(api.ended.value)).toEqual(['SUBAGENT#41'])
  })
})

describe('scrapeNameParts — where a scrape\'s shown name is cut', () => {
  it('keeps the site whole and splits the rest at its middle, the first half taking the odd character', () => {
    expect(scrapeNameParts('agoda.com/search?city=penang&checkIn=2026-12-12&checkOut=2026-12-14')).toEqual({
      site: 'agoda.com',
      head: '/search?city=penang&checkIn=2',
      tail: '026-12-12&checkOut=2026-12-14',
    })
    expect(scrapeNameParts('held.test/ab')).toEqual({ site: 'held.test', head: '/a', tail: 'b' })
    expect(scrapeNameParts('held.test/abc')).toEqual({ site: 'held.test', head: '/a', tail: 'bc' })
  })

  it('ends the site at a query or a fragment as well as at a path', () => {
    expect(scrapeNameParts('held.test?q=12')).toEqual({ site: 'held.test', head: '?q=', tail: '12' })
    expect(scrapeNameParts('held.test#top')).toEqual({ site: 'held.test', head: '#t', tail: 'op' })
  })

  it('leaves nothing to cut for a site alone, and puts a one-character rest before the cut', () => {
    expect(scrapeNameParts('held.test')).toEqual({ site: 'held.test', head: '', tail: '' })
    expect(scrapeNameParts('held.test/')).toEqual({ site: 'held.test', head: '/', tail: '' })
    expect(scrapeNameParts('')).toEqual({ site: '', head: '', tail: '' })
  })

  it('never splits a character that takes two UTF-16 units', () => {
    expect(scrapeNameParts('held.test/\u{1D11E}a')).toEqual({ site: 'held.test', head: '/\u{1D11E}', tail: 'a' })
  })
})
