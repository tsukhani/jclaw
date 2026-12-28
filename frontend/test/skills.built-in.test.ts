import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import Skills from '~/pages/skills/[[name]].vue'

// JF-1133: the API refuses to delete or rename a built-in skill of the library, so the page offers neither.

const BUILT_IN = ['skill-creator', 'jclaw-api', 'task-creator']
const TRASH = 'button[title="Delete skill"]'
const RENAME_FIELD = 'input[aria-label^="Rename skill"]'
const skill = (name: string) => ({ name, folderName: name, description: '', version: '1.0.0' })

beforeEach(async () => {
  clearNuxtData()
  await useRouter().replace('/skills')
})

async function mountPage() {
  registerEndpoint('/api/config', () => ({ entries: [] }))
  registerEndpoint('/api/skills', () => ['web-search', 'task-creator', 'jclaw-api', 'code-review', 'skill-creator'].map(skill))
  registerEndpoint('/api/agents', () => [
    { id: 1, name: 'main', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5', enabled: true, isMain: true },
  ])
  registerEndpoint('/api/skills/by-agent', () => ({ 1: [{ ...skill('task-creator'), enabled: true }] }))
  for (const folder of ['/api/skills/task-creator', '/api/skills/web-search', '/api/agents/1/skills/task-creator']) {
    registerEndpoint(`${folder}/files`, () => ({ files: [], tools: [], commands: [], author: '' }))
  }
  const page = await mountSuspended(Skills)
  await flushPromises()
  const nameOf = (row: ReturnType<typeof page.find>) => row.find('span.font-mono').text()
  const rows = () => page.find('[data-tour="global-skills"]').findAll('.group')
  return { page, nameOf, rows, row: (name: string) => rows().find(r => nameOf(r) === name)! }
}

describe('Skills page — built-in skills', () => {
  it('offers no trash button on a built-in skill of the library, and keeps the order of the rows', async () => {
    const { rows, nameOf } = await mountPage()

    expect(rows().map(row => [nameOf(row), row.find(TRASH).exists()])).toEqual([
      ['skill-creator', false],
      ['jclaw-api', false],
      ['code-review', true],
      ['task-creator', false],
      ['web-search', true],
    ])
  })

  it('opens the rename field on a custom skill but not on a built-in one', async () => {
    const { page, row } = await mountPage()

    for (const name of BUILT_IN) {
      await row(name).find('span.font-mono').trigger('dblclick')
      expect(page.find(RENAME_FIELD).exists(), name).toBe(false)
    }
    await row('web-search').find('span.font-mono').trigger('dblclick')
    expect(page.find(RENAME_FIELD).attributes('aria-label')).toBe('Rename skill web-search')
  })

  it.each([
    ['task-creator', false],
    ['web-search', true],
  ])('opens %s from the library with a trash button: %s', async (name, offered) => {
    const { page, row } = await mountPage()

    await row(name).find('button[title="View skill"]').trigger('click')
    await vi.waitFor(() => expect(page.text()).toContain('Back to skills'))
    expect(page.find(TRASH).exists()).toBe(offered)
  })

  it('still offers to delete an agent\'s own copy of task-creator, on its row and in the viewer', async () => {
    const { page } = await mountPage()

    const copy = page.findAll('.group\\/skill').find(r => r.text().includes('task-creator'))!
    expect(copy.find(TRASH).exists()).toBe(true)
    await copy.find('button[title="View skill"]').trigger('click')
    await vi.waitFor(() => expect(page.text()).toContain('Back to skills'))
    expect(page.find(TRASH).exists()).toBe(true)
  })
})
