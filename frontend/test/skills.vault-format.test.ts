import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { readBody, readMultipartFormData } from 'h3'
import { defineComponent, h } from 'vue'
import Skills from '~/pages/skills/[[name]].vue'
import ConfirmDialog from '~/components/ConfirmDialog.vue'
import SkillOldFormatCard from '~/components/SkillOldFormatCard.vue'
import SkillConversionDetails from '~/components/SkillConversionDetails.vue'
import type { SkillConversion, SkillImportResult, SkillValueFile } from '~/types/api'

/**
 * JF-410: what the Skills page shows once import, upload and promotion convert a skill to the vault
 * format. The fixtures are shaped as ApiSkillsController.SkillImportResponse and SkillVaultConverter.Conversion
 * serialize (ApiSkillsControllerTest pins those bodies).
 */

const sources: { onmessage: ((e: { data: string }) => void) | null }[] = []
// jsdom has no EventSource; this one is kept so a test can deliver an SSE frame as the server would.
;(globalThis as unknown as { EventSource: unknown }).EventSource = class {
  onmessage: ((e: { data: string }) => void) | null = null
  onerror: (() => void) | null = null
  onopen: (() => void) | null = null
  constructor() {
    sources.push(this)
  }

  close() {}
}

const SkillsHarness = defineComponent({
  setup() {
    return () => h('div', [h(Skills), h(ConfirmDialog)])
  },
})

const check = (over: Partial<SkillConversion['checks'][number]>): SkillConversion['checks'][number] => ({
  kind: 'warning', script: null, reads: null, names: [], movedTo: null, file: null, reason: null, text: null, ...over,
})
const UNSCANNED = 'No malware scanner is set up, so this skill\'s binary files were not scanned: tools/diff-pdf. '
  + 'Set one up in Settings → Malware and Virus Scanners.'

const STRIPE: SkillConversion = {
  declared: [
    { name: 'STRIPE_API_KEY', kind: 'secret', origin: 'credentials/config.json (stripe_api_key)' },
    { name: 'BILLING_EMAIL', kind: 'setting', origin: 'credentials/config.json (billing_email)' },
    { name: 'WEBHOOK_SIGNING_SECRET', kind: 'secret', origin: 'credentials/webhook-signing-secret.txt (the whole file)' },
  ],
  valueFiles: [
    { path: 'credentials/config.json', outcome: 'removed', names: ['STRIPE_API_KEY', 'BILLING_EMAIL'], why: null },
    { path: 'credentials/webhook-signing-secret.txt', outcome: 'removed', names: ['WEBHOOK_SIGNING_SECRET'], why: null },
  ],
  moved: [
    { from: 'LICENSE', to: 'references/LICENSE.md', files: 1, linkUpdated: false, note: null },
    { from: 'docs/notes.md', to: 'references/notes.md', files: 1, linkUpdated: true, note: null },
    { from: 'scripts/sync_invoices.py', to: 'tools/sync_invoices.py', files: 1, linkUpdated: true, note: null },
  ],
  leftOut: [
    { path: '.github/', why: 'repository files, not part of the skill' },
    { path: '.vscode/', why: 'editor settings' },
  ],
  checks: [check({ kind: 'script', script: 'tools/sync_invoices.py', reads: 'credentials/config.json', names: ['STRIPE_API_KEY', 'BILLING_EMAIL'] })],
  declaresValues: true,
}
const EMPTY: SkillConversion = { declared: [], valueFiles: [], moved: [], leftOut: [], checks: [], declaresValues: false }

const imported = (over: Partial<SkillImportResult>): SkillImportResult => ({
  status: 'imported', skillName: 'stripe-invoices', message: null, warnings: [], conversion: EMPTY, version: '1.0.0',
  replacedVersion: null, heldByAgents: false, replacesOldFormat: false, ...over,
})

