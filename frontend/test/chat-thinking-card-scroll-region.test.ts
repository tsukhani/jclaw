import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import ChatThinkingCard from '~/components/chat/ChatThinkingCard.vue'
import { regionMarks, stubScrollBoxes, type BoxSize } from './scroll-box'

const LABEL = 'Reasoning, scrolls up and down'
const LONG = Array.from({ length: 30 }, (_, i) => `Step ${i + 1}: weigh the next option.`).join('\n\n')

function props(o: Record<string, unknown> = {}) {
  return {
    collapsed: false,
    headerLabel: 'Thought for 3s',
    copied: false,
    reasoning: LONG,
    agentId: null as number | null,
    isStreaming: false,
    streamHtml: '',
    ...o,
  }
}

// The card caps its body at 320 px (max-h-80): thirty reasoning steps at 390 px measured 2031 of 319 px.
let body: Partial<BoxSize>
let stub: ReturnType<typeof stubScrollBoxes>

beforeEach(() => {
  body = { scrollWidth: 275, clientWidth: 275 }
  stub = stubScrollBoxes(el => el.hasAttribute('data-reasoning-body') ? body : undefined)
})

afterEach(() => stub.restore())

function heights(scroll: number, client: number) {
  body.scrollHeight = scroll
  body.clientHeight = client
}

const reasoningBody = (c: { find: (s: string) => { element: Element } }) => c.find('[data-reasoning-body]').element

describe('ChatThinkingCard reasoning taller than the card (JF-694)', () => {
  it('makes reasoning taller than the card a named region the keyboard can reach', async () => {
    heights(2031, 319)
    const c = await mountSuspended(ChatThinkingCard, { props: props() })
    expect(regionMarks(reasoningBody(c))).toEqual(['0', 'region', LABEL])
  })

  it('adds no tab stop to reasoning that fits, or overruns by a rounding pixel', async () => {
    for (const [scroll, client] of [[180, 180], [320, 319]] as const) {
      heights(scroll, client)
      const c = await mountSuspended(ChatThinkingCard, { props: props({ reasoning: 'Short thought.' }) })
      expect(regionMarks(reasoningBody(c)), `${scroll} of ${client} px`).toEqual([null, null, null])
      c.unmount()
    }
    heights(321, 319)
    const c = await mountSuspended(ChatThinkingCard, { props: props() })
    expect(regionMarks(reasoningBody(c))).toEqual(['0', 'region', LABEL])
  })

  it('makes short reasoning holding a table wider than the card a named region too', async () => {
    body = { scrollWidth: 416, clientWidth: 275, scrollHeight: 180, clientHeight: 180 }
    const c = await mountSuspended(ChatThinkingCard, { props: props({ reasoning: '| A | B |\n|---|---|\n| 1 | 2 |' }) })
    expect(regionMarks(reasoningBody(c))).toEqual(['0', 'region', LABEL])
  })

  it('marks the body of a long card the operator expands', async () => {
    heights(2031, 319)
    const c = await mountSuspended(ChatThinkingCard, { props: props({ collapsed: true }) })
    expect(c.find('[data-reasoning-body]').exists()).toBe(false)
    await c.setProps({ collapsed: false })
    expect(regionMarks(reasoningBody(c))).toEqual(['0', 'region', LABEL])
  })

  it('marks streaming reasoning once a chunk carries it past the cap, though the capped body never resized', async () => {
    heights(120, 120)
    const c = await mountSuspended(ChatThinkingCard, { props: props({ isStreaming: true, streamHtml: '<p>Step 1</p>' }) })
    expect(regionMarks(reasoningBody(c))).toEqual([null, null, null])

    heights(640, 319)
    await c.setProps({ streamHtml: '<p>Step 1</p><p>Step 2</p><p>Step 3</p>' })
    expect(regionMarks(reasoningBody(c))).toEqual(['0', 'region', LABEL])
  })

  it('adds the region when a narrower window makes the reasoning taller and takes it away when it widens again', async () => {
    heights(300, 300)
    const c = await mountSuspended(ChatThinkingCard, { props: props() })
    const el = reasoningBody(c)
    expect(stub.resize.observed).toContain(el)
    expect(regionMarks(el)).toEqual([null, null, null])

    heights(2031, 319)
    stub.resize.fire()
    expect(regionMarks(el)).toEqual(['0', 'region', LABEL])

    heights(300, 300)
    stub.resize.fire()
    expect(regionMarks(el)).toEqual([null, null, null])
  })

  it('stops watching the body once the card collapses', async () => {
    heights(2031, 319)
    const c = await mountSuspended(ChatThinkingCard, { props: props() })
    expect(stub.resize.disconnected).toBe(0)
    await c.setProps({ collapsed: true })
    expect(stub.resize.disconnected).toBe(1)
  })
})
