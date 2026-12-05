export const meta = {
  name: 'jf-sprint-v1-1',
  description: 'Build the v1.1 sprint To Do tickets (JF-198, JF-321): mockups for operator approval, one worktree per ticket in dependency order, code and visual-conformance review, serialized landing on local main',
  whenToUse: 'Running the JF v1.1 sprint. Run 1 with only {repo} designs the mockups and builds every ungated ticket; rerun with {approved, decisions} once the operator has approved the mockups and answered the open decisions.',
  phases: [
    { title: 'Survey', detail: 'read-only: which tickets already landed, which branches are in flight' },
    { title: 'Design', detail: 'research, three competing Chat-panel mockups, judge, synthesize, a11y check; small mockups for JF-339, JF-410, JF-376' },
    { title: 'Build', detail: 'one worktree per ticket in dependency order, test first, own tests and ./jclaw.sh check' },
    { title: 'Review', detail: 'independent code review per ticket; visual conformance and a11y review per UI ticket against its approved mockup' },
    { title: 'Measure', detail: 'serialized DEV-server runs for ACs that need numbers (JF-209, JF-211, JF-339)' },
    { title: 'Land', detail: 'serialized: rebase on local main, rerun touched tests, ff-merge, remove worktree, Jira to Review' },
  ],
}

// ─────────────────────────────────────────────────────────────────────────────
// Arguments (all optional except repo)
//   repo:          absolute path of the main checkout; every worktree, mockup and landing path hangs off it
//   approved:      ['M1','M2','M3','M4']  mockups whose LOOK the operator approved
//   decisions:     { M1: 'recommended' | '<answers that differ from decisions.md>', 'JF-410': 'recommended' | '...',
//                    'JF-376': '<cookie export path and go-ahead>', 'JF-222': '...' }
//                  One entry per item, never a blanket yes: a mockup's decisions.md holds product choices (retention,
//                  concurrency, model and cost), so a UI build waits until decisions.<mockup> is set as well as approved.
//   redesign:      { M1: 'operator feedback' }  revise a mockup instead of approving it
//   design:        ['M2']  design these mockups this run (default: all on run 1, none once `approved` is passed)
//   shellKey:      'JF-nnn'  the Chat side-panel frame story, once filed; without it JF-228 builds the frame
//                  and JF-207, JF-213 (UI) and JF-232 wait for JF-228
//   only:          ['JF-215', ...]  restrict the run to these tickets
//   maxBuilders:   6   concurrent build/fix agents (each runs targeted Gradle tests)
//   maxFixRounds:  2   review → fix rounds before a ticket is left for a human
//   land:          true  ff-merge each reviewed ticket onto local main (never pushed)
// ─────────────────────────────────────────────────────────────────────────────

const A = args || {}
if (!A.repo) throw new Error('Pass args.repo: the absolute path of the main checkout')
const REPO = A.repo
const UX = `${REPO}/_bmad-output/ux`
const APPROVED = new Set(A.approved || [])
const DEC = A.decisions && typeof A.decisions === 'object' ? A.decisions : {}
const REDESIGN = A.redesign || {}
const ONLY = Array.isArray(A.only) ? new Set(A.only) : null
const MAX_BUILDERS = A.maxBuilders || 6
const MAX_FIX = A.maxFixRounds ?? 2
const LAND = A.land !== false
const SHELL = A.shellKey || null

function semaphore(n) {
  let free = n
  const waiting = []
  return async (fn) => {
    if (free > 0) free -= 1
    else await new Promise(resolve => waiting.push(resolve))
    try { return await fn() } finally {
      const next = waiting.shift()
      if (next) next()
      else free += 1
    }
  }
}
const builders = semaphore(MAX_BUILDERS)
const landLock = semaphore(1)       // main moves one ticket at a time
const devServerLock = semaphore(1)  // ./gradlew playTest always binds 9100

