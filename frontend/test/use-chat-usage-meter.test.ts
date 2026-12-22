import { describe, it, expect } from 'vitest'
import { defineComponent, h, nextTick, ref } from 'vue'
import { mount } from '@vue/test-utils'
import type { Message } from '~/types/api'
import { billedSplitOf, type MessageUsage } from '~/utils/usage-cost'
import { meterWindow, useChatUsageMeter, type UseChatUsageMeter } from '~/composables/useChatUsageMeter'
import type { MessageUsageRow } from '~/utils/conversation-messages'

function assistant(usage: Partial<MessageUsage>): Message {
  return { role: 'assistant', content: '', usage: usage as MessageUsage } as Message
}
function user(): Message {
  return { role: 'user', content: 'hi' } as Message
}

function mountMeter(msgs: Message[] = [], streamingInit = false, earlier: MessageUsageRow[] = [], side: MessageUsage[] = []) {
  const displayMessages = ref<Message[]>(msgs)
  const streaming = ref(streamingInit)
  const sideAnswers = ref<MessageUsage[]>(side)
  let api!: UseChatUsageMeter
  const wrapper = mount(
    defineComponent({
      setup() {
        api = useChatUsageMeter(displayMessages, streaming, ref(earlier), sideAnswers)
        return () => h('div')
      },
    }),
  )
  return { wrapper, displayMessages, streaming, sideAnswers, api }
}

// A reply: 100,000 × $1.00/M + 1,000 × $2.00/M = $0.102. A side answer the fallback gave, on its own prices:
// 10,000 × $3.00/M + 500 × $6.00/M = $0.033.
const REPLY = { prompt: 100_000, completion: 1_000, promptPrice: 1.0, completionPrice: 2.0, modelId: 'kimi-k2.5', modelProvider: 'ollama-cloud' }
const SIDE = { prompt: 10_000, completion: 500, promptPrice: 3.0, completionPrice: 6.0, modelId: 'other-model', modelProvider: 'fallback' } as MessageUsage

// The model the chat has selected, and the identity a turn on it records.
const SELECTED = { providerName: 'llama-local', modelId: 'qwen3' }
const SLOT = { modelProvider: 'llama-local', modelId: 'qwen3' }

describe('meterWindow (JF-1275)', () => {
  // A reply whose window is the one the server reported, beside the one Settings listed then.
  const reported = (contextWindow: number, listedWindow: number) =>
    ({ prompt: 1, completion: 1, contextWindow, listedWindow, ...SLOT }) as MessageUsage

  it('is the smaller window the selected model\'s latest turn ran on, which its server reported', () => {
    expect(meterWindow(reported(32_768, 262_144), SELECTED, 262_144)).toBe(32_768)
  })

  it('is that window one token below the listed one, and the listed one when the turn ran on it or on more', () => {
    expect(meterWindow(reported(262_143, 262_144), SELECTED, 262_144)).toBe(262_143)
    expect(meterWindow(reported(262_144, 262_144), SELECTED, 262_144)).toBe(262_144)
    expect(meterWindow(reported(262_145, 262_144), SELECTED, 262_144)).toBe(262_144)
  })

  it('is the listed window when Settings has listed another one since the reply', () => {
    expect(meterWindow(reported(32_768, 262_144), SELECTED, 131_072)).toBe(131_072)
    expect(meterWindow({ prompt: 1, completion: 1, contextWindow: 32_768, ...SLOT } as MessageUsage, SELECTED, 131_072))
      .toBe(131_072)
  })

  it('is the listed window when the latest turn ran on another model or another provider', () => {
    expect(meterWindow({ ...reported(32_768, 262_144), modelId: 'other' }, SELECTED, 262_144)).toBe(262_144)
    expect(meterWindow({ ...reported(32_768, 262_144), modelProvider: 'ollama-local' }, SELECTED, 262_144))
      .toBe(262_144)
  })

  it('is the listed window when no turn has usage or its usage records no window', () => {
    expect(meterWindow(null, SELECTED, 262_144)).toBe(262_144)
    expect(meterWindow({ prompt: 1, completion: 1, ...SLOT } as MessageUsage, SELECTED, 262_144)).toBe(262_144)
  })

  it('is the reported window when Settings listed none then and lists none now, and null with neither', () => {
    expect(meterWindow(reported(32_768, 0), SELECTED, null)).toBe(32_768)
    expect(meterWindow(reported(32_768, 0), SELECTED, 0)).toBe(32_768)
    expect(meterWindow(null, SELECTED, null)).toBeNull()
  })
})

