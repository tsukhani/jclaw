import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { enableAutoUnmount, flushPromises } from '@vue/test-utils'
import type { VueWrapper } from '@vue/test-utils'
import { createFetchError } from 'ofetch'
import { defineComponent, h } from 'vue'
import type { H3Event } from 'h3'
import { clearNuxtData } from '#app'
import McpServers from '~/pages/mcp-servers.vue'
import ConfirmDialog from '~/components/ConfirmDialog.vue'

// A page left mounted keeps its status watcher polling into later tests, so a fake clock one of them installs takes
// that page's next sleep as a timer of its own (JF-1301).
enableAutoUnmount(afterEach)

/**
 * The MCP Servers page: listing, the two transports' distinct payload shapes, and the
 * row actions.
 *
 * <p>The payload assertions are the point of most of these. A STDIO server and an HTTP
 * server are edited through the same form but must reach the API as different documents —
 * command/args/env versus url/headers — and the form carries fields for both at once, so
 * "which half was sent" is a real branch rather than a rendering detail.
 */

// A $fetch call whose `<method> <url>` is in `fail` gets no response (null) or the given status and body once `gate`
// resolves, so two such calls reject in the same tick; `sent` keeps each one's key, in order.
const network = vi.hoisted(() => ({
  gate: Promise.resolve(),
  fail: new Map<string, { status: number, data: unknown } | null>(),
  sent: [] as string[],
}))
mockNuxtImport('$fetch', () => (url: string, opts?: { method?: string }) => {
  const key = `${opts?.method ?? 'GET'} ${url}`
  if (network.fail.has(key)) {
    network.sent.push(key)
    const reply = network.fail.get(key)
    const ctx = reply
      ? { request: url, options: opts, response: { status: reply.status, statusText: '', _data: reply.data } }
      : { request: url, options: opts, error: new TypeError('fetch failed') }
    return network.gate.then(() => Promise.reject(createFetchError(ctx as never)))
  }
  return (globalThis.$fetch as unknown as (u: string, o?: { method?: string }) => Promise<unknown>)(url, opts)
})

function server(over: Partial<Record<string, unknown>> = {}) {
  return {
    id: 1,
    name: 'github',
    enabled: true,
    transport: 'STDIO',
    command: 'npx',
    args: ['-y', '@modelcontextprotocol/server-github'],
    env: { GITHUB_TOKEN: 'abc' },
    url: null,
    headers: {},
    status: 'CONNECTED',
    lastError: null,
    lastConnectedAt: null,
    lastDisconnectedAt: null,
    toolCount: 2,
    createdAt: null,
    updatedAt: null,
    duplicateOf: null,
    protocol: 'AUTOMATIC',
    protocolVersion: null,
    protocolGeneration: null,
    protocolSwitchedAt: null,
    protocolSwitchReason: null,
    ...over,
  }
}

/** The single-server read, the only one that carries the tools (JF-137). */
const TOOLS = [
  { name: 'create_issue', description: 'Open an issue' },
  { name: 'list_repos', description: 'List repositories' },
]

/** Mounted alongside ConfirmDialog so confirm() actually resolves — useConfirm holds
 *  module-singleton state and ConfirmDialog is what renders it. */
const Harness = defineComponent({
  setup() {
    return () => h('div', [h(McpServers), h(ConfirmDialog)])
  },
})

let posted: Record<string, unknown> | null = null
let putBody: Record<string, unknown> | null = null
let deleted = false
let testedId: number | null = null
let detailReads = 0
let detailFails = false
let testReply: Record<string, unknown> | null = null
let configEntries: { key: string, value: string }[] = []
let postedConfig: Record<string, unknown>[] = []

function setupApi(rows: unknown[]) {
  posted = null
  putBody = null
  deleted = false
  testedId = null
  detailReads = 0
  detailFails = false
  testReply = null
  configEntries = []
  postedConfig = []
  registerEndpoint('/api/providers', () => [])
  registerEndpoint('/api/config', { method: 'GET', handler: () => ({ entries: configEntries }) })
  registerEndpoint('/api/config', {
    method: 'POST',
    handler: async (event) => {
      const { readBody } = await import('h3')
      postedConfig.push(await readBody(event) as Record<string, unknown>)
      return { ok: true }
    },
  })
  registerEndpoint('/api/mcp-servers', {
    handler: async (event) => {
      if (event.method === 'POST') {
        const { readBody } = await import('h3')
        posted = await readBody(event) as Record<string, unknown>
        return { id: 99 }
      }
      return rows
    },
  })
  registerEndpoint('/api/mcp-servers/1', {
    handler: async (event) => {
      if (event.method === 'DELETE') {
        deleted = true
        return { ok: true }
      }
      if (event.method === 'GET') {
        detailReads++
        if (detailFails) {
          const { setResponseStatus } = await import('h3')
          // A 404, as for a server deleted since the list loaded: $fetch retries a 5xx GET once.
          setResponseStatus(event, 404)
          return { error: 'not_found', message: 'MCP server 1 was not found' }
        }
        return { ...server(), tools: TOOLS }
      }
      const { readBody } = await import('h3')
      putBody = await readBody(event) as Record<string, unknown>
      return { ok: true }
    },
  })
  registerEndpoint('/api/mcp-servers/1/test', () => {
    testedId = 1
    if (testReply) return testReply
    return { success: true, toolCount: 2, message: 'Connected over MCP v1. 2 tool(s) advertised. The server offers MCP v2.', toolNames: ['create_issue', 'list_repos'], protocolVersion: '2025-06-18', offersModern: true }
  })
}

async function clickLabel(c: VueWrapper, label: string) {
  const btn = c.findAll('button').find(b => b.attributes('aria-label') === label)
  expect(btn, `no button labelled "${label}"`).toBeTruthy()
  await btn!.trigger('click')
  await flushPromises()
}

async function clickText(c: VueWrapper, text: string) {
  const btn = c.findAll('button').find(b => b.text().trim() === text)
  expect(btn, `no button reading "${text}"`).toBeTruthy()
  await btn!.trigger('click')
  await flushPromises()
}

