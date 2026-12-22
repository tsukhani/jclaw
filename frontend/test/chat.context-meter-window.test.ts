import { describe, it, expect, vi, beforeEach, afterEach, afterAll } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import Chat from '~/pages/chat.vue'
import { serveConversation } from './conversation-endpoint'
import { fakeConversationStreams } from './conversation-stream'

// The chat header's meter beside a model whose server reported a smaller window than Settings lists (JF-1275).

vi.mock('~/composables/useEventBus', () => ({
  useEventBus: () => ({ on: () => {}, off: () => {}, onEvent: () => {}, onOpen: () => {} }),
}))

afterAll(() => {
  for (const level of ['error', 'warn', 'log'] as const) vi.spyOn(console, level).mockImplementation(() => {})
})

beforeEach(() => {
  fakeConversationStreams()
  clearNuxtData()
  registerEndpoint('/api/agents', () => [
    { id: 1, name: 'main', modelProvider: 'llama-local', modelId: 'qwen3',
      enabled: true, isMain: true, thinkingMode: null, providerConfigured: true },
  ])
  registerEndpoint('/api/config', () => ({
    entries: [
      { key: 'provider.llama-local.baseUrl', value: 'http://127.0.0.1:8080/v1' },
      { key: 'provider.llama-local.models', value: '[{"id":"qwen3","name":"Qwen3","contextWindow":262144}]' },
    ],
  }))
  registerEndpoint('/api/conversations', () => [
    { id: 5, agentId: 1, channelType: 'web', compactionCount: 0, messageRowCount: 2, userPromptCount: 1 },
  ])
  registerEndpoint('/api/conversations/5/queue', () => ({ busy: false, queueSize: 0 }))
  registerEndpoint('/api/conversations/5/compactions', () => [])
  registerEndpoint('/api/subagent-runs', () => [])
  registerEndpoint('/api/mcp-servers/elicitations', () => [])
})

afterEach(() => {
  vi.restoreAllMocks()
})

/** The meter's window and summary point once the conversation's latest reply recorded {@code usage}. */
async function meterAfterAReplyWith(usage: Record<string, unknown>) {
  serveConversation(5, [
    { id: 1, role: 'user', content: 'plan the trip', createdAt: '2026-12-22T10:00:01Z' },
    { id: 2, role: 'assistant', content: 'Here is the plan.', createdAt: '2026-12-22T10:00:02Z',
      usage: { prompt: 20_000, completion: 300, lastPrompt: 20_000, lastCompletion: 300, ...usage } },
  ])
  const component = await mountSuspended(Chat)
  await flushPromises()
  await (component.vm as unknown as { loadConversation: (id: number) => Promise<void> }).loadConversation(5)
  await flushPromises()
  const meter = component.findComponent({ name: 'ChatContextMeter' })
  return { window: meter.props('contextWindow'), compactAt: meter.props('compactAt') }
}

describe('the context meter beside a window the server reported', () => {
  it('fills toward the summary point worked out on the smaller window the selected model\'s reply ran on', async () => {
    expect(await meterAfterAReplyWith({ modelProvider: 'llama-local', modelId: 'qwen3', contextWindow: 32_768,
      listedWindow: 262_144, compactAt: 16_384 })).toEqual({ window: 32_768, compactAt: 16_384 })
  })

  it('fills toward the window Settings lists once it lists another than the reply ran beside', async () => {
    expect(await meterAfterAReplyWith({ modelProvider: 'llama-local', modelId: 'qwen3', contextWindow: 32_768,
      listedWindow: 131_072, compactAt: 16_384 })).toEqual({ window: 262_144, compactAt: null })
  })

  it('fills toward the window Settings lists once it was raised past the one the reply ran on', async () => {
    expect(await meterAfterAReplyWith({ modelProvider: 'llama-local', modelId: 'qwen3', contextWindow: 32_768,
      compactAt: 16_384 })).toEqual({ window: 262_144, compactAt: null })
  })

  it('keeps the listed window and its summary point for a reply that ran on it', async () => {
    expect(await meterAfterAReplyWith({ modelProvider: 'llama-local', modelId: 'qwen3', contextWindow: 262_144,
      compactAt: 131_072 })).toEqual({ window: 262_144, compactAt: 131_072 })
  })

  it('shows no summary point a reply on another model worked out on its smaller window', async () => {
    expect(await meterAfterAReplyWith({ modelProvider: 'llama-local', modelId: 'gemma3', contextWindow: 32_768,
      listedWindow: 262_144, compactAt: 16_384 })).toEqual({ window: 262_144, compactAt: null })
  })
})
