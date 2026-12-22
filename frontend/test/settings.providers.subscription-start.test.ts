import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { readBody, setResponseStatus, type H3Event } from 'h3'
import { clearNuxtData } from '#app'
import Settings from '~/pages/settings.vue'

/**
 * JF-1353: the day a subscription began, a row of its own on a SUBSCRIPTION provider's card after its monthly fee.
 * Chat Cost counts every window's fee from it (or the reset, if later); the server refuses a date after today or before
 * 2020, and the card shows why. Save never clears it: Remove does.
 */
const KEY = 'provider.ollama-cloud.subscriptionStartedAt'
const REFUSAL = `${KEY} cannot be a future date: 2027-01-25 is after today, 2026-12-22. Enter the day the subscription began.`
const TOO_EARLY = `${KEY} must be 2020-01-01 or later: 2019-12-31 is before it. Enter the day the subscription began.`
const UNFINISHED = 'Enter the whole date the subscription began, as YYYY-MM-DD. To clear the start date, use Remove.'

const ENTRIES = [
  { key: 'provider.ollama-cloud.baseUrl', value: 'https://ollama.com/v1' },
  { key: 'provider.ollama-cloud.apiKey', value: 'fake****' },
  { key: KEY, value: '2026-03-17' },
  { key: 'provider.ollama-cloud.subscriptionMeasureFrom', value: 'start-date' },
  { key: 'pricing.refresh.enabled', value: 'true' },
]

let startedAt: string | null = '2026-03-17'
let posted: { key: string, value: string }[] = []
let deleted: string[] = []

