/**
 * A subscription's money's worth (JF-1353): what its turns would cost at the provider's published per-model rates,
 * against the fee each window accrues, as `GET /api/metrics/cost` sends it in `subscriptions`. The server prices each
 * turn at the rate for when it ran and accrues each window's fee, so the panel only formats and compares.
 */
import { CheckCircleIcon, QuestionMarkCircleIcon, XCircleIcon } from '@heroicons/vue/16/solid'

export type SubscriptionWindowKey = '7d' | '30d' | 'all'

/** Per 1M tokens; null where the published table gives none ("-" on ollama.com/pricing). */
export interface SubscriptionRates {
  input: number | null
  cachedInput: number | null
  output: number | null
}

export interface SubscriptionModel {
  modelId: string
  turns: number
  tokens: number
  uncachedInput: number
  cached: number
  output: number
  /** Null when none of its tokens could be priced. */
  value: number | null
  unpricedTokens: number
  inputCost: number
  cachedCost: number
  outputCost: number
  /** Peak rates; null when the provider publishes no price for the model. */
  rates: SubscriptionRates | null
  offPeakRates: SubscriptionRates | null
  /** Tokens of its turns priced at the off-peak rates. */
  offPeakTokens: number
}

export interface SubscriptionWindow {
  key: SubscriptionWindowKey
  from: string
  to: string
  /** Fractional days from `from` to `to`. */
  days: number
  /** monthly × days ÷ 30: the fee the panel accrues for this window; 0 when no monthly fee is set. */
  fee: number
  /**
   * What decided `from`. 7d and 30d: their own length, the start date or the reset. All also: the provider's first turn
   * with no start date set, or, with no turn of it either, the earliest recorded turn of any provider (`earliest-turn`).
   */
  startKind: 'window' | 'start-date' | 'first-turn' | 'earliest-turn' | 'reset' | 'none'
  /** A failed-over turn counts once, under its first part's provider, so tokens and value can come with no turn. */
  turns: number
  /** Prompt and output tokens, fleet-wide. */
  tokens: number
  cached: number
  /** Null when the provider has no published rate table. */
  value: number | null
  unpricedTokens: number
  unpricedModels: string[]
  models: SubscriptionModel[]
}

export interface SubscriptionCreditPeriod {
  from: string
  value: number
  unpricedTokens: number
  turns: number
}

/** The provider's own credit figures, as its last reading gave them; each null when the plan does not report it. */
export interface SubscriptionCreditReading {
  allowanceUsd: number | null
  /** Included credit left this period. */
  includedUsd: number | null
  periodFrom: string | null
  periodUntil: string | null
}

/** `provider.<name>.subscriptionMeasureFrom` (JF-1375): where the verdicts start. */
export type MeasureFrom = 'reset' | 'start-date'

export interface SubscriptionValue {
  provider: string
  monthlyUsd: number
  /** `provider.<name>.subscriptionStartedAt`, YYYY-MM-DD. */
  startedAt: string | null
  firstTurnAt: string | null
  ratesFetchedAt: string | null
  /** 7d, 30d and all, in that order, cut at the reset: the fees Chat Cost's tables bill. */
  windows: SubscriptionWindow[]
  /** JClaw's own value since the plan's credit period began, or since the reset when that is later. */
  creditPeriod: SubscriptionCreditPeriod | null
  /** The operator's choice, as stored. */
  measureFrom: MeasureFrom
  /** 7d, 30d and all measured from the start date, ignoring the reset; null unless measured from a start date that is set. */
  verdictWindows: SubscriptionWindow[] | null
  /** As `creditPeriod`, but not cut at the reset; null where `verdictWindows` is. */
  verdictCreditPeriod: SubscriptionCreditPeriod | null
  /** The provider's last credit reading; null without one. */
  credit: SubscriptionCreditReading | null
}

export const WINDOW_ORDER: SubscriptionWindowKey[] = ['7d', '30d', 'all']

export const WINDOW_LABEL: Record<SubscriptionWindowKey, string> = {
  '7d': 'Last 7 days',
  '30d': 'Last 30 days',
  'all': 'All time',
}

/** True when the provider has a published rate table, which is what gives it the money's-worth card. */
export function hasPublishedRates(sub: SubscriptionValue | undefined): sub is SubscriptionValue {
  return !!sub && sub.windows.some(w => w.value !== null)
}

export type VerdictKind = 'worth' | 'not-worth' | 'cant-tell'

/**
 * Each verdict's state, said in words and by its icon, the tint only repeating it (WCAG 1.4.1); built as
 * SUBAGENT_STATUS_BADGE builds a status, a shade darker for the text.
 */
