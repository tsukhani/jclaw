<script setup lang="ts">
// M1-64: an included answer's bubble, the answer alone without the line the model read above it (D22). One component
// for the saved row and the request still waiting in line, so the bubble keeps its text and height when its turn
// starts. The side's agent wrote the answer, so it renders as that agent's reply did, Markdown included.
import { renderMarkdown } from '~/utils/chat-markdown'
import { vEquationRegions } from '~/utils/equation-regions'
import { vStructureViewers } from '~/utils/structure/directive'
import { vVisualFigures } from '~/utils/visual/directive'
import { vYoutubeEmbeds } from '~/utils/youtube-embed'

withDefaults(defineProps<{
  text: string
  agentId?: number | null
  /** M1-60: waiting, paused. */
  paused?: boolean
}>(), { agentId: null, paused: false })
</script>

<template>
  <!-- eslint-disable vue/no-v-html -- renderMarkdown runs content through DOMPurify before returning. -->
  <div
    v-structure-viewers="agentId"
    v-equation-regions
    v-visual-figures
    v-youtube-embeds
    class="prose-chat inline-block rounded-2xl px-4 py-2 text-base break-words"
    :class="paused ? 'border border-dashed border-input text-fg-primary' : 'bg-muted text-fg-strong'"
    v-html="renderMarkdown(text, agentId)"
  />
  <!-- eslint-enable vue/no-v-html -->
</template>
