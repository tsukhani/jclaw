import { describe, it, expect } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { nextTick } from 'vue'
import ModelCapabilityPills from '~/components/ModelCapabilityPills.vue'
import { findProviderModel, isDeclaredToolIncapable, modelSupportsTools, type Provider } from '~/composables/useProviders'

describe('ModelCapabilityPills', () => {
  it('renders nothing when model is null', async () => {
    const wrapper = await mountSuspended(ModelCapabilityPills, { props: { model: null } })
    await nextTick()
    expect(wrapper.html()).toBe('<!--v-if-->')
  })

  it('renders nothing when model has no capabilities', async () => {
    const wrapper = await mountSuspended(ModelCapabilityPills, {
      props: { model: { id: 'plain' } },
    })
    await nextTick()
    expect(wrapper.html()).toBe('<!--v-if-->')
  })

  it('renders only supported capabilities', async () => {
    // JCLAW-165: audio pill stays visible as a capability indicator (model
    // accepts native audio passthrough); thinking/vision stay interactive.
    const wrapper = await mountSuspended(ModelCapabilityPills, {
      props: { model: { id: 'm', supportsThinking: true, supportsAudio: true } },
    })
    await nextTick()
    const text = wrapper.text()
    expect(text).toContain('thinking')
    expect(text).not.toContain('vision')
    expect(text).toContain('audio')
  })

  it('audio pill renders as non-interactive (no toggle event)', async () => {
    // Capability indicator only — clicking should NOT emit a toggle.
    // Vision/thinking still emit; only audio short-circuits the click handler
    // because there's no per-agent audio override to drive.
    const wrapper = await mountSuspended(ModelCapabilityPills, {
      props: { model: { id: 'm', supportsAudio: true } },
    })
    await nextTick()
    // Audio pill renders as a span, not a button.
    const buttons = wrapper.findAll('button')
    expect(buttons).toHaveLength(0)
    const text = wrapper.text()
    expect(text).toContain('audio')
  })

  it('thinking pill is on when thinkingMode is a non-empty string', async () => {
    const wrapper = await mountSuspended(ModelCapabilityPills, {
      props: { model: { id: 'm', supportsThinking: true }, thinkingMode: 'medium' },
    })
    await nextTick()
    const btn = wrapper.find('button')
    expect(btn.attributes('aria-pressed')).toBe('true')
    expect(btn.attributes('title')).toContain('thinking is on')
  })

  it('thinking pill is off when thinkingMode is null or empty', async () => {
    const wrapper = await mountSuspended(ModelCapabilityPills, {
      props: { model: { id: 'm', supportsThinking: true }, thinkingMode: null },
    })
    await nextTick()
    const btn = wrapper.find('button')
    expect(btn.attributes('aria-pressed')).toBe('false')
    expect(btn.attributes('title')).toContain('thinking is off')
  })

  it('vision pill renders as non-interactive without an agent\'s switches', async () => {
    const wrapper = await mountSuspended(ModelCapabilityPills, {
      props: { model: { id: 'm', supportsVision: true } },
    })
    await nextTick()
    const buttons = wrapper.findAll('button')
    expect(buttons).toHaveLength(0)
    expect(wrapper.text()).toContain('vision')
  })

  it('video pill renders as non-interactive (no toggle event)', async () => {
    // Capability indicator only — same treatment as vision/audio. A supportsVideo
    // model watches videos natively; others route to the dedicated video model.
    const wrapper = await mountSuspended(ModelCapabilityPills, {
      props: { model: { id: 'm', supportsVideo: true } },
    })
    await nextTick()
    const buttons = wrapper.findAll('button')
    expect(buttons).toHaveLength(0)
    expect(wrapper.text()).toContain('video')
  })

  it('emits toggle only for the thinking pill without an agent\'s switches', async () => {
    const wrapper = await mountSuspended(ModelCapabilityPills, {
      props: {
        model: { id: 'm', supportsThinking: true, supportsVision: true, supportsAudio: true },
      },
    })
    await nextTick()
    const buttons = wrapper.findAll('button')
    expect(buttons).toHaveLength(1)
    await buttons[0]!.trigger('click')
    const emits = wrapper.emitted('toggle') ?? []
    expect(emits).toHaveLength(1)
    expect(emits[0]).toEqual(['thinking'])
  })

  it('alwaysThinks renders the thinking pill as a non-interactive on-color span', async () => {
    // Pure reasoning models (o1, R1, QwQ) — the toggle is locked-on. The
    // pill should appear active (aria-pressed semantics not on a button at
    // all, since it's a span) and not emit toggle on click.
    const wrapper = await mountSuspended(ModelCapabilityPills, {
      props: {
        model: { id: 'o1', supportsThinking: true, alwaysThinks: true },
        thinkingMode: null,
      },
    })
    await nextTick()
    const buttons = wrapper.findAll('button')
    expect(buttons).toHaveLength(0)
    const span = wrapper.find('span[title*="always reasons"]')
    expect(span.exists()).toBe(true)
    expect(wrapper.text()).toContain('thinking')
  })

  it('alwaysThinks pill is on-color even when thinkingMode is null', async () => {
    // Honesty: the model thinks regardless of thinkingMode, so the pill
    // must show in the on color (emerald) not the neutral off color.
    const wrapper = await mountSuspended(ModelCapabilityPills, {
      props: {
        model: { id: 'o1', supportsThinking: true, alwaysThinks: true },
        thinkingMode: null,
      },
    })
    await nextTick()
    const span = wrapper.find('span[title*="always reasons"]')
    expect(span.classes().join(' ')).toContain('emerald')
  })

  it('md size pills carry larger padding classes than sm', async () => {
    const md = await mountSuspended(ModelCapabilityPills, {
      props: { model: { id: 'm', supportsThinking: true }, size: 'md' },
    })
    await nextTick()
    expect(md.find('button').classes().join(' ')).toContain('px-2.5')

    const sm = await mountSuspended(ModelCapabilityPills, {
      props: { model: { id: 'm', supportsThinking: true }, size: 'sm' },
    })
    await nextTick()
    expect(sm.find('button').classes().join(' ')).toContain('px-1.5')
  })
})

