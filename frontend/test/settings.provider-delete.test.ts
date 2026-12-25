import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { clearNuxtData } from '#app'
import { setResponseStatus } from 'h3'
import Settings from '~/pages/settings.vue'
import { useConfirm } from '~/composables/useConfirm'

/** Settings → LLM Providers: an added provider's card deletes it through DELETE /api/providers/{name} (JF-1521). */
const BUILT_IN = ['ollama-cloud', 'openrouter', 'together', 'ollama-local', 'lm-studio', 'vllm', 'llama-cpp']

let deletes: number
let refusal: Record<string, unknown> | null
let entries: { key: string, value: string }[]
let mounted: Awaited<ReturnType<typeof mountSuspended>> | null = null

beforeEach(() => {
  clearNuxtData()
  deletes = 0
  refusal = null
  entries = [...BUILT_IN, 'acme', 'other'].map(name => ({ key: `provider.${name}.baseUrl`, value: 'https://llm.example.test/v1' }))
  entries.push({ key: 'provider.acme.displayName', value: 'Acme AI' })
  registerEndpoint('/api/agents', () => [])
  registerEndpoint('/api/channels', () => [])
  registerEndpoint('/api/ocr/status', () => ({ providers: [] }))
  registerEndpoint('/api/providers', () => [])
  registerEndpoint('/api/config', { method: 'GET', handler: () => ({ entries }) })
  registerEndpoint('/api/providers/acme', { method: 'DELETE', handler: (event) => {
    deletes++
    if (refusal) {
      setResponseStatus(event, 409)
      return refusal
    }
    entries = entries.filter(e => !e.key.startsWith('provider.acme.'))
    return { removed: 'acme', clearedChats: [] }
  } })
})

afterEach(() => {
  const { _state, _resolve } = useConfirm()
  if (_state.open) _resolve(false)
  mounted?.unmount()
})

async function openPanel() {
  const page = await mountSuspended(Settings, { attachTo: document.body })
  mounted = page
  ;(page.vm as unknown as { activeSectionId: string }).activeSectionId = 'providers'
  await vi.waitFor(() => expect(page.find('#provider-card-acme').exists()).toBe(true))
  return page
}

type Page = Awaited<ReturnType<typeof openPanel>>

async function clickDelete(page: Page, answer: boolean) {
  await page.find('[data-testid="provider-delete-acme"]').trigger('click')
  const { _state, _resolve } = useConfirm()
  expect([_state.open, _state.title, _state.confirmText]).toEqual([true, 'Delete Acme AI?', 'Delete'])
  _resolve(answer)
  await flushPromises()
}

const cards = (page: Page) => page.findAll('[id^="provider-card-"]').map(c => c.attributes('id')!.slice('provider-card-'.length))

describe('Delete provider', () => {
  it('is offered on the added providers only', async () => {
    const page = await openPanel()

    expect(cards(page).toSorted()).toEqual([...BUILT_IN, 'acme', 'other'].toSorted())
    expect(page.findAll('[data-testid^="provider-delete-"]').map(b => b.attributes('aria-label')))
      .toEqual(['Delete Acme AI', 'Delete other'])
  })

  it('deletes the provider once confirmed, and its card goes', async () => {
    const page = await openPanel()
    await clickDelete(page, true)

    await vi.waitFor(() => expect(cards(page).toSorted()).toEqual([...BUILT_IN, 'other'].toSorted()))
    expect(deletes).toBe(1)
    await vi.waitFor(() => expect(document.activeElement?.getAttribute('data-testid')).toBe('provider-add-open'))
  })

  it('cancelling the confirmation deletes nothing', async () => {
    const page = await openPanel()
    await clickDelete(page, false)

    expect(deletes).toBe(0)
    expect(cards(page)).toContain('acme')
  })

  it('a refusal keeps the card and lists what still uses the provider', async () => {
    refusal = { type: 'error', code: 'provider_in_use', message: 'Provider \'acme\' is still in use', template: null, references: [
      { kind: 'agent', id: '7', name: 'helper', field: 'fallbackModelId' },
      { kind: 'task', id: '3', name: 'digest', field: 'modelId' },
      { kind: 'setting', id: 'llm.primaryProvider', name: null, field: null },
    ] }
    const page = await openPanel()
    await clickDelete(page, true)

    const card = page.find('#provider-card-acme')
    await vi.waitFor(() => expect(card.findAll('[data-testid="model-references"] li').map(li => li.text()))
      .toEqual(['Agent "helper": Fallback Model', 'Task "digest"', 'Setting llm.primaryProvider']))
    expect(card.find('[role="alert"]').text()).toContain('Provider \'acme\' is still in use')
  })
})
