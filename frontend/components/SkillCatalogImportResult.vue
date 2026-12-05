<script setup lang="ts">
// A catalog row's import result (M3-20, M3-21): the summary as a sentence that stands alone, the values note, the
// check lines outside the details, and the details behind a toggle under the one rule the banner's uses.
import { computed, ref, useId } from 'vue'
import { hasDetails, rowSummary, valuesNote, type ConversionResult } from '~/utils/skill-conversion'

const props = defineProps<{ result: ConversionResult, label: string }>()
const open = ref(false)
const detailsId = useId()
const text = computed(() => {
  const note = valuesNote(props.result)
  return note ? `${rowSummary(props.result.conversion)} ${note}` : rowSummary(props.result.conversion)
})
</script>

<template>
  <div class="mt-1 text-xs text-fg-muted space-y-1">
    <p>{{ text }}</p>
    <SkillConversionCheck
      v-for="(c, i) in result.conversion.checks"
      :key="i"
      :check="c"
      :held-by-agents="result.heldByAgents"
    />
    <template v-if="hasDetails(result.conversion)">
      <button
        type="button"
        class="inline-flex items-center min-h-6 underline underline-offset-2 text-fg-muted hover:text-fg-strong"
        :aria-expanded="open"
        :aria-controls="detailsId"
        :aria-label="`${open ? 'Hide details' : 'Show details'} of ${label}'s import`"
        data-testid="catalog-details-toggle"
        @click="open = !open"
      >
        {{ open ? 'Hide details' : 'Show details' }}
      </button>
      <div
        v-show="open"
        :id="detailsId"
        class="mt-1.5 pl-3 border-l-2 border-border"
      >
        <SkillConversionDetails
          :conversion="result.conversion"
          name-class="text-fg-strong"
        />
      </div>
    </template>
  </div>
</template>
