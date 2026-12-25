import type { ToolCall } from '~/types/api'

/**
 * The images a turn's MCP tools returned, shown on its reply as the `browser` tool's screenshot is (JF-840). The model
 * gets each one as JF-828 sends it, so the chat adds them here rather than in any text the model reads again.
 */

/** `agents.ToolImages.FILE_LINE_PREFIX`: the line a tool result gains for each image it returned that JClaw read. */
const FILE_LINE_PREFIX = '[Tool image saved in your workspace: '
/**
 * A line naming a file in `agents.ToolImages.FOLDER`. The name keeps to the characters `ToolImages` writes, so a tool's
 * text cannot point the chat outside that folder. A screenshot is saved there too, but its result's own
 * `![Screenshot](…)` already puts it on the reply, so `withToolImages` adds nothing for it.
 */
const MCP_IMAGE_LINE = /^\[Tool image saved in your workspace: (tool-images\/[\w-][\w.-]*)\]$/gm

// Each row re-renders on every streamed token, and a long transcript's tool results run to megabytes.
const parsed = new WeakMap<ToolCall, { text: string, files: string[] }>()

function filesOf(tc: ToolCall): string[] {
  const text = tc.resultText ?? ''
  const hit = parsed.get(tc)
  if (hit?.text === text) return hit.files
  const files = text.includes(FILE_LINE_PREFIX) ? [...text.matchAll(MCP_IMAGE_LINE)].map(m => m[1]!) : []
  parsed.set(tc, { text, files })
  return files
}

/** The workspace files of the images these calls' tools returned for the chat to add, in call order, each once. */
export function mcpImageFiles(toolCalls: readonly ToolCall[]): string[] {
  const files: string[] = []
  for (const tc of toolCalls) {
    // Its image is already on the reply, as the call's own attachment.
    if (tc.name === 'generate_image') continue
    for (const file of filesOf(tc)) {
      if (!files.includes(file)) files.push(file)
    }
  }
  return files
}

// The patterns `agents.MessageDeduplicator` tells an embedded image from a link with.
const MARKDOWN_IMAGE = /!\[[^\]]*\]\(([^)]+)\)/g
const MARKDOWN_LINK_OR_IMAGE = /!?\[[^\]]*\]\(([^)]+)\)/g
const HTML_IMAGE = /<img\s[^>]*?src\s*=\s*["']?([^"'\s>]+)/gi
const HTML_ANCHOR = /<a\s[^>]*?href\s*=\s*["']?([^"'\s>]+)/gi

function fileName(path: string): string {
  const url = path.startsWith('<') && path.endsWith('>') ? path.slice(1, -1) : path
  return url.slice(url.lastIndexOf('/') + 1)
}

function namesIn(content: string, patterns: RegExp[]): Set<string> {
  return new Set(patterns.flatMap(p => [...content.matchAll(p)].map(m => fileName(m[1]!))))
}

/**
 * `content` with each of `files` it does not embed shown above it, and a download link under it for each it does not
 * link, as `MessageDeduplicator.buildImagePrefix` and `buildDownloadSuffix` place a screenshot on a web reply. A reply
 * that only names the file in its text still gets both.
 */
export function withToolImages(content: string, files: readonly string[], agentId: number): string {
  if (!files.length) return content
  const embedded = namesIn(content, [MARKDOWN_IMAGE, HTML_IMAGE])
  const linked = namesIn(content, [MARKDOWN_LINK_OR_IMAGE, HTML_IMAGE, HTML_ANCHOR])
  const url = (file: string) => `/api/agents/${agentId}/files/${file}`
  const images = files.filter(f => !embedded.has(fileName(f))).map(f => `![Image](${url(f)})`)
  const downloads = files.filter(f => !linked.has(fileName(f))).map(f => `[download Image](${url(f)})`)
  return (images.length ? images.join('\n\n') + '\n\n' : '')
    + content
    + (downloads.length ? '\n\n' + downloads.join('\n\n') : '')
}