export const VERDICT_LOOK = {
  'worth': {
    label: 'Worth it',
    icon: CheckCircleIcon,
    box: 'bg-emerald-100 dark:bg-emerald-400/10 border-emerald-300 dark:border-emerald-400/20',
    text: 'text-emerald-800 dark:text-emerald-300',
  },
  'not-worth': {
    label: 'Not worth it',
    icon: XCircleIcon,
    box: 'bg-red-100 dark:bg-red-400/10 border-red-300 dark:border-red-400/20',
    text: 'text-red-800 dark:text-red-300',
  },
  'cant-tell': {
    label: 'Can\'t tell',
    icon: QuestionMarkCircleIcon,
    box: 'bg-amber-100 dark:bg-amber-400/10 border-amber-300 dark:border-amber-400/20',
    text: 'text-amber-800 dark:text-amber-300',
  },
} as const

/** The windows the verdicts weigh: measured from the start date when the operator chose it and one is set. */
export function verdictWindows(sub: SubscriptionValue): SubscriptionWindow[] {
  return sub.measureFrom === 'start-date' && sub.verdictWindows ? sub.verdictWindows : sub.windows
}

/** JClaw's own value over the billing period, measured from where the verdicts are. */
export function periodEstimate(sub: SubscriptionValue): SubscriptionCreditPeriod | null {
  return sub.measureFrom === 'start-date' && sub.verdictCreditPeriod ? sub.verdictCreditPeriod : sub.creditPeriod
}

const DAY_MS = 86_400_000

export interface BillingPeriod {
  from: string
  until: string | null
  /** The provider's count of the included credit spent: the allowance less what is left. */
  spent: number
  allowance: number
  /** monthly × `elapsedDays` ÷ 30. */
  feeSoFar: number
  /** Fractional days since `from`, never more than the period's length. */
  elapsedDays: number
  /** Null when the reading gives no end. */
  periodDays: number | null
  kind: Exclude<VerdictKind, 'cant-tell'>
  /** JClaw's own turns over the period at the published rates; null without them. */
  estimate: SubscriptionCreditPeriod | null
}

/**
 * A credit plan's billing period so far: the provider's count of the credit spent against the fee for the days elapsed,
 * as of `now`. The count is exact and account-wide, so there is no Can't tell. Null unless the reading is a credit plan
 * with an allowance, what is left of it and a period start, and a fee is set.
 */
export function billingPeriod(sub: SubscriptionValue, now: string): BillingPeriod | null {
  const c = sub.credit
  if (!c || c.allowanceUsd === null || c.includedUsd === null || !c.periodFrom || sub.monthlyUsd <= 0) return null
  const from = Date.parse(c.periodFrom)
  const periodDays = c.periodUntil ? (Date.parse(c.periodUntil) - from) / DAY_MS : null
  const elapsed = Math.max(0, (Date.parse(now) - from) / DAY_MS)
  const elapsedDays = periodDays === null ? elapsed : Math.min(elapsed, periodDays)
  const spent = Math.max(0, c.allowanceUsd - c.includedUsd)
  const feeSoFar = sub.monthlyUsd * elapsedDays / 30
  return {
    from: c.periodFrom,
    until: c.periodUntil,
    spent,
    allowance: c.allowanceUsd,
    feeSoFar,
    elapsedDays,
    periodDays,
    kind: spent >= feeSoFar ? 'worth' : 'not-worth',
    estimate: periodEstimate(sub),
  }
}

/**
 * A window with no usage is not worth it, even with no days to accrue a fee in (All before any turn). Otherwise priced
 * value at or above the fee is worth it even with tokens unpriced, since those can only add to it. Only for a fee above
 * 0: with none set there is nothing to weigh, and the card shows no verdict (spec decision c).
 */
export function verdictKind(w: SubscriptionWindow): VerdictKind {
  if (w.tokens === 0) return 'not-worth'
  if ((w.value ?? 0) >= w.fee) return 'worth'
  return w.unpricedTokens > 0 ? 'cant-tell' : 'not-worth'
}

/**
 * A window's name, saying where it starts when something cut it: "Last 30 days", "Last 30 days · since Dec 12",
 * "All · since Mar 17", "All · since first turn".
 */
export function windowTitle(w: SubscriptionWindow, startedAt: string | null): string {
  if (w.key !== 'all') {
    return w.startKind === 'start-date' || w.startKind === 'reset'
      ? `${WINDOW_LABEL[w.key]} · since ${formatDay(w.from, false)}`
      : WINDOW_LABEL[w.key]
  }
  if (w.startKind === 'start-date' && startedAt) return `All · since ${formatDay(startedAt, false)}`
  if (w.startKind === 'first-turn') return 'All · since first turn'
  if (w.startKind === 'earliest-turn' || w.startKind === 'reset') return `All · since ${formatDay(w.from, false)}`
  return WINDOW_LABEL.all
}

