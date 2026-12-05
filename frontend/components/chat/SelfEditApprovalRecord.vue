<script setup lang="ts">
// The transcript's record of a request to approve a coding run that edits JClaw's own files (JF-339), drawn as
// ChatTaskRunResult draws a task run's ending, so a reload or a later scroll still shows what was asked and what came
// of it, a request JClaw refused before asking included.
import { computed, inject, nextTick, onBeforeUnmount, onMounted, ref, useId, watch } from 'vue'
import { CommandLineIcon, ExclamationCircleIcon, NoSymbolIcon } from '@heroicons/vue/24/outline'
import type { Message } from '~/types/api'
import { recordMeta, recordView, selfEditDockKey, type RecordTone } from '~/utils/self-edit'

const props = defineProps<{
  msg: Message
  /** Drawn inside the reply row that holds its call, which already sets the width. */
  inline?: boolean
}>()

const dock = inject(selfEditDockKey, null)
const meta = computed(() => recordMeta(props.msg))
const standing = computed(() => dock?.standing(meta.value.requestId) ?? { held: false as const })

// A pending row the client holds no prompt for is drawn lapsed once its deadline passes, so the clock must tick then.
const now = ref(Date.now())
let tick: ReturnType<typeof setTimeout> | undefined
watch(() => [meta.value.state, meta.value.deadline, standing.value.held] as const, ([state, deadline, held]) => {
  clearTimeout(tick)
  const due = deadline ? Date.parse(deadline) : Number.NaN
  if (state !== 'pending' || held || !Number.isFinite(due)) return
  tick = setTimeout(() => {
    now.value = Date.now()
  }, Math.max(0, due - Date.now()) + 50)
}, { immediate: true })
onBeforeUnmount(() => clearTimeout(tick))

const view = computed(() => recordView(meta.value, standing.value, now.value))

const BADGES: Record<RecordTone, string> = {
  pending: 'bg-blue-50 text-blue-700 dark:bg-blue-900/30 dark:text-blue-300',
  approved: 'bg-emerald-50 text-emerald-700 dark:bg-emerald-900/30 dark:text-emerald-300',
  declined: 'bg-neutral-100 text-neutral-700 dark:bg-neutral-800 dark:text-neutral-300',
  lapsed: 'bg-amber-50 text-amber-800 dark:bg-amber-900/30 dark:text-amber-300',
  refused: 'bg-red-50 text-red-700 dark:bg-red-900/30 dark:text-red-300',
}

const runLink = computed(() => {
  const conversationId = dock?.conversationId()
  if (meta.value.state !== 'approved' || meta.value.runId == null || conversationId == null) return null
  return `/subagents?parentConversationId=${conversationId}&runId=${meta.value.runId}`
})

const uid = useId()
const taskEl = ref<HTMLElement | null>(null)
const taskOpen = ref(false)
// No title tooltip: a keyboard or touch user cannot reach one. The toggle shows only when two lines cut the task.
const taskClamped = ref(false)
function measureClamp() {
  const el = taskEl.value
  if (el && !taskOpen.value) taskClamped.value = el.scrollHeight > el.clientHeight + 1
}
onMounted(() => nextTick(measureClamp))
watch(() => meta.value.task, () => nextTick(measureClamp))
</script>

<template>
  <div
    :class="inline ? 'my-2' : 'flex justify-start'"
    data-testid="chat-self-edit-record"
    :data-state="meta.state"
  >
    <div
      class="w-full min-w-0 border border-neutral-200 dark:border-neutral-700 rounded-xl bg-surface-elevated
             px-3 py-2 flex flex-wrap items-start gap-x-3 gap-y-1"
      :class="{ 'max-w-[85%]': !inline }"
    >
      <NoSymbolIcon
        v-if="view.icon === 'refused'"
        class="w-4 h-4 mt-0.5 shrink-0 text-red-700 dark:text-red-400"
        aria-hidden="true"
      />
      <ExclamationCircleIcon
        v-else-if="view.icon === 'failed'"
        class="w-4 h-4 mt-0.5 shrink-0 text-red-700 dark:text-red-400"
        aria-hidden="true"
      />
      <CommandLineIcon
        v-else
        class="w-4 h-4 mt-0.5 shrink-0"
        :class="view.tone === 'lapsed' ? 'text-amber-600 dark:text-amber-400' : 'text-fg-muted'"
        aria-hidden="true"
      />
      <div class="min-w-0 flex-1 space-y-0.5">
        <p class="flex flex-wrap items-center gap-x-2 gap-y-1 text-sm text-fg-primary">
          <span class="font-medium text-fg-strong">Coding run that edits JClaw</span>
          <span
            data-testid="chat-self-edit-record-status"
            class="text-xs px-1.5 py-0.5 rounded-full font-medium"
            :class="BADGES[view.tone]"
          >{{ view.label }}</span>
        </p>
        <p
          data-testid="chat-self-edit-record-line"
          class="text-sm text-fg-primary"
        >
          {{ view.line }}
        </p>
        <p
          :id="`${uid}-task`"
          ref="taskEl"
          data-testid="chat-self-edit-record-task"
          class="text-xs text-fg-muted break-words whitespace-pre-wrap"
          :class="{ 'line-clamp-2': !taskOpen }"
        >
          {{ meta.harnessName ?? meta.harness }} · {{ meta.task }}
        </p>
        <button
          v-if="taskClamped"
          type="button"
          data-testid="chat-self-edit-record-task-toggle"
          class="inline-flex items-center min-h-6 px-0.5 -ml-0.5 text-xs text-fg-strong underline underline-offset-2
                 hover:text-fg-primary rounded
                 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring"
          :aria-expanded="taskOpen"
          :aria-controls="`${uid}-task`"
          @click="taskOpen = !taskOpen"
        >
          {{ taskOpen ? 'Show less' : 'Show the whole task' }}
        </button>
      </div>
      <NuxtLink
        v-if="runLink"
        data-testid="chat-self-edit-record-run"
        :to="runLink"
        class="inline-flex items-center min-h-6 max-sm:basis-full max-sm:pl-7 sm:self-center text-xs
               text-emerald-700 dark:text-emerald-400 hover:underline rounded
               focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring"
      >
        Open run #{{ meta.runId }}
      </NuxtLink>
    </div>
  </div>
</template>
