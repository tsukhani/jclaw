import type { Message } from '~/types/api'

/** Flags deleted each attachment of `rows` whose uuid `uuids` holds; true when one of them was not already. */
export function markAttachmentsDeleted(rows: readonly Message[], uuids: ReadonlySet<string>): boolean {
  let changed = false
  for (const row of rows) {
    for (const att of row.attachments ?? []) {
      if (att.deleted || !uuids.has(att.uuid)) continue
      att.deleted = true
      changed = true
    }
  }
  return changed
}

/** The uuids of a conversation's attachments deleted from the workspace, oldest first. */
export async function fetchDeletedAttachments(conversationId: number): Promise<string[]> {
  return await $fetch<string[]>(`/api/conversations/${conversationId}/deleted-attachments`) ?? []
}
