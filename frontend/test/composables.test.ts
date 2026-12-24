import { describe, it, expect, vi, beforeEach } from 'vitest'
import { ref, type Ref } from 'vue'
import { useConfirm } from '~/composables/useConfirm'
import { useProviders, isLocalProvider, isOllamaProvider, providerLabel, providerChoiceLabel, configuredDisplayName, type ConfigData } from '~/composables/useProviders'

// ---------------------------------------------------------------------------
// useConfirm
// ---------------------------------------------------------------------------

describe('useConfirm', () => {
  beforeEach(() => {
    // Reset the singleton state between tests
    const { _state, _resolve } = useConfirm()
    if (_state.open) _resolve(false)
    _state.open = false
    _state.resolve = null
  })

  it('starts with dialog closed', () => {
    const { _state } = useConfirm()
    expect(_state.open).toBe(false)
  })

  it('opens dialog and resolves true on confirm', async () => {
    const { confirm, _state, _resolve } = useConfirm()

    const promise = confirm({ message: 'Delete this?' })
    expect(_state.open).toBe(true)
    expect(_state.message).toBe('Delete this?')

    _resolve(true)
    const result = await promise
    expect(result).toBe(true)
    expect(_state.open).toBe(false)
  })

  it('opens dialog and resolves false on cancel', async () => {
    const { confirm, _state, _resolve } = useConfirm()

    const promise = confirm({ message: 'Are you sure?' })
    expect(_state.open).toBe(true)

    _resolve(false)
    const result = await promise
    expect(result).toBe(false)
    expect(_state.open).toBe(false)
  })

  it('applies default option values', () => {
    const { confirm, _state } = useConfirm()

    confirm({ message: 'test' })
    expect(_state.confirmText).toBe('Confirm')
    expect(_state.cancelText).toBe('Cancel')
    expect(_state.variant).toBe('default')
    expect(_state.title).toBe('')
  })

  it('applies custom option values', () => {
    const { confirm, _state } = useConfirm()

    confirm({
      message: 'Danger!',
      title: 'Warning',
      confirmText: 'Delete',
      cancelText: 'Nope',
      variant: 'danger',
    })
    expect(_state.title).toBe('Warning')
    expect(_state.confirmText).toBe('Delete')
    expect(_state.cancelText).toBe('Nope')
    expect(_state.variant).toBe('danger')
  })

  it('auto-cancels prior dialog when a new one is opened', async () => {
    const { confirm, _state, _resolve } = useConfirm()

    const first = confirm({ message: 'First' })
    // Open a second dialog without resolving the first
    const second = confirm({ message: 'Second' })

    // The first promise should have been resolved as false (cancelled)
    const firstResult = await first
    expect(firstResult).toBe(false)

    // The second dialog should be the active one
    expect(_state.message).toBe('Second')
    expect(_state.open).toBe(true)

    _resolve(true)
    const secondResult = await second
    expect(secondResult).toBe(true)
  })
})

// ---------------------------------------------------------------------------
// useEventBus
// ---------------------------------------------------------------------------

// Stub EventSource globally since jsdom doesn't provide it.
// useEventBus is a module-level singleton that connects on first call,
// so the stub must be installed before any test imports the composable.
if (typeof globalThis.EventSource === 'undefined') {
  // eslint-disable-next-line @typescript-eslint/no-explicit-any -- Reason: test mock patching a browser global with a minimal stand-in; narrowing adds no value here.
  ;(globalThis as any).EventSource = class MockEventSource {
    // eslint-disable-next-line @typescript-eslint/no-explicit-any -- Reason: mirrors the DOM EventSource handler signature (MessageEvent/Event) without importing the DOM types into this test.
    onmessage: ((e: any) => void) | null = null
    // eslint-disable-next-line @typescript-eslint/no-explicit-any -- Reason: same — onerror takes Event in the real API, but tests only ever call it with synthetic stubs.
    onerror: ((e: any) => void) | null = null
    close() {}
  }
}

describe('useEventBus', () => {
  it('registers handler via on()', () => {
    const { on, off } = useEventBus()
    const handler = vi.fn()

    // Registration + immediate removal should not throw
    expect(() => {
      on('test.event', handler)
      off('test.event', handler)
    }).not.toThrow()
  })

  it('removes handler via off()', () => {
    const { on, off } = useEventBus()
    const handler = vi.fn()

    expect(() => {
      on('remove.test', handler)
      off('remove.test', handler)
    }).not.toThrow()
  })

  it('supports multiple handlers for the same event type', () => {
    const { on, off } = useEventBus()
    const handler1 = vi.fn()
    const handler2 = vi.fn()

    expect(() => {
      on('multi.event', handler1)
      on('multi.event', handler2)

      off('multi.event', handler1)
      off('multi.event', handler2)
    }).not.toThrow()
  })

  it('off() is safe for unregistered handler', () => {
    const { off } = useEventBus()
    const handler = vi.fn()

    // Should not throw
    expect(() => off('nonexistent.event', handler)).not.toThrow()
  })
})

