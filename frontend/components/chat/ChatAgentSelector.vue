<script setup lang="ts">
import type { Agent } from '~/types/api'

/**
 * Chat header agent picker (JCLAW-690 stage 5d; behaviour extracted verbatim
 * from pages/chat.vue). A `<select>` when more than one agent exists, static
 * text in the single-agent case (nothing to pick). v-models the selected agent
 * id back to the page; owns its own a11y label id.
 *
 * Emits `picked` after a choice made with a pointer, so the page can move the
 * caret on to the message box. A keyboard change emits nothing: arrow keys on a
 * closed select change the agent at every press on Windows and Linux, and
 * moving focus there would end the reader's browse at the next agent.
 */
const props = defineProps<{
  agents: Agent[] | null | undefined
  modelValue: number | null
}>()
const emit = defineEmits<{ 'update:modelValue': [value: number | null], 'picked': [] }>()

// A11y: generated id for label/control association.
const agentSelectId = useId()

const selected = computed({
  get: () => props.modelValue,
  set: value => emit('update:modelValue', value),
})

let pointerPick = false
function notePress(byPointer: boolean) {
  pointerPick = byPointer
}
function onChange() {
  if (pointerPick) emit('picked')
}

// Single-agent display name — the same lookup useAgentModel's selectedAgent does.
const selectedName = computed(() => props.agents?.find(a => a.id === props.modelValue)?.name)
</script>

<template>
  <label
    v-if="(agents?.length ?? 0) > 1"
    :for="agentSelectId"
    class="min-w-0 text-sm text-fg-muted flex items-center gap-1.5"
  >
    <span>Agent:</span>
    <!-- min-w-0: a select's minimum is its widest option, so without it the header could not narrow the select to fit. -->
    <select
      :id="agentSelectId"
      v-model="selected"
      class="min-w-0 bg-transparent border-0 text-base text-fg-strong px-1 py-1
             focus:outline-hidden cursor-pointer hover:bg-muted rounded"
      @pointerdown="notePress(true)"
      @keydown="notePress(false)"
      @change="onChange"
    >
      <option
        v-for="agent in agents"
        :key="agent.id"
        :value="agent.id"
      >
        {{ agent.name }}
      </option>
    </select>
  </label>
  <!--
    Single-agent case: no dropdown — the user has nothing to pick
    between. Render as static text in the same slot, which makes it
    obvious no choice is expected. Uses a div, not a label: there's
    no input to associate with.
  -->
  <div
    v-else-if="(agents?.length ?? 0) === 1"
    class="min-w-0 text-sm text-fg-muted flex items-center gap-1.5"
  >
    <span>Agent:</span>
    <span class="min-w-0 truncate text-base text-fg-strong px-1 py-1">{{ selectedName }}</span>
  </div>
</template>
