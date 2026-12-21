import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { setResponseStatus } from 'h3'
import Chat from '~/pages/chat.vue'
import ChatShell from '~/components/chat/shell/ChatShell.vue'
import ChatChecklistSection from '~/components/chat/panels/ChatChecklistSection.vue'
import type { ChatShellFrame } from '~/composables/useChatShell'
import { fakeConversationStreams, serveTurnStart, streamOn } from './conversation-stream'

/**
 * JCLAW-314 — pages/chat.vue critical user-flow coverage.
 *
 * The existing chat.page.test.ts covers tool-call rendering, subagent
 * transcripts, rows a rows cue brings in, attachment gates, and truncation
 * markers. This sibling spec covers the still-uncovered user flows:
 *
 *   - Sending a message: form submit triggers POST /api/chat/turn
 *     with the expected JSON body.
 *   - Conversation switch: loadConversation populates message list and
 *     clears the input.
 *   - Image attachment: addAttachments produces a pending attachment when
 *     the model advertises supportsVision.
 */

function setupChatApi() {
  // Pin a vision-capable model so attachment AC paths can run.
  registerEndpoint('/api/agents', () => [
    { id: 1, name: 'vision-agent', modelProvider: 'ollama-cloud', modelId: 'qwen2.5-vl',
      enabled: true, isMain: true, thinkingMode: null, providerConfigured: true },
  ])
  registerEndpoint('/api/config', () => ({
    entries: [
      { key: 'provider.ollama-cloud.baseUrl', value: 'https://ollama.com/v1' },
      { key: 'provider.ollama-cloud.apiKey', value: 'xxxx****' },
      { key: 'provider.ollama-cloud.models', value:
        '[{"id":"qwen2.5-vl","name":"Qwen 2.5 VL","supportsThinking":false,"supportsVision":true}]' },
    ],
  }))
  registerEndpoint('/api/conversations', () => [])
}

beforeEach(() => {
  registerEndpoint('/api/subagent-runs', () => [])
  // The chat composable layer caches conversation lists via useFetch; flush
  // so each case starts with the test-local fixture.
  clearNuxtData()
  // Turns render from the conversation stream, which each test drives through a fake EventSource.
  fakeConversationStreams()
})

afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

describe('Chat page — the composer\'s media pills follow the agent\'s switches (JF-1165)', () => {
  const VISION_ON = 'This model accepts image inputs natively. Other models receive a generated text description.'
  const AUDIO_ON = 'This model handles audio natively. Voice notes pass through directly; non-audio models receive a '
    + 'transcript.'
  const VIDEO_ON = 'This model accepts video natively. Other models route to the dedicated video model, then to frames '
    + 'or a captioned summary.'
  const VISION_OFF = 'Vision is off for this agent: its model is not sent pictures, as if it had no vision. Change it on '
    + 'the Agents page.'
  const AUDIO_OFF = 'Audio is off for this agent: its model is not sent voice notes or audio files, as if it had no '
    + 'audio. Change it on the Agents page.'
  const VIDEO_OFF = 'Video is off for this agent: its model is not sent videos, as if it had no video. Change it on '
    + 'the Agents page.'

  /** An agent on a model that takes pictures, audio and video, its switches as {@code agent} holds them. */
  function serveAgent(agent: { visionEnabled: boolean, audioEnabled: boolean, videoEnabled: boolean }) {
    registerEndpoint('/api/agents', () => [
      { id: 1, name: 'media-agent', modelProvider: 'ollama-cloud', modelId: 'omni', enabled: true, isMain: true,
        thinkingMode: null, providerConfigured: true, captionsEnabled: true, transcriptionEnabled: true,
        videoInterpretationEnabled: true, ...agent },
    ])
    registerEndpoint('/api/config', () => ({
      entries: [
        { key: 'provider.ollama-cloud.baseUrl', value: 'https://ollama.com/v1' },
        { key: 'provider.ollama-cloud.apiKey', value: 'xxxx****' },
        { key: 'provider.ollama-cloud.models', value: '[{"id":"omni","name":"Omni","supportsThinking":false,'
          + '"supportsVision":true,"supportsAudio":true,"supportsVideo":true}]' },
      ],
    }))
    registerEndpoint('/api/conversations', () => [])
  }

  /** Each media pill as the composer shows it: its element, title, text and classes. */
  function pills(component: VueWrapper) {
    return ['Vision', 'Audio', 'Video'].map((label) => {
      const pill = component.findAll('span[title]').find(s => s.text().startsWith(label))!
      return { tag: pill.element.tagName, title: pill.attributes('title'), text: pill.text(), muted: pill.classes()
        .includes('text-fg-muted') }
    })
  }

  it('shows each media pill off when the agent has its switch off, though the model accepts that input', async () => {
    serveAgent({ visionEnabled: false, audioEnabled: false, videoEnabled: false })
    const component = await mountSuspended(Chat)
    await flushPromises()

    expect(pills(component)).toEqual([
      { tag: 'SPAN', title: VISION_OFF, text: 'Vision: off for this agent', muted: true },
      { tag: 'SPAN', title: AUDIO_OFF, text: 'Audio: off for this agent', muted: true },
      { tag: 'SPAN', title: VIDEO_OFF, text: 'Video: off for this agent', muted: true },
    ])
  })

  it('shows a pill whose switch is on as before, beside one whose switch is off', async () => {
    serveAgent({ visionEnabled: true, audioEnabled: false, videoEnabled: true })
    const component = await mountSuspended(Chat)
    await flushPromises()

    expect(pills(component)).toEqual([
      { tag: 'SPAN', title: VISION_ON, text: 'Vision', muted: false },
      { tag: 'SPAN', title: AUDIO_OFF, text: 'Audio: off for this agent', muted: true },
      { tag: 'SPAN', title: VIDEO_ON, text: 'Video', muted: false },
    ])
  })

  it('shows a switch changed on the agents page when the chat is opened again, with no reload', async () => {
    const switches = { visionEnabled: true, audioEnabled: true, videoEnabled: true }
    serveAgent(switches)
    const first = await mountSuspended(Chat)
    await flushPromises()
    expect(pills(first).map(p => p.title)).toEqual([VISION_ON, AUDIO_ON, VIDEO_ON])
    first.unmount()

    switches.visionEnabled = false
    serveAgent(switches)
    const again = await mountSuspended(Chat)
    await flushPromises()

    expect(pills(again).map(p => p.title)).toEqual([VISION_OFF, AUDIO_ON, VIDEO_ON])
  })
})

