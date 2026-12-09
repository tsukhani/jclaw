import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h, nextTick, provide, ref } from 'vue'
import { TooltipProvider } from 'reka-ui'
import ChatOutline from '~/components/chat/outline/ChatOutline.vue'
import ChatOutlineSlim from '~/components/chat/outline/ChatOutlineSlim.vue'
import { CHAT_SHELL, createChatShell, type ChatShellFrame } from '~/composables/useChatShell'
import type { ConversationOutline, OutlinePrompt } from '~/types/api'
import { clickWithPointer, stubFocusVisible } from './focus-visible'

// The outline's zone is Settings' (AC2). +05:30 is neither UTC nor +08, the zones the suite runs in, so a time read in
// the browser's zone instead fails. Noon on Sat 5 Dec 2026 there is "today", and each instant reads as the clock below.
const ZONE = 'Asia/Kolkata'
const NOW = new Date('2026-12-05T06:30:00Z')

const PROMPTS: OutlinePrompt[] = [
  { id: 1, row: 1, createdAt: '2026-12-04T03:42:00Z', receivedAt: null, line: 'Why does the Telegram webhook 404?', text: 'Why does the Telegram webhook 404?\nIt started after the renewal.', attachments: [] },
  { id: 5, row: 5, createdAt: '2026-12-04T10:12:00.123456Z', receivedAt: null, line: 'ok', text: 'ok', attachments: [] },
  { id: 9, row: 9, createdAt: '2026-12-05T04:16:00Z', receivedAt: '2026-12-05T04:14:00Z', line: 'Rotate the token', text: 'Rotate the token', attachments: [] },
  { id: 11, row: 11, createdAt: '2026-12-05T04:32:00Z', receivedAt: null, line: '', text: '', attachments: ['incident-timeline.png', 'guest-faq-notes.md'] },
]
const OUTLINE: ConversationOutline = { rows: 161, lastId: 161, timezone: ZONE, prompts: PROMPTS, topics: [], summarizing: false, unavailable: null }

const mounted: Array<{ unmount: () => void }> = []

beforeEach(() => {
  vi.useFakeTimers({ toFake: ['Date'] })
  vi.setSystemTime(NOW)
})

afterEach(() => {
  for (const wrapper of mounted.splice(0)) wrapper.unmount()
  vi.useRealTimers()
  vi.restoreAllMocks()
  document.body.innerHTML = ''
})

type OutlineProps = {
  outline?: ConversationOutline | null
  loading?: boolean
  currentId?: number | null
  currentGroup?: string | null
  folded?: string[]
  running?: boolean
  mode?: 'docked' | 'overlay'
}

/** The outline in its slot, as the chat page renders it, with the frame's state above it. */
async function mountOutline(initial: OutlineProps = {}, shell: ChatShellFrame = createChatShell({ settleMs: 0 })) {
  const props = ref<OutlineProps>({ outline: OUTLINE, ...initial })
  const events = { jump: [] as number[], heading: 0, start: 0, end: 0 }
  /** The groups whose headings were activated, and each fold asked for, which the page keeps as it does (D42). */
  const headings: string[] = []
  const folds: Array<[string, boolean]> = []
  const wrapper = await mountSuspended(defineComponent({
    setup() {
      provide(CHAT_SHELL, shell)
      return () => h(TooltipProvider, { delayDuration: 0 }, () => h(ChatOutline, {
        ...props.value,
        outline: props.value.outline ?? null,
        onJump: (p: OutlinePrompt) => events.jump.push(p.id),
        onHeading: (key: string) => {
          events.heading++
          headings.push(key)
        },
        onFold: (group: string, fold: boolean) => {
          folds.push([group, fold])
          const kept = (props.value.folded ?? []).filter(k => k !== group)
          props.value = { ...props.value, folded: fold ? [...kept, group] : kept }
        },
        onStart: () => events.start++,
        onEnd: () => events.end++,
      }))
    },
  }), { attachTo: document.body })
  mounted.push(wrapper)
  return { wrapper, props, events, shell, headings, folds }
}

const tree = () => document.querySelector<HTMLElement>('[role="tree"]')!
const latest = () => document.querySelector<HTMLElement>('[data-testid="chat-outline-latest"]')!
const promptItem = (id: number) => document.querySelector<HTMLElement>(`[data-testid="chat-outline-prompt"][data-prompt-id="${id}"]`)!
const text = (el: Element | null) => el?.textContent?.replaceAll(/\s+/g, ' ').trim() ?? ''
/** What a screen reader reads: without what is aria-hidden. */
function spoken(el: Element | null) {
  const copy = el?.cloneNode(true) as Element | undefined
  copy?.querySelectorAll('[aria-hidden="true"]').forEach(n => n.remove())
  return text(copy ?? null)
}
/** What shows: without the screen-reader-only words. */
function shown(el: Element | null) {
  const copy = el?.cloneNode(true) as Element | undefined
  copy?.querySelectorAll('.sr-only').forEach(n => n.remove())
  return text(copy ?? null)
}
/** A tooltip's own paragraphs: reka also renders a hidden copy for its role="tooltip". */
const tip = (el: Element | null) => [...el?.querySelectorAll('p') ?? []].filter(p => !p.closest('[role="tooltip"]')).map(text).join(' ')
const meta = () => document.querySelector('[data-testid="chat-outline-latest-meta"]')

/** What a mouse fires on entering, moving over or leaving `el`, and pressing it. */
function pointer(type: 'enter' | 'leave' | 'down', el: Element) {
  const events = { enter: ['pointerover', 'pointerenter', 'mouseover', 'mouseenter', 'pointermove', 'mousemove'], leave: ['pointerout', 'pointerleave', 'mouseout', 'mouseleave'], down: ['pointerdown', 'mousedown'] }[type]
  for (const name of events) {
    const init = { bubbles: !name.endsWith('enter') && !name.endsWith('leave'), cancelable: true, clientX: 10, clientY: 10, pointerType: 'mouse' }
    el.dispatchEvent(name.startsWith('pointer') ? new PointerEvent(name, init) : new MouseEvent(name, init))
  }
}
/** reka opens a hovered preview after its 100 ms delay. */
const hoverDelay = () => new Promise(resolve => setTimeout(resolve, 150))

async function key(name: string, target: HTMLElement = document.activeElement as HTMLElement) {
  const e = new KeyboardEvent('keydown', { key: name, bubbles: true, cancelable: true })
  target.dispatchEvent(e)
  await flushPromises()
  await nextTick()
  return e
}

