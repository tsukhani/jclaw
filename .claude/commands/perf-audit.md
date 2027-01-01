---
description: Measure Core Web Vitals (LCP, CLS, FCP, TTFB, INP), when data arrives and whether an open tab leaks memory, for every JClaw page on the running prod instance. Proposes fixes only where a metric is not good, for the user to choose from.
argument-hint: "[leaks]  or  [pages to scope, optional — e.g. chat tasks settings]"
---

# Frontend rendering-performance audit

Measure **Core Web Vitals** across the JClaw Nuxt frontend, page by page, against the **running production instance**. Produce a verdict table, then propose remediation **only for metrics that actually fail**. Use `/usr/bin/git` for every git invocation (project convention).

**Scope:** `$ARGUMENTS` — if empty, audit every page. **`leaks` alone** runs only the memory check (Phase 1 step 9): do Phase 0 steps 1 and 2, then that step, and report its result alone. It needs no sign-in by the user and takes about 5 minutes.

## The rule that governs this whole skill

**A page whose metrics are all inside "good" is a finding of "good" — not a starting point for optimization.** Say so plainly, move on, and propose nothing for it. Do not invent work on a healthy page: no speculative micro-optimizations, no "could be faster" rows, no remediation table with nothing in it. If every page passes, the deliverable is one short paragraph saying exactly that, plus the numbers.

Remediation is proposed **only** for a metric measured outside the Good band in the table below, for a console error (Phase 1 step 8), or for a memory leak (Phase 1 step 9): the last two are defects whatever the page's speed.

## Thresholds (Google Core Web Vitals)

