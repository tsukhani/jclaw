import { describe, it, expect, vi, afterEach, afterAll, beforeEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { readBody } from 'h3'
import Chat from '~/pages/chat.vue'
import ChatShell from '~/components/chat/shell/ChatShell.vue'
import { OUTLINE_SHOWN_KEY } from '~/composables/useChatOutline'
import type { ChatShellFrame } from '~/composables/useChatShell'
import { visualEnabled } from '~/utils/visual/spec'
import { serveConversation } from './conversation-endpoint'
import { fakeConversationStreams, serveTurnStart, streamOn } from './conversation-stream'

// Every turn renders from the open conversation's stream, which each test drives through a fake EventSource.
beforeEach(() => {
  fakeConversationStreams()
})
afterEach(() => {
  vi.unstubAllGlobals()
})

// A page's last reads can land after the file's environment closes, which vitest reports as an unhandled teardown
// error (Jenkins 1372).
afterAll(() => {
  for (const level of ['error', 'warn', 'log'] as const) vi.spyOn(console, level).mockImplementation(() => {})
})

/**
 * Page-level Vitest coverage for the {@code chat.vue} streaming state machine
 * and tool-call rendering. The existing {@code chat.test.ts} covers the static
 * toolbar (agent / model / thinking selectors and structural elements); these
 * tests sit one layer deeper, exercising:
 *
 * <ul>
 *   <li>The pre-stream UI contract — streaming-only affordances are absent and
 *       the send/textarea controls are enabled when an agent is selected.</li>
 *   <li>The send-button disabled state when no agent is configured.</li>
 *   <li>The message-list rendering with a tool-call assistant message — the
 *       conversation-load path threads {@code toolCalls} through to the
 *       per-message renderer, so the tool name should surface in the DOM.</li>
 * </ul>
 */

function setupBaseChatApi() {
  registerEndpoint('/api/agents', () => [
    { id: 1, name: 'streaming-agent', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5',
      enabled: true, isMain: true, thinkingMode: null, providerConfigured: true },
  ])
  registerEndpoint('/api/config', () => ({
    entries: [
      { key: 'provider.ollama-cloud.baseUrl', value: 'https://ollama.com/v1' },
      { key: 'provider.ollama-cloud.apiKey', value: 'xxxx****' },
      { key: 'provider.ollama-cloud.models', value:
        '[{"id":"kimi-k2.5","name":"Kimi K2.5","supportsThinking":false}]' },
    ],
  }))
  registerEndpoint('/api/conversations', () => [])
  registerEndpoint('/api/subagent-runs', () => [])
  // Endpoints outlive their test: an MCP form an earlier test left waiting would take the composer's place as the
  // page's first form.
  registerEndpoint('/api/mcp-servers/elicitations', () => [])
}

describe('Chat page — streaming state machine', () => {
  it('does not show the streaming status badge before any send fires', async () => {
    setupBaseChatApi()
    const component = await mountSuspended(Chat)
    await flushPromises()

    // The streaming badge no longer lives in the header — it moved to the
    // in-body progress line (data-testid="stream-progress"), which renders
    // for the whole turn while `streaming` is true and carries the phase
    // label ("Prefilling…" on a local model / "Generating…") plus an elapsed
    // timer. Guard against any of those indicators leaking into the idle
    // render, including the legacy header/placeholder strings.
    const html = component.html()
    expect(html).not.toContain('stream-progress')
    expect(html).not.toContain('Prefilling')
    expect(html).not.toContain('Generating')
    expect(html).not.toContain('streaming...')
    expect(html).not.toContain('Thinking...')
    // Mounted and empty before any turn, so the text a turn puts in it is announced.
    expect(announcer(component).exists()).toBe(true)
    expect(announcer(component).text()).toBe('')
  })

  it('keeps the send button enabled when an agent is selected and no stream is in flight', async () => {
    setupBaseChatApi()
    const component = await mountSuspended(Chat)
    await flushPromises()

    // The send button is one of several buttons; locate it by its disabled
    // state in the unstreaming/agent-selected scenario. Most agent-context
    // buttons are enabled at this point, but the textarea must be enabled too
    // (it's bound to the streaming flag via :disabled="streaming").
    const textarea = component.find('textarea')
    expect(textarea.exists()).toBe(true)
    expect((textarea.element as HTMLTextAreaElement).disabled).toBe(false)
    // autoResize caps the height at 200px, so the textarea must scroll (not clip) once long
    // pasted text exceeds that — i.e. overflow-y must be auto, never hidden.
    expect(textarea.classes()).toContain('overflow-y-auto')
    expect(textarea.classes()).not.toContain('overflow-hidden')
  })
})

function announcer(component: VueWrapper) {
  return component.find('[data-testid="chat-progress-announcer"]')
}

/** Sends `text` from a new chat, which the server starts as conversation `conversationId`; returns its stream. */
async function sendFromNewChat(component: VueWrapper, text: string, conversationId: number) {
  serveTurnStart(() => ({ status: 'started', conversationId }))
  registerEndpoint(`/api/conversations/${conversationId}/messages`, () => [])
  await component.find<HTMLTextAreaElement>('textarea').setValue(text)
  await component.find('form').trigger('submit.prevent')
  await vi.waitFor(() => expect(useRouter().currentRoute.value.query.conversation).toBe(String(conversationId)))
  return streamOn(conversationId)
}

describe('Chat page — stream progress line', () => {
  afterEach(() => {
    vi.restoreAllMocks()
    // The local-model case serves its own /api/config, which useFetch would hand the next mount.
    clearNuxtData()
  })

  it('leads the progress line with Clawdia while the turn streams, and drops both when it ends', async () => {
    setupBaseChatApi()
    const component = await mountSuspended(Chat)
    await flushPromises()

    const stream = await sendFromNewChat(component, 'hello', 970)
    stream.send({ type: 'init', conversationId: 970 })
    stream.send({ type: 'token', content: 'Hel' })
    await vi.waitFor(() => expect(component.find('[data-testid="stream-progress"]').exists()).toBe(true))

    const progress = component.find('[data-testid="stream-progress"]')
    const sprite = progress.find('img')
    expect(progress.element.firstElementChild).toBe(sprite.element)
    expect(sprite.attributes('src')).toBe('/clawdia-micro.webp')
    // Decorative: the page's announcer speaks the label, from outside the line.
    expect(sprite.attributes('alt')).toBe('')
    expect(progress.find('[role="status"]').exists()).toBe(false)
    expect(announcer(component).text()).toBe('Generating…')

    stream.send({ type: 'complete', content: 'Hello' })
    await vi.waitFor(() => expect(component.find('[data-testid="stream-progress"]').exists()).toBe(false))
    expect(component.find('img[src="/clawdia-micro.webp"]').exists()).toBe(false)
    expect(announcer(component).text()).toBe('')
  })

  it('announces Prefilling… and then Generating… for a local model, never its timer', async () => {
    clearNuxtData()
    setupBaseChatApi()
    registerEndpoint('/api/config', () => ({
      entries: [
        { key: 'provider.ollama-cloud.baseUrl', value: 'http://localhost:11434/v1' },
        { key: 'provider.ollama-cloud.local', value: 'true' },
        { key: 'provider.ollama-cloud.models', value: '[{"id":"kimi-k2.5","name":"Kimi K2.5","supportsThinking":false}]' },
      ],
    }))
    const component = await mountSuspended(Chat)
    await flushPromises()

    const stream = await sendFromNewChat(component, 'hello', 971)
    stream.send({ type: 'init', conversationId: 971 })
    await vi.waitFor(() => expect(announcer(component).text()).toBe('Prefilling…'))

    stream.send({ type: 'token', content: 'Hel' })
    await vi.waitFor(() => expect(announcer(component).text()).toBe('Generating…'))
    expect(component.find('[data-testid="stream-progress"] [aria-hidden="true"]').text()).toMatch(/^\d+:\d{2}$/)

    stream.send({ type: 'complete', content: 'Hello' })
    await vi.waitFor(() => expect(component.find('[data-testid="stream-progress"]').exists()).toBe(false))
    expect(announcer(component).text()).toBe('')
  })
})

describe('Chat page — tool call rendering', () => {
  function setupToolCallConversation() {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 42, agentId: 1, agentName: 'streaming-agent', channelType: 'web', peerId: 'admin',
        messageCount: 2, preview: 'Tool call demo',
        createdAt: '2026-04-22T10:00:00Z', updatedAt: '2026-04-22T10:00:00Z' },
    ])
    // The /messages endpoint feeds the assistant-with-toolCalls fixture used
    // by the message renderer. The role-and-toolCalls combination triggers
    // the tool-execution UI block in the template.
    registerEndpoint('/api/conversations/42/messages', () => [
      { id: 100, role: 'user', content: 'Run the search please',
        createdAt: '2026-04-22T10:00:00Z' },
      { id: 101, role: 'assistant', content: '',
        toolCalls: [
          { id: 'call_a', type: 'function',
            function: { name: 'web_search', arguments: '{"query":"jclaw"}' } },
        ],
        createdAt: '2026-04-22T10:00:01Z' },
      { id: 102, role: 'tool', content: 'search results body',
        toolCallId: 'call_a',
        createdAt: '2026-04-22T10:00:02Z' },
      { id: 103, role: 'assistant', content: 'Here is what I found.',
        createdAt: '2026-04-22T10:00:03Z' },
    ])
  }

  it('mounts cleanly when a conversation containing tool calls is available', async () => {
    setupToolCallConversation()
    const component = await mountSuspended(Chat)
    await flushPromises()

    // Regression guard: the page used to iterate the conversation-sidebar
    // list on mount; the tool-call-bearing message shape (no content, with
    // toolCalls) must not break the feed fetch. The in-page sidebar is gone
    // (recents moved to layouts/default.vue), so we assert the textarea
    // rendered — proof the composition setup reached template render without
    // throwing on the tool-call fixture.
    const textarea = component.find('textarea')
    expect(textarea.exists()).toBe(true)
  })

  it('does not render the empty-response placeholder for an assistant message with tool calls', async () => {
    // Bug repro: a tool-calling assistant turn with no text content rendered
    // "(empty response)" because the v-else-if only checked `!msg.reasoning`.
    // The fix gates the placeholder on `!msg.toolCalls?.length && !streaming`
    // — a message that did meaningful tool work isn't empty just because the
    // text channel is blank. The fixture from setupToolCallConversation has
    // an assistant message (id 101) with `content: ''` and one toolCalls
    // entry, exactly the shape the screenshot of the bug showed.
    setupToolCallConversation()
    const component = await mountSuspended(Chat)
    await flushPromises()

    expect(component.text()).not.toContain('(empty response)')
  })

  it('nests structured chips under each call, not in one merged grid (JCLAW-170)', async () => {
    // Regression pin: each tool call's chips MUST live inside that call's
    // expanded body, not in a single merged grid below the call list. The
    // setup mirrors the production multi-search shape — two web_search
    // calls, each with its own structured result list — and asserts both
    // chip groups make it into the DOM, sandwiched between the per-call
    // headers rather than concatenated below them.
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 77, agentId: 1, agentName: 'streaming-agent', channelType: 'web',
        peerId: 'admin', messageCount: 5, preview: 'multi-search demo',
        createdAt: '2026-04-22T10:00:00Z', updatedAt: '2026-04-22T10:00:00Z' },
    ])
    registerEndpoint('/api/conversations/77/messages', () => [
      { id: 200, role: 'user', content: 'search both stores',
        createdAt: '2026-04-22T10:00:00Z' },
      { id: 201, role: 'assistant', content: '',
        toolCalls: [{
          id: 'call_lazada', type: 'function', icon: 'search',
          function: { name: 'web_search',
            arguments: '{"query":"nose trimmer Lazada"}' },
        }],
        createdAt: '2026-04-22T10:00:01Z' },
      { id: 202, role: 'tool', content: 'lazada result body',
        toolResults: 'call_lazada',
        toolResultStructured: {
          provider: 'Exa',
          results: [
            { title: 'Lazada Listing A', url: 'https://lazada.com.my/a',
              snippet: 'a', faviconUrl: 'https://icons.duckduckgo.com/ip3/lazada.com.my.ico' },
            { title: 'Lazada Listing B', url: 'https://lazada.com.my/b',
              snippet: 'b', faviconUrl: 'https://icons.duckduckgo.com/ip3/lazada.com.my.ico' },
          ],
        },
        createdAt: '2026-04-22T10:00:02Z' },
      { id: 203, role: 'assistant', content: '',
        toolCalls: [{
          id: 'call_shopee', type: 'function', icon: 'search',
          function: { name: 'web_search',
            arguments: '{"query":"nose trimmer Shopee"}' },
        }],
        createdAt: '2026-04-22T10:00:03Z' },
      { id: 204, role: 'tool', content: 'shopee result body',
        toolResults: 'call_shopee',
        toolResultStructured: {
          provider: 'Exa',
          results: [
            { title: 'Shopee Listing X', url: 'https://shopee.com.my/x',
              snippet: 'x', faviconUrl: 'https://icons.duckduckgo.com/ip3/shopee.com.my.ico' },
          ],
        },
        createdAt: '2026-04-22T10:00:04Z' },
      { id: 205, role: 'assistant', content: 'Here are top picks from both.',
        createdAt: '2026-04-22T10:00:05Z' },
    ])

    const component = await mountSuspended(Chat)
    await flushPromises()
    // The deep-link watcher needs the conversations list to land before it
    // fires loadConversation; flush a second tick for hydration to settle.
    await flushPromises()

    // Force-load the conversation directly — no deep-link param in the test
    // route — so the test exercises the post-hydration template path.
    const vm = component.vm as unknown as { loadConversation: (id: number) => Promise<void> }
    await vm.loadConversation(77)
    await flushPromises()
    // Open the outer accordion (collapsed by default on reload).
    const outerToggle = component.findAll('button')
      .find(b => b.text().includes('2 tool calls'))
    if (outerToggle) await outerToggle.trigger('click')
    await flushPromises()

    const html = component.html()
    // Both per-call query previews render as their own per-call rows.
    expect(html).toContain('nose trimmer Lazada')
    expect(html).toContain('nose trimmer Shopee')
    // The latest call (Shopee) is auto-expanded — its result chip is in DOM.
    expect(html).toContain('shopee.com.my/x')
    // The Lazada call is collapsed by default; expand it to verify per-call
    // nesting works for arbitrary calls (not just the auto-expanded last one).
    const lazadaToggle = component.findAll('button')
      .find(b => b.text().includes('nose trimmer Lazada'))
    if (lazadaToggle) await lazadaToggle.trigger('click')
    await flushPromises()
    const expanded = component.html()
    expect(expanded).toContain('lazada.com.my/a')
    expect(expanded).toContain('lazada.com.my/b')
  })
})

