import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mockNuxtImport, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { createFetchError } from 'ofetch'
import { setResponseStatus } from 'h3'
import { effectScope, nextTick, ref, watch, type EffectScope } from 'vue'
import { includeFailure, sidePromptOf, sideMoveFailure, useChatSides, type SideConversation } from '~/composables/useChatSides'

/**
 * JF-233: the open conversation's side conversations for the Queue's Side subpanel, read from the server and kept up
 * as the bus says they changed, and a `/side` sent from Chat, which never enters the transcript.
 */

const bus = vi.hoisted(() => ({
  handlers: [] as Array<{ type: string, handler: (data: unknown, type: string) => void }>,
  opens: [] as Array<() => void>,
}))
vi.mock('~/composables/useEventBus', () => ({
  useEventBus: () => {
    const on = (type: string, handler: (data: unknown, type: string) => void) => {
      bus.handlers.push({ type, handler })
    }
    return { on, off: () => {}, onEvent: on, onOpen: (handler: () => void) => bus.opens.push(handler) }
  },
}))
function emitBus(type: string, data: unknown) {
  for (const entry of bus.handlers) {
    if (entry.type === type) entry.handler(data, type)
  }
}

// A read of one of these conversations' sides gets no response at all, as when JClaw is down.
const unreachable = vi.hoisted(() => new Set<string>())
mockNuxtImport('$fetch', () => (url: string, opts?: Record<string, unknown>) => unreachable.has(url)
  ? Promise.reject(createFetchError({ request: url, options: opts ?? {}, error: new TypeError('fetch failed') } as never))
  : (globalThis.$fetch as unknown as (u: string, o?: Record<string, unknown>) => Promise<unknown>)(url, opts))

const NBSP = String.fromCharCode(0xA0)
const PARENT = 2330
const OTHER = 2331
const STARTED = 'Started a side conversation. It runs beside this one, and the Side list in the Queue panel opens it.'

const side = (id: number, state: SideConversation['state'] = 'answered', reason: string | null = null): SideConversation =>
  ({ id, title: `Side ${id}`, state, at: '2026-12-05T07:34:12Z', reason })

/** What GET /api/conversations/{id}/sides answers for each conversation, and how often each was read. */
let listed: Map<number, SideConversation[]>
let reads: Map<number, number>
/** Each POST /api/chat/turn body, and what the next one answers. */
let bodies: Array<Record<string, unknown>>
let turnAnswer: (body: Record<string, unknown>) => object | Promise<object>

function serveSides(id: number) {
  registerEndpoint(`/api/conversations/${id}/sides`, () => {
    reads.set(id, (reads.get(id) ?? 0) + 1)
    return structuredClone(listed.get(id) ?? [])
  })
}

const scopes: EffectScope[] = []

/** Lets a read or a post the routes answer come back: they take more than a microtask to. */
async function settle() {
  for (let i = 0; i < 5; i++) {
    await new Promise(resolve => setTimeout(resolve, 10))
    await flushPromises()
  }
}

beforeEach(() => {
  bus.handlers.length = 0
  bus.opens.length = 0
  unreachable.clear()
  listed = new Map()
  reads = new Map()
  bodies = []
  turnAnswer = () => ({ status: 'command', conversationId: PARENT, content: STARTED, saved: false })
  serveSides(PARENT)
  serveSides(OTHER)
  registerEndpoint('/api/chat/turn', {
    method: 'POST',
    handler: async (event) => {
      const { readBody } = await import('h3')
      const body = await readBody<Record<string, unknown>>(event)
      bodies.push(body)
      return turnAnswer(body)
    },
  })
})

afterEach(() => {
  for (const scope of scopes.splice(0)) scope.stop()
  vi.restoreAllMocks()
})

async function setup({ conversation = PARENT as number | null, agent = 1 as number | null, web = true } = {}) {
  const selectedConvoId = ref<number | null>(conversation)
  const selectedAgentId = ref<number | null>(agent)
  const startsSides = ref(web)
  const scope = effectScope()
  scopes.push(scope)
  const sides = scope.run(() => useChatSides({ selectedConvoId, selectedAgentId, startsSides }))!
  await settle()
  return { selectedConvoId, selectedAgentId, startsSides, sides }
}

