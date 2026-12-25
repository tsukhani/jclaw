import { inject, nextTick, provide, watch, type InjectionKey, type WatchSource } from 'vue'

const ROW = '[data-item-id], [data-side-id], [data-entry-id]'

/** A control that has focus, and what is looked for in its place once it has gone. */
interface Place {
  el: HTMLElement
  row: HTMLElement | null
  action: string | null
  inSight: boolean
  /** The other rows of its list, nearest first: those after its own, then those before. */
  near: HTMLElement[]
}

export interface QueueFocus {
  /** Keeps focus through each change of `sources`, which are all that can take a control away or move its row. */
  keepThrough: (sources: WatchSource[]) => void
  /**
   * Said as a drag of `row` starts, before its controls leave: focus is on none until the drag ends. Focus on any other
   * Queue control comes along, as a mouse's press brings it, but not out of an open menu; a finger's press moves none.
   */
  dragStarted: (row: HTMLElement | null) => void
  /** Said as it ends. `moves`: it was dropped in another place, which puts focus on its handle wherever focus was. */
  dragEnded: (moves: boolean) => void
}

const QUEUE_FOCUS: InjectionKey<QueueFocus> = Symbol('queue-focus')

const nothingFocused = () => !document.activeElement || document.activeElement === document.body

function control(scope: ParentNode | null | undefined, action: string | null) {
  return action ? scope?.querySelector<HTMLElement>(`[data-action="${action}"]`) ?? null : null
}

/** Whether its middle shows, which it does not once the rail has scrolled it away. */
function shows(el: HTMLElement) {
  const box = el.getBoundingClientRect()
  return typeof document.elementFromPoint !== 'function'
    || el.contains(document.elementFromPoint(box.x + box.width / 2, box.y + box.height / 2))
}

function placeOf(el: HTMLElement): Place {
  const row = el.closest<HTMLElement>(ROW)
  const rows = [...row?.parentElement?.children ?? []].filter((r): r is HTMLElement => r.matches(ROW))
  const at = row ? rows.indexOf(row) : 0
  const near = [...rows.slice(at + 1), ...rows.slice(0, at).reverse()]
  return { el, row, action: el.dataset.then ?? el.dataset.action ?? null, inSight: shows(el), near }
}

/**
 * The one place that decides where focus goes when the Queue section takes a control away or moves its row (WCAG 2.4.3),
 * for its Queued, Interrupted and Side lists alike. Focus is read just before a render and given back just after it, so
 * nothing is remembered in between: focus that was on no control by then, let go or taken by a press that closed a menu,
 * stays there.
 *
 * The section makes it, and the Side list, drawn inside the section, is handed the same one.
 */
export function useQueueFocus(root: () => HTMLElement | null | undefined): QueueFocus {
  const shared = inject(QUEUE_FOCUS, null)
  if (shared) return shared

  let drag: { row: HTMLElement | null, back: Place | null } | null = null

  /** The Queue control that has focus. A menu is portalled out of the section and leaves with its trigger: it counts as it. */
  function focused() {
    const el = document.activeElement as HTMLElement | null
    const menu = el?.closest<HTMLElement>('[data-menu-for]')?.dataset.menuFor
    const at = menu ? root()?.querySelector<HTMLElement>(`[data-anchor="${menu}"]`) : el
    return at && root()?.contains(at) ? at : null
  }

  /**
   * The control itself where only its row moved, which takes focus from it in a browser. Else the nearest one that means
   * the same: the same action in its row, a side's Include, the row's handle, a neighbor's handle or Queue again, then
   * the toggle of its list.
   */
  function heir({ el, row, action, near }: Place) {
    if (el.isConnected) return el
    if (!row) return control(root(), action) ?? control(root(), 'queued')
    const own = row.isConnected ? control(row, action) ?? control(row, 'include') ?? control(row, 'handle') : null
    if (own) return own
    for (const other of near) {
      const next = other.isConnected ? control(other, 'handle') ?? control(other, 'requeue') : null
      if (next) return next
    }
    return control(root(), row.matches('[data-entry-id]') ? 'interrupted' : 'queued') ?? control(root(), 'queued')
  }

  function giveBack(place: Place) {
    if (!nothingFocused()) return
    const to = heir(place)
    // A control the operator scrolled away from keeps focus where it is: the rail stays on what they read.
    to?.focus({ preventScroll: to === place.el && !place.inSight })
  }

  // Runs before the change renders. While a drag is on, focus put on a control would scroll the rail under the pointer.
  function keep() {
    const el = drag ? null : focused()
    if (!el) return
    const place = placeOf(el)
    void nextTick(() => giveBack(place))
  }

  const own: QueueFocus = {
    keepThrough: (sources) => {
      watch(sources, keep)
    },
    dragStarted(row) {
      const el = focused()
      const handle = control(row, 'handle')
      // Focus in another row's menu stays there: a finger's drag leaves that menu open, and Escape would no longer close it.
      if (el && el === document.activeElement && !row?.contains(el)) handle?.focus({ preventScroll: true })
      // A row that left under a press held still has no handle, and the control its leaving gave focus to keeps it.
      const from = el && row?.contains(el) ? el : handle ?? el
      drag = { row, back: el && from ? placeOf(from) : null }
    },
    dragEnded(moves) {
      const ended = drag
      drag = null
      if (!ended) return
      void nextTick(() => {
        // Its old place may be out of view until the move shows; the row then takes focus along.
        if (moves) control(ended.row, 'handle')?.focus({ preventScroll: true })
        else if (ended.back) giveBack(ended.back)
      })
    },
  }
  provide(QUEUE_FOCUS, own)
  return own
}
