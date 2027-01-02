import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import { clearNuxtData } from '#app'
import SettingsCodingPanel from '~/components/settings/SettingsCodingPanel.vue'
import { useProvideSettingsConfig } from '~/composables/useSettingsConfig'
import { openPicker, picker, pickerOptions, pickerOptionValues, pickValue } from './searchable-select-driver'

/**
 * The Coding settings panel: ACP harness auto-detection, custom-harness
 * registration, the harness model override, and the read-only preview of what a
 * runtime="acp" spawn actually launches. The panel injects the page-provided
 * settings-config context, so it's wrapped in a provider harness to mount
 * standalone. Covers: detected harnesses render as chips (available clickable,
 * missing disabled); one click fills BOTH subagent.acp.command and
 * subagent.acp.harness; a submitted custom command is probed and, when its
 * binary resolves, becomes a new chip (else an inline error); removing a custom
 * chip deletes it; the model override writes both acp model keys; and the launch
 * preview shows the per-harness flags without them being stored in the command.
 */
interface DetectedHarness {
  id: string
  name: string
  command: string
  harness: string
  available: boolean
  reason: string
  custom: boolean
  acpSupport: string
  acpDetail: string
}

interface CommandPreview {
  command: string
  harness: string
  effective: string
  env: string[]
  rejection: string | null
  acpAdapter: boolean
  permissionMode: string | null
}

const Harness = defineComponent({
  setup() {
    useProvideSettingsConfig()
    return () => h(SettingsCodingPanel)
  },
})

let harnesses: DetectedHarness[] = []
let preview: CommandPreview
let configPosts: Record<string, unknown>[] = []
let addedCommands: string[] = []
let removedCommands: string[] = []

let configDeletes: string[] = []
let extraEntries: { key: string, value: string }[] = []
let sandbox = { available: true, mechanism: 'bwrap', reason: '' }

// One configured provider so the acp.model picker has a provider::model option.
registerEndpoint('/api/config', {
  method: 'GET',
  handler: () => ({
    entries: [
      { key: 'subagent.acp.command', value: 'claude -p' },
      { key: 'provider.ollama.baseUrl', value: 'http://localhost:11434/v1' },
      { key: 'provider.ollama.models', value: JSON.stringify([{ id: 'qwen3.5:9b', name: 'Qwen 3.5 9B' }]) },
      ...extraEntries,
    ],
  }),
})
registerEndpoint('/api/config/subagent.acp.modelProvider', {
  method: 'DELETE',
  handler: () => {
    configDeletes.push('subagent.acp.modelProvider')
    return { status: 'ok' }
  },
})
registerEndpoint('/api/config/subagent.acp.modelId', {
  method: 'DELETE',
  handler: () => {
    configDeletes.push('subagent.acp.modelId')
    return { status: 'ok' }
  },
})
registerEndpoint('/api/config', {
  method: 'POST',
  handler: async (event) => {
    const { readBody } = await import('h3')
    configPosts.push(await readBody(event) as Record<string, unknown>)
    return { status: 'ok' }
  },
})
registerEndpoint('/api/providers', () => [])
registerEndpoint('/api/sandbox', () => sandbox)
registerEndpoint('/api/subagents/acp-harnesses', { method: 'GET', handler: () => ({ harnesses }) })
registerEndpoint('/api/subagents/acp-command', { method: 'GET', handler: () => preview })
registerEndpoint('/api/subagents/acp-harnesses', {
  method: 'POST',
  handler: async (event) => {
    const { readBody } = await import('h3')
    const cmd = (await readBody(event) as { command: string }).command
    addedCommands.push(cmd)
    const available = cmd.includes('good')
    const chip: DetectedHarness = {
      id: `custom:${cmd}`, name: cmd.split(/\s+/)[0]!, command: cmd, harness: 'generic',
      available, reason: available ? 'available' : 'binary not found on PATH', custom: true,
      acpSupport: 'none', acpDetail: '',
    }
    if (available) harnesses.push(chip)
    return chip
  },
})
registerEndpoint('/api/subagents/acp-harnesses', {
  method: 'DELETE',
  handler: async (event) => {
    const { getQuery } = await import('h3')
    const cmd = getQuery(event).command as string
    removedCommands.push(cmd)
    harnesses = harnesses.filter(x => x.command !== cmd)
    return { harnesses }
  },
})

