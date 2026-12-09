/**
 * A side conversation's answer the operator included in its parent (JF-692, D22): a USER row of kind `side_answer`,
 * whose content is what the model was sent, the answer under a line naming the side, and whose metadata names the side
 * and holds the answer alone, which the transcript shows under a link to the side (M1-64).
 */
export interface IncludedAnswer {
  sideId: number
  title: string
  text: string
}

/** SideConversations.MESSAGE_KIND_INCLUDED. */
export const INCLUDED_KIND = 'side_answer'

export function includedOf(msg: { messageKind?: string | null, metadata?: unknown, content?: string | null }): IncludedAnswer | null {
  if (msg.messageKind !== INCLUDED_KIND) return null
  const meta = msg.metadata as { sideId?: unknown, title?: unknown, text?: unknown } | null | undefined
  if (typeof meta?.sideId !== 'number') return null
  return {
    sideId: meta.sideId,
    title: typeof meta.title === 'string' ? meta.title : '',
    text: typeof meta.text === 'string' ? meta.text : (msg.content ?? ''),
  }
}
