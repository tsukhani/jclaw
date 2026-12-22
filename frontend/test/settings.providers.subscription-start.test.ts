import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { readBody, setResponseStatus, type H3Event } from 'h3'
import { clearNuxtData } from '#app'
import Settings from '~/pages/settings.vue'

/**
 * JF-1353: the day a subscription began, a row of its own on a SUBSCRIPTION provider's card after its monthly fee.
 * Chat Cost counts All time's fee from it; the server refuses a date after today, and the card shows why.
 */
const KEY = 'provider.ollama-cloud.subscriptionStartedAt'
const REFUSAL = `${KEY} cannot be a future date: 2027-01-25 is after today, 2026-12-22. Enter the day the subscription began.`

const ENTRIES = [
  { key: 'provider.ollama-cloud.baseUrl', value: 'https://ollama.com/v1' },
  { key: 'provider.ollama-cloud.apiKey', value: 'fake****' },
  { key: KEY, value: '2026-03-17' },
]

let startedAt: string | null = '2026-03-17'
let posted: { key: string, value: string }[] = []

function endpoints(refuse: boolean) {
  registerEndpoint('/api/agents', () => [])
  registerEndpoint('/api/channels', () => [])
  registerEndpoint('/api/ocr/status', () => ({ providers: [] }))
  registerEndpoint('/api/providers', () => [{
    name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100, subscriptionStartedAt: startedAt,
    supportedModalities: ['SUBSCRIPTION'], local: false,
  }])
  registerEndpoint('/api/config', { method: 'GET', handler: () => ({ entries: ENTRIES }) })
  registerEndpoint('/api/config', {
    method: 'POST',
    handler: async (event: H3Event) => {
      const body = await readBody<{ key: string, value: string }>(event)
      posted.push(body)
      if (refuse) {
        setResponseStatus(event, 403)
        return { type: 'error', code: 'forbidden', message: REFUSAL }
      }
      startedAt = body.value
      return { status: 'ok' }
    },
  })
  registerEndpoint('/api/router/usage/ollama-cloud', () => ({
    provider: 'ollama-cloud', range: '7d', total: 0, buckets: [], groups: [], otherModelsRequestCount: 0, fetchedAt: null,
  }))
  registerEndpoint('/api/router/status', () => ({
    available: true, downshiftAt: 0.75, exhaustedAt: 0.95, unavailable: {}, providers: [],
  }))
}

async function mountProviders() {
  const component = await mountSuspended(Settings)
  ;(component.vm as unknown as { activeSectionId: string }).activeSectionId = 'providers'
  await flushPromises()
  await flushPromises()
  return component
}

describe('Settings — a subscription\'s start date (JF-1353)', () => {
  beforeEach(() => {
    clearNuxtData()
    startedAt = '2026-03-17'
    posted = []
    vi.useFakeTimers({ now: new Date('2026-12-22T10:00:00'), toFake: ['Date'] })
  })
  afterEach(() => {
    vi.useRealTimers()
  })

  it('shows the start date and how long ago it was, and keeps it out of the plain rows', async () => {
    endpoints(false)
    const component = await mountProviders()
    const row = component.find('[data-testid="subscription-started-at-ollama-cloud"]')
    expect(row.find('[data-testid="subscription-started-at-value-ollama-cloud"]').text()).toBe('2026-03-17 · 280 days ago')
    const keyLabels = component.findAll('span.w-48').filter(s => s.text().startsWith('subscriptionStartedAt'))
    expect(keyLabels).toHaveLength(1)
    expect(row.find('span.w-48').element).toBe(keyLabels[0]!.element)
  })

  it('shows "(not set)" when no start date is stored', async () => {
    startedAt = null
    endpoints(false)
    const component = await mountProviders()
    expect(component.find('[data-testid="subscription-started-at-value-ollama-cloud"]').text()).toBe('(not set)')
  })

  it('saves a new start date through the config write and shows it', async () => {
    endpoints(false)
    const component = await mountProviders()
    await component.find('button[aria-label="Edit subscriptionStartedAt"]').trigger('click')
    const input = component.find('[data-testid="subscription-started-at-input-ollama-cloud"]')
    expect(input.attributes('type')).toBe('date')
    expect(input.attributes('max')).toBe('2026-12-22')
    expect((input.element as HTMLInputElement).value).toBe('2026-03-17')
    await input.setValue('2026-03-20')
    await component.find('[data-testid="subscription-started-at-ollama-cloud"] button[aria-label="Save"]').trigger('click')
    await vi.waitFor(() => expect(component.find('[data-testid="subscription-started-at-value-ollama-cloud"]').exists()).toBe(true))
    await vi.waitFor(() => expect(component.find('[data-testid="subscription-started-at-value-ollama-cloud"]').text())
      .toBe('2026-03-20 · 277 days ago'))
    expect(posted).toEqual([{ key: KEY, value: '2026-03-20' }])
  })

  it('keeps the editor open on a refused future date and ties the refusal to the input', async () => {
    endpoints(true)
    const component = await mountProviders()
    await component.find('button[aria-label="Edit subscriptionStartedAt"]').trigger('click')
    await component.find('[data-testid="subscription-started-at-input-ollama-cloud"]').setValue('2027-01-25')
    await component.find('[data-testid="subscription-started-at-ollama-cloud"] button[aria-label="Save"]').trigger('click')
    await vi.waitFor(() => expect(component.find('[data-testid="api-error"]').exists()).toBe(true))

    const error = component.find('[data-testid="api-error"]')
    expect(error.find('p').text()).toBe(REFUSAL)
    expect(error.attributes('role')).toBe('alert')
    const input = component.find('[data-testid="subscription-started-at-input-ollama-cloud"]')
    expect((input.element as HTMLInputElement).value).toBe('2027-01-25')
    expect(input.attributes('aria-invalid')).toBe('true')
    expect(input.attributes('aria-describedby')).toBe(error.attributes('id'))
    expect(error.attributes('id')).toBe('provider-edit-error-ollama-cloud')
    expect(posted).toEqual([{ key: KEY, value: '2027-01-25' }])
  })

  it('discards an edit on Cancel without writing', async () => {
    endpoints(false)
    const component = await mountProviders()
    await component.find('button[aria-label="Edit subscriptionStartedAt"]').trigger('click')
    await component.find('[data-testid="subscription-started-at-input-ollama-cloud"]').setValue('2026-01-01')
    await component.find('[data-testid="subscription-started-at-ollama-cloud"] button[aria-label="Cancel"]').trigger('click')
    expect(component.find('[data-testid="subscription-started-at-value-ollama-cloud"]').text()).toBe('2026-03-17 · 280 days ago')
    expect(posted).toEqual([])
  })
})
