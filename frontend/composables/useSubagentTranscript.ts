import {
  onMounted,
  onUnmounted,
  ref,
  shallowRef,
  toValue,
  triggerRef,
  watch,
  type MaybeRefOrGetter,
  type Ref,
  type ShallowRef,
} from 'vue'
import { useAttachmentDeletions } from '~/composables/useAttachmentDeletions'
import { useEventBus } from '~/composables/useEventBus'
import { markAttachmentsDeleted } from '~/utils/attachment-deletions'
import { fetchConversationMessages, fetchMessagesAfter, NEW_ROWS_LOOKBACK_MS } from '~/utils/conversation-messages'
import { reconcileWindow } from '~/utils/message-reconcile'
import type { Message } from '~/types/api'
import type { SubagentRunStatus } from '~/utils/subagent-status'

/**
 * A subagent run's child transcript for the Background row that shows its latest lines (JCLAW-1205, JF-207): loaded in
 * full on every mount and once more when the run ends, and read after its newest row on each `subagentrun.rows` bus
 * event naming its child conversation (JF-208). While the run is RUNNING, a lookback read follows such a read by at
 * most {@link LOOKBACK_READ_PERIOD_MS}: it shows a row that committed below one already shown, no more than {@link
 * NEW_ROWS_LOOKBACK_MS} after its save, and any change the server made to a row that recent. Each read that brings rows
 * hydrates the whole transcript again, so every call and attachment shows on the row a reload shows it on. An
 * attachment deleted in any view shows deleted at once, on whichever row holds it (useAttachmentDeletions, JF-934).
 */
export interface UseSubagentTranscript {
  messages: ShallowRef<Message[]>
  loaded: Ref<boolean>
  failed: Ref<boolean>
  /** Bumped when a fetch changes the transcript; a collapse toggle does not bump it. */
  revision: Ref<number>
  retry: () => Promise<void>
}

interface CachedTranscript {
  messages: ShallowRef<Message[]>
  loaded: Ref<boolean>
  revision: Ref<number>
  /** The rows as the server sent them, in id order: hydration rewrites the rows it is given, so each read hydrates a copy. */
  raw: Message[]
}

/**
 * How long after the first read that owes it a lookback read runs, and so the longest a row that commits below one the
 * panel shows waits to show. A shorter period reads more and a longer one keeps that row waiting longer: on a tool-only
 * child run of 19 rows a minute, an open panel reads 384 KB a minute at 10 s, 260 at 30 s and 207 at 60 s (JF-938).
 */
export const LOOKBACK_READ_PERIOD_MS = 30_000

// Module-level because collapsing a row unmounts its lines, and a re-expand must show what was loaded.
const cache = new Map<number, CachedTranscript>()

function cachedTranscript(id: number): CachedTranscript {
  let entry = cache.get(id)
  if (!entry) {
    entry = { messages: shallowRef<Message[]>([]), loaded: ref(false), revision: ref(0), raw: [] }
    cache.set(id, entry)
  }
  return entry
}

function show(entry: CachedTranscript, raw: Message[]): void {
  entry.raw = raw
  const prev = entry.messages.value
  const { rows, changed } = reconcileWindow(prev, structuredClone(raw))
  if (rows.length !== prev.length || rows.some((m, i) => m !== prev[i])) entry.messages.value = rows
  else if (changed) triggerRef(entry.messages)
  else return
  entry.revision.value++
}

/** The newest row at least {@link NEW_ROWS_LOOKBACK_MS} older than the newest one, or 0 when none is that old. */
function lookbackCursor(raw: Message[]): number {
  const saved = raw.filter(m => typeof m.id === 'number' && Number.isFinite(Date.parse(m.createdAt)))
  const horizon = Math.max(...saved.map(m => Date.parse(m.createdAt))) - NEW_ROWS_LOOKBACK_MS
  return Math.max(0, ...saved.filter(m => Date.parse(m.createdAt) <= horizon).map(m => m.id!))
}

function newestId(raw: Message[]): number {
  return Math.max(0, ...raw.map(m => m.id ?? 0))
}

/** `raw` with `read`'s copy of each row it holds and the rows it lacks, in id order as the server lists them. */
function mergeRead(raw: Message[], read: Message[]): Message[] {
  const fresh = new Map(read.map(m => [m.id, m]))
  const known = new Set(raw.map(m => m.id))
  return [...raw.map(m => fresh.get(m.id) ?? m), ...read.filter(m => !known.has(m.id))]
    .sort((a, b) => (a.id ?? 0) - (b.id ?? 0))
}