describe('ChatOutline: what it lists (M1-45, M1-47, D34, D39, D44)', () => {
  it('lists every prompt under Latest with its line and its time, the day only where it moved on', async () => {
    await mountOutline({ currentId: 5 })

    expect(text(latest().querySelector('.text-\\[13px\\]'))).toBe('Latest (not yet summarized)')
    expect(shown(meta())).toBe('4–5 Dec · 1–161')
    expect(spoken(meta())).toBe('4–5 Dec · rows 1 to 161')
    const rows = [...document.querySelectorAll('[data-testid="chat-outline-prompt"]')].map(li => ({
      line: text(li.querySelector('[data-testid="chat-outline-prompt-line"]')),
      time: text(li.querySelector('[data-testid="chat-outline-prompt-time"] .pointer-coarse\\:hidden')),
      touch: text(li.querySelector('[data-testid="chat-outline-prompt-time"] .pointer-coarse\\:inline')),
      datetime: li.querySelector('time')!.getAttribute('datetime'),
    }))
    expect(rows).toEqual([
      { line: 'Why does the Telegram webhook 404?', time: '9:12 am', touch: '4 Dec, 9:12 am', datetime: '2026-12-04T03:42:00+00:00' },
      { line: 'ok', time: '3:42 pm', touch: '4 Dec, 3:42 pm', datetime: '2026-12-04T10:12:00.123+00:00' },
      { line: 'Rotate the token', time: '5 Dec, 9:44 am', touch: '5 Dec, 9:44 am', datetime: '2026-12-05T04:14:00+00:00' },
      { line: '2 attachments', time: '5 Dec, 10:02 am', touch: '5 Dec, 10:02 am', datetime: '2026-12-05T04:32:00+00:00' },
    ])
    expect(promptItem(11).querySelector('[data-testid="chat-outline-prompt-line"] svg')).not.toBeNull()
    expect(promptItem(1).querySelector('[data-testid="chat-outline-prompt-line"] svg')).toBeNull()
  })

  it('states no day on Latest when every prompt is today', async () => {
    await mountOutline({ outline: { ...OUTLINE, prompts: PROMPTS.slice(2) } })
    expect(shown(meta())).toBe('1–161')
  })

  it('moves "today" on at midnight in the outline\'s zone, with no new outline, a minute late at most', async () => {
    vi.useFakeTimers({ toFake: ['Date', 'setInterval', 'clearInterval'] })
    // 11:59 pm on 5 Dec in India.
    vi.setSystemTime(new Date('2026-12-05T18:29:00Z'))
    await mountOutline({ outline: { ...OUTLINE, prompts: PROMPTS.slice(2) } })
    expect(shown(meta())).toBe('1–161')

    vi.advanceTimersByTime(59_999)
    await nextTick()
    expect(shown(meta())).toBe('1–161')
    vi.advanceTimersByTime(1)
    await nextTick()
    expect(shown(meta())).toBe('5 Dec · 1–161')
  })

  it('makes a flat tree: Latest at level 1, the prompts at level 2 with their places, the one in view current', async () => {
    await mountOutline({ currentId: 9 })

    expect(tree().getAttribute('aria-label')).toBe('Topics and prompts')
    expect([latest().getAttribute('aria-level'), latest().getAttribute('aria-posinset'), latest().getAttribute('aria-setsize')]).toEqual(['1', '1', '1'])
    expect(latest().getAttribute('aria-expanded')).toBe('true')
    expect(latest().getAttribute('aria-current')).toBe('location')
    const items = PROMPTS.map(p => promptItem(p.id))
    expect(items.map(li => [li.getAttribute('aria-level'), li.getAttribute('aria-posinset'), li.getAttribute('aria-setsize')]))
      .toEqual([['2', '1', '4'], ['2', '2', '4'], ['2', '3', '4'], ['2', '4', '4']])
    expect(items.map(li => li.getAttribute('aria-current'))).toEqual([null, null, 'location', null])
  })

  it('selects the prompt in view and only it: never Latest, which holds it, nor the focused row, and none once none is in view', async () => {
    const { props } = await mountOutline({ currentId: 9 })
    const selected = () => [latest(), ...PROMPTS.map(p => promptItem(p.id))].map(el => el.getAttribute('aria-selected'))
    expect(selected()).toEqual(['false', 'false', 'false', 'true', 'false'])

    props.value = { ...props.value, currentId: 1 }
    await nextTick()
    expect(selected()).toEqual(['false', 'true', 'false', 'false', 'false'])

    promptItem(11).focus()
    await nextTick()
    expect(selected()).toEqual(['false', 'true', 'false', 'false', 'false'])

    props.value = { ...props.value, currentId: null }
    await nextTick()
    expect(selected()).toEqual(['false', 'false', 'false', 'false', 'false'])
  })

  it('describes each prompt by its whole words, its files and its full time, and a queued one by when it ran', async () => {
    await mountOutline()
    const description = (id: number) => text(document.getElementById(promptItem(id).getAttribute('aria-describedby')!))

    expect(description(1)).toBe('Why does the Telegram webhook 404? It started after the renewal. Fri 4 Dec 2026 · 9:12 am')
    expect(description(5)).toBe('Fri 4 Dec 2026 · 3:42 pm')
    expect(description(9)).toBe('Sat 5 Dec 2026 · 9:44 am. Queued until 9:46 am')
    expect(description(11)).toBe('incident-timeline.png, guest-faq-notes.md. Sat 5 Dec 2026 · 10:02 am')
  })

  it('joins a description\'s parts with a period only where the part before it ends no sentence', async () => {
    await mountOutline({ outline: { ...OUTLINE, prompts: [
      { ...PROMPTS[0]!, id: 21, text: 'Rotate the token now!\nThen redeploy' },
      { ...PROMPTS[0]!, id: 22, text: 'Is it the proxy?\nOr the DNS?', attachments: ['dig.txt'] },
    ] } })
    const description = (id: number) => text(document.getElementById(promptItem(id).getAttribute('aria-describedby')!))

    expect(description(21)).toBe('Rotate the token now! Then redeploy. Fri 4 Dec 2026 · 9:12 am')
    expect(description(22)).toBe('Is it the proxy? Or the DNS? dig.txt. Fri 4 Dec 2026 · 9:12 am')
  })

  it('leaves Latest untinted, unexpanded and marks no prompt when none is in view', async () => {
    await mountOutline({ outline: { ...OUTLINE, rows: 0, prompts: [] } })
    expect(latest().hasAttribute('aria-expanded')).toBe(false)
    expect(latest().getAttribute('aria-current')).toBeNull()
    expect(shown(meta())).toBe('')
    expect(document.querySelectorAll('[data-testid="chat-outline-prompt"]')).toHaveLength(0)
  })

  it('shows a still skeleton while loading, and the running mark while a reply streams', async () => {
    const { props } = await mountOutline({ outline: null, loading: true })
    const skeleton = document.querySelector('[data-testid="chat-outline-loading"]')!
    expect(skeleton.getAttribute('aria-busy')).toBe('true')
    expect(text(skeleton)).toBe('Loading the outline…')
    expect(document.querySelector('[role="tree"]')).toBeNull()

    props.value = { outline: OUTLINE, running: true }
    await nextTick()
    const lines = () => [...latest().querySelectorAll('[data-testid="chat-outline-heading"], .block')].map(spoken)
    const dot = () => latest().querySelector('[data-testid="chat-outline-heading"] .bg-info')
    expect(lines()).toEqual(['Latest (not yet summarized)', '4–5 Dec · rows 1 to 161', 'Reply in progress'])
    expect(dot()?.getAttribute('aria-hidden')).toBe('true')
    props.value = { outline: OUTLINE, running: false }
    await nextTick()
    expect(lines()).toEqual(['Latest (not yet summarized)', '4–5 Dec · rows 1 to 161'])
    expect(dot()).toBeNull()
  })
})

/** A browser drops the focus of an element moved within the document, as removed and inserted again; jsdom keeps it. */
function dropFocusOnMove() {
  const insert = Node.prototype.insertBefore
  vi.spyOn(Node.prototype, 'insertBefore').mockImplementation(function <T extends Node>(this: Node, node: T, child: Node | null): T {
    const focused = document.activeElement
    if (node.isConnected && focused instanceof HTMLElement && node.contains(focused)) focused.blur()
    return insert.call(this, node, child) as T
  })
}

/** The tree's items 24 px each, the first stuck to the top, in a column 48 px tall scrolled `top` px down. */
function layColumn(top: number) {
  const column = tree().parentElement!
  let at = top
  Object.defineProperty(column, 'scrollTop', { configurable: true, get: () => at, set: (v: number) => (at = Math.max(0, v)) })
  vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (this: HTMLElement) {
    const i = [...document.querySelectorAll('[role="treeitem"]')].indexOf(this)
    const y = this === column || i <= 0 ? 0 : i * 24 - at
    const height = this === column ? 48 : 24
    return { top: y, bottom: y + height, left: 0, right: 256, width: 256, height, x: 0, y, toJSON: () => ({}) } as DOMRect
  })
  return column
}

