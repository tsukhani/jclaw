<script setup lang="ts">
// Coding settings panel: the external coding-harness (ACP) surface — the harness
// command, the harnesses detected on this host, and the model the harness runs
// with. Split out of the Subagents panel, which keeps the recursion caps.
import {
  CheckIcon,
  PencilIcon,
  XMarkIcon,
} from '@heroicons/vue/24/outline'
import { APP_EFFORT_KEY, appEffort, EFFORT_LEVELS, OWN_EFFORT } from '~/utils/app-effort'

const providerLabelOf = useProviderChoiceLabels()

const { configData, saving, refresh, getProviderModels } = useSettingsConfig()

// JCLAW-229: image-generation-only providers are NOT chat LLM providers — their
// keys are set in the Image Generation section, so skip them when listing the
// providers the harness-model picker can choose from.
const IMAGE_ONLY_PROVIDERS = new Set(['bfl', 'replicate'])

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

const acpModelOptions = computed(() => [
  { value: '', label: 'Harness default (the CLI\'s own model and login)' },
  ...(acpModelValue.value.startsWith('::')
    ? [{ value: acpModelValue.value, label: `${acpModelValue.value.slice(2)} (no provider)` }]
    : []),
  ...providerModelOptions(availableProviderNames.value, getProviderModels, providerLabelOf),
])

// JCLAW-499: external-harness (ACP) runtime command. Empty = disabled
// (runtime="acp" spawns are refused until set). Operator-set only.
const subagentAcpCommand = computed(() => {
  const entries = configData.value?.entries ?? []
  return entries.find(e => e.key === 'subagent.acp.command')?.value ?? ''
})

// Both normalized the way the backend reads them, so an unknown value shows what actually runs.
const acpSandboxValue = computed(() => {
  const raw = configData.value?.entries?.find(e => e.key === 'subagent.acp.sandbox')?.value
  const v = (raw ?? '').trim().toLowerCase()
  return v === 'true' || v === 'untrusted' ? v : 'false'
})
const acpModeValue = computed(() => {
  const raw = configData.value?.entries?.find(e => e.key === 'subagent.acp.mode')?.value
  const v = (raw ?? '').trim().toLowerCase()
  return v === 'json' || v === 'rpc' ? v : 'batch'
})

const appEffortValue = computed(() => appEffort(configData.value?.entries))

// The directory coding-run folders are created in; unset is each agent's own workspace.
const DEFAULT_WORKDIR_LABEL = 'workspace/<agent>/coding (default)'
const acpWorkdirValue = computed(() => {
  const raw = configData.value?.entries?.find(e => e.key === 'subagent.acp.workdir')?.value
  return (raw ?? '').trim()
})

// Lazy: the backend probes the sandbox binary, which must not suspend the panel.
const { data: sandboxData } = useLazyFetch<{ available: boolean, mechanism: string, reason: string }>('/api/sandbox')

const editingField = ref<string | null>(null)
const fieldEdit = ref('')

// What a runtime="acp" spawn actually launches under the current config. Derived
// on the backend (AcpCommandPreview) because the per-harness model flags, and
// whether an ACP adapter replaces the command, are only knowable there. Lazy:
// it probes the adapter binary, so a slow probe must not suspend the panel.
interface CommandPreview {
  command: string
  harness: string
  effective: string
  env: string[]
  rejection: string | null
  acpAdapter: boolean
  /** The permission mode JClaw starts the harness in whatever its own settings say (JF-1249), or null where it leaves it. */
  permissionMode?: string | null
}
const { data: previewData, refresh: refreshPreview }
  = useLazyFetch<CommandPreview>('/api/subagents/acp-command')

// Only worth showing when the launch differs from the stored command — a bare
// harness with no override would just repeat the row above it.
const launch = computed(() => {
  const p = previewData.value
  if (!p || !p.command) return null
  return p.effective !== p.command || p.env.length > 0 || !!p.rejection || !!p.permissionMode ? p : null
})

