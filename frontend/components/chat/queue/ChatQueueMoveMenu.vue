<script setup lang="ts">
// M1-25 reorder handle: a drag on pointer move, and on click or Enter this Move menu, the single-pointer and keyboard
// alternative WCAG 2.5.7 and 2.1.1 ask for. Alt+Up and Alt+Down do the same from any control in the item.
import { computed, inject, onMounted, ref, useId, watch } from 'vue'
import { ArrowDownIcon, ArrowUpIcon, ChevronDoubleDownIcon, ChevronDoubleUpIcon } from '@heroicons/vue/24/outline'
import { GripVertical } from '@lucide/vue'
import { DropdownMenuRoot, DropdownMenuTrigger, TooltipContent, TooltipPortal, TooltipRoot, TooltipTrigger } from 'reka-ui'
import { DropdownMenuContent, DropdownMenuItem, DropdownMenuLabel, DropdownMenuSeparator, DropdownMenuShortcut } from '~/components/ui/dropdown-menu'
import { CHAT_SHELL } from '~/composables/useChatShell'
import type { MoveWhere } from '~/composables/useChatQueueActions'
import { useTipThroughFocusScroll } from '~/composables/useTipThroughFocusScroll'

const props = withDefaults(defineProps<{
  subject: string
  /** Its row, 1 first, among `total`: what the moves act on. */
  position: number
  total: number
  /** Why it can't move now: the handle stays focusable, opens nothing, and says this on focus, hover or a press. */
  disabledReason?: string
  /** A drag is on: the handle the pointer passes over shows no hover, so only the drop line marks a place. */
  still?: boolean
}>(), { disabledReason: undefined, still: false })
const emit = defineEmits<{ 'move': [where: MoveWhere], 'dragstart': [event: PointerEvent], 'update:open': [open: boolean] }>()
const shell = inject(CHAT_SHELL, null)
// Tooltip and menu on one button: each Root provides a popper context and a trigger registers its anchor with the
// nearest. The menu's is the nearer, so the tooltip's popper never gets an anchor: its content is handed the button
// directly, found by a data attribute since the menu owns the button's id.
const btnId = useId()
const btnEl = ref<HTMLElement | undefined>()
onMounted(() => {
  btnEl.value = document.querySelector<HTMLElement>(`[data-anchor="${btnId}"]`) ?? undefined
})
const boundary = computed(() => shell?.boundaryFor(btnEl.value) ?? undefined)
const tip = computed(() => (props.disabledReason ? `Reorder: ${props.disabledReason}` : 'Drag to reorder, or click for Move'))
const open = ref(false)
watch(open, value => emit('update:open', value))
const tipOpen = ref(false)
const focusScroll = useTipThroughFocusScroll(() => btnEl.value, tipOpen)
function onTipOpenChange(value: boolean) {
  if (!focusScroll.heldOpen(value)) tipOpen.value = value
}
function onOpenChange(value: boolean) {
  if (value && props.disabledReason) {
    tipOpen.value = true
    return
  }
  open.value = value
}
function onDragStart(e: PointerEvent) {
  if (!props.disabledReason) emit('dragstart', e)
}
// The shared item marks focus only by a background 1.03:1 against the menu in dark, so it takes the rail's ring.
// Tailwind v4's outline-hidden sets --tw-outline-style to none, which outline-2 reads: outline-solid puts it back.
const ITEM = 'focus-visible:outline-solid focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-fg-strong'
// reka focuses the menu itself when a pointer opened it, and its first item only from the keyboard; M1-25 asks for the
// first enabled item either way.
function focusFirstItem(e: Event) {
  const first = document.querySelector<HTMLElement>(`[data-menu-for="${btnId}"] [role="menuitem"]:not([data-disabled])`)
  if (!first) return
  e.preventDefault()
  first.focus({ preventScroll: true })
}

// The menu is portalled to the end of the page and, being non-modal, lets Tab through, so the browser's Tab would leave
// the rail for the page's start (WCAG 2.4.3). Tab goes on past the handle instead, Shift+Tab back to it, as from the
// handle with the menu closed.
const TAB_STOPS = 'a[href], button:not([disabled]), input:not([disabled]):not([type="hidden"]), select:not([disabled]), '
  + 'textarea:not([disabled]), [tabindex]'
function nextTabStop(from: HTMLElement): HTMLElement | null {
  for (const el of document.querySelectorAll<HTMLElement>(TAB_STOPS)) {
    // compareDocumentPosition answers with a bitmask, so & tests its FOLLOWING bit: && would take any position as after.
    if (el.tabIndex < 0 || (from.compareDocumentPosition(el) & Node.DOCUMENT_POSITION_FOLLOWING) === 0) continue
    if (el.closest('[data-menu-for]') || (typeof el.checkVisibility === 'function' && !el.checkVisibility())) continue
    return el
  }
  return null
}
let tabTo: HTMLElement | null = null
function onMenuKeydown(e: KeyboardEvent) {
  const handle = btnEl.value
  if (e.key !== 'Tab' || !handle) return
  e.preventDefault()
  tabTo = e.shiftKey ? handle : nextTabStop(handle) ?? handle
  open.value = false
}
function onCloseAutoFocus(e: Event) {
  const to = tabTo
  tabTo = null
  if (!to) return
  e.preventDefault()
  to.focus()
}
</script>

