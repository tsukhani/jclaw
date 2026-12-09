<script setup lang="ts">
// M1-74: the outline's body in the frame's 48 px slim column (M1-65), which the frame shows when the rail docked first
// and the full outline will not fit beside it. One mark per topic and one for Latest on the spine (JF-691), each a tree
// item named by its heading and rows and previewed on hover and focus; ↑/↓, Home and End move, Enter or a click jumps as
// its heading does, and → opens the full outline as an overlay, as the frame's Expand does.
import { computed, inject, nextTick, ref, watch } from 'vue'
import { ArrowDownIcon, ArrowUpIcon } from '@heroicons/vue/24/outline'
import { TooltipContent, TooltipPortal, TooltipRoot, TooltipTrigger } from 'reka-ui'
import ChatOutlineLatestNode from '~/components/chat/outline/ChatOutlineLatestNode.vue'
import ChatShellTip from '~/components/chat/shell/ChatShellTip.vue'
import { CHAT_SHELL } from '~/composables/useChatShell'
import type { ConversationOutline } from '~/types/api'
import { LATEST_KEY, currentGroupKey, hasRows, outlineGroups, type OutlineGroup } from '~/utils/outline-groups'

const props = withDefaults(defineProps<{
  outline: ConversationOutline | null
  /** The prompt in view, from the transcript's scroll-spy. */
  currentId?: number | null
  /** The key of the group the row in view sits in. */
  currentGroup?: string | null
  running?: boolean
}>(), { currentId: null, currentGroup: null, running: false })
const emit = defineEmits<{ heading: [key: string], start: [], end: [] }>()
const shell = inject(CHAT_SHELL, null)

const rows = computed(() => props.outline?.rows ?? 0)
const marks = computed(() => outlineGroups(props.outline, props.running))
const current = computed(() => currentGroupKey(marks.value, props.currentGroup, props.currentId))
const markId = (key: string) => `chat-ol-slim-${key}`
const label = (m: OutlineGroup) => [m.heading, hasRows(m) ? `rows ${m.from} to ${m.to}` : '',
  m.key === LATEST_KEY && props.running ? 'reply in progress' : ''].filter(Boolean).join(', ')
const count = (n: number) => `${n} ${n === 1 ? 'prompt' : 'prompts'}`
// Before the outline loads, Latest's mark holds the tree's place with nothing to count.
const detail = (m: OutlineGroup) => [hasRows(m) ? `Rows ${m.from}–${m.to}` : '', props.outline ? count(m.prompts.length) : '']
  .filter(Boolean).join(' · ')

// One tab stop, on the mark in view until the reader moves it.
const active = ref<string | null>(null)
const tabKey = computed(() => {
  const list = marks.value
  if (active.value && list.some(m => m.key === active.value)) return active.value
  return list.find(m => m.key === current.value)?.key ?? list[0]?.key ?? LATEST_KEY
})
const focused = ref<string | null>(null)
watch(current, () => {
  if (!focused.value) active.value = null
})
// A mark whose group goes takes its focus out of the document with it, as Latest's does when a summary moves its last
// prompts under a new topic and no reply runs. The focus goes to the mark of the group those prompts moved under, else
// the last mark, as the full tree's does.
let lost: { key: string, prompts: number[] } | null = null
watch(marks, (_, before) => {
  const key = focused.value
  const held = key != null && document.activeElement === document.getElementById(markId(key))
  lost = held ? { key, prompts: before?.find(m => m.key === key)?.prompts.map(p => p.id) ?? [] } : null
}, { flush: 'pre' })
watch(marks, (list) => {
  const was = lost
  lost = null
  if (!was || (document.activeElement && document.activeElement !== document.body)) return
  const to = list.find(m => m.key === was.key) ?? list.find(m => m.prompts.some(p => was.prompts.includes(p.id))) ?? list.at(-1)
  if (to) move(list.indexOf(to))
}, { flush: 'post' })

