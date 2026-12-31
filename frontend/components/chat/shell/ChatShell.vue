<script setup lang="ts">
// The Chat page's side-panel frame (JF-676). One container sizes everything from the page's own width W, so the nav's
// open or collapsed state counts without the frame reading it. Each slot's header row is 49 px, a one-row chat
// header's height, so one line runs across the page. Overlays and their scrim cover the overlay host, and as a sheet
// the docked cards too, never the composer, and are non-modal, so the composer stays usable.
import { computed, inject, onBeforeUnmount, onMounted, ref, watchEffect, watchSyncEffect } from 'vue'
import { TooltipProvider } from 'reka-ui'
import { PanelLeftClose, PanelRightClose } from '@lucide/vue'
import { ChevronDoubleRightIcon } from '@heroicons/vue/24/outline'
import ChatShellTip from '~/components/chat/shell/ChatShellTip.vue'
import { CHAT_SHELL, NO_ROOM_REASON, OVERLAY_ONLY_BELOW, provideChatShell, type ChatShellSlot } from '~/composables/useChatShell'

const props = withDefaults(defineProps<{
  /** No conversation is open: the overlay host takes no space, so the page's own spacers center its empty state. */
  empty?: boolean
  /** The chat a link names is still loading, so whether an outline docks beside it is not known yet. */
  opening?: boolean
}>(), { empty: false, opening: false })

defineSlots<{
  header?: () => unknown
  notices?: () => unknown
  transcript?: () => unknown
  /**
   * Cards docked above the composer (the elicitation form or the self-edit approval prompt): a sheet may cover them,
   * nothing else.
   */
  dock?: () => unknown
  composer?: () => unknown
  outline?: (props: { mode: 'docked' | 'overlay' }) => unknown
  /** The marks of the 48 px slim column, under the frame's own Expand row. */
  outlineSlim?: () => unknown
  rail?: (props: { mode: 'docked' | 'overlay' }) => unknown
}>()

const shell = inject(CHAT_SHELL, null) ?? provideChatShell()
watchSyncEffect(() => {
  shell.empty.value = props.empty
})
const host = shell.host
const root = ref<HTMLElement | null>(null)
const cards = ref<HTMLElement | null>(null)
const outlineOverlayEl = ref<HTMLElement | null>(null)
const railOverlayEl = ref<HTMLElement | null>(null)

let observer: ResizeObserver | null = null
onMounted(() => {
  if (!root.value || !host.value || !cards.value) return
  shell.width.value = root.value.clientWidth
  shell.hostHeight.value = host.value.clientHeight
  shell.cardsHeight.value = cards.value.offsetHeight
  if (typeof ResizeObserver === 'undefined') return
  observer = new ResizeObserver((entries) => {
    for (const e of entries) {
      if (e.target === root.value) shell.width.value = e.contentRect.width
      else if (e.target === host.value) shell.hostHeight.value = e.contentRect.height
      else if (e.target === cards.value) shell.cardsHeight.value = (e.target as HTMLElement).offsetHeight
    }
  })
  observer.observe(root.value)
  observer.observe(host.value)
  observer.observe(cards.value)
})
onBeforeUnmount(() => observer?.disconnect())

const outline = shell.outline
const rail = shell.rail
const narrow = computed(() => shell.width.value < OVERLAY_ONLY_BELOW)
const outlineOverlay = computed(() => shell.overlayOpen.value === 'outline' && outline.value.mode !== 'docked')
const railOverlay = computed(() => shell.overlayOpen.value === 'rail' && rail.value.mode === 'overlay')
watchEffect(() => {
  if (outlineOverlay.value) shell.overlayEl.value = outlineOverlayEl.value
  else if (railOverlay.value) shell.overlayEl.value = railOverlayEl.value
  else shell.overlayEl.value = null
})
// Under the host's minimum an open overlay runs on over the docked cards to the composer's top, never past it.
const sheetStyle = computed(() => (shell.sheet.value ? { bottom: `-${shell.cardsHeight.value}px` } : undefined))

