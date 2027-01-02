import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type DOMWrapper } from '@vue/test-utils'
import { clearNuxtData } from '#app'
import { setResponseStatus, type H3Event } from 'h3'
import SettingsDatabasePanel from '~/components/settings/SettingsDatabasePanel.vue'
import type { SearchIndexState } from '~/utils/search-index'
import { FINISHED, IDLE, MEMORIES_FAILED, NOT_OPENED, failedAt, rebuildingAt } from './search-index-fixtures'

/**
 * Settings > Database's search index rows (JF-900): how far the rebuild has got and in which part, how it ended, and what
 * to do when it failed. A screen reader hears its start, its quarters and its end, never every second's figures.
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

/** What the state's route answers; null fails it. */
let index: SearchIndexState | null
let indexReads = 0
registerEndpoint('/api/search/index', (event: H3Event) => {
  indexReads++
  if (index) return index
  setResponseStatus(event, 500)
  return { type: 'error', code: 'internal_error', message: 'An internal error occurred.' }
})
registerEndpoint('/api/system/database', () => ({
  verdict: 'HEALTHY', reason: 'Queries answer.', dataFileBytes: 1, traceFileBytes: 0, preRestoreBytes: 0, intermediateBytes: 0,
  freeBytes: 1, h2Version: '2.6.260', probeMs: 1, pool: null, corruption24h: 0, corruption7d: 0, firstCorruptionAt: null,
  lastBackupAt: null, lastBackupAgeSeconds: null, backups: [], backupsDir: '/srv/jclaw/data/backups', retention: 7, schedule: null,
  timezone: 'Asia/Singapore', scheduledBackupAt: null, scheduledBackupError: null, repair: null, cleanupAvailable: false,
  cleanupUnavailableReason: 'No repair has left files behind.', lastOperation: null, maintenanceAvailable: true,
  maintenanceUnavailableReason: null,
}))
registerEndpoint('/api/system/database/growth', () => ({
  sampledOn: null, takenAt: null, historySince: null, file: null, otherLiveBytes: null, tables: [], fileTrend: [],
}))

const NOON = Date.parse('2026-12-25T04:00:00Z')
beforeEach(() => {
  clearNuxtData()
  bus.handlers.length = 0
  indexReads = 0
  index = IDLE
  vi.useFakeTimers({ toFake: ['Date'], now: NOON })
})
afterEach(() => {
  vi.useRealTimers()
})

async function open(state: SearchIndexState | null) {
  index = state
  const panel = await mountSuspended(SettingsDatabasePanel)
  await vi.waitFor(() => {
    // ofetch asks once more after a 500.
    expect(indexReads).toBe(state ? 1 : 2)
    expect(panel.find('[data-testid="db-reason"]').exists()).toBe(true)
  })
  await flushPromises()
  return panel
}
type Panel = Awaited<ReturnType<typeof open>>

async function hear(state: SearchIndexState) {
  for (const entry of bus.handlers) {
    if (entry.type === 'search.index') entry.handler(state, 'search.index')
  }
  await flushPromises()
}

const squash = (text: string) => text.replace(/\s+/g, ' ').trim()
const row = (panel: Panel, id = 'db-search-index') => panel.find(`[data-testid="${id}"]`)
/** The row's own words, a string for each of its pieces, without the parts under them. */
const words = (panel: Panel, id?: string) =>
  [...row(panel, id).element.querySelectorAll(':scope > span')].map(piece => squash(piece.textContent ?? ''))
const figures = (panel: Panel) => squash(panel.get('[data-testid="db-search-index-figures"]').text())
const parts = (panel: Panel) => row(panel).findAll('li').map((li: DOMWrapper<Element>) => squash(li.text()))
const spoken = (panel: Panel) => panel.get('[data-testid="db-search-index-status"]').text()

