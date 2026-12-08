<script setup lang="ts">
// M1-59..M1-61: a request waiting in line, drawn as the operator's bubble at the end of the chat. Under it, always shown:
// where it stands, then Send now (the Queue's Run now, D13) and Cancel. Pausing and reordering stay in the Queue (D12).
import { computed, onBeforeUnmount, onBeforeUpdate, onUpdated, ref } from 'vue'
import { PaperAirplaneIcon, PaperClipIcon, XMarkIcon } from '@heroicons/vue/24/outline'
import { PauseCircleIcon } from '@heroicons/vue/16/solid'
import ChatQueueIconButton from '~/components/chat/queue/ChatQueueIconButton.vue'
import ChatQueueNote from '~/components/chat/queue/ChatQueueNote.vue'
import { subjectOf, type QueueItemNote } from '~/composables/useChatQueueActions'
import { splitQuotedReply } from '~/utils/quoted-reply'

const props = withDefaults(defineProps<{
  /** As the server stores it: a Reply's quote folded in ahead of the operator's words. */
  text: string
  attachmentNames: string[]
  /** "Queued · next", "Queued · 2nd", or "Paused". */
  status: string
  paused?: boolean
  /** Send now was pressed and the server has not answered (M1-61, F24). */
  sending?: boolean
  /** Send now and Cancel are offered: the request is in a web conversation's line as the server last listed it. */
  actionable?: boolean
  /** A refused or failed Send now or Cancel (M1-27, F23). */
  note?: QueueItemNote | null
}>(), { paused: false, sending: false, actionable: false, note: null })
const emit = defineEmits<{
  sendNow: []
  cancel: []
  /** It left the page with keyboard focus inside: its request ran or was canceled. */
  leave: []
}>()

const quoted = computed(() => splitQuotedReply(props.text))
const subject = computed(() => subjectOf(props))

const root = ref<HTMLElement | null>(null)
const statusEl = ref<HTMLElement | null>(null)
// Send now gives way to "Sending…" and comes back with the answer, and a Retry leaves with its note: focus on either
// would fall to the page (WCAG 2.4.3), so it moves to what took its place. Only focus the change itself took moves: once
// the operator has moved on, a later change, such as its turn taking the request, pulls nothing back.
let focusedBefore: HTMLElement | null = null
onBeforeUpdate(() => {
  const active = document.activeElement
  // Kept until onUpdated: Chromium can render the bubble twice in one flush, the second time with focus already fallen.
  if (active instanceof HTMLElement && root.value?.contains(active)) focusedBefore = active
})
onUpdated(() => {
  const was = focusedBefore
  focusedBefore = null
  if (!was || was.isConnected) return
  const active = document.activeElement
  if (active && active !== document.body && active.isConnected) return
  const action = props.sending ? null : was.dataset.then ?? was.dataset.action ?? null
  const same = action ? root.value?.querySelector<HTMLElement>(`[data-action="${action}"]`) : null
  ;(same ?? statusEl.value)?.focus()
})

function keyboardFocused(el: Element): boolean {
  try {
    return el.matches(':focus-visible')
  }
  catch {
    return false
  }
}
// Only keyboard focus follows it out: a tap's would raise a phone's keyboard in the message box the page moves it to.
onBeforeUnmount(() => {
  const active = document.activeElement
  if (active && root.value?.contains(active) && keyboardFocused(active)) emit('leave')
})
</script>

<template>
  <div
    ref="root"
    data-testid="queued-message"
    class="flex justify-end"
  >
    <div class="max-w-[80%] min-w-0 flex flex-col items-end gap-1">
      <div
        v-if="attachmentNames.length"
        class="flex flex-wrap gap-2 justify-end"
      >
        <span
          v-for="(name, idx) in attachmentNames"
          :key="`${name}-${idx}`"
          class="inline-flex items-center gap-1.5 px-2 py-1 bg-muted border border-input rounded text-xs text-fg-primary"
        >
          <PaperClipIcon
            class="w-3 h-3 text-fg-muted shrink-0"
            aria-hidden="true"
          />
          <span
            class="truncate max-w-[140px]"
            :title="name"
          >{{ name }}</span>
        </span>
      </div>
      <div
        v-if="quoted"
        data-testid="queued-bubble"
        class="inline-block rounded-2xl px-4 py-2 text-base whitespace-pre-wrap break-words"
        :class="paused ? 'border border-dashed border-input text-fg-primary' : 'bg-muted text-fg-strong'"
      >
        <blockquote
          data-testid="message-quote"
          class="mb-1.5 border-l-2 border-input pl-2 text-sm text-fg-muted line-clamp-4"
          :title="quoted.quoted"
        >
          <span class="block text-xs font-medium">{{ quoted.label }}</span>{{ quoted.quoted }}
        </blockquote>{{ quoted.reply }}
      </div>
      <div
        v-else
        data-testid="queued-bubble"
        class="inline-block rounded-2xl px-4 py-2 text-base whitespace-pre-wrap break-words"
        :class="paused ? 'border border-dashed border-input text-fg-primary' : 'bg-muted text-fg-strong'"
        v-text="text"
      />
      <div class="flex items-center gap-1 min-h-6">
        <!-- Focusable from script only: focus on Send now lands here while it gives way to "Sending…". -->
        <span
          ref="statusEl"
          tabindex="-1"
          data-testid="queued-label"
          class="inline-flex items-center text-xs rounded-md focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-fg-strong"
          :class="sending ? 'gap-1.5 font-medium text-fg-primary whitespace-nowrap' : ['gap-1 text-fg-muted', actionable ? 'mr-1' : '']"
        >
          <template v-if="sending">
            <span
              aria-hidden="true"
              class="w-3 h-3 shrink-0 rounded-full border-2 border-current border-t-transparent animate-spin motion-reduce:animate-none"
            />
            Sending…
          </template>
          <template v-else>
            <PauseCircleIcon
              v-if="paused"
              class="w-3.5 h-3.5 shrink-0 text-warning"
              aria-hidden="true"
            />
            {{ status }}
          </template>
        </span>
        <template v-if="actionable && !sending">
          <ChatQueueIconButton
            :label="`Send now: ${subject}`"
            tip="Send now (stops the current reply)"
            tone="send"
            :icon="PaperAirplaneIcon"
            icon-class="w-4 h-4 -rotate-45"
            data-action="run"
            data-testid="queued-send-now"
            @press="emit('sendNow')"
          />
          <ChatQueueIconButton
            :label="`Cancel: ${subject}`"
            tip="Cancel"
            tone="danger"
            :icon="XMarkIcon"
            data-action="cancel"
            data-testid="queued-cancel"
            @press="emit('cancel')"
          />
        </template>
      </div>
      <ChatQueueNote
        v-if="note"
        data-testid="queued-note"
        :note="note"
        :retry-label="`Retry: ${subject}`"
        retry-testid="queued-retry"
        :then="note.verb === 'cancel' ? 'cancel' : 'run'"
      />
    </div>
  </div>
</template>
