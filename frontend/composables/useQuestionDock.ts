import { computed, onBeforeUnmount, ref, watch, type ComputedRef, type Ref } from 'vue'
import type { JclawEditRecordMetadata, JclawEditRequest, McpElicitation } from '~/types/api'
import type { LiveSelfEditRecord } from '~/composables/useJclawEdits'
import { outcomeAnnouncement, questionQueue, type DockQuestion, type SelfEditStanding } from '~/utils/self-edit'

export interface ShownSelfEditRecord {
  id: number
  meta: JclawEditRecordMetadata
}

export interface UseQuestionDockDeps {
  selectedConvoId: Ref<number | null>
  requests: ComputedRef<JclawEditRequest[]>
  elicitations: ComputedRef<McpElicitation[]>
  /** The self-edit records the transcript shows, with their latest fields. */
  records: ComputedRef<ShownSelfEditRecord[]>
  liveRecords: Readonly<Ref<ReadonlyMap<number, LiveSelfEditRecord>>>
  /** The open turn's calls that have started and not ended, by id, or null between turns. */
  unfinishedCalls: ComputedRef<readonly string[] | null>
}

export interface UseQuestionDock {
  /** Both kinds of question, oldest raised first; only the first docks (D26). */
  queue: ComputedRef<DockQuestion[]>
  current: ComputedRef<DockQuestion | null>
  standing: (requestId: string | undefined) => SelfEditStanding
  /** M of a request's "Request N of M": how many requests its turn has raised, whatever their state. */
  turnCount: (request: JclawEditRequest) => number
  /** The dock's polite status text (M2-02). */
  announcement: Ref<string>
  /** What the progress line says while every unfinished call of the turn waits on the operator (D11); else null. */
  waitingLabel: ComputedRef<string | null>
}

// A polite region whose new text equals its old text is not read again, so each message first empties it.
const REWRITE_MS = 150
// How long an arrival waits for the outcome of the request that closed before it, so one message says both.
const OUTCOME_WAIT_MS = 2000

/**
 * The questions waiting on the operator in the open conversation's dock, and what the dock says about them: which one
 * docks, where each self-edit record stands, the status text read on each arrival and outcome (D27), and the progress
 * line's label while the turn waits on the operator alone (D11).
 */