/** Answers each send as a started turn in conversation 42, whose rows start empty. */
function startTurnsIn42() {
  registerEndpoint('/api/conversations/42/messages', () => [])
  return serveTurnStart(() => ({ status: 'started', conversationId: 42 }))
}

/** The composer's quote preview as the operator reads it, line by line: its label, then the quoted text. */
function quotePreview(component: VueWrapper) {
  return component.find('[data-testid="reply-quote"]').findAll('div')
    .filter(line => !line.find('div').exists())
    .map(line => line.text())
}

async function sendOnce(component: VueWrapper, text: string) {
  await component.find<HTMLTextAreaElement>('textarea').setValue(text)
  await component.find('form').trigger('submit.prevent')
  await flushPromises()
}

describe('Chat page — POST /api/chat/turn on form submit', () => {
  it('issues a POST to /api/chat/turn with the typed text and selected agent', async () => {
    setupChatApi()
    const bodies = startTurnsIn42()
    const component = await mountSuspended(Chat)
    await flushPromises()

    await sendOnce(component, 'hello world')

    await vi.waitFor(() => expect(bodies).toEqual([{ agentId: 1, conversationId: null, message: 'hello world', attachments: [] }]))
  })

  it('clears the textarea after a successful submit', async () => {
    setupChatApi()
    startTurnsIn42()
    const component = await mountSuspended(Chat)
    await flushPromises()

    const textarea = component.find<HTMLTextAreaElement>('textarea')
    await sendOnce(component, 'clear-after-send')
    // sendMessage zeroes input.value before the POST goes; observe.
    expect(textarea.element.value).toBe('')
  })

  it('does not POST when the input is empty and no attachments are queued', async () => {
    setupChatApi()
    const bodies = startTurnsIn42()
    const component = await mountSuspended(Chat)
    await flushPromises()

    // The early-return in sendMessage guards on !rawText && !attachedFiles.value.length.
    await component.find('form').trigger('submit.prevent')
    await flushPromises()

    expect(bodies).toEqual([])
  })
})

describe('Chat page — conversation switch via loadConversation', () => {
  it('loads the target conversation messages and renders the user/assistant turns', async () => {
    setupChatApi()
    registerEndpoint('/api/conversations/99/messages', () => [
      { id: 5000, role: 'user', content: 'how do I configure skills?',
        createdAt: '2026-05-15T10:00:00Z' },
      { id: 5001, role: 'assistant', content: 'Configure skills in /settings/skills.',
        createdAt: '2026-05-15T10:00:01Z' },
    ])

    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as {
      loadConversation: (id: number) => Promise<void>
      messages: Array<{ role: string, content?: string | null }>
    }
    await vm.loadConversation(99)
    await flushPromises()

    // Both turns landed in the message list.
    expect(vm.messages).toHaveLength(2)
    expect(vm.messages[0]!.role).toBe('user')
    expect(vm.messages[0]!.content).toBe('how do I configure skills?')
    expect(vm.messages[1]!.role).toBe('assistant')
    expect(vm.messages[1]!.content).toBe('Configure skills in /settings/skills.')

    // Page DOM also shows them — the message list iterates messages.
    const html = component.html()
    expect(html).toContain('how do I configure skills?')
    expect(html).toContain('Configure skills in /settings/skills.')
  })

  it('replaces the message list when switching from one conversation to another', async () => {
    setupChatApi()
    registerEndpoint('/api/conversations/100/messages', () => [
      { id: 6000, role: 'user', content: 'first conversation only',
        createdAt: '2026-05-15T09:00:00Z' },
    ])
    registerEndpoint('/api/conversations/101/messages', () => [
      { id: 7000, role: 'user', content: 'second conversation only',
        createdAt: '2026-05-15T10:00:00Z' },
    ])

    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as {
      loadConversation: (id: number) => Promise<void>
      messages: Array<{ role: string, content?: string | null }>
    }

    await vm.loadConversation(100)
    await flushPromises()
    expect(component.text()).toContain('first conversation only')

    // Switching to 101 must REPLACE the loaded list — not append.
    await vm.loadConversation(101)
    await flushPromises()
    expect(component.text()).toContain('second conversation only')
    expect(component.text()).not.toContain('first conversation only')
  })
})

