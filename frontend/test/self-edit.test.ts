import { describe, it, expect } from 'vitest'
import {
  byFolderName,
  folderGroups,
  hiddenOrder,
  joined,
  outcomeAnnouncement,
  groupSelfEditRecords,
  questionQueue,
  recordView,
  type SelfEditStanding,
} from '~/utils/self-edit'
import type { JclawEditRecordMetadata } from '~/types/api'
import { clock, editRecord, editRequest, elicitation } from './self-edit-fixtures'

const DEADLINE = '2026-12-05T06:27:00Z'
const ANSWERED = '2026-12-05T06:24:00Z'
const BEFORE = Date.parse(DEADLINE) - 60_000
const NOT_HELD: SelfEditStanding = { held: false }
const LINKED = '/home/op/.claude, where the coding harness keeps its state, leads through a link into /srv/jclaw/logs, which'
  + ' a confined run may not read. Make it a real file or folder, and start the run again'

function meta(fields: Partial<JclawEditRecordMetadata>): JclawEditRecordMetadata {
  return { state: 'pending', deadline: DEADLINE, harnessName: 'Claude Code', ...fields }
}

describe('folder order', () => {
  it('sorts by C-locale byte order, the same in every browser, with dot-folders after the rest', () => {
    const names = ['test', '.git', 'Zeta', 'app', '.claude', 'conf', '_bmad']
    expect([...names].sort(byFolderName)).toEqual(['Zeta', '_bmad', 'app', 'conf', 'test', '.claude', '.git'])
  })

  it('names the state folders first in the order the request names them, then the rest by name', () => {
    expect(hiddenOrder(['certs', 'data', 'logs', 'workspace', 'backups'])).toEqual(['data', 'certs', 'logs', 'backups', 'workspace'])
    expect(hiddenOrder([])).toEqual([])
  })

  it('splits the folders something outside the run reads from the others, each group in folder order', () => {
    const { outside, others } = folderGroups([
      { name: 'test', usedOutside: null },
      { name: 'conf', usedOutside: 'JClaw reads it when it next starts' },
      { name: '.idea', usedOutside: null },
      { name: 'app', usedOutside: null },
    ])
    expect(outside.map(f => f.name)).toEqual(['conf'])
    expect(others.map(f => f.name)).toEqual(['app', 'test', '.idea'])
  })

  it('joins one, two and three names as a sentence does', () => {
    const text = (items: string[]) => joined(items).map(({ name, sep }) => name + sep).join('')
    expect(text([])).toBe('')
    expect(text(['data/'])).toBe('data/')
    expect(text(['data/', 'certs/'])).toBe('data/ and certs/')
    expect(text(['data/', 'certs/', 'logs/'])).toBe('data/, certs/ and logs/')
  })
})

