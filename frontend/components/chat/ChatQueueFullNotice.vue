<script setup lang="ts">
// M1-75: a Chat send the full line refused (D6, F6), in ChatTrimNotice's shape. The page's live region says it, so this
// box is no live region of its own.
import { NoSymbolIcon } from '@heroicons/vue/24/outline'

defineProps<{ limit: number }>()
</script>

<template>
  <div
    class="pb-2"
    data-testid="chat-queue-full-notice"
  >
    <div class="flex items-start gap-2.5 rounded-2xl border border-border bg-surface-elevated px-3.5 py-2.5 shadow-sm">
      <span class="flex h-7 w-7 shrink-0 items-center justify-center rounded-full bg-amber-100 text-amber-700 dark:bg-amber-400/15 dark:text-amber-300">
        <NoSymbolIcon
          class="h-4 w-4"
          aria-hidden="true"
        />
      </span>
      <div class="min-w-0 flex-1">
        <span
          class="text-sm font-medium text-fg-strong"
          data-testid="queue-full-title"
        >Not queued: {{ limit }} messages are waiting</span>
        <p
          class="text-xs text-fg-muted"
          data-testid="queue-full-detail"
        >
          Cancel or run one first. Your message is still in the box.
        </p>
      </div>
    </div>
  </div>
</template>