describe('ChatOutline: its column follows the prompt in view (M1-40)', () => {
  it('keeps Latest, its running mark and its tint at the column\'s top while the prompts scroll under it (M1-49)', async () => {
    await mountOutline({ currentId: 11, running: true })
    expect(latest().classList).toContain('sticky')
    expect(latest().classList).toContain('top-0')
    expect(latest().classList).toContain('bg-(--ol-bg)')
  })

  it('scrolls up to a prompt scrolled out above, until it sits below Latest, and for the first prompt to the top', async () => {
    const { props } = await mountOutline({ currentId: 11 })
    const column = layColumn(72)

    props.value = { ...props.value, currentId: 5 }
    await flushPromises()
    // Prompt 5, the third item, sits 4 px below Latest's 24 px.
    expect(column.scrollTop).toBe(20)

    props.value = { ...props.value, currentId: 1 }
    await flushPromises()
    expect(column.scrollTop).toBe(0)
  })

  it('scrolls to the prompt in view while Latest, which stays in sight, holds focus, and not while a prompt does', async () => {
    const { props } = await mountOutline({ currentId: 11 })
    const column = layColumn(72)
    latest().focus()
    await nextTick()

    // A jump from Latest reaches its first prompt, which the column then shows under it.
    props.value = { ...props.value, currentId: 1 }
    await flushPromises()
    expect(column.scrollTop).toBe(0)
    expect(document.activeElement).toBe(latest())

    column.scrollTop = 72
    promptItem(11).focus()
    await nextTick()
    props.value = { ...props.value, currentId: 5 }
    await flushPromises()
    expect(column.scrollTop).toBe(72)
    expect(document.activeElement).toBe(promptItem(11))
  })

  it('scrolls down to a prompt below the column, and not at all for one in view', async () => {
    const { props } = await mountOutline({ currentId: 1 })
    const column = layColumn(0)

    props.value = { ...props.value, currentId: 5 }
    await flushPromises()
    expect(column.scrollTop).toBe(28)

    props.value = { ...props.value, currentId: 1 }
    await flushPromises()
    expect(column.scrollTop).toBe(0)
    props.value = { ...props.value, currentId: 5 }
    await flushPromises()
    props.value = { ...props.value, currentId: 1 }
    await flushPromises()
    expect(column.scrollTop).toBe(0)
  })

  /** TOPICS' tree, each heading 48 px and each prompt 24 px, in a column `height` px tall scrolled `top` px down. */
  function layTopics(top: number, height: number) {
    const column = tree().parentElement!
    let at = top
    Object.defineProperty(column, 'scrollTop', { configurable: true, get: () => at, set: (v: number) => (at = Math.max(0, v)) })
    vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (this: HTMLElement) {
      if (this === column) return { top: 0, bottom: height, left: 0, right: 256, width: 256, height, x: 0, y: 0, toJSON: () => ({}) } as DOMRect
      let y = -at
      let size = 0
      for (const item of document.querySelectorAll<HTMLElement>('[role="treeitem"]')) {
        // Latest's marks each add a 16 px line under its meta line.
        const marks = ['Reply in progress', 'Summarizing…'].filter(mark => item.textContent?.includes(mark)).length
        size = item.dataset.promptId ? 24 : 48 + 16 * marks
        if (item === this) break
        y += size
      }
      return { top: y, bottom: y + size, left: 0, right: 256, width: 256, height: size, x: 0, y, toJSON: () => ({}) } as DOMRect
    })
    return column
  }

  it('brings a topic\'s heading into sight, flush at the top, with its prompt where both fit, and for a heading cut above', async () => {
    const { props } = await mountOutline({ outline: TOPICS, currentId: 1, currentGroup: 't-4' })
    // Prompt 35 sits under heading 7 at 96–144, its rows 144–168.
    const column = layTopics(200, 120)
    props.value = { ...props.value, currentId: 35, currentGroup: 't-7' }
    await flushPromises()
    expect(column.scrollTop).toBe(96)

    // Prompt 44, at 168–192, is in sight, but its heading is cut 14 px.
    props.value = { ...props.value, currentId: 1, currentGroup: 't-4' }
    await flushPromises()
    column.scrollTop = 110
    props.value = { ...props.value, currentId: 44, currentGroup: 't-7' }
    await flushPromises()
    expect(column.scrollTop).toBe(96)
  })

  it('follows the prompt in view again as a running reply or a summary adds its line to Latest above it (M1-49, M1-50)', async () => {
    const { props } = await mountOutline({ outline: TOPICS, currentId: 59, currentGroup: 'latest' })
    const column = layTopics(0, 120)
    props.value = { ...props.value, currentId: 63 }
    await flushPromises()
    // Prompt 63's row ends at 288, 4 px clear of the column's bottom.
    expect(column.scrollTop).toBe(172)

    props.value = { ...props.value, running: true }
    await flushPromises()
    expect(column.scrollTop).toBe(188)

    props.value = { ...props.value, outline: { ...TOPICS, summarizing: true } }
    await flushPromises()
    expect(column.scrollTop).toBe(204)
  })

  it('leaves the column where the reader put it while they are in the outline as Latest grows', async () => {
    const { props } = await mountOutline({ outline: TOPICS, currentId: 59, currentGroup: 'latest' })
    const column = layTopics(0, 120)
    props.value = { ...props.value, currentId: 63 }
    await flushPromises()
    topicItem(4).focus()
    await nextTick()
    column.scrollTop = 0

    props.value = { ...props.value, running: true }
    await flushPromises()

    expect(column.scrollTop).toBe(0)
    expect(document.activeElement).toBe(topicItem(4))
  })

  it('leaves the column where the reader scrolled it when the outline loads again with Latest\'s marks unchanged', async () => {
    const { props } = await mountOutline({ outline: TOPICS, currentId: 59, currentGroup: 'latest', running: true })
    const column = layTopics(0, 120)
    props.value = { ...props.value, currentId: 63 }
    await flushPromises()
    column.scrollTop = 0

    props.value = { ...props.value, outline: { ...TOPICS } }
    await flushPromises()

    expect(column.scrollTop).toBe(0)
  })

  it('brings the heading along only while the heading, the prompt and the bottom\'s 4 px margin fit the column', async () => {
    const { props } = await mountOutline({ outline: TOPICS, currentId: 1, currentGroup: 't-4' })
    // Heading 7 and prompt 44 span 96–192: 100 px with the margin.
    const column = layTopics(110, 99)
    props.value = { ...props.value, currentId: 44, currentGroup: 't-7' }
    await flushPromises()
    expect(column.scrollTop).toBe(110)

    vi.restoreAllMocks()
    const roomy = layTopics(110, 100)
    props.value = { ...props.value, currentId: 1, currentGroup: 't-4' }
    await flushPromises()
    roomy.scrollTop = 110
    props.value = { ...props.value, currentId: 44, currentGroup: 't-7' }
    await flushPromises()
    expect(roomy.scrollTop).toBe(96)
  })
})

describe('ChatOutline: keys and jumps (APG tree, D38)', () => {
  it('holds one tab stop that moves with the arrows, Home and End', async () => {
    await mountOutline()
    const stops = () => [...document.querySelectorAll('[role="treeitem"]')].filter(el => el.getAttribute('tabindex') === '0')
    expect(stops()).toEqual([latest()])

    latest().focus()
    await key('ArrowRight')
    expect(document.activeElement).toBe(promptItem(1))
    await key('ArrowDown')
    expect(document.activeElement).toBe(promptItem(5))
    await key('End')
    expect(document.activeElement).toBe(promptItem(11))
    await key('ArrowDown')
    expect(document.activeElement).toBe(promptItem(11))
    await key('ArrowLeft')
    expect(document.activeElement).toBe(latest())
    await key('ArrowUp')
    expect(document.activeElement).toBe(latest())
    await key('ArrowLeft')
    expect(document.activeElement).toBe(latest())
    await key('Home')
    expect(document.activeElement).toBe(latest())
    expect(stops()).toEqual([latest()])
  })

  it('jumps on Enter, Space and a click, Latest to its first row, and Beginning and End to the conversation\'s ends', async () => {
    const { events } = await mountOutline()
    promptItem(5).focus()
    await key('Enter')
    await key(' ')
    promptItem(9).click()
    expect(events.jump).toEqual([5, 5, 9])
    expect(document.activeElement).toBe(promptItem(5))

    latest().focus()
    await key('Enter')
    await key(' ')
    latest().click()
    document.querySelector<HTMLElement>('[data-testid="chat-outline-beginning"]')!.click()
    document.querySelector<HTMLElement>('[data-testid="chat-outline-end"]')!.click()
    expect(events).toEqual({ jump: [5, 5, 9], heading: 3, start: 1, end: 1 })
  })

  it('leaves a key held with a modifier to the browser and moves nothing', async () => {
    const { events } = await mountOutline()
    promptItem(5).focus()
    const keys = [{ key: 'ArrowLeft', altKey: true }, { key: 'Enter', metaKey: true }, { key: 'ArrowDown', shiftKey: true }, { key: 'Home', ctrlKey: true }]
    const prevented: boolean[] = []
    for (const init of keys) {
      const e = new KeyboardEvent('keydown', { ...init, bubbles: true, cancelable: true })
      promptItem(5).dispatchEvent(e)
      await flushPromises()
      prevented.push(e.defaultPrevented)
    }
    expect(prevented).toEqual([false, false, false, false])
    expect(document.activeElement).toBe(promptItem(5))
    expect(events.jump).toEqual([])

    await key('ArrowDown')
    expect(document.activeElement).toBe(promptItem(9))
  })

  it('moves its tab stop to the prompt in view while focus is elsewhere, and leaves it while focus is in the tree', async () => {
    const { props } = await mountOutline({ currentId: 1 })
    expect(promptItem(1).getAttribute('tabindex')).toBe('0')

    props.value = { ...props.value, currentId: 9 }
    await nextTick()
    expect(promptItem(9).getAttribute('tabindex')).toBe('0')
    expect(promptItem(1).getAttribute('tabindex')).toBe('-1')

    promptItem(9).focus()
    await key('ArrowUp')
    props.value = { ...props.value, currentId: 11 }
    await nextTick()
    expect(promptItem(5).getAttribute('tabindex')).toBe('0')
    expect(document.activeElement).toBe(promptItem(5))
  })

  it('puts its tab stop on the prompt in view once focus leaves the tree, after a jump made from it', async () => {
    const { props } = await mountOutline({ currentId: 9 })
    latest().focus()
    await key('Enter')
    props.value = { ...props.value, currentId: 1 }
    await nextTick()
    expect(latest().getAttribute('tabindex')).toBe('0')

    latest().blur()
    await nextTick()
    expect(promptItem(1).getAttribute('tabindex')).toBe('0')
    expect(latest().getAttribute('tabindex')).toBe('-1')
  })

  it('falls back to Latest for its tab stop once the prompt holding it is deleted', async () => {
    const { props } = await mountOutline({ currentId: 5 })
    props.value = { ...props.value, outline: { ...OUTLINE, prompts: PROMPTS.filter(p => p.id !== 5) } }
    await nextTick()
    expect(latest().getAttribute('tabindex')).toBe('0')
  })
})

