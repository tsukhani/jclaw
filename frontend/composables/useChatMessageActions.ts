import { nextTick, ref, triggerRef, type Ref, type ShallowRef } from 'vue'
import type { Message, MessageAttachment, ToolCall } from '~/types/api'
import { includedOf } from '~/utils/included-answer'
import { isSteered, wordsOf } from '~/utils/steered-message'

/**
 * Per-message user actions (JCLAW-690 stage 5e; behaviour extracted verbatim
 * from pages/chat.vue). Copy, delete, edit, regenerate, and the thinking /
 * tool-call collapse toggles — everything the ChatMessage row emits back up.
 * Mutates the conversation's messages shallowRef in place (with triggerRef,
 * since it's shallow) and talks to the message/attachment DELETE endpoints;
 * regenerate/edit reach into the composer (input + autoResize) and the stream
 * (resendMessage), which are injected.
 */
export interface UseChatMessageActionsDeps {
  messages: ShallowRef<Message[]>
  selectedConvoId: Ref<number | null>
  streaming: Ref<boolean>
  input: Ref<string>
  chatInput: Ref<HTMLTextAreaElement | null>
  resendMessage: (text: string, files: File[]) => void
  autoResize: () => void
}

export interface UseChatMessageActions {
  /** Why the last regenerate stopped short, for the composer's error chip; null when it did not. */
  actionError: Ref<string | null>
  copiedMessageId: Ref<string | number | null>
  tokStatsHoverKey: Ref<string | number | null>
  copyMessage: (msg: Message) => Promise<void>
  copyReasoning: (msg: Message) => Promise<void>
  deleteMessage: (msg: Message) => Promise<void>
  deleteAttachment: (att: MessageAttachment) => Promise<void>
  editUserMessage: (msg: Message) => Promise<void>
  regenerateMessage: (msg: Message) => Promise<void>
  toggleThinking: (msg: Message) => void
  toggleToolCalls: (msg: Message) => void
  toggleToolCallExpansion: (tc: ToolCall) => void
}

