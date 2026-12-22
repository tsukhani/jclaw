<script setup lang="ts">
// Ollama Cloud's quota on its provider card (JF-1238): each window's used share and its reset, the used share
// of the included credit, and the plan's credit, from the reading the model router acts on. Bars take the
// router's thresholds, so a bar turns amber where the router downshifts and red where it stops using the provider.
import type { RouterProviderUsage, RouterStatus } from '~/types/api'
import { timeUntil } from '~/utils/schedule'
import { formatStatCurrency } from '~/utils/usage-cost'

const props = defineProps<{ provider: string }>()

// Lazy: the status call reads ollama.com when its reading is stale, and must not hold the panel open.
const { data, status, refresh } = useLazyFetch<RouterStatus>('/api/router/status')

const usage = computed<RouterProviderUsage | null>(() => {
  const entry = data.value?.providers.find(p => p.provider === props.provider)
  return entry?.fetchedAt ? entry : null
})

const WINDOW_ORDER = ['session', 'weekly']

function rank(name: string): number {
  const i = WINDOW_ORDER.indexOf(name)
  return i === -1 ? WINDOW_ORDER.length : i
}

const bars = computed(() => {
  const u = usage.value
  if (!u) return []
  const rows: { name: string, used: number, resetsAt: string | null }[] = Object.entries(u.windows)
    .sort(([a], [b]) => rank(a) - rank(b) || a.localeCompare(b))
    .map(([name, used]) => ({ name, used, resetsAt: u.resetsAt[name] ?? null }))
  if (u.creditUsed != null) rows.push({ name: 'credit', used: u.creditUsed, resetsAt: null })
  return rows
})

const credit = computed(() => usage.value?.credit ?? null)
const loading = computed(() => !data.value && (status.value === 'idle' || status.value === 'pending'))
const failed = computed(() => status.value === 'error')
const shown = computed(() => bars.value.length > 0 || credit.value !== null)

// A minute is the finest step "resets in …" names.
const nowMs = ref(Date.now())
let tick: ReturnType<typeof setInterval> | undefined
onMounted(() => {
  tick = setInterval(() => {
    nowMs.value = Date.now()
  }, 60_000)
})
onUnmounted(() => {
  if (tick) clearInterval(tick)
})

function label(name: string): string {
  return `${name.charAt(0).toUpperCase()}${name.slice(1)} usage`
}

function percent(fraction: number): string {
  return `${(fraction * 100).toLocaleString(undefined, { maximumFractionDigits: 1 })}%`
}

function tone(fraction: number): string {
  const s = data.value
  if (s && fraction >= s.exhaustedAt) return 'bg-red-500/60'
  if (s && fraction >= s.downshiftAt) return 'bg-amber-500/50'
  return 'bg-emerald-500/30'
}

function untilText(iso: string, verb: string): string {
  const until = timeUntil(iso, nowMs.value)
  return until === 'past due' ? `${verb} now` : `${verb} ${until}`
}

const included = computed(() => {
  const c = credit.value
  if (c?.includedUsd == null) return null
  let text = `${formatStatCurrency(c.includedUsd)} left`
  if (c.allowanceUsd != null) text += ` of ${formatStatCurrency(c.allowanceUsd)}`
  if (c.periodUntil) text += ` · ${untilText(c.periodUntil, 'renews')}`
  return text
})
</script>

<template>
  <div
    v-if="loading || failed || shown"
    class="px-4 py-2.5"
    data-testid="ollama-cloud-quota"
  >
    <p
      v-if="loading"
      class="text-xs text-fg-muted"
    >
      Loading quota…
    </p>
    <div
      v-else-if="failed"
      class="flex items-center gap-2 text-xs text-amber-700 dark:text-amber-400"
      role="alert"
    >
      Could not read quota from Ollama Cloud.
      <button
        type="button"
        class="underline hover:text-fg-strong"
        @click="refresh()"
      >
        Retry
      </button>
    </div>
    <div
      v-else
      class="grid items-center gap-x-3 gap-y-1.5 text-xs grid-cols-[auto_minmax(0,1fr)_auto] sm:grid-cols-[12rem_minmax(0,1fr)_auto]"
    >
      <template
        v-for="w in bars"
        :key="w.name"
      >
        <span class="font-mono text-fg-muted whitespace-nowrap">{{ label(w.name) }}</span>
        <div
          class="relative h-4 bg-muted/30 border border-border overflow-hidden"
          role="progressbar"
          :aria-label="label(w.name)"
          aria-valuemin="0"
          aria-valuemax="100"
          :aria-valuenow="Math.round(w.used * 1000) / 10"
        >
          <div
            class="h-full"
            :class="tone(w.used)"
            :style="{ width: `${(w.used * 100).toFixed(2)}%` }"
          />
        </div>
        <span
          class="font-mono text-fg-primary tabular-nums text-right whitespace-nowrap"
          :data-testid="`ollama-cloud-quota-${w.name}`"
        >{{ percent(w.used) }} used<span
          v-if="w.resetsAt"
          class="text-fg-muted"
          :title="new Date(w.resetsAt).toLocaleString()"
        > · {{ untilText(w.resetsAt, 'resets') }}</span></span>
      </template>
      <template v-if="included">
        <span class="font-mono text-fg-muted whitespace-nowrap">Included credit</span>
        <span
          class="col-span-2 font-mono text-fg-primary"
          data-testid="ollama-cloud-quota-included"
        >{{ included }}</span>
      </template>
      <template v-if="credit?.purchasedUsd != null">
        <span class="font-mono text-fg-muted whitespace-nowrap">Purchased credit</span>
        <span
          class="col-span-2 font-mono text-fg-primary"
          data-testid="ollama-cloud-quota-purchased"
        >{{ formatStatCurrency(credit.purchasedUsd) }} left</span>
      </template>
    </div>
  </div>
</template>