function endpoints(refuse: boolean | string) {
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
        return { type: 'error', code: 'forbidden', message: typeof refuse === 'string' ? refuse : REFUSAL }
      }
      startedAt = body.value
      return { status: 'ok' }
    },
  })
  registerEndpoint(`/api/config/${KEY}`, {
    method: 'DELETE',
    handler: () => {
      deleted.push(KEY)
      startedAt = null
      return { status: 'deleted' }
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
    deleted = []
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

  it('keeps where the verdicts are measured from, chosen on Chat Cost\'s card, out of the plain rows', async () => {
    endpoints(false)
    const component = await mountProviders()
    const keyLabels = component.findAll('span.w-48').map(s => s.text())
    expect(keyLabels).toContain('baseUrl')
    expect(keyLabels.filter(l => l.startsWith('subscriptionMeasureFrom'))).toEqual([])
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
  it('refuses to save a cleared or partly typed date, and keeps the stored one', async () => {
    endpoints(false)
    const component = await mountProviders()
    await component.find('button[aria-label="Edit subscriptionStartedAt"]').trigger('click')
    await component.find('[data-testid="subscription-started-at-input-ollama-cloud"]').setValue('')
    await component.find('[data-testid="subscription-started-at-ollama-cloud"] button[aria-label="Save"]').trigger('click')
    await flushPromises()

    expect(component.find('[data-testid="api-error"] p').text()).toBe(UNFINISHED)
    expect(component.find('[data-testid="subscription-started-at-input-ollama-cloud"]').attributes('aria-invalid')).toBe('true')
    expect(posted).toEqual([])
    await component.find('[data-testid="subscription-started-at-ollama-cloud"] button[aria-label="Cancel"]').trigger('click')
    expect(component.find('[data-testid="subscription-started-at-value-ollama-cloud"]').text()).toBe('2026-03-17 · 280 days ago')
  })

  it('removes the start date with its own action', async () => {
    endpoints(false)
    const component = await mountProviders()
    await component.find('button[aria-label="Edit subscriptionStartedAt"]').trigger('click')
    await component.find('[data-testid="subscription-started-at-remove-ollama-cloud"]').trigger('click')
    await vi.waitFor(() => expect(component.find('[data-testid="subscription-started-at-value-ollama-cloud"]').exists()).toBe(true))
    await vi.waitFor(() => expect(component.find('[data-testid="subscription-started-at-value-ollama-cloud"]').text()).toBe('(not set)'))
    expect(deleted).toEqual([KEY])
    expect(posted).toEqual([])

    await component.find('button[aria-label="Edit subscriptionStartedAt"]').trigger('click')
    expect(component.find('[data-testid="subscription-started-at-remove-ollama-cloud"]').exists()).toBe(false)
  })

  it('offers no day before 2020 and shows the server\'s refusal of one', async () => {
    endpoints(TOO_EARLY)
    const component = await mountProviders()
    await component.find('button[aria-label="Edit subscriptionStartedAt"]').trigger('click')
    const input = component.find('[data-testid="subscription-started-at-input-ollama-cloud"]')
    expect(input.attributes('min')).toBe('2020-01-01')
    await input.setValue('2019-12-31')
    await component.find('[data-testid="subscription-started-at-ollama-cloud"] button[aria-label="Save"]').trigger('click')
    await vi.waitFor(() => expect(component.find('[data-testid="api-error"]').exists()).toBe(true))
    expect(component.find('[data-testid="api-error"] p').text()).toBe(TOO_EARLY)
  })

  it('opens the editor again without the earlier refusal', async () => {
    endpoints(true)
    const component = await mountProviders()
    await component.find('button[aria-label="Edit subscriptionStartedAt"]').trigger('click')
    await component.find('[data-testid="subscription-started-at-input-ollama-cloud"]').setValue('2027-01-25')
    await component.find('[data-testid="subscription-started-at-ollama-cloud"] button[aria-label="Save"]').trigger('click')
    await vi.waitFor(() => expect(component.find('[data-testid="api-error"]').exists()).toBe(true))
    await component.find('[data-testid="subscription-started-at-ollama-cloud"] button[aria-label="Cancel"]').trigger('click')

    await component.find('button[aria-label="Edit subscriptionStartedAt"]').trigger('click')
    expect(component.find('[data-testid="api-error"]').exists()).toBe(false)
    const input = component.find('[data-testid="subscription-started-at-input-ollama-cloud"]')
    expect(input.attributes('aria-invalid')).toBeUndefined()
    expect((input.element as HTMLInputElement).value).toBe('2026-03-17')
  })

  it('takes today, the picker\'s last day and the days since the start, from when the editor opens', async () => {
    endpoints(false)
    const component = await mountProviders()
    vi.setSystemTime(new Date('2026-12-24T10:00:00'))
    await component.find('button[aria-label="Edit subscriptionStartedAt"]').trigger('click')
    expect(component.find('[data-testid="subscription-started-at-input-ollama-cloud"]').attributes('max')).toBe('2026-12-24')
    await component.find('[data-testid="subscription-started-at-ollama-cloud"] button[aria-label="Cancel"]').trigger('click')
    expect(component.find('[data-testid="subscription-started-at-value-ollama-cloud"]').text()).toBe('2026-03-17 · 282 days ago')
  })

  it('reports Ollama Cloud\'s rates read and its warnings apart from the other providers\' after Refresh now', async () => {
    endpoints(false)
    registerEndpoint('/api/providers/refresh-prices', {
      method: 'POST',
      handler: () => ({
        skipped: false, providersScanned: 1, modelsUpdated: 2, warnings: [], removed: [], ollamaModels: 27,
        ollamaWarnings: ['https://ollama.com/pricing no longer states the off-peak hours'],
      }),
    })
    const component = await mountProviders()
    await component.findAll('button').find(b => b.text() === 'Refresh now')!.trigger('click')
    await vi.waitFor(() => expect(component.find('[data-testid="price-refresh-status"]').text()).not.toBe('Refreshing…'))
    expect(component.find('[data-testid="price-refresh-status"]').text()).toBe('Updated 2 model(s) across 1 provider(s). '
      + 'Ollama Cloud: read the prices of 27 model(s). Ollama Cloud: 1 warning(s): '
      + 'https://ollama.com/pricing no longer states the off-peak hours.')
  })
})