describe('Settings → Database — the search index', () => {
  it('has no row when this start had nothing to rebuild', async () => {
    const panel = await open(IDLE)
    expect(row(panel).exists()).toBe(false)
    expect(row(panel, 'db-search-index-memories').exists()).toBe(false)
  })

  it('has no row while the state cannot be read, and an event brings it', async () => {
    const panel = await open(null)
    expect(row(panel).exists()).toBe(false)
    await hear(rebuildingAt('CONVERSATION_MESSAGE', 142_000))
    expect(figures(panel)).toBe('41% · 194,727 of 465,533 rows')
  })

  it('shows how far the rebuild has got, in figures, a progress bar and its parts', async () => {
    const panel = await open(rebuildingAt('CONVERSATION_MESSAGE', 142_000, { secondsLeft: 33 }))
    expect(words(panel)).toEqual(['search index', 'Rebuilding', '41% · 194,727 of 465,533 rows · about 35 seconds left'])
    const bar = row(panel).get('[role="progressbar"]')
    expect(bar.attributes()).toMatchObject({
      'aria-label': 'Search index rebuild', 'aria-valuemin': '0', 'aria-valuemax': '100', 'aria-valuenow': '41',
      'aria-valuetext': '41%, 194,727 of 465,533 rows',
    })
    expect(parts(panel)).toEqual([
      'Tasks, done', 'Subagent runs, done', 'Task transcripts, done', 'Conversations, being indexed',
    ])
    expect(row(panel).text()).toContain('Text searches can miss matches until it ends.')
  })

  it('names the parts still waiting, and holds the figure at 99% until the end', async () => {
    const panel = await open(rebuildingAt('SUBAGENT_RUN', 0))
    expect(figures(panel)).toBe('0% · 214 of 465,533 rows')
    expect(parts(panel)).toEqual([
      'Tasks, done', 'Subagent runs, being indexed', 'Task transcripts, waiting', 'Conversations, waiting',
    ])
    await hear(rebuildingAt('CONVERSATION_MESSAGE', 412_806))
    expect(figures(panel)).toBe('99% · 465,533 of 465,533 rows')
  })

  it.each([
    [2, 'about 5 seconds'],
    [57, 'about 55 seconds'],
    [59, 'about 60 seconds'],
    [60, 'about 1 minute'],
    [150, 'about 3 minutes'],
  ])('rounds %i seconds left to what the rate can bear: %s', async (secondsLeft, text) => {
    const panel = await open(rebuildingAt('CONVERSATION_MESSAGE', 142_000, { secondsLeft }))
    expect(figures(panel)).toBe(`41% · 194,727 of 465,533 rows · ${text} left`)
  })

  it('says how a rebuild ended, in the server\'s time zone', async () => {
    vi.setSystemTime(Date.parse('2026-12-25T07:00:00Z'))
    const panel = await open(FINISHED)
    expect(words(panel)).toEqual([
      'search index', 'Rebuilt', '465,533 rows in 24 seconds · 2:32 pm', 'Text searches cover everything again.',
    ])
    expect(row(panel).find('ul').exists()).toBe(false)
  })

  it('names the searches a rebuild made whole when the memory index, which it does not cover, is still short', async () => {
    const panel = await open({ ...FINISHED, memoryError: 'No space left on device' })
    expect(words(panel)[1]).toBe('Rebuilt')
    expect(words(panel)[3]).toBe('Text searches of tasks, subagent runs, task transcripts, and conversations are complete again.')
    expect(words(panel, 'db-search-index-memories')[1]).toBe('Rebuild failed')
  })

  it.each([
    [0, 'less than a second'],
    [1, '1 second'],
    [59, '59 seconds'],
    [60, 'about 1 minute'],
    [780, 'about 13 minutes'],
  ])('says that a rebuild took %i seconds as "%s", with the date once it was not today', async (tookSeconds, text) => {
    vi.setSystemTime(Date.parse('2026-12-27T07:00:00Z'))
    const panel = await open({ ...FINISHED, tookSeconds, scopes: [{ scope: 'TASK', rows: 1, indexed: 1, done: true }] })
    expect(figures(panel)).toBe(`1 row in ${text} · 25 Dec, 2:32 pm`)
  })

  it('says where a rebuild failed, why, and that JClaw tries again by itself', async () => {
    const panel = await open(failedAt('CONVERSATION_MESSAGE', 142_000))
    expect(words(panel)).toEqual([
      'search index', 'Rebuild failed', 'at 41%, in conversations: No space left on device',
      'Text searches can miss matches. Fix the cause, then JClaw rebuilds the index by itself within an hour. To do it now, restart JClaw.',
    ])
    expect(panel.get('[data-testid="db-search-index-restart"]').attributes('href')).toBe('/settings?section=maintenance')
    expect(parts(panel)).toEqual([
      'Tasks, done', 'Subagent runs, done', 'Task transcripts, done', 'Conversations, stopped',
    ])
    expect(row(panel).text()).not.toContain('until it ends')
  })

  it('names the parts a failed rebuild never reached', async () => {
    const panel = await open(failedAt('SUBAGENT_RUN', 5))
    expect(parts(panel)).toEqual([
      'Tasks, done', 'Subagent runs, stopped', 'Task transcripts, not started', 'Conversations, not started',
    ])
  })

  it('says that the index did not open, which leaves memories short too', async () => {
    const panel = await open(NOT_OPENED)
    expect(words(panel)).toEqual([
      'search index', 'Rebuild failed:',
      'the search index could not be opened: Lock held by another program: data/jclaw-lucene/task/write.lock',
      'Text searches find nothing, and agents can miss memories. Fix the cause, then restart JClaw: it opens the index as it starts.',
    ])
    expect(row(panel).find('ul').exists()).toBe(false)
    expect(row(panel, 'db-search-index-memories').exists()).toBe(false)
  })

  it('gives the memory index a row of its own, whatever the others are at', async () => {
    const memories = [
      'search index', 'Rebuild failed', 'for memories, before JClaw answered: No space left on device',
      'Memory searches, and what agents recall, can miss memories. Fix the cause, then JClaw rebuilds the index by itself within an hour. To do it now, restart JClaw.',
    ]
    const panel = await open(MEMORIES_FAILED)
    expect(row(panel).exists()).toBe(false)
    expect(words(panel, 'db-search-index-memories')).toEqual(memories)
    expect(panel.get('[data-testid="db-search-index-memories-restart"]').attributes('href')).toBe('/settings?section=maintenance')

    await hear(rebuildingAt('TASK', 214, { memoryError: 'No space left on device' }))
    expect(words(panel)[1]).toBe('Rebuilding')
    expect(words(panel, 'db-search-index-memories')).toEqual(memories)
  })
})

