<script setup lang="ts">
// M1-21..M1-23, M1-72: the Queue section's Side subpanel (JF-233), each side conversation of the open one, newest first,
// with its state and a link that opens it in a new tab. Sides run at once, so nothing here orders or runs them.
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { TooltipProvider } from 'reka-ui'
import { ArrowTopRightOnSquareIcon, ChevronDownIcon, ExclamationTriangleIcon } from '@heroicons/vue/24/outline'
import { CheckCircleIcon, XCircleIcon } from '@heroicons/vue/16/solid'
import ChatShellTip from '~/components/chat/shell/ChatShellTip.vue'
import type { SideConversation } from '~/composables/useChatSides'
import { formatElapsed } from '~/composables/useChatBackgroundWork'
import { compactTime } from '~/utils/compact-time'
import { fullTime, isoWithOffset } from '~/utils/outline-time'
import { itemRow, metaLine, metaTrigger, subBtn, subHead } from '~/utils/queue-classes'

const props = withDefaults(defineProps<{
  sides: SideConversation[]
  /** Why the last `/side` this tab sent started nothing. */
  note?: string | null
  /** The side this tab just started, which the subpanel opens to and brings into view. */
  revealId?: number | null
  timezone?: string | null
}>(), { note: null, revealId: null, timezone: null })
const emit = defineEmits<{ revealed: [] }>()

const open = ref(true)
const list = ref<HTMLElement | null>(null)

// Only a running side's elapsed time changes by the second; the others' times change with the day.
const now = ref(Date.now())
const hasRunning = computed(() => props.sides.some(s => s.state === 'running'))
let secondTicker: ReturnType<typeof setInterval> | undefined
watch(hasRunning, (on) => {
  clearInterval(secondTicker)
  secondTicker = undefined
  if (!on) return
  now.value = Date.now()
  secondTicker = setInterval(() => {
    now.value = Date.now()
  }, 1000)
}, { immediate: true })
const today = ref(Date.now())
const minuteTicker = setInterval(() => {
  today.value = Date.now()
}, 60_000)
onBeforeUnmount(() => {
  clearInterval(secondTicker)
  clearInterval(minuteTicker)
})

const rows = computed(() => props.sides.map(side => ({
  side,
  elapsed: side.state === 'running' ? formatElapsed(now.value - Date.parse(side.at)) : '',
  at: side.state === 'running' ? '' : compactTime(side.at, today.value, props.timezone),
  full: fullTime(side.at, props.timezone),
})))

watch(() => [props.revealId, props.sides.length] as const, async ([id]) => {
  if (id == null || !props.sides.some(s => s.id === id)) return
  open.value = true
  await nextTick()
  list.value?.querySelector(`[data-side-id="${id}"]`)?.scrollIntoView({ block: 'nearest' })
  emit('revealed')
}, { immediate: true, flush: 'post' })
</script>

