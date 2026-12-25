import { describe, it, expect } from 'vitest'
import type { Message, ToolCall } from '~/types/api'
import {
  collectLocalTakenIds,
  groupUnpairedServerIdsByRole,
  indexFreshById,
  backfillServerIds,
  mergeNewRows,
  messageRenderToken,
  reconcileWindow,
} from '~/utils/message-reconcile'
import { thinkingHeaderLabel } from '~/utils/thinking'

function m(over: Partial<Message>): Message {
  return { role: 'user', content: '', ...over } as Message
}

describe('collectLocalTakenIds', () => {
  it('collects only numeric ids', () => {
    const ids = collectLocalTakenIds([m({ id: 1 }), m({}), m({ id: 3 })])
    expect([...ids].sort()).toEqual([1, 3])
  })

  it('is empty when no local row has an id', () => {
    expect(collectLocalTakenIds([m({}), m({})]).size).toBe(0)
  })
})

describe('groupUnpairedServerIdsByRole', () => {
  it('groups server ids per role in encounter order, excluding already-taken ids', () => {
    const fresh = [
      m({ id: 10, role: 'user' }),
      m({ id: 11, role: 'assistant' }),
      m({ id: 12, role: 'user' }),
    ]
    const byRole = groupUnpairedServerIdsByRole(fresh, new Set([11]))
    expect(byRole.get('user')).toEqual([10, 12])
    expect(byRole.get('assistant')).toBeUndefined() // 11 already taken
  })

  it('skips rows lacking a numeric id or a role', () => {
    const fresh = [m({ role: 'user' }), m({ id: 5, role: undefined })] // no id / no role
    const byRole = groupUnpairedServerIdsByRole(fresh, new Set())
    expect(byRole.size).toBe(0)
  })
})

describe('indexFreshById', () => {
  it('maps numeric ids to their rows', () => {
    const a = m({ id: 1, role: 'user' })
    const idx = indexFreshById([a, m({})])
    expect(idx.get(1)).toBe(a)
    expect(idx.size).toBe(1)
  })
})

