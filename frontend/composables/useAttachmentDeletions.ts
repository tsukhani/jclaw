import { useEventBus } from '~/composables/useEventBus'
import { useLatestRequest } from '~/composables/useLatestRequest'
import { fetchDeletedAttachments } from '~/utils/attachment-deletions'

/**
 * Hands `apply` the uuids of the attachments of `conversationId`'s conversation deleted in any view (JF-934): each one
 * the `attachment.deleted` bus event names as it is deleted, whatever its row's age, and, on each (re)connect of the
 * bus, which replays no event, every one the conversation holds, so a delete made while the bus was away still shows.
 */
export function useAttachmentDeletions(
  conversationId: () => number | null,
  apply: (uuids: ReadonlySet<string>) => void,
): void {
  const bus = useEventBus()
  bus.onEvent('attachment.deleted', (data) => {
    const event = data as { conversationId?: unknown, uuid?: unknown } | null
    const id = conversationId()
    if (id == null || event?.conversationId !== id || typeof event.uuid !== 'string') return
    apply(new Set([event.uuid]))
  })

  const reads = useLatestRequest()
  async function catchUp() {
    const id = conversationId()
    if (id == null) return
    const read = reads.begin()
    let uuids: string[]
    try {
      uuids = await fetchDeletedAttachments(id)
    }
    catch (e) {
      console.error('Failed to read the deleted attachments:', e)
      return
    }
    if (!reads.isCurrent(read) || conversationId() !== id || !uuids.length) return
    apply(new Set(uuids))
  }
  bus.onOpen(() => void catchUp())
}
