/**
 * A side conversation's answer the operator included in its parent (JF-692, D22): a USER row of kind `side_answer`,
 * whose content is what the model was sent, the answer under a line naming the side, and whose metadata names the side
 * and holds the answer alone, which the transcript shows under a link to the side (M1-64). Steered into a running reply,
 * its row takes the steer's kind and keeps this metadata, so it shows both labels (JF-205's and M1-64).
 */
export interface IncludedAnswer {
  sideId: number
  title: string
  text: string
}

/** SideConversations.MESSAGE_KIND_INCLUDED. */
export const INCLUDED_KIND = 'side_answer'

/** SideConversations.INCLUDED_FRAME's line above the answer, a blank line between them; a title may run over lines. */
const FRAME_LINE = /^From side conversation “([\s\S]*?)”:\n\n/

/** A request's kind as a queue view sends it: a waiting request's, null for a plain one; absent from the other views. */
export interface RequestKind {
  messageKind?: string | null
  metadata?: unknown
}

/**
 * The line naming its side that an included request opens with, without its colon, which the Queue lists it by (M1-14,
 * M1-20); null for any other request. A waiting request's kind says which it is; the running, Interrupted and Answered
 * views carry none, so theirs is read from the text.
 */
export function includedLine(text: string, kind: RequestKind = {}): string | null {
  const title = includedTitle(text, kind)
  return title == null ? null : `From side conversation “${title}”`
}

/** The title of the side an included request came from, read as {@link includedLine} reads its line; null for any other. */
export function includedTitle(text: string, kind: RequestKind = {}): string | null {
  if (kind.messageKind !== undefined) return includedOf({ ...kind, content: text })?.title ?? null
  return FRAME_LINE.exec(text)?.[1] ?? null
}

const KINDS = new Set([INCLUDED_KIND, 'steer_redirect', 'steer_ask'])

/**
 * ConversationService.holdsSideAnswer: whether a USER row holds a side's answer the operator included, queued or steered
 * in, whose words are the side's, never the operator's, though the operator sent them.
 */
export function holdsSideAnswer(msg: { messageKind?: string | null, metadata?: unknown }): boolean {
  return msg.messageKind === INCLUDED_KIND || includedOf(msg) != null
}

/** M1-64's label, which a raw view or an export names an included answer by. */
export function includedLabel(included: IncludedAnswer): string {
  return `Included from side conversation “${included.title}”`
}

export function includedOf(msg: { messageKind?: string | null, metadata?: unknown, content?: string | null }): IncludedAnswer | null {
  if (!msg.messageKind || !KINDS.has(msg.messageKind)) return null
  const meta = msg.metadata as { sideId?: unknown, title?: unknown, text?: unknown } | null | undefined
  if (typeof meta?.sideId !== 'number') return null
  return {
    sideId: meta.sideId,
    title: typeof meta.title === 'string' ? meta.title : '',
    text: typeof meta.text === 'string' ? meta.text : (msg.content ?? ''),
  }
}
