import type { ChatQuote, ChatQuoteKind, Message } from '~/types/api'
import { wordsOf } from '~/utils/steered-message'
import { holdsSideAnswer } from '~/utils/included-answer'

export const QUOTE_KIND_LABELS: Record<ChatQuoteKind, string> = {
  assistant: 'Replying to the agent',
  user: 'Replying to your message',
  delivered: 'Replying to a delivered message',
  reminder: 'Replying to a reminder',
  side_answer: 'Replying to a side conversation\'s answer',
}

/** The quoted block a reply carries at the start of its stored text, and the reply after it. */
export interface QuotedReplyParts {
  label: string
  quoted: string
  reply: string
}

// The server's QuotedReply.block: a bracketed source line, to its last "]" since a source can hold one, then every
// quoted line prefixed "> ".
const HEADER = /^\[((?:Replying to|Quoting part of) [^\n]*)\]\n/

export function splitQuotedReply(content: string | null | undefined): QuotedReplyParts | null {
  if (!content) return null
  const header = HEADER.exec(content)
  if (!header) return null
  const lines = content.slice(header[0].length).split('\n')
  let end = 0
  while (end < lines.length && (lines[end] === '>' || lines[end]!.startsWith('> '))) end++
  if (end === 0) return null
  const rest = lines.slice(end)
  if (rest[0] === '') rest.shift()
  return {
    label: header[1]!,
    quoted: lines.slice(0, end).map(line => line.slice(2)).join('\n'),
    reply: rest.join('\n'),
  }
}

/** The quote a Reply on {@code msg} starts; a message that itself quotes is quoted by its own words only. */
export function quoteFor(msg: Message): ChatQuote {
  const content = wordsOf(msg)
  return { kind: quoteKindOf(msg), text: splitQuotedReply(content)?.reply ?? content }
}

// A conversation_send delivery, and the notices BackgroundCompletion.post saves (a subagent's announce, a task run's
// report, a scrape job's completion): user-role rows whose words another agent or a job wrote, never the operator.
const DELIVERED_KINDS = new Set(['subagent_send', 'subagent_announce', 'task_run_result', 'scrape_job_complete'])

function quoteKindOf(msg: Message): ChatQuoteKind {
  if (msg.messageKind && DELIVERED_KINDS.has(msg.messageKind)) return 'delivered'
  if (holdsSideAnswer(msg)) return 'side_answer'
  return msg.role === 'assistant' ? 'assistant' : 'user'
}
