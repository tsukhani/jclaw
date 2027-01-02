import { computed, getCurrentScope, onScopeDispose, reactive, ref, triggerRef, watch, type ComputedRef, type Ref } from 'vue'
import { z } from 'zod'
import { useEventBus } from '~/composables/useEventBus'
import { useLatestRequest } from '~/composables/useLatestRequest'
import type { ApiErrorDetails } from '~/types/api'

export const BACKGROUND_KINDS = ['SUBAGENT', 'CODING', 'SCRAPE', 'TASK'] as const
export type BackgroundKind = typeof BACKGROUND_KINDS[number]
export const BACKGROUND_STATUSES = ['WAITING', 'RUNNING', 'PAUSED', 'COMPLETED', 'FAILED', 'STOPPED', 'TIMED_OUT'] as const
export type BackgroundStatus = typeof BACKGROUND_STATUSES[number]

/** `services.BackgroundWork.Item` as `GET /api/conversations/{id}/background-work` writes it, nulls included. */
const BackgroundItemSchema = z.object({
  kind: z.enum(BACKGROUND_KINDS),
  id: z.number(),
  name: z.string(),
  agentName: z.string().nullable(),
  status: z.enum(BACKGROUND_STATUSES),
  recordedStatus: z.string(),
  startedAt: z.string(),
  endedAt: z.string().nullable(),
  elapsedMs: z.number(),
  outcome: z.string().nullable(),
  stopping: z.boolean(),
  chatWaits: z.boolean(),
  thinking: z.boolean(),
  quietMs: z.number().nullable(),
  childConversationId: z.number().nullable(),
  childAgentId: z.number().nullable(),
  taskId: z.number().nullable(),
}).loose()
const BackgroundListingSchema = z.object({
  asOf: z.string(),
  running: z.array(BackgroundItemSchema),
  ended: z.array(BackgroundItemSchema),
}).loose()

export type BackgroundItem = z.infer<typeof BackgroundItemSchema>

export interface BackgroundRow extends BackgroundItem {
  /** `<kind>#<id>`: ids are per kind. */
  key: string
  /** A scrape's URL as the server names it, where `name` drops its scheme and "www."; null for every other kind. */
  address: string | null
}

/** How long an ended row shows once it is in view, the pointer and focus elsewhere (M1 D48, F5). */
export const ENDED_ROW_SHOWN_MS = 10_000

/** How long a coding run sends nothing before its row says so: longer than reasoning takes to reach its next step. */
export const QUIET_SHOWN_MS = 120_000

export const KIND_WORD: Record<BackgroundKind, string> = {
  SUBAGENT: 'Subagent',
  CODING: 'Coding run',
  SCRAPE: 'Scrape',
  TASK: 'Task',
}

const OPEN_WORD = { RUNNING: 'running', WAITING: 'waiting', PAUSED: 'paused' } as const

/**
 * The work not yet ended, counted by how it stands: "4 running", "1 waiting", "1 paused", leaving out a status no row
 * has. A scrape that has not started or is paused is listed among the running work, but is not running (F5).
 */
export function openCounts(rows: readonly BackgroundRow[]): string[] {
  return (Object.keys(OPEN_WORD) as Array<keyof typeof OPEN_WORD>).flatMap((status) => {
    const n = rows.filter(r => r.status === status).length
    return n ? [`${n} ${OPEN_WORD[status]}`] : []
  })
}

/** {@link openCounts} under the section's "Running work" title, which already says "running". */
export function openCountsUnderTitle(rows: readonly BackgroundRow[]): string[] {
  return openCounts(rows).map(count => count.replace(/ running$/, ''))
}

const ENDED_WORD: Partial<Record<BackgroundStatus, string>> = {
  COMPLETED: 'completed',
  FAILED: 'failed',
  STOPPED: 'stopped',
  TIMED_OUT: 'timed out',
}

const STOP_REASON = 'Stopped from the chat'

