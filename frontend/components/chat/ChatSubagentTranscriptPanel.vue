<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import ChatMessage from '~/components/chat/ChatMessage.vue'
import { useChatMessageActions } from '~/composables/useChatMessageActions'
import { useReaderScrollInput } from '~/composables/useReaderScrollInput'
import type { SubagentRunStatus } from '~/composables/useChatSubagentChips'
import { useSubagentTranscript } from '~/composables/useSubagentTranscript'
import { shouldDisplayMessage } from '~/utils/display-message-filter'
import { messageRenderToken } from '~/utils/message-reconcile'

// JCLAW-1205: a subagent run's child transcript, read-only, inside its expanded chip.
const props = defineProps<{
  childConversationId: number
  status: SubagentRunStatus
  agentId: number | null
}>()

const { messages, loaded, failed, revision, retry } = useSubagentTranscript(props.childConversationId, () => props.status)

const displayMessages = computed(() => messages.value.filter(m => shouldDisplayMessage(m, false)))

// Only the copy and collapse handlers are wired below, so the composer deps stay inert.
const {
  copiedMessageId,
  tokStatsHoverKey,
  copyMessage,
  copyReasoning,
  toggleThinking,
  toggleToolCalls,
  toggleToolCallExpansion,
} = useChatMessageActions({
  messages,
  selectedConvoId: ref(props.childConversationId),
  streaming: ref(false),
  input: ref(''),
  chatInput: ref(null),
  sendMessage: () => {},
  autoResize: () => {},
})

const BOTTOM_SLACK_PX = 24
const scrollEl = ref<HTMLElement | null>(null)
const { byReader, forget: forgetReaderInput } = useReaderScrollInput(scrollEl)
let followBottom = true
// The follow's own scroll event can fire after the rows grew again, short of the new bottom, inside the reader's moment.
let writtenTop: number | null = null

function onScroll() {
  const el = scrollEl.value
  if (!el) return
  const fromBottom = el.scrollHeight - el.scrollTop - el.clientHeight
  const own = writtenTop != null && Math.abs(el.scrollTop - writtenTop) <= 1
  writtenTop = null
  if (byReader() && !own) followBottom = fromBottom <= BOTTOM_SLACK_PX
  // Not the reader's: a layout change that leaves the view inside the slack is not them coming back.
  else if (fromBottom <= 1) followBottom = true
}

function scrollToBottom() {
  const el = scrollEl.value
  if (!el) return
  const before = el.scrollTop
  el.scrollTop = el.scrollHeight
  // A write that moved nothing fires no scroll event.
  if (el.scrollTop !== before) writtenTop = el.scrollTop
}

// The revision, not the row count: a call's result can land on a row already shown, and the reader's own toggles must not scroll.
watch(revision, () => {
  if (followBottom) scrollToBottom()
}, { flush: 'post' })

onMounted(scrollToBottom)

const retrying = ref(false)

// A retry that succeeds unmounts its control, so a keyboard user's focus moves to the scroller rather than the page body.
async function onRetry(event: Event) {
  if (retrying.value) return
  const hadFocus = document.activeElement === event.currentTarget
  retrying.value = true
  await retry()
  retrying.value = false
  if (hadFocus && !failed.value) {
    await nextTick()
    scrollEl.value?.focus()
    // The page moved this focus, not the reader.
    forgetReaderInput()
  }
}
</script>

<template>
  <div
    data-testid="subagent-transcript-panel"
    class="subagent-transcript flex flex-col rounded-xl border border-border bg-surface-elevated"
  >
    <!-- The only scroller in an expanded chip; no overscroll-contain, so a wheel at its end reaches the stack. -->
    <div
      ref="scrollEl"
      data-testid="subagent-transcript-scroll"
      tabindex="-1"
      class="max-h-[min(24rem,40vh)] overflow-y-auto overflow-x-hidden px-3 py-3"
      @scroll="onScroll"
    >
      <div
        v-if="!loaded"
        class="flex items-center gap-3"
      >
        <!-- A polite live region for the load state; an output element would present it as a computed result. -->
        <p
          role="status"
          class="text-sm italic text-fg-muted"
        >
          {{ failed && !retrying ? 'Could not load this transcript.' : 'Loading transcript…' }}
        </p>
        <button
          v-if="failed"
          type="button"
          data-testid="subagent-transcript-retry"
          :aria-disabled="retrying"
          :aria-busy="retrying"
          class="text-xs text-fg-muted underline underline-offset-2 hover:text-fg-strong"
          @click="onRetry"
        >
          Retry
        </button>
      </div>
      <p
        v-else-if="!displayMessages.length"
        data-testid="subagent-transcript-empty"
        class="text-sm italic text-fg-muted"
      >
        No messages yet.
      </p>
      <div
        v-else
        class="space-y-4"
      >
        <ChatMessage
          v-for="(msg, msgIdx) in displayMessages"
          :key="msg.id ?? msg._key"
          :msg="msg"
          :msg-idx="msgIdx"
          :render-token="messageRenderToken(msg)"
          :agent-id="agentId"
          :streaming="false"
          :copied-message-id="copiedMessageId"
          :streaming-message-key="null"
          stream-content=""
          stream-content-html=""
          stream-reasoning-html=""
          :video-job-status="{}"
          :image-gen-turn-key="null"
          :image-gen-percent="null"
          :tok-stats-hover-key="tokStatsHoverKey"
          :run-slice="null"
          run-label=""
          run-status=""
          :show-model-switch="false"
          @toggle-tool-calls="toggleToolCalls"
          @toggle-tool-call-expansion="toggleToolCallExpansion"
          @toggle-thinking="toggleThinking"
          @copy-reasoning="copyReasoning"
          @copy-message="copyMessage"
          @set-tok-stats-hover-key="tokStatsHoverKey = $event"
        />
      </div>
    </div>
    <div class="flex items-center gap-3 border-t border-border-subtle px-3 py-1.5 text-xs">
      <!-- Mounted from the start, so a refresh that fails after the first load is announced. -->
      <p
        role="status"
        data-testid="subagent-transcript-stale"
        class="text-fg-muted"
      >
        {{ loaded && failed ? (retrying ? 'Refreshing transcript…' : 'Could not refresh this transcript.') : '' }}
      </p>
      <button
        v-if="loaded && failed"
        type="button"
        data-testid="subagent-transcript-refresh-retry"
        :aria-disabled="retrying"
        :aria-busy="retrying"
        class="text-fg-muted underline underline-offset-2 hover:text-fg-strong"
        @click="onRetry"
      >
        Retry
      </button>
      <NuxtLink
        :to="`/chat?conversation=${childConversationId}`"
        data-testid="subagent-transcript-full"
        class="ml-auto text-fg-muted underline-offset-2 hover:text-fg-strong hover:underline"
      >
        Open full transcript
      </NuxtLink>
    </div>
  </div>
</template>

<style scoped>
/* ChatMessage has no read-only mode: these are its edit, regenerate and delete controls, left unwired here. */
.subagent-transcript :deep(button[title="Edit & resubmit"]),
.subagent-transcript :deep(button[title="Regenerate response"]),
.subagent-transcript :deep(button[title="Delete message"]),
.subagent-transcript :deep(button[title$="from workspace"]) {
  display: none;
}
</style>
