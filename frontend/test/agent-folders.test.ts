import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { readBody, setResponseStatus } from 'h3'
import AgentFolders from '~/components/agents/AgentFolders.vue'

/** JF-1684: the folders outside its workspace that the operator opens to a custom agent. */
describe('AgentFolders', () => {
  const KEY = 'agent.helper.folders'
  let stored: Array<{ key: string, value: string }>
  let saves: Array<{ key: string, value: string }>
  let refusal: string | null
  let unregister: Array<() => void>

  beforeEach(() => {
    stored = []
    saves = []
    refusal = null
    unregister = [
      registerEndpoint('/api/config', { method: 'GET', handler: () => ({ entries: stored }) }),
      registerEndpoint('/api/config', {
        method: 'POST',
        handler: async (event) => {
          const body = await readBody(event) as { key: string, value: string }
          saves.push(body)
          if (!refusal) return { ...body, status: 'ok' }
          setResponseStatus(event, 403)
          return { type: 'error', code: 'forbidden', message: refusal }
        },
      }),
    ]
  })

  afterEach(() => unregister.forEach(off => off()))

  async function open() {
    const component = await mountSuspended(AgentFolders, { props: { agentName: 'helper' } })
    await vi.waitFor(() => expect(component.find('form').exists()).toBe(true))
    return component
  }

  const lastSave = () => ({ key: saves.at(-1)!.key, value: JSON.parse(saves.at(-1)!.value) })

  it('adds a folder to an empty list, read only unless told otherwise', async () => {
    const component = await open()
    expect(component.findAll('li')).toHaveLength(0)
    expect(component.find('button[type="submit"]').attributes('disabled')).toBeDefined()

    await component.find('input[name="agent-folder"]').setValue('  ~/Projects/site ')
    await component.find('form').trigger('submit')

    await vi.waitFor(() => expect(component.findAll('li')).toHaveLength(1))
    expect(lastSave()).toEqual({ key: KEY, value: [{ path: '~/Projects/site', access: 'read' }] })
    expect(component.find('li').text()).toContain('~/Projects/site')
    expect((component.find('input[name="agent-folder"]').element as HTMLInputElement).value).toBe('')
  })

  it('changes the access of one folder and removes another, keeping the rest', async () => {
    stored = [
      { key: 'agent.other.folders', value: '[{"path":"/other","access":"read"}]' },
      { key: KEY, value: '[{"path":"/a","access":"read"},{"path":"/b","access":"change"}]' },
    ]
    const component = await open()
    expect(component.findAll('li').map(li => li.find('span').text())).toEqual(['/a', '/b'])

    await component.find('select[aria-label="Access to /a"]').setValue('change')
    await vi.waitFor(() => expect(saves).toHaveLength(1))
    expect(lastSave().value).toEqual([{ path: '/a', access: 'change' }, { path: '/b', access: 'change' }])
    await flushPromises()

    await vi.waitFor(() => expect(component.find('button[aria-label="Remove /b"]').attributes('disabled')).toBeUndefined())
    await component.find('button[aria-label="Remove /b"]').trigger('click')
    await vi.waitFor(() => expect(component.findAll('li')).toHaveLength(1))
    expect(lastSave().value).toEqual([{ path: '/a', access: 'change' }])
  })

  it('says why the server refuses a folder and keeps the list and what was typed', async () => {
    refusal = '\'~/.ssh\' is /home/op/.ssh, a place for secrets that no agent\'s command may read.'
    stored = [{ key: KEY, value: '[{"path":"/a","access":"read"}]' }]
    const component = await open()

    await component.find('input[name="agent-folder"]').setValue('~/.ssh')
    await component.find('form').trigger('submit')
    await vi.waitFor(() => expect(component.text()).toContain('a place for secrets that no agent\'s command may read.'))
    expect(component.findAll('li').map(li => li.find('span').text())).toEqual(['/a'])
    expect((component.find('input[name="agent-folder"]').element as HTMLInputElement).value).toBe('~/.ssh')

    const access = component.find('select[aria-label="Access to /a"]')
    await access.setValue('change')
    await vi.waitFor(() => expect(saves).toHaveLength(2))
    await vi.waitFor(() => expect((access.element as HTMLSelectElement).value).toBe('read'))
  })

  it('offers no change while the list cannot be read, which a save would overwrite', async () => {
    unregister.shift()!()
    unregister.push(registerEndpoint('/api/config', {
      method: 'GET',
      handler: (event) => {
        setResponseStatus(event, 500)
        return { type: 'error', code: 'internal_error', message: 'The settings could not be read.' }
      },
    }))
    const component = await mountSuspended(AgentFolders, { props: { agentName: 'helper' } })
    await vi.waitFor(() => expect(component.text()).toContain('The settings could not be read.'))
    expect(component.find('form').exists()).toBe(false)
  })
})
