import type { OutlinePrompt } from '~/types/api'
import { zonedClock, fullTime, sameDay } from '~/utils/outline-time'

/** M1 D43: American spelling, as every UI string; the ticket's British spelling is a quote. */
export const LATEST_LABEL = 'Latest (not yet summarized)'

/** When the operator sent it (D40): a queued prompt's row is saved when its turn runs. */
export const sentAt = (prompt: OutlinePrompt): string => prompt.receivedAt ?? prompt.createdAt

/** "2 attachments", the line an attachments-only prompt shows (D34). */
export function attachmentsLabel(count: number): string {
  return `${count} ${count === 1 ? 'attachment' : 'attachments'}`
}

/** The line a prompt shows: its first line, or its attachment count when it has no words. */
export const promptLine = (prompt: OutlinePrompt): string => prompt.line || attachmentsLabel(prompt.attachments.length)

/** D40: when a prompt that waited in the queue a minute or more ran; empty for any other. */
export function queuedUntil(prompt: OutlinePrompt, zone: string): string {
  if (!prompt.receivedAt || Date.parse(prompt.createdAt) - Date.parse(prompt.receivedAt) < 60_000) return ''
  const ran = sameDay(prompt.receivedAt, prompt.createdAt, zone) ? zonedClock(prompt.createdAt, zone) : fullTime(prompt.createdAt, zone)
  return `Queued until ${ran}`
}

/** The words a jump's announcement names its prompt by (D38): the line's first eight. */
export function promptFirstWords(prompt: OutlinePrompt): string {
  const words = promptLine(prompt).split(' ')
  return words.length > 8 ? `${words.slice(0, 8).join(' ')}…` : words.join(' ')
}
