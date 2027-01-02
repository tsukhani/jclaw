# JClaw UAT suite

Playwright end-to-end tests, run against an **already-running** JClaw server:

```bash
./jclaw.sh e2e          # picks :3000 (dev) or :9000 (prod), loads certs/.env
```

Deliberately excluded from `./jclaw.sh test` and from Jenkins CI — it needs a
live server and a real admin credential, so it is a local UAT safety net rather
than a merge gate. See `../../playwright.config.ts` for the runner config.

`JCLAW_LEAK_CHECK=1 ./jclaw.sh e2e` runs `leaks/` instead of the suite: what a tab keeps in memory when each page is
left and opened again, or stays open for a simulated hour. It takes about 5 minutes, and `/perf-audit` says how to read
it. `JCLAW_LEAK_PAGES=/chat,/logs` narrows it.

## The rule that matters

**The suite runs against real operator data.** Everything here is read-only
except the fixtures a spec creates and removes itself, and those carry the
`e2e-uat-` prefix. Two specs assert at the end that no prefixed row survived, so
a leak fails the run rather than quietly accumulating.

Never added to this suite:

| Not done | Why |
| --- | --- |
| Clicking **Delete all** on memories / conversations | Wipes the corpus or the audit trail |
| Creating a **task** | A task is a live cron entry; it would fire against a real agent and bill model calls |
| Pausing/resuming a real schedule | Silently changes what runs tonight |
| `POST /api/system/{restart,upgrade}` | Stops the JVM under test |
| Binding **Test** buttons, Tailscale Funnel toggle | Sends real messages; changes public reachability |
| **Subscribe** on a real WhatsApp binding | Subscribes the Meta app to a business account, a write to Meta |
| Clicking **Generate** in the new-prompt dialog | Bills a model call and returns nondeterministic text |
| `GET /api/printers` | Live mDNS browse, seconds per call |

Chat turns are mocked at the route level for the same reason — `chat.uat.spec.ts`
covers the client half (SSE parsing, rendering, error recovery), which is what a
mock exercises faithfully. The backend half belongs to `ApiChatControllerTest`
and the eval suites.

## Coverage

