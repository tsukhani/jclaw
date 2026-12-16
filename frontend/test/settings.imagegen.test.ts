import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { readBody, setResponseStatus } from 'h3'
import { clearNuxtData } from '#app'
import Settings from '~/pages/settings.vue'
import { openPicker, picker, pickerItems, pickerOptionValues, pickerValue, pickValue } from './searchable-select-driver'

/**
 * JCLAW-229 — Image Generation settings section. Renders the section, gates the cloud-provider radios
 * on their API keys, and persists imagegen.provider via /api/config.
 */

const PROVIDERS = [
  { name: 'openrouter', paymentModality: 'PER_TOKEN', subscriptionMonthlyUsd: 0, supportedModalities: ['PER_TOKEN'] },
]

interface Opts {
  imagegenProvider?: string
  bflKey?: string
  replicateKey?: string
  bflModel?: string
  uvAvailable?: boolean
  fluxModelStatus?: 'ABSENT' | 'DOWNLOADING' | 'AVAILABLE' | 'ERROR'
  hfToken?: string
  capturePost?: (b: { key?: string, value?: string }) => void
  capturePull?: () => void
}

function configEntries(opts: Opts) {
  const e = [
    { key: 'provider.bfl.baseUrl', value: 'https://api.bfl.ai/v1', updatedAt: '2026-06-23T10:00:00Z' },
    { key: 'provider.bfl.apiKey', value: opts.bflKey ?? '', updatedAt: '2026-06-23T10:00:00Z' },
    { key: 'provider.replicate.baseUrl', value: 'https://api.replicate.com/v1', updatedAt: '2026-06-23T10:00:00Z' },
    { key: 'provider.replicate.apiKey', value: opts.replicateKey ?? '', updatedAt: '2026-06-23T10:00:00Z' },
    { key: 'imagegen.local.hfToken', value: opts.hfToken ?? '', updatedAt: '2026-06-23T10:00:00Z' },
  ]
  if (opts.imagegenProvider !== undefined) {
    e.push({ key: 'imagegen.provider', value: opts.imagegenProvider, updatedAt: '2026-06-23T10:00:00Z' })
  }
  if (opts.bflModel !== undefined) {
    e.push({ key: 'imagegen.bfl.model', value: opts.bflModel, updatedAt: '2026-06-23T10:00:00Z' })
  }
  return e
}

