import { nextTick, onUnmounted, readonly, ref, watch, type Ref } from 'vue'
import type { PrependOlder } from '~/composables/useChatConversation'
import { useReaderScrollInput } from '~/composables/useReaderScrollInput'

/**
 * Chat scroll coordination (JCLAW-690 stage 4).
 *
 * Owns the messages viewport element and how it follows the conversation:
 *  - {@link UseChatScroll.scrollToBottom} pins the transcript to its bottom: a conversation opening, the operator's
 *    own send, a command's answer, rows appended for a reader at the bottom.
 *  - {@link UseChatScroll.followToBottom} follows a turn's frames for a reader who has not scrolled away, the content
 *    observer follows growth while a turn streams, and an image or a video that loads outside one is followed too.
 *  - the reasoning-body pin keeps the in-flight message's fixed-height reasoning region on its latest thought.
 *
 * Only the reader's own input says they scrolled away (JF-229): the browser fires scroll events for the page's
 * writes and for layout changes too. Its frames and listeners are released on unmount. The composable reads the
 * stream state (`streaming`, `streamReasoning`) it needs as arguments, so useChatStream stays its single owner.
 */
export interface UseChatScroll {
  messagesEl: Ref<HTMLElement | null>
  scrollToBottom: () => void
  /** Prepends older rows without moving what the reader sees. */
  keepViewport: PrependOlder
  /** Appends merged rows, following them down only when the reader was at the bottom. */
  appendFollowing: (append: () => void) => void
  /** {@link UseChatScroll.scrollToBottom} for a reader at the bottom only: a turn's frames leave one reading above alone. */
  followToBottom: () => void
  /** True while the reader has scrolled up, away from following: the page's Jump to latest button shows then. */
  scrolledAway: Readonly<Ref<boolean>>
  /**
   * Puts the view at `top` for the reader, as the outline's jump does (M1 D38): it is their own input, so the view stops
   * following and Jump to latest shows, unless `top` is the bottom.
   */
  revealAt: (top: number) => void
}