// Auto-detect the ACP coding harnesses installed on the host.
// The probe shells out per binary, so use useLazyFetch — a slow/hung probe must
// never suspend the panel. Re-probed only on Settings (re)open.
interface DetectedHarness {
  id: string
  name: string
  command: string
  harness: string // the subagent.acp.harness adapter id to write (generic for custom)
  available: boolean
  reason: string
  custom: boolean
  acpSupport: string // native | adapter | adapter-missing | none
  acpDetail: string // tooltip: the ACP command, or the adapter install hint
}
const { data: harnessData, pending: harnessPending, refresh: refreshHarnesses }
  = useLazyFetch<{ harnesses: DetectedHarness[] }>('/api/subagents/acp-harnesses')
const detectedHarnesses = computed(() => harnessData.value?.harnesses ?? [])

// ACP-support badge per chip: shows whether the harness speaks ACP natively,
// via a detected adapter, via an adapter that still needs installing, or not at
// all (stdin/stdout fallback). Mirrors codingStepKind's map in useCodingRunSteps.
const STDIO_BADGE = { label: 'stdin/stdout', cls: 'text-fg-muted border-border' }
const ACP_BADGE: Record<string, { label: string, cls: string }> = {
  'native': { label: 'ACP native', cls: 'text-emerald-800 dark:text-emerald-400 border-emerald-500/40 bg-emerald-500/10' },
  'adapter': { label: 'ACP · adapter', cls: 'text-sky-700 dark:text-sky-400 border-sky-500/40 bg-sky-500/10' },
  'adapter-missing': { label: 'ACP · adapter', cls: 'text-amber-800 dark:text-amber-400 border-amber-500/40 bg-amber-500/10' },
  'none': STDIO_BADGE,
}
function acpBadge(h: DetectedHarness) {
  return ACP_BADGE[h.acpSupport] ?? STDIO_BADGE
}

const { saveError, attempt } = useSaveAttempt()

async function saveField(configKey: string, value: string) {
  saving.value = true
  const saved = await attempt(async () => {
    await $fetch('/api/config', { method: 'POST', body: { key: configKey, value } })
  })
  if (saved) {
    editingField.value = null
    refresh()
    await refreshPreview()
  }
  saving.value = false
}

// One click fills both the command and the adapter id so runtime="acp" is ready.
async function useHarness(h: DetectedHarness) {
  saving.value = true
  const saved = await attempt(async () => {
    await $fetch('/api/config', { method: 'POST', body: { key: 'subagent.acp.command', value: h.command } })
    await $fetch('/api/config', { method: 'POST', body: { key: 'subagent.acp.harness', value: h.harness } })
  })
  // The command and adapter writes can half-land: show what was saved, not what was there before.
  await refresh()
  if (saved) {
    editingField.value = null
    await refreshPreview()
  }
  saving.value = false
}

// Border/text styling for a chip: muted when unavailable, emerald when it's the
// currently-active command, neutral-with-hover otherwise. An unavailable chip's
// disabled button dims itself, not the chip, so its still-enabled remove × keeps 3:1.
function chipClass(h: DetectedHarness): string {
  if (!h.available) return 'border-border text-fg-muted'
  if (subagentAcpCommand.value === h.command) {
    return 'border-emerald-500 text-emerald-700 dark:text-emerald-400 bg-emerald-500/10'
  }
  return 'border-input text-fg-primary hover:border-emerald-500'
}

// Add a custom harness: submit the command, JClaw probes whether its binary
// resolves on PATH, and on success it's persisted + shown as a new chip.
const customCommandInput = ref('')
const customError = ref('')
const { mutate: mutateCustomHarness, loading: addingCustom, error: customMutationError } = useApiMutation()

async function addCustomHarness() {
  const cmd = customCommandInput.value.trim()
  if (!cmd) return
  customError.value = ''
  const res = await mutateCustomHarness<DetectedHarness>('/api/subagents/acp-harnesses', {
    method: 'POST', body: { command: cmd },
  })
  if (res === null) {
    customError.value = customMutationError.value ?? 'Request failed'
  }
  else if (res.available) {
    customCommandInput.value = ''
    await refreshHarnesses()
  }
  else {
    customError.value = res.reason || 'That command’s binary was not found on PATH.'
  }
}

async function removeCustomHarness(command: string) {
  if (await attempt(async () => {
    await $fetch('/api/subagents/acp-harnesses', { method: 'DELETE', query: { command } })
  })) await refreshHarnesses()
}