describe('recordView — the transcript record of each outcome', () => {
  it('reads a request the dock holds as waiting below, by its deadline', () => {
    expect(recordView(meta({}), { held: true, behind: null }, BEFORE)).toEqual({
      label: 'Waiting for you',
      tone: 'pending',
      icon: 'command',
      line: `Approve or decline it below, by ${clock(DEADLINE)}.`,
    })
  })

  it('reads a queued request as waiting on the one before it, a request or an MCP server\'s question', () => {
    expect(recordView(meta({}), { held: true, behind: { kind: 'request' } }, BEFORE).line)
      .toBe(`Waiting: answer the request above first. This one lapses at ${clock(DEADLINE)}.`)
    expect(recordView(meta({}), { held: true, behind: { kind: 'elicitation', server: 'jira' } }, BEFORE).line)
      .toBe(`Waiting: answer the question from jira below first. This one lapses at ${clock(DEADLINE)}.`)
  })

  it('reads a pending row no prompt holds without "below", and as lapsed from its deadline on', () => {
    expect(recordView(meta({}), NOT_HELD, Date.parse(DEADLINE) - 1)).toEqual({
      label: 'Waiting for you',
      tone: 'pending',
      icon: 'command',
      line: `Waiting for your answer, by ${clock(DEADLINE)}.`,
    })
    expect(recordView(meta({}), NOT_HELD, Date.parse(DEADLINE))).toEqual({
      label: 'Lapsed',
      tone: 'lapsed',
      icon: 'command',
      line: `No answer by ${clock(DEADLINE)}, so nothing started.`,
    })
    expect(recordView(meta({}), { held: true, behind: null }, Date.parse(DEADLINE) + 1).label).toBe('Waiting for you')
  })

  it('names the run an approval started, and the reason one did not start', () => {
    expect(recordView(meta({ state: 'approved', answeredAt: ANSWERED, runId: 418 }), NOT_HELD, BEFORE)).toEqual({
      label: 'Approved',
      tone: 'approved',
      icon: 'command',
      line: `You approved it at ${clock(ANSWERED)}. Coding run #418 started in Claude Code.`,
    })
    expect(recordView(meta({ state: 'start_failed', answeredAt: ANSWERED, detail: 'the sandbox could not start' }), NOT_HELD, BEFORE))
      .toEqual({
        label: 'Did not start',
        tone: 'refused',
        icon: 'failed',
        line: `You approved it at ${clock(ANSWERED)}, but the run did not start: the sandbox could not start. Nothing changed.`,
      })
  })

  it('reads a decline and each way a request lapses', () => {
    expect(recordView(meta({ state: 'declined', answeredAt: ANSWERED }), NOT_HELD, BEFORE)).toEqual({
      label: 'Declined',
      tone: 'declined',
      icon: 'command',
      line: `You declined it at ${clock(ANSWERED)}. Nothing started.`,
    })
    const lapsed = (reason: string) => recordView(meta({ state: 'lapsed', reason }), NOT_HELD, BEFORE)
    expect(lapsed('deadline')).toEqual({ label: 'Lapsed', tone: 'lapsed', icon: 'command', line: `No answer by ${clock(DEADLINE)}, so nothing started.` })
    expect(lapsed('stopped').line).toBe('The turn stopped before you answered, so nothing started.')
    expect(lapsed('restart').line).toBe('JClaw restarted before you answered, so nothing started.')
  })

  it('reads each refusal before asking, naming the channel a request came from', () => {
    const notAsked = (fields: Partial<JclawEditRecordMetadata>) => recordView(meta({ state: 'not_asked', ...fields }), NOT_HELD, BEFORE)
    expect(notAsked({ reason: 'outside_content' })).toEqual({
      label: 'Not asked',
      tone: 'refused',
      icon: 'refused',
      line: 'This conversation has read outside content, so JClaw will not ask here. Start a new conversation to ask again.',
    })
    expect(notAsked({ reason: 'sandbox' }).line)
      .toBe('JClaw cannot start the coding-run sandbox on this computer, so it cannot confine this run. Nothing started. Settings › Coding shows why.')
    expect(notAsked({ reason: 'not_confinable', detail: LINKED }).line)
      .toBe(`JClaw cannot confine this run: ${LINKED}. Nothing started.`)
    expect(notAsked({ reason: 'not_web_chat', origin: 'telegram' }).line)
      .toBe('You asked from Telegram. JClaw asks about runs like this only in the web chat, so ask there.')
    expect(notAsked({ reason: 'not_web_chat', origin: 'whatsapp' }).line)
      .toBe('You asked from WhatsApp. JClaw asks about runs like this only in the web chat, so ask there.')
    expect(notAsked({ reason: 'not_web_chat', origin: 'slack' }).line)
      .toBe('You asked from Slack. JClaw asks about runs like this only in the web chat, so ask there.')
    expect(notAsked({ reason: 'not_web_chat', origin: 'voice' }).line)
      .toBe('You asked in voice mode. JClaw asks about runs like this only in the typed web chat, so ask there.')
    expect(notAsked({ reason: 'not_web_chat', origin: 'app' }).line)
      .toBe('This turn came from a hosted app, which writes its own messages. JClaw asks about runs like this only in the web chat.')
    expect(notAsked({ reason: 'not_web_chat', origin: 'api' }).line)
      .toBe('This turn came through the API, where no one is watching to answer. JClaw asks about runs like this only in the web chat.')
  })

  it('reads the refusals where JClaw never asks: on Linux, and in DEV mode or outside a Git checkout with how to allow the run', () => {
    const notAsked = (reason: string) => recordView(meta({ state: 'not_asked', reason }), NOT_HELD, BEFORE)
    expect(notAsked('linux')).toEqual({
      label: 'Not asked',
      tone: 'refused',
      icon: 'refused',
      line: 'JClaw does not run one on Linux. Its sandbox there cannot stop the run from making a .git folder, or from'
        + ' creating a path it may only read while that path does not exist yet, and a coding harness, or the Node.js it'
        + ' runs on, cannot start in it when installed in your home folder. Nothing started.',
    })
    expect(notAsked('dev_mode')).toEqual({
      label: 'Not asked',
      tone: 'refused',
      icon: 'refused',
      line: 'JClaw is running in DEV mode, where it loads changed code at the next request, so the run\'s edits would'
        + ' run before you read them. Start JClaw in production mode (./jclaw.sh start, without --dev) to allow runs'
        + ' like this. Nothing started.',
    })
    expect(notAsked('not_git_checkout')).toEqual({
      label: 'Not asked',
      tone: 'refused',
      icon: 'refused',
      line: 'JClaw\'s folder is not a Git checkout, as on an installed bundle, so Git cannot show you what the run'
        + ' changed, and a bundle holds no source code to fix. Run JClaw from a Git clone to allow runs like this.'
        + ' Nothing started.',
    })
  })
})

