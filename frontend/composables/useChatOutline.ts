import { computed, nextTick, onScopeDispose, readonly, ref, shallowRef, watch, type Ref } from 'vue'
import type { PrependOlder } from '~/composables/useChatConversation'
import type { ChatShellApi } from '~/composables/useChatShell'
import { useLatestRequest } from '~/composables/useLatestRequest'
import type { ConversationOutline, Message, OutlinePrompt } from '~/types/api'
import { firstWords, sentAt } from '~/utils/outline-prompt'
import { compactTime } from '~/utils/outline-time'

/** M1 D41: the outline shows once a conversation holds this many of the operator's prompts... */
export const OUTLINE_PROMPTS = 20
/** ...or its transcript runs this many times the height of the view. */
export const OUTLINE_SCREENS = 3
/** Conversations whose outline has shown: once shown it stays, so deleting a prompt or two never takes it away. */
export const OUTLINE_SHOWN_KEY = 'jclaw-chat-outline-shown'
const SHOWN_KEPT = 200
/** The frame keys reports by source; the outline has one. */
const SOURCE = 'outline'
/** Room above a jump's target, so its M1-52 highlight starts 16 px below the transcript's top edge, as the mockup's. */
const JUMP_GAP_PX = 24
/** M1-52: the highlight holds this long, then fades over FADE_MS; under reduced motion it holds HOLD_STILL_MS. */
export const HOLD_MS = 500
export const FADE_MS = 1500
export const HOLD_STILL_MS = 2000

export interface JumpHighlight {
  top: number
  left: number
  width: number
  height: number
  fading: boolean
}

export interface UseChatOutlineDeps {
  conversationId: Readonly<Ref<number | null>>
  /**
   * The conversation whose rows the page shows: the last one's stay on screen until a newly opened one's first page
   * answers, and they must not count toward its threshold or its prompt in view.
   */
  rowsOf: Readonly<Ref<number | null>>
  messages: Readonly<Ref<Message[]>>
  messagesEl: Readonly<Ref<HTMLElement | null>>
  hasOlderMessages: Readonly<Ref<boolean>>
  loadingOlder: Readonly<Ref<boolean>>
  loadOlderMessages: (apply?: PrependOlder) => Promise<void>
  keepViewport: PrependOlder
  /** Puts the view at `top` on the reader's behalf: a jump is their own input, so following stops (JF-229). */
  revealAt: (top: number) => void
  scrollToBottom: () => void
  announce: (text: string) => void
  shell: ChatShellApi
}

function readShown(): number[] {
  try {
    const parsed: unknown = JSON.parse(localStorage.getItem(OUTLINE_SHOWN_KEY) ?? '[]')
    return Array.isArray(parsed) ? parsed.filter((n): n is number => typeof n === 'number') : []
  }
  catch {
    return []
  }
}

function rememberShown(id: number) {
  const kept = readShown().filter(n => n !== id)
  kept.push(id)
  try {
    localStorage.setItem(OUTLINE_SHOWN_KEY, JSON.stringify(kept.slice(-SHOWN_KEPT)))
  }
  catch {
    // Private mode: the outline still shows for this page.
  }
}

const prefersReducedMotion = () => typeof matchMedia === 'function' && matchMedia('(prefers-reduced-motion: reduce)').matches

/**
 * The chat's outline (JF-232): the open conversation's prompts from the server, whether the outline shows, which prompt
 * the reader is at, and the jumps. It reports to the side-panel frame and never moves focus.
 */
