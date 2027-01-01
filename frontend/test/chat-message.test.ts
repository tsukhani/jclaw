import { beforeAll, describe, it, expect, vi } from 'vitest'
import { nextTick } from 'vue'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import ChatMessage from '~/components/chat/ChatMessage.vue'
import BilledCostChip from '~/components/BilledCostChip.vue'
import CostAmount from '~/components/CostAmount.vue'
import TextTip from '~/components/TextTip.vue'
import type { Message } from '~/types/api'
import type { HostGroup, MessageUsage } from '~/utils/usage-cost'
import { renderMarkdownStreaming } from '~/utils/chat-markdown'
import { loadPopoverContent } from './popover-content'
import { until } from './until'

function msg(o: Partial<Message> = {}): Message {
  return { id: 1, role: 'assistant', content: 'hello', createdAt: '2026-07-10T00:00:00Z', ...o } as Message
}

// Full required-prop set for the extracted per-message renderer (JCLAW-690).
function props(m: Message, o: Record<string, unknown> = {}) {
  return {
    msg: m,
    msgIdx: 0,
    renderToken: '',
    agentId: null,
    streaming: false,
    copiedMessageId: null,
    streamingMessageKey: null,
    streamContent: '',
    streamContentHtml: '',
    streamReasoningHtml: '',
    videoJobStatus: {},
    imageGenTurnKey: null,
    imageGenPercent: null,
    tokStatsHoverKey: null,
    runSlice: null,
    runLabel: '',
    runStatus: '',
    showModelSwitch: false,
    ...o,
  }
}

