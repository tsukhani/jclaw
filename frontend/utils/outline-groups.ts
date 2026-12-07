import type { ConversationOutline, OutlinePrompt, OutlineTopic, OutlineUnavailable } from '~/types/api'
import { LATEST_LABEL } from '~/utils/outline-prompt'

/** The key Latest's row and its fold go by; a topic's is `t-<id>`. */
export const LATEST_KEY = 'latest'

/** One of the outline's top-level rows: a topic, or Latest with every prompt after the last topic. */
export interface OutlineGroup {
  key: string
  topic: OutlineTopic | null
  heading: string
  from: number
  to: number
  prompts: OutlinePrompt[]
}

export const topicKey = (topic: OutlineTopic) => `t-${topic.id}`

/**
 * The outline's groups in order (JF-691): each topic with the prompts in its rows, then Latest from the row after the
 * last topic to the conversation's last row. Latest shows while it holds a prompt; always while no topic has come or the
 * outline has not loaded, as JF-232's outline was; and while a reply (`running`) or a summary runs, since only Latest
 * marks them (M1-49, M1-50) and a turn such as a background wake adds no prompt.
 */
export function outlineGroups(outline: ConversationOutline | null, running = false): OutlineGroup[] {
  const topics = outline?.topics ?? []
  const prompts = outline?.prompts ?? []
  const groups: OutlineGroup[] = topics.map(topic => ({
    key: topicKey(topic),
    topic,
    heading: topic.heading,
    from: topic.from,
    to: topic.to,
    prompts: prompts.filter(p => p.row >= topic.from && p.row <= topic.to),
  }))
  const after = topics.at(-1)?.to ?? 0
  const latest = prompts.filter(p => p.row > after)
  if (latest.length || !topics.length || running || outline?.summarizing) {
    groups.push({ key: LATEST_KEY, topic: null, heading: LATEST_LABEL, from: after + 1, to: outline?.rows ?? 0, prompts: latest })
  }
  return groups
}

/** Whether a group covers any row: Latest kept for a running reply may start past the last row. */
export const hasRows = (group: OutlineGroup) => group.to >= group.from && group.to > 0

/**
 * The group message `id` sits in, by the topics' first and last rows; any row after the last topic is Latest's. Null
 * when the outline lists no group.
 */
export function groupOf(groups: OutlineGroup[], id: number | null): OutlineGroup | null {
  if (!groups.length) return null
  if (id == null) return groups[0]!
  for (const g of groups) {
    if (g.topic && id <= g.topic.lastId) return g
  }
  return groups.find(g => !g.topic) ?? groups.at(-1)!
}

/**
 * The group to mark current: `currentGroup` when the page placed the row in view, else the group holding the prompt in
 * view.
 */
export function currentGroupKey(groups: OutlineGroup[], currentGroup: string | null, currentId: number | null): string | null {
  if (currentGroup != null) return currentGroup
  if (currentId == null) return null
  return groups.find(g => g.prompts.some(p => p.id === currentId))?.key ?? null
}

const REASONS: Record<OutlineUnavailable, string> = {
  compaction: 'Topic headings need a summary model. This agent\'s Compaction model is unavailable, so prompts stay listed here until it answers again.',
  compaction_and_agent: 'Topic headings need a summary model. This agent\'s Compaction model and its own model are both unavailable, so prompts stay listed here until one of them answers again.',
  router: 'Topic headings need a summary model. The router\'s summarize model is unavailable, so prompts stay listed here until it answers again.',
  agent: 'Topic headings need a summary model. This agent\'s model is unavailable, so prompts stay listed here until it answers again.',
  none: 'Topic headings need a summary model, and this agent has no model to ask, so prompts stay listed here.',
}

/** M1-47's tooltip and description: why no topic headings come. */
export const unavailableReason = (why: OutlineUnavailable): string => REASONS[why]
