<script setup lang="ts">
/**
 * JF-1684: the folders outside its workspace that a custom agent may work in. The list is one config row, so every
 * change saves the whole of it, and nothing can be changed before it is read.
 */
import type { ApiErrorDetails, ConfigResponse } from '~/types/api'

const props = defineProps<{ agentName: string }>()

type Access = 'read' | 'change'
interface Folder { path: string, access: Access }

const folders = ref<Folder[]>([])
const loaded = ref(false)
const loadError = ref<ApiErrorDetails | null>(null)
const newPath = ref('')
const newAccess = ref<Access>('read')

const configKey = computed(() => `agent.${props.agentName}.folders`)
const { mutate, loading: saving, errorDetails: saveError } = useApiMutation()

async function load() {
  loadError.value = null
  try {
    // The whole list: a read of one key answers 404 for a list never set, and Chrome logs it.
    const { entries } = await $fetch<ConfigResponse>('/api/config')
    const stored = entries.find(e => e.key === configKey.value)?.value
    folders.value = stored ? JSON.parse(stored) as Folder[] : []
    loaded.value = true
  }
  catch (e) {
    loadError.value = apiErrorDetails(e)
  }
}

/** Shows `next` only once the server took it: it refuses a list with a folder no agent may have. */
async function save(next: Folder[]): Promise<boolean> {
  const saved = await mutate('/api/config', {
    method: 'POST',
    body: { key: configKey.value, value: JSON.stringify(next) },
  })
  if (saved === null) return false
  folders.value = next
  return true
}

async function add() {
  const path = newPath.value.trim()
  if (!path) return
  if (await save([...folders.value, { path, access: newAccess.value }])) {
    newPath.value = ''
    newAccess.value = 'read'
  }
}

async function setAccess(index: number, event: Event) {
  const select = event.target as HTMLSelectElement
  const access = select.value as Access
  if (!await save(folders.value.map((f, i) => i === index ? { ...f, access } : f))) {
    select.value = folders.value[index]!.access
  }
}

onMounted(load)
</script>

<template>
  <div
    class="bg-surface-elevated border border-border"
    data-testid="agent-folders"
  >
    <div class="px-4 py-2.5 border-b border-border">
      <span class="text-sm font-medium text-fg-strong">Folders Outside the Workspace</span>
    </div>
    <p class="px-4 py-2 text-xs text-fg-muted">
      With <code>exec</code> and <code>filesystem</code>, this agent can also work in these folders when you ask,
      and in tasks you made. When someone else messages it, it stays in its workspace.
    </p>

    <ApiErrorAlert
      v-if="loadError"
      :error="loadError"
      class="px-4 pb-3"
    />

    <template v-else-if="loaded">
      <ul
        v-if="folders.length"
        class="divide-y divide-border border-t border-border"
      >
        <li
          v-for="(folder, index) in folders"
          :key="folder.path"
          class="px-4 py-2.5 flex max-sm:flex-wrap items-center gap-3"
        >
          <span class="flex-1 min-w-0 max-sm:basis-full break-all font-mono text-xs text-fg-strong">{{ folder.path }}</span>
          <select
            :value="folder.access"
            :aria-label="`Access to ${folder.path}`"
            :disabled="saving"
            class="px-2 py-1 bg-muted border border-input text-xs text-fg-strong focus:outline-hidden disabled:opacity-50"
            @change="setAccess(index, $event)"
          >
            <option value="read">
              Read
            </option>
            <option value="change">
              Read and change
            </option>
          </select>
          <button
            type="button"
            class="text-xs px-2 py-1 border border-border text-fg-strong hover:bg-muted disabled:opacity-50"
            :aria-label="`Remove ${folder.path}`"
            :disabled="saving"
            @click="save(folders.filter((_, i) => i !== index))"
          >
            Remove
          </button>
        </li>
      </ul>

      <form
        class="px-4 py-2.5 flex max-sm:flex-wrap items-center gap-3 border-t border-border"
        @submit.prevent="add"
      >
        <input
          v-model="newPath"
          type="text"
          name="agent-folder"
          aria-label="Folder to add"
          placeholder="~/Projects/site"
          autocomplete="off"
          spellcheck="false"
          class="flex-1 min-w-0 max-sm:basis-full px-2 py-1 bg-muted border border-input text-xs text-fg-strong font-mono focus:outline-hidden"
        >
        <select
          v-model="newAccess"
          name="agent-folder-access"
          aria-label="Access to the new folder"
          class="px-2 py-1 bg-muted border border-input text-xs text-fg-strong focus:outline-hidden"
        >
          <option value="read">
            Read
          </option>
          <option value="change">
            Read and change
          </option>
        </select>
        <button
          type="submit"
          class="text-xs px-2 py-1 border border-border text-fg-strong hover:bg-muted disabled:opacity-50"
          :disabled="saving || !newPath.trim()"
        >
          Add
        </button>
      </form>
    </template>

    <ApiErrorAlert
      :error="saveError"
      class="px-4 py-2.5 border-t border-border"
    />
  </div>
</template>
