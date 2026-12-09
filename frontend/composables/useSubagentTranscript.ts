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
import { useConversationStream, type TurnFrame } from '~/composables/useConversationStream'
import { useEventBus } from '~/composables/useEventBus'
import { fetchConversationMessages, fetchMessagesAfter } from '~/utils/conversation-messages'
import { reconcileWindow } from '~/utils/message-reconcile'
import type { Message } from '~/types/api'
import type { SubagentRunStatus } from '~/utils/subagent-status'

/**
 * A subagent run's child transcript for the Background row that shows its latest lines (JCLAW-1205, JF-207): loaded in
 * full on every mount and, while the run is RUNNING, kept current from the child conversation's stream (JF-208), where
 * a frame that follows a save reads the rows saved since the last read. Each read hydrates the whole transcript again,
 * so every call and attachment shows on the row a reload shows it on. Fetched in full once more when the run ends, which
 * also brings a row that committed below one already read.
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
  /** The rows as the server sent them: hydration rewrites the rows it is given, so each read hydrates a copy. */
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

// A turn saves its rows before its tool_call and terminal frames go out, and a cue says rows were saved outside one.
const AFTER_A_SAVE = new Set(['init', 'tool_call', 'complete', 'error', 'stopped', 'rows'])

function show(entry: CachedTranscript, raw: Message[]): void {
  entry.raw = raw
  const prev = entry.messages.value
  const { rows, changed } = reconcileWindow(prev, structuredClone(raw))
  if (rows.length !== prev.length || rows.some((m, i) => m !== prev[i])) entry.messages.value = rows
  else if (changed) triggerRef(entry.messages)
  else return
  entry.revision.value++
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
        const known = new Set(entry.raw.map(m => m.id))
        const newest = Math.max(0, ...entry.raw.map(m => m.id ?? 0))
        const rows = await fetchMessagesAfter(childConversationId, newest)
        if (!active) return
        const added = rows.filter(m => !known.has(m.id))
        if (added.length) show(entry, [...entry.raw, ...added])
      }
      failed.value = false
    }
    catch (e) {
      console.error('Failed to load subagent transcript:', e)
      failed.value = true
    }
  }

  function read(full: boolean): Promise<void> {
    if (full) wanted = 'full'
    else if (wanted === 'none') wanted = 'new'
    reading ??= (async () => {
      while (active && wanted !== 'none') {
        const next = wanted === 'full'
        wanted = 'none'
        await readOnce(next)
      }
    })().finally(() => {
      reading = null
    })
    return reading
  }

  const stream = useConversationStream({
    onFrame: (frame: TurnFrame) => {
      if (frame.type === 'resync') void read(true)
      else if (frame.type && AFTER_A_SAVE.has(frame.type)) void read(false)
    },
    // Rows saved while the stream was away.
    onOpen: () => void read(false),
  })
  useEventBus().onOpen(() => stream.reopen())

  watch(() => toValue(status), (now, was) => {
    if (now === 'RUNNING') {
      stream.open(childConversationId)
      return
    }
    stream.close()
    if (was === 'RUNNING') void read(true)
  })

  // Always fetch: a killed or timed-out child can still persist the reply that was in flight.
  onMounted(() => {
    if (toValue(status) === 'RUNNING') stream.open(childConversationId)
    void read(true)
  })

  onUnmounted(() => {
    active = false
  })

  // `failed` stays set until a fetch succeeds, so a Retry control stays mounted while it runs.
  function retry(): Promise<void> {
    return read(true)
  }

  return { messages: entry.messages, loaded: entry.loaded, failed, revision: entry.revision, retry }
}