describe('ChatOutline: the preview (M1-45, F17, D40)', () => {
  const preview = () => document.querySelector('[data-testid="chat-outline-preview"]')

  it('shows the whole prompt, its full time and its row on focus, and Escape hides it without leaving the tree', async () => {
    const outer = vi.fn()
    document.addEventListener('keydown', outer)
    await mountOutline()
    promptItem(1).focus()
    await flushPromises()
    expect(tip(preview())).toBe('Why does the Telegram webhook 404? It started after the renewal. Fri 4 Dec 2026 · 9:12 am · row 1')

    const hide = await key('Escape')
    expect(preview()).toBeNull()
    expect(outer).not.toHaveBeenCalled()
    expect(hide.defaultPrevented).toBe(false)

    await key('Escape')
    expect(outer).toHaveBeenCalledTimes(1)
    document.removeEventListener('keydown', outer)
  })

  it('opens on hover and stays while the pointer leaves its row for it, until the pointer is elsewhere (WCAG 1.4.13)', async () => {
    await mountOutline()
    const row = promptItem(5).firstElementChild!
    pointer('enter', row)
    await hoverDelay()
    await flushPromises()
    expect(tip(preview())).toBe('ok Fri 4 Dec 2026 · 3:42 pm · row 5')

    pointer('leave', row)
    await flushPromises()
    expect(tip(preview())).toBe('ok Fri 4 Dec 2026 · 3:42 pm · row 5')
    pointer('enter', preview()!)
    await flushPromises()
    expect(preview()).not.toBeNull()
  })

  it('closes a hovered preview on Escape while focus is outside the tree, and leaves the Escape to the page', async () => {
    const outer = vi.fn()
    document.addEventListener('keydown', outer)
    await mountOutline()
    pointer('enter', promptItem(5).firstElementChild!)
    await hoverDelay()
    await flushPromises()
    expect(preview()).not.toBeNull()

    await key('Escape', document.body)
    expect(preview()).toBeNull()
    expect(outer).toHaveBeenCalledTimes(1)
    document.removeEventListener('keydown', outer)
  })

  it('opens no preview for the focus a press gives a row, and a press closes one open', async () => {
    const { events } = await mountOutline()
    promptItem(9).focus()
    await flushPromises()
    expect(preview()).not.toBeNull()

    pointer('down', promptItem(5))
    promptItem(5).focus()
    promptItem(5).click()
    await flushPromises()
    expect(document.activeElement).toBe(promptItem(5))
    expect(events.jump).toEqual([5])
    expect(preview()).toBeNull()

    window.dispatchEvent(new PointerEvent('pointerup'))
    await new Promise(resolve => setTimeout(resolve, 0))
    await key('ArrowDown')
    expect(tip(preview())).toBe('Rotate the token Sat 5 Dec 2026 · 9:44 am · row 9 Queued until 9:46 am')
  })

  it('opens no preview for the focus a tap gives a row, which comes after the tap\'s pointerup', async () => {
    const { events } = await mountOutline()
    const row = promptItem(5)
    row.dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, pointerType: 'touch' }))
    row.dispatchEvent(new PointerEvent('pointerup', { bubbles: true, pointerType: 'touch' }))
    await new Promise(resolve => setTimeout(resolve, 0))
    row.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    row.focus()
    row.click()
    await flushPromises()
    expect(events.jump).toEqual([5])
    expect(preview()).toBeNull()

    await key('ArrowDown')
    expect(tip(preview())).toBe('Rotate the token Sat 5 Dec 2026 · 9:44 am · row 9 Queued until 9:46 am')
  })

  it('shows the focused prompt, not the one under a resting pointer, once focus moves after the hover', async () => {
    await mountOutline()
    pointer('enter', promptItem(1).firstElementChild!)
    await hoverDelay()
    await flushPromises()
    expect(tip(preview())).toBe('Why does the Telegram webhook 404? It started after the renewal. Fri 4 Dec 2026 · 9:12 am · row 1')

    promptItem(11).focus()
    await flushPromises()
    expect(document.querySelectorAll('[data-testid="chat-outline-preview"]')).toHaveLength(1)
    expect(tip(preview())).toBe('2 attachments: incident-timeline.png, guest-faq-notes.md Sat 5 Dec 2026 · 10:02 am · row 11')
  })

  it('shows the focused prompt\'s preview again once the pointer that hovered another row is elsewhere', async () => {
    await mountOutline()
    promptItem(1).focus()
    await flushPromises()
    const row = promptItem(9).firstElementChild!
    pointer('enter', row)
    await hoverDelay()
    await flushPromises()
    expect(tip(preview())).toBe('Rotate the token Sat 5 Dec 2026 · 9:44 am · row 9 Queued until 9:46 am')

    pointer('leave', row)
    // reka starts tracking the pointer past the row's grace area on the next tick.
    await flushPromises()
    document.body.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, clientX: 900, clientY: 900, pointerType: 'mouse' }))
    await flushPromises()
    expect(document.querySelectorAll('[data-testid="chat-outline-preview"]')).toHaveLength(1)
    expect(tip(preview())).toBe('Why does the Telegram webhook 404? It started after the renewal. Fri 4 Dec 2026 · 9:12 am · row 1')

    await key('Escape')
    expect(preview()).toBeNull()
  })

  it('keeps a preview focus opened while the outline\'s column scrolls to its row', async () => {
    await mountOutline()
    promptItem(11).focus()
    await flushPromises()
    document.querySelector('[role="tree"]')!.parentElement!.dispatchEvent(new Event('scroll'))
    await flushPromises()
    expect(tip(preview())).toBe('2 attachments: incident-timeline.png, guest-faq-notes.md Sat 5 Dec 2026 · 10:02 am · row 11')
  })

  it('names the files of an attachments-only prompt, and a queued prompt\'s time in the queue', async () => {
    await mountOutline()
    promptItem(11).focus()
    await flushPromises()
    expect(tip(preview())).toBe('2 attachments: incident-timeline.png, guest-faq-notes.md Sat 5 Dec 2026 · 10:02 am · row 11')

    promptItem(9).focus()
    await flushPromises()
    expect(tip(preview())).toBe('Rotate the token Sat 5 Dec 2026 · 9:44 am · row 9 Queued until 9:46 am')
  })

  it('opens right of a row beside the host, above one level with the composer, and below one under 736 px', async () => {
    const shell = createChatShell({ settleMs: 0 })
    const host = document.createElement('div')
    document.body.appendChild(host)
    shell.host.value = host
    shell.width.value = 1440
    vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (this: HTMLElement) {
      const bottom = this === host ? 600 : this.parentElement?.dataset.promptId === '11' ? 650 : 100
      return { top: bottom - 24, bottom, left: 0, right: 256, width: 256, height: 24, x: 0, y: bottom - 24, toJSON: () => ({}) } as DOMRect
    })
    await mountOutline({}, shell)
    const side = () => preview()?.getAttribute('data-side-rule')

    promptItem(1).focus()
    await flushPromises()
    expect(side()).toBe('right')
    promptItem(11).focus()
    await flushPromises()
    expect(side()).toBe('top')

    shell.width.value = 735
    promptItem(1).focus()
    await flushPromises()
    expect(side()).toBe('bottom')
  })
})