export interface ChatBackgroundWork {
  /** Work not yet ended, oldest start first, as the server lists it. */
  running: ComputedRef<BackgroundRow[]>
  /** Ended work the operator has not yet had in view for {@link ENDED_ROW_SHOWN_MS}, latest end first. */
  ended: ComputedRef<BackgroundRow[]>
  /**
   * The conversation the lists were last read for; null until a read of it answers. A failed read leaves it, since work
   * it could not read is not no work.
   */
  loadedFor: Readonly<Ref<number | null>>
  /** Bumped whenever work starts or ends while the conversation is open: the section's unseen dot. */
  arrivals: Readonly<Ref<number>>
  /**
   * Work started or ended while the rail was out of view, so the section was not mounted to count it; cleared once the
   * rail shows, after the render that mounted the section with it.
   */
  arrivedWhileHidden: Readonly<Ref<boolean>>
  /** One line for the page's live region, per ending or failed Stop. */
  announcement: Readonly<Ref<string>>
  /** The client's clock, ticking each second while any row is listed. */
  now: Readonly<Ref<number>>
  /** Time spent so far, ticking while the item runs. */
  elapsedMs: (row: BackgroundRow) => number
  /** How long a coding run has sent nothing, ticking until its next step; null for a row that does not say. */
  quietMs: (row: BackgroundRow) => number | null
  /** A Stop was asked and the work has not ended: its own report, or this page's request on its way. */
  isStopping: (row: BackgroundRow) => boolean
  /** Why the last Stop failed, until the next one. */
  stopError: (row: BackgroundRow) => string | null
  /** @param returnFocusTo where focus goes once a coding run's confirmation closes, as `useConfirm` takes it */
  stop: (row: BackgroundRow, returnFocusTo?: () => HTMLElement | null | undefined) => Promise<void>
  /** Counts time an ended row spent in view; at {@link ENDED_ROW_SHOWN_MS} it leaves. */
  seen: (row: BackgroundRow, ms: number) => void
  refresh: () => Promise<void>
}

// Module-level, like the transcript cache: an ended row the operator has seen stays gone when the conversation opens
// again, while the server still lists it for ten minutes. The rows already gone are also kept in the tab's
// sessionStorage, so a reload does not list them again and dock the rail for them.
const shownMs = new Map<string, number>()
let droppedKeys: Set<string> | null = null
const scoped = (conversationId: number, key: string) => `${conversationId}:${key}`
const SEEN_STORAGE_KEY = 'jclaw-chat-background-seen'

function dropped(): Set<string> {
  droppedKeys ??= readDropped()
  return droppedKeys
}

function readDropped(): Set<string> {
  try {
    const stored: unknown = JSON.parse(sessionStorage.getItem(SEEN_STORAGE_KEY) ?? '[]')
    return new Set(Array.isArray(stored) ? stored.filter((k): k is string => typeof k === 'string') : [])
  }
  catch {
    return new Set()
  }
}

function keepDropped(): void {
  try {
    sessionStorage.setItem(SEEN_STORAGE_KEY, JSON.stringify([...dropped()]))
  }
  catch {
    // Storage full or refused: those rows show again after a reload.
  }
}

/**
 * For tests: what the operator has already seen is forgotten, by this page alone as a reload forgets it, or by the
 * tab's storage too.
 */
export function resetBackgroundWorkMemory(reach: 'page' | 'tab' = 'tab'): void {
  shownMs.clear()
  droppedKeys = null
  if (reach === 'tab') sessionStorage.removeItem(SEEN_STORAGE_KEY)
}

/** The server's ended window passes, so the memory of the rows it no longer lists for `convo` goes with it. */
function forgetUnlisted(convo: number, ended: readonly BackgroundRow[]): void {
  const listed = new Set(ended.map(r => scoped(convo, r.key)))
  const memory = dropped()
  let forgot = false
  for (const key of memory) {
    if (key.startsWith(`${convo}:`) && !listed.has(key)) {
      memory.delete(key)
      shownMs.delete(key)
      forgot = true
    }
  }
  if (forgot) keepDropped()
}

function stopRequest(row: BackgroundRow): [string, Record<string, string>] {
  if (row.kind === 'SCRAPE') return [`/api/scrape-jobs/${row.id}/cancel`, {}]
  if (row.kind === 'TASK') return [`/api/task-runs/${row.id}/cancel`, {}]
  return [`/api/subagent-runs/${row.id}/kill`, { reason: STOP_REASON }]
}

function stopFailure(details: ApiErrorDetails | null): string {
  const status = details?.status
  if (status == null) return 'JClaw didn\'t answer'
  if (status >= 500) return 'JClaw hit an error'
  // Without an ApiResponses body (Play's bare badRequest()), `message` is the transport's method, URL and status.
  return details?.code && details.message ? details.message.replace(/\.$/, '') : `JClaw refused it (${status})`
}

