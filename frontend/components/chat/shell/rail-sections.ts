/** The Activity rail's sections, top to bottom: the agent's live plan first, then what waits, runs and was asked aside. */
export const RAIL_SECTIONS = ['checklist', 'queue', 'background', 'btw'] as const
export type RailSectionName = typeof RAIL_SECTIONS[number]

/** Each section's collapse, per browser for every conversation: a map of section name to `open` or `closed`. */
export const RAIL_SECTIONS_STORAGE_KEY = 'jclaw-chat-rail-sections'
