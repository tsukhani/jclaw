import { computed, nextTick, onBeforeUnmount, ref, watch, type ComputedRef, type Ref } from 'vue'

/** How the chat column makes room for a question in the dock (D21). */
export interface DockFit {
  /** The transcript keeps its py-6. */
  pad: boolean
  /** The message box hides, and the question takes the height under the header. */
  short: boolean
  /** The dock's min-height in px; 0 for none. */
  dockMin: number
  /** The most the dock may take in px, under its 50dvh cap outside short mode; 0 for no more than the cap. */
  dockMax: number
}

export const LOOSE_FIT: DockFit = { pad: true, short: false, dockMin: 0, dockMax: 0 }

const TRANSCRIPT_PADDING = 48

export interface DockFitInput {
  /**
   * The question's floor, what it must keep on screen: the approval prompt's fixed parts and 48 px of details, or an
   * MCP form's heading with two lines of its message, its first field and its answers. 0 while no question is
   * open, and until the open one reports its floor.
   */
  floor: number
  /** The column's height less the header, the notices and the message box: what the transcript and the dock share. */
  room: number
  /** The message box's height, which short mode gives the question. */
  composer: number
}

/**
 * What gives way to a question, in order: the question down to its floor, while the transcript keeps the 48 px its
 * padding takes, so the progress line stays whole; then the transcript's padding; below that short mode, where the
 * question takes the whole height under the header.
 */
export function dockFit({ floor, room, composer }: DockFitInput): DockFit {
  if (!floor) return LOOSE_FIT
  if (room < floor) {
    const space = room + composer
    return { pad: false, short: true, dockMin: space, dockMax: space }
  }
  const left = room - floor
  return {
    pad: left >= TRANSCRIPT_PADDING,
    short: false,
    dockMin: floor,
    dockMax: room - Math.min(TRANSCRIPT_PADDING, left),
  }
}

export interface UseDockFitDeps {
  floor: Ref<number>
  /** The overlay host: the transcript box, which gives way first, in the chat column. */
  hostEl: Readonly<Ref<HTMLElement | null>>
  /** The host's and the dock's heights, which change whenever the column's parts do. */
  hostHeight: Ref<number>
  cardsHeight: Ref<number>
  dockEl: Readonly<Ref<HTMLElement | null>>
  composerEl: Readonly<Ref<HTMLElement | null>>
}

function outerHeight(el: Element): number {
  if (!(el instanceof HTMLElement)) return 0
  const style = getComputedStyle(el)
  return el.offsetHeight + (Number.parseFloat(style.marginTop) || 0) + (Number.parseFloat(style.marginBottom) || 0)
}

/**
 * Keeps {@link dockFit} for the chat column. The room is the column's height less every part of it but the host and
 * the dock, never the dock's own height: the dock takes what its min-height gives it, so a room read from it
 * would always fit the question, and the column would run over the top bar instead of starting short mode. A part
 * hidden by the fit counts at the height it last showed.
 */
export function useDockFit(deps: UseDockFitDeps): ComputedRef<DockFit> {
  const fit = ref<DockFit>(LOOSE_FIT)
  let seenComposer = 0
  const h = (el: Element | null | undefined) => (el instanceof HTMLElement ? el.offsetHeight : 0)

  function room(column: HTMLElement): number {
    const skip = new Set<Element | null | undefined>([deps.hostEl.value, deps.dockEl.value?.parentElement])
    let fixed = 0
    for (const child of column.children) if (!skip.has(child)) fixed += outerHeight(child)
    return column.clientHeight - fixed - (fit.value.short ? seenComposer : 0)
  }

  function layout() {
    seenComposer = h(deps.composerEl.value) || seenComposer
    const column = deps.hostEl.value?.parentElement
    // Before the column has a height there is no room to judge, and short mode would flash the message box.
    if (!deps.floor.value || !column?.clientHeight) {
      fit.value = LOOSE_FIT
      return
    }
    const next = dockFit({ floor: deps.floor.value, room: room(column), composer: seenComposer })
    const was = fit.value
    if (next.pad !== was.pad || next.short !== was.short || next.dockMin !== was.dockMin || next.dockMax !== was.dockMax) {
      fit.value = next
    }
  }

  watch([deps.floor, deps.hostHeight, deps.cardsHeight], () => {
    // No question needs measuring, and the message box must show in the render that closes it: focus returns there
    // one tick later, and a hidden textarea takes no focus.
    if (!deps.floor.value) fit.value = LOOSE_FIT
    void nextTick(layout)
  })

  // The host can sit at 0 px while the column or the message box changes height, so none of the heights above moves:
  // watched apart.
  let observer: ResizeObserver | undefined
  watch(() => [deps.hostEl.value?.parentElement, deps.composerEl.value] as const, (els) => {
    observer?.disconnect()
    if (typeof ResizeObserver === 'undefined') return
    observer ??= new ResizeObserver(() => nextTick(layout))
    for (const el of els) if (el) observer.observe(el)
  }, { immediate: true })
  onBeforeUnmount(() => observer?.disconnect())

  return computed(() => fit.value)
}
