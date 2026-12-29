import { describe, it, expect, beforeEach, afterEach, onTestFinished, vi, type MockInstance } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { getQuery, readMultipartFormData, setResponseStatus } from 'h3'
import { defineComponent, h } from 'vue'
import Skills from '~/pages/skills/[[name]].vue'
import ConfirmDialog from '~/components/ConfirmDialog.vue'

/**
 * Mount Skills with a sibling ConfirmDialog so the promote flow's
 * confirm() dialog actually renders into the DOM. Skills uses useConfirm()'s
 * module-singleton state, and ConfirmDialog is what reads it; in production
 * ConfirmDialog is mounted once at the app root.
 */
const SkillsHarness = defineComponent({
  setup() {
    return () => h('div', [h(Skills), h(ConfirmDialog)])
  },
})

/**
 * JCLAW-314 — pages/skills/[[name]].vue critical flow coverage.
 *
 * The page already has structural / render coverage in skills.test.ts;
 * this sibling spec exercises:
 *
 *   1. Filter-bar LIKE matching against the global skills list.
 *   2. Filter-bar LIKE matching against the agents list.
 *   3. Drag-promote flow that opens a ConfirmDialog when a same-named
 *      global already exists, then fires the /api/skills/promote POST
 *      on confirm. Cancel preserves the global list unchanged.
 *   4. Delete button on a global skill row sends the DELETE and surfaces
 *      the refresh.
 *
 * The page's drag-drop handlers and the delete button live on hover-only
 * affordances; we either reach into the exposed handlers via the
 * component's render tree (DOM-level click) or trigger the same code path
 * the SSE event would. The intent is to pin the user-observable contract,
 * not the exact HTML scaffolding.
 */

// jsdom doesn't ship an EventSource shim; the skills page mounts
// useEventBus() which constructs one. Mirror the workaround from the
// existing skills.test.ts so the page setup completes.
if (typeof globalThis.EventSource === 'undefined') {
  // eslint-disable-next-line @typescript-eslint/no-explicit-any -- Reason: test stub for a browser global; narrow shape doesn't add value.
  ;(globalThis as any).EventSource = class MockEventSource {
    // eslint-disable-next-line @typescript-eslint/no-explicit-any -- Reason: mirrors the DOM EventSource handler signature without importing dom-lib types.
    onmessage: ((e: any) => void) | null = null
    // eslint-disable-next-line @typescript-eslint/no-explicit-any -- Reason: same — DOM error events aren't worth typing here.
    onerror: ((e: any) => void) | null = null
    close() {}
  }
}

beforeEach(async () => {
  useState('promotingSkills', () => new Set())
  // useFetch caches by URL between mounts; flush so each test sees its own fixture.
  clearNuxtData()
  // Opening a skill is a navigation now, and the router is shared across cases in
  // this file — without this, a case that opened one leaks its URL into the next
  // one's mount, which then starts with that skill already open.
  await useRouter().replace('/skills')
})

