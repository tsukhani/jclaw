import { describe, it, expect } from 'vitest'
import { hydrateToolCalls, settledRowId, turnWindowStart } from '~/utils/tool-calls'

/**
 * JCLAW-170: hydration fold for persisted tool activity. Asserts the three
 * invariants the chat page relies on when rendering a reloaded conversation:
 *
 *   - The intermediate assistant-with-toolCalls row loses its raw persisted
 *     array so the renderer doesn't double-render the same invocations.
 *   - Tool-role rows' text AND structured JSON payloads attach to the
 *     correct ToolCall (keyed by tool_call_id) — mismatched IDs drop.
 *   - The assembled ToolCall[] lands on the NEXT assistant row that has
 *     actual content (the final response), not on the intermediate row.
 */
describe('hydrateToolCalls', () => {
  it('shows the calls of the round a request was steered after above it, not on the reply below it (JF-205)', () => {
    const call = (id: string) => [{ id, type: 'function', function: { name: 'exec', arguments: '{}' } }]
    const msgs = [
      { role: 'user', content: 'Check the three configs', id: 1 },
      { role: 'assistant', id: 2, content: null, toolCalls: call('a') },
      { role: 'tool', id: 3, content: 'a done', toolResults: 'a' },
      { role: 'user', id: 4, content: 'Only staging', messageKind: 'steer_redirect', metadata: { text: 'Only staging' } },
      { role: 'assistant', id: 5, content: null, toolCalls: call('b') },
      { role: 'tool', id: 6, content: 'b done', toolResults: 'b' },
      { role: 'assistant', id: 7, content: 'Staging is fine.' },
    ]

    hydrateToolCalls(msgs as unknown as Array<Record<string, unknown>>)

    const calls = msgs.map(m => (m as unknown as { toolCalls?: Array<{ id: string }> | null }).toolCalls?.map(tc => tc.id) ?? null)
    expect(calls).toEqual([null, ['a'], null, null, null, null, ['b']])
  })

  it('carries calls past a plain user row as before, since only a steered one joins a running turn', () => {
    const call = (id: string) => [{ id, type: 'function', function: { name: 'exec', arguments: '{}' } }]
    const msgs = [
      { role: 'user', content: 'go', id: 1 },
      { role: 'assistant', id: 2, content: null, toolCalls: call('a') },
      { role: 'tool', id: 3, content: 'a done', toolResults: 'a' },
      { role: 'user', id: 4, content: 'and then?' },
      { role: 'assistant', id: 5, content: 'Done.' },
    ]

    hydrateToolCalls(msgs as unknown as Array<Record<string, unknown>>)

    const calls = msgs.map(m => (m as unknown as { toolCalls?: Array<{ id: string }> | null }).toolCalls?.map(tc => tc.id) ?? null)
    expect(calls).toEqual([null, null, null, null, ['a']])
  })

  it('carries a tool-call row\'s round text onto its call, and none onto a call whose row has none (JF-568)', () => {
    const call = (id: string) => [{ id, type: 'function', function: { name: 'exec', arguments: '{}' } }]
    const msgs = [
      { role: 'user', content: 'publish', id: 1 },
      { role: 'assistant', id: 2, content: null, roundText: 'Checking both sites first.', toolCalls: call('a') },
      { role: 'tool', id: 3, content: 'a done', toolResults: 'a' },
      { role: 'assistant', id: 4, content: null, toolCalls: call('b') },
      { role: 'tool', id: 5, content: 'b done', toolResults: 'b' },
      { role: 'assistant', id: 6, content: 'Both drafts are up.' },
    ]

    hydrateToolCalls(msgs as unknown as Array<Record<string, unknown>>)

    const reply = msgs[5] as unknown as { toolCalls: Array<{ id: string, roundText?: string | null }> }
    expect(reply.toolCalls.map(tc => [tc.id, tc.roundText ?? null])).toEqual([['a', 'Checking both sites first.'], ['b', null]])
  })

  it('folds tool-row results onto the next assistant content row', () => {
    const msgs = [
      { role: 'user', content: 'search please', id: 1 },
      {
        role: 'assistant',
        id: 2,
        content: null,
        toolCalls: [
          {
            id: 'call_a',
            type: 'function',
            function: { name: 'web_search', arguments: '{"query":"jclaw"}' },
            icon: 'search',
          },
        ],
      },
      {
        role: 'tool',
        id: 3,
        content: 'Found 2 results...',
        toolResults: 'call_a',
        toolResultStructured: {
          provider: 'Exa',
          results: [
            { title: 'JClaw', url: 'https://example.com', snippet: 'hi',
              faviconUrl: 'https://icons.duckduckgo.com/ip3/example.com.ico' },
          ],
        },
      },
      { role: 'assistant', id: 4, content: 'Here is what I found.' },
    ]

    hydrateToolCalls(msgs as unknown as Array<Record<string, unknown>>)

    // Intermediate row: raw array consumed.
    expect(msgs[1]!.toolCalls).toBeNull()

    // Final row: gets the normalized ToolCall[] with the structured payload.
    const final = msgs[3] as unknown as { toolCalls: Array<{
      id: string
      name: string
      icon: string
      resultText: string | null
      resultStructured: { provider?: string | null, results?: Array<{ title: string | null, url: string | null }> } | null
    }> }
    expect(final.toolCalls).toHaveLength(1)
    const first = final.toolCalls[0]!
    expect(first.id).toBe('call_a')
    expect(first.name).toBe('web_search')
    expect(first.icon).toBe('search')
    expect(first.resultText).toBe('Found 2 results...')
    expect(first.resultStructured?.results?.[0]?.url).toBe('https://example.com')
  })

  it('dangles pending calls on the last assistant row when the final content row has not arrived yet', () => {
    // Mid-turn reload scenario: the intermediate assistant-with-toolCalls row
    // and its matching tool-result row landed, but the final content row
    // didn't. The dangling ToolCall[] should still render somewhere so the
    // user sees the tool activity.
    const msgs = [
      { role: 'user', content: 'query', id: 1 },
      {
        role: 'assistant',
        id: 2,
        content: null,
        toolCalls: [{
          id: 'call_b',
          type: 'function',
          function: { name: 'web_search', arguments: '{"query":"x"}' },
          icon: 'search',
        }],
      },
      {
        role: 'tool', id: 3, content: 'result body', toolResults: 'call_b',
      },
    ]

    hydrateToolCalls(msgs as unknown as Array<Record<string, unknown>>)

    const intermediate = msgs[1] as unknown as { toolCalls: unknown }
    expect(Array.isArray(intermediate.toolCalls) && (intermediate.toolCalls as unknown[]).length > 0).toBe(true)
  })

  it('consolidates N intermediate assistant rows into one toolCalls list on the final content row', () => {
    // Production persists ONE assistant row per tool call (not one row per
    // LLM turn with an N-element array). A two-call turn therefore lands
    // as: user → asst(call_1) → tool(call_1) → asst(call_2) → tool(call_2)
    // → asst(content). Hydration must flatten all N calls onto the final
    // content row — not leave each intermediate row with its own one-call
    // rendering, which is what produced the "N × 1 tool call" regression.
    const msgs = [
      { role: 'user', content: 'do two searches', id: 1 },
      {
        role: 'assistant', id: 2, content: null,
        toolCalls: [{ id: 'call_1', type: 'function',
          function: { name: 'web_search', arguments: '{"query":"a"}' },
          icon: 'search' }],
      },
      { role: 'tool', id: 3, content: 'first result body', toolResults: 'call_1' },
      {
        role: 'assistant', id: 4, content: null,
        toolCalls: [{ id: 'call_2', type: 'function',
          function: { name: 'web_search', arguments: '{"query":"b"}' },
          icon: 'search' }],
      },
      { role: 'tool', id: 5, content: 'second result body', toolResults: 'call_2' },
      { role: 'assistant', id: 6, content: 'Here are both results.' },
    ]

    hydrateToolCalls(msgs as unknown as Array<Record<string, unknown>>)

    // Intermediate rows must be emptied so the renderer doesn't attach
    // per-row "1 tool call" cards to each of them.
    expect(msgs[1]!.toolCalls).toBeNull()
    expect(msgs[3]!.toolCalls).toBeNull()

    // Final row gets the combined 2-call array in declared order.
    const final = msgs[5] as unknown as { toolCalls: Array<{ id: string }> }
    expect(final.toolCalls).toHaveLength(2)
    expect(final.toolCalls[0]!.id).toBe('call_1')
    expect(final.toolCalls[1]!.id).toBe('call_2')
  })

  it('carries a generated-image attachment off the filtered tool-call row onto the rendering row', () => {
    // JCLAW-228: generate_image persists its produced image on the
    // intermediate (content-null) assistant row — which shouldDisplayMessage
    // filters out. Hydration must move the attachment forward onto the final
    // content row so the image renders on reload, not just live.
    const msgs = [
      { role: 'user', content: 'draw a clown', id: 1 },
      {
        role: 'assistant', id: 2, content: null,
        toolCalls: [{ id: 'call_g', type: 'function',
          function: { name: 'generate_image', arguments: '{"prompt":"a clown"}' },
          icon: 'photo' }],
        attachments: [{ uuid: 'u-1', kind: 'IMAGE', generated: true,
          originalFilename: 'generated-x.png', sizeBytes: 1024,
          generationMetadata: '{"prompt":"a clown"}' }],
      },
      { role: 'tool', id: 3, content: 'Generated an image…', toolResults: 'call_g' },
      { role: 'assistant', id: 4, content: 'Done — here it is.' },
    ]

    hydrateToolCalls(msgs as unknown as Array<Record<string, unknown>>)

    // Intermediate row: both raw toolCalls and the attachment are moved off it.
    expect(msgs[1]!.toolCalls).toBeNull()
    expect((msgs[1] as unknown as { attachments: unknown }).attachments).toBeNull()

    // Final (rendering) row: gets the carried-over attachment.
    const final = msgs[3] as unknown as { attachments: Array<{ uuid: string, generated: boolean }> }
    expect(final.attachments).toHaveLength(1)
    expect(final.attachments[0]!.uuid).toBe('u-1')
    expect(final.attachments[0]!.generated).toBe(true)
  })

  it('dangles a carried attachment on the last assistant row when the final content row is missing', () => {
    // Mid-turn reload: the content row has not landed, so the attachment must
    // still surface on the last assistant row rather than vanish.
    const msgs = [
      { role: 'user', content: 'draw', id: 1 },
      {
        role: 'assistant', id: 2, content: null,
        toolCalls: [{ id: 'call_h', type: 'function',
          function: { name: 'generate_image', arguments: '{"prompt":"a cat"}' },
          icon: 'photo' }],
        attachments: [{ uuid: 'u-2', kind: 'IMAGE', generated: true,
          originalFilename: 'generated-y.png', sizeBytes: 2048,
          generationMetadata: '{"prompt":"a cat"}' }],
      },
      { role: 'tool', id: 3, content: 'Generated an image…', toolResults: 'call_h' },
    ]

    hydrateToolCalls(msgs as unknown as Array<Record<string, unknown>>)

    const row = msgs[1] as unknown as { attachments: Array<{ uuid: string }> }
    expect(row.attachments).toHaveLength(1)
    expect(row.attachments[0]!.uuid).toBe('u-2')
  })

  it('falls back to wrench icon when the persisted entry has no icon hint', () => {
    // Older conversation rows predate JCLAW-170's icon enrichment at /messages
    // read-time (or the registry lost the tool). The hydrator must still
    // produce a valid ToolCall so the block renders.
    const msgs = [
      {
        role: 'assistant', id: 1, content: null,
        toolCalls: [{
          id: 'call_c', type: 'function',
          function: { name: 'mystery_tool', arguments: '{}' },
        }],
      },
      { role: 'assistant', id: 2, content: 'reply' },
    ]
    hydrateToolCalls(msgs as unknown as Array<Record<string, unknown>>)
    const final = msgs[1] as unknown as { toolCalls: Array<{ icon: string }> }
    expect(final.toolCalls[0]!.icon).toBe('wrench')
  })

  it('hangs a stopped turn\'s calls and attachments on its stop marker, never on the next turn\'s reply', () => {
    const img = { id: 9, kind: 'image' }
    for (const marker of ['(Stopped by the user before replying.)', 'It is no\n\n(Stopped by the user before finishing this reply.)']) {
      const msgs: Array<Record<string, unknown>> = [
        { role: 'user', id: 1, content: 'draw and run' },
        {
          role: 'assistant',
          id: 2,
          content: null,
          roundText: 'Let me check.',
          toolCalls: [{ id: 'tc1', type: 'function', function: { name: 'exec', arguments: '{}' } }],
          attachments: [img],
        },
        { role: 'tool', id: 3, content: 'partial', toolResults: 'tc1' },
        { role: 'assistant', id: 4, messageKind: 'stop_marker', content: marker },
        { role: 'user', id: 5, content: 'next' },
        { role: 'assistant', id: 6, content: 'Noon.' },
      ]
      hydrateToolCalls(msgs)
      expect(msgs[3], marker).toEqual({ role: 'assistant', id: 4, messageKind: 'stop_marker', content: marker,
        toolCalls: [{ id: 'tc1', name: 'exec', icon: 'wrench', arguments: '{}', resultText: 'partial',
          resultStructured: null, roundText: 'Let me check.' }],
        attachments: [img] })
      expect(msgs[1]!.toolCalls, marker).toBeNull()
      expect(msgs[1]!.attachments, marker).toBeNull()
      expect(msgs[5], marker).toEqual({ role: 'assistant', id: 6, content: 'Noon.' })
    }
  })
})

