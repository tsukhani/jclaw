import { describe, it, expect, vi, beforeEach, afterEach, onTestFinished } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { setResponseStatus, type H3Event } from 'h3'
import { defineComponent, h, ref, shallowRef } from 'vue'
import type { Message, ToolCall } from '~/types/api'
import {
  useChatMessageActions,
  type UseChatMessageActions,
  type UseChatMessageActionsDeps,
} from '~/composables/useChatMessageActions'

const writeText = vi.fn().mockResolvedValue(undefined)

beforeEach(() => {
  writeText.mockClear()
  Object.defineProperty(globalThis.navigator, 'clipboard', {
    value: { writeText },
    configurable: true,
  })
  registerEndpoint('/api/conversations/5/messages/10', { method: 'DELETE', handler: () => ({}) })
  registerEndpoint('/api/conversations/5/messages/11', { method: 'DELETE', handler: () => ({}) })
  registerEndpoint('/api/attachments/att-1', { method: 'DELETE', handler: () => ({}) })
})

function msg(over: Partial<Message>): Message {
  return { role: 'assistant', content: '', ...over } as Message
}

async function mountActions(over: Partial<UseChatMessageActionsDeps> = {}) {
  const deps: UseChatMessageActionsDeps = {
    messages: shallowRef<Message[]>([]),
    selectedConvoId: ref<number | null>(5),
    streaming: ref(false),
    input: ref(''),
    chatInput: ref<HTMLTextAreaElement | null>(null),
    resendMessage: vi.fn(),
    autoResize: vi.fn(),
    ...over,
  }
  let api!: UseChatMessageActions
  const wrapper = await mountSuspended(
    defineComponent({
      setup() {
        api = useChatMessageActions(deps)
        return () => h('div')
      },
    }),
  )
  return { wrapper, deps, api }
}