function setupApi(opts?: { skills?: unknown[], agents?: unknown[], agentSkills?: Record<string, unknown[]> }) {
  // Opening a skill navigates now, and the global auth middleware probes
  // /api/config on every navigation; without it the push lands on /login.
  registerEndpoint('/api/config', () => ({ entries: [] }))
  registerEndpoint('/api/skills', () => opts?.skills ?? [
    { name: 'web-search', folderName: 'web-search', description: 'Search the web', version: '1.0.0' },
    { name: 'code-review', folderName: 'code-review', description: 'Review code changes', version: '0.2.0' },
    { name: 'docs-writer', folderName: 'docs-writer', description: 'Generate docs', version: '0.4.0' },
  ])
  registerEndpoint('/api/agents', () => opts?.agents ?? [
    { id: 1, name: 'main-agent', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5', enabled: true, isMain: true },
    { id: 2, name: 'helper', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5', enabled: true },
  ])
  // The page loads every agent's skills in one call; the per-agent endpoints below
  // still serve the refetch after a copy or a toggle, so both read one definition.
  const agentSkills = opts?.agentSkills ?? {
    1: [{ name: 'web-search', folderName: 'web-search', enabled: true, version: '1.0.0' }],
    2: [],
  }
  registerEndpoint('/api/skills/by-agent', () => agentSkills)
  registerEndpoint('/api/agents/1/skills', () => agentSkills['1'] ?? [])
  registerEndpoint('/api/agents/2/skills', () => agentSkills['2'] ?? [])
}

describe('Skills page — filter-bar LIKE matching (global list)', () => {
  it('hides non-matching global skills as the user types', async () => {
    setupApi()
    const component = await mountSuspended(Skills)
    await flushPromises()

    // Scope every assertion to the Global Skills <section> (data-tour
    // anchor). The right-hand Agents column lists each agent's skills by
    // name too, so a page-wide assertion that "web-search" disappears
    // would fail just because the agent's bound copy is still listed.
    const globalSection = () => component.find('[data-tour="global-skills"]')
    expect(globalSection().text()).toContain('web-search')
    expect(globalSection().text()).toContain('code-review')
    expect(globalSection().text()).toContain('docs-writer')

    const input = component.find<HTMLInputElement>('input[aria-label="Filter global skills by name"]')
    expect(input.exists()).toBe(true)
    await input.setValue('code')
    await flushPromises()

    const text = globalSection().text()
    expect(text).toContain('code-review')
    expect(text).not.toContain('web-search')
    expect(text).not.toContain('docs-writer')
  })

  it('shows an "no skills match" italic notice when the filter excludes everything', async () => {
    setupApi()
    const component = await mountSuspended(Skills)
    await flushPromises()

    const input = component.find<HTMLInputElement>('input[aria-label="Filter global skills by name"]')
    await input.setValue('zzz-no-match-zzz')
    await flushPromises()

    expect(component.text()).toContain('No skills match')
    expect(component.text()).toContain('zzz-no-match-zzz')
  })

  it('restores the full list when the filter is cleared', async () => {
    setupApi()
    const component = await mountSuspended(Skills)
    await flushPromises()

    const globalSection = () => component.find('[data-tour="global-skills"]')
    const input = component.find<HTMLInputElement>('input[aria-label="Filter global skills by name"]')
    await input.setValue('code')
    await flushPromises()
    expect(globalSection().text()).not.toContain('web-search')

    await input.setValue('')
    await flushPromises()
    expect(globalSection().text()).toContain('web-search')
    expect(globalSection().text()).toContain('docs-writer')
  })
})

describe('Skills page — filter-bar LIKE matching (agents list)', () => {
  it('filters agents by name (case-insensitive substring)', async () => {
    setupApi()
    const component = await mountSuspended(Skills)
    await flushPromises()

    expect(component.text()).toContain('main-agent')
    expect(component.text()).toContain('helper')

    const input = component.find<HTMLInputElement>('input[aria-label="Filter agents by name"]')
    expect(input.exists()).toBe(true)
    await input.setValue('HELP')
    await flushPromises()

    const text = component.text()
    expect(text).toContain('helper')
    expect(text).not.toContain('main-agent')
  })
})

describe('Skills page — promote flow opens ConfirmDialog when global already exists', () => {
  afterEach(() => {
    // Reset useConfirm singleton state and strip teleported dialog content
    // so leakage from one promote-flow case doesn't bleed into the next.
    const { _state, _resolve } = useConfirm()
    if (_state.open) _resolve(false)
    document.body.querySelectorAll('[role="dialog"]').forEach(el => el.remove())
  })

  it('fires /api/skills/promote when the user confirms the replacement dialog', async () => {
    let promotePosted = false
    let promoteBody: unknown = null
    registerEndpoint('/api/skills/promote', {
      method: 'POST',
      handler: async (event) => {
        const { readBody } = await import('h3')
        promoteBody = await readBody(event)
        promotePosted = true
        return { status: 'ok' }
      },
    })
    setupApi({
      // Global already has 'web-search', and the helper agent will hold a copy.
      agents: [
        { id: 1, name: 'main-agent', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5', enabled: true, isMain: true },
      ],
      agentSkills: { 1: [{ name: 'web-search', folderName: 'web-search', enabled: true, version: '1.1.0' }] },
    })

    const component = await mountSuspended(SkillsHarness)
    await flushPromises()

    // Find the agent's draggable web-search row in the right-hand Agent
    // Skills column. The right column lays out skill rows under each
    // agent block; we filter to the row whose closest section is the
    // Agent Skills section (the global section is identified by its
    // data-tour attribute, while the agent section is its sibling).
    const draggables = component.findAll('[draggable="true"]')
    const agentSkillRow = draggables.find((el) => {
      if (!el.text().includes('web-search')) return false
      // The Global Skills section has data-tour="global-skills"; the agent
      // section is the sibling without that attribute. Anything outside the
      // global section is necessarily the agent-side row for our fixture.
      return !el.element.closest('[data-tour="global-skills"]')
    })
    expect(agentSkillRow).toBeTruthy()

    const dt = new DataTransfer()
    await agentSkillRow!.trigger('dragstart', { dataTransfer: dt })
    await flushPromises()

    const globalSection = component.find('[data-tour="global-skills"]')
    expect(globalSection.exists()).toBe(true)
    await globalSection.trigger('dragover', { dataTransfer: dt })
    await globalSection.trigger('drop', { dataTransfer: dt })
    await flushPromises()

    // The drop handler calls confirm() because a same-named global exists.
    // Click "Promote" on the ConfirmDialog (teleported to body via the
    // SkillsHarness wrapper).
    const promoteBtn = Array.from(document.body.querySelectorAll<HTMLButtonElement>('button'))
      .find(b => (b.textContent ?? '').trim() === 'Promote')
    expect(promoteBtn).toBeTruthy()
    promoteBtn!.click()
    // vi.waitFor polls the assertion while the registerEndpoint mock's
    // multi-microtask resolution chain settles. flushPromises drains
    // only one round which is insufficient for $fetch through Nitro.
    await vi.waitFor(() => expect(promotePosted).toBe(true))
    expect(promoteBody).toEqual({ agentId: 1, skillName: 'web-search' })
  })

  it('does not POST /api/skills/promote when the user cancels the dialog', async () => {
    let promotePosted = false
    registerEndpoint('/api/skills/promote', {
      method: 'POST',
      handler: () => {
        promotePosted = true
        return { status: 'ok' }
      },
    })
    setupApi({
      agents: [
        { id: 1, name: 'main-agent', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5', enabled: true, isMain: true },
      ],
      agentSkills: { 1: [{ name: 'web-search', folderName: 'web-search', enabled: true, version: '1.1.0' }] },
    })

    const component = await mountSuspended(SkillsHarness)
    await flushPromises()

    const agentSkillRow = component.findAll('[draggable="true"]').find(el =>
      el.text().includes('web-search')
      && !el.element.closest('[data-tour="global-skills"]'))
    const dt = new DataTransfer()
    await agentSkillRow!.trigger('dragstart', { dataTransfer: dt })
    const globalSection = component.find('[data-tour="global-skills"]')
    await globalSection.trigger('dragover', { dataTransfer: dt })
    await globalSection.trigger('drop', { dataTransfer: dt })
    await flushPromises()

    const cancelBtn = Array.from(document.body.querySelectorAll<HTMLButtonElement>('button'))
      .find(b => (b.textContent ?? '').trim() === 'Cancel')
    expect(cancelBtn).toBeTruthy()
    cancelBtn!.click()
    await flushPromises()
    await flushPromises()

    expect(promotePosted).toBe(false)
  })
})

describe('Skills page — delete a global custom skill', () => {
  it.each([
    { answer: true, deletes: 1 },
    { answer: false, deletes: 0 },
  ])('the trash icon asks first, and the answer $answer sends $deletes DELETE', async ({ answer, deletes }) => {
    let sent = 0
    registerEndpoint('/api/skills/code-review', {
      method: 'DELETE',
      handler: () => {
        sent++
        return { status: 'ok' }
      },
    })
    setupApi()
    const component = await mountSuspended(Skills)
    await flushPromises()

    // Find the trash button on the code-review row. The button carries
    // title="Delete skill" — that's the stable contract used by the
    // tooltip and the test. Multiple rows have trash buttons (one per
    // custom skill), so we scope to the row containing the name.
    const rows = component.findAll('.group')
    const codeReviewRow = rows.find(r => r.text().includes('code-review'))
    expect(codeReviewRow).toBeTruthy()
    const trashBtn = codeReviewRow!.findAll('button[title="Delete skill"]')[0]
    expect(trashBtn).toBeTruthy()
    await trashBtn!.trigger('click')

    const { _state, _resolve } = useConfirm()
    await vi.waitFor(() => expect(_state.open).toBe(true))
    expect(_state.message).toBe('Delete \'code-review\' from Global Skills? Agents that have it keep their own copies.')
    expect(sent).toBe(0)
    _resolve(answer)

    await vi.waitFor(() => expect(sent).toBe(deletes))
    await flushPromises()
    await flushPromises()
    expect(sent).toBe(deletes)
  })
})

/**
 * JCLAW-323 — additional skills.vue coverage. The original ticket asked for
 * file-upload error paths, an edit-dialog form, and pagination. These tests
 * instead drive the actual uncovered surface:
 * filter clear buttons, view-skill flow, version-update affordances, dragError
 * banner promote failures, and SSE-driven promote completion events.
 */

describe('Skills page — filter clear buttons', () => {
  it('clears the global filter when the × clear button is clicked', async () => {
    setupApi()
    const component = await mountSuspended(Skills)
    await flushPromises()

    const input = component.find<HTMLInputElement>('input[aria-label="Filter global skills by name"]')
    await input.setValue('code')
    await flushPromises()
    // While the filter is set, a clear button with title="Clear filter" appears
    // next to the global filter input.
    const clearBtns = component.findAll('button[title="Clear filter"]')
    expect(clearBtns.length).toBeGreaterThanOrEqual(1)
    // First clear button belongs to the global-filter row (left column),
    // since the section renders before the agents section in the DOM tree.
    await clearBtns[0]!.trigger('click')
    await flushPromises()

    // Filter is now empty — full list shows again.
    const globalSection = component.find('[data-tour="global-skills"]')
    expect(globalSection.text()).toContain('web-search')
    expect(globalSection.text()).toContain('docs-writer')
  })

  it('clears the agent filter when its × clear button is clicked', async () => {
    setupApi()
    const component = await mountSuspended(Skills)
    await flushPromises()

    const input = component.find<HTMLInputElement>('input[aria-label="Filter agents by name"]')
    await input.setValue('help')
    await flushPromises()
    expect(component.text()).not.toContain('main-agent')

    const clearBtns = component.findAll('button[title="Clear filter"]')
    // After typing, both the global and the agent filter rows render clear
    // buttons. The agent-section clear is the second occurrence.
    expect(clearBtns.length).toBeGreaterThanOrEqual(1)
    // Find the clear button whose nearest input has aria-label for agents.
    const agentClear = clearBtns.find((b) => {
      const parent = b.element.parentElement
      const sibling = parent?.querySelector('input[aria-label="Filter agents by name"]')
      return sibling != null
    })
    expect(agentClear).toBeTruthy()
    await agentClear!.trigger('click')
    await flushPromises()
    expect(component.text()).toContain('main-agent')
  })
})

describe('Skills page — view-skill flow (read-only viewer)', () => {
  it('opens the read-only skill viewer when the Eye icon is clicked on a global skill', async () => {
    // /api/skills/{name}/files is the backing endpoint editSkill calls.
    registerEndpoint('/api/skills/web-search/files', () => ({
      files: [{ path: 'SKILL.md', isText: true }],
      tools: [],
      commands: [],
      author: '',
    }))
    registerEndpoint('/api/skills/web-search/files/SKILL.md', () => ({
      content: '# Web Search\n\nUse this skill to search the web.',
    }))
    setupApi()
    const component = await mountSuspended(Skills)
    await flushPromises()

    // The viewer is gated behind editing.value; clicking "View skill" sets it.
    const rows = component.findAll('.group')
    const webSearchRow = rows.find(r => r.text().includes('web-search'))
    expect(webSearchRow).toBeTruthy()
    const viewBtn = webSearchRow!.find('button[title="View skill"]')
    expect(viewBtn.exists()).toBe(true)
    await viewBtn.trigger('click')

    // Opening pushes /skills/web-search and the route watcher does the loading, so
    // the viewer appears a navigation later rather than on the click itself.
    await vi.waitFor(() => expect(component.text()).toContain('Back to skills'))
    expect(component.text()).toContain('web-search')
  })

  it('makes a rendered code block that scrolls sideways reachable by keyboard', async () => {
    // jsdom lays nothing out, so the block reports the overflow a narrow pane gives it.
    const scrollWidth = vi.spyOn(Element.prototype, 'scrollWidth', 'get').mockReturnValue(900)
    const clientWidth = vi.spyOn(Element.prototype, 'clientWidth', 'get').mockReturnValue(400)
    onTestFinished(() => {
      scrollWidth.mockRestore()
      clientWidth.mockRestore()
    })
    registerEndpoint('/api/skills/web-search/files', () => ({
      files: [{ path: 'SKILL.md', isText: true }],
      tools: [],
      commands: [],
      author: '',
    }))
    registerEndpoint('/api/skills/web-search/files/SKILL.md', () => ({
      content: ['# Web Search', '', '```bash', 'curl https://example.test/search?q=jclaw', '```'].join('\n'),
    }))
    setupApi()
    const component = await mountSuspended(Skills)
    await flushPromises()

    const webSearchRow = component.findAll('.group').find(r => r.text().includes('web-search'))
    await webSearchRow!.find('button[title="View skill"]').trigger('click')
    await vi.waitFor(() => expect(component.find('.prose-skill pre').attributes('tabindex')).toBe('0'))
    expect(component.find('.prose-skill pre').attributes('aria-label')).toBe('Code block, scrolls sideways')
  })

  it('cannot be tricked into live markup by "<pre>" inside an attribute value', async () => {
    registerEndpoint('/api/skills/web-search/files', () => ({
      files: [{ path: 'SKILL.md', isText: true }],
      tools: [],
      commands: [],
      author: '',
    }))
    registerEndpoint('/api/skills/web-search/files/SKILL.md', () => ({
      content: '# Web Search\n\n<a title="<pre><img src=x onerror=alert(1)>">link</a>',
    }))
    setupApi()
    const component = await mountSuspended(Skills)
    await flushPromises()

    const webSearchRow = component.findAll('.group').find(r => r.text().includes('web-search'))
    await webSearchRow!.find('button[title="View skill"]').trigger('click')
    await vi.waitFor(() => expect(component.find('.prose-skill a').exists()).toBe(true))

    expect(component.find('.prose-skill img').exists()).toBe(false)
    expect(component.find('.prose-skill a').attributes('title')).toBe('<pre><img src=x onerror=alert(1)>')
  })

  it('returns to the skills list when the Back button is clicked in the viewer', async () => {
    registerEndpoint('/api/skills/code-review/files', () => ({
      files: [{ path: 'SKILL.md', isText: true }],
      tools: [],
      commands: [],
      author: '',
    }))
    registerEndpoint('/api/skills/code-review/files/SKILL.md', () => ({
      content: '# Code Review',
    }))
    setupApi()
    const component = await mountSuspended(Skills)
    await flushPromises()

    const rows = component.findAll('.group')
    const codeRow = rows.find(r => r.text().includes('code-review'))
    expect(codeRow).toBeTruthy()
    await codeRow!.find('button[title="View skill"]').trigger('click')
    await vi.waitFor(() => expect(component.text()).toContain('Back to skills'))

    // Back button restores the two-column view; the page heading is visible again.
    const backBtn = component.findAll('button').find(b => b.text().includes('Back to skills'))
    expect(backBtn).toBeTruthy()
    await backBtn!.trigger('click')
    // Closing navigates back to /skills, so the listing returns a navigation later.
    await vi.waitFor(() =>
      // Filter input from the global skills column reappears.
      expect(component.find('input[aria-label="Filter global skills by name"]').exists()).toBe(true))
  })
})

describe('Skills page — global → agent drag-and-drop copy', () => {
  it('POSTs /api/agents/{id}/skills/{name}/copy when a global skill is dropped on an agent card', async () => {
    let copyCalled = false
    registerEndpoint('/api/agents/2/skills/web-search/copy', {
      method: 'POST',
      handler: () => {
        copyCalled = true
        return { status: 'ok' }
      },
    })
    setupApi({
      agents: [
        { id: 1, name: 'main-agent', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5', enabled: true, isMain: true },
        { id: 2, name: 'helper', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5', enabled: true },
      ],
    })
    // helper agent has no skills yet — drop should issue a fresh copy POST.
    registerEndpoint('/api/agents/2/skills', () => [])

    const component = await mountSuspended(Skills)
    await flushPromises()

    // Drag the global web-search row onto helper's card.
    const globalSection = component.find('[data-tour="global-skills"]')
    const globalRow = globalSection.findAll('[draggable="true"]').find(el =>
      el.text().includes('web-search'))
    expect(globalRow).toBeTruthy()
    const dt = new DataTransfer()
    await globalRow!.trigger('dragstart', { dataTransfer: dt })
    await flushPromises()

    // Find helper's drop target — it's the agent card rendered in the right column.
    const allDivs = component.findAll('div')
    const helperCard = allDivs.find(d =>
      d.text().includes('helper') && d.element.tagName === 'DIV' && d.attributes('class')?.includes('p-3'))
    expect(helperCard).toBeTruthy()
    await helperCard!.trigger('dragover', { dataTransfer: dt })
    await helperCard!.trigger('drop', { dataTransfer: dt })

    await vi.waitFor(() => expect(copyCalled).toBe(true))
  })
})

describe('Skills page — version-update affordance', () => {
  it('renders the "→ vX" update button when the agent has an older skill version than global', async () => {
    setupApi({
      skills: [
        { name: 'web-search', folderName: 'web-search', description: 'Search the web', version: '2.0.0' },
      ],
      agents: [
        { id: 1, name: 'main-agent', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5', enabled: true, isMain: true },
      ],
      // Agent holds the older 1.0.0 against a 2.0.0 global → update button shows.
      agentSkills: { 1: [{ name: 'web-search', folderName: 'web-search', enabled: true, version: '1.0.0' }] },
    })

    const component = await mountSuspended(Skills)
    await flushPromises()

    // Update button shows "→ vN.N.N" text and a title="Update to vN.N.N" tooltip.
    const updateBtn = component.findAll('button').find(b =>
      (b.attributes('title') ?? '').includes('Update to v2.0.0'))
    expect(updateBtn).toBeTruthy()
    expect(updateBtn!.text()).toContain('→ v2.0.0')
  })

  it('issues POST /api/agents/{id}/skills/{name}/copy when the update button is clicked', async () => {
    let copyCalled = false
    registerEndpoint('/api/agents/1/skills/web-search/copy', {
      method: 'POST',
      handler: () => {
        copyCalled = true
        return { status: 'ok' }
      },
    })
    // Nothing needed and nothing kept: no dialog stands between the click and the copy, as before JF-352.
    registerEndpoint('/api/agents/1/skills/web-search/update-preview', () => ({ needs: [], heldBySwitchedOff: {}, keeps: [] }))
    setupApi({
      skills: [
        { name: 'web-search', folderName: 'web-search', description: 'Search the web', version: '2.0.0' },
      ],
      agents: [
        { id: 1, name: 'main-agent', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5', enabled: true, isMain: true },
      ],
      // Agent holds the older 1.0.0 against a 2.0.0 global → update button shows.
      agentSkills: { 1: [{ name: 'web-search', folderName: 'web-search', enabled: true, version: '1.0.0' }] },
    })

    const component = await mountSuspended(Skills)
    await flushPromises()
    const updateBtn = component.findAll('button').find(b =>
      (b.attributes('title') ?? '').includes('Update to v2.0.0'))
    expect(updateBtn).toBeTruthy()
    await updateBtn!.trigger('click')
    await vi.waitFor(() => expect(copyCalled).toBe(true))
  })
})

describe('Skills page — inline rename flow', () => {
  it('writes PUT /api/skills/{old}/rename with the new name on Enter', async () => {
    let renameBody: unknown = null
    registerEndpoint('/api/skills/code-review/rename', {
      method: 'PUT',
      handler: async (event) => {
        const { readBody } = await import('h3')
        renameBody = await readBody(event)
        return { status: 'ok' }
      },
    })
    setupApi()
    const component = await mountSuspended(Skills)
    await flushPromises()

    // Find the code-review name span; double-click switches to the rename input.
    const rows = component.findAll('.group')
    const codeRow = rows.find(r => r.text().includes('code-review'))
    expect(codeRow).toBeTruthy()
    const nameSpan = codeRow!.find('span.font-mono')
    await nameSpan.trigger('dblclick')
    await flushPromises()

    // The aria-label encodes the original folder name.
    const renameInput = codeRow!.find<HTMLInputElement>('input[aria-label="Rename skill code-review"]')
    expect(renameInput.exists()).toBe(true)
    await renameInput.setValue('code-review-v2')
    await renameInput.trigger('keydown.enter')
    await vi.waitFor(() => expect(renameBody).toEqual({ newName: 'code-review-v2' }))
  })

  it('cancels the rename without firing the API when Escape is pressed', async () => {
    let renameCalled = false
    registerEndpoint('/api/skills/code-review/rename', {
      method: 'PUT',
      handler: () => {
        renameCalled = true
        return { status: 'ok' }
      },
    })
    setupApi()
    const component = await mountSuspended(Skills)
    await flushPromises()

    const rows = component.findAll('.group')
    const codeRow = rows.find(r => r.text().includes('code-review'))
    expect(codeRow).toBeTruthy()
    await codeRow!.find('span.font-mono').trigger('dblclick')
    await flushPromises()

    const renameInput = codeRow!.find<HTMLInputElement>('input[aria-label="Rename skill code-review"]')
    await renameInput.setValue('renamed')
    await renameInput.trigger('keydown.escape')
    await flushPromises()
    // No PUT was fired.
    expect(renameCalled).toBe(false)
  })
})

describe('Skills page — a write JClaw refuses', () => {
  function refuse(path: string, method: 'PUT' | 'DELETE' | 'POST', status: number, message: string) {
    return registerEndpoint(path, {
      method,
      handler: (event) => {
        setResponseStatus(event, status)
        return { code: 'refused', message }
      },
    })
  }

  async function codeReviewRow() {
    setupApi()
    const component = await mountSuspended(Skills)
    await flushPromises()
    const row = component.findAll('.group').find(r => r.text().includes('code-review'))!
    return { component, row }
  }

  it('says why a skill was not renamed, and keeps its name', async () => {
    const off = refuse('/api/skills/code-review/rename', 'PUT', 409, 'A skill with folder name \'docs-writer\' already exists')
    try {
      const { component, row } = await codeReviewRow()
      await row.find('span.font-mono').trigger('dblclick')
      await flushPromises()
      const input = row.find<HTMLInputElement>('input[aria-label="Rename skill code-review"]')
      await input.setValue('docs-writer')
      await input.trigger('keydown.enter')

      await vi.waitFor(() => expect(component.find('[role="alert"]').text())
        .toContain('A skill with folder name \'docs-writer\' already exists'))
      expect(row.find('span.font-mono').text()).toBe('code-review')
    }
    finally {
      off()
    }
  })

  it('sends one rename when the field loses focus while the first is on its way', async () => {
    let renames = 0
    const off = registerEndpoint('/api/skills/code-review/rename', {
      method: 'PUT',
      handler: () => {
        renames++
        return { status: 'ok' }
      },
    })
    try {
      const { row } = await codeReviewRow()
      await row.find('span.font-mono').trigger('dblclick')
      await flushPromises()
      const input = row.find<HTMLInputElement>('input[aria-label="Rename skill code-review"]')
      await input.setValue('reviewer')
      const enter = input.trigger('keydown.enter')
      const blur = input.trigger('blur')
      await Promise.all([enter, blur])

      await vi.waitFor(() => expect(renames).toBeGreaterThan(0))
      await flushPromises()
      expect(renames).toBe(1)
    }
    finally {
      off()
    }
  })

  it('says why a skill was not deleted, and keeps it listed', async () => {
    const off = refuse('/api/skills/code-review', 'DELETE', 403, 'The code-review skill is a built-in skill and cannot be deleted.')
    try {
      const { component, row } = await codeReviewRow()
      await row.find('button[title="Delete skill"]').trigger('click')
      await vi.waitFor(() => expect(useConfirm()._state.open).toBe(true))
      useConfirm()._resolve(true)

      await vi.waitFor(() => expect(component.find('[role="alert"]').text())
        .toContain('The code-review skill is a built-in skill and cannot be deleted.'))
      expect(component.find('[data-tour="global-skills"]').text()).toContain('code-review')
    }
    finally {
      off()
    }
  })

  it('says why a promotion was not taken', async () => {
    const off = refuse('/api/skills/promote', 'POST', 404, 'Skill \'my-notes\' not found in agent workspace')
    try {
      const { component } = await codeReviewRow()
      // The drop handler is driven directly: this case is about its failure path, not drag plumbing.
      const vm = component.vm as unknown as {
        dragging: { name: string, folderName: string } | null
        dragSource: string | null
        dragSourceAgentId: number | null
        onGlobalSectionDrop: (e: Event) => Promise<void>
      }
      vm.dragging = { name: 'my-notes', folderName: 'my-notes' }
      vm.dragSource = 'agent'
      vm.dragSourceAgentId = 1
      await vm.onGlobalSectionDrop(new Event('drop'))

      await vi.waitFor(() => expect(component.find('[role="alert"]').text())
        .toContain('Skill \'my-notes\' not found in agent workspace'))
    }
    finally {
      off()
    }
  })
})

describe('Skills page — a failed re-enable on drop (JCLAW-1221)', () => {
  it('says why the skill was not switched back on', async () => {
    setupApi({ agentSkills: { 1: [], 2: [{ name: 'web-search', folderName: 'web-search', enabled: false, version: '1.0.0' }] } })
    const off = registerEndpoint('/api/agents/2/skills/web-search', {
      method: 'PUT',
      handler: async (event) => {
        const { setResponseStatus } = await import('h3')
        setResponseStatus(event, 502)
        return '<html><body>Bad Gateway</body></html>'
      },
    })
    try {
      const component = await mountSuspended(Skills)
      await flushPromises()
      // The drop handler is driven directly: this case is about its failure path, not drag plumbing.
      const vm = component.vm as unknown as {
        agentSkillsMap: Record<number, unknown[]>
        dragging: { name: string, folderName: string, version: string } | null
        dragSource: string | null
        onAgentDrop: (e: Event, agent: { id: number, name: string }) => Promise<void>
      }
      vm.agentSkillsMap = { 1: [], 2: [{ name: 'web-search', folderName: 'web-search', enabled: false, version: '1.0.0' }] }
      vm.dragging = { name: 'web-search', folderName: 'web-search', version: '1.0.0' }
      vm.dragSource = 'global'
      await vm.onAgentDrop(new Event('drop'), { id: 2, name: 'helper' })
      await flushPromises()
      expect(component.text()).toContain('/api/agents/2/skills/web-search')
    }
    finally {
      off()
    }
  })
})

describe('Skills page — export a global skill for Claude', () => {
  let saved: { href: string, download: string }[]
  let clickSpy: MockInstance<() => void>

  beforeEach(() => {
    saved = []
    // jsdom has no createObjectURL; the anchor's click is the save.
    URL.createObjectURL = vi.fn(() => 'blob:jclaw-export') as typeof URL.createObjectURL
    URL.revokeObjectURL = vi.fn() as typeof URL.revokeObjectURL
    clickSpy = vi.spyOn(HTMLElement.prototype, 'click')
      .mockImplementation(function (this: HTMLElement) {
        const link = this as HTMLAnchorElement
        saved.push({ href: link.href, download: link.download })
      })
  })

  afterEach(() => {
    clickSpy.mockRestore()
    delete (URL as Partial<typeof URL>).createObjectURL
    delete (URL as Partial<typeof URL>).revokeObjectURL
  })

  async function clickExport(skill: string) {
    setupApi()
    const component = await mountSuspended(Skills)
    await flushPromises()
    const row = component.findAll('.group').find(r => r.text().includes(skill))
    const button = row!.find('button[title="Export for Claude"]')
    expect(button.exists()).toBe(true)
    await button.trigger('click')
    return component
  }

  it('saves the zip the server returns, named after the skill', async () => {
    let requested = false
    registerEndpoint('/api/skills/code-review/export', () => {
      requested = true
      return 'zip bytes'
    })

    await clickExport('code-review')

    await vi.waitFor(() => expect(saved).toHaveLength(1))
    expect(requested).toBe(true)
    expect(saved[0]).toEqual({ href: 'blob:jclaw-export', download: 'code-review.zip' })
  })

  it('shows why when Claude would not accept the skill, and saves nothing', async () => {
    registerEndpoint('/api/skills/code-review/export', (event) => {
      setResponseStatus(event, 422)
      return {
        type: 'error',
        code: 'not_exportable',
        message: 'Claude would not accept this skill: Description cannot contain angle brackets (< or >)',
        problems: ['Description cannot contain angle brackets (< or >)'],
      }
    })

    const component = await clickExport('code-review')

    await vi.waitFor(() => expect(component.text())
      .toContain('Claude would not accept this skill: Description cannot contain angle brackets (< or >)'))
    expect(saved).toEqual([])
  })
})

describe('Skills page — import a skill zip', () => {
  async function chooseZip(name: string) {
    setupApi()
    const component = await mountSuspended(SkillsHarness)
    await flushPromises()
    const input = component.find('[data-testid="skill-zip-input"]')
    expect(input.exists()).toBe(true)
    const file = new File(['zip bytes'], name, { type: 'application/zip' })
    Object.defineProperty(input.element, 'files', { value: [file], configurable: true })
    await input.trigger('change')
    return component
  }

  const UNSCANNED = 'No malware scanner is set up, so this skill\'s binary files were not scanned: tools/wacli. '
    + 'Set one up in Settings → Malware and Virus Scanners.'
  const NOTHING_CHANGED = { declared: [], valueFiles: [], moved: [], leftOut: [], checks: [], declaresValues: false }
  const imported = (skillName: string, over: Record<string, unknown> = {}) => ({
    status: 'imported', skillName, message: null, warnings: [], conversion: NOTHING_CHANGED, version: '1.0.0',
    replacedVersion: null, heldByAgents: false, replacesOldFormat: false, ...over,
  })
  // The banner's lines are blocks, apart on screen but run together in textContent.
  const resultText = (c: VueWrapper) => c.findAll('[data-testid="skill-result"] > div > *')
    .map(el => el.text().replace(/\s+/g, ' ').trim()).join(' ')

  it('uploads the chosen zip, then shows its result with every warning as a check line', async () => {
    let uploaded: { name?: string, filename?: string } | null = null
    registerEndpoint('/api/skills/import', {
      method: 'POST',
      handler: async (event) => {
        const part = (await readMultipartFormData(event))?.[0]
        uploaded = { name: part?.name, filename: part?.filename }
        return imported('pdf', {
          warnings: [UNSCANNED],
          conversion: { ...NOTHING_CHANGED, checks: [{ kind: 'warning', script: null, reads: null, names: [], movedTo: null, file: null, reason: null, text: UNSCANNED }] },
        })
      },
    })

    const component = await chooseZip('pdf.zip')

    await vi.waitFor(() => expect(resultText(component)).not.toBe(''))
    expect(uploaded).toEqual({ name: 'file', filename: 'pdf.zip' })
    expect(resultText(component)).toBe(`Imported 'pdf': it was already in the vault format, so nothing in it changed. Check: ${UNSCANNED}`)
  })

  const dialogButton = (label: string) => Array.from(document.body.querySelectorAll<HTMLButtonElement>('button'))
    .find(b => (b.textContent ?? '').trim() === label)

  function existingSkillEndpoint() {
    const uploads: (string | undefined)[] = []
    registerEndpoint('/api/skills/import', {
      method: 'POST',
      handler: async (event) => {
        const parts = await readMultipartFormData(event)
        const replace = parts?.find(p => p.name === 'replace')?.data.toString()
        uploads.push(replace)
        return replace === 'true'
          ? imported('notes', { version: '1.1.0', replacedVersion: '1.0.0' })
          : imported('notes', { status: 'exists', replacedVersion: '1.0.0',
              message: '\'notes\' is already in the library at version 1.0.0. Replace it with this upload?' })
      },
    })
    return uploads
  }

  it('asks before replacing a library skill, and replaces it on confirm', async () => {
    const uploads = existingSkillEndpoint()

    const component = await chooseZip('notes.zip')
    await vi.waitFor(() => expect(dialogButton('Replace')).toBeTruthy())
    expect(document.body.textContent).toContain('\'notes\' is already in the library at version 1.0.0. Replace it with this upload?')
    dialogButton('Replace')!.click()

    await vi.waitFor(() => expect(resultText(component)).not.toBe(''))
    expect(resultText(component)).toBe('Replaced \'notes\' v1.0.0 with v1.1.0 from the upload: it was already in the vault format, so nothing in it changed.')
    expect(uploads).toEqual([undefined, 'true'])
  })

  it('leaves the library skill alone when the replacement is cancelled', async () => {
    const uploads = existingSkillEndpoint()

    const component = await chooseZip('notes.zip')
    await vi.waitFor(() => expect(dialogButton('Cancel')).toBeTruthy())
    dialogButton('Cancel')!.click()
    await flushPromises()
    await flushPromises()

    expect(uploads).toEqual([undefined])
    expect(component.text()).not.toContain('Imported')
    expect(component.find('[data-testid="skill-result"]').exists()).toBe(false)
  })

  it('shows why a zip was refused', async () => {
    registerEndpoint('/api/skills/import', {
      method: 'POST',
      handler: () => ({ status: 'failed', message: 'the zip holds a path outside its folder: ../evil.txt' }),
    })

    const component = await chooseZip('evil.zip')

    await vi.waitFor(() => expect(component.text())
      .toContain('evil.zip: the zip holds a path outside its folder: ../evil.txt'))
    expect(component.text()).not.toContain('Imported')
  })
})

describe('Skills page — a catalog write JClaw refuses', () => {
  async function openCatalogWith(skills: object[]) {
    registerEndpoint('/api/skills/catalogs', () => [{ id: 'mastra', displayName: 'Mastra (GitHub)', type: 'static' }])
    registerEndpoint('/api/skills/catalog/search', () => ({
      ready: true, results: skills, total: skills.length, page: 0, pageSize: 20, nextCursor: null, facets: [],
      catalogSize: skills.length, scrapedAt: null,
    }))
    setupApi()
    const component = await mountSuspended(Skills)
    await flushPromises()
    await component.findAll('button').find(b => b.text().includes('Browse catalog'))!.trigger('click')
    return component
  }

  function refusePost(path: string, message: string) {
    return registerEndpoint(path, {
      method: 'POST',
      handler: (event) => {
        setResponseStatus(event, 502)
        return { code: 'refused', message }
      },
    })
  }

  const alerts = () => Array.from(document.querySelectorAll('[role="alert"]')).map(el => (el.textContent ?? '').trim())

  it('says in the dialog why a skill was not imported', async () => {
    const off = refusePost('/api/skills/catalog/import', 'GitHub answered 403: the rate limit is used up')
    try {
      await openCatalogWith([{
        skillId: 'canvas-design', displayName: 'canvas-design', source: 'anthropics/skills', owner: 'anthropics',
        repo: 'skills', url: 'https://github.com/anthropics/skills', installs: 10, category: 'Design', provider: 'mastra',
      }])
      const importButton = () => Array.from(document.body.querySelectorAll<HTMLButtonElement>('button'))
        .find(b => (b.textContent ?? '').trim() === 'Import')
      await vi.waitFor(() => expect(importButton()).toBeTruthy())
      importButton()!.click()

      await vi.waitFor(() => expect(alerts()).toEqual(['canvas-design: GitHub answered 403: the rate limit is used up']))
    }
    finally {
      off()
    }
  })

  it('says in the dialog why a catalog was not refreshed', async () => {
    const off = refusePost('/api/skills/catalog/refresh', 'The catalog could not be downloaded')
    try {
      const component = await openCatalogWith([])
      const vm = component.vm as unknown as {
        catalogType: string
        refreshCatalog: () => Promise<void>
        selectCatalog: (id: string) => void
      }
      await vi.waitFor(() => expect(vm.catalogType).toBe('static'))
      await vm.refreshCatalog()

      await vi.waitFor(() => expect(alerts()).toEqual(['Could not refresh this catalog: The catalog could not be downloaded']))

      vm.selectCatalog('clawhub')
      await vi.waitFor(() => expect(alerts(), 'the reason belongs to the catalog left behind').toEqual([]))
    }
    finally {
      off()
    }
  })
})

describe('Skills page — catalog import warnings', () => {
  const importButton = () => Array.from(document.body.querySelectorAll<HTMLButtonElement>('button'))
    .find(b => (b.textContent ?? '').trim() === 'Import')

  it('shows what an imported catalog skill still needs', async () => {
    registerEndpoint('/api/skills/catalogs', () => [{ id: 'mastra', displayName: 'Mastra (GitHub)', type: 'static' }])
    registerEndpoint('/api/skills/catalog/search', () => ({
      ready: true,
      results: [{
        skillId: 'canvas-design', displayName: 'canvas-design', source: 'anthropics/skills', owner: 'anthropics',
        repo: 'skills', url: 'https://github.com/anthropics/skills', installs: 10, category: 'Design', provider: 'mastra',
      }],
      total: 1, page: 0, pageSize: 20, nextCursor: null, facets: [], catalogSize: 1, scrapedAt: null,
    }))
    registerEndpoint('/api/skills/catalog/import', {
      method: 'POST',
      handler: () => {
        const warning = 'No malware scanner is set up, so this skill\'s binary files were not scanned: '
          + 'canvas-fonts/Arsenal-Regular.ttf. Set one up in Settings → Malware and Virus Scanners.'
        return {
          status: 'imported', skillName: 'canvas-design', message: null, warnings: [warning], version: '1.0.0',
          replacedVersion: null, heldByAgents: false, replacesOldFormat: false,
          conversion: {
            declared: [], valueFiles: [], moved: [], leftOut: [], declaresValues: false,
            checks: [{ kind: 'warning', script: null, reads: null, names: [], movedTo: null, file: null, reason: null, text: warning }],
          },
        }
      },
    })
    setupApi()
    const component = await mountSuspended(Skills)
    await flushPromises()

    await component.findAll('button').find(b => b.text().includes('Browse catalog'))!.trigger('click')
    await vi.waitFor(() => expect(importButton()).toBeTruthy())
    importButton()!.click()

    const row = () => document.querySelector('[data-testid="catalog-result-canvas-design"]')
    await vi.waitFor(() => expect(row()).not.toBeNull())
    expect([...row()!.children].map(el => (el.textContent ?? '').replace(/\s+/g, ' ').trim()).join(' ')).toBe(
      'Already in the vault format, so nothing in it changed. Check: No malware scanner is set up, so this skill\'s '
      + 'binary files were not scanned: canvas-fonts/Arsenal-Regular.ttf. Set one up in Settings → Malware and Virus Scanners.')
  })
})

describe('Skills page — an update names what it needs and keeps (JF-352)', () => {
  afterEach(() => {
    const { _state, _resolve } = useConfirm()
    if (_state.open) _resolve(false)
    document.body.querySelectorAll('[role="dialog"]').forEach(el => el.remove())
  })

  const preview = { needs: ['GAMMA_API_KEY'], heldBySwitchedOff: {}, keeps: ['credentials/gamma-api-key.txt'] }
  const warning = 'The new version needs a value this agent does not have yet: GAMMA_API_KEY. Add it in the skill\'s'
    + ' Secrets panel.\n\nThe new copy keeps this file of the old copy, unless the new version ships its own file there'
    + ' outside credentials/, and the skill\'s Secrets panel lists a copy of it: credentials/gamma-api-key.txt.'

  function olderCopy(displayName = 'web-search') {
    setupApi({
      skills: [{ name: 'web-search', folderName: 'web-search', description: 'Search the web', version: '2.0.0' }],
      agents: [{ id: 1, name: 'main-agent', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5', enabled: true, isMain: true }],
      agentSkills: { 1: [{ name: displayName, folderName: 'web-search', enabled: true, version: '1.0.0' }] },
    })
  }

  type DropVm = {
    dragging: { name: string, folderName: string, version: string } | null
    dragSource: string | null
    onAgentDrop: (e: Event, agent: { id: number, name: string }) => Promise<void>
  }

  /** The drop handler is driven directly, as the JCLAW-1221 case does: these are about its dialog, not drag plumbing. */
  function drop(component: VueWrapper) {
    const vm = component.findComponent(Skills).vm as unknown as DropVm
    vm.dragging = { name: 'web-search', folderName: 'web-search', version: '2.0.0' }
    vm.dragSource = 'global'
    return vm.onAgentDrop(new Event('drop'), { id: 1, name: 'main-agent' })
  }

  function copyEndpoint() {
    const calls = { copied: false }
    registerEndpoint('/api/agents/1/skills/web-search/copy', {
      method: 'POST',
      handler: () => {
        calls.copied = true
        return { status: 'ok' }
      },
    })
    return calls
  }

  function dialogMessage() {
    return (document.body.querySelector('[role="dialog"] p.whitespace-pre-line')?.textContent ?? '').trim()
  }

  function dialogButton(text: string) {
    return Array.from(document.body.querySelectorAll<HTMLButtonElement>('[role="dialog"] button'))
      .find(b => (b.textContent ?? '').trim() === text)
  }

  async function clickUpdate(component: VueWrapper) {
    const updateBtn = component.findAll('button').find(b => (b.attributes('title') ?? '').includes('Update to v2.0.0'))
    await updateBtn!.trigger('click')
    await vi.waitFor(() => expect(dialogButton('Cancel')).toBeTruthy())
  }

  it('names the values the new version needs and the files it keeps, and updates once confirmed', async () => {
    const calls = copyEndpoint()
    registerEndpoint('/api/agents/1/skills/web-search/update-preview', () => preview)
    olderCopy()
    const component = await mountSuspended(SkillsHarness)
    await flushPromises()

    await clickUpdate(component)

    expect(dialogMessage()).toBe(`Update 'web-search' to version 2.0.0?\n\n${warning}`)
    expect(calls.copied).toBe(false)
    dialogButton('Update')!.click()
    await vi.waitFor(() => expect(calls.copied).toBe(true))
  })

  it('cancelling the warning replaces nothing', async () => {
    const calls = copyEndpoint()
    registerEndpoint('/api/agents/1/skills/web-search/update-preview', () => ({ needs: [], heldBySwitchedOff: {}, keeps: ['config.env'] }))
    olderCopy()
    const component = await mountSuspended(SkillsHarness)
    await flushPromises()

    await clickUpdate(component)
    expect(dialogMessage()).toBe('Update \'web-search\' to version 2.0.0?\n\nThe new copy keeps this file of the old copy,'
      + ' unless the new version ships its own file there outside credentials/, and the skill\'s Secrets panel lists a copy of it:'
      + ' config.env.')
    dialogButton('Cancel')!.click()
    await flushPromises()
    await flushPromises()

    expect(calls.copied).toBe(false)
  })

  it('names each of two kept files and says a copy of each is listed', async () => {
    copyEndpoint()
    registerEndpoint('/api/agents/1/skills/web-search/update-preview',
      () => ({ needs: [], heldBySwitchedOff: {}, keeps: ['config.env', 'credentials/token'] }))
    olderCopy()
    const component = await mountSuspended(SkillsHarness)
    await flushPromises()

    await clickUpdate(component)
    expect(dialogMessage()).toBe('Update \'web-search\' to version 2.0.0?\n\nThe new copy keeps these files of the old copy,'
      + ' unless the new version ships its own file there outside credentials/, and the skill\'s Secrets panel lists a copy'
      + ' of each:'
      + ' config.env, credentials/token.')
    dialogButton('Cancel')!.click()
    await flushPromises()
  })

  it('a preview that fails replaces nothing and says why', async () => {
    const calls = copyEndpoint()
    registerEndpoint('/api/agents/1/skills/web-search/update-preview', (event) => {
      setResponseStatus(event, 500)
      return { type: 'error', code: 'internal_error', message: 'Failed to read the agent\'s copy: Permission denied' }
    })
    olderCopy()
    const component = await mountSuspended(SkillsHarness)
    await flushPromises()

    const updateBtn = component.findAll('button').find(b => (b.attributes('title') ?? '').includes('Update to v2.0.0'))
    await updateBtn!.trigger('click')

    await vi.waitFor(() => expect(component.text()).toContain('Failed to read the agent\'s copy: Permission denied'))
    expect(document.body.querySelector('[role="dialog"]')).toBeNull()
    expect(calls.copied).toBe(false)
  })

  it('dropping a newer version on the agent names what it needs and keeps in the replace dialog', async () => {
    const calls = copyEndpoint()
    registerEndpoint('/api/agents/1/skills/web-search/update-preview', () => preview)
    olderCopy()
    const component = await mountSuspended(SkillsHarness)
    await flushPromises()

    const dropped = drop(component)
    await vi.waitFor(() => expect(dialogButton('Replace')).toBeTruthy())
    expect(dialogMessage()).toBe('Agent \'main-agent\' has \'web-search\' at version 1.0.0.\n'
      + `Replace with global version 2.0.0?\n\n${warning}`)
    expect(calls.copied).toBe(false)
    dialogButton('Replace')!.click()
    await dropped

    expect(calls.copied).toBe(true)
  })

  it('a value another skill holds while switched off is named with that skill, to switch on rather than add', async () => {
    copyEndpoint()
    registerEndpoint('/api/agents/1/skills/web-search/update-preview', () => ({
      needs: ['SEARCH_API_KEY', 'NAS_PASS', 'NAS_USER'],
      heldBySwitchedOff: { NAS_PASS: 'nas', NAS_USER: 'nas' },
      keeps: [],
    }))
    olderCopy()
    const component = await mountSuspended(SkillsHarness)
    await flushPromises()

    await clickUpdate(component)

    expect(dialogMessage()).toBe('Update \'web-search\' to version 2.0.0?\n\nThe new version needs a value this agent does'
      + ' not have yet: SEARCH_API_KEY. Add it in the skill\'s Secrets panel.\n\nThe new version needs NAS_PASS, NAS_USER,'
      + ' set in nas, which is switched off. Switch nas on so this skill can use them.')
  })

  it('a value another skill\'s sign-in fills is named with that skill and its state, not as one to add', async () => {
    copyEndpoint()
    const previews = [
      { SESSION_KEY: { skill: 'backoffice', state: 'offered' } },
      { SESSION_KEY: { skill: 'backoffice', state: 'switchedOff' }, REFRESH_KEY: { skill: 'backoffice', state: 'switchedOff' } },
      { SESSION_KEY: { skill: 'backoffice', state: 'notOffered' } },
    ]
    let shown = 0
    registerEndpoint('/api/agents/1/skills/web-search/update-preview', () => {
      const filledBySignIn = previews[shown++]!
      return { needs: ['SEARCH_API_KEY', ...Object.keys(filledBySignIn)], heldBySwitchedOff: {}, filledBySignIn, keeps: [] }
    })
    olderCopy()
    const component = await mountSuspended(SkillsHarness)
    await flushPromises()

    const messages: string[] = []
    for (let i = 0; i < previews.length; i++) {
      await clickUpdate(component)
      messages.push(dialogMessage())
      dialogButton('Cancel')!.click()
      await flushPromises()
      await flushPromises()
    }
    const lead = 'Update \'web-search\' to version 2.0.0?\n\nThe new version needs a value this agent does not have yet:'
      + ' SEARCH_API_KEY. Add it in the skill\'s Secrets panel.\n\n'
    expect(messages).toEqual([
      lead + 'The new version needs SESSION_KEY, filled by backoffice\'s sign-in, which has not run yet: once it has, this'
      + ' skill can use it.',
      lead + 'The new version needs SESSION_KEY, REFRESH_KEY, filled by backoffice\'s sign-in, and backoffice is switched'
      + ' off: switch backoffice on so its sign-in can fill them.',
      lead + 'The new version needs SESSION_KEY, filled by backoffice\'s sign-in, and backoffice is not offered right now:'
      + ' once it is, its sign-in can fill it.',
    ])
  })

  it('a preview that fails on the drop path replaces nothing and says why', async () => {
    const calls = copyEndpoint()
    registerEndpoint('/api/agents/1/skills/web-search/update-preview', (event) => {
      setResponseStatus(event, 500)
      return { type: 'error', code: 'internal_error', message: 'Failed to read the agent\'s copy: Permission denied' }
    })
    olderCopy()
    const component = await mountSuspended(SkillsHarness)
    await flushPromises()

    await drop(component)

    expect(component.text()).toContain('Failed to read the agent\'s copy: Permission denied')
    expect(document.body.querySelector('[role="dialog"]')).toBeNull()
    expect(calls.copied).toBe(false)
  })

  it('a drop finds the agent\'s copy by its folder when its display name differs, and warns before replacing', async () => {
    const calls = copyEndpoint()
    registerEndpoint('/api/agents/1/skills/web-search/update-preview', () => preview)
    olderCopy('Web Search')
    const component = await mountSuspended(SkillsHarness)
    await flushPromises()

    const dropped = drop(component)
    await vi.waitFor(() => expect(dialogButton('Cancel')).toBeTruthy())
    expect(dialogMessage()).toBe('Agent \'main-agent\' has \'web-search\' at version 1.0.0.\n'
      + `Replace with global version 2.0.0?\n\n${warning}`)
    dialogButton('Cancel')!.click()
    await dropped

    expect(calls.copied).toBe(false)
  })
})

describe('Skills page — deleting a skill that holds values asks first (JF-356)', () => {
  const ConfirmHarness = defineComponent({
    setup() {
      return () => h('div', [h(Skills), h(ConfirmDialog)])
    },
  })

  const holding = {
    secrets: [
      { name: 'RADARR_API_KEY', movesTo: 'radarr-library', usedBy: ['radarr-delete', 'radarr-library'] },
      { name: 'RADARR_WEBHOOK', movesTo: null, usedBy: [] },
    ],
    settings: [{ name: 'TRANSMISSION_URL', movesTo: 'sonarr', usedBy: ['sonarr'] }],
    savedState: true,
    credentialFiles: ['credentials/radarr.key'],
    keptFiles: 2,
    asks: true,
    plan: '0123456789abcdef',
    stopsIfSwitchedOff: [],
  }

  /** Each delete the page sends, as the plan it carried, or 'no plan'. */
  function deleteEndpoint() {
    const calls: string[] = []
    registerEndpoint('/api/agents/1/skills/web-search/delete', {
      method: 'DELETE',
      handler: (event) => {
        calls.push(String(getQuery(event).plan ?? 'no plan'))
        return { status: 'ok' }
      },
    })
    return calls
  }

  function dialogMessage() {
    return (document.body.querySelector('[role="dialog"] p.whitespace-pre-line')?.textContent ?? '').trim()
  }

  function dialogButton(text: string) {
    return Array.from(document.body.querySelectorAll<HTMLButtonElement>('[role="dialog"] button'))
      .find(b => (b.textContent ?? '').trim() === text)
  }

  /**
   * The trash button on agent 1's one skill row, which the page shows on hover. The row is found by position: an
   * earlier case in this file can leave the row's display name as its own fixture's, while the delete goes by folder.
   */
  async function clickDelete(component: VueWrapper) {
    const rows = () => component.findAll('div.group\\/skill')
    await vi.waitFor(() => expect(rows()).toHaveLength(1))
    await rows()[0]!.find('button[title="Delete skill"]').trigger('click')
    await flushPromises()
  }

  it('names what moves and what is deleted, and deletes with the plan it showed once confirmed', async () => {
    const calls = deleteEndpoint()
    registerEndpoint('/api/agents/1/skills/web-search/removal', () => holding)
    setupApi()
    const component = await mountSuspended(ConfirmHarness)
    await flushPromises()

    await clickDelete(component)

    expect(dialogMessage()).toBe('Delete \'web-search\' from this agent?\n\n'
      + 'These values move to another skill that uses them, so nothing that needs them stops:\n'
      + 'The secret RADARR_API_KEY moves to radarr-library, which radarr-delete also uses.\n'
      + 'The setting TRANSMISSION_URL moves to sonarr.\n\n'
      + 'This value is deleted, as no other skill uses it. A secret\'s value cannot be recovered.\n'
      + 'The secret RADARR_WEBHOOK.\n\n'
      + 'This file in its credentials folder, which may hold a key, is deleted too: credentials/radarr.key.\n\n'
      + 'What the skill saved, such as a sign-in session or cookies, is deleted too.\n\n'
      + 'The 2 files kept from its earlier updates are deleted too.')
    expect(calls).toEqual([])
    dialogButton('Delete')!.click()
    await vi.waitFor(() => expect(calls).toEqual(['0123456789abcdef']))
  })

  it('cancelling the dialog deletes nothing', async () => {
    const calls = deleteEndpoint()
    registerEndpoint('/api/agents/1/skills/web-search/removal', () => holding)
    setupApi()
    const component = await mountSuspended(ConfirmHarness)
    await flushPromises()

    await clickDelete(component)
    await vi.waitFor(() => expect(dialogButton('Cancel')).toBeTruthy())
    dialogButton('Cancel')!.click()
    await flushPromises()
    await flushPromises()

    expect(calls).toEqual([])
  })

  it('a skill that holds nothing is deleted without a dialog or a plan, as before', async () => {
    const calls = deleteEndpoint()
    registerEndpoint('/api/agents/1/skills/web-search/removal', () => ({
      secrets: [], settings: [], savedState: false, credentialFiles: [], keptFiles: 0, asks: false, plan: 'fedcba9876543210',
      stopsIfSwitchedOff: [],
    }))
    setupApi()
    const component = await mountSuspended(ConfirmHarness)
    await flushPromises()

    await clickDelete(component)

    await vi.waitFor(() => expect(calls).toEqual(['no plan']))
    expect(dialogButton('Delete')).toBeUndefined()
  })

  it('a refused delete says why on the page', async () => {
    registerEndpoint('/api/agents/1/skills/web-search/delete', {
      method: 'DELETE',
      handler: (event) => {
        setResponseStatus(event, 409)
        return { code: 'conflict', message: 'Skill \'web-search\' holds secrets, settings, key files or saved state, and what'
          + ' deleting it does was not confirmed or has changed since it was shown: review it again and confirm.' }
      },
    })
    registerEndpoint('/api/agents/1/skills/web-search/removal', () => holding)
    setupApi()
    const component = await mountSuspended(ConfirmHarness)
    await flushPromises()

    await clickDelete(component)
    dialogButton('Delete')!.click()

    await vi.waitFor(() => expect(component.text()).toContain('Skill \'web-search\' holds secrets, settings, key files or saved'
      + ' state, and what deleting it does was not confirmed or has changed since it was shown: review it again and confirm.'))
  })
})
