<script setup lang="ts">
// M1-27, F23: a write that failed or was refused, said under the item or the header it concerns.
import { ExclamationTriangleIcon, InformationCircleIcon } from '@heroicons/vue/24/outline'
import type { QueueItemNote } from '~/composables/useChatQueueActions'

defineProps<{
  note: Pick<QueueItemNote, 'tone' | 'text' | 'retry'>
  retryLabel: string
  retryTestid: string
  /** The `data-action` of the control focus goes to once the Retry leaves with its note. */
  then: string
}>()
</script>

<template>
  <div
    class="flex items-start gap-1.5 text-xs"
    :class="note.tone === 'danger' ? 'text-danger' : 'text-info'"
  >
    <component
      :is="note.tone === 'danger' ? ExclamationTriangleIcon : InformationCircleIcon"
      class="mt-px w-3.5 h-3.5 shrink-0"
      aria-hidden="true"
    />
    <p class="flex-1 min-w-0">
      {{ note.text }}
    </p>
    <button
      v-if="note.retry"
      type="button"
      :data-testid="retryTestid"
      data-action="retry"
      :data-then="then"
      :aria-label="retryLabel"
      class="shrink-0 h-6 px-1.5 -my-1 rounded-md text-xs font-medium text-fg-primary border border-border hover:bg-muted hover:text-fg-strong
             focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-fg-strong"
      @click="note.retry()"
    >
      Retry
    </button>
  </div>
</template>
