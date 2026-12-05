<script setup lang="ts">
// The agent's checklist as the Activity rail's first section (M1C-01 to M1C-06), on the rail's section frame: sticky
// header, remembered collapse, unseen dot. A finished list stays until it has been in view for 10 s, held while the
// pointer or focus is in it, as Background's Just ended rows do (F5).
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ListChecks } from '@lucide/vue'
import { CheckCircleIcon } from '@heroicons/vue/16/solid'
import { ChevronDownIcon } from '@heroicons/vue/24/outline'
import ChatRailSection from '~/components/chat/shell/ChatRailSection.vue'
import type { ChecklistItem } from '~/types/api'

const props = withDefaults(defineProps<{
  items: readonly ChecklistItem[]
  running: boolean
  /** Set while every step is done: when the list was first seen done. */
  finishedAt?: string | null
  /** Bumped on each change to a step or the list; lights the unseen dot while folded or scrolled away (F4). */
  changes?: number
  arrivedWhileHidden?: boolean
}>(), { finishedAt: null, changes: 0, arrivedWhileHidden: false })
const emit = defineEmits<{ leave: [] }>()

const LEAVE_AFTER_MS = 10_000
const ROW_GAP = 6
// The section's own 40 px header row, its list's 10 px of padding, and the 44 px header of the section after it, which
// the list leaves in view.
const ROOM_BESIDE_LIST = 94

const doneCount = computed(() => props.items.filter(item => item.status === 'completed').length)
const finished = computed(() => doneCount.value === props.items.length)
const count = computed(() => (finished.value ? `All ${props.items.length} done` : `${doneCount.value} of ${props.items.length} done`))
const current = computed(() => (props.running ? props.items.find(item => item.status === 'in_progress') : undefined))

function isActive(item: ChecklistItem): boolean {
  return props.running && item.status === 'in_progress'
}

function statusLabel(item: ChecklistItem): string {
  if (item.status === 'completed') return 'done'
  if (item.status === 'pending') return 'to do'
  return props.running ? 'in progress' : 'not finished'
}

const root = ref<HTMLElement | null>(null)
const list = ref<HTMLElement | null>(null)
const line = ref<HTMLElement | null>(null)
const section = ref<InstanceType<typeof ChatRailSection> | null>(null)

// A list too tall for the rail folds its done steps into one row, so the step in progress and the Queue stay in view.
// A folded step stays laid out, out of flow and hidden, so the list's full height reads the same folded or not.
const railHeight = ref(0)
const stepsHeight = ref(0)
const doneShown = ref(false)
const foldsDone = computed(() => doneCount.value >= 2 && railHeight.value > 0
  && stepsHeight.value > railHeight.value - ROOM_BESIDE_LIST)
const hidden = (item: ChecklistItem) => foldsDone.value && !doneShown.value && item.status === 'completed'
const doneToggle = ref<HTMLButtonElement | null>(null)
// A list that stops folding takes the row away; focus on it would drop to the page's body (WCAG 2.4.3), so it goes to
// the section's disclosure, the control before it.
watch(foldsDone, (folds) => {
  if (folds || !doneToggle.value || document.activeElement !== doneToggle.value) return
  void nextTick(() => root.value?.querySelector<HTMLElement>('[data-testid="chat-rail-section-checklist-toggle"]')?.focus())
})

function measure() {
  const rail = root.value?.closest<HTMLElement>('[data-testid="chat-rail"]')
  const rows = list.value?.querySelectorAll<HTMLElement>('[data-testid="chat-checklist-item"]') ?? []
  railHeight.value = rail?.clientHeight ?? 0
  let sum = 0
  for (const row of rows) sum += row.scrollHeight
  stepsHeight.value = sum + ROW_GAP * Math.max(0, rows.length - 1)
}
watch(() => props.items.map(item => `${item.content}\n${item.activeForm}`).join('\n'), () => {
  doneShown.value = false
})
watch(() => props.items, measure, { flush: 'post' })

// The 10 s start once the finished list is seen: its last line scrolled into the rail's view, or, folded, its header.
const lineInView = ref(false)
const rootInView = ref(false)
const pointerIn = ref(false)
const focusIn = ref(false)
const seen = computed(() => !!props.finishedAt && ((section.value?.isOpen ?? true) ? lineInView.value : rootInView.value))
let leaveTimer: ReturnType<typeof setTimeout> | undefined
watch([seen, pointerIn, focusIn], ([s, pointer, focus]) => {
  clearTimeout(leaveTimer)
  leaveTimer = s && !pointer && !focus ? setTimeout(() => emit('leave'), LEAVE_AFTER_MS) : undefined
})
function onFocusOut(e: FocusEvent) {
  focusIn.value = !!root.value?.contains(e.relatedTarget as Node | null)
}

