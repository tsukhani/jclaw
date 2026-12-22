import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { clearNuxtData } from '#app'
import { createError } from 'h3'
import OllamaCloudQuota from '~/components/settings/OllamaCloudQuota.vue'
import type { RouterProviderUsage, RouterStatus } from '~/types/api'

/**
 * JF-1238: Ollama Cloud's quota on its Settings card, from GET /api/router/status — each window's used
 * share and the time until it resets, and the plan's credit. The plan with windows is at the figures
 * ollama.com's settings page showed on 2026-12-18. JF-1355: a monthly plan's used included credit is a bar too.
 */
const MINUTE = 60_000
const HOUR = 60 * MINUTE
const DAY = 24 * HOUR

function withWindows(): RouterProviderUsage {
  const now = Date.now()
  return {
    provider: 'ollama-cloud',
    prepaid: true,
    usageSource: true,
    listed: true,
    windows: { weekly: 0.753, session: 0.454 },
    resetsAt: {
      session: new Date(now + 3 * HOUR + MINUTE).toISOString(),
      weekly: new Date(now + 3 * DAY + MINUTE).toISOString(),
    },
    credit: { includedUsd: null, allowanceUsd: null, periodFrom: null, periodUntil: null, purchasedUsd: 0 },
    creditChargedFrom: null,
    creditUsed: null,
    fetchedAt: new Date(now).toISOString(),
  }
}

function monthly(): RouterProviderUsage {
  const now = Date.now()
  return {
    provider: 'ollama-cloud',
    prepaid: true,
    usageSource: true,
    listed: true,
    windows: {},
    resetsAt: {},
    credit: {
      includedUsd: 72.5,
      allowanceUsd: 100,
      periodFrom: new Date(now - 16 * DAY).toISOString(),
      periodUntil: new Date(now + 14 * DAY + MINUTE).toISOString(),
      purchasedUsd: 25,
    },
    creditChargedFrom: null,
    creditUsed: 0.275,
    fetchedAt: new Date(now).toISOString(),
  }
}

function status(...providers: RouterProviderUsage[]): RouterStatus {
  return { available: true, downshiftAt: 0.75, exhaustedAt: 0.95, providers, unavailable: {}, timezone: 'UTC' }
}

let answer: RouterStatus
let reads: number
/** Runs before each answer: a test holds the reply back, or fails it, from here. */
let beforeAnswer: () => Promise<void>

registerEndpoint('/api/router/status', async () => {
  reads++
  await beforeAnswer()
  return answer
})

beforeEach(() => {
  clearNuxtData()
  answer = status(withWindows())
  reads = 0
  beforeAnswer = async () => {}
})

async function mounted(provider = 'ollama-cloud') {
  const c = await mountSuspended(OllamaCloudQuota, { props: { provider } })
  await flushPromises()
  return c
}

function bars(c: Awaited<ReturnType<typeof mounted>>) {
  return c.findAll('[role="progressbar"]').map(b => ({
    label: b.attributes('aria-label'),
    now: b.attributes('aria-valuenow'),
    width: (b.find('div').element as HTMLElement).style.width,
    tone: b.find('div').classes().find(k => k.startsWith('bg-')),
  }))
}