function setupApi(skills?: unknown[]) {
  registerEndpoint('/api/config', () => ({ entries: [] }))
  registerEndpoint('/api/skills', () => skills ?? [
    { name: 'notion-sync', folderName: 'notion-sync', description: 'Sync notes', version: '0.4.1', oldFormat: true },
    { name: 'web-search', folderName: 'web-search', description: 'Search the web', version: '1.0.0', oldFormat: false },
  ])
  registerEndpoint('/api/agents', () => [
    { id: 1, name: 'main', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5', enabled: true, isMain: true },
    { id: 5, name: 'finance', modelProvider: 'openrouter', modelId: 'gpt-5-mini', enabled: true },
    { id: 7, name: 'research', modelProvider: 'ollama', modelId: 'qwen3:32b', enabled: true },
  ])
  const agentSkills = {
    1: [],
    5: [{ name: 'notion-sync', folderName: 'notion-sync', enabled: false, version: '0.4.1' },
      { name: 'invoice-chaser', folderName: 'invoice-chaser', enabled: true, version: '1.0.0' }],
    7: [{ name: 'notion-sync', folderName: 'notion-sync', enabled: true, version: '0.4.1' }],
  }
  registerEndpoint('/api/skills/by-agent', () => agentSkills)
}

async function upload(res: (replace: string | undefined) => SkillImportResult) {
  const uploads: (string | undefined)[] = []
  registerEndpoint('/api/skills/import', {
    method: 'POST',
    handler: async (event) => {
      const replace = (await readMultipartFormData(event))?.find(p => p.name === 'replace')?.data.toString()
      uploads.push(replace)
      return res(replace)
    },
  })
  setupApi()
  const component = await mountSuspended(SkillsHarness, { attachTo: document.body })
  await flushPromises()
  const input = component.find('[data-testid="skill-zip-input"]')
  Object.defineProperty(input.element, 'files', { value: [new File(['zip'], 'skill.zip')], configurable: true })
  await input.trigger('change')
  return { component, uploads }
}

const banner = () => document.querySelector('[data-testid="skill-result"]')
const text = (el: Element | null | undefined) => (el?.textContent ?? '').replace(/\s+/g, ' ').trim()
/** A list row's parts are flex items, apart on screen and to a screen reader, but run together in textContent. */
const row = (li: Element) => [...li.children].map(text).filter(Boolean).join(' ')
const button = (label: string) => Array.from(document.body.querySelectorAll<HTMLButtonElement>('button'))
  .find(b => text(b) === label)

beforeEach(async () => {
  useState('promotingSkills', () => new Set())
  clearNuxtData()
  await useRouter().replace('/skills')
})

afterEach(() => {
  const { _state, _resolve } = useConfirm()
  if (_state.open) _resolve(false)
})

describe('an upload\'s result banner', () => {
  it('replacing an old copy names both versions, what changed, the values note and the script to fix', async () => {
    await upload(() => imported({ conversion: STRIPE, version: '2.1.0', replacedVersion: '2.0.0', heldByAgents: true }))

    await vi.waitFor(() => expect(banner()).not.toBeNull())
    expect(text(document.querySelector('[data-testid="skill-result-summary"]'))).toBe(
      'Replaced \'stripe-invoices\' v2.0.0 with v2.1.0 from the upload: 3 values declared, 2 files moved to references/ '
      + 'and 1 to tools/, credentials/ removed, .github/ and .vscode/ left out.')
    expect(text(document.querySelector('[data-testid="skill-result-values-note"]'))).toBe(
      'No values were kept: an agent that adds this skill, or updates to this version, shows Needs values until you set them there.')
    expect([...document.querySelectorAll('[data-testid="skill-result-check"]')].map(text)).toEqual([
      'Check: tools/sync_invoices.py still reads credentials/config.json, which is no longer in the skill. It fails on any '
      + 'agent that adds it new, until it reads $STRIPE_API_KEY and $BILLING_EMAIL instead.',
    ])
  })

  it('a status region present from load reads the headline, summary, note and checks, never the details', async () => {
    const { component } = await upload(() => imported({ conversion: STRIPE, version: '2.1.0', replacedVersion: '2.0.0', heldByAgents: true }))
    const status = component.find('[data-testid="skill-result-status"]')
    expect(status.attributes('role')).toBe('status')

    await vi.waitFor(() => expect(text(status.element)).not.toBe(''))
    expect(text(status.element)).toBe(
      'Replaced \'stripe-invoices\' v2.0.0 with v2.1.0 from the upload: 3 values declared, 2 files moved to references/ '
      + 'and 1 to tools/, credentials/ removed, .github/ and .vscode/ left out. No values were kept: an agent that adds '
      + 'this skill, or updates to this version, shows Needs values until you set them there. Check: '
      + 'tools/sync_invoices.py still reads credentials/config.json, which is no longer in the skill. It fails on any agent '
      + 'that adds it new, until it reads $STRIPE_API_KEY and $BILLING_EMAIL instead.')
  })

  it('on a short or narrow screen Show details opens the dialog listing each change, and never a value', async () => {
    await upload(() => imported({ conversion: STRIPE, version: '2.1.0', replacedVersion: '2.0.0' }))
    await vi.waitFor(() => expect(button('Show details')).toBeTruthy())
    expect(button('Show details')!.getAttribute('aria-haspopup')).toBe('dialog')

    button('Show details')!.click()

    await vi.waitFor(() => expect(document.querySelector('[data-testid="skill-result-details-dialog"]')).not.toBeNull())
    const dialog = document.querySelector('[data-testid="skill-result-details-dialog"]')!
    expect(text(dialog.querySelector('h2'))).toBe('What changed in stripe-invoices')
    expect([...dialog.querySelectorAll('[data-testid="skill-result-declared"] li')].map(row)).toEqual([
      'STRIPE_API_KEY secret from credentials/config.json (stripe_api_key)',
      'BILLING_EMAIL setting from credentials/config.json (billing_email)',
      'WEBHOOK_SIGNING_SECRET secret from credentials/webhook-signing-secret.txt (the whole file)',
    ])
    expect([...dialog.querySelectorAll('[data-testid="skill-result-value-files"] li')].map(row)).toEqual([
      'credentials/config.json removed; its values are declared above',
      'credentials/webhook-signing-secret.txt removed; its values are declared above',
    ])
    expect([...dialog.querySelectorAll('[data-testid="skill-result-moved"] li')].map(row)).toEqual([
      'LICENSE → to references/LICENSE.md',
      'docs/notes.md → to references/notes.md · SKILL.md\'s link updated',
      'scripts/sync_invoices.py → to tools/sync_invoices.py · SKILL.md\'s link updated',
    ])
    expect([...dialog.querySelectorAll('[data-testid="skill-result-left-out"] li')].map(row)).toEqual([
      '.github/ repository files, not part of the skill',
      '.vscode/ editor settings',
    ])
    expect([...dialog.querySelectorAll('h3')].map(text)).toEqual([
      'Declared in SKILL.md\'s secrets section (3)', 'Files removed or cleared of values (2)', 'Moved (3)', 'Left out (2)',
    ])
  })

  it('on a wide, tall screen Show details opens the details inside the banner instead', async () => {
    const matchMedia = vi.spyOn(globalThis, 'matchMedia').mockImplementation(query => ({
      matches: query === '(min-width: 640px) and (min-height: 860px)', media: query, onchange: null,
      addEventListener: vi.fn(), removeEventListener: vi.fn(), addListener: vi.fn(), removeListener: vi.fn(),
      dispatchEvent: vi.fn(() => false),
    }))
    try {
      await upload(() => imported({ conversion: STRIPE }))
      await vi.waitFor(() => expect(button('Show details')).toBeTruthy())
      const toggle = button('Show details')!
      expect(toggle.getAttribute('aria-expanded')).toBe('false')
      const details = document.getElementById(toggle.getAttribute('aria-controls')!)!
      expect(details.style.display).toBe('none')

      toggle.click()
      await flushPromises()

      expect(toggle.getAttribute('aria-expanded')).toBe('true')
      expect(text(toggle)).toBe('Hide details')
      expect(details.style.display).toBe('')
      expect([...details.querySelectorAll('h2')].map(text)).toEqual([
        'Declared in SKILL.md\'s secrets section (3)', 'Files removed or cleared of values (2)', 'Moved (3)', 'Left out (2)',
      ])
      expect(document.querySelector('[data-testid="skill-result-details-dialog"]')).toBeNull()
    }
    finally {
      matchMedia.mockRestore()
    }
  })

  it('a skill already in the format says nothing changed, offers no details, and shows its import warning', async () => {
    await upload(() => imported({ skillName: 'pdf-redline', conversion: { ...EMPTY, checks: [check({ text: UNSCANNED })] } }))

    await vi.waitFor(() => expect(banner()).not.toBeNull())
    expect(text(document.querySelector('[data-testid="skill-result-summary"]'))).toBe(
      'Imported \'pdf-redline\': it was already in the vault format, so nothing in it changed.')
    expect(document.querySelector('[data-testid="skill-result-values-note"]')).toBeNull()
    expect(document.querySelector('[data-testid="skill-result-details-toggle"]')).toBeNull()
    expect([...document.querySelectorAll('[data-testid="skill-result-check"]')].map(text)).toEqual([`Check: ${UNSCANNED}`])
  })

  it('a binary credentials file is removed with nothing declared, and the result says so', async () => {
    const dropped: SkillConversion = {
      ...EMPTY,
      valueFiles: [{ path: 'credentials/client.p12', outcome: 'removed-undeclared', names: [], why: 'a binary file, which JClaw cannot read names from' }],
      checks: [check({ kind: 'dropped', file: 'credentials/client.p12', reason: 'JClaw cannot read names from a binary file' })],
    }
    await upload(() => imported({ skillName: 'einvoice-submit', conversion: dropped }))

    await vi.waitFor(() => expect(banner()).not.toBeNull())
    expect(text(document.querySelector('[data-testid="skill-result-summary"]'))).toBe('Imported \'einvoice-submit\': credentials/ removed.')
    expect(text(document.querySelector('[data-testid="skill-result-values-note"]'))).toBe('No values were kept.')
    expect([...document.querySelectorAll('[data-testid="skill-result-check"]')].map(text)).toEqual([
      'Check: credentials/client.p12 was dropped without a declaration, because JClaw cannot read names from a binary '
      + 'file. No agent shows Needs values for it until skill-creator declares it.',
    ])
  })

  // ApiSkillsControllerTest.anUploadsValuesFileTooLargeToReadIsDroppedAndADataFileAsLargeIsKept pins this answer.
  it('values files too large to read are named as removed, each with its check, and a large data file with its warning', async () => {
    const dropped = (file: string) => check({ kind: 'dropped', file, reason: 'JClaw does not read a file this large' })
    const large: SkillConversion = {
      ...EMPTY,
      valueFiles: [
        { path: 'tools/.env', outcome: 'removed-undeclared', names: [], why: 'too large to read' },
        { path: 'tools/config.json', outcome: 'removed-undeclared', names: [], why: 'too large to read' },
      ],
      checks: [dropped('tools/.env'), dropped('tools/config.json'), check({
        text: 'JClaw did not read tools/data.json for keys, since it is larger than 2 MB: check that it holds none.',
      })],
    }
    await upload(() => imported({ skillName: 'large', conversion: large }))

    await vi.waitFor(() => expect(banner()).not.toBeNull())
    expect(text(document.querySelector('[data-testid="skill-result-summary"]'))).toBe(
      'Imported \'large\': tools/.env and tools/config.json removed.')
    expect(text(document.querySelector('[data-testid="skill-result-values-note"]'))).toBe('No values were kept.')
    expect([...document.querySelectorAll('[data-testid="skill-result-check"]')].map(text)).toEqual([
      'Check: tools/.env was dropped without a declaration, because JClaw does not read a file this large. No agent '
      + 'shows Needs values for it until skill-creator declares it.',
      'Check: tools/config.json was dropped without a declaration, because JClaw does not read a file this large. No '
      + 'agent shows Needs values for it until skill-creator declares it.',
      'Check: JClaw did not read tools/data.json for keys, since it is larger than 2 MB: check that it holds none.',
    ])

    button('Show details')!.click()
    await vi.waitFor(() => expect(document.querySelector('[data-testid="skill-result-details-dialog"]')).not.toBeNull())
    const dialog = document.querySelector('[data-testid="skill-result-details-dialog"]')!
    expect([...dialog.querySelectorAll('[data-testid="skill-result-value-files"] li')].map(row)).toEqual([
      'tools/.env removed with nothing declared: too large to read',
      'tools/config.json removed with nothing declared: too large to read',
    ])
    expect(dialog.querySelector('[data-testid="skill-result-declared"]')).toBeNull()
  })

  it('stays until dismissed, and Dismiss puts focus on the page heading', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    try {
      await upload(() => imported({ conversion: STRIPE }))
      await vi.waitFor(() => expect(banner()).not.toBeNull())
      vi.advanceTimersByTime(30_000)
      await flushPromises()
      expect(banner()).not.toBeNull()

      ;(document.querySelector('[data-testid="skill-result-dismiss"]') as HTMLButtonElement).click()
      await vi.waitFor(() => expect(banner()).toBeNull())
      await flushPromises()
      expect(document.activeElement?.tagName).toBe('H1')
      expect(text(document.activeElement)).toBe('Skills')
    }
    finally {
      vi.useRealTimers()
    }
  })

  it('a replace of an old-format copy asks with the server\'s words, and shows nothing when cancelled', async () => {
    const asked = '\'notion-sync\' is already in the library at version 0.4.1, in the old format. Replace it with this '
      + 'upload? JClaw converts the upload to the vault format and tells you what it changed.'
    const { uploads } = await upload(replace => replace === 'true'
      ? imported({ conversion: STRIPE })
      : imported({ status: 'exists', skillName: 'notion-sync', message: asked, replacedVersion: '0.4.1', replacesOldFormat: true }))

    await vi.waitFor(() => expect(button('Cancel')).toBeTruthy())
    expect(document.body.textContent).toContain(asked)
    button('Cancel')!.click()
    await flushPromises()
    await flushPromises()

    expect(uploads).toEqual([undefined])
    expect(banner()).toBeNull()
  })
})

