import { describe, it, expect } from 'vitest'
import type { RouterProviderCredit } from '~/types/api'
import {
  accountSplit, billingPeriod, formatAccountShare, formatDays, modelSplits, money, ratio, verdictWindows,
  type HistoryState, type SubscriptionAccountShare, type SubscriptionModelShare, type SubscriptionValue,
  type SubscriptionWindow,
} from '~/utils/subscription-value'

/**
 * JF-1375: a credit plan's billing period weighs the credit the provider's reading counts as spent against the fee for
 * the days elapsed by that reading, and the operator's "Measure from" choice picks the windows the verdicts weigh.
 * JF-1428: this instance's share of that count, over the span it covers. JF-1460: while the provider's history is still
 * being read, the share waits for it and is no floor.
 */

const FROM = '2026-12-17T12:00:00Z'
const UNTIL = '2027-01-17T12:00:00Z'
const SIX_DAYS_IN = '2026-12-23T12:00:00Z'

function win(key: '7d' | '30d' | 'all', from: string): SubscriptionWindow {
  return {
    key, from, to: SIX_DAYS_IN, days: 6, fee: 20, startKind: 'reset', turns: 1, tokens: 1, cached: 0, value: 1,
    unpricedTokens: 0, unpricedModels: [], models: [],
  }
}

const CUT = [win('7d', '2026-12-16T12:00:00Z'), win('30d', '2026-12-16T12:00:00Z'), win('all', '2026-12-16T12:00:00Z')]
const FROM_START = [win('7d', '2026-12-16T12:00:00Z'), win('30d', '2026-11-23T12:00:00Z'), win('all', '2026-03-17T00:00:00Z')]
const SHARE: SubscriptionAccountShare = { from: FROM, value: 7.25, unpricedTokens: 0, turns: 35, calls: 0, searches: 0, unpricedSearches: 0, outOfTurnFrom: null, byModel: null, history: 'present' }

function sub(overrides: Partial<SubscriptionValue> = {}): SubscriptionValue {
  return {
    provider: 'ollama-cloud', monthlyUsd: 100, startedAt: '2026-03-17', firstTurnAt: null, ratesFetchedAt: null,
    windows: CUT, measureFrom: 'reset', verdictWindows: null, accountShare: SHARE,
    ...overrides,
  }
}

/** Ollama's reading, taken at `fetchedAt`. */
function reading(includedUsd: number | null, fetchedAt: string | null = SIX_DAYS_IN,
  overrides: Partial<RouterProviderCredit> = {}) {
  return {
    credit: { allowanceUsd: 300, includedUsd, periodFrom: FROM, periodUntil: UNTIL, purchasedUsd: null, ...overrides },
    fetchedAt,
  }
}

describe('billingPeriod (JF-1375)', () => {
  it('is worth it when the credit spent is ahead of the fee so far', () => {
    expect(billingPeriod(sub(), reading(268.5))).toEqual({
      from: FROM, until: UNTIL, spent: 31.5, allowance: 300, feeSoFar: 20, elapsedDays: 6, periodDays: 31,
      kind: 'worth',
    })
  })

  it('is worth it when the credit spent equals the fee so far', () => {
    const p = billingPeriod(sub(), reading(280))!
    expect([p.spent, p.feeSoFar, p.kind]).toEqual([20, 20, 'worth'])
  })

  it('is not worth it when the credit spent is behind the fee so far', () => {
    const p = billingPeriod(sub(), reading(285))!
    expect([p.spent, p.feeSoFar, p.kind]).toEqual([15, 20, 'not-worth'])
  })

  it('counts fractional days up to when the reading was taken', () => {
    const p = billingPeriod(sub(), reading(285, '2026-12-17T18:00:00Z'))!
    expect([p.elapsedDays, p.feeSoFar, p.kind]).toEqual([0.25, 100 * 0.25 / 30, 'worth'])
  })

  it('caps the days elapsed at the period\'s length once the period is over', () => {
    const p = billingPeriod(sub(), reading(250, '2027-01-20T12:00:00Z'))!
    expect([p.elapsedDays, p.periodDays, p.feeSoFar, p.kind]).toEqual([31, 31, 100 * 31 / 30, 'not-worth'])
  })

  it('counts the days with no cap when the reading gives no end', () => {
    const p = billingPeriod(sub(), reading(250, '2027-01-20T12:00:00Z', { periodUntil: null }))!
    expect([p.elapsedDays, p.periodDays, p.until]).toEqual([34, null, null])
  })

  it('shows nothing without a reading, its time, a credit, an allowance, what is left of it or a period start', () => {
    expect(billingPeriod(sub(), null)).toBeNull()
    expect(billingPeriod(sub(), reading(268.5, null))).toBeNull()
    expect(billingPeriod(sub(), { credit: null, fetchedAt: SIX_DAYS_IN })).toBeNull()
    expect(billingPeriod(sub(), reading(268.5, SIX_DAYS_IN, { allowanceUsd: null }))).toBeNull()
    expect(billingPeriod(sub(), reading(null))).toBeNull()
    expect(billingPeriod(sub(), reading(268.5, SIX_DAYS_IN, { periodFrom: null }))).toBeNull()
  })

  it('shows nothing for an allowance of 0 or less, as the budget guard reads no share of one', () => {
    expect(billingPeriod(sub(), reading(0, SIX_DAYS_IN, { allowanceUsd: 0 }))).toBeNull()
    expect(billingPeriod(sub(), reading(0, SIX_DAYS_IN, { allowanceUsd: -5 }))).toBeNull()
    expect(billingPeriod(sub(), reading(0, SIX_DAYS_IN, { allowanceUsd: 0.01 }))!.spent).toBe(0.01)
  })

  it('shows nothing on a session and weekly plan, whose reading carries only purchased credit', () => {
    expect(billingPeriod(sub(), reading(null, SIX_DAYS_IN, { allowanceUsd: null, periodFrom: null, periodUntil: null,
      purchasedUsd: 12.5 }))).toBeNull()
  })

  it('shows nothing without a monthly fee', () => {
    expect(billingPeriod(sub({ monthlyUsd: 0 }), reading(268.5))).toBeNull()
  })
})

