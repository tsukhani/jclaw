<script setup lang="ts">
// M1-22's mark for a side's state, on its row and on the lifted copy a drag carries (M1-26).
import { CheckCircleIcon, XCircleIcon } from '@heroicons/vue/16/solid'
import type { SideConversation } from '~/composables/useChatSides'

defineProps<{ state: SideConversation['state'] }>()
</script>

<template>
  <span class="w-5 shrink-0 inline-flex items-center justify-center">
    <!-- border-current, as the Queue's spinner: a dark: border color would also paint the gap's side. -->
    <span
      v-if="state === 'running'"
      aria-hidden="true"
      class="w-3 h-3 rounded-full border-2 border-current border-t-transparent text-blue-700 dark:text-blue-300 animate-spin motion-reduce:animate-none"
    />
    <CheckCircleIcon
      v-else-if="state === 'answered' || state === 'included'"
      class="w-4 h-4 text-ok"
      aria-hidden="true"
    />
    <XCircleIcon
      v-else
      class="w-4 h-4 text-danger"
      aria-hidden="true"
    />
  </span>
</template>
