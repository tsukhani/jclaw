<script setup lang="ts">
/**
 * The chat header's conversation-memory meter: how much of the conversation the agent rereads on every reply,
 * filling toward the size at which JClaw summarizes older messages, or toward the model's whole window when no
 * summary point is known for it. The hover card says what the reading means in words and adds the conversation's
 * running totals, so the header itself stays one number and a bar.
 */
import {
  Popover, PopoverContent, PopoverTrigger,
} from '~/components/ui/popover'
import BilledCostChip from '~/components/BilledCostChip.vue'
import CostAmount from '~/components/CostAmount.vue'
import type { BilledSplit } from '~/utils/usage-cost'

const props = defineProps<{
  /** The latest call's prompt and completion: together, what the next reply starts from. */
  promptTokens?: number | null
  completionTokens?: number | null
  contextWindow?: number | null
  /** The size at which the selected model's older messages get summarized; null when not known for that model. */
  compactAt?: number | null
  /**
   * Sum of (prompt + completion) across every assistant turn and side answer in the conversation. Every reread of the
   * history counts, as providers bill it, so it only grows, where the latest reading drops after a summary.
   */
  cumulativeTokens?: number | null
  /** Persisted message rows (user, assistant, tool and system) in the conversation. */
  messageCount?: number | null
  /** Rows the operator sent; a turn can add many assistant and tool rows to one prompt. */
  userPromptCount?: number | null
  /** SessionCompaction rows for this conversation: how many times its older messages were summarized. */
  compactionCount?: number | null
  /** A summary was stored after the latest reply, whose reading the meter still shows. */
  summarizedSinceReply?: boolean
  /** Running conversation cost string (e.g. "$0.0041"); omitted when pricing is absent. */
  costLabel?: string | null
  /** The cost's breakdown, which its amount shows in a tip on hover, focus and tap. */
  costTooltip?: string | null
  /** How the cost divides between bills and estimates, for the chip beside it. */
  costSplit?: BilledSplit | null
  /** Count of assistant replies contributing to costLabel. */
  turnCount?: number | null
  /** Count of `/btw` side answers contributing to costLabel and cumulativeTokens, beside the replies. */
  sideAnswerCount?: number | null
}>()

const open = ref(false)

const total = computed(() => (props.promptTokens ?? 0) + (props.completionTokens ?? 0))
const capacity = computed(() => props.contextWindow ?? 0)
const compactAt = computed(() => props.compactAt ?? 0)
const target = computed(() => compactAt.value || capacity.value)
const cumulative = computed(() => props.cumulativeTokens ?? 0)

const percent = computed(() => target.value ? Math.min(100, (total.value / target.value) * 100) : 0)
const percentLabel = computed(() => {
  const p = percent.value
  if (p < 1 && p > 0) return `${p.toFixed(1)}%`
  return `${p.toFixed(0)}%`
})

// Red only near the model's own window, where the oldest messages are cut rather than summarized.
const level = computed<'ok' | 'warn' | 'danger'>(() => {
  if (capacity.value && total.value >= capacity.value * 0.9) return 'danger'
  if (percent.value >= 80) return 'warn'
  return 'ok'
})
const percentColor = computed(() => ({
  ok: 'text-emerald-700 dark:text-emerald-400',
  warn: 'text-amber-700 dark:text-amber-400',
  danger: 'text-red-700 dark:text-red-400',
})[level.value])
const barColor = computed(() => ({ ok: 'bg-ok', warn: 'bg-warning', danger: 'bg-danger' })[level.value])

/** 262144 -> "262.1k", 1000 -> "1.00k", 100 -> "100". */
function kFormat(n: number): string {
  if (!n) return '0'
  if (n < 1000) return String(n)
  const k = n / 1000
  if (k >= 100) return `${k.toFixed(1)}k`
  const digits = k < 10 ? 2 : 1
  return `${k.toFixed(digits)}k`
}

const triggerRight = computed(() => target.value ? kFormat(target.value) : '—')

// What the button's name adds after the readout showing at the header's width, so the name starts with what is on
// screen (WCAG 2.5.3): one aria-label could start with only one of the two readouts.
const compactNameRest = computed(() => target.value
  ? ` full, conversation memory, ${total.value.toLocaleString()} / ${triggerRight.value} tokens`
  : ' tokens, conversation memory')
