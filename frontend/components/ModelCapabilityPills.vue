<script setup lang="ts">
/**
 * Capability indicators for an agent's selected model.
 *
 * The thinking pill is interactive on hybrid reasoning models — it renders
 * as a button that toggles the agent's reasoning mode. Parents listen for
 * the `toggle` event and persist the new state. The thinking off-switch is
 * real on hybrids: the LLM API carries a {@code reasoning_effort} /
 * {@code thinking_budget} parameter that the model honours, so the toggle
 * changes wire-level behaviour.
 *
 * Pure reasoning models ({@code model.alwaysThinks === true}, e.g. o1/o3,
 * DeepSeek-R1, Qwen QwQ) render the thinking pill as a non-interactive
 * on-color span instead. The provider API still accepts a "reasoning off"
 * value but the model thinks anyway, so a clickable toggle would lie about
 * the wire-level effect. Tooltip explains why.
 *
 * Given an agent's `media` switches, the vision pill is that agent's switch
 * (JF-1157): it shows whenever there are switches, off and no switch for a
 * model without vision, with the captions switch beside it. Without them, or
 * readonly, the vision, audio and video pills only say what the model takes.
 */
import type { ProviderModel } from '~/composables/useProviders'
import { Captions, CaptionsOff, Eye, EyeOff, Lightbulb, Volume2, Video, WrenchOff } from '@lucide/vue'
import { modelSupportsTools } from '~/composables/useProviders'
import type { MediaPillTitles } from '~/components/MediaPillSwitch.vue'
import { PILL_OFF_CLS, pillIconCls, pillSizeCls } from '~/utils/capability-pill'

export type Capability = 'thinking' | 'vision' | 'captions'

/** An agent's media switches, as the agents API returns them. */
export interface AgentMediaSwitches {
  visionEnabled: boolean
  captionsEnabled: boolean
}

const VISION_TITLES: MediaPillTitles = {
  on: 'vision is on — this agent\'s model is sent pictures. Click to turn it off.',
  off: 'vision is off — this agent\'s model is not sent pictures, as if it had no vision. Click to turn it on.',
  unsupported: 'vision — this model does not accept images, so pictures reach it as the captions switch says',
  fallbackOn: 'captions are on — a picture the model is not sent reaches it as a description from the caption model '
    + 'set in Settings. Click to turn them off.',
  fallbackOff: 'captions are off — a picture the model is not sent reaches it as a note that it cannot view pictures, '
    + 'and is never sent to the caption model. Click to turn them on.',
}

const props = withDefaults(defineProps<{
  model: ProviderModel | null | undefined
  /** Current thinking value — any non-empty string counts as "on". */
  thinkingMode?: string | null
  /** Controls pill height / icon size. Defaults to the compact listing size. */
  size?: 'sm' | 'md'
  /**
   * Render every pill as a plain label. For listings that describe a model
   * rather than configure one — there is no thinking mode to toggle there, so
   * a clickable pill would emit into a handler nobody supplies.
   */
  readonly?: boolean
  media?: AgentMediaSwitches | null
}>(), {
  thinkingMode: null,
  size: 'sm',
  readonly: false,
  media: null,
})

defineEmits<(e: 'toggle', capability: Capability) => void>()

interface PillDef {
  capability: Capability | 'vision' | 'audio' | 'video' | 'no-tools'
  label: string
  icon: typeof Lightbulb
  /** Gates rendering — the list is filtered on it, so it reads as "show this pill". */
  supported: boolean
  enabled: boolean
  /** Tailwind classes for the ON (colored) variant. */
  onCls: string
  /** Whether the pill renders as a clickable button. False renders as a
   *  non-interactive span — used for capability indicators that don't
   *  have an LLM-API-level toggle the way thinking does. */
  interactive: boolean
  /** True when the pill is in a locked-on state (alwaysThinks pure
   *  reasoners). Triggers the darker shade and a non-interactive span so the
   *  user can distinguish "always-on" from a regular "on" at a glance. */
  locked: boolean
  /** Renders as the agent's media switch with its fallback beside it. */
  switches?: boolean
}

const mediaSwitches = computed(() => (props.readonly ? null : props.media))