// A scrape is named by its URL (services.BackgroundWork), whose scheme and "www." would fill a third of the rail's
// truncated line (M1-54).
function displayName(item: BackgroundItem): string {
  if (item.kind !== 'SCRAPE') return item.name
  const rest = item.name.replace(/^https?:\/\//i, '')
  if (rest === item.name) return item.name
  return rest.replace(/^www\./i, '').replace(/^([^/?#]+)\/$/, '$1')
}

/**
 * Where a scrape's shown name is cut (JF-798): the site, which never gives way, then the rest split at its middle, so
 * the row can cut the first half at its end and the second at its start, and two scrapes of one site that differ at the
 * end of their query read apart.
 */
export function scrapeNameParts(name: string): { site: string, head: string, tail: string } {
  const siteEnd = name.search(/[/?#]/)
  const site = siteEnd < 0 ? name : name.slice(0, siteEnd)
  const rest = Array.from(name.slice(site.length))
  const half = Math.ceil(rest.length / 2)
  return { site, head: rest.slice(0, half).join(''), tail: rest.slice(half).join('') }
}

function endedLine(row: BackgroundRow): string {
  const word = ENDED_WORD[row.status] ?? row.status.toLowerCase()
  return row.status === 'FAILED' && row.outcome ? `${row.name} ${word}: ${row.outcome}` : `${row.name} ${word}`
}

/**
 * The open conversation's background work (JF-207): its subagent and coding runs, the scrape jobs it asked for and the
 * task runs that report or deliver to it. Every change arrives as a `conversation.background_work` event, which re-reads
 * the list, so every tab shows the same work; the elapsed time ticks here from the server's figure.
 *
 * @param railShown whether the Activity rail is in view: the section is mounted only while it is
 */
export function useChatBackgroundWork(
  conversationId: Ref<number | null>,
  railShown: Readonly<Ref<boolean>> = ref(true),
): ChatBackgroundWork {
  const runningRows = ref<BackgroundRow[]>([])
  const endedRows = ref<BackgroundRow[]>([])
  const loadedFor = ref<number | null>(null)
  const receivedAt = ref(Date.now())
  const now = ref(Date.now())
  const arrivals = ref(0)
  const arrivedWhileHidden = ref(false)
  const announcement = ref('')
  const asked = reactive(new Set<string>())
  const errors = reactive(new Map<string, string>())
  /** When each coding run's latest step arrived since the rows were read. */
  const steppedAt = reactive(new Map<string, number>())
  const latest = useLatestRequest()

  const ended = computed(() => {
    const convo = loadedFor.value
    return convo == null ? [] : endedRows.value.filter(r => !dropped().has(scoped(convo, r.key)))
  })
  const running = computed(() => runningRows.value)

  function announce(text: string) {
    // The same words twice in a row are a second event: clearing first makes the region speak again.
    announcement.value = ''
    queueMicrotask(() => {
      announcement.value = text
    })
  }

  function clear() {
    runningRows.value = []
    endedRows.value = []
    loadedFor.value = null
    arrivedWhileHidden.value = false
    asked.clear()
    errors.clear()
    steppedAt.clear()
  }

  let newestRead: Promise<void> = Promise.resolve()
  function refresh(): Promise<void> {
    const read = readListing()
    newestRead = read
    return read
  }
  // Settles once the newest read has, including any read that began while it was in flight.
  async function readsSettled(): Promise<void> {
    let read: Promise<void>
    do {
      read = newestRead
      await read
    } while (read !== newestRead)
  }

  /** Counts work started or ended since the rows' listing of `convo`, and announces the ended work still shown. */
  function noteChanges(convo: number, nextRunning: BackgroundRow[], nextEnded: BackgroundRow[]) {
    const before = new Set(runningRows.value.map(r => r.key))
    const known = new Set([...before, ...endedRows.value.map(r => r.key)])
    const started = nextRunning.some(r => !before.has(r.key))
    const justEnded = nextEnded.filter(r => !known.has(r.key) || before.has(r.key))
    if (started || justEnded.length) {
      arrivals.value++
      if (!railShown.value) arrivedWhileHidden.value = true
    }
    const shown = justEnded.filter(r => !dropped().has(scoped(convo, r.key)))
    if (shown.length) announce(shown.map(endedLine).join('. '))
  }

  async function readListing(): Promise<void> {
    const convo = conversationId.value
    const token = latest.begin()
    if (convo == null) {
      clear()
      return
    }
    let listing: z.infer<typeof BackgroundListingSchema> | null = null
    try {
      listing = await fetchParsed(`/api/conversations/${convo}/background-work`, BackgroundListingSchema)
    }
    catch (e) {
      console.error('Failed to load background work:', e)
    }
    if (!listing || !latest.isCurrent(token) || conversationId.value !== convo) return
    const withKey = (item: BackgroundItem): BackgroundRow => ({
      ...item,
      name: displayName(item),
      address: item.kind === 'SCRAPE' ? item.name : null,
      key: `${item.kind}#${item.id}`,
    })
    const nextRunning = listing.running.map(withKey)
    const nextEnded = listing.ended.map(withKey)

    // The first listing of a conversation, one after a failed read included, is what it holds, not news.
    if (loadedFor.value === convo) noteChanges(convo, nextRunning, nextEnded)
    forgetUnlisted(convo, nextEnded)
    const stillRunning = new Set(nextRunning.map(r => r.key))
    for (const key of asked) if (!stillRunning.has(key)) asked.delete(key)
    for (const key of errors.keys()) if (!stillRunning.has(key)) errors.delete(key)

    runningRows.value = nextRunning
    endedRows.value = nextEnded
    steppedAt.clear()
    receivedAt.value = Date.now()
    now.value = receivedAt.value
    loadedFor.value = convo
  }

  watch(conversationId, () => {
    clear()
    void refresh()
  }, { immediate: true })

  watch(railShown, (shown) => {
    if (shown) arrivedWhileHidden.value = false
  }, { flush: 'post' })

  const { onEvent, onOpen } = useEventBus()
  onEvent('conversation.background_work', (data) => {
    const id = (data as { conversationId?: unknown } | null)?.conversationId
    if (id != null && id === conversationId.value) void refresh()
  })
  onEvent('codingrun.step', (data) => {
    const step = data as { runId?: unknown, kind?: unknown } | null
    const row = runningRows.value.find(r => r.kind === 'CODING' && r.id === step?.runId)
    if (!row) return
    row.thinking = step?.kind === 'thought'
    steppedAt.set(row.key, Date.now())
  })
  // The bus replays nothing, so a change published while it was down is read here.
  onOpen(() => void refresh())

  let clock: ReturnType<typeof setInterval> | undefined
  watch(() => runningRows.value.length + ended.value.length > 0, (listed) => {
    clearInterval(clock)
    clock = undefined
    if (!listed) return
    now.value = Date.now()
    clock = setInterval(() => {
      now.value = Date.now()
    }, 1000)
  }, { immediate: true })
  if (getCurrentScope()) onScopeDispose(() => clearInterval(clock))

  function elapsedMs(row: BackgroundRow): number {
    return row.status === 'RUNNING' ? row.elapsedMs + Math.max(0, now.value - receivedAt.value) : row.elapsedMs
  }

  function quietMs(row: BackgroundRow): number | null {
    if (row.quietMs === null) return null
    const stepped = steppedAt.get(row.key)
    return stepped === undefined ? row.quietMs + Math.max(0, now.value - receivedAt.value) : Math.max(0, now.value - stepped)
  }

  const { confirm } = useConfirm()

  async function stop(row: BackgroundRow, returnFocusTo?: () => HTMLElement | null | undefined): Promise<void> {
    const convo = loadedFor.value
    if (asked.has(row.key) || row.stopping) return
    if (row.kind === 'CODING') {
      // A coding run force-terminates an external harness, so it asks first, as its monitor always has.
      const ok = await confirm({
        title: 'Kill coding run',
        message: `Stop coding run "${row.name}"? The external harness will be force-terminated.`,
        confirmText: 'Kill run',
        variant: 'danger',
        returnFocusTo,
      })
      if (!ok) return
    }
    const [url, body] = stopRequest(row)
    errors.delete(row.key)
    asked.add(row.key)
    const { mutate, errorDetails } = useApiMutation()
    const done = await mutate(url, { method: 'POST', body })
    if (loadedFor.value !== convo) return
    if (done !== null) {
      await refresh()
      return
    }
    asked.delete(row.key)
    // Each kind refuses work that already ended in its own way (a scrape 409s, a task run 400s), so a read after the
    // refusal decides: work it lists as ended stopped on its own, and that read announces how. An event's read that
    // began meanwhile discards this one, and is also newer than the refusal, so the decision waits for it.
    void refresh()
    await readsSettled()
    if (loadedFor.value !== convo || !runningRows.value.some(r => r.key === row.key)) return
    const reason = stopFailure(errorDetails.value)
    errors.set(row.key, `Couldn't stop it: ${reason}.`)
    announce(`Couldn't stop ${row.name}: ${reason}.`)
  }

  function seen(row: BackgroundRow, ms: number) {
    const convo = loadedFor.value
    if (convo == null) return
    const key = scoped(convo, row.key)
    const total = (shownMs.get(key) ?? 0) + ms
    shownMs.set(key, total)
    if (total >= ENDED_ROW_SHOWN_MS && !dropped().has(key)) {
      dropped().add(key)
      keepDropped()
      // `dropped()` is not reactive, so the ended list is told its filter changed.
      triggerRef(endedRows)
    }
  }

  return {
    running,
    ended,
    loadedFor,
    arrivals,
    arrivedWhileHidden,
    announcement,
    now,
    elapsedMs,
    quietMs,
    isStopping: row => row.stopping || asked.has(row.key),
    stopError: row => errors.get(row.key) ?? null,
    stop,
    seen,
    refresh,
  }
}

/** "4:12", or "1:02:03" past the hour. */
export function formatElapsed(ms: number): string {
  const s = Math.max(0, Math.floor(ms / 1000))
  const h = Math.floor(s / 3600)
  const m = Math.floor(s / 60) % 60
  const ss = String(s % 60).padStart(2, '0')
  return h > 0 ? `${h}:${String(m).padStart(2, '0')}:${ss}` : `${m}:${ss}`
}