describe('MCP Servers page', () => {
  beforeEach(() => clearNuxtData())
  afterEach(() => {
    document.body.querySelectorAll('[role="dialog"]').forEach(el => el.remove())
  })

  it('tells the operator how to start when nothing is configured', async () => {
    setupApi([])
    const c = await mountSuspended(McpServers)
    await flushPromises()
    expect(c.text()).toContain('No MCP servers configured')
  })

  it('lists a configured server with its transport and advertised tool count', async () => {
    setupApi([server()])
    const c = await mountSuspended(McpServers)
    await flushPromises()
    expect(c.text()).toContain('github')
    expect(c.text()).toContain('STDIO')
    // The tool list itself stays collapsed until asked for.
    expect(c.text()).not.toContain('create_issue')
  })

  it('reads a server\'s tools from its own route only when its tool list is expanded', async () => {
    setupApi([server()])
    const c = await mountSuspended(McpServers)
    await flushPromises()
    expect(detailReads).toBe(0)

    await clickLabel(c, 'Show 2 tools for github')
    expect(detailReads).toBe(1)
    expect(c.text()).toContain('create_issue')
    expect(c.text()).toContain('Open an issue')
    expect(c.text()).toContain('list_repos')

    await clickLabel(c, 'Hide 2 tools for github')
    expect(c.text()).not.toContain('create_issue')
    expect(detailReads).toBe(1)

    // Each expand reads afresh: the server may have reconnected with other tools since.
    await clickLabel(c, 'Show 2 tools for github')
    expect(detailReads).toBe(2)
    expect(c.text()).toContain('create_issue')
  })

  it('says it is loading while the read is pending, then shows the tools', async () => {
    setupApi([server()])
    let release!: () => void
    const held = new Promise<void>((resolve) => {
      release = resolve
    })
    registerEndpoint('/api/mcp-servers/1', async () => {
      await held
      return { ...server(), tools: TOOLS }
    })
    const c = await mountSuspended(McpServers)
    await flushPromises()

    await clickLabel(c, 'Show 2 tools for github')
    const loading = c.find('[data-testid="mcp-tools-loading"]')
    expect(loading.attributes('role')).toBe('status')
    expect(loading.text()).toBe('Loading tools…')

    release()
    await vi.waitFor(() => expect(c.text()).toContain('create_issue'))
    expect(c.find('[data-testid="mcp-tools-loading"]').exists()).toBe(false)
  })

  it('never lets a slow read for one server fill the list of the next one opened', async () => {
    setupApi([server(), server({ id: 2, name: 'gitlab', toolCount: 1 })])
    let release!: () => void
    const held = new Promise<void>((resolve) => {
      release = resolve
    })
    let slowAnswered = false
    registerEndpoint('/api/mcp-servers/1', async () => {
      await held
      slowAnswered = true
      return { ...server(), tools: TOOLS }
    })
    registerEndpoint('/api/mcp-servers/2', () => ({
      ...server({ id: 2, name: 'gitlab', toolCount: 1 }),
      tools: [{ name: 'merge_request', description: 'Open a merge request' }],
    }))
    const c = await mountSuspended(McpServers)
    await flushPromises()

    await clickLabel(c, 'Show 2 tools for github')
    await clickLabel(c, 'Show 1 tools for gitlab')
    await vi.waitFor(() => expect(c.text()).toContain('merge_request'))

    release()
    await vi.waitFor(() => expect(slowAnswered).toBe(true))
    // Let the slow response reach the page before asserting it was ignored.
    await new Promise(resolve => setTimeout(resolve, 50))
    await flushPromises()
    expect(c.text()).toContain('merge_request')
    expect(c.text()).not.toContain('create_issue')
  })

  it('says so when the opened server advertises no tools any more', async () => {
    setupApi([server()])
    registerEndpoint('/api/mcp-servers/1', () => ({ ...server(), toolCount: 0, tools: [] }))
    const c = await mountSuspended(McpServers)
    await flushPromises()

    await clickLabel(c, 'Show 2 tools for github')
    expect(c.find('[data-testid="mcp-tools-none"]').text()).toBe('The server advertises no tools right now.')
  })

  it('shows why a server\'s tools could not be read, inside the expanded row', async () => {
    setupApi([server()])
    detailFails = true
    const c = await mountSuspended(McpServers)
    await flushPromises()

    await clickLabel(c, 'Show 2 tools for github')
    await vi.waitFor(() => expect(c.find('[data-testid="api-error"]').exists()).toBe(true))
    expect(detailReads).toBe(1)
    expect(c.find('[data-testid="api-error"]').text()).toBe('MCP server 1 was not found')
    expect(c.find('[data-testid="mcp-tools-loading"]').exists()).toBe(false)
    expect(c.text()).not.toContain('create_issue')
  })

  it('opens an add form that defaults to the STDIO transport', async () => {
    setupApi([])
    const c = await mountSuspended(McpServers)
    await flushPromises()

    await clickText(c, 'Add server')
    expect(c.text()).toContain('New MCP server')
    // STDIO is the default, so the command field is the one on offer.
    expect(c.find('input[placeholder="npx"]').exists()).toBe(true)
  })

  it('sends a STDIO server as command, newline-split args and non-blank env only', async () => {
    setupApi([])
    const c = await mountSuspended(McpServers)
    await flushPromises()
    await clickText(c, 'Add server')

    await c.find('input[placeholder="github"]').setValue('gh')
    await c.find('input[placeholder="npx"]').setValue('  npx  ')
    await c.find('textarea').setValue('-y\n\n  @scope/server  \n')
    await c.find('input[aria-label="Environment variable name"]').setValue(' TOKEN ')
    await c.find('input[aria-label="Environment variable value"]').setValue('secret')
    await c.find('form').trigger('submit')
    await vi.waitFor(() => expect(posted).toBeTruthy())

    expect(posted!.name).toBe('gh')
    expect(posted!.transport).toBe('STDIO')
    expect(posted!.command).toBe('npx')
    // Blank lines are dropped and each arg is trimmed — a stray newline must not become
    // an empty argv entry, which the subprocess would receive as a real argument.
    expect(posted!.args).toEqual(['-y', '@scope/server'])
    expect(posted!.env).toEqual({ TOKEN: 'secret' })
    // The HTTP half of the form is not sent for a STDIO server.
    expect(posted).not.toHaveProperty('url')
    expect(posted).not.toHaveProperty('headers')
  })

  it('sends an HTTP server as url and headers, with no command or args', async () => {
    setupApi([])
    const c = await mountSuspended(McpServers)
    await flushPromises()
    await clickText(c, 'Add server')

    await c.find('input[placeholder="github"]').setValue('remote')
    // Transport is a radio pair, and picking HTTP swaps the whole lower half of the form.
    await c.find('input[type="radio"][value="HTTP"]').setValue()
    await flushPromises()

    await c.find('input[placeholder="https://mcp.example.com/v1/mcp"]').setValue(' https://x.test/mcp ')
    await c.find('input[aria-label="Header name"]').setValue('Authorization')
    await c.find('input[aria-label="Header value"]').setValue('Bearer t')
    await c.find('form').trigger('submit')
    await vi.waitFor(() => expect(posted).toBeTruthy())

    expect(posted!.transport).toBe('HTTP')
    expect(posted!.url).toBe('https://x.test/mcp')
    expect(posted!.headers).toEqual({ Authorization: 'Bearer t' })
    expect(posted).not.toHaveProperty('command')
    expect(posted).not.toHaveProperty('args')
  })

  it('populates the edit form from the stored server, one arg per line', async () => {
    setupApi([server()])
    const c = await mountSuspended(McpServers)
    await flushPromises()

    await clickText(c, 'Edit')
    // The inline edit row identifies its fields by id rather than placeholder.
    expect((c.find('#edit-1-name').element as HTMLInputElement).value).toBe('github')
    expect((c.find('#edit-1-command').element as HTMLInputElement).value).toBe('npx')
    expect((c.find('#edit-1-args').element as HTMLTextAreaElement).value)
      .toBe('-y\n@modelcontextprotocol/server-github')
    expect((c.find('input[aria-label="Environment variable name"]').element as HTMLInputElement).value)
      .toBe('GITHUB_TOKEN')
  })

  it('shows a saved secret as dots and sends its mask back untouched, which keeps it (JCLAW-1331)', async () => {
    setupApi([server({ env: { GITHUB_TOKEN: '****', NODE_ENV: 'production' } })])
    const c = await mountSuspended(McpServers)
    await flushPromises()
    await clickText(c, 'Edit')

    expect(c.find('form').html()).not.toContain('****')
    const values = c.findAll('input[aria-label="Environment variable value"]')
    expect(values.map(v => (v.element as HTMLInputElement).value)).toEqual(['production'])

    await c.find('form').trigger('submit')
    await vi.waitFor(() => expect(putBody).toBeTruthy())
    expect(putBody!.env).toEqual({ GITHUB_TOKEN: '****', NODE_ENV: 'production' })
  })

  it('sends a changed secret as typed, and asks for a value once a saved one is renamed', async () => {
    setupApi([server({ transport: 'HTTP', command: null, args: [], env: {}, url: 'https://x.test/mcp',
      headers: { 'Authorization': '****', 'X-Tier': '****' } })])
    const c = await mountSuspended(McpServers)
    await flushPromises()
    await clickText(c, 'Edit')

    expect(c.findAll('input[aria-label="Header value"]')).toHaveLength(0)
    await clickLabel(c, 'Edit Header value')
    await c.find('input[aria-label="Header value"]').setValue('Bearer new')
    const names = c.findAll('input[aria-label="Header name"]')
    await names[1]!.setValue('X-Plan')
    expect(c.findAll('input[aria-label="Header value"]')).toHaveLength(2)

    await c.find('form').trigger('submit')
    await vi.waitFor(() => expect(putBody).toBeTruthy())
    // The server merges headers by key, so the old name goes as null or it would stay beside the new one.
    expect(putBody!.headers).toEqual({ 'Authorization': 'Bearer new', 'X-Plan': '', 'X-Tier': null })
  })

  it('sends a removed env variable as null and keeps the others as they were', async () => {
    setupApi([server({ env: { GITHUB_TOKEN: '****', NODE_ENV: 'production' } })])
    const c = await mountSuspended(McpServers)
    await flushPromises()
    await clickText(c, 'Edit')

    await c.findAll('button[aria-label="Remove env var"]')[1]!.trigger('click')
    await c.find('form').trigger('submit')
    await vi.waitFor(() => expect(putBody).toBeTruthy())
    expect(putBody!.env).toEqual({ GITHUB_TOKEN: '****', NODE_ENV: null })
  })

  it('sends every saved env variable as null once all of them are removed', async () => {
    setupApi([server({ env: { GITHUB_TOKEN: '****', NODE_ENV: 'production' } })])
    const c = await mountSuspended(McpServers)
    await flushPromises()
    await clickText(c, 'Edit')

    await c.findAll('button[aria-label="Remove env var"]')[1]!.trigger('click')
    await c.findAll('button[aria-label="Remove env var"]')[0]!.trigger('click')
    await c.find('form').trigger('submit')
    await vi.waitFor(() => expect(putBody).toBeTruthy())
    expect(putBody!.env).toEqual({ GITHUB_TOKEN: null, NODE_ENV: null })
  })

  it('offers view tools on every channel only when the add form\'s box is ticked', async () => {
    setupApi([])
    const c = await mountSuspended(McpServers)
    await flushPromises()
    await clickText(c, 'Add server')

    const box = c.find('input[data-testid="mcp-view-tools-everywhere"]')
    expect(box.element.closest('label')!.textContent!.trim()).toBe('Offer view tools on every channel')
    expect((box.element as HTMLInputElement).checked).toBe(false)
    await c.find('input[placeholder="github"]').setValue('n8n')
    await c.find('input[placeholder="npx"]').setValue('npx')
    await c.find('form').trigger('submit')
    await vi.waitFor(() => expect(posted).toBeTruthy())
    expect(posted!.offerViewToolsEverywhere).toBe(false)

    posted = null
    await clickText(c, 'Add server')
    await c.find('input[placeholder="github"]').setValue('n8n')
    await c.find('input[placeholder="npx"]').setValue('npx')
    await c.find('input[data-testid="mcp-view-tools-everywhere"]').setValue(true)
    await c.find('form').trigger('submit')
    await vi.waitFor(() => expect(posted).toBeTruthy())
    expect(posted!.offerViewToolsEverywhere).toBe(true)
  })

  it('shows a server\'s stored view-tools setting in its edit form and sends it changed', async () => {
    setupApi([server({ offerViewToolsEverywhere: true })])
    const c = await mountSuspended(McpServers)
    await flushPromises()
    await clickText(c, 'Edit')

    const box = c.find('#edit-1-view-tools')
    expect((box.element as HTMLInputElement).checked).toBe(true)
    await box.setValue(false)
    await c.find('form').trigger('submit')
    await vi.waitFor(() => expect(putBody).toBeTruthy())
    expect(putBody!.offerViewToolsEverywhere).toBe(false)
  })

  it('sends a new STDIO server fenced, with no files to read, unless the operator says otherwise (JF-396)', async () => {
    setupApi([])
    const c = await mountSuspended(McpServers)
    await flushPromises()
    await clickText(c, 'Add server')

    const unfenced = c.find('input[data-testid="mcp-run-unfenced"]')
    expect(unfenced.element.closest('label')!.textContent!.trim())
      .toBe('Run without the fence, for a program that cannot run in a sandbox, such as Chrome')
    expect((unfenced.element as HTMLInputElement).checked).toBe(false)
    await c.find('input[placeholder="github"]').setValue('chrome-devtools')
    await c.find('input[placeholder="npx"]').setValue('npx')
    await c.find('form').trigger('submit')
    await vi.waitFor(() => expect(posted).toBeTruthy())
    expect(posted!.runUnfenced).toBe(false)
    expect(posted!.fenceReadable).toEqual([])

    posted = null
    await clickText(c, 'Add server')
    await c.find('input[placeholder="github"]').setValue('workspace')
    await c.find('input[placeholder="npx"]').setValue('uvx')
    await c.find('textarea[data-testid="mcp-fence-readable"]').setValue('/srv/jclaw/certs/google.json\n\n  /srv/jclaw/data/x.json  ')
    await c.find('input[data-testid="mcp-run-unfenced"]').setValue(true)
    await c.find('form').trigger('submit')
    await vi.waitFor(() => expect(posted).toBeTruthy())
    expect(posted!.runUnfenced).toBe(true)
    expect(posted!.fenceReadable).toEqual(['/srv/jclaw/certs/google.json', '/srv/jclaw/data/x.json'])
  })

  it('shows a server\'s stored fence settings in its edit form and sends them changed (JF-396)', async () => {
    setupApi([server({ runUnfenced: true, fenceReadable: ['/srv/jclaw/certs/google.json'] })])
    const c = await mountSuspended(McpServers)
    await flushPromises()
    await clickText(c, 'Edit')

    const box = c.find('#edit-1-run-unfenced')
    const list = c.find('#edit-1-fence-readable')
    expect((box.element as HTMLInputElement).checked).toBe(true)
    expect((list.element as HTMLTextAreaElement).value).toBe('/srv/jclaw/certs/google.json')
    await box.setValue(false)
    await list.setValue('')
    await c.find('form').trigger('submit')
    await vi.waitFor(() => expect(putBody).toBeTruthy())
    expect(putBody!.runUnfenced).toBe(false)
    expect(putBody!.fenceReadable).toEqual([])
  })

  it('sends a new STDIO server that may not open apps unless the operator switches it on, beside Run without the fence (JF-718)', async () => {
    setupApi([])
    const c = await mountSuspended(McpServers)
    await flushPromises()
    await clickText(c, 'Add server')

    const opens = c.find('input[data-testid="mcp-may-open-apps"]')
    const label = opens.element.closest('label')!
    expect(label.textContent!.trim()).toBe('May open apps, files and links on a Mac, such as an app it starts or a sign-in page')
    expect(label.nextElementSibling!.querySelector('[data-testid="mcp-run-unfenced"]')).not.toBeNull()
    expect((opens.element as HTMLInputElement).checked).toBe(false)
    await c.find('input[placeholder="github"]').setValue('searxng')
    await c.find('input[placeholder="npx"]').setValue('npx')
    await c.find('form').trigger('submit')
    await vi.waitFor(() => expect(posted).toBeTruthy())
    expect(posted!.mayOpenApps).toBe(false)

    posted = null
    await clickText(c, 'Add server')
    await c.find('input[placeholder="github"]').setValue('peekaboo')
    await c.find('input[placeholder="npx"]').setValue('npx')
    await c.find('input[data-testid="mcp-may-open-apps"]').setValue(true)
    await c.find('form').trigger('submit')
    await vi.waitFor(() => expect(posted).toBeTruthy())
    expect(posted!.mayOpenApps).toBe(true)
    expect(posted!.runUnfenced).toBe(false)
  })

  it('shows a server\'s stored may-open-apps switch in its edit form, beside Run without the fence, and sends it changed (JF-718)', async () => {
    setupApi([server({ mayOpenApps: true })])
    const c = await mountSuspended(McpServers)
    await flushPromises()
    await clickText(c, 'Edit')

    const box = c.find('#edit-1-may-open-apps')
    const label = box.element.closest('label')!
    expect(label.textContent!.trim()).toBe('May open apps, files and links on a Mac, such as an app it starts or a sign-in page')
    expect(label.nextElementSibling!.querySelector('#edit-1-run-unfenced')).not.toBeNull()
    expect((box.element as HTMLInputElement).checked).toBe(true)
    await box.setValue(false)
    await c.find('form').trigger('submit')
    await vi.waitFor(() => expect(putBody).toBeTruthy())
    expect(putBody!.mayOpenApps).toBe(false)
  })

  it('flips a server\'s enabled flag without sending the rest of the form', async () => {
    setupApi([server()])
    const c = await mountSuspended(McpServers)
    await flushPromises()

    expect(c.find('button[role="switch"][aria-label="github server"]').attributes('aria-checked')).toBe('true')
    await clickLabel(c, 'github server')
    await vi.waitFor(() => expect(putBody).toBeTruthy())
    expect(putBody!.enabled).toBe(false)
    // The row toggle is a partial update — sending the whole server would let a stale
    // row overwrite fields the operator never touched.
    expect(putBody).not.toHaveProperty('command')
  })

  it('reports a connection test against the row it was run for', async () => {
    setupApi([server()])
    const c = await mountSuspended(McpServers)
    await flushPromises()

    await clickLabel(c, 'Test connection to github')
    expect(testedId).toBe(1)
    expect(c.text()).toContain('Connected')
  })

  it('shows the protocol generation each server last connected with in its own column, and its revision on hover (JCLAW-1443)', async () => {
    setupApi([
      server({ protocolVersion: '2026-07-28', protocolGeneration: 2 }),
      server({ id: 2, name: 'older', protocolVersion: '2025-06-18', protocolGeneration: 1 }),
      server({ id: 3, name: 'fresh' }),
    ])
    const c = await mountSuspended(McpServers)
    await flushPromises()

    const headers = c.findAll('thead th').map(th => th.text())
    const column = headers.indexOf('Version')
    expect(column).toBe(headers.indexOf('Status') + 1)
    const cells = c.findAll('tbody > tr').map(tr => tr.findAll('td')[column]!)
    expect(cells.map(td => td.text())).toEqual(['v2', 'v1', '—'])

    const [v2, v1] = c.findAll('[data-testid="mcp-protocol-version"]')
    expect(v2!.attributes('title')).toContain('2026-07-28')
    expect(v1!.attributes('title')).toContain('2025-06-18')
    expect(v2!.classes()).not.toEqual(v1!.classes())
  })

  it('edits the protocol setting beside the version JClaw last connected with', async () => {
    setupApi([server({ protocolVersion: '2026-07-28', protocolGeneration: 2 })])
    const c = await mountSuspended(McpServers)
    await flushPromises()
    await clickText(c, 'Edit')

    const select = c.find('#edit-1-protocol')
    expect((select.element as HTMLSelectElement).value).toBe('AUTOMATIC')
    expect(c.find('[data-testid="mcp-protocol-last-version"]').text()).toBe('Last connected with MCP v2')
    expect(c.find('[data-testid="mcp-protocol-switched"]').exists()).toBe(false)

    await select.setValue('HANDSHAKE')
    await c.find('form').trigger('submit')
    await vi.waitFor(() => expect(putBody).toBeTruthy())
    expect(putBody!.protocol).toBe('HANDSHAKE')
  })

  it('says when and why JClaw switched a server to Handshake', async () => {
    setupApi([server({ protocol: 'HANDSHAKE', protocolVersion: '2025-06-18', protocolGeneration: 1,
      protocolSwitchedAt: '2026-10-11T08:00:00Z', protocolSwitchReason: 'the first tools/list over MCP v2 failed' })])
    const c = await mountSuspended(McpServers)
    await flushPromises()
    await clickText(c, 'Edit')

    expect((c.find('#edit-1-protocol').element as HTMLSelectElement).value).toBe('HANDSHAKE')
    const note = c.find('[data-testid="mcp-protocol-switched"]')
    expect(note.text()).toContain('JClaw switched this server to Handshake')
    expect(note.text()).toContain('the first tools/list over MCP v2 failed')
  })

  it('reports the protocol a connection test found', async () => {
    setupApi([server()])
    const c = await mountSuspended(McpServers)
    await flushPromises()

    await clickLabel(c, 'Test connection to github')
    expect(c.text()).toContain('Connected over MCP v1')
    expect(c.text()).toContain('The server offers MCP v2.')
  })

  it('shows the reconnect limit at its default of 20 while it is unset, and saves a new one (JF-1063)', async () => {
    setupApi([server()])
    const c = await mountSuspended(McpServers)
    await flushPromises()

    const row = c.get('[data-testid="mcp-server-defaults"] [data-testid="config-field-mcp.stopAfterFailedConnects"]')
    expect(row.find('span.flex-1').text()).toBe('20')
    await row.find('button[title="Edit"]').trigger('click')
    await flushPromises()
    await row.find('input').setValue('5')
    await row.find('button[title="Save"]').trigger('click')
    await flushPromises()

    expect(postedConfig).toEqual([{ key: 'mcp.stopAfterFailedConnects', value: '5' }])
  })

  it('shows the reconnect limit the operator set', async () => {
    setupApi([server()])
    configEntries = [{ key: 'mcp.stopAfterFailedConnects', value: '0' }]
    const c = await mountSuspended(McpServers)
    await flushPromises()

    expect(c.get('[data-testid="config-field-mcp.stopAfterFailedConnects"] span.flex-1').text()).toBe('0')
  })

  it('shows a failed connection test\'s error on the lines the server wrote it, as the status badge\'s hover does (JF-1061)', async () => {
    const message = 'stdio EOF (exit 1)\ngetaddrinfo ENOTFOUND mcp.example.invalid'
    setupApi([server({ status: 'ERROR', lastError: message })])
    testReply = { success: false, toolCount: 0, message, toolNames: [], protocolVersion: null, offersModern: false }
    const c = await mountSuspended(McpServers)
    await flushPromises()

    const badge = c.findAll('span').find(s => s.text() === 'ERROR')
    expect(badge?.attributes('title')).toBe(message)

    await clickLabel(c, 'Test connection to github')
    const banner = c.get('[data-testid="mcp-test-banner"]')
    expect(banner.element.textContent).toBe(`✗ ${message}`)
    expect(banner.classes()).toContain('whitespace-pre-line')
  })

  describe('project files a save would accept on Linux (JF-797)', () => {
    const PATHS = ['/srv/p/pyproject.toml', '/srv/p/uv.lock']
    const MESSAGE = 'On Linux JClaw starts MCP server \'github\' only with the npm and uv project files the operator has confirmed where it starts, and these are new: /srv/p/pyproject.toml and /srv/p/uv.lock. The Main Agent\'s commands could have made them. Check them, then confirm to save.'
    let puts: Record<string, unknown>[] = []
    let off: () => void = () => {}

    /** The server's PUT, which refuses a save that names none of the new files, as the controller does. */
    function refuseUnconfirmed() {
      puts = []
      off = registerEndpoint('/api/mcp-servers/1', {
        method: 'PUT',
        handler: async (event) => {
          const { readBody, setResponseStatus } = await import('h3')
          const body = await readBody(event) as Record<string, unknown>
          puts.push(body)
          if (body.acceptProjectFiles) return { ...server(), ...body }
          setResponseStatus(event, 409)
          return { type: 'error', code: 'conflict', message: MESSAGE, paths: PATHS }
        },
      })
    }

    function dialogButton(text: string) {
      return Array.from(document.body.querySelectorAll<HTMLButtonElement>('[role="dialog"] button'))
        .find(b => (b.textContent ?? '').trim() === text)
    }

    afterEach(() => off())

    it('asks the operator to accept the files the save was refused for, then sends the same save naming them', async () => {
      setupApi([server()])
      refuseUnconfirmed()
      const c = await mountSuspended(Harness)
      await flushPromises()
      await clickText(c, 'Edit')
      await c.find('form').trigger('submit')
      await vi.waitFor(() => expect(dialogButton('Accept and save')).toBeTruthy())

      expect(puts).toHaveLength(1)
      expect(document.body.querySelector('[role="dialog"]')!.textContent).toContain(MESSAGE)
      dialogButton('Accept and save')!.click()
      await vi.waitFor(() => expect(puts).toHaveLength(2))
      expect(puts[1]).toEqual({ ...puts[0], acceptProjectFiles: PATHS })
      await vi.waitFor(() => expect(c.find('form').exists()).toBe(false))
    })

    it('sends nothing more when the operator does not accept them, and says why the save did not go through', async () => {
      setupApi([server()])
      refuseUnconfirmed()
      const c = await mountSuspended(Harness)
      await flushPromises()
      await clickText(c, 'Edit')
      await c.find('form').trigger('submit')
      await vi.waitFor(() => expect(dialogButton('Cancel')).toBeTruthy())

      dialogButton('Cancel')!.click()
      await flushPromises()
      expect(puts).toHaveLength(1)
      expect(c.find('form').exists()).toBe(true)
      expect(c.text()).toContain(MESSAGE)
    })

    it('asks the same before the row switch turns a server on', async () => {
      setupApi([server({ enabled: false })])
      refuseUnconfirmed()
      const c = await mountSuspended(Harness)
      await flushPromises()
      await clickLabel(c, 'github server')
      await vi.waitFor(() => expect(dialogButton('Accept and save')).toBeTruthy())

      dialogButton('Accept and save')!.click()
      await vi.waitFor(() => expect(puts).toHaveLength(2))
      expect(puts).toEqual([{ enabled: true }, { enabled: true, acceptProjectFiles: PATHS }])
    })
  })

  it('deletes only after the operator confirms', async () => {
    setupApi([server()])
    const c = await mountSuspended(Harness)
    await flushPromises()

    await clickLabel(c, 'Delete github')
    // The dialog is open and nothing has been sent yet — confirmation gates the request.
    expect(deleted).toBe(false)

    // The dialog teleports to body, so it is not inside the wrapper's tree.
    const confirmBtn = Array.from(document.body.querySelectorAll<HTMLButtonElement>('button'))
      .find(b => (b.textContent ?? '').trim() === 'Delete')
    expect(confirmBtn, 'Delete confirm button should exist on the dialog').toBeTruthy()
    confirmBtn!.click()
    await vi.waitFor(() => expect(deleted).toBe(true))
  })
})

