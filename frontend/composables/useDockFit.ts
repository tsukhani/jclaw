import { computed, nextTick, ref, watch, type ComputedRef, type Ref } from 'vue'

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
}

export const LOOSE_FIT: DockFit = { pad: true, shade: true, short: false, dockMin: 0 }

const TRANSCRIPT_PADDING = 48

export interface DockFitInput {
  /** The question's floor (its fixed parts and 3rem of details), or 0 when no question with a floor is open. */
  floor: number
  /** The height the docked rows besides the question take while collapsed: the monitor row. */
  rows: number
  /** The column's height under the header less the message box and the notices that stay: what the dock can take. */
  room: number
  /** The subagent shade's height, or 0 when none is drawn. */
  shade: number
}

/**
 * What gives way to a question, in order: the details down to their floor, then the transcript's padding, then the
 * shade; below that short mode.
 */
export function dockFit({ floor, rows, room, shade }: DockFitInput): DockFit {
  if (!floor) return LOOSE_FIT
  const need = floor + rows
  const short = room < need
  if (short) return { pad: false, shade: false, short: true, dockMin: 0 }
  const shadeShown = shade === 0 || room - need >= shade
  const left = room - (shadeShown ? shade : 0) - need
  return { pad: left >= TRANSCRIPT_PADDING, shade: shadeShown, short: false, dockMin: Math.min(need, room - (shadeShown ? shade : 0)) }
}

export interface UseDockFitDeps {
  floor: Ref<number>
  /** The overlay host's height: the transcript box, which gives way first. */
  hostHeight: Ref<number>
  /** The dock's height. */
  cardsHeight: Ref<number>
  dockEl: Readonly<Ref<HTMLElement | null>>
  shadeEl: Readonly<Ref<HTMLElement | null>>
  composerEl: Readonly<Ref<HTMLElement | null>>
  hasMonitor: ComputedRef<boolean>
  hasShade: ComputedRef<boolean>
}

/**
 * Keeps {@link dockFit} for the chat column. The room is measured as the host, the dock and the shown shade together,
 * which the parts that give way trade among themselves, less the message box while short mode hides it; a part hidden
 * by the fit counts at the height it last showed.
 */
export function useDockFit(deps: UseDockFitDeps): ComputedRef<DockFit> {
  const fit = ref<DockFit>(LOOSE_FIT)
  const seen = { composer: 0, shade: 0, monitor: 0 }
  const h = (el: Element | null | undefined) => (el instanceof HTMLElement ? el.offsetHeight : 0)
  let measured = false

  function layout() {
    seen.composer = h(deps.composerEl.value) || seen.composer
    seen.shade = h(deps.shadeEl.value) || seen.shade
    const dock = deps.dockEl.value
    seen.monitor = h(dock?.querySelector('[data-testid="coding-run-monitor"]')) || seen.monitor
    // Before the frame first measures the column there is no room to judge, and short mode would flash the message box.
    measured ||= deps.hostHeight.value > 0
    if (!deps.floor.value || !measured) {
      fit.value = LOOSE_FIT
      return
    }
    const shadeShown = deps.hasShade.value && fit.value.shade ? h(deps.shadeEl.value) : 0
    const room = deps.hostHeight.value + deps.cardsHeight.value + shadeShown - (fit.value.short ? seen.composer : 0)
    const next = dockFit({
      floor: deps.floor.value,
      rows: deps.hasMonitor.value ? seen.monitor : 0,
      room,
      shade: deps.hasShade.value ? seen.shade : 0,
    })
    const was = fit.value
    if (next.pad !== was.pad || next.shade !== was.shade || next.short !== was.short || next.dockMin !== was.dockMin) {
      fit.value = next
    }
  }

  watch([deps.floor, deps.hostHeight, deps.cardsHeight, deps.hasMonitor, deps.hasShade],
    () => nextTick(layout))

  return computed(() => fit.value)
}