/**
 * JF-1390: Ollama began charging the account in dollars five days into the period, so the fee counts from then. The live
 * reading of 2026-12-22: $8.04317 spent by 14:16:20Z, charged from 03:00Z of a period that began Dec 17, 11:15:41Z.
 */
describe('billingPeriod from when charging began (JF-1390)', () => {
  const PERIOD_FROM = '2026-12-17T11:15:41Z'
  const PERIOD_UNTIL = '2027-01-17T11:15:41Z'
  const CHARGED_FROM = '2026-12-22T03:00:00Z'
  const LIVE: SubscriptionAccountShare = { from: CHARGED_FROM, value: 3.42, unpricedTokens: 0, turns: 12, calls: 0, searches: 0, unpricedSearches: 0, outOfTurnFrom: null, byModel: null, history: 'present' }

  function live(creditChargedFrom: string | null | undefined, fetchedAt = '2026-12-22T14:16:20Z') {
    return {
      credit: { allowanceUsd: 300, includedUsd: 291.95683, periodFrom: PERIOD_FROM, periodUntil: PERIOD_UNTIL, purchasedUsd: null },
      creditChargedFrom,
      fetchedAt,
    }
  }

  it('counts the fee from when charging began, and the period\'s days from its start', () => {
    const p = billingPeriod(sub({ accountShare: LIVE }), live(CHARGED_FROM))!
    expect([money(p.spent), money(p.feeSoFar), ratio(p.spent, p.feeSoFar), p.kind]).toEqual(['$8.04', '$1.57', '5.14×', 'worth'])
    expect([formatDays(p.elapsedDays), formatDays(p.periodDays!), p.chargedFrom, formatDays(p.chargedDays!)])
      .toEqual(['5.1', '31', CHARGED_FROM, '0.5'])
    expect(p.feeSoFar).toBeCloseTo(100 * (11 * 3600 + 16 * 60 + 20) / 86_400 / 30, 12)
  })

  it('splits the live reading: this instance\'s $3.42 of Ollama\'s $8.04 since charging began', () => {
    const split = accountSplit(sub({ accountShare: LIVE }), live(CHARGED_FROM))!
    expect([money(split.instance), money(split.rest), money(split.account), formatAccountShare(split.share!)])
      .toEqual(['$3.42', '$4.62', '$8.04', '43%'])
    expect([split.from, split.sinceCharging, split.ahead, money(split.feeSoFar!)]).toEqual([CHARGED_FROM, true, false, '$1.57'])
  })

  it('stops counting the fee at the period\'s end', () => {
    const p = billingPeriod(sub(), live(CHARGED_FROM, '2027-01-20T00:00:00Z'))!
    const charged = (Date.parse(PERIOD_UNTIL) - Date.parse(CHARGED_FROM)) / 86_400_000
    expect(p.chargedDays).toBeCloseTo(charged, 12)
    expect(p.feeSoFar).toBeCloseTo(100 * charged / 30, 12)
  })

  it('reads as before for a period charged from its start, or with no moment learned', () => {
    const before = billingPeriod(sub(), live(undefined))!
    expect(before).toEqual({
      from: PERIOD_FROM, until: PERIOD_UNTIL, spent: 300 - 291.95683, allowance: 300,
      feeSoFar: 100 * before.elapsedDays / 30, elapsedDays: before.elapsedDays, periodDays: 31, kind: 'not-worth',
    })
    for (const moment of [null, PERIOD_FROM, '2026-12-17T11:15:40Z', 'not a time']) {
      expect(billingPeriod(sub(), live(moment)), String(moment)).toEqual(before)
    }
  })
})