describe('Chat page — image attachment on a vision-capable model', () => {
  beforeEach(() => {
    // jsdom doesn't implement URL.createObjectURL; the chat page calls it to
    // build thumbnail preview URLs. Stub it with a no-op that returns a fake
    // blob URL — the assertion is on the file queue, not on the preview map.
    vi.spyOn(URL, 'createObjectURL').mockImplementation(() => 'blob:test-fake')
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
  })

  it('queues an image attachment when the active model advertises supportsVision', async () => {
    setupChatApi()
    const component = await mountSuspended(Chat)
    await flushPromises()

    const vm = component.vm as unknown as {
      addAttachments: (files: File[]) => void
      attachError: string | null
      attachedFiles: File[]
    }
    const png = new File([new Uint8Array([0x89, 0x50, 0x4E, 0x47])], 'snap.png', { type: 'image/png' })
    vm.addAttachments([png])
    await flushPromises()

    expect(vm.attachError).toBeNull()
    expect(vm.attachedFiles).toHaveLength(1)
    expect(vm.attachedFiles[0]!.name).toBe('snap.png')
  })

  it('renders a paperclip chip with the attached filename so the user sees the pending upload', async () => {
    setupChatApi()
    const component = await mountSuspended(Chat)
    await flushPromises()

    const vm = component.vm as unknown as {
      addAttachments: (files: File[]) => void
    }
    const png = new File([new Uint8Array([0x89, 0x50, 0x4E, 0x47])], 'attached.png', { type: 'image/png' })
    vm.addAttachments([png])
    await flushPromises()

    // The composer renders one chip per attachedFile with the filename
    // visible. Probe the DOM directly to catch a template regression.
    expect(component.html()).toContain('attached.png')
  })
})

describe('Chat page — image-gen progress bar is scoped to the generate_image turn (JCLAW-683)', () => {
  // Bug: the progress bar polled /api/imagegen/progress on EVERY streaming
  // turn, so a real generation's 0%-load phase leaked onto unrelated turns.
  // Fix: polling starts only when a turn fires a generate_image tool call, and
  // the bar is keyed to that turn.

  /** Sends `text` and runs its turn in conversation 42 through `frames`. */
  async function turnWith(component: VueWrapper, text: string, frames: object[]) {
    await sendOnce(component, text)
    const stream = await vi.waitFor(() => streamOn(42))
    stream.send({ type: 'init', conversationId: 42 })
    for (const f of frames) stream.send(f)
    await flushPromises()
  }

  it('does NOT poll /api/imagegen/progress on a turn with no generate_image tool call', async () => {
    setupChatApi()
    let progressPolls = 0
    registerEndpoint('/api/imagegen/progress', () => {
      progressPolls++
      return { percent: 40 }
    })
    startTurnsIn42()
    const component = await mountSuspended(Chat)
    await flushPromises()
    await turnWith(component, 'just chat, no image', [
      { type: 'token', content: 'hi' },
      { type: 'complete', content: 'hi' },
    ])

    expect(progressPolls).toBe(0)
    // And the transient bar never appears.
    expect(component.html()).not.toContain('Generating image')
  })

  it('polls /api/imagegen/progress once a generate_image tool call fires in the turn', async () => {
    setupChatApi()
    let progressPolls = 0
    registerEndpoint('/api/imagegen/progress', () => {
      progressPolls++
      return { percent: 40 }
    })
    startTurnsIn42()
    const component = await mountSuspended(Chat)
    await flushPromises()
    await turnWith(component, 'draw me a cat', [
      { type: 'tool_call', id: 'tc1', name: 'generate_image', arguments: '{"prompt":"a cat"}' },
      { type: 'complete', content: 'here is your cat' },
    ])

    // The immediate poll fired synchronously when the generate_image tool call
    // was dispatched during the stream.
    expect(progressPolls).toBeGreaterThanOrEqual(1)
  })

  it('does not leak polling across turns: a plain turn after a generate_image turn adds no polls', async () => {
    setupChatApi()
    let progressPolls = 0
    registerEndpoint('/api/imagegen/progress', () => {
      progressPolls++
      return { percent: 40 }
    })

    startTurnsIn42()
    const component = await mountSuspended(Chat)
    await flushPromises()

    // Turn 1: generate_image → polls.
    await turnWith(component, 'make an image', [
      { type: 'tool_call', id: 'tc1', name: 'generate_image', arguments: '{}' },
      { type: 'complete', content: 'done' },
    ])
    const afterTurn1 = progressPolls
    expect(afterTurn1).toBeGreaterThanOrEqual(1)

    // Turn 2: plain turn — polling must not resume (it was torn down at turn 1 end).
    await turnWith(component, 'now just talk', [
      { type: 'token', content: 'ok' },
      { type: 'complete', content: 'ok' },
    ])
    expect(progressPolls).toBe(afterTurn1)
  })
})

