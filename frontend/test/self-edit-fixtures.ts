import type { JclawEditRecordMetadata, JclawEditRequest, McpElicitation, Message } from '~/types/api'

/** The checkout's top-level folders the dev list fixture names, as ApiJclawEditsControllerTest's request lists them. */
export const DEV_FOLDERS = [
  '.agents', '.claude', '.cursor', '.gradle', '.idea', '.sandcastle', '.vscode', 'app', 'bench', 'bin', 'build',
  'chrome-extension', 'conf', 'docs', 'evals', 'frontend', 'gradle', 'lib', 'precompiled', 'public', 'sidecar',
  'skills', 'test', 'tmp',
]

/** A request shaped as {@code JclawEditApprovals.Request.toMap} sends it. */
export function editRequest(overrides: Partial<JclawEditRequest> = {}): JclawEditRequest {
  return {
    id: 'req-1',
    conversationId: 5,
    recordId: 101,
    toolCallId: 'call-1',
    turn: 'turn-1',
    ordinal: 1,
    agent: 'main',
    task: 'Rename the setting shell.sandbox to subagent.acp.sandbox everywhere it is read.',
    harness: 'claude',
    harnessName: 'Claude Code',
    command: 'claude-agent-acp',
    checkout: '/Users/op/Programming/jclaw',
    writable: [
      { name: 'app', usedOutside: null },
      { name: 'conf', usedOutside: 'JClaw reads it when it next starts' },
      { name: 'frontend', usedOutside: null },
      { name: 'test', usedOutside: null },
    ],
    readOnly: [],
    ignoredReadOnly: 0,
    ignoredWritable: [],
    hidden: ['certs', 'data', 'logs', 'workspace'],
    hiddenOutside: ['/Users/op/.jclaw/backups'],
    writableOutside: ['/Users/op/.claude', '/Users/op/.claude.json', '/private/tmp', '/private/var/folders'],
    hiddenHome: ['.ssh', '.aws', '.gnupg', '.config/gcloud', '.kube', '.netrc'],
    developer: false,
    raisedAt: '2026-12-05T06:22:00Z',
    expiresAt: '2026-12-05T06:27:00Z',
    ...overrides,
  }
}

/** A transcript record row as {@code GET /api/conversations/{id}/messages} returns it. */
export function editRecord(id: number, metadata: Partial<JclawEditRecordMetadata> = {}): Message {
  return {
    id,
    role: 'system' as Message['role'],
    content: 'Waiting for the operator to approve a coding run that edits JClaw\'s own files.',
    messageKind: 'self_edit_approval',
    metadata: {
      state: 'pending',
      requestId: 'req-1',
      task: 'Rename the setting shell.sandbox to subagent.acp.sandbox everywhere it is read.',
      agent: 'main',
      harness: 'claude',
      harnessName: 'Claude Code',
      raisedAt: '2026-12-05T06:22:00Z',
      deadline: '2026-12-05T06:27:00Z',
      turn: 'turn-1',
      ordinal: 1,
      toolCallId: 'call-1',
      ...metadata,
    },
    createdAt: '2026-12-05T06:22:00Z',
  } as Message
}

export function elicitation(id: string, overrides: Partial<McpElicitation> = {}): McpElicitation {
  return {
    id,
    conversationId: 5,
    toolCallId: 'call-jira',
    server: 'jira',
    message: 'Which project should the issue go in?',
    requestedSchema: { type: 'object', properties: { project: { type: 'string', title: 'Project' } }, required: ['project'] },
    expiresAt: '2026-12-05T06:30:00Z',
    ...overrides,
  }
}

/** The clock reading the app shows for {@code iso}, so an assertion holds in any time zone the suite runs in. */
export function clock(iso: string): string {
  return new Date(iso).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })
}