const wideNameRest = computed(() => target.value
  ? ` tokens, conversation memory ${percentLabel.value} full`
  : ' tokens, conversation memory')

const summary = computed(() => {
  const n = total.value.toLocaleString()
  if (!total.value) return 'Nothing to measure until the agent replies.'
  if (props.summarizedSinceReply) {
    return `The agent's last reply reread ${n} tokens of this conversation. Its oldest messages have since been `
      + 'summarized, so the next reply starts from a shorter conversation.'
  }
  const holds = `The agent rereads this conversation every time it answers: ${n} tokens right now.`
  const cut = level.value === 'danger'
    ? ' This close to the model\'s limit, the oldest messages are left out of what it reads.'
    : ''
  if (compactAt.value) {
    return `${holds} At about ${compactAt.value.toLocaleString()}, JClaw summarizes the oldest messages to make room.${cut}`
  }
  if (capacity.value) return `${holds} This model can take ${capacity.value.toLocaleString()} at most.${cut}`
  return holds
})

const summarizedLabel = computed(() => {
  const c = props.compactionCount ?? 0
  if (c === 0) return 'Not yet'
  if (c === 1) return 'Once'
  return `${c.toLocaleString()} times`
})

const hasTotals = computed(() => props.userPromptCount != null || (props.turnCount ?? 0) > 0
  || (props.sideAnswerCount ?? 0) > 0 || props.messageCount != null || cumulative.value > 0 || props.costLabel != null)

/**
 * The Popover primitive can programmatically focus the trigger on open, so a
 * mouse-only interaction leaves the button focused after mouseleave — which
 * :focus would paint as still-active. focus-visible solves the visual side,
 * and blurring here also clears any residual focus ring in assistive tech.
 */
const triggerButton = ref<HTMLButtonElement | null>(null)
let leaving = false
function handleMouseLeave() {
  pointerOnTrigger = false
  closeSoon()
  leaving = true
  triggerButton.value?.blur()
  leaving = false
}
function onTriggerBlur() {
  if (!leaving) open.value = false
}

// The cost's and its chip's tips lie outside the card, so the pointer crossing onto one leaves the card: the card waits
// for both, each on its own flag, since one tip closes as the other opens.
const tipOpen = { amount: false, chip: false }
const anyTipOpen = () => tipOpen.amount || tipOpen.chip
let pointerInCard = false
let focusInCard = false
// The tip closes after the pointer has come back onto the meter, so its close must not take the card from under it.
let pointerOnTrigger = false

// The card sits 12px below the meter: closing the instant the pointer left gave it no way across into the card.
const CARD_CLOSE_DELAY_MS = 200
let closeTimer: ReturnType<typeof setTimeout> | undefined
function closeSoon() {
  clearTimeout(closeTimer)
  closeTimer = setTimeout(() => {
    if (!anyTipOpen() && !pointerOnTrigger) open.value = false
  }, CARD_CLOSE_DELAY_MS)
}
onBeforeUnmount(() => clearTimeout(closeTimer))

// Only a card the keyboard opened takes focus, onto its cost, or its cost chip when the cost has no breakdown; one
// the pointer opened leaves it in the message box.
let openedByKeyboard = false
let returningToTrigger = false
function openForPointer() {
  pointerOnTrigger = true
  clearTimeout(closeTimer)
  openedByKeyboard = false
  open.value = true
}
function openForFocus(e: FocusEvent) {
  if (returningToTrigger) return
  openedByKeyboard = (e.target as Element).matches(':focus-visible')
  open.value = true
}
function onOpenAutoFocus(event: Event) {
  if (!openedByKeyboard) event.preventDefault()
}

// The card is portaled to the page's end, so Tab steps through its own stops and, past either end, returns focus to the
// meter, from where Tab goes on, and the meter's focus must not reopen it.
function returnFocusToTrigger() {
  returningToTrigger = true
  triggerButton.value?.focus()
  returningToTrigger = false
}
function onCardTab(event: KeyboardEvent) {
  if (event.key !== 'Tab') return
  event.preventDefault()
  // reka's focus scope would find focus already on the next stop and loop it back to the first.
  event.stopPropagation()
  const stops = [...(event.currentTarget as HTMLElement).querySelectorAll<HTMLElement>('button')]
  const next = stops[stops.indexOf(event.target as HTMLElement) + (event.shiftKey ? -1 : 1)]
  if (next) next.focus()
  else returnFocusToTrigger()
}

