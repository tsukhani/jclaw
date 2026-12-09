import { triggerRef, type Ref, type ShallowRef } from 'vue'
import { beforeOldestRow, fetchMessagesAfter, newRowsCursor } from '~/utils/conversation-messages'
import { mergeNewRows } from '~/utils/message-reconcile'
import { useLatestRequest } from '~/composables/useLatestRequest'
import type { Message } from '~/types/api'

export interface UseChatSavedRowsDeps {
  messages: ShallowRef<Message[]>
  selectedConvoId: Ref<number | null>
  /** From useChatSubagents — run on the rows of each subagent run a merge adds. */
  initSubagentCollapsedState: (msgs: Message[]) => void
  /** Runs each merge that changes the rows; the chat page's follows them down (useChatScroll.appendFollowing). */
  appendRows?: (append: () => void) => void
}

export interface MergeSavedRowsOptions {
  /** Which id-less rows may take a saved row's id; the running turn's bubble may not. */
  pairable?: (m: Message) => boolean
  /** A resync's reload: fetch from before the oldest shown row, rather than from the newest settled one. */
  full?: boolean
}

export interface UseChatSavedRows {
  /** Fetch the rows saved since the newest settled one and merge them in server order. */
  mergeSavedRows: (opts?: MergeSavedRowsOptions) => Promise<void>
  /** Whether the last merge held back a saved row for a send not yet answered. */
  holdingRows: () => boolean
}

/**
 * Brings the open conversation's saved rows into the chat (JCLAW-690 stage 5b). It fetches nothing on its own: the
 * conversation stream says when to (useChatStream), on a turn's init and terminal, on a reopen that finds no turn
 * running, and on a `rows` cue, which the server sends once it saves rows no turn's frames carry, a background
 * completion's notice or a task's web delivery among them (JF-208).
 */
export function useChatSavedRows(deps: UseChatSavedRowsDeps): UseChatSavedRows {
  const { messages, selectedConvoId, initSubagentCollapsedState } = deps
  const appendRows = deps.appendRows ?? ((append: () => void) => append())
  let holding = false
  // Merges can overlap; an older window landing last would hang moved calls back on a shown row.
  const merges = useLatestRequest()

  /**
   * Fetch the open conversation's newer rows and merge them through {@link mergeNewRows}: rows whose server id isn't
   * present locally go in server order, as a reload shows them, and a row already shown is brought to what the server
   * holds for it (its tool calls, their results, its attachments) in place, keeping its other client-only state
   * (thinkingCollapsed, _key on optimistic placeholders, etc.). Collapse defaults apply to the added rows alone.
   *
   * Id-less optimistic rows take their saved copies' ids first: without that step the server-side copies of those rows
   * (which carry ids the local set doesn't yet have) sail past the id match and get added as duplicates, producing the
   * "user prompt rendered twice" symptom on async-spawn turns.
   */
  async function mergeSavedRows(opts: MergeSavedRowsOptions = {}) {
    const convoId = selectedConvoId.value
    if (!convoId) return
    const merge = merges.begin()
    let fresh: Message[]
    try {
      // The full reload starts before every shown row: a window worked out from rows already hydrated can open after a
      // round whose calls a later row holds, and hydrating it alone would take those calls off that row.
      const after = opts.full ? beforeOldestRow(messages.value) : newRowsCursor(messages.value)
      fresh = await fetchMessagesAfter(convoId, after)
    }
    catch (e) {
      console.error('Failed to fetch the saved rows:', e)
      return
    }
    // A merge can land after the operator switched conversations, whose rows belong to the old one.
    if (!merges.isCurrent(merge) || selectedConvoId.value !== convoId) return
    holding = false
    if (!fresh.length) return
    const shownRuns = new Set<number>()
    for (const m of messages.value) {
      if (m.subagentRunId != null) shownRuns.add(m.subagentRunId)
    }
    // The window holds a running turn's earlier rounds too, and hydrating it hangs all their calls on its newest row:
    // the shown row that held them after the last merge must give them up, or each merge leaves one more block behind.
    // newRowsCursor starts the window after a settled row or before every shown one, so it hydrates whole.
    const { rows, additions, changed, held } = mergeNewRows(messages.value, fresh, opts.pairable)
    holding = held
    if (!changed) return
    const addedRuns = additions.filter(m => m.subagentRunId != null && !shownRuns.has(m.subagentRunId))
    appendRows(() => {
      messages.value = rows
      if (addedRuns.length) initSubagentCollapsedState(addedRuns)
      triggerRef(messages)
    })
  }

  return {
    mergeSavedRows,
    holdingRows: () => holding,
  }
}