const AUDIO_ON = { audioEnabled: true, transcriptionEnabled: true }
const VIDEO_ON = { videoEnabled: true, videoInterpretationEnabled: true }

describe('ModelCapabilityPills — an agent\'s vision and captions switches (JF-1157)', () => {
  const VISION_ON = 'vision is on — this agent\'s model is sent pictures. Click to turn it off.'
  const VISION_OFF = 'vision is off — this agent\'s model is not sent pictures, as if it had no vision. Click to turn it on.'
  const NO_VISION = 'vision — this model does not accept images, so pictures reach it as the captions switch says'
  const CAPTIONS_ON = 'captions are on — a picture the model is not sent reaches it as a description from the caption '
    + 'model set in Settings. Click to turn them off.'
  const CAPTIONS_OFF = 'captions are off — a picture the model is not sent reaches it as a note that it cannot view '
    + 'pictures, and is never sent to the caption model. Click to turn them on.'

  function mountWith(model: Record<string, unknown> | null, visionEnabled: boolean, captionsEnabled: boolean) {
    return mountSuspended(ModelCapabilityPills, {
      props: {
        model: model as never,
        media: { visionEnabled, captionsEnabled, ...AUDIO_ON, ...VIDEO_ON },
      },
    })
  }
  const button = (w: Awaited<ReturnType<typeof mountWith>>, label: string) =>
    w.findAll('button').find(b => b.text() === label)

  it('makes the vision pill a switch beside a captions switch, each toggling its own setting', async () => {
    const wrapper = await mountWith({ id: 'm', supportsVision: true }, true, true)
    await nextTick()

    const vision = button(wrapper, 'vision')!
    const captions = button(wrapper, 'captions')!
    expect([vision.attributes('aria-pressed'), vision.attributes('title')]).toEqual(['true', VISION_ON])
    expect([captions.attributes('aria-pressed'), captions.attributes('title')]).toEqual(['true', CAPTIONS_ON])
    expect(wrapper.find('[role="group"]').attributes('aria-label')).toBe('pictures')

    await vision.trigger('click')
    await captions.trigger('click')
    expect(wrapper.emitted('toggle')).toEqual([['vision'], ['captions']])
  })

  it('shows each switch off as the agent has it', async () => {
    const wrapper = await mountWith({ id: 'm', supportsVision: true }, false, false)
    await nextTick()

    const vision = button(wrapper, 'vision')!
    const captions = button(wrapper, 'captions')!
    expect([vision.attributes('aria-pressed'), vision.attributes('title')]).toEqual(['false', VISION_OFF])
    expect([captions.attributes('aria-pressed'), captions.attributes('title')]).toEqual(['false', CAPTIONS_OFF])
  })

  it('shows the vision pill off and not clickable for a model without vision, while captions still switch', async () => {
    for (const model of [{ id: 'blind' }, null]) {
      const wrapper = await mountWith(model, true, true)
      await nextTick()

      expect(button(wrapper, 'vision')).toBeUndefined()
      const pill = wrapper.find(`span[title="${NO_VISION}"]`)
      expect(pill.text()).toBe('vision')
      expect(pill.classes()).not.toContain('text-sky-700')
      await button(wrapper, 'captions')!.trigger('click')
      expect(wrapper.emitted('toggle')).toEqual([['captions']])
    }
  })

  it('keeps the vision pill a plain label when readonly', async () => {
    const wrapper = await mountSuspended(ModelCapabilityPills, {
      props: {
        model: { id: 'm', supportsVision: true },
        media: { visionEnabled: true, captionsEnabled: true, ...AUDIO_ON, ...VIDEO_ON },
        readonly: true,
      },
    })
    await nextTick()

    expect(wrapper.findAll('button')).toHaveLength(0)
    expect(wrapper.text()).toBe('vision')
  })
})