describe('a promotion\'s result banner', () => {
  const deliver = (type: string, data: unknown) => sources.at(-1)!.onmessage!({ data: JSON.stringify({ type, data }) })

  it('names the promoting agent, which keeps its copy and its values', async () => {
    setupApi()
    await mountSuspended(SkillsHarness, { attachTo: document.body })
    await flushPromises()

    deliver('skill.promoted', {
      skillName: 'invoice-chaser', folderName: 'invoice-chaser', replaced: false, heldByAgents: true, promotedFrom: 'finance',
      conversion: {
        ...EMPTY,
        declared: [{ name: 'XERO_CLIENT_SECRET', kind: 'secret', origin: 'credentials/xero.json (client_secret)' }],
        valueFiles: [{ path: 'credentials/xero.json', outcome: 'removed', names: ['XERO_CLIENT_SECRET'], why: null }],
        declaresValues: true,
      },
    })

    await vi.waitFor(() => expect(banner()).not.toBeNull())
    expect(text(document.querySelector('[data-testid="skill-result-summary"]'))).toBe(
      'Promoted \'invoice-chaser\' from finance: 1 value declared, credentials/ removed.')
    expect(text(document.querySelector('[data-testid="skill-result-values-note"]'))).toBe(
      'finance keeps its copy and its values. Another agent that adds this skill, or updates to this version, shows Needs '
      + 'values until you set them there.')
  })

  it('an import that publishes a skill fires the same event with no agent, and shows no promotion banner', async () => {
    setupApi()
    await mountSuspended(SkillsHarness, { attachTo: document.body })
    await flushPromises()

    deliver('skill.promoted', { skillName: 'pdf', folderName: 'pdf', replaced: false, heldByAgents: false, conversion: EMPTY })
    await flushPromises()

    expect(banner()).toBeNull()
  })

  it('the drop hint names the agent whose copy keeps its values', async () => {
    setupApi()
    const component = await mountSuspended(SkillsHarness, { attachTo: document.body })
    await flushPromises()
    const row = component.findAll('[draggable="true"]')
      .find(el => el.text().includes('invoice-chaser') && !el.element.closest('[data-tour="global-skills"]'))!
    const dt = new DataTransfer()
    await row.trigger('dragstart', { dataTransfer: dt })
    await component.find('[data-tour="global-skills"]').trigger('dragover', { dataTransfer: dt })

    expect(component.find('[data-testid="promote-drop-hint"]').text()).toBe('Release to promote (its values stay on finance)')
  })
})

