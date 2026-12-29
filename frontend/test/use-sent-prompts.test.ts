import { describe, it, expect, vi, beforeEach } from 'vitest'
import { defineComponent, h, nextTick, ref, type Ref } from 'vue'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { createError } from 'h3'
import type { Message, Prompt, SentPrompt, SlashCommand } from '~/types/api'
import { useChatComposer, type UseChatComposer } from '~/composables/useChatComposer'

/**
 * JF-1740: the arrow keys and /history bring back the messages sent in the conversation. The composer runs over a real
 * textarea, as the page binds it, so the caret decides what an arrow key does here too.
 */

const ID = 7
const OTHER = 8
const COMMANDS: SlashCommand[] = [
  { literal: '/new', name: 'new', description: 'Start a fresh conversation' },
  { literal: '/history', name: 'history', description: 'Find a message you sent' },
]
const at = (minute: number) => new Date(Date.UTC(2026, 11, 4, 1, minute)).toISOString()
const sent = (...texts: string[]): SentPrompt[] => texts.map((text, i) => ({ text, sentAt: at(50 - i) }))

let saved: Record<number, SentPrompt[]>
let reads: number[]
let gate: Promise<void> | null
let fails: boolean

for (const id of [ID, OTHER]) {
  registerEndpoint(`/api/conversations/${id}/prompts`, async () => {
    reads.push(id)
    if (gate) await gate
    if (fails) throw createError({ statusCode: 500 })
    return saved[id]!
  })
}

beforeEach(() => {
  saved = { [ID]: sent('third', 'second', 'first'), [OTHER]: sent('elsewhere') }
  reads = []
  gate = null
  fails = false
})

async function mountBox(over: { text?: string, conversationId?: number | null, messages?: Message[] } = {}) {
  const input = ref(over.text ?? '')
  const chatInput = ref<HTMLTextAreaElement | null>(null)
  const conversationId = ref(over.conversationId === undefined ? ID : over.conversationId)
  const sendMessage = vi.fn()
  let api!: UseChatComposer
  const wrapper = await mountSuspended(defineComponent({
    setup() {
      api = useChatComposer({
        input,
        providers: ref([]),
        slashCommands: ref(COMMANDS),
        prompts: ref<Prompt[]>([]),
        promptsLoading: ref(false),
        loadPrompts: () => {},
        conversationId,
        messages: ref(over.messages ?? []) as Ref<Message[]>,
        timezone: ref('UTC'),
        chatInput,
        subagentTranscript: ref(null),
        isEmptyChat: ref(false),
        addAttachments: () => {},
        sendMessage,
      })
      return () => h('textarea', {
        ref: chatInput,
        value: input.value,
        onInput: (e: Event) => { input.value = (e.target as HTMLTextAreaElement).value },
        onKeydown: (e: KeyboardEvent) => (e.key === 'Enter' ? api.onInputEnter(e) : api.onInputKeydown(e)),
      })
    },
  }), { attachTo: document.body })
  const el = chatInput.value!
  el.setSelectionRange(el.value.length, el.value.length)

  /** Presses `key` and settles; whether the composer took it from the textarea. */
  async function press(key: string, init: KeyboardEventInit = {}) {
    const event = new KeyboardEvent('keydown', { key, cancelable: true, bubbles: true, ...init })
    el.dispatchEvent(event)
    await settle()
    return event.defaultPrevented
  }
  async function type(text: string) {
    await wrapper.find('textarea').setValue(text)
    el.setSelectionRange(text.length, text.length)
  }
  return { api, el, input, conversationId, press, sendMessage, type }
}

/** The history's read is a request, which microtasks alone do not finish. */
async function settle() {
  await new Promise(resolve => setTimeout(resolve, 0))
  await flushPromises()
  await new Promise(resolve => setTimeout(resolve, 0))
  await flushPromises()
}

const rows = (api: UseChatComposer) => api.completer.options.value.map(o => o.label ?? o.detail)