type Read = 'none' | 'new' | 'lookback' | 'full'

// A wider read brings every row a narrower one would, so of the reads asked during one in flight only the widest runs.
const READ_WIDTH: Record<Read, number> = { none: 0, new: 1, lookback: 2, full: 3 }

export function useSubagentTranscript(
  childConversationId: number,
  status: MaybeRefOrGetter<SubagentRunStatus>,
): UseSubagentTranscript {
  const entry = cachedTranscript(childConversationId)
  const failed = ref(false)
  let active = true
  const isActive = () => active
  // One read at a time: whatever is asked meanwhile runs once after it, so it starts after every save it was asked for.
  let wanted: Read = 'none'
  let reading: Promise<void> | null = null
  const running = () => toValue(status) === 'RUNNING'
  // Where the owed lookback read starts, or null when none is owed.
  let lookbackFrom: number | null = null
  let lookbackTimer: ReturnType<typeof setTimeout> | undefined

  function oweLookback(from: number): void {
    lookbackFrom = from
    lookbackTimer ??= setTimeout(() => {
      lookbackTimer = undefined
      void read('lookback')
    }, LOOKBACK_READ_PERIOD_MS)
  }

  function clearLookback(): void {
    clearTimeout(lookbackTimer)
    lookbackTimer = undefined
    lookbackFrom = null
  }

  async function readOnce(kind: Exclude<Read, 'none'>): Promise<void> {
    // The first read to owe the lookback sets where it starts: a minute behind the newest row shown when the lookback
    // runs can be past a late row that committed just after that read.
    const from = lookbackFrom ?? lookbackCursor(entry.raw)
    try {
      if (kind === 'full' || !entry.loaded.value) {
        const rows = await fetchConversationMessages(childConversationId, 0, isActive)
        if (!rows || !active) return
        show(entry, rows)
        entry.loaded.value = true
        // An owed lookback has nothing left to find: a row that commits too late for this read sends its own event.
        clearLookback()
      }
      else {
        if (kind === 'lookback') clearLookback()
        else if (running()) oweLookback(from)
        const rows = await fetchMessagesAfter(childConversationId, kind === 'lookback' ? from : newestId(entry.raw))
        if (!active) return
        if (rows.length) show(entry, mergeRead(entry.raw, rows))
      }
      failed.value = false
    }
    catch (e) {
      console.error('Failed to load subagent transcript:', e)
      failed.value = true
      if (kind === 'lookback' && active && running()) oweLookback(from)
    }
  }

  // Clears `reading` in the microtask of the loop's last check: a read asked after that check starts a loop of its own
  // rather than joining one that has ended.
  async function drain(): Promise<void> {
    try {
      while (active && wanted !== 'none') {
        const next = wanted
        wanted = 'none'
        await readOnce(next)
      }
    }
    finally {
      reading = null
    }
  }

  function read(kind: Exclude<Read, 'none'>): Promise<void> {
    if (!active) return Promise.resolve()
    if (READ_WIDTH[kind] > READ_WIDTH[wanted]) wanted = kind
    reading ??= drain()
    return reading
  }

  // The tab's bus, not a stream of the child conversation: a Background row holding a stream for as long as its run
  // lasts takes one of the six connections a browser opens to a host over HTTP/1.1, which a few rows and a chat tab
  // use up.
  const bus = useEventBus()
  bus.onEvent('subagentrun.rows', (data) => {
    if ((data as { childConversationId?: unknown } | null)?.childConversationId !== childConversationId) return
    void read('new')
  })
  // Rows saved while the bus was away, a late commit among them.
  bus.onOpen(() => {
    if (running()) void read('lookback')
  })
  useAttachmentDeletions(() => childConversationId, (uuids) => {
    if (!markAttachmentsDeleted(entry.messages.value, uuids)) return
    triggerRef(entry.messages)
    entry.revision.value++
  })

  watch(() => toValue(status), (now, was) => {
    if (was === 'RUNNING' && now !== 'RUNNING') {
      clearLookback()
      void read('full')
    }
  })

  // Always fetch: a killed or timed-out child can still persist the reply that was in flight.
  onMounted(() => void read('full'))

  onUnmounted(() => {
    active = false
    clearLookback()
  })

  // `failed` stays set until a fetch succeeds, so a Retry control stays mounted while it runs.
  function retry(): Promise<void> {
    return read('full')
  }

  return { messages: entry.messages, loaded: entry.loaded, failed, revision: entry.revision, retry }
}