let sizes: ResizeObserver | null = null
let views: IntersectionObserver | null = null
onMounted(() => {
  if (typeof ResizeObserver !== 'undefined') {
    sizes = new ResizeObserver(measure)
    const rail = root.value?.closest('[data-testid="chat-rail"]')
    if (rail) sizes.observe(rail)
    if (list.value) sizes.observe(list.value)
  }
  if (typeof IntersectionObserver !== 'undefined') {
    views = new IntersectionObserver((entries) => {
      for (const e of entries) {
        if (e.target === line.value) lineInView.value = e.isIntersecting
        else if (e.target === root.value) rootInView.value = e.isIntersecting
      }
    })
    if (root.value) views.observe(root.value)
    if (line.value) views.observe(line.value)
  }
  measure()
})
watch(line, (el, was) => {
  if (was) views?.unobserve(was)
  if (el) views?.observe(el)
  else lineInView.value = false
}, { flush: 'post' })
onBeforeUnmount(() => {
  clearTimeout(leaveTimer)
  sizes?.disconnect()
  views?.disconnect()
})
</script>

<template>
  <!-- eslint-disable-next-line vuejs-accessibility/no-static-element-interactions -->
  <div
    ref="root"
    data-testid="chat-checklist"
    @pointerenter="pointerIn = true"
    @pointerleave="pointerIn = false"
    @focusin="focusIn = true"
    @focusout="onFocusOut"
  >
    <ChatRailSection
      ref="section"
      name="checklist"
      title="Checklist"
      :icon="ListChecks"
      :count="count"
      :arrivals="changes"
      :arrived-while-hidden="arrivedWhileHidden"
    >
      <template
        v-if="current"
        #summary
      >
        <span class="block truncate text-blue-700 dark:text-blue-300">{{ current.activeForm }}</span>
      </template>
      <ul
        id="chat-checklist-items"
        ref="list"
        aria-label="Checklist steps"
        class="relative flex flex-col gap-1.5 px-3.5 pt-0.5"
      >
        <li
          v-if="foldsDone"
          class="flex"
        >
          <button
            ref="doneToggle"
            type="button"
            data-testid="chat-checklist-done-toggle"
            :aria-expanded="doneShown"
            aria-controls="chat-checklist-items"
            class="flex items-center gap-2 min-h-6 -my-0.5 -ml-1.5 px-1.5 rounded-md text-sm leading-5 text-fg-muted hover:text-fg-strong hover:bg-muted
                   focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-fg-strong"
            @click="doneShown = !doneShown"
          >
            <span
              class="flex w-4 h-5 shrink-0 items-center justify-center"
              aria-hidden="true"
            >
              <CheckCircleIcon class="w-4 h-4 text-emerald-700 dark:text-emerald-400" />
            </span>
            {{ doneCount }} done
            <ChevronDownIcon
              class="w-3.5 h-3.5 shrink-0 transition-transform motion-reduce:transition-none"
              :class="doneShown ? '' : '-rotate-90'"
              aria-hidden="true"
            />
          </button>
        </li>
        <li
          v-for="(item, i) in items"
          :key="i"
          data-testid="chat-checklist-item"
          :data-status="item.status"
          :aria-hidden="hidden(item) ? 'true' : undefined"
          class="flex items-start gap-2 text-sm leading-5"
          :class="hidden(item) ? 'absolute inset-x-3.5 top-0 h-0 overflow-hidden invisible' : ''"
        >
          <span
            class="flex w-4 h-5 shrink-0 items-center justify-center"
            aria-hidden="true"
          >
            <CheckCircleIcon
              v-if="item.status === 'completed'"
              class="w-4 h-4 text-emerald-700 dark:text-emerald-400"
            />
            <span
              v-else-if="isActive(item)"
              class="w-3.5 h-3.5 rounded-full border-2 border-current border-t-transparent text-blue-700 dark:text-blue-300
                     animate-spin motion-reduce:animate-none"
            />
            <span
              v-else
              class="w-3.5 h-3.5 rounded-full border border-current text-fg-muted"
            />
          </span>
          <span
            class="min-w-0"
            :class="{
              'text-fg-muted line-through': item.status === 'completed',
              'font-medium text-fg-strong': isActive(item),
              'text-fg-primary': item.status !== 'completed' && !isActive(item),
            }"
          >{{ isActive(item) ? item.activeForm : item.content }}</span>
          <span class="sr-only">({{ statusLabel(item) }})</span>
        </li>
      </ul>
      <p
        v-if="finished && finishedAt"
        ref="line"
        data-testid="chat-checklist-finished"
        class="mx-3.5 mt-2.5 pt-2 flex items-center gap-1.5 text-xs border-t border-neutral-200 dark:border-neutral-700/70"
      >
        <CheckCircleIcon
          class="w-3.5 h-3.5 shrink-0 text-emerald-700 dark:text-emerald-400"
          aria-hidden="true"
        />
        <span class="font-medium text-emerald-700 dark:text-emerald-400">Completed</span>
        <span class="tabular-nums text-fg-muted">· {{ finishedAt }}</span>
      </p>
    </ChatRailSection>
  </div>
</template>
