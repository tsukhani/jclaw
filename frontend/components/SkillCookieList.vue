<script setup lang="ts">
/**
 * JF-376: a cookie jar's cookies, one row per name, domain and path, sorted so a cookie keeps its place as the proxy
 * changes it. Eight dots stand in for each value, which the panel never receives.
 */
import {
  applies, byNameDomainPath, cookieKey, neverSentMark, scopeText,
  type ExpiredCookie, type GoneCookie, type JarCookie,
} from '~/utils/cookie-jar'

const props = defineProps<{
  cookies: JarCookie[]
  /** A cookie none of these hosts would get is marked, while they get others. */
  hosts?: string[]
  removed?: GoneCookie[]
  expired?: ExpiredCookie[]
  /** Cookies the export held that had already expired, which the read leaves out. */
  leftOut?: ExpiredCookie[]
  label: string
}>()

const sorted = computed(() => [...props.cookies].sort(byNameDomainPath))
const oldestFirst = (a: ExpiredCookie, b: ExpiredCookie) => Date.parse(a.at) - Date.parse(b.at) || byNameDomainPath(a, b)
const sortedExpired = computed(() => [...(props.expired ?? [])].sort(oldestFirst))
const sortedLeftOut = computed(() => [...(props.leftOut ?? [])].sort(oldestFirst))

/** A removed or expired name another cookie also bears needs its scope to say which one it was. */
const shared = computed(() => {
  const counts = new Map<string, number>()
  for (const c of [...props.cookies, ...(props.removed ?? []), ...(props.expired ?? []), ...(props.leftOut ?? [])]) {
    counts.set(c.name, (counts.get(c.name) ?? 0) + 1)
  }
  return (name: string) => (counts.get(name) ?? 0) > 1
})

const CHANGE_TEXT = {
  changed: 'changed in the last update',
  added: 'added in the last update',
  replaced: 'set by the service in the last update, in place of the pasted copies',
} as const

function expiry(iso: string) {
  return new Date(iso).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' })
}

function sent(c: JarCookie) {
  return !props.hosts || props.hosts.some(h => applies(c, h))
}

/** With none sent, the count line says so once: a mark on every row would add nothing. */
const markUnsent = computed(() => props.cookies.some(sent))

function removedTail(g: GoneCookie, i: number) {
  return (shared.value(g.name) ? ` (${scopeText(g)})` : '') + (i < props.removed!.length - 1 ? ', ' : '.')
}
</script>

<template>
  <div data-testid="cookie-list">
    <ul
      v-if="cookies.length"
      class="divide-y divide-border border border-border bg-surface"
      :aria-label="label"
    >
      <li
        v-for="c in sorted"
        :key="cookieKey(c)"
        class="px-3 py-1 sm:flex sm:items-baseline sm:gap-3"
        :data-testid="`cookie-${c.name}`"
      >
        <div class="flex items-baseline gap-2 min-w-0 sm:w-56 sm:shrink-0">
          <span class="font-mono text-xs text-fg-strong break-all">{{ c.name }}</span>
          <span
            class="font-mono text-xs text-fg-muted tracking-widest shrink-0"
            aria-hidden="true"
          >••••••••</span>
          <span class="sr-only">, value hidden,</span>
        </div>
        <div class="min-w-0 flex-1 text-xs text-fg-muted break-words">
          {{ scopeText(c) }} · path {{ c.path }} ·
          <template v-if="c.expiresAt">
            expires {{ expiry(c.expiresAt) }}
          </template>
          <template v-else-if="c.domain === null">
            no expiry
          </template>
          <template v-else-if="c.guessed">
            no expiry · from the pasted map, until the service sets its own {{ c.name }}
          </template>
          <template v-else>
            no expiry (a session cookie)
          </template>
          <span
            v-if="c.change"
            class="text-info"
            data-testid="cookie-change"
          > · {{ CHANGE_TEXT[c.change] }}</span>
          <span
            v-if="markUnsent && !sent(c)"
            class="block text-warning"
            data-testid="cookie-never-sent"
          >{{ neverSentMark(c) }}</span>
        </div>
      </li>
    </ul>
    <p
      v-if="removed?.length"
      :class="cookies.length ? 'mt-1.5' : ''"
      class="text-xs text-fg-muted break-words"
      data-testid="cookie-removed"
    >
      Removed by the service in the {{ cookies.length ? 'same' : 'last' }} update:
      <span
        v-for="(g, i) in removed"
        :key="cookieKey(g)"
      ><span class="font-mono text-fg-strong">{{ g.name }}</span>{{ removedTail(g, i) }}</span>
    </p>
    <div
      v-if="sortedExpired.length"
      :class="cookies.length || removed?.length ? 'mt-2' : ''"
      data-testid="cookie-expired"
    >
      <p class="text-xs text-fg-muted">
        Expired, so no longer sent. JClaw keeps only their names, until the service sets them again or the jar is
        replaced:
      </p>
      <ul
        class="mt-1 divide-y divide-border border border-dashed border-border"
        aria-label="Expired cookies"
      >
        <li
          v-for="g in sortedExpired"
          :key="cookieKey(g)"
          class="px-3 py-1 flex flex-wrap items-baseline gap-x-2"
        >
          <span class="font-mono text-xs text-fg-strong">{{ g.name }}</span>{{ ' ' }}<span class="text-xs text-fg-muted"><template v-if="shared(g.name)">{{ scopeText(g) }} · </template>expired {{ expiry(g.at) }}</span>
        </li>
      </ul>
    </div>
    <div
      v-if="sortedLeftOut.length"
      class="mt-2"
      data-testid="cookie-left-out"
    >
      <p class="text-xs text-fg-muted">
        Expired before the paste, so JClaw leaves them out:
      </p>
      <ul
        class="mt-1 divide-y divide-border border border-dashed border-border"
        aria-label="Expired cookies left out of the export"
      >
        <li
          v-for="g in sortedLeftOut"
          :key="cookieKey(g)"
          class="px-3 py-1 flex flex-wrap items-baseline gap-x-2"
        >
          <span class="font-mono text-xs text-fg-strong">{{ g.name }}</span>{{ ' ' }}<span class="text-xs text-fg-muted"><template v-if="shared(g.name)">{{ scopeText(g) }} · </template>expired {{ expiry(g.at) }}</span>
        </li>
      </ul>
    </div>
  </div>
</template>