describe('backfillServerIds', () => {
  it('pairs id-less local rows with same-role server ids back-to-front', () => {
    const local = [m({ role: 'user' }), m({ role: 'assistant' })]
    const fresh = [m({ id: 100, role: 'user' }), m({ id: 101, role: 'assistant' })]
    const mutated = backfillServerIds(local, fresh)
    expect(mutated).toBe(true)
    expect(local[0]!.id).toBe(100)
    expect(local[1]!.id).toBe(101)
  })

  it('skips intermediate tool server rows the local list never tracked (JCLAW-270)', () => {
    // Local has just the user turn + final assistant reply; the server injected
    // an intermediate tool-role row in between. The role-stack walk must not
    // mis-pair the assistant bubble onto that intermediate row.
    const local = [m({ role: 'user' }), m({ role: 'assistant' })]
    const fresh = [
      m({ id: 100, role: 'user' }),
      m({ id: 101, role: 'tool' }),
      m({ id: 102, role: 'assistant' }),
    ]
    backfillServerIds(local, fresh)
    expect(local[0]!.id).toBe(100)
    expect(local[1]!.id).toBe(102) // paired to the assistant row, not the tool one
  })

  it('leaves a local row id-less when its role stack runs dry', () => {
    const local = [m({ role: 'assistant' }), m({ role: 'assistant' })]
    const fresh = [m({ id: 100, role: 'assistant' })]
    const mutated = backfillServerIds(local, fresh)
    expect(mutated).toBe(true)
    // Back-to-front: the last assistant row grabs the only id; the earlier one stays id-less.
    expect(local[1]!.id).toBe(100)
    expect(local[0]!.id).toBeUndefined()
  })

  it('does not re-steal a server id already present on a local row', () => {
    const local = [m({ id: 100, role: 'user' }), m({ role: 'user' })]
    const fresh = [m({ id: 100, role: 'user' }), m({ id: 101, role: 'user' })]
    backfillServerIds(local, fresh)
    expect(local[0]!.id).toBe(100) // unchanged
    expect(local[1]!.id).toBe(101) // gets the only unpaired id
  })

  it('copies the JCLAW-291 truncated flag from the paired server row', () => {
    const local = [m({ role: 'assistant' })]
    const fresh = [m({ id: 100, role: 'assistant', truncated: true } as Partial<Message>)]
    backfillServerIds(local, fresh)
    expect(local[0]!.id).toBe(100)
    expect(local[0]!.truncated).toBe(true)
  })

  it('returns false when there is nothing to pair', () => {
    const local = [m({ id: 1, role: 'user' })]
    const fresh = [m({ id: 1, role: 'user' })]
    expect(backfillServerIds(local, fresh)).toBe(false)
  })

  it('gives a sent reply the stored text, quoted block included (JCLAW-1299)', () => {
    const local = [m({ role: 'user', content: 'which locker?', _quote: { kind: 'reminder', text: 'Collect the parcel' } })]
    const stored = '[Replying to a reminder]\n> Collect the parcel\n\nwhich locker?'
    backfillServerIds(local, [m({ id: 7, role: 'user', content: stored })])
    expect(local[0]!.content).toBe(stored)
    expect(local[0]!._quote).toBeUndefined()
  })

  it('pairs a sent message with the saved row holding its words, not a newer message saved after it (JF-939)', () => {
    const local = [m({ role: 'user', content: 'first' })]
    const fresh = [m({ id: 4, role: 'user', content: 'first' }), m({ id: 5, role: 'assistant', content: 'Done.' }),
      m({ id: 6, role: 'user', content: 'second' })]

    expect(backfillServerIds(local, fresh)).toBe(true)
    expect(local[0]).toEqual({ id: 4, role: 'user', content: 'first' })
  })

  it('pairs a sent message with no saved copy of its words with nothing, leaving it as typed', () => {
    const local = [m({ role: 'user', content: 'hi' })]

    expect(backfillServerIds(local, [m({ id: 7, role: 'user', content: 'hi (server)' })])).toBe(false)
    expect(local[0]).toEqual({ role: 'user', content: 'hi' })
  })

  it('pairs a message sent with files only, its text empty, with a saved row holding no text', () => {
    const local = [m({ role: 'user', content: '' })]

    backfillServerIds(local, [m({ id: 4, role: 'user', content: null }), m({ id: 6, role: 'user', content: 'second' })])

    expect(local[0]!.id).toBe(4)
  })

  it('pairs two sent messages with the same words with their saved rows in the order they were sent', () => {
    const local = [m({ _key: 'a', role: 'user', content: 'ok' }), m({ _key: 'b', role: 'user', content: 'ok' })]

    backfillServerIds(local, [m({ id: 4, role: 'user', content: 'ok' }), m({ id: 5, role: 'user', content: 'ok' })])

    expect(local.map(r => r.id)).toEqual([4, 5])
  })

  it('pairs a quoted send with its stored row, not a newer row with the same words and no quote', () => {
    const local = [m({ role: 'user', content: 'yes', _quote: { kind: 'assistant', text: 'Earlier.' } })]
    const stored = '[Replying to the agent]\n> Earlier.\n\nyes'

    backfillServerIds(local, [m({ id: 4, role: 'user', content: stored }), m({ id: 5, role: 'user', content: 'yes' })])

    expect(local[0]).toEqual({ id: 4, role: 'user', content: stored })
  })

  it('makes a stopped bubble the row its stop saved, as a reload shows it (JF-217)', () => {
    const route = { class: 'simple', provider: 'openrouter', model: 'm', reason: 'r' }
    const local = [m({ role: 'assistant', content: 'Half an answer\n\n_(stopped)_', reasoning: 'Which clock?',
      _route: route, _stopped: true, _thinkingStartedAt: 1_000, _thinkingDurationMs: 3_200, thinkingCollapsed: true } as Partial<Message>)]
    const marker = m({ id: 7, role: 'assistant', content: 'Half an answer\n\n(Stopped by the user before finishing this reply.)',
      messageKind: 'stop_marker', reasoning: 'Which clock?' })
    backfillServerIds(local, [marker])
    expect(local[0]).toEqual({ id: 7, role: 'assistant', content: marker.content, messageKind: 'stop_marker',
      reasoning: 'Which clock?', usage: undefined, thinkingCollapsed: true })
    expect(thinkingHeaderLabel(local[0]!)).toBe('Thinking')
  })

  it('gives a stopped bubble a reply saved before the stop, its usage and thinking time included, and no reasoning it lacks', () => {
    const usage = { prompt: 10, completion: 3, total: 13, reasoning: 0, cached: 0, durationMs: 400, reasoningDurationMs: 2_900 }
    const local = [m({ role: 'assistant', content: 'Done.\n\n_(stopped)_', reasoning: 'streamed', _stopped: true,
      _thinkingDurationMs: 3_200 })]
    backfillServerIds(local, [m({ id: 8, role: 'assistant', content: 'Done.', usage } as Partial<Message>)])
    expect(local[0]).toEqual({ id: 8, role: 'assistant', content: 'Done.', messageKind: undefined, reasoning: undefined,
      usage })
    expect(thinkingHeaderLabel(local[0]!)).toBe('Thought for 2.90 seconds')
  })

  it('leaves a bubble no stop ended as it streamed when it pairs', () => {
    const local = [m({ role: 'assistant', content: 'As streamed', reasoning: 'mine' })]
    backfillServerIds(local, [m({ id: 9, role: 'assistant', content: 'As saved', reasoning: 'saved' })])
    expect(local[0]).toEqual({ id: 9, role: 'assistant', content: 'As streamed', reasoning: 'mine' })
  })

  it('keeps a stopped bubble that pairs with nothing as it streamed, still waiting for its row', () => {
    const local = [m({ role: 'assistant', content: 'Half\n\n_(stopped)_', _stopped: true })]
    expect(backfillServerIds(local, [m({ id: 3, role: 'user', content: 'ask' })])).toBe(false)
    expect(local[0]).toEqual({ role: 'assistant', content: 'Half\n\n_(stopped)_', _stopped: true })
  })

  it('pairs a reply bubble with its own turn\'s reply, not that of a message queued behind it and answered first (JF-940)', () => {
    const local = [m({ id: 2, role: 'user', content: 'ONE' }), m({ role: 'assistant', content: 'One.' })]
    const fresh = [m({ id: 3, role: 'assistant', content: 'One.' }), m({ id: 4, role: 'user', content: 'TWO' }),
      m({ id: 5, role: 'assistant', content: 'Two.' })]

    backfillServerIds(local, fresh)

    expect(local[1]!.id).toBe(3)
  })

  it('pairs a reply bubble with its own turn\'s reply, not that of a side\'s answer included behind it and answered first (JF-692)', () => {
    const local = [m({ id: 2, role: 'user', content: 'ONE' }), m({ role: 'assistant', content: 'One.' })]
    const fresh = [m({ id: 3, role: 'assistant', content: 'One.' }),
      m({ id: 4, role: 'user', content: 'From side conversation “Find the hook”:\n\nThe deploy hook.', messageKind: 'side_answer',
        metadata: { sideId: 9306, title: 'Find the hook', text: 'The deploy hook.' } }),
      m({ id: 5, role: 'assistant', content: 'So the deploy hook.' })]

    backfillServerIds(local, fresh)

    expect(local[1]!.id).toBe(3)
  })

  it('pairs a reply bubble with the reply after a request steered into its turn, which starts no turn of its own', () => {
    const local = [m({ id: 2, role: 'user', content: 'ONE' }), m({ role: 'assistant', content: 'Done.' })]
    const fresh = [m({ id: 3, role: 'assistant', content: '' }), m({ id: 4, role: 'tool', content: 'result' }),
      m({ id: 5, role: 'user', content: 'Also check the logs.', messageKind: 'steer_redirect' }),
      m({ id: 6, role: 'assistant', content: 'Done.' }), m({ id: 7, role: 'user', content: 'TWO' }),
      m({ id: 8, role: 'assistant', content: 'Two.' })]

    backfillServerIds(local, fresh)

    expect(local[1]!.id).toBe(6)
  })

  it('pairs a reply bubble whose turn\'s reply is not saved yet with nothing, not with an earlier turn\'s reply', () => {
    const local = [m({ id: 2, role: 'user', content: 'ONE' }), m({ role: 'assistant', content: 'One.' })]
    const fresh = [m({ id: 1, role: 'assistant', content: 'Earlier.' }), m({ id: 2, role: 'user', content: 'ONE' })]

    expect(backfillServerIds(local, fresh)).toBe(false)
    expect(local[1]!.id).toBeUndefined()
  })

  it('pairs the bubble of a turn another tab started, its message not shown yet, with that turn\'s reply', () => {
    const local = [m({ id: 2, role: 'user', content: 'ONE' }), m({ id: 3, role: 'assistant', content: 'One.' }),
      m({ role: 'assistant', content: 'Two.' })]
    const fresh = [m({ id: 4, role: 'user', content: 'TWO' }), m({ id: 5, role: 'assistant', content: 'Two.' })]

    backfillServerIds(local, fresh)

    expect(local[2]!.id).toBe(5)
  })

  it('pairs two reply bubbles a slow link left unpaired, the second turn\'s message not shown, each with its turn\'s reply', () => {
    const local = [m({ id: 2, role: 'user', content: 'ONE' }), m({ role: 'assistant', content: 'One.' }),
      m({ role: 'assistant', content: 'Two.' })]
    const fresh = [m({ id: 3, role: 'assistant', content: 'One.' }), m({ id: 4, role: 'user', content: 'TWO' }),
      m({ id: 5, role: 'assistant', content: 'Two.' })]

    backfillServerIds(local, fresh)

    expect(local.map(r => r.id)).toEqual([2, 3, 5])
  })

  it('pairs a sent message and its reply bubble, neither saved before, each with its own turn\'s row', () => {
    const local = [m({ role: 'user', content: 'ONE' }), m({ role: 'assistant', content: 'One.' })]
    const fresh = [m({ id: 2, role: 'user', content: 'ONE' }), m({ id: 3, role: 'assistant', content: 'One.' }),
      m({ id: 4, role: 'user', content: 'TWO' }), m({ id: 5, role: 'assistant', content: 'Two.' })]

    backfillServerIds(local, fresh)

    expect(local.map(r => r.id)).toEqual([2, 3])
  })

  describe('a turn a notice woke, its notice saved while the turn before it ran (JF-1472)', () => {
    const exec = (id: string) => [{ id, type: 'function', function: { name: 'exec', arguments: '{}' } }] as unknown as ToolCall[]
    // ONE's round and its result, the task's notice saved before ONE's reply, ONE's reply, and the woken turn's reply.
    const rows = () => [m({ id: 10, role: 'assistant', content: null, toolCalls: exec('tc1') }),
      m({ id: 11, role: 'tool', content: 'ran', toolResults: 'tc1' } as Partial<Message>),
      m({ id: 12, role: 'user', content: 'Task \'probe\' completed.', messageKind: 'task_run_result' }),
      m({ id: 13, role: 'assistant', content: 'BRAVO' }), m({ id: 14, role: 'assistant', content: 'The run finished.' })]

    it('pairs each ended bubble with its own turn\'s reply, the woken one with none of its own to go by', () => {
      const local = [m({ id: 9, role: 'user', content: 'ONE' }), m({ role: 'assistant', content: 'BRAVO', _answers: 9 }),
        m({ role: 'assistant', content: 'The run finished.' })]

      backfillServerIds(local, rows())

      expect(local.map(r => [r.id, r.content])).toEqual([[9, 'ONE'], [13, 'BRAVO'], [14, 'The run finished.']])
    })

    it('pairs the woken bubble by the row its turn came after, ONE\'s reply', () => {
      const local = [m({ id: 9, role: 'user', content: 'ONE' }), m({ role: 'assistant', content: 'BRAVO', _answers: 9 }),
        m({ role: 'assistant', content: 'The run finished.', _answers: 13 })]

      backfillServerIds(local, rows())

      expect(local.map(r => r.id)).toEqual([9, 13, 14])
    })

    it('pairs them in either order of the bubbles, the woken one found from the notice shown above it', () => {
      const local = [m({ id: 9, role: 'user', content: 'ONE' }), m({ role: 'assistant', content: 'BRAVO' }),
        m({ id: 12, role: 'user', content: 'Task \'probe\' completed.', messageKind: 'task_run_result' }),
        m({ role: 'assistant', content: 'The run finished.' })]

      backfillServerIds(local, rows())

      expect(local.map(r => r.id)).toEqual([9, 13, 12, 14])
    })
  })

  it('pairs the bubble of a turn a notice started, the notice not shown yet, with that turn\'s reply', () => {
    const local = [m({ id: 2, role: 'user', content: 'ONE' }), m({ id: 3, role: 'assistant', content: 'One.' }),
      m({ role: 'assistant', content: 'The run finished.' })]
    const fresh = [m({ id: 4, role: 'user', content: '[subagent result]', messageKind: 'subagent_announce' }),
      m({ id: 5, role: 'assistant', content: 'The run finished.' })]

    backfillServerIds(local, fresh)

    expect(local[2]!.id).toBe(5)
  })
})

