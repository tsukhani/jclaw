import { describe, it, expect, afterEach, beforeEach, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import ChatChecklistSection from '~/components/chat/panels/ChatChecklistSection.vue'
import type { ChecklistItem } from '~/types/api'

const ITEMS: ChecklistItem[] = [
  { content: 'Run tests', status: 'completed', activeForm: 'Running tests' },
  { content: 'Fix the parser', status: 'in_progress', activeForm: 'Fixing the parser' },
  { content: 'Commit', status: 'pending', activeForm: 'Committing' },
]
const DONE: ChecklistItem[] = ITEMS.map(item => ({ ...item, status: 'completed' }))

/** `n` steps, the first `done` of them completed and the next one in progress. */
function steps(n: number, done: number): ChecklistItem[] {
  return Array.from({ length: n }, (_, i) => ({
    content: `Step ${i + 1}`,
    activeForm: `Doing step ${i + 1}`,
    status: i < done ? 'completed' : i === done ? 'in_progress' : 'pending',
  }))
}

// jsdom observes nothing: the tests stand in for the browser's IntersectionObserver and ResizeObserver, reporting
// what a laid-out rail would.
let intersections: Array<{ callback: IntersectionObserverCallback, targets: Element[] }> = []
let resizes: Array<{ callback: ResizeObserverCallback, targets: Element[] }> = []
function stubObservers() {
  intersections = []
  resizes = []
  vi.stubGlobal('IntersectionObserver', class {
    private readonly entry: { callback: IntersectionObserverCallback, targets: Element[] }
    constructor(callback: IntersectionObserverCallback) {
      this.entry = { callback, targets: [] }
      intersections.push(this.entry)
    }

    observe(target: Element) {
      this.entry.targets.push(target)
    }

    unobserve(target: Element) {
      this.entry.targets = this.entry.targets.filter(t => t !== target)
    }

    disconnect() {
      this.entry.targets = []
    }
  })
  vi.stubGlobal('ResizeObserver', class {
    private readonly entry: { callback: ResizeObserverCallback, targets: Element[] }
    constructor(callback: ResizeObserverCallback) {
      this.entry = { callback, targets: [] }
      resizes.push(this.entry)
    }

    observe(target: Element) {
      this.entry.targets.push(target)
    }

    unobserve() {}
    disconnect() {
      this.entry.targets = []
    }
  })
}

/** Reports `el` in or out of the rail's view to every observer watching it. */
async function inView(el: Element, visible: boolean) {
  for (const { callback, targets } of intersections) {
    if (targets.includes(el)) callback([{ target: el, isIntersecting: visible } as unknown as IntersectionObserverEntry], {} as IntersectionObserver)
  }
  await flushPromises()
}

/** Lays the rail out `railHeight` tall with each step row `rowHeight` tall, and lets the section measure it. */
async function layOut(wrapper: { element: Element }, railHeight: number, rowHeight = 20) {
  const rail = wrapper.element.closest('[data-testid="chat-rail"]')!
  Object.defineProperty(rail, 'clientHeight', { configurable: true, value: railHeight })
  for (const row of wrapper.element.querySelectorAll('[data-testid="chat-checklist-item"]')) {
    Object.defineProperty(row, 'scrollHeight', { configurable: true, value: rowHeight })
  }
  for (const { callback, targets } of resizes) {
    if (targets.length) callback(targets.map(target => ({ target }) as ResizeObserverEntry), {} as ResizeObserver)
  }
  await flushPromises()
}

const mounted: Array<{ unmount: () => void }> = []
let host: HTMLElement

beforeEach(() => {
  localStorage.clear()
  // The section sits in the rail's scroll column, which its long-list rule measures.
  host = document.createElement('div')
  host.dataset.testid = 'chat-rail'
  document.body.appendChild(host)
})

afterEach(() => {
  for (const wrapper of mounted.splice(0)) wrapper.unmount()
  host.remove()
  vi.unstubAllGlobals()
  vi.useRealTimers()
  localStorage.clear()
})

type Props = Partial<{ items: readonly ChecklistItem[], running: boolean, finishedAt: string | null, changes: number, arrivedWhileHidden: boolean }>

async function mountSection(props: Props = {}) {
  const wrapper = await mountSuspended(ChatChecklistSection, {
    props: { items: ITEMS, running: true, ...props },
    attachTo: host,
  })
  mounted.push(wrapper)
  return wrapper
}

type Wrapper = Awaited<ReturnType<typeof mountSection>>
const toggle = (w: Wrapper) => w.get('[data-testid="chat-rail-section-checklist-toggle"]')
const rows = (w: Wrapper) => w.findAll('[data-testid="chat-checklist-item"]')
const bodyShown = (w: Wrapper) => (w.get('#chat-rail-checklist-body').element as HTMLElement).style.display !== 'none'
const dot = (w: Wrapper) => w.find('[data-testid="chat-rail-section-checklist-unseen"]').exists()
/** The rows a reader sees: a done step folded into its "N done" row is in the page but hidden. */
const shownRows = (w: Wrapper) => rows(w).filter(r => r.attributes('aria-hidden') !== 'true').map(r => r.text())

describe('ChatChecklistSection', () => {
  it('lists each step with its status while the turn runs, the one in progress spinning under its active form', async () => {
    const w = await mountSection()

    expect(w.get('[data-testid="chat-checklist"] section').attributes('aria-labelledby')).toBe('chat-rail-checklist-h')
    expect(w.get('[data-testid="chat-rail-section-checklist-count"]').text()).toBe('1 of 3 done')
    expect(w.get('ul#chat-checklist-items').attributes('aria-label')).toBe('Checklist steps')
    expect(rows(w).map(r => r.attributes('data-status'))).toEqual(['completed', 'in_progress', 'pending'])
    expect(rows(w).map(r => r.text())).toEqual(['Run tests(done)', 'Fixing the parser(in progress)', 'Commit(to do)'])
    expect(rows(w).map(r => r.find('.animate-spin').exists())).toEqual([false, true, false])
  })

  it('shows the step left in progress as unfinished once the turn has ended', async () => {
    const w = await mountSection({ running: false })

    expect(w.get('[data-testid="chat-rail-section-checklist-count"]').text()).toBe('1 of 3 done')
    expect(rows(w).map(r => r.attributes('data-status'))).toEqual(['completed', 'in_progress', 'pending'])
    expect(rows(w).map(r => r.text())).toEqual(['Run tests(done)', 'Fix the parser(not finished)', 'Commit(to do)'])
    expect(w.find('.animate-spin').exists()).toBe(false)
  })

  it('folds to its header, hiding its rows, and names the step in progress there while the turn runs', async () => {
    const w = await mountSection()
    expect(toggle(w).attributes('aria-expanded')).toBe('true')
    expect(toggle(w).attributes('aria-controls')).toBe('chat-rail-checklist-body')

    await toggle(w).trigger('click')

    expect(toggle(w).attributes('aria-expanded')).toBe('false')
    expect(bodyShown(w)).toBe(false)
    expect(toggle(w).text()).toBe('Checklist1 of 3 doneFixing the parser')
    expect(w.get('[data-testid="chat-rail-section-checklist-summary"] span').classes()).toContain('text-blue-700')
    expect(JSON.parse(localStorage.getItem('jclaw-chat-rail-sections')!)).toEqual({ checklist: 'closed' })
  })

  it('folds to the count alone once the turn has ended', async () => {
    const w = await mountSection({ running: false })

    await toggle(w).trigger('click')

    expect(toggle(w).text()).toBe('Checklist1 of 3 done')
  })

  it('starts folded when the operator folded it before', async () => {
    localStorage.setItem('jclaw-chat-rail-sections', JSON.stringify({ checklist: 'closed' }))
    const w = await mountSection()

    expect(toggle(w).attributes('aria-expanded')).toBe('false')
    expect(bodyShown(w)).toBe(false)
  })

  it('marks a step changing while it is folded with the unseen dot, and unfolding clears it', async () => {
    const w = await mountSection()
    await toggle(w).trigger('click')

    await w.setProps({ changes: 1 })
    expect(dot(w)).toBe(true)
    expect(toggle(w).text()).toBe('Checklist1 of 3 done, new since you last lookedFixing the parser')

    await toggle(w).trigger('click')
    expect(dot(w)).toBe(false)
  })

  it('shows no dot for a change the operator can see', async () => {
    const w = await mountSection()

    await w.setProps({ changes: 1 })

    expect(dot(w)).toBe(false)
  })

  it('shows the dot as it mounts folded after a change made while the rail was out of view, and not unfolded', async () => {
    localStorage.setItem('jclaw-chat-rail-sections', JSON.stringify({ checklist: 'closed' }))
    const folded = await mountSection({ arrivedWhileHidden: true })
    expect(dot(folded)).toBe(true)

    localStorage.clear()
    const open = await mountSection({ arrivedWhileHidden: true })
    expect(dot(open)).toBe(false)
  })

  describe('a finished list', () => {
    it('says All done in its header and when it was completed under its steps', async () => {
      const w = await mountSection({ items: DONE, running: false, finishedAt: '3:44 pm' })

      expect(w.get('[data-testid="chat-rail-section-checklist-count"]').text()).toBe('All 3 done')
      expect(w.get('[data-testid="chat-checklist-finished"]').text()).toBe('Completed· 3:44 pm')
      expect(rows(w).map(r => r.text())).toEqual(['Run tests(done)', 'Fix the parser(done)', 'Commit(done)'])
    })

    it('leaves 10 s after its finished line comes into view, and not a moment before', async () => {
      stubObservers()
      vi.useFakeTimers()
      const w = await mountSection({ items: DONE, running: false, finishedAt: '3:44 pm' })

      await inView(w.get('[data-testid="chat-checklist-finished"]').element, true)
      vi.advanceTimersByTime(9_999)
      expect(w.emitted('leave')).toBeUndefined()

      vi.advanceTimersByTime(1)
      expect(w.emitted('leave')).toHaveLength(1)
    })

    it('never leaves while its finished line is out of view', async () => {
      stubObservers()
      vi.useFakeTimers()
      const w = await mountSection({ items: DONE, running: false, finishedAt: '3:44 pm' })

      await inView(w.get('[data-testid="chat-checklist-finished"]').element, false)
      vi.advanceTimersByTime(60_000)

      expect(w.emitted('leave')).toBeUndefined()
    })

    it('holds while the pointer is in the section, and leaves 10 s after it goes', async () => {
      stubObservers()
      vi.useFakeTimers()
      const w = await mountSection({ items: DONE, running: false, finishedAt: '3:44 pm' })
      await inView(w.get('[data-testid="chat-checklist-finished"]').element, true)

      await w.get('[data-testid="chat-checklist"]').trigger('pointerenter')
      vi.advanceTimersByTime(30_000)
      expect(w.emitted('leave')).toBeUndefined()

      await w.get('[data-testid="chat-checklist"]').trigger('pointerleave')
      vi.advanceTimersByTime(9_999)
      expect(w.emitted('leave')).toBeUndefined()
      vi.advanceTimersByTime(1)
      expect(w.emitted('leave')).toHaveLength(1)
    })

    it('holds while focus is in the section', async () => {
      stubObservers()
      vi.useFakeTimers()
      const w = await mountSection({ items: DONE, running: false, finishedAt: '3:44 pm' })
      await inView(w.get('[data-testid="chat-checklist-finished"]').element, true)

      ;(toggle(w).element as HTMLElement).focus()
      await flushPromises()
      vi.advanceTimersByTime(30_000)
      expect(w.emitted('leave')).toBeUndefined()

      ;(toggle(w).element as HTMLElement).blur()
      await flushPromises()
      vi.advanceTimersByTime(10_000)
      expect(w.emitted('leave')).toHaveLength(1)
    })

    it('counts as seen once its header is in view when folded', async () => {
      stubObservers()
      vi.useFakeTimers()
      localStorage.setItem('jclaw-chat-rail-sections', JSON.stringify({ checklist: 'closed' }))
      const w = await mountSection({ items: DONE, running: false, finishedAt: '3:44 pm' })

      await inView(w.get('[data-testid="chat-checklist"]').element, true)
      vi.advanceTimersByTime(10_000)

      expect(w.emitted('leave')).toHaveLength(1)
    })

    it('starts no clock for a list still open', async () => {
      stubObservers()
      vi.useFakeTimers()
      const w = await mountSection()

      await inView(w.get('[data-testid="chat-checklist"]').element, true)
      vi.advanceTimersByTime(60_000)

      expect(w.emitted('leave')).toBeUndefined()
    })
  })

  describe('a list too tall for the rail', () => {
    // 15 steps of 20 px with 6 px between them take 384 px; the rail keeps 94 px for this header, the list's padding
    // and the next section's header, so they fit a rail of 478 px and not one of 477.
    it('folds its done steps into one row, so the step in progress comes up to the top', async () => {
      stubObservers()
      const w = await mountSection({ items: steps(15, 12) })

      await layOut(w, 477)

      const fold = w.get('[data-testid="chat-checklist-done-toggle"]')
      expect(fold.text()).toBe('12 done')
      expect(fold.attributes('aria-expanded')).toBe('false')
      expect(fold.attributes('aria-controls')).toBe('chat-checklist-items')
      expect(shownRows(w)).toEqual(['Doing step 13(in progress)', 'Step 14(to do)', 'Step 15(to do)'])
      expect(rows(w)).toHaveLength(15)
    })

    it('shows every step again when its folded row is pressed, and folds them on a second press', async () => {
      stubObservers()
      const w = await mountSection({ items: steps(15, 12) })
      await layOut(w, 477)

      await w.get('[data-testid="chat-checklist-done-toggle"]').trigger('click')
      expect(w.get('[data-testid="chat-checklist-done-toggle"]').attributes('aria-expanded')).toBe('true')
      expect(shownRows(w)).toHaveLength(15)

      await w.get('[data-testid="chat-checklist-done-toggle"]').trigger('click')
      expect(shownRows(w)).toHaveLength(3)
    })

    it('lists every step with no folded row while the list fits the rail', async () => {
      stubObservers()
      const w = await mountSection({ items: steps(15, 12) })

      await layOut(w, 478)

      expect(w.find('[data-testid="chat-checklist-done-toggle"]').exists()).toBe(false)
      expect(shownRows(w)).toHaveLength(15)
    })

    it('folds nothing for a single done step, which one row would only stand in for', async () => {
      stubObservers()
      const w = await mountSection({ items: steps(15, 1) })

      await layOut(w, 200)

      expect(w.find('[data-testid="chat-checklist-done-toggle"]').exists()).toBe(false)
      expect(shownRows(w)).toHaveLength(15)
    })

    it('folds two done steps as soon as there are two', async () => {
      stubObservers()
      const w = await mountSection({ items: steps(15, 2) })

      await layOut(w, 200)

      expect(w.get('[data-testid="chat-checklist-done-toggle"]').text()).toBe('2 done')
      expect(shownRows(w)).toHaveLength(13)
    })

    it('folds the done steps again for a list the agent replaces after the operator showed them', async () => {
      stubObservers()
      const w = await mountSection({ items: steps(15, 12) })
      await layOut(w, 477)
      await w.get('[data-testid="chat-checklist-done-toggle"]').trigger('click')
      expect(shownRows(w)).toHaveLength(15)

      await w.setProps({ items: steps(16, 13) })
      await layOut(w, 477)

      expect(w.get('[data-testid="chat-checklist-done-toggle"]').attributes('aria-expanded')).toBe('false')
      expect(shownRows(w)).toEqual(['Doing step 14(in progress)', 'Step 15(to do)', 'Step 16(to do)'])
    })

    it('hands focus to the section\'s disclosure when a list that no longer folds takes the focused row away', async () => {
      stubObservers()
      const w = await mountSection({ items: steps(15, 12) })
      await layOut(w, 477)
      ;(w.get('[data-testid="chat-checklist-done-toggle"]').element as HTMLElement).focus()

      await w.setProps({ items: steps(15, 1) })
      await layOut(w, 477)

      expect(w.find('[data-testid="chat-checklist-done-toggle"]').exists()).toBe(false)
      expect(document.activeElement).toBe(toggle(w).element)
    })

    it('leaves focus where it is when the row goes while focus is elsewhere', async () => {
      stubObservers()
      const w = await mountSection({ items: steps(15, 12) })
      await layOut(w, 477)
      const outside = document.createElement('button')
      document.body.appendChild(outside)
      outside.focus()

      await w.setProps({ items: steps(15, 1) })
      await layOut(w, 477)

      expect(document.activeElement).toBe(outside)
      outside.remove()
    })
  })
})
