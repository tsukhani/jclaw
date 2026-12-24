import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { readBody, setResponseStatus, type H3Event } from 'h3'
import { clearNuxtData } from '#app'
import ChatCostSection from '~/components/ChatCostSection.vue'
import type { Agent } from '~/types/api'
import { formatDateTime } from '~/utils/schedule'
import type { MeasureFrom, SubscriptionModel, SubscriptionValue, SubscriptionWindow } from '~/utils/subscription-value'
import { until } from './until'

/**
 * JF-1353: the Ollama Cloud card on Chat Cost, per mockup M6's states. The server sends each window's fee and its value
 * at Ollama's published rates; the card shows the three verdicts, the selected window's figures, the plan's credit and
 * each model's worth, fleet-wide. JF-1375: where the verdicts are measured from, and the billing period's verdict. JF-1390:
 * the billing period's fee from when Ollama began charging in dollars. JF-1428: each block names its scope, and this
 * instance's share of the whole account.
 */

const AGENTS: Agent[] = [
  { id: 1, name: 'main', modelProvider: 'ollama-cloud', modelId: 'kimi-k3.1-pro', enabled: true, isMain: true, providerConfigured: true } as unknown as Agent,
  { id: 2, name: 'helper', modelProvider: 'ollama-cloud', modelId: 'glm-5.4', enabled: true, isMain: false, providerConfigured: true } as unknown as Agent,
]

const M = 1_000_000
const FLASH_RATES = { input: 0.30, cachedInput: 0.006, output: 1.20 }
const FLASH_OFF_PEAK = { input: 0.15, cachedInput: 0.003, output: 0.60 }

function model(spec: Partial<SubscriptionModel> & { modelId: string, tokens: number, cached: number, value: number | null }): SubscriptionModel {
  return {
    turns: 10,
    uncachedInput: 0,
    output: 0,
    unpricedTokens: spec.value === null ? spec.tokens : 0,
    inputCost: 0,
    cachedCost: 0,
    outputCost: 0,
    rates: spec.value === null ? null : { input: 1, cachedInput: 0.1, output: 4 },
    offPeakRates: null,
    offPeakTokens: 0,
    ...spec,
  }
}

const KIMI = model({ modelId: 'kimi-k3.1-pro', turns: 204, tokens: 165_942_000, cached: 150 * M, value: 78.54,
  rates: { input: 2, cachedInput: 0.2, output: 10 } })
const FLASH = model({ modelId: 'deepseek-v4.1-flash', turns: 917, tokens: 1772 * M, cached: 1700 * M, value: 42.08,
  uncachedInput: 50_736_000, output: 21_264_000, inputCost: 10.20, cachedCost: 7.14, outputCost: 24.74,
  rates: FLASH_RATES, offPeakRates: FLASH_OFF_PEAK, offPeakTokens: 974_600_000 })
const PRO = model({ modelId: 'deepseek-v4-pro', turns: 80, tokens: 98_108_000, cached: 90 * M, value: 19.11,
  rates: { input: 1.32, cachedInput: 0.044, output: 3.96 } })
const UNPRICED = model({ modelId: 'minimax-m3.5', turns: 61, tokens: 214 * M, cached: 190 * M, value: null })

function win(key: '7d' | '30d' | 'all', w: Partial<SubscriptionWindow>): SubscriptionWindow {
  const days = key === '7d' ? 7 : key === '30d' ? 30 : 280
  const from = key === '7d' ? '2026-12-15T12:00:00Z' : key === '30d' ? '2026-11-22T12:00:00Z' : '2026-03-17T12:00:00Z'
  return {
    key, from, to: '2026-12-22T12:00:00Z', days, fee: 100 * days / 30,
    startKind: key === 'all' ? 'start-date' : 'window',
    turns: 0, tokens: 0, cached: 0, value: 0, unpricedTokens: 0, unpricedModels: [], models: [],
    ...w,
  }
}

const WINDOWS_30D = win('30d', { turns: 1201, tokens: 2_036_050_000, cached: 1940 * M, value: 139.73, models: [FLASH, KIMI, PRO] })

function worthIt(): SubscriptionValue {
  return {
    provider: 'ollama-cloud',
    monthlyUsd: 100,
    startedAt: '2026-03-17',
    firstTurnAt: '2026-04-02T12:00:00Z',
    ratesFetchedAt: '2026-12-22T12:00:00Z',
    windows: [
      win('7d', { turns: 268, tokens: 520_400_000, cached: 500 * M, value: 35.40,
        models: [model({ modelId: 'deepseek-v4.1-flash', tokens: 520_400_000, cached: 500 * M, value: 35.40 })] }),
      WINDOWS_30D,
      win('all', { turns: 8920, tokens: 17_900 * M, cached: 17_000 * M, value: 1212.40 }),
    ],
    measureFrom: 'reset',
    verdictWindows: null,
    accountShare: { from: '2026-12-17T12:00:00Z', value: 25.30, unpricedTokens: 0, turns: 120, calls: 0, searches: 0, unpricedSearches: 0, outOfTurnFrom: null, byModel: null, history: 'present' },
  }
}

const CREDIT_PLAN = {
  provider: 'ollama-cloud', prepaid: true, usageSource: true, listed: false, windows: {}, resetsAt: {},
  credit: { includedUsd: 268.20, allowanceUsd: 300, periodFrom: '2026-12-17T12:00:00Z', periodUntil: '2027-01-17T12:00:00Z', purchasedUsd: null },
  fetchedAt: '2026-12-22T09:00:00Z',
}
/** The Credits used tip for {@link CREDIT_PLAN}: the whole account's count, and where this instance's share of it is. */
const CREDITS_TIP = 'Ollama\'s own count of the plan\'s included credit used since Dec 17, 2026, for the whole account: every '
  + 'key and device. It renews Jan 17, 2027. How much of it is this instance: This instance and the whole account, at the '
  + 'top of this card.'
const SESSION_PLAN = {
  ...CREDIT_PLAN,
  windows: { session: 0.2, weekly: 0.4 },
  credit: null,
}

function usage(modelId: string, provider = 'ollama-cloud'): string {
  return JSON.stringify({ prompt: 1000, completion: 100, total: 1100, reasoning: 0, cached: 800, durationMs: 100,
    promptPrice: 0, completionPrice: 0, modelId, modelProvider: provider })
}

function stub(opts: {
  subscriptions: SubscriptionValue[] | (() => SubscriptionValue[])
  providers?: { name: string, monthly: number }[]
  rows?: { agentId: number, channelType: string, modelId: string, provider?: string }[]
  plan?: object | null | (() => object)
  resetAt?: string | null
  /** Answers a `POST /api/config`: null saves it, a string refuses it with that message. */
  config?: (body: { key: string, value: string }) => string | null
  /** The zone the router status says Settings shows times in. */
  timezone?: string
}) {
  const providers = opts.providers ?? [{ name: 'ollama-cloud', monthly: 100 }]
  registerEndpoint('/api/providers', () => providers.map(p => ({
    name: p.name, paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: p.monthly, supportedModalities: ['SUBSCRIPTION'],
  })))
  const rows = opts.rows ?? [
    { agentId: 1, channelType: 'web', modelId: 'kimi-k3.1-pro' },
    { agentId: 2, channelType: 'telegram', modelId: 'deepseek-v4.1-flash' },
  ]
  registerEndpoint('/api/metrics/cost', () => ({
    since: '2026-11-22T12:00:00Z',
    resetAt: opts.resetAt ?? null,
    rows: rows.map((r, i) => ({
      timestamp: `2026-12-2${i}T12:00:00Z`, agentId: r.agentId, channelType: r.channelType,
      usageJson: usage(r.modelId, r.provider), modelProvider: r.provider ?? 'ollama-cloud',
    })),
    subscriptions: typeof opts.subscriptions === 'function' ? opts.subscriptions() : opts.subscriptions,
  }))
  const config = opts.config
  if (config) {
    registerEndpoint('/api/config', {
      method: 'POST',
      handler: async (event: H3Event) => {
        const refusal = config(await readBody<{ key: string, value: string }>(event))
        if (refusal === null) return { status: 'ok' }
        setResponseStatus(event, 403)
        return { type: 'error', code: 'forbidden', message: refusal }
      },
    })
  }
  const plan = opts.plan === undefined ? CREDIT_PLAN : opts.plan
  registerEndpoint('/api/router/status', () => {
    const reading = typeof plan === 'function' ? plan() : plan
    return { available: true, downshiftAt: 0.75, exhaustedAt: 0.95, unavailable: {}, providers: reading ? [reading] : [],
      ...(opts.timezone ? { timezone: opts.timezone } : {}) }
  })
}

/**
 * Mounts the panel and, unless told not to, opens Ollama Cloud's card with its tile's toggle (JF-1400), unless the
 * settings an earlier mount in the same test saved have it open already.
 */
async function mountPanel(opts: { open?: boolean } = {}) {
  const wrapper = await mountSuspended(ChatCostSection, { props: { agents: AGENTS }, attachTo: document.body })
  const toggle = () => wrapper.find('[data-testid="subscription-details-toggle-ollama-cloud"]')
  await until(() => toggle().exists())
  if ((opts.open ?? true) && toggle().attributes('aria-expanded') === 'false') await toggle().trigger('click')
  if (opts.open ?? true) await until(() => wrapper.find('[data-testid="subscription-card-ollama-cloud"]').exists())
  return wrapper
}

// eslint-disable-next-line @typescript-eslint/no-explicit-any -- Reason: mountSuspended returns a proxy wrapper.
function verdict(wrapper: any, key: string) {
  const v = wrapper.find(`[data-testid="verdict-${key}"]`)
  return {
    label: v.find('[data-testid="verdict-label"]').text(),
    state: v.find('[data-testid="verdict-state"]').text(),
    figures: v.find('[data-testid="verdict-figures"]').text(),
    amounts: v.find('[data-testid="verdict-amounts"]').text(),
  }
}

const squash = (t: string | null | undefined) => (t ?? '').replace(/\s+/g, ' ').trim()

/** Enough event-loop turns for a refresh a timer started to reach its endpoint, so a count of reads is settled. */
async function settle() {
  for (let i = 0; i < 4; i++) await flushPromises()
}

/** Opens the tip a trigger carries by keyboard focus, reads its content block by block, and closes it with Escape. */
async function tipOf(trigger: HTMLElement, contentTestid: string): Promise<string> {
  trigger.focus()
  trigger.dispatchEvent(new FocusEvent('focus'))
  await until(() => document.body.querySelector(`[data-testid="${contentTestid}"]`) !== null)
  const tip = document.body.querySelector(`[data-testid="${contentTestid}"]`)!
  const text = [...tip.querySelectorAll('p, dt, dd, th, td')].map(e => squash(e.textContent)).join(' ')
  document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
  await until(() => document.body.querySelector('[role="tooltip"]') === null)
  return text
}

/** A tip given as plain text: what reka copies into its role=tooltip node. */
async function textTipOf(trigger: HTMLElement): Promise<string> {
  trigger.focus()
  trigger.dispatchEvent(new FocusEvent('focus'))
  await until(() => document.body.querySelector('[role="tooltip"]') !== null)
  const text = squash(document.body.querySelector('[role="tooltip"]')!.textContent)
  document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
  await until(() => document.body.querySelector('[role="tooltip"]') === null)
  return text
}

