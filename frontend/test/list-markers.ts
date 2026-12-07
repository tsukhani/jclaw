import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'

/** A file under frontend/. Read from disk: vitest hands a stylesheet to the test as an empty string, `?raw` included. */
export const frontendSource = (path: string) => readFileSync(join(import.meta.dirname, '..', path), 'utf8')

/** The global stylesheets under assets/css, but Tailwind's uncompiled source, whose list rule PREFLIGHT stands in for. */
export function globalStylesheets(): string[] {
  return readdirSync(join(import.meta.dirname, '..', 'assets', 'css'))
    .filter(name => name.endsWith('.css') && name !== 'tailwind.css')
    .map(name => frontendSource(`assets/css/${name}`))
}

// Tailwind's preflight rule that takes every list's marker away, which each surface has to give back.
export const PREFLIGHT = 'ol, ul, menu { list-style: none; }'

/** An item's own text: its text and paragraphs, without the lists nested in it. */
function ownText(li: Element): string {
  return [...li.childNodes]
    .filter(node => node.nodeType === Node.TEXT_NODE || node.nodeName === 'P')
    .map(node => node.textContent).join('').trim()
}

/** The computed list-style-type of the item under `root` whose own text is each of `texts`, or 'missing'. */
export function markers(root: Element, texts: string[]): Record<string, string> {
  const items = [...root.querySelectorAll('li')]
  return Object.fromEntries(texts.map((text) => {
    const li = items.find(item => ownText(item) === text)
    return [text, li ? getComputedStyle(li).listStyleType : 'missing']
  }))
}
