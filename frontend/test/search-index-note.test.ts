import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type DOMWrapper } from '@vue/test-utils'
import { defineComponent, h, type Component } from 'vue'
import { clearNuxtData } from '#app'
import { getQuery, readBody, setResponseStatus, type H3Event } from 'h3'
import ConfirmDialog from '~/components/ConfirmDialog.vue'
import Conversations from '~/pages/conversations/index.vue'
import Memories from '~/pages/memories.vue'
import Reminders from '~/pages/reminders.vue'
import Subagents from '~/pages/subagents.vue'
import Tasks from '~/pages/tasks.vue'
import type { SearchIndexState } from '~/utils/search-index'
import { FINISHED, IDLE, MEMORIES_FAILED, NOT_OPENED, failedAt, rebuildingAt } from './search-index-fixtures'

/**
 * The note under the search box of the five pages whose text search reads the search index (JF-900): while the index is
 * short it says that matches can be missing, and once the rebuild has ended or failed the page runs the search on screen
 * again before anything calls its rows up to date. "Delete all matching" waits for that search, since the server searches
 * again as it deletes.
 */

const bus = vi.hoisted(() => ({
  handlers: [] as Array<{ type: string, handler: (data: unknown, type: string) => void }>,
  opened: [] as Array<() => void>,
}))
vi.mock('~/composables/useEventBus', () => ({
  useEventBus: () => {
    const on = (type: string, handler: (data: unknown, type: string) => void) => {
      bus.handlers.push({ type, handler })
    }
    return { on, off: () => {}, onEvent: on, onOpen: (handler: () => void) => bus.opened.push(handler) }
  },
}))
function emitBus(type: string, data: unknown = {}) {
  for (const entry of bus.handlers) {
    if (entry.type === type) entry.handler(data, type)
  }
}
/** The server's news, as the event stream brings it. */
async function hear(state: SearchIndexState) {
  emitBus('search.index', state)
  await flushPromises()
}

const REFUSAL = {
  type: 'error',
  code: 'search_index_rebuilding',
  message: 'The search index is still being rebuilt, so this delete could take more than the list shows. Try again when it ends.',
  template: {
    whatBroke: 'The delete was refused. Nothing was deleted.',
    whatToCheck: 'Settings > Database shows how far the rebuild has got.',
    howToRetry: 'When the rebuild ends, the page runs your search again. Check the new count, then delete.',
  },
}

/**
 * What the server holds. `found` is how many rows a text search finds, `search` how it is answered: 'hold' keeps the
 * request in `held` until the test releases it. `index` null fails the state's route, and while `holdIndex` its answer,
 * taken as the request arrives, waits in `held` too.
 */
let server: {
  index: SearchIndexState | null
  holdIndex: boolean
  found: number
  search: 'ok' | 'fail' | 'hold'
  refuseDeletes: boolean
  held: Array<() => void>
  searches: string[]
  indexReads: number
  deletes: unknown[]
}

const row = (id: number) => ({
  id, agentId: 1, agentName: 'main', channelType: 'web', peerId: null, messageCount: 2, preview: `Invoice ${id}`,
  createdAt: '2026-12-20T08:00:00Z', updatedAt: '2026-12-20T08:30:00Z',
})
const run = (id: number) => ({
  id, parentAgentId: 1, parentAgentName: 'main', childAgentId: 2, childAgentName: 'helper', parentConversationId: 5,
  parentTaskRunId: null, parentTaskName: null, childConversationId: 6, mode: 'session', status: 'COMPLETED',
  startedAt: '2026-12-20T09:00:00Z', endedAt: '2026-12-20T09:00:30Z', outcome: 'Done.', outcomeTruncated: false,
})
const task = (id: number) => ({
  id, name: `invoice-${id}`, type: 'SCHEDULED', status: 'PENDING', paused: false, description: 'Send the invoice.',
  agentName: 'main', nextRunAt: null, retryCount: 0, maxRetries: 3, runningRunId: null, delivery: null,
})
const memory = (id: number) => ({
  id: String(id), agentName: 'main', text: `Invoice fact ${id}`, category: 'fact', importance: 0.5,
  createdAt: '2026-12-20T08:00:00Z', supersededAt: null, supersededById: null,
  provenance: {
    sourceConversationId: null, sourceMessageId: null, actor: 'main', authorType: 'HUMAN_TURN', derived: false, derivations: [],
    corroborationCount: 1, verifications: [], trustTier: 'UNVERIFIED', graphTier: 'TENTATIVE',
  },
})
const hit = (id: number) => ({
  messageId: id, role: 'assistant', snippet: `invoice ${id}`, createdAt: '2026-12-20T06:00:05Z', taskRunId: 7, taskId: 1,
  taskName: 'invoice-1', agentId: 1, agentName: 'main',
})