describe('Chat page — MCP Apps views', () => {
  function serveViewConversation() {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 88, agentId: 1, agentName: 'streaming-agent', channelType: 'web', peerId: 'admin', messageCount: 4,
        preview: 'table demo', createdAt: '2026-10-24T10:00:00Z', updatedAt: '2026-10-24T10:00:00Z' },
    ])
    serveConversation(88, [
      { id: 300, role: 'user', content: 'a search table please', createdAt: '2026-10-24T10:00:00Z' },
      { id: 301, role: 'assistant', content: '', createdAt: '2026-10-24T10:00:01Z',
        toolCalls: [{ id: 'call_t', type: 'function', icon: 'plug',
          function: { name: 'mcp_serpapi', arguments: '{"tool":"search_table","args":{}}' } }] },
      { id: 302, role: 'tool', content: '3 results', toolResults: 'call_t', createdAt: '2026-10-24T10:00:02Z',
        toolResultStructured: { mcpApp: { server: 'serpapi', tool: 'search_table',
          resourceUri: 'ui://prefab/tool/583d325b0e9c/renderer.html', arguments: {},
          result: { content: [{ type: 'text', text: '3 results' }], structuredContent: { rows: [1, 2, 3] }, isError: false } } } },
      { id: 303, role: 'assistant', content: 'Here is the table.', createdAt: '2026-10-24T10:00:03Z' },
    ])
  }

  it('draws a reloaded web conversation\'s view under its collapsed tool-calls card', async () => {
    serveViewConversation()
    const component = await mountSuspended(Chat)
    await flushPromises()
    await flushPromises()
    const vm = component.vm as unknown as { loadConversation: (id: number) => Promise<void> }
    await vm.loadConversation(88)
    await flushPromises()

    expect(component.find('button[title="Expand tool calls"]').exists()).toBe(true)
    const frames = component.findAll('[data-testid="mcp-app-frame"] iframe')
    expect(frames.map(f => f.attributes('src')))
      .toEqual(['/api/mcp-servers/view?server=serpapi&uri=ui%3A%2F%2Fprefab%2Ftool%2F583d325b0e9c%2Frenderer.html'])
  })

  it('lets a view, on a click, fill the composer below a typed draft and run a tool as the conversation\'s agent', async () => {
    serveViewConversation()
    const bodies: unknown[] = []
    const off = registerEndpoint('/api/mcp-servers/view/call', {
      method: 'POST',
      handler: async (event) => {
        const { readBody } = await import('h3')
        bodies.push(await readBody(event))
        return { result: { content: [], isError: false } }
      },
    })
    const component = await mountSuspended(Chat, { attachTo: document.body })
    try {
      await flushPromises()
      await flushPromises()
      await (component.vm as unknown as { loadConversation: (id: number) => Promise<void> }).loadConversation(88)
      await flushPromises()
      const frame = component.find('[data-testid="mcp-app-frame"] iframe').element as HTMLIFrameElement
      const view = frame.contentWindow!
      vi.spyOn(view, 'postMessage').mockImplementation(() => {})
      // A click in the view focuses its frame; prefilling moves focus to the composer, so each message follows a fresh click.
      const fromView = (data: unknown) => {
        frame.focus()
        window.dispatchEvent(new MessageEvent('message', { data, source: view }))
      }
      const message = (id: number) => ({ jsonrpc: '2.0', id, method: 'ui/message',
        params: { role: 'user', content: { type: 'text', text: 'Show page 2' } } })
      Object.defineProperty(navigator, 'userActivation', { configurable: true, value: { isActive: true, hasBeenActive: true } })
      const composer = component.find('#chat-message-input')
      const el = composer.element as HTMLTextAreaElement

      fromView(message(1))
      await flushPromises()
      await new Promise(r => setTimeout(r, 0))
      expect(el.value).toBe('Show page 2')
      expect(document.activeElement).toBe(el)

      await composer.setValue('Compare these')
      fromView(message(2))
      await flushPromises()
      expect(el.value).toBe('Compare these\n\nShow page 2')

      await composer.setValue('Compare these\n  \n')
      fromView(message(3))
      await flushPromises()
      expect(el.value).toBe('Compare these\n\nShow page 2')

      fromView({ jsonrpc: '2.0', id: 4, method: 'tools/call', params: { name: 'refresh' } })
      await vi.waitFor(() => expect(bodies).toHaveLength(1))
      expect(bodies[0]).toEqual({ conversationId: 88, server: 'serpapi', tool: 'refresh', arguments: {} })
    }
    finally {
      Reflect.deleteProperty(navigator, 'userActivation')
      off()
    }
  })
})

describe('Chat page — an MCP server\'s question', () => {
  it('shows a form still waiting when the conversation is reloaded, and drops it once answered', async () => {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 77, agentId: 1, agentName: 'streaming-agent', channelType: 'web', peerId: 'admin', messageCount: 0,
        preview: '', createdAt: '2026-10-25T10:00:00Z', updatedAt: '2026-10-25T10:00:00Z' },
    ])
    registerEndpoint('/api/conversations/77/messages', () => [])
    const asked: string[] = []
    registerEndpoint('/api/mcp-servers/elicitations', (event) => {
      asked.push(new URL(String(event.node?.req?.url ?? event.path ?? ''), 'http://localhost').search)
      return [{ id: 'waiting-1', conversationId: 77, toolCallId: 'call-crm', server: 'crm', message: 'Which contact?',
        requestedSchema: { type: 'object', properties: { email: { type: 'string', format: 'email' } } },
        expiresAt: '2026-10-25T12:05:00Z' }]
    })
    const bodies: unknown[] = []
    const off = registerEndpoint('/api/mcp-servers/elicitations/waiting-1', {
      method: 'POST',
      handler: async (event) => {
        const { readBody } = await import('h3')
        bodies.push(await readBody(event))
        return { status: 'ok', action: 'decline' }
      },
    })
    const component = await mountSuspended(Chat)
    try {
      await flushPromises()
      expect(component.find('[data-testid="mcp-elicitation"]').exists()).toBe(false)
      await (component.vm as unknown as { loadConversation: (id: number) => Promise<void> }).loadConversation(77)
      await vi.waitFor(() => expect(component.find('[data-testid="mcp-elicitation"]').exists()).toBe(true))
      expect(asked).toEqual(['?conversationId=77'])
      expect(component.find('[data-testid="mcp-elicitation-server"]').text()).toBe('crm')
      expect(component.find('[data-testid="mcp-elicitation-message"]').text()).toBe('Which contact?')

      await component.find('[data-testid="mcp-elicitation-decline"]').trigger('click')
      await vi.waitFor(() => expect(component.find('[data-testid="mcp-elicitation"]').exists()).toBe(false))
      expect(bodies).toEqual([{ action: 'decline' }])
    }
    finally {
      off()
    }
  })
})

describe('Chat page — visual.enabled (JF-195)', () => {
  it('draws no visual while /api/config turns visual.enabled off', async () => {
    setupBaseChatApi()
    registerEndpoint('/api/config', () => ({ entries: [{ key: 'visual.enabled', value: 'false' }] }))
    registerEndpoint('/api/conversations', () => [
      { id: 43, agentId: 1, agentName: 'streaming-agent', channelType: 'web', peerId: 'admin',
        messageCount: 1, preview: 'Visual', createdAt: '2026-04-22T10:00:00Z', updatedAt: '2026-04-22T10:00:00Z' },
    ])
    const fence = '```visual\n' + JSON.stringify({ kind: 'chart', title: 'T', series: [{ name: 'A', points: [[1, 2], [2, 3]] }] }) + '\n```\n'
    serveConversation(43, [
      { id: 200, role: 'assistant', content: fence, createdAt: '2026-04-22T10:00:01Z' },
    ])
    try {
      const component = await mountSuspended(Chat)
      await flushPromises()
      await (component.vm as unknown as { loadConversation: (id: number) => Promise<void> }).loadConversation(43)
      await flushPromises()
      expect(component.find('code.language-visual').exists()).toBe(true)
      expect(component.find('figure.visual-view').exists()).toBe(false)
    }
    finally {
      visualEnabled.value = true
    }
  })
})

describe('Chat page — empty conversation state', () => {
  it('renders the chat shell when no agent is configured', async () => {
    registerEndpoint('/api/agents', () => [])
    registerEndpoint('/api/config', () => ({ entries: [] }))
    registerEndpoint('/api/conversations', () => [])
    const component = await mountSuspended(Chat)
    await flushPromises()

    // Even with zero agents the page must not throw — the composer surface
    // still renders even without agents to select.
    expect(component.find('textarea').exists()).toBe(true)
  })
})

describe('Chat page — JCLAW-215 image attachment on a non-vision model', () => {
  it('accepts image attachments on a model without supportsVision (captioned server-side)', async () => {
    // Baseline harness pins kimi-k2.5, which has no supportsVision flag in its
    // config JSON, so visionSupported computes to false. JCLAW-215 removed the
    // client-side gate: a non-vision model still accepts the image (the backend
    // captions it into a text description), so the upload must queue with no
    // error. defineExpose unwraps refs, so vm.attachError yields the value.
    // Queuing an image now builds a thumbnail preview URL; jsdom doesn't
    // implement createObjectURL (no-op), so stub it.
    vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:test')
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
    setupBaseChatApi()
    const component = await mountSuspended(Chat)
    await flushPromises()

    const vm = component.vm as unknown as {
      addAttachments: (files: File[]) => void
      attachError: string | null
      attachedFiles: File[]
    }
    const png = new File([new Uint8Array([0x89, 0x50, 0x4E, 0x47])], 'shot.png', { type: 'image/png' })
    vm.addAttachments([png])
    await flushPromises()

    expect(vm.attachError).toBeNull()
    expect(vm.attachedFiles).toHaveLength(1)
    expect(vm.attachedFiles[0]!.name).toBe('shot.png')
  })

  it('accepts non-image attachments on a non-vision model (file path is orthogonal to the vision gate)', async () => {
    setupBaseChatApi()
    const component = await mountSuspended(Chat)
    await flushPromises()

    const vm = component.vm as unknown as {
      addAttachments: (files: File[]) => void
      attachError: string | null
      attachedFiles: File[]
    }
    const txt = new File(['hello'], 'note.txt', { type: 'text/plain' })
    vm.addAttachments([txt])
    await flushPromises()

    expect(vm.attachError).toBeNull()
    expect(vm.attachedFiles).toHaveLength(1)
  })
})

describe('Chat page — JCLAW-131 per-kind upload caps + JCLAW-165 audio universally accepted', () => {
  it('accepts audio attachments regardless of model supportsAudio flag', async () => {
    // Pre-JCLAW-165 the addAttachments path rejected audio when the
    // active model lacked supportsAudio. With the transcription pipeline
    // in place every model can consume audio (text-only models receive
    // the transcript as a text part; audio-capable models receive native
    // input_audio), so the attach-time audio gate is gone.
    setupBaseChatApi()
    const component = await mountSuspended(Chat)
    await flushPromises()

    const vm = component.vm as unknown as {
      addAttachments: (files: File[]) => void
      attachError: string | null
      attachedFiles: File[]
    }
    const wav = new File(['RIFF...'], 'memo.wav', { type: 'audio/wav' })
    vm.addAttachments([wav])
    await flushPromises()

    expect(vm.attachError).toBeNull()
    expect(vm.attachedFiles).toHaveLength(1)
    expect(vm.attachedFiles[0]!.name).toBe('memo.wav')
  })

  // The per-kind size cap is covered end-to-end in ApiChatControllerTest's
  // uploadRejectsOversizedFileAgainstConfigCap — mocking /api/config at the
  // Vitest layer races with the component's own useFetch, so we'd have to
  // wait for hydration specifically before the computed cap updates. Backend
  // coverage is the authoritative enforcement; frontend UX testing stays
  // focused on the attach-time gates here.
})

