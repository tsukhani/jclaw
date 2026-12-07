import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import ChatMessage from '~/components/chat/ChatMessage.vue'
import ChatSubagentRow from '~/components/chat/ChatSubagentRow.vue'
import ChatThinkingCard from '~/components/chat/ChatThinkingCard.vue'
import ConversationReply from '~/components/ConversationReply.vue'
import ConversationSummaryMarker from '~/components/ConversationSummaryMarker.vue'
import type { Message } from '~/types/api'
import { renderMarkdownStreaming } from '~/utils/chat-markdown'
import { equationMarks, katexTex, regionMarks, stubScrollBoxes, type BoxSize } from './scroll-box'

const LABEL = 'Equation, scrolls sideways'
const MARKED = ['0', 'region', LABEL]
const UNMARKED = [null, null, null]

const WIDE = String.raw`\int_0^1 x^2\,dx = \frac{1}{3}, \quad \sum_{k=1}^{n} \binom{n}{k} = 2^n - 1`
const NARROW = 'E = mc^2'
const REPLY = String.raw`Inline $x_1^2 + \sqrt{y_{i,j}}$ and display:` + `\n\n$$${WIDE}$$\n\nthen\n\n$$${NARROW}$$\n\n`
  + String.raw`and $\left(\frac{a}{b}\right)^{2}$.`

// Each display equation's box, keyed by its TeX. In Chromium the wide one measured 291 of 277 px at 390 px, and 626 of
// 626 px, fitting, at 1440 px.
let equation: Map<string, Partial<BoxSize>>
let stub: ReturnType<typeof stubScrollBoxes>

beforeEach(() => {
  equation = new Map([[WIDE, { scrollWidth: 291, clientWidth: 277 }], [NARROW, { scrollWidth: 277, clientWidth: 277 }]])
  stub = stubScrollBoxes(el => el.classList.contains('katex-display') ? equation.get(katexTex(el)) : undefined)
})

afterEach(() => stub.restore())

function wide(scroll: number, client: number) {
  equation.set(WIDE, { scrollWidth: scroll, clientWidth: client })
}

function msg(o: Partial<Message> = {}): Message {
  return { id: 1, role: 'assistant', content: REPLY, createdAt: '2026-12-06T00:00:00Z', ...o } as Message
}

function chatProps(m: Message, o: Record<string, unknown> = {}) {
  return {
    msg: m,
    msgIdx: 0,
    renderToken: '',
    agentId: null,
    streaming: false,
    copiedMessageId: null,
    streamingMessageKey: null,
    streamContent: '',
    streamContentHtml: '',
    streamReasoningHtml: '',
    videoJobStatus: {},
    imageGenTurnKey: null,
    imageGenPercent: null,
    tokStatsHoverKey: null,
    runSlice: null,
    runLabel: '',
    runStatus: '',
    showModelSwitch: false,
    ...o,
  }
}

describe('a display equation wider than the Chat reply (JF-703)', () => {
  it('makes the equation a named region the keyboard can reach, and leaves one that fits and the reply box alone', async () => {
    const c = await mountSuspended(ChatMessage, { props: chatProps(msg()) })
    const box = c.find('.prose-chat').element
    expect(box.querySelectorAll('.katex')).toHaveLength(4)
    expect(equationMarks(box)).toEqual([[WIDE, MARKED], [NARROW, UNMARKED]])
    expect(regionMarks(box)).toEqual(UNMARKED)
  })

  it('adds no tab stop to an equation over by a rounding pixel, and marks one over by two', async () => {
    wide(278, 277)
    const fits = await mountSuspended(ChatMessage, { props: chatProps(msg()) })
    expect(equationMarks(fits.find('.prose-chat').element)).toEqual([[WIDE, UNMARKED], [NARROW, UNMARKED]])
    fits.unmount()

    wide(279, 277)
    const over = await mountSuspended(ChatMessage, { props: chatProps(msg()) })
    expect(equationMarks(over.find('.prose-chat').element)).toEqual([[WIDE, MARKED], [NARROW, UNMARKED]])
  })

  it('marks the equation when the window narrows past it and unmarks it when the window widens again', async () => {
    wide(626, 626)
    const c = await mountSuspended(ChatMessage, { props: chatProps(msg()) })
    const box = c.find('.prose-chat').element
    expect(equationMarks(box)).toEqual([[WIDE, UNMARKED], [NARROW, UNMARKED]])

    wide(291, 277)
    stub.resize.fire()
    expect(equationMarks(box)).toEqual([[WIDE, MARKED], [NARROW, UNMARKED]])

    wide(626, 626)
    stub.resize.fire()
    expect(equationMarks(box)).toEqual([[WIDE, UNMARKED], [NARROW, UNMARKED]])
  })

  it('marks an equation a streamed chunk adds, and rechecks it as the window resizes after', async () => {
    const streaming = msg({ content: '', _key: 'k1' } as Partial<Message>)
    const stream = (text: string) => ({ streamContent: text, streamContentHtml: renderMarkdownStreaming(text) })
    const c = await mountSuspended(ChatMessage, {
      props: chatProps(streaming, { streaming: true, streamingMessageKey: 'k1', ...stream('Working it out:') }),
    })
    const box = c.find('.prose-chat').element
    expect(equationMarks(box)).toEqual([])

    await c.setProps(stream(`Working it out:\n\n$$${WIDE}$$`))
    expect(equationMarks(box)).toEqual([[WIDE, MARKED]])

    wide(626, 626)
    stub.resize.fire()
    expect(equationMarks(box)).toEqual([[WIDE, UNMARKED]])
  })

  describe('with the KaTeX fonts still loading', () => {
    let fonts: EventTarget

    beforeEach(() => {
      fonts = new EventTarget()
      Object.defineProperty(document, 'fonts', { configurable: true, value: fonts })
    })

    afterEach(() => {
      Reflect.deleteProperty(document, 'fonts')
    })

    // On a fresh load in Chromium the equation first measured 277 of 277 px, before KaTeX's fonts arrived, and 291 of
    // 277 px once they had, with no resize between.
    it('marks the equation once the fonts that widen it finish loading', async () => {
      wide(277, 277)
      const c = await mountSuspended(ChatMessage, { props: chatProps(msg()) })
      const box = c.find('.prose-chat').element
      expect(equationMarks(box)).toEqual([[WIDE, UNMARKED], [NARROW, UNMARKED]])

      wide(291, 277)
      fonts.dispatchEvent(new Event('loadingdone'))
      expect(equationMarks(box)).toEqual([[WIDE, MARKED], [NARROW, UNMARKED]])
    })

    it('stops listening for fonts once the message leaves the page', async () => {
      wide(277, 277)
      const c = await mountSuspended(ChatMessage, { props: chatProps(msg()) })
      const box = c.find('.prose-chat').element
      c.unmount()

      wide(291, 277)
      fonts.dispatchEvent(new Event('loadingdone'))
      expect(equationMarks(box)).toEqual([[WIDE, UNMARKED], [NARROW, UNMARKED]])
    })
  })

  it('stops watching the equations once the message leaves the page', async () => {
    const c = await mountSuspended(ChatMessage, { props: chatProps(msg()) })
    expect(stub.resize.disconnected).toBe(0)
    c.unmount()
    // The reply box's observer and the equations'.
    expect(stub.resize.disconnected).toBe(2)
  })
})