describe('Chat Cost — Ollama Cloud money\'s worth (JF-1353)', () => {
  beforeEach(() => {
    clearNuxtData()
    localStorage.clear()
  })

  it('shows every window worth it, the 30 days\' figures and the models by value', async () => {
    stub({ subscriptions: [worthIt()] })
    const wrapper = await mountPanel()
    try {
      const card = wrapper.find('[data-testid="subscription-card-ollama-cloud"]')
      expect(card.element.tagName).toBe('FIELDSET')
      expect(card.find('h3').text()).toBe('Ollama Cloud')
      expect(wrapper.find('#subscription-detail-ollama-cloud [data-testid="subscription-card-ollama-cloud"]').exists()).toBe(true)

      expect(verdict(wrapper, '7d')).toEqual({ label: 'Last 7 days', state: 'Worth it', figures: '1.52× · +$12.07', amounts: '$35.40 vs $23.33' })
      expect(verdict(wrapper, '30d')).toEqual({ label: 'Last 30 days', state: 'Worth it', figures: '1.40× · +$39.73', amounts: '$139.73 vs $100.00' })
      expect(verdict(wrapper, 'all')).toEqual({ label: 'All · since Mar 17', state: 'Worth it', figures: '1.30× · +$279.07', amounts: '$1,212.40 vs $933.33' })

      await until(() => card.find('[data-testid="subscription-credits"]').exists())
      expect(card.find('[data-testid="subscription-plan"]').text()).toBe('Credit plan · $100.00/mo')
      expect(card.find('[data-testid="subscription-plan-note"]').exists()).toBe(false)
      expect(card.find('[data-testid="subscription-fee"]').text()).toBe('$100.00')
      expect(card.find('[data-testid="subscription-value"]').text()).toBe('$139.73')
      expect(card.find('[data-testid="effective-rate"]').text()).toBe('≈ $0.049/1M')
      expect(card.find('[data-testid="pays-for-itself"]').text()).toBe('1.5B tokens/mo')
      expect(squash(card.find('[data-testid="subscription-credits"]').text())).toBe('Whole account Credits used $31.80 of $300.00 · Dec 17, 2026 – Jan 17, 2027')
      expect(card.find('[data-testid="no-start-date-note"]').exists()).toBe(false)
      expect(card.find('[data-testid="subscription-fleet-note"]').exists()).toBe(false)
      expect(await textTipOf(card.find('[data-testid="subscription-rates-trigger"]').element as HTMLElement)).toBe(
        'Ollama\'s published rates, which a credit plan spends its credits at. Read from Ollama\'s pricing page Dec 22, 2026.')
      expect(card.find('[data-testid="subscription-window-heading"]').text()).toBe('Last 30 days')

      const rows = card.findAll('[data-testid="subscription-models"] tbody tr')
      expect(rows.map(r => r.findAll('td').map(c => squash(c.text())))).toEqual([
        ['kimi-k3.1-pro', '165.9M', '90%', '$78.54', '$0.473', '211.3M/mo'],
        ['deepseek-v4.1-flash', '1.8B', '96%', '$42.08', '$0.024', '4.2B/mo'],
        ['deepseek-v4-pro', '98.1M', '92%', '$19.11', '$0.195', '513.4M/mo'],
      ])
      expect(card.find('[data-testid="subscription-models-total"]').findAll('td').map(c => c.text()))
        .toEqual(['Total', '2.0B', '95%', '$139.73', '$0.069', '1.5B/mo'])
    }
    finally {
      wrapper.unmount()
    }
  })

  it('takes the panel\'s subscription fee for the window from the server, which counts All from the start date', async () => {
    stub({ subscriptions: [worthIt()] })
    const wrapper = await mountPanel()
    try {
      await wrapper.findAll('button').find(b => b.text() === 'All')!.trigger('click')
      await flushPromises()
      expect(wrapper.find('[data-testid="subscription-fee"]').text()).toBe('$933.33')
      expect(wrapper.find('[data-testid="subscription-table"] tfoot').findAll('td').at(-1)!.text()).toBe('$933.33')
      expect(wrapper.find('[data-testid="combined-total"]').findAll('td').at(-1)!.text()).toBe('$933.33')
    }
    finally {
      wrapper.unmount()
    }
  })

  it('shows windows that disagree: the last week worth it, 30 days and All not', async () => {
    const sub = worthIt()
    sub.windows = [
      win('7d', { turns: 512, tokens: 842 * M, cached: 800 * M, value: 58.60 }),
      win('30d', { turns: 600, tokens: 1036 * M, cached: 1000 * M, value: 71.15, models: [KIMI] }),
      win('all', { turns: 5104, tokens: 8620 * M, cached: 8000 * M, value: 604.20 }),
    ]
    stub({ subscriptions: [sub] })
    const wrapper = await mountPanel()
    try {
      expect(verdict(wrapper, '7d')).toEqual({ label: 'Last 7 days', state: 'Worth it', figures: '2.51× · +$35.27', amounts: '$58.60 vs $23.33' })
      expect(verdict(wrapper, '30d')).toEqual({ label: 'Last 30 days', state: 'Not worth it', figures: '0.71× · −$28.85', amounts: '$71.15 vs $100.00' })
      expect(verdict(wrapper, 'all')).toEqual({ label: 'All · since Mar 17', state: 'Not worth it', figures: '0.65× · −$329.13', amounts: '$604.20 vs $933.33' })
    }
    finally {
      wrapper.unmount()
    }
  })

  it('cannot tell a window whose priced value falls short while a model has no published price', async () => {
    const sub = worthIt()
    sub.windows = [
      win('7d', { turns: 233, tokens: 402 * M, cached: 380 * M, value: 27.90, unpricedTokens: 61_200_000, unpricedModels: ['minimax-m3.5'] }),
      win('30d', { turns: 1262, tokens: 2_250_050_000, cached: 2130 * M, value: 91.20, unpricedTokens: 214 * M,
        unpricedModels: ['minimax-m3.5'], models: [UNPRICED, FLASH, KIMI] }),
      win('all', { turns: 8402, tokens: 16_400 * M, cached: 15_000 * M, value: 802.10, unpricedTokens: 214 * M, unpricedModels: ['minimax-m3.5'] }),
    ]
    stub({ subscriptions: [sub] })
    const wrapper = await mountPanel()
    try {
      expect(verdict(wrapper, '7d')).toEqual({ label: 'Last 7 days', state: 'Worth it', figures: '≥ 1.20× · ≥ +$4.57', amounts: '≥ $27.90 vs $23.33' })
      expect(verdict(wrapper, '30d')).toEqual({ label: 'Last 30 days', state: 'Can\'t tell', figures: '≥ 0.91× · ≥ −$8.80', amounts: '≥ $91.20 vs $100.00' })
      expect(verdict(wrapper, 'all')).toEqual({ label: 'All · since Mar 17', state: 'Can\'t tell', figures: '≥ 0.86× · ≥ −$131.23', amounts: '≥ $802.10 vs $933.33' })

      const card = wrapper.find('[data-testid="subscription-card-ollama-cloud"]')
      const last = card.findAll('[data-testid="subscription-models"] tbody tr').at(-1)!
      expect(last.findAll('td').map(c => squash(c.text()))).toEqual(['minimax-m3.5', '214.0M', '89%', '— no published price', '—', '—'])
      expect(await textTipOf(last.find('[data-testid="model-value-minimax-m3.5"]').element as HTMLElement))
        .toBe('No published price for minimax-m3.5, so its 214.0M tokens are left out of the value: Ollama\'s rate table lists no such model.')
      expect(card.find('[data-testid="subscription-models-total"]').findAll('td').at(3)!.text()).toBe('≥ $91.20')
      expect(await tipOf(wrapper.find('[data-testid="verdict-30d"]').element as HTMLElement, 'verdict-tip-30d')).toContain(
        '214.0M tokens on minimax-m3.5 have no published price and are left out, so the value is at least this.')
    }
    finally {
      wrapper.unmount()
    }
  })

  it('judges a quiet week not worth it and says no Ollama Cloud turn ran in it', async () => {
    const sub = worthIt()
    sub.windows[0] = win('7d', {})
    sub.accountShare = { from: '2026-12-17T12:00:00Z', value: 0, unpricedTokens: 0, turns: 0, calls: 0, searches: 0, unpricedSearches: 0, outOfTurnFrom: null, byModel: null, history: 'present' }
    stub({ subscriptions: [sub], plan: { ...CREDIT_PLAN, credit: { ...CREDIT_PLAN.credit, includedUsd: 295.90 } } })
    const wrapper = await mountPanel()
    try {
      await wrapper.findAll('button').find(b => b.text() === '7d')!.trigger('click')
      await flushPromises()
      const card = wrapper.find('[data-testid="subscription-card-ollama-cloud"]')
      expect(verdict(wrapper, '7d')).toEqual({ label: 'Last 7 days', state: 'Not worth it', figures: '0.00× · −$23.33', amounts: '$0.00 vs $23.33' })
      expect(card.find('[data-testid="subscription-value"]').text()).toBe('$0.00')
      expect(card.find('[data-testid="effective-rate"]').exists()).toBe(false)
      expect(card.find('[data-testid="pays-for-itself"]').exists()).toBe(false)
      expect(card.find('[data-testid="subscription-no-models"]').text()).toBe('No Ollama Cloud turns in the last 7 days.')
      expect(card.find('[data-testid="subscription-models"]').exists()).toBe(false)

      await until(() => card.find('[data-testid="subscription-credits-trigger"]').exists())
      const credits = await tipOf(card.find('[data-testid="subscription-credits-trigger"]').element as HTMLElement, 'subscription-credits-tip')
      expect(credits).toBe(CREDITS_TIP)
      expect(await tipOf(wrapper.find('[data-testid="verdict-7d"]').element as HTMLElement, 'verdict-tip-7d'))
        .toContain('No Ollama Cloud turns in these 7 days, so nothing offsets the fee.')
    }
    finally {
      wrapper.unmount()
    }
  })

  it('counts All from the first turn without a start date, and links to the setting', async () => {
    const sub = worthIt()
    sub.startedAt = null
    sub.windows[2] = win('all', { from: '2026-04-02T12:00:00Z', days: 264, fee: 880, startKind: 'first-turn',
      turns: 8920, tokens: 17_900 * M, cached: 17_000 * M, value: 1212.40 })
    stub({ subscriptions: [sub] })
    const wrapper = await mountPanel()
    try {
      expect(verdict(wrapper, 'all')).toEqual({ label: 'All · since first turn', state: 'Worth it', figures: '1.38× · +$332.40', amounts: '$1,212.40 vs $880.00' })
      const note = wrapper.find('[data-testid="no-start-date-note"]')
      expect(squash(note.text())).toBe('All time counts from the first Ollama Cloud turn, Apr 2, 2026. Set the subscription start date for an exact figure.')
      expect(note.find('a').attributes('href')).toBe('/settings?section=providers')
      expect(await tipOf(wrapper.find('[data-testid="verdict-all"]').element as HTMLElement, 'verdict-tip-all')).toContain(
        'Apr 2 – Dec 22, 2026, 264 days; the fee is $100.00/mo × 264 ÷ 30. Since the first Ollama Cloud turn, Apr 2, 2026: '
        + 'set a subscription start date for an exact figure.')
    }
    finally {
      wrapper.unmount()
    }
  })

  it('keeps the card fleet-wide under an agent filter and says the filter narrows only the tables', async () => {
    stub({ subscriptions: [worthIt()] })
    const wrapper = await mountPanel()
    try {
      await wrapper.find('select[aria-label="Filter by agent"]').setValue('1')
      await flushPromises()
      const card = wrapper.find('[data-testid="subscription-card-ollama-cloud"]')
      expect(card.find('[data-testid="subscription-fleet-note"]').text()).toBe('The agent filter narrows only the tables below.')
      expect(verdict(wrapper, '30d')).toEqual({ label: 'Last 30 days', state: 'Worth it', figures: '1.40× · +$39.73', amounts: '$139.73 vs $100.00' })
      expect(card.find('[data-testid="subscription-fee"]').text()).toBe('$100.00')
    }
    finally {
      wrapper.unmount()
    }
  })

  it('shows no credits on a session and weekly plan, and calls the rates a pay-as-you-go yardstick', async () => {
    stub({ subscriptions: [worthIt()], plan: SESSION_PLAN })
    const wrapper = await mountPanel()
    try {
      const card = wrapper.find('[data-testid="subscription-card-ollama-cloud"]')
      await until(() => card.find('[data-testid="subscription-plan"]').text().startsWith('Session'))
      expect(card.find('[data-testid="subscription-plan"]').text()).toBe('Session and weekly plan · $100.00/mo')
      expect(squash(card.find('[data-testid="subscription-plan-note"]').text())).toBe('A session and weekly plan is not billed at '
        + 'Ollama\'s rates: they show what the same turns would cost pay-as-you-go.')
      expect(await textTipOf(card.find('[data-testid="subscription-rates-trigger"]').element as HTMLElement)).toBe(
        'Ollama\'s published rates, per model. Read from Ollama\'s pricing page Dec 22, 2026.')
      expect(card.find('[data-testid="subscription-credits"]').exists()).toBe(false)
    }
    finally {
      wrapper.unmount()
    }
  })

  it('opens the verdict, rate and model tips on focus and closes them on Escape', async () => {
    stub({ subscriptions: [worthIt()] })
    const wrapper = await mountPanel()
    try {
      expect(await tipOf(wrapper.find('[data-testid="verdict-30d"]').element as HTMLElement, 'verdict-tip-30d')).toBe(
        'Last 30 days: Worth it At Ollama\'s rates $139.73 Fee $100.00 Ratio · net 1.40× · +$39.73 '
        + 'Nov 22 – Dec 22, 2026, 30 days; the fee is $100.00/mo × 30 ÷ 30. '
        + 'Every token is priced: 1,201 turns, 2.0B tokens. '
        + 'This instance\'s turns only: the same Ollama Cloud account\'s use by other keys is not in the value. It covers '
        + 'every agent and channel on this instance, so the agent and channel filters do not change it.')
      expect(document.activeElement).toBe(wrapper.find('[data-testid="verdict-30d"]').element)

      expect(await tipOf(wrapper.find('[data-testid="effective-rate-trigger"]').element as HTMLElement, 'effective-rate-tip')).toBe(
        'The fee for the last 30 days, $100.00, ÷ the 2.0B tokens Ollama Cloud served JClaw in them: $0.049 per 1M. '
        + 'The same tokens at Ollama\'s published rates average $0.069 per 1M.')

      expect(await tipOf(wrapper.find('[data-testid="model-value-deepseek-v4.1-flash"]').element as HTMLElement,
        'model-tip-deepseek-v4.1-flash')).toBe(
        'deepseek-v4.1-flash, the last 30 days Kind Tokens Rate /1M Cost '
        + 'Input 50.7M $0.30 $10.20 Cached input 1.7B $0.006 $7.14 Output 21.3M $1.20 $24.74 '
        + '55% of these tokens ran off-peak, at Ollama\'s off-peak rates ($0.15, $0.003 and $0.60 per 1M; outside '
        + '12:00–18:00 UTC on weekdays, and all weekend). $42.08 for 1.8B tokens: $0.024 per 1M with a 96% cache share.')
    }
    finally {
      wrapper.unmount()
    }
  })

  it('keeps today\'s chip for a subscription without published rates', async () => {
    const custom: SubscriptionValue = {
      provider: 'custom-compat', monthlyUsd: 20, startedAt: null, firstTurnAt: null, ratesFetchedAt: null,
      windows: (['7d', '30d', 'all'] as const).map(k => win(k, { value: null, fee: 20 * (k === '7d' ? 7 : 30) / 30 })),
      measureFrom: 'reset',
      verdictWindows: null,
      accountShare: null,
    }
    stub({
      subscriptions: [worthIt(), custom],
      providers: [{ name: 'ollama-cloud', monthly: 100 }, { name: 'custom-compat', monthly: 20 }],
    })
    const wrapper = await mountPanel()
    try {
      expect(wrapper.find('[data-testid="subscription-card-custom-compat"]').exists()).toBe(false)
      const filter = wrapper.find('[data-testid="subscription-provider-custom-compat"] [data-testid="subscription-filter-custom-compat"]')
      expect(filter.element.tagName).toBe('BUTTON')
      expect(filter.findAll('span').map(d => d.text())).toEqual(['custom-compat', '$20'])
    }
    finally {
      wrapper.unmount()
    }
  })

  it('narrows the subscription table to Ollama Cloud with its tile once two subscriptions have usage, the card staying open', async () => {
    const custom: SubscriptionValue = {
      provider: 'custom-compat', monthlyUsd: 20, startedAt: null, firstTurnAt: null, ratesFetchedAt: null,
      windows: (['7d', '30d', 'all'] as const).map(k => win(k, { value: null, fee: 20 * (k === '7d' ? 7 : 30) / 30 })),
      measureFrom: 'reset',
      verdictWindows: null,
      accountShare: null,
    }
    stub({
      subscriptions: [worthIt(), custom],
      providers: [{ name: 'ollama-cloud', monthly: 100 }, { name: 'custom-compat', monthly: 20 }],
      rows: [
        { agentId: 1, channelType: 'web', modelId: 'kimi-k3.1-pro' },
        { agentId: 2, channelType: 'web', modelId: 'gpt-4.1', provider: 'custom-compat' },
      ],
    })
    const wrapper = await mountPanel()
    try {
      const filter = wrapper.find('[data-testid="subscription-provider-ollama-cloud"] [data-testid="subscription-filter-ollama-cloud"]')
      expect([filter.attributes('aria-pressed'), filter.attributes('disabled')]).toEqual(['false', undefined])
      expect(wrapper.find('[data-testid="subscription-card-ollama-cloud"]').text()).not.toContain('Show only')
      expect(wrapper.find('[data-testid="subscription-table"] tfoot').findAll('td').at(-1)!.text()).toBe('$120')

      await filter.trigger('click')
      await flushPromises()
      expect(wrapper.find('[data-testid="subscription-filter-ollama-cloud"]').attributes('aria-pressed')).toBe('true')
      expect(wrapper.find('[data-testid="subscription-table"] tfoot').findAll('td').at(-1)!.text()).toBe('$100')
      expect(wrapper.find('[data-testid="subscription-details-toggle-ollama-cloud"]').attributes('aria-expanded')).toBe('true')
      expect(wrapper.find('[data-testid="subscription-card-ollama-cloud"]').exists()).toBe(true)
    }
    finally {
      wrapper.unmount()
    }
  })

  it('offers no filter with only one subscription in use', async () => {
    stub({ subscriptions: [worthIt()] })
    const wrapper = await mountPanel()
    try {
      expect(wrapper.find('[data-testid="subscription-filter-ollama-cloud"]').attributes('disabled')).toBe('')
      expect(wrapper.find('[data-testid="subscription-card-ollama-cloud"]').text()).not.toContain('Show only')
    }
    finally {
      wrapper.unmount()
    }
  })

  it('lets a keyboard reach the Combined total\'s scroll box', async () => {
    stub({ subscriptions: [worthIt()] })
    const wrapper = await mountPanel()
    try {
      const box = wrapper.find('[data-testid="combined-total"]')
      expect([box.element.tagName, box.attributes('tabindex'), box.attributes('aria-label')]).toEqual(['SECTION', '0', 'Combined total'])
    }
    finally {
      wrapper.unmount()
    }
  })
  it('shows no verdict without a monthly fee, and asks for one with a link to Settings', async () => {
    const sub = worthIt()
    sub.monthlyUsd = 0
    sub.windows = sub.windows.map(w => ({ ...w, fee: 0 }))
    stub({ subscriptions: [sub], providers: [{ name: 'ollama-cloud', monthly: 0 }] })
    const wrapper = await mountPanel()
    try {
      const card = wrapper.find('[data-testid="subscription-card-ollama-cloud"]')
      expect(card.find('[data-testid="verdict-7d"]').exists()).toBe(false)
      expect(card.find('[aria-label="Money\'s worth by window"]').exists()).toBe(false)
      const note = card.find('[data-testid="no-fee-note"]')
      expect(squash(note.text())).toBe('No monthly fee is set for Ollama Cloud, so there is nothing to weigh its value against. '
        + 'Set the monthly fee to see whether it is worth it.')
      expect(note.find('a').attributes('href')).toBe('/settings?section=providers')
      await until(() => card.find('[data-testid="subscription-plan"]').text().startsWith('Credit'))
      expect(card.find('[data-testid="subscription-plan"]').text()).toBe('Credit plan · no monthly fee set')
      expect(card.find('[data-testid="subscription-fee"]').exists()).toBe(false)
      expect(card.find('[data-testid="effective-rate"]').exists()).toBe(false)
      expect(card.find('[data-testid="pays-for-itself"]').exists()).toBe(false)
      expect(card.find('[data-testid="subscription-value"]').text()).toBe('$139.73')
      expect(card.find('[data-testid="subscription-models"] thead').findAll('th').map(t => squash(t.text())))
        .toEqual(['Model', 'Tokens', 'Cached', 'At Ollama\'s rates', 'Rate /1M About Rate /1M'])
    }
    finally {
      wrapper.unmount()
    }
  })

  it('counts All from the first turn of any provider before Ollama Cloud has run one, and asks for a start date', async () => {
    const sub = worthIt()
    sub.startedAt = null
    sub.firstTurnAt = null
    sub.windows = [
      win('7d', {}),
      win('30d', {}),
      win('all', { from: '2026-01-05T12:00:00Z', days: 351, fee: 1170, startKind: 'earliest-turn' }),
    ]
    sub.accountShare = null
    stub({ subscriptions: [sub], rows: [] })
    const wrapper = await mountPanel()
    try {
      expect(verdict(wrapper, 'all')).toEqual({ label: 'All · since Jan 5', state: 'Not worth it', figures: '0.00× · −$1,170.00', amounts: '$0.00 vs $1,170.00' })
      const note = wrapper.find('[data-testid="no-start-date-note"]')
      expect(squash(note.text())).toBe('No Ollama Cloud turn yet, so All time counts from the first recorded turn of any provider, '
        + 'Jan 5, 2026. Set the subscription start date for an exact figure.')
      expect(note.find('a').attributes('href')).toBe('/settings?section=providers')
      expect(await tipOf(wrapper.find('[data-testid="verdict-all"]').element as HTMLElement, 'verdict-tip-all')).toContain(
        'No Ollama Cloud turn yet, so since the first recorded turn of any provider, Jan 5, 2026: set a subscription start '
        + 'date for an exact figure.')
    }
    finally {
      wrapper.unmount()
    }
  })

  it('names where a 7- or 30-day window starts when a start date or reset cuts it', async () => {
    const sub = worthIt()
    sub.startedAt = '2026-12-12'
    sub.windows = [
      win('7d', { from: '2026-12-20T12:00:00Z', days: 2, fee: 100 * 2 / 30, startKind: 'reset', turns: 40, tokens: 90 * M, cached: 80 * M, value: 9 }),
      win('30d', { from: '2026-12-12T12:00:00Z', days: 10, fee: 100 * 10 / 30, startKind: 'start-date', turns: 300, tokens: 600 * M,
        cached: 560 * M, value: 40, models: [model({ modelId: 'kimi-k3.1-pro', tokens: 600 * M, cached: 560 * M, value: 40 })] }),
      win('all', { from: '2026-12-12T12:00:00Z', days: 10, fee: 100 * 10 / 30, startKind: 'start-date', turns: 300, tokens: 600 * M,
        cached: 560 * M, value: 40 }),
    ]
    stub({ subscriptions: [sub] })
    const wrapper = await mountPanel()
    try {
      expect(verdict(wrapper, '7d').label).toBe('Last 7 days · since Dec 20')
      expect(verdict(wrapper, '30d')).toEqual({ label: 'Last 30 days · since Dec 12', state: 'Worth it', figures: '1.20× · +$6.67', amounts: '$40.00 vs $33.33' })
      expect(verdict(wrapper, 'all').label).toBe('All · since Dec 12')
      const card = wrapper.find('[data-testid="subscription-card-ollama-cloud"]')
      expect(card.find('[data-testid="subscription-window-heading"]').text()).toBe('Last 30 days · since Dec 12')
      const tip = await tipOf(wrapper.find('[data-testid="verdict-30d"]').element as HTMLElement, 'verdict-tip-30d')
      expect(tip.startsWith('Last 30 days · since Dec 12: Worth it')).toBe(true)
      expect(tip).toContain('Dec 12 – Dec 22, 2026, 10 days; the fee is $100.00/mo × 10 ÷ 30. Since your subscription began, Dec 12, 2026.')
      expect(await tipOf(wrapper.find('[data-testid="effective-rate-trigger"]').element as HTMLElement, 'effective-rate-tip')).toBe(
        'The fee for the 10 days since Dec 12, 2026, $33.33, ÷ the 600.0M tokens Ollama Cloud served JClaw in them: '
        + '$0.056 per 1M. The same tokens at Ollama\'s published rates average $0.067 per 1M.')
      expect(card.find('[data-testid="subscription-no-models"]').exists()).toBe(false)
    }
    finally {
      wrapper.unmount()
    }
  })

  it('judges a window by its value even when its only Ollama Cloud tokens came from another turn\'s fallback', async () => {
    const sub = worthIt()
    sub.windows[0] = win('7d', { turns: 0, tokens: 40 * M, cached: 30 * M, value: 30 })
    stub({ subscriptions: [sub] })
    const wrapper = await mountPanel()
    try {
      expect(verdict(wrapper, '7d')).toEqual({ label: 'Last 7 days', state: 'Worth it', figures: '1.29× · +$6.67', amounts: '$30.00 vs $23.33' })
    }
    finally {
      wrapper.unmount()
    }
  })

  it('says Credits used is Ollama\'s count for the whole account and points to this instance\'s share of it', async () => {
    stub({ subscriptions: [worthIt()] })
    const wrapper = await mountPanel()
    try {
      const card = wrapper.find('[data-testid="subscription-card-ollama-cloud"]')
      await until(() => card.find('[data-testid="subscription-credits-trigger"]').exists())
      expect(card.find('[data-testid="subscription-credits"] [data-testid="scope-chip-account"]').text()).toBe('Whole account')
      expect(await tipOf(card.find('[data-testid="subscription-credits-trigger"]').element as HTMLElement, 'subscription-credits-tip'))
        .toBe(CREDITS_TIP)
    }
    finally {
      wrapper.unmount()
    }
  })

  it('reads the credits again each time the panel refreshes', async () => {
    let included = 268.20
    stub({ subscriptions: [worthIt()], plan: () => ({ ...CREDIT_PLAN, credit: { ...CREDIT_PLAN.credit, includedUsd: included } }) })
    const wrapper = await mountPanel()
    try {
      const card = () => wrapper.find('[data-testid="subscription-card-ollama-cloud"]')
      await until(() => card().find('[data-testid="subscription-credits"]').exists())
      expect(squash(card().find('[data-testid="subscription-credits"]').text())).toBe('Whole account Credits used $31.80 of $300.00 · Dec 17, 2026 – Jan 17, 2027')

      included = 250
      await (wrapper.vm as unknown as { refresh: () => Promise<void> }).refresh()
      await until(() => squash(card().find('[data-testid="subscription-credits"]').text()).startsWith('Whole account Credits used $50.00'))
      expect(squash(card().find('[data-testid="subscription-credits"]').text())).toBe('Whole account Credits used $50.00 of $300.00 · Dec 17, 2026 – Jan 17, 2027')
    }
    finally {
      wrapper.unmount()
    }
  })
  // eslint-disable-next-line @typescript-eslint/no-explicit-any -- Reason: mountSuspended returns a proxy wrapper.
  async function feesFor(wrapper: any, label: string) {
    await wrapper.findAll('button').find((b: { text: () => string }) => b.text() === label)!.trigger('click')
    await flushPromises()
    const noUsage = wrapper.find('[data-testid="subscription-no-usage-row"]')
    return {
      row: [squash(noUsage.findAll('td').at(0)!.text()), noUsage.findAll('td').at(-1)!.text()],
      total: wrapper.find('[data-testid="subscription-table"] tfoot').findAll('td').at(-1)!.text(),
      combined: wrapper.find('[data-testid="combined-total"]').findAll('td').at(-1)!.text(),
    }
  }

  it('bills an unused subscription each window\'s fee from the server, in its no-usage row, the Total and the Combined total', async () => {
    // A start date 2.5 days back cuts every window, so each fee differs from the client's own 7, 30 and all-days sums.
    const started = '2026-12-20T00:00:00Z'
    const sub = worthIt()
    sub.startedAt = '2026-12-20'
    sub.windows = (['7d', '30d', 'all'] as const).map(k => win(k, { from: started, days: 2.5, fee: 100 * 2.5 / 30, startKind: 'start-date' }))
    sub.accountShare = null
    stub({ subscriptions: [sub], rows: [] })
    const wrapper = await mountPanel()
    try {
      expect(await feesFor(wrapper, '7d')).toEqual({ row: ['Ollama Cloud · no usage', '$8.33'], total: '$8.33', combined: '$8.33' })
      expect(await feesFor(wrapper, '30d')).toEqual({ row: ['Ollama Cloud · no usage', '$8.33'], total: '$8.33', combined: '$8.33' })
      expect(await feesFor(wrapper, 'All')).toEqual({ row: ['Ollama Cloud · no usage', '$8.33'], total: '$8.33', combined: '$8.33' })
    }
    finally {
      wrapper.unmount()
    }
  })

  it('judges All not worth it before any turn, with no zero-day span', async () => {
    const sub = worthIt()
    sub.startedAt = null
    sub.firstTurnAt = null
    sub.windows = [win('7d', {}), win('30d', {}),
      win('all', { from: '2026-12-22T12:00:00Z', days: 0, fee: 0, startKind: 'none' })]
    sub.accountShare = null
    stub({ subscriptions: [sub], rows: [] })
    const wrapper = await mountPanel()
    try {
      expect(verdict(wrapper, 'all').label).toBe('All time')
      expect(verdict(wrapper, 'all').state).toBe('Not worth it')
      const tip = await tipOf(wrapper.find('[data-testid="verdict-all"]').element as HTMLElement, 'verdict-tip-all')
      expect(tip).toContain('No turn has been recorded yet, so this window has no fee to weigh yet. No Ollama Cloud turns yet.')
      expect(tip).not.toContain('0 days')
    }
    finally {
      wrapper.unmount()
    }
  })

  it('bills every window from the reset when the reset cuts it', async () => {
    const resetAt = '2026-12-20T12:00:00Z'
    const sub = worthIt()
    sub.windows = (['7d', '30d', 'all'] as const).map(k => win(k, { from: resetAt, days: 2, fee: 100 * 2 / 30, startKind: 'reset' }))
    sub.accountShare = null
    stub({ subscriptions: [sub], rows: [], resetAt })
    const wrapper = await mountPanel()
    try {
      expect(wrapper.find('[data-testid="cost-reset-at"]').exists()).toBe(true)
      expect(await feesFor(wrapper, '7d')).toEqual({ row: ['Ollama Cloud · no usage', '$6.67'], total: '$6.67', combined: '$6.67' })
      expect(verdict(wrapper, '7d').label).toBe('Last 7 days · since Dec 20')
      expect(await feesFor(wrapper, '30d')).toEqual({ row: ['Ollama Cloud · no usage', '$6.67'], total: '$6.67', combined: '$6.67' })
      expect(await feesFor(wrapper, 'All')).toEqual({ row: ['Ollama Cloud · no usage', '$6.67'], total: '$6.67', combined: '$6.67' })
      expect(verdict(wrapper, 'all').label).toBe('All · since Dec 20')
    }
    finally {
      wrapper.unmount()
    }
  })

  // eslint-disable-next-line @typescript-eslint/no-explicit-any -- Reason: mountSuspended returns a proxy wrapper.
  function pressed(wrapper: any) {
    return {
      'start-date': wrapper.find('[data-testid="measure-from-start-date"]').attributes('aria-pressed'),
      'reset': wrapper.find('[data-testid="measure-from-reset"]').attributes('aria-pressed'),
    }
  }

  const RESET_AT = '2026-12-16T12:00:00Z'
  const CUT_AT_THE_RESET = (['7d', '30d', 'all'] as const).map(k => win(k, { from: RESET_AT, days: 6, fee: 20,
    startKind: 'reset', turns: 300, tokens: 600 * M, cached: 560 * M, value: 12 }))

  it('measures the verdicts from the start date once chosen, and refreshes them, leaving the fees the tables bill', async () => {
    let measureFrom: MeasureFrom = 'reset'
    let costReads = 0
    const posted: { key: string, value: string }[] = []
    stub({
      subscriptions: () => {
        costReads++
        const sub = worthIt()
        sub.windows = CUT_AT_THE_RESET
        sub.measureFrom = measureFrom
        sub.verdictWindows = measureFrom === 'start-date' ? worthIt().windows : null
        return [sub]
      },
      resetAt: RESET_AT,
      config: (body) => {
        posted.push(body)
        measureFrom = body.value as MeasureFrom
        return null
      },
    })
    const wrapper = await mountPanel()
    try {
      const group = wrapper.find('[data-testid="measure-from"]')
      expect([group.attributes('role'), wrapper.find(`#${group.attributes('aria-labelledby')}`).text()])
        .toEqual(['group', 'Measure from'])
      expect(group.findAll('button').map(b => b.text())).toEqual(['Your start date', 'The last reset'])
      expect(pressed(wrapper)).toEqual({ 'start-date': 'false', 'reset': 'true' })
      expect(verdict(wrapper, 'all')).toEqual({ label: 'All · since Dec 16', state: 'Not worth it', figures: '0.60× · −$8.00', amounts: '$12.00 vs $20.00' })
      expect(await tipOf(wrapper.find('[data-testid="verdict-30d"]').element as HTMLElement, 'verdict-tip-30d'))
        .not.toContain('still count from the last reset')
      const tableTotal = wrapper.find('[data-testid="subscription-table"] tfoot').findAll('td').at(-1)!.text()
      const combined = wrapper.find('[data-testid="combined-total"]').findAll('td').at(-1)!.text()
      const reads = costReads

      await wrapper.find('[data-testid="measure-from-start-date"]').trigger('click')
      await until(() => verdict(wrapper, 'all').label === 'All · since Mar 17')

      expect(posted).toEqual([{ key: 'provider.ollama-cloud.subscriptionMeasureFrom', value: 'start-date' }])
      expect(costReads).toBe(reads + 1)
      expect(pressed(wrapper)).toEqual({ 'start-date': 'true', 'reset': 'false' })
      expect(verdict(wrapper, '30d')).toEqual({ label: 'Last 30 days', state: 'Worth it', figures: '1.40× · +$39.73', amounts: '$139.73 vs $100.00' })
      expect(verdict(wrapper, 'all')).toEqual({ label: 'All · since Mar 17', state: 'Worth it', figures: '1.30× · +$279.07', amounts: '$1,212.40 vs $933.33' })
      expect(await tipOf(wrapper.find('[data-testid="verdict-30d"]').element as HTMLElement, 'verdict-tip-30d'))
        .toContain(`The figures and tables below still count from the last reset, ${formatDateTime(RESET_AT)}.`)
      expect(wrapper.find('[data-testid="subscription-fee"]').text()).toBe('$20.00')
      expect(wrapper.find('[data-testid="subscription-table"] tfoot').findAll('td').at(-1)!.text()).toBe(tableTotal)
      expect(wrapper.find('[data-testid="combined-total"]').findAll('td').at(-1)!.text()).toBe(combined)
    }
    finally {
      wrapper.unmount()
    }
  })

  it('says why the server refused a choice, keeps the one in force and reads nothing again', async () => {
    const refusal = 'provider.ollama-cloud.subscriptionMeasureFrom must be \'reset\' or \'start-date\'.'
    let costReads = 0
    stub({
      subscriptions: () => {
        costReads++
        return [worthIt()]
      },
      config: () => refusal,
    })
    const wrapper = await mountPanel()
    try {
      const reads = costReads
      await wrapper.find('[data-testid="measure-from-start-date"]').trigger('click')
      await until(() => wrapper.find('[data-testid="measure-from-error"]').exists())

      expect(wrapper.find('[data-testid="measure-from-error"]').text()).toBe(refusal)
      expect(pressed(wrapper)).toEqual({ 'start-date': 'false', 'reset': 'true' })
      expect(costReads).toBe(reads)
    }
    finally {
      wrapper.unmount()
    }
  })

  it('offers no choice without a start date, measuring from the reset whatever was stored, nor without a fee', async () => {
    const noStart = worthIt()
    noStart.startedAt = null
    noStart.measureFrom = 'start-date'
    noStart.windows = CUT_AT_THE_RESET
    stub({ subscriptions: [noStart], resetAt: RESET_AT })
    const unstarted = await mountPanel()
    try {
      expect(unstarted.find('[data-testid="measure-from"]').exists()).toBe(false)
      expect(verdict(unstarted, 'all').label).toBe('All · since Dec 16')
    }
    finally {
      unstarted.unmount()
    }

    clearNuxtData()
    const noFee = worthIt()
    noFee.monthlyUsd = 0
    noFee.windows = noFee.windows.map(w => ({ ...w, fee: 0 }))
    stub({ subscriptions: [noFee], providers: [{ name: 'ollama-cloud', monthly: 0 }] })
    const unpaid = await mountPanel()
    try {
      expect(unpaid.find('[data-testid="no-fee-note"]').exists()).toBe(true)
      expect(unpaid.find('[data-testid="measure-from"]').exists()).toBe(false)
    }
    finally {
      unpaid.unmount()
    }
  })

  it('shows what the server measures from once its figures arrive after a save, even when they disagree', async () => {
    let costReads = 0
    stub({
      subscriptions: () => {
        costReads++
        return [worthIt()]
      },
      config: () => null,
    })
    const wrapper = await mountPanel()
    try {
      const reads = costReads
      await wrapper.find('[data-testid="measure-from-start-date"]').trigger('click')
      await until(() => costReads === reads + 1)
      await flushPromises()

      expect(pressed(wrapper)).toEqual({ 'start-date': 'false', 'reset': 'true' })
      expect(verdict(wrapper, 'all').label).toBe('All · since Mar 17')
    }
    finally {
      wrapper.unmount()
    }
  })

  /** Ollama's credit-plan reading, taken five days into the period that began Dec 17. */
  const READ_FIVE_DAYS_IN = { ...CREDIT_PLAN, fetchedAt: '2026-12-22T12:00:00Z' }

  // eslint-disable-next-line @typescript-eslint/no-explicit-any -- Reason: mountSuspended returns a proxy wrapper.
  async function billingRow(wrapper: any) {
    await until(() => wrapper.find('[data-testid="verdict-period"]').exists())
    const row = verdict(wrapper, 'period')
    return { ...row, amounts: squash(row.amounts) }
  }

  it('weighs the credit Ollama counts as spent this period against the fee so far, as the whole account\'s figure', async () => {
    stub({ subscriptions: [worthIt()], plan: READ_FIVE_DAYS_IN })
    const wrapper = await mountPanel()
    try {
      expect(await billingRow(wrapper)).toEqual({ label: 'Billing period · 5 of 31 days', state: 'Worth it',
        figures: '1.91× · +$15.13', amounts: '$31.80 spent vs $16.67 fee so far' })
      expect(wrapper.find('[data-testid="verdict-period"] [data-testid="scope-chip-account"]').text()).toBe('Whole account')
      expect(await tipOf(wrapper.find('[data-testid="verdict-period"]').element as HTMLElement, 'verdict-tip-period')).toBe(
        'Billing period · 5 of 31 days: Worth it Credit spent $31.80 Fee so far $16.67 Ratio · net 1.91× · +$15.13 '
        + 'Dec 17, 2026 – Jan 17, 2027, 5 days so far; the fee so far is $100.00/mo × 5 ÷ 30. '
        + 'Credit spent is Ollama\'s own count of the plan\'s included credit used this period, $31.80 of $300.00, for the '
        + 'whole account: every key and device, use outside JClaw included. It is Ollama\'s own count, not an estimate, so '
        + 'this verdict is never Can\'t tell.')
    }
    finally {
      wrapper.unmount()
    }
  })

  it('counts the billing period\'s days with no end when the reading gives none', async () => {
    stub({ subscriptions: [worthIt()],
      plan: { ...READ_FIVE_DAYS_IN, credit: { ...CREDIT_PLAN.credit, periodUntil: null } } })
    const wrapper = await mountPanel()
    try {
      expect((await billingRow(wrapper)).label).toBe('Billing period · 5 days')
      expect(await tipOf(wrapper.find('[data-testid="verdict-period"]').element as HTMLElement, 'verdict-tip-period'))
        .toContain('Since Dec 17, 2026, 5 days so far; the fee so far is $100.00/mo × 5 ÷ 30.')
    }
    finally {
      wrapper.unmount()
    }
  })

  it('shows no billing-period row on a session and weekly plan, without a reading, without a fee or with no allowance', async () => {
    const unpaid = worthIt()
    unpaid.monthlyUsd = 0
    unpaid.windows = unpaid.windows.map(w => ({ ...w, fee: 0 }))
    const cases: { sub: SubscriptionValue, monthly: number, plan: object | null, label: string }[] = [
      { sub: worthIt(), monthly: 100, plan: SESSION_PLAN, label: 'Session and weekly plan · $100.00/mo' },
      { sub: worthIt(), monthly: 100, plan: null, label: '$100.00/mo' },
      { sub: unpaid, monthly: 0, plan: READ_FIVE_DAYS_IN, label: 'Credit plan · no monthly fee set' },
      { sub: worthIt(), monthly: 100, label: 'Credit plan · $100.00/mo',
        plan: { ...READ_FIVE_DAYS_IN, credit: { ...CREDIT_PLAN.credit, allowanceUsd: 0, includedUsd: 0 } } },
    ]
    for (const c of cases) {
      clearNuxtData()
      stub({ subscriptions: [c.sub], providers: [{ name: 'ollama-cloud', monthly: c.monthly }], plan: c.plan })
      const wrapper = await mountPanel()
      try {
        await until(() => wrapper.find('[data-testid="subscription-plan"]').text() === c.label)
        await flushPromises()
        expect(wrapper.find('[data-testid="verdict-period"]').exists()).toBe(false)
      }
      finally {
        wrapper.unmount()
      }
    }
  })

  /** The live reading of 2026-12-22: charged in dollars from 03:00Z, five days into a period that began Dec 17, 11:15:41Z. */
  const CHARGED_LATE = {
    ...CREDIT_PLAN,
    credit: { ...CREDIT_PLAN.credit, includedUsd: 291.95683, periodFrom: '2026-12-17T11:15:41Z', periodUntil: '2027-01-17T11:15:41Z' },
    creditChargedFrom: '2026-12-22T03:00:00Z',
    fetchedAt: '2026-12-22T14:16:20Z',
  }

  function chargedLate(): SubscriptionValue {
    const sub = worthIt()
    sub.accountShare = { from: '2026-12-22T03:00:00Z', value: 3.42, unpricedTokens: 0, turns: 12, calls: 0, searches: 0, unpricedSearches: 0, outOfTurnFrom: null, byModel: null, history: 'present' }
    return sub
  }

  // 03:00 UTC on 22 Dec is 11 am in Kuala Lumpur and 10 pm the day before in New York: one browser zone cannot show both.
  // The server sends a zone Intl refuses, such as UTC+8, GMT+08:00 or UT, as +08:00 or UTC (JF-1449).
  it.each([
    ['Asia/Kuala_Lumpur', '22 Dec 2026 · 11 am'],
    ['America/New_York', '21 Dec 2026 · 10 pm'],
    ['+08:00', '22 Dec 2026 · 11 am'],
    ['-05:30', '21 Dec 2026 · 9:30 pm'],
    ['UTC', '22 Dec 2026 · 3 am'],
  ])('counts the fee from when Ollama began charging, named in the zone Settings sets (%s) (JF-1390)', async (zone, at) => {
    stub({ subscriptions: [chargedLate()], plan: CHARGED_LATE, timezone: zone })
    const wrapper = await mountPanel()
    try {
      expect(await billingRow(wrapper)).toEqual({ label: 'Billing period · 5.1 of 31 days', state: 'Worth it',
        figures: '5.14× · +$6.48', amounts: `$8.04 spent vs $1.57 fee since charging began ${at}` })
      expect(await tipOf(wrapper.find('[data-testid="verdict-period"]').element as HTMLElement, 'verdict-tip-period')).toBe(
        'Billing period · 5.1 of 31 days: Worth it Credit spent $8.04 Fee since charging began $1.57 '
        + 'Ratio · net 5.14× · +$6.48 '
        + `Dec 17, 2026 – Jan 17, 2027, 5.1 days so far. Ollama began charging this account in dollars on ${at}, `
        + 'so the fee counts from then: $100.00/mo × 0.47 ÷ 30. '
        + 'Credit spent is Ollama\'s own count of the plan\'s included credit used this period, $8.04 of $300.00, for the '
        + 'whole account: every key and device, use outside JClaw included. It is Ollama\'s own count, not an estimate, so '
        + 'this verdict is never Can\'t tell.')
    }
    finally {
      wrapper.unmount()
    }
  })

  it('reads as before when Ollama charged from the period\'s start or no moment is known (JF-1390)', async () => {
    for (const creditChargedFrom of [null, CREDIT_PLAN.credit.periodFrom]) {
      clearNuxtData()
      stub({ subscriptions: [worthIt()], plan: { ...READ_FIVE_DAYS_IN, creditChargedFrom }, timezone: 'Asia/Kuala_Lumpur' })
      const wrapper = await mountPanel()
      try {
        expect(await billingRow(wrapper), String(creditChargedFrom)).toEqual({ label: 'Billing period · 5 of 31 days',
          state: 'Worth it', figures: '1.91× · +$15.13', amounts: '$31.80 spent vs $16.67 fee so far' })
        expect(await tipOf(wrapper.find('[data-testid="verdict-period"]').element as HTMLElement, 'verdict-tip-period')).toBe(
          'Billing period · 5 of 31 days: Worth it Credit spent $31.80 Fee so far $16.67 Ratio · net 1.91× · +$15.13 '
          + 'Dec 17, 2026 – Jan 17, 2027, 5 days so far; the fee so far is $100.00/mo × 5 ÷ 30. '
          + 'Credit spent is Ollama\'s own count of the plan\'s included credit used this period, $31.80 of $300.00, for the '
          + 'whole account: every key and device, use outside JClaw included. It is Ollama\'s own count, not an estimate, so '
          + 'this verdict is never Can\'t tell.')
      }
      finally {
        wrapper.unmount()
      }
    }
  })
})

