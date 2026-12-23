<script setup lang="ts">
// A form an MCP server asked the operator to fill in mid-call. The server's text is shown as plain text, so a link
// in it never becomes clickable.
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, useId, watch } from 'vue'
import { ChatBubbleLeftEllipsisIcon } from '@heroicons/vue/24/outline'
import { useApiMutation } from '~/composables/useApiMutation'
import type { McpElicitation } from '~/types/api'
import {
  answerContent,
  formFields,
  initialValues,
  validate,
  type McpFieldValue,
  type McpFormField,
} from '~/utils/mcp-elicitation'

const props = defineProps<{ elicitation: McpElicitation }>()
const emit = defineEmits<{
  /** The height the dock must leave the form: heading, two lines of message, first field and answers (D21). */
  floor: [px: number]
  /**
   * The scroll padding the dock needs at its foot while it scrolls, so a control Tab reaches stops above the sticky
   * footer with its ring whole (WCAG 2.4.11, technique C43).
   */
  clearance: [px: number]
  done: [id: string]
}>()

const fields = computed(() => formFields(props.elicitation))
const initial = initialValues(fields.value)
const values = reactive<Record<string, McpFieldValue>>(initialValues(fields.value))
// Set after mount, so a screen reader hears the polite status change without focus moving.
const announcement = ref('')
onMounted(() => {
  announcement.value = `MCP server ${props.elicitation.server} is asking a question.`
})
const problems = ref<Record<string, string>>({})
// A problem goes once its field changes, since it described the old value; Submit checks again.
watch(() => fields.value.map(f => JSON.stringify(values[f.key] ?? null)), (now, before) => {
  const changed = new Set(fields.value.filter((_, i) => now[i] !== before[i]).map(f => f.key))
  // Left alone otherwise: a new object would remeasure the floor, a forced layout, on every keystroke.
  if (!Object.keys(problems.value).some(key => changed.has(key))) return
  problems.value = Object.fromEntries(Object.entries(problems.value).filter(([key]) => !changed.has(key)))
})
const formError = ref<string | null>(null)
const { mutate, loading, errorDetails } = useApiMutation()
const uid = useId()

const deadline = computed(() => {
  const d = new Date(props.elicitation.expiresAt)
  return Number.isNaN(d.getTime()) ? null : d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })
})

// By position: a field's key is the server's text, and a space in it would split aria-describedby.
const ids = computed(() => new Map(fields.value.map((f, i) => [f.key, `${uid}-f${i}`])))
const inputId = (f: McpFormField) => ids.value.get(f.key) ?? `${uid}-f`
function describedBy(f: McpFormField): string | undefined {
  const ids = [f.description ? `${inputId(f)}-help` : null, problems.value[f.key] ? `${inputId(f)}-problem` : null]
  return ids.filter(Boolean).join(' ') || undefined
}

// Waits for the render that shows a problem or the error, then for the section's min-height to count it: until then the
// section is squeezed, the fields region clips the new line, and a scroll would go to that region instead of the dock.
async function settle() {
  await nextTick()
  remeasure()
  await nextTick()
}

// The sticky footer keeps Submit in view over the field it refuses, and a problem line is no live region: focus goes to
// the first field with a problem, and the dock's scroll-padding-bottom keeps the line clear of the footer. A field's
// aria-describedby reads the problem out; a list of choices links it from its fieldset, not from its first box, so it
// is heard only where the screen reader reads a group's description as focus enters the group.
async function showProblem() {
  await settle()
  const box = fieldsEl.value?.children[fields.value.findIndex(f => problems.value[f.key])]
  box?.querySelector<HTMLElement>('input, select, textarea')?.focus()
  box?.querySelector('[data-testid="mcp-elicitation-problem"]')?.scrollIntoView({ block: 'nearest' })
}