describe('reconcileWindow', () => {
  /** A saved row as the messages endpoint returns it, with a call in its persisted shape. */
  function callRow(id: number, callId: string, content: string | null = null): Message {
    return m({ id, role: 'assistant', content,
      toolCalls: [{ id: callId, type: 'function', function: { name: 'exec', arguments: '{}' } }] as unknown as ToolCall[] })
  }

  function resultRow(id: number, callId: string): Message {
    return m({ id, role: 'tool', content: `${callId} done`, toolResults: callId } as Partial<Message>)
  }

  function shownCall(callId: string, expanded: boolean): ToolCall {
    return { id: callId, name: 'exec', icon: 'wrench', arguments: '{}', resultText: `${callId} done`, resultStructured: null, _expanded: expanded }
  }

  /** Each row that holds tool calls, as its id and its calls' ids. */
  function owners(rows: Message[]) {
    return rows.filter(r => r.toolCalls?.length).map(r => [r.id, r.toolCalls!.map(tc => tc.id)])
  }

  it('gives a call the window hydrates onto one row to no other row', () => {
    const shown = [
      m({ id: 1, role: 'assistant', content: 'Starting.' }),
      m({ id: 2, role: 'assistant', content: null, toolCalls: [shownCall('a', true)], toolCallsCollapsed: true }),
      m({ id: 3, role: 'tool', content: 'a done' }),
    ]
    const fresh = [callRow(2, 'a'), resultRow(3, 'a'), m({ id: 4, role: 'assistant', content: 'Halfway.' }), callRow(5, 'b'), resultRow(6, 'b')]

    const merged = reconcileWindow(shown, fresh)

    expect(owners(merged.rows)).toEqual([[4, ['a']], [5, ['b']]])
    expect(merged.rows[0]).toBe(shown[1])
    expect(merged.rows[1]).toBe(shown[2])
    expect(shown[1]!.toolCalls).toEqual([])
    expect(merged.additions.map(r => r.id)).toEqual([4, 5, 6])
    expect(merged.changed).toBe(true)
  })

  it.each([
    { collapsed: false, state: 'open' },
    { collapsed: true, state: 'closed' },
  ])('leaves the row that takes the calls of a block left $state as it was, each call too, and a block that keeps its calls as it is', ({ collapsed }) => {
    const shown = [
      m({ id: 10, role: 'assistant', content: 'Done before.', toolCalls: [shownCall('x', true)], toolCallsCollapsed: false }),
      m({ id: 11, role: 'tool', content: 'x done' }),
      m({ id: 12, role: 'user', content: 'again' }),
      m({ id: 13, role: 'assistant', content: null, toolCalls: [shownCall('a', false)], toolCallsCollapsed: collapsed }),
      m({ id: 14, role: 'tool', content: 'a done' }),
    ]
    const fresh = [callRow(10, 'x', 'Done before.'), resultRow(11, 'x'), m({ id: 12, role: 'user', content: 'again' }),
      callRow(13, 'a'), resultRow(14, 'a'), callRow(15, 'b'), resultRow(16, 'b')]

    const merged = reconcileWindow(shown, fresh)

    expect(owners(merged.rows)).toEqual([[10, ['x']], [15, ['a', 'b']]])
    const taker = merged.rows.find(r => r.id === 15)!
    expect(taker.toolCallsCollapsed).toBe(collapsed)
    expect(taker.toolCalls!.map(tc => tc._expanded)).toEqual([false, true])
    expect(shown[0]!.toolCallsCollapsed).toBe(false)
    expect(shown[0]!.toolCalls!.map(tc => tc._expanded)).toEqual([true])
  })

  it('opens only the last call of a block whose calls moved through three rounds the operator left alone', () => {
    const server = [m({ id: 1, role: 'user', content: 'go' })]
    let shown: Message[] = []
    for (const [id, callId] of [[2, 'a'], [4, 'b'], [6, 'c']] as const) {
      server.push(callRow(id, callId), resultRow(id + 1, callId))
      shown = [...shown, ...reconcileWindow(shown, structuredClone(server)).additions]
    }

    expect(shown.filter(r => r.toolCalls?.length).map(r => [r.id, r.toolCalls!.map(tc => `${tc.id}: ${tc._expanded}`)]))
      .toEqual([[6, ['a: false', 'b: false', 'c: true']]])
  })

  it('keeps the calls the operator opened and closed on a row that keeps its calls while a pending result lands', () => {
    const calls = [
      { id: 'a', type: 'function', function: { name: 'exec', arguments: '{}' } },
      { id: 'b', type: 'function', function: { name: 'exec', arguments: '{}' } },
    ] as unknown as ToolCall[]
    const owner = m({ id: 2, role: 'assistant', content: 'Running both.', toolCallsCollapsed: false,
      toolCalls: [shownCall('a', true), { ...shownCall('b', false), resultText: null }] })
    const shown = [m({ id: 1, role: 'user', content: 'go' }), owner, m({ id: 3, role: 'tool', content: 'a done' })]
    const fresh = [m({ id: 1, role: 'user', content: 'go' }), m({ id: 2, role: 'assistant', content: 'Running both.', toolCalls: calls }),
      resultRow(3, 'a'), resultRow(4, 'b')]

    const merged = reconcileWindow(shown, fresh)

    expect(owner.toolCalls!.map(tc => `${tc.id}: ${tc._expanded}, ${tc.resultText}`)).toEqual(['a: true, a done', 'b: false, b done'])
    expect(owner.toolCallsCollapsed).toBe(false)
    expect(merged.changed).toBe(true)
  })

  it('shows an attachment a merge gives a shown row on that row, once', () => {
    const image = { uuid: 'img-1', originalFilename: 'cat.png', mimeType: 'image/png', sizeBytes: 10, kind: 'IMAGE' as const, generated: true }
    const reply = m({ id: 4, role: 'assistant', content: 'Here it is.' })
    const shown = [m({ id: 1, role: 'user', content: 'draw a cat' }), reply]
    const fresh = [m({ id: 1, role: 'user', content: 'draw a cat' }), { ...callRow(2, 'a'), attachments: [image] }, resultRow(3, 'a'),
      m({ id: 4, role: 'assistant', content: 'Here it is.' })]

    const merged = reconcileWindow(shown, fresh)

    expect(merged.rows.filter(r => r.attachments?.length).map(r => [r.id, r.attachments!.map(a => a.uuid)])).toEqual([[4, ['img-1']]])
    expect(merged.rows[3]).toBe(reply)
    expect(merged.changed).toBe(true)
  })

  describe('an attachment a shown row already shows', () => {
    const video = { uuid: 'vid-1', originalFilename: 'clip.mp4', mimeType: 'video/mp4', sizeBytes: 0, kind: 'VIDEO' as const,
      generated: true, generationMetadata: '{"prompt":"a cat"}', generationJobId: 31 }

    function mergeInto(shownAttachment: object, freshAttachment: object) {
      const reply = m({ id: 2, role: 'assistant', content: 'Here it is.', attachments: [{ ...video, ...shownAttachment }] })
      const shown = [m({ id: 1, role: 'user', content: 'film a cat' }), reply]
      const fresh = [m({ id: 1, role: 'user', content: 'film a cat' }),
        m({ id: 2, role: 'assistant', content: 'Here it is.', attachments: [{ ...video, ...freshAttachment }] })]
      return { reply, merged: reconcileWindow(shown, fresh) }
    }

    it('shows as deleted once the server marks it deleted, on the row it was shown on (JF-208)', () => {
      const shownToken = messageRenderToken(m({ attachments: [video] }))
      const { reply, merged } = mergeInto({}, { deleted: true })

      expect(merged.rows[1]).toBe(reply)
      expect(reply.attachments).toEqual([{ ...video, deleted: true }])
      // The row is mutated in place, so only a new token re-renders it.
      expect(messageRenderToken(reply)).not.toBe(shownToken)
      expect(merged.changed).toBe(true)
    })

    it.each([
      { field: 'originalFilename', value: 'clip-final.mp4' },
      { field: 'mimeType', value: 'video/webm' },
      { field: 'sizeBytes', value: 2048 },
      { field: 'kind', value: 'FILE' },
      { field: 'generated', value: false },
      { field: 'generationMetadata', value: '{"prompt":"a dog"}' },
      { field: 'generationJobId', value: 32 },
    ])('takes the server\'s $field when it changes, with a token that re-renders the row', ({ field, value }) => {
      const shownToken = messageRenderToken(m({ attachments: [video] }))
      const { reply, merged } = mergeInto({}, { [field]: value })

      expect(reply.attachments).toEqual([{ ...video, [field]: value }])
      expect(messageRenderToken(reply)).not.toBe(shownToken)
      expect(merged.changed).toBe(true)
    })

    it('changes nothing when the server holds it as shown', () => {
      const { reply, merged } = mergeInto({}, {})
      const before = reply.attachments

      expect(reply.attachments).toBe(before)
      expect(merged.changed).toBe(false)
    })

    // A read begun before another view's delete committed can land after the view marked it (JF-934).
    it('stays deleted when a read made before its delete says it is not', () => {
      const { reply, merged } = mergeInto({ deleted: true }, { deleted: false })
      const before = reply.attachments

      expect(reply.attachments).toBe(before)
      expect(reply.attachments).toEqual([{ ...video, deleted: true }])
      expect(merged.changed).toBe(false)
    })

    it('stays deleted while taking the other fields a read made before its delete brings', () => {
      const { reply, merged } = mergeInto({ deleted: true }, { sizeBytes: 2048 })

      expect(reply.attachments).toEqual([{ ...video, sizeBytes: 2048, deleted: true }])
      expect(merged.changed).toBe(true)
    })
  })

  // Until the turn's reply is saved its picture hangs on the last assistant row, then moves to the reply's (JF-934).
  it('keeps an attachment deleted when a read made before its delete moves it to the reply saved since', () => {
    const image = { uuid: 'img-1', originalFilename: 'cat.png', mimeType: 'image/png', sizeBytes: 10, kind: 'IMAGE' as const, generated: true }
    const turn = () => [m({ id: 1, role: 'user', content: 'draw a cat' }), { ...callRow(2, 'a'), attachments: [{ ...image }] }, resultRow(3, 'a')]
    const shown = reconcileWindow([], turn()).rows
    shown[1]!.attachments![0]!.deleted = true

    const merged = reconcileWindow(shown, [...turn(), m({ id: 4, role: 'assistant', content: 'Here it is.' })])

    expect(merged.rows.map(r => [r.id, r.attachments ?? []])).toEqual([[1, []], [2, []], [3, []], [4, [{ ...image, deleted: true }]]])
    expect(merged.rows[1]).toBe(shown[1])
    expect(merged.changed).toBe(true)
  })

  it('gives a shown call the round text its saved row brings, as the merge at a turn\'s end does (JF-568)', () => {
    const reply = m({ id: 4, role: 'assistant', content: 'Both drafts are up.', toolCalls: [shownCall('a', true)], toolCallsCollapsed: false })
    const shown = [m({ id: 1, role: 'user', content: 'publish' }), reply]
    const fresh = [m({ id: 1, role: 'user', content: 'publish' }), m({ ...callRow(2, 'a'), roundText: 'Checking both sites first.' }),
      resultRow(3, 'a'), m({ id: 4, role: 'assistant', content: 'Both drafts are up.' })]

    const merged = reconcileWindow(shown, fresh)

    expect(reply.toolCalls!.map(tc => [tc.id, tc.roundText, tc._expanded])).toEqual([['a', 'Checking both sites first.', true]])
    expect(reply.toolCallsCollapsed).toBe(false)
    expect(merged.changed).toBe(true)
  })

  it('moves a shown row\'s calls to the newer row a whole window hangs them on', () => {
    const shown = [
      m({ id: 1, role: 'user', content: 'go' }),
      m({ id: 2, role: 'assistant', content: null, toolCalls: [shownCall('a', true)], toolCallsCollapsed: true }),
      m({ id: 3, role: 'tool', content: 'a done' }),
    ]
    const fresh = [m({ id: 1, role: 'user', content: 'go' }), callRow(2, 'a'), resultRow(3, 'a'), callRow(4, 'b'), resultRow(5, 'b')]

    const merged = reconcileWindow(shown, fresh)

    expect(owners(merged.rows)).toEqual([[4, ['a', 'b']]])
    expect(merged.additions.map(r => r.id)).toEqual([4, 5])
  })

  it('leaves a row with no server id alone, and changes nothing when the window holds what is shown', () => {
    const streaming = m({ _key: 'k', role: 'assistant', content: 'Working on it', toolCalls: [shownCall('s', true)] })
    const shown = [m({ id: 1, role: 'user', content: 'go' }), streaming]

    const merged = reconcileWindow(shown, [m({ id: 1, role: 'user', content: 'go' }), m({ role: 'assistant', content: 'unsaved' })])

    expect(merged.rows).toEqual([shown[0]])
    expect(merged.additions).toEqual([])
    expect(merged.changed).toBe(false)
    expect(streaming.toolCalls!.map(tc => tc.id)).toEqual(['s'])
  })
})

