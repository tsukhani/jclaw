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
  failoverUsage,
  formatBilledSplit,
  formatUsageCost,
  formatUsageCostTooltip,
  servedByLine,
  splitFailoverRows,
  turnCost,
  turnTokens,
  usageParts,
  type FailoverPart,
  type FleetCostRow,
  type HostGroup,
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

/** The label function that names a provider by its own name. */
const byName = (provider: string) => provider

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

  // A turn saved before failover parts (JF-1251) summed a fallback's bill onto its own model, with no record of which
  // model's it was, so that bill still reads as the free model's: $0.00.
  it('reads a model priced at 0 as free even when an older turn recorded a bill on it, and a turn with neither as unknown', () => {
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

  it('names the billing provider by the label it is given (JF-1471)', () => {
    const split = billedSplitOf([listed({ costUsd: 0.118 })])
    expect(billedDiffTip(split, billedDiff(split)!, false, p => (p === 'openrouter' ? 'Team Router' : p))[0])
      .toBe('Billed by Team Router: $0.1180')
  })

  it('tells a higher bill\'s amount, its provider, the list price × tokens and the difference', () => {
    const split = billedSplitOf([listed({ costUsd: 0.118 })])
    expect(billedDiffTip(split, billedDiff(split)!, false, byName)).toEqual([
      'Billed by openrouter: $0.1180',
      'List price × tokens: $0.1000',
      'Difference: +$0.0180 (+18%)',
    ])
  })

  it('tells a lower bill\'s difference with a minus sign and one decimal', () => {
    const split = billedSplitOf([listed({ costUsd: 0.0820704 })])
    expect(billedDiffTip(split, billedDiff(split)!, false, byName)).toEqual([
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
    expect(billedDiffTip(split, diff, false, byName)).toEqual([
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
    expect(billedDiffTip(split, diff, true, byName)).toEqual([
      'Billed by openrouter for 1 turn: $0.1180',
      'Estimate for that turn: $0.1000',
      'Difference: +$0.0180 (+18%)',
      '1 billed turn has no list price and is left out.',
    ])
  })

  it('compares a total\'s bills with their estimates, a host-priced turn\'s at its host, and names the estimate', () => {
    // $0.118 billed against $0.10 at list price, and $0.24 billed at a host's $0.24/M, where list price says $0.10.
    const hosted = listed({ costUsd: 0.24, servedBy: ['Together (together)'], hostPrices: { promptPrice: 0.24, completionPrice: 0 } })
    const split = billedSplitOf([listed({ costUsd: 0.118 }), hosted])
    const diff = billedDiff(split)!
    expect(billedDiffChip(diff, true)).toEqual({ text: '▲ 5%', label: 'Billed 5% above the estimate', tone: 'warn' })
    expect(billedDiffTip(split, diff, true, byName)).toEqual([
      'Billed by openrouter for 2 turns: $0.3580',
      'Estimate for the same turns: $0.3400',
      'Difference: +$0.0180 (+5.3%)',
    ])
  })

  it('names every provider that billed, and counts the turns compared', () => {
    const split = billedSplitOf([listed({ costUsd: 0.059 }), listed({ costUsd: 0.059, modelProvider: 'together' }), auto(0.01), auto(0.01)])
    const diff = billedDiff(split)!
    expect(billedDiffTip(split, diff, true, byName)).toEqual([
      'Billed by openrouter and together for 2 turns: $0.1180',
      'Estimate for the same turns: $0.2000',
      'Difference: −$0.0820 (−41%)',
      '2 billed turns have no list price and are left out.',
    ])
  })

  it('marks a total billed only by models with no list price "billed"', () => {
    const split = billedSplitOf([auto(0.03), auto(0.01)])
    const diff = billedDiff(split)!
    expect(billedDiffChip(diff).text).toBe('billed')
    expect(billedDiffTip(split, diff, true, byName)).toEqual([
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

describe('a turn OpenRouter split across providers, each part priced at its own host (JF-1298)', () => {
  const cohere: HostGroup = {
    provider: 'Cohere', servedBy: ['Cohere (cohere/fp8)'], prompt: 500_000, cached: 0, cacheCreation: 0, completion: 0,
    hostPrices: { promptPrice: 0.1, completionPrice: 0.5, cachedReadPrice: 0.0025, cacheWritePrice: 0.1 },
  }
  const relace: HostGroup = {
    provider: 'Relace', servedBy: ['Relace (relace)'], prompt: 500_000, cached: 0, cacheCreation: 0, completion: 0,
    hostPrices: { promptPrice: 0.14, completionPrice: 0.4, cachedReadPrice: 0.002, cacheWritePrice: 0.14 },
  }
  // Half the million tokens at Cohere's $0.10 and half at Relace's $0.14: $0.12, against $0.10 at the listed price.
  const split = (groups: HostGroup[] = [cohere, relace], partial: Partial<MessageUsage> = {}) =>
    listed({ hostGroups: groups, ...partial })

  it('is estimated as the sum of its parts at their hosts\' prices', () => {
    const cost = turnCost(split())

    expect(cost.billed).toBeNull()
    expect(cost.estimate).toBeCloseTo(0.12, 12)
    expect(cost.amount).toBe(cost.estimate)
    expect(formatUsageCost(split())).toBe('$0.1200')
  })

  it('has no estimate when no part\'s host charges, as a turn at one such host has none', () => {
    const free = { promptPrice: 0, completionPrice: 0 }

    expect(computeUsageCostBreakdown(split([{ ...cohere, hostPrices: free }, { ...relace, hostPrices: free }]))).toBeNull()
    expect(computeUsageCostBreakdown(listed({ servedBy: ['A (a)'], hostPrices: free }))).toBeNull()
    expect(computeUsageCostBreakdown(split([{ ...cohere, hostPrices: free }, relace]))!.total).toBeCloseTo(0.07, 12)
  })

  it('shows no chip when the bill matches the sum of its parts', () => {
    expect(billedDiff(billedSplitOf([split([cohere, relace], { costUsd: 0.12 })]))).toBeNull()
  })

  it('reads each part\'s cached and written tokens and its output at that part\'s own host', () => {
    const usage = split([
      { ...cohere, cached: 200_000, cacheCreation: 100_000, completion: 10_000 },
      { ...relace, cached: 100_000, completion: 20_000 },
    ])
    // Cohere: 200,000 × 0.1 + 200,000 × 0.0025 + 100,000 × 0.1 + 10,000 × 0.5; Relace: 400,000 × 0.14 + 100,000 × 0.002 + 20,000 × 0.4.
    const cohereCost = 0.02 + 0.0005 + 0.01 + 0.005
    const relaceCost = 0.056 + 0.0002 + 0.008

    const breakdown = computeUsageCostBreakdown(usage)!
    expect(breakdown.total).toBeCloseTo(cohereCost + relaceCost, 12)
    expect(breakdown.uncachedInputTokens).toBe(600_000)
    expect(breakdown.cacheReadTokens).toBe(300_000)
    expect(breakdown.cacheWriteTokens).toBe(100_000)
    expect(breakdown.outputCost).toBeCloseTo(0.005 + 0.008, 12)
  })

  it('averages its prices over the tokens each applies to, so every input token re-priced at the prompt price stays exact', () => {
    const breakdown = computeUsageCostBreakdown(split([
      { ...cohere, prompt: 250_000, cached: 200_000, completion: 1_000 },
      { ...relace, prompt: 750_000, completion: 3_000 },
    ]))!

    expect(breakdown.effectivePromptPrice).toBeCloseTo((250_000 * 0.1 + 750_000 * 0.14) / 1_000_000, 12)
    expect(breakdown.effectiveCachedReadPrice).toBeCloseTo(0.0025, 12)
    expect(breakdown.effectiveCacheWritePrice).toBeCloseTo((0.1 + 0.14) / 2, 12)
    expect(breakdown.effectiveCompletionPrice).toBeCloseTo((1_000 * 0.5 + 3_000 * 0.4) / 4_000, 12)
  })

  it('names every host joined by "and", then the sum against the listed price', () => {
    expect(servedByLine(split())).toBe('Served by Cohere (cohere/fp8) and Relace (relace), 1.2× the listed price')
    const third: HostGroup = { ...relace, provider: 'Parasail', servedBy: ['Parasail (parasail)'], prompt: 0 }
    expect(servedByLine(split([cohere, relace, third])))
      .toBe('Served by Cohere (cohere/fp8), Relace (relace) and Parasail (parasail), 1.2× the listed price')
  })

  it('names a part that fits several equally priced hosts as either of them', () => {
    const together = { ...relace, provider: 'Together', servedBy: ['Together (together)', 'Together (together/fp8)'] }

    expect(servedByLine(split([cohere, together])))
      .toBe('Served by Cohere (cohere/fp8) and Together (together) or Together (together/fp8), 1.2× the listed price')
  })

  it('names its hosts alone when there is no listed price to compare with', () => {
    expect(servedByLine({ ...auto(0.01), hostGroups: [cohere, relace] }))
      .toBe('Served by Cohere (cohere/fp8) and Relace (relace)')
  })

  it('breaks its cost tooltip down by part, each led by its host', () => {
    expect(formatUsageCostTooltip(split([cohere, { ...relace, completion: 2_000 }]))).toBe(
      'Cohere (cohere/fp8): Input: $0.050000 (500,000 × $0.1/M)\n'
      + 'Relace (relace): Input: $0.070000 (500,000 × $0.14/M) · Output: $0.000800 (2,000 × $0.4/M)',
    )
  })

  it('leads a part that fits several equally priced hosts in its tooltip line as either of them, as its served-by line does', () => {
    const together = { ...relace, provider: 'Together', servedBy: ['Together (together)', 'Together (together/fp8)'] }

    expect(formatUsageCostTooltip(split([cohere, together]))).toBe(
      'Cohere (cohere/fp8): Input: $0.050000 (500,000 × $0.1/M)\n'
      + 'Together (together) or Together (together/fp8): Input: $0.070000 (500,000 × $0.14/M)',
    )
  })

  it('prices, names and breaks down a turn with no parts as before', () => {
    const one = listed({ servedBy: ['Together (together)'], completion: 2_000, completionPrice: 0.4,
      hostPrices: { promptPrice: 0.24, completionPrice: 0.96, cachedReadPrice: 0.0048, cacheWritePrice: 0.24 } })

    expect(turnCost(one)).toEqual({ amount: 0.24192, billed: null, estimate: 0.24192 })
    expect(servedByLine(one)).toBe('Served by Together (together), 2.4× the listed price')
    expect(formatUsageCostTooltip(one))
      .toBe('Input: $0.240000 (1,000,000 × $0.24/M) · Output: $0.001920 (2,000 × $0.96/M)')
    expect(turnCost(listed())).toEqual({ amount: 0.1, billed: null, estimate: 0.1 })
    expect(servedByLine(listed())).toBeNull()
    expect(formatUsageCostTooltip(listed())).toBe('Input: $0.100000 (1,000,000 × $0.1/M)')
  })

  it('carries a billed split turn\'s parts, every host\'s together, to its bill (JF-1383)', () => {
    expect(formatUsageCostTooltip(split([cohere, relace], { costUsd: 0.125 }))).toBe(
      'Cohere (cohere/fp8): Input: $0.050000 (500,000 × $0.1/M)\n'
      + 'Relace (relace): Input: $0.070000 (500,000 × $0.14/M)\n'
      + 'These come to $0.120000; openrouter billed $0.125000, $0.005000 more.',
    )
  })
})

describe('a billed turn\'s cost breakdown adds up to its bill (JF-1383)', () => {
  it('closes with the bill and what it adds to the parts, when the bill is higher', () => {
    expect(formatUsageCostTooltip(listed({ costUsd: 0.118 }))).toBe(
      'Input: $0.100000 (1,000,000 × $0.1/M)\nThese come to $0.100000; openrouter billed $0.118000, $0.018000 more.')
  })

  it('closes with the bill and what it takes off the parts, when the bill is lower', () => {
    expect(formatUsageCostTooltip(listed({ costUsd: 0.093, completion: 2_000, completionPrice: 0.4 }))).toBe(
      'Input: $0.100000 (1,000,000 × $0.1/M) · Output: $0.000800 (2,000 × $0.4/M)\n'
      + 'These come to $0.100800; openrouter billed $0.093000, $0.007800 less.')
  })

  it('adds nothing when the bill equals the parts to the millionth of a dollar they are shown in, and a line one millionth either side', () => {
    const parts = 'Input: $0.100000 (1,000,000 × $0.1/M)'
    expect(formatUsageCostTooltip(listed({ costUsd: 0.1 }))).toBe(parts)
    expect(formatUsageCostTooltip(listed({ costUsd: 0.1000004 }))).toBe(parts)
    expect(formatUsageCostTooltip(listed({ costUsd: 0.100001 })))
      .toBe(`${parts}\nThese come to $0.100000; openrouter billed $0.100001, $0.000001 more.`)
    expect(formatUsageCostTooltip(listed({ costUsd: 0.099999 })))
      .toBe(`${parts}\nThese come to $0.100000; openrouter billed $0.099999, $0.000001 less.`)
  })

  it('adds no line for a bill that equals the exact price × tokens, though the parts as shown round to a millionth more', () => {
    // A live OpenRouter reply: $0.0077208 + $0.0001445376 + $0.000228 = $0.0080933376, its bill to the last digit, while
    // the parts shown to six places add up to $0.008094.
    const exact = listed({ prompt: 249_128, cached: 120_448, completion: 950, total: 250_078, promptPrice: 0.06,
      cachedReadPrice: 0.0012, completionPrice: 0.24, costUsd: 0.0080933376 })
    expect(formatUsageCostTooltip(exact)).toBe('Input: $0.007721 (128,680 × $0.06/M) · '
      + 'Cache read: $0.000145 (120,448 × $0.0012/M) · Output: $0.000228 (950 × $0.24/M)')
  })

  it('adds the parts as shown, so the line\'s sums hold for the figures on screen', () => {
    // Each part rounds up by $0.0000004 when shown: the shown parts make $0.000002, where their exact sum is $0.0000012.
    const tiny = listed({ prompt: 6, total: 8, completion: 2, promptPrice: 0.1, completionPrice: 0.3, costUsd: 0.000003 })
    expect(formatUsageCostTooltip(tiny)).toBe('Input: $0.000001 (6 × $0.1/M) · Output: $0.000001 (2 × $0.3/M)\n'
      + 'These come to $0.000002; openrouter billed $0.000003, $0.000001 more.')
  })

  it('names no biller it does not know, and leaves an unbilled turn and a free model\'s bill as they were', () => {
    expect(formatUsageCostTooltip(listed({ costUsd: 0.118, modelProvider: undefined }))).toBe(
      'Input: $0.100000 (1,000,000 × $0.1/M)\nThese come to $0.100000; the provider billed $0.118000, $0.018000 more.')
    expect(formatUsageCostTooltip(listed())).toBe('Input: $0.100000 (1,000,000 × $0.1/M)')
    expect(formatUsageCostTooltip(local(0.02))).toBe('')
    expect(formatUsageCostTooltip(auto(0.05))).toBe('')
  })
})

// One million prompt tokens at $0.0123/M: the fallback's list price × tokens is exactly its bill.
const KIMI: FailoverPart = {
  provider: 'openrouter', model: 'moonshotai/kimi-k3', calls: 1, prompt: 1_000_000, cached: 0, cacheCreation: 0,
  completion: 0, usageSource: 'provider', costUsd: 0.0123, promptPrice: 0.0123, completionPrice: 0,
}

function failedOver(partial: Partial<MessageUsage> = {}): MessageUsage {
  return { ...local(), costUsd: undefined, calls: 1, failover: KIMI, ...partial }
}

describe('a turn that failed over (JF-1251)', () => {
  it('reads its failover part as a turn of the fallback\'s model, priced and billed there', () => {
    expect(failoverUsage(failedOver())).toEqual({
      modelProvider: 'openrouter', modelId: 'moonshotai/kimi-k3', calls: 1, prompt: 1_000_000, cached: 0,
      cacheCreation: 0, completion: 0, total: 1_000_000, reasoning: 0, durationMs: 0, usageSource: 'provider',
      costUsd: 0.0123, promptPrice: 0.0123, completionPrice: 0,
    })
    expect(turnCost(failoverUsage(failedOver())!)).toEqual({ amount: 0.0123, billed: 0.0123, estimate: 0.0123 })
    expect(failoverUsage(local())).toBeNull()
  })

  it('marks a failover part its provider did not count as estimated, and leaves out prices it does not know', () => {
    const measured = failoverUsage(failedOver({
      failover: { ...KIMI, usageSource: 'jtokkit', costUsd: undefined, promptPrice: undefined, completionPrice: undefined },
    }))!
    expect(measured.estimated).toBe(true)
    expect(Object.keys(measured).filter(k => k.endsWith('Price') || k === 'costUsd')).toEqual([])
    expect(turnCost(measured)).toEqual({ amount: null, billed: null, estimate: null })
  })

  it('splits into its own model\'s part, still free, and the fallback\'s, billed', () => {
    const [own, fallback] = usageParts(failedOver())
    expect(own).toEqual({ ...local(), costUsd: undefined, calls: 1 })
    expect(turnCost(own!)).toEqual({ amount: null, billed: null, estimate: null })
    expect(fallback).toEqual(failoverUsage(failedOver()))
  })

  it('is its failover part alone when the fallback answered every call, and one part when nothing failed over', () => {
    expect(usageParts(failedOver({ calls: 0, prompt: 0, completion: 0, total: 0 })))
      .toEqual([failoverUsage(failedOver())])
    expect(usageParts(local(0.0227))).toEqual([local(0.0227)])
  })

  it('counts the fallback\'s bill once in a conversation\'s cost, under the fallback\'s model, and the reply as one turn', () => {
    const conversation = computeConversationCost([failedOver()])
    expect(conversation.total).toBe(0.0123)
    expect(conversation.turnCount).toBe(1)
    expect(conversation.perModel).toEqual([
      { modelId: 'qwen4-35b-a3b', modelProvider: 'llama-cpp', turnCount: 1, total: 0 },
      { modelId: 'moonshotai/kimi-k3', modelProvider: 'openrouter', turnCount: 0, total: 0.0123 },
    ])
    expect(conversation.split.billed).toBe(0.0123)
    expect(conversation.split.billedTurns).toBe(1)
    expect(conversation.split.billedBy).toEqual(['openrouter'])
  })

  it('counts the turn under the fallback\'s model when the fallback answered every call', () => {
    const conversation = computeConversationCost([failedOver({ calls: 0, prompt: 0, completion: 0, total: 0 })])
    expect(conversation.turnCount).toBe(1)
    expect(conversation.perModel).toEqual([
      { modelId: 'moonshotai/kimi-k3', modelProvider: 'openrouter', turnCount: 1, total: 0.0123 },
    ])
  })

  const row = (usage: MessageUsage): FleetCostRow =>
    ({ timestamp: '2026-12-20T10:00:00Z', agentId: 1, channelType: 'task', usageJson: JSON.stringify(usage) })

  it('becomes a Chat Cost row per part, the turn counted with its first, and leaves a row that did not fail over as it is', () => {
    const plain = row(local())
    const rows = splitFailoverRows([row(failedOver()), plain])

    expect(rows.map(r => JSON.parse(r.usageJson))).toEqual([...usageParts(failedOver()), local()]
      .map(u => JSON.parse(JSON.stringify(u))))
    expect(rows.map(r => [r.timestamp, r.agentId, r.channelType, r.turns])).toEqual([
      ['2026-12-20T10:00:00Z', 1, 'task', 1], ['2026-12-20T10:00:00Z', 1, 'task', 0],
      ['2026-12-20T10:00:00Z', 1, 'task', undefined],
    ])
    expect(rows[2]).toBe(plain)
  })

  it('counts a failed-over turn once in every Chat Cost total, its fallback\'s part with its tokens and bill and no turn', () => {
    const fleet = computeFleetCost(splitFailoverRows([row(failedOver()), row(local())]), { agentId: null, channelType: null })

    expect([fleet.turnCount, fleet.total, fleet.prompt, fleet.completion]).toEqual([2, 0.0123, 1_004_000, 200])
    expect(fleet.perAgent.map(a => [a.agentId, a.turnCount, a.total])).toEqual([[1, 2, 0.0123]])
    expect(fleet.perChannel.map(c => [c.channelType, c.turnCount, c.total])).toEqual([['task', 2, 0.0123]])
    expect(fleet.perModel.map(m => [m.modelId, m.turnCount, m.parts, m.total, m.prompt])).toEqual([
      ['moonshotai/kimi-k3', 0, 1, 0.0123, 1_000_000],
      ['qwen4-35b-a3b', 2, 2, 0, 4_000],
    ])
  })

  it('carries the failover part\'s host prices, served-by hosts and metrics, so it is priced at its host', () => {
    const together = { promptPrice: 0.24, completionPrice: 0.96, cachedReadPrice: 0.0048, cacheWritePrice: 0.24 }
    const part = failoverUsage(failedOver({
      failover: { ...KIMI, costUsd: 0.24, servedBy: ['Together (together)'], hostPrices: together,
        providerMetrics: { 'cost_details.upstream_inference_cost': 0.24 } },
    }))!

    expect([part.servedBy, part.hostPrices, part.providerMetrics])
      .toEqual([['Together (together)'], together, { 'cost_details.upstream_inference_cost': 0.24 }])
    expect(turnCost(part)).toEqual({ amount: 0.24, billed: 0.24, estimate: 0.24 })
    expect(billedDiff(billedSplitOf([part]))).toBeNull()
    expect(servedByLine(part)).toBe('Served by Together (together), 19.5× the listed price')
  })

  it('carries the failover part\'s reasoning, and adds up a turn\'s tokens over both parts', () => {
    const turn = failedOver({ reasoning: 7, cached: 300, failover: { ...KIMI, completion: 40, reasoning: 30, cached: 600 } })

    expect(failoverUsage(turn)!.reasoning).toBe(30)
    expect(turnTokens(turn)).toEqual({ prompt: 1_002_000, completion: 140, cached: 900, reasoning: 37 })
    expect(turnTokens(local())).toEqual({ prompt: 2_000, completion: 100, cached: 0, reasoning: 0 })
  })
})
