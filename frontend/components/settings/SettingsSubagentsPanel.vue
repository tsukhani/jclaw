<script setup lang="ts">
// Subagents settings panel (JCLAW-266, moved in JCLAW-680). Recursion caps for
// the subagent_spawn tool, agent_spawn's hand-off budget (JF-164), whether a
// run the agent did not wait for wakes it (JF-206) and the
// pinned subagent model; the coding-harness
// rows live in SettingsCodingPanel. Reads the shared config store +
// provider-model catalog; derives agent routing from its own (Nuxt-deduped)
// /api/agents fetch.
import {
  CheckIcon,
  PencilIcon,
  XMarkIcon,
} from '@heroicons/vue/24/outline'
import type { Agent } from '~/types/api'

const providerLabelOf = useProviderLabels()
const providerChoiceOf = useProviderChoiceLabels()

const { configData, saving, refresh, getProviderModels } = useSettingsConfig()

const { data: agentsList } = await useFetch<Agent[]>('/api/agents')

// JCLAW-229: image-generation-only providers are NOT chat LLM providers — their
// keys are set in the Image Generation section, so skip them when listing the
// providers the subagent-model picker can choose from.
const IMAGE_ONLY_PROVIDERS = new Set(['bfl', 'replicate'])

// Distinct LLM-provider names configured in the Config DB (provider.<name>.*),
// minus the image-only providers. Built directly from the config store.
const availableProviderNames = computed(() => {
  const names = new Set<string>()
  for (const e of configData.value?.entries ?? []) {
    if (!e.key.startsWith('provider.')) continue
    const name = e.key.split('.')[1]!
    if (IMAGE_ONLY_PROVIDERS.has(name)) continue
    names.add(name)
  }
  return [...names]
})

// JCLAW-266: subagent recursion caps. DB-backed via ConfigService so the
// Settings page can edit them at runtime without a restart. Defaults
// mirror the Java-side fallbacks in SubagentSpawnTool.
const subagentMaxDepth = computed(() => {
  const entries = configData.value?.entries ?? []
  return entries.find(e => e.key === 'subagent.maxDepth')?.value ?? '1'
})

const subagentMaxChildrenPerParent = computed(() => {
  const entries = configData.value?.entries ?? []
  return entries.find(e => e.key === 'subagent.maxChildrenPerParent')?.value ?? '5'
})

// The fallback mirrors AgentSpawnTool.DEFAULT_MAX_HAND_OFFS.
const subagentMaxHandOffs = computed(() => {
  const entries = configData.value?.entries ?? []
  return entries.find(e => e.key === 'subagent.maxHandOffs')?.value ?? '10'
})

// JCLAW-812: global defaults for the per-call subagent_spawn runTimeoutSeconds
// and subagent_yield timeoutSeconds args, so operators aren't stuck repeating
// them on every call. Call-site values still override. Fallbacks mirror the
// Java-side defaults (300s each).
const subagentDefaultRunTimeout = computed(() => {
  const entries = configData.value?.entries ?? []
  return entries.find(e => e.key === 'subagent.defaultRunTimeoutSeconds')?.value ?? '300'
})

const subagentDefaultYieldTimeout = computed(() => {
  const entries = configData.value?.entries ?? []
  return entries.find(e => e.key === 'subagent.defaultYieldTimeoutSeconds')?.value ?? '300'
})

// Absent reads as off, as ConfigService.getBoolean's default does on the read side.
const wakesOnCompletion = computed(() => {
  const entries = configData.value?.entries ?? []
  return (entries.find(e => e.key === 'subagent.wakeOnCompletion')?.value ?? '').trim().toLowerCase() === 'true'
})

const editingSubagentField = ref<string | null>(null)
const subagentFieldEdit = ref('')

const { saveError, attempt } = useSaveAttempt()

async function saveSubagentField(configKey: string, value: string) {
  saving.value = true
  if (await attempt(async () => {
    await $fetch('/api/config', { method: 'POST', body: { key: configKey, value } })
  })) {
    editingSubagentField.value = null
    refresh()
  }
  saving.value = false
}

async function toggleWakeOnCompletion() {
  await saveSubagentField('subagent.wakeOnCompletion', wakesOnCompletion.value ? 'false' : 'true')
}

// JCLAW-422: subagent model. Unset (the default) = inherit the conversation's
// model — your agent's default unless you switch mid-chat. A specific value
// pins ALL fan-outs to that model (e.g. a cheaper one for large evaluations).
const subagentModelValue = computed(() => {
  const entries = configData.value?.entries ?? []
  const p = entries.find(e => e.key === 'subagent.modelProvider')?.value
  const m = entries.find(e => e.key === 'subagent.modelId')?.value
  return p && m ? `${p}::${m}` : ''
})

