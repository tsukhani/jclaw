<script setup lang="ts">
// M1-26's drop line: 2 px emerald (3:1 on both rail backgrounds), a node at its start, and the lifted copy of the
// dragged request with the place it would run in (VA11), or, through the `mark` slot, of the dragged side with the mark
// its row shows.
import { displayWords } from '~/composables/useChatQueueActions'

defineProps<{
  item: { text: string | null, attachmentNames: string[] } | null
  /** Its place in the new order; unused where the `mark` slot draws the copy's mark. */
  rank?: number
  /** Past the last request the copy rises above the line, staying inside the list rather than below its end. */
  atEnd?: boolean
}>()
</script>

<template>
  <li
    data-testid="queue-drop-line"
    aria-hidden="true"
    class="relative h-0 -my-px"
  >
    <span class="absolute left-1 right-1 -top-px h-0.5 rounded-full bg-emerald-600 dark:bg-emerald-500" />
    <span class="absolute left-0 -top-[4px] w-2 h-2 rounded-full border-2 border-emerald-600 dark:border-emerald-500 bg-(--rail-bg)" />
    <div
      v-if="item"
      class="absolute z-[2] left-5 -right-1 flex gap-2 rounded-md bg-surface-elevated px-2 py-1.5 shadow-lg ring-1 ring-border rotate-[-1.5deg] pointer-events-none"
      :class="atEnd ? 'bottom-1.5' : 'top-1.5'"
    >
      <slot name="mark">
        <span class="mt-0.5 w-5 h-5 shrink-0 inline-flex items-center justify-center rounded-full border border-border text-xs tabular-nums text-fg-muted">{{ rank || '' }}</span>
      </slot>
      <p class="min-w-0 text-sm leading-5 text-fg-primary line-clamp-2">
        {{ displayWords(item) }}
      </p>
    </div>
  </li>
</template>
