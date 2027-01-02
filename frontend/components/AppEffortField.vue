<script setup lang="ts">
// The effort level of one app build, for the Apps create and update forms. Empty means the level in Settings.
import type { ConfigResponse } from '~/types/api'
import { appEffort, EFFORT_LEVELS, OWN_EFFORT } from '~/utils/app-effort'

const effort = defineModel<string>({ required: true })

const { data: config } = useLazyFetch<ConfigResponse>('/api/config')
const usual = computed(() => {
  const level = appEffort(config.value?.entries)
  return level === OWN_EFFORT ? 'the coding agent\'s own' : level
})
const id = useId()
</script>

<template>
  <label
    :for="id"
    class="block"
  >
    <span class="block text-xs text-fg-muted mb-1">Effort <span>(a higher level thinks longer and uses more tokens)</span></span>
    <select
      :id="id"
      v-model="effort"
      data-testid="app-effort"
      class="w-full px-2 py-1.5 bg-muted border border-input text-sm text-fg-strong focus:outline-hidden"
    >
      <option value="">
        — As in Settings: {{ usual }} —
      </option>
      <option
        v-for="level in EFFORT_LEVELS"
        :key="level"
        :value="level"
      >
        {{ level }}
      </option>
    </select>
  </label>
</template>