describe('ChatMessage (JCLAW-690)', () => {
  it('shows a task run\'s result as a notice with its facts, and no bubble for the user row behind it', async () => {
    const c = await mountSuspended(ChatMessage, {
      props: props(msg({
        role: 'user',
        messageKind: 'task_run_result',
        content: '[task result] Task \'daily-briefing\' (run 7) completed in 67.5 s. Its output was delivered to telegram. Tell the user how the run ended, without fetching or repeating its output here.',
        metadata: {
          taskId: 3, taskName: 'daily-briefing', runId: 7, status: 'COMPLETED', durationMs: 67540, deliveryStatus: 'DELIVERED',
          headline: 'Task \'daily-briefing\' (run 7) completed in 67.5 s.', outcome: 'Its output was delivered to telegram.',
        },
      } as Partial<Message>)),
    })

    const card = c.find('[data-testid="chat-task-run-result"]')
    expect(card.find('p').text()).toBe('Task \'daily-briefing\' (run 7) completed in 67.5 s. Its output was delivered to telegram.')
    expect(card.find('a').attributes('href')).toBe('/tasks')
    expect(c.text()).not.toContain('Tell the user')
  })

  it.each([
    ['steer_ask', 'Asked during the reply'],
    ['steer_redirect', 'Redirected the reply'],
  ])('a %s row shows its label above the operator\'s own words, not what the model was sent (JF-205)', async (kind, label) => {
    const c = await mountSuspended(ChatMessage, { props: props(msg({ id: 4, role: 'user', messageKind: kind,
      content: 'The operator asked this while you were working.\n\nQuestion: Only staging?',
      metadata: { text: 'Only staging?' } } as Partial<Message>)) })

    expect(c.find('[data-testid="steered-label"]').text()).toBe(label)
    expect(c.find('[data-testid="steered-text"]').text()).toBe('Only staging?')
    expect(c.text()).not.toContain('The operator asked this')
  })

  it.each([
    ['steer_ask', 'The operator asked this while you were working.\n\nQuestion: '],
    ['steer_redirect', ''],
  ])('a %s row sent as a Reply shows its quote apart from the words under it, as any quoted request does', async (kind, framing) => {
    const words = '[Replying to the agent]\n> Staging and production both renew on the 12th.\n\nOnly staging?'
    const c = await mountSuspended(ChatMessage, { props: props(msg({ id: 4, role: 'user', messageKind: kind,
      content: framing + words, metadata: { text: words } } as Partial<Message>)) })

    const quote = c.find('[data-testid="steered-text"] [data-testid="message-quote"]')
    expect(quote.find('span').text()).toBe('Replying to the agent')
    expect(quote.attributes('title')).toBe('Staging and production both renew on the 12th.')
    expect(c.find('[data-testid="steered-text"]').text())
      .toBe('Replying to the agentStaging and production both renew on the 12th.Only staging?')
    expect(c.text()).not.toContain('> Staging')
    expect(c.text()).not.toContain('[Replying to the agent]')
  })

  const INCLUDED_ANSWER = 'Only /etc/letsencrypt/renewal-hooks/deploy/reload-nginx.sh reloads nginx.'
  const included = (o: Partial<Message> = {}) => msg({ id: 5, role: 'user', messageKind: 'side_answer',
    content: `From side conversation “Find which certbot hook reloads nginx”:\n\n${INCLUDED_ANSWER}`,
    metadata: { sideId: 9306, title: 'Find which certbot hook reloads nginx', text: INCLUDED_ANSWER }, ...o } as Partial<Message>)

  it('an included side answer shows a link to its side above the answer alone, not the line the model read (JF-692)', async () => {
    const c = await mountSuspended(ChatMessage, { props: props(included()) })

    const link = c.find('[data-testid="included-label"] a')
    expect(link.text()).toBe('Included from side conversation “Find which certbot hook reloads nginx” (opens in a new tab)')
    expect([link.attributes('href'), link.attributes('target'), link.attributes('rel')])
      .toEqual(['/chat?conversation=9306', '_blank', 'noopener'])
    expect(link.find('.sr-only').text()).toBe('(opens in a new tab)')
    expect([...link.classes()].sort()).toEqual(['inline-block', 'py-1', '-my-1', 'rounded-sm', 'text-xs', 'text-right',
      'text-fg-muted', 'hover:text-fg-strong', 'underline-offset-2', 'hover:underline', 'focus-visible:outline-2',
      'focus-visible:outline-offset-1', 'focus-visible:outline-fg-strong'].sort())
    expect(c.find('[data-testid="included-text"]').element.innerHTML).toBe(`<p>${INCLUDED_ANSWER}</p>\n`)
    expect(c.find('[data-testid="included-text"]').text()).toBe(INCLUDED_ANSWER)
    expect(c.text()).not.toContain('From side conversation')
  })

  it('renders an included answer\'s markdown, as its side showed the reply', async () => {
    const c = await mountSuspended(ChatMessage, { props: props(included({
      metadata: { sideId: 9306, title: 'Hooks', text: 'Two hooks:\n\n- **deploy**\n- `post`' },
    } as Partial<Message>)) })

    const bubble = c.find('[data-testid="included-text"]')
    expect(bubble.findAll('li').map(li => li.html())).toEqual(['<li><strong>deploy</strong></li>', '<li><code>post</code></li>'])
  })

  it.each([
    ['steer_redirect', 'Redirected the reply', ''],
    ['steer_ask', 'Asked during the reply', 'The operator asked this while you were working.\n\nQuestion: '],
  ])('an included answer saved as %s shows its form\'s label and its side\'s link above the answer alone', async (kind, label, framing) => {
    const c = await mountSuspended(ChatMessage, { props: props(included({ messageKind: kind,
      content: `${framing}From side conversation “Find which certbot hook reloads nginx”:\n\n${INCLUDED_ANSWER}` })) })

    const labels = c.findAll('p').filter(p => ['steered-label', 'included-label'].includes(p.attributes('data-testid') ?? ''))
    expect(labels.map(p => [p.attributes('data-testid'), p.text()])).toEqual([
      ['steered-label', label],
      ['included-label', 'Included from side conversation “Find which certbot hook reloads nginx” (opens in a new tab)'],
    ])
    expect(labels.map(p => p.classes())).toEqual([['flex', 'justify-end', 'mb-1'], ['flex', 'justify-end', 'mb-1']])
    expect(c.find('[data-testid="included-label"] a').attributes('href')).toBe('/chat?conversation=9306')
    expect(c.find('[data-testid="included-text"]').element.innerHTML).toBe(`<p>${INCLUDED_ANSWER}</p>\n`)
    expect(c.find('[data-testid="included-text"]').text()).toBe(INCLUDED_ANSWER)
    expect(c.find('[data-testid="steered-text"]').exists()).toBe(false)
    expect(c.text()).not.toContain('From side conversation “')
    expect(c.text()).not.toContain('The operator asked this')
  })

  it('a steered row whose metadata names no side shows no side link', async () => {
    const c = await mountSuspended(ChatMessage, { props: props(msg({ id: 4, role: 'user', messageKind: 'steer_redirect',
      content: 'Only staging?', metadata: { text: 'Only staging?', title: 'Hooks' } } as Partial<Message>)) })

    expect(c.find('[data-testid="included-label"]').exists()).toBe(false)
    expect(c.find('[data-testid="steered-text"]').text()).toBe('Only staging?')
  })

  it('shows an included row whose metadata names no side as the request it is', async () => {
    const c = await mountSuspended(ChatMessage, { props: props(included({ metadata: null } as Partial<Message>)) })

    expect(c.find('[data-testid="included-label"]').exists()).toBe(false)
    expect(c.text()).toContain('From side conversation “Find which certbot hook reloads nginx”:')
  })

  it('renders a user message\'s plain-text content', async () => {
    const c = await mountSuspended(ChatMessage, { props: props(msg({ role: 'user', content: 'howdy there' })) })
    expect(c.text()).toContain('howdy there')
  })

  it('marks a prompt\'s row with its message id, which the outline finds it by (JF-232)', async () => {
    const c = await mountSuspended(ChatMessage, { props: props(msg({ id: 4217, role: 'user', content: 'Rotate the token' })) })
    const rows = c.findAll('[data-message-id]')
    expect(rows.map(r => r.attributes('data-message-id'))).toEqual(['4217'])
    expect(rows[0]!.text()).toContain('Rotate the token')
  })

  it('marks a card\'s row with its message id, so a topic that opens with one jumps to it (JF-691)', async () => {
    const cards: Array<[string, string]> = [
      ['subagent_announce', 'subagent-announce-card'],
      ['scrape_job_complete', 'chat-scrape-job-notice'],
      ['task_run_result', 'chat-task-run-result'],
    ]
    for (const [kind, testid] of cards) {
      const c = await mountSuspended(ChatMessage, { props: props(msg({ id: 5041, role: 'user', messageKind: kind, content: 'done', metadata: {} } as Partial<Message>)) })
      expect(c.findAll('[data-message-id]').map(r => [r.attributes('data-message-id'), r.attributes('data-testid')])).toEqual([['5041', testid]])
    }
  })

  it('shows a prompt of files alone as its chips, with no empty bubble under them', async () => {
    const c = await mountSuspended(ChatMessage, { props: props(msg({ id: 11, role: 'user', content: '', attachments: [
      { uuid: 'att-11', originalFilename: 'guest-faq-notes.md', mimeType: 'text/markdown', sizeBytes: 42, kind: 'FILE' },
    ] })) })
    const row = c.get('[data-message-id="11"]')
    expect(row.findAll('a[href^="/api/attachments/"]').map(a => a.get('.truncate').text())).toEqual(['guest-faq-notes.md'])
    expect(row.findAll('.rounded-2xl')).toHaveLength(0)
  })

  it('renders an assistant message\'s markdown body', async () => {
    const c = await mountSuspended(ChatMessage, { props: props(msg({ role: 'assistant', content: '# Big Heading' })) })
    const body = c.find('.prose-chat')
    expect(body.exists()).toBe(true)
    expect(body.html()).toContain('Big Heading')
  })

  it('claims a finished reply\'s visual figure and hides its code block', async () => {
    vi.stubGlobal('IntersectionObserver', class {
      observe() {}
      unobserve() {}
      disconnect() {}
    })
    try {
      const fence = '```visual\n' + JSON.stringify({ kind: 'chart', title: 'T', series: [{ name: 'A', points: [[1, 2], [2, 3]] }] }) + '\n```\n'
      const c = await mountSuspended(ChatMessage, { props: props(msg({ role: 'assistant', content: fence })) })
      const figure = c.find('figure.visual-view')
      expect(figure.attributes('data-visual-claimed')).toBe('')
      expect((figure.find(':scope > .code-block').element as HTMLElement).hidden).toBe(true)
    }
    finally {
      vi.unstubAllGlobals()
    }
  })

  it('adds a YouTube player to a reply only once it has finished streaming', async () => {
    const content = '[Talk](https://youtu.be/dQw4w9WgXcQ)'
    const streaming = msg({ role: 'assistant', content, _key: 'k1' } as Partial<Message>)
    const c = await mountSuspended(ChatMessage, {
      props: props(streaming, { streaming: true, streamingMessageKey: 'k1', streamContent: content, streamContentHtml: renderMarkdownStreaming(content) }),
    })
    expect(c.find('.prose-chat a').attributes('href')).toBe('https://youtu.be/dQw4w9WgXcQ')
    expect(c.findAll('.youtube-embed')).toHaveLength(0)
    await c.setProps({ streaming: false, streamingMessageKey: null })
    expect(c.findAll('.youtube-embed').map(p => p.attributes('data-video-id'))).toEqual(['dQw4w9WgXcQ'])
  })

  it('renders a ChatToolCalls block when the message carries tool calls', async () => {
    const withTools = msg({ role: 'assistant', content: 'done', toolCalls: [{ id: 't1', name: 'web_search', icon: 'search', arguments: JSON.stringify({ query: 'cats' }) }] })
    const c = await mountSuspended(ChatMessage, { props: props(withTools) })
    expect(c.text()).toContain('1 tool call')
    expect(c.text()).toContain('Searched "cats"')
  })

  it('draws an MCP Apps view on the chat\'s own turn but not on a subagent run\'s', async () => {
    const view = { server: 'serpapi', tool: 'search_table', resourceUri: 'ui://prefab/table.html', arguments: {}, result: { content: [] } }
    const withView = msg({ role: 'assistant', content: 'done', toolCalls: [{ id: 't1', name: 'mcp_serpapi', icon: 'plug', arguments: '{}', resultStructured: { mcpApp: view } }] })
    const own = await mountSuspended(ChatMessage, { props: props(withView, { mcpApps: true }) })
    expect(own.findAll('[data-testid="mcp-app-frame"]')).toHaveLength(1)
    const inRun = await mountSuspended(ChatMessage, { props: props(withView, { mcpApps: true, runSlice: { runId: 1, position: 'middle', collapsed: false } }) })
    expect(inRun.find('[data-testid="mcp-app-frame"]').exists()).toBe(false)
    const transcript = await mountSuspended(ChatMessage, { props: props(withView) })
    expect(transcript.find('[data-testid="mcp-app-frame"]').exists()).toBe(false)
  })

  it('renders a ChatThinkingCard when the message carries reasoning', async () => {
    const c = await mountSuspended(ChatMessage, { props: props(msg({ role: 'assistant', content: 'answer', reasoning: 'let me think' })) })
    const reasoningBody = c.find('[data-reasoning-body]')
    expect(reasoningBody.exists()).toBe(true)
    expect(reasoningBody.text()).toContain('let me think')
  })

  it('names the model the router chose, and says when it failed over (JCLAW-1222)', async () => {
    const route = { class: 'reasoning', provider: 'openrouter', model: 'deepseek-v4-pro', reason: 'reasoning markers: prove', failover: true, thinkingMode: 'medium' }
    const c = await mountSuspended(ChatMessage, { props: props(msg({ usage: { prompt: 1, completion: 1, total: 2, reasoning: 0, cached: 0, durationMs: 1, route } })) })
    const badge = c.find('[data-testid="route-badge"]')
    expect(badge.exists()).toBe(true)
    expect(badge.text()).toContain('Reasoning')
    expect(badge.text()).toContain('deepseek-v4-pro')
    expect(badge.text()).toContain('failover')
    expect(badge.find('[data-testid="route-effort"]').text()).toBe('· medium effort')
    expect(badge.attributes('title')).toContain('OpenRouter/deepseek-v4-pro')
  })

  it('shows the live route before the usage record lands, and no badge off the router', async () => {
    const live = msg({ content: '', _route: { class: 'chat', provider: 'ollama-cloud', model: 'glm-5.3-flash', reason: 'no task markers' } })
    const c = await mountSuspended(ChatMessage, { props: props(live, { streaming: true }) })
    expect(c.find('[data-testid="route-badge"]').text()).toContain('glm-5.3-flash')
    expect(c.find('[data-testid="route-effort"]').exists()).toBe(false)

    const plain = await mountSuspended(ChatMessage, { props: props(msg()) })
    expect(plain.find('[data-testid="route-badge"]').exists()).toBe(false)
  })

  it('emits copy/edit/delete from the user-row action buttons', async () => {
    const m = msg({ role: 'user', content: 'edit me' })
    const c = await mountSuspended(ChatMessage, { props: props(m) })
    await c.find('button[title="Copy to clipboard"]').trigger('click')
    expect(c.emitted('copy-message')![0]![0]).toBe(m)
    await c.find('button[title="Edit & resubmit"]').trigger('click')
    expect(c.emitted('edit-user-message')![0]![0]).toBe(m)
    await c.find('button[title="Delete message"]').trigger('click')
    expect(c.emitted('delete-message')![0]![0]).toBe(m)
  })

  it('emits regenerate/delete from the assistant footer buttons', async () => {
    const m = msg({ role: 'assistant', content: 'regen me' })
    const c = await mountSuspended(ChatMessage, { props: props(m) })
    await c.find('button[title="Regenerate response"]').trigger('click')
    expect(c.emitted('regenerate-message')![0]![0]).toBe(m)
    await c.find('button[title="Delete message"]').trigger('click')
    expect(c.emitted('delete-message')![0]![0]).toBe(m)
  })

  it.each(['user', 'assistant'] as const)('emits reply-message from a %s message (JCLAW-1299)', async (role) => {
    const m = msg({ role, content: 'reply to me' })
    const c = await mountSuspended(ChatMessage, { props: props(m) })
    await c.find('[data-testid="reply-message"]').trigger('click')
    expect(c.emitted('reply-message')![0]![0]).toBe(m)
  })

  it('shows a stored reply\'s quoted block apart from the words typed under it', async () => {
    const m = msg({ role: 'user', content: '[Replying to a reminder]\n> Collect the parcel\n\nwhich locker?' })
    const c = await mountSuspended(ChatMessage, { props: props(m) })
    const quote = c.find('[data-testid="message-quote"]')
    expect(quote.text()).toContain('Replying to a reminder')
    expect(quote.text()).toContain('Collect the parcel')
    expect(c.text()).toContain('which locker?')
    expect(c.text()).not.toContain('> Collect')
  })

  it('shows the quote an unsent reply carries before the server stores it', async () => {
    const m = msg({ role: 'user', content: 'which locker?', _quote: { kind: 'reminder', text: 'Collect the parcel' } })
    const c = await mountSuspended(ChatMessage, { props: props(m) })
    const quote = c.find('[data-testid="message-quote"]')
    expect(quote.text()).toContain('Replying to a reminder')
    expect(quote.text()).toContain('Collect the parcel')
  })

  it('shows a message without a quoted block as typed', async () => {
    const c = await mountSuspended(ChatMessage, { props: props(msg({ role: 'user', content: '[not a quote]\nplain' })) })
    expect(c.find('[data-testid="message-quote"]').exists()).toBe(false)
    expect(c.text()).toContain('[not a quote]')
  })
})

