/**
 * A tag as the server stores it (`ConversationTags.normalize`): trimmed, whitespace collapsed, lowercased. The server
 * decides; the page normalizes only so a typed duplicate, a prefix or a filter compares as the stored tag does.
 */
export function normalizeTag(raw: string): string {
  return raw.trim().replace(/\s+/gu, ' ').toLowerCase()
}
