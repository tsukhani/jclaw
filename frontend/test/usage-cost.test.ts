import { describe, it, expect } from 'vitest'
import {
  cacheShare,
  computeFleetCost,
  computeUsageCostBreakdown,
  computeConversationCost,
  formatConversationCost,
  formatConversationCostTooltip,
  formatCostUsd,
  formatStatCurrency,
  formatUsageCost,
  formatUsageCostTooltip,
  usagePricing,
  listChannelsInRows,
  providerMetricRows,
  formatNanosDuration,
  formatShare,
  type FleetCostRow,
  type MessageUsage,
} from '~/utils/usage-cost'

const CLAUDE_OPUS_PRICES = {
  promptPrice: 15, // $/MTok
  completionPrice: 75,
}

const OPENAI_PRICES = {
  promptPrice: 3,
  completionPrice: 15,
}

function usage(partial: Partial<MessageUsage>): MessageUsage {
  return {
    prompt: 0,
    completion: 0,
    total: 0,
    reasoning: 0,
    cached: 0,
    durationMs: 0,
    ...partial,
  }
}

describe('computeUsageCostBreakdown', () => {
  it('returns null when no pricing info is available', () => {
    const b = computeUsageCostBreakdown(usage({ prompt: 1000, completion: 500 }))
    expect(b).toBeNull()
  })

  it('charges full rate on all input tokens when no caching occurs', () => {
    const b = computeUsageCostBreakdown(
      usage({ prompt: 1000, completion: 500, ...CLAUDE_OPUS_PRICES }),
    )
    expect(b).not.toBeNull()
    expect(b!.uncachedInputTokens).toBe(1000)
    expect(b!.cacheReadTokens).toBe(0)
    expect(b!.cacheWriteTokens).toBe(0)
    // 1000 × $15/M = $0.015 input; 500 × $75/M = $0.0375 output; total $0.0525
    expect(b!.uncachedInputCost).toBeCloseTo(0.015, 6)
    expect(b!.outputCost).toBeCloseTo(0.0375, 6)
    expect(b!.total).toBeCloseTo(0.0525, 6)
  })

  it('applies cache-read discount on a 95% cache-hit turn (Anthropic defaults)', () => {
    // The exact scenario from the bug report: Opus 4.6 with 4,891 total prompt tokens,
    // 4,670 served from cache, 112 output, 76 reasoning. No explicit cache prices in
    // config — should fall back to 0.1× prompt for reads.
    const b = computeUsageCostBreakdown(
      usage({
        prompt: 4891,
        completion: 112,
        cached: 4670,
        ...CLAUDE_OPUS_PRICES,
      }),
    )
    expect(b).not.toBeNull()
    expect(b!.uncachedInputTokens).toBe(221) // 4891 - 4670 - 0
    expect(b!.cacheReadTokens).toBe(4670)
    // Uncached: 221 × $15/M = $0.003315
    // Cache read: 4670 × $1.50/M (0.1 × $15) = $0.007005
    // Output: 112 × $75/M = $0.0084
    // Total: ~$0.01872
    expect(b!.uncachedInputCost).toBeCloseTo(0.003315, 6)
    expect(b!.cacheReadCost).toBeCloseTo(0.007005, 6)
    expect(b!.outputCost).toBeCloseTo(0.0084, 6)
    expect(b!.total).toBeCloseTo(0.01872, 5)
  })

  it('old buggy formula would over-report the cache-hit turn by ~4x', () => {
    // Documents the fix magnitude: the pre-fix formula charged prompt * promptPrice on
    // *all* tokens, producing $0.07337 for the same 4,891-token, 95%-cached turn. The
    // corrected total should be nowhere near that.
    const u = usage({
      prompt: 4891,
      completion: 112,
      cached: 4670,
      ...CLAUDE_OPUS_PRICES,
    })
    const oldBuggyCost
      = (u.prompt / 1_000_000) * CLAUDE_OPUS_PRICES.promptPrice
        + (u.completion / 1_000_000) * CLAUDE_OPUS_PRICES.completionPrice
    const b = computeUsageCostBreakdown(u)!
    expect(oldBuggyCost).toBeCloseTo(0.08177, 5) // was wrong
    expect(b.total).toBeLessThan(oldBuggyCost * 0.3) // new total is <30% of the bug
  })

  it('charges cache-write premium on the seeding turn (Anthropic)', () => {
    // First turn of a new conversation: most of the system prompt is being *written*
    // to cache, not read. Anthropic 5-min TTL charges 1.25× base for writes.
    const b = computeUsageCostBreakdown(
      usage({
        prompt: 5000,
        completion: 200,
        cached: 0,
        cacheCreation: 4800,
        ...CLAUDE_OPUS_PRICES,
      }),
    )
    expect(b).not.toBeNull()
    expect(b!.uncachedInputTokens).toBe(200) // 5000 - 0 - 4800
    expect(b!.cacheWriteTokens).toBe(4800)
    // Uncached: 200 × $15/M = $0.003
    // Cache write: 4800 × $18.75/M (1.25 × $15) = $0.09
    // Output: 200 × $75/M = $0.015
    // Total: ~$0.108 (more than uncached-only would've been, as expected)
    expect(b!.cacheWriteCost).toBeCloseTo(0.09, 6)
    expect(b!.total).toBeCloseTo(0.108, 4)
  })

  it('honors explicit cache prices from config when provided', () => {
    // OpenRouter's actual per-model rates: Sonnet 4 input $3, read $0.30 (exact 10%),
    // write $3.75 (exact 25% premium). When these are set explicitly, fallbacks don't
    // fire.
    const b = computeUsageCostBreakdown(
      usage({
        prompt: 10_000,
        completion: 500,
        cached: 7000,
        cacheCreation: 2000,
        promptPrice: 3,
        completionPrice: 15,
        cachedReadPrice: 0.30,
        cacheWritePrice: 3.75,
      }),
    )!
    expect(b.uncachedInputTokens).toBe(1000) // 10000 - 7000 - 2000
    expect(b.effectivePromptPrice).toBe(3)
    expect(b.effectiveCachedReadPrice).toBe(0.30)
    expect(b.effectiveCacheWritePrice).toBe(3.75)
    // Uncached: 1000 × $3/M = $0.003
    // Cache read: 7000 × $0.30/M = $0.0021
    // Cache write: 2000 × $3.75/M = $0.0075
    // Output: 500 × $15/M = $0.0075
    // Total: $0.0201
    expect(b.total).toBeCloseTo(0.0201, 5)
  })

  it('never produces negative uncached counts when cache fields overflow prompt', () => {
    // Defensive: if a provider reports inconsistent numbers (e.g., cached > prompt),
    // the formula must not blow up or produce negative costs.
    const b = computeUsageCostBreakdown(
      usage({
        prompt: 1000,
        completion: 50,
        cached: 1200, // clearly bogus — shouldn't happen in practice
        ...CLAUDE_OPUS_PRICES,
      }),
    )!
    expect(b.uncachedInputTokens).toBe(0)
    expect(b.uncachedInputCost).toBe(0)
    // We still charge for the reported cache reads at the read rate.
    expect(b.cacheReadTokens).toBe(1200)
  })
})

