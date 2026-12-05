import { computed, nextTick, onBeforeUnmount, ref, watch, type ComputedRef, type Ref } from 'vue'

/** How the chat column makes room for a question in the dock (D21). */
export interface DockFit {
  /** The transcript keeps its py-6. */
  pad: boolean
  /** The subagent shade shows. */
  shade: boolean
  /** The message box and the monitor row hide, and the question takes the height under the header. */
  short: boolean
  /** The dock's min-height in px; 0 for none. */
  dockMin: number
  /** The most the dock may take in px, under its 50dvh cap outside short mode; 0 for no more than the cap. */
  dockMax: number
}

export const LOOSE_FIT: DockFit = { pad: true, shade: true, short: false, dockMin: 0, dockMax: 0 }

const TRANSCRIPT_PADDING = 48

export interface DockFitInput {
  /** The question's floor (its fixed parts and 3rem of details), or 0 when no question with a floor is open. */
  floor: number
  /** The height the docked rows besides the question take while collapsed: the monitor row. */
  rows: number
  /**
   * The column's height less the header, the notices that stay and the message box: what the transcript, the dock and
   * the shade share.
   */
  room: number
  /** The subagent shade's height, or 0 when none is drawn. */
  shade: number
  /** The message box's height, which short mode gives the question. */
  composer: number
}

/**
 * What gives way to a question, in order: the details down to their floor, while the transcript keeps the 48 px its
 * padding takes, so the progress line stays whole; then the transcript's padding; then the shade; below that short mode,
 * where the question takes the whole height under the header.
 */
export function dockFit({ floor, rows, room, shade, composer }: DockFitInput): DockFit {
  if (!floor) return LOOSE_FIT
  const need = floor + rows
  if (room < need) {
    const space = room + composer
    return { pad: false, shade: false, short: true, dockMin: space, dockMax: space }
  }
  const shadeShown = shade === 0 || room - shade >= need
  const share = room - (shadeShown ? shade : 0)
  const left = share - need
  return {
    pad: left >= TRANSCRIPT_PADDING,
    shade: shadeShown,
    short: false,
    dockMin: need,
    dockMax: share - Math.min(TRANSCRIPT_PADDING, left),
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
  shadeEl: Readonly<Ref<HTMLElement | null>>
  composerEl: Readonly<Ref<HTMLElement | null>>
  hasMonitor: ComputedRef<boolean>
  hasShade: ComputedRef<boolean>
}

function outerHeight(el: Element): number {
  if (!(el instanceof HTMLElement)) return 0
  const style = getComputedStyle(el)
  return el.offsetHeight + (Number.parseFloat(style.marginTop) || 0) + (Number.parseFloat(style.marginBottom) || 0)
}

/**
 * Keeps {@link dockFit} for the chat column. The room is the column's height less every part of it but the host, the
 * dock and the shade, never the dock's own height: the dock takes what its min-height gives it, so a room read from it
 * would always fit the question, and the column would run over the top bar instead of starting short mode. A part
 * hidden by the fit counts at the height it last showed.
 */
export function useDockFit(deps: UseDockFitDeps): ComputedRef<DockFit> {
  const fit = ref<DockFit>(LOOSE_FIT)
  const seen = { composer: 0, shade: 0, monitor: 0 }
  const h = (el: Element | null | undefined) => (el instanceof HTMLElement ? el.offsetHeight : 0)

  function room(column: HTMLElement): number {
    const skip = new Set<Element | null | undefined>([deps.hostEl.value, deps.dockEl.value?.parentElement, deps.shadeEl.value])
    let fixed = 0
    for (const child of column.children) if (!skip.has(child)) fixed += outerHeight(child)
    return column.clientHeight - fixed - (fit.value.short ? seen.composer : 0)
  }

  function layout() {
    seen.composer = h(deps.composerEl.value) || seen.composer
    seen.shade = h(deps.shadeEl.value) || seen.shade
    seen.monitor = h(deps.dockEl.value?.querySelector('[data-testid="coding-run-monitor"]')) || seen.monitor
    const column = deps.hostEl.value?.parentElement
    // Before the column has a height there is no room to judge, and short mode would flash the message box.
    if (!deps.floor.value || !column?.clientHeight) {
      fit.value = LOOSE_FIT
      return
    }
    const next = dockFit({
      floor: deps.floor.value,
      rows: deps.hasMonitor.value ? seen.monitor : 0,
      room: room(column),
      shade: deps.hasShade.value ? seen.shade : 0,
      composer: seen.composer,
    })
    const was = fit.value
    if (next.pad !== was.pad || next.shade !== was.shade || next.short !== was.short || next.dockMin !== was.dockMin
      || next.dockMax !== was.dockMax) {
      fit.value = next
    }
  }

  watch([deps.floor, deps.hostHeight, deps.cardsHeight, deps.hasMonitor, deps.hasShade],
    () => nextTick(layout))

  // The host can sit at 0 px while the column, the message box or the shade changes height, so none of the heights
  // above moves: watched apart.
  let observer: ResizeObserver | undefined
  watch(() => [deps.hostEl.value?.parentElement, deps.composerEl.value, deps.shadeEl.value] as const, (els) => {
    observer?.disconnect()
    if (typeof ResizeObserver === 'undefined') return
    observer ??= new ResizeObserver(() => nextTick(layout))
    for (const el of els) if (el) observer.observe(el)
  }, { immediate: true })
  onBeforeUnmount(() => observer?.disconnect())

  return computed(() => fit.value)
}
