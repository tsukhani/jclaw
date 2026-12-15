import { describe, it, expect, vi, beforeEach, afterEach, afterAll } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { enableAutoUnmount, flushPromises, type VueWrapper } from '@vue/test-utils'
import Chat from '~/pages/chat.vue'
import ChatShell from '~/components/chat/shell/ChatShell.vue'
import type { ChatShellFrame } from '~/composables/useChatShell'
import type { SideConversation } from '~/composables/useChatSides'
import type { InterruptedRequestView } from '~/composables/useChatQueue'
import type { Conversation } from '~/types/api'
import { serveConversation } from './conversation-endpoint'
import { fakeConversationStreams, serveTurnStart, streamOn } from './conversation-stream'

/**
 * JF-233: `/side` in Chat starts a side conversation the Queue's Side subpanel lists, apart from the transcript; a side
 * conversation, opened from that list, names the conversation it started from and marks where its own rows begin.
 */

const bus = vi.hoisted(() => ({
  handlers: [] as Array<{ type: string, handler: (data: unknown, type: string) => void }>,
}))
vi.mock('~/composables/useEventBus', () => ({
  useEventBus: () => {
    const on = (type: string, handler: (data: unknown, type: string) => void) => {
      bus.handlers.push({ type, handler })
    }
    return { on, off: () => {}, onEvent: on, onOpen: () => {} }
  },
}))
function emitBus(type: string, data: unknown) {
  for (const entry of bus.handlers) {
    if (entry.type === type) entry.handler(data, type)
  }
}

enableAutoUnmount(afterEach)
afterAll(() => {
  for (const level of ['error', 'warn', 'log'] as const) vi.spyOn(console, level).mockImplementation(() => {})
})

const PARENT = 2330
const SIDE = 9311
const PROMPT = 'Check every channel binding for tokens older than 90 days'
const STARTED = 'Started a side conversation. It runs beside this one, and the Side list in the Queue panel opens it.'

const row = (id: number, title: string, extra: Partial<Conversation> = {}): Conversation => ({
  id, agentId: 1, agentName: 'main', channelType: 'web', peerId: 'admin', messageCount: 2, preview: title,
  createdAt: '2026-12-05T07:00:00Z', updatedAt: '2026-12-05T07:00:00Z', ...extra,
})

/** What GET /api/conversations/{PARENT}/sides answers, and how often it was read. */
let sides: SideConversation[]
let sideReads: number
/** The rows the sidebar lists, as GET /api/conversations answers. */
let listed: Conversation[]

function serveQueue(convoId: number, channel = 'web') {
  registerEndpoint(`/api/conversations/${convoId}/queue`, () => ({
    busy: false, queueSize: 0, stoppable: false, stopDropsQueue: false, pending: [], clears: 0, running: null, limit: 20,
    channel,
  }))
}

beforeEach(() => {
  fakeConversationStreams()
  bus.handlers.length = 0
  localStorage.clear()
  clearNuxtData()
  sides = []
  sideReads = 0
  listed = [row(PARENT, 'Plan the migration')]
  registerEndpoint('/api/agents', () => [
    { id: 1, name: 'main', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5',
      enabled: true, isMain: true, thinkingMode: null, providerConfigured: true },
  ])
  registerEndpoint('/api/config', () => ({ entries: [] }))
  registerEndpoint('/api/conversations', () => structuredClone(listed))
  registerEndpoint('/api/subagent-runs', () => [])
  registerEndpoint('/api/mcp-servers/elicitations', () => [])
  registerEndpoint(`/api/conversations/${PARENT}/btw`, () => ({ limit: 20, exchanges: [] }))
  registerEndpoint(`/api/conversations/${PARENT}/btw/usage`, () => [])
  registerEndpoint(`/api/conversations/${PARENT}/sides`, () => {
    sideReads++
    return structuredClone(sides)
  })
  registerEndpoint(`/api/conversations/${SIDE}/sides`, () => [])
  registerEndpoint(`/api/conversations/${SIDE}/btw`, () => ({ limit: 20, exchanges: [] }))
  registerEndpoint(`/api/conversations/${SIDE}/btw/usage`, () => [])
  serveQueue(PARENT)
  serveQueue(SIDE)
  serveConversation(PARENT, [
    { id: 1, role: 'user', content: 'Plan the migration in three steps.', createdAt: '2026-12-05T07:00:00Z' },
    { id: 2, role: 'assistant', content: 'Step one backs up the database.', createdAt: '2026-12-05T07:00:05Z' },
  ])
  serveConversation(SIDE, [
    { id: 40, role: 'user', content: 'Plan the migration in three steps.', createdAt: '2026-12-05T07:37:00Z' },
    { id: 41, role: 'assistant', content: 'Step one backs up the database.', createdAt: '2026-12-05T07:37:00Z' },
    { id: 42, role: 'user', content: PROMPT, createdAt: '2026-12-05T07:37:01Z' },
    { id: 43, role: 'assistant', content: 'Two bindings hold tokens older than 90 days.', createdAt: '2026-12-05T07:37:30Z' },
  ])
})

afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  localStorage.clear()
})

const frame = (c: VueWrapper) => (c.findComponent(ChatShell).vm as unknown as { shell: ChatShellFrame }).shell

