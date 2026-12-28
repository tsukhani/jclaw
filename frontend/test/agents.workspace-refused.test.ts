import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { setResponseStatus, type H3Event } from 'h3'
import Agents from '~/pages/agents/[[name]].vue'

/** JF-1568: JClaw opens no file of an agent whose workspace is refused, and its page says why, never that the files are empty. */
const REASON = '/w/helper, the agent\'s workspace, leads through a link into /w/other, the workspace of the agent other.'
  + ' Replace the link with a real folder.'

let undo: (() => void)[] = []

function refuse(path: string) {
  undo.push(registerEndpoint(path, (event: H3Event) => {
    setResponseStatus(event, 409)
    return { type: 'error', code: 'workspace_refused', message: REASON }
  }))
}

beforeEach(() => {
  clearNuxtData()
  registerEndpoint('/api/agents', () => [
    { id: 2, name: 'helper', modelProvider: 'openrouter', modelId: 'gpt-4',
      enabled: true, isMain: false, providerConfigured: true,
      thinkingMode: null, compressionEnabled: false, compressionJson: false, compressionCode: false,
      compressionText: false, compressionTargetRatio: 0.3, acpAllowed: false,
      createdAt: '2026-04-10T10:00:00Z', updatedAt: '2026-04-20T10:00:00Z' },
  ])
  registerEndpoint('/api/config', () => ({
    entries: [
      { key: 'provider.openrouter.baseUrl', value: 'https://openrouter.ai/api/v1' },
      { key: 'provider.openrouter.apiKey', value: 'xxxx****' },
      { key: 'provider.openrouter.models', value: '[{"id":"gpt-4","name":"GPT-4","supportsThinking":false}]' },
    ],
  }))
  registerEndpoint('/api/tools/meta', () => [])
  registerEndpoint('/api/agents/2/tools', () => [])
  registerEndpoint('/api/agents/2/tool-approvals', () => [])
})

afterEach(() => {
  undo.forEach(off => off())
  undo = []
})

function answer(path: string, body: unknown) {
  undo.push(registerEndpoint(path, () => body))
}

async function openHelper() {
  const component = await mountSuspended(Agents, { route: '/agents/helper' })
  await vi.waitFor(() => expect(component.find('textarea').exists()).toBe(true))
  await flushPromises()
  return component
}

describe('Agents page — an agent whose workspace JClaw refuses', () => {
  it('shows the reason in place of its files and of its skills', async () => {
    refuse('/api/agents/2/workspace/AGENT.md')
    refuse('/api/agents/2/skills')
    answer('/api/agents/2/workspace-tree', { entries: [], total: 0 })

    const component = await openHelper()

    await vi.waitFor(() => expect(component.findAll('[data-testid="api-error"]').map(a => a.text()))
      .toEqual([REASON, REASON]))
    expect((component.find('textarea').element as HTMLTextAreaElement).value).toBe('')
  })

  it('shows the reason in place of the listing of its workspace', async () => {
    answer('/api/agents/2/workspace/AGENT.md', { content: '' })
    answer('/api/agents/2/skills', [])
    refuse('/api/agents/2/workspace-tree')

    const component = await openHelper()

    const panel = component.find('[data-testid="workspace-manager"]')
    await vi.waitFor(() => expect(panel.findAll('[data-testid="api-error"]').map(a => a.text())).toEqual([REASON]))
    expect(panel.text()).not.toContain('The workspace is empty.')
    expect(component.findAll('[data-testid="api-error"]')).toHaveLength(1)
  })

  it('shows the reason when the operator asks for the files to be checked', async () => {
    refuse('/api/agents/2/workspace-scan')
    const component = await openHelper()

    await vi.waitFor(() => expect(component.findAll('button').some(b => b.text() === 'Check files')).toBe(true))
    await component.findAll('button').find(b => b.text() === 'Check files')!.trigger('click')

    await vi.waitFor(() => expect(component.find('[data-testid="workspace-scan-status"] .text-danger').text()).toBe(REASON))
  })

  it('shows a file not written yet as an empty one, with no error', async () => {
    undo.push(registerEndpoint('/api/agents/2/workspace/AGENT.md', (event: H3Event) => {
      setResponseStatus(event, 404)
      return { type: 'error', code: 'not_found', message: 'Not found' }
    }))
    answer('/api/agents/2/skills', [])
    answer('/api/agents/2/workspace-tree', { entries: [], total: 0 })

    const component = await openHelper()

    expect(component.findAll('[data-testid="api-error"]').map(a => a.text())).toEqual([])
    expect((component.find('textarea').element as HTMLTextAreaElement).value).toBe('')
  })
})