describe('a catalog import\'s row result', () => {
  const CATALOG_ROW = {
    skillId: 'linear-triage', displayName: 'linear-triage', source: 'acme-labs/agent-skills', owner: 'acme-labs', repo: 'agent-skills',
    url: 'https://github.com/acme-labs/agent-skills', installs: 2140, category: 'Productivity', provider: 'mastra',
  }
  const TRIAGE: SkillConversion = {
    declared: [{ name: 'LINEAR_API_KEY', kind: 'secret', origin: 'credentials/linear.json (api_key)' }],
    valueFiles: [{ path: 'credentials/linear.json', outcome: 'removed', names: ['LINEAR_API_KEY'], why: null }],
    moved: [{ from: 'scripts/triage.py', to: 'tools/triage.py', files: 1, linkUpdated: true, note: null }],
    leftOut: [{ path: '.github/', why: 'repository files, not part of the skill' }],
    checks: [check({ kind: 'script', script: 'tools/triage.py', reads: 'credentials/linear.json', names: ['LINEAR_API_KEY'] })],
    declaresValues: true,
  }

  async function openCatalogAndImport(res: SkillImportResult) {
    let body: unknown = null
    registerEndpoint('/api/skills/catalogs', () => [{ id: 'mastra', displayName: 'Mastra (GitHub)', type: 'static' }])
    registerEndpoint('/api/skills/catalog/search', () => ({
      ready: true, results: [CATALOG_ROW], total: 1, page: 0, pageSize: 20, nextCursor: null, facets: [], catalogSize: 1, scrapedAt: null,
    }))
    registerEndpoint('/api/skills/catalog/import', {
      method: 'POST',
      handler: async (event) => {
        body = await readBody(event)
        return res
      },
    })
    setupApi()
    const component = await mountSuspended(Skills, { attachTo: document.body })
    await flushPromises()
    await component.findAll('button').find(b => b.text().includes('Browse catalog'))!.trigger('click')
    await vi.waitFor(() => expect(button('Import')).toBeTruthy())
    button('Import')!.focus()
    button('Import')!.click()
    return { body: () => body }
  }

  it('shows the summary, values note and checks under the row, announces them, and leaves focus on Imported', async () => {
    const { body } = await openCatalogAndImport(imported({ skillName: 'linear-triage', conversion: TRIAGE }))

    await vi.waitFor(() => expect(document.querySelector('[data-testid="catalog-result-linear-triage"]')).not.toBeNull())
    expect(body()).toEqual({ source: 'acme-labs/agent-skills', skillId: 'linear-triage', provider: 'mastra', owner: 'acme-labs' })
    const row = document.querySelector('[data-testid="catalog-result-linear-triage"]')!
    expect(text(row.querySelector('p'))).toBe('1 value declared, 1 file moved to tools/, credentials/ removed, .github/ left out. '
      + 'No values were kept: an agent that adds this skill shows Needs values until you set them there.')
    expect([...row.querySelectorAll('[data-testid="skill-result-check"]')].map(text)).toEqual([
      'Check: tools/triage.py still reads credentials/linear.json, which is no longer in the skill. It fails on every agent '
      + 'until it reads $LINEAR_API_KEY instead.',
    ])
    expect(text(document.querySelector('[data-testid="catalog-import-status"]'))).toBe(
      'Imported \'linear-triage\': 1 value declared, 1 file moved to tools/, credentials/ removed, .github/ left out. No '
      + 'values were kept: an agent that adds this skill shows Needs values until you set them there. Check: '
      + 'tools/triage.py still reads credentials/linear.json, which is no longer in the skill. It fails on every agent '
      + 'until it reads $LINEAR_API_KEY instead.')
    await vi.waitFor(() => expect(document.activeElement?.getAttribute('data-testid')).toBe('catalog-imported-linear-triage'))
  })

  it('its toggle, named for the skill, opens the details under the row', async () => {
    await openCatalogAndImport(imported({ skillName: 'linear-triage', conversion: TRIAGE }))
    const toggle = await vi.waitFor(() => {
      const t = document.querySelector<HTMLButtonElement>('[data-testid="catalog-details-toggle"]')
      expect(t).not.toBeNull()
      return t!
    })
    expect(toggle.getAttribute('aria-label')).toBe('Show details of linear-triage\'s import')
    const details = document.getElementById(toggle.getAttribute('aria-controls')!)!
    expect(details.style.display).toBe('none')

    toggle.click()
    await flushPromises()

    expect(toggle.getAttribute('aria-expanded')).toBe('true')
    expect(toggle.getAttribute('aria-label')).toBe('Hide details of linear-triage\'s import')
    expect(details.style.display).toBe('')
    expect([...details.querySelectorAll('li')].map(row)).toEqual([
      'LINEAR_API_KEY secret from credentials/linear.json (api_key)',
      'credentials/linear.json removed; its values are declared above',
      'scripts/triage.py → to tools/triage.py · SKILL.md\'s link updated',
      '.github/ repository files, not part of the skill',
    ])
  })

  it('a skill already in the format says so and offers no details', async () => {
    await openCatalogAndImport(imported({ skillName: 'linear-triage', conversion: EMPTY }))

    await vi.waitFor(() => expect(document.querySelector('[data-testid="catalog-result-linear-triage"]')).not.toBeNull())
    expect(text(document.querySelector('[data-testid="catalog-result-linear-triage"]'))).toBe(
      'Already in the vault format, so nothing in it changed.')
  })

  it('a failed import shows only its reason, in the footer', async () => {
    await openCatalogAndImport(imported({ status: 'failed', skillName: null, message: 'the repository has no SKILL.md' }))

    await vi.waitFor(() => expect(document.body.textContent).toContain('linear-triage: the repository has no SKILL.md'))
    expect(document.querySelector('[data-testid="catalog-result-linear-triage"]')).toBeNull()
    expect(text(document.querySelector('[data-testid="catalog-import-status"]'))).toBe('')
  })
})

