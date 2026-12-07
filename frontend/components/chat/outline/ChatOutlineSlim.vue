<script setup lang="ts">
// M1-74: the outline's body in the frame's 48 px slim column (M1-65), which the frame shows when the rail docked first
// and the full outline will not fit beside it. One mark per group on the spine, a tree item named by its heading and
// rows and previewed on hover and focus; Enter or a click jumps as its row does, and → opens the full outline as an
// overlay, as the frame's Expand does. Until topic headings come (JF-691), Latest is the one mark.
import { computed, inject, ref } from 'vue'
import { ArrowDownIcon, ArrowUpIcon } from '@heroicons/vue/24/outline'
import { TooltipContent, TooltipPortal, TooltipRoot, TooltipTrigger } from 'reka-ui'
import ChatOutlineLatestNode from '~/components/chat/outline/ChatOutlineLatestNode.vue'
import ChatShellTip from '~/components/chat/shell/ChatShellTip.vue'
import { CHAT_SHELL } from '~/composables/useChatShell'
import type { ConversationOutline } from '~/types/api'
import { LATEST_LABEL } from '~/utils/outline-prompt'

const props = withDefaults(defineProps<{
  outline: ConversationOutline | null
  currentId?: number | null
  running?: boolean
}>(), { currentId: null, running: false })
const emit = defineEmits<{ heading: [], start: [], end: [] }>()
const shell = inject(CHAT_SHELL, null)

const MARK_ID = 'chat-ol-slim-latest'
const rows = computed(() => props.outline?.rows ?? 0)
const count = computed(() => props.outline?.prompts.length ?? 0)
const current = computed(() => props.currentId != null)
const label = computed(() => `${LATEST_LABEL}, rows 1 to ${rows.value}${props.running ? ', reply in progress' : ''}`)

// reka opens the preview on hover and keyboard focus, keeps it while the pointer crosses onto it, and closes it on
// blur, a press and Escape.
const tipOpen = ref(false)

function onKey(e: KeyboardEvent) {
  if (e.altKey || e.ctrlKey || e.metaKey || e.shiftKey) return
  if (e.key === 'Enter' || e.key === ' ') emit('heading')
  else if (e.key === 'ArrowRight') shell?.expandSlim(MARK_ID)
  else if (e.key === 'Escape' && tipOpen.value) {
    tipOpen.value = false
    e.stopPropagation()
  }
  else return
  e.preventDefault()
}
// Tailwind v4's outline-none sets --tw-outline-style to none, which outline-2 reads: outline-solid puts the ring back.
const MARK = 'flex w-6 h-6 items-center justify-center rounded-md cursor-pointer outline-none focus-visible:outline-solid focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-fg-strong'
const edgeButton = 'inline-flex items-center justify-center w-6 h-6 rounded-md text-fg-muted hover:text-fg-strong hover:bg-muted focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-fg-strong'
</script>

<template>
  <div
    data-testid="chat-outline-slim"
    class="flex-1 min-h-0 w-full overflow-y-auto overscroll-contain flex flex-col items-center py-2 gap-1"
  >
    <ChatShellTip
      text="Beginning, row 1"
      side="right"
      within="host"
    >
      <button
        type="button"
        data-testid="chat-outline-slim-beginning"
        aria-label="Beginning, row 1"
        :class="edgeButton"
        @click="emit('start')"
      >
        <ArrowUpIcon
          class="w-3.5 h-3.5"
          aria-hidden="true"
        />
      </button>
    </ChatShellTip>
    <div class="relative">
      <span
        aria-hidden="true"
        class="absolute left-1/2 -translate-x-1/2 top-3 bottom-3 w-px bg-neutral-300 dark:bg-neutral-700"
      />
      <!-- eslint-disable-next-line vuejs-accessibility/interactive-supports-focus -- APG: the item takes focus, not the tree -->
      <ul
        role="tree"
        aria-label="Topics"
        class="relative flex flex-col items-center gap-2 py-1"
        @keydown="onKey"
      >
        <li role="presentation">
          <TooltipRoot
            v-model:open="tipOpen"
            :delay-duration="100"
          >
            <TooltipTrigger as-child>
              <!-- The slim column lists no prompts, so its mark is selected while the prompt in view sits under it. -->
              <!-- eslint-disable-next-line vuejs-accessibility/click-events-have-key-events -- the tree's keydown handles the mark's keys -->
              <span
                :id="MARK_ID"
                data-testid="chat-outline-slim-mark"
                role="treeitem"
                aria-level="1"
                aria-posinset="1"
                aria-setsize="1"
                :aria-selected="current"
                :aria-current="current ? 'location' : undefined"
                :aria-label="label"
                tabindex="0"
                :class="[MARK, current ? 'bg-emerald-500/10 dark:bg-emerald-500/[0.12]' : 'hover:bg-muted']"
                @click="emit('heading')"
              >
                <ChatOutlineLatestNode
                  :current="current"
                  :size="current ? 12 : 10"
                />
              </span>
            </TooltipTrigger>
            <TooltipPortal>
              <TooltipContent
                data-testid="chat-outline-slim-preview"
                side="right"
                align="center"
                :side-offset="8"
                :collision-padding="8"
                :collision-boundary="shell?.host.value ?? undefined"
                sticky="always"
                class="z-50 max-w-64 rounded-md px-2.5 py-1.5 bg-muted border border-input shadow-xl"
              >
                <p class="text-[13px] leading-5 font-medium text-fg-strong">
                  {{ LATEST_LABEL }}
                </p>
                <p class="text-xs tabular-nums text-fg-muted">
                  Rows 1–{{ rows }} · {{ count }} {{ count === 1 ? 'prompt' : 'prompts' }}
                </p>
              </TooltipContent>
            </TooltipPortal>
          </TooltipRoot>
        </li>
      </ul>
    </div>
    <ChatShellTip
      :text="`End, row ${rows}`"
      side="right"
      within="host"
    >
      <button
        type="button"
        data-testid="chat-outline-slim-end"
        :aria-label="`End, row ${rows}`"
        :class="edgeButton"
        @click="emit('end')"
      >
        <ArrowDownIcon
          class="w-3.5 h-3.5"
          aria-hidden="true"
        />
      </button>
    </ChatShellTip>
  </div>
</template>