describe('mergeNewRows', () => {
  const ids = (rows: Message[]) => rows.map(r => r.id ?? r._key)

  it('puts a row that commits below a shown one in server order, as a reload does', () => {
    const shown = [m({ id: 1, role: 'user', content: 'go' }), m({ id: 3, role: 'assistant', content: 'Done.' })]
    const fresh = [m({ id: 1, role: 'user', content: 'go' }), m({ id: 2, role: 'assistant', content: 'late', messageKind: 'task_run_result' }),
      m({ id: 3, role: 'assistant', content: 'Done.' })]

    const merged = mergeNewRows(shown, fresh)

    expect(ids(merged.rows)).toEqual([1, 2, 3])
    expect(merged.rows[0]).toBe(shown[0])
    expect(merged.rows[2]).toBe(shown[1])
    expect(merged.additions.map(r => r.id)).toEqual([2])
    expect(merged.changed).toBe(true)
  })

  it('pairs an unsaved row with its saved copy and keeps a row it may not pair last, after the saved ones', () => {
    const sent = m({ _key: 'sent', role: 'user', content: 'hello' })
    const bubble = m({ _key: 'bubble', role: 'assistant', content: 'Hel' })
    const shown = [m({ id: 1, role: 'assistant', content: 'Earlier.' }), sent, bubble]
    const fresh = [m({ id: 2, role: 'user', content: 'hello' }), m({ id: 3, role: 'assistant', content: 'A background reply.' })]

    const merged = mergeNewRows(shown, fresh, row => row !== bubble)

    expect(ids(merged.rows)).toEqual([1, 2, 3, 'bubble'])
    expect(merged.rows[1]).toBe(sent)
    expect(bubble.id).toBeUndefined()
    expect(merged.additions.map(r => r.id)).toEqual([3])
  })

  it('keeps a local row after the saved row it followed, paired with nothing, while the turn\'s rows come last', () => {
    const refused = m({ _key: 'refused', role: 'assistant', content: 'Error: The turn could not start.', _local: true })
    const sent = m({ _key: 'sent', role: 'user', content: 'try again' })
    const shown = [m({ id: 1, role: 'user', content: 'go' }), refused, sent]
    const fresh = [m({ id: 2, role: 'assistant', content: 'A late reply to go.' }), m({ id: 3, role: 'user', content: 'try again' })]

    const merged = mergeNewRows(shown, fresh)

    expect(ids(merged.rows)).toEqual([1, 'refused', 2, 3])
    expect(refused.id).toBeUndefined()
    expect(merged.rows[3]).toBe(sent)
  })

  it('holds back the saved row an unanswered send would pair with, and pairs them once the send is answered', () => {
    const sent = m({ _key: 'sent', role: 'user', content: 'hello', _sending: true })
    const shown = [m({ id: 1, role: 'assistant', content: 'Earlier.' }), sent]

    const merged = mergeNewRows(shown, [m({ id: 2, role: 'user', content: 'hello' })])
    expect(ids(merged.rows)).toEqual([1, 'sent'])
    expect(merged.additions).toEqual([])
    expect(sent.id).toBeUndefined()

    delete sent._sending
    const answered = mergeNewRows(merged.rows, [m({ id: 2, role: 'user', content: 'hello' })])
    expect(ids(answered.rows)).toEqual([1, 2])
    expect(answered.rows[1]).toBe(sent)
  })

  it('shows another tab\'s message saved while a send waits on its answer, holding back nothing', () => {
    const sent = m({ _key: 'sent', role: 'user', content: 'mine', _sending: true })

    const merged = mergeNewRows([m({ id: 1, role: 'assistant', content: 'Earlier.' }), sent],
      [m({ id: 2, role: 'user', content: 'from another tab' })])

    expect(ids(merged.rows)).toEqual([1, 2, 'sent'])
    expect(merged.held).toBe(false)
    expect(sent.id).toBeUndefined()
  })

  it('holds back the saved copy of a quoted send, whose stored text carries the quote first', () => {
    const sent = m({ _key: 'sent', role: 'user', content: 'yes', _quote: { kind: 'assistant', text: 'Earlier.' }, _sending: true })

    const merged = mergeNewRows([m({ id: 1, role: 'assistant', content: 'Earlier.' }), sent],
      [m({ id: 2, role: 'user', content: '[Replying to the agent]\n> Earlier.\n\nyes' })])

    expect(ids(merged.rows)).toEqual([1, 'sent'])
    expect(merged.held).toBe(true)
  })

  it('holds back the newest saved copy of a waiting send\'s words, showing an older one', () => {
    const sent = m({ _key: 'sent', role: 'user', content: 'again', _sending: true })

    const merged = mergeNewRows([m({ id: 1, role: 'assistant', content: 'Earlier.' }), sent],
      [m({ id: 2, role: 'user', content: 'again' }), m({ id: 3, role: 'user', content: 'again' })])

    expect(ids(merged.rows)).toEqual([1, 2, 'sent'])
    expect(merged.held).toBe(true)
  })

  it('holds back one saved copy for each of two waiting sends with the same words', () => {
    const first = m({ _key: 'first', role: 'user', content: 'ok', _sending: true })
    const second = m({ _key: 'second', role: 'user', content: 'ok', _sending: true })

    const merged = mergeNewRows([m({ id: 1, role: 'assistant', content: 'Earlier.' }), first, second],
      [m({ id: 2, role: 'user', content: 'ok' }), m({ id: 3, role: 'user', content: 'ok' })])

    expect(ids(merged.rows)).toEqual([1, 'first', 'second'])
    expect(merged.held).toBe(true)
  })

  it('gives a row waiting on its save none of the saved copies held back for a waiting send', () => {
    const waiting = m({ _key: 'waiting', role: 'user', content: 'first' })
    const sent = m({ _key: 'sent', role: 'user', content: 'again', _sending: true })

    const merged = mergeNewRows([m({ id: 1, role: 'assistant', content: 'Earlier.' }), waiting, sent],
      [m({ id: 2, role: 'user', content: 'again' })])

    expect(ids(merged.rows)).toEqual([1, 'waiting', 'sent'])
    expect(waiting.id).toBeUndefined()
    expect(merged.held).toBe(true)
  })

  it('pairs a row waiting on its save with its saved copy though a send waiting on its answer has the same words', () => {
    const waiting = m({ _key: 'waiting', role: 'user', content: 'again' })
    const sent = m({ _key: 'sent', role: 'user', content: 'again', _sending: true })

    const merged = mergeNewRows([m({ id: 1, role: 'assistant', content: 'Earlier.' }), waiting, sent],
      [m({ id: 2, role: 'user', content: 'again' }), m({ id: 3, role: 'assistant', content: 'Its reply.' })])

    expect(ids(merged.rows)).toEqual([1, 2, 3, 'sent'])
    expect(merged.rows[1]).toBe(waiting)
    expect(merged.held).toBe(false)
  })

  it('holds back for a send waiting on its answer only a saved copy beyond those the rows waiting on their save take', () => {
    const waiting = m({ _key: 'waiting', role: 'user', content: 'again' })
    const sent = m({ _key: 'sent', role: 'user', content: 'again', _sending: true })

    const merged = mergeNewRows([m({ id: 1, role: 'assistant', content: 'Earlier.' }), waiting, sent],
      [m({ id: 2, role: 'user', content: 'again' }), m({ id: 3, role: 'assistant', content: 'Its reply.' }),
        m({ id: 4, role: 'user', content: 'again' })])

    expect(ids(merged.rows)).toEqual([1, 2, 3, 'sent'])
    expect(merged.rows[1]).toBe(waiting)
    expect(merged.held).toBe(true)
  })

  it('lets a waiting quoted row claim no unquoted copy a send with the same words would hold back', () => {
    const waiting = m({ _key: 'waiting', role: 'user', content: 'yes', _quote: { kind: 'assistant', text: 'Earlier.' } })
    const sent = m({ _key: 'sent', role: 'user', content: 'yes', _sending: true })

    const merged = mergeNewRows([m({ id: 1, role: 'assistant', content: 'Earlier.' }), waiting, sent],
      [m({ id: 2, role: 'user', content: 'yes' })])

    expect(ids(merged.rows)).toEqual([1, 'waiting', 'sent'])
    expect(waiting.id).toBeUndefined()
    expect(merged.held).toBe(true)
  })

  it('pairs a row waiting on its save before a send waiting on its answer can take that row\'s id', () => {
    const waiting = m({ _key: 'waiting', role: 'user', content: 'first' })
    const sent = m({ _key: 'sent', role: 'user', content: 'second', _sending: true })

    const merged = mergeNewRows([m({ id: 1, role: 'assistant', content: 'Earlier.' }), waiting, sent],
      [m({ id: 2, role: 'user', content: 'first' })])

    expect(ids(merged.rows)).toEqual([1, 2, 'sent'])
    expect(merged.rows[1]).toBe(waiting)
    expect(merged.held).toBe(false)
  })

  it('shows a message queued behind a turn with its own words when it is saved before that turn\'s message pairs (JF-939)', () => {
    const one = m({ _key: 'one', role: 'user', content: 'ONE' })
    const bubble = m({ _key: 'bubble', role: 'assistant', content: 'One.' })
    const shown = [m({ id: 1, role: 'assistant', content: 'Earlier.' }), one, bubble]
    const fresh = [m({ id: 2, role: 'user', content: 'ONE' }), m({ id: 3, role: 'assistant', content: 'One.' }),
      m({ id: 4, role: 'user', content: 'TWO' })]

    const merged = mergeNewRows(shown, fresh)

    expect(merged.rows.map(r => [r.id, r.content])).toEqual([[1, 'Earlier.'], [2, 'ONE'], [3, 'One.'], [4, 'TWO']])
    expect(merged.rows[1]).toBe(one)
    expect(merged.rows[2]).toBe(bubble)
    expect(merged.additions.map(r => r.id)).toEqual([4])
  })

  it('shows each reply with its own text when the reply to a message queued behind a turn is saved before that turn\'s reply pairs (JF-940)', () => {
    const bubble = m({ _key: 'bubble', role: 'assistant', content: 'One.' })
    const shown = [m({ id: 1, role: 'assistant', content: 'Earlier.' }), m({ id: 2, role: 'user', content: 'ONE' }), bubble]
    const fresh = [m({ id: 3, role: 'assistant', content: 'One.' }), m({ id: 4, role: 'user', content: 'TWO' }),
      m({ id: 5, role: 'assistant', content: 'Two.' })]

    const merged = mergeNewRows(shown, fresh)

    expect(merged.rows.map(r => [r.id, r.content])).toEqual([[1, 'Earlier.'], [2, 'ONE'], [3, 'One.'], [4, 'TWO'],
      [5, 'Two.']])
    expect(merged.rows[2]).toBe(bubble)
    expect(merged.additions.map(r => r.id)).toEqual([4, 5])
  })

  it('pairs the bubble of a turn queued behind one that failed, saving no reply, with its own turn\'s reply', () => {
    const failed = m({ _key: 'failed', role: 'assistant', content: 'The provider is down.', _local: true })
    const bubble = m({ _key: 'bubble', role: 'assistant', content: 'Two.' })
    const shown = [m({ id: 2, role: 'user', content: 'ONE' }), failed, bubble]
    const fresh = [m({ id: 4, role: 'user', content: 'TWO' }), m({ id: 5, role: 'assistant', content: 'Two.' })]

    const merged = mergeNewRows(shown, fresh)

    expect(merged.rows.map(r => [r.id, r.content])).toEqual([[2, 'ONE'], [undefined, 'The provider is down.'], [4, 'TWO'],
      [5, 'Two.']])
    expect(merged.rows[3]).toBe(bubble)
  })

  it('bounds a reply bubble\'s turn by the next message\'s saved copy though a send waiting on its answer holds it back', () => {
    const bubble = m({ _key: 'bubble', role: 'assistant', content: 'One.' })
    const two = m({ _key: 'two', role: 'user', content: 'TWO', _sending: true })
    const shown = [m({ id: 2, role: 'user', content: 'ONE' }), bubble, two]
    const fresh = [m({ id: 3, role: 'assistant', content: 'One.' }), m({ id: 4, role: 'user', content: 'TWO' }),
      m({ id: 5, role: 'assistant', content: 'Two.' })]

    const merged = mergeNewRows(shown, fresh)

    expect(bubble.id).toBe(3)
    expect(merged.held).toBe(true)
    expect(merged.rows.map(r => [r.id, r.content])).toEqual([[2, 'ONE'], [3, 'One.'], [5, 'Two.'], [undefined, 'TWO']])
  })

  describe('a bubble that knows the saved message its turn answers (JF-942)', () => {
    const texts = (rows: Message[]) => rows.map(r => [r.id, r.content])
    const exec = (id: string) => [{ id, type: 'function', function: { name: 'exec', arguments: '{}' } }] as unknown as ToolCall[]

    it('holds back its turn\'s reply while it streams, and takes that reply once the turn ends', () => {
      const bubble = m({ _key: 'bubble', role: 'assistant', content: 'Two.', _answers: 4 })
      const fresh = [m({ id: 4, role: 'user', content: 'TWO' }), m({ id: 5, role: 'assistant', content: 'Two.' })]

      const open = mergeNewRows([m({ id: 3, role: 'assistant', content: 'One.' }), bubble], fresh, r => r !== bubble)

      expect(texts(open.rows)).toEqual([[3, 'One.'], [4, 'TWO'], [undefined, 'Two.']])
      expect(open.additions.map(r => r.id)).toEqual([4])
      expect(open.held).toBe(false)

      const closed = mergeNewRows(open.rows, fresh)

      expect(texts(closed.rows)).toEqual([[3, 'One.'], [4, 'TWO'], [5, 'Two.']])
      expect(closed.rows[2]).toBe(bubble)
    })

    it('holds back its own turn\'s reply, not that of a turn a notice saved inside it woke, and the woken bubble gives way to its shown reply (JF-1472)', () => {
      const one = m({ _key: 'one', role: 'assistant', content: 'BRAVO', _answers: 9 })
      const fresh = [m({ id: 9, role: 'user', content: 'ONE' }),
        m({ id: 12, role: 'user', content: 'Task \'probe\' completed.', messageKind: 'task_run_result' }),
        m({ id: 13, role: 'assistant', content: 'BRAVO' }), m({ id: 14, role: 'assistant', content: 'The run finished.' })]

      const open = mergeNewRows([m({ id: 9, role: 'user', content: 'ONE' }), one], fresh, r => r !== one)

      expect(texts(open.rows)).toEqual([[9, 'ONE'], [12, 'Task \'probe\' completed.'], [14, 'The run finished.'],
        [undefined, 'BRAVO']])

      const ended = mergeNewRows(open.rows, fresh)

      expect(texts(ended.rows)).toEqual([[9, 'ONE'], [12, 'Task \'probe\' completed.'], [13, 'BRAVO'],
        [14, 'The run finished.']])
      expect(ended.rows[2]).toBe(one)

      // The woken turn's frames come last: its bubble, anchored after ONE's reply, steps aside for the row it streams.
      const woken = m({ _key: 'woken', role: 'assistant', content: 'The run finished.', _answers: 13 })
      const late = mergeNewRows([...ended.rows, woken], fresh, r => r !== woken)

      expect(texts(late.rows)).toEqual([[9, 'ONE'], [12, 'Task \'probe\' completed.'], [13, 'BRAVO'],
        [14, 'The run finished.']])
    })

    it('holds back only its own turn\'s reply, and shows a later turn\'s', () => {
      const bubble = m({ _key: 'bubble', role: 'assistant', content: 'One.', _answers: 2 })
      const fresh = [m({ id: 2, role: 'user', content: 'ONE' }), m({ id: 3, role: 'assistant', content: 'One.' }),
        m({ id: 4, role: 'user', content: 'TWO' }), m({ id: 5, role: 'assistant', content: 'Two.' })]

      const open = mergeNewRows([m({ id: 2, role: 'user', content: 'ONE' }), bubble], fresh, r => r !== bubble)

      expect(texts(open.rows)).toEqual([[2, 'ONE'], [4, 'TWO'], [5, 'Two.'], [undefined, 'One.']])
    })

    it('shows a round its turn saved with tool calls while it streams', () => {
      const bubble = m({ _key: 'bubble', role: 'assistant', content: '', _answers: 4 })
      const fresh = [m({ id: 4, role: 'user', content: 'TWO' }), m({ id: 5, role: 'assistant', content: null, toolCalls: exec('tc1') }),
        m({ id: 6, role: 'tool', content: 'done', toolResults: 'tc1' } as Partial<Message>)]

      const open = mergeNewRows([bubble], fresh, r => r !== bubble)

      expect(open.rows.map(r => r.id)).toEqual([4, 5, 6, undefined])
    })

    it('takes its own turn\'s reply though the next turn\'s message and reply sorted above it', () => {
      const bubble = m({ _key: 'bubble', role: 'assistant', content: 'One.', _answers: 2 })
      const shown = [m({ id: 2, role: 'user', content: 'ONE' }), m({ id: 4, role: 'user', content: 'TWO' }),
        m({ id: 5, role: 'assistant', content: 'Two.' }), bubble]
      const fresh = [m({ id: 3, role: 'assistant', content: 'One.' }), m({ id: 4, role: 'user', content: 'TWO' }),
        m({ id: 5, role: 'assistant', content: 'Two.' })]

      const merged = mergeNewRows(shown, fresh)

      expect(texts(merged.rows)).toEqual([[2, 'ONE'], [3, 'One.'], [4, 'TWO'], [5, 'Two.']])
      expect(merged.rows[1]).toBe(bubble)
    })

    it('gives way, once its turn ends, to a shown row that already holds its reply', () => {
      const bubble = m({ _key: 'bubble', role: 'assistant', content: 'Two.', _answers: 4 })
      const saved = [m({ id: 4, role: 'user', content: 'TWO' }), m({ id: 5, role: 'assistant', content: 'Two.' })]

      const merged = mergeNewRows([...saved, bubble], saved.map(r => ({ ...r })))

      expect(texts(merged.rows)).toEqual([[4, 'TWO'], [5, 'Two.']])
      expect(merged.changed).toBe(true)
    })

    it('steps aside while it streams for a shown row that already holds its turn\'s final reply', () => {
      const bubble = m({ _key: 'bubble', role: 'assistant', content: 'Two.', _answers: 4 })
      const saved = [m({ id: 4, role: 'user', content: 'TWO' }), m({ id: 5, role: 'assistant', content: 'Two.' })]

      const merged = mergeNewRows([...saved, bubble], saved.map(r => ({ ...r })), r => r !== bubble)

      expect(texts(merged.rows)).toEqual([[4, 'TWO'], [5, 'Two.']])
      expect(merged.changed).toBe(true)
    })

    it('stays while it streams when its turn\'s newest shown row is a round still carrying tool calls', () => {
      const bubble = m({ _key: 'bubble', role: 'assistant', content: '', _answers: 4 })
      const saved = [m({ id: 4, role: 'user', content: 'TWO' }), m({ id: 5, role: 'assistant', content: null, toolCalls: exec('tc1') }),
        m({ id: 6, role: 'tool', content: 'done', toolResults: 'tc1' } as Partial<Message>)]

      const merged = mergeNewRows([...saved, bubble], saved.map(r => ({ ...r })), r => r !== bubble)

      expect(merged.rows.map(r => r.id ?? r._key)).toEqual([4, 5, 6, 'bubble'])
    })

    it('stays, taking no later turn\'s reply, while its own turn has saved none', () => {
      const bubble = m({ _key: 'bubble', role: 'assistant', content: 'One.', _answers: 2 })
      const fresh = [m({ id: 4, role: 'user', content: 'TWO' }), m({ id: 5, role: 'assistant', content: 'Two.' })]

      const merged = mergeNewRows([m({ id: 2, role: 'user', content: 'ONE' }), bubble], fresh)

      expect(texts(merged.rows)).toEqual([[2, 'ONE'], [4, 'TWO'], [5, 'Two.'], [undefined, 'One.']])
      expect(bubble.id).toBeUndefined()
    })
  })

  it('changes nothing, and keeps every shown row, when the window holds what is shown', () => {
    const shown = [m({ id: 1, role: 'user', content: 'go' }), m({ id: 2, role: 'assistant', content: 'Done.' })]

    const merged = mergeNewRows(shown, [m({ id: 2, role: 'assistant', content: 'Done.' })])

    expect(merged.changed).toBe(false)
    expect(merged.rows).toEqual(shown)
    expect(merged.rows[0]).toBe(shown[0])
    expect(merged.additions).toEqual([])
  })

  it('reports a change when only the order of the shown rows moves', () => {
    const shown = [m({ id: 2, role: 'assistant', content: 'Second.' }), m({ id: 1, role: 'user', content: 'First.' })]

    const merged = mergeNewRows(shown, [m({ id: 1, role: 'user', content: 'First.' }), m({ id: 2, role: 'assistant', content: 'Second.' })])

    expect(ids(merged.rows)).toEqual([1, 2])
    expect(merged.changed).toBe(true)
  })
})
