<script setup lang="ts">
// The docked prompt that asks the operator to approve a coding run that edits JClaw's own files (JF-339, mockup M2).
// Laid out as McpElicitationForm is, the only other question that waits in the web chat: the same dock above the
// composer, the same card, the deadline on the left of the footer and the answers on the right. The task is plain text,
// so a link the model wrote in it never becomes clickable.
import { computed, nextTick, onBeforeUnmount, onMounted, ref, useId, watch } from 'vue'
import { ExclamationTriangleIcon, ShieldExclamationIcon } from '@heroicons/vue/24/outline'
import { useApiMutation } from '~/composables/useApiMutation'
import type { JclawEditRequest } from '~/types/api'
import {
  timeOfDay,
  COLLAPSE_FOLDERS_OVER,
  COLLAPSED_FOLDERS,
  folderGroups,
  hiddenOrder,
  joined,
  withSlash,
} from '~/utils/self-edit'

const props = defineProps<{
  request: JclawEditRequest
  /** How many self-edit requests the turn has raised, whatever their state; the count shows past one. */
  requestCount: number
}>()

const emit = defineEmits<{
  /** The height the dock must leave the prompt: its fixed parts and 3rem of details. */
  floor: [px: number]
  /** The prompt is answered or gone; its record says what came of it. */
  done: [id: string]
}>()

const uid = useId()
const groups = computed(() => folderGroups(props.request.writable))
const hidden = computed(() => hiddenOrder(props.request.hidden).map(withSlash))
const readOnly = computed(() => props.request.readOnly)
// What else Git ignores, about 90 paths in a developer's checkout, is one line naming only what the run may write
// (the operator's ruling of 2026-12-08).
const ignoredCount = computed(() => props.request.ignoredReadOnly)
// The sentence names the hidden folders and leaves the read-only entries, some fifteen in a source checkout, to their own row.
const exceptText = computed(() => joined(hidden.value))
const exceptTail = computed(() => {
  if (!readOnly.value.length && !ignoredCount.value) return ''
  return hidden.value.length ? ', and what it can only read' : 'what it can only read'
})
const readOnlyText = computed(() => joined(readOnly.value))
const ignoredWritableText = computed(() => joined(props.request.ignoredWritable))
const ignoredLead = computed(() => {
  const n = ignoredCount.value
  if (readOnly.value.length) {
    const others = n === 1 ? 'other path' : `${n} other paths`
    return `Nor can it change the ${others}`
  }
  const paths = n === 1 ? 'path' : `${n} paths`
  return `The run can read but not change the ${paths}`
})
const outsideText = computed(() => joined(props.request.writableOutside))
const hiddenText = computed(() => {
  const items = [
    ...hidden.value.map(text => ({ text, code: true })),
    { text: 'JClaw\'s backups', code: false },
    ...props.request.hiddenHome.map(name => ({ text: `~/${name}`, code: true })),
  ]
  return joined(items.map(i => i.text)).map(({ sep }, i) => ({ ...items[i]!, sep }))
})
const deadline = computed(() => timeOfDay(props.request.expiresAt) ?? 'its deadline')
const counted = computed(() => props.requestCount > 1)

const othersOpen = ref(false)
const othersCollapsible = computed(() => groups.value.others.length > COLLAPSE_FOLDERS_OVER)
const othersShown = computed(() => othersCollapsible.value && !othersOpen.value
  ? groups.value.others.slice(0, COLLAPSED_FOLDERS)
  : groups.value.others)

const { mutate, loading: sending, errorDetails } = useApiMutation()
const sendError = ref(false)

// aria-disabled rather than disabled while the answer posts: Chromium takes focus off a button that becomes disabled
// and leaves it on <body>, so after a failed send the operator could not press it again where they were. The button
// the keyboard holds keeps full opacity, since dimming it dimmed its focus ring under 3:1 (WCAG 1.4.11).
async function answer(action: 'approve' | 'decline') {
  if (sending.value) return
  sendError.value = false
  const sent = await mutate(`/api/subagents/jclaw-edits/${encodeURIComponent(props.request.id)}`, {
    method: 'POST',
    body: { action },
  })
  const status = errorDetails.value?.status
  // 404: answered in another tab, lapsed, or the turn stopped. 409: the conversation read outside content meanwhile.
  // Either way the request is closed, and its record says how.
  if (sent !== null || status === 404 || status === 409) {
    emit('done', props.request.id)
    return
  }
  sendError.value = true
}