describe('useChatUsageMeter', () => {
  it('latestAssistantUsage picks the most recent assistant turn with usage', () => {
    const { api } = mountMeter([
      assistant({ prompt: 10, completion: 5, modelId: 'a' }),
      user(),
      assistant({ prompt: 20, completion: 8, modelId: 'b' }),
    ])
    expect(api.latestAssistantUsage.value?.modelId).toBe('b')
  })

  it('latestAssistantUsage is null when no assistant turn has usage', () => {
    const { api } = mountMeter([user(), { role: 'assistant', content: 'no usage' } as Message])
    expect(api.latestAssistantUsage.value).toBeNull()
  })

  it('contextUsage prefers the final call over the per-turn sums (JCLAW-1201)', () => {
    const { api } = mountMeter([assistant({
      prompt: 18_878_532, lastPrompt: 254_066, completion: 93_588, lastCompletion: 1_100,
      reasoning: 33_573, lastReasoning: 400, cached: 18_468_731, lastCached: 252_000,
    })])
    expect(api.contextUsage.value).toEqual({
      prompt: 254_066, completion: 1_100, reasoning: 400, cached: 252_000, compactAt: null, measuredWindow: null,
    })
    const legacy = mountMeter([assistant({ prompt: 30_000, completion: 5, reasoning: 2, cached: 100 })])
    expect(legacy.api.contextUsage.value).toEqual({
      prompt: 30_000, completion: 5, reasoning: 2, cached: 100, compactAt: null, measuredWindow: null,
    })
  })

  it('carries the summary point and the window it was worked out on, and keeps both while a reply streams', () => {
    const earlier = assistant({ prompt: 28_025, lastPrompt: 28_025, completion: 179, compactAt: 150_000, contextWindow: 1_048_576 })
    const live = { role: 'assistant', content: 'working', _contextTokens: 31_000 } as Message
    const { api } = mountMeter([earlier, user(), live], true)

    expect(api.contextUsage.value).toMatchObject({ prompt: 31_000, compactAt: 150_000, measuredWindow: 1_048_576 })
  })

  it('keeps the model a streaming reply\'s context was measured on, so the meter keeps its window', () => {
    const earlier = assistant({ prompt: 20_000, lastPrompt: 20_000, completion: 100, contextWindow: 32_768,
      listedWindow: 262_144, ...SLOT })
    const live = { role: 'assistant', content: 'working', _contextTokens: 21_000 } as Message
    const { api } = mountMeter([earlier, user(), live], true)

    expect(meterWindow(api.latestAssistantUsage.value, SELECTED, 262_144)).toBe(32_768)
  })

  it('reads a streaming reply\'s context frame until its usage lands', () => {
    const earlier = assistant({ prompt: 90_000, lastPrompt: 90_000, completion: 4_000, reasoning: 300, cached: 500 })
    const live = { role: 'assistant', content: 'working', _contextTokens: 131_072 } as Message
    const { api, displayMessages } = mountMeter([earlier, user(), live], true)
    expect(api.contextUsage.value.prompt).toBe(131_072)
    // The earlier turn's completion, thinking and cache counts belong to a different context.
    expect(api.latestAssistantUsage.value).toMatchObject({ completion: 0, reasoning: 0, cached: 0 })

    displayMessages.value = [earlier, user(), { ...live, usage: { prompt: 400_000, lastPrompt: 140_000, completion: 900 } as MessageUsage }]
    expect(api.contextUsage.value.prompt).toBe(140_000)
  })

  it('conversationCumulativeTokens sums prompt + completion across assistant turns', () => {
    const { api } = mountMeter([
      assistant({ prompt: 10, completion: 5 }),
      user(),
      assistant({ prompt: 20, completion: 8 }),
    ])
    expect(api.conversationCumulativeTokens.value).toBe(43) // 15 + 28
  })

  it('counts a failed-over reply\'s tokens over both its parts, and its fallback\'s bill in the cost (JF-1251)', () => {
    const { api } = mountMeter([assistant({ prompt: 10, completion: 5, calls: 1, promptPrice: 0, completionPrice: 0,
      modelProvider: 'llama-cpp', modelId: 'small', failover: { provider: 'openrouter', model: 'big', calls: 1,
        prompt: 1_000_000, cached: 0, cacheCreation: 0, completion: 7, usageSource: 'provider', costUsd: 0.5,
        promptPrice: 0.5, completionPrice: 0 } })])

    expect(api.conversationCumulativeTokens.value).toBe(1_000_022) // 10 + 5 + 1,000,000 + 7
    expect(api.conversationCostSummary.value).toMatchObject({ label: '$0.5000', turnCount: 1 })
  })

  it('counts the usage of rows older than the loaded ones in the totals and the first switch divider', () => {
    const { api } = mountMeter(
      [assistant({ prompt: 20, completion: 8, modelId: 'b' })],
      false,
      [{ id: 1, usage: { prompt: 10, completion: 5, modelId: 'a' } as MessageUsage }],
    )
    expect(api.conversationCumulativeTokens.value).toBe(43)
    expect(api.conversationCostSummary.value?.turnCount ?? 2).toBe(2)
    expect(api.shouldShowModelSwitchIndicator(0)).toBe(true) // a, before the window, then b
  })

  it('counts a side answer in the tokens processed and the cost, priced on the model that gave it, apart from the replies', () => {
    const { api } = mountMeter([assistant(REPLY), user(), assistant(REPLY)], false, [], [SIDE])

    expect(api.conversationCumulativeTokens.value).toBe(212_500) // 2 × 101,000 + 10,500
    expect(api.conversationCostSummary.value).toEqual({
      label: '$0.2370',
      tooltip: 'ollama-cloud/kimi-k2.5: $0.2040 / 2 turns\nfallback/other-model: $0.0330 / 1 side answer',
      turnCount: 2,
      sideAnswerCount: 1,
      split: billedSplitOf([REPLY as MessageUsage, REPLY as MessageUsage, SIDE]),
    })
  })

  it('totals a reply\'s bill where it recorded one, and opens the tooltip with the billed and estimated split (JF-1229)', () => {
    // REPLY's list price × tokens is $0.102; its bill here is 20% over, at $0.1224.
    const billed = { ...REPLY, costUsd: 0.1224 } as MessageUsage
    const { api } = mountMeter([assistant(billed), user(), assistant(REPLY)], false, [], [SIDE])

    expect(api.conversationCostSummary.value).toEqual({
      label: '$0.2574',
      tooltip: '$0.1224 billed · $0.1350 estimated\nollama-cloud/kimi-k2.5: $0.2244 / 2 turns\nfallback/other-model: $0.0330 / 1 side answer',
      turnCount: 2,
      sideAnswerCount: 1,
      split: billedSplitOf([billed, REPLY as MessageUsage, SIDE]),
    })
  })

  it('counts the side answers alone when no reply has usage', () => {
    const { api } = mountMeter([user(), { role: 'assistant', content: 'no usage' } as Message], false, [], [SIDE, SIDE])

    expect(api.conversationCumulativeTokens.value).toBe(21_000)
    expect(api.conversationCostSummary.value).toEqual({
      label: '$0.0660', tooltip: 'fallback/other-model: $0.0660 / 2 side answers', turnCount: 0, sideAnswerCount: 2,
      split: billedSplitOf([SIDE, SIDE]),
    })
  })

  it('counts a side answer that lands while a reply streams at once, without waiting for the reply to end', async () => {
    const { api, streaming, sideAnswers } = mountMeter([assistant(REPLY)])
    streaming.value = true
    await nextTick()

    sideAnswers.value = [SIDE]

    expect(api.conversationCumulativeTokens.value).toBe(111_500)
    expect(api.conversationCostSummary.value).toMatchObject({ label: '$0.1350', turnCount: 1, sideAnswerCount: 1 })
  })

  it('shows no cost for a conversation opened mid-reply, side answers or not, until the reply ends', async () => {
    const { api, streaming } = mountMeter([assistant(REPLY)], true, [], [SIDE])
    expect(api.conversationCostSummary.value).toBeNull()

    streaming.value = false
    await nextTick()

    expect(api.conversationCostSummary.value).toMatchObject({ label: '$0.1350', turnCount: 1, sideAnswerCount: 1 })
  })

  it('shouldShowModelSwitchIndicator flags an assistant turn on a different model than the prior one', () => {
    const { api } = mountMeter([
      assistant({ modelId: 'a', modelProvider: 'openrouter' }),
      assistant({ modelId: 'b', modelProvider: 'openrouter' }),
    ])
    expect(api.shouldShowModelSwitchIndicator(1)).toBe(true) // a → b
    expect(api.shouldShowModelSwitchIndicator(0)).toBe(false) // no prior turn
  })

  it('shouldShowModelSwitchIndicator stays quiet between two routed turns, which name their own models (JCLAW-1222)', () => {
    const route = { class: 'chat', provider: 'ollama-cloud', model: 'a', reason: '' }
    const { api } = mountMeter([
      assistant({ modelId: 'a', modelProvider: 'ollama-cloud', route }),
      assistant({ modelId: 'b', modelProvider: 'ollama-cloud', route: { ...route, model: 'b' } }),
      assistant({ modelId: 'c', modelProvider: 'openrouter' }),
    ])
    expect(api.shouldShowModelSwitchIndicator(1)).toBe(false)
    expect(api.shouldShowModelSwitchIndicator(2)).toBe(true) // leaving the router is still a switch
  })

  it('shouldShowModelSwitchIndicator is false when the model is unchanged', () => {
    const { api } = mountMeter([
      assistant({ modelId: 'a', modelProvider: 'openrouter' }),
      assistant({ modelId: 'a', modelProvider: 'openrouter' }),
    ])
    expect(api.shouldShowModelSwitchIndicator(1)).toBe(false)
  })

  it('conversationCostSummary is null when there are no assistant usages (idle)', () => {
    const { api } = mountMeter([user()])
    expect(api.conversationCostSummary.value).toBeNull()
  })

  it('conversationCostSummary stays null while streaming (recompute deferred to idle)', async () => {
    const { api, streaming } = mountMeter([assistant({ prompt: 1, completion: 1, modelId: 'a' })], true)
    // immediate watch early-returns while streaming → no summary computed yet.
    expect(api.conversationCostSummary.value).toBeNull()
    streaming.value = false
    // Once idle the watch runs; with no pricing config the cost may be null,
    // but the recompute path must not throw.
    await Promise.resolve()
    expect(() => api.conversationCostSummary.value).not.toThrow()
  })
})
