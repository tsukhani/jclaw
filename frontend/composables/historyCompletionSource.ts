import type { Ref } from 'vue'
import type { CompletionOption, CompletionSource } from '~/composables/useComposerCompleter'
import type { SentPrompt } from '~/types/api'
import { outlineCompactTime } from '~/utils/outline-time'

/** Completion source for `/history <words>` (JF-1740): find a message sent in this conversation and put it in the box. */

/** Literal that opens the history. Trailing space required, like /prompt. */
export const HISTORY_COMMAND_PREFIX = '/history '

/** How far into its line a match may sit before the row starts near it, so the cut row still shows it. */
const MATCH_IN_VIEW = 50
const BEFORE_MATCH = 20

export function isHistoryArgumentContext(text: string): boolean {
  return text.toLowerCase().startsWith(HISTORY_COMMAND_PREFIX)
}

function searchWords(text: string): string[] {
  return text.slice(HISTORY_COMMAND_PREFIX.length).toLowerCase().split(/\s+/).filter(Boolean)
}

/** The line of `text` a row shows: the first one holding a search word, else its first. */
export function historyLine(text: string, words: string[]): string {
  const lines = text.split('\n').map(line => line.trim()).filter(Boolean)
  for (const line of lines) {
    const at = Math.max(...words.map(word => line.toLowerCase().indexOf(word)))
    if (at < 0) continue
    return at > MATCH_IN_VIEW ? `…${line.slice(at - BEFORE_MATCH)}` : line
  }
  return lines[0] ?? ''
}

export interface HistorySourceDeps {
  /** The conversation's messages, the newest first; `null` when they could not be read. */
  prompts: Ref<SentPrompt[] | null>
  loading: Ref<boolean>
  /** The zone Settings shows times in; null until the server says, and the browser's stands in. */
  timezone: Ref<string | null>
}

export function historyCompletionSource({ prompts, loading, timezone }: HistorySourceDeps): CompletionSource {
  const status = (detail: string): CompletionOption[] => [{ value: '', detail, disabled: true }]
  return {
    id: 'history',
    ariaLabel: 'Messages sent in this conversation',
    blocksSend: text => isHistoryArgumentContext(`${text.trimEnd()} `),
    options: (text) => {
      if (!isHistoryArgumentContext(text)) return []
      // A status row rather than an empty list keeps the popup open, so Enter never sends the literal (JCLAW-1072).
      if (loading.value) return status('Loading messages…')
      if (prompts.value === null) return status('Could not load the messages')
      if (prompts.value.length === 0) return status('No messages sent in this conversation yet')
      const words = searchWords(text)
      const now = new Date()
      const zone = timezone.value ?? new Intl.DateTimeFormat().resolvedOptions().timeZone
      const found = prompts.value.flatMap((prompt, at) => {
        const lower = prompt.text.toLowerCase()
        if (!words.every(word => lower.includes(word))) return []
        return [{
          value: String(at),
          label: historyLine(prompt.text, words),
          detail: outlineCompactTime(prompt.sentAt, zone, now),
          prose: true,
        }]
      })
      return found.length ? found : status('No matching messages')
    },
    apply: (text, choice) => prompts.value?.[Number(choice.value)]?.text ?? text,
  }
}
