export const meta = {
  name: 'test-audit',
  description: 'Judge whether existing tests check what they claim and find critical behaviour no test asserts, each claim proven by breaking the code in a scratch worktree',
  whenToUse: 'Run through /test-audit, which builds the unit plan this script takes as args',
  phases: [
    { title: 'Review', detail: 'one reviewer per unit: a card per weak test and per untested critical behaviour' },
    { title: 'Verify', detail: 'one skeptic per unit with cards, in lane worktrees: baseline run, then a break per claim' },
  ],
}

// args is /test-audit's plan, { scope, maxLoc, totalFiles, totalLoc, excluded, units }, plus head (the full sha the
// skeptics break), root (the main checkout's absolute path), logDir (where run logs go), date, and optionally lanes
// (skeptics at once, default 2, at most 3: each runs a Gradle daemon and one test JVM), reviewers (default 4) and
// maxOutputTokens.
// The Workflow tool can hand args over as JSON text.
if (typeof args === 'string') {
  try { args = JSON.parse(args) } catch (e) {
    throw new Error(`test-audit's args arrived as ${args.length} characters of text that is not JSON (${e.message}): pass the plan as an object, or audit fewer files at once`)
  }
}
if (!args || !Array.isArray(args.units) || !args.units.length) {
  throw new Error('test-audit takes the plan /test-audit builds; pass it as args')
}
for (const k of ['head', 'root', 'logDir']) if (!args[k]) throw new Error(`test-audit needs args.${k}`)
const units = args.units
const filesPlanned = units.reduce((a, u) => a + u.count, 0)
const locPlanned = units.reduce((a, u) => a + u.loc, 0)
if (filesPlanned !== args.totalFiles || locPlanned !== args.totalLoc) {
  throw new Error(`plan does not add up (${filesPlanned}/${args.totalFiles} files, ${locPlanned}/${args.totalLoc} LOC); pass the builder output unchanged`)
}
const LANES = Math.min(Math.max(Math.trunc(Number(args.lanes)) || 2, 1), 3)
const REVIEWERS = Math.min(Math.max(Math.trunc(Number(args.reviewers)) || 4, 1), 8)
const OUTPUT_CAP = budget.total || Math.trunc(Number(args.maxOutputTokens)) || null
const laneDir = (k) => `${args.root}/.claude/worktrees/test-audit/lane-${k}`

const KINDS = ['vacuous', 'loose', 'stubs-subject', 'misnamed', 'duplicate', 'trivial', 'untested']
const PROPOSALS = ['strengthen', 'rename', 'merge', 'delete', 'add']
const NEEDS_BREAK = ['vacuous', 'loose', 'stubs-subject', 'untested']

const unitFiles = (u) => u.kind === 'code'
  ? `CODE-ONLY UNIT: no test imports, routes to or names these files, so every card here is "untested":
${u.cut.map((f) => `- ${f}`).join('\n')}`
  : `TEST FILES (read each in full):
${u.tests.map((t) => `- ${t.path} (${t.loc} lines)${t.routes.length ? `; routes it calls: ${t.routes.join(', ')}` : ''}`).join('\n')}
CODE THEY IMPORT OR CALL (read what the tests exercise; conf/routes maps any URL not resolved above):
${u.cut.map((f) => `- ${f}`).join('\n')}${u.focus ? `
FOCUS: the audit was asked about ${u.focus.join(', ')}; look for untested behaviour there, not in every import.` : ''}`

const KIND_TEXT = `
CARD KINDS — a card names one defect, never a style preference:
- vacuous: the test passes whatever the behaviour it names does. Its assertions read the fixture, a value the test
  computed itself, or a stub's return, or they never reach the code under test.
- loose: it would notice the behaviour vanishing but not going wrong: contains, not-null, size > 0, no-throw or a
  bare status code, where the exact value is checkable. A contains is right when the rest is nondeterministic (an
  id, a timestamp) and the test cannot parse it out; an assertion scoped to the test's own rows is required here
  (shared tables keep earlier classes' rows), not loose.
- stubs-subject: it stubs or replaces the code under test, or the part that decides the outcome, so it checks the
  stub. Stubbing what crosses a process or network boundary (HttpFactories.runWith, registerEndpoint, a *ForTest seam
  for a provider, a clock through AppClock) is right, not this.
- misnamed: its name claims a behaviour it does not check, or it checks another one.
- duplicate: another test (name it) runs the same path through the code and makes every assertion this one makes.
- trivial: it checks nothing a caller or the operator could see go wrong: a constant, a getter, a record's equals,
  the framework or the JDK.
- untested: a critical behaviour of the code under test that no test asserts: a failure path (refused, missing,
  malformed, the upstream down), a limit on either side (n and n + 1, empty and one), a branch a user reaches.
  Critical means a defect there would lose or corrupt data, break a feature users rely on, weaken a trust or
  security check, or give a user a wrong result.
PROPOSALS: strengthen (vacuous, loose, stubs-subject), rename (misnamed), merge (duplicate), delete (trivial, a
duplicate, or a vacuous test whose behaviour another test already pins), add (untested).
SEVERITY is the consequence of the break the test misses, never your confidence: high when it would lose or
corrupt data, break a feature users rely on or weaken a trust check; medium for a wrong result a user would see;
low otherwise.`

