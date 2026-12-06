<script setup lang="ts">
// A table in an answer can be wider than the rail: it scrolls in this box, as a reply does in the transcript, so the
// rail column itself never scrolls sideways and takes its section headers with it.
import { ref } from 'vue'
import { useScrollRegion } from '~/composables/useScrollRegion'
import { renderMarkdown } from '~/utils/chat-markdown'

defineProps<{ content: string, agentId: number | null }>()

const box = ref<HTMLElement | null>(null)
useScrollRegion(box, 'Side answer, scrolls sideways')
</script>

<template>
  <!-- eslint-disable vue/no-v-html -- renderMarkdown runs content through DOMPurify. -->
  <div
    ref="box"
    data-testid="chat-btw-answer"
    class="prose-chat text-sm leading-6 text-fg-primary overflow-x-auto break-words"
    v-html="renderMarkdown(content, agentId)"
  />
  <!-- eslint-enable vue/no-v-html -->
</template>
