<script setup lang="ts">
import type { BotOffline } from '~/types/api'
import { compactTime } from '~/utils/compact-time'

// The state of a bot JClaw could not connect, on its binding's card.
const props = defineProps<{ offline: BotOffline }>()

const text = computed(() => {
  const { since, reason, retrying } = props.offline
  const next = retrying
    ? 'JClaw keeps trying to connect it.'
    : 'JClaw does not try again: check the bot\'s settings.'
  return `Offline since ${compactTime(since, Date.now())}: ${reason.replace(/\.$/, '')}. ${next}`
})
</script>

<template>
  <!-- role="status", not <output>: a live region the 15 s re-read updates in place, where <output> marks a calculation's result. -->
  <div
    role="status"
    class="mt-3 pt-3 border-t border-border text-xs"
  >
    <p class="text-red-700 dark:text-red-400 break-words">
      {{ text }}
    </p>
  </div>
</template>
