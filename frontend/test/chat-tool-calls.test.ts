import { describe, it, expect } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import type { VueWrapper } from '@vue/test-utils'
import ChatToolCalls from '~/components/chat/ChatToolCalls.vue'
import type { ToolCall } from '~/types/api'

const APP = { server: 'serpapi', tool: 'search_table', resourceUri: 'ui://prefab/table.html', arguments: {}, result: { content: [] } }

function tc(o: Partial<ToolCall> = {}): ToolCall {
  return { id: 't1', name: 'web_search', icon: 'search', arguments: JSON.stringify({ query: 'cats' }), ...o }
}

describe('ChatToolCalls (JCLAW-170)', () => {
  it('renders the call count and the web_search preview when expanded', async () => {
    const c = await mountSuspended(ChatToolCalls, { props: { toolCalls: [tc()], collapsed: false } })
    expect(c.text()).toContain('1 tool call')
    expect(c.text()).toContain('Searched "cats"')
  })
  it('names the tool and previews the argument that says what the call did', async () => {
    const spawn = tc({ name: 'subagent_spawn', icon: 'users',
      arguments: JSON.stringify({ async: true, label: 'Say hello', mode: 'session', task: 'Reply HELLO.' }) })
    const c = await mountSuspended(ChatToolCalls, { props: { toolCalls: [spawn], collapsed: false } })
    expect(c.text()).toContain('Used tool: subagent_spawn · Say hello')
    expect(c.text()).not.toContain('async: true')
  })
  it('falls back to the first argument, and to the bare tool name for a call without arguments', async () => {
    const calls = [
      tc({ id: 't2', name: 'subagent_yield', icon: 'users', arguments: JSON.stringify({ all: true }) }),
      tc({ id: 't3', name: 'datetime', icon: 'users', arguments: '{}' }),
    ]
    const c = await mountSuspended(ChatToolCalls, { props: { toolCalls: calls, collapsed: false } })
    const rows = c.findAll('button').filter(b => b.text().startsWith('Used tool:'))
    expect(rows.map(r => r.text())).toEqual(['Used tool: subagent_yield · all: true', 'Used tool: datetime'])
  })
  it('shows a call\'s round text above it, and nothing for a call without one (JF-568)', async () => {
    const calls = [tc({ id: 'a', roundText: 'Checking both sites first.' }), tc({ id: 'b' })]
    const c = await mountSuspended(ChatToolCalls, { props: { toolCalls: calls, collapsed: false } })
    expect(c.findAll('[data-testid="tool-call-round-text"]').map(n => n.text())).toEqual(['Checking both sites first.'])
    expect(c.text().indexOf('Checking both sites first.')).toBeLessThan(c.text().indexOf('Searched "cats"'))
  })
  it('hides a call\'s round text with its row when collapsed', async () => {
    const c = await mountSuspended(ChatToolCalls, { props: { toolCalls: [tc({ roundText: 'Checking both sites first.' })], collapsed: true } })
    expect(c.text()).not.toContain('Checking both sites first.')
  })
  it('hides the call rows when collapsed', async () => {
    const c = await mountSuspended(ChatToolCalls, { props: { toolCalls: [tc()], collapsed: true } })
    expect(c.text()).not.toContain('Searched "cats"')
  })
  it('emits toggle-collapse when the header is clicked', async () => {
    const c = await mountSuspended(ChatToolCalls, { props: { toolCalls: [tc()], collapsed: false } })
    await c.find('button[title="Collapse tool calls"]').trigger('click')
    expect(c.emitted('toggle-collapse')).toBeTruthy()
  })
  it('emits toggle-call with the call when an expandable row is clicked', async () => {
    const call = tc({ resultText: 'a result body' })
    const c = await mountSuspended(ChatToolCalls, { props: { toolCalls: [call], collapsed: false } })
    const rowBtn = c.findAll('button').find(b => b.text().includes('Searched'))!
    await rowBtn.trigger('click')
    expect(c.emitted('toggle-call')).toBeTruthy()
    expect(c.emitted('toggle-call')![0]![0]).toBe(call)
  })
  it('shows the truncated result text when the call is expanded', async () => {
    const call = tc({ resultText: 'the full tool output', _expanded: true })
    const c = await mountSuspended(ChatToolCalls, { props: { toolCalls: [call], collapsed: false } })
    expect(c.find('pre').text()).toContain('the full tool output')
  })
  it('draws the header icon beside its chevron, and the globe for a result chip without a favicon', async () => {
    const call = tc({ _expanded: true, resultStructured: { results: [{ title: 'Cats', url: 'https://example.com/cats' }] } as ToolCall['resultStructured'] })
    const c = await mountSuspended(ChatToolCalls, { props: { toolCalls: [call], collapsed: false } })
    expect(c.findAll('button[title="Collapse tool calls"] svg')).toHaveLength(2)
    expect(c.find('a[href="https://example.com/cats"] img').exists()).toBe(false)
    expect(c.find('a[href="https://example.com/cats"] svg').exists()).toBe(true)
  })
  it('pretty-prints a JSON result and keeps the line breaks of a multi-line string', async () => {
    const resultText = JSON.stringify({ results: [{ run_id: '7', reply: 'First line.\n\nSecond "quoted" line.' }], count: 1 })
    const call = tc({ name: 'subagent_yield', arguments: '{"all":true}', resultText, _expanded: true })
    const c = await mountSuspended(ChatToolCalls, { props: { toolCalls: [call], collapsed: false } })
    expect(c.find('pre').element.textContent).toBe(
      '{\n  "results": [\n    {\n      "run_id": "7",\n      "reply": "First line.\n\nSecond "quoted" line."\n    }\n  ],\n  "count": 1\n}',
    )
  })
  it('draws the view of a call whose result names a ui:// page, beneath its text and while the card is collapsed', async () => {
    const call = tc({ id: 'v1', name: 'mcp_serpapi', resultText: '3 results', _expanded: true, resultStructured: { mcpApp: APP } as ToolCall['resultStructured'] })
    const open = await mountSuspended(ChatToolCalls, { props: { toolCalls: [call], collapsed: false, mcpApps: true } })
    const card = open.element.innerHTML
    expect(card.indexOf('3 results')).toBeLessThan(card.indexOf('data-testid="mcp-app-frame"'))
    expect(open.find('[data-testid="mcp-app-frame"] iframe').attributes('src'))
      .toBe('/api/mcp-servers/view?server=serpapi&uri=ui%3A%2F%2Fprefab%2Ftable.html')
    const shut = await mountSuspended(ChatToolCalls, { props: { toolCalls: [call], collapsed: true, mcpApps: true } })
    expect(shut.findAll('[data-testid="mcp-app-frame"]')).toHaveLength(1)
  })
  it('draws a view whose page URI has an upper-case scheme', async () => {
    const call = tc({ resultStructured: { mcpApp: { ...APP, resourceUri: 'UI://Prefab/Upper.html' } } as ToolCall['resultStructured'] })
    const c = await mountSuspended(ChatToolCalls, { props: { toolCalls: [call], collapsed: true, mcpApps: true } })
    expect(c.findAll('[data-testid="mcp-app-frame"] iframe').map(f => f.attributes('src')))
      .toEqual(['/api/mcp-servers/view?server=serpapi&uri=UI%3A%2F%2FPrefab%2FUpper.html'])
  })

  it('draws no view where views are not offered, as in a subagent transcript', async () => {
    const call = tc({ resultStructured: { mcpApp: APP } as ToolCall['resultStructured'] })
    const c = await mountSuspended(ChatToolCalls, { props: { toolCalls: [call], collapsed: false } })
    expect(c.find('[data-testid="mcp-app-frame"]').exists()).toBe(false)
  })
  it('draws no view for a plain call or a payload that names no ui:// page or is not whole', async () => {
    const broken = (over: Record<string, unknown>) => ({ mcpApp: { ...APP, ...over } }) as unknown as ToolCall['resultStructured']
    const calls = [
      tc({ id: 'a', resultText: 'plain' }),
      tc({ id: 'b', resultStructured: broken({ resourceUri: 'https://example.com/page.html' }) }),
      tc({ id: 'c', resultStructured: broken({ server: 7 }) }),
      tc({ id: 'd', resultStructured: broken({ tool: null }) }),
      tc({ id: 'e', resultStructured: broken({ arguments: 'q=cats' }) }),
      tc({ id: 'f', resultStructured: broken({ result: [] }) }),
      tc({ id: 'g', resultStructured: broken({ result: null }) }),
    ]
    const c = await mountSuspended(ChatToolCalls, { props: { toolCalls: calls, collapsed: false, mcpApps: true } })
    expect(c.find('[data-testid="mcp-app-frame"]').exists()).toBe(false)
  })
  it('leaves a result that is not JSON exactly as the tool returned it', async () => {
    const resultText = '{not json}\nexit code 0 \\n stays escaped'
    const c = await mountSuspended(ChatToolCalls, { props: { toolCalls: [tc({ resultText, _expanded: true })], collapsed: false } })
    expect(c.find('pre').element.textContent).toBe(resultText)
  })
})

