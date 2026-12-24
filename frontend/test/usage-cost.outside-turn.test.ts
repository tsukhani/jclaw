import { describe, it, expect } from 'vitest'
import {
  channelLabel,
  computeFleetCost,
  listChannelsInRows,
  OUTSIDE_TURN_AGENT_ID,
  OUTSIDE_TURN_CHANNEL,
  splitFailoverRows,
  type FleetCostRow,
  type MessageUsage,
} from '~/utils/usage-cost'

/**
 * JF-1439: the model calls no turn records come from the cost endpoint as rows under agent 0 and channel `outside-turn`.
 * Chat Cost counts their tokens and cost in its totals, and never counts them as turns.
 */

const MODEL = 'z-ai/glm-5.3-flash'

function usage(u: Partial<MessageUsage>): MessageUsage {
  return { prompt: 0, completion: 0, total: 0, reasoning: 0, cached: 0, durationMs: 0, modelProvider: 'openrouter',
    modelId: MODEL, ...u }
}

const TURN: FleetCostRow = { timestamp: '2026-12-24T06:00:00Z', agentId: 1, channelType: 'web', modelProvider: 'openrouter',
  usageJson: JSON.stringify(usage({ prompt: 1000, completion: 100, total: 1100, costUsd: 0.10 })) }

function outside(u: Partial<MessageUsage>): FleetCostRow {
  return { timestamp: '2026-12-24T06:30:00Z', agentId: OUTSIDE_TURN_AGENT_ID, channelType: OUTSIDE_TURN_CHANNEL,
    modelProvider: 'openrouter', usageJson: JSON.stringify(usage({ calls: 1, outsideTurn: true, ...u })) }
}

// Billed $0.02, and one at list prices: 1M uncached input × $0.50 + 100k output × $2.00 = $0.70.
const ROWS = splitFailoverRows([
  TURN,
  outside({ prompt: 10_000, completion: 1_000, total: 11_000, costUsd: 0.02 }),
  outside({ prompt: 1_000_000, completion: 100_000, total: 1_100_000, promptPrice: 0.5, completionPrice: 2 }),
])

describe('the model calls no turn records, in Chat Cost\'s totals (JF-1439)', () => {
  it('count their tokens and cost in the totals and by model, and never as a turn', () => {
    const fleet = computeFleetCost(ROWS, { agentId: null, channelType: null })

    expect(fleet.total).toBeCloseTo(0.10 + 0.02 + 0.70, 12)
    expect([fleet.turnCount, fleet.prompt, fleet.completion]).toEqual([1, 1_011_000, 101_100])
    expect(fleet.perModel.map(m => [m.modelId, m.turnCount, m.total.toFixed(2)])).toEqual([[MODEL, 1, '0.82']])
  })

  it('stay out of an agent\'s view, and their channel picks them alone', () => {
    const agent = computeFleetCost(ROWS, { agentId: 1, channelType: null })
    const own = computeFleetCost(ROWS, { agentId: null, channelType: OUTSIDE_TURN_CHANNEL })

    expect([agent.total, agent.turnCount]).toEqual([0.10, 1])
    expect(own.total).toBeCloseTo(0.72, 12)
    expect(own.turnCount).toBe(0)
  })

  it('give the channel filter an option named Outside turns', () => {
    expect(listChannelsInRows(ROWS)).toEqual([OUTSIDE_TURN_CHANNEL, 'web'])
    expect(listChannelsInRows(ROWS).map(channelLabel)).toEqual(['Outside turns', 'web'])
  })

  it('leave a row that is not one as it is', () => {
    expect(splitFailoverRows([TURN])).toEqual([TURN])
  })
})