describe('ChatMessage lewis fence (JCLAW-1309)', () => {
  it('redraws the fence once SmilesDrawer loads, with no prop change', async () => {
    // jsdom has no canvas; SmilesDrawer then estimates label widths instead of logging each miss.
    const canvas = vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockReturnValue(null)
    try {
      const m = msg({ role: 'assistant', content: 'Water:\n\n```lewis\n[H]O[H]\n```\n' })
      const c = await mountSuspended(ChatMessage, { props: props(m) })
      expect(c.find('.prose-chat code.language-lewis').exists()).toBe(true)
      expect(c.find('.prose-chat svg').exists()).toBe(false)
      await vi.waitFor(() => expect(c.find('.prose-chat figure.lewis svg').exists()).toBe(true), { timeout: 10_000 })
      expect(c.find('.prose-chat code.language-lewis').exists()).toBe(false)
    }
    finally {
      canvas.mockRestore()
    }
  })
})

describe('ChatMessage stop marker (JCLAW-1388)', () => {
  it('renders a stored stop marker as the muted stop note with no reply actions', async () => {
    const marker = msg({ id: 7, role: 'assistant', messageKind: 'stop_marker', content: '(Stopped by the user before replying.)' })
    const c = await mountSuspended(ChatMessage, { props: props(marker) })
    const note = c.find('[data-testid="stop-marker"] .italic')
    expect(note.exists()).toBe(true)
    expect(note.classes()).toContain('text-fg-muted')
    expect(c.text()).toContain('(stopped before any response)')
    expect(c.text()).not.toContain('Stopped by the user before replying')
    expect(c.find('button[title="Regenerate response"]').exists()).toBe(false)
    expect(c.find('button[aria-label="Read message aloud"]').exists()).toBe(false)
  })

  it('says that the next message stopped the reply, with no reply actions (JF-1821)', async () => {
    const marker = msg({ id: 7, role: 'assistant', messageKind: 'stop_marker',
      content: '(The user\'s next message arrived before this one was answered.)' })
    const c = await mountSuspended(ChatMessage, { props: props(marker) })
    expect(c.find('[data-testid="stop-marker"]').text()).toBe('(stopped by the next message)')
    expect(c.text()).toBe('(stopped by the next message)')
    expect(c.find('button[title="Regenerate response"]').exists()).toBe(false)
    expect(c.find('button[title="Delete message"]').exists()).toBe(false)
  })

  it('renders a marker that kept a web turn\'s streamed text as the reply it began, with the reply actions (JF-217)', async () => {
    const marker = msg({ id: 7, role: 'assistant', messageKind: 'stop_marker',
      content: 'Half an **answer**\n\n(Stopped by the user before finishing this reply.)' })
    const c = await mountSuspended(ChatMessage, { props: props(marker) })
    expect(c.find('[data-testid="stop-marker"]').exists()).toBe(false)
    expect(c.find('.prose-chat').element.innerHTML)
      .toBe('<p>Half an <strong>answer</strong></p>\n<p>(Stopped by the user before finishing this reply.)</p>\n')
    expect(c.find('button[title="Delete message"]').exists()).toBe(true)
    expect(c.find('button[title="Regenerate response"]').exists()).toBe(true)
  })

  it('shows the reasoning a bare marker kept above its note, still with no reply actions', async () => {
    const marker = msg({ id: 7, role: 'assistant', messageKind: 'stop_marker', reasoning: 'Which clock?',
      content: '(Stopped by the user before replying.)' })
    const c = await mountSuspended(ChatMessage, { props: props(marker) })
    expect(c.find('button[title="Collapse reasoning"]').text()).toBe('Thinking')
    expect(c.find('[data-reasoning-body]').element.innerHTML).toBe('<p>Which clock?</p>\n')
    expect(c.text()).toBe('ThinkingCopyWhich clock?\n(stopped before any response)')
    expect(c.find('button[title="Delete message"]').exists()).toBe(false)
  })

  it('shows the calls a bare marker took above its note', async () => {
    const marker = msg({ id: 7, role: 'assistant', messageKind: 'stop_marker', content: '(Stopped by the user before replying.)',
      toolCalls: [{ id: 'tc1', name: 'exec', icon: 'wrench', arguments: '{}', resultText: 'partial', resultStructured: null,
        roundText: 'Let me check.' }] })
    const c = await mountSuspended(ChatMessage, { props: props(marker) })
    expect(c.text()).toBe('1 tool callLet me check.Used tool: exec(stopped before any response)')
    expect(c.find('button[title="Delete message"]').exists()).toBe(false)
  })

  it('keeps Regenerate and Read aloud on an ordinary assistant reply', async () => {
    const c = await mountSuspended(ChatMessage, { props: props(msg({ id: 8, role: 'assistant', content: 'a reply' })) })
    expect(c.find('[data-testid="stop-marker"]').exists()).toBe(false)
    expect(c.find('button[title="Regenerate response"]').exists()).toBe(true)
    expect(c.find('button[aria-label="Read message aloud"]').exists()).toBe(true)
  })
})