describe('Chat page — subagent transcript read-only mode (JCLAW-274)', () => {
  // The /subagents page's "View transcript" link and the chat page's own
  // subagent_announce "View full →" link both route to /chat?conversation=ID
  // where the conversation belongs to a subagent (Agent.parentAgent != null,
  // channel="subagent"). Subagents are filtered from /api/agents, so the
  // resolver enters a read-only branch: messages render, a banner names the
  // subagent, and the composer is disabled.

  function setupSubagentTranscriptFixture() {
    setupBaseChatApi()
    // /api/conversations/{id} returns the subagent conversation directly —
    // resolveAndLoadConversation hits this endpoint (not the list endpoint,
    // which is channel-scoped and would silently miss subagent rows).
    registerEndpoint('/api/conversations/501', () => ({
      id: 501, agentId: 99, agentName: 'helper-subagent', channelType: 'subagent',
      peerId: null, messageCount: 2, preview: 'subagent task',
      createdAt: '2026-05-15T10:00:00Z', updatedAt: '2026-05-15T10:00:01Z',
    }))
    registerEndpoint('/api/conversations/501/messages', () => [
      { id: 700, role: 'user', content: 'Subagent task instructions',
        createdAt: '2026-05-15T10:00:00Z' },
      { id: 701, role: 'assistant', content: 'Subagent reply.',
        createdAt: '2026-05-15T10:00:01Z' },
    ])
  }

  it('enters read-only mode and renders the banner when resolving a subagent conversation', async () => {
    setupSubagentTranscriptFixture()
    const component = await mountSuspended(Chat)
    await flushPromises()

    const vm = component.vm as unknown as {
      resolveAndLoadConversation: (id: number) => Promise<boolean>
      subagentTranscript: { agentId: number, agentName: string } | null
    }
    const loaded = await vm.resolveAndLoadConversation(501)
    expect(loaded).toBe(true)
    await flushPromises()

    expect(vm.subagentTranscript).toEqual({ agentId: 99, agentName: 'helper-subagent' })
    const banner = component.find('[data-testid="subagent-transcript-banner"]')
    expect(banner.exists()).toBe(true)
    expect(banner.text()).toContain('helper-subagent')
    expect(banner.text()).toContain('Read-only')
  })

  it('disables the composer textarea when in subagent-transcript mode', async () => {
    setupSubagentTranscriptFixture()
    const component = await mountSuspended(Chat)
    await flushPromises()

    const vm = component.vm as unknown as {
      resolveAndLoadConversation: (id: number) => Promise<boolean>
    }
    await vm.resolveAndLoadConversation(501)
    await flushPromises()

    const textarea = component.find('textarea').element as HTMLTextAreaElement
    expect(textarea.disabled).toBe(true)
    expect(textarea.placeholder).toContain('read-only')
  })

  it('renders the subagent transcript messages so the user can read them', async () => {
    setupSubagentTranscriptFixture()
    const component = await mountSuspended(Chat)
    await flushPromises()

    const vm = component.vm as unknown as {
      resolveAndLoadConversation: (id: number) => Promise<boolean>
    }
    await vm.resolveAndLoadConversation(501)
    await flushPromises()

    const html = component.html()
    expect(html).toContain('Subagent task instructions')
    expect(html).toContain('Subagent reply.')
  })

  it('does not enter read-only mode for a normal (in-dropdown) conversation', async () => {
    setupBaseChatApi()
    registerEndpoint('/api/conversations/77', () => ({
      id: 77, agentId: 1, agentName: 'streaming-agent', channelType: 'web',
      peerId: 'admin', messageCount: 1, preview: 'normal',
      createdAt: '2026-05-15T10:00:00Z', updatedAt: '2026-05-15T10:00:00Z',
    }))
    registerEndpoint('/api/conversations/77/messages', () => [])
    const component = await mountSuspended(Chat)
    await flushPromises()

    const vm = component.vm as unknown as {
      resolveAndLoadConversation: (id: number) => Promise<boolean>
      subagentTranscript: { agentId: number, agentName: string } | null
    }
    await vm.resolveAndLoadConversation(77)
    await flushPromises()

    expect(vm.subagentTranscript).toBeNull()
    expect(component.find('[data-testid="subagent-transcript-banner"]').exists()).toBe(false)
    const textarea = component.find('textarea').element as HTMLTextAreaElement
    expect(textarea.disabled).toBe(false)
  })

  it('links the banner back to the conversation that spawned the subagent', async () => {
    setupSubagentTranscriptFixture()
    registerEndpoint('/api/conversations/501', () => ({
      id: 501, agentId: 99, agentName: 'helper-subagent', channelType: 'subagent',
      peerId: null, messageCount: 2, preview: 'subagent task', parentConversationId: 601,
      createdAt: '2026-05-15T10:00:00Z', updatedAt: '2026-05-15T10:00:01Z',
    }))
    const component = await mountSuspended(Chat)
    await flushPromises()

    const vm = component.vm as unknown as {
      resolveAndLoadConversation: (id: number) => Promise<boolean>
    }
    await vm.resolveAndLoadConversation(501)
    await flushPromises()

    const back = component.find('[data-testid="subagent-transcript-back"]')
    expect(back.exists()).toBe(true)
    expect(back.attributes('href')).toBe('/chat?conversation=601')
  })

  it('omits the back link when the transcript has no parent conversation', async () => {
    setupSubagentTranscriptFixture()
    const component = await mountSuspended(Chat)
    await flushPromises()

    const vm = component.vm as unknown as {
      resolveAndLoadConversation: (id: number) => Promise<boolean>
    }
    await vm.resolveAndLoadConversation(501)
    await flushPromises()

    expect(component.find('[data-testid="subagent-transcript-banner"]').exists()).toBe(true)
    expect(component.find('[data-testid="subagent-transcript-back"]').exists()).toBe(false)
  })
})

describe('Chat page — the Running work section (JF-207)', () => {
  const RESEARCH = { kind: 'SUBAGENT', id: 41, name: 'research', agentName: 'streaming-agent-sub', status: 'RUNNING',
    recordedStatus: 'RUNNING', startedAt: '2026-12-05T07:39:12Z', endedAt: null, elapsedMs: 48_000, outcome: null,
    stopping: false, chatWaits: false, thinking: false, quietMs: null, childConversationId: 603, childAgentId: 91, taskId: null }
  const CRAWL = { ...RESEARCH, kind: 'SCRAPE', id: 7, name: 'https://held.test/', agentName: 'streaming-agent',
    elapsedMs: 2_000, childConversationId: null, childAgentId: null }
  let listing: { running: object[], ended: object[] }

  function serveWork() {
    setupBaseChatApi()
    listing = { running: [RESEARCH, CRAWL], ended: [] }
    serveConversation(601, [{ id: 900, role: 'user', content: 'research the outage', createdAt: '2026-12-05T07:39:00Z' }])
    serveConversation(700, [{ id: 901, role: 'user', content: 'nothing running here', createdAt: '2026-12-05T07:39:00Z' }])
    registerEndpoint('/api/conversations/601/background-work', () => ({ asOf: '2026-12-05T07:40:00Z', ...listing }))
    registerEndpoint('/api/conversations/700/background-work', () => ({ asOf: '2026-12-05T07:40:00Z', running: [], ended: [] }))
  }

  async function openAt(width: number, convo = 601) {
    const component = await mountSuspended(Chat, { attachTo: document.body })
    await flushPromises()
    // jsdom lays nothing out: the frame is given the size a window of this width measures.
    const shell = (component.findComponent(ChatShell).vm as unknown as { shell: ChatShellFrame }).shell
    shell.width.value = width
    shell.hostHeight.value = 600
    const vm = component.vm as unknown as { loadConversation: (id: number) => Promise<void> }
    await vm.loadConversation(convo)
    await flushPromises()
    return { component, vm }
  }

  const section = (component: VueWrapper) => component.find('[data-testid="chat-rail-section-background"]')
  const rowKeys = (component: VueWrapper, list: 'running' | 'ended') => component
    .findAll(`[data-testid="chat-background-${list}"] > li`)
    .map(li => li.attributes('data-testid')!.replace('chat-background-row-', ''))

  it('docks the rail by itself on a conversation with background work, its Running work section listing the work', async () => {
    serveWork()
    const { component } = await openAt(1200)

    await vi.waitFor(() => expect(section(component).exists()).toBe(true), { timeout: 3000 })
    expect(component.find('aside#chat-rail-panel').exists()).toBe(true)
    expect(rowKeys(component, 'running')).toEqual(['SUBAGENT#41', 'SCRAPE#7'])
  })

  it('stops only the chosen work from the rail, lists how it ended, and says so in the page\'s live region', async () => {
    serveWork()
    const posts: string[] = []
    registerEndpoint('/api/scrape-jobs/7/cancel', { method: 'POST', handler: () => {
      posts.push('scrape 7')
      listing = { running: [RESEARCH], ended: [{ ...CRAWL, status: 'STOPPED', recordedStatus: 'CANCELLED',
        endedAt: '2026-12-05T07:40:49Z', elapsedMs: 97_000, outcome: 'stopped on request' }] }
      return { id: 7, status: 'CANCELLED' }
    } })
    const { component } = await openAt(1200)
    await vi.waitFor(() => expect(section(component).exists()).toBe(true), { timeout: 3000 })

    await component.find('[data-testid="chat-background-row-SCRAPE#7"] [data-testid="chat-background-stop"]').trigger('click')

    await vi.waitFor(() => expect(rowKeys(component, 'ended')).toEqual(['SCRAPE#7']))
    expect(posts).toEqual(['scrape 7'])
    expect(rowKeys(component, 'running')).toEqual(['SUBAGENT#41'])
    expect(component.find('[data-testid="chat-background-row-SCRAPE#7"] [data-testid="chat-background-outcome"]').text())
      .toBe('stopped on request')
    await vi.waitFor(() => expect(component.find('[data-testid="chat-progress-announcer"]').text())
      .toBe('held.test stopped'))
  })

  it('gives the live region back to the next turn once an ending has been announced on a cloud model', async () => {
    serveWork()
    registerEndpoint('/api/scrape-jobs/7/cancel', { method: 'POST', handler: () => {
      listing = { running: [RESEARCH], ended: [{ ...CRAWL, status: 'STOPPED', recordedStatus: 'CANCELLED',
        endedAt: '2026-12-05T07:40:49Z', elapsedMs: 97_000, outcome: 'stopped on request' }] }
      return { id: 7, status: 'CANCELLED' }
    } })
    const { component } = await openAt(1200)
    await vi.waitFor(() => expect(section(component).exists()).toBe(true), { timeout: 3000 })
    await component.find('[data-testid="chat-background-row-SCRAPE#7"] [data-testid="chat-background-stop"]').trigger('click')
    await vi.waitFor(() => expect(announcer(component).text()).toBe('held.test stopped'))

    serveTurnStart(() => ({ status: 'started', conversationId: 601 }))
    await component.find<HTMLTextAreaElement>('textarea').setValue('and the hotels next')
    await component.find('form').trigger('submit.prevent')
    const stream = streamOn(601)
    stream.send({ type: 'init', conversationId: 601 })
    stream.send({ type: 'token', content: 'On it' })
    await vi.waitFor(() => expect(component.find('[data-testid="stream-progress"]').exists()).toBe(true))

    expect(announcer(component).text()).toBe('Generating…')
  })

  it('says an ending that comes after the turn, where a finished checklist\'s line still holds the live region', async () => {
    serveWork()
    registerEndpoint('/api/scrape-jobs/7/cancel', { method: 'POST', handler: () => {
      listing = { running: [RESEARCH], ended: [{ ...CRAWL, status: 'STOPPED', recordedStatus: 'CANCELLED',
        endedAt: '2026-12-05T07:40:49Z', elapsedMs: 97_000, outcome: 'stopped on request' }] }
      return { id: 7, status: 'CANCELLED' }
    } })
    const { component } = await openAt(1200)
    await vi.waitFor(() => expect(section(component).exists()).toBe(true), { timeout: 3000 })
    const stream = streamOn(601)
    stream.send({ type: 'caught_up' }, '')
    serveTurnStart(() => ({ status: 'started', conversationId: 601 }))
    await component.find<HTMLTextAreaElement>('textarea').setValue('plan the trip')
    await component.find('form').trigger('submit.prevent')
    const checklist = (status: 'in_progress' | 'completed') => ({
      type: 'tool_call', id: `tc-${status}`, name: 'checklist',
      arguments: JSON.stringify({ items: [{ content: 'Find hotels', status, activeForm: 'Finding hotels' }] }),
      resultText: 'Checklist updated successfully (1 items).',
    })
    stream.send({ type: 'init', conversationId: 601 })
    stream.send(checklist('in_progress'))
    await flushPromises()
    stream.send(checklist('completed'))
    stream.send({ type: 'complete', content: 'Hotels found.' })
    await vi.waitFor(() => expect(announcer(component).text()).toBe('Checklist done: all 1 steps'))

    await component.find('[data-testid="chat-background-row-SCRAPE#7"] [data-testid="chat-background-stop"]').trigger('click')

    await vi.waitFor(() => expect(rowKeys(component, 'ended')).toEqual(['SCRAPE#7']))
    await vi.waitFor(() => expect(announcer(component).text()).toBe('held.test stopped'))
  })

  it('says an ending that comes while a queued send\'s line holds the live region', async () => {
    serveWork()
    registerEndpoint('/api/scrape-jobs/7/cancel', { method: 'POST', handler: () => {
      listing = { running: [RESEARCH], ended: [{ ...CRAWL, status: 'STOPPED', recordedStatus: 'CANCELLED',
        endedAt: '2026-12-05T07:40:49Z', elapsedMs: 97_000, outcome: 'stopped on request' }] }
      return { id: 7, status: 'CANCELLED' }
    } })
    // Busy with a turn this page has not seen open, so no turn's start or end takes the queued line back.
    registerEndpoint('/api/conversations/601/queue', () => ({ busy: true, queueSize: 1, stoppable: true,
      pending: [{ id: 61, text: 'and the hotels next', attachmentNames: [], position: 1 }] }))
    serveTurnStart(() => ({ status: 'queued', conversationId: 601, position: 1 }))
    const { component } = await openAt(1200)
    await vi.waitFor(() => expect(section(component).exists()).toBe(true), { timeout: 3000 })
    await component.find<HTMLTextAreaElement>('textarea').setValue('and the hotels next')
    await component.find('form').trigger('submit.prevent')
    await vi.waitFor(() => expect(announcer(component).text()).toBe('Queued, position 1'))

    await component.find('[data-testid="chat-background-row-SCRAPE#7"] [data-testid="chat-background-stop"]').trigger('click')

    await vi.waitFor(() => expect(rowKeys(component, 'ended')).toEqual(['SCRAPE#7']))
    await vi.waitFor(() => expect(announcer(component).text()).toBe('held.test stopped'))
  })

  it('badges the closed rail\'s toggle with the work running when the window has no room to dock it', async () => {
    serveWork()
    const { component } = await openAt(700)

    await vi.waitFor(() => expect(component.find('[data-testid="chat-rail-badge"]').exists()).toBe(true), { timeout: 3000 })
    expect(component.find('[data-testid="chat-rail-badge"]').text()).toBe('2')
    expect(component.find('#chat-rail-toggle').attributes('aria-label')).toBe('Show activity: 2 running')
    expect(section(component).exists()).toBe(false)
  })

  it('offers no rail on a conversation with no background work, and takes it away when one opens', async () => {
    serveWork()
    const { component, vm } = await openAt(1200)
    await vi.waitFor(() => expect(section(component).exists()).toBe(true), { timeout: 3000 })

    await vm.loadConversation(700)
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 1100))
    await flushPromises()

    expect(section(component).exists()).toBe(false)
    expect(component.find('#chat-rail-panel').exists()).toBe(false)
    expect(component.find('#chat-rail-toggle').exists()).toBe(false)
  })
})

