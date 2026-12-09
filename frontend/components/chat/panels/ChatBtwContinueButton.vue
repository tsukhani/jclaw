<script setup lang="ts">
// M1-36's "Continue as a side conversation" (JF-693). Unavailable, it stays focusable with aria-disabled and says why,
// and a click or tap shows that reason instead of acting.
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

const BASE = `inline-flex items-center gap-1 h-6 px-1.5 rounded-md text-xs font-medium border border-border
  focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-fg-strong`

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
      :class="[BASE, 'text-neutral-400 dark:text-neutral-500 cursor-not-allowed']"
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
    :class="[BASE, 'text-fg-primary hover:bg-muted hover:text-fg-strong']"
    @click="press"
  >
    <ChatBubbleLeftRightIcon
      class="w-3.5 h-3.5"
      aria-hidden="true"
    />
    {{ continuing ? 'Continuing…' : 'Continue as a side conversation' }}
  </button>
</template>
