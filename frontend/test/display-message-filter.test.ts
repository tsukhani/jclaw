import { describe, it, expect } from 'vitest'
import { isBackgroundSubagentAnnounce, shouldDisplayMessage } from '~/utils/display-message-filter'

describe('shouldDisplayMessage (JCLAW-75 regression — reasoning must render live)', () => {
  it('keeps a streaming assistant message that has only reasoning (no content yet)', () => {
    // Exactly the in-flight case the bug report captured: reasoning has started
    // streaming but content hasn't. Before the fix this returned false, hiding
    // the live bubble until content eventually arrived.
    const msg = {
      role: 'assistant',
      _key: 'abc',
      id: null,
      content: '',
      reasoning: 'Considering the question...',
    }
    expect(shouldDisplayMessage(msg, true)).toBe(true)
  })

  it('filters a streaming placeholder that has neither content nor reasoning', () => {
    const msg = {
      role: 'assistant',
      _key: 'abc',
      id: null,
      content: '',
    }
    expect(shouldDisplayMessage(msg, true)).toBe(false)
  })

  it('keeps a streaming message once content arrives (unchanged pre-fix)', () => {
    const msg = {
      role: 'assistant',
      _key: 'abc',
      id: null,
      content: 'Hello',
    }
    expect(shouldDisplayMessage(msg, true)).toBe(true)
  })

  it('always drops tool messages regardless of streaming state', () => {
    const msg = { role: 'tool', content: 'tool result' }
    expect(shouldDisplayMessage(msg, true)).toBe(false)
    expect(shouldDisplayMessage(msg, false)).toBe(false)
  })

  it('keeps a persisted (id set) message even with empty content when not streaming', () => {
    // After streaming ends, genuinely-empty responses should still render so
    // the user sees the failure mode rather than a silently-dropped message.
    const msg = {
      role: 'assistant',
      _key: 'abc',
      id: 123,
      content: '',
      usage: { total: 5 },
    }
    expect(shouldDisplayMessage(msg, false)).toBe(true)
  })

  it('keeps a user message', () => {
    const msg = { role: 'user', content: 'Hi' }
    expect(shouldDisplayMessage(msg, false)).toBe(true)
  })

  it('keeps a prompt of attachments alone, saved or still sending while a reply streams', () => {
    const files = [{ uuid: 'a', originalFilename: 'incident-timeline.png' }]
    expect(shouldDisplayMessage({ role: 'user', id: 9, content: '', attachments: files }, false)).toBe(true)
    expect(shouldDisplayMessage({ role: 'user', _key: 'k', id: null, content: '', attachments: files }, true)).toBe(true)
  })

  it('filters a prompt with neither words nor attachments', () => {
    expect(shouldDisplayMessage({ role: 'user', id: 9, content: '', attachments: [] }, false)).toBe(false)
  })

  it('filters a message with nothing renderable', () => {
    const msg = { role: 'assistant' }
    expect(shouldDisplayMessage(msg, false)).toBe(false)
  })

  it('usage-only messages render (stream-end summary)', () => {
    const msg = {
      role: 'assistant',
      _key: 'abc',
      id: 123,
      usage: { total: 100 },
    }
    expect(shouldDisplayMessage(msg, false)).toBe(true)
  })

  it('keeps a streaming placeholder that has only tool calls, no content or reasoning yet (JCLAW-170)', () => {
    // When the model emits tool_calls before any content token, the assistant
    // placeholder has only the toolCalls array populated — the tool-calls UI
    // block should still render so the user sees live tool activity.
    const msg = {
      role: 'assistant',
      _key: 'abc',
      id: null,
      content: '',
      toolCalls: [{ id: 'call_a' }],
    }
    expect(shouldDisplayMessage(msg, true)).toBe(true)
  })
})

describe('isBackgroundSubagentAnnounce', () => {
  it('matches the system-role announce of a spawn nobody waited on, whatever the role\'s case', () => {
    expect(isBackgroundSubagentAnnounce({ role: 'system', messageKind: 'subagent_announce' })).toBe(true)
    expect(isBackgroundSubagentAnnounce({ role: 'SYSTEM', messageKind: 'subagent_announce' })).toBe(true)
  })

  it('leaves the user-role announce a waiting agent resumes on, and every other message', () => {
    expect(isBackgroundSubagentAnnounce({ role: 'user', messageKind: 'subagent_announce' })).toBe(false)
    expect(isBackgroundSubagentAnnounce({ role: 'system', messageKind: 'subagent_send' })).toBe(false)
    expect(isBackgroundSubagentAnnounce({ role: 'system', content: 'a system prompt' })).toBe(false)
  })
})