describe('Settings → Database — what a screen reader hears of the search index', () => {
  it.each([
    ['a rebuild', rebuildingAt('CONVERSATION_MESSAGE', 142_000)],
    ['a finished one', FINISHED],
    ['a failed one', failedAt('CONVERSATION_MESSAGE', 142_000)],
    ['an index that did not open', NOT_OPENED],
  ])('hears nothing of %s the panel opens with', async (_name, state) => {
    const panel = await open(state)
    expect(row(panel).exists()).toBe(true)
    expect(spoken(panel)).toBe('')
  })

  it('hears the start, the quarters at least 10 seconds apart, and the end, but not each second', async () => {
    const panel = await open(IDLE)
    const heard: string[] = []
    const at = async (seconds: number, state: SearchIndexState) => {
      vi.setSystemTime(NOON + seconds * 1000)
      const before = spoken(panel)
      await hear(state)
      if (spoken(panel) !== before) heard.push(`${seconds}s ${spoken(panel)}`)
    }
    await at(0, rebuildingAt('TASK', 0))
    await at(1, rebuildingAt('CONVERSATION_MESSAGE', 10_000))
    await at(5, rebuildingAt('CONVERSATION_MESSAGE', 70_000)) // 26%, 5 s after the start was said
    await at(11, rebuildingAt('CONVERSATION_MESSAGE', 100_000)) // 32%
    await at(20, rebuildingAt('CONVERSATION_MESSAGE', 190_000)) // 52%
    await at(21, rebuildingAt('CONVERSATION_MESSAGE', 200_000))
    await at(29, rebuildingAt('CONVERSATION_MESSAGE', 300_000)) // 75%, 9 s after the last
    await at(31, FINISHED)
    expect(heard).toEqual([
      '0s Search index rebuild started.', '20s Search index rebuild 50% done.', '31s Search index rebuilt.',
    ])
  })

  it.each([
    [failedAt('CONVERSATION_MESSAGE', 142_000), 'Search index rebuild failed at 41%.'],
    [NOT_OPENED, 'The search index could not be opened.'],
    [MEMORIES_FAILED, 'Search index rebuild failed for memories.'],
  ])('hears a failure as it comes about', async (state, text) => {
    const panel = await open(IDLE)
    await hear(state)
    expect(spoken(panel)).toBe(text)
  })
})
