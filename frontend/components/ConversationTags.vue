<script setup lang="ts">
import type { ConversationTagCount } from '~/types/api'
import { normalizeTag } from '~/utils/conversation-tags'

const props = withDefaults(defineProps<{
  conversationId: number
  tags: string[]
  /** Chips only when false; chips with ×, an input and suggestions when true. */
  editing?: boolean
  autofocus?: boolean
  /** Outside editing, each chip is a button asking the page to filter by its tag. */
  filterable?: boolean
}>(), { editing: false, autofocus: false, filterable: false })

const emit = defineEmits<{
  /** The tags as the server stored them after a save. */
  'update:tags': [tags: string[]]
  /** Escape on an empty input: the list closes its row's editor. */
  'done': []
  /** A filterable chip was clicked. */
  'filter': [tag: string]
}>()

const MAX_SUGGESTIONS = 8

const draft = ref('')
const inUse = ref<string[]>([])
const rejected = ref<string | null>(null)
const input = ref<HTMLInputElement | null>(null)
const { mutate, loading, errorDetails } = useApiMutation()

async function loadInUse() {
  try {
    const rows = await $fetch<ConversationTagCount[]>('/api/conversations/tags')
    inUse.value = (rows ?? []).map(r => r.tag)
  }
  catch {
    // Suggestions only save typing: without them a tag is still typed in full.
    inUse.value = []
  }
}

watch(() => props.editing, (on) => {
  if (!on) return
  void loadInUse()
  if (props.autofocus) void nextTick(() => input.value?.focus())
}, { immediate: true })

const suggestions = computed(() => {
  const prefix = normalizeTag(draft.value)
  if (!prefix) return []
  return inUse.value.filter(t => t.startsWith(prefix) && !props.tags.includes(t)).slice(0, MAX_SUGGESTIONS)
})

// Adds and removes name only the tags they change: a whole set built from the tags this page loaded would delete any
// an agent added since.
async function save(method: 'POST' | 'DELETE', tags: string[]): Promise<boolean> {
  rejected.value = null
  const res = await mutate<{ tags: string[] }>(`/api/conversations/${props.conversationId}/tags`, {
    method,
    body: { tags },
  })
  if (res === null) {
    rejected.value = errorDetails.value?.message ?? 'Could not save the tags.'
    return false
  }
  emit('update:tags', res.tags)
  return true
}

async function add(raw: string) {
  if (loading.value) return
  // A pasted "a, b" is two tags: the server refuses a tag holding a comma.
  const fresh = [...new Set(raw.split(',').map(normalizeTag))].filter(t => t && !props.tags.includes(t))
  if (!fresh.length) {
    draft.value = ''
    return
  }
  if (await save('POST', fresh)) draft.value = ''
}

function remove(tag: string) {
  if (loading.value) return
  void save('DELETE', [tag])
}

function onKeydown(e: KeyboardEvent) {
  if (e.key === 'Enter' || e.key === ',') {
    e.preventDefault()
    void add(draft.value)
  }
  else if (e.key === 'Escape') {
    e.preventDefault()
    if (draft.value) draft.value = ''
    else emit('done')
  }
}
</script>

<template>
  <!-- A click anywhere in the editor stays here: on the list, the row under it opens the conversation in Chat. -->
  <!-- eslint-disable-next-line vuejs-accessibility/no-static-element-interactions, vuejs-accessibility/click-events-have-key-events -- stops propagation only; the controls inside carry their own keys -->
  <div
    class="flex flex-col gap-1"
    data-testid="conversation-tags"
    @click.stop
  >
    <ul
      v-if="tags.length || editing"
      class="flex flex-wrap items-center gap-1"
      aria-label="Tags"
    >
      <li
        v-for="tag in tags"
        :key="tag"
        class="inline-flex items-center gap-1 px-1.5 py-0.5 bg-muted text-xs text-fg-primary rounded-sm"
        data-testid="tag-chip"
      >
        <button
          v-if="filterable && !editing"
          type="button"
          class="hover:underline hover:text-fg-strong"
          :aria-label="`Filter by tag ${tag}`"
          :title="`Filter by tag ${tag}`"
          @click="emit('filter', tag)"
        >
          {{ tag }}
        </button>
        <span v-else>{{ tag }}</span>
        <!-- 24×24 target (WCAG 2.5.8). The negative margins keep the glyph's own footprint in the chip, and the
             right one stops at the chip's 6px padding so the target never reaches the next chip. -->
        <button
          v-if="editing"
          type="button"
          class="inline-flex items-center min-w-6 min-h-6 -my-1 -ml-2.5 -mr-1.5 pl-2.5 pr-1.5 text-fg-muted hover:text-fg-strong"
          :aria-label="`Remove tag ${tag}`"
          :disabled="loading"
          @click="remove(tag)"
        >
          ×
        </button>
      </li>
      <li v-if="editing">
        <input
          ref="input"
          v-model="draft"
          type="text"
          name="conversation-tag"
          aria-label="Add a tag"
          placeholder="Add tag…"
          class="w-28 bg-transparent border-b border-border px-0.5 text-xs text-fg-strong placeholder-fg-muted focus:outline-hidden focus:border-ring"
          @keydown="onKeydown"
        >
      </li>
    </ul>
    <ul
      v-if="editing && suggestions.length"
      class="flex flex-wrap gap-1"
      aria-label="Suggested tags"
    >
      <li
        v-for="suggestion in suggestions"
        :key="suggestion"
      >
        <button
          type="button"
          class="px-1.5 py-0.5 border border-dashed border-border text-xs text-fg-muted hover:text-fg-strong rounded-sm"
          :aria-label="`Add tag ${suggestion}`"
          @click="add(suggestion)"
        >
          {{ suggestion }}
        </button>
      </li>
    </ul>
    <p
      v-if="rejected"
      role="alert"
      class="text-xs text-danger"
      data-testid="tag-error"
    >
      {{ rejected }}
    </p>
  </div>
</template>
