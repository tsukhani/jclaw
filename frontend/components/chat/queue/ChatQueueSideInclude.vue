<script setup lang="ts">
// M1-29 Include: queues an answered side's latest answer in the open conversation (D22). While the side runs, or when
// the agent's sides are read-only, it stays focusable with aria-disabled and says why, and a click or tap shows that
// reason instead of acting.
import { computed, ref } from 'vue'
import { ArrowDownOnSquareIcon } from '@heroicons/vue/24/outline'
import ChatShellTip from '~/components/chat/shell/ChatShellTip.vue'

const props = defineProps<{
  subject: string
  /** The side runs, so it has no answer to include yet. */
  waiting: boolean
  /** Why nothing can be included here at all, which outranks waiting (JF-1168). */
  unavailable?: string | null
}>()
const emit = defineEmits<{ press: [] }>()
const tipRef = ref<InstanceType<typeof ChatShellTip> | null>(null)
const reason = computed(() => props.unavailable ?? (props.waiting ? 'waiting for its answer' : null))
function onClick() {
  if (reason.value) tipRef.value?.reveal()
  else emit('press')
}
</script>

<template>
  <ChatShellTip
    ref="tipRef"
    :text="reason ? `Include: ${reason}` : 'Queue its latest answer in this conversation'"
  >
    <button
      type="button"
      data-testid="queue-side-include"
      data-action="include"
      :aria-label="`Include the answer of “${subject}”`"
      :aria-disabled="reason ? 'true' : undefined"
      :aria-description="reason ? `Unavailable: ${reason}` : undefined"
      class="inline-flex items-center gap-1 h-6 px-1.5 rounded-md border text-xs font-medium transition-colors
             focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-fg-strong"
      :class="reason
        ? 'border-dashed border-neutral-300 dark:border-neutral-700 text-fg-muted cursor-not-allowed'
        : 'border-border text-fg-primary hover:bg-muted hover:text-fg-strong'"
      @click="onClick"
    >
      <ArrowDownOnSquareIcon
        class="w-3.5 h-3.5"
        aria-hidden="true"
      />
      Include
    </button>
  </ChatShellTip>
</template>