describe('outcomeAnnouncement — what the dock\'s status says', () => {
  it('says nothing while the request waits, and each outcome once it has one', () => {
    expect(outcomeAnnouncement(meta({}))).toBeNull()
    expect(outcomeAnnouncement(meta({ state: 'approved', runId: 418 }))).toBe('Approved. Coding run #418 started.')
    expect(outcomeAnnouncement(meta({ state: 'start_failed', detail: 'the harness is not installed' })))
      .toBe('Approved, but the run did not start: the harness is not installed. Nothing changed.')
    expect(outcomeAnnouncement(meta({ state: 'declined' }))).toBe('Declined. Nothing started.')
    expect(outcomeAnnouncement(meta({ state: 'lapsed', reason: 'deadline' }))).toBe(`The request lapsed at ${clock(DEADLINE)}. Nothing started.`)
    expect(outcomeAnnouncement(meta({ state: 'lapsed', reason: 'stopped' }))).toBe('The turn stopped before you answered. Nothing started.')
    expect(outcomeAnnouncement(meta({ state: 'lapsed', reason: 'restart' })))
      .toBe('The request lapsed: JClaw restarted before you answered. Nothing started.')
    expect(outcomeAnnouncement(meta({ state: 'not_asked', reason: 'outside_content' })))
      .toBe('JClaw did not ask: this conversation has read outside content. Nothing started.')
    expect(outcomeAnnouncement(meta({ state: 'not_asked', reason: 'sandbox' })))
      .toBe('JClaw did not ask: it cannot start the coding-run sandbox on this computer. Nothing started.')
    expect(outcomeAnnouncement(meta({ state: 'not_asked', reason: 'not_confinable', detail: LINKED })))
      .toBe(`JClaw did not ask, because it cannot confine this run: ${LINKED}. Nothing started.`)
    expect(outcomeAnnouncement(meta({ state: 'not_asked', reason: 'not_web_chat', origin: 'telegram' })))
      .toBe('JClaw did not ask: the request came from Telegram. Nothing started.')
    expect(outcomeAnnouncement(meta({ state: 'not_asked', reason: 'not_web_chat', origin: 'api' })))
      .toBe('JClaw did not ask: the request came through the API. Nothing started.')
    expect(outcomeAnnouncement(meta({ state: 'not_asked', reason: 'linux' })))
      .toBe('JClaw did not ask: it does not run a coding run that edits JClaw on Linux. Nothing started.')
    expect(outcomeAnnouncement(meta({ state: 'not_asked', reason: 'dev_mode' })))
      .toBe('JClaw did not ask: it is running in DEV mode. Start it in production mode to allow this run. Nothing started.')
    expect(outcomeAnnouncement(meta({ state: 'not_asked', reason: 'not_git_checkout' })))
      .toBe('JClaw did not ask: its folder is not a Git checkout. Run it from a Git clone to allow this run. Nothing started.')
  })
})

describe('questionQueue — one dock for both kinds of question', () => {
  it('orders them by when each was raised, an MCP form five minutes before it expires', () => {
    const early = editRequest({ id: 'a', raisedAt: '2026-12-05T06:20:00Z' })
    const late = editRequest({ id: 'b', raisedAt: '2026-12-05T06:26:00Z' })
    const form = elicitation('f', { expiresAt: '2026-12-05T06:28:00Z' })
    expect(questionQueue([early, late], [form]).map(q => q.id)).toEqual(['a', 'f', 'b'])
    expect(questionQueue([], []).map(q => q.id)).toEqual([])
  })

  it('keeps the order each list arrived in when two were raised at once', () => {
    const request = editRequest({ id: 'a', raisedAt: '2026-12-05T06:23:00Z' })
    const form = elicitation('f', { expiresAt: '2026-12-05T06:28:00Z' })
    expect(questionQueue([request], [form]).map(q => q.id)).toEqual(['a', 'f'])
  })
})