// reka's state on an open tooltip's trigger and content; no other reka part uses these two values.
const OPEN_TOOLTIP = '[data-state="delayed-open"], [data-state="instant-open"]'
function onOverlayKey(e: KeyboardEvent, slot: ChatShellSlot) {
  if (e.key !== 'Escape') return
  // WCAG 1.4.13: an open tooltip, from any panel or the frame, takes the first Escape. reka dismisses it from a listener
  // on window, so the key goes on up to it and the overlay stays.
  if (document.querySelector(OPEN_TOOLTIP)) return
  e.stopPropagation()
  shell.close(slot)
}
// WCAG 2.4.11: focus that lands in the transcript an overlay covers closes it, as does focus landing in a docked card
// a sheet covers.
function onTranscriptFocus() {
  if (shell.overlayOpen.value) shell.dismissOverlay()
}
function onCardsFocus() {
  if (shell.sheet.value && shell.overlayOpen.value) shell.dismissOverlay()
}
function onScrim() {
  const open = shell.overlayOpen.value
  if (open) shell.close(open)
}
const expandTip = ref<InstanceType<typeof ChatShellTip> | null>(null)
// A tap neither hovers nor focuses, so a press on the disabled Expand shows its reason.
function onExpand() {
  if (shell.tooShort.value) expandTip.value?.reveal()
  else shell.expandSlim('chat-outline-expand')
}

const HEADER_ROW = 'flex items-center gap-2 h-[49px] shrink-0 px-3 border-b border-neutral-300 dark:border-neutral-700'
// Tailwind v4's focus:outline-none sets --tw-outline-style to none, which outline-2 reads: outline-solid puts it back.
const TITLE = 'flex-1 min-w-0 text-[13px] font-semibold leading-5 text-fg-strong rounded-sm focus:outline-none focus-visible:outline-solid focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-fg-strong'
const CLOSE = 'inline-flex items-center justify-center w-7 h-7 shrink-0 rounded-full border border-border text-fg-muted hover:text-fg-strong hover:border-fg-muted transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-fg-strong'
const OVERLAY = 'absolute inset-y-0 z-20 flex flex-col min-h-0 bg-surface-elevated shadow-md dark:shadow-[0_4px_16px_#0000004d]'
const SLIDE_IN = 'transition-transform duration-200 ease-[cubic-bezier(0.05,0.7,0.1,1)] motion-reduce:transition-none'
const SLIDE_OUT = 'transition-transform duration-150 ease-in motion-reduce:transition-none'
const FADE_IN = 'motion-safe:transition-opacity motion-safe:duration-150'
</script>

