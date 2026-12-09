<script setup lang="ts">
// M1-59..M1-61: a request waiting in line, drawn as the operator's bubble at the end of the chat with where it stands
// under it. It offers no action: Run now, Steer, Cancel, Pause and reordering are the Queue's (D12).
import { computed } from 'vue'
import { PaperClipIcon } from '@heroicons/vue/24/outline'
import { PauseCircleIcon } from '@heroicons/vue/16/solid'
import ChatIncludedLink from '~/components/chat/ChatIncludedLink.vue'
import ChatIncludedText from '~/components/chat/ChatIncludedText.vue'
import type { IncludedAnswer } from '~/utils/included-answer'
import { splitQuotedReply } from '~/utils/quoted-reply'

const props = withDefaults(defineProps<{
  /** As the server stores it: a Reply's quote folded in ahead of the operator's words. */
  text: string
  attachmentNames: string[]
  /**
   * "Queued · next", "Queued · 2nd" or "Paused"; on a Telegram, Slack or WhatsApp conversation, "Queued · runs as its
   * own turn", with ", after the guests’ replies" while a guest's message waits ahead of it. Not shown while `sending`,
   * and empty for a request its turn took.
   */
  status: string
  paused?: boolean
  /** The Queue's Run now was pressed and the server has not answered, or its turn took the request (M1-61, F24). */
  sending?: boolean
  /** A side conversation's answer the operator included: drawn as its saved row is, the answer under its link (M1-64). */
  included?: IncludedAnswer | null
  /** The agent the transcript's rows render for, which an included answer's Markdown resolves its links against. */
  agentId?: number | null
}>(), { paused: false, sending: false, included: null, agentId: null })

const quoted = computed(() => (props.included ? null : splitQuotedReply(props.text)))
</script>

<template>
  <div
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
      <p
        v-if="included"
        data-testid="included-label"
        class="flex justify-end"
      >
        <ChatIncludedLink
          :side-id="included.sideId"
          :title="included.title"
        />
      </p>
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
      <ChatIncludedText
        v-else-if="included"
        data-testid="queued-bubble"
        :text="included.text"
        :agent-id="agentId"
        :paused="paused"
      />
      <div
        v-else
        data-testid="queued-bubble"
        class="inline-block rounded-2xl px-4 py-2 text-base whitespace-pre-wrap break-words"
        :class="paused ? 'border border-dashed border-input text-fg-primary' : 'bg-muted text-fg-strong'"
        v-text="text"
      />
      <span
        data-testid="queued-label"
        class="inline-flex items-center text-xs"
        :class="sending ? 'gap-1.5 font-medium text-fg-primary whitespace-nowrap' : 'gap-1 text-fg-muted'"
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
    </div>
  </div>
</template>