describe('Quota on the Ollama Cloud card (Settings → LLM Providers)', () => {
  it('shows the session bar, then the weekly bar, with the share used and the time until each resets', async () => {
    const c = await mounted()
    expect(c.find('[data-testid="ollama-cloud-quota-session"]').text()).toBe('45.4% used · resets in 3 hours')
    expect(c.find('[data-testid="ollama-cloud-quota-weekly"]').text()).toBe('75.3% used · resets in 3 days')
    expect(bars(c)).toEqual([
      { label: 'Session usage', now: '45.4', width: '45.4%', tone: 'bg-emerald-500/30' },
      { label: 'Weekly usage', now: '75.3', width: '75.3%', tone: 'bg-amber-500/50' },
    ])
    expect(reads).toBe(1)
  })

  it('turns a bar amber at the downshift threshold and red at the exhausted one, and not below either', async () => {
    const usage = withWindows()
    usage.windows = { session: 0.749, weekly: 0.95 }
    answer = { ...status(usage), downshiftAt: 0.75, exhaustedAt: 0.95 }
    const c = await mounted()
    expect(bars(c).map(b => b.tone)).toEqual(['bg-emerald-500/30', 'bg-red-500/60'])
  })

  it('names a window whose reset is past as resetting now, and shows no reset it was not told', async () => {
    const usage = withWindows()
    usage.resetsAt = { session: new Date(Date.now() - MINUTE).toISOString() }
    answer = status(usage)
    const c = await mounted()
    expect(c.find('[data-testid="ollama-cloud-quota-session"]').text()).toBe('45.4% used · resets now')
    expect(c.find('[data-testid="ollama-cloud-quota-weekly"]').text()).toBe('75.3% used')
  })

  it('shows the purchased credit a plan with windows reports, and no included credit', async () => {
    const c = await mounted()
    expect(c.find('[data-testid="ollama-cloud-quota-purchased"]').text()).toBe('$0 left')
    expect(c.find('[data-testid="ollama-cloud-quota-included"]').exists()).toBe(false)
  })

  it('shows a monthly plan\'s used included credit as the bar the guard reads, then its credit left and purchased', async () => {
    answer = status(monthly())
    const c = await mounted()
    expect(bars(c)).toEqual([{ label: 'Credit usage', now: '27.5', width: '27.5%', tone: 'bg-emerald-500/30' }])
    expect(c.find('[data-testid="ollama-cloud-quota-credit"]').text()).toBe('27.5% used')
    expect(c.find('[data-testid="ollama-cloud-quota-included"]').text()).toBe('$72.50 left of $100 · renews in 14 days')
    expect(c.find('[data-testid="ollama-cloud-quota-purchased"]').text()).toBe('$25 left')
  })

  it('turns the credit bar amber at the downshift threshold and red at the exhausted one, and not below either', async () => {
    const tones: (string | undefined)[][] = []
    for (const used of [0.749, 0.75, 0.949, 0.95]) {
      clearNuxtData()
      const plan = monthly()
      answer = status({ ...plan, credit: { ...plan.credit!, includedUsd: Math.round((1 - used) * 1000) / 10 }, creditUsed: used })
      const c = await mounted()
      tones.push(bars(c).map(b => b.tone))
      c.unmount()
    }
    expect(tones).toEqual([['bg-emerald-500/30'], ['bg-amber-500/50'], ['bg-amber-500/50'], ['bg-red-500/60']])
  })

  it('renders nothing for a provider the status does not list, one with no reading, or a reading with nothing to show', async () => {
    const unread = { ...withWindows(), windows: {}, resetsAt: {}, credit: null, fetchedAt: null }
    const empty = { ...withWindows(), windows: {}, resetsAt: {}, credit: null }
    for (const providers of [[], [unread], [empty], [{ ...withWindows(), provider: 'ollama-cloud-2' }]]) {
      clearNuxtData()
      answer = status(...providers)
      const c = await mounted()
      expect(c.find('[data-testid="ollama-cloud-quota"]').exists(), JSON.stringify(providers)).toBe(false)
      c.unmount()
    }
  })

  it('reads the provider it is given', async () => {
    answer = status(withWindows(), { ...monthly(), provider: 'ollama-cloud-2' })
    const c = await mounted('ollama-cloud-2')
    expect(c.find('[data-testid="ollama-cloud-quota-included"]').text()).toBe('$72.50 left of $100 · renews in 14 days')
    expect(bars(c).map(b => b.label)).toEqual(['Credit usage'])
  })

  it('shows a loading state until the status arrives', async () => {
    let release: () => void = () => {}
    const gate = new Promise<void>((resolve) => {
      release = resolve
    })
    beforeAnswer = () => gate
    const c = await mountSuspended(OllamaCloudQuota, { props: { provider: 'ollama-cloud' } })
    expect(c.text()).toBe('Loading quota…')
    release()
    await vi.waitFor(() => expect(c.find('[data-testid="ollama-cloud-quota-session"]').exists()).toBe(true))
    expect(c.text()).not.toContain('Loading quota…')
  })

  it('offers a retry when the status request fails, and the retry reads again', async () => {
    beforeAnswer = async () => {
      throw createError({ statusCode: 502, statusMessage: 'Bad Gateway' })
    }
    const c = await mounted()
    await vi.waitFor(() => expect(c.find('[role="alert"]').exists()).toBe(true))
    expect(c.find('[role="alert"]').text().replace(/\s+/g, ' ')).toBe('Could not read quota from Ollama Cloud. Retry')

    beforeAnswer = async () => {}
    const failedReads = reads
    await c.find('[role="alert"] button').trigger('click')
    await vi.waitFor(() => expect(c.find('[data-testid="ollama-cloud-quota-session"]').exists()).toBe(true))
    expect(c.find('[role="alert"]').exists()).toBe(false)
    expect(reads).toBe(failedReads + 1)
  })
})
