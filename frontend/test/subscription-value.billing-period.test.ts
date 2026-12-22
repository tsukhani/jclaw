import { describe, it, expect } from 'vitest'
import type { RouterProviderCredit } from '~/types/api'
import {
  billingPeriod, formatDays, money, periodEstimate, ratio, verdictWindows, type SubscriptionValue, type SubscriptionWindow,
} from '~/utils/subscription-value'

/**
 * JF-1375: a credit plan's billing period weighs the credit the provider's reading counts as spent against the fee for
 * the days elapsed by that reading, and the operator's "Measure from" choice picks the windows the verdicts weigh.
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
const CUT_PERIOD = { from: '2026-12-20T00:00:00Z', value: 4.10, unpricedTokens: 0, turns: 20 }
const WHOLE_PERIOD = { from: FROM, value: 7.25, unpricedTokens: 0, turns: 35 }

function sub(overrides: Partial<SubscriptionValue> = {}): SubscriptionValue {
  return {
    provider: 'ollama-cloud', monthlyUsd: 100, startedAt: '2026-03-17', firstTurnAt: null, ratesFetchedAt: null,
    windows: CUT, creditPeriod: CUT_PERIOD, measureFrom: 'reset', verdictWindows: null, verdictCreditPeriod: null,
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
      kind: 'worth', estimate: CUT_PERIOD,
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

  it('takes JClaw\'s estimate from the period start once measured from the start date', () => {
    const measured = sub({ measureFrom: 'start-date', verdictWindows: FROM_START, verdictCreditPeriod: WHOLE_PERIOD })
    expect(billingPeriod(measured, reading(268.5))!.estimate).toEqual(WHOLE_PERIOD)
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
  const LIVE = { from: CHARGED_FROM, value: 3.42, unpricedTokens: 0, turns: 12 }

  function live(creditChargedFrom: string | null | undefined, fetchedAt = '2026-12-22T14:16:20Z') {
    return {
      credit: { allowanceUsd: 300, includedUsd: 291.95683, periodFrom: PERIOD_FROM, periodUntil: PERIOD_UNTIL, purchasedUsd: null },
      creditChargedFrom,
      fetchedAt,
    }
  }

  it('counts the fee from when charging began, and the period\'s days from its start', () => {
    const p = billingPeriod(sub({ creditPeriod: LIVE }), live(CHARGED_FROM))!
    expect([money(p.spent), money(p.feeSoFar), ratio(p.spent, p.feeSoFar), p.kind]).toEqual(['$8.04', '$1.57', '5.14×', 'worth'])
    expect([formatDays(p.elapsedDays), formatDays(p.periodDays!), p.chargedFrom, formatDays(p.chargedDays!)])
      .toEqual(['5.1', '31', CHARGED_FROM, '0.5'])
    expect(p.feeSoFar).toBeCloseTo(100 * (11 * 3600 + 16 * 60 + 20) / 86_400 / 30, 12)
    expect(p.estimate).toEqual(LIVE)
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
      estimate: CUT_PERIOD,
    })
    for (const moment of [null, PERIOD_FROM, '2026-12-17T11:15:40Z', 'not a time']) {
      expect(billingPeriod(sub(), live(moment)), String(moment)).toEqual(before)
    }
  })
})

describe('the windows the verdicts weigh (JF-1375)', () => {
  it('are the windows cut at the reset under the last reset', () => {
    const s = sub()
    expect([verdictWindows(s), periodEstimate(s)]).toEqual([CUT, CUT_PERIOD])
  })

  it('are the ones measured from the start date once chosen', () => {
    const s = sub({ measureFrom: 'start-date', verdictWindows: FROM_START, verdictCreditPeriod: WHOLE_PERIOD })
    expect([verdictWindows(s), periodEstimate(s)]).toEqual([FROM_START, WHOLE_PERIOD])
  })

  it('are the reset\'s under a start-date choice the server could not measure, with no start date set', () => {
    const s = sub({ measureFrom: 'start-date', startedAt: null })
    expect([verdictWindows(s), periodEstimate(s)]).toEqual([CUT, CUT_PERIOD])
  })
})
