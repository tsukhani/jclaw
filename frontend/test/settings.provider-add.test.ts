import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { clearNuxtData } from '#app'
import { readBody, setResponseStatus } from 'h3'
import Settings from '~/pages/settings.vue'

/** Settings → LLM Providers: Add provider creates one through POST /api/providers (JF-1518). */
let sent: Record<string, unknown>[]
let refusal: { code: string, message: string } | null
let entries: { key: string, value: string }[]
let mounted: Awaited<ReturnType<typeof mountSuspended>> | null = null

beforeEach(() => {
  clearNuxtData()
  sent = []
  refusal = null
  entries = [{ key: 'provider.openrouter.baseUrl', value: 'https://openrouter.ai/api/v1' }]
  registerEndpoint('/api/agents', () => [])
  registerEndpoint('/api/channels', () => [])
  registerEndpoint('/api/ocr/status', () => ({ providers: [] }))
  registerEndpoint('/api/config', { method: 'GET', handler: () => ({ entries }) })
  registerEndpoint('/api/providers', { method: 'GET', handler: () => [] })
  registerEndpoint('/api/providers', { method: 'POST', handler: async (event) => {
    const body = await readBody(event) as Record<string, unknown>
    sent.push(body)
    if (refusal) {
      setResponseStatus(event, 409)
      return refusal
    }
    entries = [...entries, { key: `provider.${body.name}.baseUrl`, value: String(body.baseUrl) },
      ...(body.local ? [{ key: `provider.${body.name}.local`, value: 'true' }] : [])]
    return { name: body.name, type: body.type, registered: true, config: {} }
  } })
  Element.prototype.scrollIntoView = vi.fn()
})

afterEach(() => mounted?.unmount())

async function openForm() {
  const page = await mountSuspended(Settings, { attachTo: document.body })
  mounted = page
  ;(page.vm as unknown as { activeSectionId: string }).activeSectionId = 'providers'
  await flushPromises()
  await flushPromises()
  await page.find('[data-testid="provider-add-open"]').trigger('click')
  return page
}

type Page = Awaited<ReturnType<typeof openForm>>

const field = (page: Page, id: string) => page.find(`#provider-add-${id}`)
const formIsOpen = (page: Page) => page.find('[data-testid="provider-add-form"]').exists()

async function save(page: Page) {
  await page.find('[data-testid="provider-add-form"]').trigger('submit')
  await vi.waitFor(() => expect(page.findAll('[data-testid="provider-add-save"]').every(b => b.text() === 'Save')).toBe(true))
  await flushPromises()
}

/** The Remote or Local heading over a provider's card. */
function groupOf(page: Page, name: string) {
  let group: string | null = null
  for (const el of page.findAll('h3, [role="group"]')) {
    if (['Remote', 'Local'].includes(el.text().trim())) group = el.text().trim()
    if (el.attributes('id') === `provider-card-${name}`) return group
  }
  return null
}

describe('Add provider', () => {
  it('creates the provider, then closes and shows its card', async () => {
    const page = await openForm()
    await field(page, 'name').setValue(' acme ')
    await field(page, 'display-name').setValue('Acme AI')
    await field(page, 'type').setValue('anthropic-compatible')
    await field(page, 'base-url').setValue('https://llm.example.test/v1')
    await field(page, 'api-key').setValue('typed-key')
    await save(page)

    expect(sent).toEqual([{ name: 'acme', displayName: 'Acme AI', type: 'anthropic-compatible',
      baseUrl: 'https://llm.example.test/v1', apiKey: 'typed-key' }])
    await vi.waitFor(() => expect(groupOf(page, 'acme')).toBe('Remote'))
    expect(formIsOpen(page)).toBe(false)
    expect(document.activeElement?.id).toBe('provider-card-acme')
    expect(Element.prototype.scrollIntoView).toHaveBeenCalledTimes(1)
  })

  it('gives a local server with no key its name as the key, as the built-in ones have', async () => {
    const page = await openForm()
    await field(page, 'name').setValue('box')
    await field(page, 'base-url').setValue('http://localhost:9999/v1')
    await field(page, 'local').setValue(true)
    await save(page)

    expect(sent).toEqual([{ name: 'box', type: 'openai-compatible', baseUrl: 'http://localhost:9999/v1', apiKey: 'box', local: true }])
    await vi.waitFor(() => expect(groupOf(page, 'box')).toBe('Local'))
  })

  it('sends no key for a remote provider that was given none', async () => {
    const page = await openForm()
    await field(page, 'name').setValue('later')
    await field(page, 'base-url').setValue('https://llm.example.test/v1')
    await save(page)

    expect(sent).toEqual([{ name: 'later', type: 'openai-compatible', baseUrl: 'https://llm.example.test/v1', apiKey: '' }])
  })

  it('says what is missing and sends nothing', async () => {
    const page = await openForm()
    await save(page)

    expect(field(page, 'name-error').text()).toBe('Enter a name.')
    expect(field(page, 'base-url-error').text()).toBe('Enter the base URL.')
    expect(field(page, 'name').attributes('aria-describedby')).toBe('provider-add-name-error')
    expect(document.activeElement?.id).toBe('provider-add-name')

    await field(page, 'name').setValue('Acme AI')
    await save(page)
    expect(field(page, 'name-error').text())
      .toBe('Use lowercase letters, digits and hyphens, starting with a letter or digit, at most 64 characters.')
    await field(page, 'name').setValue('a'.repeat(64))
    await save(page)
    expect(field(page, 'name-error').exists()).toBe(false)
    expect(document.activeElement?.id).toBe('provider-add-base-url')
    expect(sent).toEqual([])
  })

  it('stays open with what was typed when the server refuses', async () => {
    refusal = { code: 'conflict', message: 'Provider \'acme\' already exists; change it in Settings > LLM Providers' }
    const page = await openForm()
    await field(page, 'name').setValue('acme')
    await field(page, 'base-url').setValue('https://llm.example.test/v1')
    await field(page, 'api-key').setValue('typed-key')
    await save(page)

    expect(page.find('[data-testid="provider-add-form"] [role="alert"]').text())
      .toContain('Provider \'acme\' already exists; change it in Settings > LLM Providers')
    expect(['name', 'base-url', 'api-key'].map(id => (field(page, id).element as HTMLInputElement).value))
      .toEqual(['acme', 'https://llm.example.test/v1', 'typed-key'])
  })

  it('saves nothing on Cancel, and opens empty again', async () => {
    const page = await openForm()
    await field(page, 'name').setValue('acme')
    await field(page, 'api-key').setValue('typed-key')
    await page.find('[data-testid="provider-add-cancel"]').trigger('click')

    expect(formIsOpen(page)).toBe(false)
    expect(document.activeElement?.getAttribute('data-testid')).toBe('provider-add-open')
    await page.find('[data-testid="provider-add-open"]').trigger('click')
    expect(['name', 'api-key'].map(id => (field(page, id).element as HTMLInputElement).value)).toEqual(['', ''])
    expect(sent).toEqual([])
  })
})
