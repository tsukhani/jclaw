import { describe, it, expect } from 'vitest'
import { averageSpeed, normalizeMarkdownLinks, renderMarkdown, renderMarkdownStreaming, formatTokensPerSec, writingSpeed } from '~/utils/chat-markdown'
import type { MessageUsage } from '~/utils/usage-cost'

describe('normalizeMarkdownLinks', () => {
  it('wraps whitespace destinations in angle brackets', () => {
    expect(normalizeMarkdownLinks('[a](b c.docx)')).toBe('[a](<b c.docx>)')
  })

  it('leaves already-angle-wrapped destinations untouched', () => {
    expect(normalizeMarkdownLinks('[a](<b c.docx>)')).toBe('[a](<b c.docx>)')
  })

  it('leaves spaceless destinations untouched', () => {
    expect(normalizeMarkdownLinks('[a](https://x.test/p)')).toBe('[a](https://x.test/p)')
  })

  it('leaves an angle-wrapped destination containing parens untouched', () => {
    // Truncating at the first `)` re-wrapped the fragment as `(<<a (1>)/b.epub>)`,
    // which marked then rendered as literal text instead of an anchor.
    const src = '[b.epub](<books/A Title (1234)/b.epub>)'
    expect(normalizeMarkdownLinks(src)).toBe(src)
  })

  it('wraps a bare destination whose balanced parens precede a space', () => {
    expect(normalizeMarkdownLinks('[b.epub](books/A Title (1234)/b.epub)'))
      .toBe('[b.epub](<books/A Title (1234)/b.epub>)')
  })
})

describe('renderMarkdown workspace file links', () => {
  const href = '/api/agents/7/files/books/A%20Title%20(1234)/b.epub'

  it('renders a parenthesised, space-bearing filename as a real anchor', () => {
    const html = renderMarkdown('[b.epub](<books/A Title (1234)/b.epub>)', 7)
    expect(html).toContain(`<a href="${href}"`)
    expect(html).not.toContain('&lt;')
  })

  it('renders the same file written without angle brackets', () => {
    // Asserted on the whole path, not just the prefix: the truncating pattern
    // still produced an anchor here, just one pointing at half the filename.
    const html = renderMarkdown('[b.epub](books/A Title (1234)/b.epub)', 7)
    expect(html).toContain(`<a href="${href}"`)
  })
})

describe('renderMarkdown /api/ allow-list', () => {
  it('keeps img src pointing at our API', () => {
    const html = renderMarkdown('![img](/api/attachments/abc.png)')
    expect(html).toContain('src="/api/attachments/abc.png"')
  })

  it('keeps download href pointing at our API', () => {
    const html = renderMarkdown('<a href="/api/agents/1/files/x.pdf" download>x</a>')
    expect(html).toContain('href="/api/agents/1/files/x.pdf"')
  })

  it('rewrites relative workspace links when an agentId is supplied', () => {
    const html = renderMarkdown('[report.pdf](report.pdf)', 7)
    expect(html).toContain('/api/agents/7/files/')
  })
})

describe('renderMarkdown code-block copy button', () => {
  it('wraps a fenced block and emits a copy button that survives sanitization', () => {
    const html = renderMarkdown('```js\nconsole.log("hi")\n```')
    expect(html).toContain('<div class="code-block">')
    expect(html).toContain('<button type="button" class="code-copy">Copy</button>')
  })

  it('leaves the code text free of the button label', () => {
    const doc = new DOMParser().parseFromString(
      renderMarkdown('```py\na = 1\nb = 2\n```'),
      'text/html',
    )
    expect(doc.querySelector('.code-block pre code')?.textContent).toBe('a = 1\nb = 2\n')
  })

  it('does not decorate inline code spans', () => {
    const html = renderMarkdown('use `yield` here')
    expect(html).not.toContain('code-copy')
  })

  it('lets the keyboard reach a code block that scrolls sideways', () => {
    const doc = new DOMParser().parseFromString(renderMarkdown('```sh\necho one\n```'), 'text/html')
    expect(doc.querySelector('.code-block pre')?.getAttribute('tabindex')).toBe('0')
  })
})

describe('renderMarkdownStreaming', () => {
  it('returns empty string for empty input', () => {
    expect(renderMarkdownStreaming('')).toBe('')
  })

  it('produces the same HTML as renderMarkdown for a given input (cache bypass aside)', () => {
    const text = '**bold** [x](/api/z)'
    expect(renderMarkdownStreaming(text)).toBe(renderMarkdown(text))
  })
})