export function useChatScroll(
  streaming: Ref<boolean>,
  streamReasoning: Ref<string>,
  loadOlder?: (keepViewport: PrependOlder) => Promise<void>,
): UseChatScroll {
  const messagesEl = ref<HTMLElement | null>(null)
  let scrollRaf: number | null = null

  // A viewport that shrinks (an expanded subagent chip above it) keeps scrollTop, dropping a reader off the bottom.
  const BOTTOM_SLACK_PX = 24
  let pinnedToBottom = true
  // Set by the reader's own scrolling alone: content that grows under a reader at the bottom leaves them following a turn.
  const readerAbove = ref(false)
  function atBottom(el: HTMLElement): boolean {
    return el.scrollHeight - el.scrollTop - el.clientHeight <= BOTTOM_SLACK_PX
  }

  const { byReader, forget: forgetReaderInput } = useReaderScrollInput(messagesEl)
  // A moment after the reader's input the page's own writes are still told apart, as their events can land short of a
  // bottom that is still growing too.
  let writtenTop: number | null = null
  // Where the page or the reader last put the view: a reader's move up or down is measured from here. A move up with no
  // input is never the reader's, however far: a full page load's layout settling (fonts, scroll anchoring) moves the
  // view up by itself, and counted, it stopped a running reply's follow at the open in a long conversation (JF-229).
  let placedTop: number | null = null
  // The furthest the view could reach when it was placed. A clamp moves the view up to the very bottom once that falls
  // (rows that shrank, a taller viewport); any other move up is a move, even when rows below the view shrank too.
  let placedMax = 0
  // A card the reader opened in place grows the rows with no scroll event, so the view's placement still reads as the
  // bottom: their click is what says they are reading it.
  let clickedSincePlaced = false
  function place(el: HTMLElement, top: number) {
    placedMax = Math.max(0, el.scrollHeight - el.clientHeight)
    placedTop = Math.min(Math.max(top, 0), placedMax)
    clickedSincePlaced = false
  }
  function setScrollTop(el: HTMLElement, top: number) {
    const before = el.scrollTop
    el.scrollTop = top
    // Read back: the browser clamps the write. A write that moved nothing fires no event, so it records nothing.
    if (el.scrollTop !== before) writtenTop = el.scrollTop
    place(el, el.scrollTop)
  }

  async function keepViewport(prepend: () => void): Promise<boolean> {
    const el = messagesEl.value
    const fromBottom = el ? el.scrollHeight - el.scrollTop : 0
    prepend()
    await nextTick()
    if (el) setScrollTop(el, el.scrollHeight - fromBottom)
    return true
  }

  // Within a screen of the top, older rows load until the reader is a screen away or the conversation's start shows.
  let pulling = false
  async function pullOlderNearTop() {
    if (!loadOlder || pulling) return
    pulling = true
    try {
      for (let el = messagesEl.value; el && el.scrollTop <= el.clientHeight; el = messagesEl.value) {
        const height = el.scrollHeight
        await loadOlder(keepViewport)
        if (el.scrollHeight === height) break
      }
    }
    finally {
      pulling = false
    }
  }

  function scrollToBottom() {
    // Every caller puts the reader at the bottom on purpose (a conversation opening, the operator's own send, a command's
    // answer, rows appended for a reader at the bottom), so the view follows again whatever the reader did before: the
    // list is reused across conversations.
    readerAbove.value = false
    pinnedToBottom = true
    forgetReaderInput()
    // The list is reused: where the last conversation left the view says nothing about this one.
    placedTop = null
    if (scrollRaf) return
    scrollRaf = requestAnimationFrame(() => {
      if (messagesEl.value) setScrollTop(messagesEl.value, messagesEl.value.scrollHeight)
      scrollRaf = null
    })
  }

  /**
   * Reasoning bubble is a fixed-height scroll region (data-reasoning-body in
   * ChatThinkingCard.vue). As reasoning tokens stream in, pin
   * the last one to its own bottom so the latest thought is visible without
   * the user having to chase the scroll themselves. Only the in-flight
   * message's bubble is updated — historical messages keep whatever scroll
   * position the user set.
   *
   * RAF-coalesced so a 200 tok/s reasoning burst doesn't force a synchronous
   * layout reflow per chunk (scrollHeight read + scrollTop write is a layout-
   * thrash pattern when fired at chunk rate). Mirrors scrollToBottom's pattern.
   */
  let reasoningScrollRaf: number | null = null
  watch(streamReasoning, () => {
    if (!streaming.value || reasoningScrollRaf != null) return
    reasoningScrollRaf = requestAnimationFrame(() => {
      reasoningScrollRaf = null
      const bodies = messagesEl.value?.querySelectorAll<HTMLElement>('[data-reasoning-body]')
      const last = bodies?.[bodies.length - 1]
      if (last) last.scrollTop = last.scrollHeight
    })
  })

  function trackPinned(e: Event) {
    const el = e.currentTarget as HTMLElement
    const max = Math.max(0, el.scrollHeight - el.clientHeight)
    // A position past either end, as an overscroll bounce may report, is clamped so its bounce back is no move.
    const top = Math.min(Math.max(el.scrollTop, 0), max)
    const fromBottom = max - top
    const bottom = fromBottom <= BOTTOM_SLACK_PX
    const own = writtenTop != null && Math.abs(top - writtenTop) <= 1
    writtenTop = null
    const placed = placedTop
    const clamped = max < placedMax - 0.5 && fromBottom <= 1
    const movedUp = placed != null && top < placed && !clamped
    // A reader's nudge can land within a pixel of the page's own write and arrive with its event.
    if (byReader() && (!own || movedUp)) {
      if (placed == null) {
        readerAbove.value = !bottom
      }
      else {
        // Any move up the reader makes, a few pixels included, means they are reading what came before. Coming back
        // into the slack (any move down, or resting at the very bottom) puts them back to following.
        const back = !movedUp && (top > placed || fromBottom <= 1)
        readerAbove.value = movedUp || (readerAbove.value && !(bottom && back))
      }
      place(el, top)
    }
    else {
      // Not the reader's: content that grew moved the bottom, not them. Only the very bottom puts a reader who scrolled
      // away back to following; a layout shift that leaves them inside the slack is not them coming back.
      if (fromBottom <= 1) readerAbove.value = false
      if (own || fromBottom <= 1 || placed == null || top > placed) place(el, top)
    }
    // While a turn streams, an event short of its growing bottom keeps following; outside one, a reader the rows grew
    // away from (a card opened in place) stays where they are when the next rows are appended.
    pinnedToBottom = !readerAbove.value && (bottom || own || streaming.value)
    void pullOlderNearTop()
  }
  // The content is observed too: a card opened in place grows it without a scroll event, leaving the reader above the
  // bottom. While a turn streams, growth with no frame after it (a merge mid-turn, a late render) is followed instead,
  // unless the reader scrolled away (JF-229). The end-of-turn merge lands with streaming already off: endTurn follows it.
  const resizeObserver = typeof ResizeObserver === 'undefined'
    ? null
    : new ResizeObserver((entries) => {
        const el = messagesEl.value
        if (!el) return
        const viewportResized = entries.some(entry => entry.target === el)
        if ((pinnedToBottom && viewportResized) || (streaming.value && !readerAbove.value)) setScrollTop(el, el.scrollHeight)
        // A reader who scrolled up can still be within the slack: the next append must not pull them down.
        pinnedToBottom = !readerAbove.value && atBottom(el)
        void pullOlderNearTop()
      })
  // An image or a video with no size reserved for it (a finished reply's generated image, a conversation's history) grows
  // the rows once its bytes arrive: after the follow, and outside a turn, where the content observer leaves growth alone
  // (JF-230). The reader the view was last placed at the bottom for is followed down to it.
  function followLoadedMedia(e: Event) {
    if (!(e.target instanceof HTMLImageElement || e.target instanceof HTMLVideoElement)) return
    const placedAtBottom = placedTop == null || placedMax - placedTop <= BOTTOM_SLACK_PX
    if (placedAtBottom && !clickedSincePlaced) followToBottom()
  }
  function noteClick() {
    clickedSincePlaced = true
  }

  let observedContent: Element | null = null
  // Held apart from messagesEl: the template ref is already cleared when onUnmounted runs.
  let listened: HTMLElement | null = null
  function unlisten() {
    if (!listened) return
    listened.removeEventListener('scroll', trackPinned)
    listened.removeEventListener('load', followLoadedMedia, true)
    listened.removeEventListener('loadedmetadata', followLoadedMedia, true)
    listened.removeEventListener('click', noteClick, true)
    listened = null
  }
  watch(messagesEl, (el, prev) => {
    // A new list (an empty chat's first turn mounts one) starts with its reader at the bottom.
    pinnedToBottom = true
    readerAbove.value = false
    writtenTop = null
    placedTop = null
    clickedSincePlaced = false
    if (!resizeObserver) return
    unlisten()
    if (prev instanceof HTMLElement) resizeObserver.unobserve(prev)
    if (observedContent) resizeObserver.unobserve(observedContent)
    observedContent = null
    if (el instanceof HTMLElement) {
      listened = el
      el.addEventListener('scroll', trackPinned, { passive: true })
      // Captured: neither media event bubbles, and a row may stop its click.
      el.addEventListener('load', followLoadedMedia, true)
      el.addEventListener('loadedmetadata', followLoadedMedia, true)
      el.addEventListener('click', noteClick, true)
      resizeObserver.observe(el)
      observedContent = el.firstElementChild
      if (observedContent) resizeObserver.observe(observedContent)
    }
  })

  function revealAt(top: number) {
    const el = messagesEl.value
    if (!el) return
    forgetReaderInput()
    setScrollTop(el, top)
    readerAbove.value = !atBottom(el)
    pinnedToBottom = !readerAbove.value
  }

  // Read before the append: the content observer re-reads it as false once the new rows grow the content.
  function appendFollowing(append: () => void) {
    const follow = pinnedToBottom
    append()
    if (follow) scrollToBottom()
  }

  // Checked again when the frame runs: a reader scrolling up between a token and its frame stays where they went.
  let followRaf: number | null = null
  function followToBottom() {
    if (readerAbove.value || followRaf != null) return
    followRaf = requestAnimationFrame(() => {
      followRaf = null
      if (!readerAbove.value && messagesEl.value) setScrollTop(messagesEl.value, messagesEl.value.scrollHeight)
    })
  }

  onUnmounted(() => {
    if (scrollRaf) cancelAnimationFrame(scrollRaf)
    if (followRaf) cancelAnimationFrame(followRaf)
    if (reasoningScrollRaf) cancelAnimationFrame(reasoningScrollRaf)
    resizeObserver?.disconnect()
    unlisten()
  })

  return { messagesEl, scrollToBottom, keepViewport, appendFollowing, followToBottom, scrolledAway: readonly(readerAbove), revealAt }
}