async function openChat(convoId: number, width = 1440): Promise<VueWrapper> {
  const component = await mountSuspended(Chat, { attachTo: document.body })
  await flushPromises()
  const shell = frame(component)
  shell.width.value = width
  shell.hostHeight.value = 600
  await (component.vm as unknown as { loadConversation: (id: number) => Promise<void> }).loadConversation(convoId)
  await flushPromises()
  return component
}

async function send(component: VueWrapper, text: string) {
  await component.find<HTMLTextAreaElement>('#chat-message-input').setValue(text)
  await component.find('form').trigger('submit.prevent')
  await flushPromises()
}

const words = (c: VueWrapper, selector: string) => c.find(selector).text().replace(/\s+/g, ' ').trim()
const transcript = (c: VueWrapper) => words(c, '[data-testid="chat-messages-scroll"]')
const sideItems = (c: VueWrapper) => c.findAll('[data-side-id]').map(li => `${li.attributes('data-side-id')} ${li.attributes('data-state')}`)

describe('Side conversations in Chat (JF-233)', () => {
  it('starts a /side apart from the transcript and lists it running in the Queue, which docks to show it', async () => {
    const bodies = serveTurnStart(() => {
      sides = [{ id: SIDE, title: PROMPT, state: 'running', at: new Date().toISOString(), reason: null }]
      return { status: 'command', conversationId: PARENT, content: STARTED, saved: false, side: { id: SIDE, title: PROMPT, running: true } }
    })
    const component = await openChat(PARENT)
    const before = transcript(component)
    await vi.waitFor(() => expect(sideReads).toBe(1))
    expect(component.find('[data-testid="queue-side-head"]').exists()).toBe(false)

    await send(component, `/side ${PROMPT}`)

    await vi.waitFor(() => expect(sideItems(component)).toEqual([`${SIDE} running`]), { timeout: 3000 })
    expect(bodies).toEqual([{ agentId: 1, conversationId: PARENT, message: `/side ${PROMPT}` }])
    expect(component.find<HTMLTextAreaElement>('#chat-message-input').element.value).toBe('')
    expect(transcript(component)).toBe(before)
    expect(component.find('aside#chat-rail-panel').exists()).toBe(true)
    expect(words(component, '[data-testid="queue-side-toggle"]')).toBe('Side 1')
    expect(component.find('[data-testid="queue-side-link"]').attributes('href')).toBe(`/chat?conversation=${SIDE}`)
    await vi.waitFor(() => expect(words(component, '[data-testid="chat-progress-announcer"]')).toBe(`Side conversation started: ${PROMPT}`))
  })

  it('opens the closed rail on a /side\'s outcome where the rail is an overlay, so the outcome is not only announced', async () => {
    serveTurnStart(() => {
      sides = [{ id: SIDE, title: PROMPT, state: 'running', at: new Date().toISOString(), reason: null }]
      return { status: 'command', conversationId: PARENT, content: STARTED, saved: false, side: { id: SIDE, title: PROMPT, running: true } }
    })
    const component = await openChat(PARENT, 390)
    await vi.waitFor(() => expect(sideReads).toBe(1))
    expect(component.find('#chat-rail-panel-overlay').exists()).toBe(false)

    await send(component, `/side ${PROMPT}`)

    await vi.waitFor(() => expect(component.find('#chat-rail-panel-overlay [data-testid="queue-side-link"]').exists()).toBe(true),
      { timeout: 3000 })
    expect(sideItems(component)).toEqual([`${SIDE} running`])
  })

  it('leaves the rail closed when the next message was begun before a /side\'s answer, and counts the running side on its toggle', async () => {
    const page: { component?: VueWrapper } = {}
    serveTurnStart(() => {
      sides = [{ id: SIDE, title: PROMPT, state: 'running', at: new Date().toISOString(), reason: null }]
      const composer = page.component!.find<HTMLTextAreaElement>('#chat-message-input')
      composer.element.value = 'And the Slack ones?'
      void composer.trigger('input')
      return { status: 'command', conversationId: PARENT, content: STARTED, saved: false, side: { id: SIDE, title: PROMPT, running: true } }
    })
    const component = await openChat(PARENT, 390)
    page.component = component
    await vi.waitFor(() => expect(sideReads).toBe(1))

    await send(component, `/side ${PROMPT}`)

    await vi.waitFor(() => expect(component.find('[data-testid="chat-rail-badge"]').exists()).toBe(true), { timeout: 3000 })
    expect(component.find('#chat-rail-panel-overlay').exists()).toBe(false)
    expect(component.find('[data-testid="chat-rail-badge"]').text()).toBe('1')
    expect(component.find('#chat-rail-toggle').attributes('aria-label')).toBe('Show activity: 1 side conversation running')
    expect(component.find<HTMLTextAreaElement>('#chat-message-input').element.value).toBe('And the Slack ones?')
  })

  it('lists the sides a conversation already has when it opens, and follows them as the server says they change', async () => {
    sides = [
      { id: 9306, title: 'Find which certbot hook reloads nginx on this host', state: 'answered', at: '2026-12-05T07:34:12Z', reason: null },
      { id: 9299, title: 'Price the rooms', state: 'failed', at: '2026-12-05T07:26:40Z', reason: 'It ended without a reply.' },
    ]
    const component = await openChat(PARENT)

    await vi.waitFor(() => expect(sideItems(component)).toEqual(['9306 answered', '9299 failed']), { timeout: 3000 })
    expect(words(component, '[data-testid="queue-side-9299"] [data-testid="queue-side-state"]')).toBe('Failed · It ended without a reply.')

    sides = [{ id: SIDE, title: PROMPT, state: 'running', at: new Date().toISOString(), reason: null }, ...sides]
    emitBus('conversation.sides', { conversationId: PARENT })
    await vi.waitFor(() => expect(sideItems(component)).toEqual([`${SIDE} running`, '9306 answered', '9299 failed']))

    sides = [{ ...sides[0]!, state: 'answered', at: '2026-12-05T07:40:00Z' }, ...sides.slice(1)]
    emitBus('conversation.busy', { conversationId: SIDE, busy: false })
    await vi.waitFor(() => expect(sideItems(component)).toEqual([`${SIDE} answered`, '9306 answered', '9299 failed']))
  })

  it('leaves /side in a channel\'s conversation to the server, which answers it in the transcript, and lists no sides', async () => {
    serveQueue(PARENT, 'telegram')
    const bodies = serveTurnStart(() => ({ status: 'command', conversationId: PARENT,
      content: 'A side conversation starts only from one of Chat\'s own conversations, and this one began outside Chat.', saved: false }))
    const component = await openChat(PARENT)
    await vi.waitFor(() => expect(sideReads).toBe(1))

    await send(component, `/side ${PROMPT}`)

    await vi.waitFor(() => expect(transcript(component)).toContain('and this one began outside Chat.'))
    expect(bodies.map(b => b.message)).toEqual([`/side ${PROMPT}`])
    expect(component.find('[data-testid="queue-side-head"]').exists()).toBe(false)
  })

  it('names the conversation a side started from, with Back to it, and marks where the side\'s own rows begin', async () => {
    listed = [row(SIDE, PROMPT, { sideOf: { id: PARENT, title: 'Plan the migration', deleted: false }, sideInheritedThrough: 41 }),
      row(PARENT, 'Plan the migration')]
    const component = await openChat(SIDE)

    await vi.waitFor(() => expect(component.find('[data-testid="side-conversation-banner"]').exists()).toBe(true))
    expect(words(component, '[data-testid="side-conversation-banner"] > div > span')).toBe('Side conversation of “Plan the migration”')
    expect(words(component, '[data-testid="side-conversation-back"]')).toBe('← Back')
    expect(component.find('[data-testid="side-conversation-back"]').attributes('href')).toBe(`/chat?conversation=${PARENT}`)
    expect(component.find('[data-testid="side-conversation-back"] [aria-hidden="true"]').text()).toBe('←')
    const divider = component.find('[data-testid="chat-side-start-divider"]')
    expect(words(component, '[data-testid="chat-side-start-divider"]')).toBe('Started from “Plan the migration”')
    expect(component.find('[data-testid="chat-side-start-link"]').attributes('href')).toBe(`/chat?conversation=${PARENT}`)
    const rows = [...component.find('[data-testid="chat-messages-scroll"]').element.querySelectorAll('[data-message-id], [data-testid="chat-side-start-divider"]')]
      .map(el => el.getAttribute('data-message-id') ?? 'divider')
    expect([...new Set(rows)]).toEqual(['40', '41', 'divider', '42', '43'])
    expect(component.findAll('[data-testid="chat-side-start-divider"]')).toHaveLength(1)
    expect(divider.exists()).toBe(true)
  })

  it('says a side\'s parent was deleted, with no way back to it', async () => {
    listed = [row(SIDE, PROMPT, { sideOf: { id: PARENT, title: 'Plan the migration', deleted: true }, sideInheritedThrough: 41 })]
    const component = await openChat(SIDE)

    await vi.waitFor(() => expect(component.find('[data-testid="side-conversation-banner"]').exists()).toBe(true))
    expect(words(component, '[data-testid="side-conversation-banner"]')).toBe('Side conversation of “Plan the migration”, which was deleted')
    expect(component.find('[data-testid="side-conversation-back"]').exists()).toBe(false)
    expect(words(component, '[data-testid="chat-side-start-divider"]')).toBe('Started from “Plan the migration”, since deleted')
    expect(component.find('a[data-testid="chat-side-start-link"]').exists()).toBe(false)
  })

  it('shows no banner or divider on a conversation that is no side', async () => {
    const component = await openChat(PARENT)
    await vi.waitFor(() => expect(sideReads).toBe(1))

    expect(component.find('[data-testid="side-conversation-banner"]').exists()).toBe(false)
    expect(component.find('[data-testid="chat-side-start-divider"]').exists()).toBe(false)
  })

  // ── JF-1168 ──

  describe('on a service agent, which has no owner', () => {
    const READ_ONLY = 'this is a service agent, so its side conversations are read-only'
    const SERVICE = 'A service agent has no owner, so it takes no side questions or side conversations. '
      + 'Those it already has can be read but not changed.'
    const agent = (serviceAgent: boolean) => [{ id: 1, name: 'desk', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5',
      enabled: true, isMain: false, thinkingMode: null, providerConfigured: true, serviceAgent }]
    beforeEach(() => {
      registerEndpoint('/api/agents', () => agent(true))
      registerEndpoint('/api/slash-commands', () => [
        { literal: '/btw', name: 'btw', description: 'Ask a side question' },
        { literal: '/help', name: 'help', description: 'List the commands' },
        { literal: '/side', name: 'side', description: 'Start a side conversation' },
      ])
    })

    async function menuFor(component: VueWrapper) {
      await component.find<HTMLTextAreaElement>('#chat-message-input').setValue('/')
      await flushPromises()
      await vi.waitFor(() => expect(component.find('[data-testid="composer-completer"]').exists()).toBe(true))
      return component.findAll('[data-testid="composer-completer"] [role="option"]').map(r => r.findAll('span')[0]!.text())
    }

    it('leaves /btw and /side to the server, which says why in the transcript, and starts nothing on the page', async () => {
      const bodies = serveTurnStart(() => ({ status: 'command', conversationId: PARENT, content: SERVICE, saved: false }))
      const component = await openChat(PARENT)
      await vi.waitFor(() => expect(sideReads).toBe(1))

      await send(component, '/btw what changed overnight?')
      await vi.waitFor(() => expect(transcript(component)).toContain(SERVICE))
      await send(component, `/side ${PROMPT}`)
      await vi.waitFor(() => expect(bodies).toHaveLength(2))

      expect(bodies.map(b => b.message)).toEqual(['/btw what changed overnight?', `/side ${PROMPT}`])
      expect(component.find('[data-testid="chat-btw-question"]').exists()).toBe(false)
      expect(sideItems(component)).toEqual([])
    })

    it('offers neither /btw nor /side in the "/" menu, which a personal agent\'s offers', async () => {
      const service = await openChat(PARENT)
      const serviceMenu = await menuFor(service)
      service.unmount()
      registerEndpoint('/api/agents', () => agent(false))
      clearNuxtData()
      const personal = await openChat(PARENT)

      expect([serviceMenu, await menuFor(personal)]).toEqual([['/help'], ['/btw', '/help', '/side']])
    })

    it('shows the Side list read-only: Include and the handle say why, and neither a click nor Alt+arrows sends anything', async () => {
      sides = [
        { id: 9306, title: 'Find which certbot hook reloads nginx on this host', state: 'answered', at: '2026-12-05T07:34:12Z', reason: null },
        { id: 9299, title: 'Price the rooms', state: 'failed', at: '2026-12-05T07:26:40Z', reason: 'It ended without a reply.' },
      ]
      const posts: string[] = []
      for (const verb of ['include', 'move']) {
        registerEndpoint(`/api/conversations/${PARENT}/sides/9306/${verb}`, {
          method: 'POST',
          handler: () => {
            posts.push(verb)
            return { result: 'done' }
          },
        })
      }
      const component = await openChat(PARENT)
      await vi.waitFor(() => expect(sideItems(component)).toEqual(['9306 answered', '9299 failed']), { timeout: 3000 })
      const include = component.find('[data-testid="queue-side-9306"] [data-testid="queue-side-include"]')
      const handle = component.find('[data-testid="queue-side-9306"] [data-testid="queue-item-handle"]')

      await include.trigger('click')
      await handle.trigger('keydown', { key: 'ArrowDown', altKey: true })
      await flushPromises()

      expect(posts).toEqual([])
      expect(sideItems(component)).toEqual(['9306 answered', '9299 failed'])
      expect([include.attributes('aria-description'), handle.attributes('aria-description')])
        .toEqual([`Unavailable: ${READ_ONLY}`, `Unavailable: ${READ_ONLY}`])
      expect(words(component, '[data-testid="queue-side-hint"]'))
        .toBe('A service agent takes no new side conversation, and these can be read but not changed.')
    })

    it('keeps its side conversation read-only in the composer, while its own conversation takes messages', async () => {
      listed = [row(SIDE, PROMPT, { sideOf: { id: PARENT, title: 'Plan the migration', deleted: false }, sideInheritedThrough: 41 }),
        row(PARENT, 'Plan the migration')]
      const component = await openChat(SIDE)
      await vi.waitFor(() => expect(component.find('[data-testid="side-conversation-banner"]').exists()).toBe(true))
      const composer = () => component.find<HTMLTextAreaElement>('#chat-message-input')
      const onSide = [composer().attributes('placeholder'), composer().element.disabled]

      await (component.vm as unknown as { loadConversation: (id: number) => Promise<void> }).loadConversation(PARENT)
      await flushPromises()

      expect([onSide, [composer().attributes('placeholder'), composer().element.disabled]]).toEqual([
        ['A service agent\'s side conversations are read-only', true],
        ['Send a message...', false],
      ])
    })
  })

  // ── JF-692 ──

  it('includes an answered side\'s answer from the Side list, and moves a side from it, through the server', async () => {
    sides = [
      { id: 9306, title: 'Find which certbot hook reloads nginx on this host', state: 'answered', at: '2026-12-05T07:34:12Z', reason: null },
      { id: 9299, title: 'Price the rooms', state: 'failed', at: '2026-12-05T07:26:40Z', reason: 'It ended without a reply.' },
    ]
    const posts: Array<{ path: string, body: unknown }> = []
    for (const [id, verb] of [[9306, 'include'], [9306, 'move']] as const) {
      const path = `/api/conversations/${PARENT}/sides/${id}/${verb}`
      registerEndpoint(path, {
        method: 'POST',
        handler: async (event) => {
          const { readBody } = await import('h3')
          posts.push({ path, body: verb === 'move' ? await readBody(event) : null })
          if (verb === 'include') sides = [{ ...sides[0]!, state: 'included' }, sides[1]!]
          else sides = [sides[1]!, sides[0]!]
          return verb === 'include' ? { result: 'queued' } : { result: 'done' }
        },
      })
    }
    const component = await openChat(PARENT)
    await vi.waitFor(() => expect(sideItems(component)).toEqual(['9306 answered', '9299 failed']), { timeout: 3000 })

    await component.find('[data-testid="queue-side-9306"] [data-testid="queue-side-include"]').trigger('click')
    await vi.waitFor(() => expect(sideItems(component)).toEqual(['9306 included', '9299 failed']))
    await component.find('[data-testid="queue-side-9306"] [data-testid="queue-item-handle"]')
      .trigger('keydown', { key: 'ArrowDown', altKey: true })
    await vi.waitFor(() => expect(posts).toHaveLength(2))

    expect(posts).toEqual([
      { path: `/api/conversations/${PARENT}/sides/9306/include`, body: null },
      { path: `/api/conversations/${PARENT}/sides/9306/move`, body: { to: 1, order: [9306, 9299] } },
    ])
    expect(sideItems(component)).toEqual(['9299 failed', '9306 included'])
  })

  it('shows an included answer in the transcript under a link to its side, without the line the model read', async () => {
    const answer = 'Only /etc/letsencrypt/renewal-hooks/deploy/reload-nginx.sh reloads nginx.'
    serveConversation(PARENT, [
      { id: 1, role: 'user', content: 'Plan the migration in three steps.', createdAt: '2026-12-05T07:00:00Z' },
      { id: 2, role: 'assistant', content: 'Step one backs up the database.', createdAt: '2026-12-05T07:00:05Z' },
      { id: 3, role: 'user', content: `From side conversation “Find which certbot hook reloads nginx”:\n\n${answer}`,
        messageKind: 'side_answer', metadata: { sideId: 9306, title: 'Find which certbot hook reloads nginx', text: answer },
        createdAt: '2026-12-05T07:41:00Z' },
    ] as never)
    const component = await openChat(PARENT)

    await vi.waitFor(() => expect(component.find('[data-testid="included-link"]').exists()).toBe(true))
    expect(component.find('[data-testid="included-link"]').attributes('href')).toBe('/chat?conversation=9306')
    expect([words(component, '[data-testid="included-link"]'), words(component, '[data-message-id="3"] [data-testid="included-text"]')])
      .toEqual(['Included from side conversation “Find which certbot hook reloads nginx” (opens in a new tab)', answer])
    expect(transcript(component)).not.toContain('From side conversation')
  })
})

