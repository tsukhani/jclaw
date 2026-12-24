<script setup lang="ts">
// The arrow and percentage carry which way a bill differs from its estimate, so the amber never says it alone (WCAG 1.4.1).
import { TooltipProvider } from 'reka-ui'
import ChatShellTip from '~/components/chat/shell/ChatShellTip.vue'
import { billedDiff, billedDiffChip, billedDiffTip, type BilledSplit } from '~/utils/usage-cost'

const props = defineProps<{
  split: BilledSplit
  /** A total over many turns, whose label and tip weigh the bills against the turns' estimate, not list price. */
  aggregate?: boolean
}>()
const emit = defineEmits<{ 'tip-open': [open: boolean] }>()

const diff = computed(() => billedDiff(props.split))
const chip = computed(() => diff.value ? billedDiffChip(diff.value, props.aggregate) : null)
const providerLabelOf = useProviderLabels()
const tip = computed(() => diff.value ? billedDiffTip(props.split, diff.value, props.aggregate, providerLabelOf).join('\n') : '')

// A card that stays open while this tip is must hear it close, even when the chip goes first.
let open = false
function onOpenChange(next: boolean) {
  open = next
  emit('tip-open', next)
}
onBeforeUnmount(() => {
  if (open) emit('tip-open', false)
})
// A chip gone under an open tip drops the trigger without unmounting this component, so the close is reported here.
watch(chip, (shown) => {
  if (!shown && open) onOpenChange(false)
})
</script>

<template>
  <TooltipProvider
    v-if="chip"
    :delay-duration="100"
  >
    <ChatShellTip
      :text="tip"
      info
      align="end"
      content-class="max-w-80 whitespace-pre-line"
      @open-change="onOpenChange"
    >
      <button
        type="button"
        data-testid="billed-diff-chip"
        :aria-label="chip.label"
        class="inline-flex items-center rounded px-1 text-xs leading-4 font-medium tabular-nums whitespace-nowrap cursor-help focus:outline-none focus-visible:ring-2 focus-visible:ring-ring"
        :class="chip.tone === 'warn'
          ? 'bg-amber-100 text-amber-800 dark:bg-amber-400/15 dark:text-amber-300'
          : 'bg-muted text-fg-muted'"
      >
        {{ chip.text }}
      </button>
    </ChatShellTip>
  </TooltipProvider>
</template>
