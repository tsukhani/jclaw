<script setup lang="ts">
/**
 * D20: after the last row a side conversation copied from its parent. Above it is what the side started from, which
 * the parent's next turn would also have read; below it, the side's own rows.
 */
import { ArrowUturnLeftIcon } from '@heroicons/vue/24/outline'
import type { SideParent } from '~/types/api'

defineProps<{ parent: SideParent }>()
</script>

<template>
  <div
    class="flex items-center gap-3 text-xs text-fg-muted"
    data-testid="chat-side-start-divider"
  >
    <span
      class="flex-1 border-t border-dashed border-border"
      aria-hidden="true"
    />
    <NuxtLink
      v-if="!parent.deleted"
      :to="`/chat?conversation=${parent.id}`"
      class="flex min-w-0 max-w-[85%] items-center gap-1.5 hover:text-fg-strong hover:underline"
      data-testid="chat-side-start-link"
    >
      <ArrowUturnLeftIcon
        class="h-3.5 w-3.5 shrink-0"
        aria-hidden="true"
      />
      <span class="truncate">Started from “{{ parent.title }}”</span>
    </NuxtLink>
    <span
      v-else
      class="flex min-w-0 max-w-[85%] items-center gap-1.5"
      data-testid="chat-side-start-link"
    >
      <ArrowUturnLeftIcon
        class="h-3.5 w-3.5 shrink-0"
        aria-hidden="true"
      />
      <span class="truncate">Started from “{{ parent.title }}”, since deleted</span>
    </span>
    <span
      class="flex-1 border-t border-dashed border-border"
      aria-hidden="true"
    />
  </div>
</template>