describe('ChatMessage usage card', () => {
  beforeAll(loadPopoverContent)

  // The two-call reply the operator asked about: the second call reread the first's prompt plus the tool result.
  const twoCalls = {
    prompt: 54_581, completion: 228, total: 54_809, reasoning: 0, cached: 40_448,
    lastPrompt: 28_025, lastCompletion: 179, lastCached: 26_496, calls: 2, lastWriteMs: 925, durationMs: 3000,
    modelProvider: 'ollama-cloud', modelId: 'deepseek-v4.1-flash', providerMetrics: { total_duration: 2_051_161_715 },
  }

  async function openCard(id: number, usage: MessageUsage) {
    const c = await mountSuspended(ChatMessage, { props: props(msg({ id, usage }), { tokStatsHoverKey: id }) })
    const card = document.body.querySelector('[data-testid="usage-card"]') as HTMLElement
    const rowsOf = (rows: Element[]) => Object.fromEntries(rows
      .map(row => [row.querySelector('dt')?.textContent?.trim(), row.querySelector('dd')?.textContent?.trim()]))
    const fallbackPart = card.querySelector('[data-testid="failover-part"]')
    const rows = rowsOf([...card.querySelectorAll('dl > div')].filter(row => !fallbackPart?.contains(row)))
    const fallbackRows = rowsOf([...(fallbackPart?.querySelectorAll('dl > div') ?? [])])
    const lines = [...card.querySelectorAll('p')].map(p => p.textContent?.trim())
    return { c, rows, fallbackRows, lines }
  }

  it('heads each group, puts its help under its rows, and names a unit once', async () => {
    const { c, rows, lines } = await openCard(31, twoCalls)

    expect(lines).toEqual([
      'This reply',
      'Took 3.00 s',
      'Ollama Cloud/deepseek-v4.1-flash',
      '2 model calls',
      'Tokens',
      'Each model call rereads the conversation, so Read adds up all 2. Reused tokens were read before, so they usually cost less.',
      'Memory',
      'The meter at the top shows this for the latest reply.',
      'Speed',
      'Reported by Ollama Cloud',
    ])
    expect(rows).toEqual({
      'Read': '54,581',
      'Reused from earlier': '40,448',
      'Wrote': '228',
      'After this reply': '28,204 tokens',
      'Writing speed': '193.5 tokens/s',
      'Model time': '2.05 s',
    })
    expect(c.text()).toContain('193.5 tok/s')
    c.unmount()
  })

  it('says a one-call reply made one call, with no reread or reuse note, and heads a priced reply\'s speed with its cost', async () => {
    const { c, rows, lines } = await openCard(32, {
      prompt: 900, completion: 300, total: 1_200, reasoning: 12, cached: 0, lastPrompt: 900, lastCompletion: 300,
      calls: 1, lastWriteMs: 1_000, durationMs: 1_200, promptPrice: 1, completionPrice: 2,
    })

    expect(lines).toEqual([
      'This reply',
      'Took 1.20 s',
      'One model call',
      'Tokens',
      'Memory',
      'The meter at the top shows this for the latest reply.',
      'Speed and cost',
    ])
    expect(rows).toEqual({
      'Read': '900',
      'Wrote': '300',
      'Thinking': '12',
      'After this reply': '1,200 tokens',
      'Writing speed': '300.0 tokens/s',
      'Cost': '$0.0015',
    })
    c.unmount()
  })

  // The fallback read 1M tokens at $0.0123/M, so its bill matches its list price and no chip shows.
  const kimi = { provider: 'openrouter', model: 'moonshotai/kimi-k3', calls: 1, prompt: 1_000_000, cached: 0,
    cacheCreation: 0, completion: 40, usageSource: 'provider' as const, costUsd: 0.0123, promptPrice: 0.0123,
    completionPrice: 0 }
  const freeReply = { prompt: 900, completion: 300, total: 1_200, reasoning: 0, cached: 0, lastPrompt: 900,
    lastCompletion: 300, calls: 1, lastWriteMs: 1_000, durationMs: 1_200, promptPrice: 0, completionPrice: 0,
    modelProvider: 'llama-cpp', modelId: 'qwen4-35b-a3b' }

  it('shows the calls a fallback answered in a Fallback group with their own counts, bill and metrics (JF-1251)', async () => {
    const { c, rows, fallbackRows, lines } = await openCard(34, { ...freeReply,
      failover: { ...kimi, providerMetrics: { 'cost_details.upstream_inference_cost': 0.0123 } } })

    expect(lines).toEqual([
      'This reply',
      'Took 1.20 s',
      'llama.cpp/qwen4-35b-a3b',
      'One model call',
      'Tokens',
      'Memory',
      'The meter at the top shows this for the latest reply.',
      'Speed',
      'Fallback',
      'OpenRouter/moonshotai/kimi-k3',
      'One model call',
      'Reported by OpenRouter',
    ])
    expect(rows).toEqual({
      'Read': '900',
      'Wrote': '300',
      'After this reply': '1,200 tokens',
      'Writing speed': '300.0 tokens/s',
      'Upstream inference cost': '$0.0123',
    })
    expect(fallbackRows).toEqual({ Read: '1,000,000', Wrote: '40', Cost: '$0.0123' })
    c.unmount()
  })

  it('shows a fallback that answered every call with its counts, and — for a cost with neither a bill nor a price (JF-1251)', async () => {
    const { c, rows, fallbackRows, lines } = await openCard(35, { ...freeReply, prompt: 0, completion: 0, total: 0,
      calls: 0, failover: { provider: 'openrouter', model: 'unlisted', calls: 2, prompt: 1_000, cached: 200,
        cacheCreation: 0, completion: 10, reasoning: 6, usageSource: 'provider' } })

    expect(lines.slice(-3)).toEqual(['Fallback', 'OpenRouter/unlisted', '2 model calls'])
    expect(rows).toEqual({ 'Read': '0', 'Wrote': '0', 'After this reply': '1,200 tokens', 'Writing speed': '300.0 tokens/s' })
    expect(fallbackRows).toEqual({
      'Read': '1,000', 'Reused from earlier': '200', 'Wrote': '10', 'Thinking': '6', 'Cost': '—Cost unknown',
    })
    c.unmount()
  })

  it('shows a free fallback\'s cost as $0.00, and no Fallback group on a reply that did not fail over (JF-1251)', async () => {
    const free = await openCard(36, { ...freeReply,
      failover: { ...kimi, costUsd: undefined, promptPrice: 0, completionPrice: 0 } })
    expect(free.fallbackRows).toEqual({ Read: '1,000,000', Wrote: '40', Cost: '$0.00' })
    free.c.unmount()

    const plain = await openCard(37, freeReply)
    expect(document.body.querySelector('[data-testid="failover-part"]')).toBeNull()
    expect(plain.fallbackRows).toEqual({})
    plain.c.unmount()
  })

  it('on a reply saved before calls were counted, says only how long it took and names the average speed', async () => {
    const { c, rows, lines } = await openCard(33, {
      prompt: 1_000, completion: 50, total: 1_050, reasoning: 0, cached: 0, durationMs: 2_000,
    })

    expect(lines).toEqual([
      'This reply',
      'Took 2.00 s',
      'Tokens',
      'Speed',
      'Output over the whole reply\'s time, the wait for the first word included.',
    ])
    expect(rows).toEqual({ 'Read': '1,000', 'Wrote': '50', 'Average speed': '25.0 tokens/s' })
    expect(c.text()).toContain('25.0 tok/s avg')
    c.unmount()
  })

  /** Focuses a tip's trigger in the open usage card, as Tab does, and returns the tip's text once it shows. */
  async function tipOnFocus(selector: string) {
    const tooltip = () => document.body.querySelector('[role="tooltip"]')
    const escape = async () => {
      document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
      await until(() => tooltip() === null)
    }
    if (tooltip()) await escape()
    const trigger = document.body.querySelector<HTMLButtonElement>(`[data-testid="usage-card"] ${selector}`)!
    trigger.focus()
    trigger.dispatchEvent(new FocusEvent('focus'))
    await until(() => tooltip() !== null)
    const text = tooltip()!.textContent
    await escape()
    return text
  }

  it('names the router\'s choice beside the call count, with its reason on hover, focus or tap (JF-1322)', async () => {
    const route = { class: 'agentic', provider: 'ollama-cloud', model: 'deepseek-v4.1-flash', reason: 'tool markers', failover: true }
    const { c } = await openCard(35, { ...twoCalls, route })
    const card = document.body.querySelector('[data-testid="usage-card"]')!
    const meta = [...card.querySelectorAll('p')].find(p => p.textContent?.includes('model calls'))!
    expect(meta.textContent?.trim()).toBe('2 model calls · Chosen by Auto · Agent work (failover)')
    expect(meta.hasAttribute('title')).toBe(false)
    expect(await tipOnFocus('[data-testid="route-reason-trigger"]')).toBe('tool markers')
    c.unmount()
  })

  it('shows a reply not chosen by the router with its call count as plain text, with no tab stop (JF-1322)', async () => {
    const { c } = await openCard(37, twoCalls)
    expect(document.body.querySelector('[data-testid="usage-card"] [data-testid="route-reason-trigger"]')).toBeNull()
    c.unmount()
  })

  it('names each Reported by row\'s own field on hover, focus or tap (JF-1322)', async () => {
    const { c } = await openCard(36, twoCalls)
    const card = document.body.querySelector('[data-testid="usage-card"]')!
    const row = [...card.querySelectorAll('dl > div')].find(r => r.querySelector('dt')?.textContent?.trim() === 'Model time')!
    expect(row.hasAttribute('title')).toBe(false)
    expect(await tipOnFocus('[data-testid="metric-key-total_duration"]')).toBe('total_duration')
    c.unmount()
  })

  it('opens from the keyboard as it does on hover: focus asks for the card, leaving lets it go', async () => {
    const c = await mountSuspended(ChatMessage, { props: props(msg({ id: 34, usage: twoCalls })) })
    const trigger = c.findAll('button').find(b => b.text() === '193.5 tok/s')!

    expect(trigger.attributes('type')).toBe('button')
    await trigger.trigger('focus')
    await trigger.trigger('blur')
    expect(c.emitted('set-tok-stats-hover-key')).toEqual([[34], [null]])
    c.unmount()
  })

  it('closes when the pointer leaves and leaves focus in the message box it was in', async () => {
    const composer = document.createElement('textarea')
    document.body.appendChild(composer)
    composer.focus()
    // The page owns the hover key: feed each request back in as chat.vue does.
    const c = await mountSuspended(ChatMessage, {
      props: props(msg({ id: 36, usage: twoCalls }), {
        'onSet-tok-stats-hover-key': (key: number | null) => { void c.setProps({ tokStatsHoverKey: key }) },
      }),
      attachTo: document.body,
    })
    const trigger = c.findAll('button').find(b => b.text() === '193.5 tok/s')!
    const card = () => document.body.querySelector('[data-testid="usage-card"]')
    try {
      await trigger.trigger('mouseenter')
      expect(card()).not.toBeNull()

      await trigger.trigger('mouseleave')
      await new Promise(resolve => setTimeout(resolve, 300))

      expect(document.activeElement).toBe(composer)
      expect(card()).toBeNull()
    }
    finally {
      c.unmount()
      composer.remove()
    }
  })

  it('shows the card on a click and never hides it on one: hovered, clicked, dismissed by Escape, clicked again', async () => {
    const c = await mountSuspended(ChatMessage, {
      props: props(msg({ id: 37, usage: twoCalls }), {
        'onSet-tok-stats-hover-key': (key: number | null) => { void c.setProps({ tokStatsHoverKey: key }) },
      }),
      attachTo: document.body,
    })
    const trigger = c.findAll('button').find(b => b.text() === '193.5 tok/s')!
    const card = () => document.body.querySelector('[data-testid="usage-card"]')
    try {
      await trigger.trigger('mouseenter')
      await trigger.trigger('click')
      await new Promise(resolve => setTimeout(resolve, 50))
      expect(card()).not.toBeNull()

      document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
      await new Promise(resolve => setTimeout(resolve, 50))
      expect(card()).toBeNull()

      await trigger.trigger('click')
      await new Promise(resolve => setTimeout(resolve, 50))
      expect(card()).not.toBeNull()
    }
    finally {
      c.unmount()
    }
  })

  it('stays open while the pointer crosses from the pill into the card, and closes once it has left both', async () => {
    const c = await mountSuspended(ChatMessage, {
      props: props(msg({ id: 38, usage: twoCalls }), {
        'onSet-tok-stats-hover-key': (key: number | null) => { void c.setProps({ tokStatsHoverKey: key }) },
      }),
      attachTo: document.body,
    })
    const trigger = c.findAll('button').find(b => b.text() === '193.5 tok/s')!
    const card = () => document.body.querySelector('[data-testid="usage-card"]')
    try {
      await trigger.trigger('mouseenter')
      await trigger.trigger('mouseleave')
      const content = document.body.querySelector('[data-slot="popover-content"]')
      expect(content).not.toBeNull()

      content!.dispatchEvent(new MouseEvent('mouseenter'))
      await new Promise(resolve => setTimeout(resolve, 300))
      expect(card()).not.toBeNull()

      content!.dispatchEvent(new MouseEvent('mouseleave'))
      await new Promise(resolve => setTimeout(resolve, 300))
      expect(card()).toBeNull()
    }
    finally {
      c.unmount()
    }
  })

  // 1M tokens read at $0.10/M and 300 written for nothing: list price × tokens is $0.10.
  const listed = {
    prompt: 1_000_000, completion: 300, total: 1_000_300, reasoning: 0, cached: 0, lastPrompt: 1_000_000,
    lastCompletion: 300, calls: 1, lastWriteMs: 1_000, durationMs: 2_000, promptPrice: 0.1, completionPrice: 0,
    modelProvider: 'openrouter', modelId: 'z-ai/glm-5.3-flash',
  }
  const chip = () => document.body.querySelector<HTMLButtonElement>('[data-testid="usage-card"] [data-testid="billed-diff-chip"]')
  const tipText = () => document.body.querySelector('[role="tooltip"]')?.textContent

  async function focusChip() {
    chip()!.focus()
    chip()!.dispatchEvent(new FocusEvent('focus'))
    await new Promise(resolve => setTimeout(resolve, 0))
  }

  it('shows a turn\'s bill as its cost, with a chip that tells on focus how it differs from list price (JF-1229)', async () => {
    const { c, rows } = await openCard(41, { ...listed, costUsd: 0.118 })

    expect(rows.Cost).toBe('$0.1180▲ 18%')
    expect(chip()!.getAttribute('aria-label')).toBe('Billed 18% above list price')
    expect(chip()!.className).toContain('text-amber-800')
    await focusChip()
    expect(tipText()).toBe('Billed by OpenRouter: $0.1180\nList price × tokens: $0.1000\nDifference: +$0.0180 (+18%)')
    c.unmount()
  })

  const servedBy = () => document.body.querySelector('[data-testid="usage-card"] [data-testid="served-by"]')?.textContent?.trim()
  const amount = () => document.body.querySelector<HTMLButtonElement>('[data-testid="usage-card"] [data-testid="cost-breakdown-trigger"]')
  const costRow = () => [...document.body.querySelectorAll('[data-testid="usage-card"] dl > div')]
    .find(row => row.querySelector('dt')?.textContent?.trim() === 'Cost')!
  // `listed` at its list price.
  const LISTED_BREAKDOWN = 'Input: $0.100000 (1,000,000 × $0.1/M) · Output: $0.000000 (300 × $0/M)'
  // `listed` billed $0.118: the parts, carried to the bill the amount shows (JF-1383).
  const BILLED_BREAKDOWN = `${LISTED_BREAKDOWN}\nThese come to $0.100000; openrouter billed $0.118000, $0.018000 more.`

  async function focusAmount() {
    amount()!.focus()
    amount()!.dispatchEvent(new FocusEvent('focus'))
    await until(() => tipText() !== undefined)
  }

  /** The cost's breakdown, read from the tip its amount opens on keyboard focus. */
  async function costTip() {
    await focusAmount()
    return tipText()
  }

  it('names the OpenRouter host that served a turn priced at it, which shows no chip (JF-1269)', async () => {
    const { c, rows } = await openCard(43, { ...listed, costUsd: 0.24, servedBy: ['Together (together)'],
      hostPrices: { promptPrice: 0.24, completionPrice: 0, cachedReadPrice: 0.0048, cacheWritePrice: 0.24 } })

    expect(rows.Cost).toBe('$0.2400')
    expect(chip()).toBeNull()
    expect(servedBy()).toBe('Served by Together (together), 2.4× the listed price')
    expect(await costTip()).toBe('Input: $0.240000 (1,000,000 × $0.24/M) · Output: $0.000000 (300 × $0/M)')
    c.unmount()
  })

  it('prices a turn OpenRouter split across providers as the sum of its parts at their hosts, and names every host (JF-1298)', async () => {
    const hostGroups: HostGroup[] = [
      { provider: 'Cohere', servedBy: ['Cohere (cohere/fp8)'], prompt: 500_000, cached: 0, cacheCreation: 0, completion: 100,
        hostPrices: { promptPrice: 0.1, completionPrice: 0.5, cachedReadPrice: 0.0025, cacheWritePrice: 0.1 } },
      { provider: 'Relace', servedBy: ['Relace (relace)'], prompt: 500_000, cached: 0, cacheCreation: 0, completion: 200,
        hostPrices: { promptPrice: 0.14, completionPrice: 0.4, cachedReadPrice: 0.002, cacheWritePrice: 0.14 } },
    ]
    // $0.05 + $0.00005 at Cohere and $0.07 + $0.00008 at Relace, against $0.10 at the listed price.
    const { c, rows } = await openCard(49, { ...listed, hostGroups })

    expect(rows.Cost).toBe('$0.1201')
    expect(chip()).toBeNull()
    expect(servedBy()).toBe('Served by Cohere (cohere/fp8) and Relace (relace), 1.2× the listed price')
    expect(await costTip()).toBe('Cohere (cohere/fp8): Input: $0.050000 (500,000 × $0.1/M) · Output: $0.000050 (100 × $0.5/M)\n'
      + 'Relace (relace): Input: $0.070000 (500,000 × $0.14/M) · Output: $0.000080 (200 × $0.4/M)')
    c.unmount()
  })

  /** A reply whose hover key the test feeds back in as chat.vue does, so its card really opens and closes. */
  async function mountLive(id: number, usage: MessageUsage) {
    const c = await mountSuspended(ChatMessage, {
      props: props(msg({ id, usage }), {
        'onSet-tok-stats-hover-key': (key: number | null) => { void c.setProps({ tokStatsHoverKey: key }) },
      }),
      attachTo: document.body,
    })
    const pill = c.findAll('button').find(b => /tok\/s$/.test(b.text()))!
    return { c, pill, pillEl: pill.element as HTMLButtonElement }
  }
  const usageCard = () => document.body.querySelector('[data-testid="usage-card"]')
  const cardContent = () => document.body.querySelector('[data-slot="popover-content"]')!
  const tipTexts = () => [...document.body.querySelectorAll('[role="tooltip"]')].map(t => t.textContent)
  const onlyTip = (text: string) => tipTexts().length === 1 && tipTexts()[0] === text
  const tab = (el: Element, shiftKey = false) =>
    el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Tab', shiftKey, bubbles: true, cancelable: true }))
  const CHIP_TIP = 'Billed by OpenRouter: $0.1180\nList price × tokens: $0.1000\nDifference: +$0.0180 (+18%)'

  it('shows the cost\'s breakdown in a tip when its amount takes keyboard focus, and in no title (JF-1319)', async () => {
    const { c } = await openCard(50, listed)

    expect(costRow().hasAttribute('title')).toBe(false)
    expect(amount()!.getAttribute('type')).toBe('button')
    const shown = amount()!.querySelector('span')!
    expect([shown.textContent, shown.className]).toEqual(['$0.1000', 'tabular-nums text-amber-700 dark:text-amber-400'])
    expect(await costTip()).toBe(LISTED_BREAKDOWN)
    c.unmount()
  })

  it('opens the cost\'s breakdown on a tap and closes it on the next, doing nothing else', async () => {
    const { c } = await openCard(51, listed)
    const tap = () => amount()!.dispatchEvent(new PointerEvent('click', { bubbles: true, pointerType: 'touch' }))

    tap()
    await until(() => tipTexts().length > 0)
    expect(tipTexts()).toEqual([LISTED_BREAKDOWN])

    tap()
    await until(() => tipTexts().length === 0)
    expect(usageCard()).not.toBeNull()
    expect(c.emitted('set-tok-stats-hover-key')).toBeUndefined()
    c.unmount()
  })

  it('closes the cost\'s breakdown on Escape, leaving focus on the amount and the card open', async () => {
    const { c, pill } = await mountLive(52, listed)
    try {
      await pill.trigger('mouseenter')
      await focusAmount()

      document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
      await until(() => tipText() === undefined)
      await new Promise(resolve => setTimeout(resolve, 300))
      expect(document.activeElement).toBe(amount())
      expect(usageCard()).not.toBeNull()
    }
    finally {
      c.unmount()
    }
  })

  it('shows a cost with no breakdown as plain text, with no tab stop and no tip', async () => {
    const { promptPrice: _p, completionPrice: _c, ...unlisted } = listed
    const { c, rows } = await openCard(53, { ...unlisted, modelId: 'openrouter/auto', costUsd: 0.0141256 })

    expect(rows.Cost).toBe('$0.0141billed')
    expect(amount()).toBeNull()
    expect([...usageCard()!.querySelectorAll('button')]).toEqual([chip()])
    expect(costRow().hasAttribute('title')).toBe(false)
    c.unmount()
  })

  it('stays open while the cost\'s tip is, though the pointer has left the card for the tip, and closes after it', async () => {
    const { c, pill } = await mountLive(54, listed)
    try {
      await pill.trigger('mouseenter')
      await pill.trigger('mouseleave')
      cardContent().dispatchEvent(new MouseEvent('mouseenter'))
      amount()!.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerType: 'mouse' }))
      await until(() => tipText() !== undefined)
      expect(tipText()).toBe(LISTED_BREAKDOWN)

      cardContent().dispatchEvent(new MouseEvent('mouseleave'))
      await new Promise(resolve => setTimeout(resolve, 300))
      expect(usageCard()).not.toBeNull()

      amount()!.dispatchEvent(new PointerEvent('pointerleave', { pointerType: 'mouse' }))
      // reka starts watching the pointer for its exit from the tip once it has drawn the path to it.
      await nextTick()
      document.body.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, clientX: 900, clientY: 900, pointerType: 'mouse' }))
      await until(() => tipText() === undefined)
      await until(() => usageCard() === null)
    }
    finally {
      c.unmount()
    }
  })

  it.each([['route', 'route-reason-trigger'], ['metric', 'metric-key-total_duration']] as const)(
    'stays open while the %s tip is, though the pointer has left the card for the tip, and closes after it (JF-1322)',
    async (_name, testid) => {
      const route = { class: 'agentic', provider: 'ollama-cloud', model: 'deepseek-v4.1-flash', reason: 'tool markers' }
      const { c, pill } = await mountLive(61, { ...twoCalls, route })
      try {
        await pill.trigger('mouseenter')
        await pill.trigger('mouseleave')
        cardContent().dispatchEvent(new MouseEvent('mouseenter'))
        const tip = c.findAllComponents(TextTip).find(t => t.props('testid') === testid)!
        // The card's close waits 200 ms; fake timers step past it rather than sleeping.
        vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
        tip.vm.$emit('tip-open', true)
        cardContent().dispatchEvent(new MouseEvent('mouseleave'))
        vi.advanceTimersByTime(300)
        await nextTick()
        expect(usageCard()).not.toBeNull()

        tip.vm.$emit('tip-open', false)
        vi.advanceTimersByTime(300)
        vi.useRealTimers()
        await until(() => usageCard() === null)
      }
      finally {
        vi.useRealTimers()
        c.unmount()
      }
    },
  )

  // One tip closes as the other opens, so either may report last.
  it.each([['cost', 'chip'], ['chip', 'cost']] as const)(
    'stays open while either tip is: the %s\'s closing leaves it open for the %s\'s',
    async (first, second) => {
      const { c, pill } = await mountLive(55, { ...listed, costUsd: 0.118 })
      try {
        await pill.trigger('mouseenter')
        await pill.trigger('mouseleave')
        cardContent().dispatchEvent(new MouseEvent('mouseenter'))
        const tips = { cost: c.findComponent(CostAmount), chip: c.findComponent(BilledCostChip) }
        tips[second].vm.$emit('tip-open', true)
        tips[first].vm.$emit('tip-open', true)
        cardContent().dispatchEvent(new MouseEvent('mouseleave'))
        tips[first].vm.$emit('tip-open', false)
        await new Promise(resolve => setTimeout(resolve, 300))
        expect(usageCard()).not.toBeNull()

        tips[second].vm.$emit('tip-open', false)
        await until(() => usageCard() === null)
      }
      finally {
        c.unmount()
      }
    },
  )

  it('closes as ever on the pointer leaving after another reply\'s card took over under the cost\'s open tip', async () => {
    const { c, pill } = await mountLive(56, listed)
    try {
      await pill.trigger('mouseenter')
      amount()!.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerType: 'mouse' }))
      await until(() => tipText() !== undefined)
      // The transcript's one hover key moves to another reply, which closes this card with its tip still open.
      await c.setProps({ tokStatsHoverKey: 99 })
      await until(() => usageCard() === null)

      await pill.trigger('mouseenter')
      expect(usageCard()).not.toBeNull()
      await pill.trigger('mouseleave')
      await until(() => usageCard() === null)
    }
    finally {
      c.unmount()
    }
  })

  it('stays open when the pointer comes back onto the pill from the chip\'s tip, and closes once it leaves the pill', async () => {
    const c = await mountSuspended(ChatMessage, {
      props: props(msg({ id: 44, usage: { ...listed, costUsd: 0.093 } }), {
        'onSet-tok-stats-hover-key': (key: number | null) => { void c.setProps({ tokStatsHoverKey: key }) },
      }),
      attachTo: document.body,
    })
    const pill = c.findAll('button').find(b => /tok\/s$/.test(b.text()))!
    const card = () => document.body.querySelector('[data-testid="usage-card"]')
    try {
      await pill.trigger('mouseenter')
      await pill.trigger('mouseleave')
      const content = document.body.querySelector('[data-slot="popover-content"]')!
      content.dispatchEvent(new MouseEvent('mouseenter'))
      const costChip = c.findComponent(BilledCostChip)
      costChip.vm.$emit('tip-open', true)
      content.dispatchEvent(new MouseEvent('mouseleave'))
      await pill.trigger('mouseenter')
      costChip.vm.$emit('tip-open', false)
      await new Promise(resolve => setTimeout(resolve, 300))
      expect(card()).not.toBeNull()

      await pill.trigger('mouseleave')
      await new Promise(resolve => setTimeout(resolve, 300))
      expect(card()).toBeNull()
    }
    finally {
      c.unmount()
    }
  })

  it('marks a lower bill with a muted down arrow, and a bill matching list price with no chip', async () => {
    const lower = await openCard(42, { ...listed, costUsd: 0.093 })
    expect(lower.rows.Cost).toBe('$0.0930▼ 7%')
    expect(chip()!.getAttribute('aria-label')).toBe('Billed 7% below list price')
    expect(chip()!.className).toContain('text-fg-muted')
    expect(chip()!.className).not.toContain('amber')
    lower.c.unmount()

    const same = await openCard(43, { ...listed, costUsd: 0.1 })
    expect(same.rows.Cost).toBe('$0.1000')
    expect(chip()).toBeNull()
    same.c.unmount()
  })

  it('shows the bill of a model with no list price with a "billed" chip that says there is nothing to compare', async () => {
    const { promptPrice: _p, completionPrice: _c, ...unlisted } = listed
    const { c, rows, lines } = await openCard(44, { ...unlisted, modelId: 'openrouter/auto', costUsd: 0.0141256 })

    expect(lines).toContain('Speed and cost')
    expect(rows.Cost).toBe('$0.0141billed')
    expect(chip()!.getAttribute('aria-label')).toBe('Billed cost, with no list price to compare')
    await focusChip()
    expect(tipText()).toBe('Billed by OpenRouter: $0.0141\nThis model has no list price to compare against.')
    c.unmount()
  })

  it('shows no cost and no chip for a model priced at 0, whatever it billed', async () => {
    const { c, rows } = await openCard(45, {
      ...listed, promptPrice: 0, completionPrice: 0, modelProvider: 'llama-cpp', modelId: 'qwen4-35b-a3b', costUsd: 0.0227,
    })
    expect(rows.Cost).toBeUndefined()
    expect(chip()).toBeNull()
    c.unmount()
  })

  it('leaves focus in the message box when the pointer opens a card holding a chip', async () => {
    const composer = document.createElement('textarea')
    document.body.appendChild(composer)
    composer.focus()
    const c = await mountSuspended(ChatMessage, {
      props: props(msg({ id: 46, usage: { ...listed, costUsd: 0.118 } }), {
        'onSet-tok-stats-hover-key': (key: number | null) => { void c.setProps({ tokStatsHoverKey: key }) },
      }),
      attachTo: document.body,
    })
    const trigger = c.findAll('button').find(b => b.text() === '300.0 tok/s')!
    try {
      await trigger.trigger('mouseenter')
      await new Promise(resolve => setTimeout(resolve, 50))
      expect(chip()).not.toBeNull()
      expect(document.activeElement).toBe(composer)
      expect(tipText()).toBeUndefined()
    }
    finally {
      c.unmount()
      composer.remove()
    }
  })

  it('stays open while the chip\'s tip is, though the pointer has left the card for the tip', async () => {
    const c = await mountSuspended(ChatMessage, {
      props: props(msg({ id: 47, usage: { ...listed, costUsd: 0.118 } }), {
        'onSet-tok-stats-hover-key': (key: number | null) => { void c.setProps({ tokStatsHoverKey: key }) },
      }),
      attachTo: document.body,
    })
    const trigger = c.findAll('button').find(b => b.text() === '300.0 tok/s')!
    const card = () => document.body.querySelector('[data-testid="usage-card"]')
    try {
      await trigger.trigger('mouseenter')
      await focusChip()
      expect(tipText()).toContain('Billed by OpenRouter')

      document.body.querySelector('[data-slot="popover-content"]')!.dispatchEvent(new MouseEvent('mouseleave'))
      await new Promise(resolve => setTimeout(resolve, 300))
      expect(card()).not.toBeNull()

      document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
      await new Promise(resolve => setTimeout(resolve, 300))
      expect(tipText()).toBeUndefined()
      expect(card()).not.toBeNull()

      document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
      await new Promise(resolve => setTimeout(resolve, 300))
      expect(card()).toBeNull()
      expect(document.activeElement).toBe(trigger.element)
    }
    finally {
      c.unmount()
    }
  })

  it('opens from the keyboard onto its cost, Tabs on to the chip, and hands focus back to the pill past it without reopening', async () => {
    const { c, pillEl } = await mountLive(48, { ...listed, costUsd: 0.118 })
    try {
      pillEl.focus()
      await until(() => document.activeElement === amount() && onlyTip(BILLED_BREAKDOWN))

      tab(amount()!)
      await until(() => document.activeElement === chip() && onlyTip(CHIP_TIP))
      expect(tipTexts()).toEqual([CHIP_TIP])

      tab(chip()!)
      await until(() => document.activeElement === pillEl && usageCard() === null)
      expect(document.activeElement).toBe(pillEl)
      expect(usageCard()).toBeNull()
    }
    finally {
      c.unmount()
    }
  })

  it('opens a routed reply\'s card from the keyboard onto its cost, and Tabs on through the chip and the Reported by row to the pill (JF-1322)', async () => {
    const route = { class: 'agentic', provider: 'ollama-cloud', model: 'deepseek-v4.1-flash', reason: 'tool markers' }
    const { c, pillEl } = await mountLive(62, { ...listed, costUsd: 0.118, route, providerMetrics: { total_duration: 2_051_161_715 } })
    const metric = () => document.body.querySelector<HTMLButtonElement>('[data-testid="usage-card"] [data-testid="metric-key-total_duration"]')
    try {
      pillEl.focus()
      await until(() => document.activeElement === amount() && onlyTip(BILLED_BREAKDOWN))

      tab(amount()!)
      await until(() => document.activeElement === chip())
      tab(chip()!)
      await until(() => document.activeElement === metric() && onlyTip('total_duration'))
      expect(tipTexts()).toEqual(['total_duration'])
      tab(metric()!)
      await until(() => document.activeElement === pillEl && usageCard() === null)
      expect(document.activeElement).toBe(pillEl)
      expect(usageCard()).toBeNull()
    }
    finally {
      c.unmount()
    }
  })

  it('steps back on Shift+Tab, from the chip to the cost and from the cost to the pill without reopening', async () => {
    const { c, pillEl } = await mountLive(57, { ...listed, costUsd: 0.118 })
    try {
      pillEl.focus()
      await until(() => document.activeElement === amount())
      tab(amount()!)
      await until(() => document.activeElement === chip() && onlyTip(CHIP_TIP))

      tab(chip()!, true)
      await until(() => document.activeElement === amount() && onlyTip(BILLED_BREAKDOWN))
      expect(tipTexts()).toEqual([BILLED_BREAKDOWN])

      tab(amount()!, true)
      await until(() => document.activeElement === pillEl && usageCard() === null)
      expect(document.activeElement).toBe(pillEl)
      expect(usageCard()).toBeNull()
    }
    finally {
      c.unmount()
    }
  })

  it('hands focus back to the pill on Tab from a cost with no chip beside it', async () => {
    const { c, pillEl } = await mountLive(58, listed)
    try {
      pillEl.focus()
      await until(() => document.activeElement === amount())
      expect(chip()).toBeNull()

      tab(amount()!)
      await until(() => document.activeElement === pillEl && usageCard() === null)
    }
    finally {
      c.unmount()
    }
  })

  it('keeps the card another reply\'s pill opened when the pointer moves on to it from this one', async () => {
    // One hover key for the transcript, as chat.vue holds it.
    function setKey(key: number | null) {
      for (const row of rows) void row.setProps({ tokStatsHoverKey: key })
    }
    const mountRow = (id: number) => mountSuspended(ChatMessage, {
      props: props(msg({ id, usage: twoCalls }), { 'onSet-tok-stats-hover-key': setKey }),
      attachTo: document.body,
    })
    const rows = [await mountRow(39), await mountRow(40)]
    const [first, second] = rows.map(row => row.findAll('button').find(b => b.text() === '193.5 tok/s')!)
    try {
      await first!.trigger('mouseenter')
      await first!.trigger('mouseleave')
      await second!.trigger('mouseenter')
      await new Promise(resolve => setTimeout(resolve, 300))

      expect(rows.map(row => row.props('tokStatsHoverKey'))).toEqual([40, 40])
      expect(document.body.querySelectorAll('[data-testid="usage-card"]')).toHaveLength(1)
    }
    finally {
      for (const row of rows) row.unmount()
    }
  })
})

