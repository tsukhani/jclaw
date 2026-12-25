<script setup lang="ts">
// JF-1518: what POST /api/providers needs before a provider can work. Models, billing and the rest stay on the card
// the new provider gets. The panel mounts this only while it is open, so closing it drops the typed key.
import { onMounted, reactive, ref, useTemplateRef } from 'vue'

const emit = defineEmits<{ created: [name: string], cancel: [] }>()

const TYPES = [
  { value: 'openai-compatible', label: 'OpenAI-compatible', placeholder: 'https://api.example.com/v1' },
  { value: 'anthropic-compatible', label: 'Anthropic-compatible', placeholder: 'https://api.anthropic.com/v1' },
  { value: 'ollama', label: 'Ollama', placeholder: 'http://localhost:11434/v1' },
] as const

const INPUT = 'flex-1 min-w-0 px-2 py-1 bg-muted border border-input text-sm text-fg-strong focus:outline-hidden'
const FIELD_LABEL = 'text-xs font-mono text-fg-muted w-48 max-sm:w-full shrink-0'
const ROW = 'flex max-sm:flex-wrap items-center gap-3'

const form = reactive({ name: '', displayName: '', type: TYPES[0].value as string, baseUrl: '', apiKey: '', local: false })
const errors = reactive<{ name?: string, baseUrl?: string }>({})
const nameInput = useTemplateRef<HTMLInputElement>('nameInput')
const baseUrlInput = useTemplateRef<HTMLInputElement>('baseUrlInput')
const saving = ref(false)
const { attempt, saveError } = useSaveAttempt()

const placeholder = computed(() => TYPES.find(t => t.value === form.type)?.placeholder)

onMounted(() => nameInput.value?.focus())

function nameProblem(name: string): string | undefined {
  if (!name) return 'Enter a name.'
  // The rule POST /api/providers applies.
  return /^[a-z0-9][a-z0-9-]{0,63}$/.test(name)
    ? undefined
    : 'Use lowercase letters, digits and hyphens, starting with a letter or digit, at most 64 characters.'
}

async function save() {
  if (saving.value) return
  const name = form.name.trim()
  const baseUrl = form.baseUrl.trim()
  errors.name = nameProblem(name)
  errors.baseUrl = baseUrl ? undefined : 'Enter the base URL.'
  if (errors.name || errors.baseUrl) {
    (errors.name ? nameInput : baseUrlInput).value?.focus()
    return
  }
  saving.value = true
  const created = await attempt(() => $fetch('/api/providers', {
    method: 'POST',
    body: {
      name,
      type: form.type,
      baseUrl,
      // A provider with no key stays inactive, so a local server that takes none stores its name, as the built-in ones do.
      apiKey: form.apiKey.trim() || (form.local ? name : ''),
      ...(form.displayName.trim() ? { displayName: form.displayName.trim() } : {}),
      ...(form.local ? { local: true } : {}),
    },
  }))
  saving.value = false
  if (created) emit('created', name)
}
</script>