describe('sidePromptOf', () => {
  it.each([
    ['/side Check every binding', 'Check every binding'],
    ['  /side   Check every binding  ', 'Check every binding'],
    ['/SIDE check it', 'check it'],
    ['/side@jclaw_bot Check it', 'Check it'],
    ['/side Check these:\nfirst the tokens', 'Check these:\nfirst the tokens'],
  ])('reads the prompt of %j', (text, prompt) => {
    expect(sidePromptOf(text)).toBe(prompt)
  })

  it.each([
    ['/side'],
    ['/side   '],
    ['/sidebar Check it'],
    ['please /side Check it'],
    ['/btw Check it'],
  ])('reads no prompt in %j', (text) => {
    expect(sidePromptOf(text)).toBeNull()
  })
})

describe('useChatSides', () => {
  it('lists the open conversation\'s sides as the server reads them, and another conversation\'s once it opens', async () => {
    listed.set(PARENT, [side(9311, 'running'), side(9306)])
    listed.set(OTHER, [side(9400, 'failed', 'It ended without a reply.')])
    const t = await setup()

    expect(t.sides.sides.value).toEqual([side(9311, 'running'), side(9306)])

    t.selectedConvoId.value = OTHER
    await nextTick()
    expect(t.sides.sides.value).toEqual([])
    await settle()

    expect(t.sides.sides.value).toEqual([side(9400, 'failed', 'It ended without a reply.')])
    expect(t.sides.arrivals.value).toBe(0)
  })

  it('keeps the sides shown when a read fails: an unread list is not an empty one', async () => {
    listed.set(PARENT, [side(9306)])
    const t = await setup()
    unreachable.add(`/api/conversations/${PARENT}/sides`)

    emitBus('conversation.sides', { conversationId: PARENT })
    await settle()

    expect(t.sides.sides.value).toEqual([side(9306)])
  })

  it('reads again on a conversation.sides event for the open conversation only', async () => {
    listed.set(PARENT, [side(9306)])
    const t = await setup()
    expect(reads.get(PARENT)).toBe(1)

    emitBus('conversation.sides', { conversationId: OTHER })
    await settle()
    expect(reads.get(PARENT)).toBe(1)

    listed.set(PARENT, [side(9311, 'running'), side(9306)])
    emitBus('conversation.sides', { conversationId: PARENT })
    await settle()

    expect(reads.get(PARENT)).toBe(2)
    expect(t.sides.sides.value).toEqual([side(9311, 'running'), side(9306)])
    expect(t.sides.arrivals.value).toBe(1)
  })

  it('reads again when a listed side\'s busy state changes, as its later turns publish nothing to the parent', async () => {
    listed.set(PARENT, [side(9311, 'running')])
    const t = await setup()

    emitBus('conversation.busy', { conversationId: 9999, busy: false })
    emitBus('conversation.busy', { conversationId: PARENT, busy: false })
    await settle()
    expect(reads.get(PARENT)).toBe(1)

    listed.set(PARENT, [side(9311)])
    emitBus('conversation.busy', { conversationId: 9311, busy: false })
    await settle()

    expect(reads.get(PARENT)).toBe(2)
    expect(t.sides.sides.value).toEqual([side(9311)])
    expect(t.sides.arrivals.value).toBe(0)
  })

  it('reads again when the bus reconnects, since it replays nothing published while it was down', async () => {
    const t = await setup()
    listed.set(PARENT, [side(9306)])

    for (const open of bus.opens) open()
    await settle()

    expect(reads.get(PARENT)).toBe(2)
    expect(t.sides.sides.value).toEqual([side(9306)])
  })

  it('takes a /side, posts it as the command with a plain space, and reveals and announces the side it started', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    try {
      const t = await setup()
      turnAnswer = () => {
        listed.set(PARENT, [side(9311, 'running')])
        return { status: 'command', conversationId: PARENT, content: STARTED, saved: false,
          side: { id: 9311, title: 'Side 9311', running: true } }
      }

      // A no-break space (Option+Space), which the server would not split the command on.
      expect(t.sides.startSide(`/side${NBSP}Check every binding  `)).toBe(true)
      await settle()

      expect(bodies).toEqual([{ agentId: 1, conversationId: PARENT, message: '/side Check every binding' }])
      expect(t.sides.revealId.value).toBe(9311)
      expect(t.sides.sides.value).toEqual([side(9311, 'running')])
      expect(t.sides.note.value).toBeNull()
      expect(t.sides.arrivals.value).toBe(0)
      expect(t.sides.outcomes.value).toBe(1)
      await vi.advanceTimersByTimeAsync(100)
      expect(t.sides.announcement.value).toBe('Side conversation started: Side 9311')
      await vi.advanceTimersByTimeAsync(4000)
      expect(t.sides.announcement.value).toBeNull()

      t.sides.revealed()
      expect(t.sides.revealId.value).toBeNull()
    }
    finally {
      vi.useRealTimers()
    }
  })

  it.each([
    ['a bare /side, which the server explains', '/side', {}],
    ['a message that is no /side', 'Check every binding', {}],
    ['a /side in a New conversation, which the server answers', '/side Check it', { conversation: null }],
    ['a /side with no agent picked', '/side Check it', { agent: null }],
    ['a /side in a channel\'s conversation, which the server refuses', '/side Check it', { web: false }],
  ])('leaves %s to the transcript and posts nothing', async (_, text, options) => {
    const t = await setup(options)

    expect(t.sides.startSide(text)).toBe(false)
    await settle()

    expect(bodies).toEqual([])
    expect(t.sides.note.value).toBeNull()
    expect(t.sides.outcomes.value).toBe(0)
  })

  it('says under the Side heading why a /side started nothing when the server refuses it', async () => {
    const t = await setup()
    const gone = 'This conversation was deleted, so no side conversation started.'
    turnAnswer = () => ({ status: 'command', conversationId: PARENT, content: gone, saved: false })

    expect(t.sides.startSide('/side Check it')).toBe(true)
    await settle()

    expect(t.sides.note.value).toBe(gone)
    expect(t.sides.revealId.value).toBeNull()
    expect(t.sides.sides.value).toEqual([])
    expect(t.sides.outcomes.value).toBe(1)
  })

  it('lists a side saved but not started as failed, with no note repeating its reason, and announces the server\'s answer', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    try {
      const t = await setup()
      const notStarted = 'The side conversation was saved, but its first turn could not start. Open it from the Side list to send the prompt again.'
      const couldNotStart = 'Its first turn could not start. Open it to send the prompt again.'
      turnAnswer = () => {
        listed.set(PARENT, [side(9311, 'failed', couldNotStart)])
        return { status: 'command', conversationId: PARENT, content: notStarted, saved: false,
          side: { id: 9311, title: 'Side 9311', running: false } }
      }

      t.sides.startSide('/side Check it')
      await settle()

      expect(t.sides.note.value).toBeNull()
      expect(t.sides.revealId.value).toBe(9311)
      expect(t.sides.sides.value).toEqual([side(9311, 'failed', couldNotStart)])
      expect(t.sides.outcomes.value).toBe(1)
      await vi.advanceTimersByTimeAsync(100)
      expect(t.sides.announcement.value).toBe(notStarted)
    }
    finally {
      vi.useRealTimers()
    }
  })

  it('says JClaw did not answer when the post gets no response, and that the server refused when it errs', async () => {
    const t = await setup()
    turnAnswer = () => {
      throw new TypeError('fetch failed')
    }
    unreachable.add('/api/chat/turn')
    vi.spyOn(console, 'error').mockImplementation(() => {})

    t.sides.startSide('/side Check it')
    await settle()
    expect(t.sides.note.value).toBe('JClaw didn\'t answer, so no side conversation started.')

    unreachable.delete('/api/chat/turn')
    registerEndpoint('/api/chat/turn', {
      method: 'POST',
      handler: (event) => {
        setResponseStatus(event, 500)
        return { type: 'error', code: 'internal_error', message: 'An unexpected error occurred.', template: null }
      },
    })
    t.sides.startSide('/side Check it')
    await settle()
    expect(t.sides.note.value).toBe('No side conversation started: An unexpected error occurred.')
    expect(t.sides.outcomes.value).toBe(2)
  })

  it('forgets the note and the reveal when another conversation opens', async () => {
    const t = await setup()
    turnAnswer = () => ({ status: 'command', conversationId: PARENT, content: 'This conversation was deleted, so no side conversation started.', saved: false })
    t.sides.startSide('/side Check it')
    await settle()

    t.selectedConvoId.value = OTHER
    await settle()

    expect(t.sides.note.value).toBeNull()
    expect(t.sides.revealId.value).toBeNull()
  })

  it('drops the answer of a /side whose conversation was left before it came back', async () => {
    const t = await setup()
    let answerIt: (answer: object) => void = () => {}
    turnAnswer = () => new Promise<object>((resolve) => {
      answerIt = resolve
    })
    t.sides.startSide('/side Check it')
    await vi.waitFor(() => expect(bodies).toHaveLength(1))

    t.selectedConvoId.value = OTHER
    await settle()
    answerIt({ status: 'command', conversationId: PARENT, content: STARTED, saved: false, side: { id: 9311, title: 'Side 9311', running: true } })
    await settle()

    expect(t.sides.revealId.value).toBeNull()
    expect(t.sides.sides.value).toEqual([])
  })
})