// ── Tickets ──────────────────────────────────────────────────────────────────
// deps: tickets that must be ON MAIN first (semantic dependency, or the same functions rewritten).
// split: the server half builds at once; the UI half waits for the mockup's approval on the same branch.
// call: a choice the ticket leaves to its spec; the builder makes it, tests it, and says so in the commit.
// gate: a choice that is the operator's; the ticket does not start until args.decisions answers it.
const FRAME = SHELL ? [SHELL] : ['JF-228']
const T = {
  'JF-351': { type: 'story', epic: 'JF-198', deps: [], big: true, title: 'A restart leaves a durable system event; "JClaw is back" notice to DMs and the asking conversation; web chat\'s waiting prompts survive a restart' },
  'JF-209': { type: 'story', epic: 'JF-198', deps: [], title: 'Turn broadcaster: process-wide replay budget, one frame build, deterministic ordering and shutdown tests, forget() on every delete path',
    measure: 'the ticket\'s first AC: per-turn latency added by the broadcaster with no subscriber, ./jclaw.sh loadtest at default concurrency with the mock provider, main as baseline vs this branch' },
  'JF-216': { type: 'story', epic: 'JF-198', deps: [], title: 'A test proving each engine commits the reply or stop marker before publishing its terminal frame (through a committed-only view; mutation shown)' },
  'JF-215': { type: 'bug', epic: 'JF-198', deps: [], title: 'Chat routes refuse a conversationId that belongs to another agent' },
  'JF-210': { type: 'story', epic: 'JF-198', deps: [], title: 'The remaining NotificationBus publishers on turn paths go detached; no turn thread waits on an SSE client' },
  'JF-225': { type: 'bug', epic: 'JF-198', deps: [], title: 'A stop while a sync turn\'s USER row is uncommitted still leaves the stop marker under it' },
  'JF-220': { type: 'bug', epic: 'JF-198', deps: [], title: 'Killing an async subagent its parent yielded on resumes the parent promptly with the KILLED outcome' },
  'JF-263': { type: 'story', epic: 'JF-198', deps: [], title: 'Channels: every message of a reply reaches the chat before the next waiting turn\'s reply',
    call: 'Prefer releasing the conversation only after seal returns, for channel conversations only; web keeps release-before-handler so the loadtest fast loop is never told "queued". Keep JF-197b decision 6 (the stop notice before the next queued message).' },
  'JF-221': { type: 'bug', epic: 'JF-198', deps: [], title: 'VoiceController.runTurn gets a *ForTest seam for its STT and agent calls, and a test of the overlay\'s Stop wiring' },
  'JF-224': { type: 'bug', epic: 'JF-198', deps: [], title: '/stop on a busy app conversation answers truthfully',
    call: 'Answer that an app conversation\'s turn cannot be stopped from Chat (the JF-197b spec keeps them unstoppable), and test the turn\'s outcome, not the flag.' },
  'JF-223': { type: 'bug', epic: 'JF-198', deps: [], title: 'Telegram\'s ack reaction ends correctly on a stopped reply',
    call: 'Clear the 👀 reaction in both stop() and cancel(), since "This reply was stopped." already says what happened; test both with the ack lifecycle on against MockTelegramServer.' },
  'JF-231': { type: 'bug', epic: 'JF-198', deps: [], title: 'Subagent transcript panel follows unless the reader scrolls: move useChatScroll\'s reader-input detection into a shared helper' },
  'JF-217': { type: 'bug', epic: 'JF-198', deps: [], title: 'A reply stopped before it was saved shows the same row live and after a reload',
    call: 'Prefer keeping the partial text the operator watched: save it on the stop-marker row with the stopped note, so live, reload and Delete all address one row; if the marker must stay text-free for the model\'s context, show the marker note live instead and say why.' },
  'JF-243': { type: 'story', epic: 'JF-198', deps: [], visual: 'chat-reference', title: 'Markdown previews outside Chat get Chat\'s nested markers, hidden task-item bullets and a gutter that fits "10."' },
  'JF-345': { type: 'story', epic: 'JF-321', deps: [], title: 'On Linux, the Main Agent\'s fenced shell cannot attach to JClaw\'s own JVM',
    note: 'The Linux-only test cannot run on this Mac. Write it so it skips off Linux; if Docker is available, run it in a Linux container; otherwise list it as unverified, for Jenkins\'s candidate run.' },
  'JF-211': { type: 'story', epic: 'JF-198', deps: [], title: 'Load test starts turns through POST /api/chat/turn and reads them from the conversation stream',
    call: 'Once the harness moves, remove /api/chat/stream and its tests if nothing else calls it; otherwise record the named caller.',
    measure: 'run the moved harness once through /api/chat/turn plus the conversation stream and once through /api/chat/stream (from a main worktree) at the same settings; report per-turn latency, TTFT and the subscriber fan-out cost' },
  'JF-213': { type: 'story', epic: 'JF-198', deps: [], split: true, mockup: 'M1', uiDeps: FRAME, title: '/btw answers a side question mid-turn without touching the turn or the conversation (server, channels, then the web panel)' },
  'JF-339': { type: 'story', epic: 'JF-321', deps: [], split: true, mockup: 'M2', big: true, title: 'A coding run that edits JClaw\'s own files starts only after the operator approves it in the web chat',
    measure: 'JF-361\'s method from the ticket comment: time a turn that asks for nothing, main vs this branch, against a known-zero baseline; the numbers go on the ticket before merging' },
  'JF-203': { type: 'story', epic: 'JF-198', deps: ['JF-209', 'JF-216', 'JF-225'], big: true, title: 'Background turns (yield resumes, drained messages, task and scrape follow-ups, /api/chat/send, boot recovery) stream into the broadcaster' },
  'JF-204': { type: 'story', epic: 'JF-198', deps: ['JF-209', 'JF-263', 'JF-221'], title: 'Channel and voice turns publish to the broadcaster beside their own delivery' },
  'JF-206': { type: 'story', epic: 'JF-198', deps: ['JF-220', 'JF-203', 'JF-210'], title: 'Every background completion wakes the agent through one path, whether or not it yielded',
    call: 'A missing setting key keeps today\'s behaviour; document the key unseeded in conf/application.conf and list it in ConfigKeyCatalog.' },
  'JF-222': { type: 'bug', epic: 'JF-198', deps: ['JF-221', 'JF-263'], title: 'A queued voice utterance\'s reply is spoken',
    call: 'First measure how often a barge-in leaves the old turn holding the conversation. Prefer the overlay\'s socket speaking a drained reply for its conversation; if barge-ins nearly always hold it, take "the newest utterance replaces the queued one" instead, and say why.' },
  'JF-235': { type: 'bug', epic: 'JF-198', deps: ['JF-231'], title: 'A scroll up over an embedded app frame during a reply is not pulled back (and decide find-in-page)' },
  'JF-230': { type: 'bug', epic: 'JF-198', deps: ['JF-235'], title: 'An image that loads after the end-of-turn follow still leaves the view at the bottom' },
  'JF-218': { type: 'story', epic: 'JF-198', deps: ['JF-217'], title: 'Chat page: low follow-ups from the JF-202b review, each fixed or ruled out' },
  'JF-228': { type: 'story', epic: 'JF-198', deps: SHELL ? ['JF-351', SHELL] : ['JF-351'], mockup: 'M1', big: true, title: 'Web queue panel: run, pause, reorder or cancel queued messages, Send now, Always interrupt, Interrupted list' },
  'JF-232': { type: 'story', epic: 'JF-198', deps: FRAME, mockup: 'M1', big: true, title: 'Outline of a long conversation beside it, model-written topics with prompt lines, that jumps to each part' },
  'JF-207': { type: 'story', epic: 'JF-198', deps: [], split: true, mockup: 'M1', uiDeps: FRAME, title: 'One panel lists a conversation\'s running background work, each with status, elapsed time and Stop' },
  'JF-233': { type: 'story', epic: 'JF-198', deps: ['JF-228', 'JF-213'], mockup: 'M1', big: true, title: 'Side conversations: started from the open one, listed in the queue panel, answer can be queued back' },
  'JF-205': { type: 'story', epic: 'JF-198', deps: ['JF-228', 'JF-203'], mockup: 'M1', big: true, title: 'Steer a waiting request into the running reply (Redirect and Ask) at the next model boundary' },
  'JF-208': { type: 'story', epic: 'JF-198', deps: ['JF-203', 'JF-204', 'JF-206', 'JF-231'], title: 'Retire the background-turn stopgaps once every turn renders from the conversation stream' },
  'JF-410': { type: 'story', epic: 'JF-321', deps: [], split: true, mockup: 'M3', big: true, title: 'Import, upload and promotion produce the vault format: secrets section, no credentials in the registry, only tools/ and references/',
    gate: { question: '(1) Does import also rewrite a skill\'s script reads of credentials/config.json to $NAME, or leave that to skill-creator\'s refactor? (2) JF-402 (the central credentials file) is To Do outside this sprint: does the user guide describe three approaches now, or the vault and the legacy folder until JF-402 lands?',
      recommended: '(1) Leave script rewrites to skill-creator, and have the import result say when scripts still read credentials/; (2) describe the vault and the legacy folder only until JF-402 lands.' } },
  'JF-376': { type: 'story', epic: 'JF-321', deps: [], split: true, mockup: 'M4', big: true, title: 'The secrets proxy holds a skill\'s cookie jar for its hosts (the skill is named in the ticket)',
    note: 'Begin with AC1 on the test install (~/.jclaw/jclaw), never the operator\'s instance. If the proxy probe does not work, stop: return status blocked with the evidence, and build nothing else.',
    gate: { question: 'AC1 needs a fresh cookie export for the ticket\'s skill on the test install (~/.jclaw/jclaw), never the operator\'s, and stops the story if the proxy probe fails. Give its path and the go-ahead.', recommended: null } },
  'JF-21': { type: 'story', epic: null, deps: [], title: 'Windows one-line installer on WSL2, Git Bash and Ubuntu on an Azure Windows 11 VM',
    operator: 'Operator-run: it needs az login, a Windows 11 licence choice (or Windows Server 2025) and Azure spend. Follow the ticket\'s provisioning steps; no agent runs it.' },
}
if (SHELL) {
  T[SHELL] = { type: 'story', epic: 'JF-198', deps: [], mockup: 'M1', shell: true, title: 'Chat side-panel frame: the outline slot on the left and the panel rail on the right, as M1\'s shell.md lays them out, with narrow-window and phone behaviour' }
}
const ORDER = Object.keys(T)
const UI_M1_OWNERS = new Set(['JF-228', 'JF-232', 'JF-207', 'JF-233', 'JF-205', 'JF-213'])