const KEEPS = `
DELIBERATE KEEPS — never a card: a test that pins documentation, a script or config text against the code (it reads
AGENTS.md, docs/, jclaw.sh, bin/ or conf/); a reflection test that keeps a member alive; a test asserting that a seam
or a fixture works; a property test through PropertyInputs.check. Out of scope: assertion messages, test length,
comments, helper reuse, speed (/test-profile) and flakiness; mention a suspected flake in the summary only.`

const REVIEW_SCHEMA = {
  type: 'object',
  additionalProperties: false,
  required: ['unitId', 'testsReviewed', 'summary', 'cards'],
  properties: {
    unitId: { type: 'string' },
    testsReviewed: { type: 'integer', description: 'test methods (Java @Test) or it/test blocks read; 0 for a code-only unit' },
    summary: { type: 'string', description: 'two sentences: how well these tests pin their code, and the worst gap' },
    cards: {
      type: 'array',
      items: {
        type: 'object',
        additionalProperties: false,
        required: ['id', 'kind', 'proposal', 'severity', 'file', 'test', 'lines', 'codeUnderTest', 'claim', 'evidence', 'break', 'covering', 'fix'],
        properties: {
          id: { type: 'string', description: 'c1, c2, … unique in the unit' },
          kind: { type: 'string', enum: KINDS },
          proposal: { type: 'string', enum: PROPOSALS },
          severity: { type: 'string', enum: ['high', 'medium', 'low'] },
          file: { type: 'string', description: 'the test file; for untested, the production file' },
          test: { type: 'string', description: 'method name, or the describe > it title; "" for untested' },
          lines: { type: 'string' },
          codeUnderTest: { type: 'string', description: 'path:lines of the behaviour at stake' },
          claim: { type: 'string', description: 'one sentence: what this test fails to pin, or what no test asserts' },
          evidence: { type: 'string', description: 'quote the assertion or the code, concise' },
          break: {
            type: 'string',
            description: 'for vacuous, loose, stubs-subject and untested: the exact edit to production code the tests should catch and (per the claim) do not, as "<path>:<line>: replace `old` with `new`". It must compile and change only the behaviour at stake: never a throw or a deleted method that every test notices. "" for the other kinds',
          },
          covering: { type: 'string', description: 'duplicate: the other test. untested: what you grepped to show no test asserts it. Otherwise ""' },
          fix: { type: 'string', description: 'the assertion to write, the test to merge into, the new name, or the test to add' },
        },
      },
    },
  },
}

const VERDICT_SCHEMA = {
  type: 'object',
  additionalProperties: false,
  required: ['unitId', 'worktree', 'baseline', 'runs', 'verdicts', 'clean'],
  properties: {
    unitId: { type: 'string' },
    worktree: { type: 'string' },
    baseline: {
      type: 'object',
      additionalProperties: false,
      required: ['command', 'passed', 'failures'],
      properties: {
        command: { type: 'string' },
        passed: { type: 'boolean' },
        failures: { type: 'array', items: { type: 'string' }, description: 'each failing test with its first message line' },
      },
    },
    runs: { type: 'integer', description: 'test runs made, the baseline included' },
    verdicts: {
      type: 'array',
      items: {
        type: 'object',
        additionalProperties: false,
        required: ['id', 'verdict', 'proof', 'breakApplied', 'testsRun', 'result', 'proposal', 'severity', 'adjudication'],
        properties: {
          id: { type: 'string' },
          verdict: { type: 'string', enum: ['confirmed', 'refuted', 'unproven'] },
          proof: { type: 'string', enum: ['break', 'break-partial', 'reading', 'none'] },
          breakApplied: { type: 'string', description: 'the edit as applied, or ""' },
          testsRun: { type: 'array', items: { type: 'string' } },
          result: { type: 'string', description: 'e.g. "all 14 tests of ApiSideIncludeTest passed on the break"' },
          proposal: { type: 'string', enum: PROPOSALS },
          severity: { type: 'string', enum: ['high', 'medium', 'low'] },
          adjudication: { type: 'string' },
        },
      },
    },
    clean: { type: 'boolean', description: 'git status --porcelain of the lane worktree printed nothing at the end' },
  },
}