const subagentInheritLabel = computed(() => {
  const a = agentsList.value?.find(x => x.isMain) ?? agentsList.value?.[0]
  return a ? `${providerLabelOf(a.modelProvider)} / ${a.modelId}` : 'the agent default'
})

const subagentModelOptions = computed(() => [
  { value: '', label: `Conversation default (inherit — ${subagentInheritLabel.value})` },
  ...providerModelOptions(availableProviderNames.value, getProviderModels, providerChoiceOf),
])

async function saveSubagentModel(value: string) {
  saving.value = true
  await attempt(async () => {
    if (value) {
      const sep = value.indexOf('::')
      await $fetch('/api/config', { method: 'POST', body: { key: 'subagent.modelProvider', value: value.slice(0, sep) } })
      await $fetch('/api/config', { method: 'POST', body: { key: 'subagent.modelId', value: value.slice(sep + 2) } })
    }
    else {
      await $fetch('/api/config/subagent.modelProvider', { method: 'DELETE' })
      await $fetch('/api/config/subagent.modelId', { method: 'DELETE' })
    }
  })
  await refresh()
  saving.value = false
}
</script>

<template>
  <!-- Subagents (JCLAW-266) -->
  <div class="mb-6 space-y-4">
    <h2 class="text-sm font-medium text-fg-muted">
      Subagents
    </h2>
    <p class="text-xs text-fg-muted">
      Recursion caps for the <span class="font-mono">subagent_spawn</span> tool,
      and the hand-off budget for <span class="font-mono">agent_spawn</span>.
      <span class="font-mono">maxDepth</span> bounds how deep the parent-child
      chain of subagents may go (1 = top-level agents may spawn, grandchildren
      refused); an agent that was handed work starts at the top again for its
      own subagents. <span class="font-mono">maxChildrenPerParent</span> bounds
      how many concurrent <span class="font-mono">RUNNING</span> children,
      subagents and hand-offs together, a single parent may have in flight.
      <span class="font-mono">maxHandOffs</span> bounds how many hand-offs one
      turn may start, counting every hand-off down the chain. On violation the tool emits
      <span class="font-mono">SUBAGENT_LIMIT_EXCEEDED</span> and returns a
      plain-text refusal to the model. The two
      <span class="font-mono">default…TimeoutSeconds</span> rows set the fallback
      timeouts a spawn / yield uses when its own arg is omitted — a call-site
      value still overrides. <span class="font-mono">wakeOnCompletion</span>
      decides whether a run the agent did not wait for wakes it when it ends.
      Changes apply live; no restart needed.
    </p>
    <div class="bg-surface-elevated border border-border">
      <div class="divide-y divide-border">
        <div class="px-4 py-2.5 flex max-sm:flex-wrap items-center gap-3">
          <span class="text-xs font-mono text-fg-muted w-56 max-sm:w-full shrink-0 flex items-center gap-1.5">
            maxDepth
            <InfoTip
              label="About maxDepth"
              content-class="w-64 font-mono"
            >
              Max recursion depth for subagent_spawn. 1 = only top-level agents may spawn; a subagent trying to spawn its own is refused. An agent that agent_spawn hands work to is a top-level agent, so its own subagents count from 0.
            </InfoTip>
          </span>
          <template v-if="editingSubagentField === 'maxDepth'">
            <input
              v-model="subagentFieldEdit"
              type="number"
              min="1"
              max="32"
              aria-label="Max recursion depth"
              class="w-24 px-2 py-1 bg-muted border border-input text-sm text-fg-strong font-mono focus:outline-hidden"
            >
            <button
              class="p-1 text-fg-muted hover:text-emerald-700 dark:hover:text-emerald-400 transition-colors"
              title="Save"
              @click="saveSubagentField('subagent.maxDepth', subagentFieldEdit)"
            >
              <CheckIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Cancel"
              @click="editingSubagentField = null"
            >
              <XMarkIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
          <template v-else>
            <span class="flex-1 text-sm text-fg-primary font-mono">{{ subagentMaxDepth }}</span>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Edit"
              @click="editingSubagentField = 'maxDepth'; subagentFieldEdit = subagentMaxDepth"
            >
              <PencilIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
        </div>
        <div class="px-4 py-2.5 flex max-sm:flex-wrap items-center gap-3">
          <span class="text-xs font-mono text-fg-muted w-56 max-sm:w-full shrink-0 flex items-center gap-1.5">
            maxChildrenPerParent
            <InfoTip
              label="About maxChildrenPerParent"
              content-class="w-64 font-mono"
            >
              Max concurrent RUNNING children per parent. Counted per direct parent, not across the whole subtree. The (N+1)th spawn from the same parent is refused while N children are in flight.
            </InfoTip>
          </span>
          <template v-if="editingSubagentField === 'maxChildrenPerParent'">
            <input
              v-model="subagentFieldEdit"
              type="number"
              min="1"
              max="64"
              aria-label="Max concurrent children per parent"
              class="w-24 px-2 py-1 bg-muted border border-input text-sm text-fg-strong font-mono focus:outline-hidden"
            >
            <button
              class="p-1 text-fg-muted hover:text-emerald-700 dark:hover:text-emerald-400 transition-colors"
              title="Save"
              @click="saveSubagentField('subagent.maxChildrenPerParent', subagentFieldEdit)"
            >
              <CheckIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Cancel"
              @click="editingSubagentField = null"
            >
              <XMarkIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
          <template v-else>
            <span class="flex-1 text-sm text-fg-primary font-mono">{{ subagentMaxChildrenPerParent }}</span>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Edit"
              @click="editingSubagentField = 'maxChildrenPerParent'; subagentFieldEdit = subagentMaxChildrenPerParent"
            >
              <PencilIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
        </div>
        <div class="px-4 py-2.5 flex max-sm:flex-wrap items-center gap-3">
          <span class="text-xs font-mono text-fg-muted w-56 max-sm:w-full shrink-0 flex items-center gap-1.5">
            maxHandOffs
            <InfoTip
              label="About maxHandOffs"
              content-class="w-64 font-mono"
            >
              Max agent_spawn hand-offs one turn may start, counting every hand-off down the chain, a second visit to the same agent included. The next one is refused, and the agent replies with what it has.
            </InfoTip>
          </span>
          <template v-if="editingSubagentField === 'maxHandOffs'">
            <input
              v-model="subagentFieldEdit"
              type="number"
              min="1"
              max="100"
              aria-label="Max hand-offs per turn"
              class="w-24 px-2 py-1 bg-muted border border-input text-sm text-fg-strong font-mono focus:outline-hidden"
            >
            <button
              class="p-1 text-fg-muted hover:text-emerald-700 dark:hover:text-emerald-400 transition-colors"
              title="Save"
              @click="saveSubagentField('subagent.maxHandOffs', subagentFieldEdit)"
            >
              <CheckIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Cancel"
              @click="editingSubagentField = null"
            >
              <XMarkIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
          <template v-else>
            <span class="flex-1 text-sm text-fg-primary font-mono">{{ subagentMaxHandOffs }}</span>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Edit"
              @click="editingSubagentField = 'maxHandOffs'; subagentFieldEdit = subagentMaxHandOffs"
            >
              <PencilIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
        </div>
        <!-- JCLAW-812: global default for subagent_spawn runTimeoutSeconds.
             A call-site value overrides; must be positive. -->
        <div class="px-4 py-2.5 flex max-sm:flex-wrap items-center gap-3">
          <span class="text-xs font-mono text-fg-muted w-56 max-sm:w-full shrink-0 flex items-center gap-1.5">
            defaultRunTimeoutSeconds
            <InfoTip
              label="About defaultRunTimeoutSeconds"
              content-class="w-64 font-mono"
            >
              Default idle budget (seconds of inactivity) for subagent_spawn when the call omits runTimeoutSeconds. A call-site value overrides. Must be positive.
            </InfoTip>
          </span>
          <template v-if="editingSubagentField === 'defaultRunTimeout'">
            <input
              v-model="subagentFieldEdit"
              type="number"
              min="1"
              max="86400"
              aria-label="Default run timeout seconds"
              class="w-24 px-2 py-1 bg-muted border border-input text-sm text-fg-strong font-mono focus:outline-hidden"
            >
            <button
              class="p-1 text-fg-muted hover:text-emerald-700 dark:hover:text-emerald-400 transition-colors"
              title="Save"
              @click="saveSubagentField('subagent.defaultRunTimeoutSeconds', subagentFieldEdit)"
            >
              <CheckIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Cancel"
              @click="editingSubagentField = null"
            >
              <XMarkIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
          <template v-else>
            <span class="flex-1 text-sm text-fg-primary font-mono">{{ subagentDefaultRunTimeout }}</span>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Edit"
              @click="editingSubagentField = 'defaultRunTimeout'; subagentFieldEdit = subagentDefaultRunTimeout"
            >
              <PencilIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
        </div>
        <!-- JCLAW-812: global default for subagent_yield timeoutSeconds.
             A call-site value overrides; 0 disables the yield watchdog. -->
        <div class="px-4 py-2.5 flex max-sm:flex-wrap items-center gap-3">
          <span class="text-xs font-mono text-fg-muted w-56 max-sm:w-full shrink-0 flex items-center gap-1.5">
            defaultYieldTimeoutSeconds
            <InfoTip
              label="About defaultYieldTimeoutSeconds"
              content-class="w-64 font-mono"
            >
              Default resume budget (seconds) for subagent_yield when the call omits timeoutSeconds. A call-site value overrides. Set 0 to disable the yield watchdog — the parent waits until the child ends via its own runTimeoutSeconds.
            </InfoTip>
          </span>
          <template v-if="editingSubagentField === 'defaultYieldTimeout'">
            <input
              v-model="subagentFieldEdit"
              type="number"
              min="0"
              max="3600"
              aria-label="Default yield timeout seconds"
              class="w-24 px-2 py-1 bg-muted border border-input text-sm text-fg-strong font-mono focus:outline-hidden"
            >
            <button
              class="p-1 text-fg-muted hover:text-emerald-700 dark:hover:text-emerald-400 transition-colors"
              title="Save"
              @click="saveSubagentField('subagent.defaultYieldTimeoutSeconds', subagentFieldEdit)"
            >
              <CheckIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Cancel"
              @click="editingSubagentField = null"
            >
              <XMarkIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
          <template v-else>
            <span class="flex-1 text-sm text-fg-primary font-mono">{{ subagentDefaultYieldTimeout }}</span>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Edit"
              @click="editingSubagentField = 'defaultYieldTimeout'; subagentFieldEdit = subagentDefaultYieldTimeout"
            >
              <PencilIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
        </div>
        <div class="px-4 py-2.5 flex max-sm:flex-wrap items-center gap-3">
          <span class="text-xs font-mono text-fg-muted w-56 max-sm:w-full shrink-0 flex items-center gap-1.5">
            wakeOnCompletion
            <InfoTip
              label="About wakeOnCompletion"
              content-class="w-72 font-mono"
            >
              On: a subagent or coding run the agent did not wait for with subagent_yield wakes it when the run ends, as one it waited for does. The agent reads the result as its next message and replies in the chat. Off: the result shows in the chat's Background section and as a card in the chat, and arrives as a message on Telegram, Slack or WhatsApp. The agent reads it as its own earlier reply, and nothing wakes it.
            </InfoTip>
          </span>
          <button
            role="switch"
            :aria-checked="wakesOnCompletion"
            aria-label="Wake the agent when any run ends"
            :title="wakesOnCompletion
              ? 'Wake the agent only for a run it waited for'
              : 'Wake the agent when any run ends'"
            :class="wakesOnCompletion ? 'bg-emerald-600 hover:bg-emerald-700 dark:hover:bg-emerald-600' : 'bg-muted hover:bg-muted ring-1 ring-inset ring-input dark:ring-0'"
            class="relative w-9 h-5 shrink-0 rounded-full transition-colors"
            @click="toggleWakeOnCompletion"
          >
            <span
              :class="wakesOnCompletion ? 'translate-x-4' : 'translate-x-0.5'"
              class="block w-4 h-4 bg-white rounded-full transition-transform"
            />
          </button>
          <span class="text-sm text-fg-primary font-mono">{{ wakesOnCompletion ? 'true' : 'false' }}</span>
        </div>
        <!-- JCLAW-422: model subagents run on. Default (inherit) tracks the
             conversation's model; a specific value pins all fan-outs. -->
        <div class="px-4 py-2.5 flex max-sm:flex-wrap items-center gap-3">
          <span class="text-xs font-mono text-fg-muted w-56 max-sm:w-full shrink-0 flex items-center gap-1.5">
            model
            <InfoTip
              label="About model"
              content-class="w-72 font-mono"
            >
              Model subagents run on. "Conversation default" inherits the model your chat is using (your agent default unless you switch mid-chat). Pick a specific model to pin every fan-out to it — e.g. a cheaper model for large evaluations.
            </InfoTip>
          </span>
          <SearchableSelect
            :model-value="subagentModelValue"
            :options="subagentModelOptions"
            placeholder="Choose a model"
            label="Subagent model"
            search-label="Type to filter models"
            empty-text="No matching models."
            content-class="font-mono"
            class="flex-1 min-w-0 px-2 py-1 bg-muted border border-input text-sm text-fg-strong font-mono focus:outline-hidden"
            @update:model-value="saveSubagentModel"
          />
        </div>
      </div>
      <ApiErrorAlert
        :error="saveError"
        class="px-4 py-2.5 border-t border-border"
      />
    </div>
  </div>
</template>