/** A window losing focus blurs its focused element, and gives that element a focus event again when it gets focus back. */
async function windowRefocus(el: HTMLElement) {
  el.blur()
  await flushPromises()
  el.focus()
  await flushPromises()
}
/** reka forgets a press on its trigger 1 ms after the pointerup. */
const pressOver = () => new Promise(resolve => setTimeout(resolve, 5))

// A row's preview opens on a focus only as on a row reached by keyboard (WCAG 1.4.13), not on the focus Chromium gives
// back to a row clicked with the pointer when its window gets focus again.
describe('ChatOutline: a row\'s preview when focus comes back to it (JF-824)', () => {
  const preview = () => document.querySelector('[data-testid="chat-outline-preview"]')
  let restoreFocusVisible: () => void
  beforeEach(() => {
    restoreFocusVisible = stubFocusVisible()
  })
  afterEach(() => restoreFocusVisible())

  it('opens no preview on a row clicked with the pointer when the window gives it focus back', async () => {
    const { events } = await mountOutline()
    clickWithPointer(promptItem(5))
    await pressOver()
    expect(events.jump).toEqual([5])
    expect(document.activeElement).toBe(promptItem(5))
    expect(preview()).toBeNull()

    await windowRefocus(promptItem(5))

    expect(document.activeElement).toBe(promptItem(5))
    expect(preview()).toBeNull()
  })

  it('shows a row reached from the keyboard its preview again when the window gives it focus back', async () => {
    await mountOutline()
    await key('Tab', document.body)
    promptItem(9).focus()
    await flushPromises()
    expect(tip(preview())).toBe('Rotate the token Sat 5 Dec 2026 · 9:44 am · row 9 Queued until 9:46 am')

    await windowRefocus(promptItem(9))

    expect(document.activeElement).toBe(promptItem(9))
    expect(tip(preview())).toBe('Rotate the token Sat 5 Dec 2026 · 9:44 am · row 9 Queued until 9:46 am')
  })

  it('still previews a hovered row after a pointer click, and the next row ↓ moves focus to', async () => {
    const { events } = await mountOutline()
    clickWithPointer(promptItem(5))
    await pressOver()
    expect(events.jump).toEqual([5])
    const row = promptItem(1).firstElementChild!
    pointer('enter', row)
    await hoverDelay()
    await flushPromises()
    expect(tip(preview())).toBe('Why does the Telegram webhook 404? It started after the renewal. Fri 4 Dec 2026 · 9:12 am · row 1')

    pointer('leave', row)
    await flushPromises()
    document.body.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, clientX: 900, clientY: 900, pointerType: 'mouse' }))
    await flushPromises()
    expect(preview()).toBeNull()

    await key('ArrowDown')
    expect(document.activeElement).toBe(promptItem(9))
    expect(tip(preview())).toBe('Rotate the token Sat 5 Dec 2026 · 9:44 am · row 9 Queued until 9:46 am')
  })
})

// Topics as M1's mockup has them: one on 4 Dec, one across 4 and 5 Dec, then Latest today. A prompt's id is its row.
const at = (row: number, createdAt: string): OutlinePrompt => ({ id: row, row, createdAt, receivedAt: null, line: `Prompt on row ${row}`, text: `Prompt on row ${row}`, attachments: [] })
const TOPIC_PROMPTS = [
  at(1, '2026-12-04T03:42:00Z'), at(9, '2026-12-04T04:10:00Z'),
  at(35, '2026-12-04T10:12:00Z'), at(44, '2026-12-05T04:14:00Z'),
  at(59, '2026-12-05T05:00:00Z'), at(63, '2026-12-05T06:00:00Z'),
]
const TOPICS: ConversationOutline = {
  rows: 70,
  lastId: 70,
  timezone: ZONE,
  prompts: TOPIC_PROMPTS,
  topics: [
    { id: 4, heading: 'Telegram webhook 404s after the certificate renewal', from: 1, to: 34, firstId: 1, lastId: 34 },
    { id: 7, heading: 'Rotating the bot token and re-registering the webhook', from: 35, to: 58, firstId: 35, lastId: 58 },
  ],
  summarizing: false,
  unavailable: null,
}
const topicItem = (id: number) => document.querySelector<HTMLElement>(`[data-testid="chat-outline-topic"][data-topic-id="${id}"]`)!
const topicMeta = (id: number) => topicItem(id).querySelector('[data-testid="chat-outline-topic-meta"]')
/** Every treeitem in order: its key, level, place among its siblings and expanded state. */
const treeShape = () => [...document.querySelectorAll<HTMLElement>('[role="tree"] [role="treeitem"]')].map(li => [
  li.dataset.topicId ? `t-${li.dataset.topicId}` : li.dataset.promptId ? `p-${li.dataset.promptId}` : 'latest',
  li.getAttribute('aria-level'), li.getAttribute('aria-posinset'), li.getAttribute('aria-setsize'), li.getAttribute('aria-expanded'),
].map(String).join(' '))
/** A tooltip's own words: reka also renders a hidden copy for its role="tooltip". */
function tipWords(el: Element | null) {
  const copy = el?.cloneNode(true) as Element | undefined
  copy?.querySelectorAll('[role="tooltip"]').forEach(n => n.remove())
  return text(copy ?? null)
}

