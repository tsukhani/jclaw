import { inject, nextTick, onScopeDispose, provide, watch, type InjectionKey, type WatchSource } from 'vue'
import { menuTrigger } from '~/composables/useQueueMenuFocus'

export interface UseFocusThroughMovesDeps {
  /** The rows as shown, in order. */
  rows: WatchSource<unknown>
  list: () => HTMLElement | null
  handleOf: (id: number) => HTMLElement | null
  /** Whether a drag of this list's own is on. */
  dragging: () => boolean
}

/** Each list's `dragging`, the Queued one's and the Side one's, which is drawn inside the Queued one's component. */
const DRAGS: InjectionKey<Set<() => boolean>> = Symbol('queue-drags')

const focusedElement = () => (document.activeElement === document.body ? null : document.activeElement)

/**
 * Keeps focus where it was through each new order of the Queued or the Side list, a refused move's return to the old
 * one included. Chromium takes focus from a control whose row is moved and fires `focusout` with the control still on
 * the page, so what follows a control that left the page never sees it.
 */
export function useFocusThroughMoves({ rows, list, handleOf, dragging }: UseFocusThroughMovesDeps) {
  const drags = inject(DRAGS, null) ?? new Set<() => boolean>()
  provide(DRAGS, drags)
  drags.add(dragging)
  onScopeDispose(() => drags.delete(dragging))

  /** A move made here that the rows do not show yet. `from`: where focus was when it was made. */
  let made: { id: number, keep: HTMLElement | null, from: Element | null } | null = null

  // Runs before the rows render, while focus is still where the new order finds it.
  watch(rows, () => {
    const was = focusedElement()
    // Focus taken elsewhere since the move was made is the operator's to place: a move can wait for the one before it.
    const move = made && (was == null || was === made.from) ? made : null
    made = null
    // While either list's drag is on, focus is on no control until it ends: put on a row, it would scroll the rail under
    // the pointer.
    if ([...drags].some(on => on())) return
    const held = was && list()?.contains(was) ? was as HTMLElement : null
    void nextTick(() => {
      if (move) {
        if (move.keep?.isConnected && document.activeElement === move.keep) return
        ;(move.keep?.isConnected ? move.keep : handleOf(move.id))?.focus()
      }
      else if (held?.isConnected && !focusedElement()) {
        held.focus()
      }
    })
  })

  return {
    /**
     * Said as a move is made: its row's handle, or `keep`, has focus once the rows show it.
     * @returns forgets it, for a move that changed nothing: left set, it would take focus on the next read's render
     */
    moving(id: number, keep: HTMLElement | null = null) {
      const mine = { id, keep, from: focusedElement() }
      made = mine
      return () => {
        if (made === mine) made = null
      }
    },
    /**
     * Said as a drag of `id` starts: focus on any other control of the Queue section comes along to its handle, as a
     * mouse's press brings it. A finger's press moves none, and a control that leaves or moves mid-drag would take
     * focus with it, or be handed it on with the rail scrolling there under the finger.
     */
    takeAlong(id: number) {
      const el = focusedElement()
      const handle = handleOf(id)
      const section = handle?.closest('section')
      if (!el || !section?.contains(menuTrigger(el, section) ?? el)) return
      if (!handle?.closest('li')?.contains(el)) handle?.focus({ preventScroll: true })
    },
  }
}
