import { describe, it, expect } from 'vitest'
import {
  billingPeriod, periodEstimate, verdictWindows, type SubscriptionCreditReading, type SubscriptionValue,
  type SubscriptionWindow,
} from '~/utils/subscription-value'

/**
 * JF-1375: a credit plan's billing period weighs the credit the provider counts as spent against the fee for the days
 * elapsed, and the operator's "Measure from" choice picks the windows the verdicts weigh.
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

function sub(credit: SubscriptionCreditReading | null, overrides: Partial<SubscriptionValue> = {}): SubscriptionValue {
  return {
    provider: 'ollama-cloud', monthlyUsd: 100, startedAt: '2026-03-17', firstTurnAt: null, ratesFetchedAt: null,
    windows: CUT, creditPeriod: CUT_PERIOD, measureFrom: 'reset', verdictWindows: null, verdictCreditPeriod: null,
    credit, ...overrides,
  }
}

function credit(includedUsd: number | null, overrides: Partial<SubscriptionCreditReading> = {}): SubscriptionCreditReading {
  return { allowanceUsd: 300, includedUsd, periodFrom: FROM, periodUntil: UNTIL, ...overrides }
}

describe('billingPeriod (JF-1375)', () => {
  it('is worth it when the credit spent is ahead of the fee so far', () => {
    expect(billingPeriod(sub(credit(268.5)), SIX_DAYS_IN)).toEqual({
      from: FROM, until: UNTIL, spent: 31.5, allowance: 300, feeSoFar: 20, elapsedDays: 6, periodDays: 31,
      kind: 'worth', estimate: CUT_PERIOD,
    })
  })

  it('is worth it when the credit spent equals the fee so far', () => {
    const p = billingPeriod(sub(credit(280)), SIX_DAYS_IN)!
    expect([p.spent, p.feeSoFar, p.kind]).toEqual([20, 20, 'worth'])
  })

  it('is not worth it when the credit spent is behind the fee so far', () => {
    const p = billingPeriod(sub(credit(285)), SIX_DAYS_IN)!
    expect([p.spent, p.feeSoFar, p.kind]).toEqual([15, 20, 'not-worth'])
  })

  it('counts fractional days', () => {
    const p = billingPeriod(sub(credit(285)), '2026-12-17T18:00:00Z')!
    expect([p.elapsedDays, p.feeSoFar, p.kind]).toEqual([0.25, 100 * 0.25 / 30, 'worth'])
  })

  it('caps the days elapsed at the period\'s length once the period is over', () => {
    const p = billingPeriod(sub(credit(250)), '2027-01-20T12:00:00Z')!
    expect([p.elapsedDays, p.periodDays, p.feeSoFar, p.kind]).toEqual([31, 31, 100 * 31 / 30, 'not-worth'])
  })

  it('counts the days with no cap when the reading gives no end', () => {
    const p = billingPeriod(sub(credit(250, { periodUntil: null })), '2027-01-20T12:00:00Z')!
    expect([p.elapsedDays, p.periodDays, p.until]).toEqual([34, null, null])
  })

  it('shows nothing without a credit reading, an allowance, what is left of it or a period start', () => {
    expect(billingPeriod(sub(null), SIX_DAYS_IN)).toBeNull()
    expect(billingPeriod(sub(credit(268.5, { allowanceUsd: null })), SIX_DAYS_IN)).toBeNull()
    expect(billingPeriod(sub(credit(null)), SIX_DAYS_IN)).toBeNull()
    expect(billingPeriod(sub(credit(268.5, { periodFrom: null })), SIX_DAYS_IN)).toBeNull()
  })

  it('shows nothing on a session and weekly plan, whose reading carries only purchased credit', () => {
    expect(billingPeriod(sub({ allowanceUsd: null, includedUsd: null, periodFrom: null, periodUntil: null }), SIX_DAYS_IN))
      .toBeNull()
  })

  it('shows nothing without a monthly fee', () => {
    expect(billingPeriod(sub(credit(268.5), { monthlyUsd: 0 }), SIX_DAYS_IN)).toBeNull()
  })

  it('takes JClaw\'s estimate from the period start once measured from the start date', () => {
    const measured = sub(credit(268.5), { measureFrom: 'start-date', verdictWindows: FROM_START, verdictCreditPeriod: WHOLE_PERIOD })
    expect(billingPeriod(measured, SIX_DAYS_IN)!.estimate).toEqual(WHOLE_PERIOD)
  })
})

describe('the windows the verdicts weigh (JF-1375)', () => {
  it('are the windows cut at the reset under the last reset', () => {
    const s = sub(null)
    expect([verdictWindows(s), periodEstimate(s)]).toEqual([CUT, CUT_PERIOD])
  })

  it('are the ones measured from the start date once chosen', () => {
    const s = sub(null, { measureFrom: 'start-date', verdictWindows: FROM_START, verdictCreditPeriod: WHOLE_PERIOD })
    expect([verdictWindows(s), periodEstimate(s)]).toEqual([FROM_START, WHOLE_PERIOD])
  })

  it('are the reset\'s under a start-date choice the server could not measure, with no start date set', () => {
    const s = sub(null, { measureFrom: 'start-date', startedAt: null })
    expect([verdictWindows(s), periodEstimate(s)]).toEqual([CUT, CUT_PERIOD])
  })
})
