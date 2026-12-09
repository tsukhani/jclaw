import { includedLabel, includedOf } from '~/utils/included-answer'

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
  const form = formOf(msg.messageKind)
  if (!form) return null
  const meta = msg.metadata as { text?: unknown } | null | undefined
  const text = typeof meta?.text === 'string' ? meta.text : (msg.content ?? '')
  return { form, label: LABELS[form], text }
}

function formOf(kind: string | null | undefined): SteeredMessage['form'] | null {
  if (kind === 'steer_redirect') return 'redirect'
  if (kind === 'steer_ask') return 'ask'
  return null
}

/**
 * The words a message's Copy, Reply and Edit & resubmit act on, the ones its bubble shows: for a steered row the
 * operator's, for an included side answer the answer (JF-692), never the framing the model read.
 */
export function wordsOf(msg: { messageKind?: string | null, metadata?: unknown, content?: string | null }): string {
  return steeredOf(msg)?.text ?? includedOf(msg)?.text ?? msg.content ?? ''
}

/**
 * The labels a raw view or an export names a USER row by after its role, as its bubble shows them: Steer's form, and
 * M1-64's for a side's included answer, so the side's words never read as the operator's.
 */
export function requestLabels(msg: { messageKind?: string | null, metadata?: unknown, content?: string | null }): string[] {
  const labels: string[] = []
  const steered = steeredOf(msg)
  if (steered) labels.push(steered.label)
  const included = includedOf(msg)
  if (included) labels.push(includedLabel(included))
  return labels
}

export function isSteered(msg: object): boolean {
  const kind = (msg as { messageKind?: unknown }).messageKind
  return kind === 'steer_redirect' || kind === 'steer_ask'
}
