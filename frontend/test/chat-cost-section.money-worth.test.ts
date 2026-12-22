import { describe, it, expect, beforeEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { clearNuxtData } from '#app'
import ChatCostSection from '~/components/ChatCostSection.vue'
import type { Agent } from '~/types/api'
import type { SubscriptionModel, SubscriptionValue, SubscriptionWindow } from '~/utils/subscription-value'
import { until } from './until'

/**
 * JF-1353: the Ollama Cloud card on Chat Cost, per mockup M6's states. The server sends each window's fee and its value
 * at Ollama's published rates; the card shows the three verdicts, the selected window's figures, the plan's credit and
 * each model's worth, fleet-wide.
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
    ratesFetchedAt: '2026-12-22T03:00:00Z',
    windows: [
      win('7d', { turns: 268, tokens: 520_400_000, cached: 500 * M, value: 35.40,
        models: [model({ modelId: 'deepseek-v4.1-flash', tokens: 520_400_000, cached: 500 * M, value: 35.40 })] }),
      WINDOWS_30D,
      win('all', { turns: 8920, tokens: 17_900 * M, cached: 17_000 * M, value: 1212.40 }),
    ],
    creditPeriod: { from: '2026-12-17T12:00:00Z', value: 25.30, unpricedTokens: 0, turns: 120 },
  }
}

const CREDIT_PLAN = {
  provider: 'ollama-cloud', prepaid: true, usageSource: true, listed: false, windows: {}, resetsAt: {},
  credit: { includedUsd: 268.20, allowanceUsd: 300, periodFrom: '2026-12-17T12:00:00Z', periodUntil: '2027-01-17T12:00:00Z', purchasedUsd: null },
  fetchedAt: '2026-12-22T09:00:00Z',
}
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
  subscriptions: SubscriptionValue[]
  providers?: { name: string, monthly: number }[]
  rows?: { agentId: number, channelType: string, modelId: string, provider?: string }[]
  plan?: object | null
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
    resetAt: null,
    rows: rows.map((r, i) => ({
      timestamp: `2026-12-2${i}T12:00:00Z`, agentId: r.agentId, channelType: r.channelType,
      usageJson: usage(r.modelId, r.provider), modelProvider: r.provider ?? 'ollama-cloud',
    })),
    subscriptions: opts.subscriptions,
  }))
  const plan = opts.plan === undefined ? CREDIT_PLAN : opts.plan
  registerEndpoint('/api/router/status', () => ({
    available: true, downshiftAt: 0.75, exhaustedAt: 0.95, unavailable: {}, providers: plan ? [plan] : [],
  }))
}

async function mountPanel() {
  const wrapper = await mountSuspended(ChatCostSection, { props: { agents: AGENTS }, attachTo: document.body })
  await until(() => wrapper.find('[data-testid="subscription-card-ollama-cloud"]').exists())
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
      expect(card.attributes('role')).toBe('group')
      expect(card.find('h3').text()).toBe('Ollama Cloud')
      expect(wrapper.find('[data-testid="subscription-provider-ollama-cloud"]').exists()).toBe(false)

      expect(verdict(wrapper, '7d')).toEqual({ label: 'Last 7 days', state: 'Worth it', figures: '1.52× · +$12.07', amounts: '$35.40 vs $23.33' })
      expect(verdict(wrapper, '30d')).toEqual({ label: 'Last 30 days', state: 'Worth it', figures: '1.40× · +$39.73', amounts: '$139.73 vs $100.00' })
      expect(verdict(wrapper, 'all')).toEqual({ label: 'All · since Mar 17', state: 'Worth it', figures: '1.30× · +$279.07', amounts: '$1,212.40 vs $933.33' })

      await until(() => card.find('[data-testid="subscription-credits"]').exists())
      expect(card.find('[data-testid="subscription-plan"]').text()).toBe('Credit plan · $100.00/mo')
      expect(card.find('[data-testid="subscription-plan-note"]').text()).toBe('Ollama\'s published rates, which a credit plan spends its credits at.')
      expect(card.find('[data-testid="subscription-fee"]').text()).toBe('$100.00')
      expect(card.find('[data-testid="subscription-value"]').text()).toBe('$139.73')
      expect(card.find('[data-testid="effective-rate"]').text()).toBe('≈ $0.049/1M')
      expect(card.find('[data-testid="pays-for-itself"]').text()).toBe('1.5B tokens/mo')
      expect(squash(card.find('[data-testid="subscription-credits"]').text())).toBe('Credits used $31.80 of $300.00 · Dec 17, 2026 – Jan 17, 2027')
      expect(card.find('[data-testid="no-start-date-note"]').exists()).toBe(false)
      expect(card.find('[data-testid="subscription-fleet-note"]').exists()).toBe(false)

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
    sub.creditPeriod = { from: '2026-12-17T12:00:00Z', value: 0, unpricedTokens: 0, turns: 0 }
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
      expect(credits).toBe('Ollama\'s own count of the plan\'s included credit used since Dec 17, 2026, for the whole account. '
        + 'It renews Jan 17, 2027. JClaw ran no Ollama Cloud turns since Dec 17, 2026, so all of it is use of the account outside JClaw.')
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
      expect(card.find('[data-testid="subscription-fleet-note"]').text())
        .toBe('Fleet-wide: the agent filter narrows the tables below, not this card.')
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
      expect(squash(card.find('[data-testid="subscription-plan-note"]').text())).toBe('Ollama\'s published rates. A session and weekly '
        + 'plan is not billed at them: they show what the same turns would cost pay-as-you-go.')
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
        + 'JClaw\'s turns only: use of the same Ollama Cloud account outside JClaw is not in the value. Fleet-wide: the agent '
        + 'and channel filters do not change it.')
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
      creditPeriod: null,
    }
    stub({
      subscriptions: [worthIt(), custom],
      providers: [{ name: 'ollama-cloud', monthly: 100 }, { name: 'custom-compat', monthly: 20 }],
    })
    const wrapper = await mountPanel()
    try {
      expect(wrapper.find('[data-testid="subscription-card-custom-compat"]').exists()).toBe(false)
      const chip = wrapper.find('[data-testid="subscription-provider-custom-compat"]')
      expect(chip.element.tagName).toBe('BUTTON')
      expect(chip.findAll('div').map(d => d.text()).slice(-2)).toEqual(['custom-compat', '$20'])
    }
    finally {
      wrapper.unmount()
    }
  })

  it('narrows the subscription table to Ollama Cloud with its toggle once two subscriptions have usage', async () => {
    const custom: SubscriptionValue = {
      provider: 'custom-compat', monthlyUsd: 20, startedAt: null, firstTurnAt: null, ratesFetchedAt: null,
      windows: (['7d', '30d', 'all'] as const).map(k => win(k, { value: null, fee: 20 * (k === '7d' ? 7 : 30) / 30 })),
      creditPeriod: null,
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
      const toggle = wrapper.find('[data-testid="subscription-filter-ollama-cloud"]')
      expect(toggle.text()).toBe('Show only Ollama Cloud')
      expect(toggle.attributes('aria-pressed')).toBe('false')
      expect(wrapper.find('[data-testid="subscription-table"] tfoot').findAll('td').at(-1)!.text()).toBe('$120')

      await toggle.trigger('click')
      await flushPromises()
      expect(wrapper.find('[data-testid="subscription-filter-ollama-cloud"]').attributes('aria-pressed')).toBe('true')
      expect(wrapper.find('[data-testid="subscription-table"] tfoot').findAll('td').at(-1)!.text()).toBe('$100')
    }
    finally {
      wrapper.unmount()
    }
  })

  it('offers no toggle with only one subscription in use', async () => {
    stub({ subscriptions: [worthIt()] })
    const wrapper = await mountPanel()
    try {
      expect(wrapper.find('[data-testid="subscription-filter-ollama-cloud"]').exists()).toBe(false)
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
      expect([box.attributes('tabindex'), box.attributes('role'), box.attributes('aria-label')]).toEqual(['0', 'region', 'Combined total'])
    }
    finally {
      wrapper.unmount()
    }
  })
})