describe('formatTokensPerSec', () => {
  it('returns null when duration or completion is missing', () => {
    expect(formatTokensPerSec({ durationMs: 0, completion: 10 } as MessageUsage)).toBeNull()
    expect(formatTokensPerSec({ durationMs: 1000, completion: 0 } as MessageUsage)).toBeNull()
  })

  it('marks a whole-reply average as one, to one decimal', () => {
    expect(formatTokensPerSec({ durationMs: 2000, completion: 50 } as MessageUsage)).toBe('25.0 tok/s avg')
  })

  it('shows how fast the final call wrote, not the whole turn\'s average, once it was timed', () => {
    const turn = { durationMs: 3000, completion: 228, lastCompletion: 179, lastWriteMs: 925 } as MessageUsage
    expect(formatTokensPerSec(turn)).toBe('193.5 tok/s')
    expect(averageSpeed(turn)).toBe(76)
  })

  it('averages a failed-over reply\'s output over both its parts, as its time is the whole reply\'s (JF-1251)', () => {
    const turn = { durationMs: 2000, completion: 20, calls: 1, failover: { provider: 'openrouter', model: 'big', calls: 1,
      prompt: 900, cached: 0, cacheCreation: 0, completion: 30, usageSource: 'provider' } } as MessageUsage
    expect(averageSpeed(turn)).toBe(25)
    expect(formatTokensPerSec(turn)).toBe('25.0 tok/s avg')
    expect(averageSpeed({ ...turn, completion: 0, calls: 0 })).toBe(15)
  })

  it('times a final call from a quarter second, and falls back to the average below it', () => {
    const at = { durationMs: 2000, completion: 50, lastCompletion: 50, lastWriteMs: 250 } as MessageUsage
    const below = { ...at, lastWriteMs: 249 }
    expect(writingSpeed(at)).toBe(200)
    expect(writingSpeed(below)).toBeNull()
    expect(formatTokensPerSec(at)).toBe('200.0 tok/s')
    expect(formatTokensPerSec(below)).toBe('25.0 tok/s avg')
  })

  it('has no writing speed for a final call that wrote nothing', () => {
    expect(writingSpeed({ durationMs: 2000, completion: 50, lastCompletion: 0, lastWriteMs: 900 } as MessageUsage)).toBeNull()
  })
})

// markdown-lists.css hides a task item's marker by its shape: the checkbox first in the item, or first in its paragraph.
describe('renderMarkdown task lists', () => {
  it('puts a tight task item\'s checkbox first in the item', () => {
    expect(renderMarkdown('- [ ] open\n- [x] done')).toBe(
      '<ul>\n<li><input disabled="" type="checkbox"> open</li>\n<li><input checked="" disabled="" type="checkbox"> done</li>\n</ul>\n')
  })

  it('puts a loose task item\'s checkbox first in its paragraph', () => {
    expect(renderMarkdown('- [ ] open\n\n- [x] done')).toBe(
      '<ul>\n<li><p><input disabled="" type="checkbox"> open</p>\n</li>\n<li><p><input checked="" disabled="" type="checkbox"> done</p>\n</li>\n</ul>\n')
  })
})

describe('renderMarkdown URL code spans (JF-1200)', () => {
  it('links a code span that holds only a URL, in a new tab as a bare URL opens', () => {
    expect(renderMarkdown('Go to `https://example.com/a?b=1&c=2` now.', 7)).toBe(
      '<p>Go to <a href="https://example.com/a?b=1&amp;c=2" target="_blank" rel="noopener noreferrer">'
      + '<code>https://example.com/a?b=1&amp;c=2</code></a> now.</p>\n')
  })

  it('leaves a code span that only contains a URL as plain code', () => {
    expect(renderMarkdown('Run `curl https://example.com` first.', 7))
      .toBe('<p>Run <code>curl https://example.com</code> first.</p>\n')
  })

  it('leaves a code span with another scheme as plain code', () => {
    expect(renderMarkdown('`ftp://example.com/f` and `javascript:alert(1)`', 7))
      .toBe('<p><code>ftp://example.com/f</code> and <code>javascript:alert(1)</code></p>\n')
  })

  it('keeps a URL code span that is already a link\'s text inside that one link', () => {
    expect(renderMarkdown('[`https://example.com`](https://example.com/docs)', 7)).toBe(
      '<p><a href="https://example.com/docs" target="_blank" rel="noopener noreferrer">'
      + '<code>https://example.com</code></a></p>\n')
  })

  it('leaves a fenced block that holds only a URL a code block', () => {
    expect(renderMarkdown('```\nhttps://example.com\n```', 7)).toBe(
      '<div class="code-block"><button type="button" class="code-copy">Copy</button>'
      + '<pre tabindex="0"><code>https://example.com\n</code></pre>\n</div>')
  })
})