// The pilot's M2 checker served a copy of the mockup with node_modules symlinked to the main checkout's; pnpm then
// relinked 736 hidden-hoist entries of the shared install into its scratch folder, and vitest lost its nuxt environment.
const FRONTEND_SANDBOX = `Frontend sandboxing: run pnpm, nuxi, vitest and Playwright only inside a git worktree of your own, after its own "cd frontend && CI=true pnpm install" (2 to 3 s on the warm store). Never symlink or copy a node_modules from another checkout, never serve a copied frontend that lacks its own install, and never run pnpm in, or change, the main checkout's frontend/node_modules: other sessions use it. For a scratch frontend, make a detached worktree (/usr/bin/git worktree add --detach) and remove it when done.`

const branchOf = key => (T[key].epic ? `epic/${T[key].epic}/${T[key].type}/${key}` : `${T[key].type}/${key}`)
const wtOf = key => `${REPO}/.claude/worktrees/${branchOf(key)}`
// Each ticket owns 16 ports: review rounds use +0..+5, its builder's own dev server +15.
const portOf = (key, round) => 3200 + ORDER.indexOf(key) * 16 + round * 2
const BUILDER_PORT_ROUND = 7.5
const DESIGN_PORTS = { M1: 3104, M2: 3110, M3: 3111, M4: 3112 }
const gateOpen = key => Boolean(DEC[key]) && !(DEC[key] === 'recommended' && !T[key].gate.recommended)
const uiReady = id => APPROVED.has(id) && Boolean(DEC[id])

// ── Mockups ──────────────────────────────────────────────────────────────────
const MOCKUPS = {
  M1: {
    owners: ['JF-228', 'JF-233', 'JF-205', 'JF-213', 'JF-232', 'JF-207'],
    brief: `The Chat page's side panels, one design pass, as JF-228 requires for itself, JF-233 and JF-232. Cover:
- Placement. The outline (JF-232) on the left, between the app's navigation sidebar and the conversation. A panel area on the right for the queue (JF-228) with its Queued, Interrupted and Side (JF-233) subpanels, the /btw thread (JF-213; decide whether it is a subpanel of the queue panel, as JF-213's comment asks), and the conversation's running background work (JF-207). Show how they share space at 1024 px, on a 390 px phone (drawers), and with the sidebar collapsed. Nothing ever covers the message box. How each panel appears and hides.
- Queue (JF-228). States: running (the request answered now), waiting, paused, answered (muted, struck through, removed by a header action), interrupted. Per item: Run now, Pause or Resume, Cancel, and Steer in its two forms, Redirect and Ask (JF-205), without crowding. A drag handle and a keyboard path for reordering. Header: Pause all, Clear all, remove answered, the Always interrupt checkbox. The read-only grouped view for Telegram, Slack and WhatsApp conversations (one group per batch reply). The panel appears only once a message is queued.
- Bubbles. A queued prompt as the operator's bubble at the end of the chat with a Send now icon (and Steer). A steered message, labelled with its form, where it joined the turn.
- Side conversations (JF-233): state (running, answered), open in a new tab, Include, reorder.
- /btw (JF-213): the thread of exchanges, Copy, "Continue as a side conversation", dismiss.
- Outline (JF-232): every item of the ticket's Design list: vertical connecting lines, topic nodes with row ranges, prompt lines with right-aligned tabular timestamps (compact form, full date and time on hover and focus, a time element), "Latest (not yet summarised)" with a running mark, Beginning and End links, scroll-spy emphasis at 3:1, chevrons, and the loading, summarising, model-unavailable and short-conversation states.
- Background work (JF-207): subagent runs, coding runs, scrape jobs and task fires, each with status, elapsed time and Stop; an ended row shows its outcome, then leaves.
- Reference: AI Elements Vue's Queue component (pattern only, per the 2026-11-09 comment on JF-228); the app keeps Heroicons and its own tokens.
- WCAG 2.2 AA throughout: every hover action also on focus, 24 by 24 px targets, 3:1 non-text contrast, tree semantics for the outline, running marks that honour reduced motion (JF-255).
- decisions.md: every "Notes for the spec" question in JF-228, JF-233, JF-232, JF-205 and JF-213, and anything JF-207 leaves open, each with a recommended answer and why; JF-232's model choice with a cost estimate per 100 prompts.
- shell.md: the frame contract (slots, widths, breakpoints, drawer behaviour, focus management, which component owns which slot), so the frame can be built first and each panel added on its own branch in parallel.`,
  },
  M2: {
    owners: ['JF-339'],
    brief: `The web-chat prompt asking the operator to approve a coding run that edits JClaw's own files (JF-339): it names the run's task, its harness and the folders it may then write (the checkout except data/, certs/ and logs/); Approve and Decline; pending, approved, declined and lapsed states. Match the app's existing in-chat approval and MCP elicitation prompts (find them under frontend/components/chat) rather than inventing a pattern.`,
  },
  M3: {
    owners: ['JF-410'],
    brief: `Skills (JF-410): the import, upload and promotion result naming what was declared and moved (for example "3 values declared, 1 file moved to references/"), the Skills page's mark on a registry skill not yet converted to the vault format, and, in context, how Needs values already shows on an agent's skill. Match the Skills page's existing styles.`,
  },
  M4: {
    owners: ['JF-376'],
    brief: `The skill Secrets panel (JF-376): a declared cookie jar, pasting an export in either form (a list of name and value objects, or a map), setting its hosts, its masked display, and how it shows that the proxy updated it. Match the existing Secrets panel.`,
    needs: () => Boolean(DEC['JF-376']),
  },
}
const M1_VARIANTS = [
  { name: 'A-rail-sections', idea: 'one right rail of collapsible sections (Queue with its subpanels, Background, /btw), the outline as a left column' },
  { name: 'B-rail-tabs', idea: 'a right rail with tabs carrying counts (Queue, Background, /btw), the outline as a left column that collapses to a slim rail of nodes' },
  { name: 'C-contextual', idea: 'contextual: the queue as a tray docked above the message box, background work in a header popover with a count, /btw as a slide-over, the outline as a left column' },
]