const reviewPrompt = (u) => `You are auditing part of JClaw's test suite (Play 1.x fork, Java 25; Nuxt 4 with vitest). The question
is whether each test checks what it claims, and which critical behaviour no test asserts. AGENTS.md's "Writing tests"
section, already in your context, is the bar.
UNIT ${u.id} (${u.lang === 'java' ? 'Java' : 'TypeScript'}).
${unitFiles(u)}

Read every test file in full, then the code each test exercises. For each test method (Java @Test) or it/test block,
decide whether it pins the behaviour its name claims. Write a card only for a defect; a sound test gets none. Then,
for the code these tests set out to test (the methods and routes they call), find the critical behaviour no test
asserts. Get Sonar's line coverage for those production files from the sonarqube MCP server
(mcp__sonarqube__get_file_coverage_details, key "abundent:jclaw:<path>", loaded through ToolSearch): uncovered lines
and partly covered conditions are where untested behaviour hides. It is the last release candidate's analysis, so
check that the lines still match. Covered is not asserted: a line a test runs without checking its result is still a
gap, and that is what a break shows. Before an untested or duplicate card, search the other tests
(/usr/bin/git grep -n -P '<method, message or route>' -- test frontend/test) and record what you searched in covering.
${KIND_TEXT}
${KEEPS}

Write at most 12 cards, at most 5 of them untested, most severe first. Every vacuous, loose, stubs-subject and
untested card needs its break: a skeptic will apply it in a scratch worktree and run the tests, and a card whose
tests fail on it is refuted. Pick a break that is a plausible defect (a dropped condition, an off-by-one, a wrong
field, a skipped save, a swapped branch), compiles, and changes only the behaviour at stake. You read; you never edit
a file or run a test.`

const verifyPrompt = (u, review, lane) => {
  const wt = laneDir(lane)
  const java = u.lang === 'java'
  const testList = u.tests.map((t) => t.path).join(' ')
  return `You are a skeptic checking a peer's test-audit cards for JClaw. Refute what does not hold. A claim that a test
misses a break stands only when you made that break and the tests passed on it.
UNIT ${u.id}. ${u.kind === 'code' ? `Code-only unit: ${u.cut.join(' ')}` : `Test files: ${testList}`}

YOUR WORKTREE is ${wt}, a detached checkout of ${args.head}. Edit nothing outside it, and in it only app/ and frontend/
production files, one break at a time. Never edit a test, commit, stash, push or switch branches.
1. If ${wt} does not exist: /usr/bin/git -C ${args.root} worktree add --detach ${wt} ${args.head}
   (its post-checkout hook seeds certs/.env). If it exists, /usr/bin/git -C ${wt} status --porcelain must print
   nothing; if it lists app/ or frontend/ files, an earlier skeptic left a break: /usr/bin/git -C ${wt} checkout -- app frontend.
   /usr/bin/git -C ${wt} rev-parse HEAD must print ${args.head}; if not, /usr/bin/git -C ${wt} checkout -q --detach ${args.head}.
${java ? `2. Java runs: first check that \`pgrep -fl 'gradle-wrapper[.]jar.* (test|playAutotest)( |$)' | grep -v -e --tests -e -Ptests=\`
   and \`pgrep -fl '[.]githooks/pre-push'\` print nothing; if either prints, a full suite or a push is running, so
   judge by reading first and check again before your first run. If still busy, mark the run-needing cards unproven.
   Run with one test JVM, redirected, never piped:
   cd ${wt} && rm -f build/test-results/test/TEST-*.xml && ./gradlew test --rerun -PtestJvms=1 --tests <Class> [--tests <Class>] > ${args.logDir}/${u.id}-<n>.log 2>&1; echo exit=$?
   Read each class's build/test-results/test/TEST-<Class>.xml: a <testcase> holding <failure or <error failed. A
   compile error in the log means your break does not compile: fix it once, else the card is unproven.`
    : `2. TypeScript runs: once per worktree, if ${wt}/frontend/node_modules is missing: cd ${wt}/frontend && pnpm install --frozen-lockfile.
   Run: cd ${wt}/frontend && pnpm exec vitest run <files relative to frontend/> --reporter=json --outputFile=${args.logDir}/${u.id}-<n>.json > ${args.logDir}/${u.id}-<n>.log 2>&1; echo exit=$?
   The JSON lists each test's status.`}
