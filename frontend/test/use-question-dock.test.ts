import { describe, it, expect, afterEach, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { computed, defineComponent, h, nextTick, ref, shallowRef } from 'vue'
import { useQuestionDock, type ShownSelfEditRecord } from '~/composables/useQuestionDock'
import { dockFit, LOOSE_FIT } from '~/composables/useDockFit'
import type { LiveSelfEditRecord } from '~/composables/useJclawEdits'
import type { JclawEditRecordMetadata, JclawEditRequest, McpElicitation } from '~/types/api'
import { editRequest, elicitation } from './self-edit-fixtures'

const mounted: Array<{ unmount: () => void }> = []
afterEach(() => {
  while (mounted.length) mounted.pop()!.unmount()
  vi.useRealTimers()
})

async function mountDock() {
  const state = {
    selected: ref<number | null>(5),
    requests: ref<JclawEditRequest[]>([]),
    elicitations: ref<McpElicitation[]>([]),
    records: ref<ShownSelfEditRecord[]>([]),
    live: shallowRef<ReadonlyMap<number, LiveSelfEditRecord>>(new Map()),
    unfinished: ref<string[] | null>(null),
  }
  let api!: ReturnType<typeof useQuestionDock>
  mounted.push(await mountSuspended(defineComponent({
    setup() {
      api = useQuestionDock({
        selectedConvoId: state.selected,
        requests: computed(() => state.requests.value),
        elicitations: computed(() => state.elicitations.value),
        records: computed(() => state.records.value),
        liveRecords: state.live,
        unfinishedCalls: computed(() => state.unfinished.value),
      })
      return () => h('div')
    },
  })))
  return { ...state, api: () => api }
}

function record(id: number, fields: Partial<JclawEditRecordMetadata>): ShownSelfEditRecord {
  return { id, meta: { state: 'pending', deadline: '2026-12-05T06:27:00Z', turn: 'turn-1', ordinal: 1, ...fields } }
}

/** The text the status region reads once its 150 ms rewrite has run. */
async function heard(api: ReturnType<typeof useQuestionDock>, ms = 200) {
  await nextTick()
  await vi.advanceTimersByTimeAsync(ms)
  return api.announcement.value
}

describe('useQuestionDock — which question docks', () => {
  it('docks the oldest question of either kind and tells each record where it stands', async () => {
    const d = await mountDock()
    d.requests.value = [editRequest({ id: 'a', raisedAt: '2026-12-05T06:20:00Z' }), editRequest({ id: 'b', ordinal: 2, raisedAt: '2026-12-05T06:26:00Z' })]
    d.elicitations.value = [elicitation('f', { expiresAt: '2026-12-05T06:28:00Z' })]
    expect(d.api().current.value?.id).toBe('a')
    expect(d.api().standing('a')).toEqual({ held: true, behind: null })
    expect(d.api().standing('b')).toEqual({ held: true, behind: { kind: 'elicitation', server: 'jira' } })
    expect(d.api().standing('gone')).toEqual({ held: false })
    expect(d.api().standing(undefined)).toEqual({ held: false })
    d.elicitations.value = []
    expect(d.api().standing('b')).toEqual({ held: true, behind: { kind: 'request' } })
  })

  it('counts a turn\'s requests across the ones waiting and the ones its records show', async () => {
    const d = await mountDock()
    const second = editRequest({ id: 'b', ordinal: 2 })
    d.requests.value = [second]
    expect(d.api().turnCount(second)).toBe(2)
    d.records.value = [record(101, { ordinal: 1 }), record(103, { ordinal: 3 }), record(200, { turn: 'turn-2', ordinal: 5 })]
    expect(d.api().turnCount(second)).toBe(3)
  })
})

describe('useQuestionDock — what the status region says', () => {
  it('announces a request that docks, once', async () => {
    vi.useFakeTimers()
    const d = await mountDock()
    d.requests.value = [editRequest({ id: 'a' })]
    expect(await heard(d.api())).toBe('main asks you to approve a coding run that edits JClaw.')
    d.requests.value = [...d.requests.value]
    expect(await heard(d.api())).toBe('main asks you to approve a coding run that edits JClaw.')
  })

  it('announces a request that queues behind another, or behind an MCP server\'s question', async () => {
    vi.useFakeTimers()
    const d = await mountDock()
    d.requests.value = [editRequest({ id: 'a' })]
    await heard(d.api())
    d.requests.value = [editRequest({ id: 'a' }), editRequest({ id: 'b', ordinal: 2, raisedAt: '2026-12-05T06:23:00Z' })]
    expect(await heard(d.api())).toBe('Another request waits after this one: request 2 of 2.')

    const e = await mountDock()
    e.elicitations.value = [elicitation('f', { expiresAt: '2026-12-05T06:26:00Z' })]
    e.requests.value = [editRequest({ id: 'c', raisedAt: '2026-12-05T06:23:00Z' })]
    expect(await heard(e.api()))
      .toBe('main asks you to approve a coding run that edits JClaw. It waits until you answer the question from jira.')
  })

  it('says once where a request waits when an MCP server\'s older question loads after it, as on a fresh load', async () => {
    vi.useFakeTimers()
    const d = await mountDock()
    d.requests.value = [editRequest({ id: 'c', raisedAt: '2026-12-05T06:23:00Z' })]
    await nextTick()
    d.elicitations.value = [elicitation('f', { expiresAt: '2026-12-05T06:26:00Z' })]
    expect(await heard(d.api()))
      .toBe('main asks you to approve a coding run that edits JClaw. It waits until you answer the question from jira.')

    const e = await mountDock()
    e.requests.value = [editRequest({ id: 'c', raisedAt: '2026-12-05T06:23:00Z' })]
    expect(await heard(e.api())).toBe('main asks you to approve a coding run that edits JClaw.')
    e.elicitations.value = [elicitation('f', { expiresAt: '2026-12-05T06:26:00Z' })]
    expect(await heard(e.api()))
      .toBe('The request to approve a coding run that edits JClaw waits until you answer the question from jira.')
  })

  it('says what came of a request it held, and the next one in the same message', async () => {
    vi.useFakeTimers()
    const d = await mountDock()
    const first = editRequest({ id: 'a', recordId: 101 })
    const second = editRequest({ id: 'b', recordId: 102, ordinal: 2, raisedAt: '2026-12-05T06:23:00Z' })
    d.requests.value = [first, second]
    d.records.value = [record(101, {}), record(102, { ordinal: 2 })]
    expect(await heard(d.api()))
      .toBe('main asks you to approve a coding run that edits JClaw. Another request waits after this one: request 2 of 2.')
    d.requests.value = [second]
    expect(await heard(d.api(), 1000), 'nothing new while it waits for the outcome')
      .toBe('main asks you to approve a coding run that edits JClaw. Another request waits after this one: request 2 of 2.')
    d.records.value = [record(101, { state: 'approved', runId: 418 }), record(102, { ordinal: 2 })]
    expect(await heard(d.api()))
      .toBe('Approved. Coding run #418 started. main asks you to approve another coding run that edits JClaw: request 2 of 2.')
  })

  it('speaks the next request alone when the outcome of the one before does not come within two seconds', async () => {
    vi.useFakeTimers()
    const d = await mountDock()
    const second = editRequest({ id: 'b', recordId: 102, ordinal: 2, raisedAt: '2026-12-05T06:23:00Z' })
    d.requests.value = [editRequest({ id: 'a', recordId: 101 }), second]
    const before = await heard(d.api())
    d.requests.value = [second]
    expect(await heard(d.api(), 1900), 'nothing new while it waits for the outcome').toBe(before)
    expect(await heard(d.api(), 300)).toBe('main asks you to approve another coding run that edits JClaw: request 2 of 2.')
  })

  it('empties the region before each message, so the same outcome twice is read twice', async () => {
    vi.useFakeTimers()
    const d = await mountDock()
    d.requests.value = [editRequest({ id: 'a', recordId: 101 })]
    d.records.value = [record(101, {})]
    await heard(d.api())
    d.requests.value = []
    d.records.value = [record(101, { state: 'declined' })]
    expect(await heard(d.api())).toBe('Declined. Nothing started.')
    d.requests.value = [editRequest({ id: 'b', recordId: 102 })]
    d.records.value = [record(101, { state: 'declined' }), record(102, {})]
    await heard(d.api())
    d.requests.value = []
    d.records.value = [record(101, { state: 'declined' }), record(102, { state: 'declined' })]
    await nextTick()
    expect(d.api().announcement.value).toBe('')
    expect(await heard(d.api())).toBe('Declined. Nothing started.')
  })

  it('announces no outcome of a record it never held, as on a fresh load', async () => {
    vi.useFakeTimers()
    const d = await mountDock()
    d.records.value = [record(101, { state: 'lapsed', reason: 'restart' })]
    expect(await heard(d.api())).toBe('')
  })

  it('announces a refusal before asking as its record arrives, once', async () => {
    vi.useFakeTimers()
    const d = await mountDock()
    const metadata = { state: 'not_asked', reason: 'not_web_chat', origin: 'telegram' } as JclawEditRecordMetadata
    d.live.value = new Map([[301, { recordId: 301, metadata }]])
    expect(await heard(d.api())).toBe('JClaw did not ask: the request came from Telegram. Nothing started.')
    d.live.value = new Map([[301, { recordId: 301, metadata }]])
    await nextTick()
    expect(d.api().announcement.value).toBe('JClaw did not ask: the request came from Telegram. Nothing started.')
  })
})

describe('useQuestionDock — the progress line while the turn waits on the operator', () => {
  it('says the turn waits for approval once every unfinished call is one a request waits on', async () => {
    const d = await mountDock()
    d.unfinished.value = ['call-1']
    expect(d.api().waitingLabel.value, 'a spawn no request waits on may be starting a run').toBeNull()
    d.requests.value = [editRequest({ id: 'a', toolCallId: 'call-1' })]
    expect(d.api().waitingLabel.value).toBe('Waiting for your approval…')
    d.unfinished.value = ['call-1', 'call-2']
    expect(d.api().waitingLabel.value, 'another call of the round may still run').toBeNull()
    d.requests.value = [editRequest({ id: 'a', toolCallId: 'call-1' }), editRequest({ id: 'b', toolCallId: 'call-2', ordinal: 2 })]
    expect(d.api().waitingLabel.value, 'both spawns wait, one docked and one queued').toBe('Waiting for your approval…')
  })

  it('reads the waiting call by its id, whatever the round\'s other calls were once they ended', async () => {
    const d = await mountDock()
    d.requests.value = [editRequest({ id: 'b', toolCallId: 'call-2', ordinal: 2 })]
    d.unfinished.value = ['call-1', 'call-2']
    expect(d.api().waitingLabel.value, 'the other spawn still runs').toBeNull()
    d.unfinished.value = ['call-2']
    expect(d.api().waitingLabel.value, 'it ended, though the round has not sent its result yet').toBe('Waiting for your approval…')
    d.unfinished.value = ['call-3']
    expect(d.api().waitingLabel.value, 'a request whose call is not unfinished holds no call of the round').toBeNull()
  })

  it('says the turn waits for an answer once an MCP call waiting on its form is among the waiting calls', async () => {
    const d = await mountDock()
    d.unfinished.value = ['call-1', 'call-jira']
    d.requests.value = [editRequest({ id: 'a', toolCallId: 'call-1' })]
    expect(d.api().waitingLabel.value, 'the MCP call has asked nothing yet').toBeNull()
    d.elicitations.value = [elicitation('f', { toolCallId: 'call-jira' })]
    expect(d.api().waitingLabel.value).toBe('Waiting for your answer…')
    d.unfinished.value = ['call-jira']
    d.requests.value = []
    expect(d.api().waitingLabel.value, 'an MCP question alone').toBe('Waiting for your answer…')
    d.unfinished.value = ['call-jira', 'call-confluence']
    expect(d.api().waitingLabel.value, 'a second MCP call with no form of its own still runs').toBeNull()
  })

  it('says nothing between turns or before the round\'s first call', async () => {
    const d = await mountDock()
    d.requests.value = [editRequest({ id: 'a', toolCallId: 'call-1' })]
    expect(d.api().waitingLabel.value).toBeNull()
    d.unfinished.value = []
    expect(d.api().waitingLabel.value).toBeNull()
  })
})

describe('dockFit — what gives way to a question', () => {
  it('leaves the column as it is while no question with a floor docks', () => {
    expect(dockFit({ floor: 0, room: 100, composer: 150 })).toEqual(LOOSE_FIT)
  })

  it('shrinks the details first, so the transcript keeps the 48 px of its padding while they can give way', () => {
    expect(dockFit({ floor: 250, room: 400, composer: 150 }))
      .toEqual({ pad: true, short: false, dockMin: 250, dockMax: 352 })
  })

  it('drops the transcript\'s padding, then hides the message box, in that order', () => {
    const fit = (room: number) => dockFit({ floor: 250, room, composer: 150 })
    expect(fit(298)).toEqual({ pad: true, short: false, dockMin: 250, dockMax: 250 })
    expect(fit(297)).toEqual({ pad: false, short: false, dockMin: 250, dockMax: 250 })
    expect(fit(250)).toEqual({ pad: false, short: false, dockMin: 250, dockMax: 250 })
    expect(fit(249), 'the question takes the message box\'s height too, and the transcript none')
      .toEqual({ pad: false, short: true, dockMin: 399, dockMax: 399 })
  })
})
