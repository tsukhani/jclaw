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
 * Given an agent's `media` switches, the vision, audio and video pills are
 * that agent's switches (JF-1157, JF-1159, JF-1160): each shows whenever there
 * are switches, off and no switch for a model without that input, with its
 * fallback switch (captions, transcription, interpretation) beside it. Without
 * them, or readonly, they only say what the model takes.
 */
import type { ProviderModel } from '~/composables/useProviders'
import type { Component } from 'vue'
import {
  Captions, CaptionsOff, Eye, EyeOff, FileText, FileX, Lightbulb, MessageSquareOff, MessageSquareText, Volume2,
  VolumeOff, Video, VideoOff, WrenchOff,
} from '@lucide/vue'
import { modelSupportsTools } from '~/composables/useProviders'
import type { MediaPillTitles } from '~/components/MediaPillSwitch.vue'
import { PILL_OFF_CLS, pillIconCls, pillSizeCls } from '~/utils/capability-pill'

export type Capability = 'thinking' | 'vision' | 'captions' | 'audio' | 'transcription' | 'video'
  | 'videoInterpretation'

/** An agent's media switches, as the agents API returns them. */
export interface AgentMediaSwitches {
  visionEnabled: boolean
  captionsEnabled: boolean
  audioEnabled: boolean
  transcriptionEnabled: boolean
  videoEnabled: boolean
  videoInterpretationEnabled: boolean
}

/** What a media pill's switches show and which capability each toggles. */
interface MediaPill {
  group: string
  offIcon: Component
  enabled: boolean
  toggles: Capability
  fallbackLabel: string
  fallbackIcon: Component
  fallbackOffIcon: Component
  fallbackEnabled: boolean
  fallbackToggles: Capability
  titles: MediaPillTitles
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

const AUDIO_TITLES: MediaPillTitles = {
  on: 'audio is on — this agent\'s model is sent voice notes and audio files. Click to turn it off.',
  off: 'audio is off — this agent\'s model is not sent voice notes or audio files, as if it had no audio. '
    + 'Click to turn it on.',
  unsupported: 'audio — this model does not accept audio, so voice notes reach it as the transcription switch says',
  fallbackOn: 'transcription is on — a voice note the model is not sent reaches it as a transcript from the '
    + 'transcription engine set in Settings. Click to turn it off.',
  fallbackOff: 'transcription is off — a voice note the model is not sent reaches it as a note that it cannot hear '
    + 'audio, and is never sent to the transcription engine. Click to turn it on.',
}

const VIDEO_TITLES: MediaPillTitles = {
  on: 'video is on — this agent\'s model is sent videos. Click to turn it off.',
  off: 'video is off — this agent\'s model is not sent videos, as if it had no video. Click to turn it on.',
  unsupported: 'video — this model does not accept video, so videos reach it as the interpretation switch says',
  fallbackOn: 'interpretation is on — a video the model is not sent reaches it as a description from the video model '
    + 'set in Settings, or as its frames. Click to turn it off.',
  fallbackOff: 'interpretation is off — a video the model is not sent reaches it as a note that it cannot view videos, '
    + 'and neither it nor its frames go to the video or caption model. Click to turn it on.',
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
  capability: Capability | 'no-tools'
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
  media?: MediaPill
}

const mediaSwitches = computed(() => (props.readonly ? null : props.media))

const pills = computed<PillDef[]>(() => {
  const switches = mediaSwitches.value ?? undefined
  if (!props.model && !switches) return []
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
      media: switches && {
        group: 'pictures',
        offIcon: EyeOff,
        enabled: switches.visionEnabled,
        toggles: 'vision',
        fallbackLabel: 'captions',
        fallbackIcon: Captions,
        fallbackOffIcon: CaptionsOff,
        fallbackEnabled: switches.captionsEnabled,
        fallbackToggles: 'captions',
        titles: VISION_TITLES,
      },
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
      media: switches && {
        group: 'audio',
        offIcon: VolumeOff,
        enabled: switches.audioEnabled,
        toggles: 'audio',
        fallbackLabel: 'transcription',
        fallbackIcon: FileText,
        fallbackOffIcon: FileX,
        fallbackEnabled: switches.transcriptionEnabled,
        fallbackToggles: 'transcription',
        titles: AUDIO_TITLES,
      },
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
      media: switches && {
        group: 'video',
        offIcon: VideoOff,
        enabled: switches.videoEnabled,
        toggles: 'video',
        fallbackLabel: 'interpretation',
        fallbackIcon: MessageSquareText,
        fallbackOffIcon: MessageSquareOff,
        fallbackEnabled: switches.videoInterpretationEnabled,
        fallbackToggles: 'videoInterpretation',
        titles: VIDEO_TITLES,
      },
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
    .filter(p => p.supported || p.media)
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
        v-if="p.media"
        :media="p.media.group"
        :label="p.label"
        :icon="p.icon"
        :off-icon="p.media.offIcon"
        :native="p.supported"
        :enabled="p.media.enabled"
        :fallback-label="p.media.fallbackLabel"
        :fallback-icon="p.media.fallbackIcon"
        :fallback-off-icon="p.media.fallbackOffIcon"
        :fallback-enabled="p.media.fallbackEnabled"
        :titles="p.media.titles"
        :on-cls="p.onCls"
        :size="size"
        @toggle="(which) => $emit('toggle', which === 'media' ? p.media!.toggles : p.media!.fallbackToggles)"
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