describe('ChatOutline: topics (JF-691, M1-43, M1-44, M1-46)', () => {
  it('lists each topic with its heading, its days and its rows, its prompts beneath, then Latest from the row after it', async () => {
    await mountOutline({ outline: TOPICS })

    expect(treeShape()).toEqual([
      't-4 1 1 3 true', 'p-1 2 1 2 null', 'p-9 2 2 2 null',
      't-7 1 2 3 true', 'p-35 2 1 2 null', 'p-44 2 2 2 null',
      'latest 1 3 3 true', 'p-59 2 1 2 null', 'p-63 2 2 2 null',
    ])
    expect(text(topicItem(4).querySelector('[data-testid="chat-outline-heading"]'))).toBe('Telegram webhook 404s after the certificate renewal')
    // Never clamped: WCAG 1.4.12's text spacing put a clamped heading's last words out of sight.
    expect(topicItem(4).querySelector('[data-testid="chat-outline-heading"]')!.className).not.toContain('line-clamp')
    // A topic's heading is a block, its own 20 px leading spacing its lines; Latest's one word sits inline, as M1-47's
    // does, so its row keeps the line the meta line's 24 px row gives it.
    expect(topicItem(4).querySelector('[data-testid="chat-outline-heading"]')!.classList).toContain('block')
    expect(latest().querySelector('[data-testid="chat-outline-heading"]')!.classList).not.toContain('block')
    expect([shown(topicMeta(4)), spoken(topicMeta(4))]).toEqual(['4 Dec · 1–34', '4 Dec · rows 1 to 34'])
    expect([shown(topicMeta(7)), spoken(topicMeta(7))]).toEqual(['4–5 Dec · 35–58', '4–5 Dec · rows 35 to 58'])
    expect([shown(meta()), spoken(meta())]).toEqual(['59–70', 'rows 59 to 70'])
    // The clock alone on the topic's first day, its own day on a later one (F13).
    const times = [35, 44, 59].map(id => text(promptItem(id).querySelector('[data-testid="chat-outline-prompt-time"] .pointer-coarse\\:hidden')))
    expect(times).toEqual(['3:42 pm', '5 Dec, 9:44 am', '10:30 am'])
    // Latest follows the topics in the list, so it no longer sticks to the column's top.
    expect(latest().classList).not.toContain('sticky')
  })

  it('marks the topic in view: its row tinted, its node filled and current, the others hollow', async () => {
    const { props } = await mountOutline({ outline: TOPICS, currentId: 44, currentGroup: 't-7' })
    const node = (id: number) => topicItem(id).querySelector('[data-testid="chat-outline-topic-node"]')!.classList

    expect([topicItem(4), topicItem(7), latest()].map(li => li.getAttribute('aria-current'))).toEqual([null, 'location', null])
    expect(promptItem(44).getAttribute('aria-current')).toBe('location')
    expect(topicItem(7).querySelector('[data-testid="chat-outline-heading"]')!.classList).toContain('text-emerald-700')
    expect(topicItem(7).firstElementChild!.classList).toContain('bg-emerald-500/10')
    expect(node(7)).toContain('bg-emerald-600')
    expect([node(4).contains('border-neutral-400'), node(4).contains('bg-emerald-600')]).toEqual([true, false])
    expect(topicMeta(7)!.classList).toContain('text-fg-primary')

    // A row in view under the first topic, whose prompt line above it is still the last one read.
    props.value = { ...props.value, currentId: 9, currentGroup: 't-4' }
    await nextTick()
    expect([topicItem(4), topicItem(7)].map(li => li.getAttribute('aria-current'))).toEqual(['location', null])
    expect(promptItem(9).getAttribute('aria-current')).toBe('location')
  })

  it('folds a topic on its chevron and opens it again, without jumping, and the page keeps each fold', async () => {
    const { events, folds } = await mountOutline({ outline: TOPICS })
    const chevron = () => topicItem(4).querySelector<HTMLElement>('[data-testid="chat-outline-chevron"]')!

    chevron().click()
    await nextTick()
    expect(folds).toEqual([['t-4', true]])
    expect(topicItem(4).getAttribute('aria-expanded')).toBe('false')
    expect(document.querySelector('[data-prompt-id="1"]')).toBeNull()
    expect(chevron().querySelector('svg')!.classList).toContain('-rotate-90')
    expect(chevron().getAttribute('aria-hidden')).toBe('true')

    chevron().click()
    await nextTick()
    expect(folds).toEqual([['t-4', true], ['t-4', false]])
    expect(topicItem(4).getAttribute('aria-expanded')).toBe('true')
    expect(promptItem(1)).not.toBeNull()
    expect(events.heading).toBe(0)
  })

  it('folds with ← and opens with → on a topic and on Latest; → enters an open one and ← goes from a prompt to its group', async () => {
    const { folds } = await mountOutline({ outline: TOPICS })
    topicItem(4).focus()

    await key('ArrowLeft')
    expect(topicItem(4).getAttribute('aria-expanded')).toBe('false')
    await key('ArrowLeft')
    expect(folds).toEqual([['t-4', true]])
    await key('ArrowRight')
    expect(topicItem(4).getAttribute('aria-expanded')).toBe('true')
    await key('ArrowRight')
    expect(document.activeElement).toBe(promptItem(1))
    await key('ArrowLeft')
    expect(document.activeElement).toBe(topicItem(4))

    latest().focus()
    await key('ArrowLeft')
    expect([latest().getAttribute('aria-expanded'), document.querySelector('[data-prompt-id="59"]')]).toEqual(['false', null])
    await key('ArrowDown')
    expect(document.activeElement).toBe(latest())
    await key('ArrowRight')
    expect(latest().getAttribute('aria-expanded')).toBe('true')
    expect(folds).toEqual([['t-4', true], ['t-4', false], ['latest', true], ['latest', false]])
  })

  it('folds Latest while no topic has come, as JF-232\'s Latest could not', async () => {
    await mountOutline({ currentId: 5 })
    latest().focus()

    await key('ArrowLeft')
    expect(latest().getAttribute('aria-expanded')).toBe('false')
    expect(document.querySelectorAll('[data-testid="chat-outline-prompt"]')).toHaveLength(0)
    expect(latest().getAttribute('tabindex')).toBe('0')
  })

  it('hands the tab stop to a folded topic\'s row while the prompt in view sits under it', async () => {
    await mountOutline({ outline: TOPICS, currentId: 9, currentGroup: 't-4', folded: ['t-4'] })

    const stops = [...document.querySelectorAll<HTMLElement>('[role="treeitem"]')].filter(li => li.tabIndex === 0)
    expect(stops).toEqual([topicItem(4)])
    expect(topicItem(4).getAttribute('aria-current')).toBe('location')
  })

  it('jumps to a topic on a click, Enter or Space on its row, naming the topic to the page', async () => {
    const { headings, events } = await mountOutline({ outline: TOPICS })

    topicItem(7).click()
    topicItem(4).focus()
    await key('Enter')
    await key(' ')
    expect(headings).toEqual(['t-7', 't-4', 't-4'])
    expect(events.jump).toEqual([])
  })

  it('keeps a pressed heading under the pointer while focus leaves another topic, so the press jumps', async () => {
    const { headings } = await mountOutline({ outline: TOPICS, currentId: 63, currentGroup: 'latest' })
    topicItem(7).focus()
    await nextTick()
    const column = layColumn(0)

    // A browser's mousedown moves the focus as a blur, a microtask checkpoint once its listener returns, then a focus.
    pointer('down', topicItem(4))
    topicItem(7).blur()
    await flushPromises()
    topicItem(4).focus()
    await flushPromises()
    expect(column.scrollTop).toBe(0)
    topicItem(4).click()
    await flushPromises()

    expect(headings).toEqual(['t-4'])
    expect(document.activeElement).toBe(topicItem(4))
    expect(column.scrollTop).toBe(0)
  })

  it('keeps focus on Latest when a summary puts a new topic ahead of it', async () => {
    // Three prompts move under the new topic, so Vue moves Latest past them rather than them ahead of it.
    const prompts = [...TOPIC_PROMPTS.slice(0, 4), ...[59, 61, 63, 65].map(row => at(row, '2026-12-05T05:00:00Z'))]
    const { props } = await mountOutline({ outline: { ...TOPICS, prompts } })
    latest().focus()
    await nextTick()
    const drafted = { id: 9, heading: 'Drafting FAQ.md from guest questions', from: 59, to: 64, firstId: 59, lastId: 64 }
    dropFocusOnMove()

    props.value = { ...props.value, outline: { ...TOPICS, prompts, topics: [...TOPICS.topics, drafted] } }
    await flushPromises()

    expect(treeShape().slice(6)).toEqual(['t-9 1 3 4 true', 'p-59 2 1 3 null', 'p-61 2 2 3 null', 'p-63 2 3 3 null',
      'latest 1 4 4 true', 'p-65 2 1 1 null'])
    expect(document.activeElement).toBe(latest())
  })

  it('moves focus from a Latest the summary emptied to the topic its prompts moved under', async () => {
    const { props } = await mountOutline({ outline: { ...TOPICS, summarizing: true } })
    latest().focus()
    await nextTick()
    const drafted = { id: 9, heading: 'Drafting FAQ.md from guest questions', from: 59, to: 70, firstId: 59, lastId: 70 }

    props.value = { ...props.value, outline: { ...TOPICS, topics: [...TOPICS.topics, drafted] } }
    await flushPromises()

    expect(document.querySelector('[data-testid="chat-outline-latest"]')).toBeNull()
    expect(document.activeElement).toBe(topicItem(9))
  })

  it('keeps Latest, with no prompt, to mark a running reply or summary once every prompt is under a topic', async () => {
    const drafted = { id: 9, heading: 'Drafting FAQ.md from guest questions', from: 59, to: 70, firstId: 59, lastId: 70 }
    const covered = { ...TOPICS, topics: [...TOPICS.topics, drafted] }
    const { props } = await mountOutline({ outline: covered })
    expect(document.querySelector('[data-testid="chat-outline-latest"]')).toBeNull()

    // Its meta line is empty, with no row after the last topic's and no prompt to date; textContent runs its lines together.
    props.value = { ...props.value, running: true }
    await nextTick()
    expect(spoken(latest())).toBe('Latest (not yet summarized)Reply in progress')
    expect(latest().getAttribute('aria-expanded')).toBeNull()

    props.value = { ...props.value, running: false, outline: { ...covered, summarizing: true } }
    await nextTick()
    expect(spoken(latest())).toBe('Latest (not yet summarized)Summarizing…')
  })

  it('gives a topic whose prompts were all deleted no chevron and nothing to expand', async () => {
    const outline = { ...TOPICS, prompts: TOPIC_PROMPTS.filter(p => p.row > 34) }
    await mountOutline({ outline })

    expect(topicItem(4).getAttribute('aria-expanded')).toBeNull()
    expect(topicItem(4).querySelector('[data-testid="chat-outline-chevron"]')).toBeNull()
    expect([shown(topicMeta(4)), spoken(topicMeta(4))]).toEqual(['1–34', 'rows 1 to 34'])
  })
})

