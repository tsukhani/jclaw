import { describe, it, expect, beforeEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { readBody, setResponseStatus } from 'h3'
import { clearNuxtData } from '#app'
import Settings from '~/pages/settings.vue'

/**
 * Page-level tests for the Logging Levels section of {@code settings.vue}.
 * Covers that persisted per-logger overrides render and that the level
 * dropdown is populated from the backend's valid-level set.
 */
function baseEndpoints() {
  registerEndpoint('/api/agents', () => [])
  registerEndpoint('/api/channels', () => [])
  registerEndpoint('/api/config', () => ({ entries: [] }))
  registerEndpoint('/api/ocr/status', () => ({ providers: [] }))
  registerEndpoint('/api/providers', () => [])
}

/**
 * Mount Settings and open a specific section. The page renders one section at a
 * time (`<component :is>` swap), so tests must activate their section before
 * asserting on its DOM. Setting activeSectionId drives the swap; the double
 * flush settles the freshly-mounted panel's async setup + <Suspense>.
 */
async function mountSettingsSection(sectionId: string) {
  const component = await mountSuspended(Settings)
  ;(component.vm as unknown as { activeSectionId: string }).activeSectionId = sectionId
  await flushPromises()
  await flushPromises()
  return component
}

describe('Settings page — Event Log Retention', () => {
  beforeEach(() => {
    clearNuxtData()
  })

  it('shows the default and the reason a retention that would empty the log is refused', async () => {
    registerEndpoint('/api/agents', () => [])
    registerEndpoint('/api/channels', () => [])
    registerEndpoint('/api/ocr/status', () => ({ providers: [] }))
    registerEndpoint('/api/providers', () => [])
    registerEndpoint('/api/logging/levels', () => ({ entries: [], validLevels: ['INFO'], knownLoggers: [] }))
    registerEndpoint('/api/config', { method: 'GET', handler: () => ({ entries: [] }) })
    registerEndpoint('/api/config', {
      method: 'POST',
      handler: (event) => {
        setResponseStatus(event, 403)
        return { type: 'error', code: 'forbidden', message: 'logs.retentionDays must be a whole number of days, at least 1.' }
      },
    })
    const component = await mountSettingsSection('logging')

    const row = component.find('[data-testid="config-field-logs.retentionDays"]')
    expect(row.text()).toContain('30')
    await row.find('button[title="Edit"]').trigger('click')
    await flushPromises()
    await row.find('input').setValue('0')
    await row.find('button[title="Save"]').trigger('click')
    await flushPromises()

    expect(row.find('[role="alert"]').text()).toContain('at least 1')
  })
})

describe('Settings page — Compression Metrics Retention', () => {
  beforeEach(() => {
    clearNuxtData()
    registerEndpoint('/api/agents', () => [])
    registerEndpoint('/api/channels', () => [])
    registerEndpoint('/api/ocr/status', () => ({ providers: [] }))
    registerEndpoint('/api/providers', () => [])
    registerEndpoint('/api/logging/levels', () => ({ entries: [], validLevels: ['INFO'], knownLoggers: [] }))
    registerEndpoint('/api/config', { method: 'GET', handler: () => ({ entries: [] }) })
  })

  async function editTo(value: string) {
    const component = await mountSettingsSection('logging')
    const row = component.find('[data-testid="config-field-compression.metrics.retentionDays"]')
    await row.find('button[title="Edit"]').trigger('click')
    await flushPromises()
    await row.find('input').setValue(value)
    await row.find('button[title="Save"]').trigger('click')
    await flushPromises()
    return row
  }

  it('shows the 30-day default and saves a new window under its key', async () => {
    const posted: unknown[] = []
    registerEndpoint('/api/config', {
      method: 'POST',
      handler: async (event) => {
        posted.push(await readBody(event))
        return { ok: true }
      },
    })
    const component = await mountSettingsSection('logging')
    const row = component.find('[data-testid="config-field-compression.metrics.retentionDays"]')
    expect(row.text()).toContain('30')
    expect(row.find('[role="alert"]').exists()).toBe(false)

    await row.find('button[title="Edit"]').trigger('click')
    await flushPromises()
    await row.find('input').setValue('0')
    await row.find('button[title="Save"]').trigger('click')
    await flushPromises()

    expect(posted).toEqual([{ key: 'compression.metrics.retentionDays', value: '0' }])
    expect(row.find('[role="alert"]').exists()).toBe(false)
  })

  it('says a window is 0 or 30 to 3650 days, and why', async () => {
    const component = await mountSettingsSection('logging')
    const help = component.findAll('p').find(p => p.text().startsWith('How long each compression event is kept'))

    expect(help?.text().replace(/\s+/g, ' ')).toBe('How long each compression event is kept: 0 keeps every event,'
      + ' and any other window is 30 to 3650 days, so the Dashboard\'s 30d window misses no event. A cleanup that'
      + ' runs at startup and then daily deletes older events. The Chat Compression panel on the Dashboard keeps'
      + ' its totals.')
  })

  it('shows why a window of 1 to 29 days is refused', async () => {
    const reason = 'compression.metrics.retentionDays must be 0, which keeps every event, or a whole number of days'
      + ' from 30 to 3650: below 30, the Dashboard\'s 30d compression window can miss events from its first hour.'
    registerEndpoint('/api/config', {
      method: 'POST',
      handler: (event) => {
        setResponseStatus(event, 403)
        return { type: 'error', code: 'forbidden', message: reason }
      },
    })
    const row = await editTo('29')

    expect(row.find('[role="alert"]').text()).toBe(reason)
  })
})

describe('Settings page — Logging Levels', () => {
  beforeEach(() => {
    // useFetch caches by URL across mounts; clear so each test's
    // /api/logging/levels stub is the one that resolves.
    clearNuxtData()
  })

  it('renders persisted per-logger overrides', async () => {
    baseEndpoints()
    registerEndpoint('/api/logging/levels', () => ({
      entries: [{ logger: 'com.example.WidgetService', level: 'WARN' }],
      validLevels: ['OFF', 'ERROR', 'WARN', 'INFO', 'DEBUG', 'TRACE'],
      knownLoggers: ['root', 'play', 'com.example.WidgetService'],
    }))

    const component = await mountSettingsSection('logging')

    expect(component.text()).toContain('Logging Levels')
    expect(component.text()).toContain('com.example.WidgetService')
  })

  it('populates the level dropdown from the backend valid-level set and shows the empty state', async () => {
    baseEndpoints()
    registerEndpoint('/api/logging/levels', () => ({
      entries: [],
      validLevels: ['OFF', 'ERROR', 'WARN', 'INFO', 'DEBUG', 'TRACE'],
      knownLoggers: ['root', 'play'],
    }))

    const component = await mountSettingsSection('logging')

    const html = component.html()
    expect(html).toContain('>TRACE<')
    expect(html).toContain('>DEBUG<')
    expect(component.text()).toContain('No overrides')
  })

  it('offers known loggers as autocomplete and warns on an unknown name', async () => {
    baseEndpoints()
    registerEndpoint('/api/logging/levels', () => ({
      entries: [],
      validLevels: ['OFF', 'ERROR', 'WARN', 'INFO', 'DEBUG', 'TRACE'],
      knownLoggers: ['root', 'play', 'controllers.ApiChatController'],
    }))

    const component = await mountSettingsSection('logging')

    // Known loggers are surfaced as <datalist> options for the add field.
    const html = component.html()
    expect(html).toContain('controllers.ApiChatController')

    const input = component.find('input[list="logging-logger-suggestions"]')
    expect(input.exists()).toBe(true)

    // A name not in the corpus triggers the soft typo hint…
    await input.setValue('controlers.Typo')
    await flushPromises()
    expect(component.text()).toContain('has logged yet')

    // …while a known name clears it.
    await input.setValue('play')
    await flushPromises()
    expect(component.text()).not.toContain('has logged yet')
  })
})