// ── Schemas ──────────────────────────────────────────────────────────────────
const S = (properties, required) => ({ type: 'object', properties, required })
const STR = { type: 'string' }
const BOOL = { type: 'boolean' }
const STRS = { type: 'array', items: STR }
const SURVEY = S({
  mainBranch: STR, mainDirty: STRS, fullSuiteRunning: BOOL,
  tickets: { type: 'array', items: S({ key: STR, jiraStatus: STR, onMain: BOOL, branchCommits: { type: 'number' }, worktree: BOOL }, ['key', 'jiraStatus', 'onMain']) },
}, ['mainBranch', 'tickets'])
const RESEARCH = S({ brief: STR, elements: { type: 'number' }, questions: { type: 'number' }, summary: STR }, ['brief', 'summary'])
const DESIGNED = S({ dir: STR, states: STRS, shots: { type: 'number' }, axeViolations: { type: 'number' }, summary: STR, risks: STRS }, ['dir', 'shots', 'summary'])
const JUDGED = S({
  winner: STR,
  scores: { type: 'array', items: S({ variant: STR, coverage: { type: 'number' }, consistency: { type: 'number' }, a11y: { type: 'number' }, density: { type: 'number' }, responsive: { type: 'number' }, buildability: { type: 'number' }, notes: STR }, ['variant', 'notes']) },
  graft: STRS, summary: STR,
}, ['winner', 'scores', 'graft'])
const CHECKED = S({ pass: BOOL, gaps: { type: 'array', items: S({ severity: { type: 'string', enum: ['major', 'minor'] }, item: STR, fix: STR }, ['severity', 'item']) }, summary: STR }, ['pass', 'gaps'])
const BUILD = S({
  status: { type: 'string', enum: ['ready', 'blocked', 'failed'] },
  branch: STR, worktree: STR, commits: STRS, gradleTests: STRS, vitestFiles: STRS,
  checkPassed: BOOL, touchesFrontend: BOOL, sawRedFirst: BOOL,
  decisions: STRS, unverified: STRS, driver: STR, summary: STR,
}, ['status', 'branch', 'commits', 'checkPassed', 'touchesFrontend', 'summary'])
const REVIEW = S({
  verdict: { type: 'string', enum: ['pass', 'fix'] },
  findings: { type: 'array', items: S({ severity: { type: 'string', enum: ['major', 'minor'] }, where: STR, problem: STR, fix: STR }, ['severity', 'where', 'problem']) },
  summary: STR,
}, ['verdict', 'findings', 'summary'])
const VISUAL = S({
  verdict: { type: 'string', enum: ['match', 'fix'] },
  elements: { type: 'array', items: S({ id: STR, verdict: { type: 'string', enum: ['match', 'minor', 'major', 'missing'] }, note: STR, shots: STR }, ['id', 'verdict']) },
  a11y: STRS, shotsDir: STR, summary: STR,
}, ['verdict', 'elements', 'a11y', 'summary'])
const MEASURE = S({ measured: BOOL, table: STR, verdict: STR, summary: STR }, ['measured', 'summary'])
const LANDED = S({ status: { type: 'string', enum: ['landed', 'conflict', 'blocked', 'failed'] }, mainHead: STR, notes: STR }, ['status', 'notes'])

// ── Prompts ──────────────────────────────────────────────────────────────────
function preamble(key) {
  const t = T[key]
  return `You are implementing Jira ${key} ("${t.title}") in the jclaw repo at ${REPO}. Other agents work other v1.1 sprint tickets in parallel, each in its own worktree.

Read the ticket first, with its comments (jira_get_issue ${key}, comment_limit 20): its acceptance criteria are the contract. Read the docs/agents/ topic guides AGENTS.md lists for the code you touch before changing it.

Worktree (AGENTS.md Policy): branch ${branchOf(key)}, worktree ${wtOf(key)}.
- If the worktree exists, work in it. If the branch already holds commits (/usr/bin/git log main..HEAD), read them and continue from there; do not redo them.
- Else if the branch exists: from ${REPO}, /usr/bin/git worktree add ${wtOf(key)} ${branchOf(key)}
- Else: from ${REPO}, whose HEAD must be main, /usr/bin/git worktree add -b ${branchOf(key)} ${wtOf(key)} HEAD
- In a new worktree, always run cd frontend && CI=true pnpm install, even for a backend-only ticket: the pre-commit hook's lint-staged and ./jclaw.sh check's ESLint over bin/ skip themselves without it.
- If the ticket is To Do, move it to In Progress (transition 21).
${FRONTEND_SANDBOX}
Never edit the main checkout, and never merge, push or move main: a separate landing step does that one ticket at a time.

Rules this run leans on (AGENTS.md gives the reasons): a bug fix starts with a test you saw fail on the unfixed code, and the commit body says so; assert exact outcomes, and cover the success path, each failure path and both sides of every limit; stub only process or network boundaries; run only this ticket's tests: one ./gradlew test --rerun -PtestJvms=2 --tests <Class> [--tests <Class>] start (2 JVMs, since up to ${MAX_BUILDERS} builders and their reviewers test at once on 14 CPUs) for the classes you wrote or changed and those covering the code you changed, its vitest files, and ./jclaw.sh check (--backend-only when frontend/ is untouched), after the pgrep waits AGENTS.md lists. Never the full suite, never play test, never a jclaw.sh subcommand that stops an instance. Commit on the branch (signing is automatic) with a subject naming ${key}, for example "fix(chat): <behaviour> (${key})"; never --no-verify. Comments carry reasons, not narration.${t.note ? `\n\nNote: ${t.note}` : ''}`
}

function decisionText(key) {
  const t = T[key]
  if (DEC[key] === 'recommended') return `\n\nThe operator accepted the recommendation: ${t.gate ? t.gate.recommended : t.call}`
  if (DEC[key]) return `\n\nThe operator decided: ${DEC[key]}`
  if (t.call) return `\n\nThe ticket leaves this choice to its spec. Recommended: ${t.call} Make the call, test it, and state it in the commit body.`
  return ''
}

function mockupText(key, id) {
  const shell = T[key].shell ? `\nThis ticket is the frame alone: build exactly what shell.md specifies (empty slots, widths, breakpoints, drawers, focus management), no panel content.`
    : (key === 'JF-228' && !SHELL ? `\nNo frame story exists, so build the frame from shell.md first, in this ticket, then the queue panel in it.` : '')
  const overrides = DEC[id] === 'recommended'
    ? '(the operator accepted every recommendation in it)'
    : `with these operator answers taking precedence over its recommendations: ${DEC[id]}`
  return `

Build the UI to the approved mockup ${id} at ${UX}/${id}. Read spec.md (the elements whose owner is ${key}, and how they sit beside the others), decisions.md ${overrides}, shell.md if present, the shots in both themes, and source/, whose markup you may reuse.${shell}
Then write the review driver ${UX}/${id}/review/${key}/drive.mjs: a Node Playwright script taking BASE_URL and OUT from the environment that signs in and renders each state of this ticket's elements by answering every /api/** request itself with page.route, using fixtures shaped exactly like this branch's server responses (lift them from your FunctionalTest assertions), never letting a request through. It sets localStorage 'jclaw-theme' to light or dark, and saves shots at the mockup's widths, named as the mockup's are (<state>--<theme>--<width>.png). Serve your branch with: cd frontend && JCLAW_BACKEND_PORT=9 pnpm exec nuxi dev --port ${portOf(key, BUILDER_PORT_ROUND)} (port 9 has no listener, so nothing reaches the live instance on 9000), run the driver, compare against the mockup yourself, and stop the server before you finish. Return the driver's path as driver.`
}

