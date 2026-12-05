/** The Activity rail's sections, top to bottom (D52). */
export const RAIL_SECTIONS = ['queue', 'background', 'btw'] as const
export type RailSectionName = typeof RAIL_SECTIONS[number]

/** Each section's collapse, per browser for every conversation (VA3): a map of section name to `open` or `closed`. */
export const RAIL_SECTIONS_STORAGE_KEY = 'jclaw-chat-rail-sections'
