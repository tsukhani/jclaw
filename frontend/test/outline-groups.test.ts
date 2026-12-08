import { describe, it, expect } from 'vitest'
import type { ConversationOutline, OutlinePrompt, OutlineTopic } from '~/types/api'
import { LATEST_KEY, currentGroupKey, groupOf, hasRows, outlineGroups, unavailableReason } from '~/utils/outline-groups'

/** A prompt on row `row`, whose message id is the row number plus 100. */
const prompt = (row: number): OutlinePrompt => ({
  id: row + 100, row, createdAt: '2026-12-04T01:00:00Z', receivedAt: null, line: `Prompt ${row}`, text: `Prompt ${row}`, attachments: [],
})
const topic = (id: number, heading: string, from: number, to: number): OutlineTopic => ({
  id, heading, from, to, firstId: from + 100, lastId: to + 100,
})
const outline = (rows: number, prompts: number[], topics: OutlineTopic[] = []): ConversationOutline => ({
  rows, lastId: rows + 100, timezone: 'UTC', prompts: prompts.map(prompt), topics, summarizing: false, unavailable: null,
})
const shape = (o: ConversationOutline | null, running = false) =>
  outlineGroups(o, running).map(g => ({ key: g.key, heading: g.heading, from: g.from, to: g.to, rows: g.prompts.map(p => p.row) }))

describe('outlineGroups: topics then Latest (JF-691, D44)', () => {
  it('puts each prompt under the topic whose rows hold it, and every later prompt under Latest to the last row', () => {
    const o = outline(12, [1, 3, 5, 7, 9, 11], [topic(4, 'Telegram webhook 404s', 1, 4), topic(9, 'Rotating the bot token', 5, 8)])

    expect(shape(o)).toEqual([
      { key: 't-4', heading: 'Telegram webhook 404s', from: 1, to: 4, rows: [1, 3] },
      { key: 't-9', heading: 'Rotating the bot token', from: 5, to: 8, rows: [5, 7] },
      { key: LATEST_KEY, heading: 'Latest (not yet summarized)', from: 9, to: 12, rows: [9, 11] },
    ])
  })

  it('leaves Latest out once every prompt is under a topic, though rows follow the last one', () => {
    expect(shape(outline(10, [1, 3], [topic(1, 'One', 1, 8)]))).toEqual([
      { key: 't-1', heading: 'One', from: 1, to: 8, rows: [1, 3] },
    ])
  })

  it('keeps Latest for one prompt after the last topic, on the row just past it', () => {
    expect(shape(outline(9, [1, 9], [topic(1, 'One', 1, 8)])).at(-1)).toEqual(
      { key: LATEST_KEY, heading: 'Latest (not yet summarized)', from: 9, to: 9, rows: [9] })
  })

  it('lists every prompt under Latest from row 1 while no topic has come, and Latest alone with none or no outline yet', () => {
    expect(shape(outline(4, [1, 3]))).toEqual([{ key: LATEST_KEY, heading: 'Latest (not yet summarized)', from: 1, to: 4, rows: [1, 3] }])
    expect(shape(outline(0, []))).toEqual([{ key: LATEST_KEY, heading: 'Latest (not yet summarized)', from: 1, to: 0, rows: [] }])
    expect(shape(null)).toEqual([{ key: LATEST_KEY, heading: 'Latest (not yet summarized)', from: 1, to: 0, rows: [] }])
  })

  it('keeps Latest with no prompt while a reply or a summary runs, which only Latest marks (M1-49, M1-50)', () => {
    const covered = outline(10, [1, 3], [topic(1, 'One', 1, 8)])
    const latest = { key: LATEST_KEY, heading: 'Latest (not yet summarized)', from: 9, to: 10, rows: [] }

    expect(shape(covered, true).at(-1)).toEqual(latest)
    expect(shape({ ...covered, summarizing: true }).at(-1)).toEqual(latest)
    expect(shape(covered).map(g => g.key)).toEqual(['t-1'])
  })

  it('keeps a topic whose prompts were deleted, with no prompt under it', () => {
    expect(shape(outline(6, [5], [topic(1, 'Replies left', 1, 4)]))).toEqual([
      { key: 't-1', heading: 'Replies left', from: 1, to: 4, rows: [] },
      { key: LATEST_KEY, heading: 'Latest (not yet summarized)', from: 5, to: 6, rows: [5] },
    ])
  })
})

describe('hasRows: whether a group covers a row', () => {
  const group = (from: number, to: number) => ({ key: LATEST_KEY, topic: null, heading: 'Latest', from, to, prompts: [] })

  it('is true from one row up, and false for a group past the last row or of an empty conversation', () => {
    expect([group(9, 9), group(9, 10), group(11, 10), group(1, 0)].map(hasRows)).toEqual([true, true, false, false])
  })
})

describe('groupOf and currentGroupKey: the group in view (AC6)', () => {
  const groups = outlineGroups(outline(12, [1, 5, 9], [topic(1, 'One', 1, 4), topic(2, 'Two', 5, 8)]))

  it('places a row by its topic\'s last row, both sides of each edge, and any later row in Latest', () => {
    expect([101, 104, 105, 108, 109, 112].map(id => groupOf(groups, id)?.key)).toEqual(['t-1', 't-1', 't-2', 't-2', LATEST_KEY, LATEST_KEY])
  })

  it('answers the first group for no row, and nothing for no group', () => {
    expect(groupOf(groups, null)?.key).toBe('t-1')
    expect(groupOf([], 101)).toBeNull()
  })

  it('takes the page\'s group in view, else the group holding the prompt in view, else none', () => {
    expect(currentGroupKey(groups, 't-2', 101)).toBe('t-2')
    expect(currentGroupKey(groups, null, 105)).toBe('t-2')
    expect(currentGroupKey(groups, null, 109)).toBe(LATEST_KEY)
    expect(currentGroupKey(groups, null, 999)).toBeNull()
    expect(currentGroupKey(groups, null, null)).toBeNull()
  })
})

describe('unavailableReason: why no headings come (M1-47)', () => {
  it('names the model that failed, or that the agent has none to ask', () => {
    expect(unavailableReason('compaction')).toBe('Topic headings need a summary model. This agent\'s Compaction model is unavailable, so prompts stay listed here until it answers again.')
    expect(unavailableReason('compaction_and_agent')).toBe('Topic headings need a summary model. This agent\'s Compaction model and its own model are both unavailable, so prompts stay listed here until one of them answers again.')
    expect(unavailableReason('router')).toBe('Topic headings need a summary model. The router\'s summarize model is unavailable, so prompts stay listed here until it answers again.')
    expect(unavailableReason('agent')).toBe('Topic headings need a summary model. This agent\'s model is unavailable, so prompts stay listed here until it answers again.')
    expect(unavailableReason('none')).toBe('Topic headings need a summary model, and this agent has no model to ask, so prompts stay listed here.')
  })
})