describe('formatUsageCost', () => {
  it('returns null when pricing is absent', () => {
    expect(formatUsageCost(usage({ prompt: 1000, completion: 500 }))).toBeNull()
  })

  it('renders "< $0.0001" for negligible totals', () => {
    expect(
      formatUsageCost(
        usage({ prompt: 10, completion: 5, promptPrice: 1, completionPrice: 2 }),
      ),
    ).toBe('< $0.0001')
  })

  it('renders a 4-decimal-place dollar value for normal totals', () => {
    const result = formatUsageCost(
      usage({ prompt: 4891, completion: 112, cached: 4670, ...CLAUDE_OPUS_PRICES }),
    )
    expect(result).toMatch(/^\$0\.\d{4}$/)
    // Should not be the old bogus $0.082 value
    expect(result).not.toBe('$0.0818')
  })
})

describe('formatUsageCostTooltip', () => {
  it('surfaces every present billing category', () => {
    const tooltip = formatUsageCostTooltip(
      usage({
        prompt: 6000,
        completion: 150,
        cached: 5000,
        cacheCreation: 500,
        ...CLAUDE_OPUS_PRICES,
      }),
    )
    expect(tooltip).toContain('Input:')
    expect(tooltip).toContain('Cache read:')
    expect(tooltip).toContain('Cache write:')
    expect(tooltip).toContain('Output:')
  })

  it('omits empty categories', () => {
    // No caching → no cache read/write rows in the tooltip.
    const tooltip = formatUsageCostTooltip(
      usage({ prompt: 1000, completion: 500, ...OPENAI_PRICES }),
    )
    expect(tooltip).toContain('Input:')
    expect(tooltip).toContain('Output:')
    expect(tooltip).not.toContain('Cache read')
    expect(tooltip).not.toContain('Cache write')
  })
})