const ALL_ROWS = 6
/** Answers a list: every row, or for a text search what the index holds of it as the request arrives. */
async function list(event: H3Event, make: (id: number) => unknown): Promise<unknown> {
  const text = String(getQuery(event).q ?? '')
  const count = text ? server.found : ALL_ROWS
  if (text) {
    server.searches.push(event.path)
    const how = server.search
    if (how === 'hold') await new Promise<void>(release => server.held.push(release))
    if (how === 'fail') {
      setResponseStatus(event, 500)
      return { type: 'error', code: 'internal_error', message: 'An internal error occurred.' }
    }
  }
  event.node.res.setHeader('x-total-count', String(count))
  return Array.from({ length: count }, (_, i) => make(i + 1))
}
async function remove(event: H3Event): Promise<unknown> {
  server.deletes.push(await readBody(event))
  if (!server.refuseDeletes) return { deleted: server.found }
  setResponseStatus(event, 503)
  return REFUSAL
}

registerEndpoint('/api/agents', () => [
  { id: 1, name: 'main', enabled: true, isMain: true, modelProvider: 'openrouter', modelId: 'gpt-4.1' },
])
// The auth middleware reads a 200 here as signed in; without it a route option lands on /login.
registerEndpoint('/api/config', () => ({ entries: [] }))
registerEndpoint('/api/search/index', async (event: H3Event) => {
  server.indexReads++
  const answer = server.index
  if (server.holdIndex) await new Promise<void>(release => server.held.push(release))
  if (answer) return answer
  setResponseStatus(event, 500)
  return { type: 'error', code: 'internal_error', message: 'An internal error occurred.' }
})
registerEndpoint('/api/conversations/tags', () => [])
registerEndpoint('/api/conversations/groups', async (event: H3Event) => {
  const members = await list(event, row)
  return Array.isArray(members) ? [{ label: 'Invoices', size: members.length, conversations: members }] : members
})
registerEndpoint('/api/conversations', {
  method: 'GET',
  handler: (event: H3Event) => {
    const { active, pinned } = getQuery(event)
    return active === 'true' || pinned === 'true' ? [] : list(event, row)
  },
})
registerEndpoint('/api/conversations', { method: 'DELETE', handler: remove })
registerEndpoint('/api/subagent-runs', { method: 'GET', handler: (event: H3Event) => list(event, run) })
registerEndpoint('/api/subagent-runs', { method: 'DELETE', handler: remove })
registerEndpoint('/api/tasks', (event: H3Event) => list(event, task))
registerEndpoint('/api/tasks/stats', () => ({
  runsToday: 1, successRate: 1, avgDurationMs: 1000, pendingCount: 1, runningCount: 0, pausedCount: 0, activeCount: 0, failedCount: 0,
}))
registerEndpoint('/api/task-runs/recent', () => [])
registerEndpoint('/api/task-runs/search', (event: H3Event) => list(event, hit))
registerEndpoint('/api/memories', { method: 'GET', handler: (event: H3Event) => list(event, memory) })
registerEndpoint('/api/memories', { method: 'DELETE', handler: remove })

beforeEach(() => {
  clearNuxtData()
  localStorage.clear()
  bus.handlers.length = 0
  bus.opened.length = 0
  server = {
    index: IDLE, holdIndex: false, found: 2, search: 'ok', refuseDeletes: false, held: [], searches: [], indexReads: 0, deletes: [],
  }
})
afterEach(() => {
  // The dialog teleports to <body>, so what is left of it would match the next test's queries.
  document.body.querySelectorAll('[role="dialog"]').forEach(el => el.remove())
})