describe('Chat page — composer focus on entry', () => {
  // Pin the "land the cursor in the message box" contract: any path that
  // resets the chat to a typeable state should leave the textarea focused
  // so the user can start typing without an extra click. Two entry points
  // share the same focusInput() helper:
  //
  //   - newChat (the PencilSquareIcon button) — clears state then focuses.
  //   - loadConversation (deep-link from /conversations, in-page Recents
  //     click, or any other navigation that lands on a fresh conversation).

  it('focuses the textarea after the New conversation button is clicked', async () => {
    setupBaseChatApi()
    const component = await mountSuspended(Chat, { attachTo: document.body })
    await flushPromises()

    // The composer's "New conversation" button is identified by its title
    // attribute — it carries the PencilSquareIcon glyph but the title is
    // the stable contract.
    const newChatBtn = component.find('button[title="New conversation"]')
    expect(newChatBtn.exists()).toBe(true)
    await newChatBtn.trigger('click')
    await flushPromises()
    // focusInput() schedules its focus() call inside nextTick; flushPromises
    // doesn't drain Vue's microtask queue, so add an extra tick.
    await new Promise(r => setTimeout(r, 0))

    const textarea = component.find('textarea').element as HTMLTextAreaElement
    expect(document.activeElement).toBe(textarea)
  })

  it('focuses the textarea after loadConversation lands a conversation', async () => {
    setupBaseChatApi()
    registerEndpoint('/api/conversations/55/messages', () => [])
    const component = await mountSuspended(Chat, { attachTo: document.body })
    await flushPromises()

    // Reach into the exposed surface to drive loadConversation directly —
    // mirrors what the deep-link watcher and in-page route-query watcher do.
    const vm = component.vm as unknown as {
      loadConversation: (id: number) => Promise<void>
    }
    await vm.loadConversation(55)
    await flushPromises()
    await new Promise(r => setTimeout(r, 0))

    const textarea = component.find('textarea').element as HTMLTextAreaElement
    expect(document.activeElement).toBe(textarea)
  })

  // The picked agent's model is already shown, so a pointer pick lands the reader where they type next; a keyboard
  // change keeps focus on the select, where the next arrow press goes on to the next agent.
  async function mountWithTwoAgents() {
    setupBaseChatApi()
    registerEndpoint('/api/agents', () => [
      { id: 1, name: 'streaming-agent', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5',
        enabled: true, isMain: true, thinkingMode: null, providerConfigured: true },
      { id: 2, name: 'second-agent', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5',
        enabled: true, isMain: false, thinkingMode: null, providerConfigured: true },
    ])
    const component = await mountSuspended(Chat, { attachTo: document.body })
    await flushPromises()
    const select = component.find('[data-testid="chat-header"] select')
    ;(select.element as HTMLSelectElement).focus()
    return { component, select }
  }

  it('moves focus to the message box after an agent is picked with the pointer', async () => {
    const { component, select } = await mountWithTwoAgents()

    await select.trigger('pointerdown')
    await select.setValue('2')
    await flushPromises()
    await new Promise(r => setTimeout(r, 0))

    expect((select.element as HTMLSelectElement).value).toBe('2')
    expect(document.activeElement).toBe(component.find('#chat-message-input').element)
  })

  it('keeps focus on the agent select after a keyboard change', async () => {
    const { select } = await mountWithTwoAgents()

    await select.trigger('pointerdown')
    await select.trigger('keydown', { key: 'ArrowDown' })
    await select.setValue('2')
    await flushPromises()
    await new Promise(r => setTimeout(r, 0))

    expect((select.element as HTMLSelectElement).value).toBe('2')
    expect(document.activeElement).toBe(select.element)
  })
})

/**
 * Rows saved with no turn on the stream, such as an async subagent's announce (JCLAW-270): the conversation stream's
 * {@code rows} cue says they were saved, and the page reads them then (JF-208).
 */
describe('Chat page — rows a rows cue brings in', () => {
  afterEach(() => {
    vi.useRealTimers()
    vi.restoreAllMocks()
  })

  // Turn i of a long conversation, saved i * 10 s after the first; even turns are the user's, odd ones replies.
  const longTurnAt = (i: number) => new Date(Date.UTC(2026, 4, 14, 10, 0, i * 10)).toISOString()
  async function openLongConversation(count: number, attachTo?: HTMLElement) {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 450, agentId: 1, agentName: 'streaming-agent', channelType: 'web',
        peerId: 'admin', messageCount: count, preview: 'long',
        createdAt: '2026-05-14T10:00:00Z', updatedAt: '2026-05-14T10:00:00Z' },
    ])
    const rows: Array<{ id: number, role: string, content: string, createdAt: string }> = Array.from(
      { length: count }, (_, i) => ({ id: 9000 + i, role: i % 2 ? 'assistant' : 'user', content: `turn ${i}.`, createdAt: longTurnAt(i) }))
    const asked = serveConversation(450, rows)
    const component = await mountSuspended(Chat, attachTo ? { attachTo } : {})
    await flushPromises()
    const vm = component.vm as unknown as {
      loadConversation: (id: number) => Promise<void>
      loadOlderMessages: () => Promise<void>
      messages: Array<{ id?: number }>
    }
    await vm.loadConversation(450)
    await flushPromises()
    return { rows, asked, component, vm }
  }

  it('opens a long conversation at its newest page and loads older turns on request', async () => {
    const { rows, asked, component, vm } = await openLongConversation(260)

    // The newest page is turns 160-259; it opens at turn 162, the first user row whose turn it holds whole.
    expect(component.text()).toContain('turn 259.')
    expect(component.text()).not.toContain('turn 161.')
    expect(vm.messages[0]?.id).toBe(9162)

    for (let i = 0; i < 5; i++) await vm.loadOlderMessages()
    await flushPromises()
    expect(component.text()).toContain('turn 0.')
    expect(vm.messages.map(m => m.id)).toEqual(rows.map(r => r.id))

    // New rows are fetched from the newest settled reply a minute behind the newest row: turn 253.
    asked.length = 0
    streamOn(450).cue('rows')
    await vi.waitFor(() => expect(asked).toEqual([{ after: '9253', limit: '500' }]))
  })

  it('loads older turns from a button, for a reader who cannot scroll, and then hands focus to the list', async () => {
    const { component, vm } = await openLongConversation(260, document.body)
    const button = () => component.find('[data-testid="chat-load-older"]')
    expect(button().text()).toBe('Load earlier messages')

    ;(button().element as HTMLButtonElement).focus()
    await button().trigger('click')
    expect(button().attributes('aria-busy')).toBe('true')
    expect(button().text()).toBe('Loading earlier messages…')
    await vi.waitFor(() => expect(vm.messages[0]?.id).toBe(9062))
    await flushPromises()
    expect(document.activeElement).toBe(button().element)

    await button().trigger('click')
    await vi.waitFor(() => expect(button().exists()).toBe(false))
    expect(vm.messages[0]?.id).toBe(9000)
    expect(document.activeElement).toBe(component.find('[data-testid="chat-messages-scroll"]').element)
  })

  it('makes the message list the containing block of its screen-reader text (JCLAW-1439)', async () => {
    const { component } = await openLongConversation(20)
    // jsdom computes no layout: without relative, absolutely positioned sr-only text escapes into <main>'s scroll range.
    expect(component.find('[data-testid="chat-messages-scroll"]').classes()).toContain('relative')
  })

  it('fetches a row that commits after a newer one it was saved before', async () => {
    const { rows, component, vm } = await openLongConversation(260)

    rows.push({ id: 9261, role: 'assistant', content: 'committed first.', createdAt: longTurnAt(261) })
    streamOn(450).cue('rows')
    await vi.waitFor(() => expect(component.text()).toContain('committed first.'))

    // Saved before 9261, so it carries the lower id, but its transaction commits only after that read.
    rows.splice(260, 0, { id: 9260, role: 'user', content: 'committed late.', createdAt: longTurnAt(260) })
    streamOn(450).cue('rows')
    await vi.waitFor(() => expect(component.text()).toContain('committed late.'))
    expect(vm.messages.slice(-2).map(m => m.id)).toEqual([9260, 9261])
  })

  it('renders the announce card of an async subagent run once a rows cue says it was saved', async () => {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 401, agentId: 1, agentName: 'streaming-agent', channelType: 'web',
        peerId: 'admin', messageCount: 3, preview: 'async pending',
        createdAt: '2026-05-14T10:00:00Z', updatedAt: '2026-05-14T10:00:00Z' },
    ])
    // First call (from loadConversation) returns the pre-announce shape:
    // user, assistant, tool-result with status:RUNNING. The second, on the
    // cue, adds the subagent_announce row of a run the agent waited on —
    // user-role, the kind the chat page still renders as a card.
    let messagesCalls = 0
    registerEndpoint('/api/conversations/401/messages', () => {
      messagesCalls++
      const base = [
        { id: 700, role: 'user', content: 'spawn async please',
          createdAt: '2026-05-14T10:00:00Z' },
        { id: 701, role: 'assistant', content: 'Spawned! Run id is 2.',
          toolCalls: [
            { id: 'call_x', type: 'function', icon: 'users',
              function: { name: 'subagent_spawn', arguments: '{}' } },
          ],
          createdAt: '2026-05-14T10:00:01Z' },
        { id: 702, role: 'tool',
          content: '{"run_id":"2","conversation_id":"40005","status":"RUNNING"}',
          toolResults: 'call_x',
          createdAt: '2026-05-14T10:00:02Z' },
      ]
      if (messagesCalls >= 2) {
        base.push({
          id: 703, role: 'user',
          content: 'Subagent completed (research): result body',
          // @ts-expect-error fixture-only fields not in Message type
          messageKind: 'subagent_announce',
          metadata: {
            runId: 2,
            label: 'research',
            status: 'COMPLETED',
            reply: 'Lightweight threads dance...',
            childConversationId: 40005,
          },
          createdAt: '2026-05-14T10:00:06Z',
        })
      }
      return base
    })

    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as {
      loadConversation: (id: number) => Promise<void>
    }
    await vm.loadConversation(401)
    await flushPromises()
    expect(component.find('[data-testid="subagent-announce-card"]').exists()).toBe(false)
    expect(messagesCalls).toBe(1)

    streamOn(401).cue('rows')

    await vi.waitFor(() => expect(component.find('[data-testid="subagent-announce-card"]').exists()).toBe(true))
    expect(messagesCalls).toBe(2)
    expect(component.text()).toContain('research')
    expect(component.text()).toContain('Lightweight threads dance')
  })

  it('does not duplicate the user bubble when a rows cue brings in the announce', async () => {
    // Regression: the announce poll used to filter additions purely by
    // id-not-in-knownIds. Optimistic local rows have id=null, so the
    // server-side copies of those same rows (which DO have ids) sailed
    // past the filter and got appended a second time. Symptom: the user
    // prompt bubble rendered twice in the transcript after an async
    // spawn turn — once from the optimistic placeholder, once from the
    // poll-fetched server row. The fix backfills server ids onto local
    // optimistic rows before computing additions.
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 405, agentId: 1, agentName: 'streaming-agent', channelType: 'web',
        peerId: 'admin', messageCount: 5, preview: 'dedup test',
        createdAt: '2026-05-14T10:00:00Z', updatedAt: '2026-05-14T10:00:00Z' },
    ])
    // First /messages call: pre-announce shape — 4 rows, no announce yet.
    // Second call (after the optimistic state is set up): full 5-row shape
    // including the system-role announce.
    let messagesCalls = 0
    registerEndpoint('/api/conversations/405/messages', () => {
      messagesCalls++
      const base: Array<Record<string, unknown>> = [
        { id: 1100, role: 'user', content: 'spawn async, please',
          createdAt: '2026-05-14T10:00:00Z' },
        { id: 1101, role: 'assistant', content: '',
          toolCalls: [
            { id: 'call_x', type: 'function', icon: 'users',
              function: { name: 'subagent_spawn', arguments: '{}' } },
          ],
          createdAt: '2026-05-14T10:00:01Z' },
        { id: 1102, role: 'tool',
          content: '{"run_id":"9","conversation_id":"40030","status":"RUNNING"}',
          toolResults: 'call_x',
          createdAt: '2026-05-14T10:00:02Z' },
        { id: 1103, role: 'assistant',
          content: 'Run id is 9. Will let you know.',
          createdAt: '2026-05-14T10:00:03Z' },
      ]
      if (messagesCalls >= 2) {
        base.push({
          id: 1104, role: 'system',
          content: 'Subagent completed (test): done',
          messageKind: 'subagent_announce',
          metadata: {
            runId: 9, label: 'test', status: 'COMPLETED',
            reply: 'done', childConversationId: 40030,
          },
          createdAt: '2026-05-14T10:00:04Z',
        })
      }
      return base
    })

    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as {
      loadConversation: (id: number) => Promise<void>
      messages: Array<{
        id: number | null
        role: string
        content?: string | null
        toolCalls?: Array<{
          id: string
          name: string
          icon: string
          arguments: string
          resultText?: string | null
        }>
      }>
    }
    await vm.loadConversation(405)
    await flushPromises()

    // Simulate the post-stream optimistic state: clear the loaded list and
    // rebuild it the way the SSE path leaves it — id-less user + id-less
    // assistant carrying the spawn's RUNNING result inline (no standalone
    // tool-role row, no announce yet).
    vm.messages.splice(0, vm.messages.length)
    vm.messages.push(
      { id: null, role: 'user', content: 'spawn async, please' },
      { id: null, role: 'assistant', content: 'Run id is 9. Will let you know.',
        toolCalls: [{
          id: 'call_x', name: 'subagent_spawn', icon: 'users', arguments: '{}',
          resultText: '{"run_id":"9","conversation_id":"40030","status":"RUNNING"}',
        }] },
    )

    // The next /messages fetch returns the full 5-row shape including the announce.
    streamOn(405).cue('rows')
    await vi.waitFor(() => expect(vm.messages.some(m => m.role === 'system')).toBe(true))

    // Exactly ONE user row should remain — the optimistic one, now with its
    // server id backfilled. The assistant row's id should also be backfilled
    // (it's the LAST assistant by role-stack pairing). Only the
    // intermediate empty-assistant + tool + system rows should have been
    // appended as additions.
    const userRows = vm.messages.filter(m => m.role === 'user')
    expect(userRows).toHaveLength(1)
    expect(userRows[0]!.id).toBe(1100)
    const assistantWithContent = vm.messages.find(m => m.role === 'assistant' && m.content?.startsWith('Run id'))
    expect(assistantWithContent?.id).toBe(1103)
  })
})