describe('ModelCapabilityPills — an agent\'s audio and transcription switches (JF-1159)', () => {
  const AUDIO_ON = 'audio is on — this agent\'s model is sent voice notes and audio files. Click to turn it off.'
  const AUDIO_OFF = 'audio is off — this agent\'s model is not sent voice notes or audio files, as if it had no audio. '
    + 'Click to turn it on.'
  const NO_AUDIO = 'audio — this model does not accept audio, so voice notes reach it as the transcription switch says'
  const TRANSCRIPTION_ON = 'transcription is on — a voice note the model is not sent reaches it as a transcript from the '
    + 'transcription engine set in Settings. Click to turn it off.'
  const TRANSCRIPTION_OFF = 'transcription is off — a voice note the model is not sent reaches it as a note that it cannot '
    + 'hear audio, and is never sent to the transcription engine. Click to turn it on.'

  function mountWith(model: Record<string, unknown> | null, audioEnabled: boolean, transcriptionEnabled: boolean) {
    return mountSuspended(ModelCapabilityPills, {
      props: {
        model: model as never,
        media: { visionEnabled: true, captionsEnabled: true, audioEnabled, transcriptionEnabled, ...VIDEO_ON },
      },
    })
  }
  const audioGroup = (w: Awaited<ReturnType<typeof mountWith>>) => w.find('[role="group"][aria-label="audio"]')
  const button = (w: Awaited<ReturnType<typeof mountWith>>, label: string) =>
    audioGroup(w).findAll('button').find(b => b.text() === label)

  it('makes the audio pill a switch beside a transcription switch, each toggling its own setting', async () => {
    const wrapper = await mountWith({ id: 'm', supportsAudio: true }, true, true)
    await nextTick()

    const audio = button(wrapper, 'audio')!
    const transcription = button(wrapper, 'transcription')!
    expect([audio.attributes('aria-pressed'), audio.attributes('title')]).toEqual(['true', AUDIO_ON])
    expect([transcription.attributes('aria-pressed'), transcription.attributes('title')])
      .toEqual(['true', TRANSCRIPTION_ON])

    await audio.trigger('click')
    await transcription.trigger('click')
    expect(wrapper.emitted('toggle')).toEqual([['audio'], ['transcription']])
  })

  it('shows each switch off as the agent has it', async () => {
    const wrapper = await mountWith({ id: 'm', supportsAudio: true }, false, false)
    await nextTick()

    const audio = button(wrapper, 'audio')!
    const transcription = button(wrapper, 'transcription')!
    expect([audio.attributes('aria-pressed'), audio.attributes('title')]).toEqual(['false', AUDIO_OFF])
    expect([transcription.attributes('aria-pressed'), transcription.attributes('title')])
      .toEqual(['false', TRANSCRIPTION_OFF])
  })

  it('shows the audio pill off and not clickable for a model without audio, while transcription still switches', async () => {
    const wrapper = await mountWith({ id: 'deaf' }, true, true)
    await nextTick()

    expect(button(wrapper, 'audio')).toBeUndefined()
    expect(audioGroup(wrapper).find(`span[title="${NO_AUDIO}"]`).text()).toBe('audio')
    await button(wrapper, 'transcription')!.trigger('click')
    expect(wrapper.emitted('toggle')).toEqual([['transcription']])
  })
})

