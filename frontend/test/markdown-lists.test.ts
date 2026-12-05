import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import DOMPurify from 'dompurify'
import { marked } from 'marked'
import GuideRenderer from '~/components/guide/GuideRenderer.vue'
import { renderMarkdown } from '~/utils/chat-markdown'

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

// Read from disk: vitest hands a stylesheet to the test as an empty string, `?raw` included.
const source = (path: string) => readFileSync(join(import.meta.dirname, '..', path), 'utf8')

function stylesheets(): string[] {
  const global = readdirSync(join(import.meta.dirname, '..', 'assets', 'css'))
    .filter(name => name.endsWith('.css') && name !== 'tailwind.css')
    .map(name => source(`assets/css/${name}`))
  const surfaces = ['pages/agents/[[name]].vue', 'pages/skills/[[name]].vue', 'components/guide/GuideRenderer.vue']
    .flatMap(path => [...source(path).matchAll(/<style>([\s\S]*?)<\/style>/g)].map(match => match[1]!))
  return [...global, ...surfaces]
}

// Tailwind's preflight rule that takes every list's marker away, which each surface has to give back.
const PREFLIGHT = 'ol, ul, menu { list-style: none; }'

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

/** An item's own text: its text and paragraphs, without the lists nested in it. */
function ownText(li: Element): string {
  return [...li.childNodes]
    .filter(node => node.nodeType === Node.TEXT_NODE || node.nodeName === 'P')
    .map(node => node.textContent).join('').trim()
}

function markers(root: Element, texts: string[]): Record<string, string> {
  const items = [...root.querySelectorAll('li')]
  return Object.fromEntries(texts.map((text) => {
    const li = items.find(item => ownText(item) === text)
    return [text, li ? getComputedStyle(li).listStyleType : 'missing']
  }))
}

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