3. BASELINE: ${u.kind === 'code' ? (java ? 'a code-only unit has no tests of its own; compile once instead (cd ' + wt + ' && ./gradlew --quiet compileJava compileTestJava, not counted as a run), since select-tests reads the compiled classes.' : 'a code-only unit has no tests of its own, so there is none.') : "run the unit's tests unbroken, in one run."} A test that fails at baseline proves nothing
   on a break: its cards are unproven, and the failure goes in baseline.failures.
4. For each card in BREAK kinds (${NEEDS_BREAK.join(', ')}): apply its break exactly, with the Edit tool on the file
   under ${wt}, and check that /usr/bin/git -C ${wt} diff --stat shows that one file. Then run:
   - a test-level card: the test's own ${java ? 'class' : 'file'};
   - an untested card: the tests a change there reaches. ${java
    ? `In ${wt}: sha=$(/usr/bin/git stash create) && node bin/select-tests.mjs --base HEAD --head "$sha"
     prints the classes the pre-push hook would run for this change (stash create writes a commit object and touches
     no stash entry). Drop the rule checks (ArchitectureTest, CapabilityRulesTest, WallClockDisciplineTest,
     *ConformanceTest). If it prints ALL or more than 12 classes remain, run the unit's own classes plus up to 12
     that name the changed class (/usr/bin/git -C ${wt} grep -l -w <Class> -- test), and set proof to break-partial.`
    : `Run every test file that imports the changed module (/usr/bin/git -C ${wt} grep -l '<module path>' -- frontend/test), at most 12, and set proof to break-partial when there are more.`}
   Then revert at once: /usr/bin/git -C ${wt} checkout -- <file>, and check status --porcelain prints nothing.
   The tests all pass on the break: confirmed, proof break. Any of them fails: refuted, naming the failing test.
5. misnamed, duplicate and trivial cards are judged by reading (proof reading). A duplicate stands only when the
   covering test runs the same path and makes every assertion this one makes; list them in adjudication. A delete
   proposal stands only on a confirmed card; when another test does not already pin the behaviour, propose
   strengthen instead.
6. Make at most 12 test runs, the baseline included. Cards left over are unproven, proof none.
You may lower a severity or change a proposal; say why. Refute a card that misreads the test or the code, flags a
deliberate keep, or names a break that changes more than the behaviour at stake.
${KEEPS}
End with the worktree clean (clean: true) and leave it in place for the next unit.

