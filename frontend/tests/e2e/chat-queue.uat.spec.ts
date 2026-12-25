import type { BrowserContext, Page } from '@playwright/test'
import { test, expect } from './helpers'

/**
 * UAT-28 — Steer (JF-205) and UAT-29 — side conversations (JF-233, JF-692): the Queue panel's two ways for a request to
 * reach a running reply other than by waiting its turn, driven from the composer and the Queue panel as the operator
 * drives them.
 *
 * Every /api request is answered in the page, as UAT-27's are, so the spec reads nothing from the instance it runs
 * against, writes nothing to it and runs no model. A fake server here answers the reads, the turn's start and the
 * Queue's writes, and the conversation stream and /api/events are EventSources faked in the page, which the test feeds
 * what the server sends: a turn's frames, the stream's `queue` cue and the bus's `conversation.sides` event. What that
 * covers is the client half, from the Queue panel's controls to the saved rows the frames have the page read; the
 * server's half is QueueSteerTurnTest's, ApiSideConversationsTest's and ApiSideIncludeTest's.
 */

/** When the rows a conversation holds before the test begins were saved: an earlier year, so a time shows its date. */
const BEFORE = '2025-12-05T12:00:00Z'
const stamp = () => new Date().toISOString()

type Row = {
  id: number
  role: 'user' | 'assistant' | 'tool'
  content: string | null
  createdAt: string
  messageKind?: string
  metadata?: Record<string, unknown>
  toolCalls?: Array<{ id: string, type: 'function', function: { name: string, arguments: string } }>
  toolResults?: string
  roundText?: string
}

/** ConversationQueue.PendingView: a request waiting behind the running turn. */
type Waiting = {
  id: number
  text: string
  attachmentNames: string[]
  queuedAt: string
  paused: boolean
  batch: null
  fromChat: boolean
  steer: 'redirect' | 'ask' | null
  steerRefusal: null
  messageKind: string | null
  metadata: Record<string, unknown> | null
}

/** One row of GET /api/conversations/{id}/sides. */
type Side = {
  id: number
  title: string
  state: 'running' | 'answered' | 'included' | 'failed'
  at: string
  reason: string | null
}

/** What the fake server holds for one conversation. */
type Convo = {
  title: string
  rows: Row[]
  line: Waiting[]
  running: { turn: number, text: string, attachmentNames: string[], startedAt: string } | null
  /** ConversationQueue's `clears`: removals from the line that no turn of its own took, a Steer's take among them. */
  clears: number
  sides: Side[]
  sideOf?: { id: number, title: string, deleted: boolean }
  sideInheritedThrough?: number
}

const convo = (title: string, rows: Row[], extra: Partial<Convo> = {}): Convo => ({
  title, rows, line: [], running: null, clears: 0, sides: [], ...extra,
})
const user = (id: number, content: string, extra: Partial<Row> = {}): Row => ({
  id, role: 'user', content, createdAt: stamp(), ...extra,
})
const reply = (id: number, content: string): Row => ({ id, role: 'assistant', content, createdAt: stamp() })
const waiting = (id: number, text: string, extra: Partial<Waiting> = {}): Waiting => ({
  id, text, attachmentNames: [], queuedAt: stamp(), paused: false, batch: null, fromChat: true, steer: null,
  steerRefusal: null, messageKind: null, metadata: null, ...extra,
})

type Write = { method: string, path: string, body: unknown }

