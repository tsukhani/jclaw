<script setup lang="ts">
import {
  ArrowDownTrayIcon,
  BookmarkIcon,
} from '@heroicons/vue/24/outline'

export interface Filter {
  key: string
  value: string
}

export interface SavedView {
  name: string
  filters: Filter[]
}

export interface ValueSuggestion {
  value: string
  /** Shown beside the value; how many rows carry it. */
  count?: number
}

const props = withDefaults(defineProps<{
  /** Unique key for localStorage saved views (e.g., 'conversations', 'logs') */
  storageKey: string
  /** Placeholder text for the query input */
  placeholder?: string
  /** The keys this page filters by; text typed without a `key:` binds to the first. */
  filterKeys?: string[]
  /**
   * Keys that may appear more than once, each repeat adding a filter where another key's replaces it. A value equal
   * to one already there, ignoring case and spacing, is not added twice.
   */
  repeatableKeys?: string[]
  /** Values to offer once `key:` is typed, in the order given, keyed by filter key. */
  valueSuggestions?: Record<string, ValueSuggestion[]>
  /** The id of text on the page that describes the query input. */
  describedBy?: string
}>(), {
  placeholder: 'Filter... (e.g., agent:main channel:web)',
  filterKeys: () => [],
  repeatableKeys: () => [],
  valueSuggestions: () => ({}),
  describedBy: undefined,
})

const emit = defineEmits<{
  (e: 'update:filters', filters: Filter[]): void
  (e: 'export'): void
}>()

// ── Filter state ────────────────────────────────────────────────────────────
const filters = ref<Filter[]>([])
const queryInput = ref('')
const showSavedViews = ref(false)
const saveName = ref('')
const showSaveInput = ref(false)

// ── Parse query syntax ──────────────────────────────────────────────────────
function stripQuotes(s: string): string {
  return s.length >= 2 && s.startsWith('"') && s.endsWith('"') ? s.slice(1, -1) : s
}

