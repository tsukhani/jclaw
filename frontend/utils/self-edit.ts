import type { InjectionKey } from 'vue'
import type { JclawEditFolder, JclawEditRecordMetadata, JclawEditRequest, McpElicitation, Message } from '~/types/api'

/** The {@code messageKind} of the transcript's record of a request to edit JClaw's own files (JF-339). */
export const SELF_EDIT_KIND = 'self_edit_approval'

/** Past this many ordinary folders the prompt lists only the first {@link COLLAPSED_FOLDERS} until asked. */
export const COLLAPSE_FOLDERS_OVER = 16
export const COLLAPSED_FOLDERS = 12

/** "14:27" in a 24-hour locale, "02:27 PM" in en-US: the MCP elicitation's deadline formatter. Null when unparsable. */
export function timeOfDay(iso: string | null | undefined): string | null {
  if (!iso) return null
  const d = new Date(iso)
  return Number.isNaN(d.getTime()) ? null : d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })
}

export function withSlash(name: string): string {
  return name.endsWith('/') ? name : `${name}/`
}

/**
 * C-locale order on the bare name, the same in every browser, with dot-folders last: they hold tools' settings, and
 * listed first they filled the collapsed list in place of the folders a run is asked to change.
 */
export function byFolderName(a: string, b: string): number {
  const x = a.replace(/\/$/, '')
  const y = b.replace(/\/$/, '')
  const dot = Number(x.startsWith('.')) - Number(y.startsWith('.'))
  if (dot !== 0) return dot
  if (x < y) return -1
  return x > y ? 1 : 0
}

// AC2 names the checkout's state folders in this order; the server sends the hidden ones sorted.
const STATE_FOLDERS = ['data', 'certs', 'logs']

/** The hidden folders as the prompt names them: the state folders first, in AC2's order, then the rest by name. */
export function hiddenOrder(hidden: readonly string[]): string[] {
  const rank = (name: string) => {
    const i = STATE_FOLDERS.indexOf(name.replace(/\/$/, ''))
    return i < 0 ? STATE_FOLDERS.length : i
  }
  return [...hidden].sort((a, b) => rank(a) - rank(b) || byFolderName(a, b))
}

export interface FolderGroups {
  /** Folders something besides the run reads or runs, each with what does. */
  outside: JclawEditFolder[]
  others: JclawEditFolder[]
}

export function folderGroups(writable: readonly JclawEditFolder[]): FolderGroups {
  const sorted = [...writable].sort((a, b) => byFolderName(a.name, b.name))
  return { outside: sorted.filter(f => f.usedOutside), others: sorted.filter(f => !f.usedOutside) }
}

function separatorAfter(i: number, count: number): string {
  if (i < count - 2) return ', '
  return i === count - 2 ? ' and ' : ''
}

/** "a", "a and b", "a, b and c": each name with the separator after it. */
export function joined(items: readonly string[]): Array<{ name: string, sep: string }> {
  return items.map((name, i) => ({ name, sep: separatorAfter(i, items.length) }))
}

export function recordMeta(msg: Pick<Message, 'metadata'>): JclawEditRecordMetadata {
  return (msg.metadata ?? { state: 'pending' }) as unknown as JclawEditRecordMetadata
}

/** Where the client stands on a pending request: its prompt docked, queued behind another question, or not held. */
export type SelfEditStanding
  = | { held: false }
    | { held: true, behind: null }
    | { held: true, behind: { kind: 'request' } | { kind: 'elicitation', server: string } }

/** What the chat page tells a record about the open conversation's dock; a record drawn elsewhere holds no prompt. */
export interface SelfEditDockContext {
  standing: (requestId: string | undefined) => SelfEditStanding
  conversationId: () => number | null
}
export const selfEditDockKey: InjectionKey<SelfEditDockContext> = Symbol('selfEditDock')

export type RecordTone = 'pending' | 'approved' | 'declined' | 'lapsed' | 'refused'

export interface RecordView {
  label: string
  tone: RecordTone
  icon: 'command' | 'refused' | 'failed'
  line: string
}

const ORIGIN_NAMES: Record<string, string> = { telegram: 'Telegram', slack: 'Slack', whatsapp: 'WhatsApp' }

function notWebChatLine(origin: string | undefined): string {
  if (origin === 'voice') return 'You asked in voice mode. JClaw asks about runs like this only in the typed web chat, so ask there.'
  if (origin === 'app') {
    return 'This turn came from a hosted app, which writes its own messages. JClaw asks about runs like this only in the web chat.'
  }
  if (origin === 'api') {
    return 'This turn came through the API, where no one is watching to answer. JClaw asks about runs like this only in the web chat.'
  }
  return `You asked from ${ORIGIN_NAMES[origin ?? ''] ?? origin ?? 'a channel'}. JClaw asks about runs like this only in the web chat, so ask there.`
}

function lapsedLine(meta: JclawEditRecordMetadata): string {
  if (meta.reason === 'stopped') return 'The turn stopped before you answered, so nothing started.'
  if (meta.reason === 'restart') return 'JClaw restarted before you answered, so nothing started.'
  return `No answer by ${timeOfDay(meta.deadline) ?? 'its deadline'}, so nothing started.`
}