beforeEach(() => {
  clearNuxtData()
  configPosts = []
  configDeletes = []
  addedCommands = []
  removedCommands = []
  extraEntries = []
  sandbox = { available: true, mechanism: 'bwrap', reason: '' }
  harnesses = [
    { id: 'claude', name: 'Claude Code', command: 'claude -p', harness: 'claude', available: true, reason: 'available', custom: false, acpSupport: 'adapter-missing', acpDetail: 'Needs the claude-code-acp adapter' },
    { id: 'codex', name: 'Codex', command: 'codex exec', harness: 'codex', available: false, reason: 'codex not found on PATH', custom: false, acpSupport: 'none', acpDetail: 'No ACP — runs via the stdin/stdout wrapper' },
  ]
  // No model override: the launch is the configured command verbatim.
  preview = {
    command: 'my-agent run', harness: 'generic', effective: 'my-agent run', env: [], rejection: null, acpAdapter: false,
    permissionMode: null,
  }
})

describe('SettingsCodingPanel — ACP harness detection', () => {
  it('renders a chip per detected harness; available is clickable, missing is disabled', async () => {
    const c = await mountSuspended(Harness)
    await flushPromises()

    const claude = c.findAll('button').find(b => b.text().includes('Claude Code'))!
    const codex = c.findAll('button').find(b => b.text().includes('Codex'))!
    expect(claude).toBeTruthy()
    expect(claude.text()).toContain('claude -p')
    expect(claude.attributes('disabled')).toBeUndefined()
    expect(codex.attributes('disabled')).toBeDefined()
  })

  it('badges each chip with its ACP support', async () => {
    const c = await mountSuspended(Harness)
    await flushPromises()

    // claude → adapter-missing → the "ACP · adapter" badge; codex → none → stdin/stdout.
    expect(c.find('[data-testid="acp-badge-claude"]').text()).toBe('ACP · adapter')
    expect(c.find('[data-testid="acp-badge-claude"]').attributes('title')).toContain('claude-code-acp')
    expect(c.find('[data-testid="acp-badge-codex"]').text()).toBe('stdin/stdout')
  })

  it('clicking an available harness POSTs both acp.command and acp.harness', async () => {
    const c = await mountSuspended(Harness)
    await flushPromises()

    const claude = c.findAll('button').find(b => b.text().includes('Claude Code'))!
    await claude.trigger('click')
    await vi.waitFor(() => expect(configPosts).toHaveLength(2))

    expect(configPosts).toContainEqual({ key: 'subagent.acp.command', value: 'claude -p' })
    expect(configPosts).toContainEqual({ key: 'subagent.acp.harness', value: 'claude' })
  })

  it('adding a resolvable custom command probes it and shows a new chip', async () => {
    const c = await mountSuspended(Harness)
    await flushPromises()

    const input = c.find('input[aria-label="Custom harness command"]')
    await input.setValue('good-tool run')
    await c.findAll('button').find(b => b.text().trim() === 'Add')!.trigger('click')
    await vi.waitFor(() => expect(addedCommands).toContain('good-tool run'))
    await flushPromises()

    // The new chip is now listed after the refresh.
    expect(c.findAll('button').some(b => b.text().includes('good-tool run'))).toBe(true)
  })

  it('adding an unresolved custom command shows an inline error and no chip', async () => {
    const c = await mountSuspended(Harness)
    await flushPromises()

    const input = c.find('input[aria-label="Custom harness command"]')
    await input.setValue('missing-tool run')
    await c.findAll('button').find(b => b.text().trim() === 'Add')!.trigger('click')
    await vi.waitFor(() => expect(addedCommands).toContain('missing-tool run'))
    await flushPromises()

    expect(c.text()).toContain('binary not found on PATH')
    expect(c.findAll('button').some(b => b.text().includes('missing-tool run'))).toBe(false)
  })

  it('removing a custom chip deletes it', async () => {
    harnesses.push({
      id: 'custom:aider --message', name: 'aider', command: 'aider --message', harness: 'generic',
      available: true, reason: 'available', custom: true, acpSupport: 'none', acpDetail: '',
    })
    const c = await mountSuspended(Harness)
    await flushPromises()

    await c.find('button[aria-label="Remove custom harness"]').trigger('click')
    await vi.waitFor(() => expect(removedCommands).toContain('aider --message'))
    await flushPromises()

    expect(c.findAll('button').some(b => b.text().includes('aider --message'))).toBe(false)
  })
})