// The header, the error and the footer are a floor the dock never cuts. CSS cannot state it: the card must be min-h-0
// to shrink at all, and a column flexbox's automatic minimum in Chromium is its whole content.
const DETAILS_FLOOR = 48
const head = ref<HTMLElement | null>(null)
const errorEl = ref<HTMLElement | null>(null)
const foot = ref<HTMLElement | null>(null)
const floor = ref<number | null>(null)
function measureFloor() {
  if (!head.value || !foot.value) return
  // 12: the footer's mt-3 (the header carries its own pb-3); 2: the card's borders; 8: the section's pb-2.
  const px = head.value.offsetHeight + (errorEl.value?.offsetHeight ?? 0) + foot.value.offsetHeight
    + 12 + 2 + 8 + DETAILS_FLOOR
  if (px !== floor.value) {
    floor.value = px
    emit('floor', px)
  }
}

// macOS and iOS overlay scrollbars show nothing at rest, so the fade is the cue that the region scrolls.
const details = ref<HTMLElement | null>(null)
const more = ref(false)
function measureMore() {
  const el = details.value
  more.value = !!el && el.scrollTop + el.clientHeight < el.scrollHeight - 1
}

// A prompt that has just docked ignores clicks for 500 ms, so a double-click on the answer to the request before it
// cannot answer this one. Focus is never moved onto the answers, so the keyboard needs no delay.
const armed = ref(false)
let armTimer: ReturnType<typeof setTimeout> | undefined
let observer: ResizeObserver | undefined
let errorObserved: HTMLElement | null = null
function observeError() {
  if (!observer || errorEl.value === errorObserved) return
  if (errorObserved) observer.unobserve(errorObserved)
  errorObserved = errorEl.value
  if (errorObserved) observer.observe(errorObserved)
  measureFloor()
}
onMounted(async () => {
  armTimer = setTimeout(() => {
    armed.value = true
  }, 500)
  await nextTick()
  measureFloor()
  measureMore()
  if (typeof ResizeObserver === 'undefined') return
  observer = new ResizeObserver(() => {
    measureFloor()
    measureMore()
  })
  for (const el of [head.value, foot.value, details.value]) if (el) observer.observe(el)
})
onBeforeUnmount(() => {
  clearTimeout(armTimer)
  observer?.disconnect()
})

// The error is part of the floor, so the dock grows to keep the answers in view when it shows.
watch(sendError, () => nextTick(observeError))

defineExpose({
  /** Where focus lands when the question before this one closes under it: never on an answer. */
  focusDetails: () => details.value?.focus(),
})
</script>