// Model the acp coding harness runs with instead of its own default. Unset (the
// default) leaves the harness on its own model and login; a specific value is
// bound per harness on the backend (claude/codex: endpoint + model; pi/gemini/opencode:
// model only). A per-spawn modelProvider/modelId still overrides it. A model with no
// provider, as main saves one for those three, reads `::<model>`, and runs use it.
const acpModelValue = computed(() => {
  const entries = configData.value?.entries ?? []
  const p = entries.find(e => e.key === 'subagent.acp.modelProvider')?.value?.trim() ?? ''
  const m = entries.find(e => e.key === 'subagent.acp.modelId')?.value?.trim()
  return m ? `${p}::${m}` : ''
})

async function saveAcpModel(value: string) {
  // The one option with no provider is the model already stored.
  if (value.startsWith('::')) return
  saving.value = true
  const saved = await attempt(async () => {
    if (value) {
      const sep = value.indexOf('::')
      await $fetch('/api/config', { method: 'POST', body: { key: 'subagent.acp.modelProvider', value: value.slice(0, sep) } })
      await $fetch('/api/config', { method: 'POST', body: { key: 'subagent.acp.modelId', value: value.slice(sep + 2) } })
    }
    else {
      await $fetch('/api/config/subagent.acp.modelProvider', { method: 'DELETE' })
      await $fetch('/api/config/subagent.acp.modelId', { method: 'DELETE' })
    }
  })
  await refresh()
  if (saved) await refreshPreview()
  saving.value = false
}
</script>

