import type { BackgroundItem } from '~/composables/useChatBackgroundWork'

/**
 * One background-work item as services.BackgroundWork.Item writes it on GET /api/conversations/{id}/background-work,
 * nulls included. The defaults are ApiConversationBackgroundWorkTest's running subagent run.
 */
export function bgItem(over: Partial<BackgroundItem> & Pick<BackgroundItem, 'kind' | 'id' | 'name'>): BackgroundItem {
  return {
    agentName: 'bwapi-helper',
    status: 'RUNNING',
    recordedStatus: 'RUNNING',
    startedAt: '2026-12-05T07:39:12Z',
    endedAt: null,
    elapsedMs: 48_000,
    outcome: null,
    stopping: false,
    chatWaits: false,
    thinking: false,
    quietMs: null,
    childConversationId: null,
    childAgentId: null,
    taskId: null,
    ...over,
  }
}

/** The same item once ended, 1:37 after it started. */
export function bgEnded(base: BackgroundItem, status: BackgroundItem['status'], recordedStatus: string, outcome: string | null): BackgroundItem {
  return { ...base, status, recordedStatus, endedAt: '2026-12-05T07:40:49Z', elapsedMs: 97_000, outcome }
}

export const research = bgItem({ kind: 'SUBAGENT', id: 41, name: 'research', childConversationId: 603, childAgentId: 91 })
export const crawl = bgItem({ kind: 'SCRAPE', id: 7, name: 'https://held.test/', agentName: 'bwapi', elapsedMs: 2_000 })
export const digest = bgItem({ kind: 'TASK', id: 12, name: 'nightly-digest', agentName: 'bwapi', elapsedMs: 21_000, taskId: 5 })
export const hook = bgItem({ kind: 'CODING', id: 418, name: 'Fix the cert-renewal hook', childConversationId: 604, childAgentId: 92, elapsedMs: 252_000 })