// ---------------------------------------------------------------------------
// useTheme
// ---------------------------------------------------------------------------

describe('useTheme', () => {
  it('returns a readonly themeMode ref', () => {
    const { themeMode } = useTheme()
    expect(themeMode).toBeDefined()
    expect(themeMode.value).toBeDefined()
    // Attempting to set a readonly ref logs a warning but doesn't throw;
    // instead, verify it is a DeepReadonly type by checking the value reads correctly.
    expect(typeof themeMode.value).toBe('string')
  })

  it('setTheme updates localStorage and themeMode', () => {
    const { themeMode, setTheme } = useTheme()

    setTheme('light')
    expect(themeMode.value).toBe('light')
    expect(localStorage.getItem('jclaw-theme')).toBe('light')

    setTheme('dark')
    expect(themeMode.value).toBe('dark')
    expect(localStorage.getItem('jclaw-theme')).toBe('dark')

    setTheme('system')
    expect(themeMode.value).toBe('system')
    expect(localStorage.getItem('jclaw-theme')).toBe('system')
  })
})

// ---------------------------------------------------------------------------
// useProviders
// ---------------------------------------------------------------------------

describe('useProviders', () => {
  function makeConfigRef(entries: { key: string, value: string }[]): Ref<ConfigData | null> {
    return ref({ entries })
  }

  it('parses providers from config entries', () => {
    const configData = makeConfigRef([
      { key: 'provider.custom-compat.baseUrl', value: 'https://llm.example.test' },
      { key: 'provider.custom-compat.apiKey', value: 'sk-xxxx****' },
      { key: 'provider.custom-compat.models', value: '[{"id":"gpt-4","name":"GPT-4"}]' },
    ])

    const { providers } = useProviders(configData)
    expect(providers.value).toHaveLength(1)
    expect(providers.value[0]!.name).toBe('custom-compat')
    expect(providers.value[0]!.models).toHaveLength(1)
    expect(providers.value[0]!.models[0]!.id).toBe('gpt-4')
  })

  it('returns empty array for null config', () => {
    const configData = ref(null) as Ref<ConfigData | null>
    const { providers } = useProviders(configData)
    expect(providers.value).toEqual([])
  })

  it('returns empty array for empty entries', () => {
    const configData = makeConfigRef([])
    const { providers } = useProviders(configData)
    expect(providers.value).toEqual([])
  })

  it('filters out providers with empty API key', () => {
    const configData = makeConfigRef([
      { key: 'provider.custom-compat.baseUrl', value: 'https://llm.example.test' },
      { key: 'provider.custom-compat.apiKey', value: '(empty)' },
      { key: 'provider.custom-compat.models', value: '[{"id":"gpt-4"}]' },
    ])

    const { providers } = useProviders(configData)
    expect(providers.value).toHaveLength(0)
  })

  it('filters out providers with blank API key', () => {
    const configData = makeConfigRef([
      { key: 'provider.test.baseUrl', value: 'http://localhost' },
      { key: 'provider.test.apiKey', value: '' },
    ])

    const { providers } = useProviders(configData)
    expect(providers.value).toHaveLength(0)
  })

  it('handles multiple providers', () => {
    const configData = makeConfigRef([
      { key: 'provider.custom-compat.baseUrl', value: 'https://llm.example.test' },
      { key: 'provider.custom-compat.apiKey', value: 'sk-xxxx****' },
      { key: 'provider.custom-compat.models', value: '[{"id":"gpt-4"}]' },
      { key: 'provider.anthropic.baseUrl', value: 'https://api.anthropic.com' },
      { key: 'provider.anthropic.apiKey', value: 'sk-ant-xxxx****' },
      { key: 'provider.anthropic.models', value: '[{"id":"claude-opus-4-6","name":"Claude Opus 4.6"}]' },
    ])

    const { providers } = useProviders(configData)
    expect(providers.value).toHaveLength(2)
    const names = providers.value.map(p => p.name)
    expect(names).toContain('custom-compat')
    expect(names).toContain('anthropic')
  })

  it('handles malformed models JSON gracefully', () => {
    const configData = makeConfigRef([
      { key: 'provider.broken.baseUrl', value: 'http://localhost' },
      { key: 'provider.broken.apiKey', value: 'key-xxxx' },
      { key: 'provider.broken.models', value: 'not-valid-json' },
    ])

    const { providers } = useProviders(configData)
    expect(providers.value).toHaveLength(1)
    expect(providers.value[0]!.models).toEqual([])
  })

  it('detects a masked API key (****) as configured', () => {
    const configData = makeConfigRef([
      { key: 'provider.ollama.baseUrl', value: 'http://localhost:11434' },
      { key: 'provider.ollama.apiKey', value: '****' },
      { key: 'provider.ollama.models', value: '[]' },
    ])

    const { providers } = useProviders(configData)
    // Masked key is non-empty and not "(empty)", so provider should be included
    expect(providers.value).toHaveLength(1)
    expect(providers.value[0]!.name).toBe('ollama')
  })

  it('ignores non-provider config entries', () => {
    const configData = makeConfigRef([
      { key: 'system.name', value: 'jclaw' },
      { key: 'provider.custom-compat.apiKey', value: 'sk-xxxx' },
      { key: 'provider.custom-compat.models', value: '[{"id":"gpt-4"}]' },
    ])

    const { providers } = useProviders(configData)
    expect(providers.value).toHaveLength(1)
    expect(providers.value[0]!.name).toBe('custom-compat')
  })

  // JCLAW-110: enabled-flag filter mirrors the backend TelegramModelSelector
  // so the web chat dropdown and /model keyboard agree on which providers
  // are visible. Missing key ⇒ enabled; "false" ⇒ filtered out.

  it('filters out providers explicitly disabled via .enabled=false', () => {
    const configData = makeConfigRef([
      { key: 'provider.custom-compat.apiKey', value: 'sk-xxxx' },
      { key: 'provider.custom-compat.models', value: '[{"id":"gpt-4"}]' },
      { key: 'provider.ollama.apiKey', value: 'xxxx' },
      { key: 'provider.ollama.models', value: '[{"id":"llama"}]' },
      { key: 'provider.ollama.enabled', value: 'false' },
    ])

    const { providers } = useProviders(configData)
    expect(providers.value).toHaveLength(1)
    expect(providers.value[0]!.name).toBe('custom-compat')
  })

  it('keeps providers with .enabled=true or missing key', () => {
    const configData = makeConfigRef([
      { key: 'provider.custom-compat.apiKey', value: 'sk-xxxx' },
      { key: 'provider.custom-compat.models', value: '[{"id":"gpt-4"}]' },
      { key: 'provider.custom-compat.enabled', value: 'true' },
      { key: 'provider.ollama.apiKey', value: 'xxxx' },
      { key: 'provider.ollama.models', value: '[{"id":"llama"}]' },
      // no .enabled key for ollama → visible by default
    ])

    const { providers } = useProviders(configData)
    expect(providers.value).toHaveLength(2)
  })

  it('enabled-flag match is case-insensitive', () => {
    const configData = makeConfigRef([
      { key: 'provider.custom-compat.apiKey', value: 'sk-xxxx' },
      { key: 'provider.custom-compat.enabled', value: 'FALSE' },
    ])

    const { providers } = useProviders(configData)
    expect(providers.value).toHaveLength(0)
  })
})

