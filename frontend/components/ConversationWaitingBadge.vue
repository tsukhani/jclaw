<script setup lang="ts">
import { computed } from 'vue'
import { HandRaisedIcon } from '@heroicons/vue/16/solid'
import { timeOfDay } from '~/utils/self-edit'

/**
 * A conversation where questions wait on the operator (JF-715): coding runs asking to edit JClaw's own files and MCP
 * servers' forms, marked alike. Amber, where Running is blue: it is the one badge that asks for something.
 */
const props = defineProps<{
  count: number
  /** When the soonest of them lapses unanswered (ISO-8601). */
  until?: string | null
}>()

const time = computed(() => timeOfDay(props.until))

// The dock shows the oldest question first, and `until` is the soonest deadline, which may be another one's.
const title = computed(() => {
  if (props.count === 1) {
    const by = time.value ? ` by ${time.value}` : ''
    return `A question waits for your answer. Open the conversation to answer it${by}.`
  }
  const lapses = time.value ? ` One lapses at ${time.value}.` : ''
  return `${props.count} questions wait for your answer. Open the conversation to answer them.${lapses}`
})
</script>

<template>
  <span
    class="inline-flex shrink-0 items-center gap-1 border px-1.5 py-0.5 font-mono text-xs uppercase tracking-wide
           bg-amber-100 dark:bg-amber-400/10 text-amber-800 dark:text-amber-300 border-amber-300 dark:border-amber-400/20"
    data-testid="waiting-badge"
    :title="title"
  >
    <HandRaisedIcon
      class="size-3 shrink-0"
      aria-hidden="true"
    />
    Waiting for you
  </span>
</template>