<template>
  <template v-if="sides.length || note">
    <div
      data-testid="queue-side-head"
      :class="subHead"
    >
      <h4 class="flex-1 min-w-0 flex">
        <button
          type="button"
          data-testid="queue-side-toggle"
          :class="subBtn"
          :aria-expanded="open"
          aria-controls="chat-rail-side-list"
          @click="open = !open"
        >
          <ChevronDownIcon
            class="w-3 h-3 shrink-0"
            :class="open ? '' : '-rotate-90'"
            aria-hidden="true"
          />
          Side
          <span class="tabular-nums normal-case tracking-normal">{{ sides.length }}</span>
        </button>
      </h4>
    </div>
    <div
      v-if="note"
      data-testid="queue-side-note"
      class="mx-3 mb-1 flex items-start gap-1.5 text-xs text-danger"
    >
      <ExclamationTriangleIcon
        class="mt-px w-3.5 h-3.5 shrink-0"
        aria-hidden="true"
      />
      <p class="flex-1 min-w-0">
        {{ note }}
      </p>
    </div>
    <div
      v-show="open"
      id="chat-rail-side-list"
      ref="list"
    >
      <TooltipProvider
        v-if="sides.length"
        :delay-duration="100"
      >
        <ol
          aria-label="Side conversations"
          class="px-2"
        >
          <!-- M1-22 -->
          <li
            v-for="{ side, elapsed, at, full } in rows"
            :key="side.id"
            :data-side-id="side.id"
            :data-testid="`queue-side-${side.id}`"
            :data-state="side.state"
            :class="[itemRow, 'hover:bg-muted/70 focus-within:bg-muted/70']"
          >
            <!-- The handle's column, which the Queued and Interrupted items share, so the three lists line up. -->
            <span class="w-6 shrink-0" />
            <span class="w-5 h-6 shrink-0 inline-flex items-center justify-center">
              <!-- border-current, as the Queue's spinner: a dark: border colour would also paint the gap's side. -->
              <span
                v-if="side.state === 'running'"
                aria-hidden="true"
                class="w-3 h-3 rounded-full border-2 border-current border-t-transparent text-blue-700 dark:text-blue-300 animate-spin motion-reduce:animate-none"
              />
              <CheckCircleIcon
                v-else-if="side.state === 'answered'"
                class="w-4 h-4 text-ok"
                aria-hidden="true"
              />
              <XCircleIcon
                v-else
                class="w-4 h-4 text-danger"
                aria-hidden="true"
              />
            </span>
            <div class="ml-1 min-w-0 flex-1">
              <!-- M1-23. A flex box, not inline: an inline link around the block clamp has empty boxes of its own, and
                   its focus ring painted around nothing. The new-tab icon follows the clamp rather than sitting in it,
                   where a title cut to two lines would cut the icon off with it. -->
              <a
                :href="`/chat?conversation=${side.id}`"
                target="_blank"
                rel="noopener"
                data-testid="queue-side-link"
                class="group/link flex items-end py-0.5 -my-0.5 text-sm leading-5 text-fg-primary hover:text-fg-strong hover:underline underline-offset-2 rounded-sm
                       focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-fg-strong"
              ><span class="min-w-0 line-clamp-2 break-words">{{ side.title }}</span><ArrowTopRightOnSquareIcon
                class="shrink-0 w-3.5 h-3.5 ml-1 mb-[3px] text-fg-muted group-hover/link:text-fg-strong"
                aria-hidden="true"
              /><span class="sr-only"> (opens in a new tab)</span></a>
              <div class="mt-0.5 flex items-start gap-1">
                <!-- The answered time is a tab stop, as the Queue's sent time is: only its tooltip gives the full time. -->
                <span
                  v-if="side.state === 'answered'"
                  data-testid="queue-side-state"
                  :class="metaLine"
                >Answered · <ChatShellTip
                  :text="`Answered ${full}`"
                  info
                ><time
                  tabindex="0"
                  :datetime="isoWithOffset(side.at)"
                  :class="[metaTrigger, 'tabular-nums']"
                >{{ at }}</time></ChatShellTip></span>
                <!-- A failure's reason wraps to two lines rather than truncating: no tooltip holds the rest, and the side
                     conversation the link opens says the whole failure (F29). -->
                <span
                  v-else
                  data-testid="queue-side-state"
                  class="min-w-0 text-xs"
                  :class="side.state === 'running' ? 'text-blue-700 dark:text-blue-300 truncate' : 'text-danger line-clamp-2'"
                >
                  <template v-if="side.state === 'running'">Running · <span
                    class="tabular-nums"
                    aria-hidden="true"
                  >{{ elapsed }}</span><span class="sr-only">since {{ full }}</span></template>
                  <template v-else>Failed · {{ side.reason }}</template>
                </span>
              </div>
            </div>
          </li>
        </ol>
      </TooltipProvider>
      <!-- M1-72: the command is the only way in, so the subpanel names it. -->
      <p
        data-testid="queue-side-hint"
        class="px-3.5 pt-1.5 text-xs text-fg-muted"
      >
        <template v-if="sides.length">
          <kbd class="font-mono text-fg-primary">/side</kbd> and a prompt starts another. Each runs beside this
          conversation; the order here is only the list’s.
        </template>
        <template v-else>
          <kbd class="font-mono text-fg-primary">/side</kbd> and a prompt starts one, which runs beside this
          conversation.
        </template>
      </p>
    </div>
  </template>
</template>