<template>
  <div class="mb-6 space-y-4">
    <h2 class="text-sm font-medium text-fg-muted">
      Coding
    </h2>
    <p class="text-xs text-fg-muted">
      The external coding harness <span class="font-mono">subagent_spawn</span>
      drives for <span class="font-mono">runtime="acp"</span> children — a CLI
      such as Claude Code, Codex or Gemini CLI running on this host.
      <span class="font-mono">acp.command</span> is the harness to launch (empty
      refuses every <span class="font-mono">runtime="acp"</span> spawn),
      <span class="font-mono">detected</span> fills it from what's installed, and
      <span class="font-mono">acp.model</span> points the harness at a JClaw
      provider instead of its own login. <span class="font-mono">acp.sandbox</span>
      confines a run's writes to its session directory, and
      <span class="font-mono">acp.mode</span> picks how JClaw talks to the
      harness. Recursion caps and the native subagent
      model live in Subagents. Changes apply live; no restart needed.
    </p>
    <div class="bg-surface-elevated border border-border">
      <div class="divide-y divide-border">
        <!-- JCLAW-499: external-harness (ACP) runtime command. Empty disables
             runtime="acp" subagents; the harness is operator-set, never model-supplied. -->
        <div class="px-4 py-2.5 flex max-sm:flex-wrap items-start gap-3">
          <span class="text-xs font-mono text-fg-muted w-48 max-sm:w-full shrink-0 flex items-center gap-1.5 pt-1">
            acp.command
            <InfoTip
              label="About acp.command"
              content-class="w-72 font-mono"
            >
              External agent harness for runtime="acp" subagents — e.g. "claude -p" or "codex exec". The task is sent on stdin and stdout becomes the reply. Empty disables ACP (runtime="acp" spawns are refused). Operator-set only; never model-supplied.
            </InfoTip>
          </span>
          <template v-if="editingField === 'acpCommand'">
            <input
              v-model="fieldEdit"
              type="text"
              placeholder="(disabled)"
              aria-label="ACP harness command"
              class="flex-1 min-w-0 px-2 py-1 bg-muted border border-input text-sm text-fg-strong font-mono focus:outline-hidden"
            >
            <button
              class="p-1 text-fg-muted hover:text-emerald-700 dark:hover:text-emerald-400 transition-colors"
              title="Save"
              @click="saveField('subagent.acp.command', fieldEdit)"
            >
              <CheckIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Cancel"
              @click="editingField = null"
            >
              <XMarkIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
          <template v-else>
            <div class="flex-1 min-w-0 space-y-1">
              <span
                class="block text-sm font-mono"
                :class="subagentAcpCommand ? 'text-fg-primary' : 'text-fg-muted'"
              >{{ subagentAcpCommand || '(disabled)' }}</span>
              <!-- Derived, not stored: the flags are appended per launch path
                   (AcpCommandPreview), so writing them back would pass them twice. -->
              <div
                v-if="launch"
                class="space-y-0.5"
                data-testid="acp-launch-preview"
              >
                <!-- codex's override is a six-flag inline TOML block; let it wrap. -->
                <p class="text-xs text-fg-muted break-words">
                  launches
                  <span class="font-mono text-fg-primary">{{ launch.effective }}</span>
                  <!-- Naming the harness explains the flags: acp.harness is what picks them,
                       and a hand-edited command can leave it pointing elsewhere. -->
                  <span class="ml-1">(harness {{ launch.harness }})</span>
                  <span
                    v-if="launch.acpAdapter"
                    class="ml-1"
                  >— real ACP over stdio replaces the command above</span>
                </p>
                <p
                  v-if="launch.permissionMode"
                  data-testid="acp-permission-mode"
                  class="text-xs text-fg-muted"
                >
                  runs in <span class="font-mono text-fg-primary">{{ launch.permissionMode }}</span> mode, whatever
                  the harness's own settings say: it asks no one before an action and runs no auto-mode review, so
                  JClaw's sandbox around the run is its only limit
                </p>
                <p
                  v-if="launch.env.length"
                  class="text-xs text-fg-muted"
                >
                  env <span class="font-mono">{{ launch.env.join(', ') }}</span>
                </p>
                <p
                  v-if="launch.rejection"
                  class="text-xs text-rose-700 dark:text-rose-400"
                >
                  {{ launch.rejection }}
                </p>
              </div>
            </div>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Edit"
              @click="editingField = 'acpCommand'; fieldEdit = subagentAcpCommand"
            >
              <PencilIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
        </div>
        <!-- Auto-detected harnesses on this host. Click an available one to fill
             acp.command + acp.harness so runtime="acp" is ready with no typing. -->
        <div class="px-4 py-2.5 flex max-sm:flex-wrap items-start gap-3">
          <span class="text-xs font-mono text-fg-muted w-48 max-sm:w-full shrink-0 flex items-center gap-1.5 pt-1">
            detected
            <InfoTip
              label="About detected"
              content-class="w-72 font-mono"
            >
              Coding-harness CLIs found on this host's PATH. Click an available one to fill acp.command + acp.harness. Re-open Settings to re-probe.
            </InfoTip>
          </span>
          <div class="flex-1 flex flex-wrap items-center gap-2 pt-0.5">
            <span
              v-if="harnessPending"
              class="text-xs text-fg-muted"
            >Probing host…</span>
            <template v-else>
              <span
                v-for="h in detectedHarnesses"
                :key="h.id"
                class="inline-flex items-center border transition-colors"
                :class="chipClass(h)"
              >
                <button
                  type="button"
                  :disabled="!h.available || saving"
                  :title="h.available ? `Use ${h.command}` : h.reason"
                  class="inline-flex items-center gap-1.5 px-2 py-1 text-xs"
                  :class="h.available ? 'cursor-pointer' : 'cursor-not-allowed opacity-60'"
                  @click="h.available && useHarness(h)"
                >
                  <span
                    class="w-1.5 h-1.5 rounded-full"
                    :class="h.available ? 'bg-emerald-500' : 'bg-fg-muted'"
                    aria-hidden="true"
                  />
                  {{ h.name }}
                  <span class="font-mono">{{ h.command }}</span>
                  <span
                    class="px-1 py-px text-xs leading-none border rounded"
                    :class="acpBadge(h).cls"
                    :title="h.acpDetail"
                    :data-testid="`acp-badge-${h.id}`"
                  >{{ acpBadge(h).label }}</span>
                  <CheckIcon
                    v-if="h.available && subagentAcpCommand === h.command"
                    class="w-3 h-3"
                    aria-hidden="true"
                  />
                </button>
                <button
                  v-if="h.custom"
                  type="button"
                  :disabled="saving"
                  title="Remove custom harness"
                  aria-label="Remove custom harness"
                  class="px-1.5 py-1 self-stretch flex items-center text-fg-muted hover:text-rose-600 dark:hover:text-rose-400 border-l border-inherit"
                  @click="removeCustomHarness(h.command)"
                >
                  <XMarkIcon
                    class="w-3 h-3"
                    aria-hidden="true"
                  />
                </button>
              </span>
            </template>
            <!-- Add a custom harness: probe on submit; a resolvable binary becomes a chip. -->
            <div class="flex items-center gap-1.5 w-full mt-1">
              <input
                v-model="customCommandInput"
                type="text"
                placeholder="Add a harness command (e.g. aider --message)"
                name="custom-harness-command"
                aria-label="Custom harness command"
                class="flex-1 min-w-0 px-2 py-1 bg-muted border border-input text-xs text-fg-strong font-mono focus:outline-hidden"
                @keydown.enter.prevent="addCustomHarness"
              >
              <button
                type="button"
                :disabled="addingCustom || saving || !customCommandInput.trim()"
                class="px-2 py-1 text-xs border border-input text-fg-primary hover:border-emerald-500 hover:text-emerald-700 dark:hover:text-emerald-400 disabled:opacity-50 disabled:cursor-not-allowed transition-colors"
                @click="addCustomHarness"
              >
                {{ addingCustom ? 'Checking…' : 'Add' }}
              </button>
            </div>
            <p
              v-if="customError"
              class="text-xs text-rose-700 dark:text-rose-400 w-full"
            >
              {{ customError }}
            </p>
          </div>
        </div>
        <!-- Model the acp coding harness runs with. Default = the harness's own
             model; a specific provider/model is bound per harness on the backend. -->
        <div class="px-4 py-2.5 flex max-sm:flex-wrap items-center gap-3">
          <span class="text-xs font-mono text-fg-muted w-48 max-sm:w-full shrink-0 flex items-center gap-1.5">
            acp.model
            <InfoTip
              label="About acp.model"
              content-class="w-72 font-mono"
            >
              Provider/model the acp coding harness runs with instead of its own default. Claude Code and Codex are pointed at the provider's endpoint and model; Pi, Gemini CLI and opencode take the model only and refuse a provider; Antigravity and custom harnesses take neither and refuse the spawn. A per-spawn modelProvider/modelId on subagent_spawn overrides this.
            </InfoTip>
          </span>
          <SearchableSelect
            :model-value="acpModelValue"
            :options="acpModelOptions"
            placeholder="Choose a model"
            label="ACP harness model"
            search-label="Type to filter models"
            empty-text="No matching models."
            content-class="font-mono"
            class="flex-1 min-w-0 px-2 py-1 bg-muted border border-input text-sm text-fg-strong font-mono focus:outline-hidden"
            @update:model-value="saveAcpModel"
          />
        </div>
        <div class="px-4 py-2.5 flex max-sm:flex-wrap items-center gap-3">
          <span class="text-xs font-mono text-fg-muted w-48 max-sm:w-full shrink-0 flex items-center gap-1.5">
            acp.appEffort
            <InfoTip
              label="About acp.appEffort"
              content-class="w-72 font-mono"
            >
              How hard the coding agent's model thinks when it builds an app. A higher level takes longer and uses more tokens. One build can have its own on the Apps page. Other coding runs keep the coding agent's own level.
            </InfoTip>
          </span>
          <select
            :value="appEffortValue"
            name="coding-app-effort"
            aria-label="Effort for app builds"
            class="flex-1 min-w-0 px-2 py-1 bg-muted border border-input text-sm text-fg-strong font-mono focus:outline-hidden"
            @change="saveField(APP_EFFORT_KEY, ($event.target as HTMLSelectElement).value)"
          >
            <option
              v-for="level in EFFORT_LEVELS"
              :key="level"
              :value="level"
            >
              {{ level }}{{ level === 'medium' ? ' (default)' : '' }}
            </option>
            <option :value="OWN_EFFORT">
              the coding agent's own
            </option>
          </select>
        </div>
        <div class="px-4 py-2.5 flex max-sm:flex-wrap items-center gap-3">
          <span class="text-xs font-mono text-fg-muted w-48 max-sm:w-full shrink-0 flex items-center gap-1.5">
            acp.workdir
            <InfoTip
              label="About acp.workdir"
              content-class="w-72 font-mono"
            >
              The folder coding runs work under. Each run gets its own folder there, named from the task. In chat, name a folder to continue in it. Use an absolute path or one starting with ~/. Empty uses each agent's own workspace.
            </InfoTip>
          </span>
          <template v-if="editingField === 'acpWorkdir'">
            <input
              v-model="fieldEdit"
              type="text"
              :placeholder="DEFAULT_WORKDIR_LABEL"
              aria-label="Coding run folder"
              class="flex-1 min-w-0 px-2 py-1 bg-muted border border-input text-sm text-fg-strong font-mono focus:outline-hidden"
            >
            <button
              class="p-1 text-fg-muted hover:text-emerald-700 dark:hover:text-emerald-400 transition-colors"
              title="Save"
              aria-label="Save coding run folder"
              @click="saveField('subagent.acp.workdir', fieldEdit.trim())"
            >
              <CheckIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Cancel"
              aria-label="Cancel editing coding run folder"
              @click="editingField = null"
            >
              <XMarkIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
          <template v-else>
            <span
              data-testid="acp-workdir"
              class="flex-1 min-w-0 block text-sm font-mono break-all"
              :class="acpWorkdirValue ? 'text-fg-primary' : 'text-fg-muted'"
            >{{ acpWorkdirValue || DEFAULT_WORKDIR_LABEL }}</span>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Edit"
              aria-label="Edit coding run folder"
              @click="editingField = 'acpWorkdir'; fieldEdit = acpWorkdirValue"
            >
              <PencilIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
        </div>
        <div class="px-4 py-2.5 flex max-sm:flex-wrap items-start gap-3">
          <span class="text-xs font-mono text-fg-muted w-48 max-sm:w-full shrink-0 flex items-center gap-1.5 pt-1">
            acp.sandbox
            <InfoTip
              label="About acp.sandbox"
              content-class="w-72 font-mono"
            >
              Confines a coding run with the host's OS sandbox (sandbox-exec on macOS, bwrap on Linux). It can write only in its session directory and in temporary folders, and on macOS also in the harness's own settings, such as ~/.claude. Untrusted channels only leaves runs from the operator's own web chat and voice mode behind JClaw's default fence.
            </InfoTip>
          </span>
          <div class="flex-1 min-w-0 space-y-1">
            <select
              :value="acpSandboxValue"
              name="coding-harness-sandbox"
              aria-label="Coding harness sandbox"
              class="w-full px-2 py-1 bg-muted border border-input text-sm text-fg-strong font-mono focus:outline-hidden"
              @change="saveField('subagent.acp.sandbox', ($event.target as HTMLSelectElement).value)"
            >
              <option value="false">
                Off
              </option>
              <option value="untrusted">
                Untrusted channels only
              </option>
              <option value="true">
                Every run
              </option>
            </select>
            <p
              v-if="sandboxData?.available === false"
              data-testid="sandbox-unavailable"
              class="text-xs text-amber-800 dark:text-amber-400"
            >
              This host has no sandbox mechanism ({{ sandboxData.reason }}). Coding runs are refused rather than run unconfined.
            </p>
          </div>
        </div>
        <div class="px-4 py-2.5 flex max-sm:flex-wrap items-center gap-3">
          <span class="text-xs font-mono text-fg-muted w-48 max-sm:w-full shrink-0 flex items-center gap-1.5">
            acp.mode
            <InfoTip
              label="About acp.mode"
              content-class="w-72 font-mono"
            >
              How JClaw talks to the harness: batch sends the task and reads the whole output, json parses a streamed line protocol, rpc holds a two-way session where the harness supports one, and runs as json otherwise.
            </InfoTip>
          </span>
          <select
            :value="acpModeValue"
            name="coding-harness-mode"
            aria-label="Coding harness mode"
            class="flex-1 min-w-0 px-2 py-1 bg-muted border border-input text-sm text-fg-strong font-mono focus:outline-hidden"
            @change="saveField('subagent.acp.mode', ($event.target as HTMLSelectElement).value)"
          >
            <option value="batch">
              batch (default)
            </option>
            <option value="json">
              json
            </option>
            <option value="rpc">
              rpc
            </option>
          </select>
        </div>
      </div>
      <ApiErrorAlert
        :error="saveError"
        class="px-4 py-2.5 border-t border-border"
      />
    </div>
  </div>
</template>
