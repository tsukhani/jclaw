import { describe, it, expect, afterEach } from 'vitest'
import { effectScope, nextTick, ref, type EffectScope } from 'vue'
import { createChatShell } from '~/composables/useChatShell'
import { useChatChecklist } from '~/composables/useChatChecklist'
import type { ChecklistItem } from '~/types/api'

type Status = ChecklistItem['status']
const step = (content: string, status: Status): ChecklistItem => ({ content, status, activeForm: `${content}ing` })
const list = (...statuses: Status[]) => statuses.map((s, i) => step(`Step ${i + 1}`, s))

const scopes: EffectScope[] = []
afterEach(() => {
  for (const scope of scopes.splice(0)) scope.stop()
})

/** The page's inputs to the checklist, with the real frame at a width where the rail docks. */
function setup({ stored = null as ChecklistItem[] | null, conversationId = 1 as number | null, width = 1200 } = {}) {
  const ids = ref<number | null>(conversationId)
  const live = ref<ChecklistItem[] | null>(null)
  const storedRef = ref<ChecklistItem[] | null>(stored)
  const streaming = ref(false)
  const replaying = ref(false)
  const shell = createChatShell({ settleMs: 0 })
  shell.width.value = width
  shell.hostHeight.value = 600
  const said: string[] = []
  const scope = effectScope()
  scopes.push(scope)
  const checklist = scope.run(() => useChatChecklist({
    conversationId: ids,
    live,
    stored: storedRef,
    streaming,
    replaying,
    shell,
    announce: text => said.push(text),
    now: () => new Date(2026, 11, 5, 15, 44),
  }))!
  return { ids, live, stored: storedRef, streaming, replaying, shell, said, checklist }
}