describe('ModelCapabilityPills — an agent\'s video and video interpretation switches (JF-1160)', () => {
  const VIDEO_SWITCH_ON = 'video is on — this agent\'s model is sent videos. Click to turn it off.'
  const VIDEO_SWITCH_OFF = 'video is off — this agent\'s model is not sent videos, as if it had no video. '
    + 'Click to turn it on.'
  const NO_VIDEO = 'video — this model does not accept video, so videos reach it as the interpretation switch says'
  const INTERPRETATION_ON = 'interpretation is on — a video the model is not sent reaches it as a description from '
    + 'the video model set in Settings, or as its frames. Click to turn it off.'
  const INTERPRETATION_OFF = 'interpretation is off — a video the model is not sent reaches it as a note that it '
    + 'cannot view videos, and neither it nor its frames go to the video or caption model. Click to turn it on.'

  function mountWith(model: Record<string, unknown> | null, videoEnabled: boolean, videoInterpretationEnabled: boolean) {
    return mountSuspended(ModelCapabilityPills, {
      props: {
        model: model as never,
        media: { visionEnabled: true, captionsEnabled: true, ...AUDIO_ON, videoEnabled, videoInterpretationEnabled },
      },
    })
  }
  const videoGroup = (w: Awaited<ReturnType<typeof mountWith>>) => w.find('[role="group"][aria-label="video"]')
  const button = (w: Awaited<ReturnType<typeof mountWith>>, label: string) =>
    videoGroup(w).findAll('button').find(b => b.text() === label)

  it('makes the video pill a switch beside an interpretation switch, each toggling its own setting', async () => {
    const wrapper = await mountWith({ id: 'm', supportsVideo: true }, true, true)
    await nextTick()

    const video = button(wrapper, 'video')!
    const interpretation = button(wrapper, 'interpretation')!
    expect([video.attributes('aria-pressed'), video.attributes('title')]).toEqual(['true', VIDEO_SWITCH_ON])
    expect([interpretation.attributes('aria-pressed'), interpretation.attributes('title')])
      .toEqual(['true', INTERPRETATION_ON])

    await video.trigger('click')
    await interpretation.trigger('click')
    expect(wrapper.emitted('toggle')).toEqual([['video'], ['videoInterpretation']])
  })

  it('shows each switch off as the agent has it', async () => {
    const wrapper = await mountWith({ id: 'm', supportsVideo: true }, false, false)
    await nextTick()

    const video = button(wrapper, 'video')!
    const interpretation = button(wrapper, 'interpretation')!
    expect([video.attributes('aria-pressed'), video.attributes('title')]).toEqual(['false', VIDEO_SWITCH_OFF])
    expect([interpretation.attributes('aria-pressed'), interpretation.attributes('title')])
      .toEqual(['false', INTERPRETATION_OFF])
  })

  it('shows the video pill off and not clickable for a model without video, while interpretation still switches', async () => {
    const wrapper = await mountWith({ id: 'still' }, true, true)
    await nextTick()

    expect(button(wrapper, 'video')).toBeUndefined()
    expect(videoGroup(wrapper).find(`span[title="${NO_VIDEO}"]`).text()).toBe('video')
    await button(wrapper, 'interpretation')!.trigger('click')
    expect(wrapper.emitted('toggle')).toEqual([['videoInterpretation']])
  })
})

