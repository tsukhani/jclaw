<script setup lang="ts">
import { ref } from 'vue'
import { useScrollRegion } from '~/composables/useScrollRegion'
import { renderMarkdown } from '~/utils/chat-markdown'
import { vEquationRegions } from '~/utils/equation-regions'
import { vImageSizes } from '~/utils/image-sizes'
import { vStructureViewers } from '~/utils/structure/directive'
import { vVisualFigures } from '~/utils/visual/directive'
import { vYoutubeEmbeds } from '~/utils/youtube-embed'

defineProps<{ content: string, agentId: number | null }>()

const box = ref<HTMLElement | null>(null)
useScrollRegion(box, 'Reply content, scrolls sideways')
</script>

<template>
  <!-- eslint-disable vue/no-v-html -- renderMarkdown runs content through DOMPurify before returning. -->
  <div
    ref="box"
    v-equation-regions
    v-image-sizes
    v-structure-viewers="agentId"
    v-visual-figures
    v-youtube-embeds
    class="prose-chat bg-muted border border-border px-3 py-2 text-sm text-fg-primary overflow-x-auto"
    data-testid="message-body-rendered"
    v-html="renderMarkdown(content, agentId)"
  />
  <!-- eslint-enable vue/no-v-html -->
</template>