describe('SettingsCodingPanel — acp harness model override', () => {
  it('offers the configured provider models and POSTs both acp model keys on pick', async () => {
    const c = await mountSuspended(Harness)
    await flushPromises()

    expect(pickerOptionValues(await openPicker(c, 'ACP harness model'))).toEqual(['', 'ollama::qwen3.5:9b'])

    await pickValue(c, 'ACP harness model', 'ollama::qwen3.5:9b')
    await vi.waitFor(() => expect(configPosts).toHaveLength(2))
    expect(configPosts).toContainEqual({ key: 'subagent.acp.modelProvider', value: 'ollama' })
    expect(configPosts).toContainEqual({ key: 'subagent.acp.modelId', value: 'qwen3.5:9b' })
  })

  it('shows a model saved with no provider, and picking it again writes nothing', async () => {
    extraEntries = [{ key: 'subagent.acp.modelId', value: 'gemini-3-flash' }]
    const c = await mountSuspended(Harness)
    await flushPromises()

    expect(picker(c, 'ACP harness model').text()).toBe('gemini-3-flash (no provider)')
    expect(pickerOptions(await openPicker(c, 'ACP harness model'))).toEqual([
      'Harness default (the CLI\'s own model and login)',
      'gemini-3-flash (no provider)',
      'ollama / Qwen 3.5 9B · qwen3.5:9b',
    ])

    await pickValue(c, 'ACP harness model', '::gemini-3-flash')
    await flushPromises()
    expect(configPosts).toEqual([])
    expect(configDeletes).toEqual([])
  })

  it('a model saved with no provider gives way to the harness default or a provider\'s model', async () => {
    extraEntries = [{ key: 'subagent.acp.modelProvider', value: '' }, { key: 'subagent.acp.modelId', value: 'gemini-3-flash' }]
    const c = await mountSuspended(Harness)
    await flushPromises()

    await pickValue(c, 'ACP harness model', '')
    await vi.waitFor(() => expect(configDeletes).toEqual(['subagent.acp.modelProvider', 'subagent.acp.modelId']))
    expect(configPosts).toEqual([])

    await pickValue(c, 'ACP harness model', 'ollama::qwen3.5:9b')
    await vi.waitFor(() => expect(configPosts).toEqual([
      { key: 'subagent.acp.modelProvider', value: 'ollama' },
      { key: 'subagent.acp.modelId', value: 'qwen3.5:9b' },
    ]))
  })

  it('picking the harness default DELETEs both acp model keys', async () => {
    const c = await mountSuspended(Harness)
    await flushPromises()

    await pickValue(c, 'ACP harness model', '')
    await vi.waitFor(() => expect(configDeletes).toHaveLength(2))
    expect(configDeletes).toEqual(['subagent.acp.modelProvider', 'subagent.acp.modelId'])
    expect(configPosts).toEqual([])
  })
})

