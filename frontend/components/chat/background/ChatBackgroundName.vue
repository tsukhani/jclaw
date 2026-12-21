<script setup lang="ts">
// A scrape's name is cut in the middle so two scrapes of one site read apart (JF-798). The tail's justify-end puts its
// overflow on its start side, where overflow-hidden clips it: a cut at its start without direction: rtl, which would
// reorder a URL's punctuation.
import { computed, ref } from 'vue'
import ChatShellTip from '~/components/chat/shell/ChatShellTip.vue'
import { KIND_WORD, scrapeNameParts, type BackgroundRow } from '~/composables/useChatBackgroundWork'

const props = defineProps<{
  row: BackgroundRow
  /** An ended row has no meta line to say its kind, so its name says it to a screen reader. */
  saysKind?: boolean
}>()

const address = computed(() => props.row.address)
const parts = computed(() => (address.value == null ? null : scrapeNameParts(props.row.name)))

const addressBox = ref<HTMLElement | null>(null)
// Focus stays on the name while its tip shows, so without this a keyboard could not reach the end of a long address.
function scrollAddress(e: KeyboardEvent, by: number) {
  const box = addressBox.value
  if (!box || box.scrollHeight <= box.clientHeight) return
  e.preventDefault()
  box.scrollTop += by
}
</script>

<template>
  <ChatShellTip
    v-if="parts && address"
    content-class="max-w-64 break-all"
    info
  >
    <template #content>
      <!-- A 2,048-character address, the longest ScrapeJob.url holds, is 1,254 px of tip. The 1.25rem covers the tip's
           own padding, border and gap (ChatShellTip). -->
      <div
        ref="addressBox"
        data-testid="chat-background-address"
        class="max-h-[calc(var(--reka-tooltip-content-available-height)-1.25rem)] overflow-y-auto"
      >
        {{ address }}
      </div>
    </template>
    <!-- eslint-disable-next-line vuejs-accessibility/no-static-element-interactions -- the keys only scroll the tip its focus opens; the name is no control -->
    <span
      tabindex="0"
      data-testid="chat-background-name"
      class="min-w-0 flex text-sm leading-5 text-fg-primary rounded-sm focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-fg-strong"
      @keydown.down="scrollAddress($event, 40)"
      @keydown.up="scrollAddress($event, -40)"
    >
      <span
        v-if="saysKind"
        class="sr-only"
      >{{ KIND_WORD[row.kind] }}: </span>
      <span
        data-part="site"
        class="shrink-0 max-w-full truncate"
      >{{ parts.site }}</span>
      <span
        v-if="parts.head"
        data-part="head"
        class="min-w-0 truncate"
      >{{ parts.head }}</span>
      <span
        v-if="parts.tail"
        data-part="tail"
        class="flex min-w-0 justify-end overflow-hidden"
      ><span class="shrink-0 whitespace-nowrap">{{ parts.tail }}</span></span>
    </span>
  </ChatShellTip>
  <span
    v-else
    data-testid="chat-background-name"
    class="min-w-0 flex-1 truncate text-sm leading-5 text-fg-primary"
  ><span
    v-if="saysKind"
    class="sr-only"
  >{{ KIND_WORD[row.kind] }}: </span>{{ row.name }}</span>
</template>