describe('an old-format library skill', () => {
  const NOTION: SkillConversion = {
    declared: [
      { name: 'NOTION_API_TOKEN', kind: 'secret', origin: 'credentials/notion.json (api_token)' },
      { name: 'NOTION_DATABASE_ID', kind: 'setting', origin: 'credentials/notion.json (database_id)' },
    ],
    valueFiles: [{ path: 'credentials/notion.json', outcome: 'removed', names: ['NOTION_API_TOKEN', 'NOTION_DATABASE_ID'], why: null }],
    moved: [
      { from: 'scripts/sync_notes.py', to: 'tools/sync_notes.py', files: 1, linkUpdated: true, note: null },
      { from: 'examples/', to: 'references/examples/', files: 4, linkUpdated: false, note: null },
    ],
    leftOut: [{ path: '.DS_Store', why: 'macOS folder settings' }],
    checks: [],
    declaresValues: true,
  }
  let conversionReads: string[] = []

  function viewerEndpoints(skillMd: string) {
    conversionReads = []
    registerEndpoint('/api/skills/notion-sync/files', () => ({
      files: [{ path: 'SKILL.md', isText: true }, { path: 'credentials/notion.json', isText: true }], tools: [], commands: [], author: '',
    }))
    registerEndpoint('/api/skills/notion-sync/files/SKILL.md', () => ({ content: skillMd }))
    registerEndpoint('/api/skills/notion-sync/conversion', () => {
      conversionReads.push('notion-sync')
      return NOTION
    })
    registerEndpoint('/api/skills/web-search/files', () => ({ files: [{ path: 'SKILL.md', isText: true }], tools: [], commands: [], author: '' }))
    registerEndpoint('/api/skills/web-search/files/SKILL.md', () => ({ content: '# Web search' }))
    registerEndpoint('/api/skills/web-search/conversion', () => {
      conversionReads.push('web-search')
      return EMPTY
    })
  }

  it('carries a mark that opens it, and only an old-format row does', async () => {
    viewerEndpoints('# Notion sync')
    setupApi()
    const component = await mountSuspended(Skills, { attachTo: document.body })
    await flushPromises()

    const marks = component.findAll('[data-testid^="old-format-"]')
    expect(marks.map(m => m.attributes('data-testid'))).toEqual(['old-format-notion-sync'])
    expect(marks[0]!.text()).toBe('Old format')
    expect(marks[0]!.attributes('aria-label')).toBe('Old format: open notion-sync to see how to convert it')
    expect(marks[0]!.attributes('title')).toBe('Not yet in the vault format. Open notion-sync to see how to convert it.')

    await marks[0]!.trigger('click')

    await vi.waitFor(() => expect(component.find('[data-testid="skill-old-format"]').exists()).toBe(true))
    expect(useRoute().path).toBe('/skills/notion-sync')
    expect(component.find('[data-testid="viewer-old-format"]').text()).toBe('Old format')
  })

  it('its viewer card names what converting declares and moves, and which agents keep their copies', async () => {
    viewerEndpoints('# Notion sync\n\nRun `python3 scripts/sync_notes.py`.')
    setupApi()
    const component = await mountSuspended(Skills, { route: '/skills/notion-sync', attachTo: document.body })

    await vi.waitFor(() => expect(component.find('[data-testid="skill-old-format"]').exists()).toBe(true))
    await vi.waitFor(() => expect(component.find('[data-cause="credentials"]').text()).toContain('no secrets section'))
    const card = component.find('[data-testid="skill-old-format"]')
    expect(card.findAll('p').map(p => text(p.element))).toEqual([
      'Its SKILL.md has no secrets section, and it keeps a credentials/ folder of blank placeholders '
      + '(credentials/notion.json). So an agent that adds it never shows Needs values: its scripts read their keys from '
      + 'that folder in the agent\'s copy. Converting declares NOTION_API_TOKEN and NOTION_DATABASE_ID in SKILL.md and '
      + 'removes the folder.',
      'It also keeps files outside tools/ and references/. Converting moves them and updates the paths SKILL.md gives for them:',
      '.DS_Store is left out: not part of the skill.',
      'To convert it, import it from the catalog again, upload its zip again, or promote an agent\'s copy of it. JClaw '
      + 'then tells you what it changed, and names any script that still reads a file it removes.',
      'Converting changes only this library copy. finance and research keep their own copies, and their values, until you update them.',
    ])
    expect(card.findAll('li').map(li => row(li.element))).toEqual([
      'scripts/sync_notes.py → to tools/sync_notes.py',
      'examples/ → to references/examples/ (4 files)',
    ])
  })

  it('a card for a skill whose SKILL.md has a secrets section does not claim it has none', async () => {
    viewerEndpoints('# Notion sync\n\n```secrets\nOTHER_KEY=   # Another key\n```\n')
    setupApi()
    const component = await mountSuspended(Skills, { route: '/skills/notion-sync', attachTo: document.body })

    await vi.waitFor(() => expect(component.find('[data-cause="credentials"]').text()).toContain('does not declare'))
    expect(text(component.find('[data-cause="credentials"]').element)).toBe(
      'It keeps a credentials/ folder of blank placeholders (credentials/notion.json) whose values its SKILL.md does not '
      + 'declare. So an agent that adds it does not show Needs values for them: its scripts read their keys from that '
      + 'folder in the agent\'s copy. Converting declares NOTION_API_TOKEN and NOTION_DATABASE_ID in SKILL.md and removes the folder.')
  })

  it('a card whose SKILL.md is not read yet claims nothing about its secrets section', async () => {
    const card = await mountSuspended(SkillOldFormatCard, { props: { conversion: NOTION, skillMd: null, agentsWithCopies: [] } })

    expect(text(card.find('[data-cause="credentials"]').element)).toBe(
      'It keeps a credentials/ folder of blank placeholders (credentials/notion.json) whose values its SKILL.md does not '
      + 'declare. So an agent that adds it does not show Needs values for them: its scripts read their keys from that '
      + 'folder in the agent\'s copy. Converting declares NOTION_API_TOKEN and NOTION_DATABASE_ID in SKILL.md and removes the folder.')
    expect(card.findAll('p').map(p => text(p.element)).at(-1)).toBe('To convert it, import it from the catalog again, upload its '
      + 'zip again, or promote an agent\'s copy of it. JClaw then tells you what it changed, and names any script that still '
      + 'reads a file it removes.')
  })

  it('a moved folder of one file says "1 file", in the card and in a result\'s details', async () => {
    const folders: SkillConversion = { ...NOTION, moved: [
      { from: 'examples/', to: 'references/examples/', files: 1, linkUpdated: false, note: null },
      { from: 'templates/', to: 'references/templates/', files: 2, linkUpdated: false, note: null },
    ] }
    const card = await mountSuspended(SkillOldFormatCard, { props: { conversion: folders, skillMd: null, agentsWithCopies: [] } })
    const details = await mountSuspended(SkillConversionDetails, { props: { conversion: folders } })

    const rows = ['examples/ → to references/examples/ (1 file)', 'templates/ → to references/templates/ (2 files)']
    expect(card.findAll('li').map(li => row(li.element))).toEqual(rows)
    expect(details.findAll('li').map(li => row(li.element)).filter(r => r.includes(' → '))).toEqual(rows)
  })

  const valueParagraphs = async (over: Partial<SkillConversion>) => {
    const props = { conversion: { ...EMPTY, ...over }, skillMd: null, agentsWithCopies: [] }
    const card = await mountSuspended(SkillOldFormatCard, { props })
    return card.findAll('[data-cause="key-files"], [data-cause="credentials"], [data-cause="no-room"]').map(p => text(p.element))
  }
  const secret = (name: string, origin: string) => ({ name, kind: 'secret' as const, origin })
  const valueFile = (path: string, outcome: SkillValueFile['outcome'], names: string[], why: string | null = null) =>
    ({ path, outcome, names, why })
  // SkillVaultConverterTest.thirtyTwoValuesAreDeclaredAndTheThirtyThirdIsNamedInAWarning pins this check.
  const noRoomFor = (...names: string[]) => check({ names, text: 'SKILL.md\'s secrets section declares at most 32 values, so '
    + `${names.length} more were not declared: ${names.join(', ')}. Declare them in another skill the agent has.` })
  const valueRows = async (over: Partial<SkillConversion>) => {
    const details = await mountSuspended(SkillConversionDetails, { props: { conversion: { ...EMPTY, ...over } } })
    return details.findAll('[data-testid="skill-result-value-files"] li').map(li => row(li.element))
  }

  it('a card for a values file whose names SKILL.md declares says so, and not that converting declares them', async () => {
    expect(await valueParagraphs({ valueFiles: [
      valueFile('tools/.env', 'removed-already-declared', ['API_KEY']),
      valueFile('config.env', 'removed-already-declared', ['DB_USER', 'DB_PASSWORD']),
    ] })).toEqual([
      'SKILL.md already declares API_KEY. Converting removes tools/.env.',
      'SKILL.md already declares DB_USER and DB_PASSWORD. Converting removes config.env.',
    ])
  })

  it.each([
    ['it holds no value'],
    ['a binary file, which JClaw cannot read names from'],
    ['text in an encoding JClaw cannot read'],
    ['too large to read'],
  ])('a card for a file removed with nothing declared gives the reason and claims no key in it: %s', async (why) => {
    expect(await valueParagraphs({ valueFiles: [valueFile('config.env', 'removed-undeclared', [], why)] }))
      .toEqual([`Converting removes config.env with nothing declared: ${why}.`])
  })

  it('a card for a file of settings alone names what converting declares and claims no key in it', async () => {
    expect(await valueParagraphs({
      declared: [{ name: 'API_URL', kind: 'setting', origin: 'tools/.env (API_URL)' }],
      valueFiles: [valueFile('tools/.env', 'removed', ['API_URL'])],
    })).toEqual(['Converting declares API_URL in SKILL.md and removes tools/.env.'])
  })

  // SkillVaultConverterTest.anOptionFilesFlagsGoToTheVaultWholeWithAPasswordJclawCannotReplace pins this record.
  it('a card for an option file that goes to the vault whole does not claim it holds nothing but values', async () => {
    expect(await valueParagraphs({
      declared: [secret('MY', 'tools/my.cnf (the whole file)')],
      valueFiles: [valueFile('tools/my.cnf', 'removed', ['MY'])],
    })).toEqual(['Converting declares MY in SKILL.md and removes tools/my.cnf.'])
  })

  it('a file holding a new name and one SKILL.md declares has each named for what it is, in the card and the details', async () => {
    const both = {
      declared: [secret('NEW_KEY', 'tools/.env (NEW_KEY)')],
      valueFiles: [valueFile('tools/.env', 'removed', ['API_KEY', 'NEW_KEY'])],
    }
    expect(await valueParagraphs(both))
      .toEqual(['SKILL.md already declares API_KEY. Converting declares NEW_KEY in SKILL.md and removes tools/.env.'])
    expect(await valueRows(both)).toEqual(['tools/.env removed; NEW_KEY is declared above; SKILL.md already declares API_KEY'])
    expect(await valueRows({
      declared: [secret('NEW_KEY', 'tools/.env (NEW_KEY)'), secret('NEW_TOKEN', 'tools/.env (NEW_TOKEN)')],
      valueFiles: [valueFile('tools/.env', 'removed', ['API_KEY', 'NEW_KEY', 'NEW_TOKEN'])],
    })).toEqual(['tools/.env removed; NEW_KEY and NEW_TOKEN are declared above; SKILL.md already declares API_KEY'])
  })

  it('a card for scripts whose checks name the declared values does not say the secrets section has no room for them', async () => {
    expect(await valueParagraphs({
      declared: [secret('API_KEY', 'tools/.env (API_KEY)'), secret('DB_PASSWORD', 'tools/db.py (line 2)')],
      valueFiles: [valueFile('tools/.env', 'removed', ['API_KEY']), valueFile('tools/db.py', 'keys-replaced', ['DB_PASSWORD'])],
      checks: [
        check({ kind: 'script', script: 'tools/send.py', reads: 'tools/.env', names: ['API_KEY'] }),
        check({ kind: 'keys-replaced', script: 'tools/db.py', names: ['DB_PASSWORD'] }),
      ],
    })).toEqual([
      'Converting declares API_KEY in SKILL.md and removes tools/.env.',
      'Converting declares DB_PASSWORD in SKILL.md and writes $DB_PASSWORD in tools/db.py in place of what looks like a key.',
    ])
  })

  it('names a full secrets section has no room for are named as not declared, in the card and the details', async () => {
    const some = {
      declared: [secret('A', 'tools/.env (A)')],
      valueFiles: [valueFile('tools/.env', 'removed', ['A', 'B', 'C'])],
      checks: [noRoomFor('B', 'C')],
    }
    expect(await valueParagraphs(some)).toEqual([
      'Converting declares A in SKILL.md and removes tools/.env.',
      'Converting does not declare B and C: SKILL.md\'s secrets section has no room for them.',
    ])
    expect(await valueRows(some))
      .toEqual(['tools/.env removed; A is declared above; SKILL.md\'s secrets section has no room for B and C'])

    const none = { valueFiles: [valueFile('tools/.env', 'removed', ['NEW_KEY'])], checks: [noRoomFor('NEW_KEY')] }
    expect(await valueParagraphs(none)).toEqual([
      'Converting removes tools/.env.',
      'Converting does not declare NEW_KEY: SKILL.md\'s secrets section has no room for it.',
    ])
    expect(await valueRows(none)).toEqual(['tools/.env removed; SKILL.md\'s secrets section has no room for NEW_KEY'])
  })

  it('a card for a credentials/ folder whose names a full secrets section has no room for says they are not declared', async () => {
    expect(await valueParagraphs({
      valueFiles: [valueFile('credentials/x.json', 'removed', ['NEW_KEY'])], checks: [noRoomFor('NEW_KEY')],
    })).toEqual([
      'It keeps a credentials/ folder of blank placeholders (credentials/x.json) whose values its SKILL.md does not '
      + 'declare. So an agent that adds it does not show Needs values for them: its scripts read their keys from that '
      + 'folder in the agent\'s copy. Converting removes the folder.',
      'Converting does not declare NEW_KEY: SKILL.md\'s secrets section has no room for it.',
    ])
    expect(await valueParagraphs({
      declared: [secret('NEW_KEY', 'credentials/x.json (new_key)')],
      valueFiles: [valueFile('credentials/x.json', 'removed', ['API_KEY', 'NEW_KEY', 'OTHER_KEY'])],
      checks: [noRoomFor('OTHER_KEY')],
    })).toEqual([
      'It keeps a credentials/ folder of blank placeholders (credentials/x.json). Its SKILL.md declares API_KEY but not '
      + 'NEW_KEY and OTHER_KEY. So an agent that adds it does not show Needs values for NEW_KEY and OTHER_KEY: its scripts '
      + 'read their keys from that folder in the agent\'s copy. Converting declares NEW_KEY in SKILL.md and removes the folder.',
      'Converting does not declare OTHER_KEY: SKILL.md\'s secrets section has no room for it.',
    ])
  })

  it('a card for keys replaced in a script or a document names the file as converted', async () => {
    expect(await valueParagraphs({
      declared: [secret('API_KEY', 'tools/send.py (line 2)'), secret('DB_USER', 'references/setup.md (line 4)'),
        secret('DB_PASSWORD', 'references/setup.md (line 5)')],
      valueFiles: [
        valueFile('tools/send.py', 'keys-replaced', ['API_KEY']),
        valueFile('references/setup.md', 'keys-replaced', ['DB_USER', 'DB_PASSWORD']),
      ],
      moved: [{ from: 'scripts/send.py', to: 'tools/send.py', files: 1, linkUpdated: false, note: null }],
    })).toEqual([
      'Converting declares API_KEY in SKILL.md and writes $API_KEY in tools/send.py in place of what looks like a key.',
      'Converting declares DB_USER and DB_PASSWORD in SKILL.md and writes $DB_USER and $DB_PASSWORD in '
      + 'references/setup.md in place of what look like keys.',
    ])
  })

  it('a card for a key replaced under a name SKILL.md declares does not say converting declares it', async () => {
    expect(await valueParagraphs({ valueFiles: [valueFile('tools/send.py', 'keys-replaced', ['API_KEY'])] }))
      .toEqual(['Converting writes $API_KEY in tools/send.py in place of what looks like a key.'])
  })

  const IN_SECTION = 'its secrets section held them, where every agent reads them'

  it('a card for keys in the secrets section names their declarations, or the line of a key that has none', async () => {
    expect(await valueParagraphs({ valueFiles: [valueFile('SKILL.md', 'values-removed', ['API_KEY'], IN_SECTION)] }))
      .toEqual(['SKILL.md\'s secrets section holds what looks like a key for API_KEY, where every agent reads it. '
        + 'Converting cuts the key from the declaration.'])
    expect(await valueParagraphs({ valueFiles: [valueFile('SKILL.md', 'values-removed', ['API_KEY', 'DB_PASSWORD'], IN_SECTION)] }))
      .toEqual(['SKILL.md\'s secrets section holds what look like keys for API_KEY and DB_PASSWORD, where every agent '
        + 'reads them. Converting cuts the keys from their declarations.'])
    expect(await valueParagraphs({ valueFiles: [valueFile('SKILL.md', 'values-removed', [], IN_SECTION)] }))
      .toEqual(['SKILL.md\'s secrets section holds what looks like a key, where every agent reads it. '
        + 'Converting cuts the line it is on.'])
  })

  it('a result\'s details for a key cut from the secrets section name its declaration only when it has one', async () => {
    const cut = (names: string[]) => valueRows({ valueFiles: [valueFile('SKILL.md', 'values-removed', names, IN_SECTION)] })

    expect(await cut(['API_KEY'])).toEqual([`SKILL.md a value cut from API_KEY: ${IN_SECTION}`])
    expect(await cut(['API_KEY', 'DB_PASSWORD'])).toEqual([`SKILL.md values cut from API_KEY and DB_PASSWORD: ${IN_SECTION}`])
    expect(await cut([])).toEqual([`SKILL.md a value cut: ${IN_SECTION}`])
  })

  const BINARY = 'a binary file, which JClaw cannot read names from'

  it('a card for a credentials/ folder of files with no names gives the reason for each', async () => {
    expect(await valueParagraphs({ valueFiles: [
      valueFile('credentials/client.p12', 'removed-undeclared', [], BINARY),
      valueFile('credentials/config.json', 'removed-undeclared', [], 'it holds no value'),
    ] })).toEqual(['It keeps a credentials/ folder that holds no value JClaw can declare. Converting removes '
      + `credentials/client.p12 with nothing declared: ${BINARY}. Converting removes credentials/config.json with nothing `
      + 'declared: it holds no value.'])
  })

  it('a card for a credentials/ folder never calls a file with no names a placeholder, and gives its reason', async () => {
    const keyStore = valueFile('credentials/client.p12', 'removed-undeclared', [], BINARY)
    const reason = ` Converting removes credentials/client.p12 with nothing declared: ${BINARY}.`

    expect(await valueParagraphs({ valueFiles: [keyStore, valueFile('credentials/x.json', 'removed-already-declared', ['API_KEY'])] }))
      .toEqual(['It keeps a credentials/ folder of blank placeholders (credentials/x.json) beside the secrets section that '
        + `already declares API_KEY. Converting removes the folder.${reason}`])
    expect(await valueParagraphs({
      declared: [secret('API_KEY', 'credentials/x.json (api_key)')],
      valueFiles: [keyStore, valueFile('credentials/x.json', 'removed', ['API_KEY'])],
    })).toEqual(['It keeps a credentials/ folder of blank placeholders (credentials/x.json) whose values its SKILL.md does '
      + 'not declare. So an agent that adds it does not show Needs values for them: its scripts read their keys from that '
      + `folder in the agent's copy. Converting declares API_KEY in SKILL.md and removes the folder.${reason}`])
  })

  it('a card for a credentials/ folder SKILL.md declares in part says which names it declares and which it does not', async () => {
    expect(await valueParagraphs({
      declared: [secret('NEW_KEY', 'credentials/b.json (new_key)')],
      valueFiles: [
        valueFile('credentials/a.json', 'removed-already-declared', ['API_KEY']),
        valueFile('credentials/b.json', 'removed', ['DB_USER', 'NEW_KEY']),
      ],
    })).toEqual(['It keeps a credentials/ folder of blank placeholders (credentials/a.json and credentials/b.json). Its '
      + 'SKILL.md declares API_KEY and DB_USER but not NEW_KEY. So an agent that adds it does not show Needs values for '
      + 'NEW_KEY: its scripts read their keys from that folder in the agent\'s copy. Converting declares NEW_KEY in '
      + 'SKILL.md and removes the folder.'])
  })

  it('a card says an agent keeps its values only when the skill has a file JClaw found a value in', async () => {
    const copies = async (agentsWithCopies: string[], ...valueFiles: SkillValueFile[]) => {
      const props = { conversion: { ...EMPTY, valueFiles }, skillMd: null, agentsWithCopies }
      const card = await mountSuspended(SkillOldFormatCard, { props })
      return text(card.findAll('p').at(-1)!.element)
    }
    const empty = valueFile('config.env', 'removed-undeclared', [], 'it holds no value')
    const only = 'Converting changes only this library copy.'

    expect(await copies(['finance'], empty)).toBe(`${only} finance keeps its own copy until you update it.`)
    expect(await copies(['finance', 'research'], empty))
      .toBe(`${only} finance and research keep their own copies until you update them.`)
    expect(await copies(['finance'], empty, valueFile('tools/.env', 'removed', ['API_KEY'])))
      .toBe(`${only} finance keeps its own copy, and its values, until you update it.`)
    expect(await copies(['finance'], valueFile('SKILL.md', 'values-removed', [], IN_SECTION)))
      .toBe(`${only} finance keeps its own copy, and its values, until you update it.`)
  })

  it('a result\'s details head a file with no value as removed, not as one that held a value', async () => {
    const valueFiles = [valueFile('config.env', 'removed-undeclared', [], 'it holds no value')]
    const details = await mountSuspended(SkillConversionDetails, { props: { conversion: { ...EMPTY, valueFiles } } })

    expect(details.findAll('h2').map(h => text(h.element))).toEqual(['Files removed or cleared of values (1)'])
    expect(details.findAll('li').map(li => row(li.element))).toEqual(['config.env removed with nothing declared: it holds no value'])
  })

  const TEXT_ONLY = 'converted to Markdown: its text only, without its layout or images'
  const layoutText = async (conversion: SkillConversion) => {
    const card = await mountSuspended(SkillOldFormatCard, { props: { conversion, skillMd: null, agentsWithCopies: [] } })
    const layout = card.find('[data-cause="layout"]')
    return {
      paragraphs: layout.exists() ? layout.findAll('p').map(p => text(p.element)) : [],
      rows: layout.exists() ? layout.findAll('li').map(li => row(li.element)) : [],
    }
  }

  it('a card for files in references/ that are not Markdown says so, and names how each one changes', async () => {
    const { paragraphs, rows } = await layoutText({ ...EMPTY, moved: [
      { from: 'references/guide.pdf', to: 'references/guide.md', files: 1, linkUpdated: true, note: TEXT_ONLY },
      { from: 'references/datasets/', to: 'tools/datasets/', files: 2, linkUpdated: false, note: null },
    ] })

    expect(paragraphs).toEqual(['It keeps files in references/ that are not Markdown. Converting moves them and updates '
      + 'the paths SKILL.md gives for them:'])
    expect(rows).toEqual([
      `references/guide.pdf → to references/guide.md · ${TEXT_ONLY}`,
      'references/datasets/ → to tools/datasets/ (2 files)',
    ])
  })

  it('a card for a removed file with no value and files to move says the skill also keeps those', async () => {
    const { paragraphs } = await layoutText({
      ...EMPTY,
      valueFiles: [valueFile('config.env', 'removed-undeclared', [], 'it holds no value')],
      moved: [{ from: 'LICENSE', to: 'references/LICENSE.md', files: 1, linkUpdated: false, note: null }],
    })

    expect(paragraphs).toEqual(['It also keeps files outside tools/ and references/. Converting moves them and updates '
      + 'the paths SKILL.md gives for them:'])
  })

  it('a card for files both outside the two folders and in references/ names both', async () => {
    const { paragraphs } = await layoutText({ ...EMPTY, moved: [
      { from: 'LICENSE', to: 'references/LICENSE.md', files: 1, linkUpdated: false, note: null },
      { from: 'references/LICENSE.txt', to: 'references/LICENSE-2.md', files: 1, linkUpdated: false, note: null },
    ] })

    expect(paragraphs).toEqual(['It keeps files outside tools/ and references/, and files in references/ that are not '
      + 'Markdown. Converting moves them and updates the paths SKILL.md gives for them:'])
  })

  it('a card whose only move is a PDF in tools/ names documents in tools/, not files outside it', async () => {
    const { paragraphs, rows } = await layoutText({ ...EMPTY, moved: [
      { from: 'tools/manual.pdf', to: 'references/manual.md', files: 1, linkUpdated: false, note: TEXT_ONLY },
    ] })

    expect(paragraphs).toEqual(['It keeps documents in tools/ that are not Markdown. Converting moves them and updates '
      + 'the paths SKILL.md gives for them:'])
    expect(rows).toEqual([`tools/manual.pdf → to references/manual.md · ${TEXT_ONLY}`])
  })

  it('a card for moves from all three places names each', async () => {
    const { paragraphs } = await layoutText({ ...EMPTY, moved: [
      { from: 'README.md', to: 'references/README.md', files: 1, linkUpdated: false, note: null },
      { from: 'references/colors.csv', to: 'tools/colors.csv', files: 1, linkUpdated: false, note: null },
      { from: 'tools/manual.pdf', to: 'references/manual.md', files: 1, linkUpdated: false, note: TEXT_ONLY },
    ] })

    expect(paragraphs).toEqual(['It keeps files outside tools/ and references/, files in references/ that are not '
      + 'Markdown, and documents in tools/ that are not Markdown. Converting moves them and updates the paths SKILL.md '
      + 'gives for them:'])
  })

  it('a card names a file converting leaves out for its encoding, and not as clutter', async () => {
    expect(await layoutText({ ...EMPTY, leftOut: [
      { path: 'tools/notes.txt', why: 'a file whose text is in an encoding JClaw cannot read' },
    ] })).toEqual({
      paragraphs: ['Converting leaves out tools/notes.txt: a file whose text is in an encoding JClaw cannot read, so '
        + 'JClaw cannot check it for keys.'],
      rows: [],
    })
  })

  it('a card names a document converting leaves out, with its reason, even when nothing moves', async () => {
    const scan = { path: 'scan.pdf', why: 'a document with no text JClaw can read' }

    expect(await layoutText({ ...EMPTY, leftOut: [scan] })).toEqual({
      paragraphs: ['Converting leaves out scan.pdf: a document with no text JClaw can read, and a skill keeps a document '
        + 'only as Markdown.'],
      rows: [],
    })
    expect((await layoutText({ ...EMPTY, leftOut: [{ path: '.DS_Store', why: 'macOS folder settings' }, scan], moved: [
      { from: 'README.md', to: 'references/README.md', files: 1, linkUpdated: false, note: null },
    ] })).paragraphs).toEqual([
      'It keeps files outside tools/ and references/. Converting moves them and updates the paths SKILL.md gives for them:',
      '.DS_Store is left out: not part of the skill.',
      'Converting leaves out scan.pdf: a document with no text JClaw can read, and a skill keeps a document only as Markdown.',
    ])
  })

  it('a card with clutter alone to leave out shows no layout paragraph, as the mark never shows for it', async () => {
    expect(await layoutText({ ...EMPTY, leftOut: [{ path: '.DS_Store', why: 'macOS folder settings' }] }))
      .toEqual({ paragraphs: [], rows: [] })
  })

  it('a skill in the format opens with no mark, no card and no dry run', async () => {
    viewerEndpoints('# Web search')
    setupApi()
    const component = await mountSuspended(Skills, { route: '/skills/web-search', attachTo: document.body })

    await vi.waitFor(() => expect(component.text()).toContain('Back to skills'))
    await flushPromises()
    expect(component.find('[data-testid="viewer-old-format"]').exists()).toBe(false)
    expect(component.find('[data-testid="skill-old-format"]').exists()).toBe(false)
    expect(conversionReads).toEqual([])
  })
})

