<script setup lang="ts">
/**
 * One kind of media an agent takes (JF-1157): its pill, a switch while the model takes that media as such, and beside
 * it the switch for the fallback that stands in when the model is not sent it, as captions stand in for pictures.
 */
import type { Component } from 'vue'
import { PILL_OFF_CLS, pillIconCls, pillSizeCls, type PillSize } from '~/utils/capability-pill'

export interface MediaPillTitles {
  on: string
  off: string
  /** The model does not take this media at all, so the pill is no switch. */
  unsupported: string
  fallbackOn: string
  fallbackOff: string
}

const props = defineProps<{
  /** Names the group, as in "pictures". */
  media: string
  label: string
  icon: Component
  offIcon: Component
  native: boolean
  enabled: boolean
  fallbackLabel: string
  fallbackIcon: Component
  fallbackOffIcon: Component
  fallbackEnabled: boolean
  titles: MediaPillTitles
  /** Tailwind classes for the ON (colored) variant. */
  onCls: string
  size: PillSize
}>()

defineEmits<(e: 'toggle', which: 'media' | 'fallback') => void>()

const pillCls = computed(() => ['inline-flex items-center font-mono border rounded-sm', pillSizeCls(props.size)])
const iconCls = computed(() => pillIconCls(props.size))
</script>

<template>
  <span
    role="group"
    :aria-label="media"
    class="inline-flex gap-1"
  >
    <button
      v-if="native"
      type="button"
      :class="[pillCls, 'transition-colors cursor-pointer', enabled ? onCls : PILL_OFF_CLS]"
      :title="enabled ? titles.on : titles.off"
      :aria-pressed="enabled"
      @click.stop="$emit('toggle', 'media')"
    >
      <component
        :is="enabled ? icon : offIcon"
        :class="iconCls"
        aria-hidden="true"
      />
      <span>{{ label }}</span>
    </button>
    <span
      v-else
      :class="[pillCls, 'cursor-default', PILL_OFF_CLS]"
      :title="titles.unsupported"
    >
      <component
        :is="offIcon"
        :class="iconCls"
        aria-hidden="true"
      />
      <span>{{ label }}</span>
    </span>
    <button
      type="button"
      :class="[pillCls, 'transition-colors cursor-pointer', fallbackEnabled ? onCls : PILL_OFF_CLS]"
      :title="fallbackEnabled ? titles.fallbackOn : titles.fallbackOff"
      :aria-pressed="fallbackEnabled"
      @click.stop="$emit('toggle', 'fallback')"
    >
      <component
        :is="fallbackEnabled ? fallbackIcon : fallbackOffIcon"
        :class="iconCls"
        aria-hidden="true"
      />
      <span>{{ fallbackLabel }}</span>
    </button>
  </span>
</template>
