<script setup lang="ts">
import { ArrowTopRightOnSquareIcon, ChevronRightIcon } from '@heroicons/vue/24/outline'
import FactoryTreeGutter from './FactoryTreeGutter.vue'
import {
  boardGroups, elapsed, mergedLabel, outsideBadge, outsideDetail, outsideSpoken, storyDetail, type RepositoryView,
} from './factory-board'

const props = defineProps<{
  repositories: RepositoryView[]
  selected: string | null
  /** When the status was read; elapsed times are recomputed per refresh, not per second. */
  now: number
}>()

const emit = defineEmits<{ select: [key: string] }>()

const boards = computed(() => props.repositories.flatMap(r => r.board ? [{ name: r.name, board: r.board }] : []))
const several = computed(() => boards.value.length > 1)

const picked = ref('')
// A repository can leave the list while it is picked.
const repository = computed({
  get: () => several.value && boards.value.some(b => b.name === picked.value) ? picked.value : '',
  set: (name) => { picked.value = name },
})
const groups = computed(() => {
  const shown = boards.value.filter(b => !repository.value || b.name === repository.value)
  return boardGroups(shown.flatMap(b => b.board.stories), shown.flatMap(b => b.board.blockers ?? []))
    .filter(g => g.stories.length > 0)
})

const collapsed = ref<Record<string, boolean>>({})
</script>