const PAGES = { Conversations, Memories, Reminders, Subagents, Tasks } satisfies Record<string, Component>
type PageName = keyof typeof PAGES

/** Waits until the page has read the index's state `times` times. ofetch asks once more after a 500. */
async function indexRead(times: number) {
  await vi.waitFor(() => expect(server.indexReads).toBe(server.index ? times : times + 1))
  await flushPromises()
}

async function open(name: PageName, route = `/${name.toLowerCase()}`) {
  const page = await mountSuspended(defineComponent({
    setup: () => () => h('div', [h(PAGES[name]), h(ConfirmDialog)]),
  }), { route, attachTo: document.body })
  await indexRead(1)
  return page
}
type Page = Awaited<ReturnType<typeof open>>

async function search(page: Page, text = 'q:invoice') {
  const input = page.get('input[name="filter-query"]')
  const before = server.searches.length
  await input.setValue(text)
  await input.trigger('keydown', { key: 'Enter' })
  await vi.waitFor(() => expect(server.searches.length).toBeGreaterThan(before))
  await flushPromises()
}

const squash = (text: string | null | undefined) => (text ?? '').replace(/\s+/g, ' ').trim()
function note(page: Page): string | null {
  const el = page.find('[data-testid="search-index-note"]')
  return el.exists() ? squash(el.text()) : null
}
const shownAs = (page: Page, state: string) => vi.waitFor(() =>
  expect(page.find('[data-testid="search-index-note"]').attributes('data-state')).toBe(state))
const spoken = (page: Page) => page.get('[data-testid="search-index-note-status"]').text()
const link = (page: Page) => page.find('[data-testid="search-index-note-link"]')
/** What describes the search box, as a screen reader would say it. */
function description(page: Page): string | null {
  const id = page.get('input[name="filter-query"]').attributes('aria-describedby')
  return id ? squash(document.getElementById(id)?.textContent) : null
}
function deleteAll(page: Page) {
  return page.findAll('button').find((b: DOMWrapper<Element>) => b.text().startsWith('Delete all'))!
}
/** Presses "Delete all matching" over the two rows found, and confirms it. */
async function confirmDeleteAll(page: Page) {
  await deleteAll(page).trigger('click')
  await flushPromises()
  const word = document.body.querySelector<HTMLInputElement>('[role="dialog"] input[type="text"]')!
  word.value = 'delete'
  word.dispatchEvent(new Event('input', { bubbles: true }))
  await flushPromises()
  Array.from(document.body.querySelectorAll<HTMLButtonElement>('[role="dialog"] button'))
    .find(b => /^Delete (2|matching)$/.test(b.textContent?.trim() ?? ''))!.click()
}
const held = (page: Page) => deleteAll(page).attributes('disabled') !== undefined
const rowCount = (page: Page) => page.text().match(/Showing \d+–\d+ of (\d+)/)?.[1]
/** Lets the held answers go, and returns once the page has had them. */
async function release() {
  server.held.splice(0).forEach(letGo => letGo())
  // A round trip begun after theirs: without it, a test that nothing changes would look before they land.
  await $fetch('/api/config')
  await flushPromises()
}
/** Each error on screen, a string for each of its lines. */
const alerts = (page: Page) => page.findAll('[data-testid="api-error"]')
  .map((a: DOMWrapper<Element>) => a.findAll('p, button').map((line: DOMWrapper<Element>) => squash(line.text())))

/** A rebuild still short of the part each page searches. */
const SHORT: Record<PageName, SearchIndexState> = {
  Conversations: rebuildingAt('CONVERSATION_MESSAGE', 142_000),
  Memories: MEMORIES_FAILED,
  Reminders: rebuildingAt('TASK', 0),
  Subagents: rebuildingAt('CONVERSATION_MESSAGE', 142_000),
  Tasks: rebuildingAt('TASK_RUN_MESSAGE', 44_000),
}