describe('useChatMessageActions', () => {
  it('toggles thinking / tool-calls collapse and per-call expansion', async () => {
    const { api } = await mountActions()
    const m = msg({ thinkingCollapsed: false }) as Message & { toolCallsCollapsed?: boolean }
    api.toggleThinking(m)
    expect(m.thinkingCollapsed).toBe(true)
    api.toggleToolCalls(m)
    expect(m.toolCallsCollapsed).toBe(true)
    const tc = { id: 't', name: 'x', icon: 'wrench', arguments: '', _expanded: false }
    api.toggleToolCallExpansion(tc)
    expect(tc._expanded).toBe(true)
  })

  it('copyMessage writes the content and flashes the copied id', async () => {
    const { api } = await mountActions()
    await api.copyMessage(msg({ id: 7, content: 'hello' }))
    expect(writeText).toHaveBeenCalledWith('hello')
    expect(api.copiedMessageId.value).toBe(7)
  })

  // An Ask is saved inside the framing the model was sent; the operator's own words are its metadata's (JF-205, D15).
  const FRAMED_ASK = msg({ id: 9, role: 'user', messageKind: 'steer_ask', metadata: { text: 'Only staging, skip production.' },
    content: 'The operator asked this while you were working. Answer it, then carry on with the task you were doing from '
      + 'where you left off, without restarting, changing or dropping it.\n\nQuestion: Only staging, skip production.' })
  // A loaded turn's call rows carry no text of their own: hydration hangs the round's calls, and its text, on them.
  const READ_CALL: ToolCall = { id: 'c1', name: 'filesystem', icon: 'wrench', arguments: '{"path":"staging.conf"}',
    resultText: 'ok', roundText: 'Reading them.' }

  it('copyMessage on a request steered in as an Ask copies the operator\'s words, not the framing', async () => {
    const { api } = await mountActions()
    await api.copyMessage(FRAMED_ASK)
    expect(writeText).toHaveBeenCalledWith('Only staging, skip production.')
  })

  it('editUserMessage on a request steered in as an Ask puts the operator\'s words in the composer', async () => {
    const input = ref('')
    const el = { focus: vi.fn(), setSelectionRange: vi.fn(), scrollIntoView: vi.fn(), value: '' } as unknown as HTMLTextAreaElement
    const { api } = await mountActions({ input, chatInput: ref(el) })
    await api.editUserMessage(FRAMED_ASK)
    expect(input.value).toBe('Only staging, skip production.')
  })

  it('copyReasoning writes only the reasoning under a namespaced key', async () => {
    const { api } = await mountActions()
    await api.copyReasoning(msg({ id: 7, reasoning: 'because' }))
    expect(writeText).toHaveBeenCalledWith('because')
    expect(api.copiedMessageId.value).toBe('reason:7')
  })

  it('deleteMessage DELETEs the row and splices it out locally', async () => {
    const messages = shallowRef<Message[]>([msg({ id: 10, role: 'user', content: 'hi' }), msg({ id: 11, content: 'reply' })])
    const { api } = await mountActions({ messages })
    await api.deleteMessage(messages.value[0]!)
    expect(messages.value.map(m => m.id)).toEqual([11])
  })

  it('deleteAttachment soft-deletes via the API and flips the local flag', async () => {
    const { api } = await mountActions()
    const att = { uuid: 'att-1', deleted: false } as unknown as Parameters<UseChatMessageActions['deleteAttachment']>[0]
    await api.deleteAttachment(att)
    expect(att.deleted).toBe(true)
  })

  // JF-934: a delete that fails changes no view, this tab's included.
  it('deleteAttachment the server fails leaves the attachment shown as present', async () => {
    registerEndpoint('/api/attachments/att-2', {
      method: 'DELETE',
      handler: (event: H3Event) => {
        setResponseStatus(event, 500)
        return { type: 'error', code: 'internal', message: 'boom' }
      },
    })
    const att = { uuid: 'att-2', deleted: false } as unknown as Parameters<UseChatMessageActions['deleteAttachment']>[0]
    const messages = shallowRef<Message[]>([msg({ id: 11, attachments: [att] })])
    const { api } = await mountActions({ messages })
    await api.deleteAttachment(att)
    expect(messages.value[0]!.attachments).toEqual([{ uuid: 'att-2', deleted: false }])
  })

  it('editUserMessage loads the text back into the composer and resizes', async () => {
    const input = ref('')
    const el = { focus: vi.fn(), setSelectionRange: vi.fn(), scrollIntoView: vi.fn(), value: '' } as unknown as HTMLTextAreaElement
    const { api, deps } = await mountActions({ input, chatInput: ref(el) })
    await api.editUserMessage(msg({ role: 'user', content: 'redo this' }))
    expect(input.value).toBe('redo this')
    expect(deps.autoResize).toHaveBeenCalled()
    expect((el.focus as ReturnType<typeof vi.fn>)).toHaveBeenCalled()
  })

  it('regenerateMessage truncates to the prior user turn, restores its text, and re-sends', async () => {
    const messages = shallowRef<Message[]>([
      msg({ id: 10, role: 'user', content: 'question' }),
      msg({ id: 11, role: 'assistant', content: 'answer' }),
    ])
    const resendMessage = vi.fn()
    const { api } = await mountActions({ messages, resendMessage })
    await api.regenerateMessage(messages.value[1]!) // regenerate the assistant turn
    expect(messages.value).toHaveLength(0) // truncated to before the user turn
    expect(resendMessage.mock.calls).toEqual([['question', []]])
  })

  // A steered request joined the turn of the request before it: regenerating its reply runs that whole turn again from
  // the turn's own request, and the steered rows go with the rows the turn saved (JF-205).
  it.each([
    ['an Ask', FRAMED_ASK],
    ['a Redirect', msg({ id: 9, role: 'user', messageKind: 'steer_redirect', metadata: { text: 'Only staging.' },
      content: 'Only staging.' })],
  ])('regenerateMessage on the reply after %s steered into it re-sends the turn\'s own request, its rows all deleted',
    async (_form, steered) => {
      const deleted: number[] = []
      const unregister = [8, 9, 10, 12].map(id => registerEndpoint(`/api/conversations/5/messages/${id}`, {
        method: 'DELETE',
        handler: () => {
          deleted.push(id)
          return {}
        },
      }))
      onTestFinished(() => unregister.forEach(off => off()))
      const messages = shallowRef<Message[]>([
        msg({ id: 7, role: 'assistant', content: 'An earlier reply.' }),
        msg({ id: 8, role: 'user', content: 'Check the three configs, then summarise them.' }),
        msg({ id: 12, role: 'assistant', content: null, toolCalls: [READ_CALL] }),
        steered,
        msg({ id: 10, role: 'assistant', content: 'Only staging, then. Staging is fine.' }),
      ])
      const resendMessage = vi.fn()
      const { api } = await mountActions({ messages, resendMessage })

      await api.regenerateMessage(messages.value[4]!)

      expect(deleted).toEqual([10, 9, 12, 8])
      expect(messages.value.map(m => m.id)).toEqual([7])
      expect(resendMessage.mock.calls).toEqual([['Check the three configs, then summarise them.', []]])
    })

  it('regenerateMessage re-sends the first steered request\'s words once the turn\'s own request is deleted', async () => {
    const deleted: number[] = []
    const unregister = [9, 10, 13].map(id => registerEndpoint(`/api/conversations/5/messages/${id}`, {
      method: 'DELETE',
      handler: () => {
        deleted.push(id)
        return {}
      },
    }))
    onTestFinished(() => unregister.forEach(off => off()))
    const messages = shallowRef<Message[]>([
      msg({ id: 7, role: 'assistant', content: null, toolCalls: [READ_CALL] }),
      FRAMED_ASK,
      msg({ id: 13, role: 'user', messageKind: 'steer_redirect', metadata: { text: 'Skip production.' },
        content: 'Skip production.' }),
      msg({ id: 10, role: 'assistant', content: 'Only staging, then. Staging is fine.' }),
    ])
    const resendMessage = vi.fn()
    const { api } = await mountActions({ messages, resendMessage })

    await api.regenerateMessage(messages.value[3]!)

    expect(deleted).toEqual([10, 13, 9])
    expect(messages.value.map(m => m.id)).toEqual([7])
    expect(resendMessage.mock.calls).toEqual([['Only staging, skip production.', []]])
  })

  it('regenerateMessage with the turn\'s own request deleted stops at the turn before it, which it leaves whole',
    async () => {
      const deleted: number[] = []
      const unregister = [3, 4, 5, 6, 9, 10].map(id => registerEndpoint(`/api/conversations/5/messages/${id}`, {
        method: 'DELETE',
        handler: () => {
          deleted.push(id)
          return {}
        },
      }))
      onTestFinished(() => unregister.forEach(off => off()))
      const messages = shallowRef<Message[]>([
        msg({ id: 3, role: 'user', content: 'Which configs are there?' }),
        msg({ id: 4, role: 'assistant', content: 'Three: dev, staging and production.' }),
        msg({ id: 5, role: 'assistant', content: null, toolCalls: [READ_CALL] }),
        msg({ id: 6, role: 'tool', content: 'ok' }),
        FRAMED_ASK,
        msg({ id: 10, role: 'assistant', content: 'Only staging, then. Staging is fine.' }),
      ])
      const resendMessage = vi.fn()
      const { api } = await mountActions({ messages, resendMessage })

      await api.regenerateMessage(messages.value[5]!)

      expect(deleted).toEqual([10, 9])
      expect(messages.value.map(m => m.id)).toEqual([3, 4, 5, 6])
      expect(resendMessage.mock.calls).toEqual([['Only staging, skip production.', []]])
    })

  // A synchronous inline spawn saves the child's rows into the parent's turn, stamped with its run: the child's request
  // is not the operator's, and its reply does not end the turn before.
  const CHILD_ROWS = [
    msg({ id: 21, role: 'user', content: 'Read staging.conf and report the TLS paths.', subagentRunId: 4 }),
    msg({ id: 22, role: 'assistant', content: 'Paths: /etc/ssl/staging.pem.', subagentRunId: 4 }),
  ]
  it.each([
    ['with a steered request after it', [FRAMED_ASK], [10, 9, 23, 22, 21, 12, 8]],
    ['with nothing steered', [], [10, 23, 22, 21, 12, 8]],
  ])('regenerateMessage past an inline subagent\'s rows %s re-sends the turn\'s own request', async (_case, steered, expected) => {
    const deleted: number[] = []
    const unregister = [8, 9, 10, 12, 21, 22, 23].map(id => registerEndpoint(`/api/conversations/5/messages/${id}`, {
      method: 'DELETE',
      handler: () => {
        deleted.push(id)
        return {}
      },
    }))
    onTestFinished(() => unregister.forEach(off => off()))
    const messages = shallowRef<Message[]>([
      msg({ id: 7, role: 'assistant', content: 'An earlier reply.' }),
      msg({ id: 8, role: 'user', content: 'Check the three configs, then summarise them.' }),
      msg({ id: 12, role: 'assistant', content: null, toolCalls: [READ_CALL] }),
      ...CHILD_ROWS,
      msg({ id: 23, role: 'tool', content: 'Paths: /etc/ssl/staging.pem.' }),
      ...steered,
      msg({ id: 10, role: 'assistant', content: 'Staging uses /etc/ssl/staging.pem.' }),
    ])
    const resendMessage = vi.fn()
    const { api } = await mountActions({ messages, resendMessage })

    await api.regenerateMessage(messages.value.at(-1)!)

    expect(deleted).toEqual(expected)
    expect(messages.value.map(m => m.id)).toEqual([7])
    expect(resendMessage.mock.calls).toEqual([['Check the three configs, then summarise them.', []]])
  })

  const attached = (uuid: string, over = {}) => ({ uuid, originalFilename: `${uuid}.pdf`, mimeType: 'application/pdf',
    sizeBytes: 4, kind: 'FILE' as const, ...over })

  it('regenerateMessage sends the files again, and leaves out one deleted from the workspace', async () => {
    onTestFinished(registerEndpoint('/api/attachments/kept', () => new Blob(['%PDF'], { type: 'application/pdf' })))
    const messages = shallowRef<Message[]>([
      msg({ id: 10, role: 'user', content: 'question', attachments: [attached('kept'), attached('gone', { deleted: true })] }),
      msg({ id: 11, role: 'assistant', content: 'answer' }),
    ])
    const resendMessage = vi.fn()
    const { api } = await mountActions({ messages, resendMessage })

    await api.regenerateMessage(messages.value[1]!)

    expect(resendMessage).toHaveBeenCalledOnce()
    const [words, files] = resendMessage.mock.calls[0]! as [string, File[]]
    expect(words).toBe('question')
    expect(files.map(f => [f.name, f.type])).toEqual([['kept.pdf', 'application/pdf']])
  })

  it.each([
    ['cannot be read', 'question', attached('lost'), '“lost.pdf” could not be read, so nothing was sent again.'],
    ['is all the message had, and was deleted', '', attached('gone', { deleted: true }),
      'The files of this message were deleted, so there is nothing to send again.'],
  ])('regenerateMessage deletes and sends nothing when a file %s', async (_case, content, file, reason) => {
    onTestFinished(registerEndpoint('/api/attachments/lost', (event: H3Event) => {
      setResponseStatus(event, 404)
      return { type: 'error', code: 'not_found', message: 'Not found' }
    }))
    const messages = shallowRef<Message[]>([
      msg({ id: 10, role: 'user', content, attachments: [file] }),
      msg({ id: 11, role: 'assistant', content: 'answer' }),
    ])
    const resendMessage = vi.fn()
    const { api } = await mountActions({ messages, resendMessage })

    await api.regenerateMessage(messages.value[1]!)

    expect(messages.value.map(m => m.id)).toEqual([10, 11])
    expect(resendMessage).not.toHaveBeenCalled()
    expect(api.actionError.value).toBe(reason)
  })

  it('regenerateMessage deletes nothing when another chat was opened while it read the files', async () => {
    const selectedConvoId = ref<number | null>(5)
    onTestFinished(registerEndpoint('/api/attachments/slow', () => {
      selectedConvoId.value = 6
      return new Blob(['%PDF'], { type: 'application/pdf' })
    }))
    const messages = shallowRef<Message[]>([
      msg({ id: 10, role: 'user', content: 'question', attachments: [attached('slow')] }),
      msg({ id: 11, role: 'assistant', content: 'answer' }),
    ])
    const resendMessage = vi.fn()
    const { api } = await mountActions({ messages, selectedConvoId, resendMessage })

    await api.regenerateMessage(messages.value[1]!)

    expect(messages.value.map(m => m.id)).toEqual([10, 11])
    expect(resendMessage).not.toHaveBeenCalled()
  })

  it('regenerateMessage is a no-op while streaming', async () => {
    const messages = shallowRef<Message[]>([msg({ id: 10, role: 'user' }), msg({ id: 11 })])
    const resendMessage = vi.fn()
    const { api } = await mountActions({ messages, streaming: ref(true), resendMessage })
    await api.regenerateMessage(messages.value[1]!)
    expect(resendMessage).not.toHaveBeenCalled()
    expect(messages.value).toHaveLength(2)
  })
})