describe('Chat page — model selector re-syncs after a mid-turn model switch', () => {
  // Regression: the agent can rewrite its own model during a turn via the
  // jclaw_api tool (PUT /api/agents/{id}). The header selector reads the
  // agent through effectiveModel, but the post-stream finally block only
  // refreshed conversations — never agents — so the dropdown stayed pinned
  // to the pre-switch model until a manual reload.
  it('reflects the agent model changed by the jclaw_api tool once the turn completes', async () => {
    // The /api/agents handler reads a mutable var so a mid-turn switch is
    // observable when endTurn calls refreshAgents().
    let agentModelId = 'kimi-k2.5'
    registerEndpoint('/api/agents', () => [
      { id: 1, name: 'main', modelProvider: 'ollama-cloud', modelId: agentModelId,
        enabled: true, isMain: true, thinkingMode: null, providerConfigured: true },
    ])
    registerEndpoint('/api/config', () => ({
      entries: [
        { key: 'provider.ollama-cloud.baseUrl', value: 'https://ollama.com/v1' },
        { key: 'provider.ollama-cloud.apiKey', value: 'xxxx****' },
        { key: 'provider.ollama-cloud.models', value:
          '[{"id":"kimi-k2.5","name":"Kimi K2.5"},{"id":"kimi-k2.6","name":"Kimi K2.6"}]' },
      ],
    }))
    registerEndpoint('/api/conversations', () => [])

    registerEndpoint('/api/conversations/42/messages', () => [])
    serveTurnStart(() => ({ status: 'started', conversationId: 42 }))

    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as { selectedModelKey: string }

    // Baseline: the header shows the agent's starting model.
    expect(vm.selectedModelKey).toBe('ollama-cloud::kimi-k2.5')

    await sendOnce(component, 'switch your model please')
    const stream = await vi.waitFor(() => streamOn(42))
    stream.send({ type: 'init', conversationId: 42 })
    // The tool's server-side persist: the jclaw_api PUT commits mid-turn.
    agentModelId = 'kimi-k2.6'
    stream.send({ type: 'complete', content: 'Switched.' })

    // The selector now reflects the mid-turn switch — no reload required.
    await vi.waitFor(() => expect(vm.selectedModelKey).toBe('ollama-cloud::kimi-k2.6'))
  })
})

describe('Chat page — replying to a message (JCLAW-1299)', () => {
  async function send(component: VueWrapper, text: string) {
    await sendOnce(component, text)
    await flushPromises()
  }

  it('quotes the message above the composer, sends the quote once, and can be dismissed', async () => {
    setupChatApi()
    const bodies = startTurnsIn42()
    const component = await mountSuspended(Chat)
    await flushPromises()
    await send(component, 'first message')

    await component.find('[data-testid="reply-message"]').trigger('click')
    expect(quotePreview(component)).toEqual(['Replying to your message', 'first message'])

    await component.find('[data-testid="reply-quote-dismiss"]').trigger('click')
    expect(component.find('[data-testid="reply-quote"]').exists()).toBe(false)

    await component.find('[data-testid="reply-message"]').trigger('click')
    await send(component, 'about that')
    await send(component, 'unrelated')

    const [, reply, after] = bodies
    expect(reply!.quote).toEqual({ kind: 'user', text: 'first message', conversationId: 42 })
    expect(reply!.message).toBe('about that')
    expect(after!.quote).toBeUndefined()
    expect(component.find('[data-testid="reply-quote"]').exists()).toBe(false)
    component.unmount()
  })
})

