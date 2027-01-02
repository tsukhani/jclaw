<script setup lang="ts">
import { TrashIcon } from '@heroicons/vue/24/outline'
import { useEventListener } from '@vueuse/core'
import { TooltipProvider } from 'reka-ui'
import type { ScrapeVersion } from '~/types/api'
import type { MoveWhere } from '~/composables/useChatQueueActions'
import ChatQueueDropLine from '~/components/chat/queue/ChatQueueDropLine.vue'
import ChatQueueMoveMenu from '~/components/chat/queue/ChatQueueMoveMenu.vue'
import ScrapeJobStateBadge from '~/components/scrapes/ScrapeJobStateBadge.vue'

/**
 * A scrape's versions, the latest at the top (JF-1829). A row moves by dragging its handle, by the handle's menu, or
 * with Alt and an arrow key from any control in it.
 */
const props = defineProps<{
  versions: ScrapeVersion[]
  /** The version whose pages are listed, by its number. */
  shown: number
}>()
const emit = defineEmits<{
  move: [number: number, where: MoveWhere | number]
  delete: [version: ScrapeVersion]
}>()

const list = ref<HTMLElement | null>(null)
const several = computed(() => props.versions.length > 1)

const { drag, start } = useRowDrag(list, (number, to) => emit('move', number, to))
const subject = (number: number) => `Version ${number}`
const dragged = computed(() => (drag.value ? { text: subject(drag.value.id), attachmentNames: [] } : null))
/** The version the drop line stands before; null for the end of the list, and without a drag. */
const lineBefore = computed(() =>
  drag.value ? props.versions.filter(version => version.number !== drag.value?.id)[drag.value.to]?.number ?? null : null)

// Caught on the way down, since a handle's menu opens on the down arrow whatever the modifiers.
useEventListener(list, 'keydown', (e: KeyboardEvent) => {
  if (!e.altKey || (e.key !== 'ArrowUp' && e.key !== 'ArrowDown')) return
  const row = (e.target as HTMLElement).closest<HTMLElement>('[data-row]')
  if (!row) return
  e.preventDefault()
  e.stopPropagation()
  emit('move', Number(row.dataset.row), e.key === 'ArrowUp' ? 'up' : 'down')
}, { capture: true })

// A browser takes focus off a row it moves, and a deleted one has none to keep (WCAG 2.4.3).
watch(() => props.versions.map(version => version.number), (_, before) => {
  const held = document.activeElement
  if (!(held instanceof HTMLElement) || !list.value?.contains(held)) return
  const place = before.indexOf(Number(held.closest<HTMLElement>('[data-row]')?.dataset.row))
  void nextTick(() => {
    if (document.activeElement && document.activeElement !== document.body) return
    const rows = list.value?.querySelectorAll<HTMLElement>('[data-row]') ?? []
    const to = held.isConnected ? held : rows[Math.min(place, rows.length - 1)]?.querySelector<HTMLElement>('a')
    to?.focus()
  })
})
</script>

<template>
  <section
    class="bg-surface-elevated border border-border min-w-0"
    aria-labelledby="scrape-versions-heading"
    data-testid="scrape-versions"
  >
    <div class="px-4 py-2.5 border-b border-border">
      <h2
        id="scrape-versions-heading"
        class="text-sm font-medium text-fg-primary"
      >
        Versions <span class="text-fg-muted font-normal">({{ versions.length }})</span>
      </h2>
      <p
        v-if="several"
        class="mt-0.5 text-xs text-fg-muted"
      >
        The one at the top is the latest version: it opens first, and the agent gets it. Move an earlier one to the top
        to go back to it: drag its handle, press the handle for a menu, or press Alt+↑.
      </p>
      <p
        v-else
        class="mt-0.5 text-xs text-fg-muted"
      >
        Run again adds a version and keeps this one.
      </p>
    </div>
    <TooltipProvider
      :delay-duration="100"
      :disabled="drag != null"
    >
      <ol
        ref="list"
        class="max-h-96 overflow-y-auto pt-0.5 divide-y divide-border [--rail-bg:var(--surface-elevated)]"
        aria-labelledby="scrape-versions-heading"
      >
        <template
          v-for="(version, index) in versions"
          :key="version.number"
        >
          <ChatQueueDropLine
            v-if="lineBefore === version.number"
            class="mr-4"
            :item="dragged"
          >
            <template #mark>
              <span class="text-xs leading-5 text-fg-muted">{{ drag?.to === 0 ? 'Latest' : `${(drag?.to ?? 0) + 1}.` }}</span>
            </template>
          </ChatQueueDropLine>
          <li
            :data-row="version.number"
            :data-testid="`scrape-version-${version.number}`"
            class="flex items-start gap-2 border-l-4 py-2 pr-3 pl-2"
            :class="[
              version.number === shown ? 'border-l-emerald-700 dark:border-l-emerald-500 bg-muted' : 'border-l-transparent',
              drag?.id === version.number ? 'opacity-50' : '',
            ]"
          >
            <ChatQueueMoveMenu
              v-if="several"
              :subject="subject(version.number)"
              :position="index + 1"
              :total="versions.length"
              :still="drag != null"
              @move="emit('move', version.number, $event)"
              @dragstart="start($event, version.number)"
            />
            <div class="min-w-0 flex-1">
              <div class="flex flex-wrap items-center gap-x-2 gap-y-1">
                <NuxtLink
                  :to="{ query: index === 0 ? {} : { version: version.number } }"
                  class="inline-flex items-center min-h-6 text-sm font-medium text-emerald-700 dark:text-emerald-400 underline underline-offset-2 hover:decoration-2"
                  :aria-current="version.number === shown ? 'true' : undefined"
                >
                  Version {{ version.number }}
                </NuxtLink>
                <span
                  v-if="index === 0"
                  class="inline-flex items-center px-1.5 py-0.5 text-xs font-medium border border-border text-fg-strong whitespace-nowrap"
                >Latest version</span>
                <ScrapeJobStateBadge :state="version.state" />
                <span
                  v-if="version.filesMissing"
                  class="text-xs text-warning"
                >Files are gone</span>
              </div>
              <p class="text-xs text-fg-muted">
                {{ new Date(version.askedAt).toLocaleString() }} · {{ version.pagesFetched }} of {{ version.pagesRead }} pages read
              </p>
              <p class="text-xs text-fg-muted">
                Up to {{ version.options.maxPages }} pages, {{ version.options.maxDepth }} links deep,
                {{ version.options.maxMinutes }} min, {{ version.options.format }}
              </p>
            </div>
            <button
              v-if="several"
              type="button"
              class="shrink-0 inline-flex items-center gap-1 min-h-6 px-2 py-1 text-xs border border-red-700 text-red-700 dark:text-red-400 hover:bg-red-700 hover:text-white"
              :aria-label="`Delete version ${version.number}`"
              @click="emit('delete', version)"
            >
              <TrashIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />Delete
            </button>
          </li>
        </template>
        <ChatQueueDropLine
          v-if="drag && lineBefore === null"
          class="mr-4"
          :item="dragged"
          at-end
        >
          <template #mark>
            <span class="text-xs leading-5 text-fg-muted">{{ `${drag.to + 1}.` }}</span>
          </template>
        </ChatQueueDropLine>
      </ol>
    </TooltipProvider>
  </section>
</template>