describe('Search index note — what each page says', () => {
  const FAILED_NOTE = 'The search index rebuild failed, so text searches can miss matches. See what to do in Settings'

  it.each([
    ['Conversations', 'The search index is rebuilding, about 40% done. Text searches can miss matches until it ends. See progress in Settings'],
    ['Reminders', 'The search index is rebuilding and has just started. Text searches can miss matches until it ends. See progress in Settings'],
    ['Subagents', 'The search index is rebuilding, about 40% done. Text searches can miss matches until it ends. See progress in Settings'],
    ['Tasks', 'The search index is rebuilding, about 10% done. Text searches can miss matches until it ends. See progress in Settings'],
    ['Memories', FAILED_NOTE],
  ] as const)('%s, opened while its part is short: the note shows before any search and describes the search box', async (name, text) => {
    server.index = SHORT[name]
    const page = await open(name)
    await vi.waitFor(() => expect(note(page)).toBe(text))
    expect(link(page).attributes('href')).toBe('/settings?section=database')
    expect(description(page)).toBe(text)
  })

  it.each(Object.keys(PAGES) as PageName[])('%s, with nothing to rebuild: no note, and nothing describes the search box', async (name) => {
    const page = await open(name)
    expect(note(page)).toBeNull()
    expect(spoken(page)).toBe('')
    expect(description(page)).toBeNull()
  })

  it.each(Object.keys(PAGES) as PageName[])('%s, when the index did not open: text searches find nothing', async (name) => {
    server.index = NOT_OPENED
    const page = await open(name)
    await vi.waitFor(() => expect(note(page))
      .toBe('The search index could not be opened, so text searches find nothing. See what to do in Settings'))
    expect(spoken(page)).toBe('The search index could not be opened. Text searches find nothing.')
  })

  it.each([
    ['Conversations', failedAt('CONVERSATION_MESSAGE', 139_000)],
    ['Reminders', failedAt('TASK', 60)],
    ['Subagents', failedAt('SUBAGENT_RUN', 100)],
    ['Tasks', failedAt('TASK_RUN_MESSAGE', 30_000)],
  ] as const)('%s, opened after a rebuild that stopped in its part: the failed note', async (name, state) => {
    server.index = state
    const page = await open(name)
    await vi.waitFor(() => expect(note(page)).toBe(FAILED_NOTE))
    expect(spoken(page)).toBe('The search index rebuild failed. Text searches can miss matches.')
  })

  it.each([
    ['Reminders', failedAt('CONVERSATION_MESSAGE', 139_000)],
    ['Tasks', rebuildingAt('CONVERSATION_MESSAGE', 139_000)],
    ['Memories', rebuildingAt('CONVERSATION_MESSAGE', 139_000)],
    ['Conversations', MEMORIES_FAILED],
  ] as const)('%s says nothing of a part it does not search', async (name, state) => {
    server.index = state
    const page = await open(name)
    expect(note(page)).toBeNull()
  })

  it('moves the percentage in tens, and never says it aloud', async () => {
    server.index = rebuildingAt('CONVERSATION_MESSAGE', 60_000)
    const page = await open('Conversations')
    await shownAs(page, 'rebuilding')
    const shown: Array<string | undefined> = []
    for (const indexed of [62_000, 120_000, 160_000, 412_000]) {
      await hear(rebuildingAt('CONVERSATION_MESSAGE', indexed))
      shown.push(note(page)?.match(/about \d+%/)?.[0])
      expect(spoken(page)).toBe('The search index is rebuilding. Text searches can miss matches until it ends.')
    }
    expect(shown).toEqual(['about 20%', 'about 30%', 'about 40%', 'about 90%'])
  })
})

