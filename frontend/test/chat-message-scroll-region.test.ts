import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import ChatMessage from '~/components/chat/ChatMessage.vue'
import type { Message } from '~/types/api'
import { renderMarkdownStreaming } from '~/utils/chat-markdown'
import { regionMarks, stubScrollBoxes, type BoxSize } from './scroll-box'

const TABLE = '| Step | Owner | Started | Finished |\n|---|---|---|---|\n| Pull the log | ops | 09:02 | 09:14 |'
const LABEL = 'Reply content, scrolls sideways'

function msg(o: Partial<Message> = {}): Message {
  return { id: 1, role: 'assistant', content: TABLE, createdAt: '2026-07-10T00:00:00Z', ...o } as Message
}

function props(m: Message, o: Record<string, unknown> = {}) {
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

// The reply box's widths: 338 of 277 px is a four-column table on a 390 px phone, 626 of 626 px the same reply at
// 1440 px (JF-685's measurements).
let prose: Partial<BoxSize>
let stub: ReturnType<typeof stubScrollBoxes>

beforeEach(() => {
  prose = {}
  stub = stubScrollBoxes(el => el.classList.contains('prose-chat') ? prose : undefined)
})

afterEach(() => stub.restore())

function widths(scroll: number, client: number) {
  prose.scrollWidth = scroll
  prose.clientWidth = client
}

describe('ChatMessage reply box wider than its column (JF-685)', () => {
  it('makes a reply that overflows its column a named region the keyboard can reach', async () => {
    widths(338, 277)
    const c = await mountSuspended(ChatMessage, { props: props(msg()) })
    const box = c.find('.prose-chat')
    expect(box.find('table').exists()).toBe(true)
    expect(regionMarks(box.element)).toEqual(['0', 'region', LABEL])
  })

  it('adds no tab stop to a reply that fits, or overruns by a rounding pixel', async () => {
    for (const [scroll, client] of [[626, 626], [627, 626]] as const) {
      widths(scroll, client)
      const c = await mountSuspended(ChatMessage, { props: props(msg()) })
      expect(regionMarks(c.find('.prose-chat').element), `${scroll} of ${client} px`).toEqual([null, null, null])
      c.unmount()
    }
    widths(628, 626)
    const c = await mountSuspended(ChatMessage, { props: props(msg()) })
    expect(regionMarks(c.find('.prose-chat').element)).toEqual(['0', 'region', LABEL])
  })

  it('adds no tab stop to a math reply that fits its column, though KaTeX overruns the box\'s height', async () => {
    widths(277, 277)
    prose.scrollHeight = 148
    prose.clientHeight = 142
    const c = await mountSuspended(ChatMessage, { props: props(msg({ content: 'Then $\\left(\\frac{a}{b}\\right)^{2}$ holds.' })) })
    const box = c.find('.prose-chat')
    expect(box.find('.katex').exists()).toBe(true)
    expect(regionMarks(box.element)).toEqual([null, null, null])
  })

  it('adds the region when the window narrows past the reply and takes it away when it widens again', async () => {
    widths(626, 626)
    const c = await mountSuspended(ChatMessage, { props: props(msg()) })
    const box = c.find('.prose-chat').element
    expect(stub.resize.observed).toContain(box)

    widths(338, 277)
    stub.resize.fire()
    expect(regionMarks(box)).toEqual(['0', 'region', LABEL])

    widths(626, 626)
    stub.resize.fire()
    expect(regionMarks(box)).toEqual([null, null, null])
  })

  it('marks a streaming reply once a chunk widens it, though the box itself never resized', async () => {
    const streaming = msg({ content: '', _key: 'k1' } as Partial<Message>)
    const stream = (text: string) => ({ streamContent: text, streamContentHtml: renderMarkdownStreaming(text) })
    const c = await mountSuspended(ChatMessage, {
      props: props(streaming, { streaming: true, streamingMessageKey: 'k1', ...stream('') }),
    })
    expect(c.find('.prose-chat').exists()).toBe(false)

    widths(277, 277)
    await c.setProps(stream('Here is the timeline:'))
    expect(regionMarks(c.find('.prose-chat').element)).toEqual([null, null, null])

    widths(338, 277)
    await c.setProps(stream(`Here is the timeline:\n\n${TABLE}`))
    expect(regionMarks(c.find('.prose-chat').element)).toEqual(['0', 'region', LABEL])
  })

  it('stops watching the reply box once the message leaves the page', async () => {
    widths(338, 277)
    const c = await mountSuspended(ChatMessage, { props: props(msg()) })
    expect(stub.resize.disconnected).toBe(0)
    c.unmount()
    expect(stub.resize.disconnected).toBe(1)
  })
})