describe('ChatOutline: Latest while a part is summarized or no model can name it (M1-47, M1-50)', () => {
  it('says Summarizing… under Latest\'s meta line while a summary model reads the next part', async () => {
    const { props } = await mountOutline({ outline: { ...TOPICS, summarizing: true } })

    expect(text(latest().querySelector('[data-testid="chat-outline-summarizing"]'))).toBe('Summarizing…')
    expect(latest().querySelector('[data-testid="chat-outline-summarizing"]')!.classList).toContain('italic')

    props.value = { ...props.value, outline: TOPICS }
    await nextTick()
    expect(latest().querySelector('[data-testid="chat-outline-summarizing"]')).toBeNull()
  })

  it('says why no headings come on Latest: on its meta line, in its description and in a tooltip on focus', async () => {
    const reason = 'Topic headings need a summary model. This agent\'s Compaction model is unavailable, so prompts stay listed here until it answers again.'
    await mountOutline({ outline: { ...OUTLINE, unavailable: 'compaction' } })

    expect(shown(meta())).toBe('No headings · 4–5 Dec · 1–161')
    expect(document.getElementById(latest().getAttribute('aria-describedby')!)!.textContent).toBe(reason)
    expect(document.querySelector('[data-testid="chat-outline-why"]')).toBeNull()

    latest().focus()
    await flushPromises()
    expect(tipWords(document.querySelector('[data-testid="chat-outline-why"]'))).toBe(reason)
    await key('Escape')
    expect(document.querySelector('[data-testid="chat-outline-why"]')).toBeNull()
  })

  it('lets the pointer cross other rows to Latest\'s hovered reason: their triggers take no pointer while it shows (WCAG 1.4.13)', async () => {
    await mountOutline({ outline: { ...TOPICS, unavailable: 'compaction' } })
    const why = () => document.querySelector('[data-testid="chat-outline-why"]')
    const closedTriggers = () => [...tree().querySelectorAll('[data-grace-area-trigger][data-state="closed"]')]
      .map(t => t.closest<HTMLElement>('[role="treeitem"]')!)
    expect(tree().hasAttribute('data-hover-tip')).toBe(false)
    expect(tree().className).toContain('[&[data-hover-tip]_[data-grace-area-trigger][data-state=closed]]:pointer-events-none')

    pointer('enter', latest().firstElementChild!)
    await hoverDelay()
    await flushPromises()
    expect(why()).not.toBeNull()
    expect(tree().hasAttribute('data-hover-tip')).toBe(true)
    expect(closedTriggers()).toEqual([topicItem(4), promptItem(1), promptItem(9), topicItem(7), promptItem(35), promptItem(44), promptItem(59), promptItem(63)])

    await key('Escape', document.body)
    expect(why()).toBeNull()
    expect(tree().hasAttribute('data-hover-tip')).toBe(false)
  })

  it('leaves every row\'s pointer alone for a reason focus opened, so hovering another row still previews it', async () => {
    await mountOutline({ outline: { ...TOPICS, unavailable: 'compaction' } })
    latest().focus()
    await flushPromises()
    expect(document.querySelector('[data-testid="chat-outline-why"]')).not.toBeNull()
    expect(tree().hasAttribute('data-hover-tip')).toBe(false)
  })

  it('gives Latest no tooltip and no description while headings can come', async () => {
    await mountOutline({ outline: TOPICS })
    latest().focus()
    await flushPromises()

    expect(latest().getAttribute('aria-describedby')).toBeNull()
    expect(document.querySelector('[data-testid="chat-outline-why"]')).toBeNull()
    expect(shown(meta())).toBe('59–70')
  })
})

