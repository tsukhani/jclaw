<script setup lang="ts">
// A side panel's header toggle: a disclosure whose aria-expanded says whether the slot is in view, docked or open.
// While the rail is out of view, the toggle shows the agent's checklist progress and its badge counts what waits or
// runs.
import { computed, ref } from 'vue'
import { ListChecks, PanelLeft, PanelRight } from '@lucide/vue'
import ChatShellTip from '~/components/chat/shell/ChatShellTip.vue'
import type { ChecklistProgress } from '~/composables/useChatChecklist'
import { NO_ROOM_REASON, toggleId, useChatShell, type ChatShellSlot } from '~/composables/useChatShell'

const props = defineProps<{
  panel: ChatShellSlot
  /** The open checklist's progress, which the rail toggle shows while the rail is out of view. */
  checklist?: ChecklistProgress | null
}>()
const shell = useChatShell()
const v = computed(() => props.panel === 'outline' ? shell.outline.value : shell.rail.value)
const noun = computed(() => props.panel === 'outline' ? 'outline' : 'activity')
const controls = computed(() => {
  if (!v.value.shown) return undefined
  return v.value.mode === 'overlay' ? `chat-${props.panel}-panel-overlay` : `chat-${props.panel}-panel`
})
const progress = computed(() => (props.panel === 'rail' && !v.value.shown && props.checklist ? props.checklist : null))
const finished = computed(() => !!progress.value && progress.value.done === progress.value.total)
// The name holds every visible piece in the order shown (WCAG 2.5.3): the progress, then the badge's count.
const label = computed(() => {
  const base = `${v.value.shown ? 'Hide' : 'Show'} ${noun.value}`
  if (v.value.dot) return `${base}, updated`
  const parts: string[] = []
  const p = progress.value
  if (p) parts.push(finished.value ? `checklist all ${p.total} done` : `checklist ${p.done} of ${p.total} done`)
  if (v.value.badge) parts.push(v.value.badgeLabel)
  return parts.length ? `${base}: ${parts.join(', ')}` : base
})
const tip = ref<InstanceType<typeof ChatShellTip> | null>(null)
function onClick() {
  if (v.value.noRoom) tip.value?.reveal()
  else shell.toggle(props.panel, toggleId(props.panel))
}
</script>

<template>
  <span
    v-if="v.reachable"
    class="relative inline-flex shrink-0"
  >
    <ChatShellTip
      ref="tip"
      :text="v.noRoom ? `${label}: ${NO_ROOM_REASON}` : label"
      side="bottom"
      :align="panel === 'rail' ? 'end' : 'center'"
    >
      <button
        :id="toggleId(panel)"
        type="button"
        :data-testid="`chat-${panel}-toggle`"
        :aria-label="label"
        :aria-expanded="v.shown"
        :aria-controls="controls"
        :aria-disabled="v.noRoom ? 'true' : undefined"
        :aria-description="v.noRoom ? `Unavailable: ${NO_ROOM_REASON}` : undefined"
        class="relative inline-flex items-center justify-center h-8 shrink-0 rounded-md transition-colors
               focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-fg-strong"
        :class="[
          progress ? 'gap-1.5 pl-2 pr-2.5' : 'w-8',
          v.noRoom
            ? 'cursor-not-allowed text-neutral-400 dark:text-neutral-500'
            : 'text-fg-muted hover:text-fg-strong hover:bg-muted aria-expanded:text-fg-strong aria-expanded:bg-muted',
        ]"
        @click="onClick"
      >
        <PanelLeft
          v-if="panel === 'outline'"
          class="w-4 h-4 shrink-0"
          aria-hidden="true"
        />
        <PanelRight
          v-else
          class="w-4 h-4 shrink-0"
          aria-hidden="true"
        />
        <span
          v-if="progress"
          data-testid="chat-rail-progress"
          class="inline-flex items-center gap-1 text-xs font-medium tabular-nums whitespace-nowrap"
          :class="v.noRoom ? '' : 'text-fg-primary'"
        >
          <ListChecks
            class="w-3.5 h-3.5 shrink-0"
            aria-hidden="true"
          />{{ finished ? `All ${progress.total} done` : `${progress.done} of ${progress.total}` }}
        </span>
      </button>
    </ChatShellTip>
    <!-- Beside the button, not in it: inside, its digits joined the button's text ("3 of 7 2"), which no name can hold
         in order (axe label-content-name-mismatch, M1C's C2). -->
    <span
      v-if="v.badge"
      data-testid="chat-rail-badge"
      aria-hidden="true"
      class="pointer-events-none absolute -top-1 -right-1 min-w-4 h-4 px-1 rounded-full bg-emerald-700 dark:bg-emerald-400 text-white dark:text-neutral-950
             text-[11px] leading-4 font-semibold tabular-nums text-center ring-2 ring-surface"
    >{{ v.badge }}</span>
    <span
      v-else-if="v.dot"
      data-testid="chat-outline-dot"
      aria-hidden="true"
      class="pointer-events-none absolute top-0.5 right-0.5 w-2 h-2 rounded-full bg-emerald-600 dark:bg-emerald-500 ring-2 ring-surface"
    />
  </span>
</template>