function setupApi(opts: Opts = {}) {
  registerEndpoint('/api/agents', () => [
    { id: 1, name: 'main', modelProvider: 'openrouter', modelId: 'gpt-4.1', enabled: true, isMain: true, providerConfigured: true },
  ])
  registerEndpoint('/api/channels', () => [])
  registerEndpoint('/api/providers', () => PROVIDERS)
  registerEndpoint('/api/ocr/status', () => ({ providers: [] }))
  registerEndpoint('/api/transcription/state', () => ({ provider: 'whisper-local', localModel: 'small.en', ffmpegAvailable: true, ffmpegReason: 'available', models: [] }))
  registerEndpoint('/api/imagegen/local/state', () => ({
    provider: opts.imagegenProvider ?? '',
    model: 'black-forest-labs/FLUX.2-klein-4B',
    uvAvailable: opts.uvAvailable ?? false,
    uvReason: opts.uvAvailable ? 'available' : 'uv not found on PATH',
    modelStatus: opts.fluxModelStatus ?? 'ABSENT',
    bytesDownloaded: 0,
    totalBytes: 0,
    error: null,
  }))
  registerEndpoint('/api/imagegen/local/pull', {
    method: 'POST',
    handler: () => {
      opts.capturePull?.()
      return { status: 'downloading', model: 'black-forest-labs/FLUX.2-klein-4B' }
    },
  })
  registerEndpoint('/api/providers/vllm/reachable', () => ({ provider: 'vllm', reachable: false, modelCount: 0, reason: 'vllm not running' }))
  registerEndpoint('/api/providers/openrouter/video-models', () => ({ provider: 'openrouter', models: [], count: 0 }))
  registerEndpoint('/api/config', { method: 'GET', handler: () => ({ entries: configEntries(opts) }) })
  registerEndpoint('/api/config', {
    method: 'POST',
    handler: async (event) => {
      const body = await readBody(event) as { key?: string, value?: string }
      opts.capturePost?.(body)
      return { ok: true }
    },
  })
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

describe('Settings page — Image Generation (JCLAW-229)', () => {
  beforeEach(() => {
    clearNuxtData()
  })

  it('renders the section and shows off when no provider is set', async () => {
    setupApi()
    const c = await mountSettingsSection('image-generation')
    expect(c.text()).toContain('Image Generation')
    expect(c.text()).toContain('Image generation is off')
  })

  it('renders the BFL, Replicate and self-hosted Flux radios, checks the active one, and gates the keyless ones', async () => {
    setupApi({ imagegenProvider: 'flux-local', uvAvailable: true, bflKey: '', replicateKey: '' })
    const c = await mountSettingsSection('image-generation')

    const bfl = c.find<HTMLInputElement>('#imagegen-provider-bfl')
    const replicate = c.find<HTMLInputElement>('#imagegen-provider-replicate')
    const flux = c.find<HTMLInputElement>('#imagegen-provider-flux-local')
    expect(bfl.exists()).toBe(true)
    expect(replicate.exists()).toBe(true)
    expect(flux.exists()).toBe(true)
    // JF-1205: OpenAI is no longer an image backend.
    expect(c.find('#imagegen-provider-openai').exists()).toBe(false)
    expect(c.text()).not.toContain('OpenAI')
    // uv is detected → the self-hosted Flux radio is enabled + checked.
    expect(flux.element.checked).toBe(true)
    expect(flux.element.disabled).toBe(false)
    // No BFL / Replicate keys → those radios are disabled with the "set it below" hint.
    expect(bfl.element.disabled).toBe(true)
    expect(replicate.element.disabled).toBe(true)
    expect(c.text()).toContain('no API key')
  })

  it('keeps the self-hosted Flux radio disabled until uv is detected', async () => {
    setupApi({ imagegenProvider: 'bfl', bflKey: 'bfl-****', uvAvailable: false })
    registerEndpoint('/api/imagegen/bfl/models', () => [])
    const c = await mountSettingsSection('image-generation')

    expect(c.find<HTMLInputElement>('#imagegen-provider-flux-local').element.disabled).toBe(true)
  })

  it('JCLAW-700: groups Replicate models into image-to-image and text-to-image groups', async () => {
    registerEndpoint('/api/imagegen/models', () => [
      { slug: 'black-forest-labs/flux-schnell', name: 'flux-schnell', description: 'fast t2i', imageToImage: false },
      { slug: 'black-forest-labs/flux-kontext-pro', name: 'flux-kontext-pro', description: 'style transfer', imageToImage: true },
    ])
    setupApi({ imagegenProvider: 'replicate', replicateKey: 're_****' })
    const c = await mountSettingsSection('image-generation')

    const popover = await openPicker(c, 'Replicate image model')

    // The discovered models are grouped under labeled headings (image-to-image first), each with its description as a tooltip.
    await vi.waitFor(() => expect(pickerItems(popover).map(i => [i.group, i.value])).toEqual([
      ['', ''],
      ['Image-to-image (style transfer)', 'black-forest-labs/flux-kontext-pro'],
      ['Text-to-image', 'black-forest-labs/flux-schnell'],
    ]))
    expect([...popover.querySelectorAll('[data-slot="command-item"]')].map(e => e.getAttribute('title')))
      .toEqual([null, 'style transfer', 'fast t2i'])
  })

  it('enables the self-hosted Flux radio when uv is available and POSTs flux-local on select', async () => {
    const captured: Array<{ key?: string, value?: string }> = []
    setupApi({ imagegenProvider: 'bfl', bflKey: 'bfl-****', uvAvailable: true, capturePost: b => captured.push(b) })
    registerEndpoint('/api/imagegen/bfl/models', () => [])
    const c = await mountSettingsSection('image-generation')

    const flux = c.find<HTMLInputElement>('#imagegen-provider-flux-local')
    expect(flux.exists()).toBe(true)
    expect(flux.element.disabled).toBe(false)

    await flux.trigger('change')
    await flushPromises()

    const hit = captured.find(b => b.key === 'imagegen.provider')
    expect(hit).toBeTruthy()
    expect(hit!.value).toBe('flux-local')
  })

  it('shows the uv-missing banner when flux-local is selected but uv is absent', async () => {
    setupApi({ imagegenProvider: 'flux-local', uvAvailable: false })
    const c = await mountSettingsSection('image-generation')
    expect(c.text()).toContain('Install uv')
  })

  it('sets the optional Hugging Face token inline', async () => {
    const captured: Array<{ key?: string, value?: string }> = []
    setupApi({ imagegenProvider: 'flux-local', uvAvailable: true, capturePost: b => captured.push(b) })
    const c = await mountSettingsSection('image-generation')

    // Inline guidance: a link to the HF tokens page is present so users aren't left guessing.
    expect(c.html()).toContain('huggingface.co/settings/tokens')

    await c.find('button[aria-label="Edit Hugging Face token"]').trigger('click')
    await flushPromises()
    const input = c.find<HTMLInputElement>('input[aria-label="Hugging Face token"]')
    expect(input.exists()).toBe(true)
    await input.setValue('hf_secret_abc')
    await c.find('button[title="Save"]').trigger('click')
    await flushPromises()

    const hit = captured.find(b => b.key === 'imagegen.local.hfToken')
    expect(hit).toBeTruthy()
    expect(hit!.value).toBe('hf_secret_abc')
  })

  it('triggers the weight pull when the Download button is clicked', async () => {
    const pulls: number[] = []
    setupApi({ imagegenProvider: 'flux-local', uvAvailable: true, fluxModelStatus: 'ABSENT', capturePull: () => pulls.push(1) })
    const c = await mountSettingsSection('image-generation')

    const btn = c.findAll('button').find(b => b.text() === 'Download')
    expect(btn).toBeTruthy()
    await btn!.trigger('click')
    await flushPromises()

    expect(pulls).toHaveLength(1)
    c.unmount() // clears the poll interval started by downloadFluxModel()
  })

  async function providerPostedOnEnable(keys: { bflKey?: string, replicateKey?: string }) {
    const captured: Array<{ key?: string, value?: string }> = []
    setupApi({ ...keys, capturePost: b => captured.push(b) })
    const c = await mountSettingsSection('image-generation')

    await c.find('button[aria-label="Enable image generation"]').trigger('click')
    await flushPromises()

    return captured.filter(b => b.key === 'imagegen.provider').map(b => b.value)
  }

  it('enabling the section picks BFL when it has a key', async () => {
    expect(await providerPostedOnEnable({ bflKey: 'bfl-****', replicateKey: 'r8-****' })).toEqual(['bfl'])
  })

  it('enabling the section picks Replicate when only Replicate has a key', async () => {
    expect(await providerPostedOnEnable({ replicateKey: 'r8-****' })).toEqual(['replicate'])
  })

  it('enabling the section with no image key picks BFL, whose key this panel takes', async () => {
    expect(await providerPostedOnEnable({})).toEqual(['bfl'])
  })

  it('POSTs imagegen.provider=bfl when the BFL radio is selected', async () => {
    const captured: Array<{ key?: string, value?: string }> = []
    setupApi({ imagegenProvider: 'flux-local', bflKey: 'bfl-****', capturePost: b => captured.push(b) })
    const c = await mountSettingsSection('image-generation')

    await c.find('#imagegen-provider-bfl').trigger('change')
    await flushPromises()

    const hit = captured.find(b => b.key === 'imagegen.provider')
    expect(hit).toBeTruthy()
    expect(hit!.value).toBe('bfl')
  })

  it('lists BFL image models when BFL is active, keeping a saved model the spec no longer lists', async () => {
    registerEndpoint('/api/imagegen/bfl/models', () => [
      { slug: 'flux-2-pro', description: 'Generate or edit an image with FLUX.2 [pro]' },
      { slug: 'flux-3-image', description: 'Generate an image with FLUX 3.' },
    ])
    setupApi({ imagegenProvider: 'bfl', bflKey: 'bfl-****', bflModel: 'flux-retired' })
    const c = await mountSettingsSection('image-generation')

    const popover = await openPicker(c, 'Black Forest Labs image model')
    await vi.waitFor(() => expect(pickerOptionValues(popover)).toEqual(['', 'flux-retired', 'flux-2-pro', 'flux-3-image']))
    expect(pickerValue(c, 'Black Forest Labs image model')).toBe('flux-retired')
    // Each backend keeps its own picker: Replicate's is not shown while BFL is active.
    expect(picker(c, 'Replicate image model').exists()).toBe(false)
  })

  it('POSTs imagegen.bfl.model when a BFL model is chosen', async () => {
    registerEndpoint('/api/imagegen/bfl/models', () => [
      { slug: 'flux-3-image', description: 'Generate an image with FLUX 3.' },
    ])
    const captured: Array<{ key?: string, value?: string }> = []
    setupApi({ imagegenProvider: 'bfl', bflKey: 'bfl-****', capturePost: b => captured.push(b) })
    const c = await mountSettingsSection('image-generation')

    const popover = await openPicker(c, 'Black Forest Labs image model')
    await vi.waitFor(() => expect(pickerOptionValues(popover)).toEqual(['', 'flux-3-image']))
    await pickValue(c, 'Black Forest Labs image model', 'flux-3-image')
    await flushPromises()

    expect(captured).toContainEqual({ key: 'imagegen.bfl.model', value: 'flux-3-image' })
  })

  it('hides the BFL model dropdown while another backend is active', async () => {
    setupApi({ imagegenProvider: 'flux-local', bflKey: 'bfl-****' })
    const c = await mountSettingsSection('image-generation')

    expect(picker(c, 'Black Forest Labs image model').exists()).toBe(false)
  })

  it('sets the BFL API key inline (not via LLM Providers)', async () => {
    const captured: Array<{ key?: string, value?: string }> = []
    setupApi({ imagegenProvider: 'flux-local', bflKey: '', capturePost: b => captured.push(b) })
    const c = await mountSettingsSection('image-generation')

    // BFL key not set → reveal the inline field, type a key, and save it.
    await c.find('button[aria-label="Edit Black Forest Labs API key"]').trigger('click')
    await flushPromises()
    const input = c.find<HTMLInputElement>('input[aria-label="Black Forest Labs API key"]')
    expect(input.exists()).toBe(true)
    await input.setValue('bfl-secret-123')
    await c.find('button[title="Save"]').trigger('click')
    await flushPromises()

    const hit = captured.find(b => b.key === 'provider.bfl.apiKey')
    expect(hit).toBeTruthy()
    expect(hit!.value).toBe('bfl-secret-123')
  })

  it('POSTs imagegen.provider=replicate when the Replicate radio is selected', async () => {
    const captured: Array<{ key?: string, value?: string }> = []
    setupApi({ imagegenProvider: 'flux-local', replicateKey: 'r8-****', capturePost: b => captured.push(b) })
    const c = await mountSettingsSection('image-generation')

    await c.find('#imagegen-provider-replicate').trigger('change')
    await flushPromises()

    const hit = captured.find(b => b.key === 'imagegen.provider')
    expect(hit).toBeTruthy()
    expect(hit!.value).toBe('replicate')
  })

  it('sets the Replicate API key inline', async () => {
    const captured: Array<{ key?: string, value?: string }> = []
    setupApi({ imagegenProvider: 'flux-local', replicateKey: '', capturePost: b => captured.push(b) })
    const c = await mountSettingsSection('image-generation')

    await c.find('button[aria-label="Edit Replicate API key"]').trigger('click')
    await flushPromises()
    const input = c.find<HTMLInputElement>('input[aria-label="Replicate API key"]')
    expect(input.exists()).toBe(true)
    await input.setValue('r8-secret-456')
    await c.find('button[title="Save"]').trigger('click')
    await flushPromises()

    const hit = captured.find(b => b.key === 'provider.replicate.apiKey')
    expect(hit).toBeTruthy()
    expect(hit!.value).toBe('r8-secret-456')
  })
})

describe('Settings page — Image Generation radios put the saved choice back when a save fails (JCLAW-1221)', () => {
  let unregister: Array<() => void> = []

  beforeEach(() => {
    clearNuxtData()
  })

  afterEach(() => {
    unregister.forEach(off => off())
    unregister = []
  })

  function failSaves() {
    unregister.push(registerEndpoint('/api/config', {
      method: 'POST',
      handler: (event) => {
        setResponseStatus(event, 502)
        return '<html><body>Bad Gateway</body></html>'
      },
    }))
  }

  // eslint-disable-next-line @typescript-eslint/no-explicit-any -- Reason: mountSuspended returns a proxy wrapper.
  async function chooseAndExpectPutBack(component: any, choose: string, saved: string) {
    await component.find(choose).setValue(true)
    await vi.waitFor(() => expect(component.find('[data-testid="api-error"]').exists()).toBe(true))
    expect(component.find('[data-testid="api-error"]').text()).toContain('/api/config')
    expect((component.find(saved).element as HTMLInputElement).checked).toBe(true)
    expect((component.find(choose).element as HTMLInputElement).checked).toBe(false)
  }

  it('image generation backend', async () => {
    setupApi({ imagegenProvider: 'flux-local', uvAvailable: true, bflKey: 'bfl-****' })
    failSaves()
    const component = await mountSettingsSection('image-generation')
    await chooseAndExpectPutBack(component, '#imagegen-provider-bfl', '#imagegen-provider-flux-local')
  })
})