describe('Replying to an included side answer (JF-692)', () => {
  it('quotes it as the side\'s answer, never as the operator\'s message', async () => {
    const answer = 'Only /etc/letsencrypt/renewal-hooks/deploy/reload-nginx.sh reloads nginx.'
    serveConversation(PARENT, [
      { id: 1, role: 'user', content: 'Plan the migration in three steps.', createdAt: '2026-12-05T07:00:00Z' },
      { id: 2, role: 'assistant', content: 'Step one backs up the database.', createdAt: '2026-12-05T07:00:05Z' },
      { id: 3, role: 'user', content: `From side conversation “Find which certbot hook reloads nginx”:\n\n${answer}`,
        messageKind: 'side_answer', metadata: { sideId: 9306, title: 'Find which certbot hook reloads nginx', text: answer },
        createdAt: '2026-12-05T07:41:00Z' },
      { id: 4, role: 'assistant', content: 'So the deploy hook reloads it.', createdAt: '2026-12-05T07:41:05Z' },
    ] as never)
    const bodies = serveTurnStart(() => ({ status: 'started' }))
    const component = await openChat(PARENT)
    await vi.waitFor(() => expect(component.find('[data-message-id="3"]').exists()).toBe(true), { timeout: 3000 })

    await component.find('[data-message-id="3"] [data-testid="reply-message"]').trigger('click')
    expect(component.findAll('[data-testid="reply-quote"] div div').map(d => d.text()))
      .toEqual(['Replying to a side conversation\'s answer', answer])
    await send(component, 'Is that the only one?')

    await vi.waitFor(() => expect(bodies).toHaveLength(1))
    expect([bodies[0]!.message, bodies[0]!.quote]).toEqual(['Is that the only one?', { kind: 'side_answer', text: answer }])
  })
})