describe('turnWindowStart', () => {
  it('never opens a window at a steered request, which belongs to the turn it joined (JF-205)', () => {
    const rows: Array<Record<string, unknown>> = [
      { id: 2, role: 'assistant', content: 'done' },
      { id: 3, role: 'user', content: 'Only staging', messageKind: 'steer_ask' },
      { id: 4, role: 'assistant', content: 'reply' },
      { id: 5, role: 'user', content: 'next' },
    ]

    expect(turnWindowStart(rows, false)).toBe(3)
  })

  const call = (id: string) => ({ id, type: 'function', function: { name: 'exec', arguments: '{}' } })
  // A run whose calls wait past a queued user row for the reply that takes them, then a stopped turn, then two turns.
  const conversation = (): Array<Record<string, unknown>> => [
    { id: 1, role: 'user', content: 'run it' },
    { id: 2, role: 'assistant', content: null, toolCalls: [call('c1')] },
    { id: 3, role: 'tool', content: 'r1', toolResults: 'c1' },
    { id: 4, role: 'user', content: 'queued while it ran' },
    { id: 5, role: 'assistant', content: 'done' },
    { id: 6, role: 'user', content: 'again' },
    { id: 7, role: 'assistant', content: null, toolCalls: [call('c2')] },
    { id: 8, role: 'assistant', messageKind: 'stop_marker', content: '(Stopped)' },
    { id: 9, role: 'user', content: 'next' },
    { id: 10, role: 'assistant', content: 'reply' },
    { id: 11, role: 'user', content: 'inside a run', subagentRunId: 77 },
    { id: 12, role: 'user', content: 'last' },
    { id: 13, role: 'assistant', content: 'end' },
  ]

  const startId = (rows: Array<Record<string, unknown>>, opensConversation: boolean) => {
    const i = turnWindowStart(rows, opensConversation)
    return i < 0 ? null : rows[i]!.id
  }

  it('opens only at a user row nothing earlier still waits to attach to', () => {
    // Not row 4 (c1 waits for row 5), not 11 (inside a subagent run); the stop marker takes c2, so 9 can.
    expect(startId(conversation(), false)).toBe(6)
    expect(startId(conversation().slice(6), false)).toBe(9)
    expect(startId(conversation().slice(10), false)).toBeNull()
    expect(startId(conversation().slice(10), true)).toBe(11)
  })

  it('hydrates a window opened there exactly as the whole conversation hydrates it', () => {
    for (let from = 0; from < conversation().length; from++) {
      const rows = conversation().slice(from)
      const start = turnWindowStart(rows, false)
      if (start < 0) continue
      const whole = conversation()
      hydrateToolCalls(whole)
      const window = rows.slice(start)
      hydrateToolCalls(window)
      expect(window, `window opened at row ${rows[start]!.id}`).toEqual(whole.slice(from + start))
    }
  })

  it('names the newest assistant row with text and an id as settled, a stop marker included', () => {
    expect(settledRowId(conversation())).toBe(13)
    expect(settledRowId(conversation().slice(0, 9))).toBe(8)
    expect(settledRowId(conversation().slice(0, 7))).toBe(5)
    expect(settledRowId(conversation().slice(0, 3))).toBeNull()
  })
})
