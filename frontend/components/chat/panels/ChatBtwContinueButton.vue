<script setup lang="ts">
// M1-36's "Continue as a side conversation" (JF-693). Unavailable, it stays focusable with aria-disabled and says why,
// and a click or tap shows that reason instead of acting. Pending, it is aria-disabled as M1-77's actions are (F24),
// and stays the same element, so the focus a press gave it survives the round trip.
import { ref } from 'vue'
import { ChatBubbleLeftRightIcon } from '@heroicons/vue/24/outline'
import ChatShellTip from '~/components/chat/shell/ChatShellTip.vue'

const props = defineProps<{
  /** Pressed, and not answered yet: a second press does nothing. */
  continuing: boolean
  disabledReason: string | null
}>()
const emit = defineEmits<{ press: [] }>()
const tipRef = ref<InstanceType<typeof ChatShellTip> | null>(null)

// min-h, not h: under WCAG 1.4.12's text spacing the label wraps in the 288 px rail and the box must grow with it.
const BASE = `inline-flex items-center gap-1 min-h-6 px-1.5 rounded-md text-xs font-medium border
  focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-fg-strong`
// Unavailable, it is drawn as M1-29's Include waiting for its answer, the mockup's one bordered text button disabled.
const UNAVAILABLE = 'border-dashed border-neutral-300 dark:border-neutral-700 text-fg-muted cursor-not-allowed'

function press() {
  if (!props.continuing) emit('press')
}
</script>

<template>
  <ChatShellTip
    v-if="disabledReason"
    ref="tipRef"
    :text="`Continue as a side conversation: ${disabledReason}`"
  >
    <button
      type="button"
      data-testid="chat-btw-continue"
      aria-disabled="true"
      :aria-description="`Unavailable: ${disabledReason}`"
      :class="[BASE, UNAVAILABLE]"
      @click="tipRef?.reveal()"
    >
      <ChatBubbleLeftRightIcon
        class="w-3.5 h-3.5"
        aria-hidden="true"
      />
      Continue as a side conversation
    </button>
  </ChatShellTip>
  <button
    v-else
    type="button"
    data-testid="chat-btw-continue"
    :aria-disabled="continuing ? 'true' : undefined"
    :aria-description="continuing ? 'Unavailable: it’s being started now' : undefined"
    :class="[BASE, 'border-border text-fg-primary', continuing ? 'cursor-progress' : 'hover:bg-muted hover:text-fg-strong']"
    @click="press"
  >
    <span
      v-if="continuing"
      data-testid="chat-btw-continuing-spinner"
      aria-hidden="true"
      class="w-3 h-3 shrink-0 rounded-full border-2 border-current border-t-transparent animate-spin motion-reduce:animate-none"
    />
    <ChatBubbleLeftRightIcon
      v-else
      class="w-3.5 h-3.5"
      aria-hidden="true"
    />
    {{ continuing ? 'Continuing…' : 'Continue as a side conversation' }}
  </button>
</template>