describe('Chat page — a quote stays in the chat it was taken from (JF-784)', () => {
  type Vm = {
    loadConversation: (id: number) => Promise<void>
    newChat: () => void
    selectedAgentId: number | null
    selectedConvoId: number | null
  }

  async function quotedIn42() {
    const bodies = startTurnsIn42()
    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as Vm
    await sendOnce(component, 'first message')
    await vi.waitFor(() => expect(vm.selectedConvoId).toBe(42))
    await component.find('[data-testid="reply-message"]').trigger('click')
    expect(quotePreview(component)).toEqual(['Replying to your message', 'first message'])
    return { bodies, component, vm }
  }

  function twoAgents() {
    registerEndpoint('/api/agents', () => [
      { id: 1, name: 'vision-agent', modelProvider: 'ollama-cloud', modelId: 'qwen2.5-vl',
        enabled: true, isMain: true, thinkingMode: null, providerConfigured: true },
      { id: 2, name: 'helper', modelProvider: 'ollama-cloud', modelId: 'qwen2.5-vl',
        enabled: true, isMain: false, thinkingMode: null, providerConfigured: true },
    ])
  }

  async function quotedHelpInNewChat() {
    const bodies = serveTurnStart(() => ({ status: 'command', conversationId: null, content: 'Commands: /help', saved: false }))
    const component = await mountSuspended(Chat)
    await flushPromises()
    await sendOnce(component, '/help')
    await vi.waitFor(() => expect(component.text()).toContain('Commands: /help'))
    await component.findAll('[data-testid="reply-message"]').at(-1)!.trigger('click')
    expect(quotePreview(component)).toEqual(['Replying to the agent', 'Commands: /help'])
    return { bodies, component, vm: component.vm as unknown as Vm }
  }

  async function sendsNoQuote(component: VueWrapper, bodies: Array<Record<string, unknown>>) {
    expect(component.find('[data-testid="reply-quote"]').exists()).toBe(false)
    await sendOnce(component, 'about that')
    await vi.waitFor(() => expect(bodies.at(-1)!.message).toBe('about that'))
    expect(bodies.at(-1)!.quote).toBeUndefined()
  }

  it('drops the quote when another conversation opens, so the reply there carries none', async () => {
    setupChatApi()
    registerEndpoint('/api/conversations/43/messages', () => [
      { id: 8000, role: 'user', content: 'other conversation', createdAt: '2026-05-15T10:00:00Z' },
    ])
    const { bodies, component, vm } = await quotedIn42()

    await vm.loadConversation(43)
    await flushPromises()

    expect(component.text()).toContain('other conversation')
    await sendsNoQuote(component, bodies)
    expect(bodies.at(-1)!.conversationId).toBe(43)
    component.unmount()
  })

  it('drops the quote on New Chat', async () => {
    setupChatApi()
    const { bodies, component, vm } = await quotedIn42()

    vm.newChat()
    await flushPromises()

    await sendsNoQuote(component, bodies)
    expect(bodies.at(-1)!.conversationId).toBeNull()
    component.unmount()
  })

  it('drops the quote when another agent is picked', async () => {
    setupChatApi()
    twoAgents()
    const { bodies, component, vm } = await quotedIn42()

    vm.selectedAgentId = 2
    await flushPromises()

    await sendsNoQuote(component, bodies)
    expect(bodies.at(-1)!.agentId).toBe(2)
    component.unmount()
  })

  it('drops a quote taken in a chat that has no conversation yet when another agent is picked', async () => {
    setupChatApi()
    twoAgents()
    const { bodies, component, vm } = await quotedHelpInNewChat()

    vm.selectedAgentId = 2
    await flushPromises()

    expect(vm.selectedConvoId).toBeNull()
    await sendsNoQuote(component, bodies)
    expect([bodies.at(-1)!.agentId, bodies.at(-1)!.conversationId]).toEqual([2, null])
    component.unmount()
  })

  it('drops a quote taken in a chat that has no conversation yet on New Chat', async () => {
    setupChatApi()
    const { bodies, component, vm } = await quotedHelpInNewChat()

    vm.newChat()
    await flushPromises()

    await sendsNoQuote(component, bodies)
    component.unmount()
  })

  it('sends a quote taken from the old rows while another conversation loads as taken in no conversation', async () => {
    setupChatApi()
    const bodies = serveTurnStart(() => ({ status: 'started', conversationId: 43 }))
    registerEndpoint('/api/conversations/42/messages', () => [
      { id: 7000, role: 'assistant', content: 'planted in 42', createdAt: '2026-05-15T10:00:00Z' },
    ])
    let release!: () => void
    const held = new Promise<void>((resolve) => {
      release = resolve
    })
    registerEndpoint('/api/conversations/43/messages', async () => {
      await held
      return [{ id: 8000, role: 'user', content: 'other conversation', createdAt: '2026-05-15T10:00:00Z' }]
    })
    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as Vm
    await vm.loadConversation(42)
    await flushPromises()

    const loading = vm.loadConversation(43)
    await flushPromises()
    expect([vm.selectedConvoId, component.text().includes('planted in 42')]).toEqual([43, true])
    await component.find('[data-testid="reply-message"]').trigger('click')
    release()
    await loading
    await flushPromises()
    expect(component.text()).toContain('other conversation')

    await sendOnce(component, 'about that')
    await vi.waitFor(() => expect(bodies.at(-1)!.message).toBe('about that'))
    expect([bodies.at(-1)!.conversationId, bodies.at(-1)!.quote])
      .toEqual([43, { kind: 'assistant', text: 'planted in 42', conversationId: null }])
    component.unmount()
  })

  it('sends a quote taken from the old rows after another conversation failed to load, and a send there was answered, as taken in no conversation', async () => {
    setupChatApi()
    const bodies = serveTurnStart(() => ({ status: 'started', conversationId: 43 }))
    registerEndpoint('/api/conversations/42/messages', () => [
      { id: 7000, role: 'assistant', content: 'planted in 42', createdAt: '2026-05-15T10:00:00Z' },
    ])
    registerEndpoint('/api/conversations/43/messages', (event) => {
      setResponseStatus(event, 500)
      return { error: 'history unavailable' }
    })
    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as Vm
    await vm.loadConversation(42)
    await flushPromises()

    await expect(vm.loadConversation(43)).rejects.toThrow()
    await flushPromises()
    await sendOnce(component, 'hi')
    await vi.waitFor(() => expect(bodies.at(-1)!.message).toBe('hi'))
    await flushPromises()
    expect([vm.selectedConvoId, bodies.at(-1)!.conversationId, component.text().includes('planted in 42')])
      .toEqual([43, 43, true])
    await component.find('[data-testid="reply-message"]').trigger('click')
    expect(quotePreview(component)).toEqual(['Replying to the agent', 'planted in 42'])

    await sendOnce(component, 'about that')
    await vi.waitFor(() => expect(bodies.at(-1)!.message).toBe('about that'))
    expect([bodies.at(-1)!.conversationId, bodies.at(-1)!.quote])
      .toEqual([43, { kind: 'assistant', text: 'planted in 42', conversationId: null }])
    component.unmount()
  })

  it('keeps a quote placed while a new chat\'s first send is unanswered once the answer names its conversation', async () => {
    setupChatApi()
    registerEndpoint('/api/conversations/42/messages', () => [])
    let answer!: () => void
    const answered = new Promise<void>((resolve) => {
      answer = resolve
    })
    const bodies = serveTurnStart(async () => {
      await answered
      return { status: 'started', conversationId: 42 }
    })
    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as Vm
    await sendOnce(component, 'first message')
    await component.findAll('[data-testid="reply-message"]').at(-1)!.trigger('click')
    expect(quotePreview(component)).toEqual(['Replying to your message', 'first message'])

    answer()
    await vi.waitFor(() => expect(vm.selectedConvoId).toBe(42))
    await flushPromises()

    expect(quotePreview(component)).toEqual(['Replying to your message', 'first message'])
    await sendOnce(component, 'about that')
    await vi.waitFor(() => expect(bodies.at(-1)!.message).toBe('about that'))
    expect([bodies.at(-1)!.conversationId, bodies.at(-1)!.quote])
      .toEqual([42, { kind: 'user', text: 'first message', conversationId: null }])
    component.unmount()
  })

  it('keeps the quote while the chat it was taken in stays open', async () => {
    setupChatApi()
    const { bodies, component } = await quotedIn42()

    await sendOnce(component, 'about that')

    await vi.waitFor(() => expect(bodies.at(-1)!.message).toBe('about that'))
    expect(bodies.at(-1)!.quote).toEqual({ kind: 'user', text: 'first message', conversationId: 42 })
    expect(bodies.at(-1)!.conversationId).toBe(42)
    component.unmount()
  })
})