describe('Search index note — hearing of the rebuild', () => {
  it('shows nothing when the state cannot be read, and the next event makes up for it', async () => {
    server.index = null
    const page = await open('Conversations')
    expect(note(page)).toBeNull()

    await hear(rebuildingAt('CONVERSATION_MESSAGE', 142_000))
    expect(note(page)).toMatch(/^The search index is rebuilding, about 40% done\./)
  })

  it('keeps the last state it knew when a read after a reconnect fails, and takes the next one that works', async () => {
    server.index = rebuildingAt('CONVERSATION_MESSAGE', 142_000)
    const page = await open('Conversations')
    await shownAs(page, 'rebuilding')

    server.index = null
    bus.opened.forEach(opened => opened())
    await indexRead(2)
    expect(note(page)).toMatch(/^The search index is rebuilding, about 40% done\./)

    server.index = FINISHED
    bus.opened.forEach(opened => opened())
    await vi.waitFor(() => expect(note(page)).toBeNull())
  })

  it('keeps what an event said over the older answer of a first read still on its way', async () => {
    server.index = rebuildingAt('CONVERSATION_MESSAGE', 0)
    server.holdIndex = true
    const page = await open('Conversations')
    await hear(rebuildingAt('CONVERSATION_MESSAGE', 142_000))
    expect(note(page)).toMatch(/about 40% done/)

    await release()
    expect(note(page)).toMatch(/about 40% done/)
  })

  it('searches again when the rebuild\'s end is the first it hears, since the search on screen ran before it', async () => {
    server.holdIndex = true
    const page = await open('Conversations')
    await search(page)
    expect(rowCount(page)).toBe('2')

    server.found = 5
    await hear(FINISHED)
    await shownAs(page, 'finished')
    expect(rowCount(page)).toBe('5')
  })

  it('does not search twice on a page opened after the rebuild', async () => {
    server.holdIndex = true
    server.index = FINISHED
    const page = await open('Conversations')
    await search(page)
    const asked = server.searches.length

    await release()
    expect(server.searches).toHaveLength(asked)
    expect(note(page)).toBeNull()
  })

  it('searches again after a rebuild it heard of only at its end, the event stream having been down', async () => {
    const page = await open('Conversations')
    await search(page)
    server.found = 5
    server.index = FINISHED
    bus.opened.forEach(opened => opened())
    await shownAs(page, 'finished')
    expect(rowCount(page)).toBe('5')
  })
})