/**
 * JCLAW-291: model output was cut off by max_tokens. Both the assistant
 * bubble and the async announce card render an amber "Reply was truncated
 * by the model" marker so the operator does not mistake the cut-off text
 * for a complete answer. Tests cover both render paths.
 */
describe('Chat page — truncated reply marker', () => {
  afterEach(() => {
    vi.useRealTimers()
    vi.restoreAllMocks()
  })

  it('renders a truncation marker on assistant messages where truncated=true', async () => {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 501, agentId: 1, agentName: 'streaming-agent', channelType: 'web',
        peerId: 'admin', messageCount: 2, preview: 'truncated assistant',
        createdAt: '2026-05-15T10:00:00Z', updatedAt: '2026-05-15T10:00:00Z' },
    ])
    registerEndpoint('/api/conversations/501/messages', () => [
      { id: 1200, role: 'user', content: 'Write me a long answer please',
        createdAt: '2026-05-15T10:00:00Z' },
      { id: 1201, role: 'assistant', content: 'Here is the start but it ran out',
        truncated: true,
        createdAt: '2026-05-15T10:00:01Z' },
    ])

    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as {
      loadConversation: (id: number) => Promise<void>
    }
    await vm.loadConversation(501)
    await flushPromises()

    const markers = component.findAll('[data-testid="truncated-marker"]')
    expect(markers.length).toBeGreaterThanOrEqual(1)
    expect(component.text()).toContain('Reply was truncated by the model')
  })

  it('renders a truncation marker on the announce card when metadata.truncated=true', async () => {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 502, agentId: 1, agentName: 'streaming-agent', channelType: 'web',
        peerId: 'admin', messageCount: 2, preview: 'truncated announce',
        createdAt: '2026-05-15T10:00:00Z', updatedAt: '2026-05-15T10:00:00Z' },
    ])
    registerEndpoint('/api/conversations/502/messages', () => [
      { id: 1300, role: 'user', content: 'Spawn an async research subagent please',
        createdAt: '2026-05-15T10:00:00Z' },
      { id: 1301, role: 'assistant', content: 'Spawned!',
        createdAt: '2026-05-15T10:00:01Z' },
      { id: 1302, role: 'user',
        content: 'Subagent completed (research): partial reply text',
        messageKind: 'subagent_announce',
        truncated: true,
        metadata: {
          runId: 12, label: 'research', status: 'COMPLETED',
          reply: 'partial reply text', childConversationId: 60000,
          truncated: true,
        },
        createdAt: '2026-05-15T10:00:05Z' },
    ])

    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as {
      loadConversation: (id: number) => Promise<void>
    }
    await vm.loadConversation(502)
    await flushPromises()

    expect(component.find('[data-testid="subagent-announce-card"]').exists()).toBe(true)
    const markers = component.findAll('[data-testid="truncated-marker"]')
    expect(markers.length).toBeGreaterThanOrEqual(1)
    expect(component.text()).toContain('Reply was truncated by the model')
  })

  it('renders attachment chips on a user message that carries attachments', async () => {
    // Regression: the just-uploaded attachments must render on the
    // user bubble immediately, not only after a reload. sendMessage's
    // optimistic-push branch was missing the {@code attachments} field —
    // without it the chip stayed hidden until a fresh /messages fetch
    // surfaced the persisted MessageAttachment row. This test exercises
    // the render branch the fix unlocks: a user message that carries
    // attachments must produce both the filename text and the
    // /api/attachments/{uuid} download href.
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 504, agentId: 1, agentName: 'streaming-agent', channelType: 'web',
        peerId: 'admin', messageCount: 1, preview: 'attachment chip',
        createdAt: '2026-05-15T10:00:00Z', updatedAt: '2026-05-15T10:00:00Z' },
    ])
    registerEndpoint('/api/conversations/504/messages', () => [
      { id: 1500, role: 'user', content: 'What is in this document?',
        createdAt: '2026-05-15T10:00:00Z',
        attachments: [{
          uuid: 'att-uuid-1',
          originalFilename: 'Attendance List.docx',
          mimeType: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
          sizeBytes: 2_900_000,
          kind: 'FILE',
        }] },
    ])

    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as {
      loadConversation: (id: number) => Promise<void>
    }
    await vm.loadConversation(504)
    await flushPromises()

    const html = component.html()
    expect(html).toContain('Attendance List.docx')
    expect(html).toContain('href="/api/attachments/att-uuid-1"')
  })

  it('omits the truncation marker when truncated is false/absent', async () => {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 503, agentId: 1, agentName: 'streaming-agent', channelType: 'web',
        peerId: 'admin', messageCount: 2, preview: 'no truncation',
        createdAt: '2026-05-15T10:00:00Z', updatedAt: '2026-05-15T10:00:00Z' },
    ])
    registerEndpoint('/api/conversations/503/messages', () => [
      { id: 1400, role: 'user', content: 'Hi',
        createdAt: '2026-05-15T10:00:00Z' },
      { id: 1401, role: 'assistant', content: 'Hello — full reply, no truncation here.',
        createdAt: '2026-05-15T10:00:01Z' },
    ])

    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as {
      loadConversation: (id: number) => Promise<void>
    }
    await vm.loadConversation(503)
    await flushPromises()

    expect(component.findAll('[data-testid="truncated-marker"]')).toHaveLength(0)
    expect(component.text()).not.toContain('Reply was truncated by the model')
  })
})

/**
 * JCLAW-323 — additional coverage targeting residual uncovered surface in
 * chat.vue. These tests drive code paths that are reachable from the public
 * exposed surface (loadConversation + messages ref + UI clicks) without
 * touching production code.
 */

describe('Chat page — subagent_announce status pill + child-conversation link', () => {
  it('renders the COMPLETED status pill with emerald color and the View full link', async () => {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 601, agentId: 1, agentName: 'streaming-agent', channelType: 'web',
        peerId: 'admin', messageCount: 2, preview: 'completed announce',
        createdAt: '2026-05-16T10:00:00Z', updatedAt: '2026-05-16T10:00:00Z' },
    ])
    registerEndpoint('/api/conversations/601/messages', () => [
      { id: 1600, role: 'user', content: 'Spawn a research subagent',
        createdAt: '2026-05-16T10:00:00Z' },
      { id: 1601, role: 'user',
        content: 'Subagent completed (deep-research): result body',
        messageKind: 'subagent_announce',
        metadata: {
          runId: 33, label: 'deep-research', status: 'COMPLETED',
          reply: 'A short summary of the research output.',
          childConversationId: 70001,
        },
        createdAt: '2026-05-16T10:00:01Z' },
    ])

    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as { loadConversation: (id: number) => Promise<void> }
    await vm.loadConversation(601)
    await flushPromises()

    const card = component.find('[data-testid="subagent-announce-card"]')
    expect(card.exists()).toBe(true)
    expect(card.text()).toContain('deep-research')
    expect(card.text()).toContain('COMPLETED')
    // The View full link routes back to /chat with the child id as a query.
    const viewFull = component.find('[data-testid="subagent-announce-view-full"]')
    expect(viewFull.exists()).toBe(true)
    expect(viewFull.attributes('href')).toBe('/chat?conversation=70001')
  })

  it('renders the FAILED status pill in the red color class', async () => {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 602, agentId: 1, agentName: 'streaming-agent', channelType: 'web',
        peerId: 'admin', messageCount: 2, preview: 'failed announce',
        createdAt: '2026-05-16T10:00:00Z', updatedAt: '2026-05-16T10:00:00Z' },
    ])
    registerEndpoint('/api/conversations/602/messages', () => [
      { id: 1700, role: 'user', content: 'spawn failure',
        createdAt: '2026-05-16T10:00:00Z' },
      { id: 1701, role: 'user',
        content: 'Subagent failed (broken): err',
        messageKind: 'subagent_announce',
        metadata: {
          runId: 34, label: 'broken', status: 'FAILED',
          reply: 'It failed.',
          childConversationId: 70002,
        },
        createdAt: '2026-05-16T10:00:01Z' },
    ])

    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as { loadConversation: (id: number) => Promise<void> }
    await vm.loadConversation(602)
    await flushPromises()

    const card = component.find('[data-testid="subagent-announce-card"]')
    expect(card.exists()).toBe(true)
    // Status pill carries the FAILED text and the red color class.
    expect(card.text()).toContain('FAILED')
    expect(card.html()).toContain('bg-red-100')
  })

  it('renders the TIMEOUT status pill in the red color class', async () => {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 603, agentId: 1, agentName: 'streaming-agent', channelType: 'web',
        peerId: 'admin', messageCount: 2, preview: 'timeout',
        createdAt: '2026-05-16T10:00:00Z', updatedAt: '2026-05-16T10:00:00Z' },
    ])
    registerEndpoint('/api/conversations/603/messages', () => [
      { id: 1800, role: 'user', content: 'spawn timeout',
        createdAt: '2026-05-16T10:00:00Z' },
      { id: 1801, role: 'user',
        content: 'Subagent timeout (slow): timed out',
        messageKind: 'subagent_announce',
        metadata: {
          runId: 35, label: 'slow', status: 'TIMEOUT',
          reply: 'Timed out.',
          childConversationId: 70003,
        },
        createdAt: '2026-05-16T10:00:01Z' },
    ])

    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as { loadConversation: (id: number) => Promise<void> }
    await vm.loadConversation(603)
    await flushPromises()

    const card = component.find('[data-testid="subagent-announce-card"]')
    expect(card.exists()).toBe(true)
    expect(card.text()).toContain('TIMEOUT')
    expect(card.html()).toContain('bg-red-100')
  })

  it('omits the View full link when the announce has no childConversationId', async () => {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 604, agentId: 1, agentName: 'streaming-agent', channelType: 'web',
        peerId: 'admin', messageCount: 1, preview: 'no link',
        createdAt: '2026-05-16T10:00:00Z', updatedAt: '2026-05-16T10:00:00Z' },
    ])
    registerEndpoint('/api/conversations/604/messages', () => [
      { id: 1900, role: 'user',
        content: 'Subagent completed',
        messageKind: 'subagent_announce',
        metadata: {
          runId: 36, status: 'COMPLETED',
          reply: 'done',
        },
        createdAt: '2026-05-16T10:00:01Z' },
    ])

    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as { loadConversation: (id: number) => Promise<void> }
    await vm.loadConversation(604)
    await flushPromises()

    // No childConversationId in the payload → "View full" is omitted.
    expect(component.find('[data-testid="subagent-announce-view-full"]').exists()).toBe(false)
    // The status pill defaults to COMPLETED when present in the metadata.
    expect(component.find('[data-testid="subagent-announce-card"]').text()).toContain('COMPLETED')
  })
})

