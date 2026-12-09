<script setup lang="ts">
// M1-64, VA12: the side conversation an included answer came from, above its bubble, saved or still waiting in line.
// py-1 -my-1 makes a 24 px target that moves nothing (F27).
import { ArrowTopRightOnSquareIcon } from '@heroicons/vue/24/outline'

defineProps<{ sideId: number, title: string }>()
</script>

<template>
  <a
    :href="`/chat?conversation=${sideId}`"
    target="_blank"
    rel="noopener"
    data-testid="included-link"
    class="inline-block py-1 -my-1 rounded-sm text-xs text-right text-fg-muted hover:text-fg-strong underline-offset-2 hover:underline
           focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-fg-strong"
  >Included from side conversation “{{ title }}”<ArrowTopRightOnSquareIcon
    class="inline w-3.5 h-3.5 ml-1 -mt-0.5"
    aria-hidden="true"
  /><span class="sr-only"> (opens in a new tab)</span></a>
</template>
