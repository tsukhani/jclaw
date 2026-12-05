import { computed, ref, shallowRef, watch, type ComputedRef, type Ref } from 'vue'
import { useEventBus } from '~/composables/useEventBus'
import { useLatestRequest } from '~/composables/useLatestRequest'
import type { JclawEditRecordMetadata, JclawEditRequest } from '~/types/api'

/** A record's fields as its last {@code codingrun.jclawedit.record} event carried them. */
export interface LiveSelfEditRecord {
  recordId: number
  metadata: JclawEditRecordMetadata
}

export interface UseJclawEdits {
  /** The open conversation's waiting requests, oldest first. */
  requests: ComputedRef<JclawEditRequest[]>
  /** Records written or changed since the conversation opened, by message id: newer than the rows the page loaded. */
  liveRecords: Readonly<Ref<ReadonlyMap<number, LiveSelfEditRecord>>>
  remove: (id: string) => void
}

/**
 * The coding runs waiting in the open conversation for the operator's approval to edit JClaw's own files (JF-339), and
 * the live changes to their transcript records. Requests arrive on the event bus and are fetched on load and on each
 * reconnect, since the bus replays nothing, as {@link useMcpElicitations} does for an MCP server's form; a reconnect
 * also reads the records again through {@code refetchRecords}, since a record's change sent while the bus was down is
 * lost; it returns undefined when no record it shows could have moved on.
 */
export function useJclawEdits(
  selectedConvoId: Ref<number | null>,
  refetchRecords: () => Promise<LiveSelfEditRecord[]> | undefined,
): UseJclawEdits {
  const pending = ref<JclawEditRequest[]>([])
  const live = shallowRef<ReadonlyMap<number, LiveSelfEditRecord>>(new Map())
  // A request closed while a fetch was in flight must not come back with its response, nor one announced go.
  const closed = new Set<string>()
  let announced = new Set<string>()
  const latest = useLatestRequest()

  async function refresh() {
    const token = latest.begin()
    announced = new Set()
    const convoId = selectedConvoId.value
    if (convoId == null) {
      pending.value = []
      return
    }
    let rows: JclawEditRequest[]
    try {
      rows = await $fetch<JclawEditRequest[]>('/api/subagents/jclaw-edits', { query: { conversationId: convoId } })
    }
    catch (e) {
      console.error('Failed to load the coding runs waiting for approval:', e)
      return
    }
    if (!latest.isCurrent(token) || selectedConvoId.value !== convoId) return
    const fetched = (rows ?? []).filter(r => !closed.has(r.id))
    const arrived = pending.value.filter(r => announced.has(r.id) && !fetched.some(f => f.id === r.id))
    pending.value = [...fetched, ...arrived]
  }

  function add(request: JclawEditRequest) {
    if (request.conversationId !== selectedConvoId.value || closed.has(request.id)) return
    if (pending.value.some(r => r.id === request.id)) return
    announced.add(request.id)
    pending.value = [...pending.value, request]
  }

  function remove(id: string) {
    closed.add(id)
    pending.value = pending.value.filter(r => r.id !== id)
  }

  watch(selectedConvoId, () => {
    pending.value = []
    live.value = new Map()
    void refresh()
  }, { immediate: true })

  const { onEvent, onOpen } = useEventBus()
  onEvent('codingrun.jclawedit', data => add(data as JclawEditRequest))
  onEvent('codingrun.jclawedit.closed', (data) => {
    const id = (data as { id?: unknown } | null)?.id
    if (typeof id === 'string') remove(id)
  })
  onEvent('codingrun.jclawedit.record', (data) => {
    const { conversationId, recordId, ...fields } = (data ?? {}) as { conversationId?: unknown, recordId?: unknown }
    if (conversationId !== selectedConvoId.value || typeof recordId !== 'number') return
    const next = new Map(live.value)
    next.set(recordId, { recordId, metadata: fields as JclawEditRecordMetadata })
    live.value = next
  })
  onOpen(async () => {
    void refresh()
    const convoId = selectedConvoId.value
    const heard = live.value
    const fetching = refetchRecords()
    if (!fetching) return
    let fresh: LiveSelfEditRecord[]
    try {
      fresh = await fetching
    }
    catch (e) {
      console.error('Failed to read the records of the coding runs waiting for approval:', e)
      return
    }
    if (selectedConvoId.value !== convoId) return
    // What the server holds now, but a change heard on the bus while the read was in flight is newer still.
    const next = new Map(live.value)
    for (const r of fresh) if (live.value.get(r.recordId) === heard.get(r.recordId)) next.set(r.recordId, r)
    live.value = next
  })

  return { requests: computed(() => pending.value), liveRecords: live, remove }
}