describe('useChatMessageActions — regenerate when the server keeps a message (JCLAW-1221)', () => {
  let unregister: Array<() => void> = []

  afterEach(() => {
    unregister.forEach(off => off())
    unregister = []
  })

  function answer(url: string, code: number) {
    unregister.push(registerEndpoint(url, {
      method: 'DELETE',
      handler: (event: H3Event) => {
        setResponseStatus(event, code)
        return code === 404 ? { type: 'error', code: 'not_found', message: 'Not found' } : '<html><body>Bad Gateway</body></html>'
      },
    }))
  }

  function turn() {
    return shallowRef<Message[]>([
      msg({ id: 10, role: 'user', content: 'question' }),
      msg({ id: 11, role: 'assistant', content: 'answer' }),
    ])
  }

  it('keeps the whole turn, re-sends nothing and names the request when the reply cannot be deleted', async () => {
    answer('/api/conversations/5/messages/11', 502)
    const messages = turn()
    const resendMessage = vi.fn()
    const input = ref('')
    const { api } = await mountActions({ messages, resendMessage, input })

    await api.regenerateMessage(messages.value[1]!)

    expect(messages.value.map(m => m.id)).toEqual([10, 11])
    expect(resendMessage).not.toHaveBeenCalled()
    expect(input.value).toBe('')
    expect(api.actionError.value).toContain('/api/conversations/5/messages/11')
  })

  it('shows only what the server still holds when the prompt cannot be deleted after the reply was', async () => {
    answer('/api/conversations/5/messages/10', 502)
    const messages = turn()
    const resendMessage = vi.fn()
    const { api } = await mountActions({ messages, resendMessage })

    await api.regenerateMessage(messages.value[1]!)

    expect(messages.value.map(m => m.id)).toEqual([10])
    expect(resendMessage).not.toHaveBeenCalled()
    expect(api.actionError.value).toContain('/api/conversations/5/messages/10')
  })

  it('treats a message that is already gone as deleted and regenerates', async () => {
    answer('/api/conversations/5/messages/11', 404)
    const messages = turn()
    const resendMessage = vi.fn()
    const { api } = await mountActions({ messages, resendMessage })

    await api.regenerateMessage(messages.value[1]!)

    expect(messages.value).toHaveLength(0)
    expect(resendMessage).toHaveBeenCalledOnce()
    expect(api.actionError.value).toBeNull()
  })
})