export function useChatOutline(deps: UseChatOutlineDeps) {
  const { conversationId, rowsOf, messages, messagesEl, shell } = deps
  const outline = shallowRef<ConversationOutline | null>(null)
  const loaded = ref(false)
  const failed = ref(false)
  const tall = ref(false)
  const remembered = ref(false)
  const currentId = ref<number | null>(null)
  const highlight = ref<JumpHighlight | null>(null)
  let highlighted: HTMLElement | null = null
  const ownRows = () => conversationId.value != null && rowsOf.value === conversationId.value

  const prompts = computed(() => outline.value?.prompts ?? [])
  const shown = computed(() => remembered.value || prompts.value.length >= OUTLINE_PROMPTS || tall.value)
  // An outline that never loaded has nothing to list, so the frame keeps no slot for it.
  const available = computed(() => shown.value && !(failed.value && outline.value == null))
  let seen: Set<number> | null = null
  let newest = 0
  let highlightTimer: ReturnType<typeof setTimeout> | undefined
  let jumps = 0

  const loads = useLatestRequest()
  async function load() {
    const id = conversationId.value
    const request = loads.begin()
    if (id == null) return
    try {
      const data = await $fetch<ConversationOutline>(`/api/conversations/${id}/outline`)
      if (!loads.isCurrent(request) || id !== conversationId.value) return
      outline.value = data
      failed.value = false
    }
    catch (e) {
      if (!loads.isCurrent(request) || id !== conversationId.value) return
      console.error('Failed to load the outline:', e)
      failed.value = true
    }
    loaded.value = true
    measure()
  }

  // The frame forgets every report when another conversation opens: report again once this one's outline is known,
  // at once for one whose outline showed before, which loads under a skeleton.
  watch(conversationId, (id) => {
    loads.begin()
    // A jump made in the last conversation would go on loading, scrolling and announcing in this one.
    ++jumps
    clear()
    outline.value = null
    loaded.value = false
    failed.value = false
    tall.value = false
    currentId.value = null
    seen = null
    newest = 0
    remembered.value = id != null && readShown().includes(id)
    if (remembered.value) shell.setAvailable('outline', true, SOURCE)
    void load()
  }, { immediate: true })

  watch([available, loaded], ([on, isLoaded]) => {
    if (!isLoaded && !remembered.value) return
    const id = conversationId.value
    if (on && id != null && !remembered.value) {
      remembered.value = true
      rememberShown(id)
    }
    shell.setAvailable('outline', on, SOURCE)
  })

  // Every row saved after the newest the page held changes the outline, a prompt as its turn starts and the reply as it
  // ends, since Latest and End count every row (D44), and so does every row deleted, since each later prompt's row moves
  // up (D37). Older rows a page loads do not, and neither do the rows a conversation opens with, which its own load
  // covers.
  watch(() => messages.value.flatMap(m => (typeof m.id === 'number' ? [m.id] : [])), (ids) => {
    if (!ownRows()) return
    const before = seen
    seen = new Set(ids)
    const top = ids.reduce((max, id) => Math.max(max, id), 0)
    const added = top > newest
    newest = Math.max(newest, top)
    if (!before) return
    const removed = [...before].some(id => !seen!.has(id))
    if (loaded.value && (added || removed)) void load()
  })
  // D41's three screens, of the rows the page holds: older rows not yet loaded only add to it.
  function measure() {
    const el = messagesEl.value
    if (!el || el.clientHeight <= 0 || !ownRows()) return
    if (el.scrollHeight >= OUTLINE_SCREENS * el.clientHeight) tall.value = true
  }
  watch([messages, rowsOf], () => nextTick(() => {
    measure()
    spy()
    keepHighlight()
  }))

  /**
   * Scroll-spy: the reader is at the last prompt whose row starts above a line near the top of the view, or, at the
   * very bottom, the last one in view. Rows above every loaded prompt answer the prompt before the first loaded row.
   */
  function spy() {
    if (!ownRows()) return
    const el = messagesEl.value
    const list = prompts.value
    if (!el || !list.length) {
      currentId.value = null
      return
    }
    const box = el.getBoundingClientRect()
    const line = box.top + Math.min(96, el.clientHeight * 0.25)
    const atEnd = el.scrollHeight - el.scrollTop - el.clientHeight <= 24
    let at: number | null = null
    for (const row of el.querySelectorAll<HTMLElement>('[data-message-id]')) {
      const rect = row.getBoundingClientRect()
      // A folded inline run lays out nothing, and its zero top would read as above the line.
      if (rect.height === 0) continue
      const top = rect.top
      if (top <= line || (atEnd && top < box.bottom)) at = Number(row.dataset.messageId)
      else break
    }
    if (at == null) {
      const first = messages.value.find(m => typeof m.id === 'number')?.id
      at = first == null ? null : first - 1
    }
    const before = at == null ? undefined : list.findLast(p => p.id <= at)
    currentId.value = (before ?? list[0])!.id
  }
  let spyRaf: number | null = null
  function onScroll() {
    if (spyRaf != null) return
    spyRaf = requestAnimationFrame(() => {
      spyRaf = null
      spy()
    })
  }
  let resizeObserver: ResizeObserver | null = null
  let listened: HTMLElement | null = null
  watch(messagesEl, (el) => {
    listened?.removeEventListener('scroll', onScroll)
    resizeObserver?.disconnect()
    listened = el
    if (!el) return
    el.addEventListener('scroll', onScroll, { passive: true })
    if (typeof ResizeObserver !== 'undefined') {
      resizeObserver = new ResizeObserver(() => {
        measure()
        keepHighlight()
      })
      resizeObserver.observe(el)
      if (el.firstElementChild) resizeObserver.observe(el.firstElementChild)
    }
  }, { immediate: true })
  watch(outline, () => nextTick(spy))

  onScopeDispose(() => {
    listened?.removeEventListener('scroll', onScroll)
    resizeObserver?.disconnect()
    if (spyRaf != null) cancelAnimationFrame(spyRaf)
    clearTimeout(highlightTimer)
  })

  const rowFor = (id: number) => messagesEl.value?.querySelector<HTMLElement>(`[data-message-id="${id}"]`) ?? null

  async function settledOlder() {
    if (!deps.loadingOlder.value) return
    await new Promise<void>((resolve) => {
      const stop = watch(deps.loadingOlder, (busy) => {
        if (busy) return
        stop()
        resolve()
      })
    })
  }

  /** Loads older rows a page at a time until `done` holds or the conversation's first row shows. */
  async function loadOlderUntil(done: () => boolean, current: () => boolean) {
    while (!done() && deps.hasOlderMessages.value && current()) {
      await settledOlder()
      if (!current()) break
      const before = messages.value.length
      await deps.loadOlderMessages(deps.keepViewport)
      await nextTick()
      if (messages.value.length === before && !deps.loadingOlder.value) break
    }
  }

  // Content coordinates: the scroller's padding box, where the highlight is positioned and scrollTop counts from.
  function offsetIn(scroller: HTMLElement, el: HTMLElement) {
    const outer = scroller.getBoundingClientRect()
    const inner = el.getBoundingClientRect()
    return { top: inner.top - outer.top + scroller.scrollTop, left: inner.left - outer.left + scroller.scrollLeft, width: inner.width, height: inner.height }
  }

  // M1-52 wraps the whole row across the column, as the mockup's -mx-3 px-3 py-2 does.
  function wrap(row: HTMLElement, fading: boolean): JumpHighlight | null {
    const scroller = messagesEl.value
    if (!scroller) return null
    const at = offsetIn(scroller, row)
    const padX = 12
    const padY = 8
    return { top: at.top - padY, left: at.left - padX, width: at.width + 2 * padX, height: at.height + 2 * padY, fading }
  }

  // The highlight sits in content coordinates, so rows that load or grow above its row would leave it behind.
  function keepHighlight() {
    const current = highlight.value
    if (!current || !highlighted) return
    const next = messagesEl.value?.contains(highlighted) ? wrap(highlighted, current.fading) : null
    if (!next) {
      clear()
      return
    }
    if (next.top !== current.top || next.left !== current.left || next.width !== current.width || next.height !== current.height) {
      highlight.value = next
    }
  }

  function clear() {
    clearTimeout(highlightTimer)
    highlight.value = null
    highlighted = null
  }

  function flash(row: HTMLElement) {
    clearTimeout(highlightTimer)
    highlight.value = wrap(row, false)
    highlighted = highlight.value ? row : null
    if (prefersReducedMotion()) {
      highlightTimer = setTimeout(clear, HOLD_STILL_MS)
      return
    }
    highlightTimer = setTimeout(() => {
      if (highlight.value) highlight.value = { ...highlight.value, fading: true }
      highlightTimer = setTimeout(clear, FADE_MS)
    }, HOLD_MS)
  }

  // The same words twice in a row are announced once, so the region empties first.
  function say(text: string) {
    deps.announce('')
    void nextTick(() => deps.announce(text))
  }

  /**
   * Puts message `id`'s row at the top of the view and highlights it (D38, M1-52). A view put within a screen of the top
   * would load older rows under itself (useChatScroll's pullOlderNearTop), so they load first, until the view the
   * reveal puts it in sits clear of that band. False when the row is gone or another jump took over.
   */
  async function revealRow(id: number, current: () => boolean): Promise<boolean> {
    await loadOlderUntil(() => {
      const row = rowFor(id)
      const scroller = messagesEl.value
      return !row || !scroller || offsetIn(scroller, row).top - JUMP_GAP_PX > scroller.clientHeight
    }, current)
    const row = rowFor(id)
    const scroller = messagesEl.value
    if (!current() || !row || !scroller) return false
    deps.revealAt(offsetIn(scroller, row).top - JUMP_GAP_PX)
    flash(row)
    return true
  }

  // A folded inline run lays out nothing, so the first row shown is the first that has a height.
  const firstRow = () => [...messagesEl.value?.querySelectorAll<HTMLElement>('[data-message-id]') ?? []]
    .find(row => row.getBoundingClientRect().height > 0) ?? null

  /** Every older page, for a jump to the conversation's first row; false when one failed or another jump took over. */
  async function loadEveryPage(current: () => boolean): Promise<boolean> {
    await loadOlderUntil(() => false, current)
    return current() && !deps.hasOlderMessages.value
  }

  const BEGINNING = 'Showing: the beginning of the conversation'

  /** D38: loads the rows up to `prompt`, puts it at the top of the view and highlights it. Focus stays where it is. */
  async function jump(prompt: OutlinePrompt) {
    const token = ++jumps
    const current = () => token === jumps
    // Pages load in id order, so once one reaches the prompt's id an older one cannot hold its row.
    const reached = () => rowFor(prompt.id) != null || messages.value.some(m => typeof m.id === 'number' && m.id <= prompt.id)
    await loadOlderUntil(reached, current)
    if (!current()) return
    if (!rowFor(prompt.id)) {
      // Deleted since the outline loaded, as from another tab; a page that failed to load proves nothing.
      if (reached() || !deps.hasOlderMessages.value) {
        say('That prompt is no longer in this conversation')
        void load()
      }
      return
    }
    if (!await revealRow(prompt.id, current)) return
    currentId.value = prompt.id
    say(`Showing: ${firstWords(prompt)}, ${compactTime(sentAt(prompt), outline.value?.timezone ?? 'UTC', new Date())}`)
  }

  /**
   * A heading jumps as a prompt line does, to its first row (AC3). Until topic headings come (JF-691) the one heading is
   * Latest (M1-47), whose first row is row 1: its first prompt, unless the conversation opens with a row the operator
   * did not write.
   */
  async function jumpToHeading() {
    const first = prompts.value[0]
    if (first?.row === 1) return jump(first)
    const token = ++jumps
    const current = () => token === jumps
    if (!await loadEveryPage(current)) return
    const row = firstRow()
    if (row && await revealRow(Number(row.dataset.messageId), current)) say(BEGINNING)
  }

  /** Beginning (M1-41): the very top, every older page loaded, its first row highlighted as a jump's target is. */
  async function jumpToStart() {
    const token = ++jumps
    if (!await loadEveryPage(() => token === jumps)) return
    deps.revealAt(0)
    const row = firstRow()
    if (row) flash(row)
    say(BEGINNING)
  }

  /** End: the latest row, following again. */
  function jumpToEnd() {
    ++jumps
    deps.scrollToBottom()
    say('Showing: the latest message')
  }

  return {
    outline: computed(() => outline.value),
    prompts,
    shown,
    /** The outline shows but has nothing to list yet: M1-48's skeleton. */
    loading: computed(() => !loaded.value && outline.value == null),
    failed: readonly(failed),
    currentId: readonly(currentId),
    highlight: readonly(highlight),
    reload: load,
    jump,
    jumpToHeading,
    jumpToStart,
    jumpToEnd,
  }
}

export type UseChatOutline = ReturnType<typeof useChatOutline>