describe('the windows the verdicts weigh (JF-1375)', () => {
  it('are the windows cut at the reset under the last reset', () => {
    expect(verdictWindows(sub())).toEqual(CUT)
  })

  it('are the ones measured from the start date once chosen', () => {
    expect(verdictWindows(sub({ measureFrom: 'start-date', verdictWindows: FROM_START }))).toEqual(FROM_START)
  })

  it('are the reset\'s under a start-date choice the server could not measure, with no start date set', () => {
    expect(verdictWindows(sub({ measureFrom: 'start-date', startedAt: null }))).toEqual(CUT)
  })
})

describe('this instance\'s share of the whole account (JF-1428)', () => {
  it('is this instance\'s spend over the provider\'s count, with the rest of the account the difference', () => {
    const split = accountSplit(sub(), reading(268.5))!
    expect(split).toEqual({
      from: FROM, instance: 7.25, unpricedTokens: 0, unpricedSearches: 0, pending: false, floor: false, turns: 35, calls: 0,
      searches: 0, outOfTurnFrom: null, account: 31.5, allowance: 300, fromHistory: false, to: null, rest: 31.5 - 7.25,
      share: 7.25 / 31.5, ahead: false, feeSoFar: 20, sinceCharging: false,
    })
    expect(formatAccountShare(split.share!)).toBe('23%')
  })

  it('is a floor while some tokens or some searches have no price', () => {
    const floor = (unpricedTokens: number, unpricedSearches: number) =>
      accountSplit(sub({ accountShare: { ...SHARE, unpricedTokens, unpricedSearches } }), reading(268.5))!.floor
    expect([floor(0, 0), floor(500, 0), floor(0, 3), floor(500, 3)]).toEqual([false, true, true, true])
  })

  it('is no floor while the provider\'s history is still being read, and is one again once it is not', () => {
    const split = (history: HistoryState) => accountSplit(sub({ accountShare: { ...SHARE, unpricedTokens: 500,
      unpricedSearches: 3, history } }), reading(268.5))!
    expect((['pending', 'present', 'unavailable'] as const).map(h => [split(h).pending, split(h).floor]))
      .toEqual([[true, false], [false, true], [false, true]])
  })

  it('shows 100% and a rest of $0 when this instance\'s estimate is ahead of the provider\'s count', () => {
    const split = accountSplit(sub({ accountShare: { ...SHARE, value: 40 } }), reading(268.5))!
    expect([split.share, split.rest, split.ahead]).toEqual([1, 0, true])
  })

  it('gives no share, never 0%, while the provider counts no spend', () => {
    const split = accountSplit(sub(), reading(300))!
    expect([split.account, split.share, split.ahead, split.rest]).toEqual([0, null, false, 0])
  })

  it('stands without a monthly fee, with no fee to weigh it against', () => {
    const split = accountSplit(sub({ monthlyUsd: 0 }), reading(268.5))!
    expect([split.share, split.feeSoFar]).toEqual([7.25 / 31.5, null])
  })

  it('is absent without a share, a reading, a credit, an allowance, what is left of it or a period start', () => {
    expect(accountSplit(sub({ accountShare: null }), reading(268.5))).toBeNull()
    expect(accountSplit(sub(), null)).toBeNull()
    expect(accountSplit(sub(), { credit: null, fetchedAt: SIX_DAYS_IN })).toBeNull()
    expect(accountSplit(sub(), reading(268.5, SIX_DAYS_IN, { allowanceUsd: null }))).toBeNull()
    expect(accountSplit(sub(), reading(null))).toBeNull()
    expect(accountSplit(sub(), reading(268.5, SIX_DAYS_IN, { periodFrom: null }))).toBeNull()
  })

  it('prints a sliver as <1%, a floor with ≥ and whole percentages otherwise', () => {
    expect([formatAccountShare(0), formatAccountShare(0.004), formatAccountShare(0.005), formatAccountShare(0.414), formatAccountShare(1)])
      .toEqual(['0%', '<1%', '1%', '41%', '100%'])
    expect(formatAccountShare(0.414, true)).toBe('≥ 41%')
  })
})