const TITLE = 'Find which certbot hook reloads nginx'
const ANSWER = 'Only /etc/letsencrypt/renewal-hooks/deploy/reload-nginx.sh reloads nginx.'
const FRAMED = `From side conversation “${TITLE}”:\n\n${ANSWER}`
const META = { sideId: 9306, title: TITLE, text: ANSWER }
const waiting = (id: number) => ({ id, text: FRAMED, attachmentNames: [], position: 1, paused: false,
  queuedAt: '2026-12-05T07:41:00Z', batch: null, fromChat: true, steer: null, steerRefusal: null,
  messageKind: 'side_answer', metadata: META })
const busyWith = (pending: object[], extra: object = {}) => ({ busy: true, queueSize: pending.length, stoppable: true,
  stopDropsQueue: false, pending, clears: 0, limit: 20, channel: 'web',
  running: { turn: 50, text: 'Summarize the incident.', attachmentNames: [], startedAt: '2026-12-05T07:40:00Z' }, ...extra })

describe('An included side answer waiting in the line (JF-692, M1-64)', () => {
  it('draws it as its saved row is drawn, the answer alone under a link to its side', async () => {
    registerEndpoint(`/api/conversations/${PARENT}/queue`, () => busyWith([waiting(61)]))
    const component = await openChat(PARENT)

    await vi.waitFor(() => expect(component.find('[data-testid="queued-message"]').exists()).toBe(true), { timeout: 3000 })
    const bubble = component.find('[data-testid="queued-message"]')
    expect(bubble.find('[data-testid="included-link"]').attributes('href')).toBe('/chat?conversation=9306')
    expect([words(component, '[data-testid="queued-message"] [data-testid="included-link"]'),
      words(component, '[data-testid="queued-message"] [data-testid="queued-bubble"]')])
      .toEqual([`Included from side conversation “${TITLE}” (opens in a new tab)`, ANSWER])
    expect(transcript(component)).not.toContain('From side conversation')
  })

  it('Regenerate on its reply has the server take the reply out and send it again, and it waits there under its label', async () => {
    serveConversation(PARENT, [
      { id: 1, role: 'user', content: 'Plan the migration in three steps.', createdAt: '2026-12-05T07:00:00Z' },
      { id: 2, role: 'assistant', content: 'Step one backs up the database.', createdAt: '2026-12-05T07:00:05Z' },
      { id: 3, role: 'user', content: FRAMED, messageKind: 'side_answer', metadata: META, createdAt: '2026-12-05T07:41:00Z' },
      { id: 4, role: 'assistant', content: 'So the deploy hook reloads it.', createdAt: '2026-12-05T07:41:05Z' },
    ] as never)
    let queue: object = { busy: false, queueSize: 0, stoppable: false, stopDropsQueue: false, pending: [], clears: 0,
      running: null, limit: 20, channel: 'web' }
    registerEndpoint(`/api/conversations/${PARENT}/queue`, () => queue)
    const writes: string[] = []
    registerEndpoint(`/api/conversations/${PARENT}/messages/4`, { method: 'DELETE', handler: () => {
      writes.push('DELETE 4')
      return { status: 'deleted' }
    } })
    registerEndpoint(`/api/conversations/${PARENT}/messages/3/requeue`, { method: 'POST', handler: () => {
      writes.push('requeue 3')
      queue = busyWith([waiting(62)])
      return { result: 'queued' }
    } })
    const bodies = serveTurnStart(() => ({ status: 'started' }))
    const component = await openChat(PARENT)
    await vi.waitFor(() => expect(component.find('[data-message-id="4"]').exists()).toBe(true), { timeout: 3000 })

    await component.find('[data-message-id="4"] button[title="Regenerate response"]').trigger('click')
    await vi.waitFor(() => expect(writes).toEqual(['requeue 3']))
    streamOn(PARENT).cue('queue')

    await vi.waitFor(() => expect(component.find('[data-testid="queued-message"] [data-testid="included-link"]').exists())
      .toBe(true), { timeout: 3000 })
    expect(words(component, '[data-testid="queued-message"] [data-testid="queued-bubble"]')).toBe(ANSWER)
    expect(component.find('[data-message-id="3"]').exists()).toBe(false)
    expect(component.find('[data-message-id="4"]').exists()).toBe(false)
    expect(bodies).toEqual([])
    expect(transcript(component)).not.toContain('From side conversation')
  })
})

