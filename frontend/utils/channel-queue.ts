import type { QueuedMessageView } from '~/composables/useChatQueue'

const CHANNEL_NAMES: Record<string, string> = { telegram: 'Telegram', slack: 'Slack', whatsapp: 'WhatsApp' }

/** A conversation whose waiting messages are its senders', answered a batch at a time (JF-245): its Queue only lists them (JF-690). */
export function isChannelQueue(channel: string | null | undefined): boolean {
  return channel != null && Object.hasOwn(CHANNEL_NAMES, channel)
}

export function channelName(channel: string): string {
  return CHANNEL_NAMES[channel] ?? channel
}

/**
 * M1-31, M1-32: what the read-only Queue shows, in line order. A senders' group is one batch, answered as one reply; the
 * operator's own messages from Chat side by side form one group, though each runs as its own turn (D11).
 */
export type ChannelQueueGroup<T extends QueuedMessageView>
  = | { kind: 'senders', label: 'Next reply' | 'Then', items: T[] }
    | { kind: 'chat', items: T[] }

/**
 * Who sent a senders' group (JF-889): the one name its named messages share, null when none is named or two names
 * differ. A batch is one sender id's run, so an unnamed message in it is that sender's before their name was looked up
 * (JF-1246); two names still mean a heading could name one sender over another's words.
 */
export function groupSender(items: readonly QueuedMessageView[]): string | null {
  const names = new Set(items.map(item => item.senderName).filter((name): name is string => name != null))
  return names.size === 1 ? [...names][0]! : null
}

function groupKey(item: QueuedMessageView): string {
  if (item.fromChat) return 'chat'
  // A batch the server did not number runs alone.
  return item.batch == null ? `item-${item.id ?? item.position}` : `batch-${item.batch}`
}

export function channelQueueGroups<T extends QueuedMessageView>(line: readonly T[]): ChannelQueueGroup<T>[] {
  const groups: ChannelQueueGroup<T>[] = []
  let key: string | null = null
  for (const item of line) {
    const next = groupKey(item)
    const last = groups.at(-1)
    if (last && next === key) {
      last.items.push(item)
      continue
    }
    key = next
    // An unlisted result or wake waiting first takes turn 1, so the first group listed may not be the next reply.
    const isNext = item.batch != null ? item.batch === 1 : groups.length === 0
    groups.push(item.fromChat
      ? { kind: 'chat', items: [item] }
      : { kind: 'senders', label: isNext ? 'Next reply' : 'Then', items: [item] })
  }
  return groups
}

/** M1-31 in the transcript: the operator's own waiting message, and whether senders' replies run ahead of it. */
export function ownQueuedLabel(line: readonly QueuedMessageView[], index: number): string {
  const sendersAhead = line.slice(0, index).some(q => !q.fromChat && q.id != null)
  return sendersAhead ? 'Queued · runs as its own turn, after the guests’ replies' : 'Queued · runs as its own turn'
}