<template>
  <!-- As in ChatShellTip, only a focus the browser marks :focus-visible opens the tip: the menu hands focus back to the
       handle after a pick made with the pointer too, as a Cancel hands it to the next request's. -->
  <TooltipRoot
    :open="tipOpen"
    :delay-duration="100"
    :disable-closing-trigger="!!disabledReason"
    ignore-non-keyboard-focus
    @update:open="onTipOpenChange"
  >
    <DropdownMenuRoot
      :open="open"
      :modal="false"
      @update:open="onOpenChange"
    >
      <DropdownMenuTrigger as-child>
        <TooltipTrigger as-child>
          <button
            :data-anchor="btnId"
            type="button"
            data-testid="queue-item-handle"
            data-action="handle"
            :aria-label="`Reorder: ${subject}`"
            :aria-disabled="disabledReason ? 'true' : undefined"
            :aria-description="disabledReason ? `Unavailable: ${disabledReason}` : undefined"
            class="inline-flex items-center justify-center w-6 h-6 shrink-0 rounded-md transition-colors touch-none
                   data-[state=open]:text-fg-strong data-[state=open]:bg-muted
                   focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-fg-strong"
            :class="disabledReason
              ? 'text-neutral-300 dark:text-neutral-600 cursor-not-allowed'
              : ['text-fg-muted cursor-grab active:cursor-grabbing', still ? '' : 'hover:text-fg-strong hover:bg-muted']"
            @pointerdown="onDragStart"
          >
            <GripVertical
              class="w-4 h-4"
              aria-hidden="true"
            />
          </button>
        </TooltipTrigger>
      </DropdownMenuTrigger>
      <DropdownMenuContent
        side="bottom"
        align="start"
        :collision-padding="8"
        :collision-boundary="boundary"
        class="w-56 p-1"
        data-testid="queue-move-menu"
        :data-menu-for="btnId"
        @open-auto-focus="focusFirstItem"
        @close-auto-focus="onCloseAutoFocus"
        @keydown.capture="onMenuKeydown"
      >
        <DropdownMenuLabel class="px-2 pt-1 pb-1.5 text-xs font-normal text-fg-muted">
          Move, now {{ position }} of {{ total }}
        </DropdownMenuLabel>
        <DropdownMenuItem
          :class="ITEM"
          :disabled="position === 1"
          @select="emit('move', 'top')"
        >
          <ChevronDoubleUpIcon aria-hidden="true" />Move to top
        </DropdownMenuItem>
        <DropdownMenuItem
          :class="ITEM"
          :disabled="position === 1"
          @select="emit('move', 'up')"
        >
          <ArrowUpIcon aria-hidden="true" />Move up<DropdownMenuShortcut class="ml-auto text-xs text-fg-muted">
            Alt+↑
          </DropdownMenuShortcut>
        </DropdownMenuItem>
        <DropdownMenuItem
          :class="ITEM"
          :disabled="position === total"
          @select="emit('move', 'down')"
        >
          <ArrowDownIcon aria-hidden="true" />Move down<DropdownMenuShortcut class="ml-auto text-xs text-fg-muted">
            Alt+↓
          </DropdownMenuShortcut>
        </DropdownMenuItem>
        <DropdownMenuItem
          :class="ITEM"
          :disabled="position === total"
          @select="emit('move', 'bottom')"
        >
          <ChevronDoubleDownIcon aria-hidden="true" />Move to bottom
        </DropdownMenuItem>
        <DropdownMenuSeparator />
        <DropdownMenuLabel class="px-2 py-1 text-xs font-normal text-fg-muted">
          Or drag the handle.
        </DropdownMenuLabel>
      </DropdownMenuContent>
    </DropdownMenuRoot>
    <TooltipPortal>
      <!-- aria-label, the box that stops pointermove and its padding for the gap: as ChatShellTip's, for the same three
           reka behaviors. -->
      <TooltipContent
        side="top"
        :reference="btnEl"
        :side-offset="0"
        :collision-padding="8"
        :collision-boundary="boundary"
        :aria-label="tip"
        class="group z-50 max-w-64"
      >
        <div
          class="group-data-[side=top]:pb-1 group-data-[side=bottom]:pt-1"
          @pointermove.stop
        >
          <div class="rounded-md px-2.5 py-1.5 bg-muted border border-input text-xs leading-5 text-fg-primary shadow-xl">
            {{ tip }}
          </div>
        </div>
      </TooltipContent>
    </TooltipPortal>
  </TooltipRoot>
</template>