// reka opens a mark's preview on hover and keyboard focus, keeps it while the pointer crosses onto it, and closes it on
// blur, a press and Escape. One shows at a time. Keyboard focus is focus the browser marks :focus-visible: the overlay →
// opened gives its mark focus back after a pointer close too.
const tipFor = ref<string | null>(null)
function onTip(key: string, open: boolean) {
  if (open) tipFor.value = key
  else if (tipFor.value === key) tipFor.value = null
}

function move(to: number) {
  const list = marks.value
  const m = list[Math.min(list.length - 1, Math.max(0, to))]
  if (!m) return
  active.value = m.key
  void nextTick(() => document.getElementById(markId(m.key))?.focus())
}

function onKey(e: KeyboardEvent) {
  if (e.altKey || e.ctrlKey || e.metaKey || e.shiftKey) return
  const i = marks.value.findIndex(m => m.key === tabKey.value)
  if (e.key === 'ArrowDown') move(i + 1)
  else if (e.key === 'ArrowUp') move(i - 1)
  else if (e.key === 'Home') move(0)
  else if (e.key === 'End') move(marks.value.length - 1)
  else if (e.key === 'Enter' || e.key === ' ') emit('heading', tabKey.value)
  else if (e.key === 'ArrowRight') shell?.expandSlim(markId(tabKey.value))
  else if (e.key === 'Escape' && tipFor.value) {
    tipFor.value = null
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
      <!-- eslint-disable-next-line vuejs-accessibility/interactive-supports-focus -- APG: the items take focus, not the tree -->
      <ul
        role="tree"
        aria-label="Topics"
        class="relative flex flex-col items-center gap-2 py-1"
        @keydown="onKey"
      >
        <li
          v-for="(m, i) in marks"
          :key="m.key"
          role="presentation"
        >
          <TooltipRoot
            :open="tipFor === m.key"
            :delay-duration="100"
            ignore-non-keyboard-focus
            @update:open="(open: boolean) => onTip(m.key, open)"
          >
            <TooltipTrigger as-child>
              <!-- The slim column lists no prompts, so a mark is selected while the prompt in view sits under it. -->
              <!-- eslint-disable-next-line vuejs-accessibility/click-events-have-key-events, vuejs-accessibility/interactive-supports-focus -- the tree's keydown handles the marks' keys; :tabindex roves -->
              <span
                :id="markId(m.key)"
                data-testid="chat-outline-slim-mark"
                :data-mark="m.key"
                role="treeitem"
                aria-level="1"
                :aria-posinset="i + 1"
                :aria-setsize="marks.length"
                :aria-selected="current === m.key"
                :aria-current="current === m.key ? 'location' : undefined"
                :aria-label="label(m)"
                :tabindex="tabKey === m.key ? 0 : -1"
                :class="[MARK, current === m.key ? 'bg-emerald-500/10 dark:bg-emerald-500/[0.12]' : 'hover:bg-muted']"
                @focus="focused = m.key; active = m.key"
                @blur="focused = null"
                @click="active = m.key; emit('heading', m.key)"
              >
                <span
                  v-if="m.topic"
                  aria-hidden="true"
                  class="rounded-full border-2"
                  :class="current === m.key
                    ? 'w-3 h-3 bg-emerald-600 border-emerald-600 dark:bg-emerald-500 dark:border-emerald-500 ring-[3px] ring-emerald-600/25 dark:ring-emerald-500/30'
                    : 'w-2.5 h-2.5 bg-surface border-neutral-500 dark:border-neutral-400'"
                />
                <ChatOutlineLatestNode
                  v-else
                  :current="current === m.key"
                  :size="current === m.key ? 12 : 10"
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
                  {{ m.heading }}
                </p>
                <p
                  v-if="detail(m)"
                  class="text-xs tabular-nums text-fg-muted"
                >
                  {{ detail(m) }}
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
