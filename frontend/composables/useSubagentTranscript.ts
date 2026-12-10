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
import { useEventBus } from '~/composables/useEventBus'
import { fetchConversationMessages, fetchMessagesAfter, NEW_ROWS_LOOKBACK_MS } from '~/utils/conversation-messages'
import { reconcileWindow } from '~/utils/message-reconcile'
import type { Message } from '~/types/api'
import type { SubagentRunStatus } from '~/utils/subagent-status'

/**
 * A subagent run's child transcript for the Background row that shows its latest lines (JCLAW-1205, JF-207): loaded in
 * full on every mount and, while the run is RUNNING, read again on each `subagentrun.rows` bus event naming its child
 * conversation (JF-208), from {@link NEW_ROWS_LOOKBACK_MS} behind its newest row, so a row that commits below one already
 * read still arrives. Each read hydrates the whole transcript again, so every call and attachment shows on the row a
 * reload shows it on. Fetched in full once more when the run ends.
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

/** `raw` with `read`'s copy of each row it holds and the rows it lacks, in id order as the server lists them. */
function mergeRead(raw: Message[], read: Message[]): Message[] {
  const fresh = new Map(read.map(m => [m.id, m]))
  const known = new Set(raw.map(m => m.id))
  return [...raw.map(m => fresh.get(m.id) ?? m), ...read.filter(m => !known.has(m.id))]
    .sort((a, b) => (a.id ?? 0) - (b.id ?? 0))
}

export function useSubagentTranscript(
  childConversationId: number,
  status: MaybeRefOrGetter<SubagentRunStatus>,
): UseSubagentTranscript {
  const entry = cachedTranscript(childConversationId)
  const failed = ref(false)
  let active = true
  const isActive = () => active
  // One read at a time: whatever is asked meanwhile runs once after it, so it starts after every save it was asked for.
  let wanted: 'none' | 'new' | 'full' = 'none'
  let reading: Promise<void> | null = null

  async function readOnce(full: boolean): Promise<void> {
    try {
      if (full || !entry.loaded.value) {
        const rows = await fetchConversationMessages(childConversationId, 0, isActive)
        if (!rows || !active) return
        show(entry, rows)
        entry.loaded.value = true
      }
      else {
        const rows = await fetchMessagesAfter(childConversationId, lookbackCursor(entry.raw))
        if (!active) return
        show(entry, mergeRead(entry.raw, rows))
      }
      failed.value = false
    }
    catch (e) {
      console.error('Failed to load subagent transcript:', e)
      failed.value = true
    }
  }

  // Clears `reading` in the microtask of the loop's last check: a read asked after that check starts a loop of its own
  // rather than joining one that has ended.
  async function drain(): Promise<void> {
    try {
      while (active && wanted !== 'none') {
        const next = wanted === 'full'
        wanted = 'none'
        await readOnce(next)
      }
    }
    finally {
      reading = null
    }
  }

  function read(full: boolean): Promise<void> {
    if (!active) return Promise.resolve()
    if (full) wanted = 'full'
    else if (wanted === 'none') wanted = 'new'
    reading ??= drain()
    return reading
  }

  const running = () => toValue(status) === 'RUNNING'
  // The tab's bus, not a stream of the child conversation: a Background row holding a stream for as long as its run
  // lasts takes one of the six connections a browser opens to a host over HTTP/1.1, which a few rows and a chat tab
  // use up.
  const bus = useEventBus()
  bus.onEvent('subagentrun.rows', (data) => {
    if ((data as { childConversationId?: unknown } | null)?.childConversationId === childConversationId) void read(false)
  })
  // Rows saved while the bus was away.
  bus.onOpen(() => {
    if (running()) void read(false)
  })

  watch(() => toValue(status), (now, was) => {
    if (was === 'RUNNING' && now !== 'RUNNING') void read(true)
  })

  // Always fetch: a killed or timed-out child can still persist the reply that was in flight.
  onMounted(() => void read(true))

  onUnmounted(() => {
    active = false
  })

  // `failed` stays set until a fetch succeeds, so a Retry control stays mounted while it runs.
  function retry(): Promise<void> {
    return read(true)
  }

  return { messages: entry.messages, loaded: entry.loaded, failed, revision: entry.revision, retry }
}