describe('the up and down arrow keys', () => {
  it('walk back to the oldest message and forward again to an empty box', async () => {
    const { el, press } = await mountBox()
    const seen: string[] = []
    for (const key of ['ArrowUp', 'ArrowUp', 'ArrowUp', 'ArrowUp', 'ArrowDown', 'ArrowDown', 'ArrowDown']) {
      expect(await press(key)).toBe(true)
      seen.push(el.value)
    }
    expect(seen).toEqual(['third', 'second', 'first', 'first', 'second', 'third', ''])
    expect(await press('ArrowDown')).toBe(false)
    expect(reads).toEqual([ID])
  })

  it('leave the caret at the end of the message, ready to add to it', async () => {
    const { el, press } = await mountBox()
    await press('ArrowUp')
    expect([el.selectionStart, el.selectionEnd]).toEqual([5, 5])
  })

  it('bring back what was being typed after the newest message', async () => {
    const { el, press } = await mountBox({ text: 'half a thought' })
    el.setSelectionRange(0, 0)
    await press('ArrowUp')
    expect(el.value).toBe('third')
    await press('ArrowDown')
    expect(el.value).toBe('half a thought')
  })

  it('take each press in turn while the first one reads the history', async () => {
    let open!: () => void
    gate = new Promise((resolve) => {
      open = resolve
    })
    const { el, press } = await mountBox()
    await press('ArrowUp')
    await press('ArrowUp')
    expect(el.value).toBe('')
    open()
    await vi.waitFor(() => expect(el.value).toBe('second'))
  })

  it('move the caret, not the history, inside a text', async () => {
    const { el, press } = await mountBox({ text: 'line one\nline two' })
    el.setSelectionRange(12, 12)
    expect(await press('ArrowUp')).toBe(false)
    expect(await press('ArrowDown')).toBe(false)
    expect(el.value).toBe('line one\nline two')
    expect(reads).toEqual([])
  })

  it('reach the history from the first line in two presses where the browser leaves the caret alone', async () => {
    const { el, press } = await mountBox({ text: 'half a thought' })
    expect(await press('ArrowUp')).toBe(false)
    expect(el.selectionStart).toBe(0)
    expect(await press('ArrowUp')).toBe(true)
    expect(el.value).toBe('third')
  })

  it('move the caret again once a message brought back is changed or the caret has left its end', async () => {
    const { el, press, type } = await mountBox()
    await press('ArrowUp')
    el.setSelectionRange(2, 2)
    expect(await press('ArrowDown')).toBe(false)
    await type('third, but better')
    expect(await press('ArrowDown')).toBe(false)
    expect(el.value).toBe('third, but better')
  })

  it('keep a changed message as the draft of the next walk', async () => {
    const { el, press, type } = await mountBox()
    await press('ArrowUp')
    await type('third, but better')
    el.setSelectionRange(0, 0)
    await press('ArrowUp')
    expect(el.value).toBe('third')
    await press('ArrowDown')
    expect(el.value).toBe('third, but better')
  })

  it.each([
    ['with a modifier', { shiftKey: true }],
    ['with a modifier', { altKey: true }],
    ['with a modifier', { ctrlKey: true }],
    ['with a modifier', { metaKey: true }],
    ['while a word is being composed', { isComposing: true }],
  ])('are the browser\'s %s (%o)', async (_, init) => {
    const { el, press } = await mountBox()
    expect(await press('ArrowUp', init)).toBe(false)
    expect(el.value).toBe('')
  })

  it('leave a selection to the browser', async () => {
    const { el, press } = await mountBox({ text: 'half a thought' })
    el.setSelectionRange(0, 4)
    expect(await press('ArrowUp')).toBe(false)
    expect(el.value).toBe('half a thought')
  })

  it('still move through an open menu', async () => {
    const { api, el, press, type } = await mountBox()
    await type('/')
    await press('ArrowDown')
    expect(api.completer.highlighted.value?.value).toBe('/history')
    expect(el.value).toBe('/')
    expect(reads).toEqual([])
  })

  it('walk on past a message that reads like the start of a command', async () => {
    saved[ID] = sent('/n', 'before it')
    const { api, el, press } = await mountBox()
    await press('ArrowUp')
    expect(api.completer.open.value).toBe(false)
    await press('ArrowUp')
    expect(el.value).toBe('before it')
  })

  it('start over from the newest message in another conversation', async () => {
    const { conversationId, el, press, type } = await mountBox()
    await press('ArrowUp')
    await press('ArrowUp')
    conversationId.value = OTHER
    await type('')
    await press('ArrowUp')
    expect(el.value).toBe('elsewhere')
  })

  it('drop a history that arrives after the operator typed or left the conversation', async () => {
    let open!: () => void
    gate = new Promise((resolve) => {
      open = resolve
    })
    const { conversationId, el, press, type } = await mountBox()
    await press('ArrowUp')
    await type('typed meanwhile')
    open()
    await settle()
    expect(el.value).toBe('typed meanwhile')

    gate = new Promise((resolve) => {
      open = resolve
    })
    await type('')
    await press('ArrowUp')
    conversationId.value = OTHER
    open()
    await settle()
    expect(el.value).toBe('')
  })

  it('leave the box as it is when the history cannot be read, and try again on the next press', async () => {
    fails = true
    const { el, press } = await mountBox()
    await press('ArrowUp')
    expect(el.value).toBe('')
    fails = false
    await press('ArrowUp')
    expect(el.value).toBe('third')
  })

  it('bring back a message still on its way to the server, never a command or a refused send', async () => {
    const own = (content: string, over: Partial<Message> = {}): Message => ({ role: 'user', content, createdAt: at(55), ...over })
    const { el, press } = await mountBox({
      messages: [
        own('third', { id: 3 }),
        { role: 'assistant', content: 'a reply', createdAt: at(52) },
        own('refused', { _local: true }),
        own('on its way', { _sending: true }),
        own('/new', { _sending: true }),
      ],
    })
    await press('ArrowUp')
    expect(el.value).toBe('on its way')
    await press('ArrowUp')
    expect(el.value).toBe('third')
  })

  it('bring back a new chat\'s first message before its conversation exists', async () => {
    const { el, press } = await mountBox({
      conversationId: null,
      messages: [{ role: 'user', content: 'hello', createdAt: at(1), _sending: true }],
    })
    await press('ArrowUp')
    expect(el.value).toBe('hello')
    expect(reads).toEqual([])
  })

  it('do nothing in a chat where nothing was sent', async () => {
    const { el, press } = await mountBox({ conversationId: null })
    await press('ArrowUp')
    expect(el.value).toBe('')
  })
})

