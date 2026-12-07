<script setup lang="ts">
/**
 * JF-376: a stored cookie jar's row in the Secrets panel. It says where the jar's cookies go, what the secrets proxy last
 * did to them and which have expired, and lists them by name, never by value.
 */
import { ChevronRightIcon } from '@heroicons/vue/24/outline'
import {
  expiredLine, neverSentLine, toggleText, updateLine,
  type ExpiredCookie, type JarCookie, type JarUpdate,
} from '~/utils/cookie-jar'

const props = defineProps<{
  secret: {
    name: string
    hosts: string[]
    setAt: string
    cookies?: JarCookie[] | null
    lastUpdate?: JarUpdate | null
    expired?: ExpiredCookie[] | null
  }
  /** The skill's description of the jar, '' once SKILL.md no longer declares it. */
  description: string
}>()
defineEmits<{ replace: [], delete: [] }>()

const open = ref(false)
const listId = useId()

const cookies = computed(() => props.secret.cookies ?? [])
const expired = computed(() => props.secret.expired ?? [])

function setAt(iso: string) {
  return new Date(iso).toLocaleString()
}

const neverSent = computed(() => neverSentLine(cookies.value, props.secret.hosts))
const update = computed(() => updateLine(props.secret.lastUpdate ?? null, props.secret.hosts, setAt))
const expiredText = computed(() => expiredLine(cookies.value.length, expired.value.length))
/** No cookie left, so the jar sends nothing: the one expiry certain to break the skill. */
const noneLeft = computed(() => !cookies.value.length && expired.value.length > 0)
</script>

<template>
  <!-- Below 640 px the actions come before the toggle, so the toggle sits right above the list it opens. -->
  <div
    class="px-4 py-2.5 grid grid-cols-1 gap-y-2 sm:grid-cols-[minmax(0,1fr)_auto] sm:gap-x-3 sm:gap-y-0"
    :data-testid="`secret-${secret.name}`"
    data-jar-drop="replace"
    :data-jar-name="secret.name"
  >
    <div class="min-w-0 sm:col-start-1 sm:row-start-1">
      <div class="flex flex-wrap items-center gap-2">
        <span class="font-mono text-xs text-fg-strong">{{ secret.name }}</span>
        <span class="text-xs text-fg-muted border border-border px-1">Cookie jar</span>
      </div>
      <div
        v-if="description"
        class="text-xs text-fg-muted"
      >
        {{ description }}
      </div>
      <div class="text-xs text-fg-muted break-words">
        Sent only to {{ secret.hosts.join(', ') }} · set {{ setAt(secret.setAt) }}
      </div>
      <div
        v-if="neverSent"
        class="text-xs text-warning"
        data-testid="jar-never-sent"
      >
        {{ neverSent }}
      </div>
      <div
        class="text-xs text-fg-muted"
        data-testid="jar-last-update"
      >
        {{ update }}
      </div>
      <div
        v-if="expiredText"
        class="text-xs"
        :class="noneLeft ? 'text-warning' : 'text-fg-muted'"
        data-testid="jar-expired"
      >
        {{ expiredText }}
      </div>
    </div>
    <div class="flex items-center gap-2 sm:col-start-2 sm:row-start-1 sm:row-span-2 sm:self-center">
      <button
        type="button"
        class="text-xs px-2 py-1 border border-border text-fg-strong hover:bg-muted"
        :aria-label="`Replace ${secret.name}`"
        @click="$emit('replace')"
      >
        Replace
      </button>
      <button
        type="button"
        class="text-xs px-2 py-1 border border-border text-red-700 dark:text-red-400 hover:bg-muted"
        :aria-label="`Delete ${secret.name}`"
        @click="$emit('delete')"
      >
        Delete
      </button>
    </div>
    <div class="sm:col-start-1 sm:row-start-2">
      <button
        type="button"
        class="mt-0.5 inline-flex items-center gap-1 py-1 text-xs text-fg-strong hover:underline underline-offset-2"
        :aria-expanded="open"
        :aria-controls="listId"
        data-testid="jar-toggle"
        @click="open = !open"
      >
        <ChevronRightIcon
          class="w-3.5 h-3.5 transition-transform"
          :class="open ? 'rotate-90' : ''"
          aria-hidden="true"
        />
        {{ toggleText(open, cookies.length) }}
      </button>
    </div>
    <div
      v-if="open"
      :id="listId"
      class="sm:col-span-2 sm:row-start-3 sm:mt-2"
    >
      <SkillCookieList
        :cookies="cookies"
        :hosts="secret.hosts"
        :removed="secret.lastUpdate?.removed"
        :expired="expired"
        :label="`Cookies in ${secret.name}`"
      />
    </div>
  </div>
</template>