THE CARDS (JSON):
${JSON.stringify(review.cards)}`
}

// Reviewers run ahead in their own pool; skeptics take reviewed units in lanes, each lane owning one worktree, so
// two skeptics never break the same checkout and at most LANES test JVMs run.
const pending = []
const waiters = []
let reviewsLeft = units.length
let halted = null
let streak = 0
const reviewed = new Map()
const verified = new Map()
const failed = []
const wakeOne = () => { const w = waiters.shift(); if (w) w() }
const reviewDone = () => { if (--reviewsLeft === 0) while (waiters.length) waiters.shift()() }
const capReached = () => OUTPUT_CAP && budget.spent() >= OUTPUT_CAP
const noteFailure = (id, stage, e) => {
  failed.push({ id, stage, reason: String((e && e.message) || e) })
  if (++streak >= LANES + REVIEWERS && !halted) halted = `${streak} agents failed in a row; last: ${failed.at(-1).reason}`
}

log(`Auditing ${units.length} units / ${filesPlanned} files / ${locPlanned} lines of ${args.scope}: ${REVIEWERS} reviewers, ${LANES} skeptic lanes`)
const reviewQueue = [...units]
const reviewer = async () => {
  while (reviewQueue.length && !halted) {
    if (capReached()) { halted = `output-token cap ${OUTPUT_CAP} reached`; break }
    const u = reviewQueue.shift()
    try {
      const r = await agent(reviewPrompt(u), { label: `review:${u.id} ${u.kind === 'code' ? u.cut[0] : u.tests[0].path}`, phase: 'Review', schema: REVIEW_SCHEMA })
      if (!r) throw new Error('reviewer returned nothing')
      reviewed.set(u.id, r)
      streak = 0
      if (r.cards.length) { pending.push(u); wakeOne() }
    } catch (e) {
      noteFailure(u.id, 'review', e)
    }
    reviewDone()
  }
  while (reviewQueue.length) { reviewQueue.shift(); reviewDone() }
}
const skeptic = async (lane) => {
  for (;;) {
    while (!pending.length && reviewsLeft > 0) await new Promise((r) => waiters.push(r))
    if (!pending.length || halted) return
    if (capReached()) { halted = `output-token cap ${OUTPUT_CAP} reached`; return }
    const u = pending.shift()
    try {
      const v = await agent(verifyPrompt(u, reviewed.get(u.id), lane), { label: `verify:${u.id} lane-${lane}`, phase: 'Verify', schema: VERDICT_SCHEMA })
      if (!v) throw new Error('skeptic returned nothing')
      verified.set(u.id, { ...v, lane })
      streak = 0
    } catch (e) {
      noteFailure(u.id, 'verify', e)
    }
    const done = verified.size
    if (done % 3 === 0) log(`${reviewed.size}/${units.length} reviewed, ${done} verified, ${failed.length} failed`)
  }
}
await parallel([
  ...Array.from({ length: REVIEWERS }, () => reviewer),
  ...Array.from({ length: LANES }, (_, i) => () => skeptic(i + 1)),
])

// A card the skeptic never ruled on is unjudged, and never counts as confirmed.
const findings = []
for (const u of units) {
  const r = reviewed.get(u.id)
  if (!r) continue
  const v = verified.get(u.id)
  const byId = new Map(((v && v.verdicts) || []).map((x) => [x.id, x]))
  for (const c of r.cards) {
    const x = byId.get(c.id)
    findings.push({
      unitId: u.id, ...c,
      verdict: x ? x.verdict : 'unjudged', proof: x ? x.proof : 'none',
      proposal: x ? x.proposal : c.proposal, severity: x ? x.severity : c.severity,
      breakApplied: x ? x.breakApplied : '', testsRun: x ? x.testsRun : [], result: x ? x.result : '',
      adjudication: x ? x.adjudication : 'no skeptic ruled on this card',
    })
  }
}
const sevRank = { high: 0, medium: 1, low: 2 }
findings.sort((a, b) => sevRank[a.severity] - sevRank[b.severity] || a.unitId.localeCompare(b.unitId))
const confirmed = findings.filter((f) => f.verdict === 'confirmed')
const count = (xs, key) => Object.fromEntries([...new Set(xs.map((x) => x[key]))].map((k) => [k, xs.filter((x) => x[key] === k).length]))

const unfinished = units.filter((u) => !reviewed.has(u.id) || (reviewed.get(u.id).cards.length && !verified.has(u.id)))
const remainingPlan = unfinished.length
  ? { ...args, units: unfinished, totalFiles: unfinished.reduce((a, u) => a + u.count, 0), totalLoc: unfinished.reduce((a, u) => a + u.loc, 0) }
  : null
if (halted) log(`HALTED: ${halted}. ${unfinished.length} units unfinished; resume this run, or rerun remainingPlan`)

return {
  stats: {
    scope: args.scope, head: args.head, halted,
    unitsTotal: units.length, unitsReviewed: reviewed.size, unitsVerified: verified.size,
    unitsFailed: failed, unitsUnfinished: unfinished.map((u) => u.id),
    testsReviewed: [...reviewed.values()].reduce((a, r) => a + r.testsReviewed, 0),
    cards: findings.length, byVerdict: count(findings, 'verdict'),
    confirmedByProposal: count(confirmed, 'proposal'), confirmedByKind: count(confirmed, 'kind'),
    testRuns: [...verified.values()].reduce((a, v) => a + v.runs, 0),
    baselineRed: [...verified.values()].filter((v) => !v.baseline.passed).map((v) => ({ unitId: v.unitId, failures: v.baseline.failures })),
    dirtyLanes: [...verified.values()].filter((v) => !v.clean).map((v) => v.worktree),
    outputTokensThisTurn: budget.spent(),
  },
  lanes: Array.from({ length: LANES }, (_, i) => laneDir(i + 1)),
  units: units.map((u) => ({ id: u.id, kind: u.kind, files: u.kind === 'code' ? u.cut : u.tests.map((t) => t.path), summary: reviewed.get(u.id)?.summary || null })),
  excluded: args.excluded || [],
  findings,
  remainingPlan,
}
