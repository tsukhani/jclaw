import { describe, it, expect, beforeEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import type { VueWrapper } from '@vue/test-utils'
import { getRequestURL, readBody, setResponseStatus } from 'h3'
import { isDeepStrictEqual } from 'node:util'
import { clearNuxtData } from '#app'
import Settings from '~/pages/settings.vue'
import { until } from './until'

/**
 * JF-721: the LLM Providers panel changes a provider's models one at a time through
 * /api/providers/{name}/models, never by posting the list it loaded. Each test changes the
 * stored list behind the page after it loaded, as the main agent or another tab would, and
 * checks that the panel's write touches only its own model and that the list shown
 * afterwards is the server's.
 */

type Model = Record<string, unknown> & { id: string }
interface Write { method: string, url: string, body?: unknown }

const PROVIDER = 'ollama-cloud'
const MODELS_URL = `/api/providers/${PROVIDER}/models`

const KIMI: Model = { id: 'kimi-k2.5', name: 'Kimi K2.5', contextWindow: 262144, maxTokens: 65535,
  supportsThinking: true, promptPrice: 1.5, completionPrice: 3 }
const GLM: Model = { id: 'glm-5', name: 'GLM 5', contextWindow: 202752, maxTokens: 131072 }
const NEEDS_THINKING = '\'alwaysThinks\' and \'thinkingLevels\' need a model that supports thinking: '
  + 'send "supportsThinking": true with them'

interface Server {
  models: Model[]
  writes: Write[]
  /** Answers the next model write with this status and body instead of applying it. */
  refuseNext: { status: number, body: unknown } | null
  discovered: unknown[]
}

/** The path as the request carried it: the test server matches an endpoint on the decoded one. */
function requestPath(event: Parameters<typeof getRequestURL>[0]): string {
  return getRequestURL(event).pathname.replace(/^\/_/, '')
}

function serve(initial: Model[], perModelIds: string[], options: { priceRefresh?: boolean } = {}): Server {
  const server: Server = { models: initial.map(m => ({ ...m })), writes: [], refuseNext: null, discovered: [] }
  registerEndpoint('/api/agents', () => [])
  registerEndpoint('/api/channels', () => [])
  registerEndpoint('/api/providers', () => [
    { name: PROVIDER, paymentModality: 'PER_TOKEN', subscriptionMonthlyUsd: 0, supportedModalities: ['PER_TOKEN'] },
  ])
  registerEndpoint('/api/ocr/status', () => ({ backends: [] }))
  registerEndpoint('/api/transcription/state', () => ({}))
  registerEndpoint('/api/sandbox', () => ({ available: true, mechanism: 'bwrap', reason: '' }))
  registerEndpoint('/api/processes', () => [])
  registerEndpoint('/api/config', {
    method: 'GET',
    handler: () => ({ entries: [
      { key: `provider.${PROVIDER}.baseUrl`, value: 'https://ollama.com/v1', updatedAt: '2026-12-06T00:00:00Z' },
      { key: `provider.${PROVIDER}.apiKey`, value: 'sk-****', updatedAt: '2026-12-06T00:00:00Z' },
      { key: `provider.${PROVIDER}.models`, value: JSON.stringify(server.models), updatedAt: '2026-12-06T00:00:00Z' },
      ...(options.priceRefresh ? [{ key: 'pricing.refresh.enabled', value: 'true', updatedAt: '2026-12-06T00:00:00Z' }] : []),
    ] }),
  })
  registerEndpoint('/api/config', {
    method: 'POST',
    handler: async (event) => {
      server.writes.push({ method: 'POST', url: '/api/config', body: await readBody(event) })
      return { status: 'ok' }
    },
  })
  registerEndpoint(`/api/providers/${PROVIDER}/discover-models`, {
    method: 'POST',
    handler: () => ({ models: server.discovered, count: server.discovered.length }),
  })

  function refusal(event: Parameters<typeof setResponseStatus>[0]) {
    const refused = server.refuseNext
    if (!refused) return null
    server.refuseNext = null
    setResponseStatus(event, refused.status)
    return refused.body
  }

  registerEndpoint(MODELS_URL, {
    method: 'POST',
    handler: async (event) => {
      const body = await readBody(event) as Model
      server.writes.push({ method: 'POST', url: MODELS_URL, body })
      const refused = refusal(event)
      if (refused) return refused
      // The route's own rule (ApiProvidersController.applyModelFields).
      if (!body.supportsThinking && (body.alwaysThinks || (body.thinkingLevels as string[] | undefined)?.length)) {
        setResponseStatus(event, 400)
        return { type: 'error', code: 'invalid_request', message: NEEDS_THINKING, template: null }
      }
      server.models.push({ ...body })
      return { provider: PROVIDER, model: { id: body.id, name: body.name }, count: server.models.length }
    },
  })
  for (const id of perModelIds) {
    const url = `${MODELS_URL}/${id}`
    registerEndpoint(url, {
      method: 'PUT',
      handler: async (event) => {
        const body = await readBody(event) as Record<string, unknown>
        server.writes.push({ method: 'PUT', url: requestPath(event), body })
        const refused = refusal(event)
        if (refused) return refused
        const i = server.models.findIndex(m => m.id === id)
        server.models[i] = { ...server.models[i]!, ...body }
        return { provider: PROVIDER, model: server.models[i], count: server.models.length }
      },
    })
    registerEndpoint(url, {
      method: 'DELETE',
      handler: (event) => {
        server.writes.push({ method: 'DELETE', url: requestPath(event) })
        const refused = refusal(event)
        if (refused) return refused
        server.models = server.models.filter(m => m.id !== id)
        return { provider: PROVIDER, removed: id, count: server.models.length, clearedChats: [] }
      },
    })
  }
  return server
}

async function openProviders(): Promise<VueWrapper> {
  const component = await mountSuspended(Settings)
  ;(component.vm as unknown as { activeSectionId: string }).activeSectionId = 'providers'
  await until(() => component.find('button[title="Manage models"]').exists())
  return component
}

async function openModels(): Promise<VueWrapper> {
  const component = await openProviders()
  await component.find('button[title="Manage models"]').trigger('click')
  await until(() => listedIds(component).length > 0)
  return component
}

/** The ids the expanded model list shows, in order. */
function listedIds(component: VueWrapper): string[] {
  return component.findAll('span.text-sm.text-fg-strong.font-mono').map(s => s.text())
}

function lists(component: VueWrapper, ids: string[]) {
  return isDeepStrictEqual(listedIds(component), ids)
}

function hasError(component: VueWrapper) {
  return component.find('[data-testid="api-error"]').exists()
}

function offers(component: VueWrapper, id: string) {
  return component.findAll('button[type="button"]').some(b => b.text().includes(id))
}

function editing(component: VueWrapper) {
  return component.find(`#model-name-${PROVIDER}`).exists()
}

function discovering(component: VueWrapper) {
  return component.findAll('button').some(b => b.text() === 'Add Selected')
}

async function editModel(component: VueWrapper, id: string) {
  const row = component.findAll('span.text-sm.text-fg-strong.font-mono').find(s => s.text() === id)
  expect(row, `no row for ${id}`).toBeTruthy()
  // The row's pencil sits in the same flex row as its id.
  const rowRoot = row!.element.closest('div.flex.items-center.justify-between') as HTMLElement
  ;(rowRoot.querySelector('button[title="Edit model"]') as HTMLButtonElement).click()
  await flushPromises()
}

/** A write, the re-read after it and the render each take a turn of the test server. */
async function settle() {
  for (let i = 0; i < 8; i++) await flushPromises()
}

async function click(component: VueWrapper, selector: string) {
  await component.find(selector).trigger('click')
}

async function addSelected(component: VueWrapper) {
  await component.findAll('button').find(b => b.text() === 'Add Selected')!.trigger('click')
}

/** Discovers the server's catalog and picks these models in it. */
async function pickDiscovered(ids: string[]): Promise<VueWrapper> {
  const component = await openProviders()
  await click(component, 'button[title="Discover models from provider"]')
  await until(() => ids.every(id => offers(component, id)))
  for (const id of ids) {
    await component.findAll('button[type="button"]').find(b => b.text().includes(id))!.trigger('click')
  }
  return component
}

/** What a discovered model's row in the catalog says about thinking, by its badges' titles. */
function thinkingBadges(component: VueWrapper, id: string) {
  return component.findAll('button[type="button"]').find(b => b.text().includes(id))!
    .findAll('span[title]').map(s => s.attributes('title')!).filter(title => /thinking/i.test(title))
}

/** An added model's flags as the server stored them: thinking, then always thinking. */
function storedThinking(server: Server) {
  return server.models.map(m => [m.id, m.supportsThinking, m.alwaysThinks])
}

describe('Settings LLM Providers: model changes go through the per-model routes (JF-721)', () => {
  beforeEach(() => {
    clearNuxtData()
  })

  it('savingAnEditSendsOnlyTheFieldsChangedOnThatModelAndShowsTheServersList', async () => {
    const server = serve([KIMI], [KIMI.id])
    const component = await openModels()
    // Main raises the context window and adds a model after the page loaded.
    server.models = [{ ...KIMI, contextWindow: 1000000 }, { ...GLM }]

    await editModel(component, 'kimi-k2.5')
    await component.find<HTMLInputElement>(`#model-name-${PROVIDER}`).setValue('Kimi K2.5 Turbo')
    await click(component, 'button[title="Save"]')
    await until(() => lists(component, ['kimi-k2.5', 'glm-5']))

    expect(server.writes).toEqual([
      { method: 'PUT', url: '/api/providers/ollama-cloud/models/kimi-k2.5', body: { name: 'Kimi K2.5 Turbo' } },
    ])
    expect(listedIds(component)).toEqual(['kimi-k2.5', 'glm-5'])
    expect(component.text()).toContain('Kimi K2.5 Turbo')
    expect(component.text()).toContain('977K ctx')
  })

  it('savingAnEditWithNoChangeSendsNothing', async () => {
    const server = serve([KIMI], [KIMI.id])
    const component = await openModels()

    await editModel(component, 'kimi-k2.5')
    await click(component, 'button[title="Save"]')
    await settle()

    expect(server.writes).toEqual([])
    expect(component.find(`#model-name-${PROVIDER}`).exists()).toBe(false)
  })

  it('anEditSendsEachChangedFieldAsTheRouteTakesIt', async () => {
    const server = serve([KIMI], [KIMI.id])
    const component = await openModels()

    await editModel(component, 'kimi-k2.5')
    await component.find<HTMLInputElement>(`#model-ctx-${PROVIDER}`).setValue('1000000')
    await component.find<HTMLInputElement>(`#model-always-thinks-${PROVIDER}`).setValue(true)
    await component.find<HTMLInputElement>(`#model-thinking-levels-${PROVIDER}`).setValue('low, high')
    await component.find<HTMLInputElement>(`#model-vision-${PROVIDER}`).setValue(true)
    await component.find<HTMLInputElement>(`#model-tools-${PROVIDER}`).setValue(false)
    // -1 is the form's "unset", which the route takes as null and removes.
    await component.find<HTMLInputElement>(`#model-price-in-${PROVIDER}`).setValue('-1')
    await component.find<HTMLInputElement>(`#model-cache-read-${PROVIDER}`).setValue('0.15')
    await click(component, 'button[title="Save"]')
    await until(() => server.writes.length > 0 && !editing(component))

    expect(server.writes).toEqual([{ method: 'PUT', url: '/api/providers/ollama-cloud/models/kimi-k2.5', body: {
      contextWindow: 1000000,
      alwaysThinks: true,
      thinkingLevels: ['low', 'high'],
      supportsVision: true,
      supportsTools: false,
      promptPrice: null,
      cachedReadPrice: 0.15,
    } }])
  })

  it('turningThinkingOffClearsTheAlwaysThinksFlagAndTheLevelsWithIt', async () => {
    const thinker: Model = { ...KIMI, alwaysThinks: true, thinkingLevels: ['low', 'high'] }
    const server = serve([thinker], [KIMI.id])
    const component = await openModels()

    await editModel(component, 'kimi-k2.5')
    await component.find<HTMLInputElement>(`#model-thinking-${PROVIDER}`).setValue(false)
    await click(component, 'button[title="Save"]')
    await until(() => server.writes.length > 0 && !editing(component))

    expect(server.writes).toEqual([{ method: 'PUT', url: '/api/providers/ollama-cloud/models/kimi-k2.5', body: {
      supportsThinking: false,
      alwaysThinks: false,
      thinkingLevels: [],
    } }])
  })

  it('aModelIdWithSlashesAndAColonIsWrittenIntoThePathSegmentBySegment', async () => {
    const minimax: Model = { id: 'minimax/minimax-m4:floor', name: 'MiniMax: MiniMax M4', contextWindow: 1000000 }
    const server = serve([minimax], [minimax.id])
    const component = await openModels()

    await editModel(component, 'minimax/minimax-m4:floor')
    await component.find<HTMLInputElement>(`#model-maxtok-${PROVIDER}`).setValue('131072')
    await click(component, 'button[title="Save"]')
    await until(() => server.writes.length > 0 && !editing(component))

    expect(server.writes).toEqual([{ method: 'PUT',
      url: '/api/providers/ollama-cloud/models/minimax/minimax-m4%3Afloor', body: { maxTokens: 131072 } }])
  })

  it('theIdOfAModelBeingEditedCannotBeChanged', async () => {
    serve([KIMI], [KIMI.id])
    const component = await openModels()

    await editModel(component, 'kimi-k2.5')

    expect(component.find(`#model-id-${PROVIDER}`).attributes('readonly')).toBeDefined()
  })

  it('aRefusedEditShowsWhyAndKeepsTheFormOpen', async () => {
    const server = serve([KIMI], [KIMI.id])
    const component = await openModels()
    server.refuseNext = { status: 404, body: { type: 'error', code: 'not_found',
      message: 'Provider \'ollama-cloud\' lists no model \'kimi-k2.5\'', template: null } }

    await editModel(component, 'kimi-k2.5')
    await component.find<HTMLInputElement>(`#model-name-${PROVIDER}`).setValue('Kimi')
    await click(component, 'button[title="Save"]')
    await until(() => hasError(component))

    expect(component.find('[data-testid="api-error"]').text()).toContain('Provider \'ollama-cloud\' lists no model \'kimi-k2.5\'')
    expect(component.find<HTMLInputElement>(`#model-name-${PROVIDER}`).element.value).toBe('Kimi')
  })

  it('addingAModelPostsThatModelAloneAndShowsTheServersList', async () => {
    const server = serve([KIMI], [])
    const component = await openModels()
    server.models.push({ ...GLM })

    await click(component, 'button[title="Add model"]')
    await until(() => component.find(`#addmodel-id-${PROVIDER}`).exists())
    await component.find<HTMLInputElement>(`#addmodel-id-${PROVIDER}`).setValue('new-model-v1')
    await component.find<HTMLInputElement>(`#addmodel-name-${PROVIDER}`).setValue('New Model v1')
    const submit = component.findAll('button[title="Add model"]').find(b => b.attributes('disabled') === undefined)
    await submit!.trigger('click')
    await until(() => lists(component, ['kimi-k2.5', 'glm-5', 'new-model-v1']))

    expect(server.writes).toEqual([{ method: 'POST', url: '/api/providers/ollama-cloud/models', body: {
      id: 'new-model-v1',
      name: 'New Model v1',
      contextWindow: 0,
      maxTokens: 0,
      supportsThinking: false,
      alwaysThinks: false,
      thinkingLevels: [],
      supportsVision: false,
      supportsAudio: false,
      supportsVideo: false,
      supportsTools: true,
      promptPrice: null,
      completionPrice: null,
      cachedReadPrice: null,
      cacheWritePrice: null,
    } }])
    expect(listedIds(component)).toEqual(['kimi-k2.5', 'glm-5', 'new-model-v1'])
  })

  it('deletingAModelRemovesItByIdAndShowsTheServersList', async () => {
    const zeta: Model = { id: 'zeta-1', name: 'Zeta' }
    const server = serve([KIMI, GLM], [KIMI.id, GLM.id])
    const component = await openModels()
    // A model lands ahead of kimi after the page loaded, so kimi's index on the page is stale.
    server.models = [zeta, { ...KIMI }, { ...GLM }]

    await editModel(component, 'kimi-k2.5')
    await click(component, 'button[title="Delete model"]')
    await until(() => lists(component, ['zeta-1', 'glm-5']))

    expect(server.writes).toEqual([{ method: 'DELETE', url: '/api/providers/ollama-cloud/models/kimi-k2.5' }])
    expect(listedIds(component)).toEqual(['zeta-1', 'glm-5'])
  })

  it('aDeleteRefusedBecauseTheModelIsInUseNamesEachUseAndKeepsTheModel', async () => {
    const server = serve([KIMI, GLM], [KIMI.id])
    const component = await openModels()
    server.refuseNext = { status: 409, body: {
      type: 'error',
      code: 'model_in_use',
      message: 'Model \'kimi-k2.5\' of provider \'ollama-cloud\' is still in use: point each reference at another model, then delete it',
      template: {
        whatBroke: 'The model is still in use, so it was not deleted.',
        whatToCheck: 'The list with this error names each agent, task or setting that still uses the model.',
        howToRetry: 'Switch each one to another model, then delete the model again.',
      },
      references: [
        { kind: 'agent', id: '12', name: 'Testing', field: 'modelId' },
        { kind: 'agent', id: '12', name: 'Testing', field: 'fallbackModelId' },
        { kind: 'task', id: '7', name: 'Morning digest', field: 'modelId' },
        { kind: 'setting', id: 'skillsPromotion.model', name: null, field: null },
      ],
    } }

    await editModel(component, 'kimi-k2.5')
    await click(component, 'button[title="Delete model"]')
    await until(() => hasError(component) && component.find('[data-testid="model-references"]').exists())

    expect(server.writes).toEqual([{ method: 'DELETE', url: '/api/providers/ollama-cloud/models/kimi-k2.5' }])
    expect(component.find('[data-testid="api-error"]').text()).toContain(
      'Model \'kimi-k2.5\' of provider \'ollama-cloud\' is still in use: point each reference at another model, then delete it')
    expect(component.find('[data-testid="api-error"]').text()).toContain(
      'Switch each one to another model, then delete the model again.')
    expect(component.findAll('[data-testid="model-references"] li').map(li => li.text())).toEqual([
      'Agent "Testing": Model',
      'Agent "Testing": Fallback Model',
      'Task "Morning digest"',
      'Setting skillsPromotion.model',
    ])
    expect(server.models.map(m => m.id)).toEqual(['kimi-k2.5', 'glm-5'])
    expect(component.find<HTMLInputElement>(`#model-id-${PROVIDER}`).element.value).toBe('kimi-k2.5')
  })

  it('cancellingTheEditAfterARefusedDeleteClearsTheReferenceList', async () => {
    const server = serve([KIMI], [KIMI.id])
    const component = await openModels()
    server.refuseNext = { status: 409, body: { type: 'error', code: 'model_in_use', message: 'in use', template: null,
      references: [{ kind: 'setting', id: 'caption.model', name: null, field: null }] } }

    await editModel(component, 'kimi-k2.5')
    await click(component, 'button[title="Delete model"]')
    await until(() => component.findAll('[data-testid="model-references"] li').length === 1 && hasError(component))
    expect(component.findAll('[data-testid="model-references"] li')).toHaveLength(1)
    await click(component, 'button[title="Cancel"]')
    await until(() => !component.find('[data-testid="model-references"]').exists() && !hasError(component))

    expect(component.find('[data-testid="model-references"]').exists()).toBe(false)
    expect(component.find('[data-testid="api-error"]').exists()).toBe(false)
  })

  it('addingDiscoveredModelsPostsEachSelectedModelInTurn', async () => {
    const server = serve([KIMI], [])
    server.discovered = [
      { id: 'kimi-k2.5', name: 'Kimi K2.5', supportsThinking: true, thinkingDetectedFromProvider: true },
      { id: 'qwen3.5', name: 'Qwen 3.5', contextWindow: 131072, maxTokens: 32768,
        supportsThinking: true, thinkingDetectedFromProvider: true, supportsVision: true, visionDetectedFromProvider: true,
        promptPrice: 0.4, completionPrice: 1.2, cachedReadPrice: -1, cacheWritePrice: -1 },
      { id: 'deepseek/r1', name: 'DeepSeek R1', contextWindow: 163840, maxTokens: 32768,
        supportsThinking: true, thinkingDetectedFromProvider: true, alwaysThinks: true,
        toolsDetectedFromProvider: true, supportsTools: false },
    ]
    const component = await openProviders()
    server.models.push({ ...GLM })
    await click(component, 'button[title="Discover models from provider"]')
    await until(() => offers(component, 'deepseek/r1'))
    for (const id of ['qwen3.5', 'deepseek/r1']) {
      await component.findAll('button[type="button"]').find(b => b.text().includes(id))!.trigger('click')
    }
    await addSelected(component)
    await until(() => server.writes.length >= 2 && !discovering(component))

    expect(server.writes).toEqual([
      { method: 'POST', url: '/api/providers/ollama-cloud/models', body: { id: 'qwen3.5', name: 'Qwen 3.5',
        contextWindow: 131072, maxTokens: 32768, supportsThinking: true, supportsVision: true, supportsAudio: false,
        supportsVideo: false, promptPrice: 0.4, completionPrice: 1.2, priceSource: 'discovered' } },
      { method: 'POST', url: '/api/providers/ollama-cloud/models', body: { id: 'deepseek/r1', name: 'DeepSeek R1',
        contextWindow: 163840, maxTokens: 32768, supportsThinking: true, alwaysThinks: true, supportsVision: false,
        supportsAudio: false, supportsVideo: false, supportsTools: false } },
    ])
    expect(server.models.map(m => m.id)).toEqual(['kimi-k2.5', 'glm-5', 'qwen3.5', 'deepseek/r1'])
  })

  it('modelsKnownToAlwaysThinkOnlyByTheirIdAreAddedThinkingWithTheModelsAfterThem', async () => {
    const server = serve([], [])
    server.discovered = [
      { id: 'openai/o3', name: 'o3', supportsThinking: true, thinkingDetectedFromProvider: false,
        alwaysThinks: true, alwaysThinksDetectedFromProvider: false },
      // LM Studio's catalog says nothing about thinking, so the parser leaves supportsThinking false.
      { id: 'qwen/qwq-32b', name: 'qwq-32b', supportsThinking: false, thinkingDetectedFromProvider: false,
        alwaysThinks: true, alwaysThinksDetectedFromProvider: false },
      { id: 'zeta-1', name: 'Zeta', supportsThinking: false, thinkingDetectedFromProvider: false,
        alwaysThinks: false, alwaysThinksDetectedFromProvider: false },
    ]
    const component = await pickDiscovered(['openai/o3', 'qwen/qwq-32b', 'zeta-1'])
    await addSelected(component)
    await until(() => hasError(component) || !discovering(component))

    expect(hasError(component)).toBe(false)
    expect(server.writes).toEqual([
      { method: 'POST', url: MODELS_URL, body: { id: 'openai/o3', name: 'o3', supportsThinking: true, alwaysThinks: true,
        supportsVision: false, supportsAudio: false, supportsVideo: false } },
      { method: 'POST', url: MODELS_URL, body: { id: 'qwen/qwq-32b', name: 'qwq-32b', supportsThinking: true,
        alwaysThinks: true, supportsVision: false, supportsAudio: false, supportsVideo: false } },
      { method: 'POST', url: MODELS_URL, body: { id: 'zeta-1', name: 'Zeta', supportsThinking: false,
        supportsVision: false, supportsAudio: false, supportsVideo: false } },
    ])
    expect(storedThinking(server)).toEqual([
      ['openai/o3', true, true], ['qwen/qwq-32b', true, true], ['zeta-1', false, undefined]])
  })

  it('aModelItsProviderReportsAsNotThinkingIsAddedSoWhateverItsIdSuggestsWithTheModelsAfterIt', async () => {
    const server = serve([], [])
    server.discovered = [
      { id: 'qwq:32b', name: 'qwq:32b', supportsThinking: false, thinkingDetectedFromProvider: true,
        alwaysThinks: true, alwaysThinksDetectedFromProvider: false },
      { id: 'zeta-1', name: 'Zeta', supportsThinking: false, thinkingDetectedFromProvider: true,
        alwaysThinks: false, alwaysThinksDetectedFromProvider: false },
    ]
    const component = await pickDiscovered(['qwq:32b', 'zeta-1'])
    await addSelected(component)
    await until(() => hasError(component) || !discovering(component))

    expect(hasError(component)).toBe(false)
    expect(storedThinking(server)).toEqual([['qwq:32b', false, undefined], ['zeta-1', false, undefined]])
  })

  it('aModelOnlyGuessedToTakeThinkingIsAddedWithThinkingOff', async () => {
    const server = serve([], [])
    server.discovered = [{ id: 'openai/o3-deep-research', name: 'o3 Deep Research', supportsThinking: true,
      thinkingDetectedFromProvider: false, alwaysThinks: false, alwaysThinksDetectedFromProvider: false }]
    const component = await pickDiscovered(['openai/o3-deep-research'])
    await addSelected(component)
    await until(() => hasError(component) || !discovering(component))

    expect(hasError(component)).toBe(false)
    expect(storedThinking(server)).toEqual([['openai/o3-deep-research', false, undefined]])
  })

  it('theCatalogSaysWhetherTheProviderOrTheIdMarkedAModelAsAlwaysThinking', async () => {
    const server = serve([], [])
    server.discovered = [
      { id: 'deepseek/r1', supportsThinking: true, thinkingDetectedFromProvider: true,
        alwaysThinks: true, alwaysThinksDetectedFromProvider: true },
      // OpenRouter reports that it thinks; only its id says that it always does.
      { id: 'openai/o3', supportsThinking: true, thinkingDetectedFromProvider: true,
        alwaysThinks: true, alwaysThinksDetectedFromProvider: false },
    ]
    const component = await pickDiscovered(['deepseek/r1', 'openai/o3'])

    expect(['deepseek/r1', 'openai/o3'].map(id => thinkingBadges(component, id))).toEqual([
      ['Pure reasoning model (provider-confirmed) — thinking is always on'],
      ['Pure reasoning model (id-pattern match) — thinking is always on'],
    ])
  })

  it('theCatalogMarksNoThinkingOnAModelItsProviderReportsAsNotThinkingWhateverItsIdSuggests', async () => {
    const server = serve([], [])
    server.discovered = [{ id: 'qwq:32b', name: 'qwq:32b', supportsThinking: false, thinkingDetectedFromProvider: true,
      alwaysThinks: true, alwaysThinksDetectedFromProvider: false }]
    const component = await pickDiscovered(['qwq:32b'])

    expect(thinkingBadges(component, 'qwq:32b')).toEqual([])
  })

  it('theEditFormSaysWhichPricesTheNightlyRefreshKeepsAsEntered', async () => {
    serve([{ ...KIMI, operatorPrices: ['completionPrice', 'promptPrice'] }, { ...GLM, operatorPrices: ['cacheWritePrice'] }],
      [KIMI.id, GLM.id], { priceRefresh: true })
    const component = await openModels()

    await editModel(component, 'kimi-k2.5')
    expect(component.find('[data-testid="entered-prices"]').text()).toBe('The nightly price refresh keeps the input and '
      + 'output prices as you entered them and updates the others. Clear a price to let the refresh update it.')

    await click(component, 'button[title="Cancel"]')
    await editModel(component, 'glm-5')
    expect(component.find('[data-testid="entered-prices"]').text()).toBe('The nightly price refresh keeps the cache '
      + 'write price as you entered it and updates the others. Clear a price to let the refresh update it.')
  })

  it('theEditFormSaysTheRefreshUpdatesAModelsPricesWhenTheOperatorEnteredNone', async () => {
    serve([KIMI], [KIMI.id], { priceRefresh: true })
    const component = await openModels()

    await editModel(component, 'kimi-k2.5')

    expect(component.find('[data-testid="entered-prices"]').text()).toBe('The nightly price refresh keeps these prices '
      + 'current. A price you change here is kept as you enter it.')
  })

  it('refreshNowNamesTheModelsTheRefreshRemovedForNoLongerBeingListed', async () => {
    // JF-1268: the refresh removes a model its provider has not listed for three nights running.
    serve([KIMI], [KIMI.id], { priceRefresh: true })
    registerEndpoint('/api/providers/refresh-prices', {
      method: 'POST',
      handler: () => ({ skipped: false, providersScanned: 2, modelsUpdated: 3, warnings: [],
        removed: ['gone/model on openrouter', 'old/model on openrouter'] }),
    })
    const component = await openProviders()
    const button = component.findAll('button').find(b => b.text() === 'Refresh now')!
    await button.trigger('click')
    const status = () => button.element.parentElement!.querySelector('span')?.textContent?.trim() ?? ''
    await until(() => status().startsWith('Updated'))

    expect(status()).toBe('Updated 3 model(s) across 2 provider(s). Removed 2 model(s) no longer listed: gone/model on '
      + 'openrouter, old/model on openrouter.')
  })

  it('theEditFormSaysNothingAboutTheRefreshWhileItIsOff', async () => {
    serve([{ ...KIMI, operatorPrices: ['promptPrice'] }], [KIMI.id])
    const component = await openModels()

    await editModel(component, 'kimi-k2.5')

    expect(component.find('[data-testid="entered-prices"]').exists()).toBe(false)
  })

  it('addingADiscoveredModelSavesTheReasoningLevelsItsServerReports', async () => {
    // JF-746: llama-server answers a level its chat template lacks with a 400, so the levels it lists are the model's.
    const server = serve([KIMI], [])
    server.discovered = [
      { id: 'qwen4-35b-a3b', name: 'qwen4-35b-a3b', contextWindow: 0, maxTokens: 0,
        supportsThinking: true, thinkingDetectedFromProvider: true, thinkingLevels: ['low', 'high', 'xhigh'],
        promptPrice: -1, completionPrice: -1, cachedReadPrice: -1, cacheWritePrice: -1 },
    ]
    const component = await openProviders()
    await click(component, 'button[title="Discover models from provider"]')
    await until(() => offers(component, 'qwen4-35b-a3b'))
    await component.findAll('button[type="button"]').find(b => b.text().includes('qwen4-35b-a3b'))!.trigger('click')
    await addSelected(component)
    await until(() => server.writes.length > 0 && !discovering(component))

    expect(server.writes).toEqual([
      { method: 'POST', url: MODELS_URL, body: { id: 'qwen4-35b-a3b', name: 'qwen4-35b-a3b', contextWindow: 0,
        maxTokens: 0, supportsThinking: true, thinkingLevels: ['low', 'high', 'xhigh'], supportsVision: false,
        supportsAudio: false, supportsVideo: false } },
    ])
  })

  it('discoveringAgainOffersNoListedModelSoTheLevelsSetOnItStay', async () => {
    const tuned: Model = { ...KIMI, thinkingLevels: ['low', 'medium', 'high'] }
    const server = serve([tuned], [tuned.id])
    server.discovered = [{ id: 'kimi-k2.5', name: 'Kimi K2.5', supportsThinking: true, thinkingDetectedFromProvider: true,
      thinkingLevels: ['low', 'high'] }]
    const component = await openProviders()
    await click(component, 'button[title="Discover models from provider"]')
    await until(() => component.text().includes('All available models are already configured'))

    expect(component.findAll('button[type="button"]').some(b => b.text().includes('kimi-k2.5'))).toBe(false)
    expect(server.writes).toEqual([])
    expect(server.models).toEqual([tuned])
  })

  it('openingTheModelListLeavesTheLevelsOfASavedThinkingModelBlank', async () => {
    // JF-941: blank levels offer low, medium and high; writing the server's list would turn an agent's "medium" off.
    const qwen: Model = { id: 'qwen4-35b-a3b', name: 'qwen4-35b-a3b', supportsThinking: true }
    const server = serve([qwen], [qwen.id])
    server.discovered = [{ id: 'qwen4-35b-a3b', supportsThinking: true, thinkingDetectedFromProvider: true,
      thinkingLevels: ['low', 'high', 'max'], promptPrice: -1, completionPrice: -1 }]

    await openModels()
    await settle()

    expect(server.writes).toEqual([])
    expect(server.models).toEqual([qwen])
  })

  it('openingTheModelListFillsAMissingPriceAndLeavesTheLevelsBlank', async () => {
    const qwen: Model = { id: 'qwen4-35b-a3b', supportsThinking: true }
    const server = serve([qwen], [qwen.id])
    server.discovered = [{ id: 'qwen4-35b-a3b', supportsThinking: true, thinkingDetectedFromProvider: true,
      thinkingLevels: ['low', 'high'], promptPrice: 0, completionPrice: 0 }]

    await openModels()
    await until(() => server.writes.length > 0)
    await settle()

    expect(server.writes).toEqual([{ method: 'PUT', url: '/api/providers/ollama-cloud/models/qwen4-35b-a3b',
      body: { promptPrice: 0, completionPrice: 0, priceSource: 'discovered' } }])
  })

  it('openingTheModelListKeepsLevelsAlreadySetAndAddsNoneToAModelThatDoesNotThink', async () => {
    const tuned: Model = { id: 'qwen4-35b-a3b', supportsThinking: true, thinkingLevels: ['low', 'medium', 'high'] }
    const plain: Model = { id: 'gemma-4-12b', supportsThinking: false }
    const server = serve([tuned, plain], [tuned.id, plain.id])
    const reported = { supportsThinking: true, thinkingDetectedFromProvider: true, thinkingLevels: ['low', 'high', 'xhigh'] }
    server.discovered = [{ id: tuned.id, ...reported }, { id: plain.id, ...reported }]

    await openModels()
    await settle()

    expect(server.writes).toEqual([])
    expect(server.models).toEqual([tuned, plain])
  })

  it('aRefusedDiscoveredModelStopsTheRestAndLeavesOnlyTheUnaddedOnesToPick', async () => {
    const server = serve([KIMI], [])
    server.discovered = [
      { id: 'qwen3.5', name: 'Qwen 3.5' },
      { id: 'glm-5', name: 'GLM 5' },
      { id: 'llama-4', name: 'Llama 4' },
    ]
    const component = await openProviders()
    await click(component, 'button[title="Discover models from provider"]')
    await until(() => offers(component, 'llama-4'))
    for (const id of ['qwen3.5', 'glm-5', 'llama-4']) {
      await component.findAll('button[type="button"]').find(b => b.text().includes(id))!.trigger('click')
    }
    // glm-5 is added by another writer after discovery ran, so qwen3.5 lands and glm-5 is refused.
    server.models.push({ ...GLM })
    const post = registerEndpoint(MODELS_URL, {
      method: 'POST',
      handler: async (event) => {
        const body = await readBody(event) as Model
        server.writes.push({ method: 'POST', url: MODELS_URL, body: { id: body.id } })
        if (body.id === 'glm-5') {
          setResponseStatus(event, 409)
          return { type: 'error', code: 'conflict', message: 'Model \'glm-5\' already exists for provider \'ollama-cloud\'', template: null }
        }
        server.models.push({ id: body.id })
        return { provider: PROVIDER, model: { id: body.id }, count: server.models.length }
      },
    })
    try {
      await addSelected(component)
      await until(() => hasError(component) && component.text().includes('1 selected'))
    }
    finally {
      post()
    }

    expect(server.writes).toEqual([
      { method: 'POST', url: MODELS_URL, body: { id: 'qwen3.5' } },
      { method: 'POST', url: MODELS_URL, body: { id: 'glm-5' } },
    ])
    expect(component.find('[data-testid="api-error"]').text()).toContain('Model \'glm-5\' already exists for provider \'ollama-cloud\'')
    // The re-read list shows qwen3.5 landed and glm-5 already there, so only llama-4 is left to add.
    expect(component.text()).toContain('1 selected')
    const offered = component.findAll('button[type="button"]').map(b => b.text())
    expect(['qwen3.5', 'glm-5', 'llama-4'].filter(id => offered.some(t => t.includes(id)))).toEqual(['llama-4'])
  })

  it('openingTheModelListFillsAMissingPriceWithAPutOfThatPriceAloneMarkedAsDiscovered', async () => {
    const unpriced: Model = { id: 'kimi-k2.5', name: 'Kimi K2.5', contextWindow: 262144, cachedReadPrice: 0.1 }
    const server = serve([unpriced], [unpriced.id])
    server.discovered = [{ id: 'kimi-k2.5', promptPrice: 1.5, completionPrice: 3, cachedReadPrice: 0.2, cacheWritePrice: -1 }]

    await openModels()
    await until(() => server.writes.length > 0)
    await settle()

    expect(server.writes).toEqual([{ method: 'PUT', url: '/api/providers/ollama-cloud/models/kimi-k2.5',
      body: { promptPrice: 1.5, completionPrice: 3, priceSource: 'discovered' } }])
  })

  it('openingAModelListLoadedBeforeAnotherChangeWritesNothingBack', async () => {
    // The page loaded two unpriced models; since then one was deleted and the other priced.
    const server = serve([{ id: 'kimi-k2.5' }, { id: 'junk-1' }], ['kimi-k2.5', 'junk-1'])
    server.discovered = [
      { id: 'kimi-k2.5', promptPrice: 1.5, completionPrice: 3 },
      { id: 'junk-1', promptPrice: 9, completionPrice: 9 },
    ]
    const component = await openProviders()
    server.models = [{ id: 'kimi-k2.5', promptPrice: 1.5, completionPrice: 3 }]

    await click(component, 'button[title="Manage models"]')
    await until(() => lists(component, ['kimi-k2.5']))

    expect(server.writes).toEqual([])
    expect(listedIds(component)).toEqual(['kimi-k2.5'])
  })
})
