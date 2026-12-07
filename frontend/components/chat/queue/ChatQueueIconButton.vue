<script setup lang="ts">
// A 24 by 24 px icon action (WCAG 2.5.8) named in a tooltip on hover and focus. A disabled one stays focusable with
// aria-disabled and says why, and a click or tap on it shows that reason instead of acting.
import { ref, type Component } from 'vue'
import ChatShellTip from '~/components/chat/shell/ChatShellTip.vue'

// Its root is the tooltip, which renders no element: attributes such as data-testid belong on the button.
defineOptions({ inheritAttrs: false })
const props = withDefaults(defineProps<{
  label: string
  icon: Component
  tip?: string
  tone?: 'default' | 'send' | 'danger'
  disabledReason?: string
  iconClass?: string
}>(), { tip: undefined, tone: 'default', disabledReason: undefined, iconClass: 'w-4 h-4' })
const emit = defineEmits<{ press: [] }>()
const tipRef = ref<InstanceType<typeof ChatShellTip> | null>(null)
function onClick() {
  if (props.disabledReason) tipRef.value?.reveal()
  else emit('press')
}
</script>

<template>
  <ChatShellTip
    ref="tipRef"
    :text="disabledReason ? `${tip ?? label}: ${disabledReason}` : (tip ?? label)"
  >
    <button
      v-bind="$attrs"
      type="button"
      :aria-label="label"
      :aria-disabled="disabledReason ? 'true' : undefined"
      :aria-description="disabledReason ? `Unavailable: ${disabledReason}` : undefined"
      class="inline-flex items-center justify-center w-6 h-6 shrink-0 rounded-md transition-colors
             focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-fg-strong"
      :class="disabledReason
        ? 'text-neutral-300 dark:text-neutral-600 cursor-not-allowed'
        : tone === 'send'
          ? 'text-emerald-700 dark:text-emerald-400 hover:bg-emerald-500/10'
          : tone === 'danger'
            ? 'text-fg-muted hover:text-danger hover:bg-muted'
            : 'text-fg-muted hover:text-fg-strong hover:bg-muted'"
      @click="onClick"
    >
      <component
        :is="icon"
        :class="iconClass"
        aria-hidden="true"
      />
    </button>
  </ChatShellTip>
</template>