async function send(action: 'accept' | 'decline' | 'cancel') {
  formError.value = null
  if (action === 'accept') {
    problems.value = validate(fields.value, values)
    if (Object.keys(problems.value).length) {
      await showProblem()
      return
    }
  }
  const body = action === 'accept' ? { action, content: answerContent(fields.value, values, initial) } : { action }
  const sent = await mutate(`/api/mcp-servers/elicitations/${encodeURIComponent(props.elicitation.id)}`, {
    method: 'POST',
    body,
  })
  if (sent !== null) {
    emit('done', props.elicitation.id)
    return
  }
  const failure = errorDetails.value
  // Answered elsewhere, timed out or the turn stopped: the form is gone either way.
  if (failure?.status === 404) {
    emit('done', props.elicitation.id)
    return
  }
  if (failure?.field && fields.value.some(f => f.key === failure.field)) {
    problems.value = { [failure.field]: failure.message }
    await showProblem()
    return
  }
  formError.value = failure?.message ?? 'The answer could not be sent.'
  // An alert, so it is heard where focus is; it sits above the footer, under it where the dock scrolls.
  await settle()
  errorEl.value?.scrollIntoView({ block: 'nearest' })
}

// As SelfEditApprovalPrompt's floor: CSS cannot state it, since the card must be min-h-0 to shrink at all, and a column
// flexbox's automatic minimum in Chromium is its whole content. A later field scrolls in the fields region.
const head = ref<HTMLElement | null>(null)
const messageEl = ref<HTMLElement | null>(null)
const fieldsEl = ref<HTMLElement | null>(null)
const errorEl = ref<HTMLElement | null>(null)
const foot = ref<HTMLElement | null>(null)
const heading = ref<HTMLElement | null>(null)
// The section's min-height counts the whole heading, which cannot shrink: a lower section would let it run over the
// fields.
const minimum = ref<number | null>(null)
let floor: number | null = null
let clearance: number | null = null
// max-h-80: the fields region scrolls a taller first field, so no more of it can show.
const FIELDS_MAX = 320
// Two lines of text-sm. The server's message has no length limit, and the dock scrolls the rest of it away with the
// heading, so a long one cannot hide the message box on a desktop.
const MESSAGE_FLOOR = 40
// The fields region's pb-1 keeps a focused field's ring inside its clip, so what follows it gives those 4 px back.
const footGap = computed(() => (fields.value.length && !formError.value ? 8 : 12))
const firstField = () => (fieldsEl.value?.firstElementChild ?? null) as HTMLElement | null
function measureFloor() {
  if (!head.value || !foot.value) return
  const field = firstField()
  const error = errorEl.value?.offsetHeight ?? 0
  // 16: the fields region's pt-3 and pb-1; then the footer's margin; 2: the card's borders; 8: the section's pb-2.
  const least = head.value.offsetHeight + (field ? Math.min(16 + field.offsetHeight, FIELDS_MAX) : 0) + error
    + foot.value.offsetHeight + footGap.value + 2 + 8
  const message = messageEl.value?.offsetHeight ?? 0
  const px = least - message + Math.min(message, MESSAGE_FLOOR)
  minimum.value = least
  if (px !== floor) {
    floor = px
    emit('floor', px)
  }
  // 8: the ring's 2 px offset and 2 px width, and 4 px clear of the footer's top border.
  const pad = foot.value.offsetHeight + 8
  if (pad !== clearance) {
    clearance = pad
    emit('clearance', pad)
  }
}

let observer: ResizeObserver | undefined
let errorObserved: HTMLElement | null = null
function remeasure() {
  if (observer && errorEl.value !== errorObserved) {
    if (errorObserved) observer.unobserve(errorObserved)
    errorObserved = errorEl.value
    if (errorObserved) observer.observe(errorObserved)
  }
  measureFloor()
}
onMounted(() => {
  measureFloor()
  if (typeof ResizeObserver === 'undefined') return
  observer = new ResizeObserver(measureFloor)
  for (const el of [head.value, firstField(), foot.value]) if (el) observer.observe(el)
})
onBeforeUnmount(() => observer?.disconnect())
// The error and a problem under the first field are part of the floor, so the dock grows to keep the answers in view.
watch([formError, problems], () => nextTick(remeasure))

