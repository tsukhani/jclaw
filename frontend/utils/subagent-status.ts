/** A subagent run's recorded status, as the run rows and their events name it. */
export type SubagentRunStatus = 'RUNNING' | 'COMPLETED' | 'FAILED' | 'KILLED' | 'TIMEOUT'

/** Status badge colours shared by the Subagents table and the dashboard, so a run reads the same in both. */
export const SUBAGENT_STATUS_BADGE: Record<SubagentRunStatus, string> = {
  RUNNING: 'bg-blue-100 dark:bg-blue-400/10 text-blue-700 dark:text-blue-300 border-blue-300 dark:border-blue-400/20',
  COMPLETED: 'bg-emerald-100 dark:bg-emerald-400/10 text-emerald-700 dark:text-emerald-400 border-emerald-300 dark:border-emerald-400/20',
  FAILED: 'bg-red-100 dark:bg-red-400/10 text-red-700 dark:text-red-400 border-red-300 dark:border-red-400/20',
  KILLED: 'bg-yellow-100 dark:bg-yellow-400/10 text-yellow-700 dark:text-yellow-400 border-yellow-300 dark:border-yellow-400/20',
  TIMEOUT: 'bg-orange-100 dark:bg-orange-400/10 text-orange-700 dark:text-orange-400 border-orange-300 dark:border-orange-400/20',
}

/** The badge's text colour alone, for the chat's Running work section, whose ended rows lead with their outcome word. */
export const SUBAGENT_STATUS_TEXT = Object.fromEntries(
  Object.entries(SUBAGENT_STATUS_BADGE).map(([status, classes]) =>
    [status, classes.split(' ').filter(c => /^(dark:)?text-/.test(c)).join(' ')]),
) as Record<SubagentRunStatus, string>
