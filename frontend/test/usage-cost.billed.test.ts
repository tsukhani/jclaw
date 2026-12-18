import { describe, it, expect } from 'vitest'
import {
  BILLED_DIFF_MIN_PERCENT,
  BILLED_DIFF_MIN_USD,
  billedDiff,
  billedDiffChip,
  billedDiffTip,
  billedSplitOf,
  computeConversationCost,
  computeUsageCostBreakdown,
  computeFleetCost,
  formatBilledSplit,
  formatUsageCost,
  servedByLine,
  turnCost,
  type MessageUsage,
} from '~/utils/usage-cost'

// One million prompt tokens at $0.10/M: list price × tokens is exactly $0.10.
function listed(partial: Partial<MessageUsage> = {}): MessageUsage {
  return {
    prompt: 1_000_000, completion: 0, total: 1_000_000, reasoning: 0, cached: 0, durationMs: 1,
    promptPrice: 0.1, completionPrice: 0, modelProvider: 'openrouter', modelId: 'z-ai/glm-5.3-flash',
    ...partial,
  }
}

// Ten thousand prompt tokens at $0.10/M: $0.001, where the dollar limit decides before the percentage does.
function small(costUsd: number): MessageUsage {
  return listed({ prompt: 10_000, total: 10_000, costUsd })
}

function auto(costUsd: number): MessageUsage {
  return {
    prompt: 42_855, completion: 16, total: 42_871, reasoning: 0, cached: 0, durationMs: 1,
    modelProvider: 'openrouter', modelId: 'openrouter/auto', costUsd,
  }
}

function local(costUsd?: number): MessageUsage {
  return {
    prompt: 2_000, completion: 100, total: 2_100, reasoning: 0, cached: 0, durationMs: 1,
    promptPrice: 0, completionPrice: 0, modelProvider: 'llama-cpp', modelId: 'qwen4-35b-a3b', costUsd,
  }
}

const diffOf = (u: MessageUsage) => billedDiff(billedSplitOf([u]))