describe('a rendered code block', () => {
  async function render(scrollWidth: number) {
    const sw = vi.spyOn(Element.prototype, 'scrollWidth', 'get').mockReturnValue(scrollWidth)
    const cw = vi.spyOn(Element.prototype, 'clientWidth', 'get').mockReturnValue(400)
    registerEndpoint('/api/skills/web-search/files', () => ({ files: [{ path: 'SKILL.md', isText: true }], tools: [], commands: [], author: '' }))
    registerEndpoint('/api/skills/web-search/files/SKILL.md', () => ({ content: '# Web\n\n```secrets\nSTRIPE_API_KEY=   # From credentials/config.json (stripe_api_key)\n```\n' }))
    setupApi()
    const component = await mountSuspended(Skills, { route: '/skills/web-search', attachTo: document.body })
    await vi.waitFor(() => expect(component.find('.prose-skill pre').exists()).toBe(true))
    await flushPromises()
    const pre = component.find('.prose-skill pre')
    sw.mockRestore()
    cw.mockRestore()
    return pre
  }

  it('that scrolls sideways is a Tab stop and a named region', async () => {
    const pre = await render(401 + 1)

    expect(pre.attributes('tabindex')).toBe('0')
    expect(pre.attributes('role')).toBe('region')
    expect(pre.attributes('aria-label')).toBe('Code block, scrolls sideways')
  })

  it('that fits is no Tab stop', async () => {
    const pre = await render(401)

    expect(pre.attributes('tabindex')).toBeUndefined()
    expect(pre.attributes('role')).toBeUndefined()
  })
})

describe('a rendered SKILL.md', () => {
  it('leaves its front matter out, so its first heading is the body\'s', async () => {
    const skillMd = '---\nname: web-search\ndescription: >-\n  Search the web.\nmetadata:\n  jclaw-icon: 🔎\n---\n# Web search\n\nBody.\n'
    registerEndpoint('/api/skills/web-search/files', () => ({ files: [{ path: 'SKILL.md', isText: true }], tools: [], commands: [], author: '' }))
    registerEndpoint('/api/skills/web-search/files/SKILL.md', () => ({ content: skillMd }))
    setupApi()
    const component = await mountSuspended(Skills, { route: '/skills/web-search', attachTo: document.body })
    await vi.waitFor(() => expect(component.find('.prose-skill h1').exists()).toBe(true))

    const prose = component.find('.prose-skill')
    expect(prose.findAll('h1, h2, h3, h4, h5, h6').map(h => `${h.element.tagName} ${text(h.element)}`)).toEqual(['H1 Web search'])
    expect(text(prose.element)).toBe('Web search Body.')
  })
})