// The server takes the side's mark back once no copy of its answer is left, and says so on the bus, which the page
// follows: no control of the page's own changes the Side list.
describe('An included side answer taken back out (JF-955)', () => {
  const INCLUDED: SideConversation = { id: 9306, title: TITLE, state: 'included', at: '2026-12-05T07:41:00Z', reason: null }
  const ANSWERED: SideConversation = { ...INCLUDED, state: 'answered', at: '2026-12-05T07:34:12Z' }
  const SUBJECT = 'From side conversation ‘Find which certbot…’'
  const TRANSCRIPT = [
    { id: 1, role: 'user', content: 'Plan the migration in three steps.', createdAt: '2026-12-05T07:00:00Z' },
    { id: 2, role: 'assistant', content: 'Step one backs up the database.', createdAt: '2026-12-05T07:00:05Z' },
    { id: 3, role: 'user', content: FRAMED, messageKind: 'side_answer', metadata: META, createdAt: '2026-12-05T07:41:00Z' },
    { id: 4, role: 'assistant', content: 'So the deploy hook reloads it.', createdAt: '2026-12-05T07:41:05Z' },
  ]
  let writes: string[]

  beforeEach(() => {
    writes = []
    sides = [INCLUDED]
  })

  /** Serves a write as the server does when it takes the answer's last copy out: the side is answered again. */
  function takesTheAnswerOut(method: 'DELETE' | 'POST', path: string, answer: object, then = () => {}) {
    registerEndpoint(path, {
      method,
      handler: () => {
        writes.push(`${method} ${path}`)
        then()
        sides = [ANSWERED]
        emitBus('conversation.sides', { conversationId: PARENT })
        return answer
      },
    })
  }

  /** Serves a write that leaves another copy of the answer: the side stays included, and the server says nothing. */
  function leavesACopy(method: 'DELETE', path: string, answer: object) {
    registerEndpoint(path, {
      method,
      handler: () => {
        writes.push(`${method} ${path}`)
        return answer
      },
    })
  }

  const include = (c: VueWrapper) => c.find('[data-testid="queue-side-9306"] [data-testid="queue-side-include"]')
  const press = async (c: VueWrapper, name: string) => {
    const found = c.findAll('button').find(b => b.attributes('aria-label') === name || b.text() === name)
    if (!found) throw new Error(`no button named ${name}`)
    await found.trigger('click')
  }

  async function openIncluded(): Promise<VueWrapper> {
    const component = await openChat(PARENT)
    await vi.waitFor(() => expect(sideItems(component)).toEqual(['9306 included']), { timeout: 3000 })
    expect(include(component).exists()).toBe(false)
    return component
  }

  async function expectOfferedAgain(component: VueWrapper) {
    await vi.waitFor(() => expect(sideItems(component)).toEqual(['9306 answered']))
    expect([include(component).attributes('aria-label'), include(component).attributes('aria-disabled')])
      .toEqual([`Include the answer of “${TITLE}”`, undefined])
  }

  it('Cancel of the waiting answer sends the cancel and shows its side answered, with Include offered again', async () => {
    let pending = [waiting(61)]
    registerEndpoint(`/api/conversations/${PARENT}/queue`, () => busyWith(pending))
    takesTheAnswerOut('DELETE', `/api/conversations/${PARENT}/queue/61`, { result: 'done' }, () => {
      pending = []
    })
    const component = await openIncluded()

    await press(component, `Cancel: ${SUBJECT}`)

    await expectOfferedAgain(component)
    expect(writes).toEqual([`DELETE /api/conversations/${PARENT}/queue/61`])
  })

  it('Clear all of the waiting answer shows its side answered, with Include offered again', async () => {
    let pending = [waiting(61)]
    registerEndpoint(`/api/conversations/${PARENT}/queue`, () => busyWith(pending))
    takesTheAnswerOut('DELETE', `/api/conversations/${PARENT}/queue`, { changed: 1 }, () => {
      pending = []
    })
    const component = await openIncluded()

    await press(component, 'Clear all')

    await expectOfferedAgain(component)
    expect(writes).toEqual([`DELETE /api/conversations/${PARENT}/queue`])
  })

  const stopped = { id: 91, text: FRAMED, attachmentNames: [], interruptedFor: null,
    interruptedAt: '2026-12-05T07:41:30Z', markerMessageId: null }

  it('Dismiss of the answer a stop listed as interrupted shows its side answered, with Include offered again', async () => {
    let interrupted = [stopped]
    registerEndpoint(`/api/conversations/${PARENT}/queue`, () => busyWith([], { interrupted }))
    takesTheAnswerOut('DELETE', `/api/conversations/${PARENT}/queue/interrupted/91`, { result: 'done' }, () => {
      interrupted = []
    })
    const component = await openIncluded()

    await press(component, `Dismiss: ${SUBJECT}`)

    await expectOfferedAgain(component)
    expect(writes).toEqual([`DELETE /api/conversations/${PARENT}/queue/interrupted/91`])
  })

  it('Clear of the Interrupted list holding the answer shows its side answered, with Include offered again', async () => {
    let interrupted = [stopped]
    registerEndpoint(`/api/conversations/${PARENT}/queue`, () => busyWith([], { interrupted }))
    takesTheAnswerOut('DELETE', `/api/conversations/${PARENT}/queue/interrupted`, { changed: 1 }, () => {
      interrupted = []
    })
    const component = await openIncluded()

    await press(component, 'Clear interrupted requests')

    await expectOfferedAgain(component)
    expect(writes).toEqual([`DELETE /api/conversations/${PARENT}/queue/interrupted`])
  })

  it('Run now, whose stop drops the answer as the oldest of 20 under Interrupted, shows its side answered, with '
    + 'Include offered again', async () => {
    const newer = Array.from({ length: 19 }, (_, i) => ({ ...stopped, id: 110 - i, text: `Check binding ${19 - i}`,
      interruptedAt: '2026-12-05T07:45:00Z' }))
    let pending = [{ ...waiting(62), text: 'Compare these two configs', messageKind: null, metadata: null }]
    let interrupted: InterruptedRequestView[] = [...newer, stopped]
    registerEndpoint(`/api/conversations/${PARENT}/queue`, () => busyWith(pending, { interrupted }))
    takesTheAnswerOut('POST', `/api/conversations/${PARENT}/queue/62/run`, { result: 'stopped' }, () => {
      pending = []
      interrupted = [{ ...stopped, id: 111, text: 'Summarize the incident.', interruptedFor: 'Compare these two configs',
        interruptedAt: '2026-12-05T08:00:00Z' }, ...newer]
    })
    const component = await openIncluded()

    await press(component, 'Run now: Compare these two configs')

    await expectOfferedAgain(component)
    expect(writes).toEqual([`POST /api/conversations/${PARENT}/queue/62/run`])
  })

  it('An Include whose waiting copy the server could not store still waits, then shows under its label with its side '
    + 'included', async () => {
    sides = [ANSWERED]
    const idle = { busy: false, queueSize: 0, stoppable: false, stopDropsQueue: false, pending: [], clears: 0,
      running: null, limit: 20, channel: 'web' }
    let queue: object = busyWith([])
    registerEndpoint(`/api/conversations/${PARENT}/queue`, () => queue)
    // The server queues it from memory all the same, and says the side is included.
    registerEndpoint(`/api/conversations/${PARENT}/sides/9306/include`, {
      method: 'POST',
      handler: () => {
        writes.push(`POST /api/conversations/${PARENT}/sides/9306/include`)
        queue = busyWith([waiting(61)])
        sides = [INCLUDED]
        emitBus('conversation.sides', { conversationId: PARENT })
        return { result: 'queued' }
      },
    })
    const component = await openChat(PARENT)
    await vi.waitFor(() => expect(sideItems(component)).toEqual(['9306 answered']), { timeout: 3000 })

    await include(component).trigger('click')
    await vi.waitFor(() => expect(sideItems(component)).toEqual(['9306 included']))
    streamOn(PARENT).cue('queue')
    await vi.waitFor(() => expect(component.find('[data-testid="queued-message"] [data-testid="included-link"]')
      .exists()).toBe(true))
    expect(include(component).exists()).toBe(false)

    // Its turn saves the row with the kind the request carried in memory.
    serveConversation(PARENT, TRANSCRIPT as never)
    queue = idle
    streamOn(PARENT).cue('rows')
    streamOn(PARENT).cue('queue')

    await vi.waitFor(() => expect(component.find('[data-message-id="3"] [data-testid="included-link"]').exists())
      .toBe(true))
    await vi.waitFor(() => expect(component.find('[data-testid="queued-message"]').exists()).toBe(false))
    expect([words(component, '[data-message-id="3"] [data-testid="included-link"]'),
      words(component, '[data-message-id="3"] [data-testid="included-text"]')])
      .toEqual([`Included from side conversation “${TITLE}” (opens in a new tab)`, ANSWER])
    expect(transcript(component)).not.toContain('From side conversation')
    expect(sideItems(component)).toEqual(['9306 included'])
    expect(include(component).exists()).toBe(false)
    expect(writes).toEqual([`POST /api/conversations/${PARENT}/sides/9306/include`])
  })

  it('Delete of the answer\'s row shows its side answered, with Include offered again', async () => {
    serveConversation(PARENT, TRANSCRIPT as never)
    takesTheAnswerOut('DELETE', `/api/conversations/${PARENT}/messages/3`, { status: 'deleted' })
    const component = await openIncluded()

    await component.find('[data-message-id="3"] button[title="Delete message"]').trigger('click')

    await expectOfferedAgain(component)
    expect(writes).toEqual([`DELETE /api/conversations/${PARENT}/messages/3`])
    expect(component.find('[data-message-id="3"]').exists()).toBe(false)
  })

  it('Delete of its reply leaves the side included, its answer still in the transcript', async () => {
    serveConversation(PARENT, TRANSCRIPT as never)
    leavesACopy('DELETE', `/api/conversations/${PARENT}/messages/4`, { status: 'deleted' })
    const component = await openIncluded()

    await component.find('[data-message-id="4"] button[title="Delete message"]').trigger('click')

    await vi.waitFor(() => expect(component.find('[data-message-id="4"]').exists()).toBe(false))
    expect(writes).toEqual([`DELETE /api/conversations/${PARENT}/messages/4`])
    expect(sideItems(component)).toEqual(['9306 included'])
    expect(include(component).exists()).toBe(false)
  })

  it('Regenerate of an earlier reply, which rewinds over the answer, shows its side answered and sends the earlier '
    + 'request again', async () => {
    serveConversation(PARENT, TRANSCRIPT as never)
    for (const id of [4, 2, 1]) leavesACopy('DELETE', `/api/conversations/${PARENT}/messages/${id}`, { status: 'deleted' })
    takesTheAnswerOut('DELETE', `/api/conversations/${PARENT}/messages/3`, { status: 'deleted' })
    const bodies = serveTurnStart(() => ({ status: 'started' }))
    const component = await openIncluded()

    await component.find('[data-message-id="2"] button[title="Regenerate response"]').trigger('click')

    await expectOfferedAgain(component)
    await vi.waitFor(() => expect(bodies).toHaveLength(1))
    expect(writes).toEqual([4, 3, 2, 1].map(id => `DELETE /api/conversations/${PARENT}/messages/${id}`))
    expect(bodies[0]!.message).toBe('Plan the migration in three steps.')
  })
})