describe('Chat page — the checklist in the Activity rail (JCLAW-1569, JF-687)', () => {
  const steps = (...statuses: Array<'pending' | 'in_progress' | 'completed'>) => [
    { content: 'Run tests', status: statuses[0]!, activeForm: 'Running tests' },
    { content: 'Fix the parser', status: statuses[1]!, activeForm: 'Fixing the parser' },
  ]

  /** Serves conversation 99 with `checklist` stored on its row; `server` changes the row and the queue from then on. */
  const server = { stored: undefined as object[] | undefined, busy: false }
  function serve99(checklist: object[] | undefined) {
    setupChatApi()
    server.stored = checklist
    server.busy = false
    registerEndpoint('/api/conversations', () => [
      { id: 99, agentId: 1, agentName: 'vision-agent', channelType: 'web', peerId: null, preview: 'plan',
        messageCount: 2, createdAt: '2026-10-18T10:00:00Z', updatedAt: '2026-10-18T10:00:01Z',
        ...(server.stored ? { checklist: server.stored } : {}) },
    ])
    registerEndpoint('/api/conversations/99/messages', () => [
      { id: 7000, role: 'user', content: 'plan it', createdAt: '2026-10-18T10:00:00Z' },
    ])
    registerEndpoint('/api/conversations/99/queue', () => ({ busy: server.busy, queueSize: 0, pending: [] }))
    return serveTurnStart(() => ({ status: 'started', conversationId: 99 }))
  }

  /**
   * Mounts the page with conversation 99 open. jsdom lays nothing out, so the frame is given the size a 1440 px window
   * measures, where the rail docks beside the conversation, or a phone's, where it never docks. The stream then says it
   * caught up, as the server does once it has replayed the turn in progress, here none, unless `replay` holds it back.
   */
  async function open99(width = 1200, { replay = false } = {}) {
    const component = await mountSuspended(Chat)
    await flushPromises()
    const shell = (component.findComponent(ChatShell).vm as unknown as { shell: ChatShellFrame }).shell
    shell.width.value = width
    shell.hostHeight.value = 600
    await (component.vm as unknown as { loadConversation: (id: number) => Promise<void> }).loadConversation(99)
    await flushPromises()
    if (!replay) await caughtUp()
    return component
  }

  async function startTurn(component: VueWrapper) {
    await component.find<HTMLTextAreaElement>('textarea').setValue('carry on')
    await component.find('form').trigger('submit.prevent')
    await push({ type: 'init', conversationId: 99 })
  }

  async function push(frame: object) {
    streamOn(99).send(frame)
    await flushPromises()
  }

  /** The server's marker after the replay: it carries no id, so the stream's last id stays the last frame's. */
  async function caughtUp() {
    streamOn(99).send({ type: 'caught_up' }, '')
    await flushPromises()
  }

  const checklistCall = (items: object[]) => ({
    type: 'tool_call', id: `tc${items.length}`, name: 'checklist',
    arguments: JSON.stringify({ items }),
    resultText: `Checklist updated successfully (${items.length} items).`,
  })
  const announced = (component: VueWrapper) => component.get('[data-testid="chat-progress-announcer"]').text()

  it('shows the open conversation\'s unfinished checklist as the rail\'s first section, never above the composer, and says nothing as it loads', async () => {
    serve99(steps('completed', 'in_progress'))

    const component = await open99()

    expect(component.find('[data-testid="chat-dock"] [data-testid="chat-checklist"]').exists()).toBe(false)
    const panel = component.get('aside#chat-rail-panel [data-testid="chat-checklist"]')
    expect(panel.get('h3').text()).toBe('Checklist1 of 2 done')
    const rows = panel.findAll('[data-testid="chat-checklist-item"]')
    expect(rows.map(r => r.text())).toEqual(['Run tests(done)', 'Fix the parser(not finished)'])
    expect(panel.find('.animate-spin').exists()).toBe(false)
    expect(component.get('#chat-rail-toggle').attributes('aria-label')).toBe('Hide activity')
    expect(announced(component)).toBe('')
  })

  it('docks the rail with the stored list when the page loads at the conversation\'s address, with nothing else in the rail', async () => {
    serve99(steps('completed', 'in_progress'))

    const component = await mountSuspended(Chat, { route: '/chat?conversation=99' })
    await flushPromises()

    expect(component.get('#chat-rail-toggle').attributes('aria-label')).toBe('Show activity: checklist 1 of 2 done')
    const shell = (component.findComponent(ChatShell).vm as unknown as { shell: ChatShellFrame }).shell
    shell.width.value = 1200
    shell.hostHeight.value = 600
    await flushPromises()
    expect(component.get('aside#chat-rail-panel [data-testid="chat-checklist"] h3').text()).toBe('Checklist1 of 2 done')
    expect(announced(component)).toBe('')
  })

  it('spins only a step the running turn put in progress, and stops when the turn ends', async () => {
    serve99(steps('completed', 'in_progress'))
    const component = await open99()
    const rowTexts = () => component.findAll('[data-testid="chat-checklist-item"]').map(r => r.text())
    const spinning = () => component.find('[data-testid="chat-checklist"] .animate-spin').exists()

    await startTurn(component)

    expect(rowTexts()).toEqual(['Run tests(done)', 'Fix the parser(not finished)'])
    expect(spinning()).toBe(false)

    await push(checklistCall([
      { content: 'Fix the parser', status: 'completed', activeForm: 'Fixing the parser' },
      { content: 'Commit', status: 'in_progress', activeForm: 'Committing' },
    ]))

    expect(rowTexts()).toEqual(['Fix the parser(done)', 'Committing(in progress)'])
    expect(spinning()).toBe(true)

    await push({ type: 'complete', content: 'Parser fixed.' })

    expect(rowTexts()).toEqual(['Fix the parser(done)', 'Commit(not finished)'])
    expect(spinning()).toBe(false)
  })

  it('opens the rail by itself for a checklist the running turn starts, and says it started', async () => {
    serve99(undefined)
    const component = await open99()
    expect(component.find('#chat-rail-toggle').exists()).toBe(false)

    await startTurn(component)
    const focused = document.activeElement

    await push(checklistCall(steps('in_progress', 'pending')))

    expect(component.get('aside#chat-rail-panel [data-testid="chat-checklist"] h3').text()).toBe('Checklist0 of 2 done')
    expect(announced(component)).toBe('Checklist started: 2 steps')
    expect(document.activeElement).toBe(focused)
  })

  it('leaves the rail closed on a phone, its toggle carrying the progress', async () => {
    serve99(undefined)
    const component = await open99(390)

    await startTurn(component)
    await push(checklistCall(steps('in_progress', 'pending')))

    expect(component.find('#chat-rail-panel-overlay').exists()).toBe(false)
    const toggle = component.get('#chat-rail-toggle')
    expect(toggle.text()).toBe('0 of 2')
    expect(toggle.attributes('aria-label')).toBe('Show activity: checklist 0 of 2 done')
    expect(announced(component)).toBe('Checklist started: 2 steps')
  })

  it('keeps a list the turn finished as All done, with when it finished, and says it is done', async () => {
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(new Date(2026, 11, 5, 15, 44))
    try {
      serve99(steps('completed', 'in_progress'))
      const component = await open99()
      await startTurn(component)

      await push(checklistCall(steps('completed', 'completed')))

      const panel = component.get('aside#chat-rail-panel [data-testid="chat-checklist"]')
      expect(panel.get('h3').text()).toBe('ChecklistAll 2 done')
      expect(panel.get('[data-testid="chat-checklist-finished"]').text()).toBe('Completed· 3:44 pm')
      expect(announced(component)).toBe('Checklist done: all 2 steps')
    }
    finally {
      vi.useRealTimers()
    }
  })

  it('says a Queue write that lands as the list starts once the start has had its turn, not in its place', async () => {
    serve99(undefined)
    registerEndpoint('/api/conversations/99/queue', () => ({
      busy: server.busy, queueSize: 1, stoppable: false, stopDropsQueue: false, clears: 0, running: null, limit: 20,
      channel: 'web',
      pending: [{ id: 91, text: 'Then open a ticket', attachmentNames: [], position: 1, paused: false,
        queuedAt: '2026-10-18T10:00:02Z' }],
    }))
    registerEndpoint('/api/conversations/99/queue/91/pause', { method: 'POST', handler: () => ({ result: 'done' }) })
    // The page's clock is held still, so the start's 100 ms run by it, not by how long this machine takes to get there.
    const said = new Date(2026, 11, 5, 15, 44).getTime()
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(said)
    try {
      const component = await open99(1440)
      await startTurn(component)
      await push(checklistCall(steps('in_progress', 'pending')))
      expect(announced(component)).toBe('Checklist started: 2 steps')

      await component.findAll('button').find(b => b.attributes('aria-label') === 'Pause: Then open a ticket')!.trigger('click')
      await flushPromises()
      vi.setSystemTime(said + 99)
      await new Promise(resolve => setTimeout(resolve, 150))

      expect(announced(component)).toBe('Checklist started: 2 steps')
      vi.setSystemTime(said + 100)
      await vi.waitFor(() => expect(announced(component)).toBe('Paused “Then open a ticket”'), { timeout: 1000 })
      // The turn's end empties the region, and the start, already said, is not said again.
      await push({ type: 'complete', content: 'Parser fixed.' })
      expect(announced(component)).toBe('')
    }
    finally {
      vi.useRealTimers()
    }
  })

  it('keeps saying the list is done when the turn ends on the frame after it', async () => {
    serve99(steps('completed', 'in_progress'))
    const component = await open99()
    await startTurn(component)

    await push(checklistCall(steps('completed', 'completed')))
    await push({ type: 'complete', content: 'Parser fixed.' })

    expect(announced(component)).toBe('Checklist done: all 2 steps')
  })

  it('gives the live region back to the next turn once it starts', async () => {
    serve99(steps('completed', 'in_progress'))
    const component = await open99()
    await startTurn(component)
    await push(checklistCall(steps('completed', 'completed')))
    await push({ type: 'complete', content: 'Parser fixed.' })

    await push({ type: 'init', conversationId: 99 })

    expect(announced(component)).toBe('Generating…')
  })

  it('takes the lists a running turn replays on open as the load, then says what happens live', async () => {
    serve99(undefined)
    const component = await open99(1200, { replay: true })
    const section = () => component.findComponent(ChatChecklistSection)

    await push({ type: 'init', conversationId: 99 })
    await push(checklistCall(steps('in_progress', 'pending')))
    await push(checklistCall(steps('completed', 'in_progress')))

    expect(component.get('aside#chat-rail-panel [data-testid="chat-checklist"] h3').text()).toBe('Checklist1 of 2 done')
    expect(announced(component)).toBe('Generating…')
    expect(section().props('changes')).toBe(0)
    expect(component.find('[data-testid="chat-rail-section-checklist-unseen"]').exists()).toBe(false)

    await caughtUp()
    await push(checklistCall(steps('completed', 'completed')))

    expect(announced(component)).toBe('Checklist done: all 2 steps')
    expect(section().props('changes')).toBe(1)
  })

  it('shows nothing for a list the replayed turn had already finished before the page opened it', async () => {
    serve99(steps('completed', 'completed'))
    const component = await open99(1200, { replay: true })

    await push({ type: 'init', conversationId: 99 })
    await push(checklistCall(steps('in_progress', 'pending')))
    await push(checklistCall(steps('completed', 'completed')))
    await caughtUp()

    expect(component.find('[data-testid="chat-checklist"]').exists()).toBe(false)
    expect(component.find('#chat-rail-toggle').exists()).toBe(false)
    expect(announced(component)).toBe('Generating…')
  })

  it('keeps the finished list, and says nothing again, when a queued turn starts before the row has caught up', async () => {
    serve99(steps('completed', 'in_progress'))
    const component = await open99()
    const section = () => component.findComponent(ChatChecklistSection)
    await startTurn(component)
    await push(checklistCall(steps('completed', 'completed')))
    const finishedAt = component.get('[data-testid="chat-checklist-finished"]').text()
    await push({ type: 'complete', content: 'Parser fixed.' })

    // The queued message's turn starts while the stored row is still the one its send's answer brought, list open.
    await push({ type: 'init', conversationId: 99 })

    expect(component.get('aside#chat-rail-panel [data-testid="chat-checklist"] h3').text()).toBe('ChecklistAll 2 done')
    expect(component.get('[data-testid="chat-checklist-finished"]').text()).toBe(finishedAt)
    expect(section().props('changes')).toBe(1)

    server.stored = steps('completed', 'completed')
    await push({ type: 'complete', content: 'Committed.' })

    expect(announced(component)).toBe('')
    expect(component.get('[data-testid="chat-checklist-finished"]').text()).toBe(finishedAt)
    expect(section().props('changes')).toBe(1)
  })

  it('keeps the list\'s finish in the live region after the turn while the conversation stays busy', async () => {
    serve99(steps('completed', 'in_progress'))
    const component = await open99()
    await startTurn(component)
    await push(checklistCall(steps('completed', 'completed')))

    server.busy = true
    await push({ type: 'complete', content: 'Parser fixed.' })
    for (let i = 0; i < 5; i++) await flushPromises()

    expect(component.find('[data-testid="stream-progress"]').exists()).toBe(false)
    expect(announced(component)).toBe('Checklist done: all 2 steps')
  })

  it('lights the unseen dot on the folded section when a step changed while the rail was closed', async () => {
    serve99(steps('in_progress', 'pending'))
    const component = await open99()
    await startTurn(component)
    await component.get('[data-testid="chat-rail-section-checklist-toggle"]').trigger('click')
    await component.get('#chat-rail-toggle').trigger('click')
    await flushPromises()
    expect(component.find('aside#chat-rail-panel').exists()).toBe(false)

    await push(checklistCall(steps('completed', 'in_progress')))
    await component.get('#chat-rail-toggle').trigger('click')
    await flushPromises()

    expect(component.get('aside#chat-rail-panel [data-testid="chat-rail-section-checklist-count"]').text()).toBe('1 of 2 done')
    expect(component.find('[data-testid="chat-rail-section-checklist-unseen"]').exists()).toBe(true)
  })
})
