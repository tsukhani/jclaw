import type { ConfigEntry } from '~/types/api'

/** How hard the coding agent's model thinks while it builds an app; tools.HarnessEffort reads the same values. */
export const APP_EFFORT_KEY = 'subagent.acp.appEffort'
export const EFFORT_LEVELS = ['low', 'medium', 'high', 'xhigh', 'max'] as const
/** Leaves the coding agent's own level. */
export const OWN_EFFORT = 'harness'

/** The level app builds run at, normalized the way the backend reads it: anything unknown runs at medium. */
export function appEffort(entries: readonly ConfigEntry[] | undefined): string {
  const v = (entries?.find(e => e.key === APP_EFFORT_KEY)?.value ?? '').trim().toLowerCase()
  return v === OWN_EFFORT || (EFFORT_LEVELS as readonly string[]).includes(v) ? v : 'medium'
}
