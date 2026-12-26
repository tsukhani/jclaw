import type { SearchIndexPart, SearchIndexScope, SearchIndexState } from '~/utils/search-index'

/** The parts in the order the server takes them, 465,533 rows together. */
const ROWS: Array<[SearchIndexScope, number]> = [
  ['TASK', 214],
  ['SUBAGENT_RUN', 3_902],
  ['TASK_RUN_MESSAGE', 48_611],
  ['CONVERSATION_MESSAGE', 412_806],
]
export const MESSAGE_ROWS = 412_806

/** Every part up to `at` done, `at` itself holding `indexed` rows, the rest waiting. */
function upTo(at: SearchIndexScope, indexed: number): SearchIndexPart[] {
  const stop = ROWS.findIndex(([scope]) => scope === at)
  return ROWS.map(([scope, rows], i) => {
    if (i === stop) return { scope, rows, indexed, done: false }
    return { scope, rows, indexed: i < stop ? rows : 0, done: i < stop }
  })
}

export const IDLE: SearchIndexState = {
  phase: 'IDLE', scopes: [], startedAt: null, finishedAt: null, tookSeconds: null, secondsLeft: null, error: null, memoryError: null,
}
const STARTED = '2026-12-25T06:32:17Z'

export const rebuildingAt = (scope: SearchIndexScope, indexed: number, over: Partial<SearchIndexState> = {}): SearchIndexState =>
  ({ ...IDLE, phase: 'REBUILDING', scopes: upTo(scope, indexed), startedAt: STARTED, ...over })

export const failedAt = (scope: SearchIndexScope, indexed: number, over: Partial<SearchIndexState> = {}): SearchIndexState =>
  ({ ...IDLE, phase: 'FAILED', scopes: upTo(scope, indexed), startedAt: STARTED, error: 'No space left on device', ...over })

export const FINISHED: SearchIndexState = {
  ...IDLE,
  phase: 'FINISHED',
  scopes: ROWS.map(([scope, rows]) => ({ scope, rows, indexed: rows, done: true })),
  startedAt: STARTED,
  finishedAt: '2026-12-25T06:32:41Z',
  tookSeconds: 24,
}

export const NOT_OPENED: SearchIndexState = {
  ...IDLE, phase: 'NOT_OPENED', error: 'Lock held by another program: data/jclaw-lucene/task/write.lock',
}

export const MEMORIES_FAILED: SearchIndexState = { ...IDLE, memoryError: 'No space left on device' }