describe('/history', () => {
  it('lists each message once, where it was sent last, and puts the one picked in the box', async () => {
    saved[ID] = sent('continue', 'Rotate the token', 'continue', 'Check the webhook')
    const { api, input, press, sendMessage, type } = await mountBox()
    await type('/history ')
    expect(rows(api)).toEqual(['Loading messages…'])
    await settle()
    expect(rows(api)).toEqual(['continue', 'Rotate the token', 'Check the webhook'])

    await type('/history web')
    expect(rows(api)).toEqual(['Check the webhook'])
    await press('Enter')
    expect(input.value).toBe('Check the webhook')
    expect(sendMessage).not.toHaveBeenCalled()

    await press('Enter')
    expect(sendMessage).toHaveBeenCalledOnce()
  })

  it('reads the history once per opening, so a message sent since is listed', async () => {
    const { api, type } = await mountBox()
    await type('/history ')
    await settle()
    await type('/history t')
    await settle()
    expect(reads).toEqual([ID])

    saved[ID] = sent('fourth', 'third')
    await type('')
    await type('/history ')
    await settle()
    expect(rows(api)).toEqual(['fourth', 'third'])
  })

  it('reads again when another conversation opens under it, and drops the first one\'s answer', async () => {
    let open!: () => void
    gate = new Promise((resolve) => {
      open = resolve
    })
    const { api, conversationId, type } = await mountBox()
    await type('/history ')
    await vi.waitFor(() => expect(reads).toEqual([ID]))
    gate = null
    conversationId.value = OTHER
    await nextTick()
    expect(rows(api)).toEqual(['Loading messages…'])
    await settle()
    open()
    await settle()
    expect(rows(api)).toEqual(['elsewhere'])
  })

  it('says so when the messages cannot be read', async () => {
    fails = true
    const { api, type } = await mountBox()
    await type('/history ')
    await settle()
    expect(rows(api)).toEqual(['Could not load the messages'])
  })

  it('sends nothing when Escape has closed the list', async () => {
    const { api, press, sendMessage, type } = await mountBox()
    await type('/history third')
    await settle()
    await press('Escape')
    expect(api.completer.open.value).toBe(false)
    await press('Enter')
    expect(sendMessage).not.toHaveBeenCalled()
  })

  it('lets a message brought back by the arrow keys be sent after a half-typed /history', async () => {
    const { el, press, sendMessage, type } = await mountBox()
    await type('/history third')
    await settle()
    await press('Escape')
    el.setSelectionRange(0, 0)
    await press('ArrowUp')
    expect(el.value).toBe('third')
    await press('Enter')
    expect(sendMessage).toHaveBeenCalledOnce()
  })
})