// The two pages with a "Delete all matching" the server refuses while the index fills.
describe.each(['Conversations', 'Subagents'] as const)('Search index note — %s, "Delete all matching"', (name) => {
  async function searchWhileRebuilding() {
    server.index = SHORT[name]
    const page = await open(name)
    await shownAs(page, 'rebuilding')
    await search(page)
    return page
  }

  it('is held with its reason while a text search runs on a short index, and only then', async () => {
    server.index = SHORT[name]
    const page = await open(name)
    await shownAs(page, 'rebuilding')
    expect(held(page)).toBe(false)

    await search(page)
    expect(deleteAll(page).text()).toBe('Delete all matching')
    expect(held(page)).toBe(true)
    expect(deleteAll(page).attributes('title')).toBe('Waits until the search index is rebuilt')
    expect(note(page)).toBe('The search index is rebuilding, about 40% done. Text searches can miss matches until it ends, '
      + 'so “Delete all matching” waits for it. See progress in Settings')
    await deleteAll(page).trigger('click')
    expect(document.body.querySelector('[role="dialog"]')).toBeNull()
  })

  it('waits for the search to run again at the rebuild\'s end, and nothing is called up to date before', async () => {
    const page = await searchWhileRebuilding()
    server.found = 5
    server.search = 'hold'
    await hear(FINISHED)
    expect(note(page)).toBe('The search index for this page is rebuilt. This search is running again, and “Delete all matching” waits for it.')
    expect(held(page)).toBe(true)
    expect(deleteAll(page).attributes('title')).toBe('Waits until this search has run again')
    expect(spoken(page)).toBe('The search index is rebuilding. Text searches can miss matches until it ends.')

    await release()
    await shownAs(page, 'finished')
    expect(note(page)).toBe('The search index for this page is rebuilt. This search ran again, so its results are up to date.')
    expect(rowCount(page)).toBe('5')
    expect(held(page)).toBe(false)
    expect(deleteAll(page).attributes('title')).toBeUndefined()
    expect(spoken(page)).toBe('The search index for this page is rebuilt. This search ran again.')

    await search(page, 'q:landlord')
    expect(note(page)).toBeNull()
  })

  it('stays held when that search fails, until a Retry works', async () => {
    const page = await searchWhileRebuilding()
    server.search = 'fail'
    await hear(FINISHED)
    await shownAs(page, 'rerun-failed')
    expect(note(page)).toBe('The search index for this page is rebuilt, but this search could not run again, so matches can still be missing. '
      + '“Delete all matching” waits until it does.')
    expect(spoken(page)).toBe('The search index for this page is rebuilt, but this search could not run again.')
    expect(held(page)).toBe(true)
    expect(rowCount(page)).toBe('2')

    server.search = 'ok'
    server.found = 5
    const retry = page.get('[data-testid="api-error-retry"]')
    ;(retry.element as HTMLElement).focus()
    await retry.trigger('click')
    await shownAs(page, 'finished')
    expect(held(page)).toBe(false)
    expect(rowCount(page)).toBe('5')
    await vi.waitFor(() => expect(document.activeElement).toBe(page.get('input[name="filter-query"]').element))
  })

  it('is freed after a failed rebuild only over rows read since', async () => {
    const page = await searchWhileRebuilding()
    server.found = 4
    server.search = 'hold'
    await hear(failedAt('CONVERSATION_MESSAGE', 268_000))
    expect(note(page)).toBe('The search index rebuild failed, so text searches can miss matches. This search is running again, '
      + 'and “Delete all matching” waits for it. See what to do in Settings')
    expect(held(page)).toBe(true)

    await release()
    await shownAs(page, 'failed')
    expect(note(page)).toBe('The search index rebuild failed, so text searches can miss matches. See what to do in Settings')
    expect(spoken(page)).toBe('The search index rebuild failed. Text searches can miss matches. This search ran again.')
    expect(rowCount(page)).toBe('4')
    expect(held(page)).toBe(false)
  })

  it('stays held when the rebuild and the search both fail', async () => {
    const page = await searchWhileRebuilding()
    server.search = 'fail'
    await hear(failedAt('CONVERSATION_MESSAGE', 268_000))
    await shownAs(page, 'failed-rerun-failed')
    expect(note(page)).toBe('The search index rebuild failed, and this search could not run again, so matches can be missing. '
      + '“Delete all matching” waits until it does. See what to do in Settings')
    expect(held(page)).toBe(true)
  })

  it('shows a refusal on a page that had not heard of the rebuild, then holds the button until the search has run again', async () => {
    const page = await open(name)
    await search(page)
    expect(held(page)).toBe(false)
    server.refuseDeletes = true
    server.index = SHORT[name]

    await confirmDeleteAll(page)

    await shownAs(page, 'rebuilding')
    expect(server.deletes).toEqual([{ filter: { q: 'invoice' } }])
    expect(alerts(page)).toEqual([[
      'The search index is still being rebuilt, so this delete could take more than the list shows. Try again when it ends.',
      'What broke — The delete was refused. Nothing was deleted.',
      'What to check — Settings > Database shows how far the rebuild has got.',
      'How to retry — When the rebuild ends, the page runs your search again. Check the new count, then delete.',
    ]])
    expect(rowCount(page)).toBe('2')
    expect(held(page)).toBe(true)
    await vi.waitFor(() => expect(document.activeElement).toBe(page.get('input[name="filter-query"]').element))

    server.found = 5
    await hear(FINISHED)
    await shownAs(page, 'finished')
    expect(alerts(page)).toEqual([])
    expect(rowCount(page)).toBe('5')
    expect(held(page)).toBe(false)
  })

  it('drops the refusal and reads the rows again when the rebuild is over by the time it asks', async () => {
    const page = await open(name)
    await search(page)
    server.refuseDeletes = true
    server.found = 5
    server.index = FINISHED

    await confirmDeleteAll(page)

    await shownAs(page, 'finished')
    expect(server.deletes).toHaveLength(1)
    expect(rowCount(page)).toBe('5')
    expect(alerts(page)).toEqual([])
    expect(held(page)).toBe(false)
  })

  it('keeps the refusal when it cannot learn whether the rebuild is over', async () => {
    const page = await open(name)
    await search(page)
    server.refuseDeletes = true
    server.found = 5
    server.index = null

    await confirmDeleteAll(page)

    await vi.waitFor(() => expect(rowCount(page)).toBe('5'))
    expect(alerts(page).map(lines => lines[1])).toEqual(['What broke — The delete was refused. Nothing was deleted.'])
  })
})