describe('computeConversationCost (JCLAW-108)', () => {
  it('sums to zero across an all-Kimi conversation with zero pricing', () => {
    // Ollama-Cloud/Kimi is GPU-subscription: prices are 0 per-token. Every
    // turn contributes nothing, but turnCount and per-model breakdown still
    // track the conversation's shape for the UI.
    const kimi: MessageUsage = {
      prompt: 5000, completion: 1000, total: 6000, reasoning: 0, cached: 0, durationMs: 1000,
      promptPrice: 0, completionPrice: 0,
      modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5',
    }
    const breakdown = computeConversationCost([kimi, kimi, kimi])

    expect(breakdown.total).toBe(0)
    expect(breakdown.turnCount).toBe(3)
    expect(breakdown.perModel).toHaveLength(1)
    expect(breakdown.perModel[0]!.modelId).toBe('kimi-k2.5')
    expect(breakdown.perModel[0]!.turnCount).toBe(3)
    expect(breakdown.perModel[0]!.total).toBe(0)
  })

  it('sums all-Flash turns using per-turn embedded prices', () => {
    // 1000 prompt + 500 completion at 0.30 / 2.50 → (1000/1M * 0.30) + (500/1M * 2.50)
    //  = 0.0003 + 0.00125 = 0.00155 per turn; 3 turns = 0.00465
    const flash: MessageUsage = {
      prompt: 1000, completion: 500, total: 1500, reasoning: 0, cached: 0, durationMs: 1000,
      promptPrice: 0.30, completionPrice: 2.50,
      modelProvider: 'openrouter', modelId: 'google-flash',
    }
    const breakdown = computeConversationCost([flash, flash, flash])

    expect(breakdown.total).toBeCloseTo(0.00465, 6)
    expect(breakdown.turnCount).toBe(3)
    expect(breakdown.perModel).toHaveLength(1)
    expect(breakdown.perModel[0]!.turnCount).toBe(3)
  })

  it('honors each turn\'s own prices across a mid-conversation model switch', () => {
    // Exactly the motivating scenario: 3 Kimi turns (free) then 3 Flash turns
    // (paid). Grand total must equal ONLY the Flash contribution.
    const kimi: MessageUsage = {
      prompt: 5000, completion: 1000, total: 6000, reasoning: 0, cached: 0, durationMs: 1000,
      promptPrice: 0, completionPrice: 0,
      modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5',
    }
    const flash: MessageUsage = {
      prompt: 1000, completion: 500, total: 1500, reasoning: 0, cached: 0, durationMs: 1000,
      promptPrice: 0.30, completionPrice: 2.50,
      modelProvider: 'openrouter', modelId: 'google-flash',
    }
    const breakdown = computeConversationCost([kimi, kimi, kimi, flash, flash, flash])

    expect(breakdown.turnCount).toBe(6)
    expect(breakdown.total).toBeCloseTo(0.00465, 6)
    expect(breakdown.perModel).toHaveLength(2)
    const kimiEntry = breakdown.perModel.find(p => p.modelId === 'kimi-k2.5')!
    const flashEntry = breakdown.perModel.find(p => p.modelId === 'google-flash')!
    expect(kimiEntry.turnCount).toBe(3)
    expect(kimiEntry.total).toBe(0)
    expect(flashEntry.turnCount).toBe(3)
    expect(flashEntry.total).toBeCloseTo(0.00465, 6)
  })

  it('splits three distinct pricing regimes correctly', () => {
    // 3 regimes: Kimi (free), Flash (cheap), Sonnet (pricier). Each entry
    // must self-attribute its contribution even when interleaved.
    const kimi: MessageUsage = {
      prompt: 5000, completion: 1000, total: 6000, reasoning: 0, cached: 0, durationMs: 1000,
      promptPrice: 0, completionPrice: 0,
      modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5',
    }
    const flash: MessageUsage = {
      prompt: 1000, completion: 500, total: 1500, reasoning: 0, cached: 0, durationMs: 1000,
      promptPrice: 0.30, completionPrice: 2.50,
      modelProvider: 'openrouter', modelId: 'google-flash',
    }
    const sonnet: MessageUsage = {
      prompt: 1000, completion: 500, total: 1500, reasoning: 0, cached: 0, durationMs: 1000,
      promptPrice: 3.0, completionPrice: 15.0,
      modelProvider: 'anthropic', modelId: 'claude-sonnet-4-6',
    }
    const breakdown = computeConversationCost([kimi, flash, sonnet])

    expect(breakdown.perModel).toHaveLength(3)
    const sonnetEntry = breakdown.perModel.find(p => p.modelId === 'claude-sonnet-4-6')!
    //   (1000/1M * 3.0) + (500/1M * 15.0) = 0.003 + 0.0075 = 0.0105
    expect(sonnetEntry.total).toBeCloseTo(0.0105, 6)
  })

  it('counts turns but contributes zero when pricing is absent', () => {
    // Fresh agent with no pricing configured — the turn still happened, so
    // turnCount increments, but cost stays zero.
    const noPriceTurn: MessageUsage = {
      prompt: 1000, completion: 500, total: 1500, reasoning: 0, cached: 0, durationMs: 1000,
      modelProvider: 'mystery', modelId: 'priceless',
    }
    const breakdown = computeConversationCost([noPriceTurn])

    expect(breakdown.turnCount).toBe(1)
    expect(breakdown.total).toBe(0)
    expect(breakdown.perModel[0]!.turnCount).toBe(1)
  })

  it('groups turns with missing modelId under an unknown bucket', () => {
    // Legacy rows predating JCLAW-107's usageJson extension may lack the
    // modelId field. Aggregator must not crash and must not inflate a real
    // model's turn count.
    const legacy: MessageUsage = {
      prompt: 1000, completion: 500, total: 1500, reasoning: 0, cached: 0, durationMs: 1000,
      promptPrice: 3.0, completionPrice: 15.0,
    }
    const breakdown = computeConversationCost([legacy])

    expect(breakdown.perModel).toHaveLength(1)
    expect(breakdown.perModel[0]!.modelId).toBe('(unknown)')
  })

  it('formats compact conversation cost with the right thresholds', () => {
    expect(formatConversationCost({ total: 0, turnCount: 0, perModel: [] })).toBeNull()
    expect(formatConversationCost({ total: 0, turnCount: 3, perModel: [] })).toBe('$0.00')
    expect(formatConversationCost({ total: 0.00005, turnCount: 1, perModel: [] })).toBe('< $0.0001')
    expect(formatConversationCost({ total: 0.0149, turnCount: 1, perModel: [] })).toBe('$0.0149')
  })

  it('renders per-model tooltip one line per model', () => {
    const tooltip = formatConversationCostTooltip({
      total: 0.0149,
      turnCount: 6,
      perModel: [
        { modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud', turnCount: 3, total: 0 },
        { modelId: 'google-flash', modelProvider: 'openrouter', turnCount: 3, total: 0.0149 },
      ],
    })

    expect(tooltip).toContain('ollama-cloud/kimi-k2.5: $0.00 / 3 turns')
    expect(tooltip).toContain('openrouter/google-flash: $0.0149 / 3 turns')
  })
})

// ──────────────────────────────────────────────────────────────────────────
// JCLAW-28: fleet aggregation
// ──────────────────────────────────────────────────────────────────────────

function row(partial: {
  agentId: number
  channelType: string
  usage: Partial<MessageUsage>
  timestamp?: string
}): FleetCostRow {
  return {
    timestamp: partial.timestamp ?? '2026-05-09T12:00:00Z',
    agentId: partial.agentId,
    channelType: partial.channelType,
    usageJson: JSON.stringify({
      prompt: 0,
      completion: 0,
      total: 0,
      reasoning: 0,
      cached: 0,
      durationMs: 0,
      ...partial.usage,
    }),
  }
}

describe('computeFleetCost (JCLAW-28)', () => {
  it('returns zeros for an empty row set', () => {
    const out = computeFleetCost([], { agentId: null, channelType: null })
    expect(out.total).toBe(0)
    expect(out.turnCount).toBe(0)
    expect(out.perAgent).toEqual([])
    expect(out.perChannel).toEqual([])
    expect(out.perModel).toEqual([])
  })

  it('aggregates total cost and tokens across rows', () => {
    const rows = [
      row({
        agentId: 1, channelType: 'web',
        usage: {
          prompt: 100, completion: 50, reasoning: 0, cached: 0,
          ...OPENAI_PRICES, modelId: 'openai/gpt-4.1', modelProvider: 'openrouter',
        },
      }),
      row({
        agentId: 1, channelType: 'web',
        usage: {
          prompt: 200, completion: 100, reasoning: 0, cached: 0,
          ...OPENAI_PRICES, modelId: 'openai/gpt-4.1', modelProvider: 'openrouter',
        },
      }),
    ]
    const out = computeFleetCost(rows, { agentId: null, channelType: null })
    expect(out.turnCount).toBe(2)
    expect(out.prompt).toBe(300)
    expect(out.completion).toBe(150)
    // Cost: prompt 300 × $3/M = $0.0009 + completion 150 × $15/M = $0.00225
    expect(out.total).toBeCloseTo(0.0009 + 0.00225, 6)
  })

  it('groups by agent, channel, and model independently', () => {
    const rows = [
      row({
        agentId: 1, channelType: 'web',
        usage: {
          prompt: 100, completion: 50, ...OPENAI_PRICES,
          modelId: 'openai/gpt-4.1', modelProvider: 'openrouter',
        },
      }),
      row({
        agentId: 2, channelType: 'telegram',
        usage: {
          prompt: 200, completion: 100, ...CLAUDE_OPUS_PRICES,
          modelId: 'claude-opus-4', modelProvider: 'anthropic',
        },
      }),
    ]
    const out = computeFleetCost(rows, { agentId: null, channelType: null })
    expect(out.perAgent).toHaveLength(2)
    expect(out.perChannel).toHaveLength(2)
    expect(out.perModel).toHaveLength(2)
    // Sorted by cost descending: Claude Opus (more expensive) first.
    expect(out.perModel[0]!.modelId).toBe('claude-opus-4')
    expect(out.perAgent[0]!.agentId).toBe(2) // agent 2 ran the more expensive model
  })

  it('filters by agentId client-side', () => {
    const rows = [
      row({
        agentId: 1, channelType: 'web',
        usage: { prompt: 100, completion: 50, ...OPENAI_PRICES, modelId: 'gpt-4.1' },
      }),
      row({
        agentId: 2, channelType: 'web',
        usage: { prompt: 200, completion: 100, ...OPENAI_PRICES, modelId: 'gpt-4.1' },
      }),
    ]
    const out = computeFleetCost(rows, { agentId: 1, channelType: null })
    expect(out.turnCount).toBe(1)
    expect(out.perAgent).toHaveLength(1)
    expect(out.perAgent[0]!.agentId).toBe(1)
  })

  it('filters by channelType client-side', () => {
    const rows = [
      row({
        agentId: 1, channelType: 'web',
        usage: { prompt: 100, completion: 50, ...OPENAI_PRICES, modelId: 'gpt-4.1' },
      }),
      row({
        agentId: 1, channelType: 'telegram',
        usage: { prompt: 200, completion: 100, ...OPENAI_PRICES, modelId: 'gpt-4.1' },
      }),
    ]
    const out = computeFleetCost(rows, { agentId: null, channelType: 'telegram' })
    expect(out.turnCount).toBe(1)
    expect(out.perChannel).toHaveLength(1)
    expect(out.perChannel[0]!.channelType).toBe('telegram')
  })

  it('combines agent and channel filters', () => {
    const rows = [
      row({ agentId: 1, channelType: 'web',
        usage: { prompt: 100, completion: 50, ...OPENAI_PRICES, modelId: 'gpt-4.1' } }),
      row({ agentId: 1, channelType: 'telegram',
        usage: { prompt: 100, completion: 50, ...OPENAI_PRICES, modelId: 'gpt-4.1' } }),
      row({ agentId: 2, channelType: 'web',
        usage: { prompt: 100, completion: 50, ...OPENAI_PRICES, modelId: 'gpt-4.1' } }),
    ]
    const out = computeFleetCost(rows, { agentId: 1, channelType: 'web' })
    expect(out.turnCount).toBe(1)
  })

  it('counts free-tier rows toward turn count without contributing cost', () => {
    // No promptPrice / completionPrice — computeUsageCostBreakdown returns
    // null, but the row should still appear in turn counts and token totals
    // so the operator sees ollama-cloud activity at "$0.00, 5 turns."
    const rows = [
      row({ agentId: 1, channelType: 'web',
        usage: { prompt: 100, completion: 50, modelId: 'kimi-k2.5' } }),
      row({ agentId: 1, channelType: 'web',
        usage: { prompt: 200, completion: 100, modelId: 'kimi-k2.5' } }),
    ]
    const out = computeFleetCost(rows, { agentId: null, channelType: null })
    expect(out.total).toBe(0)
    expect(out.turnCount).toBe(2)
    expect(out.prompt).toBe(300)
    expect(out.completion).toBe(150)
    expect(out.perModel[0]!.turnCount).toBe(2)
  })

  it('skips malformed usageJson rows defensively', () => {
    const goodRow = row({ agentId: 1, channelType: 'web',
      usage: { prompt: 100, completion: 50, ...OPENAI_PRICES, modelId: 'gpt-4.1' } })
    const badRow: FleetCostRow = {
      timestamp: '2026-05-09T12:00:00Z',
      agentId: 2,
      channelType: 'web',
      usageJson: 'not-valid-json',
    }
    const out = computeFleetCost([goodRow, badRow], { agentId: null, channelType: null })
    expect(out.turnCount).toBe(1)
    expect(out.perAgent).toHaveLength(1)
    expect(out.perAgent[0]!.agentId).toBe(1)
  })

  it('uses (unknown) model key for rows lacking modelId', () => {
    // Pre-JCLAW-107 rows had no modelId capture. Bucket them under a clear
    // sentinel key so the per-model table shows them as a discrete row.
    const rows = [
      row({ agentId: 1, channelType: 'web',
        usage: { prompt: 100, completion: 50, ...OPENAI_PRICES } }),
    ]
    const out = computeFleetCost(rows, { agentId: null, channelType: null })
    expect(out.perModel[0]!.modelId).toBe('(unknown)')
  })
})

describe('first-call cache reads (JF-151)', () => {
  it('sums firstPrompt and firstCached over only the rows that carry them', () => {
    const rows = [
      row({ agentId: 1, channelType: 'web',
        usage: { prompt: 4000, cached: 3000, firstPrompt: 1000, firstCached: 250 } }),
      row({ agentId: 1, channelType: 'web',
        usage: { prompt: 1000, cached: 0, firstPrompt: 1000, firstCached: 0 } }),
      row({ agentId: 2, channelType: 'web', usage: { prompt: 2000, cached: 1800 } }),
    ]
    const out = computeFleetCost(rows, { agentId: null, channelType: null })
    expect([out.prompt, out.cached, out.firstPrompt, out.firstCached]).toEqual([7000, 4800, 2000, 250])
    expect(computeFleetCost(rows, { agentId: 2, channelType: null }))
      .toMatchObject({ prompt: 2000, cached: 1800, firstPrompt: 0, firstCached: 0 })
  })

  it('cacheShare is null with no prompt tokens and the fraction read from cache otherwise', () => {
    expect(cacheShare(0, 0)).toBeNull()
    expect(cacheShare(0, 1)).toBe(0)
    expect(cacheShare(300, 2000)).toBe(0.15)
    expect(cacheShare(2000, 2000)).toBe(1)
  })

  it('formatShare rounds to a whole percent and shows a dash for no share', () => {
    expect(formatShare(null)).toBe('—')
    expect(formatShare(0)).toBe('0%')
    expect(formatShare(0.15)).toBe('15%')
    expect(formatShare(0.69285)).toBe('69%')
    expect(formatShare(1)).toBe('100%')
  })
})

describe('listChannelsInRows', () => {
  it('returns distinct channel types sorted alphabetically', () => {
    const rows = [
      row({ agentId: 1, channelType: 'web', usage: {} }),
      row({ agentId: 1, channelType: 'telegram', usage: {} }),
      row({ agentId: 2, channelType: 'web', usage: {} }),
      row({ agentId: 2, channelType: 'whatsapp', usage: {} }),
    ]
    expect(listChannelsInRows(rows)).toEqual(['telegram', 'web', 'whatsapp'])
  })

  it('returns empty array for no rows', () => {
    expect(listChannelsInRows([])).toEqual([])
  })
})

describe('formatCostUsd', () => {
  it('formats zero as $0.00', () => {
    expect(formatCostUsd(0)).toBe('$0.00')
  })

  it('formats sub-tenth-cent as < $0.0001', () => {
    expect(formatCostUsd(0.00001)).toBe('< $0.0001')
  })

  it('formats normal costs to four decimals', () => {
    expect(formatCostUsd(0.0149)).toBe('$0.0149')
    expect(formatCostUsd(1.2345)).toBe('$1.2345')
  })
})

describe('formatStatCurrency', () => {
  it('renders exact zero as $0', () => {
    expect(formatStatCurrency(0)).toBe('$0')
  })

  it('rounds a sub-half-cent amount down to $0', () => {
    // $0.0001 is well under half a cent → rounds to zero, not up to $0.01.
    expect(formatStatCurrency(0.0001)).toBe('$0')
    expect(formatStatCurrency(0.0049)).toBe('$0')
  })

  it('rounds to the nearest cent, not up', () => {
    // The reported bug: $0.0101 must read as $0.01 (round), never $0.02 (ceil).
    expect(formatStatCurrency(0.0101)).toBe('$0.01')
    expect(formatStatCurrency(0.0149)).toBe('$0.01')
    expect(formatStatCurrency(0.015)).toBe('$0.02')
    expect(formatStatCurrency(0.005)).toBe('$0.01')
  })

  it('drops trailing .00 on whole-dollar amounts', () => {
    expect(formatStatCurrency(20)).toBe('$20')
    expect(formatStatCurrency(120)).toBe('$120')
  })

  it('keeps two decimals on fractional dollar amounts', () => {
    expect(formatStatCurrency(99.99)).toBe('$99.99')
    expect(formatStatCurrency(120.0101)).toBe('$120.01')
  })
})

describe('providerMetricRows (JCLAW-1147)', () => {
  it('returns nothing when the provider reported no extra metrics', () => {
    expect(providerMetricRows(usage({ prompt: 10 }))).toEqual([])
  })

  it('labels a dotted provider path from its leaf', () => {
    // Keys arrive as the provider's raw JSON path because the backend collects by
    // shape; the label has to be derived or an unmapped metric renders as gibberish.
    const rows = providerMetricRows(usage({
      providerMetrics: { 'cost_details.upstream_inference_cost': 0.0001705 },
    }))
    expect(rows).toHaveLength(1)
    expect(rows[0]!.label).toBe('Upstream inference cost')
    expect(rows[0]!.key).toBe('cost_details.upstream_inference_cost')
  })

  it('formats cost-suffixed keys as currency and everything else as a count', () => {
    const rows = providerMetricRows(usage({
      providerMetrics: {
        'cost_details.upstream_inference_cost': 0.25,
        'prompt_tokens_details.audio_tokens': 4200,
      },
    }))
    const byKey = Object.fromEntries(rows.map(r => [r.key, r.value]))
    expect(byKey['cost_details.upstream_inference_cost']).toBe('$0.2500')
    expect(byKey['prompt_tokens_details.audio_tokens']).toBe('4,200')
  })

  it('marks a sub-cent cost rather than rendering it as $0.0000', () => {
    const rows = providerMetricRows(usage({
      providerMetrics: { 'cost_details.upstream_inference_cost': 0.00001 },
    }))
    expect(rows[0]!.value).toBe('< $0.0001')
  })

  it('drops non-finite values instead of rendering NaN', () => {
    const rows = providerMetricRows(usage({
      providerMetrics: { good: 1, bad: Number.NaN, worse: Number.POSITIVE_INFINITY },
    }))
    expect(rows.map(r => r.key)).toEqual(['good'])
  })

  it('qualifies a leaf that two nests share, so the rows are not read as duplicates', () => {
    // Live check on an openrouter turn showed two rows both labelled "Audio tokens 0".
    const rows = providerMetricRows(usage({
      providerMetrics: {
        'prompt_tokens_details.audio_tokens': 1,
        'completion_tokens_details.audio_tokens': 2,
        'cost_details.upstream_inference_cost': 0.5,
      },
    }))
    const labels = rows.map(r => r.label)
    expect(new Set(labels).size).toBe(labels.length)
    expect(labels).toContain('Prompt audio tokens')
    expect(labels).toContain('Completion audio tokens')
    // An unambiguous leaf keeps its short label rather than being qualified needlessly.
    expect(labels).toContain('Upstream inference cost')
  })

  it('keeps counts together and costs last instead of interleaving them by label', () => {
    // The real key set from an openrouter turn. Sorting on the label alone wedged the
    // three cost rows between the counts and stranded "Video tokens" at the bottom.
    const rows = providerMetricRows(usage({
      providerMetrics: {
        'prompt_tokens_details.video_tokens': 0,
        'cost_details.upstream_inference_cost': 0.003145,
        'completion_tokens_details.image_tokens': 0,
        'cost_details.upstream_inference_prompt_cost': 0.002815,
        'prompt_tokens_details.audio_tokens': 0,
        'completion_tokens_details.audio_tokens': 0,
        'cost_details.upstream_inference_completions_cost': 0.00033,
      },
    }))
    expect(rows.map(r => r.label)).toEqual([
      // completion nest, then prompt nest — each modality sits with its own side...
      'Completion audio tokens',
      'Image tokens',
      'Prompt audio tokens',
      'Video tokens',
      // ...and every cost lands after the counts, never between them.
      'Upstream inference completions cost',
      'Upstream inference cost',
      'Upstream inference prompt cost',
    ])
  })

  it('orders rows by label so the popover is stable between turns', () => {
    const rows = providerMetricRows(usage({
      providerMetrics: { zebra_count: 1, alpha_count: 2 },
    }))
    expect(rows.map(r => r.label)).toEqual(['Alpha count', 'Zebra count'])
  })

  it('formats a nanosecond duration as time, not as a count (JCLAW-1158)', () => {
    // What a local Ollama daemon actually reported for one turn, in nanoseconds.
    const rows = providerMetricRows(usage({
      providerMetrics: {
        total_duration: 6777481000,
        load_duration: 6423727042,
        prompt_eval_duration: 222321000,
        eval_duration: 66063999,
      },
    }))
    expect(rows.map(r => [r.label, r.value])).toEqual([
      ['Model time', '6.78 s'],
      ['Loading the model', '6.42 s'],
      ['Reading the prompt', '222 ms'],
      ['Writing the reply', '66 ms'],
    ])
  })

  it('keeps a duration it has no plain name for under the provider\'s own, after the named ones', () => {
    const rows = providerMetricRows(usage({
      providerMetrics: { total_duration: 6777481000, queue_duration: 1_000_000 },
    }))
    expect(rows.map(r => r.label)).toEqual(['Model time', 'Queue duration'])
  })

  it('places durations after counts and before costs', () => {
    const rows = providerMetricRows(usage({
      providerMetrics: {
        'cost_details.upstream_inference_cost': 0.001,
        'eval_duration': 66063999,
        'eval_count': 4,
      },
    }))
    expect(rows.map(r => r.label)).toEqual(['Eval count', 'Writing the reply', 'Upstream inference cost'])
  })
})

describe('formatNanosDuration (JCLAW-1158)', () => {
  it('rounds sub-second values to whole milliseconds', () => {
    expect(formatNanosDuration(66063999)).toBe('66 ms')
    expect(formatNanosDuration(999_499_999)).toBe('999 ms')
  })

  it('keeps two decimals under ten seconds and one above', () => {
    expect(formatNanosDuration(6_423_727_042)).toBe('6.42 s')
    expect(formatNanosDuration(42_500_000_000)).toBe('42.5 s')
  })

  it('splits a minute or more into minutes and seconds', () => {
    expect(formatNanosDuration(72_000_000_000)).toBe('1m 12s')
  })
})

describe('usagePricing (JF-1225)', () => {
  const usage = (prices: { promptPrice?: number, completionPrice?: number }) =>
    ({ prompt: 100, completion: 50, total: 150, reasoning: 0, cached: 0, durationMs: 1, ...prices })

  it('reads a turn with a price above 0 on either side as priced', () => {
    expect(usagePricing(usage({ promptPrice: 0.5, completionPrice: 1 }))).toBe('priced')
    expect(usagePricing(usage({ promptPrice: 0, completionPrice: 1 }))).toBe('priced')
    expect(usagePricing(usage({ promptPrice: 0.01 }))).toBe('priced')
  })

  it('reads a turn whose recorded prices are all 0 as free', () => {
    expect(usagePricing(usage({ promptPrice: 0, completionPrice: 0 }))).toBe('free')
    expect(usagePricing(usage({ promptPrice: 0 }))).toBe('free')
  })

  it('reads a turn with no recorded price as unpriced, not free', () => {
    expect(usagePricing(usage({}))).toBe('unpriced')
  })
})

describe('computeFleetCost unpriced turns (JF-1225)', () => {
  const row = (usageJson: object) => ({ timestamp: '2026-06-25T12:00:00Z', agentId: 1, channelType: 'web', usageJson: JSON.stringify(usageJson) })
  const base = { prompt: 1_000_000, completion: 0, total: 1_000_000, reasoning: 0, cached: 0, durationMs: 1, modelId: 'm', modelProvider: 'p' }

  it('counts per model the turns that ran with no recorded price, and none for priced or free turns', () => {
    const b = computeFleetCost([
      row({ ...base, promptPrice: 2, completionPrice: 0 }),
      row({ ...base }),
      row({ ...base }),
      row({ ...base, modelId: 'local', promptPrice: 0, completionPrice: 0 }),
    ], { agentId: null, channelType: null })

    const byId = Object.fromEntries(b.perModel.map(m => [m.modelId, { turns: m.turnCount, unpriced: m.unpricedTurns, total: m.total }]))
    expect(byId).toEqual({ m: { turns: 3, unpriced: 2, total: 2 }, local: { turns: 1, unpriced: 0, total: 0 } })
  })
})