defineExpose({
  /**
   * Where focus lands when short mode hides the message box under it: the heading, since in a field the keys the
   * operator goes on typing would fill it, and Enter would submit it.
   */
  focusHeading: () => heading.value?.focus(),
})

const inputClass = 'w-full px-2 py-1 bg-muted border border-input text-sm text-fg-strong '
  + 'focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring'
</script>

<template>
  <section
    data-testid="mcp-elicitation"
    class="mx-auto w-full max-w-3xl px-4 pb-2 min-h-0 flex flex-col"
    :style="minimum ? { minHeight: `${minimum}px` } : undefined"
    :aria-labelledby="`${uid}-title`"
  >
    <p
      role="status"
      class="sr-only"
      data-testid="mcp-elicitation-status"
    >
      {{ announcement }}
    </p>
    <form
      class="flex flex-col min-h-0 rounded-lg border border-border bg-surface-elevated text-sm"
      novalidate
      @submit.prevent="send('accept')"
    >
      <div
        ref="head"
        data-testid="mcp-elicitation-head"
        class="shrink-0 px-3 pt-3 space-y-1"
      >
        <h2
          :id="`${uid}-title`"
          ref="heading"
          tabindex="-1"
          class="flex items-center gap-2 font-medium text-fg-strong rounded-sm
                 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring"
        >
          <ChatBubbleLeftEllipsisIcon
            class="w-4 h-4 shrink-0 text-sky-500"
            aria-hidden="true"
          />
          <span>Question from <span data-testid="mcp-elicitation-server">{{ elicitation.server }}</span></span>
        </h2>
        <p
          v-if="elicitation.message"
          ref="messageEl"
          data-testid="mcp-elicitation-message"
          class="text-fg-strong whitespace-pre-wrap break-words"
        >
          {{ elicitation.message }}
        </p>
      </div>

      <div
        v-if="fields.length"
        ref="fieldsEl"
        class="min-h-0 px-3 pt-3 pb-1 space-y-3 max-h-80 overflow-y-auto overscroll-contain"
      >
        <div
          v-for="f in fields"
          :key="f.key"
          :data-testid="`mcp-elicitation-field-${f.key}`"
        >
          <label
            v-if="f.kind === 'boolean'"
            :for="inputId(f)"
            class="flex items-center gap-2 text-fg-strong"
          >
            <input
              :id="inputId(f)"
              v-model="values[f.key]"
              type="checkbox"
              :aria-describedby="describedBy(f)"
            >
            {{ f.label }}
          </label>

          <fieldset
            v-else-if="f.kind === 'choices'"
            class="min-w-0"
            :aria-describedby="describedBy(f)"
            :aria-invalid="problems[f.key] ? true : undefined"
          >
            <legend class="text-xs font-medium text-fg-strong mb-1">
              {{ f.label }}<span
                v-if="f.required"
                aria-hidden="true"
              > *</span>
            </legend>
            <label
              v-for="(o, i) in f.options"
              :key="o.value"
              :for="`${inputId(f)}-${i}`"
              class="flex items-center gap-2 text-fg-strong"
            >
              <input
                :id="`${inputId(f)}-${i}`"
                v-model="values[f.key]"
                type="checkbox"
                :value="o.value"
              >
              {{ o.label }}
            </label>
          </fieldset>

          <label
            v-else
            :for="inputId(f)"
            class="block"
          >
            <span class="block text-xs font-medium text-fg-strong mb-1">
              {{ f.label }}<span
                v-if="f.required"
                aria-hidden="true"
              > *</span>
            </span>
            <select
              v-if="f.kind === 'choice'"
              :id="inputId(f)"
              v-model="values[f.key]"
              :class="inputClass"
              :required="f.required"
              :aria-invalid="problems[f.key] ? true : undefined"
              :aria-describedby="describedBy(f)"
            >
              <option value="">
                {{ f.required ? 'Choose…' : 'None' }}
              </option>
              <option
                v-for="o in f.options"
                :key="o.value"
                :value="o.value"
              >
                {{ o.label }}
              </option>
            </select>
            <input
              v-else-if="f.kind === 'number' || f.kind === 'integer'"
              :id="inputId(f)"
              v-model="values[f.key]"
              type="number"
              :step="f.kind === 'integer' ? 1 : 'any'"
              :min="f.schema.minimum"
              :max="f.schema.maximum"
              :class="inputClass"
              :required="f.required"
              :aria-invalid="problems[f.key] ? true : undefined"
              :aria-describedby="describedBy(f)"
            >
            <input
              v-else
              :id="inputId(f)"
              v-model="values[f.key]"
              :type="f.inputType"
              :step="f.inputType === 'datetime-local' ? 1 : undefined"
              :class="inputClass"
              :required="f.required"
              :aria-invalid="problems[f.key] ? true : undefined"
              :aria-describedby="describedBy(f)"
            >
          </label>

          <p
            v-if="f.description"
            :id="`${inputId(f)}-help`"
            class="mt-1 text-xs text-fg-muted"
          >
            {{ f.description }}
          </p>
          <p
            v-if="problems[f.key]"
            :id="`${inputId(f)}-problem`"
            data-testid="mcp-elicitation-problem"
            class="mt-1 text-xs text-red-700 dark:text-red-300"
          >
            {{ problems[f.key] }}
          </p>
        </div>
      </div>

      <p
        v-if="formError"
        ref="errorEl"
        role="alert"
        data-testid="mcp-elicitation-error"
        class="shrink-0 px-3 text-xs text-red-700 dark:text-red-300"
        :class="fields.length ? 'pt-2' : 'pt-3'"
      >
        {{ formError }}
      </p>

      <!--
        Sticky where the dock still scrolls, so the answers stay at its foot. The heading is not: a long message would
        then cover the fields between them.
      -->
      <div
        ref="foot"
        data-testid="mcp-elicitation-foot"
        class="sticky bottom-0 z-[1] shrink-0 px-3 py-2 border-t border-border rounded-b-lg bg-surface-elevated
               flex flex-wrap items-center gap-2"
        :class="footGap === 8 ? 'mt-2' : 'mt-3'"
      >
        <span
          v-if="deadline"
          class="mr-auto text-xs text-fg-muted"
        >If you do not answer by {{ deadline }}, the request is cancelled.</span>
        <!-- One group, so a footer too narrow for one row puts all three under the deadline. -->
        <div
          data-testid="mcp-elicitation-answers"
          class="flex items-center gap-2"
        >
          <button
            type="button"
            data-testid="mcp-elicitation-cancel"
            class="px-3 py-1.5 text-xs text-fg-muted hover:text-fg-strong transition-colors disabled:opacity-40"
            :disabled="loading"
            @click="send('cancel')"
          >
            Cancel
          </button>
          <button
            type="button"
            data-testid="mcp-elicitation-decline"
            class="px-3 py-1.5 text-xs border border-border text-fg-strong hover:bg-muted transition-colors disabled:opacity-40"
            :disabled="loading"
            @click="send('decline')"
          >
            Decline
          </button>
          <button
            type="submit"
            data-testid="mcp-elicitation-submit"
            class="px-3 py-1.5 text-xs border transition-colors disabled:opacity-40 bg-emerald-50 dark:bg-emerald-950/40
                   border-emerald-200 dark:border-emerald-900/60 text-emerald-700 dark:text-emerald-300
                   hover:bg-emerald-100 dark:hover:bg-emerald-900/40"
            :disabled="loading"
          >
            Submit
          </button>
        </div>
      </div>
    </form>
  </section>
</template>
