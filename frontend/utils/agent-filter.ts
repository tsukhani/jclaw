import type { Agent } from '~/types/api'

/**
 * The id of the agent an `agent:` filter names, matching the name whatever its case, or null when no agent has it.
 * A page shows no rows for null: sending nothing for the token instead drops the filter and lists every agent's rows
 * under it, and a filtered Delete all would then delete them all (JF-1018).
 */
export function agentIdForFilter(name: string, agents: readonly Pick<Agent, 'id' | 'name'>[] | null | undefined): number | null {
  const wanted = name.toLowerCase()
  return agents?.find(a => a.name.toLowerCase() === wanted)?.id ?? null
}