function heldLine(behind: Extract<SelfEditStanding, { held: true }>['behind'], deadline: string): string {
  if (behind === null) return `Approve or decline it below, by ${deadline}.`
  if (behind.kind === 'elicitation') {
    return `Waiting: answer the question from ${behind.server} below first. This one lapses at ${deadline}.`
  }
  return `Waiting: answer the request above first. This one lapses at ${deadline}.`
}

/**
 * The record's pill, icon and outcome line. A pending row the client holds no prompt for reads without "below", and
 * once past its deadline it is drawn lapsed until the server's row arrives: a row a restart left pending would
 * otherwise claim a wait that cannot end.
 */
export function recordView(meta: JclawEditRecordMetadata, standing: SelfEditStanding, now: number): RecordView {
  const deadline = timeOfDay(meta.deadline) ?? 'its deadline'
  const answered = timeOfDay(meta.answeredAt) ?? 'once'
  switch (meta.state) {
    case 'pending': {
      if (!standing.held) {
        const due = meta.deadline ? Date.parse(meta.deadline) : Number.NaN
        if (Number.isFinite(due) && now >= due) {
          return { label: 'Lapsed', tone: 'lapsed', icon: 'command', line: lapsedLine({ ...meta, reason: 'deadline' }) }
        }
        return { label: 'Waiting for you', tone: 'pending', icon: 'command', line: `Waiting for your answer, by ${deadline}.` }
      }
      return { label: 'Waiting for you', tone: 'pending', icon: 'command', line: heldLine(standing.behind, deadline) }
    }
    case 'approved':
      return {
        label: 'Approved',
        tone: 'approved',
        icon: 'command',
        line: `You approved it at ${answered}. Coding run #${meta.runId} started in ${meta.harnessName ?? 'the coding harness'}.`,
      }
    case 'start_failed':
      return {
        label: 'Did not start',
        tone: 'refused',
        icon: 'failed',
        line: `You approved it at ${answered}, but the run did not start: ${meta.detail ?? 'JClaw could not start it'}. Nothing changed.`,
      }
    case 'declined':
      return { label: 'Declined', tone: 'declined', icon: 'command', line: `You declined it at ${answered}. Nothing started.` }
    case 'lapsed':
      return { label: 'Lapsed', tone: 'lapsed', icon: 'command', line: lapsedLine(meta) }
    default:
      return { label: 'Not asked', tone: 'refused', icon: 'refused', line: notAskedLine(meta) }
  }
}

function notAskedLine(meta: JclawEditRecordMetadata): string {
  switch (meta.reason) {
    case 'not_web_chat':
      return notWebChatLine(meta.origin)
    case 'sandbox':
      return 'JClaw cannot start the coding-run sandbox on this computer, so it cannot confine this run. Nothing started. Settings › Coding shows why.'
    case 'not_confinable':
      return `JClaw cannot confine this run: ${meta.detail ?? 'its sandbox refused it'}. Nothing started.`
    case 'linux':
      return 'JClaw does not run one on Linux. Its sandbox there cannot stop the run from making a .git folder, or from'
        + ' creating a path it may only read while that path does not exist yet, and a coding harness, or the Node.js it'
        + ' runs on, cannot start in it when installed in your home folder. Nothing started.'
    case 'dev_mode':
      return 'JClaw is running in DEV mode, where it loads changed code at the next request, so the run\'s edits would'
        + ' run before you read them. Start JClaw in production mode (./jclaw.sh start, without --dev) to allow runs'
        + ' like this. Nothing started.'
    case 'not_git_checkout':
      return 'JClaw\'s folder is not a Git checkout, as on an installed bundle, so Git cannot show you what the run'
        + ' changed, and a bundle holds no source code to fix. Run JClaw from a Git clone to allow runs like this.'
        + ' Nothing started.'
    default:
      return 'This conversation has read outside content, so JClaw will not ask here. Start a new conversation to ask again.'
  }
}

function originPhrase(origin: string | undefined): string {
  if (origin === 'voice') return 'from voice mode'
  if (origin === 'app') return 'from a hosted app'
  if (origin === 'api') return 'through the API'
  return `from ${ORIGIN_NAMES[origin ?? ''] ?? origin ?? 'a channel'}`
}

