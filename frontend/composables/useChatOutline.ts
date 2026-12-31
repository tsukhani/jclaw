import { computed, nextTick, onScopeDispose, readonly, ref, shallowRef, watch, type Ref } from 'vue'
import type { PrependOlder } from '~/composables/useChatConversation'
import type { ChatShellApi } from '~/composables/useChatShell'
import { useEventBus } from '~/composables/useEventBus'
import { useLatestRequest } from '~/composables/useLatestRequest'
import type { ConversationOutline, Message, OutlinePrompt } from '~/types/api'
import { groupOf, outlineGroups } from '~/utils/outline-groups'
import { LATEST_LABEL, promptFirstWords, sentAt } from '~/utils/outline-prompt'
import { outlineCompactTime } from '~/utils/outline-time'
import { isSteered } from '~/utils/steered-message'
import { holdsSideAnswer } from '~/utils/included-answer'

/** M1 D41: the outline shows once a conversation holds this many of the operator's prompts... */
export const OUTLINE_PROMPTS = 20
/** ...or its transcript runs this many times the height of the view. */
export const OUTLINE_SCREENS = 3
/** Conversations whose outline has shown: once shown it stays, so deleting a prompt or two never takes it away. */
export const OUTLINE_SHOWN_KEY = 'jclaw-chat-outline-shown'
/** D42: the groups folded in each conversation's outline, as `[conversationId, keys]` pairs, the last folded last. */
export const OUTLINE_FOLDED_KEY = 'jclaw-chat-outline-folded'
const SHOWN_KEPT = 200
/** The frame keys reports by source; the outline has one. */
const SOURCE = 'outline'
/** Room above a jump's target, so its M1-52 highlight starts 16 px below the transcript's top edge, as the mockup's. */
const JUMP_GAP_PX = 24
/** M1-52: the highlight holds this long, then fades over FADE_MS; under reduced motion it holds HOLD_STILL_MS. */
export const HOLD_MS = 500
export const FADE_MS = 1500
export const HOLD_STILL_MS = 2000

/** Where the outline a jump was made in sits, as the frame renders its slot: beside the chat, or in its drawer over it. */
export type JumpFrom = 'docked' | 'overlay'

export interface JumpHighlight {
  top: number
  left: number
  width: number
  height: number
  fading: boolean
}