<template>
  <section
    class="space-y-3"
    data-testid="factory-board"
  >
    <div class="flex flex-wrap items-center justify-between gap-3">
      <h3 class="text-sm font-medium text-fg-strong">
        Stories
      </h3>
      <label
        v-if="several"
        for="factory-repository"
        class="flex items-center gap-2"
      >
        <span class="text-xs text-fg-muted">Repository</span>
        <select
          id="factory-repository"
          v-model="repository"
          class="px-2 py-1 text-xs bg-surface border border-input text-fg-strong focus:outline-hidden"
          data-testid="factory-repository-filter"
        >
          <option value="">
            All repositories
          </option>
          <option
            v-for="b in boards"
            :key="b.name"
            :value="b.name"
          >
            {{ b.name }}
          </option>
        </select>
      </label>
    </div>
    <p
      v-if="groups.length === 0"
      class="text-xs text-fg-muted"
    >
      No stories on the board.
    </p>
    <div
      v-for="g in groups"
      :key="g.id"
      :data-testid="`factory-group-${g.id}`"
    >
      <h4>
        <button
          type="button"
          class="w-full flex items-center gap-1 py-1 text-left text-xs font-medium text-fg-muted hover:text-fg-strong"
          :aria-expanded="!collapsed[g.id]"
          :data-testid="`factory-toggle-${g.id}`"
          @click="collapsed[g.id] = !collapsed[g.id]"
        >
          <ChevronRightIcon
            class="w-3.5 h-3.5 shrink-0 transition-transform duration-150"
            :class="collapsed[g.id] ? '' : 'rotate-90'"
            aria-hidden="true"
          />
          {{ g.title }} ({{ g.stories.length }})<template v-if="g.outside > 0">
            · {{ g.outside }} outside the factory
          </template>
        </button>
      </h4>
      <!-- Waiting is a tree whose lines run from row to row, so only a new tree gets a divider. -->
      <ul
        v-if="!collapsed[g.id]"
        class="bg-surface-elevated border border-border"
        :class="g.id === 'waiting' ? '' : 'divide-y divide-border'"
      >
        <li
          v-for="(r, i) in g.rows"
          :key="r.key"
          class="flex"
          :class="g.id === 'waiting' && i > 0 && r.depth === 0 ? 'border-t border-border' : ''"
          :data-depth="r.depth"
        >
          <button
            v-if="r.kind === 'story'"
            type="button"
            class="relative flex-1 min-w-0 text-left pl-1 pr-4 flex items-stretch hover:bg-muted/40"
            :aria-pressed="selected === r.key"
            :data-testid="`factory-story-${r.key}`"
            @click="emit('select', r.key)"
          >
            <FactoryTreeGutter :row="r" />
            <span class="flex-1 min-w-0 pl-3 py-2.5 flex flex-wrap items-start gap-3">
              <span class="w-28 shrink-0 break-words">
                <span class="block text-sm font-mono text-fg-strong">{{ r.story.ticket }}</span>
                <span
                  v-if="several"
                  class="block text-xs text-fg-muted"
                  data-testid="factory-story-repository"
                >{{ r.story.repository }}</span>
              </span>
              <span class="text-sm text-fg-strong flex-1 min-w-[min(12rem,100%)]">{{ r.story.summary }}</span>
              <span
                v-if="r.story.autoMerge"
                class="text-xs border px-1 text-sky-800 dark:text-sky-400 border-sky-400/30"
                data-testid="factory-automerge-badge"
              >Auto-merge</span>
              <span
                v-if="r.story.state === 'running'"
                class="text-xs text-fg-muted"
                data-testid="factory-story-detail"
              >{{ r.story.phase }} · {{ elapsed(r.story.since, now) }}</span>
              <span
                v-else-if="r.story.state === 'merged'"
                class="text-xs text-fg-muted"
                data-testid="factory-story-detail"
              >{{ mergedLabel(r.story) }}<template v-if="r.story.sha"> · <span
                class="font-mono"
                :title="r.story.sha"
              >{{ r.story.sha.slice(0, 8) }}</span></template></span>
              <span
                v-else-if="storyDetail(r)"
                class="text-xs text-fg-muted"
                data-testid="factory-story-detail"
              ><template v-if="r.story.state === 'refused'">Auto-merge refused: </template>{{ storyDetail(r) }}</span>
              <span
                v-if="r.story.reason && storyDetail(r) !== r.story.reason"
                class="sr-only"
              >{{ r.story.reason }}</span>
            </span>
          </button>
          <div
            v-else
            class="relative flex-1 min-w-0 pl-1 pr-4 flex items-stretch"
            :data-testid="`factory-outside-${r.key}`"
          >
            <FactoryTreeGutter :row="r" />
            <span class="flex-1 min-w-0 pl-3 py-2.5 flex flex-wrap items-start gap-3">
              <span class="w-28 shrink-0 break-words">
                <span class="block text-sm font-mono text-fg-muted">{{ r.blocker.ticket }}</span>
                <span
                  v-if="several && r.blocker.repository"
                  class="block text-xs text-fg-muted"
                  data-testid="factory-story-repository"
                >{{ r.blocker.repository }}</span>
              </span>
              <span class="text-sm text-fg-muted flex-1 min-w-[min(12rem,100%)]">{{ r.blocker.summary }}</span>
              <span
                class="text-xs border px-1 text-fg-muted border-border"
                :title="`Outside the factory: ${r.blocker.reason ?? 'not built'}`"
                aria-hidden="true"
                data-testid="factory-outside-badge"
              >{{ outsideBadge(r.blocker) }}</span>
              <span
                v-if="outsideDetail(r)"
                class="text-xs text-fg-muted"
                aria-hidden="true"
                data-testid="factory-outside-detail"
              >{{ outsideDetail(r) }}</span>
              <span class="sr-only">{{ outsideSpoken(r.blocker) }}</span>
            </span>
          </div>
          <a
            v-if="r.kind === 'story' && r.story.url"
            :href="r.story.url"
            target="_blank"
            rel="noopener noreferrer"
            class="px-3 flex items-center text-fg-muted hover:text-fg-strong"
            :title="`Open ${r.key} in ${r.story.source === 'github' ? 'GitHub' : 'Jira'}`"
            :aria-label="`Open ${r.key} in ${r.story.source === 'github' ? 'GitHub' : 'Jira'}`"
            :data-testid="`factory-ticket-${r.key}`"
          ><ArrowTopRightOnSquareIcon
            class="w-4 h-4"
            aria-hidden="true"
          /></a>
        </li>
      </ul>
    </div>
  </section>
</template>