| Area | Spec | Notes |
| --- | --- | --- |
| UAT-1 Authentication | `auth.uat.spec.ts` | Runs unauthenticated; session gate, bad password, sign-out |
| UAT-2 Read-side API contract | `api-contract.uat.spec.ts` | 40 endpoints + 404 shape + SPA fallback |
| UAT-3 Navigation | `navigation.uat.spec.ts` | Sidebar routing, deep links, command palette |
| UAT-4 Agent lifecycle | `agents.uat.spec.ts` | Create/read/update/delete + 409 conflict paths; agent type: a service agent has no USER.md or BOOTSTRAP.md, and the editor's switch asks before deleting them |
| UAT-5 Prompts library | `prompts.uat.spec.ts` | Create via API, UI for search/filter/edit/delete |
| UAT-6 Tasks & reminders | `tasks.uat.spec.ts` | Read-only over the live schedule |
| UAT-7 Memories | `memories.uat.spec.ts` | Importance save answered by a stub; writes nothing |
| UAT-8 Conversations | `conversations.uat.spec.ts` | List, filter, transcript, subagent runs |
| UAT-9 Settings | `settings.uat.spec.ts` | All 37 panels mount |
| UAT-10 Capability surface | `skills-tools.uat.spec.ts` | Skills, tools, per-agent grant round-trip |
| UAT-11 Channels | `channels.uat.spec.ts` | Bindings; webhooks stay un-gated |
| UAT-12 Dashboard | `dashboard.uat.spec.ts` | Four panels, metrics endpoints, logs |
| UAT-13/14 Apps & guide | `apps-guide.uat.spec.ts` | Hosted apps, cache headers, guide chapters |
| UAT-15 Chat | `chat.uat.spec.ts` | Mocked stream: tokens, tool calls, error recovery; the checklist spinner across a held-open turn on a stubbed conversation, writes blocked |
| UAT-22 Browser setup | `browser-setup.uat.spec.ts` | Settings components read live, never downloaded; Download now and the chat bar run on a mocked setup endpoint behind `blockApiWrites` |
| UAT-16 Accessibility | `accessibility.uat.spec.ts` | axe-core, serious+critical only |
| UAT-17 Circuit breakers | `breakers.uat.spec.ts` | Breakers not serving on the dashboard; every breaker on its provider card or beneath its MCP server; read-only |
| UAT-18 Chat Running work section | `chat-background.uat.spec.ts` | A stubbed conversation's subagent run, coding run, scrape and task run: the rail docks for them at 1440 and stays undocked for a conversation with none, each row's kind, status, ticking time and Stop; a Stop answered by the write guard, then a `conversation.background_work` event naming the conversation re-reads the listing, which moves the run under Just ended and announces it, while one naming another conversation reads nothing; a coding run's Stop asks first; an ended row leaves after 10 s in view, held while the pointer is over the section; transcript and steps expand, Open full run; the toggle's count at 700; View all links. The page's `/api/events` EventSource is a stand-in each case opens once the conversation has loaded, so no event of the instance's reaches the page, and a case's event reaches the section's own handler over the open bus rather than as the read a connect makes. The page clock is paused for the timed cases; writes blocked, and a request naming a stubbed id that no stub answers fails the case |
| UAT-19 Subagents page | `subagents.uat.spec.ts` | Stubbed runs: conversation column, grouping, filter; one read-only contract check |
| UAT-20 Workspace manager | `workspace.uat.spec.ts` | Throwaway agent; tree, filter, colours, download, backup zip, protected refusal, delete; folder and symlink cases seed on disk and skip on a remote instance |
| UAT-21 Error page | `error-page.uat.spec.ts` | Branded 404 with a way home |
| UAT-23 Decision Providers | `decision-providers.uat.spec.ts` | JEV portrait and clip served as media (not the SPA fallback), clip fetched only on click and played, badge on hover, keyboard focus and no-hover screens; writes blocked |
| UAT-24 WhatsApp cards | `whatsapp.uat.spec.ts` | Stubbed bindings: Meta subscription warning and Subscribe, this month's replies bar, delivery-failure line; writes blocked. The two routes' 401 and 404 run live |
| UAT-25 Chat visuals | `visuals.uat.spec.ts` | A staged transcript on a conversation id no install has: chart, diagram and explorer draw with their JSON hidden, a slider move makes no request, diagram stepping, a malformed spec keeps its JSON and names the fault, reduced motion, twenty figures never more than four drawn, `visual.enabled` off leaves plain JSON, a reply's lists show their numbers and bullets (nested, beside a two-digit gutter) while task items and a visual's legend and steps show none, a structure draws again after leaving the page and coming back; writes blocked |
| UAT-26 Markdown lists | `markdown-lists.uat.spec.ts` | One staged Markdown file in the agent editor's preview, a skill and the guide: nested bullets step through disc, circle and square, task items show no bullet, and "10." fits its gutter; the guide is staged only on the dev server, and skipped where the bundle compiles it in; writes blocked |
| UAT-27 Chat side-panel frame | `chat-shell.uat.spec.ts` | Every `/api` read answered in the page, so it reads and writes nothing on the instance. The real panels fill the slots from those answers: the Queue's waiting requests and Running work's subagents dock the rail, a transcript at or past the outline's threshold docks the outline, and a change after the load reaches the page through the panels' read as `/api/events` connects or the conversation stream cues the Queue, not through an event's own handler, which no case here covers. Slot widths and 49 px header rows at 1440, 1024 and 390, the nav collapsed, the outline's slim column, drawers and the 200 px sheet, and hit tests on the message box, the docked question and the composer's "/" list with an overlay open; focus and Escape as M1's shell.md §10 lists them, focus handed to a slot's toggle when its docked or slim column leaves by itself, the overlay heading's focus ring, the outline's newcomer dot, a rail whose reads answer inside and after the 1 s load window, and the reader's place in the transcript as a slot docks mid-session (§4 keepViewport); every check in light and in dark |
| UAT-28/29 Steer & side conversations | `chat-queue.uat.spec.ts` | Every `/api` read and write answered in the page, as UAT-27's are, and the conversation stream and `/api/events` faked in it, so it reads and writes nothing on the instance and runs no model. Steer: a message sent during a long reply's tool call waits in the Queue, is steered once as a Redirect and once as an Ask, sends its form and the turn, and on the turn's `steered` frame leaves the line and shows where it joined, under its form's label and in the operator's words, while the same turn's reply carries on below it. Side: `/side` lists a running side in the Side subpanel beside a running reply that carries on, adds nothing to the transcript, and its link opens the side in a new tab that names its parent; once a `conversation.sides` event shows it answered, Include queues its answer in the Queued subpanel, under the "Included from side conversation" link in the transcript, and it runs as the turn after the reply. Each case checks the writes it sent, exactly |
| UAT-30 Reminders | `reminders.uat.spec.ts` | One stubbed reminder, opened: its text stays in view at 390 and 1280 pixels, also after the table is scrolled sideways; writes blocked |
| UAT-32 About dialog | `about.uat.spec.ts` | Opens from the header, the Help group and the command palette, names the running build and fits a 320-pixel phone; read-only |
| Scrapes | `scrapes.uat.spec.ts` | The Scrapes page leads to the New scrape form; writes blocked, no job started |
| Tasks Trust | `task-trust.uat.spec.ts` | Trust action on a task with no recorded origin; read-only, writes blocked |
| Page smoke | `pages.smoke.spec.ts` | Pre-existing; ten top-level pages |
| Prompt caching | `prompt-caching.uat.spec.ts` | Pre-existing; cached-token badge |

## Stubs that forward to the server

A `page.route` stub that awaits `route.fetch()` can outlive its test, for example
when the page re-reads after a write, and fails it with "Response has been
disposed". Every such spec ends with
`test.afterEach(({ page }) => page.unrouteAll({ behavior: 'ignoreErrors' }))`.
`'wait'` is not enough: removing the handler continues the route in flight, and the
stub's late `fulfill()` then fails with "Route is already handled!". `'ignoreErrors'`
covers only what is thrown after the unroute, so the test's own assertions still
decide it.

## Gotchas encoded in `helpers.ts`

- **External hosts are stubbed.** `GithubStarsButton` fetches `api.github.com`
  unauthenticated (60 req/hour/IP); a parallel run exhausts that immediately and
  every page then logs a 403, which reads as a broken app. Stubbed, not aborted
  — an abort logs `net::ERR_FAILED` instead.
- **`FilterBar` is addressed by `aria-label`, not placeholder.** The placeholder
  becomes `"Add filter..."` once any chip is committed, so a placeholder locator
  silently stops matching after the first filter.
- **Filters commit on Enter**, not on input. `fill()` alone leaves every row on
  screen and the assertion passes by accident.
- **Facet tests assert the chip, not the row count** — a facet matching zero
  rows is legitimate, so a count assertion passes or fails with the data.

## Known-failing accessibility baseline

`accessibility.uat.spec.ts` carries a `KNOWN_VIOLATIONS` map so the suite
catches *new* violations without being permanently red. It is currently empty.

The test also fails if a baselined rule *stops* firing, so the entry cannot rot
after the markup is fixed — delete it then.
