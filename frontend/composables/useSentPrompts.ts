import { nextTick, ref, watch, type Ref } from 'vue'
import { isHistoryArgumentContext } from '~/composables/historyCompletionSource'
import { useLatestRequest } from '~/composables/useLatestRequest'
import type { Message, SentPrompt, SlashCommand } from '~/types/api'

export interface UseSentPromptsDeps {
  input: Ref<string>
  chatInput: Ref<HTMLTextAreaElement | null>
  conversationId: Readonly<Ref<number | null>>
  messages: Readonly<Ref<Message[]>>
  slashCommands: Readonly<Ref<SlashCommand[]>>
  autoResize: () => void
}

/**
 * The messages sent in the open conversation, brought back into the message box (JF-1740): by the up and down arrow
 * keys, as a shell's history is, and from the `/history` list. A message sent more than once is held once, where it was
 * sent last.
 */
export function useSentPrompts(deps: UseSentPromptsDeps) {
  const { input, chatInput, conversationId, messages, slashCommands, autoResize } = deps

  function isCommand(text: string): boolean {
    const head = text.split(/\s/, 1)[0]!.toLowerCase()
    return slashCommands.value.some(c => c.literal === head)
  }

  /** What this page has sent that the server may not list yet, the newest first. */
  function sending(): SentPrompt[] {
    return messages.value
      .filter(m => m.role === 'user' && m.id == null && m.messageKind == null && !m._local
        && !!m.content?.trim() && !isCommand(m.content))
      .map(m => ({ text: m.content!, sentAt: m.createdAt }))
      .reverse()
  }

  /** The newest first, or null when the server did not answer. */
  async function read(): Promise<SentPrompt[] | null> {
    const own = sending()
    let saved: SentPrompt[] = []
    if (conversationId.value != null) {
      try {
        saved = await $fetch<SentPrompt[]>(`/api/conversations/${conversationId.value}/prompts`)
      }
      catch {
        return null
      }
    }
    const seen = new Set<string>()
    return [...own, ...saved].filter(({ text }) => !seen.has(text) && seen.add(text))
  }

  // ── /history ──

  const prompts = ref<SentPrompt[] | null>([])
  const loading = ref(false)
  const loads = useLatestRequest()

  async function load() {
    const token = loads.begin()
    loading.value = true
    const answer = await read()
    if (!loads.isCurrent(token)) return
    prompts.value = answer
    loading.value = false
  }

  // Read again each time the list opens, and sync, so the list the same keystroke opens already says it is loading.
  watch([() => isHistoryArgumentContext(input.value), conversationId], ([open]) => {
    if (open) void load()
  }, { flush: 'sync' })

  // ── The arrow keys ──

  /** The history being walked: `at` is the message in the box, and `draft` what the box held before the first. */
  let walk: { conversationId: number | null, prompts: SentPrompt[], at: number, draft: string } | null = null
  // One step at a time, so a second press during the first one's read moves on from it.
  let steps: Promise<void> = Promise.resolve()

  /** Whether the box holds a message the arrow keys brought back, unchanged. */
  function recalled(): boolean {
    return walk !== null && walk.conversationId === conversationId.value && walk.prompts[walk.at]?.text === input.value
  }

  async function show(text: string) {
    input.value = text
    await nextTick()
    const el = chatInput.value
    if (!el) return
    autoResize()
    el.setSelectionRange(el.value.length, el.value.length)
    el.scrollTop = el.scrollHeight
  }

  async function older() {
    if (!recalled()) {
      const draft = input.value
      const from = conversationId.value
      const found = (await read())?.filter(p => p.text !== draft)
      // Typing or opening another conversation during the read wins over the key.
      if (!found?.length || input.value !== draft || conversationId.value !== from) return
      walk = { conversationId: from, prompts: found, at: -1, draft }
    }
    const next = walk!.prompts[walk!.at + 1]
    if (!next) return
    walk!.at++
    await show(next.text)
  }

  async function newer() {
    if (!recalled()) return
    const { prompts, at, draft } = walk!
    if (at === 0) walk = null
    else walk!.at--
    await show(at === 0 ? draft : prompts[at - 1]!.text)
  }

  /**
   * An arrow key with no menu open. Up brings back the message sent before from the start of the text or an empty box,
   * and both keys go on while a message brought back is unchanged with the caret still at its end. Anywhere else the key
   * moves the caret, so a text of several lines stays editable.
   */
  function onArrow(event: KeyboardEvent) {
    const el = chatInput.value
    if (!el || event.isComposing || event.shiftKey || event.altKey || event.ctrlKey || event.metaKey) return
    const caret = el.selectionStart
    if (caret !== el.selectionEnd) return
    const walking = recalled() && caret === el.value.length
    if (event.key === 'ArrowUp') {
      if (caret === 0 || walking) {
        event.preventDefault()
        steps = steps.then(older)
      }
      else {
        toStartFromFirstLine(el, caret)
      }
    }
    else if (event.key === 'ArrowDown' && walking) {
      event.preventDefault()
      steps = steps.then(newer)
    }
  }

  /** From the first line, up puts the caret at the start on macOS and nowhere elsewhere, where no press would get past it. */
  function toStartFromFirstLine(el: HTMLTextAreaElement, caret: number) {
    setTimeout(() => {
      if (el.selectionStart === caret && el.selectionEnd === caret) el.setSelectionRange(0, 0)
    })
  }

  return { prompts, loading, onArrow, recalled }
}