function buildPrompt(key, part) {
  const t = T[key]
  let body = ''
  if (part === 'server') {
    body = `\n\nThis run builds the server half only: routes, services, persistence, channel behaviour, and their tests. The web UI waits for mockup ${t.mockup}'s approval and lands later on this same branch, so leave the branch unmerged, and shape the API the UI will need from the ticket.`
  } else if (part === 'ui') {
    body = `\n\nThe server half is already committed on this branch; build the web UI now.${mockupText(key, t.mockup)}`
  } else if (t.mockup) {
    body = mockupText(key, t.mockup)
  } else if (t.visual === 'chat-reference') {
    body = `\n\nWrite a review driver at ${UX}/JF-243/review/drive.mjs: a Node Playwright script taking BASE_URL and OUT that answers every /api/** request with fixtures and renders the same Markdown (three-level nested bullets, tight and loose task items, a list reaching "10.") in Chat, the agent editor's preview, the skills page and the guide, light and dark, saving a shot of each. Serve with: cd frontend && JCLAW_BACKEND_PORT=9 pnpm exec nuxi dev --port ${portOf(key, BUILDER_PORT_ROUND)}. Return its path as driver.`
  }
  return preamble(key) + decisionText(key) + body
}

const LENSES = {
  correctness: 'correctness against the acceptance criteria; concurrency and transactions (no thread interrupts near H2 or JPA, no timed waits that park virtual threads, seeds through Tx.run, a Result rendered inside a broad try/catch); test quality per AGENTS.md "Writing tests"; comments that narrate instead of giving reasons.',
  rules: 'trust and the structural rules: docs/agents/trust.md (ownerInitiated, guests, channel senders); secrets reach logs only through EventLogger; frontend writes through useApiMutation or useSaveAttempt; config keys listed in ConfigKeyCatalog and validated in ConfigService.setWithSideEffects, never seeded when absence means off; @ColumnDefault on a new NOT NULL column; the "one implementation each" list; capability allowlists (docs/agents/capabilities.md); WCAG 2.2 AA on any UI.',
}

function codeReviewPrompt(key, build, lens) {
  return `Review Jira ${key}'s branch ${branchOf(key)} in ${wtOf(key)}. You did not write it; find what is wrong rather than approve it. Read the ticket with its comments (jira_get_issue ${key}) and the diff (/usr/bin/git diff main...HEAD in the worktree).
Lens: ${LENSES[lens]}
For each acceptance criterion: is it met, and would a test fail without it, asserting the exact outcome? The builder reports Gradle tests [${(build.gradleTests || []).join(', ')}], vitest files [${(build.vitestFiles || []).join(', ')}], and ${build.sawRedFirst ? 'that it saw its new test fail first' : 'no failing-first test'}. Builder's decisions: ${(build.decisions || []).join(' | ') || 'none stated'}. You may run those targeted tests, with -PtestJvms=2 since other builds test beside you; never the full suite. Do not edit files.
Each problem is major (an AC unmet or untested, a bug, a broken AGENTS.md rule) or minor (worth fixing, not blocking). verdict is 'fix' if any is major.`
}

function visualPrompt(key, build, round, port, lens) {
  const t = T[key]
  const id = t.mockup || 'JF-243'
  const out = `${UX}/${id}/review/${key}/round-${round}-${lens}`
  const serve = `Serve the branch: cd ${wtOf(key)}/frontend && JCLAW_BACKEND_PORT=9 pnpm exec nuxi dev --port ${port} in the background (port 9 has no listener; nothing may reach the live instance on 9000). Then run the builder's driver: BASE_URL=http://localhost:${port} OUT=${out} node ${build.driver}. Read the driver first: its fixtures must match what this branch's controllers return (compare with its FunctionalTests); a driver that fakes a state the server cannot produce is a major finding.`
  const what = {
    conformance: `Your lens is visual conformance to the approved mockup at ${UX}/${id} (spec.md, shots/). Open each implementation shot beside the mockup shot of the same state, theme and width (Read both PNGs) and walk every spec.md element whose owner is ${key}: placement, size and spacing, tokens and colour in both themes, type, icons, every state, and the 1024 and 390 layouts.`,
    interaction: `Your lens is interaction and accessibility against ${UX}/${id}/spec.md. With Playwright, drive each of ${key}'s elements by keyboard alone (Tab order, visible focus, Enter, Space, Escape, and the keyboard reorder path wherever there is drag); check that every hover action also shows on focus, targets are at least 24 by 24 px, running marks honour prefers-reduced-motion, and run axe-core with the WCAG 2.2 AA tags on every state in both themes.`,
    reference: `The reference is Chat's own rendering (frontend/assets/css/prose-chat.css, as JF-240 left it). Compare each surface's shot with Chat's for the same Markdown: nested bullets step disc, circle, square; task items show no bullet, tight or loose; and measure that a "10." marker fits its gutter, as visuals.uat.spec.ts's list test measures it.`,
  }[lens]
  return `Check Jira ${key}'s UI. You did not build it; find where it departs.
${FRONTEND_SANDBOX} The ticket's worktree already has its own install; serve from it.
${serve}
${what}
Give each element a verdict: match, minor (a small visual difference), major (wrong placement, state, colour or behaviour, or an accessibility failure) or missing. verdict is 'fix' if any is major or missing. Put the shots in ${out}. Stop the dev server when done, and do not edit the implementation.`
}

function fixPrompt(key, findings) {
  return `${preamble(key)}${decisionText(key)}

The branch has review findings. Fix every major one and each minor one that is cheap; for a finding you judge wrong, say why in your summary. Rerun this ticket's tests and ./jclaw.sh check, and for UI findings rerun the review driver and compare again, updating the driver if its fixtures were wrong. Commit the fixes on the branch.
Findings:
${JSON.stringify(findings, null, 1)}`
}

function measurePrompt(key) {
  return `Measure for Jira ${key} on branch ${branchOf(key)} (worktree ${wtOf(key)}): ${T[key].measure}.
You hold this run's only DEV-server slot, so only you may use port 9100. Use ./gradlew playTest in a worktree (DEV mode, in-memory H2, always port 9100; the memory note on DEV reload checks lists its traps), never the live instance on 9000 or the test install, and stop it when done. Take the baseline from a temporary detached worktree of local main the same way (remove it afterwards). Validate the harness against a known-zero case first: an A-against-A run gives the noise floor. Two passes per build after a discarded warm-up. Post the table on ${key} as a Jira comment in wiki markup. If the harness cannot run against playTest, say exactly why and report the AC as unmeasured; never estimate.`
}