const MODELS = JSON.stringify([{ id: 'anthropic/claude-sonnet-5', name: 'Claude Sonnet 5', contextWindow: 200000 }])
const ANSWERS: Record<string, unknown> = {
  '/api/auth/status': { passwordSet: true },
  // useAuth signs the page in on any 200 from here.
  '/api/config': { entries: [
    { key: 'provider.openrouter.apiKey', value: '****', updatedAt: BEFORE },
    { key: 'provider.openrouter.baseUrl', value: 'https://openrouter.ai/api/v1', updatedAt: BEFORE },
    { key: 'provider.openrouter.models', value: MODELS, updatedAt: BEFORE },
  ] },
  // Unanswered, the "server isn't responding" banner moves every row of the page.
  '/api/status': { status: 'ok', application: 'JClaw', mode: 'dev', productName: 'JClaw', applicationVersion: '1.0.0' },
  '/api/agents': [{
    id: 1, name: 'main', modelProvider: 'openrouter', modelId: 'anthropic/claude-sonnet-5', enabled: true, isMain: true,
    providerConfigured: true, thinkingMode: null, compressionEnabled: false, acpAllowed: false, serviceAgent: false,
    createdAt: BEFORE, updatedAt: BEFORE,
  }],
  '/api/onboarding/tour-status': { maxStepReached: 12, totalSteps: 12, shouldAutoShow: false },
  '/api/router/status': { classifierAlert: null },
  '/api/system/upgrade': { upgradeAvailable: false },
  '/api/slash-commands': ['new', 'compact', 'help', 'model', 'stop', 'queue', 'btw', 'side']
    .map(name => ({ literal: `/${name}`, name, description: `The ${name} command` })),
}
const LISTY = new RegExp('/(notifications|elicitations|compactions|deleted-attachments|usage|subagent-runs|tools|'
  + 'skills|prompts|channels|bindings|tasks|memories|mcp-servers)(/|$)')

/** ApiConversationsController's row: the server leaves out `sideOf` and `sideInheritedThrough` off a side. */
const conversationRow = (id: number, c: Convo) => ({
  id, agentId: 1, agentName: 'main', channelType: 'web', peerId: null, createdAt: BEFORE, updatedAt: BEFORE,
  messageCount: c.rows.length, preview: c.title, starred: false, pinned: false, modelProviderOverride: null,
  modelIdOverride: null, thinkingModeOverride: null, compactionCount: 0, messageRowCount: c.rows.length,
  userPromptCount: c.rows.filter(m => m.role === 'user').length,
  ...(c.sideOf ? { sideOf: c.sideOf, sideInheritedThrough: c.sideInheritedThrough ?? null } : {}),
})

/** GET /messages as the server pages it: by offset, or after, before or up to the newest row; 200 rows, or up to 500. */
function messagePage(rows: Row[], query: URLSearchParams): Row[] {
  const limit = Math.min(Number(query.get('limit')) || 200, 500)
  const after = query.get('after')
  if (after != null) return rows.filter(m => m.id > Number(after)).slice(0, limit)
  const before = query.get('before')
  if (before != null || query.get('latest') === 'true') {
    const older = before == null ? rows : rows.filter(m => m.id < Number(before))
    return older.slice(Math.max(0, older.length - limit))
  }
  const offset = Number(query.get('offset')) || 0
  return rows.slice(offset, offset + limit)
}

/** ApiConversationsController.QueueStatusResponse. */
const queueAnswer = (c: Convo) => ({
  busy: c.running != null, queueSize: c.line.length, stoppable: c.running != null, stopDropsQueue: false,
  pending: c.line.map((w, i) => ({ ...w, position: i + 1 })), clears: c.clears, running: c.running, limit: 20,
  channel: 'web', timezone: 'UTC', alwaysInterrupt: false, answered: [], answeredClearsInMs: null, interrupted: [],
})

function readAnswer(convos: Map<number, Convo>, url: URL): unknown {
  const own = /^\/api\/conversations\/(\d+)(\/.+)?$/.exec(url.pathname)
  const c = own ? convos.get(Number(own[1])) : undefined
  if (own && c) {
    switch (own[2]) {
      case undefined: return conversationRow(Number(own[1]), c)
      case '/messages': return messagePage(c.rows, url.searchParams)
      case '/queue': return queueAnswer(c)
      case '/sides': return c.sides
      case '/btw': return { limit: 20, exchanges: [] }
      case '/background-work': return { asOf: BEFORE, ended: [], running: [] }
      // ConversationOutline with every prompt and no topic summarized: under its threshold, it docks nothing.
      case '/outline': return { rows: c.rows.length, timezone: 'UTC', topics: [], summarizing: false, unavailable: null,
        prompts: c.rows.flatMap((m, i) => (m.role === 'user'
          ? [{ id: m.id, row: i + 1, createdAt: m.createdAt, receivedAt: null, line: m.content, text: m.content, attachments: [] }]
          : [])) }
    }
  }
  if (url.pathname === '/api/conversations') return [...convos].map(([id, c]) => conversationRow(id, c))
  if (url.pathname in ANSWERS) return ANSWERS[url.pathname]
  return LISTY.test(url.pathname) ? [] : {}
}