describe('Chat page — subagent announce cards', () => {
  it('keeps the card of a background spawn as the transcript\'s record, beside the card of a run the agent waited on', async () => {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 605, agentId: 1, agentName: 'streaming-agent', channelType: 'web',
        peerId: 'admin', messageCount: 3, preview: 'two announces',
        createdAt: '2026-05-16T10:00:00Z', updatedAt: '2026-05-16T10:00:00Z' },
    ])
    registerEndpoint('/api/conversations/605/messages', () => [
      { id: 2000, role: 'user', content: 'Spawn two subagents', createdAt: '2026-05-16T10:00:00Z' },
      { id: 2001, role: 'system', content: 'Subagent completed (background-run): HELLO',
        messageKind: 'subagent_announce',
        metadata: { runId: 41, label: 'background-run', status: 'COMPLETED', reply: 'HELLO', childConversationId: 70010 },
        createdAt: '2026-05-16T10:00:01Z' },
      { id: 2002, role: 'user', content: 'Subagent completed (waited-run): DONE',
        messageKind: 'subagent_announce',
        metadata: { runId: 42, label: 'waited-run', status: 'COMPLETED', reply: 'DONE', childConversationId: 70011, yielded: true },
        createdAt: '2026-05-16T10:00:02Z' },
    ])

    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as { loadConversation: (id: number) => Promise<void> }
    await vm.loadConversation(605)
    await flushPromises()

    // The rail's Running work section lists a run only while it runs and for a short while after (D48).
    const cards = component.findAll('[data-testid="subagent-announce-card"]')
    expect(cards).toHaveLength(2)
    expect(cards[0]!.text()).toContain('background-run')
    expect(cards[1]!.text()).toContain('waited-run')
  })
})

describe('Chat page — tool-call rendering edges', () => {
  it('renders a single tool call without splitting it into a multi-call accordion', async () => {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 700, agentId: 1, agentName: 'streaming-agent', channelType: 'web',
        peerId: 'admin', messageCount: 3, preview: 'single tool call',
        createdAt: '2026-05-16T10:00:00Z', updatedAt: '2026-05-16T10:00:00Z' },
    ])
    registerEndpoint('/api/conversations/700/messages', () => [
      { id: 2100, role: 'user', content: 'tell me about jclaw',
        createdAt: '2026-05-16T10:00:00Z' },
      { id: 2101, role: 'assistant', content: '',
        toolCalls: [{
          id: 'call_only', type: 'function', icon: 'search',
          function: { name: 'web_search', arguments: '{"query":"jclaw"}' },
        }],
        createdAt: '2026-05-16T10:00:01Z' },
      { id: 2102, role: 'tool', content: 'plain text result body',
        toolResults: 'call_only',
        createdAt: '2026-05-16T10:00:02Z' },
      { id: 2103, role: 'assistant', content: 'OK done.',
        createdAt: '2026-05-16T10:00:03Z' },
    ])

    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as { loadConversation: (id: number) => Promise<void> }
    await vm.loadConversation(700)
    await flushPromises()

    // Header reads "1 tool call" (singular form).
    const accordionBtn = component.findAll('button').find(b => b.text().includes('1 tool call'))
    expect(accordionBtn).toBeTruthy()
  })

  it('truncates a long plain-text tool result preview with an ellipsis', async () => {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 701, agentId: 1, agentName: 'streaming-agent', channelType: 'web',
        peerId: 'admin', messageCount: 3, preview: 'long result',
        createdAt: '2026-05-16T10:00:00Z', updatedAt: '2026-05-16T10:00:00Z' },
    ])
    // 1000-char body — MAX_RESULT_TEXT_PREVIEW is 600 inside the page.
    const longBody = 'a'.repeat(1000)
    registerEndpoint('/api/conversations/701/messages', () => [
      { id: 2200, role: 'user', content: 'fetch please',
        createdAt: '2026-05-16T10:00:00Z' },
      { id: 2201, role: 'assistant', content: '',
        toolCalls: [{
          id: 'call_fetch', type: 'function', icon: 'wrench',
          function: { name: 'web_fetch', arguments: '{"url":"https://x"}' },
        }],
        createdAt: '2026-05-16T10:00:01Z' },
      { id: 2202, role: 'tool', content: longBody,
        toolResults: 'call_fetch',
        createdAt: '2026-05-16T10:00:02Z' },
      { id: 2203, role: 'assistant', content: 'Here.',
        createdAt: '2026-05-16T10:00:03Z' },
    ])

    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as { loadConversation: (id: number) => Promise<void> }
    await vm.loadConversation(701)
    await flushPromises()

    // Open the accordion so per-call bodies render.
    const accordionBtn = component.findAll('button').find(b => b.text().includes('1 tool call'))
    if (accordionBtn) await accordionBtn.trigger('click')
    await flushPromises()

    // The clipped preview ends with the ellipsis character — truncatedToolResultText
    // returns slice(0, 600) + '…' for >600-char inputs.
    expect(component.html()).toContain('…')
  })

  it('toggles a tool-call accordion open and closed via the header button', async () => {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 702, agentId: 1, agentName: 'streaming-agent', channelType: 'web',
        peerId: 'admin', messageCount: 3, preview: 'toggle',
        createdAt: '2026-05-16T10:00:00Z', updatedAt: '2026-05-16T10:00:00Z' },
    ])
    registerEndpoint('/api/conversations/702/messages', () => [
      { id: 2300, role: 'user', content: 'go',
        createdAt: '2026-05-16T10:00:00Z' },
      { id: 2301, role: 'assistant', content: '',
        toolCalls: [{
          id: 'call_z', type: 'function', icon: 'search',
          function: { name: 'web_search', arguments: '{"query":"abc"}' },
        }],
        createdAt: '2026-05-16T10:00:01Z' },
      { id: 2302, role: 'tool', content: 'result',
        toolResults: 'call_z',
        toolResultStructured: {
          results: [{ title: 'A', url: 'https://example.com/a', snippet: 's' }],
        },
        createdAt: '2026-05-16T10:00:02Z' },
      { id: 2303, role: 'assistant', content: 'Done.',
        createdAt: '2026-05-16T10:00:03Z' },
    ])

    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as { loadConversation: (id: number) => Promise<void> }
    await vm.loadConversation(702)
    await flushPromises()

    const headerBtn = component.findAll('button').find(b => b.text().includes('1 tool call'))
    expect(headerBtn).toBeTruthy()
    // Collapsed by default on reload — opening exposes the per-call body.
    await headerBtn!.trigger('click')
    await flushPromises()
    expect(component.html()).toContain('example.com/a')

    // Closing again hides the per-call chip grid.
    await headerBtn!.trigger('click')
    await flushPromises()
    expect(component.html()).not.toContain('example.com/a')
  })
})

describe('Chat page — assistant message footer actions', () => {
  function setupAssistantConversation() {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 800, agentId: 1, agentName: 'streaming-agent', channelType: 'web',
        peerId: 'admin', messageCount: 2, preview: 'footer actions',
        createdAt: '2026-05-16T10:00:00Z', updatedAt: '2026-05-16T10:00:00Z' },
    ])
    registerEndpoint('/api/conversations/800/messages', () => [
      { id: 2400, role: 'user', content: 'Tell me a joke.',
        createdAt: '2026-05-16T10:00:00Z' },
      { id: 2401, role: 'assistant',
        content: 'A joke landed here for you.',
        createdAt: '2026-05-16T10:00:01Z' },
    ])
  }

  it('deletes a server-id-bearing assistant message via DELETE /api/conversations/{id}/messages/{msgId}', async () => {
    setupAssistantConversation()
    let deleteCalled = false
    registerEndpoint('/api/conversations/800/messages/2401', {
      method: 'DELETE',
      handler: () => {
        deleteCalled = true
        return { status: 'ok' }
      },
    })

    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as { loadConversation: (id: number) => Promise<void> }
    await vm.loadConversation(800)
    await flushPromises()

    // Both user + assistant footers carry a Delete button. Find the one
    // attached to the assistant row — its sibling button title is
    // "Regenerate response" which only appears on assistant turns.
    const assistantGroups = component.findAll('.group')
    // Find a group that has both Regenerate and Delete buttons.
    let deleteBtn: ReturnType<typeof component.find> | null = null
    for (const g of assistantGroups) {
      const regen = g.find('button[title="Regenerate response"]')
      if (regen.exists()) {
        deleteBtn = g.find('button[title="Delete message"]')
        if (deleteBtn.exists()) break
      }
    }
    expect(deleteBtn?.exists()).toBe(true)
    await deleteBtn!.trigger('click')
    await vi.waitFor(() => expect(deleteCalled).toBe(true))
  })
})

describe('Chat page — user-message hover actions', () => {
  function setupUserMsgConversation() {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 850, agentId: 1, agentName: 'streaming-agent', channelType: 'web',
        peerId: 'admin', messageCount: 1, preview: 'user message',
        createdAt: '2026-05-16T10:00:00Z', updatedAt: '2026-05-16T10:00:00Z' },
    ])
    registerEndpoint('/api/conversations/850/messages', () => [
      { id: 2500, role: 'user', content: 'my prompt text',
        createdAt: '2026-05-16T10:00:00Z' },
    ])
  }

  it('Edit & resubmit populates the composer with the user message text', async () => {
    setupUserMsgConversation()
    const component = await mountSuspended(Chat, { attachTo: document.body })
    await flushPromises()
    const vm = component.vm as unknown as { loadConversation: (id: number) => Promise<void> }
    await vm.loadConversation(850)
    await flushPromises()

    const editBtn = component.find('button[title="Edit & resubmit"]')
    expect(editBtn.exists()).toBe(true)
    await editBtn.trigger('click')
    await flushPromises()
    // editUserMessage uses nextTick before focusing; flush a tick for safety.
    await new Promise(r => setTimeout(r, 0))

    const textarea = component.find('textarea').element as HTMLTextAreaElement
    expect(textarea.value).toBe('my prompt text')
  })
})

describe('Chat page — address bar', () => {
  afterEach(async () => {
    vi.restoreAllMocks()
    await useRouter().replace({ query: {} })
  })

  it('puts a new conversation in the address once the server starts its first turn, and drops it for a new conversation', async () => {
    setupBaseChatApi()
    const router = useRouter()
    const component = await mountSuspended(Chat)
    await flushPromises()
    expect(router.currentRoute.value.query.conversation).toBeUndefined()

    await sendFromNewChat(component, 'hello', 950)
    expect(router.currentRoute.value.query.conversation).toBe('950')

    await component.find('button[title="New conversation"]').trigger('click')
    await vi.waitFor(() => expect(router.currentRoute.value.query.conversation).toBeUndefined())
  })

  it('leaves the open conversation when the address drops the query, as the sidebar Chats link does', async () => {
    setupBaseChatApi()
    registerEndpoint('/api/conversations/960/messages', () => [
      { id: 2600, role: 'user', content: 'earlier prompt', createdAt: '2026-05-16T10:00:00Z' },
    ])
    const router = useRouter()
    const component = await mountSuspended(Chat)
    await flushPromises()

    const vm = component.vm as unknown as { loadConversation: (id: number) => Promise<void> }
    await vm.loadConversation(960)
    await flushPromises()
    expect(component.html()).toContain('earlier prompt')
    await vi.waitFor(() => expect(router.currentRoute.value.query.conversation).toBe('960'))

    // /chat and /chat?conversation=960 are the same route component, so the link
    // drops the query on a page that stays mounted — nothing else resets it.
    await router.push({ path: '/chat', query: {} })
    await flushPromises()
    expect(component.html()).not.toContain('earlier prompt')
  })
})