<template>
  <section
    data-testid="self-edit-approval"
    class="mx-auto w-full max-w-3xl px-4 pb-2 min-h-0 flex flex-col"
    :style="floor ? { minHeight: `${floor}px` } : undefined"
    :aria-labelledby="`${uid}-title`"
  >
    <div class="flex flex-col min-h-0 max-h-[30rem] rounded-lg border border-border bg-surface-elevated text-sm">
      <!-- Sticky as the footer is: where the dock still scrolls, the task stays at its top and the answers at its foot. -->
      <div
        ref="head"
        data-testid="self-edit-approval-head"
        class="sticky top-0 z-[1] shrink-0 px-3 pt-3 pb-3 rounded-t-lg bg-surface-elevated"
      >
        <div class="flex flex-wrap items-baseline gap-x-3 gap-y-0.5">
          <h2
            :id="`${uid}-title`"
            class="flex items-center gap-2 font-medium text-fg-strong"
          >
            <ShieldExclamationIcon
              class="w-4 h-4 shrink-0 self-center text-amber-600 dark:text-amber-500"
              aria-hidden="true"
            />
            <span>Approve a coding run that edits JClaw</span>
          </h2>
          <span
            v-if="counted"
            data-testid="self-edit-approval-count"
            class="text-xs font-medium text-fg-muted tabular-nums"
          >Request {{ request.ordinal }} of {{ requestCount }}</span>
        </div>
        <p
          data-testid="self-edit-approval-lead"
          class="mt-1 text-fg-primary"
        >
          <strong class="font-medium text-fg-strong">{{ request.agent }}</strong> wants to start a coding run in
          <strong
            data-testid="self-edit-approval-harness"
            class="font-medium text-fg-strong"
          >{{ request.harnessName }}</strong> that can change JClaw's own files.
        </p>
        <!--
          Two requests in one turn differ here first. The clamp is visual only, so a screen reader hears the whole task
          here, and the region's copy of it is hidden from it.
        -->
        <div class="mt-2 grid grid-cols-[2.25rem_minmax(0,1fr)] gap-2 sm:grid-cols-[6.5rem_minmax(0,1fr)] sm:gap-3">
          <p class="text-xs font-medium text-fg-muted pt-0.5">
            Task
          </p>
          <p
            data-testid="self-edit-approval-task-excerpt"
            class="line-clamp-2 break-words text-fg-strong"
          >
            {{ request.task }}
          </p>
        </div>
      </div>

      <!--
        A tab stop because the keyboard has to reach the pane to scroll it (WCAG 2.1.1).
        scroll-pb-8: Tab scrolls a control it reaches up out of the fade's 2rem, ring included (WCAG 2.4.11, technique
        C43), as SCROLL_JUMP_CLEARANCE does for the chat's jump pill.
      -->
      <section
        ref="details"
        tabindex="0"
        :aria-labelledby="`${uid}-details`"
        data-testid="self-edit-approval-details"
        class="group relative min-h-0 overflow-y-auto overscroll-contain px-3 pb-0.5 scroll-pb-8
               focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-ring"
        @scroll.passive="measureMore"
      >
        <span
          :id="`${uid}-details`"
          class="sr-only"
        >What the coding run would do</span>
        <dl class="space-y-2">
          <div class="sm:grid sm:grid-cols-[6.5rem_minmax(0,1fr)] sm:gap-3">
            <dt class="text-xs font-medium text-fg-muted sm:pt-0.5">
              Can write
            </dt>
            <dd
              data-testid="self-edit-approval-writable"
              class="mt-0.5 sm:mt-0 text-fg-primary"
            >
              <p data-testid="self-edit-approval-writable-sentence">
                Everything in <code class="font-mono text-xs text-fg-strong">{{ request.checkout }}</code><template
                  v-if="exceptText.length || exceptTail"
                >
                  except
                </template>
                <template
                  v-for="{ name, sep } in exceptText"
                  :key="name"
                >
                  <code class="font-mono text-xs text-fg-strong">{{ name }}</code>{{ sep }}
                </template>{{ exceptTail }}: {{ request.writable.length }} folders and the files directly in it.
              </p>

              <div
                v-if="groups.outside.length"
                class="mt-2"
              >
                <p
                  :id="`${uid}-outside`"
                  class="flex items-center gap-1.5 text-xs font-medium text-amber-800 dark:text-amber-300"
                >
                  <ExclamationTriangleIcon
                    class="w-3.5 h-3.5 shrink-0"
                    aria-hidden="true"
                  />
                  Used outside this run
                </p>
                <ul
                  :aria-labelledby="`${uid}-outside`"
                  data-testid="self-edit-approval-outside"
                  class="mt-1 space-y-1"
                >
                  <li
                    v-for="f in groups.outside"
                    :key="f.name"
                    class="flex flex-wrap items-baseline gap-x-2 gap-y-0.5"
                  >
                    <code
                      class="rounded border border-amber-300 bg-amber-50 px-1.5 py-0.5 font-mono text-xs text-amber-900
                             dark:border-amber-700/70 dark:bg-amber-950/40 dark:text-amber-200"
                    >{{ withSlash(f.name) }}</code>
                    <span class="text-xs text-fg-muted">{{ f.usedOutside }}</span>
                  </li>
                </ul>
              </div>

              <div
                v-if="groups.others.length"
                class="mt-2"
              >
                <p
                  :id="`${uid}-others`"
                  class="text-xs font-medium text-fg-muted"
                >
                  Other folders ({{ groups.others.length }})
                </p>
                <ul
                  :id="`${uid}-others-list`"
                  :aria-labelledby="`${uid}-others`"
                  data-testid="self-edit-approval-others"
                  class="mt-1 flex flex-wrap items-center gap-1"
                >
                  <li
                    v-for="f in othersShown"
                    :key="f.name"
                    class="rounded border border-border bg-muted px-1.5 py-0.5 font-mono text-xs text-fg-strong"
                  >
                    {{ withSlash(f.name) }}
                  </li>
                </ul>
                <button
                  v-if="othersCollapsible"
                  type="button"
                  data-testid="self-edit-approval-folders-toggle"
                  class="mt-1 inline-flex items-center min-h-6 px-0.5 text-xs text-fg-strong underline underline-offset-2
                         hover:text-fg-primary rounded
                         focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring"
                  :aria-expanded="othersOpen"
                  :aria-controls="`${uid}-others-list`"
                  @click="othersOpen = !othersOpen"
                >
                  {{ othersOpen ? 'Show fewer' : `Show all ${groups.others.length}` }}
                </button>
              </div>

              <p
                v-if="request.developer"
                data-testid="self-edit-approval-writable-outside"
                class="mt-2"
              >
                Outside it too, wherever your account can write, but the folders that stay hidden.
              </p>
              <p
                v-else-if="outsideText.length"
                data-testid="self-edit-approval-writable-outside"
                class="mt-2"
              >
                Also outside it:
                <template
                  v-for="{ name, sep } in outsideText"
                  :key="name"
                >
                  <code class="font-mono text-xs text-fg-strong">{{ name }}</code>{{ sep }}
                </template>.
              </p>
            </dd>
          </div>

          <div
            v-if="readOnly.length || ignoredCount"
            class="sm:grid sm:grid-cols-[6.5rem_minmax(0,1fr)] sm:gap-3"
          >
            <dt class="text-xs font-medium text-fg-muted sm:pt-0.5">
              Read only
            </dt>
            <dd
              v-if="readOnly.length"
              data-testid="self-edit-approval-read-only"
              class="mt-0.5 sm:mt-0 text-fg-primary"
            >
              <template
                v-for="{ name, sep } in readOnlyText"
                :key="name"
              >
                <code class="font-mono text-xs text-fg-strong">{{ name }}</code>{{ sep }}
              </template>. The run can read them but not change them.
            </dd>
            <dd
              v-if="ignoredCount"
              data-testid="self-edit-approval-ignored"
              :class="['sm:col-start-2 text-fg-primary', readOnly.length ? 'mt-1' : 'mt-0.5 sm:mt-0']"
            >
              {{ ignoredLead }} Git ignores here, except the test-result folders, which it can write:
              <template
                v-for="{ name, sep } in ignoredWritableText"
                :key="name"
              >
                <code class="font-mono text-xs text-fg-strong">{{ name }}</code>{{ sep }}
              </template>.
            </dd>
          </div>

          <div class="sm:grid sm:grid-cols-[6.5rem_minmax(0,1fr)] sm:gap-3">
            <dt class="text-xs font-medium text-fg-muted sm:pt-0.5">
              Stays hidden
            </dt>
            <dd
              data-testid="self-edit-approval-hidden"
              class="mt-0.5 sm:mt-0 text-fg-primary"
            >
              <template
                v-for="{ text: name, code, sep } in hiddenText"
                :key="name"
              >
                <code
                  v-if="code"
                  class="font-mono text-xs text-fg-strong"
                >{{ name }}</code><template v-else>
                  {{ name }}
                </template>{{ sep }}
              </template>. The run can neither read nor change them.
            </dd>
          </div>

          <!-- Hidden from a screen reader, which already heard the whole task in the header. -->
          <div
            class="sm:grid sm:grid-cols-[6.5rem_minmax(0,1fr)] sm:gap-3"
            aria-hidden="true"
          >
            <dt class="text-xs font-medium text-fg-muted sm:pt-1.5">
              Whole task
            </dt>
            <dd class="mt-0.5 sm:mt-0">
              <div
                data-testid="self-edit-approval-task"
                class="rounded border border-border bg-muted px-2 py-1.5 text-fg-strong whitespace-pre-wrap break-words"
              >
                {{ request.task }}
              </div>
            </dd>
          </div>
        </dl>

        <p class="pt-3 text-xs text-fg-muted">
          JClaw asks about every run like this, whatever Tool Approvals is set to. Your answer covers this run only.
        </p>
        <p
          v-if="request.developer"
          data-testid="self-edit-approval-developer-path"
          class="pt-1 text-xs text-fg-muted"
        >
          Unless <strong class="font-medium">acp.sandbox</strong> in Settings › Coding is Every run, this run works on
          JClaw as a developer does: it can make a worktree, run the tests and commit. Set it to Every run for a run that
          leaves its changes uncommitted for you to review.
        </p>
        <p
          v-else-if="!request.sourceCheckout"
          data-testid="self-edit-approval-developer-path"
          class="pt-1 text-xs text-fg-muted"
        >
          JClaw here is an installed bundle, not a source checkout, so a run that edits it always gets this fence. Review
          what it changed before you restart JClaw.
        </p>
        <p
          v-else
          data-testid="self-edit-approval-developer-path"
          class="pt-1 text-xs text-fg-muted"
        >
          This run leaves its changes uncommitted for you to review. For a run that works on JClaw as a developer does,
          in a worktree with its tests and commits, set <strong class="font-medium">acp.sandbox</strong> in
          Settings › Coding to anything but Every run and ask again.
        </p>

        <!--
          Hidden while the region or a control in it shows a keyboard ring: painted after them, the fade washed out the
          ring and the label under it. group-focus-visible matches the region alone, hence both variants.
        -->
        <div
          v-if="more"
          data-testid="self-edit-approval-more"
          aria-hidden="true"
          class="pointer-events-none sticky bottom-0 -mx-3 -mt-8 h-8 bg-linear-to-t from-surface-elevated to-transparent
                 group-focus-visible:hidden group-has-[:focus-visible]:hidden"
        />
      </section>

      <p
        v-if="sendError"
        ref="errorEl"
        role="alert"
        data-testid="self-edit-approval-error"
        class="shrink-0 px-3 pt-3 text-xs text-red-700 dark:text-red-300"
      >
        Your answer could not be sent. Check that JClaw is running, then try again.
      </p>

      <div
        ref="foot"
        class="sticky bottom-0 z-[1] shrink-0 mt-3 px-3 py-2 border-t border-border bg-surface-elevated rounded-b-lg
               flex flex-wrap items-center gap-2"
      >
        <span
          data-testid="self-edit-approval-deadline"
          class="mr-auto text-xs text-fg-muted"
        >If you do not answer by {{ deadline }}, the run does not start.</span>
        <!-- One flex item, so where the footer wraps both answers go to the next line together, at its right. -->
        <div class="ml-auto flex shrink-0 items-center gap-2">
          <button
            type="button"
            data-testid="self-edit-approval-decline"
            class="px-3 py-1.5 text-xs border border-border text-fg-strong hover:bg-muted transition-colors
                   aria-disabled:not-focus-visible:opacity-40 aria-disabled:cursor-not-allowed
                   focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring"
            :class="{ 'pointer-events-none': !armed }"
            :aria-disabled="sending || undefined"
            @click="answer('decline')"
          >
            Decline
          </button>
          <button
            type="button"
            data-testid="self-edit-approval-approve"
            class="px-3 py-1.5 text-xs border transition-colors aria-disabled:not-focus-visible:opacity-40 aria-disabled:cursor-not-allowed
                   bg-emerald-50 dark:bg-emerald-950/40 border-emerald-600 dark:border-emerald-500
                   text-emerald-700 dark:text-emerald-300 hover:bg-emerald-100 dark:hover:bg-emerald-900/40
                   focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring"
            :class="{ 'pointer-events-none': !armed }"
            :aria-disabled="sending || undefined"
            @click="answer('approve')"
          >
            Approve
          </button>
        </div>
      </div>
    </div>
  </section>
</template>