describe('the share by model (JF-1428)', () => {
  it('gives each model its share, and none where either side has no figure or the account spent nothing', () => {
    const rows = modelSplits({ from: FROM, to: SIX_DAYS_IN, models: [
      { model: 'glm-5.3-flash', value: 0.02, unpricedTokens: 0, accountUsd: 3.62 },
      { model: 'deepseek-v4.1-flash:1214', value: 3.08, unpricedTokens: 0, accountUsd: 3.05 },
      { model: 'kimi-k3.1-pro', value: 0.31, unpricedTokens: 5000, accountUsd: 0.98 },
      { model: 'web_search', value: null, unpricedTokens: 0, accountUsd: 0.52 },
      { model: 'minimax-m3.5', value: null, unpricedTokens: 310_000, accountUsd: null },
      { model: 'clef', value: 0.10, unpricedTokens: 0, accountUsd: null },
      { model: 'free-model', value: 0, unpricedTokens: 0, accountUsd: 0 },
    ] })
    expect(rows.map(r => [r.model, r.share === null ? null : formatAccountShare(r.share, r.unpricedTokens > 0), r.ahead])).toEqual([
      ['glm-5.3-flash', '1%', false],
      ['deepseek-v4.1-flash:1214', '100%', true],
      ['kimi-k3.1-pro', '≥ 32%', false],
      ['web_search', null, false],
      ['minimax-m3.5', null, false],
      ['clef', null, false],
      ['free-model', null, false],
    ])
  })
})

/**
 * JF-1438: once the included credit is used up, Ollama's count stops at the allowance while the account spends on, so the
 * share takes both sides from the rows by model, over their span.
 */
describe('the share once the included credit is used up (JF-1438)', () => {
  const ROWS = { from: '2026-12-21T00:00:00Z', to: '2026-12-23T00:00:00Z', models: [
    { model: 'kimi-k3.1-pro', value: 6.00, unpricedTokens: 0, accountUsd: 30.00 },
    { model: 'glm-5.3-flash', value: 0, unpricedTokens: 0, accountUsd: 9.00 },
    { model: 'web_search', value: 1.00, unpricedTokens: 0, accountUsd: 1.00 },
  ] }

  it('counts both sides and the fee from the rows by model, over their span', () => {
    const split = accountSplit(sub({ accountShare: { ...SHARE, byModel: ROWS } }), reading(0))!
    expect(split).toMatchObject({ fromHistory: true, from: ROWS.from, to: ROWS.to, account: 40, instance: 7, rest: 33,
      allowance: 300, sinceCharging: false, floor: false })
    expect(split.share).toBeCloseTo(7 / 40, 12)
    expect(split.feeSoFar).toBeCloseTo(100 * 2 / 30, 12)
  })

  it('gives no share while no history read is at hand', () => {
    const split = accountSplit(sub(), reading(0))!
    expect([split.fromHistory, split.share, split.account]).toEqual([true, null, 0])
  })

  it('waits, with no share and no floor, while the history the rows come from is still being read', () => {
    const split = accountSplit(sub({ accountShare: { ...SHARE, unpricedSearches: 4, history: 'pending' } }), reading(0))!
    expect([split.fromHistory, split.pending, split.floor, split.share]).toEqual([true, true, false, null])
  })

  it('reads the credit as before while a cent of it is left', () => {
    const split = accountSplit(sub({ accountShare: { ...SHARE, byModel: ROWS } }), reading(0.01))!
    expect([split.fromHistory, split.to, split.account, split.from]).toEqual([false, null, 300 - 0.01, FROM])
  })

  it('is a floor while a row has unpriced tokens or this instance\'s searches have no price', () => {
    const withRow = (row: SubscriptionModelShare) => accountSplit(sub({ accountShare: { ...SHARE, unpricedSearches: 4,
      byModel: { ...ROWS, models: [...ROWS.models.filter(m => m.model !== row.model), row] } } }), reading(0))!
    expect(withRow({ model: 'minimax-m3.5', value: null, unpricedTokens: 900, accountUsd: null }).floor).toBe(true)
    const unpriced = withRow({ model: 'web_search', value: null, unpricedTokens: 0, accountUsd: null })
    expect([unpriced.floor, unpriced.unpricedSearches]).toEqual([true, 4])
  })
})