export function useQuestionDock(deps: UseQuestionDockDeps): UseQuestionDock {
  const queue = computed(() => questionQueue(deps.requests.value, deps.elicitations.value))
  const current = computed(() => queue.value[0] ?? null)

  function standing(requestId: string | undefined): SelfEditStanding {
    if (!requestId) return { held: false }
    const at = queue.value.findIndex(q => q.kind === 'self-edit' && q.request.id === requestId)
    if (at < 0) return { held: false }
    if (at === 0) return { held: true, behind: null }
    const ahead = queue.value.slice(0, at).find(q => q.kind === 'elicitation')
    return { held: true, behind: ahead?.kind === 'elicitation' ? { kind: 'elicitation', server: ahead.elicitation.server } : { kind: 'request' } }
  }

  function turnCount(request: JclawEditRequest): number {
    let count = request.ordinal
    for (const r of deps.requests.value) if (r.turn === request.turn) count = Math.max(count, r.ordinal)
    for (const r of deps.records.value) if (r.meta.turn === request.turn) count = Math.max(count, r.meta.ordinal ?? 0)
    return count
  }

  const announcement = ref('')
  let outcomes: string[] = []
  // By request id until spoken, so a request that docks and then sorts behind an older question, as the two lists
  // load, is said once where it ends up.
  const arrivals = new Map<string, string>()
  const awaiting = new Set<number>()
  let rewriteTimer: ReturnType<typeof setTimeout> | undefined
  let flushTimer: ReturnType<typeof setTimeout> | undefined

  // What arrives before the rewrite runs joins the message it writes.
  function flush() {
    clearTimeout(flushTimer)
    awaiting.clear()
    if ((!outcomes.length && !arrivals.size) || rewriteTimer !== undefined) return
    announcement.value = ''
    rewriteTimer = setTimeout(() => {
      rewriteTimer = undefined
      announcement.value = [...outcomes, ...arrivals.values()].join(' ')
      outcomes = []
      arrivals.clear()
    }, REWRITE_MS)
  }

  function schedule() {
    clearTimeout(flushTimer)
    if (awaiting.size) flushTimer = setTimeout(flush, OUTCOME_WAIT_MS)
    else flush()
  }

  // The records of requests this client held while they waited: their outcomes are spoken, a fresh load's are not.
  const held = new Set<number>()
  const dockedAnnounced = new Set<string>()
  const queuedAnnounced = new Set<string>()
  const refusalsAnnounced = new Set<number>()

  watch(deps.selectedConvoId, () => {
    held.clear()
    dockedAnnounced.clear()
    queuedAnnounced.clear()
    refusalsAnnounced.clear()
    outcomes = []
    arrivals.clear()
    awaiting.clear()
    clearTimeout(flushTimer)
    clearTimeout(rewriteTimer)
    rewriteTimer = undefined
  })

  watch(queue, (now, before) => {
    for (const q of before ?? []) {
      if (q.kind !== 'self-edit' || now.some(n => n.id === q.id)) continue
      if (q.request.recordId != null && held.has(q.request.recordId)) awaiting.add(q.request.recordId)
    }
    let spoke = false
    now.forEach((q, at) => {
      if (q.kind !== 'self-edit') return
      const r = q.request
      if (r.recordId != null) held.add(r.recordId)
      const count = turnCount(r)
      if (at === 0) {
        if (dockedAnnounced.has(r.id)) return
        dockedAnnounced.add(r.id)
        arrivals.set(r.id, r.ordinal > 1 && count > 1
          ? `${r.agent} asks you to approve another coding run that edits JClaw: request ${r.ordinal} of ${count}.`
          : `${r.agent} asks you to approve a coding run that edits JClaw.`)
        spoke = true
        return
      }
      if (queuedAnnounced.has(r.id)) return
      queuedAnnounced.add(r.id)
      const elicitation = now.slice(0, at).find(n => n.kind === 'elicitation')
      const spoken = dockedAnnounced.has(r.id) && !arrivals.has(r.id)
      let arrival: string
      if (elicitation?.kind !== 'elicitation') {
        arrival = `Another request waits after this one: request ${r.ordinal} of ${count}.`
      }
      else if (spoken) {
        arrival = `The request to approve a coding run that edits JClaw waits until you answer the question from ${elicitation.elicitation.server}.`
      }
      else {
        arrival = `${r.agent} asks you to approve a coding run that edits JClaw. It waits until you answer the question from ${elicitation.elicitation.server}.`
      }
      arrivals.set(r.id, arrival)
      spoke = true
    })
    if (spoke) schedule()
  })

  watch(deps.records, (records) => {
    let spoke = false
    for (const { id, meta } of records) {
      if (!held.has(id)) continue
      const text = outcomeAnnouncement(meta)
      if (text === null) continue
      held.delete(id)
      awaiting.delete(id)
      outcomes.push(text)
      spoke = true
    }
    if (spoke) schedule()
  })

  // A refusal before asking leaves no prompt behind, so only its record's arrival on the bus tells this client of it.
  watch(deps.liveRecords, (records) => {
    let spoke = false
    for (const { recordId, metadata } of records.values()) {
      if (metadata.state !== 'not_asked' || held.has(recordId) || refusalsAnnounced.has(recordId)) continue
      refusalsAnnounced.add(recordId)
      const text = outcomeAnnouncement(metadata)
      if (text) outcomes.push(text)
      spoke = true
    }
    if (spoke) schedule()
  })

  onBeforeUnmount(() => {
    clearTimeout(rewriteTimer)
    clearTimeout(flushTimer)
  })

  // A call waits on the operator while a question names it; any other unfinished call may be doing work, and the line
  // then keeps its own label.
  const waitingLabel = computed(() => {
    const unfinished = deps.unfinishedCalls.value
    if (!unfinished?.length) return null
    const approvals = new Set(deps.requests.value.map(r => r.toolCallId))
    const forms = new Set(deps.elicitations.value.map(e => e.toolCallId))
    let answer = false
    for (const id of unfinished) {
      if (forms.has(id)) answer = true
      else if (!approvals.has(id)) return null
    }
    return answer ? 'Waiting for your answer…' : 'Waiting for your approval…'
  })

  return { queue, current, standing, turnCount, announcement, waitingLabel }
}