describe('Search index note — Conversations', () => {
  it('drops the note, unsaid as run again, when the search is cleared while it runs again', async () => {
    server.index = SHORT.Conversations
    const page = await open('Conversations')
    await search(page)
    server.search = 'hold'
    await hear(FINISHED)
    await shownAs(page, 'rerunning')

    await page.findAll('button').find((b: DOMWrapper<Element>) => b.text() === 'Clear')!.trigger('click')
    await vi.waitFor(() => expect(rowCount(page)).toBe(String(ALL_ROWS)))
    await release()
    expect(note(page)).toBeNull()
    expect(spoken(page)).toBe('The search index is rebuilding. Text searches can miss matches until it ends.')
    expect(held(page)).toBe(false)
  })

  it('takes a live refresh that works for the search that could not run again', async () => {
    server.index = SHORT.Conversations
    const page = await open('Conversations')
    await search(page)
    server.search = 'fail'
    await hear(FINISHED)
    await shownAs(page, 'rerun-failed')

    server.search = 'ok'
    emitBus('conversation.busy')
    await shownAs(page, 'finished')
    expect(held(page)).toBe(false)
  })

  it('keeps focus on the note\'s link when the rebuild ends, and goes once focus moves on', async () => {
    server.index = SHORT.Conversations
    const page = await open('Conversations')
    await shownAs(page, 'rebuilding')
    ;(link(page).element as HTMLElement).focus()

    await hear(FINISHED)
    expect(document.activeElement).toBe(link(page).element)
    expect(note(page)).toBe('The search index for this page is rebuilt. See progress in Settings')

    ;(page.get('input[name="filter-query"]').element as HTMLElement).focus()
    await flushPromises()
    expect(note(page)).toBeNull()
  })

  it('drops a refused delete with a change of view', async () => {
    const page = await open('Conversations')
    await search(page)
    server.refuseDeletes = true
    server.index = SHORT.Conversations
    await confirmDeleteAll(page)
    await shownAs(page, 'rebuilding')
    expect(alerts(page)).toHaveLength(1)

    await page.get('[aria-label="Linked groups view"]').trigger('click')
    await vi.waitFor(() => expect(page.find('[data-testid="group-size"]').exists()).toBe(true))
    expect(alerts(page)).toEqual([])
  })

  it('in the groups view, which has no "Delete all matching", never speaks of it', async () => {
    server.index = SHORT.Conversations
    const page = await open('Conversations', '/conversations?view=groups')
    await search(page)
    expect(deleteAll(page)).toBeUndefined()
    expect(note(page)).toBe('The search index is rebuilding, about 40% done. Text searches can miss matches until it ends. See progress in Settings')

    server.search = 'hold'
    server.found = 5
    await hear(FINISHED)
    expect(note(page)).toBe('The search index for this page is rebuilt. This search is running again.')
    await release()
    await shownAs(page, 'finished')
    expect(note(page)).toBe('The search index for this page is rebuilt. This search ran again, so its results are up to date.')
    expect(page.get('[data-testid="group-size"]').text()).toBe('5 conversations')
  })
})