describe('useChatChecklist', () => {
  it('takes the lists a replay brings as the load, nothing said or counted, then counts from the last one', async () => {
    const t = setup()
    t.replaying.value = true
    t.streaming.value = true
    await nextTick()

    t.live.value = list('in_progress', 'pending')
    await nextTick()
    t.live.value = list('completed', 'in_progress')
    await nextTick()

    expect(t.checklist.items.value).toEqual(list('completed', 'in_progress'))
    expect(t.checklist.changes.value).toBe(0)
    expect(t.checklist.changedWhileHidden.value).toBe(false)
    expect(t.said).toEqual([])

    t.replaying.value = false
    t.live.value = list('completed', 'completed')
    await nextTick()

    expect(t.said).toEqual(['Checklist done: all 2 steps'])
    expect(t.checklist.changes.value).toBe(1)
  })

  it('holds no list a replay brings already finished: it was done when the page opened it', async () => {
    const t = setup({ stored: list('completed', 'completed') })
    t.replaying.value = true
    t.streaming.value = true
    await nextTick()

    t.live.value = list('in_progress', 'pending')
    await nextTick()
    t.live.value = list('completed', 'completed')
    await nextTick()
    t.replaying.value = false
    await nextTick()

    expect(t.checklist.items.value).toBeNull()
    expect(t.checklist.finishedAt.value).toBeNull()
    expect(t.shell.rail.value.reachable).toBe(false)
    expect(t.said).toEqual([])
  })

  it('keeps a finished list, and says nothing more, over a stored row that trails it with the same steps open', async () => {
    const t = setup({ stored: list('completed', 'in_progress') })
    t.streaming.value = true
    await nextTick()
    t.live.value = list('completed', 'completed')
    await nextTick()
    const finishedAt = t.checklist.finishedAt.value

    t.live.value = null
    await nextTick()
    expect(t.checklist.items.value).toEqual(list('completed', 'completed'))
    expect(t.checklist.finishedAt.value).toBe(finishedAt)

    t.stored.value = list('completed', 'completed')
    await nextTick()
    t.checklist.leave()
    t.stored.value = list('completed', 'in_progress')
    await nextTick()

    expect(t.checklist.items.value).toBeNull()
    expect(t.said).toEqual(['Checklist done: all 2 steps'])
    expect(t.checklist.changes.value).toBe(1)
  })

  it('shows a stored row with other steps than the finished list, which is a new list and no trailing copy', async () => {
    const t = setup({ stored: list('completed', 'in_progress') })
    t.streaming.value = true
    await nextTick()
    t.live.value = list('completed', 'completed')
    await nextTick()

    t.live.value = null
    t.stored.value = [step('Other', 'in_progress')]
    await nextTick()

    expect(t.checklist.items.value).toEqual([step('Other', 'in_progress')])
  })

  it('shows a stored list with an open step, reports the rail available for it, and gives the toggle its progress', async () => {
    const t = setup({ stored: list('completed', 'in_progress', 'pending') })
    await nextTick()

    expect(t.checklist.items.value).toEqual(list('completed', 'in_progress', 'pending'))
    expect(t.checklist.progress.value).toEqual({ done: 1, total: 3 })
    expect(t.shell.rail.value).toMatchObject({ reachable: true, mode: 'docked', shown: true })
    expect(t.said).toEqual([])
  })

  it('shows nothing and reports no rail content for a list whose every step is done, or no list', async () => {
    const done = setup({ stored: list('completed', 'completed') })
    const none = setup()
    await nextTick()

    for (const t of [done, none]) {
      expect(t.checklist.items.value).toBeNull()
      expect(t.checklist.progress.value).toBeNull()
      expect(t.shell.rail.value.reachable).toBe(false)
    }
  })

  it('says nothing to the frame with no list, so an outline it holds for the rail waits out the load for the other sections', async () => {
    const t = setup({ width: 784 })
    await nextTick()

    t.shell.setAvailable('outline', true, 'outline')
    await nextTick()
    expect(t.shell.outline.value.shown).toBe(false)

    await new Promise(resolve => setTimeout(resolve, 0))
    await nextTick()
    expect(t.shell.outline.value).toMatchObject({ mode: 'docked', shown: true })
  })

  it('takes its list back from the frame once the list is gone, and the rail with it', async () => {
    const t = setup({ stored: list('completed', 'in_progress') })
    await nextTick()
    expect(t.shell.rail.value.reachable).toBe(true)

    t.stored.value = null
    await nextTick()

    expect(t.shell.rail.value.reachable).toBe(false)
  })

  it('runs only while a turn streams a list of its own', async () => {
    const t = setup({ stored: list('completed', 'in_progress') })
    t.streaming.value = true
    await nextTick()
    expect(t.checklist.running.value).toBe(false)

    t.live.value = list('completed', 'in_progress')
    await nextTick()
    expect(t.checklist.running.value).toBe(true)

    t.streaming.value = false
    await nextTick()
    expect(t.checklist.running.value).toBe(false)
  })

  it('announces a list the running turn starts, once, and not its later steps', async () => {
    const t = setup()
    t.streaming.value = true

    t.live.value = list('in_progress', 'pending', 'pending', 'pending', 'pending')
    await nextTick()
    t.live.value = list('completed', 'in_progress', 'pending', 'pending', 'pending')
    await nextTick()

    expect(t.said).toEqual(['Checklist started: 5 steps'])
    expect(t.shell.rail.value.reachable).toBe(true)
  })

  it('announces nothing when a conversation with an open list loads or is switched to', async () => {
    const t = setup({ conversationId: null })
    t.ids.value = 1
    t.stored.value = list('completed', 'in_progress')
    await nextTick()
    t.ids.value = 2
    t.stored.value = list('in_progress', 'pending', 'pending')
    await nextTick()

    expect(t.said).toEqual([])
    expect(t.checklist.items.value).toEqual(list('in_progress', 'pending', 'pending'))
  })

  it('reports again after a switch, since the frame forgets every report then', async () => {
    const t = setup({ stored: list('in_progress') })
    await nextTick()

    t.shell.reset()
    t.ids.value = 2
    await nextTick()

    expect(t.shell.rail.value.reachable).toBe(true)
  })

  it('says nothing for a conversation opened again before its list is read, though it reported a list there before', async () => {
    const t = setup({ stored: list('in_progress'), width: 784 })
    await nextTick()
    t.shell.reset()
    t.ids.value = 2
    t.stored.value = null
    await nextTick()

    t.shell.reset()
    t.ids.value = 1
    await nextTick()
    t.shell.setAvailable('outline', true, 'outline')
    await nextTick()

    expect(t.shell.rail.value.reachable).toBe(false)
    expect(t.shell.outline.value.shown).toBe(false)
  })

  it('keeps a list the turn finished, as All done with the time it was first seen done, and announces it', async () => {
    const t = setup({ stored: list('completed', 'in_progress') })
    t.streaming.value = true
    t.live.value = list('completed', 'in_progress')
    await nextTick()

    t.live.value = list('completed', 'completed')
    await nextTick()

    expect(t.checklist.items.value).toEqual(list('completed', 'completed'))
    expect(t.checklist.finishedAt.value).toBe('3:44 pm')
    expect(t.checklist.progress.value).toEqual({ done: 2, total: 2 })
    expect(t.said).toEqual(['Checklist done: all 2 steps'])
    expect(t.shell.rail.value.reachable).toBe(true)
  })

  it('drops a finished list once it leaves, and the rail with it when nothing else holds it', async () => {
    const t = setup({ stored: list('in_progress') })
    await nextTick()
    t.live.value = list('completed')
    await nextTick()

    t.checklist.leave()
    await nextTick()

    expect(t.checklist.items.value).toBeNull()
    expect(t.checklist.finishedAt.value).toBeNull()
    expect(t.shell.rail.value.reachable).toBe(false)
  })

  it('drops a list cleared by /reset at once, with no finished hold and no announcement', async () => {
    const t = setup({ stored: list('completed', 'in_progress') })
    await nextTick()

    t.stored.value = null
    await nextTick()

    expect(t.checklist.items.value).toBeNull()
    expect(t.said).toEqual([])
  })

  it('replaces a finished list still held by a new one, and announces the new one', async () => {
    const t = setup({ stored: list('in_progress') })
    await nextTick()
    t.live.value = list('completed')
    await nextTick()

    t.live.value = list('in_progress', 'pending')
    await nextTick()

    expect(t.checklist.items.value).toEqual(list('in_progress', 'pending'))
    expect(t.checklist.finishedAt.value).toBeNull()
    expect(t.said).toEqual(['Checklist done: all 1 steps', 'Checklist started: 2 steps'])
  })

  it('forgets a finished list held for another conversation', async () => {
    const t = setup({ stored: list('in_progress') })
    await nextTick()
    t.live.value = list('completed')
    await nextTick()

    t.ids.value = 2
    t.live.value = null
    t.stored.value = null
    await nextTick()

    expect(t.checklist.items.value).toBeNull()
  })

  it('counts a change when a step\'s status changes or the agent replaces the list, and not for the same list again', async () => {
    const t = setup({ stored: list('in_progress', 'pending') })
    await nextTick()

    t.live.value = list('in_progress', 'pending')
    await nextTick()
    expect(t.checklist.changes.value).toBe(0)

    t.live.value = list('completed', 'in_progress')
    await nextTick()
    expect(t.checklist.changes.value).toBe(1)

    t.live.value = [step('Step 1', 'completed'), step('Rewritten', 'in_progress')]
    await nextTick()
    expect(t.checklist.changes.value).toBe(2)

    t.live.value = [...list('completed', 'in_progress'), step('Step 3', 'pending')]
    await nextTick()
    expect(t.checklist.changes.value).toBe(3)
  })

  it('remembers a change made while the rail is out of view until the rail shows again', async () => {
    const t = setup({ stored: list('in_progress', 'pending') })
    await nextTick()
    t.shell.toggle('rail')
    await nextTick()
    expect(t.shell.rail.value.shown).toBe(false)

    t.live.value = list('completed', 'in_progress')
    await nextTick()
    expect(t.checklist.changedWhileHidden.value).toBe(true)

    t.shell.toggle('rail')
    await nextTick()
    await nextTick()
    expect(t.shell.rail.value.shown).toBe(true)
    expect(t.checklist.changedWhileHidden.value).toBe(false)
  })

  it('marks no hidden change for one made with the rail in view', async () => {
    const t = setup({ stored: list('in_progress', 'pending') })
    await nextTick()

    t.live.value = list('completed', 'in_progress')
    await nextTick()

    expect(t.checklist.changes.value).toBe(1)
    expect(t.checklist.changedWhileHidden.value).toBe(false)
  })
})