describe('SettingsCodingPanel — effective launch preview', () => {
  it('stays hidden while the launch is the configured command verbatim', async () => {
    const c = await mountSuspended(Harness)
    await flushPromises()

    expect(c.find('[data-testid="acp-launch-preview"]').exists()).toBe(false)
  })

  it('shows the per-harness model flags and the env the override travels in', async () => {
    preview = {
      command: 'claude -p',
      harness: 'claude',
      effective: 'claude -p --permission-mode bypassPermissions --model qwen3.5:9b',
      env: ['ANTHROPIC_MODEL', 'ANTHROPIC_BASE_URL', 'ANTHROPIC_AUTH_TOKEN'],
      rejection: null,
      acpAdapter: false,
      permissionMode: 'bypassPermissions',
    }
    const c = await mountSuspended(Harness)
    await flushPromises()

    const row = c.find('[data-testid="acp-launch-preview"]')
    expect(row.exists()).toBe(true)
    expect(row.text()).toContain('claude -p --permission-mode bypassPermissions --model qwen3.5:9b')
    // The harness id is what picks --model over -m, so it's named beside the command.
    expect(row.text()).toContain('harness claude')
    expect(row.text()).toContain('ANTHROPIC_BASE_URL')
    // The flags are appended at launch, never written back into the command.
    expect(configPosts).toEqual([])
  })

  it('says when real ACP over stdio replaces the configured command', async () => {
    preview = {
      command: 'claude -p', harness: 'claude', effective: 'claude-agent-acp',
      env: ['ANTHROPIC_MODEL'], rejection: null, acpAdapter: true, permissionMode: 'bypassPermissions',
    }
    const c = await mountSuspended(Harness)
    await flushPromises()

    const row = c.find('[data-testid="acp-launch-preview"]')
    expect(row.text()).toContain('claude-agent-acp')
    expect(row.text()).toContain('replaces the command above')
  })

  it('names the permission mode JClaw runs Claude Code in, and none for a harness it leaves alone', async () => {
    preview = {
      command: 'claude -p', harness: 'claude', effective: 'claude-agent-acp',
      env: [], rejection: null, acpAdapter: true, permissionMode: 'bypassPermissions',
    }
    const claude = await mountSuspended(Harness)
    await flushPromises()
    expect(claude.find('[data-testid="acp-permission-mode"]').text().replace(/\s+/g, ' ')).toBe(
      'runs in bypassPermissions mode, whatever the harness\'s own settings say: it asks no one before an action and '
      + 'runs no auto-mode review, so JClaw\'s sandbox around the run is its only limit')
    claude.unmount()

    preview = {
      command: 'codex exec', harness: 'codex', effective: 'codex exec -m gpt-5', env: [], rejection: null,
      acpAdapter: false, permissionMode: null,
    }
    const codex = await mountSuspended(Harness)
    await flushPromises()
    expect(codex.find('[data-testid="acp-launch-preview"]').exists()).toBe(true)
    expect(codex.find('[data-testid="acp-permission-mode"]').exists()).toBe(false)
  })

  it('surfaces a harness that cannot take the override', async () => {
    preview = {
      command: 'opencode run', harness: 'opencode', effective: 'opencode run', env: [],
      rejection: 'harness \'opencode\' takes no model override from JClaw; set its model in the harness\'s own configuration.',
      acpAdapter: false,
      permissionMode: null,
    }
    const c = await mountSuspended(Harness)
    await flushPromises()

    expect(c.find('[data-testid="acp-launch-preview"]').text()).toContain('takes no model override')
  })
})

describe('SettingsCodingPanel — coding run folder', () => {
  it('shows the workspace default while the key is unset', async () => {
    const c = await mountSuspended(Harness)
    await flushPromises()

    expect(c.find('[data-testid="acp-workdir"]').text()).toBe('workspace/<agent>/coding (default)')
  })

  it('shows the saved folder', async () => {
    extraEntries = [{ key: 'subagent.acp.workdir', value: '~/Programming' }]
    const c = await mountSuspended(Harness)
    await flushPromises()

    expect(c.find('[data-testid="acp-workdir"]').text()).toBe('~/Programming')
  })

  it('POSTs the folder the operator types', async () => {
    const c = await mountSuspended(Harness)
    await flushPromises()

    await c.find('button[aria-label="Edit coding run folder"]').trigger('click')
    await c.find('input[aria-label="Coding run folder"]').setValue(' ~/jclaw-coding-runs ')
    await c.find('button[aria-label="Save coding run folder"]').trigger('click')
    await flushPromises()

    expect(configPosts).toContainEqual({ key: 'subagent.acp.workdir', value: '~/jclaw-coding-runs' })
  })
})

