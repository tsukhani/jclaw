<script setup lang="ts">
// M1-64: an included answer's bubble, the answer alone without the line the model read above it (D22). One component
// for the saved row and the request still waiting in line, so the bubble keeps its text and height when its turn
// starts. The side's agent wrote the answer, so it renders as that agent's reply did, Markdown included.
import { onUpdated, ref } from 'vue'
import { useScrollRegion } from '~/composables/useScrollRegion'
import { renderMarkdown } from '~/utils/chat-markdown'
import { markScrollRegion } from '~/utils/scroll-region'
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

const REGION_LABEL = 'Included answer, scrolls sideways'
const box = ref<HTMLElement | null>(null)
useScrollRegion(box, REGION_LABEL)
// New text can widen a table inside a bubble already at its column's width, which resizes nothing the observer sees.
onUpdated(() => {
  if (box.value) markScrollRegion(box.value, REGION_LABEL)
})
</script>

<template>
  <!-- An inline-block grows to its content's narrowest width, so a long code line or a wide table pushed it out of the
       transcript, which clips sideways (WCAG 1.4.10); align-top keeps a scroll box's baseline from adding a gap under it. -->
  <!-- eslint-disable vue/no-v-html -- renderMarkdown runs content through DOMPurify before returning. -->
  <div
    ref="box"
    v-structure-viewers="agentId"
    v-equation-regions
    v-visual-figures
    v-youtube-embeds
    class="prose-chat inline-block align-top max-w-full overflow-x-auto rounded-2xl px-4 py-2 text-base break-words"
    :class="paused ? 'border border-dashed border-input text-fg-primary' : 'bg-muted text-fg-strong'"
    v-html="renderMarkdown(text, agentId)"
  />
  <!-- eslint-enable vue/no-v-html -->
</template>