const pills = computed<PillDef[]>(() => {
  if (!props.model && !mediaSwitches.value) return []
  const m: ProviderModel = props.model ?? { id: '' }
  // Pure reasoners always think regardless of thinkingMode — render with the
  // darker locked-on shade and a filled bulb, matching the chat composer's
  // lock behavior.
  const thinkingLocked = !!m.alwaysThinks
  const all: PillDef[] = [
    {
      capability: 'thinking',
      label: 'thinking',
      icon: Lightbulb,
      supported: !!m.supportsThinking,
      enabled: thinkingLocked || !!props.thinkingMode,
      onCls: thinkingLocked
        ? 'text-emerald-700 dark:text-emerald-300 border-emerald-500/60 bg-emerald-500/15'
        : 'text-emerald-700 dark:text-emerald-400 border-emerald-400/40 bg-emerald-400/5 hover:bg-emerald-400/10',
      interactive: !thinkingLocked,
      locked: thinkingLocked,
    },
    {
      capability: 'vision',
      label: 'vision',
      icon: Eye,
      supported: !!m.supportsVision,
      enabled: true,
      onCls: 'text-sky-700 dark:text-sky-400 border-sky-400/40 bg-sky-400/5',
      interactive: false,
      locked: false,
      switches: !!mediaSwitches.value,
    },
    {
      capability: 'audio',
      label: 'audio',
      icon: Volume2,
      supported: !!m.supportsAudio,
      enabled: true,
      onCls: 'text-amber-700 dark:text-amber-400 border-amber-400/40 bg-amber-400/5',
      interactive: false,
      locked: false,
    },
    {
      capability: 'video',
      label: 'video',
      icon: Video,
      supported: !!m.supportsVideo,
      enabled: true,
      onCls: 'text-purple-700 dark:text-purple-400 border-purple-400/40 bg-purple-400/5',
      interactive: false,
      locked: false,
    },
    {
      // The only pill that marks an absence. Tool-calling is near-universal, so
      // "has tools" carries no information while "cannot call tools" explains
      // why an agent's skills went quiet — the state worth a pill is the
      // negative one, and it only shows on an authoritative no (JCLAW-1075).
      capability: 'no-tools',
      label: 'no tools',
      icon: WrenchOff,
      supported: !modelSupportsTools(m),
      enabled: true,
      onCls: 'text-orange-700 dark:text-orange-400 border-orange-400/40 bg-orange-400/5',
      interactive: false,
      locked: false,
    },
  ]
  return all
    .filter(p => p.supported || p.switches)
    .map(p => (props.readonly ? { ...p, interactive: false } : p))
})

const sizeCls = computed(() => pillSizeCls(props.size))
const iconCls = computed(() => pillIconCls(props.size))

function tooltip(p: PillDef): string {
  if (!p.interactive) {
    if (p.capability === 'audio') {
      return 'audio — native passthrough; transcription handles models without it'
    }
    if (p.capability === 'vision') {
      return 'vision — this model accepts image inputs natively'
    }
    if (p.capability === 'video') {
      return 'video — this model accepts video inputs natively; others use the dedicated video model or frame fallback'
    }
    if (p.capability === 'thinking') {
      return 'thinking — this model always reasons; the toggle is fixed on'
    }
    if (p.capability === 'no-tools') {
      return 'no tools — this model cannot call tools, so an agent\'s tools and skills are unavailable with it'
    }
    return `${p.label} — supported by this model`
  }
  const state = p.enabled ? 'on' : 'off'
  return `${p.label} is ${state} — click to toggle`
}
</script>

<template>
  <div
    v-if="pills.length"
    class="flex flex-wrap gap-1.5"
  >
    <template
      v-for="p in pills"
      :key="p.capability"
    >
      <MediaPillSwitch
        v-if="p.switches && mediaSwitches"
        media="pictures"
        :label="p.label"
        :icon="Eye"
        :off-icon="EyeOff"
        :native="p.supported"
        :enabled="mediaSwitches.visionEnabled"
        fallback-label="captions"
        :fallback-icon="Captions"
        :fallback-off-icon="CaptionsOff"
        :fallback-enabled="mediaSwitches.captionsEnabled"
        :titles="VISION_TITLES"
        :on-cls="p.onCls"
        :size="size"
        @toggle="(which) => $emit('toggle', which === 'media' ? 'vision' : 'captions')"
      />
      <button
        v-else-if="p.interactive"
        type="button"
        :class="[
          'inline-flex items-center font-mono border rounded-sm transition-colors cursor-pointer',
          sizeCls,
          p.enabled ? p.onCls : PILL_OFF_CLS,
        ]"
        :title="tooltip(p)"
        :aria-pressed="p.enabled"
        @click.stop="$emit('toggle', p.capability as Capability)"
      >
        <component
          :is="p.icon"
          :class="[iconCls, p.enabled ? 'fill-current' : '']"
          aria-hidden="true"
        />
        <span>{{ p.label }}</span>
      </button>
      <span
        v-else
        :class="[
          'inline-flex items-center font-mono border rounded-sm cursor-default',
          sizeCls,
          p.onCls,
        ]"
        :title="tooltip(p)"
      >
        <component
          :is="p.icon"
          :class="[iconCls, p.locked ? 'fill-current' : '']"
          aria-hidden="true"
        />
        <span>{{ p.label }}</span>
      </span>
    </template>
  </div>
</template>
