// Builds /test-audit's unit plan: the test files a pathspec selects, each with the production files it exercises.
//   node .claude/audit/test-plan.mjs [pathspec ...] [max-loc]   (default: test frontend/test 2000)
// A pathspec naming test files audits those. One naming app/ or frontend/ code audits the tests that reach it, and
// puts the scoped files no test reaches into code-only units, whose review looks for behaviour no test asserts.
import { execFileSync } from 'node:child_process'
import { existsSync, readFileSync } from 'node:fs'
import { basename } from 'node:path'

const argv = process.argv.slice(2)
for (const a of argv) if (a.startsWith('--')) throw new Error(`unknown flag ${a}`)
const MAX = /^\d+$/.test(argv.at(-1) || '') ? Number(argv.pop()) : 2000
const pathspecs = argv.length ? argv.map((p) => p.replace(/\/+$/, '')) : ['test', 'frontend/test']
const git = (args) => execFileSync('/usr/bin/git', args, { encoding: 'utf8', maxBuffer: 64 << 20 })
const lines = (out) => out.split('\n').filter(Boolean)
const text = (f) => readFileSync(f, 'utf8')
const loc = (f) => text(f).split('\n').length - 1

const TEST_METHOD = /@(Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\b/
const isJavaTest = (f) => /^test\/[^/]+\.java$/.test(f) && TEST_METHOD.test(text(f))
const isTsTest = (f) => /^frontend\/test\/.+\.(test|spec)\.ts$/.test(f)
const isJavaCode = (f) => f.startsWith('app/') && f.endsWith('.java')
const isTsCode = (f) => /^frontend\/(components|composables|layouts|pages|plugins|stores|tools|utils|middleware)\/.+\.(ts|vue)$/.test(f)

// Rule checks guard the whole tree rather than a behaviour, so no break in one feature's code is theirs to catch.
const ruleCheck = (f) => (/ConformanceTest\.java$/.test(f) || /^import com\.tngtech\.archunit/m.test(text(f)))
  && 'rule check (ArchUnit or conformance): guards the tree, not a behaviour'

// conf/routes paths as regexes, so a test's URL literal finds its controller: {name} is one segment, and
// {<re>name} is Play's own regex for the parameter.
function routeRegex(path) {
  const params = []
  const marked = path.replace(/\{(?:<([^>]*)>)?[^}]*\}/g, (_, re) => { params.push(re ? `(?:${re})` : '[^/]+'); return '\u0000' })
  let i = 0
  return new RegExp(`^${marked.replace(/[.*+?^$()|[\]\\]/g, '\\$&').replace(/\u0000/g, () => params[i++])}/?$`)
}
const routes = lines(text('conf/routes'))
  .map((l) => l.match(/^\s*(GET|POST|PUT|DELETE|PATCH|HEAD|\*)\s+(\/\S*)\s+([A-Z]\w*)\.(\w+)/))
  .filter(Boolean)
  .map(([, , path, ctl, action]) => ({
    re: routeRegex(path),
    file: `app/controllers/${ctl}.java`, target: `${ctl}.${action}`,
  }))
  .filter((r) => existsSync(r.file))
  // A catch-all (the SPA fallback, the API 404) matches every URL, so it says nothing about what a test reaches.
  .filter((r) => !['/zz-none', '/zz-none/zz', '/api/zz-none', '/api/zz-none/zz'].some((u) => r.re.test(u)))