export function useChatMessageActions(deps: UseChatMessageActionsDeps): UseChatMessageActions {
  const { messages, selectedConvoId, streaming, input, chatInput, resendMessage, autoResize } = deps

  // Per-bubble collapse toggle handler. Header label + default-collapse rules
  // live in ~/utils/thinking.ts (thinkingHeaderLabel, initCollapsedState) so
  // they are unit-testable without mounting the page.
  //
  // triggerRef is required because messages is a shallowRef — mutating a
  // property on a Message object inside the array does not trigger reactivity
  // on its own. The same applies to the tool-call toggles below.
  function toggleThinking(msg: Message) {
    msg.thinkingCollapsed = !msg.thinkingCollapsed
    triggerRef(messages)
  }

  // JCLAW-170: tool-calls block collapse toggle. Mirrors the thinking card's
  // single-boolean collapse UX.
  function toggleToolCalls(msg: Message) {
    (msg as Message & { toolCallsCollapsed?: boolean }).toolCallsCollapsed
      = !(msg as Message & { toolCallsCollapsed?: boolean }).toolCallsCollapsed
    triggerRef(messages)
  }

  // JCLAW-170: per-call expand toggle. Each tool call inside the outer block
  // has its own collapsible body (chip grid or result text), independent of
  // the surrounding "N tool calls" accordion.
  function toggleToolCallExpansion(tc: ToolCall) {
    tc._expanded = !tc._expanded
    triggerRef(messages)
  }

  // Per-message "just copied" flash so the user gets visual feedback without a toast.
  const copiedMessageId = ref<string | number | null>(null)
  async function copyMessage(msg: Message) {
    try {
      // Copy the raw source — for assistant turns that means the markdown, not
      // the rendered HTML. Pasting into a doc or another chat stays faithful to
      // what the model actually produced.
      await navigator.clipboard.writeText(wordsOf(msg))
      copiedMessageId.value = msg.id ?? msg._key ?? null
      setTimeout(() => {
        if (copiedMessageId.value === (msg.id ?? msg._key ?? null)) copiedMessageId.value = null
      }, 1200)
    }
    catch (e) {
      console.error('Failed to copy message:', e)
    }
  }

  // Copy the reasoning body only (not the final response). Namespaced key so the
  // per-message flash doesn't clash with copyMessage on the same row.
  async function copyReasoning(msg: Message) {
    if (!msg.reasoning) return
    try {
      await navigator.clipboard.writeText(msg.reasoning)
      const key = `reason:${msg.id ?? msg._key}`
      copiedMessageId.value = key
      setTimeout(() => {
        if (copiedMessageId.value === key) copiedMessageId.value = null
      }, 1200)
    }
    catch (e) {
      console.error('Failed to copy reasoning:', e)
    }
  }

  /**
   * The index of the request whose turn holds the row at {@code fromIdx}, or -1. A request steered into a reply
   * joined the turn of the one before it, so it is passed over, unless no request of the turn's own is left: then the
   * first steered one, found before the scan reaches the turn before, whose rows are not this turn's to delete. An
   * inline subagent's rows sit inside the turn that spawned it: its request is not the operator's, and its reply does
   * not end the turn before.
   */
  function findPriorUserMessageIdx(fromIdx: number): number {
    let steered = -1
    for (let i = fromIdx - 1; i >= 0; i--) {
      const m = messages.value[i]!
      if (m.subagentRunId != null) continue
      // A loaded turn's call rows carry no text, so a reply with some is the end of the turn before.
      if (steered >= 0 && m.role === 'assistant' && m.content) return steered
      if (m.role !== 'user') continue
      if (!isSteered(m)) return i
      steered = i
    }
    return steered
  }

  const actionError = ref<string | null>(null)
  const { mutate } = useApiMutation()
  const { saveError, attempt } = useSaveAttempt()

  /**
   * Deletes messages [startIdx..end) newest first, dropping each from the transcript once the server
   * confirms it, so a failure part-way leaves the transcript matching the server. Resolves false, with
   * {@code actionError} set, when a message could not be deleted.
   */
  async function deleteServerMessagesFrom(convoId: number, startIdx: number): Promise<boolean> {
    try {
      for (let i = messages.value.length - 1; i >= startIdx; i--) {
        const m = messages.value[i]!
        if (m.id) {
          const ok = await attempt(() => $fetch(`/api/conversations/${convoId}/messages/${m.id}`, { method: 'DELETE' }))
          // Already gone is what the rewind wants; any other failure leaves the model reading this message.
          if (!ok && saveError.value?.status !== 404) {
            actionError.value = saveError.value!.message
            return false
          }
        }
        messages.value.splice(i, 1)
      }
      return true
    }
    finally {
      triggerRef(messages)
    }
  }

  /**
   * The files sent with {@code request}, read back from the server, or null with {@code actionError} set when one could
   * not be. One the operator deleted from the workspace is left out.
   */
  async function filesOf(request: Message): Promise<File[] | null> {
    const files: File[] = []
    for (const att of request.attachments ?? []) {
      if (att.deleted) continue
      try {
        const bytes = await $fetch<Blob>(`/api/attachments/${att.uuid}`, { responseType: 'blob' })
        files.push(new File([bytes], att.originalFilename, { type: att.mimeType }))
      }
      catch (e) {
        console.error('Failed to read an attachment:', e)
        actionError.value = `“${att.originalFilename}” could not be read, so nothing was sent again.`
        return null
      }
    }
    return files
  }

  /** What {@code request} said and the files it carried, or null with {@code actionError} set when it cannot be sent again. */
  async function contentsOf(request: Message): Promise<{ words: string, files: File[] } | null> {
    const words = wordsOf(request)
    const files = await filesOf(request)
    if (!files) return null
    if (!words.trim() && !files.length) {
      actionError.value = 'The files of this message were deleted, so there is nothing to send again.'
      return null
    }
    return { words, files }
  }

  /**
   * Regenerate the assistant's response to the last user prompt. Semantically
   * equivalent to "rewind to the user message, re-send it". Deletes the user +
   * assistant pair (and anything after) both server-side and locally, then
   * sends the user's original text and files again so the backend runs a
   * fresh turn against the pre-existing conversation history. The files are read
   * first, since the server deletes them with the message.
   *
   * An included side answer, queued or steered into a reply, is sent again by the server from its own row instead, so
   * the request keeps its kind and the transcript its label (JF-692): Chat's send would save the answer alone as the
   * operator's words. The server deletes the rows from the answer on only once its line has room, so a refusal leaves
   * the reply and focus on its Regenerate; once sent, that control is gone, so focus goes to the composer, as Chat's
   * send leaves it.
   */
  async function regenerateMessage(msg: Message) {
    if (streaming.value) return
    const convoId = selectedConvoId.value
    const idx = messages.value.indexOf(msg)
    if (idx < 0) return
    const userIdx = findPriorUserMessageIdx(idx)
    if (userIdx < 0) return
    const request = messages.value[userIdx]!
    actionError.value = null
    if (convoId && request.id && includedOf(request)) {
      const sent = await attempt(() => $fetch(`/api/conversations/${convoId}/messages/${request.id}/requeue`, { method: 'POST' }))
      if (!sent) {
        const refused = saveError.value!
        // M1-69's wording: only the operator can make room in a full line.
        actionError.value = refused.code === 'queue_full'
          ? `${refused.message.replace(/\.$/, '')}. Cancel or run one first.`
          : refused.message
        return
      }
      messages.value = messages.value.slice(0, userIdx)
      await nextTick()
      chatInput.value?.focus()
      return
    }
    const contents = await contentsOf(request)
    if (!contents) return
    // Reading the files takes time, in which the operator can open another chat or a merge can move the rows.
    const startIdx = messages.value.findIndex(m => m === request || (m.id != null && m.id === request.id))
    if (startIdx < 0 || streaming.value || selectedConvoId.value !== convoId) return
    if (convoId && !(await deleteServerMessagesFrom(convoId, startIdx))) return
    messages.value = messages.value.slice(0, startIdx)
    await nextTick()
    resendMessage(contents.words, contents.files)
  }

  // Per-message hover state for the tok/s statistics popover. Stores the
  // currently-open message's id/_key so only one popover is visible at a
  // time; v-for rows bind their individual open state off this ref.
  const tokStatsHoverKey = ref<string | number | null>(null)

  async function deleteMessage(msg: Message) {
    // Skip mid-stream placeholders that have no server-side row yet — the
    // outer stop-streaming path already handles those.
    if (!msg.id) return
    const convoId = selectedConvoId.value
    if (!convoId) return
    if (await mutate(`/api/conversations/${convoId}/messages/${msg.id}`, { method: 'DELETE' }) === null) return
    // Splice optimistically rather than refetching the whole transcript —
    // keeps the remaining messages' thinkingCollapsed / _thinkingDurationMs
    // bubble state intact (they're client-only refs that a refetch would lose).
    const idx = messages.value.findIndex(m => m.id === msg.id)
    if (idx >= 0) {
      messages.value.splice(idx, 1)
      triggerRef(messages)
    }
  }

  /**
   * JCLAW-209: delete a generated image's bytes from the workspace. Soft delete —
   * the server frees the on-disk file and flags the row, so the chip persists with
   * a "deleted from workspace" marker rather than vanishing. Flip the local flag
   * and triggerRef (messages is a shallowRef) instead of refetching the transcript.
   */
  async function deleteAttachment(att: MessageAttachment) {
    if (await mutate(`/api/attachments/${att.uuid}`, { method: 'DELETE' }) === null) return
    att.deleted = true
    triggerRef(messages)
  }

  async function editUserMessage(msg: Message) {
    if (streaming.value) return
    input.value = wordsOf(msg)
    await nextTick()
    const el = chatInput.value
    if (el) {
      autoResize()
      el.focus()
      el.setSelectionRange(el.value.length, el.value.length)
      el.scrollIntoView({ block: 'nearest', behavior: 'smooth' })
    }
  }

  return {
    actionError,
    copiedMessageId,
    tokStatsHoverKey,
    copyMessage,
    copyReasoning,
    deleteMessage,
    deleteAttachment,
    editUserMessage,
    regenerateMessage,
    toggleThinking,
    toggleToolCalls,
    toggleToolCallExpansion,
  }
}
