<script setup lang="ts">
// The Skills page's result for an upload or a promotion (JF-410). It keeps the info banner's styles, but stays until
// dismissed or replaced by the next result: it carries details and, at times, a fix to make (WCAG 2.2.1).
import { computed, nextTick, onBeforeUnmount, ref, useId, watch } from 'vue'
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '~/components/ui/dialog'
import { hasDetails, summary, valuesNote, type ConversionResult } from '~/utils/skill-conversion'

const props = defineProps<{ result: ConversionResult }>()
defineEmits<{ dismiss: [] }>()

// Inline details crowd out the lists below: measured for JF-410, at 390 × 844 even the collapsed banner leaves one
// Global Skills row in view, and at 1024 × 768 a 240 px box of long details leaves one row of each list. So they open
// in a dialog unless the viewport is at least 640 px wide and 860 px tall.
const query = typeof globalThis.matchMedia === 'function' ? globalThis.matchMedia('(min-width: 640px) and (min-height: 860px)') : null
const wide = ref(query?.matches ?? true)
function onQuery(e: MediaQueryListEvent) {
  wide.value = e.matches
}
query?.addEventListener?.('change', onQuery)
const open = ref(false)
watch(() => props.result, () => {
  open.value = false
})
const detailsId = useId()
const showsDetails = computed(() => hasDetails(props.result.conversion))
const note = computed(() => valuesNote(props.result))

// Capped at the smaller of 40vh and 240 px, as measured above; once they overflow they become a focusable region (2.1.1), as
// utils/scroll-region does sideways.
const detailsBox = ref<HTMLElement | null>(null)
function markRegion() {
  const el = detailsBox.value
  if (!el) return
  if (el.scrollHeight > el.clientHeight + 1) {
    el.tabIndex = 0
    el.setAttribute('role', 'region')
    el.setAttribute('aria-label', 'Import details, scrolls')
  }
  else {
    el.removeAttribute('tabindex')
    el.removeAttribute('role')
    el.removeAttribute('aria-label')
  }
}
let observer: ResizeObserver | null = null
watch([detailsBox, open], async () => {
  await nextTick()
  markRegion()
  observer?.disconnect()
  if (detailsBox.value && typeof ResizeObserver !== 'undefined') {
    observer = new ResizeObserver(markRegion)
    observer.observe(detailsBox.value)
  }
}, { flush: 'post', immediate: true })
onBeforeUnmount(() => {
  observer?.disconnect()
  query?.removeEventListener?.('change', onQuery)
})
</script>

<template>
  <div
    class="mb-4 px-3 py-2 bg-blue-50 dark:bg-blue-950/40 border border-blue-200 dark:border-blue-900/60 text-blue-700 dark:text-blue-300 text-xs flex items-start justify-between gap-3 shrink-0"
    data-testid="skill-result"
  >
    <div class="min-w-0 flex-1 space-y-1">
      <p data-testid="skill-result-summary">
        <span class="font-medium">{{ result.headline }}</span>: {{ summary(result.conversion) }}
      </p>
      <p
        v-if="note"
        data-testid="skill-result-values-note"
      >
        {{ note }}
      </p>
      <SkillConversionCheck
        v-for="(c, i) in result.conversion.checks"
        :key="i"
        :check="c"
        :held-by-agents="result.heldByAgents"
      />
      <button
        v-if="showsDetails && wide"
        type="button"
        class="inline-flex items-center min-h-6 underline underline-offset-2 hover:text-blue-800 dark:hover:text-blue-200"
        :aria-expanded="open"
        :aria-controls="detailsId"
        data-testid="skill-result-details-toggle"
        @click="open = !open"
      >
        {{ open ? 'Hide details' : 'Show details' }}
      </button>
      <button
        v-else-if="showsDetails"
        type="button"
        class="inline-flex items-center min-h-6 underline underline-offset-2 hover:text-blue-800 dark:hover:text-blue-200"
        aria-haspopup="dialog"
        :aria-expanded="open"
        data-testid="skill-result-details-toggle"
        @click="open = true"
      >
        Show details
      </button>
      <div
        v-if="showsDetails && wide"
        v-show="open"
        :id="detailsId"
        ref="detailsBox"
        class="pt-1.5 mt-0.5 max-h-[min(40vh,240px)] overflow-y-auto border-t border-blue-200 dark:border-blue-900/60"
        data-testid="skill-result-details"
      >
        <SkillConversionDetails
          :conversion="result.conversion"
          name-class="text-blue-800 dark:text-blue-200"
        />
      </div>
    </div>
    <Dialog
      v-if="showsDetails && !wide"
      v-model:open="open"
    >
      <DialogContent
        class="max-h-[85vh] overflow-y-auto gap-3 text-xs text-fg-primary"
        data-testid="skill-result-details-dialog"
      >
        <DialogHeader class="text-left">
          <DialogTitle class="text-sm">
            What changed in <span class="font-mono">{{ result.skill }}</span>
          </DialogTitle>
          <DialogDescription class="text-xs text-fg-muted">
            {{ summary(result.conversion) }}
          </DialogDescription>
        </DialogHeader>
        <SkillConversionDetails
          :conversion="result.conversion"
          name-class="text-fg-strong"
          :level="3"
        />
      </DialogContent>
    </Dialog>
    <button
      type="button"
      class="inline-flex items-center justify-center w-6 h-6 -mr-1 -mt-0.5 text-blue-700 dark:text-blue-400 hover:text-blue-800 dark:hover:text-blue-200 shrink-0"
      title="Dismiss"
      aria-label="Dismiss"
      data-testid="skill-result-dismiss"
      @click="$emit('dismiss')"
    >
      ×
    </button>
  </div>
</template>