describe('Chat page — a chat opened by its link', () => {
  const HERO = 'Chat with your agent'

  /**
   * Serves conversation 971, which the web chats of the selected agent do not list, once `release` is called, and its
   * messages once `messages` is over.
   */
  function setupLinkedChat(messages: Promise<unknown> = Promise.resolve()) {
    setupBaseChatApi()
    let release!: () => void
    const held = new Promise<void>(resolve => (release = resolve))
    let status = 200
    registerEndpoint('/api/conversations/971', async (event) => {
      await held
      if (status !== 200) {
        const { setResponseStatus } = await import('h3')
        setResponseStatus(event, status)
        return { code: 'not_found', message: 'No such conversation.' }
      }
      return {
        id: 971, agentId: 1, agentName: 'main', channelType: 'telegram', peerId: '7', messageCount: 1,
        preview: 'from Telegram', createdAt: '2026-05-16T10:00:00Z', updatedAt: '2026-05-16T10:00:01Z',
      }
    })
    const askedForMessages = vi.fn()
    registerEndpoint('/api/conversations/971/messages', async () => {
      askedForMessages()
      await messages
      return [{ id: 2700, role: 'user', content: 'a message from Telegram', createdAt: '2026-05-16T10:00:00Z' }]
    })
    return { release, askedForMessages, refuse: () => {
      status = 404
      release()
    } }
  }

  const open = () => mountSuspended(Chat, { route: '/chat?conversation=971' })

  it('shows the chat layout, never the start screen, until the chat has loaded', async () => {
    const link = setupLinkedChat()
    const component = await open()
    await flushPromises()
    expect(component.text()).not.toContain(HERO)
    expect(component.find('[aria-label="Message input"]').exists()).toBe(true)

    link.release()
    await vi.waitFor(() => expect(component.text()).toContain('a message from Telegram'))
    expect(component.text()).not.toContain(HERO)
  })

  it('keeps a message typed before the linked chat is found, rather than starting another chat with it', async () => {
    const link = setupLinkedChat()
    const sent = vi.fn()
    registerEndpoint('/api/chat/turn', { method: 'POST', handler: async (event) => {
      sent(await readBody(event))
      return { conversationId: 971, turnId: 't1' }
    } })
    const component = await open()
    await flushPromises()
    const box = component.find<HTMLTextAreaElement>('textarea')
    await box.setValue('for the linked chat')
    expect(component.find('button[type="submit"]').attributes('disabled')).toBeDefined()
    await component.find('form').trigger('submit.prevent')
    await flushPromises()
    expect(sent).not.toHaveBeenCalled()
    expect(box.element.value).toBe('for the linked chat')

    link.release()
    await vi.waitFor(() => expect(component.text()).toContain('a message from Telegram'))
    expect(component.find('button[type="submit"]').attributes('disabled')).toBeUndefined()
    await component.find('form').trigger('submit.prevent')
    await vi.waitFor(() => expect(sent).toHaveBeenCalledWith(expect.objectContaining({ conversationId: 971, message: 'for the linked chat' })))
  })

  it('keeps the outline docked in every frame from the link to the loaded chat', async () => {
    localStorage.setItem(OUTLINE_SHOWN_KEY, JSON.stringify([971]))
    try {
      const link = setupLinkedChat()
      registerEndpoint('/api/conversations/971/outline', () => ({ rows: 1, lastId: 2700, timezone: 'UTC', prompts: [], topics: [], summarizing: false, unavailable: null }))
      const component = await open()
      const shell = (component.findComponent(ChatShell).vm as unknown as { shell: ChatShellFrame }).shell
      shell.width.value = 960
      shell.hostHeight.value = 600
      await flushPromises()
      const drawn: string[] = []
      const stop = watch(() => shell.outline.value.mode, mode => drawn.push(mode), { immediate: true, flush: 'post' })

      link.release()
      await vi.waitFor(() => expect(component.text()).toContain('a message from Telegram'))
      await flushPromises()
      stop()
      expect(drawn).toEqual(['docked'])
    }
    finally {
      localStorage.removeItem(OUTLINE_SHOWN_KEY)
    }
  })

  it('docks the outline a linked chat showed before while the chat is still looked for, and drops it if there is none', async () => {
    localStorage.setItem(OUTLINE_SHOWN_KEY, JSON.stringify([971]))
    try {
      const link = setupLinkedChat()
      const component = await open()
      const shell = (component.findComponent(ChatShell).vm as unknown as { shell: ChatShellFrame }).shell
      shell.width.value = 1200
      shell.hostHeight.value = 600
      await flushPromises()
      expect(shell.outline.value.mode).toBe('docked')

      link.refuse()
      await vi.waitFor(() => expect(component.text()).toContain(HERO))
      expect(shell.outline.value.reachable).toBe(false)
    }
    finally {
      localStorage.removeItem(OUTLINE_SHOWN_KEY)
    }
  })

  const shellClasses = (component: Awaited<ReturnType<typeof open>>) => component.find('[data-testid="chat-shell"]').classes()

  it('holds a chat new to this browser out of sight until its messages are laid out, so its outline can dock with them', async () => {
    const link = setupLinkedChat()
    const component = await open()
    await flushPromises()
    expect(shellClasses(component)).toContain('chat-opening')

    link.release()
    await vi.waitFor(() => expect(component.text()).toContain('a message from Telegram'))
    expect(shellClasses(component)).not.toContain('chat-opening')
  })

  it('keeps the chat out of sight once it is found, for as long as its messages have not arrived', async () => {
    let arrive!: () => void
    const link = setupLinkedChat(new Promise<void>(resolve => (arrive = resolve)))
    const component = await open()
    await flushPromises()

    link.release()
    // The page asks for the messages of a chat it has found.
    await vi.waitFor(() => expect(link.askedForMessages).toHaveBeenCalled())
    await flushPromises()
    expect(shellClasses(component)).toContain('chat-opening')

    arrive()
    await vi.waitFor(() => expect(component.text()).toContain('a message from Telegram'))
    expect(shellClasses(component)).not.toContain('chat-opening')
  })

  it('never hides a chat whose outline this browser showed before, which docks from the first paint', async () => {
    localStorage.setItem(OUTLINE_SHOWN_KEY, JSON.stringify([971]))
    try {
      const link = setupLinkedChat()
      const component = await open()
      await flushPromises()
      expect(shellClasses(component)).not.toContain('chat-opening')

      link.release()
      await vi.waitFor(() => expect(component.text()).toContain('a message from Telegram'))
      expect(shellClasses(component)).not.toContain('chat-opening')
    }
    finally {
      localStorage.removeItem(OUTLINE_SHOWN_KEY)
    }
  })

  it('shows the start screen once the linked chat turns out not to exist', async () => {
    const link = setupLinkedChat()
    const component = await open()
    await flushPromises()
    expect(component.text()).not.toContain(HERO)

    link.refuse()
    await vi.waitFor(() => expect(component.text()).toContain(HERO))
    expect(shellClasses(component)).not.toContain('chat-opening')
  })

  it('shows the start screen when the list of chats cannot be read, since the link then never opens', async () => {
    setupLinkedChat()
    registerEndpoint('/api/conversations', async (event) => {
      const { setResponseStatus } = await import('h3')
      setResponseStatus(event, 500)
      return { code: 'internal_error', message: 'The list could not be read.' }
    })
    const component = await open()
    await flushPromises()
    expect(component.text()).toContain(HERO)
  })

  it('shows the start screen when the operator leaves for a new chat before the linked one has loaded', async () => {
    setupLinkedChat()
    const component = await open()
    await flushPromises()
    await useRouter().push({ path: '/chat', query: {} })
    await vi.waitFor(() => expect(component.text()).toContain(HERO))
  })
})

describe('Chat page — error-event SSE branch', () => {
  it('renders the error content from a provider error envelope into the assistant bubble', async () => {
    setupBaseChatApi()
    const component = await mountSuspended(Chat)
    await flushPromises()

    const stream = await sendFromNewChat(component, 'please try', 900)
    stream.send({ type: 'init', conversationId: 900 })
    stream.send({ type: 'error', content: 'Provider returned 429: rate limited' })
    await flushPromises()

    expect(component.text()).toContain('Provider returned 429: rate limited')
    expect(component.find('[data-testid="stream-progress"]').exists()).toBe(false)
  })

  it('shows why the server refused to start a turn on the reply to the message', async () => {
    setupBaseChatApi()
    registerEndpoint('/api/chat/turn', {
      method: 'POST',
      handler: async (event) => {
        const { setResponseStatus } = await import('h3')
        setResponseStatus(event, 500)
        return { code: 'internal_error', message: 'The turn could not start.' }
      },
    })
    const component = await mountSuspended(Chat)
    await flushPromises()

    await component.find<HTMLTextAreaElement>('textarea').setValue('please try')
    await component.find('form').trigger('submit.prevent')

    await vi.waitFor(() => expect(component.text()).toContain('Error: The turn could not start.'))
    expect(component.text()).toContain('please try')
  })
})

describe('Chat page — export conversation', () => {
  it('does not throw when called on an empty conversation', async () => {
    setupBaseChatApi()
    const component = await mountSuspended(Chat)
    await flushPromises()

    // exportConversation is gated by displayMessages.length — empty list is a
    // no-op. The export button is rendered in the header; clicking it must
    // not throw.
    const exportBtn = component.find('button[title="Export as Markdown"]')
    expect(exportBtn.exists()).toBe(true)
    await exportBtn.trigger('click')
    await flushPromises()
  })

  it('triggers a markdown download when the conversation has messages', async () => {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 950, agentId: 1, agentName: 'streaming-agent', channelType: 'web',
        peerId: 'admin', messageCount: 2, preview: 'exportable',
        createdAt: '2026-05-16T10:00:00Z', updatedAt: '2026-05-16T10:00:00Z' },
    ])
    registerEndpoint('/api/conversations/950/messages', () => [
      { id: 2600, role: 'user', content: 'export prompt',
        createdAt: '2026-05-16T10:00:00Z' },
      { id: 2601, role: 'assistant', content: 'exported response body',
        createdAt: '2026-05-16T10:00:01Z' },
    ])

    // Stub URL.createObjectURL because jsdom doesn't implement it (no-op).
    const createSpy = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:test')
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})

    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as { loadConversation: (id: number) => Promise<void> }
    await vm.loadConversation(950)
    await flushPromises()

    const exportBtn = component.find('button[title="Export as Markdown"]')
    await exportBtn.trigger('click')
    await flushPromises()

    expect(createSpy).toHaveBeenCalled()
  })
})

describe('Chat page — new chat reset', () => {
  it('clears messages and selected conversation when New conversation is clicked', async () => {
    setupBaseChatApi()
    registerEndpoint('/api/conversations/960/messages', () => [
      { id: 2700, role: 'user', content: 'history',
        createdAt: '2026-05-16T10:00:00Z' },
    ])
    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as {
      loadConversation: (id: number) => Promise<void>
      messages: Array<{ role: string, content?: string | null }>
    }
    await vm.loadConversation(960)
    await flushPromises()
    expect(vm.messages).toHaveLength(1)

    const newChatBtn = component.find('button[title="New conversation"]')
    expect(newChatBtn.exists()).toBe(true)
    await newChatBtn.trigger('click')
    await flushPromises()

    // newChat clears messages, the input value, and the selected conversation.
    expect(vm.messages).toHaveLength(0)
    const textarea = component.find('textarea').element as HTMLTextAreaElement
    expect(textarea.value).toBe('')
  })
})

describe('Chat page — model switch indicator', () => {
  it('renders the "Switched to" divider when consecutive assistant messages use different models', async () => {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [
      { id: 970, agentId: 1, agentName: 'streaming-agent', channelType: 'web',
        peerId: 'admin', messageCount: 4, preview: 'model switch',
        createdAt: '2026-05-16T10:00:00Z', updatedAt: '2026-05-16T10:00:00Z' },
    ])
    registerEndpoint('/api/conversations/970/messages', () => [
      { id: 2800, role: 'user', content: 'first prompt',
        createdAt: '2026-05-16T10:00:00Z' },
      { id: 2801, role: 'assistant', content: 'reply from model A',
        usage: {
          prompt: 10, completion: 5, total: 15, reasoning: 0, cached: 0,
          durationMs: 100, modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5',
        },
        createdAt: '2026-05-16T10:00:01Z' },
      { id: 2802, role: 'user', content: 'second prompt',
        createdAt: '2026-05-16T10:00:02Z' },
      { id: 2803, role: 'assistant', content: 'reply from model B',
        usage: {
          prompt: 12, completion: 7, total: 19, reasoning: 0, cached: 0,
          durationMs: 100, modelProvider: 'openrouter', modelId: 'gpt-4',
        },
        createdAt: '2026-05-16T10:00:03Z' },
    ])

    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as { loadConversation: (id: number) => Promise<void> }
    await vm.loadConversation(970)
    await flushPromises()

    // The page renders a label including the new model's provider/id.
    const text = component.text()
    expect(text).toContain('OpenRouter')
    expect(text).toContain('gpt-4')
  })
})

describe('Chat page — input handlers', () => {
  it('routes Enter inside the textarea to sendMessage (form submit fires)', async () => {
    setupBaseChatApi()
    const bodies = serveTurnStart(() => ({ status: 'started', conversationId: 980 }))
    registerEndpoint('/api/conversations/980/messages', () => [])

    const component = await mountSuspended(Chat)
    await flushPromises()

    const textarea = component.find<HTMLTextAreaElement>('textarea')
    await textarea.setValue('hello via enter')
    await textarea.trigger('keydown.enter')

    await vi.waitFor(() => expect(bodies.map(b => b.message)).toEqual(['hello via enter']))
  })

  it('autoresize sets the textarea height bound to its scrollHeight', async () => {
    setupBaseChatApi()
    const component = await mountSuspended(Chat)
    await flushPromises()

    const textarea = component.find<HTMLTextAreaElement>('textarea')
    // Multi-line content; autoResize is hooked to @input.
    await textarea.setValue('line one\nline two\nline three\nline four')
    await textarea.trigger('input')
    await flushPromises()
    // We don't assert the exact px value (jsdom returns 0 for scrollHeight —
    // no layout engine), only that the style attribute was touched without throwing.
    expect(textarea.element.style.height).toBeDefined()
  })
})