/**
 * Answers every /api request `target` makes from `convos`, as the server would, and each write with what `onWrite`
 * returns for it, recording it in `writes`; a write it has no answer for gets a 404. On a context, it serves a tab the
 * page opens, whose EventSources are real: they are told to come back in an hour.
 */
async function serve(target: Page | BrowserContext, convos: Map<number, Convo>, writes: Write[],
  onWrite: (write: Write) => Promise<unknown>) {
  await target.route(url => url.pathname.startsWith('/api/'), async (route) => {
    const request = route.request()
    const url = new URL(request.url())
    if (url.pathname === '/api/events' || /^\/api\/conversations\/\d+\/stream$/.test(url.pathname)) {
      return route.fulfill({ status: 200, contentType: 'text/event-stream', body: 'retry: 3600000\n\n' })
    }
    if (request.method() === 'GET') return route.fulfill({ json: readAnswer(convos, url) })
    const write = { method: request.method(), path: url.pathname, body: request.postDataJSON() as unknown }
    writes.push(write)
    const answer = await onWrite(write)
    return answer === undefined
      ? route.fulfill({ status: 404, json: { code: 'not_found', message: `No answer here for ${write.method} ${write.path}.` } })
      : route.fulfill({ json: answer })
  })
}

type Streams = {
  /** Resolves once the page holds the conversation's stream open. */
  opened: (conversationId: number) => Promise<void>
  /** Turn frames on the conversation's stream, each numbered as the server numbers them, once the stream is open. */
  frames: (conversationId: number, ...frames: object[]) => Promise<void>
  /** A cue on the conversation's stream: it carries no id, so the browser hands it the last frame's. */
  cue: (conversationId: number, type: 'queue' | 'rows') => Promise<void>
  /** One NotificationBus event on the page's /api/events. */
  event: (type: string, data: Record<string, unknown>) => Promise<void>
}

type StreamHub = { open: (path: string) => boolean, send: (path: string, data: unknown, numbered: boolean) => void }

/**
 * Replaces, before the page's scripts run, every EventSource the page opens with one that stays open and receives what
 * the test sends it. A conversation stream asked for `caughtUp=true` hears the server's `caught_up` as it opens: no
 * turn was in progress to replay.
 */
async function fakeStreams(page: Page): Promise<Streams> {
  await page.addInitScript(() => {
    type Source = {
      url: URL
      readyState: number
      lastId: string
      onopen: ((e: Event) => void) | null
      onmessage: ((e: MessageEvent) => void) | null
      onerror: ((e: Event) => void) | null
      close: () => void
    }
    const sources = new Set<Source>()
    let nextId = 1
    const deliver = (s: Source, data: unknown, id: string) =>
      s.onmessage?.(new MessageEvent('message', { data: JSON.stringify(data), lastEventId: id }))
    function HeldEventSource(url: string | URL) {
      const s: Source = {
        url: new URL(String(url), location.href), readyState: 0, lastId: '',
        onopen: null, onmessage: null, onerror: null,
        close: () => {
          s.readyState = 2
          sources.delete(s)
        },
      }
      sources.add(s)
      setTimeout(() => {
        if (s.readyState === 2) return
        s.readyState = 1
        s.onopen?.(new Event('open'))
        if (s.url.searchParams.get('caughtUp') === 'true') deliver(s, { type: 'caught_up' }, '')
      }, 0)
      return s
    }
    window.EventSource = HeldEventSource as unknown as typeof EventSource
    const hub: StreamHub = {
      open: path => [...sources].some(s => s.readyState === 1 && s.url.pathname === path),
      send: (path, data, numbered) => {
        const id = numbered ? String(nextId++) : null
        for (const s of sources) {
          if (s.readyState !== 1 || s.url.pathname !== path) continue
          if (id) s.lastId = id
          deliver(s, data, id ?? s.lastId)
        }
      },
    }
    ;(window as unknown as { e2eStreams: StreamHub }).e2eStreams = hub
  })
  const path = (id: number) => `/api/conversations/${id}/stream`
  const send = (to: string, data: object, numbered: boolean) => page.evaluate(({ to, data, numbered }) =>
    (window as unknown as { e2eStreams: StreamHub }).e2eStreams.send(to, data, numbered), { to, data, numbered })
  const opened = async (id: number) => {
    await page.waitForFunction(p => (window as unknown as { e2eStreams: StreamHub }).e2eStreams.open(p), path(id))
  }
  return {
    opened,
    frames: async (id, ...frames) => {
      await opened(id)
      for (const frame of frames) await send(path(id), frame, true)
    },
    cue: (id, type) => send(path(id), { type }, false),
    event: (type, data) => send('/api/events', { type, data }, false),
  }
}

