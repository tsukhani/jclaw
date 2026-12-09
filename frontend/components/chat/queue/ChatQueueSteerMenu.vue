<script setup lang="ts">
// M1-24 Steer (JF-205): one text menu button, "↳ Steer", with the two forms, each with its one-line meaning. Where Steer
// cannot apply it stays in place, aria-disabled, and a hover, focus, click or tap says why (F19).
import { computed, inject, onBeforeUnmount, ref, useId, watch } from 'vue'
import { ArrowTurnDownRightIcon, QuestionMarkCircleIcon } from '@heroicons/vue/24/outline'
import { DropdownMenuRoot, DropdownMenuTrigger } from 'reka-ui'
import { DropdownMenuContent, DropdownMenuItem, DropdownMenuLabel, DropdownMenuSeparator } from '~/components/ui/dropdown-menu'
import ChatShellTip from '~/components/chat/shell/ChatShellTip.vue'
import { CHAT_SHELL } from '~/composables/useChatShell'
import { useMenuTabOrder } from '~/composables/useMenuTabOrder'
import type { SteerForm } from '~/composables/useChatBackgroundTurn'

const props = withDefaults(defineProps<{
  subject: string
  disabledReason?: string
}>(), { disabledReason: undefined })
const emit = defineEmits<{ 'steer': [form: SteerForm], 'update:open': [open: boolean] }>()
const shell = inject(CHAT_SHELL, null)
const btn = ref<HTMLElement | null>(null)
const menuId = useId()
// From the docked rail the menu stays inside the rail, never over the composer beside it (F17).
const boundary = computed(() => shell?.boundaryFor(btn.value ?? undefined) ?? undefined)
const tipRef = ref<InstanceType<typeof ChatShellTip> | null>(null)
const TRIGGER = 'inline-flex items-center gap-0.5 h-6 shrink-0 pl-1 pr-1.5 rounded-md text-xs font-medium transition-colors '
  + 'focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-fg-strong'
// As the Move menu's: the shared item marks focus only by a background 1.03:1 against the menu in dark.
const ITEM = 'items-start gap-2.5 py-2 focus-visible:outline-solid focus-visible:outline-2 focus-visible:-outline-offset-2 '
  + 'focus-visible:outline-fg-strong'
// reka focuses the menu itself when a pointer opened it; M1-24 asks for the first item either way.
function focusFirstItem(e: Event) {
  const first = document.querySelector<HTMLElement>(`[data-menu-for="${menuId}"] [role="menuitem"]`)
  if (!first) return
  e.preventDefault()
  first.focus({ preventScroll: true })
}
const open = ref(false)
watch(open, value => emit('update:open', value))
// A reread can make Steer unavailable while its menu is open: the menu goes, and must not come back by itself, focus
// and all, once Steer is offered again.
watch(() => props.disabledReason, (reason) => {
  if (reason) open.value = false
})
// The trigger goes with the running reply, so an item must not keep the open menu's highlight once it has.
onBeforeUnmount(() => {
  if (open.value) emit('update:open', false)
})
const { onMenuKeydown, onCloseAutoFocus } = useMenuTabOrder(() => btn.value, () => {
  open.value = false
})
</script>

<template>
  <ChatShellTip
    v-if="props.disabledReason"
    ref="tipRef"
    :text="`Steer: ${props.disabledReason}`"
  >
    <button
      type="button"
      data-testid="queue-item-steer"
      data-action="steer"
      :aria-label="`Steer: ${subject}`"
      aria-haspopup="menu"
      aria-disabled="true"
      :aria-description="`Unavailable: ${props.disabledReason}`"
      :class="[TRIGGER, 'text-neutral-400 dark:text-neutral-500 cursor-not-allowed']"
      @click="tipRef?.reveal()"
    >
      <ArrowTurnDownRightIcon
        class="w-3.5 h-3.5"
        aria-hidden="true"
      />
      Steer
    </button>
  </ChatShellTip>
  <DropdownMenuRoot
    v-else
    v-model:open="open"
    :modal="false"
  >
    <DropdownMenuTrigger as-child>
      <button
        ref="btn"
        type="button"
        data-testid="queue-item-steer"
        data-action="steer"
        :data-anchor="menuId"
        :aria-label="`Steer: ${subject}`"
        :class="[TRIGGER, 'text-fg-muted hover:text-fg-strong hover:bg-muted data-[state=open]:text-fg-strong data-[state=open]:bg-muted']"
      >
        <ArrowTurnDownRightIcon
          class="w-3.5 h-3.5"
          aria-hidden="true"
        />
        Steer
      </button>
    </DropdownMenuTrigger>
    <DropdownMenuContent
      side="bottom"
      align="end"
      :collision-padding="8"
      :collision-boundary="boundary"
      class="w-64 p-1"
      data-testid="queue-steer-menu"
      :data-menu-for="menuId"
      @open-auto-focus="focusFirstItem"
      @close-auto-focus="onCloseAutoFocus"
      @keydown.capture="onMenuKeydown"
    >
      <DropdownMenuLabel class="px-2 pt-1 pb-1.5 text-xs font-normal text-fg-muted">
        Steer into the running reply
      </DropdownMenuLabel>
      <DropdownMenuItem
        :class="ITEM"
        data-testid="queue-steer-redirect"
        :aria-labelledby="`${menuId}-redirect`"
        :aria-describedby="`${menuId}-redirect-line`"
        @select="emit('steer', 'redirect')"
      >
        <ArrowTurnDownRightIcon
          class="mt-0.5 text-fg-primary"
          aria-hidden="true"
        />
        <span class="flex flex-col">
          <span
            :id="`${menuId}-redirect`"
            class="font-medium text-fg-strong"
          >Redirect</span>
          <span
            :id="`${menuId}-redirect-line`"
            class="text-xs text-fg-muted"
          >Change what the reply is doing</span>
        </span>
      </DropdownMenuItem>
      <DropdownMenuItem
        :class="ITEM"
        data-testid="queue-steer-ask"
        :aria-labelledby="`${menuId}-ask`"
        :aria-describedby="`${menuId}-ask-line`"
        @select="emit('steer', 'ask')"
      >
        <QuestionMarkCircleIcon
          class="mt-0.5 text-fg-primary"
          aria-hidden="true"
        />
        <span class="flex flex-col">
          <span
            :id="`${menuId}-ask`"
            class="font-medium text-fg-strong"
          >Ask</span>
          <span
            :id="`${menuId}-ask-line`"
            class="text-xs text-fg-muted"
          >Answer this, then carry on with the task</span>
        </span>
      </DropdownMenuItem>
      <DropdownMenuSeparator />
      <p class="px-2 py-1 text-xs text-fg-muted">
        Joins before the reply’s next model call.
      </p>
    </DropdownMenuContent>
  </DropdownMenuRoot>
</template>