// A side conversation's answer the operator included (JF-692, D22): the model read it under a line naming the side, and
// the transcript shows the answer alone under a link to it.
describe('useChatMessageActions — an included side answer', () => {
  const ANSWER = 'Only /etc/letsencrypt/renewal-hooks/deploy/reload-nginx.sh reloads nginx.'
  const TITLE = 'Find which certbot hook reloads nginx'
  const included = (id = 20) => msg({ id, role: 'user', messageKind: 'side_answer',
    metadata: { sideId: 9306, title: TITLE, text: ANSWER }, content: `From side conversation “${TITLE}”:\n\n${ANSWER}` })
  let unregister: Array<() => void> = []
  let requeues: string[]
  let deleted: number[]

  beforeEach(() => {
    requeues = []
    deleted = []
    for (const id of [21, 22]) {
      unregister.push(registerEndpoint(`/api/conversations/5/messages/${id}`, {
        method: 'DELETE',
        handler: () => {
          deleted.push(id)
          return {}
        },
      }))
    }
  })

  afterEach(() => {
    unregister.forEach(off => off())
    unregister = []
  })

  function requeue(answer: (event: H3Event) => unknown) {
    unregister.push(registerEndpoint('/api/conversations/5/messages/20/requeue', {
      method: 'POST',
      handler: (event: H3Event) => {
        requeues.push(event.path.replace(/^\/_/, ''))
        return answer(event)
      },
    }))
  }

  function turn() {
    return shallowRef<Message[]>([
      msg({ id: 7, role: 'assistant', content: 'An earlier reply.' }),
      included(),
      msg({ id: 21, role: 'assistant', content: null, toolCalls: [{ id: 'c1', name: 'filesystem', icon: 'wrench',
        arguments: '{"path":"deploy"}', resultText: 'ok', roundText: 'Checking the hook.' }] }),
      msg({ id: 22, role: 'assistant', content: 'So the deploy hook reloads it.' }),
    ])
  }

  it('copyMessage copies the answer the bubble shows, not the line the model read above it', async () => {
    const { api } = await mountActions()
    await api.copyMessage(included())
    expect(writeText).toHaveBeenCalledWith(ANSWER)
  })

  it('editUserMessage puts the answer the bubble shows in the composer', async () => {
    const input = ref('')
    const el = { focus: vi.fn(), setSelectionRange: vi.fn(), scrollIntoView: vi.fn(), value: '' } as unknown as HTMLTextAreaElement
    const { api } = await mountActions({ input, chatInput: ref(el) })
    await api.editUserMessage(included())
    expect(input.value).toBe(ANSWER)
  })

  /** The composer, and the reply's Regenerate holding focus as the press leaves it. */
  function focusables() {
    const composer = document.createElement('textarea')
    const regenerate = document.createElement('button')
    document.body.append(composer, regenerate)
    onTestFinished(() => {
      composer.remove()
      regenerate.remove()
    })
    regenerate.focus()
    return { composer, regenerate }
  }

  // The server takes the reply and the answer out under the line's lock, and only once there is room: a refusal or a
  // failure deletes nothing, so the reply keeps its Regenerate.
  it('regenerateMessage has the server take the reply and the answer out and send it again, so it keeps its kind, '
    + 'and puts focus in the composer', async () => {
    requeue(() => ({ result: 'started' }))
    const messages = turn()
    const input = ref('')
    const resendMessage = vi.fn()
    const { composer } = focusables()
    const { api } = await mountActions({ messages, input, resendMessage, chatInput: ref(composer) })

    await api.regenerateMessage(messages.value[3]!)

    expect([deleted, requeues]).toEqual([[], ['/api/conversations/5/messages/20/requeue']])
    expect(messages.value.map(m => m.id)).toEqual([7])
    expect(document.activeElement).toBe(composer)
    expect(resendMessage).not.toHaveBeenCalled()
    expect(input.value).toBe('')
    expect(api.actionError.value).toBeNull()
  })

  it('regenerateMessage refused at the limit deletes nothing, keeps focus on Regenerate and says how to make room', async () => {
    requeue((event) => {
      setResponseStatus(event, 409)
      return { type: 'error', code: 'queue_full', message: '20 messages are waiting.' }
    })
    const messages = turn()
    const resendMessage = vi.fn()
    const { composer, regenerate } = focusables()
    const { api } = await mountActions({ messages, resendMessage, chatInput: ref(composer) })

    await api.regenerateMessage(messages.value[3]!)

    expect([deleted, requeues]).toEqual([[], ['/api/conversations/5/messages/20/requeue']])
    expect(messages.value.map(m => m.id)).toEqual([7, 20, 21, 22])
    expect(document.activeElement).toBe(regenerate)
    expect(resendMessage).not.toHaveBeenCalled()
    expect(api.actionError.value).toBe('20 messages are waiting. Cancel or run one first.')
  })

  it('regenerateMessage whose rows the server could not take out leaves the transcript whole and says why', async () => {
    requeue((event) => {
      setResponseStatus(event, 500)
      return { type: 'error', code: 'internal_error',
        message: 'It could not be taken out of the transcript, so it was not queued again.' }
    })
    const messages = turn()
    const { api } = await mountActions({ messages })

    await api.regenerateMessage(messages.value[3]!)

    expect([deleted, messages.value.map(m => m.id)]).toEqual([[], [7, 20, 21, 22]])
    expect(api.actionError.value).toBe('It could not be taken out of the transcript, so it was not queued again.')
  })

  it('copyMessage on an included answer steered into a reply copies the answer, not what the model was sent', async () => {
    const { api } = await mountActions()
    await api.copyMessage({ ...included(), messageKind: 'steer_ask',
      content: `The operator asked this while you were working.\n\nQuestion: From side conversation “${TITLE}”:\n\n${ANSWER}` })
    expect(writeText).toHaveBeenCalledWith(ANSWER)
  })

  // Chat's send would save the answer as the operator's words, without the line naming its side: the server sends it
  // again from its row as an included answer, the Ask's framing dropped as a plain steered request's is.
  it.each(['steer_redirect', 'steer_ask'])('regenerateMessage with only an included answer left that was steered in '
    + 'as %s has the server send it again from its row, under its label', async (kind) => {
    requeue(() => ({ result: 'started' }))
    unregister.push(registerEndpoint('/api/conversations/5/messages/20', {
      method: 'DELETE',
      handler: () => {
        deleted.push(20)
        return {}
      },
    }))
    const messages = shallowRef<Message[]>([
      msg({ id: 7, role: 'assistant', content: 'An earlier reply.' }),
      { ...included(), messageKind: kind },
      msg({ id: 22, role: 'assistant', content: 'So the deploy hook reloads it.' }),
    ])
    const resendMessage = vi.fn()
    const { api } = await mountActions({ messages, resendMessage })

    await api.regenerateMessage(messages.value[2]!)

    expect([deleted, requeues]).toEqual([[], ['/api/conversations/5/messages/20/requeue']])
    expect(messages.value.map(m => m.id)).toEqual([7])
    expect(resendMessage).not.toHaveBeenCalled()
    expect(api.actionError.value).toBeNull()
  })
})