describe('groupSelfEditRecords — a record sits under the call that raised it', () => {
  it('takes a record into the row holding its call, and leaves one whose call no row holds a row of its own', () => {
    const user = { id: 1, role: 'user', content: 'Rename it', messageKind: null, metadata: null, toolCalls: undefined }
    const record = { ...editRecord(2, { toolCallId: 'call-1' }) }
    const stray = { ...editRecord(3, { toolCallId: 'call-9', requestId: 'req-9' }) }
    const second = { ...editRecord(4, { toolCallId: 'call-2', requestId: 'req-2', ordinal: 2 }) }
    const reply = {
      id: 5, role: 'assistant', content: 'Done', messageKind: null, metadata: null,
      toolCalls: [{ id: 'call-1', name: 'subagent_spawn', arguments: '{}' }, { id: 'call-2', name: 'subagent_spawn', arguments: '{}' }],
    }
    const rows = [user, record, stray, second, reply] as Array<Record<string, unknown>>
    const grouped = groupSelfEditRecords(rows as never[])
    expect(grouped.rows.map(r => (r as { id: number }).id)).toEqual([1, 3, 5])
    expect([...grouped.attached.entries()].map(([row, records]) => [(row as { id: number }).id, records.map(r => (r as { id: number }).id)]))
      .toEqual([[5, [2, 4]]])
  })

  it('takes a record into its own turn\'s row when a later turn\'s call has the same id', () => {
    const first = { id: 1, role: 'user', content: 'Rename it', messageKind: null, metadata: null }
    const record = { ...editRecord(2, { state: 'declined', toolCallId: 'call_0' }) }
    const reply = {
      id: 3, role: 'assistant', content: 'Declined', messageKind: null, metadata: null,
      toolCalls: [{ id: 'call_0', name: 'subagent_spawn', arguments: '{}' }],
    }
    const second = { id: 4, role: 'user', content: 'List the files', messageKind: null, metadata: null }
    const later = {
      id: 5, role: 'assistant', content: 'Here they are', messageKind: null, metadata: null,
      toolCalls: [{ id: 'call_0', name: 'filesystem', arguments: '{}' }],
    }
    const grouped = groupSelfEditRecords([first, record, reply, second, later] as never[])
    expect(grouped.rows.map(r => (r as { id: number }).id)).toEqual([1, 3, 4, 5])
    expect([...grouped.attached.entries()].map(([row, records]) => [(row as { id: number }).id, records.map(r => (r as { id: number }).id)]))
      .toEqual([[3, [2]]])
  })

  it('draws a record of the turn still streaming after its bubble when no row holds its call', () => {
    const earlier = { ...editRecord(2, { state: 'declined', toolCallId: 'call-0' }) }
    const user = { id: 3, role: 'user', content: 'Fix it', messageKind: null, metadata: null }
    const record = { ...editRecord(4, { toolCallId: 'call-1' }) }
    const bubble = { _key: 'live', role: 'assistant', content: 'Handing it over.', messageKind: null, metadata: null }
    const rows = [earlier, user, record, bubble] as Array<Record<string, unknown>>
    const ids = (out: unknown[]) => out.map(r => (r as { id?: number, _key?: string }).id ?? (r as { _key: string })._key)
    expect(ids(groupSelfEditRecords(rows as never[], bubble as never).rows), 'a record before the turn\'s message stays')
      .toEqual([2, 3, 'live', 4])
    expect(ids(groupSelfEditRecords(rows as never[]).rows), 'no turn streaming').toEqual([2, 3, 4, 'live'])
  })

  it('draws a record of the open round after the streaming bubble that lists its call as started, and under the call once the round is saved', () => {
    const user = { id: 3, role: 'user', content: 'Fix it', messageKind: null, metadata: null }
    const record = { ...editRecord(4, { toolCallId: 'call-1' }) }
    const call = { id: 'call-1', name: 'subagent_spawn', icon: 'users', arguments: '{}', resultText: null }
    const bubble = (toolCalls: unknown[]) =>
      ({ _key: 'live', role: 'assistant', content: 'Handing it over.', messageKind: null, metadata: null, toolCalls })
    const ids = (out: unknown[]) => out.map(r => (r as { id?: number, _key?: string }).id ?? (r as { _key: string })._key)
    const attached = (grouped: { attached: Map<unknown, unknown[]> }) => [...grouped.attached.entries()]
      .map(([row, records]) => [(row as { _key: string })._key, records.map(r => (r as { id: number }).id)])

    for (const [label, listed] of [
      ['running', { ...call, _running: true, _unsaved: true }],
      ['ended, its round not saved', { ...call, resultText: 'started', _unsaved: true }],
    ] as const) {
      const live = bubble([listed])
      for (const rows of [[user, record, live], [user, live, record]]) {
        const grouped = groupSelfEditRecords(rows as never[], live as never)
        expect(ids(grouped.rows), label).toEqual([3, 'live', 4])
        expect(grouped.attached.size, label).toBe(0)
      }
    }

    const saved = bubble([{ ...call, resultText: 'started' }])
    const grouped = groupSelfEditRecords([user, record, saved] as never[], saved as never)
    expect(ids(grouped.rows)).toEqual([3, 'live'])
    expect(attached(grouped)).toEqual([['live', [4]]])
  })

  it('returns the rows as they were when none is a record', () => {
    const rows = [{ id: 1, messageKind: null, metadata: null }, { id: 2, messageKind: 'task_run_result', metadata: null }]
    const grouped = groupSelfEditRecords(rows as never[])
    expect(grouped.rows.map(r => (r as { id: number }).id)).toEqual([1, 2])
    expect(grouped.attached.size).toBe(0)
  })
})