describe('MCP servers page — each server shows its own breaker (JCLAW-1301)', () => {
  beforeEach(() => clearNuxtData())

  function breaker(name: string, state: string, over: Record<string, unknown> = {}) {
    return { name, subsystem: name.split(':')[0], target: name.split(':')[1], state, samples: 8, failures: 5, slowCalls: 0, reason: state === 'CLOSED' ? null : 'FAILURE_RATE', manual: false, ...over }
  }

  async function mountWith(breakers: unknown[]) {
    setupApi([
      server(),
      server({ id: 2, name: 'fetch', toolCount: 0, tools: [] }),
      server({ id: 3, name: 'files', toolCount: 0, tools: [] }),
    ])
    registerEndpoint('/api/breakers', () => breakers)
    const c = await mountSuspended(McpServers)
    await flushPromises()
    // The breaker read is lazy, so the rows render before their breakers do.
    await vi.waitFor(() => expect(c.find('[data-testid^="mcp-breaker-toggle-"]').exists()).toBe(true))
    return c
  }

  it('adds no column: the breaker sits among the row actions', async () => {
    const c = await mountWith([breaker('mcp:github', 'CLOSED')])
    expect(c.findAll('thead th').map(th => th.text())).toEqual(['Name', 'Transport', 'Endpoint', 'Status', 'Version', 'Tools', 'Actions'])
    const actions = c.findAll('tbody tr')[0]!.findAll('td').at(-1)!
    expect(actions.find('[data-testid="mcp-breaker-toggle-github"]').exists()).toBe(true)
  })

  it('opens the row beneath a server whose breaker is not serving, without being asked', async () => {
    const c = await mountWith([breaker('mcp:github', 'OPEN')])

    const toggle = c.find('[data-testid="mcp-breaker-toggle-github"]')
    expect(toggle.attributes('aria-expanded')).toBe('true')
    const row = c.find('[data-testid="mcp-breaker-row-github"]')
    expect(row.exists()).toBe(true)
    expect(row.text()).toContain('Circuit breaker')
    expect(row.text()).toContain('OPEN')
    expect(row.text()).toContain('tripped on failure rate')
    expect(row.find('button[aria-label="Restore github"]').exists()).toBe(true)
  })

  it('keeps a serving breaker behind its icon until the operator opens it', async () => {
    const c = await mountWith([breaker('mcp:fetch', 'CLOSED')])

    const toggle = c.find('[data-testid="mcp-breaker-toggle-fetch"]')
    expect(toggle.attributes('aria-expanded')).toBe('false')
    expect(c.find('[data-testid="mcp-breaker-row-fetch"]').exists()).toBe(false)

    await toggle.trigger('click')
    const row = c.find('[data-testid="mcp-breaker-row-fetch"]')
    expect(row.exists()).toBe(true)
    expect(row.text()).toContain('8 recent calls')
    expect(row.find('button[aria-label="Isolate fetch"]').exists()).toBe(true)

    await toggle.trigger('click')
    expect(c.find('[data-testid="mcp-breaker-row-fetch"]').exists()).toBe(false)
  })

  it('shows nothing for a server that was never called, nor for a provider breaker of the same name', async () => {
    const c = await mountWith([breaker('mcp:github', 'CLOSED'), breaker('llm:files', 'OPEN')])
    expect(c.find('[data-testid="mcp-breaker-toggle-fetch"]').exists()).toBe(false)
    expect(c.find('[data-testid="mcp-breaker-toggle-files"]').exists()).toBe(false)
    expect(c.find('[data-testid="mcp-breaker-row-files"]').exists()).toBe(false)
  })
})

