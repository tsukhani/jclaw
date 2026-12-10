<script setup lang="ts">
// One rail section. Its header row sticks to the top of the rail's scroll column, is the section's disclosure, and
// keeps its actions outside the disclosure button. A collapsed section never expands by itself, so the operator's
// place holds: something arriving unseen shows the dot instead, and the folded summary says what it holds.
import { onBeforeUnmount, onMounted, readonly, ref, watch, type Component } from 'vue'
import { ChevronDownIcon } from '@heroicons/vue/24/outline'
import { RAIL_SECTIONS_STORAGE_KEY } from '~/components/chat/shell/rail-sections'

const props = withDefaults(defineProps<{
  /** The section's stable name: its collapse is remembered under it, and its ids start `chat-rail-<name>`. */
  name: string
  title: string
  icon: Component
  count?: string
  /**
   * The count in the 288 px rail: the title keeps its whole word, the count gives way first. The switch sits at
   * 300 px, since the 320 px rail's border leaves its column 319 px, which a 320 px query would count as narrow.
   */
  countShort?: string
  /** Bumped by the section's owner each time something arrives in it. */
  arrivals?: number
  /**
   * Something arrived while the rail was out of view, so the section was not mounted to count it: read once as it
   * mounts, and a collapsed section shows the dot.
   */
  arrivedWhileHidden?: boolean
}>(), { count: '', countShort: undefined, arrivals: 0, arrivedWhileHidden: false })

function readCollapse(): Record<string, string> {
  try {
    const parsed: unknown = JSON.parse(localStorage.getItem(RAIL_SECTIONS_STORAGE_KEY) ?? '{}')
    return parsed && typeof parsed === 'object' ? parsed as Record<string, string> : {}
  }
  catch {
    // Private mode, or a hand-mangled entry: every section starts open.
    return {}
  }
}
function writeCollapse(open: boolean) {
  try {
    localStorage.setItem(RAIL_SECTIONS_STORAGE_KEY, JSON.stringify({ ...readCollapse(), [props.name]: open ? 'open' : 'closed' }))
  }
  catch {
    // The collapse holds for this page only.
  }
}

const isOpen = ref(readCollapse()[props.name] !== 'closed')
const unseen = ref(!isOpen.value && props.arrivedWhileHidden)
const body = ref<HTMLElement | null>(null)
const bodyInView = ref(true)

function setOpen(open: boolean) {
  isOpen.value = open
  writeCollapse(open)
}
watch(isOpen, (open) => {
  if (open) unseen.value = false
})
watch(() => props.arrivals, (now, before) => {
  if (now > before && (!isOpen.value || !bodyInView.value)) unseen.value = true
})

let observer: IntersectionObserver | null = null
onMounted(() => {
  if (!body.value || typeof IntersectionObserver === 'undefined') return
  // Records come oldest first, and an overlay that jumps in one frame under reduced motion delivers its leaving and
  // its entering in one callback: only the last says where the body is now.
  observer = new IntersectionObserver((entries) => {
    bodyInView.value = !!entries.at(-1)?.isIntersecting
    if (bodyInView.value && isOpen.value) unseen.value = false
  })
  observer.observe(body.value)
})
onBeforeUnmount(() => observer?.disconnect())

defineExpose({
  /**
   * A /btw answer, or the outcome of a /side this tab sent, expands its section: the operator asked for it and waits
   * on it.
   */
  expand: () => setOpen(true),
  isOpen: readonly(isOpen),
})
</script>

<template>
  <section
    :aria-labelledby="`chat-rail-${name}-h`"
    :data-testid="`chat-rail-section-${name}`"
    class="border-b border-neutral-200 dark:border-neutral-700/70"
  >
    <div class="sticky top-0 z-[1] flex items-center gap-1 pl-1.5 pr-2 min-h-10 py-1 bg-(--rail-bg)">
      <h3
        :id="`chat-rail-${name}-h`"
        class="flex-1 min-w-0"
      >
        <button
          type="button"
          :data-testid="`chat-rail-section-${name}-toggle`"
          :aria-expanded="isOpen"
          :aria-controls="`chat-rail-${name}-body`"
          class="flex w-full min-w-0 items-center gap-1.5 min-h-8 px-1.5 rounded-md text-left hover:bg-muted
                 focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-fg-strong"
          @click="setOpen(!isOpen)"
        >
          <ChevronDownIcon
            class="w-3.5 h-3.5 shrink-0 self-start mt-[7px] text-fg-muted transition-transform motion-reduce:transition-none"
            :class="isOpen ? '' : '-rotate-90'"
            aria-hidden="true"
          />
          <component
            :is="icon"
            class="w-4 h-4 shrink-0 self-start mt-1.5 text-fg-muted"
            aria-hidden="true"
          />
          <span class="flex-1 min-w-0 py-1">
            <span class="flex items-center gap-1.5 min-w-0">
              <span class="shrink-0 text-[13px] leading-5 font-semibold text-fg-strong">{{ title }}</span>
              <span
                v-if="count"
                :data-testid="`chat-rail-section-${name}-count`"
                class="min-w-0 text-xs tabular-nums text-fg-muted truncate"
              ><span :class="countShort ? '@max-[300px]/rail:hidden' : ''">{{ count }}</span><span
                v-if="countShort"
                class="@min-[300px]/rail:hidden"
              >{{ countShort }}</span></span>
              <template v-if="unseen">
                <span
                  :data-testid="`chat-rail-section-${name}-unseen`"
                  class="shrink-0 w-2 h-2 rounded-full bg-emerald-600 dark:bg-emerald-500"
                  aria-hidden="true"
                />
                <span class="sr-only">, new since you last looked</span>
              </template>
            </span>
            <span
              v-if="$slots.summary && !isOpen"
              :data-testid="`chat-rail-section-${name}-summary`"
              class="block text-xs leading-4 text-fg-muted"
            ><slot name="summary" /></span>
          </span>
        </button>
      </h3>
      <div class="flex items-center gap-0.5 shrink-0 self-start mt-1">
        <slot name="actions" />
      </div>
    </div>
    <!-- What the header's actions report: they work folded too, so it stays out of the body that folding hides. Its
         top padding keeps a note's Retry, which overhangs its line, clear of the sticky header painted over it. -->
    <div
      v-if="$slots.notice"
      :data-testid="`chat-rail-section-${name}-notice`"
      class="pl-3 pr-3.5 pt-1.5 pb-1.5"
    >
      <slot name="notice" />
    </div>
    <div
      v-show="isOpen"
      :id="`chat-rail-${name}-body`"
      ref="body"
      class="pb-2"
    >
      <slot />
    </div>
  </section>
</template>