// ---------------------------------------------------------------------------
// providerLabel (JF-1471)
// ---------------------------------------------------------------------------

describe('providerLabel', () => {
  it('prefers the display name, then the built-in label, then the name', () => {
    expect(providerLabel('openrouter', '  Team Router  ')).toBe('Team Router')
    expect(providerLabel('openrouter')).toBe('OpenRouter')
    expect(providerLabel('llama-cpp', null)).toBe('llama.cpp')
    expect(providerLabel('jf1471-custom')).toBe('jf1471-custom')
  })

  it('gives a provider chosen by a display name its own name beside it, and leaves a built-in label bare', () => {
    expect(providerChoiceLabel('jf1471-claude', 'Team Claude')).toBe('Team Claude (jf1471-claude)')
    expect(providerChoiceLabel('openrouter', 'Team Router')).toBe('Team Router (openrouter)')
    expect(providerChoiceLabel('openrouter')).toBe('OpenRouter')
    expect(providerChoiceLabel('jf1471-custom', '  ')).toBe('jf1471-custom')
    expect(providerChoiceLabel('jf1471-custom', 'jf1471-custom')).toBe('jf1471-custom')
  })

  it('treats a blank display name as none', () => {
    expect(providerLabel('openrouter', '   ')).toBe('OpenRouter')
    expect(providerLabel('jf1471-custom', '')).toBe('jf1471-custom')
  })

  it('reads the display name a provider\'s config row holds', () => {
    const config = { entries: [
      { key: 'provider.jf1471-a.displayName', value: ' Team A ' },
      { key: 'provider.jf1471-b.displayName', value: '' },
    ] } as ConfigData
    expect(configuredDisplayName('jf1471-a', config)).toBe('Team A')
    expect(configuredDisplayName('jf1471-b', config)).toBeUndefined()
    expect(configuredDisplayName('jf1471-c', config)).toBeUndefined()
    expect(configuredDisplayName('jf1471-a', null)).toBeUndefined()
  })

  it('rides on the providers useProviders extracts', () => {
    const config = ref<ConfigData | null>({ entries: [
      { key: 'provider.jf1471-a.apiKey', value: 'k' },
      { key: 'provider.jf1471-a.displayName', value: 'Team A' },
      { key: 'provider.jf1471-b.apiKey', value: 'k' },
    ] })
    const { providers } = useProviders(config)
    expect(providers.value.map(p => [p.name, p.displayName])).toEqual([['jf1471-a', 'Team A'], ['jf1471-b', undefined]])
  })
})