/** Opens the conversation at 1440, where the Activity rail docks beside it, once its stream is up. */
async function openChat(page: Page, streams: Streams, id: number) {
  await page.setViewportSize({ width: 1440, height: 900 })
  // No star nudge over the rail's header.
  await page.addInitScript(() => localStorage.setItem('jclaw-star-nudge-seen', '1'))
  await page.goto(`/chat?conversation=${id}`)
  await expect(transcript(page)).toBeVisible()
  await streams.opened(id)
}

/**
 * Sends from the composer by its button, since Enter could pick an entry of the "/" list a command opens, and returns
 * once the server has answered the send.
 */
async function send(page: Page, text: string) {
  await page.locator('#chat-message-input').fill(text)
  const answered = page.waitForResponse(r => new URL(r.url()).pathname === '/api/chat/turn')
  await page.getByRole('button', { name: 'Send' }).click()
  await answered
}

const transcript = (page: Page) => page.getByTestId('chat-messages-scroll')
const rail = (page: Page) => page.locator('#chat-rail-panel')

/** The saved rows the transcript shows, by id, top to bottom. */
async function rowIds(page: Page): Promise<number[]> {
  const ids = await transcript(page).locator('[data-message-id]')
    .evaluateAll(els => els.map(el => Number(el.getAttribute('data-message-id'))))
  return [...new Set(ids)]
}

const writeLines = (writes: Write[]) => writes.map(w => `${w.method} ${w.path}`)