describe('SettingsCodingPanel — sandbox and mode', () => {
  const sandboxSelect = 'select[aria-label="Coding harness sandbox"]'
  const modeSelect = 'select[aria-label="Coding harness mode"]'

  it('shows Off and batch when neither key is set', async () => {
    const c = await mountSuspended(Harness)
    await flushPromises()

    expect(c.find<HTMLSelectElement>(sandboxSelect).element.value).toBe('false')
    expect(c.find<HTMLSelectElement>(modeSelect).element.value).toBe('batch')
  })

  it('shows the saved values, normalized as the backend reads them', async () => {
    extraEntries = [
      { key: 'subagent.acp.sandbox', value: 'TRUE' },
      { key: 'subagent.acp.mode', value: 'JSON' },
    ]
    const c = await mountSuspended(Harness)
    await flushPromises()

    expect(c.find<HTMLSelectElement>(sandboxSelect).element.value).toBe('true')
    expect(c.find<HTMLSelectElement>(modeSelect).element.value).toBe('json')
  })

  it('shows Off and batch for values the runtime falls back from', async () => {
    extraEntries = [
      { key: 'subagent.acp.sandbox', value: 'yes' },
      { key: 'subagent.acp.mode', value: 'foo' },
    ]
    const c = await mountSuspended(Harness)
    await flushPromises()

    expect(c.find<HTMLSelectElement>(sandboxSelect).element.value).toBe('false')
    expect(c.find<HTMLSelectElement>(modeSelect).element.value).toBe('batch')
  })

  it('POSTs the chosen sandbox and mode', async () => {
    const c = await mountSuspended(Harness)
    await flushPromises()

    await c.find(sandboxSelect).setValue('untrusted')
    await flushPromises()
    await c.find(modeSelect).setValue('rpc')
    await flushPromises()

    expect(configPosts).toContainEqual({ key: 'subagent.acp.sandbox', value: 'untrusted' })
    expect(configPosts).toContainEqual({ key: 'subagent.acp.mode', value: 'rpc' })
  })

  it('shows medium for app builds until a level is saved, and POSTs the one chosen', async () => {
    const effortSelect = 'select[aria-label="Effort for app builds"]'
    for (const [saved, shown] of [[undefined, 'medium'], ['bogus', 'medium'], ['XHIGH', 'xhigh'], ['harness', 'harness']] as const) {
      extraEntries = saved ? [{ key: 'subagent.acp.appEffort', value: saved }] : []
      const c = await mountSuspended(Harness)
      await flushPromises()
      expect(c.find<HTMLSelectElement>(effortSelect).element.value, String(saved)).toBe(shown)
      c.unmount()
      clearNuxtData()
    }
    const c = await mountSuspended(Harness)
    await flushPromises()
    await c.find(effortSelect).setValue('high')
    await flushPromises()
    expect(configPosts).toContainEqual({ key: 'subagent.acp.appEffort', value: 'high' })
  })

  it('says when the host has no sandbox mechanism, and only then', async () => {
    let c = await mountSuspended(Harness)
    await flushPromises()
    expect(c.find('[data-testid="sandbox-unavailable"]').exists()).toBe(false)

    clearNuxtData()
    sandbox = { available: false, mechanism: 'sandbox-exec', reason: '\'sandbox-exec\' is not available' }
    c = await mountSuspended(Harness)
    await flushPromises()
    const note = c.find('[data-testid="sandbox-unavailable"]')
    expect(note.exists()).toBe(true)
    expect(note.text()).toContain('\'sandbox-exec\' is not available')
  })
})
