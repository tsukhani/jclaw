<script setup lang="ts">
import type { Conversation, ConversationLink } from '~/types/api'

const props = defineProps<{
  conversationId: number
  links: ConversationLink[]
}>()

const emit = defineEmits<{
  /** The conversation's links as the server answered after a link or an unlink. */
  'update:links': [links: ConversationLink[]]
}>()

const MAX_RESULTS = 8
// Asked for more than shown: this conversation and the ones already linked are left out of the answer.
const SEARCH_LIMIT = 30

const query = ref('')
const results = ref<Conversation[]>([])
const rejected = ref<string | null>(null)
const searches = useLatestRequest()
const { mutate, loading, errorDetails } = useApiMutation()

function nameOf(name: string | null | undefined): string {
  return name || 'Untitled'
}

watch(query, async (typed) => {
  const request = searches.begin()
  const name = typed.trim()
  if (!name) {
    results.value = []
    return
  }
  try {
    const rows = await $fetch<Conversation[]>('/api/conversations', { query: { name, limit: SEARCH_LIMIT } })
    if (!searches.isCurrent(request)) return
    const linked = new Set(props.links.map(l => l.id))
    results.value = (rows ?? []).filter(c => c.id !== props.conversationId && !linked.has(c.id)).slice(0, MAX_RESULTS)
  }
  catch {
    if (searches.isCurrent(request)) results.value = []
  }
})

async function change(otherId: number, method: 'PUT' | 'DELETE', failure: string): Promise<boolean> {
  if (loading.value) return false
  rejected.value = null
  const res = await mutate<{ links: ConversationLink[] }>(
    `/api/conversations/${props.conversationId}/links/${otherId}`, { method })
  if (res === null) {
    rejected.value = errorDetails.value?.message ?? failure
    return false
  }
  emit('update:links', res.links)
  return true
}

async function link(other: Conversation) {
  if (await change(other.id, 'PUT', 'Could not link those conversations.')) {
    query.value = ''
    results.value = []
  }
}

function unlink(other: ConversationLink) {
  void change(other.id, 'DELETE', 'Could not unlink those conversations.')
}
</script>

<template>
  <section aria-labelledby="linked-conversations-heading">
    <h2
      id="linked-conversations-heading"
      class="text-xs font-medium uppercase tracking-wider text-fg-muted"
    >
      Linked conversations
    </h2>
    <p
      v-if="!links.length"
      class="mt-1 text-sm text-fg-muted"
    >
      None yet.
    </p>
    <ul
      v-else
      class="mt-1 divide-y divide-border"
    >
      <li
        v-for="other in links"
        :key="other.id"
        class="flex items-center justify-between gap-3 py-1.5"
        data-testid="conversation-link"
      >
        <div class="flex min-w-0 items-center gap-2">
          <NuxtLink
            :to="`/conversations/${other.id}`"
            class="truncate text-sm text-fg-primary hover:underline"
          >
            {{ nameOf(other.name) }}
          </NuxtLink>
          <span class="shrink-0 text-xs text-fg-muted">{{ other.agentName }} · {{ other.channel }}</span>
          <span
            v-if="other.implicit"
            class="shrink-0 px-1.5 py-0.5 bg-muted text-xs text-fg-muted rounded-sm"
            title="A side conversation stays linked to the conversation it started from."
            data-testid="implicit-link"
          >side link</span>
        </div>
        <button
          v-if="!other.implicit"
          type="button"
          class="shrink-0 text-fg-muted hover:text-fg-strong"
          :aria-label="`Unlink ${nameOf(other.name)}`"
          :disabled="loading"
          @click="unlink(other)"
        >
          ×
        </button>
      </li>
    </ul>
    <input
      v-model="query"
      type="search"
      name="link-search"
      aria-label="Find a conversation to link"
      placeholder="Link a conversation: type its name…"
      class="mt-2 w-full max-w-sm bg-transparent border-b border-border px-0.5 py-1 text-sm text-fg-strong placeholder-fg-muted focus:outline-hidden focus:border-ring"
    >
    <ul
      v-if="results.length"
      class="mt-1 max-w-sm border border-border bg-surface-elevated"
      aria-label="Conversations to link"
    >
      <li
        v-for="candidate in results"
        :key="candidate.id"
      >
        <button
          type="button"
          class="flex w-full items-center justify-between gap-3 px-2 py-1.5 text-left text-sm text-fg-primary hover:bg-muted"
          :aria-label="`Link ${nameOf(candidate.preview)}`"
          :disabled="loading"
          @click="link(candidate)"
        >
          <span class="truncate">{{ nameOf(candidate.preview) }}</span>
          <span class="shrink-0 text-xs text-fg-muted">{{ candidate.agentName }} · {{ candidate.channelType }}</span>
        </button>
      </li>
    </ul>
    <p
      v-if="rejected"
      role="alert"
      class="mt-1 text-xs text-danger"
    >
      {{ rejected }}
    </p>
  </section>
</template>