test.describe('UAT-28 Steer a waiting request into the running reply (JF-205)', () => {
  // A route handler sends a cue through page.evaluate, which can still be in flight as the page closes.
  test.afterEach(({ page }) => page.unrouteAll({ behavior: 'ignoreErrors' }))

  const ID = 999_205_001
  const TURN = 9
  const TASK = 'Check the three configs, then summarize them.'
  const WORDS = 'Only the staging config, skip production.'
  const ROUND_TEXT = 'Reading the configs.'
  const REPLY = 'Staging is fine: every value matches production\'s template.'
  // A tool that outlasts the operator's typing: the round's results come only when it ends.
  const CALL = { id: 'call_cat', name: 'exec', icon: 'terminal', arguments: '{"command":"sleep 45 && cat staging.conf"}' }
  // ConversationQueue.ASK_FRAMING: what an Ask's row holds, and the model reads.
  const ASKED = 'The operator asked this while you were working. Answer it, then carry on with the task you were doing '
    + `from where you left off, without restarting, changing or dropping it.\n\nQuestion: ${WORDS}`

  const FORMS = [
    { form: 'redirect', name: 'a Redirect', kind: 'steer_redirect', saved: WORDS, label: 'Redirected the reply' },
    { form: 'ask', name: 'an Ask', kind: 'steer_ask', saved: ASKED, label: 'Asked during the reply' },
  ] as const

  for (const steer of FORMS) {
    test(`a message queued during a long reply, steered as ${steer.name}, joins it labeled "${steer.label}" in the operator's words, and the reply carries on in the same turn`, async ({ page }) => {
      const c = convo('Check the configs', [
        { id: 1, role: 'user', content: 'Which configs does the deploy read?', createdAt: BEFORE },
        { id: 2, role: 'assistant', content: 'Three: staging, production and the shared defaults.', createdAt: BEFORE },
      ])
      const convos = new Map([[ID, c]])
      const writes: Write[] = []
      const streams = await fakeStreams(page)
      await serve(page, convos, writes, async ({ path, body }) => {
        if (path === '/api/chat/turn') {
          const { message } = body as { message: string }
          if (c.running == null) {
            c.rows.push(user(3, message))
            c.running = { turn: TURN, text: message, attachmentNames: [], startedAt: stamp() }
            await streams.cue(ID, 'queue')
            return { status: 'started', conversationId: ID }
          }
          c.line.push(waiting(61, message))
          await streams.cue(ID, 'queue')
          return { status: 'queued', conversationId: ID, position: c.line.length }
        }
        if (path === `/api/conversations/${ID}/queue/61/steer`) {
          const { form } = body as { form: 'redirect' | 'ask' }
          c.line = c.line.map(w => (w.id === 61 ? { ...w, steer: form } : w))
          await streams.cue(ID, 'queue')
          return { result: 'steered' }
        }
        return undefined
      })

      await openChat(page, streams, ID)
      await send(page, TASK)
      await streams.frames(ID,
        { type: 'init', conversationId: ID, startedAt: c.running!.startedAt, turn: TURN, messageId: 3 },
        { type: 'token', content: ROUND_TEXT },
        { type: 'status', content: JSON.stringify({ toolStart: CALL }) })
      await expect(page.getByTestId('stream-progress')).toBeVisible()

      await send(page, WORDS)
      const item = rail(page).locator('[data-item-id="61"]')
      await expect(item.getByTestId('queue-item-text')).toHaveText(WORDS)
      await expect(page.getByTestId('queued-message')).toHaveCount(1)
      await item.getByTestId('queue-item-steer').click()
      await expect(page.getByTestId('queue-steer-menu')).toBeVisible()
      await page.getByTestId(`queue-steer-${steer.form}`).click()
      await expect(item.getByTestId('queue-item-note'))
        .toHaveText(`Steered as ${steer.name}: it joins before the reply’s next model call.`)
      expect(writes.at(-1))
        .toEqual({ method: 'POST', path: `/api/conversations/${ID}/queue/61/steer`, body: { form: steer.form, turn: TURN } })

      // The tool ends, its round is saved, and the request joins as a USER row after the round's tool rows, ahead of
      // the turn's next model call: the take leaves the line and counts as a clear, and the turn tells its watchers.
      c.rows.push(
        { id: 4, role: 'assistant', content: null, createdAt: stamp(), roundText: ROUND_TEXT,
          toolCalls: [{ id: CALL.id, type: 'function', function: { name: CALL.name, arguments: CALL.arguments } }] },
        { id: 5, role: 'tool', content: 'ok', createdAt: stamp(), toolResults: CALL.id },
        user(6, steer.saved, { messageKind: steer.kind, metadata: { text: WORDS } }))
      c.line = []
      c.clears++
      await streams.frames(ID,
        { type: 'status', content: JSON.stringify({ toolEnd: { id: CALL.id, resultText: 'ok' } }) },
        { type: 'tool_call', ...CALL, resultText: 'ok' },
        { type: 'status', content: '{"steered":1}' })
      await streams.cue(ID, 'queue')

      const steered = transcript(page).locator('[data-message-id="6"]')
      await expect(steered.getByTestId('steered-label')).toHaveText(steer.label)
      await expect(steered.getByTestId('steered-text')).toHaveText(WORDS)
      await expect(item).toHaveCount(0)
      await expect(page.getByTestId('queued-message')).toHaveCount(0)
      await expect(transcript(page).getByText(ROUND_TEXT, { exact: true })).toHaveCount(1)

      // The same turn's next model call answers, below the steered row, and the turn ends on it.
      await streams.frames(ID, { type: 'token', content: REPLY })
      await expect(transcript(page).locator('.prose-chat').last()).toHaveText(REPLY)
      await expect(page.getByTestId('stream-progress')).toBeVisible()
      c.rows.push(reply(7, REPLY))
      c.running = null
      await streams.frames(ID, { type: 'complete', content: REPLY })
      await streams.cue(ID, 'queue')

      await expect(transcript(page).locator('[data-message-id="7"] .prose-chat')).toHaveText(REPLY)
      await expect(page.getByTestId('stream-progress')).toHaveCount(0)
      expect(await rowIds(page)).toEqual([1, 2, 3, 4, 6, 7])
      await expect(steered.getByTestId('steered-label')).toHaveText(steer.label)
      await expect(steered.getByTestId('steered-text')).toHaveText(WORDS)
      expect(writeLines(writes))
        .toEqual(['POST /api/chat/turn', 'POST /api/chat/turn', `POST /api/conversations/${ID}/queue/61/steer`])
    })
  }
})