function parseQuery(query: string): Filter[] {
  if (!query.trim()) return []
  // Tokenize on whitespace, but keep double-quoted spans intact so a value can
  // contain spaces — e.g. transcript:"send the invoice" stays one token and
  // reaches the backend FTS verbatim (multi-word, AND/OR/NOT, prefix*). Each
  // token is an optional `key:` prefix plus a quoted span or a bare run; the
  // surrounding quotes are stripped from the stored value.
  const tokens = query.trim().match(/(?:[^\s:"]+:)?(?:"[^"]*"|[^\s"]+)/g) ?? []
  // Bare tokens (no `key:` prefix) bind to the page's primary filter — the
  // first declared key, conventionally `q` (free-text search) — so typing plain
  // text searches, rather than silently binding an unsupported `name:` filter.
  // Falls back to `name` only when a page declares no keys at all. They make one
  // filter between them: as one each, the last would replace the others (JF-1677).
  const defaultKey = props.filterKeys[0] ?? 'name'
  const parsed: Filter[] = []
  let bare: Filter | undefined
  for (const token of tokens) {
    const colonIdx = token.indexOf(':')
    const quoteIdx = token.indexOf('"')
    // key:value only when the colon precedes any quote, so a colon inside a
    // quoted value (or a bare quoted phrase) stays part of the value.
    if (colonIdx > 0 && (quoteIdx === -1 || colonIdx < quoteIdx)) {
      parsed.push({ key: token.slice(0, colonIdx), value: stripQuotes(token.slice(colonIdx + 1)) })
    }
    else if (bare) {
      bare.value += ` ${stripQuotes(token)}`
    }
    else {
      bare = { key: defaultKey, value: stripQuotes(token) }
      parsed.push(bare)
    }
  }
  return parsed.filter(f => f.value.trim())
}

function sameValue(a: string, b: string): boolean {
  const norm = (s: string) => s.trim().replace(/\s+/g, ' ').toLowerCase()
  return norm(a) === norm(b)
}

/** Merges `f` into `into`; false when it was already there and nothing changed. */
function mergeFilter(into: Filter[], f: Filter): boolean {
  if (props.repeatableKeys.includes(f.key)) {
    if (into.some(m => m.key === f.key && sameValue(m.value, f.value))) return false
    into.push(f)
    return true
  }
  const existing = into.findIndex(m => m.key === f.key)
  if (existing >= 0) into[existing] = f
  else into.push(f)
  return true
}

function commitQuery(picked?: Filter) {
  const parsed = parseQuery(queryInput.value)
  if (picked) parsed.push(picked)
  if (!parsed.length) return
  const merged = [...filters.value]
  for (const f of parsed) mergeFilter(merged, f)
  filters.value = merged
  queryInput.value = ''
  emit('update:filters', filters.value)
}

/** Adds a filter from outside the bar, as a click on a value elsewhere on the page does. */
function addFilter(key: string, value: string) {
  if (!value.trim()) return
  const merged = [...filters.value]
  if (!mergeFilter(merged, { key, value })) return
  filters.value = merged
  emit('update:filters', filters.value)
}

function removeFilter(index: number) {
  filters.value = filters.value.filter((_, i) => i !== index)
  emit('update:filters', filters.value)
  // The chip unmounts with its token, taking the focused control with it (JCLAW-1212).
  focusQuery()
}

function clearAll() {
  filters.value = []
  queryInput.value = ''
  emit('update:filters', filters.value)
  // Clear renders only while a filter exists, so it unmounts itself here (JCLAW-1212).
  focusQuery()
}

// Lets a page that also sets a key from outside the bar drop its token, so the two never disagree.
function removeKey(key: string) {
  if (!filters.value.some(f => f.key === key)) return
  filters.value = filters.value.filter(f => f.key !== key)
  emit('update:filters', filters.value)
}

const queryInputEl = ref<HTMLInputElement | null>(null)

// A page whose own control unmounts when a filter changes has nowhere to put focus (JCLAW-1210).
function focusQuery() {
  queryInputEl.value?.focus()
}

defineExpose({ removeKey, focusQuery, addFilter })

// ── Value suggestions ───────────────────────────────────────────────────────
const MAX_SUGGESTIONS = 8
// The `key:` token being typed at the end of the input, its value bare or after an opening quote not yet closed.
const TRAILING_KEY_VALUE = /(?:^|\s)([^\s:"]+):(?:"([^"]*)|([^\s"]*))$/

const offersSuggestions = computed(() => Object.keys(props.valueSuggestions).length > 0)
const listboxId = useId()
const inputFocused = ref(false)
const suggestionsDismissed = ref(false)
const activeSuggestion = ref(-1)

const trailingToken = computed(() => {
  const m = TRAILING_KEY_VALUE.exec(queryInput.value)
  if (!m) return null
  return { key: m[1]!, partial: m[2] ?? m[3] ?? '', start: m.index + m[0].length - m[0].trimStart().length }
})

const suggestions = computed<ValueSuggestion[]>(() => {
  const token = trailingToken.value
  if (!token) return []
  const offered = props.valueSuggestions[token.key]
  if (!offered?.length) return []
  const prefix = token.partial.trim().replace(/\s+/g, ' ').toLowerCase()
  return offered
    .filter(s => s.value.toLowerCase().startsWith(prefix))
    .filter(s => !filters.value.some(f => f.key === token.key && sameValue(f.value, s.value)))
    .slice(0, MAX_SUGGESTIONS)
})

const suggestionsOpen = computed(() =>
  inputFocused.value && !suggestionsDismissed.value && suggestions.value.length > 0)

watch(queryInput, () => {
  suggestionsDismissed.value = false
  activeSuggestion.value = -1
})

function suggestionId(i: number): string {
  return `${listboxId}-${i}`
}

// The picked value goes in as a filter rather than as text, so one holding a space or a quote needs no quoting.
function pickSuggestion(i: number) {
  const token = trailingToken.value
  const suggestion = suggestions.value[i]
  if (!token || !suggestion) return
  queryInput.value = queryInput.value.slice(0, token.start)
  commitQuery({ key: token.key, value: suggestion.value })
  focusQuery()
}

/** True when the key moved through or picked from the open list, so the bar's own handling skips it. */
function handleSuggestionKey(e: KeyboardEvent): boolean {
  const last = suggestions.value.length - 1
  if (last < 0) return false
  if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
    e.preventDefault()
    suggestionsDismissed.value = false
    const at = activeSuggestion.value
    if (e.key === 'ArrowDown') activeSuggestion.value = at >= last ? 0 : at + 1
    else activeSuggestion.value = at <= 0 ? last : at - 1
    return true
  }
  if (!suggestionsOpen.value) return false
  if (e.key === 'Enter' && activeSuggestion.value >= 0) {
    e.preventDefault()
    pickSuggestion(activeSuggestion.value)
    return true
  }
  if (e.key === 'Escape') {
    suggestionsDismissed.value = true
    activeSuggestion.value = -1
    return true
  }
  return false
}

// ── Saved views (localStorage) ──────────────────────────────────────────────
const savedViewsKey = computed(() => `jclaw-filters-${props.storageKey}`)

const savedViews = ref<SavedView[]>([])

onMounted(() => {
  try {
    const stored = localStorage.getItem(savedViewsKey.value)
    if (stored) savedViews.value = JSON.parse(stored)
  }
  catch { /* ignore corrupt data */ }
})

function persistViews() {
  localStorage.setItem(savedViewsKey.value, JSON.stringify(savedViews.value))
}

function saveCurrentView() {
  const name = saveName.value.trim()
  if (!name || !filters.value.length) return
  // Replace if same name exists
  const idx = savedViews.value.findIndex(v => v.name === name)
  const view: SavedView = { name, filters: [...filters.value] }
  if (idx >= 0) {
    savedViews.value[idx] = view
  }
  else {
    savedViews.value.push(view)
  }
  persistViews()
  saveName.value = ''
  showSaveInput.value = false
}

function applySavedView(view: SavedView) {
  filters.value = [...view.filters]
  showSavedViews.value = false
  emit('update:filters', filters.value)
}

function deleteSavedView(index: number) {
  savedViews.value.splice(index, 1)
  persistViews()
}

// ── Keyboard handling ───────────────────────────────────────────────────────
function handleInputKeydown(e: KeyboardEvent) {
  if (handleSuggestionKey(e)) return
  if (e.key === 'Enter') {
    e.preventDefault()
    commitQuery()
  }
  if (e.key === 'Backspace' && !queryInput.value && filters.value.length) {
    // Remove last chip on backspace in empty input
    removeFilter(filters.value.length - 1)
  }
  if (e.key === 'Escape') {
    showSavedViews.value = false
    showSaveInput.value = false
  }
}
</script>

<template>
  <div
    role="search"
    class="flex items-center gap-2 flex-wrap"
  >
    <!-- Chips + input -->
    <div class="relative flex-1 flex items-center gap-1.5 flex-wrap min-w-0 px-3 py-1.5 bg-surface-elevated border border-border rounded-sm focus-within:border-ring transition-colors">
      <!-- Active filter chips -->
      <span
        v-for="(filter, i) in filters"
        :key="`${filter.key}-${i}`"
        :aria-label="`Filter: ${filter.key} is ${filter.value}`"
        class="inline-flex items-center gap-1 px-2 py-0.5 bg-muted text-xs text-fg-primary rounded-sm"
      >
        <span class="text-fg-muted">{{ filter.key }}:</span>
        <span class="font-medium">{{ filter.value }}</span>
        <button
          class="text-fg-muted hover:text-fg-strong ml-0.5"
          :aria-label="`Remove filter ${filter.key}: ${filter.value}`"
          @click="removeFilter(i)"
        >×</button>
      </span>

      <!-- Query input -->
      <input
        ref="queryInputEl"
        v-model="queryInput"
        type="text"
        :placeholder="filters.length ? 'Add filter...' : placeholder"
        name="filter-query"
        aria-label="Filter query"
        :aria-describedby="describedBy"
        :role="offersSuggestions ? 'combobox' : undefined"
        :aria-autocomplete="offersSuggestions ? 'list' : undefined"
        :aria-expanded="offersSuggestions ? suggestionsOpen : undefined"
        :aria-controls="suggestionsOpen ? listboxId : undefined"
        :aria-activedescendant="suggestionsOpen && activeSuggestion >= 0 ? suggestionId(activeSuggestion) : undefined"
        autocomplete="off"
        class="flex-1 min-w-32 bg-transparent text-sm text-fg-strong placeholder-fg-muted focus:outline-hidden"
        @keydown="handleInputKeydown"
        @focus="inputFocused = true"
        @blur="inputFocused = false"
      >

      <!-- mousedown, not click: a click lands after the input's blur has closed the list. -->
      <ul
        v-if="suggestionsOpen"
        :id="listboxId"
        role="listbox"
        :aria-label="`Suggested ${trailingToken?.key} values`"
        class="absolute left-0 top-full mt-1 w-64 max-w-full bg-surface-elevated border border-border rounded-sm shadow-lg z-20 py-1"
      >
        <li
          v-for="(suggestion, i) in suggestions"
          :id="suggestionId(i)"
          :key="suggestion.value"
          role="option"
          tabindex="-1"
          :aria-selected="i === activeSuggestion"
          :class="['flex items-center justify-between gap-2 px-3 py-1.5 text-xs cursor-pointer', i === activeSuggestion ? 'bg-muted text-fg-strong' : 'text-fg-primary hover:bg-muted']"
          @mousedown.prevent="pickSuggestion(i)"
        >
          <span class="truncate">{{ suggestion.value }}</span>
          <span
            v-if="suggestion.count !== undefined"
            class="text-fg-muted tabular-nums"
          >{{ suggestion.count }}</span>
        </li>
      </ul>
    </div>

    <!-- Saved views dropdown -->
    <div class="relative">
      <button
        class="px-2.5 py-1.5 border border-border rounded-sm text-xs text-fg-muted hover:text-fg-strong hover:border-ring transition-colors"
        title="Saved views"
        @click="showSavedViews = !showSavedViews"
      >
        <BookmarkIcon
          class="w-4 h-4"
          aria-hidden="true"
        />
      </button>
      <div
        v-if="showSavedViews"
        class="absolute right-0 top-full mt-1 w-56 bg-surface-elevated border border-border rounded-sm shadow-lg z-20"
      >
        <div
          v-if="!savedViews.length && !showSaveInput"
          class="px-3 py-2 text-xs text-fg-muted"
        >
          No saved views
        </div>
        <!-- Row uses ARIA button semantics on a div because it contains a nested delete button; wrapping the row in an actual button would nest interactive controls, which is invalid. The div exposes a button click target to assistive tech while keeping the inner delete button valid. -->
        <div
          v-for="(view, i) in savedViews"
          :key="view.name"
          class="w-full flex items-center justify-between px-3 py-2 text-xs text-fg-primary hover:bg-muted transition-colors group cursor-pointer"
          role="button"
          tabindex="0"
          @click="applySavedView(view)"
          @keydown.enter="applySavedView(view)"
        >
          <span class="truncate">{{ view.name }}</span>
          <button
            class="text-fg-muted hover:text-danger opacity-0 group-hover:opacity-100 focus:opacity-100 transition-opacity"
            :aria-label="`Delete saved view ${view.name}`"
            @click.stop="deleteSavedView(i)"
          >
            ×
          </button>
        </div>
        <div class="border-t border-border">
          <div
            v-if="showSaveInput"
            class="flex items-center gap-1 px-2 py-1.5"
          >
            <input
              v-model="saveName"
              type="text"
              placeholder="View name..."
              aria-label="Saved view name"
              class="flex-1 min-w-0 px-2 py-1 bg-muted border border-border rounded-sm text-xs text-fg-strong placeholder-fg-muted focus:outline-hidden focus:border-ring"
              @keydown.enter="saveCurrentView"
              @keydown.escape="showSaveInput = false"
            >
            <button
              class="text-xs text-emerald-700 dark:text-emerald-400 hover:underline"
              @click="saveCurrentView"
            >
              Save
            </button>
          </div>
          <button
            v-else
            :disabled="!filters.length"
            class="w-full px-3 py-2 text-xs text-fg-muted hover:text-fg-strong hover:bg-muted transition-colors text-left disabled:opacity-40 disabled:cursor-not-allowed"
            @click="showSaveInput = true"
          >
            Save current view...
          </button>
        </div>
      </div>
    </div>

    <!-- Clear all -->
    <button
      v-if="filters.length"
      class="px-2.5 py-1.5 text-xs text-fg-muted hover:text-fg-strong transition-colors"
      title="Clear all filters"
      @click="clearAll"
    >
      Clear
    </button>

    <!-- Export button -->
    <button
      class="px-2.5 py-1.5 border border-border rounded-sm text-xs text-fg-muted hover:text-fg-strong hover:border-ring transition-colors"
      title="Export"
      @click="emit('export')"
    >
      <ArrowDownTrayIcon
        class="w-4 h-4"
        aria-hidden="true"
      />
    </button>
  </div>
</template>
