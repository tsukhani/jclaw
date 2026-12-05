// The agent's checklist as the Activity rail's first section (JF-687, mockup M1C). The rail mounts its sections only
// while it is in view, so what must outlive it lives here: the finished list held until it is seen, the changes made
// while the rail was hidden, and the rail's report to the frame.
import { computed, ref, shallowRef, watch, type ComputedRef, type Ref } from 'vue'
import type { ChatShellApi } from '~/composables/useChatShell'
import type { ChecklistItem } from '~/types/api'
import { hasOpenItem } from '~/utils/checklist'

export interface ChecklistProgress {
  done: number
  total: number
}

export interface ChatChecklistOptions {
  conversationId: Readonly<Ref<number | null>>
  /** The running turn's latest checklist call: null until it makes one, and across conversations. */
  live: Readonly<Ref<readonly ChecklistItem[] | null>>
  /** The conversation row's list, which /reset and abandonment clear. */
  stored: Readonly<Ref<readonly ChecklistItem[] | null | undefined>>
  streaming: Readonly<Ref<boolean>>
  shell: ChatShellApi
  /** Says it through the page's polite live region. */
  announce: (text: string) => void
  now?: () => Date
}

export interface ChatChecklist {
  /** What the section shows: the list with an open step, else a finished one until it leaves; null for neither. */
  items: ComputedRef<readonly ChecklistItem[] | null>
  /** Once the turn ends, an in_progress step is only the agent's last record, not work under way. */
  running: ComputedRef<boolean>
  /** When a finished list was first seen done ("3:44 pm"), while it is held. */
  finishedAt: ComputedRef<string | null>
  /** Bumped whenever a step's status changes or the agent replaces the list. */
  changes: Ref<number>
  /** A change came while the rail was out of view; cleared once the rail shows again and its section has read it. */
  changedWhileHidden: Ref<boolean>
  progress: ComputedRef<ChecklistProgress | null>
  /** The finished list's 10 s in view are up. */
  leave: () => void
}

/** The browser's clock, as the rail shows times: "3:44 pm". */
export function clockTime(d: Date): string {
  return d.toLocaleTimeString([], { hour: 'numeric', minute: '2-digit', hour12: true }).toLowerCase().replace(/\s/g, ' ')
}

/** The agent replaced the list rather than updated it: its step count or any step's words changed (C7). */
function replaced(a: readonly ChecklistItem[], b: readonly ChecklistItem[]): boolean {
  return a.length !== b.length || a.some((item, i) => item.content !== b[i]!.content || item.activeForm !== b[i]!.activeForm)
}

function changed(a: readonly ChecklistItem[] | null, b: readonly ChecklistItem[] | null): boolean {
  if (!a || !b) return false
  return replaced(a, b) || a.some((item, i) => item.status !== b[i]!.status)
}

export function useChatChecklist(o: ChatChecklistOptions): ChatChecklist {
  const now = o.now ?? (() => new Date())
  const source = computed(() => o.live.value ?? o.stored.value ?? null)
  const open = computed(() => (hasOpenItem(source.value) ? source.value : null))
  const held = shallowRef<{ items: readonly ChecklistItem[], at: string } | null>(null)
  const items = computed(() => open.value ?? held.value?.items ?? null)
  const changes = ref(0)
  const changedWhileHidden = ref(false)

  watch([o.conversationId, source], ([id, list], [idBefore, listBefore]) => {
    const shownBefore = hasOpenItem(listBefore) ? listBefore : held.value?.items ?? null
    if (id !== idBefore) {
      // A conversation loading or opening with a list is no list starting: nothing to announce or to hold (C4).
      held.value = null
      changedWhileHidden.value = false
      return
    }
    // Annotated, so the guard's false branch does not narrow `list` away.
    const wasOpen: boolean = hasOpenItem(listBefore)
    const isOpen: boolean = hasOpenItem(list)
    if (!list?.length) held.value = null
    else if (isOpen) {
      if (!wasOpen && o.live.value) o.announce(`Checklist started: ${list.length} steps`)
      held.value = null
    }
    else if (wasOpen) {
      held.value = { items: list, at: clockTime(now()) }
      o.announce(`Checklist done: all ${list.length} steps`)
    }
    if (changed(shownBefore, items.value)) {
      changes.value++
      if (!o.shell.rail.value.shown) changedWhileHidden.value = true
    }
  })
  // After the render that mounted the section with the flag, which it reads once.
  watch(() => o.shell.rail.value.shown, (shown) => {
    if (shown) changedWhileHidden.value = false
  }, { flush: 'post' })

  // Reported again for each conversation, since the frame forgets every report when another opens.
  watch([o.conversationId, () => items.value !== null], ([id, has]) => {
    if (id != null) o.shell.setAvailable('rail', has, 'checklist')
  }, { immediate: true })

  return {
    items,
    running: computed(() => o.streaming.value && o.live.value !== null),
    finishedAt: computed(() => (open.value ? null : held.value?.at ?? null)),
    changes,
    changedWhileHidden,
    progress: computed(() => {
      const list = items.value
      return list ? { done: list.filter(item => item.status === 'completed').length, total: list.length } : null
    }),
    leave: () => {
      held.value = null
    },
  }
}
