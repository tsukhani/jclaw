import { describe, it, expect, beforeEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { clearNuxtData } from '#app'
import ChatCostSection from '~/components/ChatCostSection.vue'
import { until } from './until'
import type { Agent } from '~/types/api'

/**
 * Component tests for the JCLAW-28 Chat Cost section.
 *
 * <p>The component wraps three concerns: the /api/metrics/cost fetch (with
 * since-driven refetch), client-side filter aggregation via
 * {@code computeFleetCost}, and the table/chart/CSV view modes. The
 * computeFleetCost math is exercised in {@code usage-cost.test.ts}; these
 * tests focus on the wire-up: filter changes producing correct DOM,
 * empty/loading states rendering, and CSV affordance gating.
 */

const STUB_AGENTS: Agent[] = [
  { id: 1, name: 'main', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5',
    enabled: true, isMain: true, providerConfigured: true } as unknown as Agent,
  { id: 2, name: 'helper', modelProvider: 'custom-compat', modelId: 'gpt-4.1',
    enabled: true, isMain: false, providerConfigured: true } as unknown as Agent,
]

interface UsagePartial {
  prompt?: number
  completion?: number
  modelId?: string
  modelProvider?: string
  promptPrice?: number
  completionPrice?: number
}

function makeUsage(partial: UsagePartial = {}): string {
  return JSON.stringify({
    prompt: partial.prompt ?? 100,
    completion: partial.completion ?? 50,
    total: (partial.prompt ?? 100) + (partial.completion ?? 50),
    reasoning: 0,
    cached: 0,
    durationMs: 100,
    promptPrice: partial.promptPrice ?? 0.5,
    completionPrice: partial.completionPrice ?? 1.0,
    modelId: partial.modelId ?? 'gpt-4.1',
    modelProvider: partial.modelProvider ?? 'custom-compat',
  })
}

describe('ChatCostSection (JCLAW-28)', () => {
  /** A per-model cost cell's explanation, read from the tip its amount opens on keyboard focus (JF-1322). */
  async function costTip(cell: { find: (selector: string) => { element: Element } }) {
    if (document.body.querySelector('[role="tooltip"]')) {
      document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
      await until(() => document.body.querySelector('[role="tooltip"]') === null)
    }
    const trigger = cell.find('[data-testid="cost-breakdown-trigger"]').element as HTMLButtonElement
    trigger.focus()
    trigger.dispatchEvent(new FocusEvent('focus'))
    await until(() => document.body.querySelector('[role="tooltip"]') !== null)
    const text = document.body.querySelector('[role="tooltip"]')!.textContent
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
    await until(() => document.body.querySelector('[role="tooltip"]') === null)
    return text
  }

  // clearNuxtData() between tests so useFetch's per-URL cache doesn't
  // leak a prior test's /api/providers or /api/metrics/cost payload
  // into the next mount. Same gotcha as the OCR section in
  // settings.page.test.ts. localStorage too: the component persists its
  // window, view, agent and chip choices there.
  beforeEach(() => {
    clearNuxtData()
    localStorage.clear()
  })

  it('renders empty state when no rows are returned', async () => {
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: [],
    }))
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    expect(wrapper.text()).toContain('No conversations match the current filter')
  })

  it('renders the section title and filter dropdowns', async () => {
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: [],
    }))
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    expect(wrapper.text()).toContain('Chat Cost')
    expect(wrapper.find('select[aria-label="Filter by agent"]').exists()).toBe(true)
    expect(wrapper.find('select[aria-label="Filter by channel"]').exists()).toBe(true)
    // The time window is a segmented 7d/30d/All button group (mirrors Chat Compression), not a select.
    expect(['7d', '30d', 'All'].every(l => wrapper.findAll('button').some(b => b.text() === l))).toBe(true)
  })

  it('renders aggregated totals when rows are present', async () => {
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: [
        { timestamp: '2026-05-09T12:00:00Z', agentId: 1, channelType: 'web',
          usageJson: makeUsage({ prompt: 100, completion: 50 }) },
        { timestamp: '2026-05-09T13:00:00Z', agentId: 1, channelType: 'web',
          usageJson: makeUsage({ prompt: 200, completion: 100 }) },
      ],
    }))
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    const text = wrapper.text()
    // Total turns and tokens visible in the summary row.
    expect(text).toContain('Turns')
    expect(text).toContain('300') // 100 + 200 prompt tokens
    expect(text).toContain('150') // 50 + 100 completion tokens
  })

  it('lists only channels present in the loaded data as filter options', async () => {
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: [
        { timestamp: '2026-05-09T12:00:00Z', agentId: 1, channelType: 'web',
          usageJson: makeUsage() },
        { timestamp: '2026-05-09T13:00:00Z', agentId: 1, channelType: 'telegram',
          usageJson: makeUsage() },
      ],
    }))
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    const channelSelect = wrapper.find<HTMLSelectElement>('select[aria-label="Filter by channel"]')
    const optionValues = channelSelect.findAll('option').map(o => o.attributes('value'))
    // Vue serializes null v-model values to empty string; the rest are channel kinds.
    expect(optionValues).toContain('web')
    expect(optionValues).toContain('telegram')
  })

  it('counts a scheduled task run with the chats, under the task channel (JF-150)', async () => {
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: [
        { timestamp: '2026-05-09T12:00:00Z', agentId: 1, channelType: 'web',
          usageJson: makeUsage({ prompt: 100, completion: 50 }) },
        { timestamp: '2026-05-09T13:00:00Z', agentId: 1, channelType: 'task',
          usageJson: makeUsage({ prompt: 200, completion: 100 }) },
      ],
    }))
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    const combined = () => wrapper.findAll('tr').find(r => r.text().includes('Combined total'))!
      .findAll('td').map(c => c.text().trim())

    // Turns, prompt, completion: the task run's reply counts with the chat's.
    expect(combined().slice(0, 3)).toEqual(['2', '300', '150'])
    const channelSelect = wrapper.find<HTMLSelectElement>('select[aria-label="Filter by channel"]')
    expect(channelSelect.findAll('option').map(o => o.attributes('value'))).toContain('task')

    await channelSelect.setValue('task')
    await flushPromises()
    expect(combined().slice(0, 3)).toEqual(['1', '200', '100'])
  })

  it('counts the model calls no turn records in the totals but not the turns, under Outside turns (JF-1439)', async () => {
    const outside = JSON.stringify({ ...JSON.parse(makeUsage({ prompt: 200, completion: 100 })), outsideTurn: true, calls: 1 })
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: [
        { timestamp: '2026-05-09T12:00:00Z', agentId: 1, channelType: 'web',
          usageJson: makeUsage({ prompt: 100, completion: 50 }) },
        { timestamp: '2026-05-09T13:00:00Z', agentId: 0, channelType: 'outside-turn', usageJson: outside },
      ],
    }))
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    const combined = () => wrapper.findAll('tr').find(r => r.text().includes('Combined total'))!
      .findAll('td').map(c => c.text().trim())

    expect(combined().slice(0, 3)).toEqual(['1', '300', '150'])
    const channelSelect = wrapper.find<HTMLSelectElement>('select[aria-label="Filter by channel"]')
    const option = channelSelect.findAll('option').find(o => o.attributes('value') === 'outside-turn')!
    expect(option.text()).toBe('Outside turns')

    await channelSelect.setValue('outside-turn')
    await flushPromises()
    expect(combined().slice(0, 3)).toEqual(['0', '200', '100'])

    await channelSelect.setValue('')
    await wrapper.find<HTMLSelectElement>('select[aria-label="Filter by agent"]').setValue('1')
    await flushPromises()
    expect(combined().slice(0, 3)).toEqual(['1', '100', '50'])
  })

  it('renders per-model breakdown table by default', async () => {
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: [
        { timestamp: '2026-05-09T12:00:00Z', agentId: 1, channelType: 'web',
          usageJson: makeUsage({ modelId: 'gpt-4.1', modelProvider: 'custom-compat' }) },
        { timestamp: '2026-05-09T13:00:00Z', agentId: 2, channelType: 'web',
          usageJson: makeUsage({ modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud' }) },
      ],
    }))
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    expect(wrapper.find('table').exists()).toBe(true)
    const text = wrapper.text()
    expect(text).toContain('gpt-4.1')
    expect(text).toContain('kimi-k2.5')
  })

  it('disables the CSV button when there is no data', async () => {
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: [],
    }))
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    const csvBtn = wrapper.findAll('button').find(b => b.attributes('title')?.includes('CSV'))
    expect(csvBtn).toBeDefined()
    expect(csvBtn!.attributes('disabled')).toBeDefined()
  })

  it('sorts table by Cost descending by default', async () => {
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: [
        { timestamp: '2026-05-09T12:00:00Z', agentId: 1, channelType: 'web',
          usageJson: makeUsage({ prompt: 50, completion: 25,
            modelId: 'cheap-model', modelProvider: 'p',
            promptPrice: 0.1, completionPrice: 0.2 }) },
        { timestamp: '2026-05-09T13:00:00Z', agentId: 1, channelType: 'web',
          usageJson: makeUsage({ prompt: 1000, completion: 500,
            modelId: 'expensive-model', modelProvider: 'p',
            promptPrice: 5.0, completionPrice: 10.0 }) },
      ],
    }))
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    const rows = wrapper.findAll('tbody tr')
    // expensive-model has the higher cost — should be first row by default.
    expect(rows[0]!.text()).toContain('expensive-model')
    expect(rows[1]!.text()).toContain('cheap-model')
  })

  it('flips direction when the same column header is clicked twice', async () => {
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: [
        { timestamp: '2026-05-09T12:00:00Z', agentId: 1, channelType: 'web',
          usageJson: makeUsage({ prompt: 100, modelId: 'a-model' }) },
        { timestamp: '2026-05-09T13:00:00Z', agentId: 1, channelType: 'web',
          usageJson: makeUsage({ prompt: 200, modelId: 'b-model' }) },
      ],
    }))
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    const promptHeader = wrapper.findAll('thead button').find(b => b.text().includes('Prompt'))!
    // First click: sort by Prompt descending (numeric default).
    await promptHeader.trigger('click')
    await flushPromises()
    let rows = wrapper.findAll('tbody tr')
    expect(rows[0]!.text()).toContain('b-model') // 200 prompt tokens
    expect(rows[1]!.text()).toContain('a-model') // 100 prompt tokens
    // Second click: flip to ascending.
    await promptHeader.trigger('click')
    await flushPromises()
    rows = wrapper.findAll('tbody tr')
    expect(rows[0]!.text()).toContain('a-model')
    expect(rows[1]!.text()).toContain('b-model')
  })

  it('sorts the Model column alphabetically ascending by default', async () => {
    // Strings default to ascending — alphabetical order reads naturally
    // for the operator scanning model names.
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: [
        { timestamp: '2026-05-09T12:00:00Z', agentId: 1, channelType: 'web',
          usageJson: makeUsage({ modelId: 'zeta-model' }) },
        { timestamp: '2026-05-09T13:00:00Z', agentId: 1, channelType: 'web',
          usageJson: makeUsage({ modelId: 'alpha-model' }) },
      ],
    }))
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    const modelHeader = wrapper.findAll('thead button').find(b => b.text().includes('Model'))!
    await modelHeader.trigger('click')
    await flushPromises()
    const rows = wrapper.findAll('tbody tr')
    expect(rows[0]!.text()).toContain('alpha-model')
    expect(rows[1]!.text()).toContain('zeta-model')
  })

  it('shows a chevron indicator on the active sort column', async () => {
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: [
        { timestamp: '2026-05-09T12:00:00Z', agentId: 1, channelType: 'web',
          usageJson: makeUsage() },
      ],
    }))
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    // Default active column is Cost (descending). Cost button should carry
    // a chevron-down svg; Model button should not.
    const costHeader = wrapper.findAll('thead button').find(b => b.text().includes('Cost'))!
    const modelHeader = wrapper.findAll('thead button').find(b => b.text().includes('Model'))!
    expect(costHeader.find('svg').exists()).toBe(true)
    expect(modelHeader.find('svg').exists()).toBe(false)
  })

  it('shows a model priced at 0 in the Free section at $0.00, apart from the per-token table and its total (JF-1225)', async () => {
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: [
        { timestamp: '2026-05-09T12:00:00Z', agentId: 1, channelType: 'web',
          usageJson: makeUsage({ modelId: 'gpt-4.1', modelProvider: 'custom-compat', prompt: 100, completion: 50,
            promptPrice: 3, completionPrice: 15 }) },
        { timestamp: '2026-05-09T13:00:00Z', agentId: 2, channelType: 'web',
          usageJson: makeUsage({ modelId: 'qwen4-35b-a3b', modelProvider: 'llama-cpp', prompt: 2000, completion: 100,
            promptPrice: 0, completionPrice: 0 }) },
      ],
    }))
    const wrapper = await mountSuspended(ChatCostSection, { props: { agents: STUB_AGENTS } })
    await flushPromises()

    const free = wrapper.find('[data-testid="chat-cost-free"]')
    const cells = (tr: { findAll: (s: string) => { text: () => string }[] }) => tr.findAll('td').map(c => c.text())
    expect(free.findAll('tbody tr').map(cells)).toEqual([['llama.cpp/qwen4-35b-a3b', '1', '2,000', '100', '0', '0', '$0.00']])
    expect(cells(free.find('tfoot tr'))).toEqual(['Total', '1', '2,000', '100', '0', '0', '$0.00'])
    const card = free.find('[data-testid="free-provider-llama-cpp"]')
    expect(card.find('.mt-0\\.5').text()).toBe('$0.00')
    expect(card.find('.mt-1').text()).toBe('1 turn · 2K tokens')

    expect(wrapper.findAll('[data-testid^="per-token-cost-"]').map(c => c.attributes('data-testid')))
      .toEqual(['per-token-cost-gpt-4.1'])
    const perTokenTotal = wrapper.findAll('tfoot tr').find(r => !free.element.contains(r.element))!
    expect(cells(perTokenTotal).slice(0, 3)).toEqual(['Total', '1', '100'])
    const combined = wrapper.findAll('tr').find(r => r.text().startsWith('Combined total'))!
    expect(cells(combined).slice(0, 2)).toEqual(['2', '2,100'])
  })

  it('shows a model whose turns carried no recorded price in the per-token table, with — for its cost', async () => {
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: [
        { timestamp: '2026-05-09T12:00:00Z', agentId: 1, channelType: 'web',
          usageJson: makeUsage({ modelId: 'gpt-4.1', modelProvider: 'custom-compat', promptPrice: 3, completionPrice: 15 }) },
        { timestamp: '2026-05-09T13:00:00Z', agentId: 2, channelType: 'web',
          usageJson: JSON.stringify({
            prompt: 100, completion: 50, total: 150, reasoning: 0, cached: 0, durationMs: 100,
            modelId: 'kimi-k2.5', modelProvider: 'unknown-provider',
          }) },
      ],
    }))
    const wrapper = await mountSuspended(ChatCostSection, { props: { agents: STUB_AGENTS }, attachTo: document.body })
    await flushPromises()

    try {
      const cost = wrapper.find('[data-testid="per-token-cost-kimi-k2.5"]')
      // The dash is hidden from screen readers, which hear "Cost unknown" instead.
      expect(cost.text()).toBe('—Cost unknown')
      expect(cost.find('[aria-hidden="true"]').text()).toBe('—')
      expect(cost.attributes('title')).toBeUndefined()
      expect(await costTip(cost)).toBe('1 of 1 turns or fallback calls ran with no recorded price, so their cost is unknown')
      expect(wrapper.find('[data-testid="chat-cost-free"]').exists()).toBe(false)
    }
    finally {
      wrapper.unmount()
    }
  })

  it('shows the known part of a model\'s cost and says how many of its turns had no price', async () => {
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: [
        { timestamp: '2026-05-09T12:00:00Z', agentId: 1, channelType: 'web',
          usageJson: makeUsage({ modelId: 'gpt-4.1', modelProvider: 'custom-compat', prompt: 1_000_000, completion: 0,
            promptPrice: 2, completionPrice: 8 }) },
        { timestamp: '2026-05-09T13:00:00Z', agentId: 1, channelType: 'web',
          usageJson: JSON.stringify({
            prompt: 100, completion: 50, total: 150, reasoning: 0, cached: 0, durationMs: 100,
            modelId: 'gpt-4.1', modelProvider: 'custom-compat',
          }) },
      ],
    }))
    const wrapper = await mountSuspended(ChatCostSection, { props: { agents: STUB_AGENTS }, attachTo: document.body })
    await flushPromises()

    try {
      const cost = wrapper.find('[data-testid="per-token-cost-gpt-4.1"]')
      expect(cost.text()).toBe('$2.0000')
      expect(cost.attributes('title')).toBeUndefined()
      expect(await costTip(cost)).toBe('1 of 2 turns or fallback calls ran with no recorded price, so their cost is unknown')
    }
    finally {
      wrapper.unmount()
    }
  })

  it('totals a model\'s bills where its turns recorded one, with a chip comparing them with their estimate (JF-1229)', async () => {
    // 1M tokens read at $0.10/M: list price × tokens is $0.10 a turn.
    const glm = { prompt: 1_000_000, completion: 0, total: 1_000_000, reasoning: 0, cached: 0, durationMs: 100,
      promptPrice: 0.1, completionPrice: 0, modelId: 'z-ai/glm-5.3-flash', modelProvider: 'openrouter' }
    const auto = { prompt: 42_855, completion: 16, total: 42_871, reasoning: 0, cached: 0, durationMs: 100,
      modelId: 'openrouter/auto', modelProvider: 'openrouter', costUsd: 0.05 }
    const local = { prompt: 2_000, completion: 100, total: 2_100, reasoning: 0, cached: 0, durationMs: 100,
      promptPrice: 0, completionPrice: 0, modelId: 'qwen4-35b-a3b', modelProvider: 'llama-cpp', costUsd: 0.02 }
    const at = (usage: object) => ({ timestamp: '2026-05-09T12:00:00Z', agentId: 1, channelType: 'web', usageJson: JSON.stringify(usage) })
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: [at({ ...glm, costUsd: 0.118 }), at(glm), at(auto), at(local)],
    }))
    const wrapper = await mountSuspended(ChatCostSection, { props: { agents: STUB_AGENTS }, attachTo: document.body })
    await flushPromises()

    const glmCost = wrapper.find('[data-testid="per-token-cost-z-ai/glm-5.3-flash"]')
    expect(glmCost.text()).toBe('$0.2180▲ 18%')
    expect(glmCost.attributes('title')).toBeUndefined()
    expect(await costTip(glmCost)).toBe('$0.1180 billed · $0.1000 estimated')
    const chip = glmCost.find('[data-testid="billed-diff-chip"]')
    expect(chip.attributes('aria-label')).toBe('Billed 18% above the estimate')
    ;(chip.element as HTMLButtonElement).focus()
    chip.element.dispatchEvent(new FocusEvent('focus'))
    await new Promise(resolve => setTimeout(resolve, 0))
    expect(document.body.querySelector('[role="tooltip"]')?.textContent).toBe([
      'Billed by OpenRouter for 1 turn: $0.1180',
      'Estimate for that turn: $0.1000',
      'Difference: +$0.0180 (+18%)',
    ].join('\n'))

    const autoCost = wrapper.find('[data-testid="per-token-cost-openrouter/auto"]')
    expect(autoCost.text()).toBe('$0.0500billed')
    expect(autoCost.attributes('title')).toBeUndefined()
    expect(await costTip(autoCost)).toBe('$0.0500 billed')

    const free = wrapper.find('[data-testid="chat-cost-free"]')
    expect(free.findAll('tbody tr').map(tr => tr.findAll('td').map(c => c.text())))
      .toEqual([['llama.cpp/qwen4-35b-a3b', '1', '2,000', '100', '0', '0', '$0.00']])
    expect(free.find('[data-testid="billed-diff-chip"]').exists()).toBe(false)
    const perTokenTotal = wrapper.findAll('tfoot tr').find(r => !free.element.contains(r.element))!
    expect(perTokenTotal.findAll('td').map(c => c.text()).at(-1)).toBe('$0.27')
    wrapper.unmount()
  })

  // The fallback read 1M tokens at $1.23/M, so its bill matches its list price and no chip shows.
  const kimi = { provider: 'openrouter', model: 'moonshotai/kimi-k3', calls: 1, prompt: 1_000_000, cached: 0,
    cacheCreation: 0, completion: 0, usageSource: 'provider', costUsd: 1.23, promptPrice: 1.23, completionPrice: 0 }
  const freeTurn = (over: object = {}) => ({ prompt: 2_000, completion: 100, total: 2_100, reasoning: 0, cached: 0,
    durationMs: 100, calls: 1, promptPrice: 0, completionPrice: 0, modelId: 'qwen4-35b-a3b', modelProvider: 'llama-cpp',
    failover: kimi, ...over })
  const cells = (tr: { findAll: (s: string) => { text: () => string }[] }) => tr.findAll('td').map(c => c.text())

  async function mountWith(...usages: object[]) {
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: usages.map(u => ({ timestamp: '2026-05-09T12:00:00Z', agentId: 1, channelType: 'task', usageJson: JSON.stringify(u) })),
    }))
    const wrapper = await mountSuspended(ChatCostSection, { props: { agents: STUB_AGENTS } })
    await flushPromises()
    return wrapper
  }

  it('counts a free turn\'s failover part\'s tokens and bill under the fallback, and the turn once, with its own model (JF-1251)', async () => {
    const wrapper = await mountWith(freeTurn())

    const free = wrapper.find('[data-testid="chat-cost-free"]')
    expect(free.findAll('tbody tr').map(cells)).toEqual([['llama.cpp/qwen4-35b-a3b', '1', '2,000', '100', '0', '0', '$0.00']])
    expect(wrapper.findAll('[data-testid^="per-token-cost-"]').map(c => [c.attributes('data-testid'), c.text()]))
      .toEqual([['per-token-cost-moonshotai/kimi-k3', '$1.2300']])
    const perTokenTotal = wrapper.findAll('tfoot tr').find(r => !free.element.contains(r.element))!
    expect(cells(perTokenTotal).slice(0, 3)).toEqual(['Total', '0', '1,000,000'])
    expect(cells(perTokenTotal).at(-1)).toBe('$1.23')
    const combined = wrapper.findAll('tr').find(r => r.text().startsWith('Combined total'))!
    expect(cells(combined).slice(0, 2)).toEqual(['1', '1,002,000'])
    expect(cells(combined).at(-1)).toBe('$1.23')
  })

  it('counts a turn the fallback answered whole as one turn of the fallback\'s model (JF-1251)', async () => {
    const wrapper = await mountWith(freeTurn({ calls: 0, prompt: 0, completion: 0, total: 0 }))

    expect(wrapper.find('[data-testid="chat-cost-free"]').exists()).toBe(false)
    const perTokenTotal = wrapper.findAll('tfoot tr').find(r => r.text().startsWith('Total'))!
    expect(cells(perTokenTotal).slice(0, 3)).toEqual(['Total', '1', '1,000,000'])
    const combined = wrapper.findAll('tr').find(r => r.text().startsWith('Combined total'))!
    expect(cells(combined).slice(0, 2)).toEqual(['1', '1,000,000'])
  })

  it('shows a free fallback\'s part of a paid turn in Free with its tokens and no turn (JF-1251)', async () => {
    const wrapper = await mountWith(freeTurn({
      promptPrice: 1.23, modelId: 'paid-model', modelProvider: 'custom-compat', prompt: 1_000_000, total: 1_000_100,
      failover: { ...kimi, provider: 'llama-cpp', model: 'qwen4-35b-a3b', prompt: 2_000, costUsd: undefined,
        promptPrice: 0 },
    }))

    const free = wrapper.find('[data-testid="chat-cost-free"]')
    expect(free.findAll('tbody tr').map(cells)).toEqual([['llama.cpp/qwen4-35b-a3b', '0', '2,000', '0', '0', '0', '$0.00']])
    const combined = wrapper.findAll('tr').find(r => r.text().startsWith('Combined total'))!
    expect(cells(combined).slice(0, 2)).toEqual(['1', '1,002,000'])
  })

  it('keeps the turns and tokens of unpriced turns in the summary row', async () => {
    // Filter is display-layer only — the summary row above the breakdown
    // must answer "what happened in this window" comprehensively, including
    // unpriced activity. Operator looking at "Turns: 6" with only 1
    // billed model should see 6, not 1.
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: [
        { timestamp: '2026-05-09T12:00:00Z', agentId: 1, channelType: 'web',
          usageJson: makeUsage({ prompt: 100, completion: 50,
            promptPrice: 3, completionPrice: 15 }) },
        // Five unpriced turns
        ...Array.from({ length: 5 }, (_, i) => ({
          timestamp: `2026-05-09T1${i}:00:00Z`,
          agentId: 2,
          channelType: 'web',
          usageJson: JSON.stringify({
            prompt: 200, completion: 100, total: 300, reasoning: 0,
            cached: 0, durationMs: 100,
            modelId: 'kimi-k2.5',
          }),
        })),
      ],
    }))
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    const text = wrapper.text()
    // 6 total turns (1 paid + 5 unpriced) — summary row honors all.
    expect(text).toContain('Turns')
    expect(text).toMatch(/Turns[\s\S]*?6/)
    // 100 + 5×200 = 1100 prompt tokens — token totals span unpriced too.
    expect(text).toContain('1,100')
  })

  it('shows only the Free section, with a card per provider and a total, when every turn was free (JF-1225)', async () => {
    const free = (modelId: string, modelProvider: string, prompt: number, completion: number) => ({
      timestamp: '2026-05-09T12:00:00Z', agentId: 2, channelType: 'whatsapp',
      usageJson: makeUsage({ modelId, modelProvider, prompt, completion, promptPrice: 0, completionPrice: 0 }),
    })
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: [
        free('qwen4-35b-a3b', 'llama-cpp', 1000, 50),
        free('qwen4-35b-a3b', 'llama-cpp', 1000, 50),
        free('google/gemma-4:free', 'openrouter', 500, 20),
      ],
    }))
    const wrapper = await mountSuspended(ChatCostSection, { props: { agents: STUB_AGENTS } })
    await flushPromises()

    const section = wrapper.find('[data-testid="chat-cost-free"]')
    expect(section.find('[data-testid="free-provider-llama-cpp"] .mt-1').text()).toBe('2 turns · 2K tokens')
    expect(section.find('[data-testid="free-provider-openrouter"] .mt-1').text()).toBe('1 turn · 520 tokens')
    expect(section.find('tfoot tr').findAll('td').map(c => c.text()))
      .toEqual(['Total', '3', '2,500', '120', '0', '0', '$0.00'])
    expect(wrapper.text()).not.toContain('Per-token')
    expect(wrapper.text()).not.toContain('All turns in this window were on free-tier models')
    const csvBtn = wrapper.findAll('button').find(b => b.attributes('title')?.includes('CSV'))!
    expect(csvBtn.attributes('disabled')).toBeUndefined()
  })

  it('exposes refresh via defineExpose', async () => {
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: [],
    }))
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    // The component exposes refresh so a parent could trigger reload after
    // a config change. Just assert the API surface exists.
    expect(typeof (wrapper.vm as { refresh?: () => void }).refresh).toBe('function')
  })

  // ==================== Subscription allocation ====================
  //
  // The Subscription subsection allocates each provider's flat monthly
  // bill across model rows proportionally to total tokens
  // (prompt + completion + reasoning; cached is a subset of prompt, not
  // added on top). Per-provider rows that
  // used to sit in the table footer are gone; the bill breakdown lives
  // in the section subtitle, and any subscription with zero usage this
  // window gets a "no usage" row so the Total is the whole bill.

  /** Fixture: makes both /api/metrics/cost and /api/providers stubs at
   *  once so each test reads as "given this providers config and these
   *  rows, expect this rendered output". */
  function stubSubscriptionFixture(opts: {
    providers: { name: string, paymentModality: 'PER_TOKEN' | 'SUBSCRIPTION', subscriptionMonthlyUsd: number }[]
    rows: { agentId: number, channelType: string, usage: UsagePartial }[]
  }) {
    registerEndpoint('/api/providers', () => opts.providers.map(p => ({
      name: p.name,
      paymentModality: p.paymentModality,
      subscriptionMonthlyUsd: p.subscriptionMonthlyUsd,
      supportedModalities: [p.paymentModality],
    })))
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: opts.rows.map((r, i) => ({
        timestamp: `2026-05-09T12:0${i}:00Z`,
        agentId: r.agentId,
        channelType: r.channelType,
        usageJson: makeUsage(r.usage),
      })),
    }))
  }

  it('allocates a subscription bill across model rows by total tokens', async () => {
    // Ollama Cloud at $100/month, 30d window → $100 prorated. Two models
    // share the bill: 75% tokens / 25% tokens. Expected: $75 / $25.
    // promptPrice=0 keeps these rows in the SUBSCRIPTION partition (the
    // modality comes from the providers endpoint, not the row prices).
    stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
      ],
      rows: [
        // Model A: 750 total tokens (75% of provider's 1000)
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud',
          prompt: 500, completion: 250, promptPrice: 0, completionPrice: 0,
        } },
        // Model B: 250 total tokens (25%)
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'gemini-3-flash', modelProvider: 'ollama-cloud',
          prompt: 200, completion: 50, promptPrice: 0, completionPrice: 0,
        } },
      ],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    // 30d default window → full $100 monthly fee is the prorated bill.
    await wrapper.findAll('button').find(b => b.text() === '30d')!.trigger('click')
    await flushPromises()

    const text = wrapper.text()
    // Both models render with their allocated share, not "—".
    // formatStatCurrency drops trailing .00 on whole-dollar values.
    expect(text).toContain('$75')
    expect(text).toContain('$25')
    // Section subtitle carries the provider bill breakdown (the data
    // that used to be a row inside the table footer).
    expect(text).toContain('Ollama Cloud')
    expect(text).toContain('$100')
  })

  it('shows the subscription bill when no provider has usage', async () => {
    // The fees are paid whether or not anything ran, so a quiet window
    // still lists each subscription and totals the bill.
    stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
        { name: 'custom-compat', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 20 },
      ],
      rows: [],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()

    const unused = wrapper.findAll('[data-testid="subscription-no-usage-row"]')
    expect(unused.map(r => r.text())).toEqual([
      expect.stringContaining('Ollama Cloud'),
      expect.stringContaining('custom-compat'),
    ])
    expect(wrapper.find('tfoot').text()).toContain('$120')
    expect(wrapper.text()).toMatch(/Combined total.*\$120/)
    for (const chip of wrapper.findAll('button[aria-pressed][data-testid*="-filter-"]')) {
      expect(chip.attributes('disabled')).toBeDefined()
    }
  })

  it('draws a bar for each subscription with no usage in the chart', async () => {
    stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
        { name: 'custom-compat', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 20 },
      ],
      rows: [
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud',
          prompt: 100, completion: 50, promptPrice: 0, completionPrice: 0,
        } },
      ],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    await wrapper.findAll('button').find(b => b.attributes('title') === 'Bar chart view')!.trigger('click')
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('Ollama Cloud/kimi-k2.5')
    expect(text).toContain('$100.0000')
    expect(text).toContain('custom-compat · no usage')
    expect(text).toContain('$20.0000')
  })

  it('dims the provider chip when a subscription provider has zero usage', async () => {
    // custom-compat subscribed at $20/month but never used. Ollama Cloud
    // subscribed at $100/month with one model in use. The model row gets
    // $100 allocated; custom-compat shows up as a dimmed (opacity-50) provider
    // chip rather than a footnote line — the visual de-emphasis IS the
    // "no usage this window" signal, replacing the previous explicit
    // footnote text. Asserts (a) both chips render, (b) only the unused
    // one is dimmed, (c) the removed footnote phrasing is gone.
    stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
        { name: 'custom-compat', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 20 },
      ],
      rows: [
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud',
          prompt: 100, completion: 50, promptPrice: 0, completionPrice: 0,
        } },
      ],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    await wrapper.findAll('button').find(b => b.text() === '30d')!.trigger('click')
    await flushPromises()

    const text = wrapper.text()
    // The allocated row + both provider amounts on the chips.
    expect(text).toContain('$100')
    expect(text).toContain('$20')

    // Both provider chips render. Find them by their displayName label.
    const chips = wrapper.findAll('button[aria-pressed]')
    const customChip = chips.find(c => c.text().includes('custom-compat'))
    const ollamaChip = chips.find(c => c.text().includes('Ollama Cloud'))
    expect(customChip).toBeDefined()
    expect(ollamaChip).toBeDefined()
    // Unused provider's chip is visually dimmed AND non-clickable.
    expect(wrapper.find('[data-testid="subscription-provider-custom-compat"]').classes()).toContain('opacity-50')
    expect((customChip!.element as HTMLButtonElement).disabled).toBe(true)
    // Provider with usage stays at full opacity, but as the only one in use
    // it is not clickable either: filtering to it would show the same rows.
    expect(wrapper.find('[data-testid="subscription-provider-ollama-cloud"]').classes()).not.toContain('opacity-50')
    expect((ollamaChip!.element as HTMLButtonElement).disabled).toBe(true)

    // The previous "$X unallocated — Provider has no usage this window"
    // phrasing has been removed entirely (the dimmed chip carries that
    // signal now). The methodology disclaimer text DOES still live in
    // the DOM — but inside a hidden hover-tooltip span on the Cost
    // column header — so we don't assert against its presence here.
    expect(text).not.toContain('unallocated')
    expect(text).not.toContain('has no usage this window')
  })

  it('reasoning counts toward the allocation key but cached is not double-counted', async () => {
    // cached ⊂ prompt (it's the cache-read subset of the total input), so
    // the allocation key is prompt + completion + reasoning — cached must
    // NOT be added on top.
    // Model A: prompt 100                      → key 100
    // Model B: prompt 50 (of which cached 50) + reasoning 50 → key 100
    // Equal key → $50/$50 split of a $100 bill. If the code wrongly added
    // cached, model B's key would be 150 → a 60/40 split and "$50" would
    // not appear twice.
    stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
      ],
      rows: [],
    })
    // Raw payloads — makeUsage() can't express cached/reasoning, and we
    // need model B's cached to sit *inside* its prompt count.
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: [
        { timestamp: '2026-05-09T12:00:00Z', agentId: 1, channelType: 'web',
          usageJson: JSON.stringify({
            prompt: 100, completion: 0, total: 100, reasoning: 0, cached: 0,
            durationMs: 100, promptPrice: 0, completionPrice: 0,
            modelId: 'model-a', modelProvider: 'ollama-cloud',
          }) },
        { timestamp: '2026-05-09T12:01:00Z', agentId: 1, channelType: 'web',
          usageJson: JSON.stringify({
            prompt: 50, completion: 0, total: 50, reasoning: 50, cached: 50,
            durationMs: 100, promptPrice: 0, completionPrice: 0,
            modelId: 'model-b', modelProvider: 'ollama-cloud',
          }) },
      ],
    }))
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    await wrapper.findAll('button').find(b => b.text() === '30d')!.trigger('click')
    await flushPromises()

    const text = wrapper.text()
    // 50/50 split — "$50" appears once per row. formatStatCurrency drops
    // trailing .00 on whole-dollar values; the tight match avoids colliding
    // with substrings of larger numbers like "$500".
    const fiftyMatches = text.match(/\$50(?!\d)/g) ?? []
    expect(fiftyMatches.length).toBeGreaterThanOrEqual(2)
  })

  // ==================== Chip-click filter ====================
  //
  // Each provider chip in the Subscription header acts as a toggle
  // filter: clicking scopes the per-model table + tfoot Total to that
  // provider; clicking again clears. Chips for providers with no usage
  // are disabled so the operator can't trap themselves in an empty view.

  it('filters subscription table to one provider when its chip is clicked', async () => {
    // Two providers configured ($100 + $20 = $120 total bill). Both used.
    // Click Ollama Cloud → only its models render, tfoot Total = $100.
    stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
        { name: 'custom-compat', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 20 },
      ],
      rows: [
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud',
          prompt: 100, completion: 50, promptPrice: 0, completionPrice: 0,
        } },
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'gpt-5', modelProvider: 'custom-compat',
          prompt: 100, completion: 50, promptPrice: 0, completionPrice: 0,
        } },
      ],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    await wrapper.findAll('button').find(b => b.text() === '30d')!.trigger('click')
    await flushPromises()

    // Before filter: both models render, Total = $120.
    expect(wrapper.text()).toContain('kimi-k2.5')
    expect(wrapper.text()).toContain('gpt-5')
    expect(wrapper.text()).toContain('$120')

    // Click the Ollama Cloud chip.
    const ollamaChip = wrapper.findAll('button')
      .find(b => b.attributes('aria-pressed') !== undefined
        && b.text().includes('Ollama Cloud'))!
    expect(ollamaChip).toBeDefined()
    await ollamaChip.trigger('click')
    await flushPromises()

    const filteredText = wrapper.text()
    // After filter: only Ollama Cloud's model renders, gpt-5 is hidden.
    expect(filteredText).toContain('kimi-k2.5')
    expect(filteredText).not.toContain('gpt-5')
    // Chip itself reports its pressed state to assistive tech.
    expect(ollamaChip.attributes('aria-pressed')).toBe('true')
  })

  it('disables click on chips for providers with no usage this window', async () => {
    // custom-compat configured at $20/mo but with no rows — its chip is muted
    // and the disabled attribute is set so the operator can't select an
    // empty view. Two other providers have usage, so filtering is on.
    stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
        { name: 'together', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 10 },
        { name: 'custom-compat', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 20 },
      ],
      rows: [
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud',
          prompt: 100, completion: 50, promptPrice: 0, completionPrice: 0,
        } },
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'llama-4', modelProvider: 'together',
          prompt: 100, completion: 50, promptPrice: 0, completionPrice: 0,
        } },
      ],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()

    const chips = wrapper.findAll('button[aria-pressed]')
    const customChip = chips.find(c => c.text().includes('custom-compat'))!
    const ollamaChip = chips.find(c => c.text().includes('Ollama Cloud'))!
    expect(customChip.attributes('disabled')).toBeDefined()
    expect(ollamaChip.attributes('disabled')).toBeUndefined()
  })

  it('keeps the saved chip selections and channel filter across a reload', async () => {
    // Restored before the data loads; judged against it only once it has.
    localStorage.setItem('jclaw:chat-cost:settings', JSON.stringify({
      channel: 'web', subscriptionProvider: 'ollama-cloud', perTokenProvider: 'openrouter',
    }))
    stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
        { name: 'custom-compat', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 20 },
        { name: 'openrouter', paymentModality: 'PER_TOKEN', subscriptionMonthlyUsd: 0 },
        { name: 'together', paymentModality: 'PER_TOKEN', subscriptionMonthlyUsd: 0 },
      ],
      rows: [
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud',
          prompt: 100, completion: 50, promptPrice: 0, completionPrice: 0,
        } },
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'gpt-5', modelProvider: 'custom-compat',
          prompt: 100, completion: 50, promptPrice: 0, completionPrice: 0,
        } },
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.6', modelProvider: 'openrouter',
          prompt: 1_000_000, completion: 0, promptPrice: 1.0, completionPrice: 0,
        } },
        { agentId: 1, channelType: 'telegram', usage: {
          modelId: 'llama-4', modelProvider: 'together',
          prompt: 1_000_000, completion: 0, promptPrice: 1.0, completionPrice: 0,
        } },
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'llama-4', modelProvider: 'together',
          prompt: 1_000_000, completion: 0, promptPrice: 1.0, completionPrice: 0,
        } },
      ],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()

    const chips = wrapper.findAll('button[aria-pressed]')
    expect(chips.find(c => c.text().includes('Ollama Cloud'))!.attributes('aria-pressed')).toBe('true')
    expect(chips.find(c => c.text().includes('OpenRouter'))!.attributes('aria-pressed')).toBe('true')
    expect((wrapper.find('select[aria-label="Filter by channel"]').element as HTMLSelectElement).value).toBe('web')
  })

  it('clears the chip filter once only one subscription provider has usage', async () => {
    // Selected while both providers had usage; narrowing to agent 1 leaves
    // only Ollama Cloud in use, so the chip no longer has anything to filter.
    stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
        { name: 'custom-compat', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 20 },
      ],
      rows: [
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud',
          prompt: 100, completion: 50, promptPrice: 0, completionPrice: 0,
        } },
        { agentId: 2, channelType: 'web', usage: {
          modelId: 'gpt-5', modelProvider: 'custom-compat',
          prompt: 100, completion: 50, promptPrice: 0, completionPrice: 0,
        } },
      ],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    await wrapper.findAll('button').find(b => b.text() === '30d')!.trigger('click')
    await flushPromises()

    const ollamaChip = wrapper.findAll('button[aria-pressed]').find(c => c.text().includes('Ollama Cloud'))!
    await ollamaChip.trigger('click')
    await flushPromises()
    expect(ollamaChip.attributes('aria-pressed')).toBe('true')

    await wrapper.find('select[aria-label="Filter by agent"]').setValue('1')
    await flushPromises()

    expect(ollamaChip.attributes('aria-pressed')).toBe('false')
    expect(ollamaChip.attributes('disabled')).toBeDefined()
    wrapper.unmount()
  })

  it('charges an agent filter its share of each subscription fee', async () => {
    // Ollama Cloud ($100): main used 900 tokens, helper 100. custom-compat ($20): main only.
    stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
        { name: 'custom-compat', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 20 },
      ],
      rows: [
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud',
          prompt: 600, completion: 300, promptPrice: 0, completionPrice: 0,
        } },
        { agentId: 2, channelType: 'web', usage: {
          modelId: 'glm-5.3-flash', modelProvider: 'ollama-cloud',
          prompt: 60, completion: 40, promptPrice: 0, completionPrice: 0,
        } },
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'gpt-5', modelProvider: 'custom-compat',
          prompt: 100, completion: 50, promptPrice: 0, completionPrice: 0,
        } },
      ],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    expect(wrapper.find('tfoot').text()).toMatch(/\$120$/)

    await wrapper.find('select[aria-label="Filter by agent"]').setValue('2')
    await flushPromises()

    expect(wrapper.text()).toContain('glm-5.3-flash')
    expect(wrapper.text()).not.toContain('kimi-k2.5')
    expect(wrapper.findAll('[data-testid="subscription-no-usage-row"]')).toHaveLength(0)
    expect(wrapper.find('tfoot').text()).toMatch(/\$10$/)
    expect(wrapper.text()).toMatch(/Combined total.*\$10$/)
    wrapper.unmount()
  })

  it('counts a subscription with no usage in the Total', async () => {
    // Ollama Cloud ($100) ran; custom-compat ($20) did not, but is still billed.
    stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
        { name: 'custom-compat', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 20 },
      ],
      rows: [
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud',
          prompt: 100, completion: 50, promptPrice: 0, completionPrice: 0,
        } },
      ],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    await wrapper.findAll('button').find(b => b.text() === '30d')!.trigger('click')
    await flushPromises()

    const unused = wrapper.findAll('[data-testid="subscription-no-usage-row"]')
    expect(unused).toHaveLength(1)
    expect(unused[0]!.text()).toContain('custom-compat')
    expect(unused[0]!.text()).toContain('no usage')
    expect(unused[0]!.text()).toContain('$20')
    expect(wrapper.find('tfoot').text()).toContain('$120')
    wrapper.unmount()
  })

  it('clears the filter when the active chip is clicked a second time', async () => {
    // Toggle semantics — click once to filter, click again to clear.
    // After the second click both models reappear and aria-pressed is
    // back to "false".
    stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
        { name: 'custom-compat', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 20 },
      ],
      rows: [
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud',
          prompt: 100, completion: 50, promptPrice: 0, completionPrice: 0,
        } },
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'gpt-5', modelProvider: 'custom-compat',
          prompt: 100, completion: 50, promptPrice: 0, completionPrice: 0,
        } },
      ],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()

    const ollamaChip = wrapper.findAll('button')
      .find(b => b.attributes('aria-pressed') !== undefined
        && b.text().includes('Ollama Cloud'))!
    await ollamaChip.trigger('click')
    await flushPromises()
    expect(wrapper.text()).not.toContain('gpt-5')

    await ollamaChip.trigger('click')
    await flushPromises()
    // Both models back in view; chip aria-pressed flips to false.
    expect(wrapper.text()).toContain('kimi-k2.5')
    expect(wrapper.text()).toContain('gpt-5')
    expect(ollamaChip.attributes('aria-pressed')).toBe('false')
  })

  it('renders subscription bars when view is switched to chart', async () => {
    // Chart view should show a horizontal bar per subscription model
    // with usage, just like the per-token chart. Two models split a
    // $100 bill 75/25 → both labels visible, both with allocated cost
    // formatted to the chart's $0.0000 precision.
    stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
      ],
      rows: [
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud',
          prompt: 500, completion: 250, promptPrice: 0, completionPrice: 0,
        } },
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'gemini-3-flash', modelProvider: 'ollama-cloud',
          prompt: 200, completion: 50, promptPrice: 0, completionPrice: 0,
        } },
      ],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    await wrapper.findAll('button').find(b => b.text() === '30d')!.trigger('click')
    await flushPromises()

    // Flip to chart view. The toggle is in the header; the bar-chart
    // button has title="Bar chart view".
    const chartBtn = wrapper.findAll('button')
      .find(b => b.attributes('title') === 'Bar chart view')!
    expect(chartBtn).toBeDefined()
    await chartBtn.trigger('click')
    await flushPromises()

    const text = wrapper.text()
    // Both subscription models render as chart rows.
    expect(text).toContain('kimi-k2.5')
    expect(text).toContain('gemini-3-flash')
    // No tfoot Total row should be present in chart view (which would
    // surface the "TOTAL" string from the table tbody/tfoot).
    expect(wrapper.findAll('tfoot')).toHaveLength(0)
  })

  it('color-keys subscription chart bars by provider via a leading swatch', async () => {
    // Two different providers → their swatch elements pick up two
    // different bg-* classes from the palette. We assert distinctness
    // rather than exact color, so the palette can be reordered without
    // breaking the test.
    stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
        { name: 'custom-compat', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 20 },
      ],
      rows: [
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud',
          prompt: 500, completion: 250, promptPrice: 0, completionPrice: 0,
        } },
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'gpt-5', modelProvider: 'custom-compat',
          prompt: 100, completion: 50, promptPrice: 0, completionPrice: 0,
        } },
      ],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    await wrapper.findAll('button').find(b => b.text() === '30d')!.trigger('click')
    await flushPromises()
    const chartBtn = wrapper.findAll('button')
      .find(b => b.attributes('title') === 'Bar chart view')!
    await chartBtn.trigger('click')
    await flushPromises()

    // Each swatch div carries title=<provider label>; we use that to
    // pick out the two swatch divs and read their class attributes.
    // The two providers should resolve to two different bg-* tokens
    // from the palette.
    const swatches = wrapper.findAll('div')
      .filter(d => d.attributes('title') === 'Ollama Cloud'
        || d.attributes('title') === 'custom-compat')
    expect(swatches.length).toBeGreaterThanOrEqual(2)
    const classByProvider = new Map<string, string>()
    for (const s of swatches) {
      const provider = s.attributes('title')!
      const klass = s.attributes('class') ?? ''
      const bgToken = klass.split(/\s+/).find(t => t.startsWith('bg-'))
      if (bgToken) classByProvider.set(provider, bgToken)
    }
    expect(classByProvider.get('Ollama Cloud')).toBeDefined()
    expect(classByProvider.get('custom-compat')).toBeDefined()
    expect(classByProvider.get('Ollama Cloud')).not.toBe(classByProvider.get('custom-compat'))
  })

  it('chip cards share the same swatch color as their chart bars', async () => {
    // For each provider, the chip's leading swatch band and the
    // corresponding chart bar's swatch overlay should resolve to the
    // exact same bg-* token, so operators can match chip ↔ bar by
    // color. Asserted in chart view because that's where the bars
    // are rendered.
    stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
        { name: 'custom-compat', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 20 },
      ],
      rows: [
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud',
          prompt: 500, completion: 250, promptPrice: 0, completionPrice: 0,
        } },
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'gpt-5', modelProvider: 'custom-compat',
          prompt: 100, completion: 50, promptPrice: 0, completionPrice: 0,
        } },
      ],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    await wrapper.findAll('button').find(b => b.text() === '30d')!.trigger('click')
    await flushPromises()
    const chartBtn = wrapper.findAll('button')
      .find(b => b.attributes('title') === 'Bar chart view')!
    await chartBtn.trigger('click')
    await flushPromises()

    function extractBg(klass: string | undefined): string | undefined {
      return klass?.split(/\s+/).find(t => t.startsWith('bg-'))
    }

    // Chip's leading swatch is the band on its left edge.
    const swatchOf = (name: string) => wrapper.find(`[data-testid="subscription-provider-${name}"] [data-testid="provider-swatch"]`)
    const ollamaChipColor = extractBg(swatchOf('ollama-cloud').attributes('class'))
    const customChipColor = extractBg(swatchOf('custom-compat').attributes('class'))

    // Bar swatches are findable by title=<provider name>.
    const ollamaBarSwatch = wrapper.findAll('div')
      .find(d => d.attributes('title') === 'Ollama Cloud')!
    const openaiBarSwatch = wrapper.findAll('div')
      .find(d => d.attributes('title') === 'custom-compat')!
    const ollamaBarColor = extractBg(ollamaBarSwatch.attributes('class'))
    const openaiBarColor = extractBg(openaiBarSwatch.attributes('class'))

    expect(ollamaChipColor).toBeDefined()
    expect(customChipColor).toBeDefined()
    expect(ollamaChipColor).toBe(ollamaBarColor)
    expect(customChipColor).toBe(openaiBarColor)
  })

  it('renders the per-provider swatch on subscription table rows too', async () => {
    // The swatch should appear in the model name cell in both table
    // and chart views so the operator's color memory carries over
    // when they flip between them. Asserted in table view (the
    // default) because that's the case the user flagged as missing.
    stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
        { name: 'custom-compat', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 20 },
      ],
      rows: [
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud',
          prompt: 500, completion: 250, promptPrice: 0, completionPrice: 0,
        } },
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'gpt-5', modelProvider: 'custom-compat',
          prompt: 100, completion: 50, promptPrice: 0, completionPrice: 0,
        } },
      ],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    await wrapper.findAll('button').find(b => b.text() === '30d')!.trigger('click')
    await flushPromises()

    // Each provider should have at least one swatch element in the
    // rendered DOM whose title attribute points to it — the swatch in
    // the table row's model cell. (Chip swatches don't carry a title
    // since the chip label already names the provider next to them.)
    const ollamaSwatches = wrapper.findAll('span, div')
      .filter(el => el.attributes('title') === 'Ollama Cloud')
    const openaiSwatches = wrapper.findAll('span, div')
      .filter(el => el.attributes('title') === 'custom-compat')
    expect(ollamaSwatches.length).toBeGreaterThanOrEqual(1)
    expect(openaiSwatches.length).toBeGreaterThanOrEqual(1)
  })

  it('selected chip border matches its swatch color', async () => {
    // Selection cue is the provider's own color, used as the chip
    // border — so the chip and its swatch share one color identity in
    // both states (the swatch is always shown; the border switches
    // from neutral to that color when active). Assertion: for a given
    // provider, the chip's border-<color>-500 token shares its color
    // stem with the swatch's bg-<color>-500 token.
    stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
        { name: 'custom-compat', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 20 },
      ],
      rows: [
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud',
          prompt: 100, completion: 50, promptPrice: 0, completionPrice: 0,
        } },
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'gpt-5', modelProvider: 'custom-compat',
          prompt: 100, completion: 50, promptPrice: 0, completionPrice: 0,
        } },
      ],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()

    const ollamaChip = wrapper.findAll('button')
      .find(b => b.attributes('aria-pressed') !== undefined
        && b.text().includes('Ollama Cloud'))!
    await ollamaChip.trigger('click')
    await flushPromises()

    // After click, the chip carries the active provider's border token.
    const chipClasses = (wrapper.find('[data-testid="subscription-provider-ollama-cloud"]').attributes('class') ?? '').split(/\s+/)
    const borderToken = chipClasses.find(t => /^border-[a-z]+-500$/.test(t))
    expect(borderToken).toBeDefined()

    // Same color stem as the swatch on the table row's model cell.
    const swatchEl = wrapper.findAll('span, div')
      .find(el => el.attributes('title') === 'Ollama Cloud')!
    const swatchClasses = (swatchEl.attributes('class') ?? '').split(/\s+/)
    const swatchToken = swatchClasses.find(t => /^bg-[a-z]+-500$/.test(t))
    expect(swatchToken).toBeDefined()

    const borderStem = borderToken!.replace(/^border-/, '').replace(/-500$/, '')
    const swatchStem = swatchToken!.replace(/^bg-/, '').replace(/-500$/, '')
    expect(borderStem).toBe(swatchStem)
  })

  // ==================== Effective $/1M + break-even (scope C) ====================
  //
  // Each subscription card re-expresses the flat fee as a per-token rate
  // (fee ÷ tokens served × 1M) so it can be eyeballed against per-token
  // providers, and shows the monthly token volume at which the
  // subscription starts beating the operator's realized per-token rate.

  it('shows the effective $/1M rate and break-even on a subscription card', async () => {
    // Ollama Cloud $100/mo serving 10M tokens → effective $10.00/1M.
    // A per-token provider (OpenRouter) bills $1.00 for 1M tokens →
    // realized reference rate $1.00/1M. Break-even = $100 ÷ $1.00/1M ×
    // 1M = 100M tokens/month.
    stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
        { name: 'openrouter', paymentModality: 'PER_TOKEN', subscriptionMonthlyUsd: 0 },
      ],
      rows: [
        // Subscription side: 10M tokens, zero per-token price keeps it in
        // the SUBSCRIPTION partition.
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud',
          prompt: 10_000_000, completion: 0, promptPrice: 0, completionPrice: 0,
        } },
        // Per-token side: $1.00 over 1M tokens → $1.00/1M reference rate.
        { agentId: 2, channelType: 'web', usage: {
          modelId: 'gpt-4.1', modelProvider: 'openrouter',
          prompt: 1_000_000, completion: 0, promptPrice: 1.0, completionPrice: 0,
        } },
      ],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    await wrapper.findAll('button').find(b => b.text() === '30d')!.trigger('click')
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('$10.00/1M')
    expect(text).toContain('break-even 100.0M/mo')
  })

  it('does not double-count cached tokens in the break-even reference rate', async () => {
    // Regression for the cached double-count: cached ⊂ prompt, so the
    // realized per-token rate divides cost by prompt + completion +
    // reasoning, NOT + cached.
    // Per-token: prompt 1,000,000 (cached 600,000, free reads) → uncached
    // 400,000 × $1.0/1M = $0.40 over 1,000,000 throughput tokens →
    // $0.40/1M reference. Break-even = $100 ÷ $0.40/1M = 250.0M tok/mo.
    // If cached were wrongly added, the denominator would be 1,600,000 →
    // $0.25/1M → 400.0M, which this asserts against.
    stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
        { name: 'openrouter', paymentModality: 'PER_TOKEN', subscriptionMonthlyUsd: 0 },
      ],
      rows: [],
    })
    // Raw payloads — UsagePartial can't express cached / cachedReadPrice.
    registerEndpoint('/api/metrics/cost', () => ({
      since: '2026-04-10T00:00:00Z',
      rows: [
        { timestamp: '2026-05-09T12:00:00Z', agentId: 1, channelType: 'web',
          usageJson: JSON.stringify({
            prompt: 10_000_000, completion: 0, total: 10_000_000, reasoning: 0, cached: 0,
            durationMs: 100, promptPrice: 0, completionPrice: 0,
            modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud',
          }) },
        { timestamp: '2026-05-09T12:01:00Z', agentId: 2, channelType: 'web',
          usageJson: JSON.stringify({
            prompt: 1_000_000, completion: 0, total: 1_000_000, reasoning: 0, cached: 600_000,
            durationMs: 100, promptPrice: 1.0, completionPrice: 0, cachedReadPrice: 0,
            modelId: 'gpt-4.1', modelProvider: 'openrouter',
          }) },
      ],
    }))
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    await wrapper.findAll('button').find(b => b.text() === '30d')!.trigger('click')
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('break-even 250.0M/mo')
    expect(text).not.toContain('break-even 400.0M/mo')
  })

  it('omits break-even when there is no per-token activity to compare against', async () => {
    // Effective rate still renders (it needs only the fee and the
    // subscription's own tokens), but with no per-token spend there's no
    // reference rate, so the break-even line is suppressed rather than
    // compared against nothing.
    stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
      ],
      rows: [
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud',
          prompt: 10_000_000, completion: 0, promptPrice: 0, completionPrice: 0,
        } },
      ],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    await wrapper.findAll('button').find(b => b.text() === '30d')!.trigger('click')
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('$10.00/1M')
    expect(text).not.toContain('break-even')
  })

  it('shows just the fee on a subscription card with zero usage this window', async () => {
    // custom-compat subscribed but unused → its card carries the bare fee with no
    // derived figures (effective rate is undefined with zero tokens). The
    // used Ollama Cloud card does carry the effective rate.
    stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
        { name: 'custom-compat', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 20 },
      ],
      rows: [
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud',
          prompt: 10_000_000, completion: 0, promptPrice: 0, completionPrice: 0,
        } },
      ],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    await wrapper.findAll('button').find(b => b.text() === '30d')!.trigger('click')
    await flushPromises()

    // Unused provider's card: no per-token rate line.
    expect(wrapper.find('[data-testid="subscription-provider-custom-compat"]').text()).not.toContain('/1M')
    // Used provider's card: effective rate present.
    expect(wrapper.find('[data-testid="subscription-provider-ollama-cloud"]').text()).toContain('$10.00/1M')
  })

  // ==================== Per-token provider cards ====================
  //
  // The per-token section gets the same card treatment as subscription:
  // a per-provider rollup chip showing total spend + average $/1M, and
  // clicking it scopes the per-token table/chart/totals to that provider.

  it('renders a per-token provider card with total cost and average $/1M', async () => {
    // OpenRouter billing $1.00 over 1M throughput tokens → $1.00/1M avg.
    stubSubscriptionFixture({
      providers: [
        { name: 'openrouter', paymentModality: 'PER_TOKEN', subscriptionMonthlyUsd: 0 },
      ],
      rows: [
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.6', modelProvider: 'openrouter',
          prompt: 1_000_000, completion: 0, promptPrice: 1.0, completionPrice: 0,
        } },
      ],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    await wrapper.findAll('button').find(b => b.text() === '30d')!.trigger('click')
    await flushPromises()

    const card = wrapper.find('[data-testid="per-token-provider-openrouter"]')
    expect(card.find('[data-testid="per-token-filter-openrouter"]').text()).toBe('OpenRouter$1')
    expect(card.text()).toContain('$1.00/1M')
  })

  it('does not filter on a per-token card when only one provider has paid activity', async () => {
    stubSubscriptionFixture({
      providers: [
        { name: 'openrouter', paymentModality: 'PER_TOKEN', subscriptionMonthlyUsd: 0 },
      ],
      rows: [
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.6', modelProvider: 'openrouter',
          prompt: 1_000_000, completion: 0, promptPrice: 1.0, completionPrice: 0,
        } },
      ],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()

    const card = wrapper.findAll('button[aria-pressed]').find(c => c.text().includes('OpenRouter'))!
    expect(card.attributes('disabled')).toBeDefined()
    expect(card.classes()).not.toContain('cursor-pointer')
  })

  it('scopes the per-token table to one provider on card click, and clears on re-click', async () => {
    // Two per-token providers, each with one paid model. Click OpenRouter →
    // only its model stays in the table; click again → custom-compat's returns.
    stubSubscriptionFixture({
      providers: [
        { name: 'openrouter', paymentModality: 'PER_TOKEN', subscriptionMonthlyUsd: 0 },
        { name: 'custom-compat', paymentModality: 'PER_TOKEN', subscriptionMonthlyUsd: 0 },
      ],
      rows: [
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.6', modelProvider: 'openrouter',
          prompt: 1_000_000, completion: 0, promptPrice: 1.0, completionPrice: 0,
        } },
        { agentId: 2, channelType: 'web', usage: {
          modelId: 'gpt-4.1', modelProvider: 'custom-compat',
          prompt: 1_000_000, completion: 0, promptPrice: 2.0, completionPrice: 0,
        } },
      ],
    })
    const wrapper = await mountSuspended(ChatCostSection, {
      props: { agents: STUB_AGENTS },
    })
    await flushPromises()
    await wrapper.findAll('button').find(b => b.text() === '30d')!.trigger('click')
    await flushPromises()

    // Both per-token models render to start.
    expect(wrapper.text()).toContain('kimi-k2.6')
    expect(wrapper.text()).toContain('gpt-4.1')

    const orChip = wrapper.findAll('button[aria-pressed]').find(c => c.text().includes('OpenRouter'))!
    await orChip.trigger('click')
    await flushPromises()
    // Table scoped to OpenRouter — the custom-compat model row (gpt-4.1) is gone.
    // custom-compat's *card* still renders, but it carries no model id.
    expect(wrapper.text()).toContain('kimi-k2.6')
    expect(wrapper.text()).not.toContain('gpt-4.1')
    expect(orChip.attributes('aria-pressed')).toBe('true')

    await orChip.trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('gpt-4.1')
    expect(orChip.attributes('aria-pressed')).toBe('false')
  })

  describe('a provider chip\'s figures explain themselves on hover, focus and tap (JF-1383)', () => {
    const tooltip = () => document.body.querySelector('[role="tooltip"]')?.textContent
    const triggerOf = (testid: string) => document.body.querySelector<HTMLButtonElement>(`[data-testid="${testid}"]`)!

    async function focusTip(testid: string) {
      if (tooltip() !== undefined) {
        document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
        await until(() => tooltip() === undefined)
      }
      triggerOf(testid).focus()
      triggerOf(testid).dispatchEvent(new FocusEvent('focus'))
      await until(() => tooltip() !== undefined)
      return tooltip()
    }

    // Ollama Cloud, with no published rates here: $100/mo serving 10M tokens; OpenRouter bills $1.00 for 1M.
    const subscriptionAndPerToken = () => stubSubscriptionFixture({
      providers: [
        { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 100 },
        { name: 'openrouter', paymentModality: 'PER_TOKEN', subscriptionMonthlyUsd: 0 },
      ],
      rows: [
        { agentId: 1, channelType: 'web', usage: {
          modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud',
          prompt: 10_000_000, completion: 0, promptPrice: 0, completionPrice: 0,
        } },
        { agentId: 2, channelType: 'web', usage: {
          modelId: 'gpt-4.1', modelProvider: 'openrouter',
          prompt: 1_000_000, completion: 0, promptPrice: 1.0, completionPrice: 0,
        } },
      ],
    })

    async function mountThirtyDays() {
      const wrapper = await mountSuspended(ChatCostSection, { props: { agents: STUB_AGENTS }, attachTo: document.body })
      await flushPromises()
      await wrapper.findAll('button').find(b => b.text() === '30d')!.trigger('click')
      await flushPromises()
      return wrapper
    }

    it('opens a subscription chip\'s effective rate and break-even on keyboard focus, with no title left on the chip', async () => {
      subscriptionAndPerToken()
      const wrapper = await mountThirtyDays()
      try {
        const chip = wrapper.find('[data-testid="subscription-provider-ollama-cloud"]')
        expect(chip.findAll('[title]')).toHaveLength(0)
        expect(chip.attributes('title')).toBeUndefined()
        expect(triggerOf('subscription-effective-rate-ollama-cloud').textContent!.trim()).toBe('≈ $10.00/1M')
        expect(await focusTip('subscription-effective-rate-ollama-cloud')).toBe('Effective rate — Ollama Cloud\'s window fee '
          + '÷ all 10.0M tokens it served this window. Compare against a per-token provider\'s published $/1M.')
        expect(triggerOf('subscription-break-even-ollama-cloud').textContent!.trim()).toBe('break-even 100.0M/mo')
        expect(await focusTip('subscription-break-even-ollama-cloud')).toBe('Break-even — at your $1.00/1M per-token '
          + 'rate, this subscription is the cheaper option above ~100.0M tokens/month.')
      }
      finally {
        wrapper.unmount()
      }
    })

    it('opens a per-token chip\'s average rate on keyboard focus, with no title left on the chip', async () => {
      subscriptionAndPerToken()
      const wrapper = await mountThirtyDays()
      try {
        const chip = wrapper.find('[data-testid="per-token-provider-openrouter"]')
        expect(chip.findAll('[title]')).toHaveLength(0)
        expect(chip.attributes('title')).toBeUndefined()
        expect(triggerOf('per-token-average-rate-openrouter').textContent!.trim()).toBe('≈ $1.00/1M')
        expect(await focusTip('per-token-average-rate-openrouter')).toBe('Average rate — OpenRouter\'s total per-token '
          + 'spend ÷ its prompt + completion + reasoning tokens this window.')
      }
      finally {
        wrapper.unmount()
      }
    })

    it('nests no button in another: each chip\'s filter holds only its name and amount, its figures beside it', async () => {
      subscriptionAndPerToken()
      const wrapper = await mountThirtyDays()
      try {
        expect(wrapper.findAll('button button')).toHaveLength(0)
        expect(wrapper.find('[data-testid="subscription-filter-ollama-cloud"]').text()).toBe('Ollama Cloud$100')
        expect(wrapper.find('[data-testid="per-token-filter-openrouter"]').text()).toBe('OpenRouter$1')
      }
      finally {
        wrapper.unmount()
      }
    })

    it('toggles a figure\'s tip on a tap without touching the filter, which its own button still toggles', async () => {
      // Two per-token providers with spend, so the chips filter.
      stubSubscriptionFixture({
        providers: [
          { name: 'openrouter', paymentModality: 'PER_TOKEN', subscriptionMonthlyUsd: 0 },
          { name: 'custom-compat', paymentModality: 'PER_TOKEN', subscriptionMonthlyUsd: 0 },
        ],
        rows: [
          { agentId: 1, channelType: 'web', usage: {
            modelId: 'kimi-k2.6', modelProvider: 'openrouter',
            prompt: 1_000_000, completion: 0, promptPrice: 1.0, completionPrice: 0,
          } },
          { agentId: 2, channelType: 'web', usage: {
            modelId: 'gpt-4.1', modelProvider: 'custom-compat',
            prompt: 1_000_000, completion: 0, promptPrice: 2.0, completionPrice: 0,
          } },
        ],
      })
      const wrapper = await mountThirtyDays()
      try {
        const filter = () => wrapper.find('[data-testid="per-token-filter-openrouter"]')
        const tap = () => triggerOf('per-token-average-rate-openrouter')
          .dispatchEvent(new PointerEvent('click', { bubbles: true, pointerType: 'touch' }))
        expect(filter().attributes('disabled')).toBeUndefined()

        tap()
        await until(() => tooltip() !== undefined)
        expect(tooltip()).toBe('Average rate — OpenRouter\'s total per-token spend ÷ its prompt + completion + reasoning '
          + 'tokens this window.')
        expect(filter().attributes('aria-pressed')).toBe('false')
        expect(wrapper.text()).toContain('gpt-4.1')
        tap()
        await until(() => tooltip() === undefined)

        await filter().trigger('click')
        await flushPromises()
        expect(filter().attributes('aria-pressed')).toBe('true')
        expect(wrapper.text()).not.toContain('gpt-4.1')
      }
      finally {
        wrapper.unmount()
      }
    })
  })

  describe('the line under the subscription strip (JF-1289)', () => {
    // A $0 fee keeps the subscription off the table (only a billed fee gets a "no usage" row), so the strip shows
    // with nothing else below it unless the window has use.
    const zeroFeeSubscription = { name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION' as const, subscriptionMonthlyUsd: 0 }
    const strip = (w: Awaited<ReturnType<typeof mountSuspended>>) => w.find('[data-testid="subscription-strip"]')

    it('draws the line when the window has only free use, as the Combined Total below it shows', async () => {
      stubSubscriptionFixture({
        providers: [zeroFeeSubscription],
        rows: [{ agentId: 2, channelType: 'whatsapp', usage: {
          modelId: 'qwen4-35b-a3b', modelProvider: 'llama-cpp', prompt: 1000, completion: 50, promptPrice: 0, completionPrice: 0,
        } }],
      })
      const wrapper = await mountSuspended(ChatCostSection, { props: { agents: STUB_AGENTS } })
      await flushPromises()

      expect(wrapper.find('[data-testid="chat-cost-free"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="combined-total"]').exists()).toBe(true)
      expect(strip(wrapper).classes()).toEqual(['mt-6', 'mb-6', 'border-b', 'border-border'])
    })

    it('draws the line when the window has per-token use', async () => {
      stubSubscriptionFixture({
        providers: [zeroFeeSubscription],
        rows: [{ agentId: 2, channelType: 'web', usage: { modelId: 'gpt-4.1', modelProvider: 'custom-compat' } }],
      })
      const wrapper = await mountSuspended(ChatCostSection, { props: { agents: STUB_AGENTS } })
      await flushPromises()

      expect(wrapper.find('[data-testid="per-token-cost-gpt-4.1"]').exists()).toBe(true)
      expect(wrapper.find('[data-testid="chat-cost-free"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="combined-total"]').exists()).toBe(true)
      expect(strip(wrapper).classes()).toEqual(['mt-6', 'mb-6', 'border-b', 'border-border'])
    })

    it('draws the line when the only row below it is a billed subscription with no use', async () => {
      stubSubscriptionFixture({
        providers: [{ name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 20 }],
        rows: [],
      })
      const wrapper = await mountSuspended(ChatCostSection, { props: { agents: STUB_AGENTS } })
      await flushPromises()

      expect(wrapper.findAll('[data-testid="subscription-no-usage-row"]')).toHaveLength(1)
      expect(wrapper.find('[data-testid="combined-total"]').exists()).toBe(true)
      expect(strip(wrapper).classes()).toEqual(['mt-6', 'mb-6', 'border-b', 'border-border'])
    })

    it('draws no line when the window has no use and nothing to total', async () => {
      stubSubscriptionFixture({ providers: [zeroFeeSubscription], rows: [] })
      const wrapper = await mountSuspended(ChatCostSection, { props: { agents: STUB_AGENTS } })
      await flushPromises()

      expect(strip(wrapper).exists()).toBe(true)
      expect(wrapper.find('[data-testid="combined-total"]').exists()).toBe(false)
      expect(strip(wrapper).classes()).toEqual(['mt-6', 'mb-6'])
    })
  })

  describe('provider colors (JF-1290)', () => {
    const use = (modelId: string, modelProvider: string, price: number) =>
      ({ agentId: 2, channelType: 'web', usage: { modelId, modelProvider, promptPrice: price, completionPrice: price } })
    const color = (w: Awaited<ReturnType<typeof mountSuspended>>, card: string) =>
      w.find(`[data-testid="${card}"] [data-testid="provider-swatch"]`).classes().filter((c: string) => c.startsWith('bg-'))

    it('gives two providers with only free use different colors', async () => {
      stubSubscriptionFixture({ providers: [], rows: [use('qwen4-35b-a3b', 'llama-cpp', 0), use('google/gemma-4:free', 'openrouter', 0)] })
      const wrapper = await mountSuspended(ChatCostSection, { props: { agents: STUB_AGENTS } })
      await flushPromises()

      expect(color(wrapper, 'free-provider-llama-cpp')).toEqual(['bg-sky-500'])
      expect(color(wrapper, 'free-provider-openrouter')).toEqual(['bg-amber-500'])
    })

    it('gives a provider in both the Free and Per-token sections one color in both', async () => {
      stubSubscriptionFixture({
        providers: [],
        rows: [
          use('qwen4-35b-a3b', 'llama-cpp', 0),
          use('google/gemma-4:free', 'openrouter', 0),
          use('deepseek/deepseek-v4.1-flash', 'openrouter', 0.5),
        ],
      })
      const wrapper = await mountSuspended(ChatCostSection, { props: { agents: STUB_AGENTS } })
      await flushPromises()

      expect(color(wrapper, 'free-provider-openrouter')).toEqual(['bg-amber-500'])
      expect(color(wrapper, 'per-token-provider-openrouter')).toEqual(['bg-amber-500'])
      expect(color(wrapper, 'free-provider-llama-cpp')).toEqual(['bg-sky-500'])
    })

    it('gives a subscription and a provider with only free use different colors', async () => {
      stubSubscriptionFixture({
        providers: [{ name: 'ollama-cloud', paymentModality: 'SUBSCRIPTION', subscriptionMonthlyUsd: 20 }],
        rows: [use('qwen4-35b-a3b', 'llama-cpp', 0)],
      })
      const wrapper = await mountSuspended(ChatCostSection, { props: { agents: STUB_AGENTS } })
      await flushPromises()

      expect(color(wrapper, 'free-provider-llama-cpp')).toEqual(['bg-sky-500'])
      expect(color(wrapper, 'subscription-provider-ollama-cloud')).toEqual(['bg-amber-500'])
    })

    it('leaves a free row with no provider neutral, and shifts no other provider\'s color', async () => {
      registerEndpoint('/api/providers', () => [])
      const free = (modelId: string, modelProvider?: string) => ({
        timestamp: '2026-05-09T12:00:00Z', agentId: 2, channelType: 'web',
        usageJson: JSON.stringify({ prompt: 100, completion: 10, total: 110, reasoning: 0, cached: 0, durationMs: 1,
          promptPrice: 0, completionPrice: 0, modelId, ...(modelProvider ? { modelProvider } : {}) }),
      })
      registerEndpoint('/api/metrics/cost', () => ({ since: '2026-04-10T00:00:00Z', rows: [free('mystery-model'), free('qwen4-35b-a3b', 'llama-cpp')] }))
      const wrapper = await mountSuspended(ChatCostSection, { props: { agents: STUB_AGENTS } })
      await flushPromises()

      expect(color(wrapper, 'free-provider-(unknown)')).toEqual(['bg-fg-muted'])
      expect(color(wrapper, 'free-provider-llama-cpp')).toEqual(['bg-sky-500'])
    })
  })
})