// "/api/x/" + id + "/side" reads as /api/x/X/side: a joined expression stands for one path segment.
function urlLiterals(src) {
  const joined = src
    .replace(/"\s*\+\s*[\w.()[\]]+\s*\+\s*"/g, 'X')
    .replace(/"\s*\+\s*"/g, '')
    .replace(/\/"(?=\s*\+\s*[\w.()[\]]+)/g, '/X"')
  return [...new Set((joined.match(/"\/[^"\s]*"/g) || []).map((s) => s.slice(1, -1).split('?')[0].replace(/%[sd]/g, 'X')))]
}

function javaCut(f) {
  const src = text(f)
  const cut = new Set()
  const targets = new Set()
  for (const [, name] of src.matchAll(/^import\s+(?:static\s+)?([\w.]+)\s*;/gm)) {
    const parts = name.split('.')
    for (let n = parts.length; n > 1; n--) {
      const file = `app/${parts.slice(0, n).join('/')}.java`
      if (existsSync(file)) { if (isJavaCode(file)) cut.add(file); break }
    }
  }
  for (const url of urlLiterals(src)) {
    for (const r of routes) if (r.re.test(url)) { cut.add(r.file); targets.add(r.target) }
  }
  return { cut, targets }
}

function tsCut(f) {
  const cut = new Set()
  for (const [, kind, spec] of text(f).matchAll(/^import\s+(type\s+)?[^'"]*?from\s+'([^']+)'/gm)) {
    if (kind) continue
    let base = null
    if (spec.startsWith('~/') || spec.startsWith('@/')) base = `frontend/${spec.slice(2)}`
    else if (spec.startsWith('.')) base = new URL(spec, `file:///${f}`).pathname.slice(1)
    if (!base) continue
    const file = [base, `${base}.ts`, `${base}.vue`, `${base}/index.ts`].find((c) => existsSync(c) && isTsCode(c))
    if (file) cut.add(file)
  }
  return { cut, targets: new Set() }
}

const selected = lines(git(['ls-files', '--', ...pathspecs]))
const noMatch = pathspecs.filter((p) => !p.startsWith(':') && !lines(git(['ls-files', '--', p])).length)
if (noMatch.length) throw new Error(`no tracked file under ${noMatch.join(' ')}`)
const asTests = selected.filter((f) => isJavaTest(f) || isTsTest(f))
const asCode = new Set(selected.filter((f) => isJavaCode(f) || isTsCode(f)))
if (!asTests.length && !asCode.size) {
  throw new Error(`no test file, and no app/ or frontend/ code, under ${pathspecs.join(' ')}`)
}

// For code, every test is a candidate: one is kept when it imports or routes to a scoped file, or names a scoped
// Java class, as a FunctionalTest names the service it seeds through.
const candidates = asCode.size
  ? lines(git(['ls-files', '--', 'test', 'frontend/test'])).filter((f) => isJavaTest(f) || isTsTest(f))
  : asTests
const scopedClasses = [...asCode].filter((f) => f.endsWith('.java')).map((f) => basename(f, '.java'))
const namesScopedClass = scopedClasses.length ? new RegExp(`\\b(${scopedClasses.join('|')})\\b`) : null

const tests = []
const excluded = selected.filter((f) => /^test\/[^/]+Test\.java$/.test(f) && !isJavaTest(f))
  .map((path) => ({ path, reason: 'holds no test method' }))
for (const f of new Set([...asTests, ...candidates])) {
  const java = f.endsWith('.java')
  const { cut, targets } = java ? javaCut(f) : tsCut(f)
  const direct = asTests.includes(f)
  if (java && namesScopedClass) {
    for (const [, c] of text(f).matchAll(new RegExp(namesScopedClass.source, 'g'))) {
      for (const code of asCode) if (basename(code, '.java') === c) cut.add(code)
    }
  }
  if (!direct && ![...cut].some((c) => asCode.has(c))) continue
  const keep = java && ruleCheck(f)
  if (keep) { excluded.push({ path: f, reason: keep }); continue }
  tests.push({ path: f, lang: java ? 'java' : 'ts', loc: loc(f), cut: [...cut].sort(), routes: [...targets].sort() })
}
const reached = new Set(tests.flatMap((t) => t.cut))
const unreached = [...asCode].filter((f) => !reached.has(f)).map((f) => ({ path: f, loc: loc(f) }))
if (!tests.length && !unreached.length) throw new Error(`only rule checks under ${pathspecs.join(' ')}`)
const planned = new Set([...tests.map((t) => t.path), ...asCode, ...excluded.map((e) => e.path)])
const dropped = pathspecs.filter((p) => selected.includes(p) && !planned.has(p))
if (dropped.length) throw new Error(`neither a test nor audited code, so in no unit: ${dropped.join(' ')}`)

// Name order keeps a feature's test files side by side, so one reviewer sees the tests that could duplicate each
// other; Java and TypeScript never share a unit, since their tests run under different tools.
const units = []
for (const lang of ['java', 'ts']) {
  let unit = null
  for (const t of tests.filter((x) => x.lang === lang).sort((a, b) => basename(a.path).localeCompare(basename(b.path)))) {
    if (!unit || unit.loc + t.loc > MAX) units.push(unit = { lang, loc: 0, tests: [] })
    unit.tests.push(t)
    unit.loc += t.loc
  }
}
// A file no test imports, routes to or names may still be run by one through a caller; the review checks Sonar's
// line coverage for it, and the skeptic's break shows whether any test that a change there selects notices.
for (const lang of ['java', 'ts']) {
  let unit = null
  for (const f of unreached.filter((x) => x.path.endsWith('.java') === (lang === 'java')).sort((a, b) => a.path.localeCompare(b.path))) {
    if (!unit || unit.loc + f.loc > MAX) units.push(unit = { lang, kind: 'code', loc: 0, code: [] })
    unit.code.push(f)
    unit.loc += f.loc
  }
}

console.log(JSON.stringify({
  scope: pathspecs.join(' '), maxLoc: MAX,
  totalFiles: tests.length + unreached.length,
  totalLoc: tests.reduce((a, t) => a + t.loc, 0) + unreached.reduce((a, f) => a + f.loc, 0),
  tests: tests.length, codeOnly: unreached.length,
  excluded,
  units: units.map((u, i) => {
    const id = `t${String(i + 1).padStart(3, '0')}`
    if (u.kind === 'code') {
      return { id, kind: 'code', lang: u.lang, count: u.code.length, loc: u.loc, tests: [], cut: u.code.map((f) => f.path) }
    }
    const cut = [...new Set(u.tests.flatMap((t) => t.cut))].sort()
    return {
      id, kind: 'tests', lang: u.lang, count: u.tests.length, loc: u.loc,
      tests: u.tests.map(({ path, loc, routes }) => ({ path, loc, routes })), cut,
      // The scoped files among them: a code pathspec asks what is untested there, not in everything the tests import.
      ...(asCode.size ? { focus: cut.filter((c) => asCode.has(c)) } : {}),
    }
  }),
}))