const announce = (reply: string) => ({
  role: 'SYSTEM', content: '', messageKind: 'subagent_announce', metadata: { label: 'research', status: 'COMPLETED', reply, childConversationId: 8 },
}) as unknown as Message

const summary = (text: string) => ({
  compaction: { id: 3, rows: 12, summaryTokens: 400, model: 'ollama-cloud/gpt-oss:120b', summary: text, compactedAt: '2026-12-06T00:00:00Z', status: 'live' as const },
  number: 1,
  mergedInto: null,
  merges: [],
})

// Every other box that renders chat markdown: its root, mounted with the same reply.
const surfaces: Array<[string, () => Promise<Element>]> = [
  ['an agent-authored message in the Chat transcript', async () => {
    const c = await mountSuspended(ChatMessage, { props: chatProps(msg({ role: 'user', messageKind: 'subagent_send' } as Partial<Message>)) })
    return c.find('.prose-chat').element
  }],
  ['the subagent announce card', async () => {
    const c = await mountSuspended(ChatSubagentRow, { props: { msg: announce(REPLY), agentId: null } })
    return c.find('[data-testid="subagent-announce-card"] .prose-chat').element
  }],
  ['the reasoning card', async () => {
    const c = await mountSuspended(ChatThinkingCard, {
      props: { collapsed: false, headerLabel: 'Thought for 3s', copied: false, reasoning: REPLY, agentId: null, isStreaming: false, streamHtml: '' },
    })
    return c.find('[data-reasoning-body]').element
  }],
  ['a reply on the Conversations page', async () => {
    const c = await mountSuspended(ConversationReply, { props: { content: REPLY, agentId: null } })
    return c.find('[data-testid="message-body-rendered"]').element
  }],
  ['a summary marker', async () => {
    const c = await mountSuspended(ConversationSummaryMarker, { props: { marker: summary(REPLY), agentId: null, targeted: true } })
    return c.find('[data-testid="summary-marker-text"]').element
  }],
]

describe('a display equation wider than any chat markdown box (JF-703)', () => {
  it.each(surfaces)('makes the wide equation in %s a named region, and leaves the one that fits alone', async (_, mount) => {
    const root = await mount()
    expect(equationMarks(root)).toEqual([[WIDE, MARKED], [NARROW, UNMARKED]])
  })

  it('rechecks the equations in a summary marker as the window resizes, watching the marker\'s text', async () => {
    wide(626, 626)
    const c = await mountSuspended(ConversationSummaryMarker, { props: { marker: summary(REPLY), agentId: null, targeted: true } })
    const text = c.find('[data-testid="summary-marker-text"]').element
    expect(stub.resize.observed).toEqual([text])
    expect(equationMarks(text)).toEqual([[WIDE, UNMARKED], [NARROW, UNMARKED]])

    wide(291, 277)
    stub.resize.fire()
    expect(equationMarks(text)).toEqual([[WIDE, MARKED], [NARROW, UNMARKED]])

    c.unmount()
    expect(stub.resize.disconnected).toBe(1)
  })

  it('watches nothing in a box that holds no display equation', async () => {
    const c = await mountSuspended(ConversationSummaryMarker, {
      props: { marker: summary(String.raw`Only inline math: $x_1^2 + \sqrt{y_{i,j}}$.`), agentId: null, targeted: true },
    })
    expect(c.find('[data-testid="summary-marker-text"] .katex').exists()).toBe(true)
    expect(stub.resize.observed).toEqual([])
  })

  it('marks an equation streamed into the reasoning card', async () => {
    const props = { collapsed: false, headerLabel: 'Thinking', copied: false, reasoning: '', agentId: null, isStreaming: true }
    const c = await mountSuspended(ChatThinkingCard, { props: { ...props, streamHtml: renderMarkdownStreaming('Try a sum:') } })
    const body = c.find('[data-reasoning-body]').element
    expect(equationMarks(body)).toEqual([])

    await c.setProps({ streamHtml: renderMarkdownStreaming(`Try a sum:\n\n$$${WIDE}$$`) })
    expect(equationMarks(body)).toEqual([[WIDE, MARKED]])
  })
})