describe('MCP servers page — a failed row action (JCLAW-1221)', () => {
  it('says why a server switch did not take', async () => {
    setupApi([server()])
    const off = registerEndpoint('/api/mcp-servers/1', {
      method: 'PUT',
      handler: async (event) => {
        const { setResponseStatus } = await import('h3')
        setResponseStatus(event, 502)
        return '<html><body>Bad Gateway</body></html>'
      },
    })
    try {
      const c = await mountSuspended(McpServers)
      await flushPromises()
      await clickLabel(c, 'github server')
      await vi.waitFor(() => expect(c.find('[data-testid="api-error"]').exists()).toBe(true))
      expect(c.find('[data-testid="api-error"]').text()).toContain('/api/mcp-servers/1')
    }
    finally {
      off()
    }
  })
})

describe('MCP servers page — a failed Test says why on the server\'s row (JF-1232)', () => {
  // Shaped as candidate()'s validate refusal writes it.
  const REFUSAL = {
    type: 'error',
    code: 'invalid_request',
    message: 'STDIO transport requires command',
    template: {
      whatBroke: 'The request was not in a form the server could accept.',
      whatToCheck: 'The message above names the field or value that was refused.',
      howToRetry: 'Correct that value and submit again.',
    },
  }
  const GITHUB_OK = { success: true, toolCount: 2, message: 'Connected over MCP v1. 2 tool(s) advertised. The server offers MCP v2.', toolNames: ['create_issue', 'list_repos'], protocolVersion: '2025-06-18', offersModern: true }
  const FILES_OK = { success: true, toolCount: 1, message: 'Connected over MCP v2. 1 tool(s) advertised.', toolNames: ['read_file'], protocolVersion: '2026-07-28', offersModern: true }
  const github = server()
  const files = server({ id: 2, name: 'files', toolCount: 0 })
  let posts: string[] = []

  beforeEach(() => {
    clearNuxtData()
    posts = []
    network.sent = []
  })

  /** Answers server `id`'s Test with `reply`, once `gate` resolves when one is given; each POST lands in `posts`. */
  function answer(id: number, reply: (event: H3Event) => unknown, gate?: Promise<void>) {
    return registerEndpoint(`/api/mcp-servers/${id}/test`, {
      method: 'POST',
      handler: async (event) => {
        posts.push(`/api/mcp-servers/${id}/test`)
        await gate
        return reply(event)
      },
    })
  }

  function refusing(status: number, body: unknown) {
    return async (event: H3Event) => {
      const { setResponseStatus } = await import('h3')
      setResponseStatus(event, status)
      return body
    }
  }

  function held() {
    let release: () => void = () => {}
    const gate = new Promise<void>((resolve) => {
      release = resolve
    })
    return { gate, release }
  }

  function restore(offs: (() => void)[]) {
    offs.forEach(off => off())
    network.fail.clear()
    network.gate = Promise.resolve()
    vi.useRealTimers()
  }

  const testButtonOf = (c: VueWrapper, name: string) => c.get(`button[aria-label="Test connection to ${name}"]`)

  /** The banner under `name`'s row, or null when it shows none. */
  function bannerOf(c: VueWrapper, name: string): HTMLElement | null {
    let tr = testButtonOf(c, name).element.closest('tr')!.nextElementSibling
    while (tr && !tr.querySelector('button[aria-label^="Test connection to "]')) {
      const banner = tr.querySelector<HTMLElement>('[data-testid="mcp-test-banner"]')
      if (banner) return banner
      tr = tr.nextElementSibling
    }
    return null
  }

  const bannerText = (c: VueWrapper, name: string) => bannerOf(c, name)?.textContent ?? null

  // vi.waitFor moves a fake clock by its interval on every check, which would eat into the 6 s a result stays.
  const untilShown = (name: string, c: VueWrapper) => vi.waitFor(() => expect(bannerOf(c, name)).not.toBeNull(), { interval: 0 })

  /** The red boxes inside the open edit form: the save's error and a failed test's result. */
  const redBoxesInForm = (c: VueWrapper) => c.get('form').findAll('div').filter(d => d.classes().includes('bg-red-400/5'))

  async function mount() {
    const c = await mountSuspended(McpServers)
    await flushPromises()
    return c
  }

  it('shows JClaw\'s message in red when the test is refused', async () => {
    setupApi([github])
    const offs = [answer(1, refusing(400, REFUSAL))]
    try {
      const c = await mount()
      await clickLabel(c, 'Test connection to github')
      await vi.waitFor(() => expect(bannerOf(c, 'github')).not.toBeNull())
      expect(bannerText(c, 'github')).toBe('✗ STDIO transport requires command')
      expect(bannerOf(c, 'github')!.classList.contains('text-red-700')).toBe(true)
      expect(posts).toEqual(['/api/mcp-servers/1/test'])
    }
    finally {
      restore(offs)
    }
  })

  it.each([
    [502, '<html><body>Bad Gateway</body></html>'],
    [404, '<html><body>Not found</body></html>'],
  ])('shows the request and its %i status when the answer carries no envelope', async (status, page) => {
    setupApi([github])
    const offs = [answer(1, refusing(status, page))]
    try {
      const c = await mount()
      await clickLabel(c, 'Test connection to github')
      await vi.waitFor(() => expect(bannerOf(c, 'github')).not.toBeNull())
      expect(bannerText(c, 'github')).toBe(`✗ [POST] "/api/mcp-servers/1/test": ${status}`)
      expect(posts).toEqual(['/api/mcp-servers/1/test'])
    }
    finally {
      restore(offs)
    }
  })

  it('shows the request and that nothing answered when the test gets no response', async () => {
    setupApi([github])
    network.fail.set('POST /api/mcp-servers/1/test', null)
    const offs = [answer(1, () => GITHUB_OK)]
    try {
      const c = await mount()
      await clickLabel(c, 'Test connection to github')
      await vi.waitFor(() => expect(bannerOf(c, 'github')).not.toBeNull())
      expect(bannerText(c, 'github')).toBe('✗ [POST] "/api/mcp-servers/1/test": <no response> fetch failed')
      expect(network.sent).toEqual(['POST /api/mcp-servers/1/test'])
      expect(posts).toEqual([])
    }
    finally {
      restore(offs)
    }
  })

  it('says the test failed when its refusal carries an empty message', async () => {
    setupApi([github])
    const offs = [answer(1, refusing(400, { ...REFUSAL, message: '' }))]
    try {
      const c = await mount()
      await clickLabel(c, 'Test connection to github')
      await vi.waitFor(() => expect(bannerOf(c, 'github')).not.toBeNull())
      expect(bannerText(c, 'github')).toBe('✗ Test failed.')
      expect(posts).toEqual(['/api/mcp-servers/1/test'])
    }
    finally {
      restore(offs)
    }
  })

  it('replaces a refused test\'s reason with the next test\'s result', async () => {
    setupApi([github])
    const replies = [refusing(400, REFUSAL), () => GITHUB_OK]
    const offs = [answer(1, event => replies[posts.length - 1]!(event))]
    try {
      const c = await mount()
      await clickLabel(c, 'Test connection to github')
      await vi.waitFor(() => expect(bannerText(c, 'github')).toBe('✗ STDIO transport requires command'))
      await vi.waitFor(() => expect(testButtonOf(c, 'github').attributes('title')).toBe('Test connection'))
      await clickLabel(c, 'Test connection to github')
      await vi.waitFor(() => expect(bannerText(c, 'github')).toBe(`✓ ${GITHUB_OK.message}`))
      expect(c.text()).not.toContain('STDIO transport requires command')
      expect(posts).toEqual(['/api/mcp-servers/1/test', '/api/mcp-servers/1/test'])
    }
    finally {
      restore(offs)
    }
  })

  it('shows each row its own reason when two tests fail at once, and keeps the slower one testing until it answers', async () => {
    setupApi([github, files])
    const slow = held()
    const offs = [answer(1, refusing(400, REFUSAL), slow.gate), answer(2, refusing(502, '<html><body>Bad Gateway</body></html>'))]
    try {
      const c = await mount()
      await clickLabel(c, 'Test connection to github')
      await clickLabel(c, 'Test connection to files')
      await vi.waitFor(() => expect(bannerOf(c, 'files')).not.toBeNull())
      expect(bannerText(c, 'files')).toBe('✗ [POST] "/api/mcp-servers/2/test": 502')
      expect(bannerOf(c, 'github')).toBeNull()
      expect(testButtonOf(c, 'github').attributes('title')).toBe('Testing…')

      slow.release()
      await vi.waitFor(() => expect(bannerOf(c, 'github')).not.toBeNull())
      expect(bannerText(c, 'github')).toBe('✗ STDIO transport requires command')
      expect(bannerText(c, 'files')).toBe('✗ [POST] "/api/mcp-servers/2/test": 502')
      expect(testButtonOf(c, 'github').attributes('title')).toBe('Test connection')
      expect([...posts].sort()).toEqual(['/api/mcp-servers/1/test', '/api/mcp-servers/2/test'])
    }
    finally {
      slow.release()
      restore(offs)
    }
  })

  it('shows each row its own result when two tests succeed at once, never the first answer on the second row', async () => {
    setupApi([github, files])
    const slow = held()
    const offs = [answer(1, () => GITHUB_OK), answer(2, () => FILES_OK, slow.gate)]
    try {
      const c = await mount()
      await clickLabel(c, 'Test connection to github')
      await clickLabel(c, 'Test connection to files')
      await vi.waitFor(() => expect(bannerOf(c, 'github')).not.toBeNull())
      expect(bannerText(c, 'github')).toBe(`✓ ${GITHUB_OK.message}`)
      expect(bannerOf(c, 'files')).toBeNull()
      expect(testButtonOf(c, 'files').attributes('title')).toBe('Testing…')

      slow.release()
      await vi.waitFor(() => expect(bannerOf(c, 'files')).not.toBeNull())
      expect(bannerText(c, 'files')).toBe(`✓ ${FILES_OK.message}`)
      expect(bannerText(c, 'github')).toBe(`✓ ${GITHUB_OK.message}`)
      expect([...posts].sort()).toEqual(['/api/mcp-servers/1/test', '/api/mcp-servers/2/test'])
    }
    finally {
      slow.release()
      restore(offs)
    }
  })

  it('clears a refused test\'s reason after 6 s, as every other result on the page', async () => {
    setupApi([github])
    const offs = [answer(1, refusing(400, REFUSAL))]
    try {
      const c = await mount()
      // Only setTimeout is faked: flushPromises waits on setImmediate, and the status watcher's sleep began on the real clock.
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
      await clickLabel(c, 'Test connection to github')
      await untilShown('github', c)
      vi.advanceTimersByTime(5999)
      await flushPromises()
      expect(bannerText(c, 'github')).toBe('✗ STDIO transport requires command')
      vi.advanceTimersByTime(1)
      await flushPromises()
      expect(bannerOf(c, 'github')).toBeNull()
      expect(posts).toEqual(['/api/mcp-servers/1/test'])
    }
    finally {
      restore(offs)
    }
  })

  it('clears each row\'s result 6 s after that row\'s own answer', async () => {
    setupApi([github, files])
    const offs = [answer(1, () => GITHUB_OK), answer(2, refusing(400, REFUSAL))]
    try {
      const c = await mount()
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
      await clickLabel(c, 'Test connection to github')
      await untilShown('github', c)
      vi.advanceTimersByTime(3000)
      await clickLabel(c, 'Test connection to files')
      await untilShown('files', c)
      expect(bannerText(c, 'github')).toBe(`✓ ${GITHUB_OK.message}`)
      expect(bannerText(c, 'files')).toBe('✗ STDIO transport requires command')

      vi.advanceTimersByTime(2999)
      await flushPromises()
      expect(bannerText(c, 'github')).toBe(`✓ ${GITHUB_OK.message}`)
      vi.advanceTimersByTime(1)
      await flushPromises()
      expect(bannerOf(c, 'github')).toBeNull()
      expect(bannerText(c, 'files')).toBe('✗ STDIO transport requires command')

      vi.advanceTimersByTime(2999)
      await flushPromises()
      expect(bannerText(c, 'files')).toBe('✗ STDIO transport requires command')
      vi.advanceTimersByTime(1)
      await flushPromises()
      expect(bannerOf(c, 'files')).toBeNull()
      expect(posts).toEqual(['/api/mcp-servers/1/test', '/api/mcp-servers/2/test'])
    }
    finally {
      restore(offs)
    }
  })

  it('keeps a refused save\'s message in the form and a failed test\'s reason on its row when both fail in the same tick', async () => {
    setupApi([github, files])
    const SAVE_REFUSED = 'An MCP server named \'files\' already exists'
    const together = held()
    network.gate = together.gate
    network.fail.set('PUT /api/mcp-servers/1', { status: 409, data: { type: 'error', code: 'conflict', message: SAVE_REFUSED } })
    network.fail.set('POST /api/mcp-servers/2/test', null)
    try {
      const c = await mount()
      await clickText(c, 'Edit')
      await c.get('form').trigger('submit')
      await clickLabel(c, 'Test connection to files')
      expect(network.sent).toEqual(['PUT /api/mcp-servers/1', 'POST /api/mcp-servers/2/test'])

      together.release()
      await vi.waitFor(() => expect(redBoxesInForm(c)).toHaveLength(1))
      await vi.waitFor(() => expect(bannerOf(c, 'files')).not.toBeNull())
      expect(redBoxesInForm(c).map(d => d.text())).toEqual([SAVE_REFUSED])
      expect(bannerText(c, 'files')).toBe('✗ [POST] "/api/mcp-servers/2/test": <no response> fetch failed')
      expect(network.sent).toEqual(['PUT /api/mcp-servers/1', 'POST /api/mcp-servers/2/test'])
    }
    finally {
      together.release()
      restore([])
    }
  })

  it('shows a refused test from the edit form under its Connection failed header, and no save error', async () => {
    setupApi([github])
    const offs = [answer(1, refusing(400, REFUSAL))]
    try {
      const c = await mount()
      await clickText(c, 'Edit')
      await clickText(c, 'Test connection')
      await vi.waitFor(() => expect(c.find('[data-testid="mcp-test-message"]').exists()).toBe(true))
      const message = c.get('[data-testid="mcp-test-message"]')
      expect(message.text()).toBe('STDIO transport requires command')
      expect(message.element.previousElementSibling!.textContent!.trim()).toBe('✗ Connection failed')
      expect(redBoxesInForm(c)).toHaveLength(1)
      expect(redBoxesInForm(c)[0]!.find('[data-testid="mcp-test-message"]').exists()).toBe(true)
      expect(posts).toEqual(['/api/mcp-servers/1/test'])
    }
    finally {
      restore(offs)
    }
  })

  it('leaves the edit form\'s Test button free while another server\'s test runs', async () => {
    setupApi([github, files])
    const slow = held()
    const offs = [answer(2, () => FILES_OK, slow.gate)]
    try {
      const c = await mount()
      await clickText(c, 'Edit')
      await clickLabel(c, 'Test connection to files')
      expect(testButtonOf(c, 'files').attributes('title')).toBe('Testing…')
      const formTest = c.get('form').findAll('button').find(b => b.text() === 'Test connection' || b.text() === 'Testing…')!
      expect(formTest.text()).toBe('Test connection')
      expect(formTest.attributes('disabled')).toBeUndefined()

      slow.release()
      await vi.waitFor(() => expect(bannerText(c, 'files')).toBe(`✓ ${FILES_OK.message}`))
      expect(posts).toEqual(['/api/mcp-servers/2/test'])
    }
    finally {
      slow.release()
      restore(offs)
    }
  })

  it('shows each row its own reason when two tests fail in the same tick', async () => {
    setupApi([github, files])
    const together = held()
    network.gate = together.gate
    network.fail.set('POST /api/mcp-servers/1/test', { status: 400, data: REFUSAL })
    network.fail.set('POST /api/mcp-servers/2/test', null)
    try {
      const c = await mount()
      await clickLabel(c, 'Test connection to github')
      await clickLabel(c, 'Test connection to files')
      expect(network.sent).toEqual(['POST /api/mcp-servers/1/test', 'POST /api/mcp-servers/2/test'])

      together.release()
      await vi.waitFor(() => expect(bannerOf(c, 'github')).not.toBeNull())
      await vi.waitFor(() => expect(bannerOf(c, 'files')).not.toBeNull())
      expect(bannerText(c, 'github')).toBe('✗ STDIO transport requires command')
      expect(bannerText(c, 'files')).toBe('✗ [POST] "/api/mcp-servers/2/test": <no response> fetch failed')
      expect(network.sent).toEqual(['POST /api/mcp-servers/1/test', 'POST /api/mcp-servers/2/test'])
    }
    finally {
      together.release()
      restore([])
    }
  })

  it('disables the form\'s Test button and its row\'s, both reading Testing…, while that server\'s own test runs', async () => {
    setupApi([github])
    const slow = held()
    const offs = [answer(1, () => GITHUB_OK, slow.gate)]
    try {
      const c = await mount()
      await clickText(c, 'Edit')
      await clickText(c, 'Test connection')
      const formTest = () => c.get('form').findAll('button').find(b => b.text() === 'Test connection' || b.text() === 'Testing…')!
      expect(formTest().text()).toBe('Testing…')
      expect(formTest().attributes('disabled')).toBeDefined()
      expect(testButtonOf(c, 'github').attributes('title')).toBe('Testing…')
      expect(testButtonOf(c, 'github').attributes('disabled')).toBeDefined()

      slow.release()
      await vi.waitFor(() => expect(c.find('[data-testid="mcp-test-message"]').exists()).toBe(true))
      expect(c.get('[data-testid="mcp-test-message"]').text()).toBe(GITHUB_OK.message)
      expect(formTest().text()).toBe('Test connection')
      expect(formTest().attributes('disabled')).toBeUndefined()
      expect(testButtonOf(c, 'github').attributes('title')).toBe('Test connection')
      expect(testButtonOf(c, 'github').attributes('disabled')).toBeUndefined()
      expect(posts).toEqual(['/api/mcp-servers/1/test'])
    }
    finally {
      slow.release()
      restore(offs)
    }
  })

  it.each([
    ['Edit', (c: VueWrapper) => clickText(c, 'Edit')],
    ['Add server', (c: VueWrapper) => clickText(c, 'Add server')],
  ])('drops a row\'s shown result when %s opens a form', async (_label, open) => {
    setupApi([github])
    const offs = [answer(1, refusing(400, REFUSAL))]
    try {
      const c = await mount()
      await clickLabel(c, 'Test connection to github')
      await vi.waitFor(() => expect(bannerText(c, 'github')).toBe('✗ STDIO transport requires command'))
      await open(c)
      expect(c.find('form').exists()).toBe(true)
      expect(bannerOf(c, 'github')).toBeNull()
      expect(c.find('[data-testid="mcp-test-message"]').exists()).toBe(false)
      expect(posts).toEqual(['/api/mcp-servers/1/test'])
    }
    finally {
      restore(offs)
    }
  })

  it('drops the form\'s shown result when the form is cancelled', async () => {
    setupApi([github])
    const offs = [answer(1, refusing(400, REFUSAL))]
    try {
      const c = await mount()
      await clickText(c, 'Edit')
      await clickText(c, 'Test connection')
      await vi.waitFor(() => expect(c.find('[data-testid="mcp-test-message"]').exists()).toBe(true))
      await clickText(c, 'Cancel')
      expect(c.find('form').exists()).toBe(false)
      expect(c.find('[data-testid="mcp-test-message"]').exists()).toBe(false)
      expect(bannerOf(c, 'github')).toBeNull()
      expect(posts).toEqual(['/api/mcp-servers/1/test'])
    }
    finally {
      restore(offs)
    }
  })

  it('keeps a row\'s second result a full 6 s after its own answer when the row is tested again', async () => {
    setupApi([github])
    const replies = [() => GITHUB_OK, refusing(400, REFUSAL)]
    const offs = [answer(1, event => replies[posts.length - 1]!(event))]
    try {
      const c = await mount()
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
      await clickLabel(c, 'Test connection to github')
      await untilShown('github', c)
      expect(bannerText(c, 'github')).toBe(`✓ ${GITHUB_OK.message}`)
      vi.advanceTimersByTime(3000)
      await clickLabel(c, 'Test connection to github')
      await vi.waitFor(() => expect(bannerText(c, 'github')).toBe('✗ STDIO transport requires command'), { interval: 0 })

      vi.advanceTimersByTime(5999)
      await flushPromises()
      expect(bannerText(c, 'github')).toBe('✗ STDIO transport requires command')
      vi.advanceTimersByTime(1)
      await flushPromises()
      expect(bannerOf(c, 'github')).toBeNull()
      expect(posts).toEqual(['/api/mcp-servers/1/test', '/api/mcp-servers/1/test'])
    }
    finally {
      restore(offs)
    }
  })

  it.each([
    ['an HTML page', () => '<html><body>Sign in</body></html>'],
    ['an empty string', async (event: H3Event) => {
      const { setResponseHeader } = await import('h3')
      setResponseHeader(event, 'content-type', 'application/json')
      return '""'
    }],
  ])('says the test failed when a 2xx answer is %s, not a test result', async (_label, reply) => {
    setupApi([github])
    const offs = [answer(1, reply)]
    try {
      const c = await mount()
      await clickLabel(c, 'Test connection to github')
      await vi.waitFor(() => expect(bannerOf(c, 'github')).not.toBeNull())
      expect(bannerText(c, 'github')).toBe('✗ Test failed.')
      expect(posts).toEqual(['/api/mcp-servers/1/test'])
    }
    finally {
      restore(offs)
    }
  })

  it('starts no clear timer for an answer that lands after the page is gone', async () => {
    setupApi([github])
    const slow = held()
    const offs = [answer(1, () => GITHUB_OK, slow.gate)]
    const realSetTimeout = globalThis.setTimeout
    try {
      const c = await mount()
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
      await clickLabel(c, 'Test connection to github')
      c.unmount()
      const before = vi.getTimerCount()
      slow.release()
      await vi.waitFor(() => expect(posts).toEqual(['/api/mcp-servers/1/test']), { interval: 0 })
      // Let the answer reach the unmounted page's handler before counting.
      await new Promise(resolve => realSetTimeout(resolve, 50))
      await flushPromises()
      expect(vi.getTimerCount()).toBe(before)
    }
    finally {
      slow.release()
      restore(offs)
    }
  })
})
