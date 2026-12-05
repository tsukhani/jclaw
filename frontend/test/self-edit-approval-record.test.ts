import { describe, it, expect, afterEach, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import SelfEditApprovalRecord from '~/components/chat/SelfEditApprovalRecord.vue'
import ChatMessage from '~/components/chat/ChatMessage.vue'
import { selfEditDockKey, type SelfEditDockContext, type SelfEditStanding } from '~/utils/self-edit'
import type { JclawEditRecordMetadata, Message } from '~/types/api'
import { clock, editRecord } from './self-edit-fixtures'

const mounted: Array<{ unmount: () => void }> = []
afterEach(() => {
  while (mounted.length) mounted.pop()!.unmount()
  vi.useRealTimers()
})

function dock(standing: SelfEditStanding = { held: false }, conversationId: number | null = 5): SelfEditDockContext {
  return { standing: () => standing, conversationId: () => conversationId }
}

async function mountRecord(msg: Message, context: SelfEditDockContext | null = dock()) {
  const component = await mountSuspended(SelfEditApprovalRecord, {
    props: { msg },
    global: context ? { provide: { [selfEditDockKey as symbol]: context } } : {},
  })
  mounted.push(component)
  return component
}

const part = (c: Awaited<ReturnType<typeof mountRecord>>, id: string) =>
  c.find(`[data-testid="chat-self-edit-record${id ? `-${id}` : ''}"]`)

describe('SelfEditApprovalRecord — the transcript\'s row', () => {
  it('shows a request the dock holds as waiting below, with the harness and the task', async () => {
    vi.useFakeTimers({ now: Date.parse('2026-12-05T06:23:00Z'), toFake: ['Date'] })
    const c = await mountRecord(editRecord(101), dock({ held: true, behind: null }))
    expect(part(c, '').attributes('data-state')).toBe('pending')
    expect(part(c, 'status').text()).toBe('Waiting for you')
    expect(part(c, 'status').classes()).toContain('bg-blue-50')
    expect(part(c, 'line').text()).toBe(`Approve or decline it below, by ${clock('2026-12-05T06:27:00Z')}.`)
    expect(part(c, 'task').text()).toBe('Claude Code · Rename the setting shell.sandbox to subagent.acp.sandbox everywhere it is read.')
    expect(part(c, 'run').exists()).toBe(false)
  })

  it('links an approved request to its run, opened over the conversation\'s runs', async () => {
    const c = await mountRecord(editRecord(101, { state: 'approved', runId: 418, answeredAt: '2026-12-05T06:24:00Z' }))
    expect(part(c, 'status').text()).toBe('Approved')
    expect(part(c, 'status').classes()).toContain('bg-emerald-50')
    expect(part(c, 'line').text()).toBe(`You approved it at ${clock('2026-12-05T06:24:00Z')}. Coding run #418 started in Claude Code.`)
    expect(part(c, 'run').text()).toBe('Open run #418')
    expect(part(c, 'run').attributes('href')).toBe('/subagents?parentConversationId=5&runId=418')
  })

  it('links no run when the page holds no conversation to open it from', async () => {
    const c = await mountRecord(editRecord(101, { state: 'approved', runId: 418 }), null)
    expect(part(c, 'run').exists()).toBe(false)
  })

  it('draws each outcome with its own pill and icon', async () => {
    const cases: Array<[Partial<JclawEditRecordMetadata>, string, string]> = [
      [{ state: 'declined' }, 'Declined', 'bg-neutral-100'],
      [{ state: 'lapsed', reason: 'restart' }, 'Lapsed', 'bg-amber-50'],
      [{ state: 'start_failed', detail: 'the harness exited' }, 'Did not start', 'bg-red-50'],
      [{ state: 'not_asked', reason: 'sandbox' }, 'Not asked', 'bg-red-50'],
    ]
    for (const [fields, label, pill] of cases) {
      const c = await mountRecord(editRecord(101, fields))
      expect(part(c, 'status').text(), label).toBe(label)
      expect(part(c, 'status').classes(), label).toContain(pill)
    }
  })

  it('redraws a row no prompt holds as lapsed once its deadline passes', async () => {
    vi.useFakeTimers({ now: Date.parse('2026-12-05T06:26:59Z') })
    const c = await mountRecord(editRecord(101))
    expect(part(c, 'line').text()).toBe(`Waiting for your answer, by ${clock('2026-12-05T06:27:00Z')}.`)
    await vi.advanceTimersByTimeAsync(2000)
    expect(part(c, 'status').text()).toBe('Lapsed')
    expect(part(c, 'line').text()).toBe(`No answer by ${clock('2026-12-05T06:27:00Z')}, so nothing started.`)
  })

  it('offers the whole task only when two lines cut it', async () => {
    const short = await mountRecord(editRecord(101))
    expect(part(short, 'task-toggle').exists()).toBe(false)

    const heights = vi.spyOn(HTMLElement.prototype, 'scrollHeight', 'get').mockImplementation(function (this: HTMLElement) {
      return this.dataset.testid === 'chat-self-edit-record-task' ? 60 : 0
    })
    const tall = await mountRecord(editRecord(102, { task: 'A long task. '.repeat(40) }))
    heights.mockRestore()
    const toggle = part(tall, 'task-toggle')
    expect(toggle.text()).toBe('Show the whole task')
    expect(toggle.attributes('aria-expanded')).toBe('false')
    expect(part(tall, 'task').classes()).toContain('line-clamp-2')
    expect(tall.find(`[id="${toggle.attributes('aria-controls')}"]`).attributes('data-testid')).toBe('chat-self-edit-record-task')
    await toggle.trigger('click')
    expect(toggle.text()).toBe('Show less')
    expect(toggle.attributes('aria-expanded')).toBe('true')
    expect(part(tall, 'task').classes()).not.toContain('line-clamp-2')
  })
})

describe('ChatMessage — a self-edit record', () => {
  it('draws the record card, not a message bubble', async () => {
    const c = await mountSuspended(ChatMessage, {
      props: {
        msg: editRecord(101, { state: 'declined' }),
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
      },
    })
    mounted.push(c)
    expect(c.find('[data-testid="chat-self-edit-record-status"]').text()).toBe('Declined')
    expect(c.find('.prose-chat').exists()).toBe(false)
  })
})