describe('ChatToolCalls with calls that share an id (JF-1351)', () => {
  // An inline child's call can share its parent's id, and a provider can send a blank one.
  const search = (id: string, query: string, o: Partial<ToolCall> = {}) => tc({ id, arguments: JSON.stringify({ query }), ...o })
  const view = (id: string, page: string) => tc({ id, resultStructured: { mcpApp: { ...APP, resourceUri: `ui://prefab/${page}.html` } } as ToolCall['resultStructured'] })
  type Mounted = VueWrapper
  const rowButtons = (c: Mounted) => c.findAll('button').filter(b => b.text().startsWith('Used tool:'))

  it('keeps one row per call, with its own expansion, when calls that share an id change places', async () => {
    const e = search('', 'e')
    const b = search('x', 'b', { resultText: 'B result', _expanded: true })
    const f = search('', 'f')
    const d = search('x', 'd')
    const c = await mountSuspended(ChatToolCalls, { props: { toolCalls: [e, b, f, d], collapsed: false } })
    await c.setProps({ toolCalls: [d, f, b, e] })
    expect(rowButtons(c).map(r => r.text()))
      .toEqual(['Used tool: Searched "d"', 'Used tool: Searched "f"', 'Used tool: Searched "b"', 'Used tool: Searched "e"'])
    expect(c.findAll('pre').map(p => p.text())).toEqual(['B result'])
    const card = c.element.innerHTML
    expect(card.indexOf('Searched "b"')).toBeLessThan(card.indexOf('B result'))
    expect(card.indexOf('B result')).toBeLessThan(card.indexOf('Searched "e"'))
  })

  it('keeps a call in the same row as another call with its id leaves and a third arrives', async () => {
    const a = search('x', 'a')
    const b = search('x', 'b')
    const c = await mountSuspended(ChatToolCalls, { props: { toolCalls: [a, b], collapsed: false } })
    const rowOf = (query: string) => rowButtons(c).find(r => r.text() === `Used tool: Searched "${query}"`)!.element
    const bRow = rowOf('b')
    await c.setProps({ toolCalls: [b, search('x', 'd')] })
    expect(rowButtons(c).map(r => r.text())).toEqual(['Used tool: Searched "b"', 'Used tool: Searched "d"'])
    expect(rowOf('b')).toBe(bRow)
  })

  it('keeps one view per call when views of calls that share an id change places', async () => {
    const pages = (c: Mounted) => c.findAll('[data-testid="mcp-app-frame"] iframe').map(i => i.attributes('src')!.split('%2F').at(-1))
    const calls = [view('', 'e'), view('x', 'b'), view('', 'f'), view('x', 'd')]
    const c = await mountSuspended(ChatToolCalls, { props: { toolCalls: calls, collapsed: true, mcpApps: true } })
    expect(pages(c)).toEqual(['e.html', 'b.html', 'f.html', 'd.html'])
    await c.setProps({ toolCalls: [calls[3]!, calls[2]!, calls[1]!, calls[0]!] })
    expect(pages(c)).toEqual(['d.html', 'f.html', 'b.html', 'e.html'])
  })
})
