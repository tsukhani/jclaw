import { describe, it, expect, afterEach, onTestFinished, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import Guide from '~/pages/guide.vue'
import GuideRenderer from '~/components/guide/GuideRenderer.vue'
import { guideGroups, sections } from '~/components/guide/sections'

/**
 * In-app User Guide coverage.
 *
 * The page is fully client-side (no /api fetches) and renders each
 * section from a bundled markdown source. Tests focus on:
 *
 *   - the TOC mirrors the registered sections (registry → DOM contract);
 *   - each section emits its data-section-id sentinel so the
 *     IntersectionObserver and deep-link scroll can find it;
 *   - the markdown renderer produces namespaced anchor ids
 *     (`<section-id>-<slug>`) so deep links stay stable across sections;
 *   - `:::tip` / `:::gotcha` / `:::note` containers become callout chips
 *     with the expected class and test id;
 *   - the page never hits `/api` on initial load.
 *
 * jsdom doesn't provide IntersectionObserver, so the page's guard skips
 * observing and the active highlight defaults to the first registered
 * section — the same cold-load behavior the operator sees.
 */

// The page itself calls no API, but the cases below navigate, and any
// navigation runs the global auth middleware — which probes /api/config and
// redirects to /login (dropping the fragment) when it cannot reach it. Merely
// registering the endpoint causes no request, so the "no API calls" case that
// mounts without navigating is unaffected.
registerEndpoint('/api/config', () => ({ entries: [] }))

describe('User Guide page', () => {
  afterEach(() => {
    vi.restoreAllMocks()
  })

  // The guide scrolls the layout's <main>, which component tests don't mount: give the page one, in the document so
  // focus can move, recording the scroll call jsdom does not implement.
  async function mountInMain(route = '/guide') {
    const main = document.body.appendChild(document.createElement('main'))
    onTestFinished(() => main.remove())
    const scrollTo = vi.fn()
    main.scrollTo = scrollTo as unknown as typeof main.scrollTo
    const component = await mountSuspended(Guide, { route, attachTo: main.appendChild(document.createElement('div')) })
    await flushPromises()
    const scrollMain = async (top: number) => {
      main.scrollTop = top
      main.dispatchEvent(new Event('scroll'))
      await flushPromises()
    }
    const backToTop = () => component.find('[data-testid="guide-back-to-top"]')
    return { main, component, scrollTo, scrollMain, backToTop }
  }

  it('pads the bottom of <main> while the guide is open, and only then', async () => {
    const { main, component } = await mountInMain()

    // jsdom lays nothing out, so pin the scroll padding a browser honours when Tab scrolls a link up from below.
    expect([...main.classList]).toEqual(['scroll-pb-16'])

    // <main> is the layout's: every other page keeps its own scrolling.
    component.unmount()
    expect([...main.classList]).toEqual([])
  })

  it('renders one TOC entry per registered section', async () => {
    const component = await mountSuspended(Guide)
    await flushPromises()
    for (const s of sections) {
      const item = component.find(`[data-testid="guide-toc-item-${s.id}"]`)
      expect(item.exists()).toBe(true)
      expect(item.text()).toBe(s.navTitle ?? s.title)
    }
  })

  it('groups the contents list under the same headings, in the same order, as the registry', async () => {
    const component = await mountSuspended(Guide)
    await flushPromises()
    const lists = component.findAll('nav ul').map(ul => ({
      label: ul.element.previousElementSibling?.textContent?.trim(),
      ids: ul.findAll('button').map(b => b.attributes('data-testid')!.replace('guide-toc-item-', '')),
    }))
    expect(lists).toEqual(guideGroups.map(g => ({ label: g.label, ids: g.sections.map(s => s.id) })))
  })

  it('writes the section into the URL when a TOC entry is picked', async () => {
    const component = await mountSuspended(Guide, { route: '/guide' })
    await flushPromises()
    const router = useRouter()

    await component.find('[data-testid="guide-toc-item-prompts"]').trigger('click')

    // Without this the address bar stays at a bare /guide however far the
    // reader navigates, so there is nothing to copy or bookmark.
    await vi.waitFor(() => expect(router.currentRoute.value.hash).toBe('#prompts'))
  })

  it('scrolls to the top, highlights the first section and clears the fragment when Back to top is pressed', async () => {
    const { component, scrollTo, scrollMain, backToTop } = await mountInMain('/guide#tasks')
    const router = useRouter()
    await scrollMain(500)

    await backToTop().trigger('click')

    expect(scrollTo).toHaveBeenCalledWith({ top: 0, behavior: 'smooth' })
    const active = component.findAll('[aria-current="true"]').map(el => el.attributes('data-testid'))
    expect(active).toEqual(['guide-toc-item-getting-started'])
    // A URL still naming a section is wrong to copy once the reader is at the
    // top of the guide.
    await vi.waitFor(() => expect(router.currentRoute.value.hash).toBe(''))
    expect(router.currentRoute.value.path).toBe('/guide')
  })

  it('moves focus to the page title when Back to top is pressed from the keyboard', async () => {
    const { component, scrollMain, backToTop } = await mountInMain()
    await scrollMain(500)
    ;(backToTop().element as HTMLElement).focus()
    expect(document.activeElement).toBe(backToTop().element)

    await backToTop().trigger('click')

    // The button unmounts once the reader is back at the top, which would drop focus to <body>.
    const title = component.find('h1').element
    expect(title.textContent?.trim()).toBe('User Guide')
    expect(document.activeElement).toBe(title)
  })

  it('leaves focus where it was when Back to top is pressed with the mouse', async () => {
    const { component, scrollMain, backToTop } = await mountInMain()
    await scrollMain(500)
    const tocItem = component.find('[data-testid="guide-toc-item-chat"]').element as HTMLElement
    tocItem.focus()

    const press = new MouseEvent('mousedown', { bubbles: true, cancelable: true })
    backToTop().element.dispatchEvent(press)
    await backToTop().trigger('click')

    // Cancelling the press is what stops a browser from focusing the button.
    expect(press.defaultPrevented).toBe(true)
    expect(document.activeElement).toBe(tocItem)
  })

  // jsdom applies no media or container queries, so where she stands at each width can only be checked in a browser.
  it('renders one Clawdia, as a picture rather than a control', async () => {
    const component = await mountSuspended(Guide)
    await flushPromises()

    const clawdias = component.findAll('img[src="/clawdia-reading.webp"]')
    expect(clawdias).toHaveLength(1)
    expect(clawdias[0]!.attributes('alt')).toBe('')
    expect(clawdias[0]!.element.closest('button')).toBeNull()
  })

  it('highlights the owning section when the URL names a heading inside it', async () => {
    const component = await mountSuspended(Guide, { route: '/guide#subagents-background-results' })
    await flushPromises()

    const active = component.findAll('[aria-current="true"]').map(el => el.attributes('data-testid'))
    expect(active).toEqual(['guide-toc-item-subagents'])
  })

  it('resolves a fragment to the longest matching section id, not the first', async () => {
    // `subagents-tasks-reminders` is prefixed by `subagents`, which sorts
    // earlier, so first-prefix-wins highlighted `subagents` instead. Asserted
    // on the highlight rather than the URL: nothing rewrites the fragment, so a
    // URL assertion would hold whether or not the resolution is right.
    const component = await mountSuspended(Guide, { route: '/guide#subagents-tasks-reminders' })
    await flushPromises()

    const active = component.findAll('[aria-current="true"]').map(el => el.attributes('data-testid'))
    expect(active).toEqual(['guide-toc-item-subagents-tasks-reminders'])
  })

  it('emits a section sentinel for every registered section', async () => {
    const component = await mountSuspended(Guide)
    await flushPromises()
    // The IntersectionObserver and deep-link scroll both look up
    // `[data-section-id="..."]`; missing sentinels break navigation
    // without obvious symptoms, so we assert presence explicitly.
    for (const s of sections) {
      const sentinel = component.find(`[data-section-id="${s.id}"]`)
      expect(sentinel.exists()).toBe(true)
    }
  })

  it('namespaces heading anchors by section id', async () => {
    const component = await mountSuspended(Guide)
    await flushPromises()
    const html = component.html()
    // The explicit `{#background-results}` marker in subagents.md.
    expect(html).toContain('id="subagents-background-results"')
    // A heading with no marker takes its slug.
    expect(html).toContain('id="agents-create-an-agent"')
    // The Laya card and the Model Router's Laya hint both link here.
    expect(html).toContain('id="settings-providers-laya-limits"')
    // The Baseten card links here.
    expect(html).toContain('id="settings-providers-baseten-data"')
  })

  it('emits a font-weight rule for guide links', async () => {
    // Regression: links inside `**...**` got bold weight via inheritance
    // from <strong>, while inline-paragraph links rendered at body
    // weight — visibly inconsistent across the guide. The renderer's
    // scoped style block must include a font-weight declaration on
    // `.guide-section a` so every link is bold regardless of its
    // surrounding markdown context. Vite's `?raw` query gives us the
    // source as a string — same trick the section registry uses for
    // markdown sources.
    const rendererSrc = (
      await import('../components/guide/GuideRenderer.vue?raw')
    ).default as string
    expect(rendererSrc).toMatch(/\.guide-section a\s*\{[^}]*font-weight:\s*\d/)
  })

  it('does not stack prose-chat styles onto the guide article', async () => {
    // Regression: the wrapper used to carry both `prose-chat` and
    // `guide-section`. Both stylesheets define `.<class> a { color: ... }`
    // at identical specificity, so source order decided the winner —
    // the chat one (loaded second) silently overrode the guide's emerald
    // anchor color with neutral grey. Only `guide-section` is correct.
    const component = await mountSuspended(Guide)
    await flushPromises()
    const article = component.find('.guide-section')
    expect(article.exists()).toBe(true)
    expect(article.classes()).not.toContain('prose-chat')
  })

  it('renders headings that immediately follow callouts as <h2>', async () => {
    // Regression: a greedy `\s*` in the callout closing fence used to
    // consume the blank line after `:::`, which made marked treat the
    // next heading as continuation of the callout's HTML block. The
    // headings then rendered as literal `## Heading` text in the prose.
    // Probe one heading from each section that follows a callout — none
    // of them must appear as literal markdown anywhere in the document.
    const component = await mountSuspended(Guide)
    await flushPromises()
    const html = component.html()
    // No raw `## ` should survive into the rendered DOM. The space
    // suffix is important — bare `##` inside code blocks is fine; this
    // probe targets only line-leading ATX-heading-shape text that got
    // through the parser unrendered.
    expect(html).not.toMatch(/(^|>)\s*##\s+\w/m)
    // Each of these headings comes right after a callout in its page.
    expect(html).toContain('id="chat-attachments"')
    expect(html).toContain('id="settings-security-shell-execution"')
    expect(html).toContain('id="tasks-timezones"')
  })

  it('renders callouts as styled chips with their variant class', async () => {
    const component = await mountSuspended(Guide)
    await flushPromises()
    const html = component.html()
    expect(html).toContain('guide-callout-tip')
    expect(html).toContain('guide-callout-gotcha')
    expect(html).toContain('guide-callout-note')
    // testid is preserved through DOMPurify so existing addressing keeps
    // working for downstream tests that target a specific callout.
    expect(component.find('[data-testid="guide-callout-tip"]').exists()).toBe(true)
  })

  it('renders body content from the .md sources', async () => {
    const component = await mountSuspended(Guide)
    await flushPromises()
    const text = component.text()
    // A representative line from each .md source — guards against an
    // import path going wrong without anyone noticing.
    expect(text).toContain('JClaw lets you build AI agents')
    expect(text).toContain('Reply was truncated by the model')
    expect(text).toContain('task_manager')
  })

  it('renders without making any API calls', async () => {
    const fetchSpy = vi.spyOn(globalThis, 'fetch')
    await mountSuspended(Guide)
    await flushPromises()
    const apiCalls = fetchSpy.mock.calls.filter((call) => {
      const url = String(call[0] ?? '')
      return url.includes('/api/')
    })
    expect(apiCalls).toEqual([])
  })

  it('puts Back to top at the right edge of <main>, outside the reading column, named "Back to top" at every width', async () => {
    const { scrollMain, backToTop } = await mountInMain()
    await scrollMain(500)

    const button = backToTop()
    const row = button.element.parentElement as HTMLElement
    // jsdom lays nothing out, so pin what places it: a row spanning the page root, packed to its right edge.
    expect(row.closest('.max-w-3xl')).toBeNull()
    expect(row.parentElement?.classList.contains('@container')).toBe(true)
    expect(row.classList.contains('justify-end')).toBe(true)
    // Below 72rem only the arrow shows; the label stays the button's name and its tooltip.
    expect(button.text()).toBe('Back to top')
    expect(button.find('span').classes()).toEqual(['sr-only', '@6xl:not-sr-only'])
    expect(button.attributes('title')).toBe('Back to top')
  })

  it('shows Back to top only once the reader is more than 8px from the top', async () => {
    const { scrollMain, backToTop } = await mountInMain()
    expect(backToTop().exists()).toBe(false)

    await scrollMain(8)
    expect(backToTop().exists()).toBe(false)

    await scrollMain(9)
    const button = backToTop()
    expect(button.element.tagName).toBe('BUTTON')
    expect(button.attributes('type')).toBe('button')
    expect(button.text()).toBe('Back to top')

    await scrollMain(0)
    expect(backToTop().exists()).toBe(false)
  })

  it('mounts cleanly with an unknown URL hash', async () => {
    // Hard-refresh on /guide#some-unknown-anchor must still render —
    // falling back silently to the first section.
    const component = await mountSuspended(Guide)
    await flushPromises()
    expect(
      component.find('[data-testid="guide-toc-item-getting-started"]').exists(),
    ).toBe(true)
  })
// Every test mounts the whole Guide page with its bundled markdown — the slowest
// in the suite (~500ms). The pre-push hook runs them beside the backend suite,
// where one hit 5.9s against the 5s default. Headroom for contention, not a budget.
}, 20_000)

describe('User Guide tables', () => {
  const PROSE = 'How many tool rounds one turn may run before the agent has to stop and answer.'
  const render = (content: string) => mountSuspended(GuideRenderer, { props: { sectionId: 't', content } })
  const held = (component: Awaited<ReturnType<typeof render>>) =>
    component.findAll('th, td').map(cell => cell.find('.guide-cell-held').exists())

  it('holds the short columns of a table and leaves its prose column to wrap', async () => {
    const component = await render(`| Key | Default | Meaning |\n|---|---|---|\n| \`chat.maxToolRounds\` | \`10\` | ${PROSE} |\n`)

    expect(held(component)).toEqual([true, true, false, true, true, false])
    expect(component.find('.guide-table > table').exists()).toBe(true)
    expect(component.find('.guide-table').classes()).not.toContain('guide-table-two-prose')
  })

  it('lets a held config key break after a dot', async () => {
    const component = await render(`| Key | Meaning |\n|---|---|\n| \`chat.maxToolRounds\` | ${PROSE} \`chat.other\` |\n`)

    // Asserted after DOMPurify, which would drop a tag it does not allow.
    const [key, inProse] = component.findAll('td code').map(code => code.element.innerHTML)
    expect(key).toBe('chat.<wbr>maxToolRounds')
    expect(inProse).toBe('chat.other')
  })

  it('gives a table with two prose columns the larger reserve', async () => {
    const component = await render(`| Icon | Appears when | Effect |\n|---|---|---|\n| Run once | ${PROSE} | ${PROSE} More. |\n`)

    expect(held(component)).toEqual([true, false, false, true, false, false])
    expect(component.find('.guide-table').classes()).toContain('guide-table-two-prose')
  })

  it('holds nothing in a table with three prose columns', async () => {
    const component = await render(`| | A | B | C |\n|---|---|---|---|\n| Who decides | ${PROSE} | ${PROSE} | ${PROSE} More. |\n`)

    expect(component.find('.guide-cell-held').exists()).toBe(false)
  })

  it('holds every Field cell of the app manifest table', async () => {
    // The reported case: `version`, `creator` and `description` each broke across two lines.
    const component = await mountSuspended(Guide)
    await flushPromises()

    const rows = component.find('[data-section-id="apps"] table').findAll('tr')
    expect(rows.length).toBeGreaterThan(8)
    for (const row of rows) expect(row.find(':first-child > .guide-cell-held').exists()).toBe(true)
  })

  it('sizes a held cell to its content', async () => {
    // jsdom lays nothing out, so this pins the declaration that keeps the cell on one line.
    const rendererSrc = (await import('../components/guide/GuideRenderer.vue?raw')).default as string
    expect(rendererSrc).toMatch(/\.guide-cell-held\s*\{[^}]*width:\s*max-content/)
  })
})