<template>
  <form
    class="bg-surface-elevated border border-border divide-y divide-border"
    aria-labelledby="provider-add-title"
    data-testid="provider-add-form"
    novalidate
    @submit.prevent="save"
  >
    <h3
      id="provider-add-title"
      class="px-4 py-2.5 text-sm font-medium text-fg-strong"
    >
      Add provider
    </h3>
    <div class="px-4 py-2 space-y-1">
      <label
        for="provider-add-name"
        :class="ROW"
      >
        <span :class="FIELD_LABEL">name</span>
        <input
          id="provider-add-name"
          ref="nameInput"
          v-model="form.name"
          type="text"
          autocomplete="off"
          autocapitalize="none"
          spellcheck="false"
          placeholder="my-provider"
          required
          :aria-invalid="!!errors.name"
          :aria-describedby="errors.name ? 'provider-add-name-error' : 'provider-add-name-hint'"
          :class="INPUT"
        >
      </label>
      <p
        v-if="errors.name"
        id="provider-add-name-error"
        class="text-xs text-danger sm:ml-51"
      >
        {{ errors.name }}
      </p>
      <p
        v-else
        id="provider-add-name-hint"
        class="text-xs text-fg-muted sm:ml-51"
      >
        Settings and agents refer to the provider by this name, and it cannot change later.
      </p>
    </div>
    <div class="px-4 py-2">
      <label
        for="provider-add-display-name"
        :class="ROW"
      >
        <span :class="FIELD_LABEL">displayName (optional)</span>
        <input
          id="provider-add-display-name"
          v-model="form.displayName"
          type="text"
          autocomplete="off"
          maxlength="64"
          placeholder="My Provider"
          :class="INPUT"
        >
      </label>
    </div>
    <div class="px-4 py-2">
      <label
        for="provider-add-type"
        :class="ROW"
      >
        <span :class="FIELD_LABEL">type</span>
        <select
          id="provider-add-type"
          v-model="form.type"
          :class="INPUT"
        >
          <option
            v-for="t in TYPES"
            :key="t.value"
            :value="t.value"
          >
            {{ t.label }}
          </option>
        </select>
      </label>
    </div>
    <div class="px-4 py-2 space-y-1">
      <label
        for="provider-add-base-url"
        :class="ROW"
      >
        <span :class="FIELD_LABEL">baseUrl</span>
        <input
          id="provider-add-base-url"
          ref="baseUrlInput"
          v-model="form.baseUrl"
          type="url"
          autocomplete="off"
          spellcheck="false"
          :placeholder="placeholder"
          required
          :aria-invalid="!!errors.baseUrl"
          :aria-describedby="errors.baseUrl ? 'provider-add-base-url-error' : undefined"
          :class="INPUT"
        >
      </label>
      <p
        v-if="errors.baseUrl"
        id="provider-add-base-url-error"
        class="text-xs text-danger sm:ml-51"
      >
        {{ errors.baseUrl }}
      </p>
    </div>
    <div class="px-4 py-2 space-y-1">
      <label
        for="provider-add-local"
        :class="ROW"
      >
        <span :class="FIELD_LABEL">local</span>
        <input
          id="provider-add-local"
          v-model="form.local"
          type="checkbox"
          aria-describedby="provider-add-local-hint"
        >
      </label>
      <p
        id="provider-add-local-hint"
        class="text-xs text-fg-muted sm:ml-51"
      >
        Tick this only for a server you host yourself. Memory features may then send it your memories.
      </p>
    </div>
    <div class="px-4 py-2 space-y-1">
      <div :class="ROW">
        <span :class="FIELD_LABEL">apiKey</span>
        <SecretField
          v-model="form.apiKey"
          form
          :saved="false"
          input-id="provider-add-api-key"
          label="apiKey"
          :input-class="INPUT"
          :input-attrs="{ 'aria-describedby': 'provider-add-api-key-hint' }"
        />
      </div>
      <p
        id="provider-add-api-key-hint"
        class="text-xs text-fg-muted sm:ml-51"
      >
        {{ form.local
          ? 'Leave this empty if your server needs no key.'
          : 'You can add this later on the provider’s card. Until then the provider stays inactive.' }}
      </p>
    </div>
    <ApiErrorAlert
      :error="saveError"
      class="px-4 py-2.5"
    />
    <div class="px-4 py-2.5 flex items-center justify-end gap-3">
      <button
        type="button"
        class="px-3 py-1.5 text-sm text-fg-muted hover:text-fg-strong transition-colors"
        data-testid="provider-add-cancel"
        @click="emit('cancel')"
      >
        Cancel
      </button>
      <button
        type="submit"
        class="px-3 py-1.5 text-sm border border-border bg-surface-elevated text-fg-primary hover:bg-muted transition-colors disabled:opacity-50"
        :disabled="saving"
        data-testid="provider-add-save"
      >
        {{ saving ? 'Saving…' : 'Save' }}
      </button>
    </div>
  </form>
</template>