/** What the dock's status says once a request comes to {@code meta}'s state; null while it is still pending. */
export function outcomeAnnouncement(meta: JclawEditRecordMetadata): string | null {
  switch (meta.state) {
    case 'approved':
      return `Approved. Coding run #${meta.runId} started.`
    case 'start_failed':
      return `Approved, but the run did not start: ${meta.detail ?? 'JClaw could not start it'}. Nothing changed.`
    case 'declined':
      return 'Declined. Nothing started.'
    case 'lapsed':
      if (meta.reason === 'stopped') return 'The turn stopped before you answered. Nothing started.'
      if (meta.reason === 'restart') return 'The request lapsed: JClaw restarted before you answered. Nothing started.'
      return `The request lapsed at ${timeOfDay(meta.deadline) ?? 'its deadline'}. Nothing started.`
    case 'not_asked':
      if (meta.reason === 'not_web_chat') return `JClaw did not ask: the request came ${originPhrase(meta.origin)}. Nothing started.`
      if (meta.reason === 'sandbox') {
        return 'JClaw did not ask: it cannot start the coding-run sandbox on this computer. Nothing started.'
      }
      if (meta.reason === 'not_confinable') {
        return `JClaw did not ask, because it cannot confine this run: ${meta.detail ?? 'its sandbox refused it'}. Nothing started.`
      }
      if (meta.reason === 'linux') {
        return 'JClaw did not ask: it does not run a coding run that edits JClaw on Linux. Nothing started.'
      }
      if (meta.reason === 'dev_mode') {
        return 'JClaw did not ask: it is running in DEV mode. Start it in production mode to allow this run. Nothing started.'
      }
      if (meta.reason === 'not_git_checkout') {
        return 'JClaw did not ask: its folder is not a Git checkout. Run it from a Git clone to allow this run. Nothing started.'
      }
      return 'JClaw did not ask: this conversation has read outside content. Nothing started.'
    default:
      return null
  }
}

/** One question waiting in the open conversation: a self-edit request or an MCP server's form. */
export type DockQuestion
  = | { kind: 'self-edit', id: string, raisedAt: number, request: JclawEditRequest }
    | { kind: 'elicitation', id: string, raisedAt: number, elicitation: McpElicitation }

// An elicitation carries no raise time, and McpElicitations.ANSWER_WAIT holds every one for five minutes.
const ELICITATION_WAIT_MS = 5 * 60 * 1000

/** Both kinds in one queue, oldest raised first, as each kind's own list already orders itself (D26). */
export function questionQueue(requests: readonly JclawEditRequest[], elicitations: readonly McpElicitation[]): DockQuestion[] {
  const queue: DockQuestion[] = [
    ...requests.map(request => ({ kind: 'self-edit' as const, id: request.id, raisedAt: Date.parse(request.raisedAt), request })),
    ...elicitations.map(elicitation => ({
      kind: 'elicitation' as const,
      id: elicitation.id,
      raisedAt: Date.parse(elicitation.expiresAt) - ELICITATION_WAIT_MS,
      elicitation,
    })),
  ]
  return queue
    .map((q, i) => ({ q, i }))
    .sort((a, b) => (a.q.raisedAt - b.q.raisedAt) || (a.i - b.i))
    .map(({ q }) => q)
}

/** The rows to list, and the records each row draws under its tool calls. */
export interface GroupedSelfEditRecords<T> {
  rows: T[]
  attached: Map<T, T[]>
}

/**
 * Each record taken into the row holding its tool call, drawn there between the calls and the reply: a record is
 * written when its request is raised, so it sorts ahead of the assistant row that holds the call, and a reload hangs
 * the calls on the turn's reply row. A record whose call no row holds stays a row of its own, after `live`, the turn
 * still streaming, when it came after that turn's message. A call the streaming bubble lists from its start holds no
 * record until its round is saved, so the open round reads as M2 draws it: its calls, its text, then the record.
 */
export function groupSelfEditRecords<T extends Pick<Message, 'role' | 'messageKind' | 'metadata' | 'toolCalls'>>(
  rows: readonly T[], live: T | null = null): GroupedSelfEditRecords<T> {
  const attached = new Map<T, T[]>()
  if (!rows.some(r => r.messageKind === SELF_EDIT_KIND)) return { rows: [...rows], attached }
  // Within the record's own turn: a call's id is the provider's, and nothing keeps it unique across turns.
  const holderOf = (at: number, callId: string): T | undefined => {
    const holds = (r: T) => (r.toolCalls ?? []).some(call => call.id === callId && !call._unsaved)
    for (let i = at + 1; i < rows.length && rows[i]!.role !== 'user'; i++) if (holds(rows[i]!)) return rows[i]
    for (let i = at - 1; i >= 0 && rows[i]!.role !== 'user'; i--) if (holds(rows[i]!)) return rows[i]
    return undefined
  }
  const out: T[] = []
  rows.forEach((r, at) => {
    const callId = r.messageKind === SELF_EDIT_KIND ? recordMeta(r).toolCallId : undefined
    const row = callId ? holderOf(at, callId) : undefined
    if (row) attached.set(row, [...(attached.get(row) ?? []), r])
    else out.push(r)
  })
  const at = live ? out.indexOf(live) : -1
  if (at < 0) return { rows: out, attached }
  let start = at
  while (start > 0 && out[start - 1]!.role !== 'user') start--
  const turn = out.slice(start, at)
  const records = turn.filter(r => r.messageKind === SELF_EDIT_KIND)
  if (!records.length) return { rows: out, attached }
  return {
    rows: [...out.slice(0, start), ...turn.filter(r => r.messageKind !== SELF_EDIT_KIND), live!, ...records, ...out.slice(at + 1)],
    attached,
  }
}
