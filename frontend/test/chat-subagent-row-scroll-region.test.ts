import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import ChatSubagentRow from '~/components/chat/ChatSubagentRow.vue'
import type { Message } from '~/types/api'
import { regionMarks, stubScrollBoxes, type BoxSize } from './scroll-box'

const LABEL = 'Subagent reply, scrolls sideways'
const TABLE = '| Step | Owner | Started | Finished | Outcome | Ticket |\n|---|---|---|---|---|---|\n| Pull the log | ops-oncall | 09:02 | 09:14 | rotated | JF-1 |'

function announce(reply: string): Message {
  return { role: 'SYSTEM', content: '', messageKind: 'subagent_announce', metadata: { label: 'research', status: 'COMPLETED', reply, childConversationId: 8 } } as unknown as Message
}

// At 390 px the card's reply box is 275 px wide and a six-column table in it 416 px (JF-694's measurement).
let reply: Partial<BoxSize>
let stub: ReturnType<typeof stubScrollBoxes>

beforeEach(() => {
  reply = {}
  stub = stubScrollBoxes(el => el.classList.contains('prose-chat') ? reply : undefined)
})

afterEach(() => stub.restore())

function widths(scroll: number, client: number) {
  reply.scrollWidth = scroll
  reply.clientWidth = client
}

const replyBox = (c: { find: (s: string) => { element: Element } }) => c.find('[data-testid="subagent-announce-card"] .prose-chat').element

describe('ChatSubagentRow reply wider than the card (JF-694)', () => {
  it('makes a reply holding a table wider than the card a named region the keyboard can reach', async () => {
    widths(416, 275)
    const c = await mountSuspended(ChatSubagentRow, { props: { msg: announce(TABLE), agentId: null } })
    expect(c.find('[data-testid="subagent-announce-card"] .prose-chat table').exists()).toBe(true)
    expect(regionMarks(replyBox(c))).toEqual(['0', 'region', LABEL])
  })

  it('adds no tab stop to a reply that fits, or overruns by a rounding pixel', async () => {
    for (const [scroll, client] of [[275, 275], [276, 275]] as const) {
      widths(scroll, client)
      const c = await mountSuspended(ChatSubagentRow, { props: { msg: announce('Found 3 sources'), agentId: null } })
      expect(regionMarks(replyBox(c)), `${scroll} of ${client} px`).toEqual([null, null, null])
      c.unmount()
    }
    widths(277, 275)
    const c = await mountSuspended(ChatSubagentRow, { props: { msg: announce(TABLE), agentId: null } })
    expect(regionMarks(replyBox(c))).toEqual(['0', 'region', LABEL])
  })

  it('adds the region when the window narrows past the reply and takes it away when it widens again', async () => {
    widths(416, 560)
    const c = await mountSuspended(ChatSubagentRow, { props: { msg: announce(TABLE), agentId: null } })
    const box = replyBox(c)
    expect(stub.resize.observed).toContain(box)
    expect(regionMarks(box)).toEqual([null, null, null])

    widths(416, 275)
    stub.resize.fire()
    expect(regionMarks(box)).toEqual(['0', 'region', LABEL])

    widths(560, 560)
    stub.resize.fire()
    expect(regionMarks(box)).toEqual([null, null, null])
  })

  it('stops watching the reply once the card leaves the page', async () => {
    widths(416, 275)
    const c = await mountSuspended(ChatSubagentRow, { props: { msg: announce(TABLE), agentId: null } })
    expect(stub.resize.disconnected).toBe(0)
    c.unmount()
    expect(stub.resize.disconnected).toBe(1)
  })
})