describe('billed cost of one turn (JF-1229)', () => {
  it('takes the bill when the turn recorded one, and list price × tokens otherwise', () => {
    expect(turnCost(listed({ costUsd: 0.118 }))).toEqual({ amount: 0.118, billed: 0.118, estimate: 0.1 })
    expect(turnCost(listed())).toEqual({ amount: 0.1, billed: null, estimate: 0.1 })
    expect(formatUsageCost(listed({ costUsd: 0.118 }))).toBe('$0.1180')
    expect(formatUsageCost(listed())).toBe('$0.1000')
  })

  it('shows the bill of a model with no list price, where there is nothing to multiply', () => {
    expect(turnCost(auto(0.0141256))).toEqual({ amount: 0.0141256, billed: 0.0141256, estimate: null })
    expect(formatUsageCost(auto(0.0141256))).toBe('$0.0141')
  })

  it('reads a model priced at 0 as free even when the turn recorded a bill, and a turn with neither as unknown', () => {
    expect(turnCost(local(0.0227))).toEqual({ amount: null, billed: null, estimate: null })
    expect(formatUsageCost(local(0.0227))).toBeNull()
    expect(diffOf(local(0.0227))).toBeNull()
    const neither = { ...auto(0), costUsd: undefined }
    expect(turnCost(neither)).toEqual({ amount: null, billed: null, estimate: null })
    expect(diffOf(neither)).toBeNull()
  })

  it('flags nothing when the bill equals list price × tokens, or when there is no bill', () => {
    expect(diffOf(listed({ costUsd: 0.1 }))).toBeNull()
    expect(diffOf(listed())).toBeNull()
  })

  it('names a higher bill with an up arrow and its percentage, in the warning tone', () => {
    const diff = diffOf(listed({ costUsd: 0.118 }))!
    expect(diff.kind).toBe('higher')
    expect(billedDiffChip(diff)).toEqual({ text: '▲ 18%', label: 'Billed 18% above list price', tone: 'warn' })
  })

  it('names a lower bill with a down arrow and its percentage, in the muted tone', () => {
    const diff = diffOf(listed({ costUsd: 0.093 }))!
    expect(diff.kind).toBe('lower')
    expect(billedDiffChip(diff)).toEqual({ text: '▼ 7%', label: 'Billed 7% below list price', tone: 'muted' })
  })

  it('caps a percentage past three digits on the chip, as a per-token price recorded per million reads', () => {
    const diff = diffOf(listed({ promptPrice: 1.5e-7, costUsd: 0.0048625 }))!
    expect(billedDiffChip(diff)).toEqual({ text: '▲ >999%', label: 'Billed over 999% above list price', tone: 'warn' })
  })

  it('flags a difference of exactly the percentage limit and not one just under it', () => {
    expect(BILLED_DIFF_MIN_PERCENT).toBe(1)
    expect(billedDiffChip(diffOf(listed({ costUsd: 0.101 }))!).text).toBe('▲ 1%')
    expect(diffOf(listed({ costUsd: 0.10099 }))).toBeNull()
    expect(billedDiffChip(diffOf(listed({ costUsd: 0.099 }))!).text).toBe('▼ 1%')
    expect(diffOf(listed({ costUsd: 0.09901 }))).toBeNull()
  })

  it('flags a difference of exactly the dollar limit and not one just under it, however large its percentage', () => {
    expect(BILLED_DIFF_MIN_USD).toBe(0.0001)
    expect(billedDiffChip(diffOf(small(0.0011))!).text).toBe('▲ 10%')
    expect(diffOf(small(0.00109))).toBeNull()
    expect(billedDiffChip(diffOf(small(0.0009))!).text).toBe('▼ 10%')
    expect(diffOf(small(0.00091))).toBeNull()
  })

  it('tells a higher bill\'s amount, its provider, the list price × tokens and the difference', () => {
    const split = billedSplitOf([listed({ costUsd: 0.118 })])
    expect(billedDiffTip(split, billedDiff(split)!, false)).toEqual([
      'Billed by openrouter: $0.1180',
      'List price × tokens: $0.1000',
      'Difference: +$0.0180 (+18%)',
    ])
  })

  it('tells a lower bill\'s difference with a minus sign and one decimal', () => {
    const split = billedSplitOf([listed({ costUsd: 0.0820704 })])
    expect(billedDiffTip(split, billedDiff(split)!, false)).toEqual([
      'Billed by openrouter: $0.0821',
      'List price × tokens: $0.1000',
      'Difference: −$0.0179 (−17.9%)',
    ])
  })

  it('marks a bill with no list price "billed" and says there is nothing to compare it with', () => {
    const split = billedSplitOf([auto(0.0141256)])
    const diff = billedDiff(split)!
    expect(diff.kind).toBe('unlisted')
    expect(billedDiffChip(diff)).toEqual({ text: 'billed', label: 'Billed cost, with no list price to compare', tone: 'muted' })
    expect(billedDiffTip(split, diff, false)).toEqual([
      'Billed by openrouter: $0.0141',
      'This model has no list price to compare against.',
    ])
  })
})

