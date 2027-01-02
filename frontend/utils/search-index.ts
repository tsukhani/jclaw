/** A part of the search index, each filled from one table. */
export type SearchIndexScope = 'MEMORY' | 'TASK' | 'SUBAGENT_RUN' | 'TASK_RUN_MESSAGE' | 'CONVERSATION_MESSAGE' | 'SCRAPE_PAGE'

export interface SearchIndexPart { scope: SearchIndexScope, rows: number, indexed: number, done: boolean }

/** What JClaw last did to the search index since it started, as `GET /api/search/index` and the `search.index` event carry it (JF-900). */
export interface SearchIndexState {
  /** UNKNOWN is the page's own, until it first hears from the server. */
  phase: 'UNKNOWN' | 'IDLE' | 'REBUILDING' | 'FINISHED' | 'FAILED' | 'NOT_OPENED'
  /** The parts this rebuild covers, in its order. MEMORY only in a repair: a start rebuilds it before JClaw answers. */
  scopes: SearchIndexPart[]
  /** Also tells one rebuild from another. */
  startedAt: string | null
  finishedAt: string | null
  /** Whole seconds, rounded down. */
  tookSeconds: number | null
  /** Given only in the last part, once its rate is worth trusting. */
  secondsLeft: number | null
  /** The system's own words for a failed rebuild, or for an index that did not open. */
  error: string | null
  /** The same for the memory index's rebuild at the start, which `phase` says nothing of. */
  memoryError: string | null
}

export const UNKNOWN_SEARCH_INDEX: SearchIndexState = {
  phase: 'UNKNOWN', scopes: [], startedAt: null, finishedAt: null, tookSeconds: null, secondsLeft: null, error: null, memoryError: null,
}

export const SEARCH_SCOPE_LABEL: Record<SearchIndexScope, string> = {
  MEMORY: 'Memories',
  TASK: 'Tasks',
  SUBAGENT_RUN: 'Subagent runs',
  TASK_RUN_MESSAGE: 'Task transcripts',
  CONVERSATION_MESSAGE: 'Conversations',
  SCRAPE_PAGE: 'Scraped pages',
}

/** Rounded down and never 100, which the FINISHED phase alone says. */
export function searchIndexPercent(state: SearchIndexState): number {
  const rows = state.scopes.reduce((n, part) => n + part.rows, 0)
  if (!rows) return 0
  return Math.min(99, Math.floor(state.scopes.reduce((n, part) => n + part.indexed, 0) / rows * 100))
}

/** What SearchIndexNote says under a page's search box. */
export type SearchNoteState = 'rebuilding' | 'rerunning' | 'finished' | 'rerun-failed'
  | 'failed' | 'failed-rerunning' | 'failed-rerun-failed' | 'not-opened'

export const SEARCH_INDEX_NOTE_ID = 'search-index-note'

/** The code of the 503 that refuses a delete by text search while the index rebuilds. */
export const DELETE_REFUSED = 'search_index_rebuilding'

/**
 * Why "Delete all matching" waits while a text search is on screen, or undefined when it does not. The server searches
 * again as it deletes, so rows read while the index filled undercount what it would take: the button waits until a search
 * has succeeded after the rebuild, whether that finished or failed.
 */
export function deleteAllWaits(note: SearchNoteState | null): string | undefined {
  if (note === 'rebuilding') return 'Waits until the search index is rebuilt'
  if (note === null || note === 'finished' || note === 'failed' || note === 'not-opened') return undefined
  return 'Waits until this search has run again'
}
