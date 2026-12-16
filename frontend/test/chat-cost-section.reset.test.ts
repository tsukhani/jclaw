import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { clearNuxtData } from '#app'
import ChatCostSection from '~/components/ChatCostSection.vue'
import { formatDateTime } from '~/utils/schedule'
import type { Agent } from '~/types/api'

/**
 * JF-1204: Chat Cost's reset button. The server keeps every usage record and only moves the point it counts from,
 * so the panel's job is to send the reset, read the figures again, and say when they now count from.
 */

const AGENTS: Agent[] = [
  { id: 1, name: 'main', modelProvider: 'openrouter', modelId: 'gpt-4.1',
    enabled: true, isMain: true, providerConfigured: true } as unknown as Agent,
]

const RESET_AT = '2026-12-16T06:30:00Z'

function row() {
  return {
    timestamp: '2026-12-15T12:00:00Z',
    agentId: 1,
    channelType: 'web',
    usageJson: JSON.stringify({ prompt: 100, completion: 50, total: 150, reasoning: 0, cached: 0, durationMs: 100,
      promptPrice: 0.5, completionPrice: 1.0, modelId: 'gpt-4.1', modelProvider: 'openrouter' }),
  }
}

const disposers: (() => void)[] = []

/** Serves the cost read as the server does: every row until a reset, then none and the reset point. */
function serveCost(deleteStatus = 200) {
  const calls = { reads: 0, resets: 0 }
  let reset = false
  disposers.push(registerEndpoint('/api/providers', () => []))
  disposers.push(registerEndpoint('/api/metrics/cost', {
    method: 'GET',
    handler: () => {
      calls.reads++
      return reset ? { since: RESET_AT, resetAt: RESET_AT, rows: [] } : { since: '2026-11-16T00:00:00Z', rows: [row()] }
    },
  }))
  disposers.push(registerEndpoint('/api/metrics/cost', {
    method: 'DELETE',
    handler: async (event) => {
      calls.resets++
      if (deleteStatus !== 200) {
        const { setResponseStatus } = await import('h3')
        setResponseStatus(event, deleteStatus)
        return '<html><body>Bad Gateway</body></html>'
      }
      reset = true
      return { status: 'reset' }
    },
  }))
  return calls
}

beforeEach(() => {
  clearNuxtData()
  localStorage.clear()
})

afterEach(() => {
  while (disposers.length) disposers.pop()!()
})

describe('ChatCostSection — reset (JF-1204)', () => {
  it('sends the reset, reads the figures again and says when they count from', async () => {
    const calls = serveCost()
    const wrapper = await mountSuspended(ChatCostSection, { props: { agents: AGENTS } })
    await flushPromises()
    expect(wrapper.find('[data-testid="cost-reset-at"]').exists()).toBe(false)
    const readsBefore = calls.reads

    await wrapper.find('button[aria-label="Reset chat cost"]').trigger('click')
    await vi.waitFor(() => expect(wrapper.find('[data-testid="cost-reset-at"]').exists()).toBe(true))

    expect(calls.resets).toBe(1)
    expect(calls.reads).toBe(readsBefore + 1)
    expect(wrapper.find('[data-testid="cost-reset-at"]').text())
      .toBe(`Counting from ${formatDateTime(RESET_AT)}, when these figures were last reset.`)
    expect(wrapper.find('[data-testid="api-error"]').exists()).toBe(false)
  })

  it('says why a reset failed and keeps the figures it had', async () => {
    const calls = serveCost(502)
    const wrapper = await mountSuspended(ChatCostSection, { props: { agents: AGENTS } })
    await flushPromises()
    const readsBefore = calls.reads

    await wrapper.find('button[aria-label="Reset chat cost"]').trigger('click')
    await vi.waitFor(() => expect(wrapper.find('[data-testid="api-error"]').exists()).toBe(true))

    expect(calls.resets).toBe(1)
    expect(wrapper.find('[data-testid="api-error"]').text()).toContain('/api/metrics/cost')
    expect(calls.reads).toBe(readsBefore)
    expect(wrapper.find('[data-testid="cost-reset-at"]').exists()).toBe(false)
  })
})

describe('ChatCostSection — the subscription fee after a reset (JF-1204)', () => {
  const DAY_MS = 24 * 60 * 60 * 1000

  /** A $100/month subscription with no usage since a reset `daysAgo` days back, or no reset at all. */
  async function mountWithReset(daysAgo: number | null) {
    const resetAt = daysAgo === null ? null : new Date(Date.now() - daysAgo * DAY_MS).toISOString()
    disposers.push(registerEndpoint('/api/providers', () => [
      { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100,
        supportedModalities: ['SUBSCRIPTION'] },
    ]))
    disposers.push(registerEndpoint('/api/metrics/cost', () => ({ since: resetAt ?? '2026-11-16T00:00:00Z', resetAt, rows: [] })))
    const wrapper = await mountSuspended(ChatCostSection, { props: { agents: AGENTS } })
    await flushPromises()
    return wrapper
  }

  async function feeIn(wrapper: Awaited<ReturnType<typeof mountWithReset>>, window: '7d' | '30d' | 'All') {
    await wrapper.findAll('button').find(b => b.text() === window)!.trigger('click')
    await flushPromises()
    return wrapper.find('[data-testid="subscription-no-usage-row"]').findAll('td').at(-1)!.text()
  }

  it('charges each window its full length without a reset', async () => {
    const wrapper = await mountWithReset(null)
    expect(await feeIn(wrapper, '7d')).toBe('$23.33')
    expect(await feeIn(wrapper, '30d')).toBe('$100')
    expect(await feeIn(wrapper, 'All')).toBe('$100')
  })

  it('charges a window that reaches back past the reset only from the reset', async () => {
    const wrapper = await mountWithReset(3)
    expect(await feeIn(wrapper, '7d')).toBe('$10')
    expect(await feeIn(wrapper, '30d')).toBe('$10')
    expect(await feeIn(wrapper, 'All')).toBe('$10')
  })

  it('charges a window that starts after the reset its full length', async () => {
    const wrapper = await mountWithReset(10)
    expect(await feeIn(wrapper, '7d')).toBe('$23.33')
    expect(await feeIn(wrapper, '30d')).toBe('$33.33')
  })

  it('charges nothing right after a reset', async () => {
    const wrapper = await mountWithReset(0)
    expect(await feeIn(wrapper, '30d')).toBe('$0')
    expect(await feeIn(wrapper, 'All')).toBe('$0')
  })
})