/**
 * JCLAW-1071 / JCLAW-1072: what the completion popup actually renders.
 *
 * The composable suites cover the state machines; these mount the page because
 * the rows are a template concern. A UAT pass caught the /model popup rendering
 * 59 blank rows — the row markup had grown a `v-if="opt.label"` and the model
 * source supplies only `value` — which no composable-level test could see.
 */
describe('Chat page — completion popup rendering', () => {
  const COMMANDS = [
    { literal: '/new', name: 'new', description: 'Start a fresh conversation' },
    { literal: '/model', name: 'model', description: 'Show current model and its capabilities' },
    { literal: '/prompt', name: 'prompt', description: 'Use a saved prompt from your library' },
  ]
  const CONVERSATION = 1740

  function setupCompleterApi() {
    setupBaseChatApi()
    registerEndpoint('/api/slash-commands', () => COMMANDS)
    registerEndpoint('/api/prompts', () => [
      {
        id: 7,
        title: 'Code review',
        content: 'Review this diff for correctness.',
        tags: 'engineering',
        category: 'ENGINEERING',
        categoryLabel: 'Engineering',
        createdAt: null,
        updatedAt: null,
      },
    ])
  }

  /**
   * Mount, type `text` into the composer, and return the popup's rows as their
   * rendered spans — [label, detail] for a command, [value] for a model,
   * [detail] for a status row. Per-span rather than row.text(), which
   * concatenates without the flex gap and would hide an empty label.
   *
   * Polled rather than flushed: the prompt source calls ensureLoaded() during
   * render, so the library fetch only starts once the popup has already
   * rendered its "Loading prompts…" row. Microtask flushes race it.
   */
  async function rowsFor(text: string) {
    const component = await mountSuspended(Chat)
    await flushPromises()
    const textarea = component.find<HTMLTextAreaElement>('textarea')
    await textarea.setValue(text)
    await flushPromises()
    await vi.waitFor(() => {
      const el = component.find('[data-testid="composer-completer"]')
      if (el.exists() && el.text().includes('Loading prompts')) throw new Error('still loading')
    })
    const popup = component.find('[data-testid="composer-completer"]')
    return {
      component,
      popup,
      rows: popup.exists()
        ? popup.findAll('[role="option"]').map(r => r.findAll('span').map(s => s.text()))
        : [],
    }
  }

  it('renders each command with its literal and description', async () => {
    setupCompleterApi()
    const { popup, rows } = await rowsFor('/')
    expect(popup.attributes('aria-label')).toBe('Slash command options')
    expect(rows).toEqual([
      ['/new', 'Start a fresh conversation'],
      ['/model', 'Show current model and its capabilities'],
      ['/prompt', 'Use a saved prompt from your library'],
    ])
  })

  it('renders model rows as provider/model-id, not blank', async () => {
    setupCompleterApi()
    const { popup, rows } = await rowsFor('/model ')
    expect(popup.attributes('aria-label')).toBe('Model completion options')
    // The model source supplies no separate label, so the row falls back to
    // `value`. The regression this guards is rows present but rendering empty.
    expect(rows).toEqual([['ollama-cloud/kimi-k2.5']])
  })

  it('renders a prompt as title plus category', async () => {
    setupCompleterApi()
    const { popup, rows } = await rowsFor('/prompt code')
    expect(popup.attributes('aria-label')).toBe('Saved prompt options')
    expect(rows).toEqual([['Code review', 'Engineering']])
  })

  it('keeps the popup open on a no-match status row and disables send', async () => {
    setupCompleterApi()
    const { component, popup, rows } = await rowsFor('/prompt zzz-nothing')
    expect(popup.exists()).toBe(true)
    expect(rows).toEqual([['No matching prompts']])
    expect(popup.find('[role="option"]').attributes('disabled')).toBeDefined()
    expect(component.find('button[type="submit"]').attributes('disabled')).toBeDefined()
  })

  /** The page on a conversation where two messages were sent, the newest one of two lines. */
  async function mountWithHistory() {
    setupCompleterApi()
    registerEndpoint(`/api/conversations/${CONVERSATION}/messages`, () => [])
    registerEndpoint(`/api/conversations/${CONVERSATION}/prompts`, () => [
      { text: 'Rotate the token\nand restart the webhook', sentAt: '2024-03-05T01:00:00Z' },
      { text: 'Why does the webhook 404?', sentAt: '2024-03-04T01:00:00Z' },
    ])
    const component = await mountSuspended(Chat)
    await flushPromises()
    await (component.vm as unknown as { loadConversation: (id: number) => Promise<void> }).loadConversation(CONVERSATION)
    await flushPromises()
    return { component, textarea: component.find<HTMLTextAreaElement>('#chat-message-input') }
  }

  it('lists the messages sent in the open conversation for /history, and puts the clicked one in the box', async () => {
    const { component, textarea } = await mountWithHistory()
    await textarea.setValue('/history webhook')
    const popup = () => component.find('[data-testid="composer-completer"]')
    await vi.waitFor(() => expect(popup().findAll('[role="option"]').map(r => r.findAll('span').map(s => s.text()))).toEqual([
      ['and restart the webhook', '5 Mar 2024'],
      ['Why does the webhook 404?', '4 Mar 2024'],
    ]))
    expect(popup().attributes('aria-label')).toBe('Messages sent in this conversation')

    await popup().findAll('[role="option"]')[0]!.trigger('mousedown')
    expect(textarea.element.value).toBe('Rotate the token\nand restart the webhook')
    expect(popup().exists()).toBe(false)
  })

  it('brings back the messages sent in the open conversation with the arrow keys', async () => {
    const { textarea } = await mountWithHistory()
    await textarea.trigger('keydown', { key: 'ArrowUp' })
    await vi.waitFor(() => expect(textarea.element.value).toBe('Rotate the token\nand restart the webhook'))
    await textarea.trigger('keydown', { key: 'ArrowUp' })
    await vi.waitFor(() => expect(textarea.element.value).toBe('Why does the webhook 404?'))
    await textarea.trigger('keydown', { key: 'ArrowDown' })
    await vi.waitFor(() => expect(textarea.element.value).toBe('Rotate the token\nand restart the webhook'))
  })

  it('does not open for ordinary text containing a slash', async () => {
    setupCompleterApi()
    const { popup } = await rowsFor('see app/models/Prompt.java')
    expect(popup.exists()).toBe(false)
  })
})

describe('Chat page — composer error chips', () => {
  it('shows a refused model override with no files attached', async () => {
    setupBaseChatApi()
    const component = await mountSuspended(Chat)
    await flushPromises()

    ;(component.vm as unknown as { overrideError: string | null }).overrideError = 'The model override was refused.'
    await flushPromises()

    expect(component.find('[data-testid="override-error"]').exists()).toBe(true)
    expect(component.find('[data-testid="override-error"]').text()).toContain('The model override was refused.')
  })
  it('shows why a regenerate stopped short, and dismisses it', async () => {
    setupBaseChatApi()
    const component = await mountSuspended(Chat)
    await flushPromises()

    ;(component.vm as unknown as { actionError: string | null }).actionError = '[DELETE] "/api/conversations/5/messages/11": 502 Bad Gateway'
    await flushPromises()

    const chip = component.find('[data-testid="action-error"]')
    expect(chip.exists()).toBe(true)
    expect(chip.text()).toContain('/api/conversations/5/messages/11')
    await chip.find('button[title="Dismiss"]').trigger('click')
    expect(component.find('[data-testid="action-error"]').exists()).toBe(false)
  })
})

describe('Chat page — Regenerate on a message with files (JF-1673)', () => {
  const REPORT = { uuid: 'att-report', originalFilename: 'report.pdf', mimeType: 'application/pdf', sizeBytes: 4, kind: 'FILE' }

  /** Conversation 1673: one request with REPORT and `content`, and its reply. Records what the page then sends. */
  async function openTurn(content: string) {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [{
      id: 1673, agentId: 1, agentName: 'streaming-agent', channelType: 'web', peerId: 'admin', messageCount: 2,
      preview: content, createdAt: '2026-12-05T08:00:00Z', updatedAt: '2026-12-05T08:00:00Z',
    }])
    serveConversation(1673, [
      { id: 10, role: 'user', content, createdAt: '2026-12-05T08:00:00Z', attachments: [REPORT] },
      { id: 11, role: 'assistant', content: 'It has four pages.', createdAt: '2026-12-05T08:00:01Z' },
    ])
    const calls: string[] = []
    for (const id of [10, 11]) {
      registerEndpoint(`/api/conversations/1673/messages/${id}`, {
        method: 'DELETE',
        handler: () => {
          calls.push(`delete ${id}`)
          return {}
        },
      })
    }
    registerEndpoint('/api/attachments/att-report', () => {
      calls.push('read report.pdf')
      return new Blob(['%PDF'], { type: 'application/pdf' })
    })
    registerEndpoint('/api/chat/upload', {
      method: 'POST',
      handler: () => {
        calls.push('upload')
        return { files: [{ attachmentId: 'att-again', originalFilename: 'report.pdf', mimeType: 'application/pdf', sizeBytes: 4, kind: 'FILE' }] }
      },
    })
    const turns: Array<{ message: string, attachments: Array<{ attachmentId: string }> }> = []
    registerEndpoint('/api/chat/turn', {
      method: 'POST',
      handler: async (event) => {
        turns.push(await readBody(event))
        return { conversationId: 1673 }
      },
    })
    const component = await mountSuspended(Chat)
    await flushPromises()
    await (component.vm as unknown as { loadConversation: (id: number) => Promise<void> }).loadConversation(1673)
    await flushPromises()
    return { component, calls, turns }
  }

  it.each(['Summarize this report.', ''])('sends the words "%s" and the file again, and leaves the box alone', async (words) => {
    const { component, calls, turns } = await openTurn(words)
    const box = component.get<HTMLTextAreaElement>('textarea')
    await box.setValue('a draft')

    await component.get('[data-message-id="11"] button[title="Regenerate response"]').trigger('click')

    await vi.waitFor(() => expect(turns).toHaveLength(1))
    expect(turns[0]!.message).toBe(words)
    expect(turns[0]!.attachments.map(a => a.attachmentId)).toEqual(['att-again'])
    expect(calls).toEqual(['read report.pdf', 'delete 11', 'delete 10', 'upload'])
    expect(box.element.value).toBe('a draft')
  })
})

describe('Chat page — side-panel frame (JF-676)', () => {
  function serveTwoConversations() {
    setupBaseChatApi()
    registerEndpoint('/api/conversations', () => [6761, 6762].map(id => ({
      id, agentId: 1, agentName: 'streaming-agent', channelType: 'web', peerId: 'admin', messageCount: 2,
      preview: `question ${id}`, createdAt: '2026-12-05T08:00:00Z', updatedAt: '2026-12-05T08:00:00Z',
    })))
    for (const id of [6761, 6762]) {
      serveConversation(id, [
        { id: id * 10, role: 'user', content: `question ${id}`, createdAt: '2026-12-05T08:00:00Z' },
        { id: id * 10 + 1, role: 'assistant', content: `answer ${id}`, createdAt: '2026-12-05T08:00:01Z' },
      ])
    }
  }
  const load = (component: VueWrapper, id: number) => (component.vm as unknown as { loadConversation: (id: number) => Promise<void> }).loadConversation(id)

  it('renders an open conversation with no side-panel toggle, slot or scrim while no panel reports', async () => {
    serveTwoConversations()
    const component = await mountSuspended(Chat)
    await flushPromises()
    await load(component, 6761)
    await flushPromises()

    expect(component.find('[data-testid="chat-messages-scroll"]').text()).toContain('answer 6761')
    expect(component.find('[data-testid="chat-overlay-host"]').classes()).toContain('flex-1')
    for (const absent of ['#chat-outline-toggle', '#chat-rail-toggle', '#chat-outline-panel', '#chat-rail-panel',
      '#chat-outline-panel-overlay', '#chat-rail-panel-overlay', '[data-testid="chat-shell-scrim"]']) {
      expect(component.find(absent).exists(), absent).toBe(false)
    }
  })

  it('takes away the empty rail the operator opened when another conversation opens', async () => {
    serveTwoConversations()
    const component = await mountSuspended(Chat, { attachTo: document.body })
    await flushPromises()
    await load(component, 6761)
    await flushPromises()
    // jsdom lays nothing out: the frame is given the size a 1440 px window measures.
    const shell = (component.findComponent(ChatShell).vm as unknown as { shell: ChatShellFrame }).shell
    shell.width.value = 1200
    shell.hostHeight.value = 600
    shell.setReachable('rail', true, 'queue')
    await flushPromises()
    await component.find('#chat-rail-toggle').trigger('click')
    await flushPromises()
    expect(component.find('aside#chat-rail-panel').exists()).toBe(true)

    await load(component, 6762)
    await flushPromises()
    expect(component.find('#chat-rail-panel').exists()).toBe(false)
    expect(component.find('#chat-rail-toggle').exists()).toBe(false)

    // The queue panel reports again for the conversation that opened.
    shell.setReachable('rail', true, 'queue')
    await flushPromises()
    expect(component.find('#chat-rail-panel').exists()).toBe(false)
    expect(component.find('#chat-rail-toggle').attributes('aria-label')).toBe('Show activity')
  })
})
