import { describe, it, expect } from 'vitest'
import { QUOTE_KIND_LABELS, quoteFor, splitQuotedReply } from '~/utils/quoted-reply'
import type { Message } from '~/types/api'

function msg(o: Partial<Message>): Message {
  return { id: 1, role: 'user', content: '', createdAt: '2026-09-25T00:00:00Z', ...o } as Message
}

describe('splitQuotedReply (JCLAW-1299)', () => {
  it('splits the server\'s block from the reply under it', () => {
    expect(splitQuotedReply('[Replying to a reminder this bot sent]\n> line one\n>\n> line three\n\nmy reply'))
      .toEqual({ label: 'Replying to a reminder this bot sent', quoted: 'line one\n\nline three', reply: 'my reply' })
  })

  it('reads a partial quote', () => {
    expect(splitQuotedReply('[Quoting part of a message from Bob]\n> ship it\n\nwhen?')?.label)
      .toBe('Quoting part of a message from Bob')
  })

  it('reads a source that holds a bracket, as a display name can', () => {
    expect(splitQuotedReply('[Quoting part of a message from Bob [mod]]\n> ship it\n\non it'))
      .toEqual({ label: 'Quoting part of a message from Bob [mod]', quoted: 'ship it', reply: 'on it' })
  })

  it('keeps a group reply\'s sender tag on the reply', () => {
    expect(splitQuotedReply('[Replying to x]\n> q\n\n[Ada (id 42)]: why?')?.reply).toBe('[Ada (id 42)]: why?')
  })

  it('reads a block with no words under it', () => {
    expect(splitQuotedReply('[Replying to x]\n> q')).toEqual({ label: 'Replying to x', quoted: 'q', reply: '' })
  })

  it.each([
    ['plain text', 'hello'],
    ['a bracketed line that is not a quote header', '[note]\n> not ours'],
    ['a header with no quoted lines', '[Replying to x]\nno quote'],
    ['nothing', null],
  ])('finds no block in %s', (_label, content) => {
    expect(splitQuotedReply(content)).toBeNull()
  })
})

describe('quoteFor (JCLAW-1299)', () => {
  it('names what the reply quotes by who wrote it', () => {
    expect(quoteFor(msg({ role: 'assistant', content: 'a' })).kind).toBe('assistant')
    expect(quoteFor(msg({ role: 'user', content: 'u' })).kind).toBe('user')
    expect(quoteFor(msg({ role: 'user', content: 'd', messageKind: 'subagent_send' })).kind).toBe('delivered')
  })

  it('quotes a request steered in as an Ask by the operator\'s words, not the framing the model was sent (JF-205)', () => {
    const ask = msg({ messageKind: 'steer_ask', metadata: { text: 'Only staging.' },
      content: 'The operator asked this while you were working. Answer it, then carry on.\n\nQuestion: Only staging.' })
    expect(quoteFor(ask)).toEqual({ kind: 'user', text: 'Only staging.' })
  })

  it('quotes an included side answer as the side\'s, by the answer its bubble shows, never as the operator\'s message (JF-692)', () => {
    const meta = { sideId: 9306, title: 'Find the hook', text: 'The deploy hook reloads nginx.' }
    const included = msg({ role: 'user', messageKind: 'side_answer', metadata: meta,
      content: 'From side conversation “Find the hook”:\n\nThe deploy hook reloads nginx.' })
    const steered = msg({ role: 'user', messageKind: 'steer_redirect', metadata: meta,
      content: 'From side conversation “Find the hook”:\n\nThe deploy hook reloads nginx.' })
    expect([quoteFor(included), quoteFor(steered)]).toEqual([
      { kind: 'side_answer', text: 'The deploy hook reloads nginx.' },
      { kind: 'side_answer', text: 'The deploy hook reloads nginx.' },
    ])
    expect(QUOTE_KIND_LABELS.side_answer).toBe('Replying to a side conversation\'s answer')
  })

  it('quotes a background completion\'s notice as a delivered message, never as the operator\'s (JF-784)', () => {
    const notices = [
      msg({ role: 'user', messageKind: 'subagent_announce', content: 'Subagent "dig" finished.' }),
      msg({ role: 'user', messageKind: 'task_run_result', content: 'Task "digest" ran.' }),
      msg({ role: 'user', messageKind: 'scrape_job_complete', content: 'Scrape job 7 finished.' }),
    ]
    expect(notices.map(quoteFor)).toEqual([
      { kind: 'delivered', text: 'Subagent "dig" finished.' },
      { kind: 'delivered', text: 'Task "digest" ran.' },
      { kind: 'delivered', text: 'Scrape job 7 finished.' },
    ])
    expect(QUOTE_KIND_LABELS.delivered).toBe('Replying to a delivered message')
  })

  it('still quotes the operator\'s own message, with or without a kind of its own, as theirs', () => {
    expect(quoteFor(msg({ role: 'user', content: 'u', messageKind: null })).kind).toBe('user')
    expect(quoteFor(msg({ role: 'user', content: 'u', messageKind: 'stop_marker' })).kind).toBe('user')
  })

  it('quotes a reply by its own words, never nesting the block it carried', () => {
    expect(quoteFor(msg({ content: '[Replying to x]\n> earlier\n\nmy words' })).text).toBe('my words')
  })
})
