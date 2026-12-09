/**
 * A request the operator steered into a running reply (JF-205): a USER row whose kind names its form. Its content is what
 * the model was sent, an Ask inside its framing, and `metadata.text` the operator's own words, which the transcript shows
 * under the form's label (M1-62, D15).
 */
export interface SteeredMessage {
  form: 'redirect' | 'ask'
  label: string
  text: string
}

const LABELS = { redirect: 'Redirected the reply', ask: 'Asked during the reply' } as const

export function steeredOf(msg: { messageKind?: string | null, metadata?: unknown, content?: string | null }): SteeredMessage | null {
  const form = msg.messageKind === 'steer_redirect' ? 'redirect' : msg.messageKind === 'steer_ask' ? 'ask' : null
  if (!form) return null
  const meta = msg.metadata as { text?: unknown } | null | undefined
  const text = typeof meta?.text === 'string' ? meta.text : (msg.content ?? '')
  return { form, label: LABELS[form], text }
}

/** The words a message's Copy, Reply and Edit & resubmit act on: for a steered row the operator's, never the framing. */
export function wordsOf(msg: { messageKind?: string | null, metadata?: unknown, content?: string | null }): string {
  return steeredOf(msg)?.text ?? msg.content ?? ''
}

export function isSteered(msg: object): boolean {
  const kind = (msg as { messageKind?: unknown }).messageKind
  return kind === 'steer_redirect' || kind === 'steer_ask'
}