function landPrompt(key, build, reviews, measured) {
  return `Land Jira ${key}'s branch ${branchOf(key)} (worktree ${wtOf(key)}) on local main, per AGENTS.md's Policy. You hold this run's only landing slot, but other sessions share the main checkout ${REPO}.
1. In the worktree: /usr/bin/git rebase main. Resolve a conflict by keeping both sides' behaviour (read the other ticket's commit to understand it); if you cannot, /usr/bin/git rebase --abort and return status 'conflict'.
2. If main had moved past the branch's base, rerun this ticket's tests with -PtestJvms=2 (Gradle: ${(build.gradleTests || []).join(', ') || 'none'}; vitest: ${(build.vitestFiles || []).join(', ') || 'none'}) and ./jclaw.sh check${build.touchesFrontend ? '' : ' --backend-only'}, after the pgrep waits. A red you can name that this branch did not cause goes in notes; any other red returns 'failed'.
3. Every commit in main..HEAD must show G and the checkout's user.email in /usr/bin/git log --format='%G? %ce %h' main..HEAD; else return 'failed'.
4. In ${REPO}: confirm HEAD is main, then /usr/bin/git merge --ff-only ${branchOf(key)}. If another session's uncommitted edits block it, return 'blocked' with their paths; never stash, commit or discard them.
5. Only once /usr/bin/git rev-parse main equals the branch tip: /usr/bin/git worktree remove ${wtOf(key)} (--force only when what blocks it is untracked build output such as node_modules), then /usr/bin/git branch -d ${branchOf(key)}, never -D.
6. Jira: move ${key} to Review (transition 41), then comment in wiki markup: the commits now on main, what changed, the tests run, the review verdicts (${reviews.length} round(s)), the decisions taken (${(build.decisions || []).join(' | ') || 'none'}), ${measured ? `the measurement (${measured.measured ? 'measured' : 'NOT measured'}), ` : ''}and every check left unverified (${(build.unverified || []).join(' | ') || 'none'}).`
}