<template>
  <TooltipProvider :delay-duration="100">
    <div
      ref="root"
      data-testid="chat-shell"
      class="@container/chat absolute inset-0 flex"
      :class="{ 'chat-opening': opening }"
    >
      <nav
        v-if="outline.mode === 'docked'"
        id="chat-outline-panel"
        aria-labelledby="chat-outline-title"
        class="flex flex-col w-64 shrink-0 min-h-0 bg-surface border-r border-neutral-300 dark:border-neutral-700"
      >
        <div :class="HEADER_ROW">
          <h2
            id="chat-outline-title"
            tabindex="-1"
            :class="TITLE"
          >
            Outline
          </h2>
          <ChatShellTip text="Hide outline">
            <button
              type="button"
              data-testid="chat-outline-close"
              aria-label="Hide outline"
              :class="CLOSE"
              @click="shell.close('outline')"
            >
              <PanelLeftClose
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </ChatShellTip>
        </div>
        <Transition
          appear
          :enter-active-class="FADE_IN"
          enter-from-class="opacity-0"
        >
          <div
            data-testid="chat-outline-body"
            class="flex-1 min-h-0 flex flex-col"
          >
            <slot
              name="outline"
              mode="docked"
            />
          </div>
        </Transition>
      </nav>

      <nav
        v-else-if="outline.mode === 'slim'"
        id="chat-outline-panel"
        aria-labelledby="chat-outline-title-slim"
        class="flex flex-col w-12 shrink-0 min-h-0 bg-surface border-r border-neutral-300 dark:border-neutral-700"
      >
        <div class="h-[49px] shrink-0 flex items-center justify-center border-b border-neutral-300 dark:border-neutral-700">
          <h2
            id="chat-outline-title-slim"
            class="sr-only"
          >
            Outline
          </h2>
          <ChatShellTip
            ref="expandTip"
            :text="shell.tooShort.value ? `Expand outline: ${NO_ROOM_REASON}` : 'Expand outline'"
            side="right"
            within="host"
          >
            <button
              id="chat-outline-expand"
              type="button"
              aria-label="Expand outline"
              :aria-disabled="shell.tooShort.value ? 'true' : undefined"
              :aria-description="shell.tooShort.value ? `Unavailable: ${NO_ROOM_REASON}` : undefined"
              class="inline-flex items-center justify-center w-8 h-8 rounded-md
                     focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-fg-strong"
              :class="shell.tooShort.value ? 'cursor-not-allowed text-neutral-400 dark:text-neutral-500' : 'text-fg-muted hover:text-fg-strong hover:bg-muted'"
              @click="onExpand"
            >
              <ChevronDoubleRightIcon
                class="w-4 h-4"
                aria-hidden="true"
              />
            </button>
          </ChatShellTip>
        </div>
        <div
          data-testid="chat-outline-slim-body"
          class="flex-1 min-h-0 flex flex-col"
        >
          <slot name="outlineSlim" />
        </div>
      </nav>
      <div
        v-else-if="shell.outlineReserved.value"
        data-testid="chat-outline-reserved"
        aria-hidden="true"
        class="w-64 shrink-0 bg-surface border-r border-neutral-300 dark:border-neutral-700"
      >
        <div :class="HEADER_ROW" />
      </div>

      <!-- min-w-0: a flex item's minimum is otherwise its widest unbreakable child, which widened the column past main on a phone. -->
      <div class="flex-1 min-w-0 min-h-0 flex flex-col">
        <slot name="header" />
        <slot name="notices" />
        <!--
          overflow-x-clip keeps a sliding overlay off the slots beside the host; a sheet still runs on below it.
          z-[1] makes the host its own stacking context: an overlay stays under the composer's popups, such as its
          completion list rising over the transcript, and over the docked cards a sheet covers.
        -->
        <div
          ref="host"
          data-testid="chat-overlay-host"
          class="relative z-[1] min-h-0 flex flex-col overflow-x-clip"
          :class="empty ? '' : 'flex-1'"
        >
          <Transition
            :enter-active-class="SLIDE_IN"
            enter-from-class="-translate-x-full"
            :leave-active-class="SLIDE_OUT"
            leave-to-class="-translate-x-full"
          >
            <!-- Escape bubbles here from whatever is focused inside the overlay; the overlay itself is no control. -->
            <!-- eslint-disable-next-line vuejs-accessibility/no-static-element-interactions -->
            <nav
              v-if="outlineOverlay"
              id="chat-outline-panel-overlay"
              ref="outlineOverlayEl"
              aria-labelledby="chat-outline-title-overlay"
              :class="[OVERLAY, 'left-0 border-r border-neutral-300 dark:border-neutral-700', narrow ? 'w-[min(85%,320px)]' : 'w-64']"
              :style="sheetStyle"
              :data-sheet="shell.sheet.value ? '' : undefined"
              @keydown="onOverlayKey($event, 'outline')"
            >
              <div :class="HEADER_ROW">
                <h2
                  id="chat-outline-title-overlay"
                  tabindex="-1"
                  :class="TITLE"
                >
                  Outline
                </h2>
                <ChatShellTip text="Hide outline">
                  <button
                    type="button"
                    data-testid="chat-outline-close"
                    aria-label="Hide outline"
                    :class="CLOSE"
                    @click="shell.close('outline')"
                  >
                    <PanelLeftClose
                      class="w-3.5 h-3.5"
                      aria-hidden="true"
                    />
                  </button>
                </ChatShellTip>
              </div>
              <div
                data-testid="chat-outline-body"
                class="flex-1 min-h-0 flex flex-col"
              >
                <slot
                  name="outline"
                  mode="overlay"
                />
              </div>
            </nav>
          </Transition>

          <div
            class="flex-1 min-h-0 flex flex-col"
            @focusin="onTranscriptFocus"
          >
            <slot name="transcript" />
          </div>

          <!-- Escape and each slot's close button are the keyboard's way out; the scrim is the pointer's. -->
          <!-- eslint-disable-next-line vuejs-accessibility/click-events-have-key-events, vuejs-accessibility/no-static-element-interactions -->
          <div
            v-if="outlineOverlay || railOverlay"
            data-testid="chat-shell-scrim"
            class="absolute inset-0 z-10 bg-black/20 dark:bg-black/40"
            :style="sheetStyle"
            aria-hidden="true"
            @click="onScrim"
          />

          <Transition
            :enter-active-class="SLIDE_IN"
            enter-from-class="translate-x-full"
            :leave-active-class="SLIDE_OUT"
            leave-to-class="translate-x-full"
          >
            <!-- Escape bubbles here from whatever is focused inside the overlay; the overlay itself is no control. -->
            <!-- eslint-disable-next-line vuejs-accessibility/no-static-element-interactions -->
            <aside
              v-if="railOverlay"
              id="chat-rail-panel-overlay"
              ref="railOverlayEl"
              aria-labelledby="chat-rail-title-overlay"
              :class="[OVERLAY, 'right-0 border-l border-neutral-300 dark:border-neutral-700', narrow ? 'w-[min(85%,320px)]' : 'w-80 @max-[1120px]/chat:w-72']"
              :style="sheetStyle"
              :data-sheet="shell.sheet.value ? '' : undefined"
              @keydown="onOverlayKey($event, 'rail')"
            >
              <div :class="HEADER_ROW">
                <h2
                  id="chat-rail-title-overlay"
                  tabindex="-1"
                  :class="TITLE"
                >
                  Activity
                </h2>
                <ChatShellTip text="Hide activity">
                  <button
                    type="button"
                    data-testid="chat-rail-close"
                    aria-label="Hide activity"
                    :class="CLOSE"
                    @click="shell.close('rail')"
                  >
                    <PanelRightClose
                      class="w-3.5 h-3.5"
                      aria-hidden="true"
                    />
                  </button>
                </ChatShellTip>
              </div>
              <div
                data-testid="chat-rail-body"
                class="flex-1 min-h-0 flex flex-col"
              >
                <slot
                  name="rail"
                  mode="overlay"
                />
              </div>
            </aside>
          </Transition>
        </div>
        <div
          ref="cards"
          data-testid="chat-dock"
          @focusin="onCardsFocus"
        >
          <slot name="dock" />
        </div>
        <slot name="composer" />
      </div>

      <aside
        v-if="rail.mode === 'docked'"
        id="chat-rail-panel"
        aria-labelledby="chat-rail-title"
        class="flex flex-col w-80 @max-[1120px]/chat:w-72 shrink-0 min-h-0 bg-surface border-l border-neutral-300 dark:border-neutral-700"
      >
        <div :class="HEADER_ROW">
          <h2
            id="chat-rail-title"
            tabindex="-1"
            :class="TITLE"
          >
            Activity
          </h2>
          <ChatShellTip text="Hide activity">
            <button
              type="button"
              data-testid="chat-rail-close"
              aria-label="Hide activity"
              :class="CLOSE"
              @click="shell.close('rail')"
            >
              <PanelRightClose
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </ChatShellTip>
        </div>
        <Transition
          appear
          :enter-active-class="FADE_IN"
          enter-from-class="opacity-0"
        >
          <div
            data-testid="chat-rail-body"
            class="flex-1 min-h-0 flex flex-col"
          >
            <slot
              name="rail"
              mode="docked"
            />
          </div>
        </Transition>
      </aside>
    </div>
  </TooltipProvider>
</template>

<style scoped>
/* Painted before its messages, the header and the composer moved 256 px as the outline docked. Opacity keeps the
   composer's focus, and the animation's end shows the page however slowly the messages answer. */
.chat-opening {
  animation: chat-opening 400ms step-end;
}

@keyframes chat-opening {
  from {
    opacity: 0;
  }
}
</style>
