import { afterEach, describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import DOMPurify from 'dompurify'
import { marked } from 'marked'
import GuideRenderer from '~/components/guide/GuideRenderer.vue'
import { renderMarkdown } from '~/utils/chat-markdown'
import { frontendSource, globalStylesheets, markers, PREFLIGHT } from './list-markers'

/**
 * List markers on every surface that renders Markdown lists (JF-240, JF-243), read from the computed style of
 * each item under the app's own stylesheets: every global one but Tailwind's source, and each surface's unscoped
 * <style> block. jsdom has no layout, so whether a "10." fits its gutter is measured in a browser, by
 * visuals.uat.spec.ts for Chat and markdown-lists.uat.spec.ts for the rest.
 */
const MARKDOWN = [
  'Nested bullets:',
  '',
  '- disc level',
  '  - circle level',
  '    - square level',
  '',
  'Bullets inside a numbered list:',
  '',
  '1. numbered level',
  '   - circle under number',
  '     - square under number',
  '',
  'Tight tasks:',
  '',
  '- [ ] tight open',
  '- [x] tight done',
  '',
  'Loose tasks:',
  '',
  '- [ ] loose open',
  '',
  '- [x] loose done',
  '',
  'Mixed:',
  '',
  '- [ ] mixed task',
  '- mixed plain',
  '',
  'Count:',
  '',
  ...Array.from({ length: 10 }, (_, i) => `${i + 1}. item ${i + 1}`),
].join('\n')

function stylesheets(): string[] {
  const surfaces = ['pages/agents/[[name]].vue', 'pages/skills/[[name]].vue', 'components/guide/GuideRenderer.vue']
    .flatMap(path => [...frontendSource(path).matchAll(/<style>([\s\S]*?)<\/style>/g)].map(match => match[1]!))
  return [...globalStylesheets(), ...surfaces]
}

const added: Element[] = []

function inDocument(): void {
  for (const css of [PREFLIGHT, ...stylesheets()]) {
    const style = document.createElement('style')
    style.textContent = css
    document.head.append(style)
    added.push(style)
  }
}

function holder(className: string, html: string): Element {
  const div = document.createElement('div')
  div.className = className
  div.innerHTML = html
  document.body.append(div)
  added.push(div)
  return div
}

const surfaces: Array<{ name: string, render: () => Promise<Element> }> = [
  { name: 'Chat', render: async () => holder('prose-chat', renderMarkdown(MARKDOWN)) },
  { name: 'the agent editor\'s preview', render: async () => holder('md-preview', renderMarkdown(MARKDOWN)) },
  // The skills page renders a file with marked and DOMPurify, not renderMarkdown.
  { name: 'the skills page', render: async () => holder('prose-skill', DOMPurify.sanitize(marked.parse(MARKDOWN) as string)) },
  {
    name: 'the guide',
    render: async () => {
      const component = await mountSuspended(GuideRenderer, { props: { sectionId: 'lists', content: MARKDOWN } })
      const article = component.find('.guide-section').element
      document.body.append(article)
      added.push(article)
      return article
    },
  },
]

describe('Markdown list markers', () => {
  afterEach(() => {
    for (const element of added.splice(0)) element.remove()
  })

  it.each(surfaces)('$name steps nested bullets through disc, circle and square', async ({ render }) => {
    inDocument()
    const root = await render()

    expect(markers(root, ['disc level', 'circle level', 'square level'])).toEqual({
      'disc level': 'disc', 'circle level': 'circle', 'square level': 'square',
    })
  })

  it.each(surfaces)('$name counts a numbered list as a level for the bullets inside it', async ({ render }) => {
    inDocument()
    const root = await render()

    expect(markers(root, ['numbered level', 'circle under number', 'square under number', 'item 1', 'item 10'])).toEqual({
      'numbered level': 'decimal',
      'circle under number': 'circle',
      'square under number': 'square',
      'item 1': 'decimal',
      'item 10': 'decimal',
    })
  })

  it.each(surfaces)('$name shows no bullet beside a task item, tight or loose, and keeps it on a plain item beside one', async ({ render }) => {
    inDocument()
    const root = await render()

    expect(markers(root, ['tight open', 'tight done', 'loose open', 'loose done', 'mixed task', 'mixed plain'])).toEqual({
      'tight open': 'none',
      'tight done': 'none',
      'loose open': 'none',
      'loose done': 'none',
      'mixed task': 'none',
      'mixed plain': 'disc',
    })
  })
})