function designPrompt(id, outDir, port, extra) {
  const slug = outDir.slice(UX.length + 1).replace(/\//g, '-')
  return `Design mockup ${id} for the JClaw web app, in the app's own stack, so what the operator approves is what gets built.
Brief:
${MOCKUPS[id].brief}
${extra || ''}
Read each owner ticket (${MOCKUPS[id].owners.join(', ')}) with its comments in Jira, and docs/agents/frontend-toolchain.md.
${FRONTEND_SANDBOX}
1. Make a detached design worktree: from ${REPO}, /usr/bin/git worktree add --detach .claude/worktrees/design/${slug} HEAD (reuse it if present); then cd frontend && CI=true pnpm install.
2. Write the mockup as static Vue pages under frontend/pages/__mockup/ in that worktree, inside the app's real layout, with its tokens (frontend/assets/css/tailwind.css), shadcn-nuxt components and Heroicons, and realistic content (plausible JClaw conversations and runs, no lorem ipsum). A query parameter may select the state.
3. Serve it: JCLAW_BACKEND_PORT=9 pnpm exec nuxi dev --port ${port} in the background (port 9 has no listener, so nothing reaches the live instance on 9000). In a Playwright script, answer every /api/** request with page.route fixtures so the app shell renders signed in, and set localStorage 'jclaw-theme' to light or dark.
4. Screenshot every state at 1440x900, 1024x768 and 390x844, light and dark, to ${outDir}/shots/<state>--<theme>--<width>.png. Run axe-core (in frontend's devDependencies) with the WCAG 2.2 AA tags on each state and fix what it finds.
5. Write ${outDir}/spec.md: a table of every element with a stable id (${id}-NN), its owner ticket, its states, token classes, sizes and spacing, behaviour on hover, focus and keyboard, accessible role and name, and the shots showing it. Write ${outDir}/decisions.md: each open spec question, the recommended answer, and why.${id === 'M1' ? ` Write ${outDir}/shell.md: the frame contract the brief describes.` : ''} Copy the mockup pages to ${outDir}/source/.
6. Write ${outDir}/index.html: a self-contained review page showing the shots grouped by state, light beside dark, each captioned with its element ids, for the operator.
7. Stop the dev server, then remove the design worktree (/usr/bin/git worktree remove --force; it holds no commits).`
}

function researchPrompt() {
  return `Prepare the design brief for mockup M1 of the JClaw web app. Change no code.
Read in Jira, with comments: JF-228 (and its comment on AI Elements Vue's Queue), JF-233, JF-205, JF-213, JF-232 (and its research comment), JF-207.
Survey the current Chat page in ${REPO}/frontend: pages/chat.vue, components/chat/, the navigation sidebar, the existing side panels (ChatSubagentTranscriptPanel and the coding-run panel), frontend/assets/css/tailwind.css tokens, and how dark mode works (composables/useTheme.ts).
Look up the patterns the tickets cite: https://www.ai-elements-vue.com/components/chatbot/queue, document outlines and tree views, vertical timelines, and Claude Code's /tasks list.
Write ${UX}/M1/brief.md: the inventory of elements and states each ticket needs; the app's visual language today (tokens, radii, spacing, type scale, icons, how panels and popovers look); the constraints (WCAG 2.2 AA, reduced motion, the message box never covered, 1024 px and phone); and the open spec questions with recommended answers.
The brief to cover:
${MOCKUPS.M1.brief}`
}

function judgePrompt(variants) {
  return `Judge three competing designs for mockup M1 of the JClaw Chat page. Directories: ${variants.map(v => v.dir).join(', ')}; the brief is ${UX}/M1/brief.md.
Open every variant's shots (Read the PNGs) and spec.md. For a fair comparison with the app as it is, look at the real Chat page too (frontend/pages/chat.vue and its components).
Score each 1 to 5 on: coverage (every element and state in the brief), consistency with the existing app, WCAG 2.2 AA, legibility and density, 1024 px and phone behaviour with the message box never covered, and buildability (can a frame land first and each panel then be built on its own branch in parallel?). Pick the winner, and list the specific ideas worth grafting from the others.`
}

function checkPrompt(id, dir) {
  return `Check mockup ${id} at ${dir} independently; you did not design it. Read its brief (${id === 'M1' ? `${UX}/M1/brief.md and ` : ''}the owner tickets ${MOCKUPS[id].owners.join(', ')} in Jira), spec.md, decisions.md${id === 'M1' ? ', shell.md' : ''} and every shot.
To render a case the shots do not show, rebuild the mockup from source/ in a detached worktree of your own. ${FRONTEND_SANDBOX}
Find: an element or state a ticket needs that the mockup lacks; text below 4.5:1 or non-text below 3:1 in either theme (compute it from the token values in frontend/assets/css/tailwind.css); a hover-only action; a target under 24 by 24 px; a phone or 1024 px layout that covers the message box; a spec.md row too vague to build or review against; a decisions.md question left without a recommendation. pass is false if any is major.`
}

function reviseDesignPrompt(id, feedback) {
  return `${designPrompt(id, `${UX}/${id}`, DESIGN_PORTS[id])}

Revise the existing mockup at ${UX}/${id} rather than starting over: rebuild the design worktree from ${UX}/${id}/source/, then change it to address:
${typeof feedback === 'string' ? feedback : JSON.stringify(feedback, null, 1)}
Regenerate every affected shot, and update spec.md, decisions.md and index.html.`
}

// ── Design ───────────────────────────────────────────────────────────────────
async function designM1() {
  if (REDESIGN.M1) {
    const revised = await agent(reviseDesignPrompt('M1', REDESIGN.M1), { label: 'design:M1:revise', phase: 'Design', schema: DESIGNED })
    const check = await agent(checkPrompt('M1', `${UX}/M1`), { label: 'design:M1:check', phase: 'Design', schema: CHECKED })
    return { id: 'M1', status: check && check.pass ? 'ready' : 'ready-with-gaps', dir: `${UX}/M1`, revised, check }
  }
  const research = await agent(researchPrompt(), { label: 'design:M1:research', phase: 'Design', schema: RESEARCH })
  if (!research) return { id: 'M1', status: 'failed', stage: 'research' }
  const variants = (await parallel(M1_VARIANTS.map((v, i) => () => agent(
    designPrompt('M1', `${UX}/M1/variants/${v.name}`, 3101 + i, `Direction for this variant: ${v.idea}. The research brief is ${research.brief}. Draft all the states, but you may skip decisions.md and shell.md for a variant.`),
    { label: `design:M1:${v.name}`, phase: 'Design', schema: DESIGNED })))).filter(Boolean)
  if (!variants.length) return { id: 'M1', status: 'failed', stage: 'variants' }
  const judged = await agent(judgePrompt(variants), { label: 'design:M1:judge', phase: 'Design', schema: JUDGED })
  const winner = judged ? judged.winner : variants[0].dir
  await agent(designPrompt('M1', `${UX}/M1`, DESIGN_PORTS.M1,
    `Build the final M1 from the winning variant (${winner}; rebuild your design worktree from its source/), grafting: ${judged ? judged.graft.join('; ') : 'nothing'}. The research brief is ${research.brief}. Write decisions.md and shell.md in full.`),
  { label: 'design:M1:final', phase: 'Design', schema: DESIGNED })
  let check = null
  for (let round = 1; round <= 2; round++) {
    check = await agent(checkPrompt('M1', `${UX}/M1`), { label: `design:M1:check${round}`, phase: 'Design', schema: CHECKED })
    if (check && check.pass) return { id: 'M1', status: 'ready', dir: `${UX}/M1`, judged, check }
    if (round === 2) break
    await agent(reviseDesignPrompt('M1', check ? check.gaps : 'the check agent failed; recheck coverage of the brief yourself'), { label: `design:M1:revise${round}`, phase: 'Design', schema: DESIGNED })
  }
  return { id: 'M1', status: 'ready-with-gaps', dir: `${UX}/M1`, judged, check }
}

async function designSmall(id) {
  if (REDESIGN[id]) await agent(reviseDesignPrompt(id, REDESIGN[id]), { label: `design:${id}:revise`, phase: 'Design', schema: DESIGNED })
  else await agent(designPrompt(id, `${UX}/${id}`, DESIGN_PORTS[id]), { label: `design:${id}`, phase: 'Design', schema: DESIGNED })
  let check = await agent(checkPrompt(id, `${UX}/${id}`), { label: `design:${id}:check`, phase: 'Design', schema: CHECKED })
  // The pilot's single revision left M2 with two major gaps, so allow a second.
  for (let round = 1; round <= 2 && check && !check.pass; round++) {
    await agent(reviseDesignPrompt(id, check.gaps), { label: `design:${id}:revise${round}`, phase: 'Design', schema: DESIGNED })
    check = await agent(checkPrompt(id, `${UX}/${id}`), { label: `design:${id}:recheck${round}`, phase: 'Design', schema: CHECKED })
  }
  return { id, status: check && check.pass ? 'ready' : 'ready-with-gaps', dir: `${UX}/${id}`, check }
}

async function runDesign() {
  const wanted = Array.isArray(A.design) ? A.design : (A.approved ? [] : Object.keys(MOCKUPS))
  const ids = [...new Set([...wanted, ...Object.keys(REDESIGN)])]
    .filter(id => MOCKUPS[id] && !APPROVED.has(id) && (!MOCKUPS[id].needs || MOCKUPS[id].needs()))
  if (!ids.length) return {}
  // No phase() here: this runs beside Survey and Build, and every design agent names its phase itself.
  log(`Designing ${ids.join(', ')} for operator approval`)
  const done = await parallel(ids.map(id => () => (id === 'M1' ? designM1() : designSmall(id))))
  const out = {}
  done.filter(Boolean).forEach(d => { out[d.id] = d })
  return out
}

// ── Build, review, measure, land: a dependency DAG ───────────────────────────
const landedBefore = new Set()
const results = {}
const memo = {}
const selected = key => !ONLY || ONLY.has(key)
const isLanded = r => r && (r.status === 'landed' || r.status === 'landed-before')

function settle(key) {
  if (!memo[key]) memo[key] = runTicket(key).then(r => { results[key] = r; return r })
  return memo[key]
}

async function missingDeps(deps) {
  const rs = await Promise.all(deps.map(d => {
    if (landedBefore.has(d)) return { key: d, status: 'landed-before' }
    if (!T[d] || !selected(d)) return { key: d, status: 'not-in-run' }
    return settle(d)
  }))
  return rs.filter(r => !isLanded(r)).map(r => r.key)
}

async function reviewLoop(key, build) {
  const t = T[key]
  const lenses = t.big ? ['correctness', 'rules'] : ['correctness']
  const visual = t.mockup ? (UI_M1_OWNERS.has(key) ? ['conformance', 'interaction'] : ['conformance'])
    : (t.visual === 'chat-reference' ? ['reference'] : [])
  const rounds = []
  let current = build
  for (let round = 0; round <= MAX_FIX; round++) {
    const checks = await parallel([
      ...lenses.map(l => () => agent(codeReviewPrompt(key, current, l), { label: `review:${key}:${l}`, phase: 'Review', schema: REVIEW })),
      ...visual.map((v, i) => () => agent(visualPrompt(key, current, round, portOf(key, round) + i, v), { label: `visual:${key}:${v}`, phase: 'Review', schema: VISUAL })),
    ])
    rounds.push(checks)
    if (checks.every(c => c && (c.verdict === 'pass' || c.verdict === 'match'))) return { ok: true, build: current, rounds }
    if (round === MAX_FIX) break
    const findings = checks.filter(Boolean).flatMap(c => (c.findings
      ? c.findings
      : c.elements.filter(e => e.verdict !== 'match').map(e => ({ severity: e.verdict === 'minor' ? 'minor' : 'major', where: e.id, problem: e.note || e.verdict, fix: e.shots }))
        .concat(c.a11y.map(a => ({ severity: 'major', where: 'accessibility', problem: a })))))
    if (!findings.length) continue // a reviewer died; review again rather than fix nothing
    const fixed = await builders(() => agent(fixPrompt(key, findings), { label: `fix:${key}:${round + 1}`, phase: 'Build', schema: BUILD }))
    if (fixed && fixed.status === 'ready') current = { ...current, ...fixed, driver: fixed.driver || current.driver }
  }
  return { ok: false, build: current, rounds }
}

async function runTicket(key) {
  const t = T[key]
  if (landedBefore.has(key)) return { key, status: 'landed-before' }
  if (t.operator) return { key, status: 'operator', note: t.operator }
  const missing = await missingDeps(t.deps)
  if (missing.length) return { key, status: 'blocked', on: missing }
  if (t.gate && !gateOpen(key)) return { key, status: 'awaiting-decision', question: t.gate.question, recommended: t.gate.recommended }
  const uiApproved = Boolean(t.mockup) && uiReady(t.mockup)
  const uiWait = () => (APPROVED.has(t.mockup)
    ? { status: 'awaiting-decision', question: `Read ${UX}/${t.mockup}/decisions.md, then set decisions.${t.mockup} to 'recommended' or to the answers that differ`, recommended: null }
    : { status: 'awaiting-mockup', mockup: t.mockup })
  if (t.mockup && !t.split && !uiApproved) return { key, ...uiWait() }

  log(`${key}: building`)
  let build
  if (t.split) {
    build = await builders(() => agent(buildPrompt(key, 'server'), { label: `build:${key}:server`, phase: 'Build', schema: BUILD }))
    if (!build || build.status !== 'ready') return { key, status: 'failed', stage: 'build-server', build }
    if (!uiApproved) return { key, ...uiWait(), build, note: 'server half committed on the branch; its UI waits for the mockup and its decisions' }
    const uiMissing = await missingDeps(t.uiDeps || [])
    if (uiMissing.length) return { key, status: 'blocked', on: uiMissing, build, note: 'server half committed on the branch' }
    const ui = await builders(() => agent(buildPrompt(key, 'ui'), { label: `build:${key}:ui`, phase: 'Build', schema: BUILD }))
    if (!ui || ui.status !== 'ready') return { key, status: 'failed', stage: 'build-ui', build: ui }
    build = { ...ui, gradleTests: [...new Set([...(build.gradleTests || []), ...(ui.gradleTests || [])])], vitestFiles: [...new Set([...(build.vitestFiles || []), ...(ui.vitestFiles || [])])], decisions: [...(build.decisions || []), ...(ui.decisions || [])], unverified: [...(build.unverified || []), ...(ui.unverified || [])] }
  } else {
    build = await builders(() => agent(buildPrompt(key, 'whole'), { label: `build:${key}`, phase: 'Build', schema: BUILD }))
    if (!build || build.status !== 'ready') return { key, status: 'failed', stage: 'build', build }
  }

  const reviewed = await reviewLoop(key, build)
  if (!reviewed.ok) {
    log(`${key}: review still failing after ${MAX_FIX} fix round(s); left on its branch`)
    return { key, status: 'needs-attention', build: reviewed.build, rounds: reviewed.rounds }
  }
  const measured = t.measure
    ? await devServerLock(() => agent(measurePrompt(key), { label: `measure:${key}`, phase: 'Measure', schema: MEASURE }))
    : null
  if (!LAND) return { key, status: 'ready-unlanded', build: reviewed.build, rounds: reviewed.rounds, measured }
  const landed = await landLock(() => agent(landPrompt(key, reviewed.build, reviewed.rounds, measured), { label: `land:${key}`, phase: 'Land', schema: LANDED }))
  if (!landed || landed.status !== 'landed') return { key, status: `land-${landed ? landed.status : 'failed'}`, notes: landed && landed.notes, build: reviewed.build }
  log(`${key}: on main at ${landed.mainHead}`)
  return { key, status: 'landed', head: landed.mainHead, build: reviewed.build, rounds: reviewed.rounds, measured }
}

// ── Run ──────────────────────────────────────────────────────────────────────
const designP = runDesign()

phase('Survey')
const survey = await agent(`Read-only survey of ${REPO} for a sprint run; change nothing.
For each Jira key below: its Jira status (one jira_search, key in (...)); whether a commit on local main names it in its subject (/usr/bin/git log main --format=%s, matched with grep -P and word boundaries); how many commits its branch holds beyond main, if the branch exists; and whether its worktree exists.
${ORDER.map(k => `${k}: branch ${branchOf(k)}, worktree ${wtOf(k)}`).join('\n')}
Also report the main checkout's current branch, its uncommitted paths, and whether a full test suite is running (AGENTS.md's pgrep checks).`,
{ label: 'survey', phase: 'Survey', schema: SURVEY, effort: 'low' })
if (survey) {
  survey.tickets.filter(s => s.onMain).forEach(s => {
    landedBefore.add(s.key)
    if (!['Review', 'Done'].includes(s.jiraStatus)) log(`${s.key} is on main but Jira says ${s.jiraStatus}: skipped; fix its status by hand`)
  })
  if (survey.mainBranch !== 'main') log(`Main checkout is on ${survey.mainBranch}, not main: landings will refuse until it is back on main`)
  if (survey.fullSuiteRunning) log('A full test suite is running: builders will wait on the pgrep checks before their tests')
}

phase('Build')
const selectedKeys = ORDER.filter(selected)
log(`${selectedKeys.length} tickets, up to ${MAX_BUILDERS} builders at once; mockups approved: ${[...APPROVED].join(', ') || 'none'}`)
await Promise.all(selectedKeys.map(settle))
const design = await designP

if (Object.values(results).some(r => r.status === 'landed')) {
  await agent(`In ${REPO}, run GRAPHIFY_NO_BACKUP=1 graphify update . to refresh the code graph after this run's merges, and report whether it succeeded. Change nothing else.`,
    { label: 'graphify', phase: 'Land', effort: 'low' })
}
const integrity = await agent(`Check, without changing anything, that this run left the main checkout ${REPO} intact for the other sessions sharing it:
- symbolic links under frontend/node_modules (to depth 4, the hidden hoist folder .pnpm/node_modules included) that dangle or resolve outside ${REPO}: count them and list 5;
- cd frontend && pnpm exec vitest run test/chat-markdown.test.ts: its exit status, and whether it prints MISSING DEPENDENCY;
- /usr/bin/git status --short, and worktrees under .claude/worktrees whose branch no longer exists.
Report only.`, { label: 'integrity', phase: 'Land', effort: 'low', schema: S({ intact: BOOL, problems: STRS }, ['intact', 'problems']) })
if (integrity && integrity.intact === false) log(`Main checkout NOT intact: ${(integrity.problems || []).join('; ')}`)

const by = status => selectedKeys.filter(k => results[k] && results[k].status === status)
return {
  integrity,
  design,
  landed: by('landed'),
  readyUnlanded: by('ready-unlanded'),
  awaitingMockup: by('awaiting-mockup').map(k => ({ key: k, mockup: results[k].mockup, note: results[k].note })),
  awaitingDecision: by('awaiting-decision').map(k => ({ key: k, question: results[k].question, recommended: results[k].recommended })),
  operator: by('operator').map(k => ({ key: k, note: results[k].note })),
  blocked: by('blocked').map(k => ({ key: k, on: results[k].on })),
  needsAttention: by('needs-attention'),
  failed: by('failed').map(k => ({ key: k, stage: results[k].stage })),
  landingRefused: selectedKeys.filter(k => results[k] && String(results[k].status).startsWith('land-')).map(k => ({ key: k, status: results[k].status, notes: results[k].notes })),
  results,
  next: 'Review each mockup (index.html under _bmad-output/ux) and its decisions.md, then rerun with {approved: [...], decisions: {M1: "recommended" or your answers, ...}}; landed tickets are skipped.',
}