/**
 * JF-1400: every subscription is a tile. Clicking a tile filters the tables as before; a tile with published rates shows
 * its card's three verdicts and has a toggle that opens the card under the tiles, one card at a time, none at first.
 */
describe('Chat Cost — subscription tiles and their cards (JF-1400)', () => {
  beforeEach(() => {
    clearNuxtData()
    localStorage.clear()
  })

  const fee20 = (key: '7d' | '30d' | 'all') => 20 * (key === '7d' ? 7 : key === '30d' ? 30 : 280) / 30
  function secondPlan(): SubscriptionValue {
    const planModel = (tokens: number, value: number) => model({ modelId: 'plan-model', tokens, cached: 0, value })
    return {
      provider: 'second-plan', monthlyUsd: 20, startedAt: '2026-03-17', firstTurnAt: '2026-04-02T12:00:00Z',
      ratesFetchedAt: '2026-12-22T12:00:00Z',
      windows: [
        win('7d', { fee: fee20('7d'), turns: 5, tokens: M, value: 2, models: [planModel(M, 2)] }),
        win('30d', { fee: fee20('30d'), turns: 40, tokens: 9 * M, value: 25, models: [planModel(9 * M, 25)] }),
        win('all', { fee: fee20('all'), turns: 90, tokens: 30 * M, value: 30, unpricedTokens: 4 * M, unpricedModels: ['odd-model'],
          models: [planModel(26 * M, 30)] }),
      ],
      measureFrom: 'reset', verdictWindows: null, accountShare: null,
    }
  }
  function unrated(): SubscriptionValue {
    return {
      provider: 'custom-compat', monthlyUsd: 20, startedAt: null, firstTurnAt: null, ratesFetchedAt: null,
      windows: (['7d', '30d', 'all'] as const).map(k => win(k, { value: null, fee: fee20(k) })),
      measureFrom: 'reset', verdictWindows: null, accountShare: null,
    }
  }
  function stubThree() {
    stub({
      subscriptions: [worthIt(), secondPlan(), unrated()],
      providers: [{ name: 'ollama-cloud', monthly: 100 }, { name: 'second-plan', monthly: 20 }, { name: 'custom-compat', monthly: 20 }],
      rows: [
        { agentId: 1, channelType: 'web', modelId: 'kimi-k3.1-pro' },
        { agentId: 2, channelType: 'web', modelId: 'plan-model', provider: 'second-plan' },
      ],
    })
  }

  // eslint-disable-next-line @typescript-eslint/no-explicit-any -- Reason: mountSuspended returns a proxy wrapper.
  const tile = (wrapper: any, name: string) => wrapper.find(`[data-testid="subscription-provider-${name}"]`)
  // eslint-disable-next-line @typescript-eslint/no-explicit-any -- Reason: mountSuspended returns a proxy wrapper.
  const tileLines = (wrapper: any, name: string) => [...tile(wrapper, name).find(`[data-testid="subscription-filter-${name}"]`)
    .element.children].map(line => squash(line.textContent))
  // eslint-disable-next-line @typescript-eslint/no-explicit-any -- Reason: mountSuspended returns a proxy wrapper.
  const toggleOf = (wrapper: any, name: string) => wrapper.find(`[data-testid="subscription-details-toggle-${name}"]`)
  // eslint-disable-next-line @typescript-eslint/no-explicit-any -- Reason: mountSuspended returns a proxy wrapper.
  const total = (wrapper: any) => wrapper.find('[data-testid="subscription-table"] tfoot').findAll('td').at(-1)!.text()

  it('shows each tile\'s plan and no verdict, which only its card shows, and today\'s figures without rates', async () => {
    stubThree()
    const wrapper = await mountPanel({ open: false })
    try {
      await until(() => tile(wrapper, 'ollama-cloud').find('[data-testid="subscription-tile-plan-ollama-cloud"]').text().startsWith('Credit'))
      expect(tileLines(wrapper, 'ollama-cloud'))
        .toEqual(['Ollama Cloud', 'Credit plan · $100.00/mo', '80% of the account\'s spend this billing period'])
      expect(tileLines(wrapper, 'second-plan')).toEqual(['second-plan', '$20.00/mo'])
      expect(tile(wrapper, 'custom-compat').find('[data-testid="subscription-filter-custom-compat"]').findAll('span')
        .map((s: { text: () => string }) => s.text())).toEqual(['custom-compat', '$20'])

      await wrapper.findAll('button').find((b: { text: () => string }) => b.text() === '7d')!.trigger('click')
      await flushPromises()
      expect(total(wrapper)).toBe('$32.67')
      expect(tileLines(wrapper, 'ollama-cloud'))
        .toEqual(['Ollama Cloud', 'Credit plan · $100.00/mo', '80% of the account\'s spend this billing period'])
      expect(tileLines(wrapper, 'second-plan')).toEqual(['second-plan', '$20.00/mo'])
    }
    finally {
      wrapper.unmount()
    }
  })

  it('starts with every tile closed and no card, with one subscription as with three', async () => {
    stub({ subscriptions: [worthIt()] })
    const one = await mountPanel({ open: false })
    try {
      await flushPromises()
      expect(toggleOf(one, 'ollama-cloud').attributes('aria-expanded')).toBe('false')
      expect(one.find('[data-testid="subscription-detail"]').exists()).toBe(false)
      expect(one.find('[data-testid="subscription-card-ollama-cloud"]').exists()).toBe(false)
    }
    finally {
      one.unmount()
    }

    clearNuxtData()
    stubThree()
    const three = await mountPanel({ open: false })
    try {
      await flushPromises()
      expect(['ollama-cloud', 'second-plan'].map(n => toggleOf(three, n).attributes('aria-expanded'))).toEqual(['false', 'false'])
      expect(three.find('[data-testid="subscription-detail"]').exists()).toBe(false)
    }
    finally {
      three.unmount()
    }
  })

  it('opens a card with its tile\'s toggle under the tiles, one at a time, and closes it again; a tile without rates has none', async () => {
    stubThree()
    const wrapper = await mountPanel({ open: false })
    try {
      const ollama = toggleOf(wrapper, 'ollama-cloud')
      expect([ollama.element.tagName, ollama.attributes('aria-label'), ollama.attributes('aria-controls')])
        .toEqual(['BUTTON', 'Show Ollama Cloud details', 'subscription-detail-ollama-cloud'])
      expect(toggleOf(wrapper, 'custom-compat').exists()).toBe(false)

      await ollama.trigger('click')
      await until(() => wrapper.find('[data-testid="subscription-card-ollama-cloud"]').exists())
      expect(toggleOf(wrapper, 'ollama-cloud').attributes('aria-expanded')).toBe('true')
      expect(document.getElementById('subscription-detail-ollama-cloud')!
        .querySelector('[data-testid="subscription-card-ollama-cloud"]')).not.toBeNull()
      expect(wrapper.find('[data-testid="subscription-card-ollama-cloud"]').text()).not.toContain('Show only')

      await toggleOf(wrapper, 'second-plan').trigger('click')
      await until(() => wrapper.find('[data-testid="subscription-card-second-plan"]').exists())
      expect(['ollama-cloud', 'second-plan'].map(n => toggleOf(wrapper, n).attributes('aria-expanded'))).toEqual(['false', 'true'])
      expect(wrapper.find('[data-testid="subscription-card-ollama-cloud"]').exists()).toBe(false)
      expect(document.getElementById('subscription-detail-second-plan')!
        .querySelector('[data-testid="subscription-card-second-plan"]')).not.toBeNull()

      await toggleOf(wrapper, 'second-plan').trigger('click')
      await flushPromises()
      expect(toggleOf(wrapper, 'second-plan').attributes('aria-expanded')).toBe('false')
      expect(wrapper.find('[data-testid="subscription-detail"]').exists()).toBe(false)
    }
    finally {
      wrapper.unmount()
    }
  })

  it('filters by the tile\'s body without opening or closing a card, and opens a card without filtering', async () => {
    stubThree()
    const wrapper = await mountPanel({ open: false })
    try {
      const filter = (name: string) => wrapper.find(`[data-testid="subscription-filter-${name}"]`)
      expect(total(wrapper)).toBe('$140')

      await toggleOf(wrapper, 'ollama-cloud').trigger('click')
      await until(() => wrapper.find('[data-testid="subscription-card-ollama-cloud"]').exists())
      expect(['ollama-cloud', 'second-plan'].map(n => filter(n).attributes('aria-pressed'))).toEqual(['false', 'false'])
      expect(total(wrapper)).toBe('$140')

      await filter('second-plan').trigger('click')
      await flushPromises()
      expect(filter('second-plan').attributes('aria-pressed')).toBe('true')
      expect(total(wrapper)).toBe('$20')
      expect(['ollama-cloud', 'second-plan'].map(n => toggleOf(wrapper, n).attributes('aria-expanded'))).toEqual(['true', 'false'])
      expect(wrapper.find('[data-testid="subscription-card-ollama-cloud"]').exists()).toBe(true)

      await filter('second-plan').trigger('click')
      await flushPromises()
      expect(filter('second-plan').attributes('aria-pressed')).toBe('false')
      expect(total(wrapper)).toBe('$140')
      expect(toggleOf(wrapper, 'ollama-cloud').attributes('aria-expanded')).toBe('true')
    }
    finally {
      wrapper.unmount()
    }
  })

  it('opens the saved card again after a remount, and nothing for a provider no longer configured', async () => {
    stubThree()
    const first = await mountPanel({ open: false })
    try {
      await toggleOf(first, 'second-plan').trigger('click')
      await until(() => first.find('[data-testid="subscription-card-second-plan"]').exists())
    }
    finally {
      first.unmount()
    }

    clearNuxtData()
    stubThree()
    const again = await mountPanel({ open: false })
    try {
      await until(() => again.find('[data-testid="subscription-card-second-plan"]').exists())
      expect(toggleOf(again, 'second-plan').attributes('aria-expanded')).toBe('true')
    }
    finally {
      again.unmount()
    }

    clearNuxtData()
    stub({ subscriptions: [worthIt()] })
    const gone = await mountPanel({ open: false })
    try {
      const saved = () => JSON.parse(localStorage.getItem('jclaw:chat-cost:settings') ?? '{}') as { openSubscription?: string | null }
      await until(() => saved().openSubscription === null)
      expect(gone.find('[data-testid="subscription-detail"]').exists()).toBe(false)
      expect(toggleOf(gone, 'ollama-cloud').attributes('aria-expanded')).toBe('false')
    }
    finally {
      gone.unmount()
    }
  })
})