test.describe('UAT-29 Side conversations in the Queue\'s Side list (JF-233, JF-692)', () => {
  test.afterEach(({ page }) => page.unrouteAll({ behavior: 'ignoreErrors' }))

  const PARENT = 999_233_001
  const SIDE = 999_233_002
  const TURN = 20
  const PARENT_TITLE = 'Plan the migration'
  const TASK = 'Now write step two.'
  const PROMPT = 'Find which certbot hook reloads nginx on this host'
  const ANSWER = 'Only the deploy hook reload-nginx.sh reloads nginx.'
  const STEP_TWO = 'Step two restores the backup onto the new host.'
  // SideConversations.STARTED: what the server answers a /side that started.
  const STARTED = 'Started a side conversation. It runs beside this one, and the Side list in the Queue panel opens it.'
  // M1-64: the link an included answer shows under, in the line and in the transcript alike.
  const INCLUDED_LABEL = `Included from side conversation “${PROMPT}” (opens in a new tab)`

  const parentRows = (): Row[] => [
    { id: 1, role: 'user', content: 'Plan the migration in three steps.', createdAt: BEFORE },
    { id: 2, role: 'assistant', content: 'Step one backs up the database.', createdAt: BEFORE },
  ]
  // The side copies the parent's saved rows, then holds its own prompt and the answer its first turn wrote.
  const sideConvo = (): Convo => convo(PROMPT, [
    { id: 40, role: 'user', content: 'Plan the migration in three steps.', createdAt: BEFORE },
    { id: 41, role: 'assistant', content: 'Step one backs up the database.', createdAt: BEFORE },
    { id: 42, role: 'user', content: PROMPT, createdAt: stamp() },
    { id: 43, role: 'assistant', content: ANSWER, createdAt: stamp() },
  ], { sideOf: { id: PARENT, title: PARENT_TITLE, deleted: false }, sideInheritedThrough: 41 })

  /** Starts the parent's reply from the composer, and streams the reply's first words. */
  async function startReply(page: Page, streams: Streams, c: Convo) {
    await send(page, TASK)
    await streams.frames(PARENT,
      { type: 'init', conversationId: PARENT, startedAt: c.running!.startedAt, turn: TURN, messageId: 3 },
      { type: 'token', content: 'Step two restores' })
    await expect(page.getByTestId('stream-progress')).toBeVisible()
  }

  /** The turn's start for the reply `startReply` sends, and the parent's row for its request. */
  async function startTurn(c: Convo, streams: Streams, message: string) {
    c.rows.push(user(3, message))
    c.running = { turn: TURN, text: message, attachmentNames: [], startedAt: stamp() }
    await streams.cue(PARENT, 'queue')
    return { status: 'started', conversationId: PARENT }
  }

  const sideRow = (page: Page) => rail(page).locator(`[data-side-id="${SIDE}"]`)

  test('/side starts a side conversation beside the running reply: the Side list shows it running, the transcript and the reply are untouched, and it opens in a new tab', async ({ page, context }) => {
    const c = convo(PARENT_TITLE, parentRows())
    const convos = new Map([[PARENT, c]])
    const writes: Write[] = []
    const streams = await fakeStreams(page)
    const onWrite = async ({ path, body }: Write) => {
      if (path !== '/api/chat/turn') return undefined
      const { message } = body as { message: string }
      if (message !== `/side ${PROMPT}`) return await startTurn(c, streams, message)
      convos.set(SIDE, sideConvo())
      c.sides = [{ id: SIDE, title: PROMPT, state: 'running', at: stamp(), reason: null }]
      await streams.event('conversation.sides', { conversationId: PARENT })
      return { status: 'command', conversationId: PARENT, content: STARTED, saved: false,
        side: { id: SIDE, title: PROMPT, running: true } }
    }
    await serve(page, convos, writes, onWrite)
    // The new tab the Side list opens, whose requests no page route of this tab sees.
    await serve(context, convos, writes, onWrite)
    await context.route(url => url.hostname.endsWith('github.com'),
      route => route.fulfill({ json: { stargazers_count: 0 } }))

    await openChat(page, streams, PARENT)
    await startReply(page, streams, c)
    await send(page, `/side ${PROMPT}`)

    await expect(sideRow(page)).toHaveAttribute('data-state', 'running')
    await expect(rail(page).locator('[data-side-id]')).toHaveCount(1)
    await expect(rail(page).getByTestId('queue-side-toggle')).toHaveText('Side 1')
    const link = sideRow(page).getByTestId('queue-side-link')
    await expect(link).toHaveText(`${PROMPT} (opens in a new tab)`)
    await expect(link).toHaveAttribute('href', `/chat?conversation=${SIDE}`)
    const include = sideRow(page).getByTestId('queue-side-include')
    await expect(include).toHaveAttribute('aria-disabled', 'true')
    await expect(include).toHaveAttribute('aria-description', 'Unavailable: waiting for its answer')
    await expect(page.locator('#chat-message-input')).toHaveValue('')
    expect(writes.map(w => w.body)).toEqual([
      { agentId: 1, conversationId: PARENT, message: TASK, attachments: [] },
      { agentId: 1, conversationId: PARENT, message: `/side ${PROMPT}` },
    ])

    // The reply the side started beside runs on to its end, and the parent holds none of the side's rows.
    await streams.frames(PARENT, { type: 'token', content: STEP_TWO.slice('Step two restores'.length) })
    c.rows.push(reply(4, STEP_TWO))
    c.running = null
    await streams.frames(PARENT, { type: 'complete', content: STEP_TWO })
    await streams.cue(PARENT, 'queue')
    await expect(transcript(page).locator('[data-message-id="4"] .prose-chat')).toHaveText(STEP_TWO)
    await expect(page.getByTestId('stream-progress')).toHaveCount(0)
    expect(await rowIds(page)).toEqual([1, 2, 3, 4])

    const opened = context.waitForEvent('page')
    await link.click()
    const tab = await opened
    await expect(tab.getByTestId('side-conversation-banner').locator('span').first())
      .toHaveText(`Side conversation of “${PARENT_TITLE}”`)
    expect(new URL(tab.url()).search).toBe(`?conversation=${SIDE}`)
    await expect(tab.getByTestId('side-conversation-back')).toHaveAttribute('href', `/chat?conversation=${PARENT}`)
    await tab.close()
    expect(writeLines(writes)).toEqual(['POST /api/chat/turn', 'POST /api/chat/turn'])
  })

  test('Include queues an answered side\'s answer in the Queued subpanel, and it runs in its turn under a link to its side', async ({ page }) => {
    const c = convo(PARENT_TITLE, parentRows(), {
      sides: [{ id: SIDE, title: PROMPT, state: 'running', at: stamp(), reason: null }],
    })
    const convos = new Map([[PARENT, c], [SIDE, sideConvo()]])
    const writes: Write[] = []
    const streams = await fakeStreams(page)
    // SideConversations.INCLUDED_FRAME: what the request holds, and the model reads.
    const framed = `From side conversation “${PROMPT}”:\n\n${ANSWER}`
    const included = { sideId: SIDE, title: PROMPT, text: ANSWER }
    await serve(page, convos, writes, async ({ path, body }) => {
      if (path === '/api/chat/turn') return await startTurn(c, streams, (body as { message: string }).message)
      if (path === `/api/conversations/${PARENT}/sides/${SIDE}/include`) {
        c.line.push(waiting(71, framed, { messageKind: 'side_answer', metadata: included }))
        c.sides = [{ ...c.sides[0]!, state: 'included', at: '2025-12-05T12:01:00Z' }]
        await streams.cue(PARENT, 'queue')
        await streams.event('conversation.sides', { conversationId: PARENT })
        return { result: 'queued' }
      }
      return undefined
    })

    await openChat(page, streams, PARENT)
    await expect(sideRow(page)).toHaveAttribute('data-state', 'running')
    await startReply(page, streams, c)

    // The side's first turn ends.
    c.sides = [{ ...c.sides[0]!, state: 'answered', at: BEFORE }]
    await streams.event('conversation.sides', { conversationId: PARENT })
    await expect(sideRow(page)).toHaveAttribute('data-state', 'answered')
    await expect(sideRow(page).getByTestId('queue-side-state')).toHaveText('Answered · 5 Dec 2025')

    await sideRow(page).getByTestId('queue-side-include').click()
    await expect(sideRow(page)).toHaveAttribute('data-state', 'included')
    await expect(sideRow(page).getByTestId('queue-side-state')).toHaveText('Included · 5 Dec 2025')
    await expect(sideRow(page).getByTestId('queue-side-include')).toHaveCount(0)
    const item = rail(page).locator('[data-item-id="71"]')
    await expect(item.getByTestId('queue-item-text')).toHaveText(`From side conversation “${PROMPT}”`)
    const bubble = page.getByTestId('queued-message')
    await expect(bubble.getByTestId('included-link')).toHaveText(INCLUDED_LABEL)
    await expect(bubble.getByTestId('included-link')).toHaveAttribute('href', `/chat?conversation=${SIDE}`)
    await expect(bubble.getByTestId('queued-bubble')).toHaveText(ANSWER)

    // The running reply ends, and the line's next request, the included answer, runs as the turn after it.
    c.rows.push(reply(4, STEP_TWO), user(5, framed, { messageKind: 'side_answer', metadata: included }))
    c.line = []
    c.running = { turn: TURN + 1, text: framed, attachmentNames: [], startedAt: stamp() }
    await streams.frames(PARENT, { type: 'complete', content: STEP_TWO })
    await streams.cue(PARENT, 'queue')
    await streams.frames(PARENT,
      { type: 'init', conversationId: PARENT, startedAt: c.running.startedAt, turn: TURN + 1, messageId: 5 })
    const answered = transcript(page).locator('[data-message-id="5"]')
    await expect(answered.getByTestId('included-link')).toHaveText(INCLUDED_LABEL)
    await expect(answered.getByTestId('included-link')).toHaveAttribute('href', `/chat?conversation=${SIDE}`)
    await expect(answered.getByTestId('included-text')).toHaveText(ANSWER)
    await expect(bubble).toHaveCount(0)
    await expect(item).toHaveCount(0)

    const SO = 'So the deploy hook reloads nginx, and step two needs no change for it.'
    await streams.frames(PARENT, { type: 'token', content: SO })
    c.rows.push(reply(6, SO))
    c.running = null
    await streams.frames(PARENT, { type: 'complete', content: SO })
    await streams.cue(PARENT, 'queue')
    await expect(transcript(page).locator('[data-message-id="6"] .prose-chat')).toHaveText(SO)
    await expect(page.getByTestId('stream-progress')).toHaveCount(0)
    expect(await rowIds(page)).toEqual([1, 2, 3, 4, 5, 6])
    await expect(transcript(page).locator('[data-message-id="4"] .prose-chat')).toHaveText(STEP_TWO)
    expect(writeLines(writes))
      .toEqual(['POST /api/chat/turn', `POST /api/conversations/${PARENT}/sides/${SIDE}/include`])
  })
})