describe('ChatOutlineSlim (M1-74)', () => {
  type SlimProps = { outline?: ConversationOutline | null, currentId?: number | null, currentGroup?: string | null, running?: boolean }
  async function mountSlim(initial: SlimProps = {}) {
    const shell = createChatShell({ settleMs: 0 })
    const expand = vi.spyOn(shell, 'expandSlim')
    const events = { heading: 0, start: 0, end: 0 }
    const headings: string[] = []
    const props = ref<SlimProps>({ outline: OUTLINE, ...initial })
    const wrapper = await mountSuspended(defineComponent({
      setup() {
        provide(CHAT_SHELL, shell)
        return () => h(TooltipProvider, { delayDuration: 0 }, () => h(ChatOutlineSlim, {
          ...props.value,
          outline: props.value.outline ?? null,
          onHeading: (key: string) => {
            events.heading++
            headings.push(key)
          },
          onStart: () => events.start++,
          onEnd: () => events.end++,
        }))
      },
    }), { attachTo: document.body })
    mounted.push(wrapper)
    return { events, expand, headings, props }
  }
  const mark = () => document.querySelector<HTMLElement>('[data-testid="chat-outline-slim-mark"]')!
  const slimMark = (key: string) => document.querySelector<HTMLElement>(`[data-testid="chat-outline-slim-mark"][data-mark="${key}"]`)

  it('names Latest\'s mark by its rows and a running reply, and its edges by their rows', async () => {
    await mountSlim({ currentId: 9, running: true })
    expect(mark().getAttribute('aria-label')).toBe('Latest (not yet summarized), rows 1 to 161, reply in progress')
    expect(mark().getAttribute('aria-current')).toBe('location')
    expect(mark().getAttribute('aria-selected')).toBe('true')
    expect(document.querySelector('[data-testid="chat-outline-slim-beginning"]')!.getAttribute('aria-label')).toBe('Beginning, row 1')
    expect(document.querySelector('[data-testid="chat-outline-slim-end"]')!.getAttribute('aria-label')).toBe('End, row 161')
  })

  it('previews Latest on focus, jumps to its first row on Enter, Space and a click, and opens the full outline on Right', async () => {
    const { events, expand } = await mountSlim()
    expect(mark().getAttribute('aria-current')).toBeNull()
    expect(mark().getAttribute('aria-selected')).toBe('false')
    mark().focus()
    await flushPromises()
    expect(tip(document.querySelector('[data-testid="chat-outline-slim-preview"]'))).toBe('Latest (not yet summarized) Rows 1–161 · 4 prompts')

    await key('Enter')
    await key(' ')
    mark().click()
    expect(events).toEqual({ heading: 3, start: 0, end: 0 })
    await key('ArrowRight')
    expect(expand).toHaveBeenCalledWith('chat-ol-slim-latest')

    document.querySelector<HTMLElement>('[data-testid="chat-outline-slim-beginning"]')!.click()
    document.querySelector<HTMLElement>('[data-testid="chat-outline-slim-end"]')!.click()
    expect(events).toEqual({ heading: 3, start: 1, end: 1 })
  })

  it('leaves a key held with a modifier on Latest\'s mark to the browser', async () => {
    const { events, expand } = await mountSlim()
    mark().focus()
    const prevented: boolean[] = []
    for (const init of [{ key: 'Enter', metaKey: true }, { key: 'ArrowRight', altKey: true }, { key: ' ', shiftKey: true }]) {
      const e = new KeyboardEvent('keydown', { ...init, bubbles: true, cancelable: true })
      mark().dispatchEvent(e)
      prevented.push(e.defaultPrevented)
    }
    expect(prevented).toEqual([false, false, false])
    expect(events).toEqual({ heading: 0, start: 0, end: 0 })
    expect(expand).not.toHaveBeenCalled()
  })

  it('keeps Latest\'s hovered preview while the pointer leaves the mark for it, and closes it on Escape from elsewhere', async () => {
    await mountSlim()
    const slimPreview = () => document.querySelector('[data-testid="chat-outline-slim-preview"]')
    pointer('enter', mark())
    await hoverDelay()
    await flushPromises()
    expect(tip(slimPreview())).toBe('Latest (not yet summarized) Rows 1–161 · 4 prompts')

    pointer('leave', mark())
    await flushPromises()
    expect(slimPreview()).not.toBeNull()

    await key('Escape', document.body)
    expect(slimPreview()).toBeNull()
  })

  it('hides the focused mark\'s preview on Escape and keeps it closed for the focus a press gives', async () => {
    const outer = vi.fn()
    document.addEventListener('keydown', outer)
    await mountSlim()
    const slimPreview = () => document.querySelector('[data-testid="chat-outline-slim-preview"]')
    mark().focus()
    await flushPromises()
    await key('Escape')
    expect(slimPreview()).toBeNull()
    expect(document.activeElement).toBe(mark())
    expect(outer).not.toHaveBeenCalled()

    mark().blur()
    pointer('down', mark())
    mark().focus()
    await flushPromises()
    expect(slimPreview()).toBeNull()
    document.removeEventListener('keydown', outer)
  })

  it('gives each topic and Latest a mark named by its heading and rows, previewed with its prompts, moved between by the arrows', async () => {
    const { headings, expand } = await mountSlim({ outline: TOPICS, currentGroup: 't-7' })
    const marks = () => [...document.querySelectorAll<HTMLElement>('[data-testid="chat-outline-slim-mark"]')]

    expect(marks().map(m => [m.getAttribute('aria-label'), m.getAttribute('aria-posinset'), m.getAttribute('aria-setsize'), m.getAttribute('aria-current'), m.tabIndex])).toEqual([
      ['Telegram webhook 404s after the certificate renewal, rows 1 to 34', '1', '3', null, -1],
      ['Rotating the bot token and re-registering the webhook, rows 35 to 58', '2', '3', 'location', 0],
      ['Latest (not yet summarized), rows 59 to 70', '3', '3', null, -1],
    ])

    marks()[1]!.focus()
    await flushPromises()
    expect(tip(document.querySelector('[data-testid="chat-outline-slim-preview"]'))).toBe('Rotating the bot token and re-registering the webhook Rows 35–58 · 2 prompts')
    await key('ArrowUp')
    expect(document.activeElement).toBe(marks()[0])
    await key('Enter')
    await key('End')
    expect(document.activeElement).toBe(marks()[2])
    await key(' ')
    await key('Home')
    expect(document.activeElement).toBe(marks()[0])
    await key('ArrowRight')
    marks()[1]!.click()
    expect(headings).toEqual(['t-4', 'latest', 't-7'])
    expect(expand).toHaveBeenCalledWith('chat-ol-slim-t-4')
  })

  it('holds Latest\'s mark, named by its heading alone, while the outline loads', async () => {
    await mountSlim({ outline: null })
    const marks = [...document.querySelectorAll<HTMLElement>('[data-testid="chat-outline-slim-mark"]')]

    expect(marks.map(m => [m.getAttribute('role'), m.getAttribute('aria-label'), m.tabIndex])).toEqual([['treeitem', 'Latest (not yet summarized)', 0]])
    marks[0]!.focus()
    await flushPromises()
    expect(tip(document.querySelector('[data-testid="chat-outline-slim-preview"]'))).toBe('Latest (not yet summarized)')
  })

  it('keeps Latest\'s mark for a running reply once every prompt is under a topic, with no rows to name', async () => {
    const drafted = { id: 9, heading: 'Drafting FAQ.md from guest questions', from: 59, to: 70, firstId: 59, lastId: 70 }
    await mountSlim({ outline: { ...TOPICS, topics: [...TOPICS.topics, drafted] }, running: true })
    const marks = [...document.querySelectorAll<HTMLElement>('[data-testid="chat-outline-slim-mark"]')]

    expect(marks.map(m => m.getAttribute('aria-label')).at(-1)).toBe('Latest (not yet summarized), reply in progress')
    marks.at(-1)!.focus()
    await flushPromises()
    expect(tip(document.querySelector('[data-testid="chat-outline-slim-preview"]'))).toBe('Latest (not yet summarized) 0 prompts')
  })

  it('moves focus from Latest\'s mark, gone once a summary takes its prompts, to the mark of the topic they moved under', async () => {
    const { props } = await mountSlim({ outline: { ...TOPICS, summarizing: true } })
    slimMark('latest')!.focus()
    await flushPromises()
    const drafted = { id: 9, heading: 'Drafting FAQ.md from guest questions', from: 59, to: 70, firstId: 59, lastId: 70 }

    props.value = { ...props.value, outline: { ...TOPICS, topics: [...TOPICS.topics, drafted] } }
    await flushPromises()

    expect(slimMark('latest')).toBeNull()
    expect(document.activeElement).toBe(slimMark('t-9'))
    expect(slimMark('t-9')!.tabIndex).toBe(0)
  })

  it('moves focus from a mark whose prompts went with it to the last mark, and leaves a mark that stays alone', async () => {
    const { props } = await mountSlim({ outline: { ...TOPICS, summarizing: true } })
    slimMark('latest')!.focus()
    await flushPromises()

    // Latest's prompts deleted and its summary over: nothing holds them, and Latest goes.
    props.value = { ...props.value, outline: { ...TOPICS, rows: 58, prompts: TOPIC_PROMPTS.filter(p => p.row <= 58) } }
    await flushPromises()
    expect(slimMark('latest')).toBeNull()
    expect(document.activeElement).toBe(slimMark('t-7'))

    slimMark('t-4')!.focus()
    await flushPromises()
    props.value = { ...props.value, outline: { ...TOPICS, rows: 58, prompts: TOPIC_PROMPTS.filter(p => p.row <= 34) } }
    await flushPromises()
    expect(document.activeElement).toBe(slimMark('t-4'))
  })

  // As a row's in the full tree: a mark's preview opens on a focus only as on a mark reached by keyboard (WCAG 1.4.13).
  describe('a mark\'s preview when focus comes back to it (JF-824)', () => {
    const slimPreview = () => document.querySelector('[data-testid="chat-outline-slim-preview"]')
    const drafted = { id: 9, heading: 'Drafting FAQ.md from guest questions', from: 59, to: 70, firstId: 59, lastId: 70 }
    let restoreFocusVisible: () => void
    beforeEach(() => {
      restoreFocusVisible = stubFocusVisible()
    })
    afterEach(() => restoreFocusVisible())

    it('opens no preview on a mark clicked with the pointer when the window gives it focus back', async () => {
      const { headings } = await mountSlim({ outline: TOPICS })
      clickWithPointer(slimMark('t-4')!)
      await pressOver()
      expect(headings).toEqual(['t-4'])
      expect(document.activeElement).toBe(slimMark('t-4'))
      expect(slimPreview()).toBeNull()

      await windowRefocus(slimMark('t-4')!)

      expect(document.activeElement).toBe(slimMark('t-4'))
      expect(slimPreview()).toBeNull()
    })

    it('shows a mark reached from the keyboard its preview again when the window gives it focus back', async () => {
      await mountSlim({ outline: TOPICS })
      await key('Tab', document.body)
      slimMark('t-7')!.focus()
      await flushPromises()
      expect(tip(slimPreview())).toBe('Rotating the bot token and re-registering the webhook Rows 35–58 · 2 prompts')

      await windowRefocus(slimMark('t-7')!)

      expect(document.activeElement).toBe(slimMark('t-7'))
      expect(tip(slimPreview())).toBe('Rotating the bot token and re-registering the webhook Rows 35–58 · 2 prompts')
    })

    it('opens no preview on the mark a summary hands focus to from Latest\'s, which the pointer clicked', async () => {
      const { props, headings } = await mountSlim({ outline: { ...TOPICS, summarizing: true } })
      clickWithPointer(slimMark('latest')!)
      await pressOver()
      expect(headings).toEqual(['latest'])

      props.value = { ...props.value, outline: { ...TOPICS, topics: [...TOPICS.topics, drafted] } }
      await flushPromises()

      expect(document.activeElement).toBe(slimMark('t-9'))
      expect(slimPreview()).toBeNull()
    })

    it('previews the mark a summary hands focus to from Latest\'s, which the keyboard reached', async () => {
      const { props } = await mountSlim({ outline: { ...TOPICS, summarizing: true } })
      await key('Tab', document.body)
      slimMark('latest')!.focus()
      await flushPromises()
      expect(tip(slimPreview())).toBe('Latest (not yet summarized) Rows 59–70 · 2 prompts')

      props.value = { ...props.value, outline: { ...TOPICS, topics: [...TOPICS.topics, drafted] } }
      await flushPromises()

      expect(document.activeElement).toBe(slimMark('t-9'))
      expect(tip(slimPreview())).toBe('Drafting FAQ.md from guest questions Rows 59–70 · 2 prompts')
    })

    it('still previews a hovered mark after a pointer click, and the mark ↓ moves focus to', async () => {
      await mountSlim({ outline: TOPICS })
      clickWithPointer(slimMark('t-4')!)
      await pressOver()
      pointer('enter', slimMark('latest')!)
      await hoverDelay()
      await flushPromises()
      expect(tip(slimPreview())).toBe('Latest (not yet summarized) Rows 59–70 · 2 prompts')

      pointer('leave', slimMark('latest')!)
      await flushPromises()
      document.body.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, clientX: 900, clientY: 900, pointerType: 'mouse' }))
      await flushPromises()
      expect(slimPreview()).toBeNull()

      await key('ArrowDown')
      expect(document.activeElement).toBe(slimMark('t-7'))
      expect(tip(slimPreview())).toBe('Rotating the bot token and re-registering the webhook Rows 35–58 · 2 prompts')
    })
  })
})