describe('findProviderModel', () => {
  const providers: Provider[] = [
    {
      name: 'openrouter',
      models: [
        { id: 'google/gemini-3-flash-preview', supportsThinking: true },
        { id: 'anthropic/claude', supportsVision: true },
      ],
    },
    { name: 'ollama-cloud', models: [{ id: 'kimi-k2.6', supportsAudio: true }] },
  ]

  it('resolves a model by provider + id', () => {
    const m = findProviderModel(providers, 'openrouter', 'google/gemini-3-flash-preview')
    expect(m?.supportsThinking).toBe(true)
  })

  it('returns null for unknown provider', () => {
    expect(findProviderModel(providers, 'mystery', 'x')).toBeNull()
  })

  it('returns null for unknown model under a known provider', () => {
    expect(findProviderModel(providers, 'openrouter', 'ghost')).toBeNull()
  })

  it('returns null for missing inputs', () => {
    expect(findProviderModel(providers, null, 'x')).toBeNull()
    expect(findProviderModel(providers, 'openrouter', null)).toBeNull()
  })
})

describe('tool-calling capability (JCLAW-1075)', () => {
  it('treats an absent flag as supported', () => {
    // Every model discovered before the capability existed carries no flag.
    // Reading that as "no tools" would tell operators their agents are
    // disarmed when they are not.
    expect(modelSupportsTools({ id: 'legacy' })).toBe(true)
    expect(modelSupportsTools({ id: 'x', supportsTools: undefined })).toBe(true)
  })

  it('only an explicit false counts as unsupported', () => {
    expect(modelSupportsTools({ id: 'dolphin3:8b', supportsTools: false })).toBe(false)
    expect(modelSupportsTools({ id: 'qwen3:8b', supportsTools: true })).toBe(true)
  })

  it('treats a missing model as supported rather than guessing', () => {
    expect(modelSupportsTools(null)).toBe(true)
    expect(modelSupportsTools(undefined)).toBe(true)
  })

  it('persists only an authoritative negative from discovery', () => {
    // The capabilities beside this one in the Settings save mapping all follow
    // `detected ? value : false`. Copying that shape here would write
    // supportsTools:false for every model on a provider that reports no
    // capabilities, disarming its agents — absence must stay absence.
    expect(isDeclaredToolIncapable({ supportsTools: false, toolsDetectedFromProvider: true })).toBe(true)
    expect(isDeclaredToolIncapable({ supportsTools: true, toolsDetectedFromProvider: true })).toBe(false)
    expect(isDeclaredToolIncapable({ supportsTools: false, toolsDetectedFromProvider: false })).toBe(false)
    expect(isDeclaredToolIncapable({})).toBe(false)
    expect(isDeclaredToolIncapable(null)).toBe(false)
  })

  it('renders every pill as a plain label when readonly', async () => {
    // Provider listings describe a model rather than configure one, so a
    // clickable thinking pill would emit a toggle nobody handles.
    const editable = await mountSuspended(ModelCapabilityPills, {
      props: { model: { id: 'm', supportsThinking: true } },
    })
    await nextTick()
    expect(editable.findAll('button').length).toBeGreaterThan(0)

    const listing = await mountSuspended(ModelCapabilityPills, {
      props: { model: { id: 'm', supportsThinking: true }, readonly: true },
    })
    await nextTick()
    expect(listing.findAll('button')).toHaveLength(0)
    // Still visible, and still in its capability colour rather than muted-off.
    expect(listing.text()).toContain('thinking')
  })

  it('shows the no-tools pill only for a declared-incapable model', async () => {
    const incapable = await mountSuspended(ModelCapabilityPills, {
      props: { model: { id: 'dolphin3:8b', supportsTools: false } },
    })
    await nextTick()
    expect(incapable.text()).toContain('no tools')

    // A capable model gets no pill — "has tools" is the unremarkable case.
    const capable = await mountSuspended(ModelCapabilityPills, {
      props: { model: { id: 'qwen3:8b', supportsTools: true } },
    })
    await nextTick()
    expect(capable.text()).not.toContain('no tools')

    // And neither does one with no recorded capability.
    const unknown = await mountSuspended(ModelCapabilityPills, {
      props: { model: { id: 'legacy' } },
    })
    await nextTick()
    expect(unknown.text()).not.toContain('no tools')
  })
})