// ---------------------------------------------------------------------------
// isOllamaProvider
// ---------------------------------------------------------------------------

describe('isOllamaProvider', () => {
  it('follows the provider name when no type row is set', () => {
    const none = { entries: [{ key: 'provider.ollama-cloud.baseUrl', value: 'https://ollama.com/v1' }] } as ConfigData
    expect(isOllamaProvider('ollama-cloud', none)).toBe(true)
    expect(isOllamaProvider('Ollama-Local', none)).toBe(true)
    expect(isOllamaProvider('openrouter', none)).toBe(false)
  })

  it('follows the type row over the name (JF-1463)', () => {
    const typed = {
      entries: [
        { key: 'provider.ollama-backup.type', value: 'openai-compatible' },
        { key: 'provider.gpu-box.type', value: ' Ollama ' },
      ],
    } as ConfigData
    expect(isOllamaProvider('ollama-backup', typed)).toBe(false)
    expect(isOllamaProvider('gpu-box', typed)).toBe(true)
  })

  it('falls back to the name for a blank type row or absent config', () => {
    const blank = { entries: [{ key: 'provider.ollama-x.type', value: '' }] } as ConfigData
    expect(isOllamaProvider('ollama-x', blank)).toBe(true)
    expect(isOllamaProvider('ollama-x', null)).toBe(true)
    expect(isOllamaProvider('gpu-box', undefined)).toBe(false)
  })
})

// ---------------------------------------------------------------------------
// isLocalProvider
// ---------------------------------------------------------------------------

describe('isLocalProvider', () => {
  // The classification the backend seeds for the four self-hosted providers.
  const seeded = {
    entries: [
      { key: 'provider.ollama-local.local', value: 'true' },
      { key: 'provider.lm-studio.local', value: 'true' },
      { key: 'provider.vllm.local', value: 'true' },
      { key: 'provider.llama-cpp.local', value: 'true' },
      { key: 'provider.custom-compat.baseUrl', value: 'https://llm.example.test/v1' },
      { key: 'provider.together.baseUrl', value: 'https://api.together.xyz/v1' },
    ],
  } as ConfigData

  it('matches the Local subsection of Settings → LLM Providers', () => {
    expect(isLocalProvider('ollama-local', seeded)).toBe(true)
    expect(isLocalProvider('lm-studio', seeded)).toBe(true)
    expect(isLocalProvider('vllm', seeded)).toBe(true)
    expect(isLocalProvider('llama-cpp', seeded)).toBe(true)
  })

  it('treats remote providers as non-local', () => {
    // Absent means remote, which is why no cloud row carries the key.
    expect(isLocalProvider('ollama-cloud', seeded)).toBe(false)
    expect(isLocalProvider('custom-compat', seeded)).toBe(false)
    expect(isLocalProvider('openrouter', seeded)).toBe(false)
    expect(isLocalProvider('together', seeded)).toBe(false)
  })

  it('follows a reclassification rather than the provider name', () => {
    // JCLAW-1102: the whole point of reading the key. llama-cpp was hardcoded
    // local and every other name hardcoded remote, so a name-based check fails here — and
    // chat's prefill label would then contradict Settings and the memory gate.
    const flipped = {
      entries: [
        { key: 'provider.llama-cpp.local', value: 'false' },
        { key: 'provider.custom-compat.local', value: 'true' },
      ],
    } as ConfigData
    expect(isLocalProvider('llama-cpp', flipped)).toBe(false)
    expect(isLocalProvider('custom-compat', flipped)).toBe(true)
  })

  it('defaults an unknown provider to remote', () => {
    // Mirrors the Settings grouping: an operator-added provider lands under
    // Remote until it is declared local, so it never claims a prefill window.
    expect(isLocalProvider('some-new-provider', seeded)).toBe(false)
  })

  it('is false for a missing provider name or absent config', () => {
    expect(isLocalProvider(null, seeded)).toBe(false)
    expect(isLocalProvider(undefined, seeded)).toBe(false)
    // selectedModelKey is "" before a model resolves, so split('::')[0] is "".
    expect(isLocalProvider('', seeded)).toBe(false)
    // Config has not landed yet on first paint — remote is the safe default.
    expect(isLocalProvider('ollama-local', null)).toBe(false)
  })
})