/** A window as a sentence names it: "the last 30 days", "the 10 days since Dec 12, 2026". */
export function windowPeriod(w: SubscriptionWindow): string {
  if (w.startKind === 'none') return 'all time'
  if (w.key !== 'all' && w.startKind === 'window') return WINDOW_LABEL[w.key].replace('Last', 'the last')
  return `the ${formatDays(w.days)} days since ${formatDay(w.from)}`
}

/** "≥ " on every figure a window with unpriced tokens makes a floor of. */
export function bound(w: { unpricedTokens: number }): string {
  return w.unpricedTokens > 0 ? '≥ ' : ''
}

/** Two decimals always, so a verdict's figures line up: "$139.73", "$100.00". */
export function money(amount: number): string {
  return `$${amount.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`
}

export function signedMoney(amount: number): string {
  return `${amount < 0 ? '−' : '+'}${money(Math.abs(amount))}`
}

export function ratio(value: number, fee: number): string {
  return fee > 0 ? `${(value / fee).toFixed(2)}×` : '—'
}

export function percent(part: number, whole: number): string {
  return whole > 0 ? `${Math.round(part / whole * 100)}%` : '—'
}

/**
 * Two decimals in the single-to-double-digit range where per-token rates usually land, whole dollars above $100, three
 * decimals below $1 so a cheap rate does not collapse to "$0.00".
 */
export function formatRatePerMillion(rate: number): string {
  if (rate >= 100) return `$${rate.toFixed(0)}`
  if (rate >= 1) return `$${rate.toFixed(2)}`
  return `$${rate.toFixed(3)}`
}

/** A published rate as ollama.com prints it: up to four decimals, "$0.006", "$1.20". */
export function formatPublishedRate(rate: number | null): string {
  if (rate === null) return '—'
  return `$${rate.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 4 })}`
}

/** Token volumes span orders of magnitude, so a fixed unit would be unreadable: 8_900_000 → "8.9M". */
export function formatTokensCompact(tokens: number): string {
  if (tokens >= 1_000_000_000) return `${(tokens / 1_000_000_000).toFixed(1)}B`
  if (tokens >= 1_000_000) return `${(tokens / 1_000_000).toFixed(1)}M`
  if (tokens >= 1_000) return `${(tokens / 1_000).toFixed(0)}K`
  return `${Math.round(tokens)}`
}

/** A window's length: whole days as "30", a fraction to one decimal, "280.4". */
export function formatDays(days: number): string {
  const tenths = Math.round(days * 10) / 10
  return Number.isInteger(tenths) ? String(tenths) : tenths.toFixed(1)
}

/** A YYYY-MM-DD date is the operator's own calendar day; anything else is an instant, shown in the browser's zone. */
function toDate(value: string): Date {
  return /^\d{4}-\d{2}-\d{2}$/.test(value) ? new Date(`${value}T00:00:00`) : new Date(value)
}

export function formatDay(value: string, withYear = true): string {
  return toDate(value).toLocaleDateString(undefined, withYear
    ? { month: 'short', day: 'numeric', year: 'numeric' }
    : { month: 'short', day: 'numeric' })
}

export function formatSpan(from: string, to: string): string {
  const sameYear = toDate(from).getFullYear() === toDate(to).getFullYear()
  return `${formatDay(from, !sameYear)} – ${formatDay(to)}`
}

/** What the priced tokens average at the published rates, per 1M; null when nothing was priced. */
export function paygRatePerMillion(w: { value: number | null, tokens: number, unpricedTokens: number }): number | null {
  const priced = w.tokens - w.unpricedTokens
  if (w.value === null || w.value <= 0 || priced <= 0) return null
  return w.value / priced * 1_000_000
}

/** The tokens a month at which the monthly fee buys what they would cost at `ratePerMillion`. */
export function paysForItselfAt(monthlyUsd: number, ratePerMillion: number | null): number | null {
  if (ratePerMillion === null || ratePerMillion <= 0 || monthlyUsd <= 0) return null
  return monthlyUsd / ratePerMillion * 1_000_000
}

/** The figure a tip explains carries a dotted underline, so a mouse and a touch user can tell which do (M6 D12). */
export const FIGURE_TRIGGER = 'underline decoration-dotted decoration-fg-muted underline-offset-[3px]'
