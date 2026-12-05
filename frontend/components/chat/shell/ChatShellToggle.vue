<script setup lang="ts">
// M1-03 and M1-04, the header toggles: a disclosure whose aria-expanded says whether the slot is in view, docked or
// open. The rail's badge counts what waits or runs while the rail is out of view (VA10).
import { computed, ref } from 'vue'
import { PanelLeft, PanelRight } from '@lucide/vue'
import ChatShellTip from '~/components/chat/shell/ChatShellTip.vue'
import { toggleId, useChatShell, type ChatShellSlot } from '~/composables/useChatShell'

const props = defineProps<{ panel: ChatShellSlot }>()
const shell = useChatShell()
const v = computed(() => props.panel === 'outline' ? shell.outline.value : shell.rail.value)
const noun = computed(() => props.panel === 'outline' ? 'outline' : 'activity')
const controls = computed(() => {
  if (!v.value.shown) return undefined
  return v.value.mode === 'overlay' ? `chat-${props.panel}-panel-overlay` : `chat-${props.panel}-panel`
})
const label = computed(() => {
  const base = `${v.value.shown ? 'Hide' : 'Show'} ${noun.value}`
  // The visible count leads the name (WCAG 2.5.3), the breakdown follows.
  if (v.value.badge) {
    const items = `${v.value.badge} ${v.value.badge === 1 ? 'item' : 'items'}`
    return v.value.badgeLabel ? `${base}, ${items}: ${v.value.badgeLabel}` : `${base}, ${items}`
  }
  if (v.value.dot) return `${base}, updated`
  return base
})
const NO_ROOM = 'the window is too short to open it here. Make it taller, or close the keyboard.'
const tip = ref<InstanceType<typeof ChatShellTip> | null>(null)
function onClick() {
  if (v.value.noRoom) tip.value?.reveal()
  else shell.toggle(props.panel, toggleId(props.panel))
}
</script>

<template>
  <ChatShellTip
    v-if="v.reachable"
    ref="tip"
    :text="v.noRoom ? `${label}: ${NO_ROOM}` : label"
    side="bottom"
  >
    <button
      :id="toggleId(panel)"
      type="button"
      :data-testid="`chat-${panel}-toggle`"
      :aria-label="label"
      :aria-expanded="v.shown"
      :aria-controls="controls"
      :aria-disabled="v.noRoom ? 'true' : undefined"
      :aria-description="v.noRoom ? `Unavailable: ${NO_ROOM}` : undefined"
      class="relative inline-flex items-center justify-center w-8 h-8 shrink-0 rounded-md transition-colors
             focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-fg-strong"
      :class="v.noRoom
        ? 'cursor-not-allowed text-neutral-400 dark:text-neutral-500'
        : 'text-fg-muted hover:text-fg-strong hover:bg-muted aria-expanded:text-fg-strong aria-expanded:bg-muted'"
      @click="onClick"
    >
      <PanelLeft
        v-if="panel === 'outline'"
        class="w-4 h-4"
        aria-hidden="true"
      />
      <PanelRight
        v-else
        class="w-4 h-4"
        aria-hidden="true"
      />
      <span
        v-if="v.badge"
        data-testid="chat-rail-badge"
        aria-hidden="true"
        class="absolute -top-1 -right-1 min-w-4 h-4 px-1 rounded-full bg-emerald-700 dark:bg-emerald-400 text-white dark:text-neutral-950
               text-[11px] leading-4 font-semibold tabular-nums text-center ring-2 ring-surface"
      >{{ v.badge }}</span>
      <span
        v-else-if="v.dot"
        data-testid="chat-outline-dot"
        aria-hidden="true"
        class="absolute top-0.5 right-0.5 w-2 h-2 rounded-full bg-emerald-600 dark:bg-emerald-500 ring-2 ring-surface"
      />
    </button>
  </ChatShellTip>
</template>
