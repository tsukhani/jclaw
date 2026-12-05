<script setup lang="ts">
// One check line (JF-410): something the operator should act on, shown outside the details wherever a result shows.
import { ExclamationTriangleIcon } from '@heroicons/vue/20/solid'
import type { SkillConversionCheck } from '~/types/api'
import { checkSegments } from '~/utils/skill-conversion'

defineProps<{ check: SkillConversionCheck, heldByAgents: boolean }>()
</script>

<template>
  <p
    class="flex items-start gap-1.5 text-amber-800 dark:text-amber-300"
    :data-check-kind="check.kind"
    data-testid="skill-result-check"
  >
    <ExclamationTriangleIcon
      class="w-3.5 h-3.5 mt-px shrink-0"
      aria-hidden="true"
    />
    <span class="min-w-0 break-words">
      <span class="sr-only">Check: </span><template
        v-for="(s, i) in checkSegments(check, heldByAgents)"
        :key="i"
      ><span
        v-if="s.mono"
        class="font-mono"
      >{{ s.t }}</span><template v-else>{{ s.t }}</template></template>
    </span>
  </p>
</template>