/**
 * JF-1428: this instance's share of what Ollama counts for the whole account, over the span Ollama's count covers, as
 * mockup M7 draws it. Built on the live reading of 2026-12-22: Ollama counted $8.04 since charging began at 03:00Z.
 */
describe('Chat Cost — this instance and the whole account (JF-1428)', () => {
  beforeEach(() => {
    clearNuxtData()
    localStorage.clear()
  })

  const CHARGED_FROM = '2026-12-22T03:00:00Z'
  const LIVE_READING = {
    ...CREDIT_PLAN,
    credit: { ...CREDIT_PLAN.credit, includedUsd: 291.95683, periodFrom: '2026-12-17T11:15:41Z', periodUntil: '2027-01-17T11:15:41Z' },
    creditChargedFrom: CHARGED_FROM,
    fetchedAt: '2026-12-22T14:16:20Z',
  }

  function live(): SubscriptionValue {
    const sub = worthIt()
    sub.accountShare = { from: CHARGED_FROM, value: 3.42, unpricedTokens: 0, turns: 12, calls: 3, searches: 9,
      unpricedSearches: 0, outOfTurnFrom: '2026-12-22T06:30:00Z', byModel: {
        from: CHARGED_FROM, to: '2026-12-22T14:16:20Z', models: [
          { model: 'kimi-k3.1-pro', value: 2.78, unpricedTokens: 0, accountUsd: 4.20 },
          { model: 'glm-5.3-flash', value: 0, unpricedTokens: 0, accountUsd: 1.75 },
          { model: 'deepseek-v4.1-flash:1214', value: 0.64, unpricedTokens: 0, accountUsd: 1.56 },
          { model: 'web_search', value: 0.09, unpricedTokens: 0, accountUsd: 0.52 },
          { model: 'minimax-m3.5', value: null, unpricedTokens: 1000, accountUsd: null },
        ] }, history: 'present' }
    return sub
  }

  // eslint-disable-next-line @typescript-eslint/no-explicit-any -- Reason: mountSuspended returns a proxy wrapper.
  const section = (wrapper: any) => wrapper.find('[data-testid="subscription-card-ollama-cloud"] [data-testid="account-share"]')
  // eslint-disable-next-line @typescript-eslint/no-explicit-any -- Reason: mountSuspended returns a proxy wrapper.
  const cells = (table: any) => table.findAll('tr').map((r: any) => r.findAll('th, td').map((c: any) => squash(c.text())))
  const parts = (el: Element) => [...el.children].map(c => squash(c.textContent)).filter(t => t !== '')
  // eslint-disable-next-line @typescript-eslint/no-explicit-any -- Reason: mountSuspended returns a proxy wrapper.
  const legend = (s: any) => [
    parts(s.find('[data-testid="account-share-instance"] > span').element),
    parts(s.find('[data-testid="account-share-rest"]').element),
    parts(s.find('[data-testid="account-share-account"]').element),
  ]
  // eslint-disable-next-line @typescript-eslint/no-explicit-any -- Reason: mountSuspended returns a proxy wrapper.
  const el = (s: any, testid: string) => s.find(`[data-testid="${testid}"]`).element as HTMLElement

  it('shows this instance\'s share of the account since charging began, split by model, marking only the whole account\'s blocks', async () => {
    stub({ subscriptions: [live()], plan: LIVE_READING, timezone: 'Asia/Kuala_Lumpur' })
    const wrapper = await mountPanel()
    try {
      await until(() => section(wrapper).exists())
      const s = section(wrapper)
      expect(s.find('[data-testid="account-share-span"]').text()).toBe('Since charging began · 22 Dec 2026 · 11 am · 11.3 hours')
      expect(s.find('[data-testid="account-share-figure"]').text()).toBe('43%')
      expect(s.find('[data-testid="account-share-caption"]').text()).toBe('of the account\'s spend')
      expect(await tipOf(el(s, 'account-share-about-trigger'), 'account-share-about')).toBe('This instance: JClaw\'s own '
        + 'turns, calls and searches, at Ollama\'s rates. Rest of the account: the difference, other keys and any use this '
        + 'instance did not price. Whole account: Ollama\'s own count for every key.')
      expect(s.find('[data-testid="share-bar"]').attributes('aria-label'))
        .toBe('This instance 43%, $3.42; rest of the account 57%, $4.62')
      expect(legend(s)).toEqual([
        ['This instance', '$3.42', '· 2.18×'],
        ['Rest of the account', '$4.62'],
        ['Whole account', '$8.04', '· 5.14×'],
      ])
      expect(squash(s.find('[data-testid="account-share-fee-trigger"]').text())).toBe('Fee $1.57')
      expect(await tipOf(el(s, 'account-share-fee-trigger'), 'account-share-fee-tip'))
        .toBe('What the $100.00 monthly fee comes to over the span. Each × below is a spend ÷ this fee.')
      // The account has spent more than the fee, so the bar fills the track and the fee's tick falls inside it.
      expect(s.find('[data-testid="account-share-short-of-fee"]').exists()).toBe(false)
      expect(s.find('[data-testid="account-share-fee-tick"]').attributes('style')).toMatch(/^left: calc\(19\.\d+% - 1px\);$/)
      expect(s.find('[data-testid="account-share-counts"]').text()).toBe('12 turns · 3 calls · 9 searches')
      expect(await tipOf(el(s, 'account-share-counted-trigger'), 'account-share-counted-tip')).toBe('Its turns, the model '
        + 'calls no turn records (a summary, a conversation\'s topics, the Chrome bridge\'s finder, memory capture) and its '
        + 'Ollama web searches. JClaw began recording those calls and searches on 22 Dec 2026 · 2:30 pm, so none before then '
        + 'is counted.')

      expect(s.find('[data-testid="account-share-rows-from"]').exists()).toBe(false)
      expect(cells(s.find('[data-testid="account-share-models"]'))).toEqual([
        ['Model', 'Share', 'This instance', 'Whole account'],
        ['kimi-k3.1-pro', '66%', '$2.78', '$4.20'],
        ['glm-5.3-flash', '0%', '$0.00', '$1.75'],
        ['deepseek-v4.1-flash:1214', '41%', '$0.64', '$1.56'],
        ['web_search', '17%', '$0.09', '$0.52'],
        ['minimax-m3.5', '—', '—', '—'],
      ])
      const glm = s.find('[data-testid="account-share-model-glm-5.3-flash"]')
      expect([glm.find('[data-testid="share-bar-instance"]').exists(), glm.find('[data-testid="share-bar-rest"]').exists()])
        .toEqual([false, true])
      expect(await textTipOf(el(s, 'account-share-unpriced-minimax-m3.5'))).toBe('No price: Ollama\'s rates do not list it.')
      expect(await textTipOf(el(s, 'account-share-uncharged-minimax-m3.5'))).toBe('No charge for it in Ollama\'s history.')
      expect(s.find('[data-testid="account-share-unpriced-kimi-k3.1-pro"]').exists()).toBe(false)

      const card = wrapper.find('[data-testid="subscription-card-ollama-cloud"]')
      expect(card.findAll('h4').map(h => squash(h.text())))
        .toEqual(['This instance and the whole account', 'By model', 'Money\'s worth About the rates', 'Last 30 days',
          'By model, at Ollama\'s rates'])
      expect(card.findAll('[data-testid="scope-chip-account"]').map(c => c.text())).toEqual(['Whole account', 'Whole account'])

      expect([...wrapper.find('[data-testid="subscription-filter-ollama-cloud"]').element.children].map(line => squash(line.textContent)))
        .toEqual(['Ollama Cloud', 'Credit plan · $100.00/mo'])

      expect(squash(wrapper.find('[data-testid="subscription-table-scope"]').text())).toBe('Turns since Nov 22, 2026')
      const header = wrapper.find('[data-testid="subscription-table"] thead').findAll('th').map(th => squash(th.text()))
      expect(header.at(-1)).toBe('Fee share')
      expect(wrapper.find('button[aria-label="Fee share column information"]').exists()).toBe(true)
    }
    finally {
      wrapper.unmount()
    }
  })

  it('shows no share, never 0%, while Ollama counts no spend for the account', async () => {
    stub({ subscriptions: [worthIt()], plan: { ...CREDIT_PLAN, credit: { ...CREDIT_PLAN.credit, includedUsd: 300 } },
      timezone: 'Asia/Kuala_Lumpur' })
    const wrapper = await mountPanel()
    try {
      await until(() => section(wrapper).exists())
      const s = section(wrapper)
      expect(s.find('[data-testid="account-share-span"]').text()).toBe('This billing period · 17 Dec 2026 · 8 pm · 4.9 days')
      expect(s.find('[data-testid="account-share-figure"]').text()).toBe('—')
      expect(s.find('[data-testid="account-share-caption"]').text()).toBe('no share yet')
      expect(squash(s.find('[data-testid="account-share-none"]').text()))
        .toBe('Ollama counts no spend for the account since 17 Dec 2026 · 8 pm, so there is no share to show.')
      expect(s.find('[data-testid="share-bar"]').findAll('span')).toHaveLength(0)
      expect(s.find('[data-testid="account-share-chart"]').exists()).toBe(false)
      expect(s.find('[data-testid="account-share-legend"]').exists()).toBe(false)
      expect(s.find('[data-testid="account-share-about-trigger"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="subscription-tile-share-ollama-cloud"]').exists()).toBe(false)
    }
    finally {
      wrapper.unmount()
    }
  })

  it('marks a floor while some of this instance\'s searches have no price, and says one search when there is one', async () => {
    const sub = worthIt()
    sub.accountShare = { ...sub.accountShare!, calls: 1, searches: 1, unpricedSearches: 1 }
    stub({ subscriptions: [sub] })
    const wrapper = await mountPanel()
    try {
      await until(() => section(wrapper).exists())
      const s = section(wrapper)
      expect(s.find('[data-testid="account-share-figure"]').text()).toBe('≥ 80%')
      expect(await tipOf(el(s, 'account-share-about-trigger'), 'account-share-about')).toBe('This instance: JClaw\'s own '
        + 'turns, calls and searches, at Ollama\'s rates. Rest of the account: the difference, other keys and any use this '
        + 'instance did not price. Whole account: Ollama\'s own count for every key. This instance\'s web search has no '
        + 'price yet: Ollama\'s history shows no charged search to price it by, so its spend and its share are at least '
        + 'these.')
      expect(s.find('[data-testid="account-share-counts"]').text()).toBe('120 turns · 1 call · 1 search')
    }
    finally {
      wrapper.unmount()
    }
  })

  // JF-1460: the server answers without waiting on Ollama, so its first answer after a restart can come before the history.
  it('shows a placeholder for the share, its bar and the rows by model while Ollama\'s history is read, never a floor', async () => {
    const sub = worthIt()
    sub.accountShare = { ...sub.accountShare!, calls: 1, searches: 9, unpricedSearches: 9, history: 'pending' }
    stub({ subscriptions: [sub] })
    const wrapper = await mountPanel()
    try {
      await until(() => section(wrapper).exists())
      const s = section(wrapper)
      const span = s.find('[data-testid="account-share-span"]').text()
      expect(parts(s.element)).toEqual([`This instance and the whole account ${span}`, 'Reading Ollama\'s usage history…',
        'By model'])
      expect(s.attributes('aria-busy')).toBe('true')
      expect(s.find('[data-testid="account-share-pending"]').attributes('role')).toBe('status')
      expect(s.find('[data-testid="account-share-figure-pending"]').exists()).toBe(true)
      expect(s.find('[data-testid="share-bar"]').attributes('aria-hidden')).toBe('true')
      expect(s.find('[data-testid="share-bar"]').findAll('span')).toHaveLength(0)
      expect(s.find('[data-testid="account-share-models-pending"]').exists()).toBe(true)
      expect(['account-share-figure', 'account-share-legend', 'account-share-about-trigger', 'account-share-no-models',
        'account-share-models'].filter(id => s.find(`[data-testid="${id}"]`).exists())).toEqual([])
      // The share is 80%, above the tile's 75%: only a share that waits on nothing warns there.
      expect(wrapper.find('[data-testid="subscription-tile-share-ollama-cloud"]').exists()).toBe(false)
    }
    finally {
      wrapper.unmount()
    }
  })

  it('asks again 2 s after a pending answer, shows the exact share once the history lands, then leaves the cadence to the dashboard', async () => {
    let reads = 0
    stub({ subscriptions: () => {
      reads += 1
      const sub = worthIt()
      sub.accountShare = reads === 1
        ? { ...sub.accountShare!, searches: 9, unpricedSearches: 9, history: 'pending' }
        : { ...sub.accountShare!, value: 25.41, searches: 9, unpricedSearches: 0, history: 'present' }
      return [sub]
    } })
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    try {
      const wrapper = await mountPanel()
      try {
        await until(() => wrapper.find('[data-testid="account-share-pending"]').exists())
        expect(reads).toBe(1)

        vi.advanceTimersByTime(1999)
        await settle()
        expect(reads).toBe(1)

        vi.advanceTimersByTime(1)
        await until(() => wrapper.find('[data-testid="account-share-figure"]').exists())
        expect(reads).toBe(2)
        expect(section(wrapper).find('[data-testid="account-share-figure"]').text()).toBe('80%')
        expect(section(wrapper).find('[data-testid="account-share-pending"]').exists()).toBe(false)
        expect(section(wrapper).attributes('aria-busy')).toBeUndefined()

        vi.advanceTimersByTime(60_000)
        await settle()
        expect(reads).toBe(2)
      }
      finally {
        wrapper.unmount()
      }
    }
    finally {
      vi.useRealTimers()
    }
  })

  it('marks a floor for unpriced tokens, and shows 100% and a $0 rest while this instance\'s estimate is ahead', async () => {
    const unpriced = worthIt()
    unpriced.accountShare = { ...unpriced.accountShare!, unpricedTokens: 1_200_000 }
    stub({ subscriptions: [unpriced] })
    const floor = await mountPanel()
    try {
      await until(() => section(floor).exists())
      const s = section(floor)
      expect(s.find('[data-testid="account-share-figure"]').text()).toBe('≥ 80%')
      expect(legend(s)[0]).toEqual(['This instance', '≥ $25.30', '· ≥ 1.56×'])
      expect(await tipOf(el(s, 'account-share-about-trigger'), 'account-share-about')).toContain('Ollama\'s own count '
        + 'for every key. 1.2M of this instance\'s tokens have no published price, so its spend and its share are at least '
        + 'these.')
    }
    finally {
      floor.unmount()
    }

    clearNuxtData()
    const ahead = worthIt()
    ahead.accountShare = { ...ahead.accountShare!, value: 40 }
    stub({ subscriptions: [ahead] })
    const wrapper = await mountPanel()
    try {
      await until(() => section(wrapper).exists())
      const s = section(wrapper)
      expect(s.find('[data-testid="account-share-figure"]').text()).toBe('100%')
      expect(legend(s)[1]).toEqual(['Rest of the account', '$0.00'])
      expect(await tipOf(el(s, 'account-share-about-trigger'), 'account-share-about')).toContain('Ollama\'s own count '
        + 'for every key. This instance\'s estimate is $8.20 above Ollama\'s count, so the share shows 100% and the rest '
        + 'of the account $0.00 until the two agree.')
      expect(s.find('[data-testid="share-bar-rest"]').exists()).toBe(false)
    }
    finally {
      wrapper.unmount()
    }
  })

  it('names where the rows by model start when that is not where the share does, and says when there are none yet', async () => {
    const earlier = worthIt()
    earlier.accountShare = { ...earlier.accountShare!, byModel: { from: '2026-12-17T00:00:00Z', to: '2026-12-22T09:00:00Z',
      models: [{ model: 'kimi-k3.1-pro', value: 25.30, unpricedTokens: 0, accountUsd: 31.80 }] } }
    stub({ subscriptions: [earlier], timezone: 'Asia/Kuala_Lumpur' })
    const from = await mountPanel()
    try {
      await until(() => section(from).exists())
      expect(section(from).find('[data-testid="account-share-rows-from-at"]').text()).toBe('from 17 Dec 2026 · 8 am')
      expect(await textTipOf(el(section(from), 'account-share-rows-from-trigger')))
        .toBe('Ollama\'s history comes in days, so the rows start where its day starts.')
    }
    finally {
      from.unmount()
    }

    clearNuxtData()
    // Ollama's day buckets carry no dollars for the day charging began (seen live 2026-12-24), so the rows start after it.
    const later = worthIt()
    later.accountShare = { ...later.accountShare!, byModel: { from: '2026-12-18T00:00:00Z', to: '2026-12-22T09:00:00Z',
      models: [{ model: 'kimi-k3.1-pro', value: 20.10, unpricedTokens: 0, accountUsd: 26.00 }] } }
    stub({ subscriptions: [later], timezone: 'Asia/Kuala_Lumpur' })
    const after = await mountPanel()
    try {
      await until(() => section(after).exists())
      expect(section(after).find('[data-testid="account-share-rows-from-at"]').text()).toBe('from 18 Dec 2026 · 8 am')
      expect(await textTipOf(el(section(after), 'account-share-rows-from-trigger')))
        .toBe('Ollama\'s history by model has no dollar figures before then.')
    }
    finally {
      after.unmount()
    }

    clearNuxtData()
    stub({ subscriptions: [worthIt()] })
    const none = await mountPanel()
    try {
      await until(() => section(none).exists())
      expect(section(none).find('[data-testid="account-share-no-models"]').text())
        .toBe('No figures by model from Ollama\'s history yet.')
      expect(section(none).find('[data-testid="account-share-models"]').exists()).toBe(false)
    }
    finally {
      none.unmount()
    }
  })

  it('takes the share from Ollama\'s history once the included credit is used up, and shows none without it', async () => {
    const usedUp = { ...LIVE_READING, credit: { ...LIVE_READING.credit, includedUsd: 0 } }
    stub({ subscriptions: [live()], plan: usedUp, timezone: 'Asia/Kuala_Lumpur' })
    const wrapper = await mountPanel()
    try {
      await until(() => section(wrapper).exists())
      const s = section(wrapper)
      expect(s.find('[data-testid="account-share-span"]').text()).toBe('From Ollama\'s history · 22 Dec 2026 · 11 am · 11.3 hours')
      expect(s.find('[data-testid="account-share-figure"]').text()).toBe('≥ 44%')
      expect(s.find('[data-testid="account-share-used-up"]').exists()).toBe(false)
      expect(await tipOf(el(s, 'account-share-about-trigger'), 'account-share-about')).toContain('Whole account: '
        + 'Ollama\'s history by model, every key. The plan\'s $300.00 of included credit for this period is used up, so '
        + 'Credits used stops there. Both sides come from Ollama\'s history by model instead, from 22 Dec 2026 · 11 am.')
      expect(legend(s)[2]).toEqual(['Whole account', '$8.03', '· 5.13×'])
      expect(s.find('[data-testid="account-share-counted"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="subscription-tile-share-ollama-cloud"]').exists()).toBe(false)
    }
    finally {
      wrapper.unmount()
    }

    clearNuxtData()
    const noHistory = live()
    noHistory.accountShare = { ...noHistory.accountShare!, byModel: null }
    stub({ subscriptions: [noHistory], plan: usedUp, timezone: 'Asia/Kuala_Lumpur' })
    const none = await mountPanel()
    try {
      await until(() => section(none).exists())
      const s = section(none)
      expect(s.find('[data-testid="account-share-figure"]').text()).toBe('—')
      expect(squash(s.find('[data-testid="account-share-used-up"]').text())).toBe('The plan\'s $300.00 of included credit '
        + 'for this period is used up, and Ollama\'s history by model is not read yet, so there is no share to show.')
      expect(s.find('[data-testid="account-share-none"]').exists()).toBe(false)
      expect(none.find('[data-testid="subscription-tile-share-ollama-cloud"]').exists()).toBe(false)
    }
    finally {
      none.unmount()
    }
  })

  it('warns on the tile only once the share it shows is above 75%, naming the span the share covers', async () => {
    async function tileShare(sub: SubscriptionValue, plan: object): Promise<string | null> {
      clearNuxtData()
      stub({ subscriptions: [sub], plan })
      const wrapper = await mountPanel({ open: false })
      try {
        await until(() => wrapper.find('[data-testid="subscription-tile-plan-ollama-cloud"]').text().startsWith('Credit'))
        const line = wrapper.find('[data-testid="subscription-tile-share-ollama-cloud"]')
        return line.exists() ? squash(line.text()) : null
      }
      finally {
        wrapper.unmount()
      }
    }
    const share = (value: number) => {
      const sub = worthIt()
      sub.accountShare = { ...sub.accountShare!, value }
      return sub
    }
    const sinceCharging = live()
    sinceCharging.accountShare = { ...sinceCharging.accountShare!, value: 6.50 }
    const history = live()
    history.accountShare = { ...history.accountShare!, byModel: { ...history.accountShare!.byModel!, models: [
      { model: 'kimi-k3.1-pro', value: 3.40, unpricedTokens: 0, accountUsd: 4.20 },
      { model: 'minimax-m3.5', value: null, unpricedTokens: 1000, accountUsd: null },
    ] } }
    const usedUp = { ...LIVE_READING, credit: { ...LIVE_READING.credit, includedUsd: 0 } }

    // $31.80 of the account's credit spent: $23.95 is 75.3%, shown as 75%.
    expect(await tileShare(share(23.95), CREDIT_PLAN)).toBeNull()
    expect(await tileShare(share(24.17), CREDIT_PLAN)).toBe('76% of the account\'s spend this billing period')
    expect(await tileShare(sinceCharging, LIVE_READING)).toBe('81% of the account\'s spend since charging began')
    expect(await tileShare(history, usedUp)).toBe('≥ 81% of the account\'s spend from Ollama\'s history')
  })

  it('draws the fee past the bar while the account has spent less than it', async () => {
    const sub = worthIt()
    sub.accountShare = { ...sub.accountShare!, value: 5 }
    stub({ subscriptions: [sub], plan: { ...CREDIT_PLAN, credit: { ...CREDIT_PLAN.credit, includedUsd: 290 } } })
    const wrapper = await mountPanel()
    try {
      await until(() => section(wrapper).exists())
      const s = section(wrapper)
      // $10.00 spent against a $16.25 fee so far: the bar takes 10/16.25 of the track and the fee's tick its end.
      expect(squash(s.find('[data-testid="account-share-fee-trigger"]').text())).toBe('Fee $16.25')
      expect(s.find('[data-testid="share-bar"]').attributes('style')).toMatch(/^width: 61\.5\d*%;$/)
      expect(s.find('[data-testid="account-share-short-of-fee"]').exists()).toBe(true)
      expect(s.find('[data-testid="account-share-fee-tick"]').attributes('style')).toBe('left: calc(100% - 1px);')
      expect(legend(s)).toEqual([
        ['This instance', '$5.00', '· 0.31×'],
        ['Rest of the account', '$5.00'],
        ['Whole account', '$10.00', '· 0.62×'],
      ])
    }
    finally {
      wrapper.unmount()
    }
  })

  it('leaves the fee out of the share without a monthly fee', async () => {
    const unpaid = worthIt()
    unpaid.monthlyUsd = 0
    unpaid.windows = unpaid.windows.map(w => ({ ...w, fee: 0 }))
    stub({ subscriptions: [unpaid], providers: [{ name: 'ollama-cloud', monthly: 0 }] })
    const wrapper = await mountPanel()
    try {
      await until(() => section(wrapper).exists())
      const s = section(wrapper)
      expect(legend(s)).toEqual([['This instance', '$25.30'], ['Rest of the account', '$6.50'], ['Whole account', '$31.80']])
      expect(s.find('[data-testid="account-share-fee-trigger"]').exists()).toBe(false)
      expect(s.find('[data-testid="account-share-fee-tick"]').exists()).toBe(false)
      expect(s.find('[data-testid="account-share-figure"]').text()).toBe('80%')
    }
    finally {
      wrapper.unmount()
    }
  })
})