| Metric | Good | Needs improvement | Poor |
| --- | --- | --- | --- |
| **LCP** Largest Contentful Paint | ≤ 2500 ms | ≤ 4000 ms | > 4000 ms |
| **CLS** Cumulative Layout Shift | ≤ 0.1 | ≤ 0.25 | > 0.25 |
| **INP** Interaction to Next Paint | ≤ 200 ms | ≤ 500 ms | > 500 ms |
| **FCP** First Contentful Paint | ≤ 1800 ms | ≤ 3000 ms | > 3000 ms |
| **TTFB** Time to First Byte | ≤ 800 ms | ≤ 1800 ms | > 1800 ms |
| **Data in** (this skill's own; Phase 1 step 4) | ≤ 2500 ms | ≤ 4000 ms | > 4000 ms |

These bands are calibrated for real-world networks and mid-range devices. Measured on localhost against a warm JVM, LCP and TTFB will be *far* inside Good on every page — that is expected and is not a reason to hunt for problems.

**Data in** is not a Web Vital. It borrows LCP's bands because it measures what LCP would have, had the page's data been its largest paint. On most JClaw pages LCP lands on a static subtitle or header within ~100 ms, so a slow data call never reaches LCP. On 2026-12-04, `/agents/main` scored a 108 ms LCP while its workspace tree arrived at 4.9 s.

**Memory has two results, flat or leaking.** A page leaks when the last two rounds of the check both grew by more than one of these limits:

| Growth | JavaScript heap | DOM nodes | Event listeners |
| --- | --- | --- | --- |
| per visit (left and opened again) | 50 KB | 5 | 1 |
| per hour left open | 1,024 KB | 100 | 10 |

Healthy pages set the limits: on 2027-01-01 the last round of all 64 kept 0 nodes and 0 listeners, at most 22 KB per visit and at most 369 KB per hour.

---

## Phase 0 — Setup, and proving the harness works

1. **Measure the prod instance on :9000, not a dev server.** Dev-mode Nuxt serves unminified modules and compiles routes on demand; its numbers describe the dev server, not what an operator experiences. `./jclaw.sh status` confirms prod is up. If it isn't, ask the user before starting it.

2. **Confirm the served build matches the source.** Prod serves a *prebuilt* SPA from `public/spa/`, so a source change that hasn't been rebuilt is invisible to every measurement you take:
   ```bash
   stat -f "spa:    %Sm" public/spa/index.html
   stat -f "newest: %Sm" $(find frontend/pages frontend/components frontend/composables frontend/layouts -type f -newer public/spa/index.html | head -1)
   ```
   If any frontend source is newer than `public/spa/index.html`, you are measuring stale code. Say so and stop — rebuilding means restarting :9000, which needs the user's approval (Phase 3).

3. **Authenticate by asking the user, not by handling credentials.** Every page except `/login` and `/setup-password` is session-gated. Open `http://localhost:9000/` in Chrome DevTools MCP; if it lands on `/login`, ask the user to sign in in that window and confirm when done. Never read the admin password out of H2 or ask them to paste it.

4. **Keep the audit's own input out of the field metrics.** `plugins/web-vitals.client.ts` reports every interaction to the browser channel's field data unless `navigator.webdriver` is true, so an audit's scripted clicks would count as the operator's. Read `navigator.webdriver` in the measuring browser with `evaluate_script`. The DevTools MCP's Chrome sets it, but the Playwright MCP's browser did not on 2026-12-22, and that audit's first runs wrote 7 INP rows and 2 warnings in `/logs`, among them its own 300 ms test button on `/channels`. Where it is false, put `Object.defineProperty(Navigator.prototype, 'webdriver', { get: () => true, configurable: true })` first in every navigation's `initScript`: the plugin reads it once, as the app starts. Note the time before the first scripted interaction. At the end, `GET /api/metrics/latency/rows?since=<that time>&channel=browser` must have no `inp` segment, or one whose `count` is 0, and `GET /api/logs?category=browser&limit=50` must list nothing since then; otherwise say which rows the audit wrote, since only the operator decides whether they go.

5. **Warm the JVM before the first measurement.** A freshly restarted backend has no JIT warmup, and a cold endpoint measured 1642 ms against 619 ms warm — a 2.6× false-bad that looks exactly like a regression:
   ```bash
   for i in 1 2 3 4 5; do curl -s -o /dev/null http://localhost:9000/api/status; done
   ```
   Then load the page once and discard that load before recording.

6. **Validate the measuring harness against a case whose answer you already know, before trusting any number it produces.** This is not optional ceremony — every harness in this area has a silent-zero failure mode:
   - A layout-shift probe that appends a tall element *below the fold* reports **0**, because CLS only counts elements in the viewport. Insert above visible content and confirm you get a non-zero score before believing a zero elsewhere.
   - A green from a quality gate that prints nothing (`pnpm typecheck`) proves nothing until you have seen it fail. Inject a deliberate error once, watch it report, revert.
   - A trace whose "exit code 0" came from the last command in a pipe (`… | tail`) is not the tool's exit code.
   - The INP observer below reports nothing for an interaction it never saw. Append a button whose click handler busy-waits 300 ms, click it with the MCP `click` tool, and confirm an entry of at least 300 ms before believing a fast page.
   - The console read in Phase 1 step 8 returns an empty list for a page that logged nothing and for one it never captured alike. Plant `console.error`, `console.warn`, a `setTimeout` throw and a `Promise.reject` with `evaluate_script` and confirm `list_console_messages` returns all four, the last two as `error` (`Uncaught …`), before believing a clean page.
   - Playwright's `page.route` turns the browser cache off and delays each file it handles, so a page served through it is not an ordinary load: a chat that never jumped without it jumped in 6 loads of 10 under it. Compare two builds only with both served that way.
   - The memory check plants a leak of its own in each mode, `a planted leak is seen, per visit` and `per hour`. If either fails, the check is blind and its other results mean nothing.
   - The data-arrival timing in Phase 1 step 4 reports early for data that never came. Add `setTimeout(() => document.querySelector('main').append('x'.repeat(1000)), 1000)` and `setTimeout(() => fetch('/api/logs?limit=1'), 1500)` to a page's `initScript`, and confirm content complete reads about 1,000 ms and last API about 1,500 ms (1,015 and 1,514 on 2026-12-04). Fetch a URL the page does not call itself, so `/api/logs?limit=1` on any page but `/logs`: the timing keeps only each URL's first call, and the layout calls `/api/status` at about 50 ms, so a probe on that read 131 ms instead of 1,500 on 2026-12-22.

---

## Phase 1 — Measure

For each page in scope (build the list as Routes, at the bottom, says):

1. **Navigate first, then trace.** `performance_start_trace` with `reload: true, autoStop: true` records a full navigation. A trace prints about 5 KB per sample, which adds up to a lot of output over 60-odd samples. Buffered `PerformanceObserver`s give the same four numbers in one line: `largest-contentful-paint`, `layout-shift` summed over session windows (gaps over 1 s or windows over 5 s), `paint`, and the `navigation` entry's `responseStart`. Before switching to them, check that they match a trace of the same load.
2. **Take at least 3 samples per page and report the median.** Single traces vary widely — the same unchanged page measured 112, 154, 155, 160, 162 and 168 ms LCP across one session. One sample is an anecdote.
3. **Record LCP (with its TTFB / render-delay split), CLS, FCP, and TTFB.** The LCP breakdown is what separates "the server was slow" from "the page rendered nothing while it waited" — a 3 ms TTFB with a 763 ms render delay is a client-side blocking problem, not a backend one.
4. **Time when the page's data arrives, in the same samples.** Record two numbers:
   - **Content complete:** the first frame at which `main`'s text reaches 90% of its final length.
   - **Last API:** the latest `responseEnd` among the page's own `/api/` calls.

   Take the larger of the two as the sample's **Data in**. Add this sampler to the `initScript`:
   ```js
   window.__cr = [];
   (function s() { const m = document.querySelector('main'); const n = m ? m.textContent.length : 0;
     const l = window.__cr.at(-1); if (!l || l[1] !== n) window.__cr.push([Math.round(performance.now()), n]);
     if (performance.now() < 6000) requestAnimationFrame(s); })();
   ```
   Then read the timing after the page has settled:
   ```js
   async () => {
     await new Promise(r => setTimeout(r, Math.max(0, 5000 - performance.now())));
     const fin = document.querySelector('main')?.textContent.length ?? 0;
     const content = window.__cr.find(([, n]) => n >= 0.9 * fin)?.[0];
     const firsts = new Map();  // first call per URL; the 5 s polls repeat
     for (const r of performance.getEntriesByType('resource')) {
       const u = new URL(r.name), k = u.pathname + u.search;
       if (k.startsWith('/api/') && ['fetch', 'xmlhttprequest'].includes(r.initiatorType)
           && r.startTime < 3000 && !firsts.has(k)) firsts.set(k, r);
     }
     const last = [...firsts.values()].sort((a, b) => b.responseEnd - a.responseEnd)[0];
     const url = last && new URL(last.name);
     return { content, api: last && Math.round(last.responseEnd), lastPath: url && url.pathname + url.search };
   }
   ```
   The calls are told apart by path and query, so a page that reads one path twice for different data has both reads timed: `/agents/main` reads its workspace tree's rows (`?sizes=false`) and its folder sizes as two calls to the same path.
   **Resource Timing has no entry for a request still in flight.** If the page still shows a loading state at 5 s, poll until the entry appears. Missing that is how the first pass reported `/agents/main` at 205 ms while its workspace tree was still in flight; it landed at about 4.7 s. For a slow call, split `requestStart − startTime` (queued for a connection) from `responseStart − requestStart` (server time). Queueing is Chrome's six-connections-per-host limit on :9000, which the operator ruled a browser limit; server time is the app's.
5. **Measure INP by driving the page's scripted interactions** (table below) — every page that has one, not only the obvious ones. INP is the slowest interaction, so a page nobody interacted with has no INP at all. Install an Event Timing observer as `initScript` on the navigation:
   ```js
   window.__ix = new Map();
   new PerformanceObserver((list) => {
     for (const e of list.getEntries()) {
       if (!e.interactionId) continue;
       const prev = window.__ix.get(e.interactionId);
       if (!prev || e.duration > prev.duration)
         window.__ix.set(e.interactionId, { type: e.name, duration: e.duration, target: e.target?.tagName });
     }
   }).observe({ type: 'event', durationThreshold: 16, buffered: true });
   ```
   Drive each interaction with the MCP input tools (`click`, `press_key`, `type_text`), never `dispatchEvent`: only real input gets an `interactionId`. Wait ~500 ms, then read `[...window.__ix.values()]`. The page's INP for a sample is the slowest entry; report the median over three reloads, and name the interaction that set it. Durations arrive rounded to 8 ms.
   - **Read Event Timing only through the observer.** `performance.getEntriesByType('event')` logs Chrome's "Deprecated API for given entry type" warning on the page, and the console read in step 8 then reports a warning the app never produced.
   - **Work done after the handler is not in INP.** A debounced filter runs as its own task after the keystroke has painted. Add a `longtask` observer (`{ type: 'longtask', buffered: true }`) next to the Event Timing one. A long task shows the worst input delay that the *next* keystroke could meet.

   | Page | Scripted interactions (read-only — never submit, save or delete) |
   | --- | --- |
   | `/` | Chat Performance: switch Table → Chart, change the window 7d → 30d |
   | `/chat` | Type 20 characters into the composer (do not send); open the agent picker |
   | `/conversations` | Type into the filter bar; sort by a column header |
   | `/agents/main` | The folder rows and the filter box come with `GET /api/agents/{id}/workspace-tree?sizes=false`, and each folder's size and date with the same path's counted read, which serves the folder counts JClaw keeps. The first counted read after a restart walks the whole workspace (2.5 s at 247k entries on 2026-12-22), which the warm-up load in Phase 0 absorbs; report it apart if it lands in a sample. Wait for both, until the header no longer says "Counting sizes…". Then type `md` into "Filter files and folders" and expand a folder row by its name button, never the **Delete folder** button beside it |
   | `/settings` | Switch section: LLM Providers, then Model Router (scroll it into view first: it sits below the viewport inside the sticky section nav) |
   | `/tasks` | Toggle Table ↔ Calendar; step the calendar to next month |
   | `/logs` | Change the level filter with the keyboard: focus the select (Shift+Tab from the search box) and type `w`, since a native `<select>` on macOS ignores ArrowDown and Enter sent by `press_key`. Then type into the search box |
   | `/skills`, `/memories` | Type into the page's filter box |
   | `/tools` | Expand all, then collapse one card |
   | `/scrapes/new` | Type an address into the first field, then clear it (never start the job) |
   | `/mcp-servers` | Expand a server's tools list (not its enable switch, which writes) |
   | `/guide` | Click a table-of-contents entry |
   | any page | `Control+k`, type `set`, `Escape` (the command palette) |

   A filter you typed into resets on reload on every page above, so each sample starts clean. Clear any text you typed into `/chat`'s composer before leaving it.

6. **Read the field INP too.** The SPA reports real interactions through `web-vitals` (`plugins/web-vitals.client.ts`), with `reportAllChanges`, so each report's time is the interaction's own.
   - `GET /api/metrics/latency/rows?since=<ISO>&channel=browser` returns the percentiles under `segments.inp`; the Dashboard's Chat Performance shows the same with channel **browser**.
   - `GET /api/logs?category=browser&limit=50`, or `/logs` with category **browser**, lists every interaction over 200 ms with its route, target and input/processing/presentation split.

   Fetch both from the signed-in page. Report the 7-day percentiles, and every listed entry with its date, *older ones included*: on 2026-12-04 the 7-day window was clean, while three weeks earlier `/chat` had logged 20 composer keystrokes at 224–904 ms. **A large input delay means the main thread was busy with other work when the key went down**, so the slow code is not the handler the entry names. The live H2 can be queried read-only (AGENTS.md) to see what the page was doing at that moment, for example matching the entry's time against `message` rows to tell a reply that was streaming apart from a new chat's first send. The field data finds slow interactions nobody scripted; the scripted run catches regressions on known-heavy ones. Report both, labelled.
7. **Capture the network waterfall** (`list_network_requests`, or `performance.getEntriesByType('resource')`) for any page whose LCP or Data in is not Good. Request *start* times matter as much as durations: requests that begin only after an earlier one finished reveal a serialization the durations alone hide.
8. **Read the console after every sample, before the next reload**: `list_console_messages` with `types: ["error", "warn", "issue"]`, and again after the INP interactions. It holds only what was logged since the last navigation and a traced reload is one, so a single read after the third sample sees the third alone; `includePreservedMessages: true` returns the last three navigations merged, with nothing saying which sample logged what.
   - **A sample that logged an error may have measured a failure path.** A page whose API call failed or whose render threw paints an error or empty state, often faster than the real one, and records a fast LCP that describes nothing an operator sees. Check that the page rendered its real content (the LCP element, a viewport screenshot); if it did not, discard the sample, say so, and find out why before measuring again.
   - **A `Failed to load resource` line names the status, not the URL**: `list_network_requests` for the same navigation names the request.
   - **A 401 means the session lapsed**, and every sample since measured `/login`: the signed-out redirect logs a 401 from `/api/config` (seen 2026-12-04). Ask the user to sign in again, per Phase 0 step 3.
   - Prod is a minified build, so a stack names a hashed chunk, not a source file, and Vue's `[Vue warn]` lines never print here (`/wcag-audit` runs on a dev server and sees them). Reproduce an error on a dev server for its source line before proposing a fix for it.

9. **Check what the tab keeps in memory**, before the first speed sample or after the last one, since its six browsers would slow the samples:
   ```bash
   JCLAW_LEAK_CHECK=1 ./jclaw.sh e2e > <scratch file> 2>&1                                    # every page, about 5 minutes
   JCLAW_LEAK_CHECK=1 JCLAW_LEAK_PAGES=/chat,/logs ./jclaw.sh e2e > <scratch file> 2>&1       # only these
   ```
   It is `frontend/tests/e2e/leaks/page-memory.spec.ts`. The wrapper signs in with the password in `certs/.env`, as for the UAT suite, so you never read it. The check reads only: a page's own attempt to save is answered in the browser and listed as `blocked`. It takes its pages and Settings sections from the source, and opens the longest conversation and the first agent, skill and scrape, so a new page is covered and a new kind of record page fails until its list is named in `RECORDS`.
   - **Per visit:** the page is left and opened again inside the app, 10 times a round. This finds listeners, timers and components a page leaves behind.
   - **Per hour:** the page stays open while its clock runs on, 25 simulated minutes a round. Every timer fires and every poll is really answered. This finds lists and logs that only grow.
   - A page is measured for two rounds, and for up to six while it still grows, because caches fill first and then stop: a long chat kept 148 KB more on each early visit and 16 KB after 28.
   - **Read the `MEMORY` lines, not only the pass count.** Each gives the growth round by round, the heap held and the calls the page made. Few calls on a page that polls mean the page did not load. A skipped test had no record to open.
   - **A failed page is a leak until you show otherwise.** Rerun it alone with `JCLAW_LEAK_PAGES` first. Its message names the functions whose memory is still held, as `<KB> <function> <chunk>:<line>:<column>`: read that place in `public/spa/_nuxt/<chunk>`, then find it in `frontend/`. A listed function made the memory but may not be what holds it. For the holder, take a heap snapshot with the DevTools MCP before and after ten visits and follow what the new objects are retained by.
   - **Not covered**, and said so in the report: a reply streaming in, since the audit never sends; dialogs, menus and scrolling; live events beyond the seconds the check really takes; and memory outside the JavaScript heap, such as decoded images.

**Where a metric is outside Good, find the actual cause before proposing anything:**

- **Sample geometry per animation frame** to see what is really moving or resizing. This is the single most useful technique here:
  ```js
  window.__s = [];
  const grab = () => { const t = performance.now();
    window.__s.push({ t: Math.round(t), h: [...document.querySelectorAll(SELECTOR)]
      .map(e => Math.round(e.getBoundingClientRect().height)) });
    if (t < 2500) requestAnimationFrame(grab); };
  requestAnimationFrame(grab);
  ```
  Pass it as `initScript` to `navigate_page`, then collapse to the frames where the values changed. It finds causes that the trace only gestures at.

- **Read the CLS culprit list as a list of *impacted* elements — victims as well as causes.** An element can appear there simply because something above it moved. The tell that you fixed a victim rather than a cause is a near-zero change in the score: one fix moved CLS 0.0424 → 0.0413, which meant the element fixed was being pushed, not pushing. Sample the *ancestors and siblings* of the impacted element to find what actually moved.

- **`take_screenshot` with `fullPage: true` expands scroll containers**, so a capped, internally-scrolling panel photographs as if it were full height. Use viewport screenshots to judge layout, and `getBoundingClientRect()` for any number you intend to report.

### Pathologies this codebase has actually produced

Check for these directly — each was a real, measured defect here:

- **A top-level `await` in `<script setup>`** makes the page component async, so Nuxt suspends it and renders *nothing* — not even the skeleton — until every awaited promise settles. Two sequential awaits serialize into two waves. Grep for `await useFetch`, `await useAsyncData`, `await Promise.all` in `frontend/pages/**`. The fix is `useLazyFetch` / `useLazyAsyncData`, which several `frontend/components/settings/*` panels already document.
- **An uncached expensive backend endpoint on the critical path.** `/api/workspace/stats` walked 66k files per request (~600 ms) with no cache. Look for a slow API call whose response the page blocks on.
- **A per-entry check inside a recursive walk.** `GET /api/agents/{id}/workspace-tree` ran `WorkspacePathGuard.resolveContained` for every one of 150,119 entries. That is two `toRealPath` calls each, about 85% of a 4.4–6.8 s response: the walk alone took 1.1–1.5 s and Gson 53–112 ms (2026-12-04). Time the endpoint's parts with a standalone probe of the same walk, and check what is called once per entry.
- **An aggregate over an append-heavy table.** `/api/metrics/compression` scanned 552k rows of the 30-day window three times, for 2.1 s, because the pipeline records each compressed result again on every request that resends it: 8,555 distinct results, about 60 rows each. Run the endpoint's queries read-only on the live H2 with `since` moved a millisecond per run. H2 returns a cached result for an identical rerun, so a second run of the same query reads 0 ms and measures nothing.
- **A ref that defaults to its error state.** `apiOnline = ref(false)` made the layout paint a red "API is unreachable" banner on *every* load until `/api/status` answered — a false error, and a 41 px shift when it vanished. Look for `ref(false)` / `ref(null)` driving a `v-if` on an error or empty state, and gate it on a "have we actually checked yet" flag.
- **`pending` vs `status` on a lazy fetch.** A `useLazyFetch` sits at status `'idle'` with `pending === false` before it starts, so anything keyed off `!pending` fires immediately. Use `status`.
- **Content that pops in at its natural size.** Panels rendering header-only then expanding (137 px → 1349 px here). `frontend/composables/useStableHeight.ts` exists for exactly this: it reserves the viewer's last-known height and releases it when data lands.
- **A control that appears once data arrives**, growing its container — a data-gated view toggle grew two panel headers 52 → 55 px.
- **A `<select>` that widens when its options populate**, re-centering a `justify-center` flex cluster.

---

## Phase 2 — The report, and stop

Lead with the verdict table — every page in scope, whether or not it passed:

| Page | LCP (median) | CLS | FCP | TTFB | Data in (median, slowest call) | INP (median, interaction) | Memory (per visit / per hour) | Console (err / warn / issue) | Verdict |

Verdict is **Good** / **Needs improvement** / **Poor**, set by the worst individual metric, Data in included. The memory column says flat or leaking, with the last round's growth, and does not set the verdict: a leak gets its own row in the remediation table. The console column does not set it either; a sample discarded under Phase 1 step 8 is not in the medians, and the row says how many were. A Data in row whose cause is server time names the endpoint and its server time; one whose cause is queueing says so, since queueing is the browser's connection limit and gets no fix.

Then, **only if at least one metric is outside Good or a page leaks**, a remediation table for those only:

| # | Page | Metric | Measured | Target | Cause (as evidenced) | Remediation options |

- **Cause** must be something you observed — a waterfall entry, a per-frame geometry change, a culprit-list element you traced to its mover. Not a guess. If you could not establish the cause, say so and propose no fix for it.
- **Remediation options**: give the user a genuine choice where one exists, with the trade-off stated, rather than a single verdict. Layout-shift fixes in particular have distinct end states — reserve the space (which may mean internal scrolling), delay the render, or remember the previous size — and they look different on screen. Say which you recommend and why.

Then, **only if a page logged a console error**, a console table, whether or not that page's metrics pass:

| # | Page | Message | When (sample, interaction) | Cause (as evidenced) | Remediation options |

Number it on from the remediation table. One row per distinct message, naming every page that logged it. The same evidence rule applies: no established cause, no fix. The signed-out `/api/config` 401 is expected and gets no row. Warnings and issues get no table: list each distinct one once, as an observation with no fix attached, the way the outlier note below is. An `issue` about a form field or its label belongs to `/wcag-audit`; name it as such.

Close with: pages covered, as a count against the listings under Routes, pages skipped and why, console messages by type across all pages, the field INP from the browser channel over the last 7 days and every older entry over 200 ms that `/api/logs` still lists, and **what you could not measure** (a page with no scripted interaction, dynamic routes with no id, anything the app's state prevented).

**If every page is Good, none leaks and none logged an error, that closing paragraph is the whole deliverable.** Say the numbers, say they pass, propose nothing.

One factual observation is allowed even when everything passes, and only as an observation: if a page's LCP or Data in exceeds roughly **3× the median of its peers** while still inside Good, note the outlier and its number in a single sentence. This is worth knowing — the Dashboard's 766 ms LCP was comfortably "good" and still five times its siblings, and it was the user-visible complaint that started this work. **Do not attach a proposed fix to it, and do not enter it in the remediation table.** If the user wants it pursued, they will say so.

Then **stop and ask which rows to act on.** Make no edits until they choose.

---

## Phase 3 — Apply approved fixes

Only the rows the user named.

1. **Work in the primary tree, not a worktree.** Unlike `/wcag-audit`, this skill's verification requires prod-mode measurement, and there is exactly one prod instance. A worktree's dev server cannot confirm a production number. Commits stay local; nothing is pushed.
2. Apply the approved fixes.
3. **Gate before rebuilding:**
   ```bash
   cd frontend && pnpm lint && pnpm stylelint && pnpm typecheck && pnpm test
   ```
4. **Ask before rebuilding and restarting.** `./jclaw.sh restart` rebuilds the SPA and precompiles the backend, and the instance may be serving live work. A prior approval covers one restart, not all of them.
5. **Re-measure exactly as in Phase 1** — same page, same sample count, warm JVM, and re-check that `public/spa/index.html` is now newer than the sources you changed. Report before/after per row.
6. **Verify you did not break what the change touched.** A fix that alters an error path is the dangerous case: gating the offline banner meant confirming it still appears when the backend is genuinely down (stop the backend, watch it return, restart). A regression in an error path is silent by definition.
7. **Commit locally**, one commit per coherent fix. The GitHub mirror is public, so the body is a published artifact: state the measured before/after, the cause, and what was deliberately left alone. Never push or merge — that is the user's call via `/deploy`.

---

## Hard rules

- **Good is a result, not a prompt to optimize.** No remediation for a metric inside its Good band. No empty remediation tables.
- **A leak needs growth in two rounds running.** One round of growth is a cache filling, and a green page means nothing unless both planted leaks were seen.
- **Measure prod on :9000.** Dev-server numbers are not production numbers, and a stale `public/spa` means you are measuring code that is not in the tree.
- **Warm the JVM first**, and discard the first load after any restart.
- **Three samples minimum per page, report the median.** One trace is noise.
- **INP comes from real input on the scripted interactions**, never from `dispatchEvent`, and never from an interaction that writes.
- **Validate the harness against a known-answer case before trusting a zero.**
- **Time the data, not only the paint.** An LCP on a static subtitle says nothing about a list that arrives five seconds later.
- **Wait for a page's data before driving its interactions**, and read a missing control as "not loaded yet" until the page's calls have all landed. `/agents/main` showed no filter box for 4–7 s on 2026-12-04, before its rows came apart from its folder sizes.
- **Read the console after every sample.** A reload empties it, and a sample that logged an error may have timed an error path rather than the page.
- **Establish the cause before proposing a fix.** A culprit-list entry may be a victim; a near-zero improvement after a "fix" means you fixed the wrong element.
- **Never restart or stop :9000 without explicit approval** — it may be serving live work, and approval for one restart is not approval for the next.
- **Read-only in the UI.** The prod instance is backed by the live database; never click a destructive control while auditing.
- **Do not handle the user's password.** Ask them to sign in. The memory check signs in through `./jclaw.sh e2e`, which reads it from `certs/.env` without showing it.
- **Report what you measured and what you inferred, separately.** Every number in the report and in any commit body is a reading, not an estimate.

---

## Routes

Build the list from the source on every run, never from memory or an old report. A list kept here by hand had lacked the three Scrapes pages for three months (2026-12-31).

```bash
# Every page: [[name]] is optional, [id] is not
/usr/bin/git ls-files 'frontend/pages/*.vue' | sed -E 's#^frontend/pages##; s#\.vue$##; s#/index$#/#; s#(.)/$#\1#' | sort
# Every Settings section, each at /settings?section=<id>
grep -oE "\{ id: '[a-z-]+', title" frontend/components/settings/sections.ts | cut -d"'" -f2
# Every other view a page opens from its address
/usr/bin/git grep -nE "route\.(query\.[a-zA-Z]+|hash)" -- frontend/pages
```

They printed 26 pages and 37 sections on 2026-12-31. Fewer than `find frontend/pages -name '*.vue'` counts, or no sections, means a listing broke, not that pages went. An empty scope covers all of it:

- **Pages with no brackets:** each one as it is.
- **`[id]` and `[[name]]`:** a real record, taken from the page that lists them. Name it in the report, since its size decides the result, and pick a large one. `[[name]]` is optional, so measure the bare page (`/agents`, `/skills`) as well.
- **Settings:** the load metrics of all sections, one row for each that is not Good and one for the rest together. INP only from the interactions in Phase 1 step 5.
- **`/chat?conversation=<id>`:** a chat of the main agent on the web, one from another channel, one of another agent, and one whose latest replies hold images. Such links jumped by 0.199–0.487 while plain `/chat` read 0. Load the one with images again with the cache off and a 40 ms delay (CDP `Network.setCacheDisabled` and `Network.emulateNetworkConditions`), as from another device: next to the server its images land before the first paint, and only the delay showed its 0.30.
- **Other views from the address:** `?view=groups` on `/conversations`, `?view=calendar` on `/tasks` and `/reminders`, a filtered `/subagents`, a `/guide` section, and whatever the third listing adds.
- **`/login`:** in a separate signed-out browser context, load metrics only. `/setup-password` shows only while no password is set and goes to `/login` otherwise, so report it as not measured.

A page with no row in the interaction table gets the command palette, plus its main field or filter where using it writes nothing. Add a row for it.