describe('ChatMessage tool images (JF-840)', () => {
  const file = 'tool-images/shots-snap-1765190400000-1.png'
  const url = `/api/agents/7/files/${file}`
  const snap = (resultText: string) => ({ id: 'c1', name: 'mcp_shots_snap', icon: 'plug', arguments: '{}', resultText })
  const withImage = msg({ id: 9, role: 'assistant', content: 'A blue square on red.',
    toolCalls: [snap(`Here it is\n[Tool image saved in your workspace: ${file}]`)] })

  /** The reply's blocks in order: each paragraph's image, link or text. */
  function blocks(c: { find: (s: string) => { element: Element } }): string[] {
    return [...c.find('.prose-chat').element.children].map((p) => {
      const img = p.querySelector('img')
      if (img) return `img ${img.getAttribute('src')} "${img.getAttribute('alt')}"`
      const a = p.querySelector('a')
      if (a) return `a ${a.getAttribute('href')} "${a.textContent}" ${a.classList.contains('workspace-file') ? 'download' : 'plain'}`
      return `text "${p.textContent}"`
    })
  }

  it('shows an image an MCP tool returned above the reply, with its download link under it, as a screenshot shows', async () => {
    const c = await mountSuspended(ChatMessage, { props: props(withImage, { agentId: 7 }) })
    expect(blocks(c)).toEqual([`img ${url} "Image"`, 'text "A blue square on red."', `a ${url} "download Image" download`])
  })

  it('shows a screenshot once, from the reply that already carries it, in the folder or at the workspace\'s top', async () => {
    for (const file of ['tool-images/screenshot-1765190400000.png', 'screenshot-1765190400000.png']) {
      const shot = `/api/agents/7/files/${file}`
      const reply = msg({ id: 10, role: 'assistant',
        content: `![Screenshot](${shot})\n\nThe page.\n\n[download Screenshot](${shot})`,
        toolCalls: [{ id: 'c2', name: 'browser', icon: 'globe', arguments: '{}',
          resultText: `![Screenshot](${shot})\n[Screenshot captured.]\n[Tool image saved in your workspace: ${file}]` }] })
      const c = await mountSuspended(ChatMessage, { props: props(reply, { agentId: 7 }) })
      expect(blocks(c)).toEqual([`img ${shot} "Screenshot"`, 'text "The page."', `a ${shot} "download Screenshot" download`])
    }
  })

  it('shows an image `generate_image` drew once, as the call\'s own attachment (JF-1001)', async () => {
    const reply = msg({ id: 12, role: 'assistant', content: 'A red bicycle.',
      attachments: [{ uuid: 'u-bicycle', originalFilename: 'image.png', mimeType: 'image/png', sizeBytes: 2048, kind: 'IMAGE', generated: true }],
      toolCalls: [{ id: 'c3', name: 'generate_image', icon: 'image', arguments: '{}',
        resultText: 'Image generated.\n[Tool image saved in your workspace: tool-images/generate_image-1765190400000-1-c42.png]' }] })
    const c = await mountSuspended(ChatMessage, { props: props(reply, { agentId: 7 }) })
    expect(c.findAll('img').map(i => i.attributes('src'))).toEqual(['/api/attachments/u-bicycle'])
    expect(blocks(c)).toEqual(['text "A red bicycle."'])
  })

  it('leaves a subagent run\'s reply, and one shown with no agent, as the model wrote it', async () => {
    const inRun = await mountSuspended(ChatMessage, {
      props: props(withImage, { agentId: 7, runSlice: { runId: 1, position: 'last', collapsed: false } }),
    })
    expect(blocks(inRun)).toEqual(['text "A blue square on red."'])
    const noAgent = await mountSuspended(ChatMessage, { props: props(withImage) })
    expect(blocks(noAgent)).toEqual(['text "A blue square on red."'])
  })

  it('shows nothing more for a call that returned no image', async () => {
    const plain = msg({ id: 11, role: 'assistant', content: 'Nothing to see.', toolCalls: [snap('Here it is')] })
    const c = await mountSuspended(ChatMessage, { props: props(plain, { agentId: 7 }) })
    expect(blocks(c)).toEqual(['text "Nothing to see."'])
  })
})