describe('Search index note — Tasks and Reminders', () => {
  it.each([
    ['Tasks', 'q:invoice', rebuildingAt('TASK', 10), 'Could not load tasks'],
    ['Tasks', 'transcript:invoice', rebuildingAt('TASK_RUN_MESSAGE', 10), 'Could not search the transcripts'],
    ['Reminders', 'q:invoice', rebuildingAt('TASK', 10), 'Could not load reminders'],
  ] as const)('%s, %s: a search that cannot run again says so with a Retry, and claims no missing match', async (name, text, state, headline) => {
    server.index = state
    const page = await open(name)
    await search(page, text)
    server.search = 'fail'
    // The page's own part ends while a later one still fills.
    await hear(rebuildingAt('CONVERSATION_MESSAGE', 10))
    await shownAs(page, 'rerun-failed')
    expect(note(page)).toBe('The search index for this page is rebuilt, but this search could not run again, so matches can still be missing.')
    expect(alerts(page)).toHaveLength(1)
    expect(alerts(page)[0]).toEqual([headline, 'An internal error occurred.', 'Retry'])
    expect(page.text()).not.toMatch(/match your filters|No transcript matches/)

    server.search = 'ok'
    await page.get('[data-testid="api-error-retry"]').trigger('click')
    await shownAs(page, 'finished')
    expect(alerts(page)).toEqual([])
  })

  it.each(['Tasks', 'Reminders'] as const)('%s draws no empty month while its read has failed', async (name) => {
    server.index = rebuildingAt('TASK', 10)
    const page = await open(name, `/${name.toLowerCase()}?view=calendar`)
    const today = () => page.findAll('button').filter((b: DOMWrapper<Element>) => b.text() === 'Today').length
    expect(today()).toBe(1)
    await search(page)
    server.search = 'fail'
    await hear(FINISHED)
    await shownAs(page, 'rerun-failed')
    expect(today()).toBe(0)
  })

  it('keeps the newest transcript search\'s hits when an older one answers last', async () => {
    const page = await open('Tasks')
    server.search = 'hold'
    await search(page, 'transcript:first')
    server.found = 1
    server.search = 'ok'
    await page.findAll('button').find((b: DOMWrapper<Element>) => b.text() === 'Clear')!.trigger('click')
    await search(page, 'transcript:second')
    const hits = () => page.findAll('li button p').map((p: DOMWrapper<Element>) => p.text())
    await vi.waitFor(() => expect(hits()).toEqual(['invoice 1']))
    await release()
    expect(hits()).toEqual(['invoice 1'])
  })
})

describe('Search index note — Memories', () => {
  it('takes a refused delete while JClaw repairs the index as the other pages do', async () => {
    const repairing: SearchIndexState = {
      ...IDLE, phase: 'REBUILDING', scopes: [{ scope: 'MEMORY', rows: 120, indexed: 50, done: false }], startedAt: '2026-12-25T09:00:00Z',
    }
    const page = await open('Memories')
    await search(page)
    server.refuseDeletes = true
    server.index = repairing

    await confirmDeleteAll(page)

    await shownAs(page, 'rebuilding')
    expect(server.deletes).toEqual([{ filter: { q: 'invoice' } }])
    expect(alerts(page)).toHaveLength(1)
    expect(held(page)).toBe(true)

    server.found = 5
    await hear({ ...repairing, phase: 'FINISHED', scopes: [{ scope: 'MEMORY', rows: 120, indexed: 120, done: true }] })
    await shownAs(page, 'finished')
    expect(alerts(page)).toEqual([])
    expect(page.findAll('[data-testid="memory-table"] tbody tr')).toHaveLength(5)
    expect(held(page)).toBe(false)
  })

  it('leaves the delete free after a failed rebuild, and holds it while the search runs again on the repaired index', async () => {
    server.index = MEMORIES_FAILED
    const page = await open('Memories')
    await search(page)
    await shownAs(page, 'failed')
    expect(held(page)).toBe(false)

    // A page left open across the restart that repairs it.
    server.found = 3
    server.search = 'hold'
    server.index = IDLE
    bus.opened.forEach(opened => opened())
    await shownAs(page, 'rerunning')
    expect(held(page)).toBe(true)
    expect(deleteAll(page).attributes('title')).toBe('Waits until this search has run again')

    await release()
    await shownAs(page, 'finished')
    expect(held(page)).toBe(false)
    expect(page.findAll('[data-testid="memory-table"] tbody tr')).toHaveLength(3)
  })

  it('offers a Retry for a read that failed', async () => {
    server.index = MEMORIES_FAILED
    const page = await open('Memories')
    server.search = 'fail'
    await search(page)
    await vi.waitFor(() => expect(alerts(page)).toEqual([['Could not load memories', 'An internal error occurred.', 'Retry']]))

    server.search = 'ok'
    await page.get('[data-testid="api-error-retry"]').trigger('click')
    await vi.waitFor(() => expect(alerts(page)).toEqual([]))
    expect(page.findAll('[data-testid="memory-table"] tbody tr')).toHaveLength(2)
  })
})