// Closed by the pointer leaving, the primitive focuses the trigger, whose focus handler reopens the card: it stuck
// open, having taken focus from the message box.
function onCloseAutoFocus(event: Event) {
  event.preventDefault()
  if ((event.target as Element).contains(document.activeElement)) returnFocusToTrigger()
}

function onCardPointer(inside: boolean) {
  pointerInCard = inside
  if (inside) {
    clearTimeout(closeTimer)
    open.value = true
  }
  else closeSoon()
}
function onCardFocus(inside: boolean) {
  focusInCard = inside
  open.value = inside
}
function onTip(tip: keyof typeof tipOpen, shown: boolean) {
  tipOpen[tip] = shown
  if (!anyTipOpen() && !pointerInCard && !focusInCard) closeSoon()
}
</script>

<template>
  <Popover v-model:open="open">
    <PopoverTrigger as-child>
      <button
        ref="triggerButton"
        type="button"
        class="inline-flex items-center gap-2.5 px-2.5 py-1 rounded-md hover:bg-muted
               focus:outline-hidden focus-visible:bg-muted focus-visible:ring-2 focus-visible:ring-ring transition-colors"
        @mouseenter="openForPointer"
        @mouseleave="handleMouseLeave"
        @focus="openForFocus"
        @blur="onTriggerBlur"
      >
        <!--
          A header narrower than 44rem has no room for both counts beside the agent select; the name and the card
          keep them. It follows the conversation column (chat.vue's @container/conv), not the viewport: the long
          reading wrapped inside the 624 px column two docked side panels leave a 1440 px window.
        -->
        <span class="@[44rem]/conv:hidden text-sm font-mono text-fg-muted tabular-nums">
          <span data-testid="context-readout-compact">{{ target ? percentLabel : total.toLocaleString() }}</span>
          <span class="sr-only">{{ compactNameRest }}</span>
        </span>
        <span class="@max-[44rem]/conv:hidden text-sm font-mono text-fg-muted tabular-nums">
          <!-- The dash stands for no known limit; the name says "tokens" in its place. -->
          <span data-testid="context-readout">{{ total.toLocaleString() }}<span :aria-hidden="target ? undefined : 'true'"> / {{ triggerRight }}</span></span>
          <span class="sr-only">{{ wideNameRest }}</span>
        </span>
        <span class="w-10 h-1 bg-muted rounded-full overflow-hidden">
          <span
            data-testid="context-bar"
            class="block h-full rounded-full transition-[width] duration-300 ease-out"
            :class="barColor"
            :style="{ width: `${percent}%` }"
          />
        </span>
      </button>
    </PopoverTrigger>
    <!--
      Laid out as the reply's usage card is (ChatMessage.vue): rows 2px apart, groups 16px apart, a rule only
      before the running totals. The border-neutral override is a hairline, since --border is heavier; /50 thins
      it in dark mode. overflow-hidden clips the footer band to the card's rounded corners.
    -->
    <PopoverContent
      align="end"
      :side-offset="12"
      class="w-72 max-w-[calc(100vw-2rem)] p-4 overflow-hidden rounded-[10px] border-neutral-200 dark:border-neutral-700/50"
      @mouseenter="onCardPointer(true)"
      @mouseleave="onCardPointer(false)"
      @focusin="onCardFocus(true)"
      @focusout="onCardFocus(false)"
      @keydown.capture="onCardTab"
      @open-auto-focus="onOpenAutoFocus"
      @close-auto-focus="onCloseAutoFocus"
    >
      <div class="grid gap-4 text-xs">
        <div>
          <div class="flex items-baseline justify-between gap-4">
            <span class="text-[13px] leading-5 font-semibold text-fg-strong">Conversation memory</span>
            <span
              v-if="target"
              data-testid="context-percent"
              class="text-[13px] leading-5 font-medium tabular-nums"
              :class="percentColor"
            >{{ percentLabel }} full</span>
          </div>
          <span
            v-if="target"
            aria-hidden="true"
            class="mt-2 block h-1.5 rounded-full bg-neutral-200 dark:bg-neutral-700/60 overflow-hidden"
          >
            <span
              data-testid="context-card-bar"
              class="block h-full rounded-full"
              :class="barColor"
              :style="{ width: `${percent}%` }"
            />
          </span>
        </div>
        <p
          data-testid="context-summary"
          class="text-muted-foreground leading-normal"
        >
          {{ summary }}
        </p>
        <dl
          v-if="(compactAt && capacity) || compactionCount != null"
          class="grid gap-0.5"
        >
          <div
            v-if="compactAt && capacity"
            class="flex items-baseline justify-between gap-4 leading-5"
          >
            <dt class="text-muted-foreground">
              Model's limit
            </dt>
            <dd class="tabular-nums">
              {{ capacity.toLocaleString() }} <span class="text-fg-muted">tokens</span>
            </dd>
          </div>
          <div
            v-if="compactionCount != null"
            class="flex items-baseline justify-between gap-4 leading-5"
          >
            <dt class="text-muted-foreground">
              Summarized so far
            </dt>
            <dd class="tabular-nums">
              {{ summarizedLabel }}
            </dd>
          </div>
        </dl>
        <template v-if="hasTotals">
          <div
            aria-hidden="true"
            class="border-t border-neutral-200 dark:border-neutral-700/50"
          />
          <div>
            <p class="mb-1 text-xs leading-4 font-medium uppercase tracking-wider text-fg-muted">
              So far in this conversation
            </p>
            <dl class="grid gap-0.5">
              <div
                v-if="userPromptCount != null"
                class="flex items-baseline justify-between gap-4 leading-5"
              >
                <dt class="text-muted-foreground">
                  Your messages
                </dt>
                <dd class="tabular-nums">
                  {{ (userPromptCount ?? 0).toLocaleString() }}
                </dd>
              </div>
              <div
                v-if="(turnCount ?? 0) > 0"
                class="flex items-baseline justify-between gap-4 leading-5"
              >
                <dt class="text-muted-foreground">
                  Replies
                </dt>
                <dd class="tabular-nums">
                  {{ (turnCount ?? 0).toLocaleString() }}
                </dd>
              </div>
              <div
                v-if="(sideAnswerCount ?? 0) > 0"
                class="flex items-baseline justify-between gap-4 leading-5"
              >
                <dt class="text-muted-foreground">
                  Side answers
                </dt>
                <dd class="tabular-nums">
                  {{ (sideAnswerCount ?? 0).toLocaleString() }}
                </dd>
              </div>
              <div
                v-if="messageCount != null"
                class="flex items-baseline justify-between gap-4 leading-5"
              >
                <dt class="text-muted-foreground">
                  All saved messages
                </dt>
                <dd class="tabular-nums">
                  {{ (messageCount ?? 0).toLocaleString() }}
                </dd>
              </div>
              <div
                v-if="cumulative > 0"
                class="flex items-baseline justify-between gap-4 leading-5"
              >
                <dt class="text-muted-foreground">
                  Tokens processed
                </dt>
                <dd class="tabular-nums">
                  {{ cumulative.toLocaleString() }}
                </dd>
              </div>
              <div
                v-if="costLabel != null"
                class="flex items-baseline justify-between gap-4 leading-5"
              >
                <dt class="text-muted-foreground">
                  Cost
                </dt>
                <dd class="inline-flex items-baseline gap-1.5">
                  <CostAmount
                    :breakdown="costTooltip ?? ''"
                    @tip-open="onTip('amount', $event)"
                  >
                    <span class="tabular-nums">{{ costLabel }}</span>
                  </CostAmount>
                  <BilledCostChip
                    v-if="costSplit"
                    :split="costSplit"
                    aggregate
                    @tip-open="onTip('chip', $event)"
                  />
                </dd>
              </div>
            </dl>
            <p
              v-if="cumulative > 0"
              class="mt-1.5 text-xs leading-4 text-fg-muted"
            >
              Tokens processed counts every reread, as providers bill it.
            </p>
          </div>
        </template>
        <p class="-mx-4 -mb-4 px-4 py-2.5 border-t border-neutral-200 dark:border-neutral-700/50 bg-neutral-50 dark:bg-black/15 text-xs leading-4 text-fg-muted">
          Tokens are word pieces: 100 tokens is about 75 English words.
        </p>
      </div>
    </PopoverContent>
  </Popover>
</template>