export interface UseChatOutlineDeps {
  conversationId: Readonly<Ref<number | null>>
  /** The chat the page's link names, until it is found; null for a page opened with none. */
  openingId?: Readonly<Ref<number | null>>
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
  /** A reply streams or runs in the background, which keeps Latest listed though it holds no prompt. */
  running?: Readonly<Ref<boolean>>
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

function readFolded(): Array<[number, string[]]> {
  try {
    const parsed: unknown = JSON.parse(localStorage.getItem(OUTLINE_FOLDED_KEY) ?? '[]')
    if (!Array.isArray(parsed)) return []
    return parsed.filter((e): e is [number, string[]] => Array.isArray(e) && typeof e[0] === 'number'
      && Array.isArray(e[1]) && e[1].every((k: unknown) => typeof k === 'string'))
  }
  catch {
    return []
  }
}

function rememberFolded(id: number, keys: string[]) {
  const kept = readFolded().filter(([n]) => n !== id)
  if (keys.length) kept.push([id, keys])
  try {
    localStorage.setItem(OUTLINE_FOLDED_KEY, JSON.stringify(kept.slice(-SHOWN_KEPT)))
  }
  catch {
    // Private mode: the fold still holds for this page.
  }
}

/**
 * One of the operator's prompts, a request steered into a reply among them, as ConversationOutline.of lists them: never a
 * side's answer they included, which a steered one tells apart only by its metadata.
 */
const isPrompt = (m: Message) => m.role === 'user' && (m.messageKind == null || isSteered(m)) && !holdsSideAnswer(m)
  && m.subagentRunId == null

const prefersReducedMotion = () => typeof matchMedia === 'function' && matchMedia('(prefers-reduced-motion: reduce)').matches

/**
 * The chat's outline (JF-232): the open conversation's prompts from the server, whether the outline shows, which prompt
 * the reader is at, and the jumps. It reports to the side-panel frame and never moves focus, but for a jump made in its
 * drawer, which the frame closes as Escape does (JF-1100).
 */
export function useChatOutline(deps: UseChatOutlineDeps) {
  const { conversationId, openingId, rowsOf, messages, messagesEl, shell } = deps
  const outline = shallowRef<ConversationOutline | null>(null)
  const loaded = ref(false)
  const failed = ref(false)
  const tall = ref(false)
  const remembered = ref(false)
  const currentId = ref<number | null>(null)
  /** The row in view's message id, which places the reader in a topic even where it lost its prompts to deletes. */
  const viewId = ref<number | null>(null)
  const folded = ref<string[]>([])
  const highlight = ref<JumpHighlight | null>(null)
  let highlighted: HTMLElement | null = null
  const ownRows = () => conversationId.value != null && rowsOf.value === conversationId.value

  const prompts = computed(() => outline.value?.prompts ?? [])
  const groups = computed(() => outlineGroups(outline.value, deps.running?.value ?? false))
  const shown = computed(() => remembered.value || prompts.value.length >= OUTLINE_PROMPTS || tall.value)
  // An outline that never loaded has nothing to list, so the frame keeps no slot for it.
  const available = computed(() => shown.value && !(failed.value && outline.value == null))
  let seen: Set<number> | null = null
  let newest = 0
  /** The server's tag for the outline held, so a read of one unchanged is answered without its rows. */
  let tag: string | null = null
  /** The last read said the outline shows, which asks the server for topic headings (JF-691). */
  let askedShown = false
  let highlightTimer: ReturnType<typeof setTimeout> | undefined
  let jumps = 0

  const loads = useLatestRequest()
  async function load() {
    const id = conversationId.value
    const request = loads.begin()
    if (id == null) return
    askedShown = shown.value
    let answer = null as { status: number, tag: string | null } | null
    try {
      const data = await $fetch<ConversationOutline>(`/api/conversations/${id}/outline`, {
        // The server summarizes only what a chat shows.
        query: askedShown ? { shown: true } : undefined,
        headers: tag != null && outline.value != null ? { 'If-None-Match': tag } : undefined,
        onResponse: ({ response }) => {
          answer = { status: response.status, tag: response.headers.get('etag') }
        },
      })
      if (!loads.isCurrent(request) || id !== conversationId.value) return
      if (answer?.status !== 304) {
        outline.value = data
        tag = answer?.tag ?? null
      }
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
    viewId.value = null
    folded.value = id == null ? [] : readFolded().find(([n]) => n === id)?.[1] ?? []
    seen = null
    newest = 0
    tag = null
    remembered.value = id != null && readShown().includes(id)
    if (remembered.value) shell.setAvailable('outline', true, SOURCE)
    void load()
  }, { immediate: true })

  // Docks the outline a chat showed before while its link still looks for it: docked with the chat, it pushed the page.
  watch(() => openingId?.value ?? null, (id) => {
    if (conversationId.value != null || (id == null && !remembered.value)) return
    remembered.value = id != null && readShown().includes(id)
    if (remembered.value || id == null) shell.setAvailable('outline', remembered.value, SOURCE)
  }, { immediate: true })

  // A transcript measured tall docks it at once, with its rows: docked once its read answered, it pushed the page.
  watch([available, loaded], ([on, isLoaded]) => {
    if (!on && !isLoaded && !remembered.value) return
    const id = conversationId.value
    if (on && id != null && !remembered.value) {
      remembered.value = true
      rememberShown(id)
    }
    if (on && isLoaded && !askedShown) void load()
    shell.setAvailable('outline', on, SOURCE)
  })

  // Every row saved after the newest the page held changes the outline, a prompt as its turn starts and the reply as it
  // ends, since Latest and End count every row (D44), and so does every row deleted, since each later prompt's row moves
  // up (D37). Older rows a page loads do not, and neither do the rows a conversation opens with, which its own load
  // covers. A running turn's other rows wait for its end, since each read goes over the whole conversation.
  const counted = () => outline.value?.lastId ?? 0
  const heldNewest = () => messages.value.reduce((max, m) => (typeof m.id === 'number' ? Math.max(max, m.id) : max), 0)
  watch(() => messages.value.flatMap(m => (typeof m.id === 'number' ? [m.id] : [])), (ids) => {
    if (!ownRows()) return
    const before = seen
    const after = newest
    seen = new Set(ids)
    const top = ids.reduce((max, id) => Math.max(max, id), 0)
    const added = top > newest
    newest = Math.max(newest, top)
    if (!before || !loaded.value) return
    if ([...before].some(id => !seen!.has(id))) {
      void load()
      return
    }
    if (!added || top <= counted()) return
    const prompted = messages.value.some(m => typeof m.id === 'number' && m.id > after && isPrompt(m))
    if (deps.running?.value && !prompted) return
    void load()
  })
  watch(() => deps.running?.value ?? false, (on) => {
    if (!on && outline.value != null && ownRows() && heldNewest() > counted()) void load()
  })
  // A summary started or ended (JF-691): Latest's Summarizing mark, or the topic it wrote.
  const bus = useEventBus()
  bus.onEvent('conversation.outline', (data) => {
    const id = (data as { conversationId?: unknown } | null)?.conversationId
    if (id != null && id === conversationId.value && loaded.value) void load()
  })
  // A summary's end missed while the stream was down, or cut short by a restart, would leave Summarizing… up and its
  // topic hidden until the next row.
  bus.onOpen(() => {
    if (loaded.value) void load()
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
      viewId.value = null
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
    viewId.value = at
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
    return flashShown(row, current)
  }

  /**
   * Highlights `row` once it shows: a drawer the jump closed covers it until it has slid out, and would hide most of
   * M1-52's hold (JF-1100). False when another jump took over meanwhile.
   */
  async function flashShown(row: HTMLElement, current: () => boolean): Promise<boolean> {
    const leaving = shell.overlayLeaving('outline')
    if (leaving) {
      await leaving
      if (!current() || !messagesEl.value?.contains(row)) return false
    }
    flash(row)
    return true
  }

  // A folded inline run lays out nothing, so the first row shown is the first that has a height.
  const firstShownFrom = (id: number) => [...messagesEl.value?.querySelectorAll<HTMLElement>('[data-message-id]') ?? []]
    .find(row => Number(row.dataset.messageId) >= id && row.getBoundingClientRect().height > 0) ?? null
  const firstRow = () => firstShownFrom(0)

  /** Every older page, for a jump to the conversation's first row; false when one failed or another jump took over. */
  async function loadEveryPage(current: () => boolean): Promise<boolean> {
    await loadOlderUntil(() => false, current)
    return current() && !deps.hasOlderMessages.value
  }

  const BEGINNING = 'Showing: the beginning of the conversation'
  const TOPIC_MOVED = 'That topic has changed; the outline is updated'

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
    say(`Showing: ${promptFirstWords(prompt)}, ${outlineCompactTime(sentAt(prompt), outline.value?.timezone ?? 'UTC', new Date())}`)
  }

  /**
   * Latest's heading while no topic has come (M1-47) jumps as a prompt line does, to its first row, which is row 1: its
   * first prompt, unless the conversation opens with a row the operator did not write.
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
    const current = () => token === jumps
    if (!await loadEveryPage(current)) return
    deps.revealAt(0)
    const row = firstRow()
    if (row && !await flashShown(row, current)) return
    say(BEGINNING)
  }

  /**
   * Loads older pages until a row at or before `id` is held: false once a newer jump has taken over, or when a page
   * failed to load and left that row unknown.
   */
  async function loadBackTo(id: number, current: () => boolean): Promise<boolean> {
    const reached = () => messages.value.some(m => typeof m.id === 'number' && m.id <= id)
    await loadOlderUntil(reached, current)
    if (!current()) return false
    return reached() || !deps.hasOlderMessages.value
  }

  /**
   * Latest with no prompt past the topics, kept for a running reply or summary: its first row, the first after the last
   * topic, else the newest row while none has been saved yet.
   */
  async function jumpPastTopics(lastId: number) {
    const token = ++jumps
    const current = () => token === jumps
    if (!await loadBackTo(lastId, current)) return
    const row = firstShownFrom(lastId + 1)
    if (!row) {
      jumpToEnd()
      return
    }
    if (await revealRow(Number(row.dataset.messageId), current)) say(`Showing: ${LATEST_LABEL}`)
  }

  /**
   * A topic's heading (JF-691): its first row, announced by its heading. Latest jumps as {@link jumpToHeading} does while
   * no topic has come, then to its first prompt, or past the last topic while it holds none.
   */
  async function jumpToGroup(key: string) {
    const group = groups.value.find(g => g.key === key)
    if (!group) return
    const topic = group.topic
    if (!topic) {
      const first = group.prompts[0]
      const lastTopic = outline.value?.topics.at(-1)
      if (group.from === 1 || !lastTopic) return jumpToHeading()
      return first ? jump(first) : jumpPastTopics(lastTopic.lastId)
    }
    const token = ++jumps
    const current = () => token === jumps
    const loaded = topic.from === 1 ? await loadEveryPage(current) : await loadBackTo(topic.firstId, current)
    if (!loaded) return
    const held = (from: number, to: number) => messages.value.some(m => typeof m.id === 'number' && m.id >= from && m.id <= to)
    // Rows deleted since the outline loaded have moved the ranges (D37); a topic left with none has gone.
    if (!held(topic.firstId, topic.firstId)) void load()
    if (!held(topic.firstId, topic.lastId)) {
      say(TOPIC_MOVED)
      return
    }
    // A stretch can open with a row the transcript does not show, a TOOL row or one folded in an inline run: the rows
    // ahead of a part's first prompt go with it.
    const row = firstShownFrom(topic.firstId)
    if (!row) {
      jumpToEnd()
      return
    }
    if (await revealRow(Number(row.dataset.messageId), current)) say(`Showing: ${topic.heading}`)
  }

  /** D42: folds or opens a group, remembered for this conversation in this browser. */
  function setFolded(key: string, fold: boolean) {
    const id = conversationId.value
    if (id == null) return
    const known = new Set(groups.value.map(g => g.key))
    const next = folded.value.filter(k => k !== key && known.has(k))
    if (fold) next.push(key)
    folded.value = next
    rememberFolded(id, next)
  }

  /** End: the latest row, following again. */
  function jumpToEnd() {
    ++jumps
    deps.scrollToBottom()
    say('Showing: the latest message')
  }

  /** A jump made in the drawer closes it as Escape does, focus back on what opened it, so the row it lands on shows. */
  function leaveDrawer(from: JumpFrom | undefined) {
    if (from === 'overlay') shell.close('outline')
  }

  return {
    outline: computed(() => outline.value),
    prompts,
    shown,
    /** The outline shows but has nothing to list yet: M1-48's skeleton. */
    loading: computed(() => !loaded.value && outline.value == null),
    failed: readonly(failed),
    currentId: readonly(currentId),
    /** The key of the group the row in view sits in: its topic's, or Latest's. */
    currentGroup: computed(() => (currentId.value == null ? null : groupOf(groups.value, viewId.value)?.key ?? null)),
    /** The keys of the groups folded (D42). */
    folded: readonly(folded),
    setFolded,
    highlight: readonly(highlight),
    reload: load,
    jump: (prompt: OutlinePrompt, from?: JumpFrom) => {
      leaveDrawer(from)
      return jump(prompt)
    },
    jumpToHeading,
    jumpToGroup: (key: string, from?: JumpFrom) => {
      leaveDrawer(from)
      return jumpToGroup(key)
    },
    jumpToStart: (from?: JumpFrom) => {
      leaveDrawer(from)
      return jumpToStart()
    },
    jumpToEnd: (from?: JumpFrom) => {
      leaveDrawer(from)
      jumpToEnd()
    },
  }
}

export type UseChatOutline = ReturnType<typeof useChatOutline>