describe('useChatSides Include and moves (JF-692)', () => {
  /** Each POST to a side's include or move route, and what the next one of each answers. */
  let posts: Array<{ path: string, body: unknown }>
  let includeAnswer: (event: Parameters<typeof setResponseStatus>[0]) => object | Promise<object>
  let moveAnswer: (event: Parameters<typeof setResponseStatus>[0]) => object | Promise<object>

  function serveWrites(sideId: number) {
    for (const verb of ['include', 'move'] as const) {
      const path = `/api/conversations/${PARENT}/sides/${sideId}/${verb}`
      registerEndpoint(path, {
        method: 'POST',
        handler: async (event) => {
          const { readBody } = await import('h3')
          posts.push({ path, body: verb === 'move' ? await readBody(event) : null })
          return verb === 'include' ? includeAnswer(event) : moveAnswer(event)
        },
      })
    }
  }

  function refuse(status: number, code: string, message: string) {
    return (event: Parameters<typeof setResponseStatus>[0]) => {
      setResponseStatus(event, status)
      return { type: 'error', code, message, template: null }
    }
  }

  /** The live region's words once the announcement's 100 ms pause has passed. */
  async function heard() {
    await new Promise(resolve => setTimeout(resolve, 150))
    return lastAnnouncement
  }
  let lastAnnouncement: string | null = null

  beforeEach(() => {
    posts = []
    includeAnswer = () => ({ result: 'queued' })
    moveAnswer = () => ({ result: 'done' })
    for (const id of [9306, 9307, 9308]) serveWrites(id)
    vi.spyOn(console, 'error').mockImplementation(() => {})
  })

  async function setupWatched() {
    const t = await setup()
    lastAnnouncement = null
    watch(t.sides.announcement, (value) => {
      if (value) lastAnnouncement = value
    })
    return t
  }

  it('queues an answered side\'s answer, says so, and reads the list again', async () => {
    listed.set(PARENT, [side(9306)])
    const t = await setupWatched()
    listed.set(PARENT, [{ ...side(9306), state: 'included' }])

    await t.sides.include(side(9306))
    await settle()

    expect(posts).toEqual([{ path: `/api/conversations/${PARENT}/sides/9306/include`, body: null }])
    expect(t.sides.sides.value).toEqual([{ ...side(9306), state: 'included' }])
    expect(t.sides.notes.value).toEqual({})
    expect(await heard()).toBe('Queued the answer of “Side 9306” at the end of the line')
  })

  it('says the answer runs now when nothing ran in the conversation', async () => {
    listed.set(PARENT, [side(9306)])
    const t = await setupWatched()
    includeAnswer = () => ({ result: 'started' })

    await t.sides.include(side(9306))

    expect(await heard()).toBe('Running the answer of “Side 9306” now')
  })

  it.each([['running'], ['included'], ['failed']] as const)('sends no Include for a %s side', async (state) => {
    const t = await setup()

    await t.sides.include(side(9306, state))

    expect(posts).toEqual([])
  })

  it('sends one Include however often it is pressed before the server answers', async () => {
    listed.set(PARENT, [side(9306)])
    const t = await setup()
    let answer!: () => void
    includeAnswer = () => new Promise((resolve) => {
      answer = () => resolve({ result: 'queued' })
    })

    const first = t.sides.include(side(9306))
    await vi.waitFor(() => expect(posts).toHaveLength(1))
    expect(t.sides.including.value.has(9306)).toBe(true)
    await t.sides.include(side(9306))
    answer()
    await first

    expect(posts).toHaveLength(1)
    expect(t.sides.including.value.has(9306)).toBe(false)
  })

  it.each([
    ['the line is full', refuse(409, 'queue_full', '20 messages are waiting.'),
      'Couldn’t include it: 20 messages are waiting. Cancel or run one first.', 'Couldn’t include the answer of “Side 9306”: 20 messages are waiting. Cancel or run one first'],
    ['its answer is already included', refuse(409, 'side_already_included', 'Its latest answer is already included.'),
      'Couldn’t include it: its latest answer is already included. Nothing changed.', 'Couldn’t include the answer of “Side 9306”: its latest answer is already included'],
    ['it runs again', refuse(409, 'side_not_answered', 'It has no answer to include.'),
      'Couldn’t include it: it has no answer to include now. Nothing changed.', 'Couldn’t include the answer of “Side 9306”: it has no answer to include now'],
  ])('says under the side that nothing was queued when %s, with no Retry', async (_, answer, note, said) => {
    listed.set(PARENT, [side(9306)])
    const t = await setupWatched()
    includeAnswer = answer

    await t.sides.include(side(9306))

    expect(t.sides.notes.value[9306]).toEqual({ text: note, retry: undefined })
    expect(t.sides.note.value).toBeNull()
    expect(await heard()).toBe(said)
  })

  it('offers Retry when JClaw did not answer, which queues it and takes the note away', async () => {
    listed.set(PARENT, [side(9306)])
    const t = await setupWatched()
    const path = `/api/conversations/${PARENT}/sides/9306/include`
    unreachable.add(path)

    await t.sides.include(side(9306))
    expect(t.sides.notes.value[9306]?.text).toBe('Couldn’t include it: JClaw didn’t answer. Nothing changed.')

    unreachable.delete(path)
    t.sides.notes.value[9306]!.retry!()
    await settle()

    expect(posts).toHaveLength(1)
    expect(t.sides.notes.value).toEqual({})
    expect(await heard()).toBe('Queued the answer of “Side 9306” at the end of the line')
  })

  it('says under the Side heading that a deleted side was not included, as it has no item to say it under', async () => {
    listed.set(PARENT, [side(9306)])
    const t = await setup()
    includeAnswer = refuse(404, 'not_found', 'It\'s no side conversation of this one: it may have been deleted.')
    listed.set(PARENT, [])

    await t.sides.include(side(9306))
    await settle()

    expect(t.sides.note.value).toBe('Couldn’t include “Side 9306”: it was deleted. Nothing changed.')
    expect(t.sides.notes.value).toEqual({})
    expect(t.sides.sides.value).toEqual([])
  })

  it('moves a side at once, sends the order it was moved in, and says its new place once the server took it', async () => {
    listed.set(PARENT, [side(9306), side(9307), side(9308)])
    const t = await setupWatched()
    let answer!: () => void
    moveAnswer = () => new Promise((resolve) => {
      answer = () => resolve({ result: 'done' })
    })

    const moving = t.sides.move(side(9308), 'top')
    await vi.waitFor(() => expect(posts).toHaveLength(1))
    expect(t.sides.sides.value.map(s => s.id)).toEqual([9308, 9306, 9307])
    expect(lastAnnouncement).toBeNull()
    answer()
    await moving

    expect(posts).toEqual([{ path: `/api/conversations/${PARENT}/sides/9308/move`, body: { to: 0, order: [9306, 9307, 9308] } }])
    expect(await heard()).toBe('Moved to position 1 of 3.')
  })

  it('sends each move against the order the one before it left', async () => {
    listed.set(PARENT, [side(9306), side(9307), side(9308)])
    const t = await setup()

    void t.sides.move(side(9306), 'down')
    await t.sides.move(side(9306), 'down')

    expect(posts.map(p => p.body)).toEqual([{ to: 1, order: [9306, 9307, 9308] }, { to: 2, order: [9307, 9306, 9308] }])
    expect(t.sides.sides.value.map(s => s.id)).toEqual([9307, 9308, 9306])
  })

  it.each([
    ['up from the top', 9306, 'up'],
    ['down from the bottom', 9308, 'down'],
    ['to where it is', 9307, 1],
  ] as const)('sends no move %s', async (_, id, where) => {
    listed.set(PARENT, [side(9306), side(9307), side(9308)])
    const t = await setup()

    await t.sides.move(side(id), where)

    expect(posts).toEqual([])
    expect(t.sides.sides.value.map(s => s.id)).toEqual([9306, 9307, 9308])
  })

  it('puts the list back as the server holds it when a move fails, and offers Retry when JClaw did not answer', async () => {
    listed.set(PARENT, [side(9306), side(9307), side(9308)])
    const t = await setupWatched()
    moveAnswer = refuse(503, 'internal_error', 'Unavailable.')

    await t.sides.move(side(9308), 'top')

    expect(t.sides.sides.value.map(s => s.id)).toEqual([9306, 9307, 9308])
    expect(t.sides.notes.value[9308]?.text).toBe('Couldn’t move it: JClaw couldn’t save it. Nothing changed.')
    expect(await heard()).toBe('Couldn’t move “Side 9308”: JClaw couldn’t save it')

    moveAnswer = () => ({ result: 'done' })
    t.sides.notes.value[9308]!.retry!()
    await settle()

    expect(posts.map(p => p.body)).toEqual([{ to: 0, order: [9306, 9307, 9308] }, { to: 0, order: [9306, 9307, 9308] }])
    expect(t.sides.sides.value.map(s => s.id)).toEqual([9308, 9306, 9307])
    expect(t.sides.notes.value).toEqual({})
  })

  it('forgets the notes when another conversation opens', async () => {
    listed.set(PARENT, [side(9306)])
    const t = await setup()
    includeAnswer = refuse(409, 'side_already_included', 'Its latest answer is already included.')
    await t.sides.include(side(9306))
    expect(Object.keys(t.sides.notes.value)).toEqual(['9306'])

    t.selectedConvoId.value = OTHER
    await settle()

    expect(t.sides.notes.value).toEqual({})
  })
})

describe('includeFailure and sideMoveFailure', () => {
  it.each([
    [null, { reason: 'JClaw didn’t answer', retry: true, gone: false, full: false }],
    [{ status: 502, code: null, message: 'Bad gateway', template: null }, { reason: 'JClaw couldn’t save it', retry: true, gone: false, full: false }],
    [{ status: 400, code: 'invalid_request', message: 'The side conversation id is not a number.', template: null },
      { reason: 'the side conversation id is not a number', retry: false, gone: false, full: false }],
  ])('reads an Include\'s failure %j', (details, expected) => {
    expect(includeFailure(details)).toEqual(expected)
  })

  it.each([
    [null, { reason: 'JClaw didn’t answer', retry: true, gone: false }],
    [{ status: 404, code: 'not_found', message: 'Gone.', template: null }, { reason: 'it was deleted', retry: false, gone: true }],
    [{ status: 400, code: 'invalid_request', message: 'to is no place in order.', template: null },
      { reason: 'to is no place in order', retry: false, gone: false }],
  ])('reads a move\'s failure %j', (details, expected) => {
    expect(sideMoveFailure(details)).toEqual(expected)
  })
})