describe('billed cost of many turns (JF-1229)', () => {
  // A bill 18% over list, a turn with only list price, a bill with no list price, and a free model's bill.
  const turns = [listed({ costUsd: 0.118 }), listed(), auto(0.05), local(0.02)]

  it('sums each turn\'s bill where it has one and list price × tokens where not, and splits the two', () => {
    const conversation = computeConversationCost(turns)
    expect(conversation.total.toFixed(6)).toBe('0.268000')
    expect(conversation.turnCount).toBe(4)
    expect(formatBilledSplit(conversation.split)).toBe('$0.1680 billed · $0.1000 estimated')
  })

  it('compares only the billed turns that have a list price, with those same turns\' list price × tokens', () => {
    const split = billedSplitOf(turns)
    const diff = billedDiff(split)!
    expect(billedDiffChip(diff).text).toBe('▲ 18%')
    expect(billedDiffTip(split, diff, true)).toEqual([
      '$0.1680 billed · $0.1000 estimated',
      'Billed by openrouter for 1 turn: $0.1180',
      'List price × tokens for that turn: $0.1000',
      'Difference: +$0.0180 (+18%)',
      '1 billed turn has no list price and is left out.',
    ])
  })

  it('names every provider that billed, and counts the turns compared', () => {
    const split = billedSplitOf([listed({ costUsd: 0.059 }), listed({ costUsd: 0.059, modelProvider: 'together' }), auto(0.01), auto(0.01)])
    const diff = billedDiff(split)!
    expect(billedDiffTip(split, diff, true)).toEqual([
      '$0.1380 billed',
      'Billed by openrouter and together for 2 turns: $0.1180',
      'List price × tokens for the same turns: $0.2000',
      'Difference: −$0.0820 (−41%)',
      '2 billed turns have no list price and are left out.',
    ])
  })

  it('marks a total billed only by models with no list price "billed"', () => {
    const split = billedSplitOf([auto(0.03), auto(0.01)])
    const diff = billedDiff(split)!
    expect(billedDiffChip(diff).text).toBe('billed')
    expect(billedDiffTip(split, diff, true)).toEqual([
      '$0.0400 billed',
      'Billed by openrouter for 2 turns: $0.0400',
      'Their models have no list price to compare against.',
    ])
  })

  it('gives no split for turns that recorded no bill, and no chip when the bills match', () => {
    expect(formatBilledSplit(billedSplitOf([listed(), listed()]))).toBeNull()
    expect(billedDiff(billedSplitOf([listed({ costUsd: 0.1 }), listed()]))).toBeNull()
  })

  it('totals a Chat Cost row from its bills, counts as unknown only turns with neither price nor bill, and leaves a free model at $0.00', () => {
    const row = (u: MessageUsage) => ({ timestamp: '2026-12-01T12:00:00Z', agentId: 1, channelType: 'web', usageJson: JSON.stringify(u) })
    const fleet = computeFleetCost([...turns, { ...auto(0), costUsd: undefined }].map(row), { agentId: null, channelType: null })

    const byId = Object.fromEntries(fleet.perModel.map(m => [m.modelId,
      { turns: m.turnCount, unknown: m.unpricedTurns, total: m.total.toFixed(6), split: formatBilledSplit(m.split) }]))
    expect(byId).toEqual({
      'z-ai/glm-5.3-flash': { turns: 2, unknown: 0, total: '0.218000', split: '$0.1180 billed · $0.1000 estimated' },
      'openrouter/auto': { turns: 2, unknown: 1, total: '0.050000', split: '$0.0500 billed' },
      'qwen4-35b-a3b': { turns: 1, unknown: 0, total: '0.000000', split: null },
    })
    expect(fleet.total.toFixed(6)).toBe('0.268000')
    const glm = fleet.perModel.find(m => m.modelId === 'z-ai/glm-5.3-flash')!
    expect(billedDiffChip(billedDiff(glm.split)!).text).toBe('▲ 18%')
  })
})

describe('a turn priced at the OpenRouter host that served it (JF-1269)', () => {
  const host = { promptPrice: 0.24, completionPrice: 0.96, cachedReadPrice: 0.0048, cacheWritePrice: 0.24 }

  it('is estimated at its host\'s prices, so a bill at that price shows no chip', () => {
    const usage = listed({ costUsd: 0.24, servedBy: ['Together (together)'], hostPrices: host })

    expect(turnCost(usage)).toEqual({ amount: 0.24, billed: 0.24, estimate: 0.24 })
    expect(billedDiff(billedSplitOf([usage]))).toBeNull()
  })

  it('reads its cached tokens at the host\'s cache price, not the listed one', () => {
    const usage = listed({ cached: 500_000, cachedReadPrice: 0.01, hostPrices: host })

    expect(computeUsageCostBreakdown(usage)!.total).toBeCloseTo(0.12 + 0.0024, 12)
  })

  it('names its host and compares the host\'s price with the listed one', () => {
    expect(servedByLine(listed({ servedBy: ['Together (together)'], hostPrices: host })))
      .toBe('Served by Together (together), 2.4× the listed price')
    expect(servedByLine(listed({ servedBy: ['A (a)', 'B (b)'], hostPrices: { ...host, promptPrice: 0.1 } })))
      .toBe('Served by A (a) or B (b), at the listed price')
    expect(servedByLine(listed({ servedBy: ['A (a)', 'B (b)', 'C (c)'], hostPrices: { ...host, promptPrice: 0.104 } })))
      .toBe('Served by A (a), B (b) or C (c), at the listed price')
    expect(servedByLine(listed({ servedBy: ['A (a)', 'B (b)', 'C (c)', 'D (d)'], hostPrices: { ...host, promptPrice: 0.05 } })))
      .toBe('Served by A (a), B (b) or 2 other hosts at the same price, 0.5× the listed price')
  })

  it('names its host alone when there is no listed price to compare with', () => {
    expect(servedByLine({ ...auto(0.01), servedBy: ['Together (together)'], hostPrices: host }))
      .toBe('Served by Together (together)')
  })

  it('says nothing about a host the turn did not record', () => {
    expect(servedByLine(listed())).toBeNull()
    expect(servedByLine(listed({ servedBy: ['Together (together)'] }))).toBeNull()
  })
})
