import { describe, it, expect } from 'vitest'
import type { SkillConversion, SkillConversionCheck, SkillImportResult } from '~/types/api'
import { announce, checkText, hasDetails, importHeadline, rowSummary, summary, valuesNote } from '~/utils/skill-conversion'

// The wording every place showing a conversion reads (JF-410, mockup M3's D2 and D8), from the converter's record.

const EMPTY: SkillConversion = { declared: [], valueFiles: [], moved: [], leftOut: [], checks: [], declaresValues: false }
const check = (over: Partial<SkillConversionCheck>): SkillConversionCheck => ({
  kind: 'warning', script: null, reads: null, names: [], movedTo: null, file: null, reason: null, text: null, ...over,
})
const declared = (...names: string[]) => names.map(name => ({ name, kind: 'secret' as const, origin: `credentials/a.json (${name.toLowerCase()})` }))
const leftOut = (...paths: string[]) => paths.map(path => ({ path, why: 'not part of the skill' }))
const moved = (from: string, to: string, files = 1) => ({ from, to, files, linkUpdated: false, note: null })
const result = (over: Partial<SkillImportResult>): SkillImportResult => ({
  status: 'imported', skillName: 'notes', message: null, warnings: [], conversion: EMPTY, version: '1.0.0',
  replacedVersion: null, heldByAgents: false, replacesOldFormat: false, ...over,
})

describe('importHeadline', () => {
  it('names a new skill', () => {
    expect(importHeadline(result({}), 'upload')).toBe('Imported \'notes\'')
  })

  it('names both versions of a replaced skill, and where the new one came from', () => {
    expect(importHeadline(result({ replacedVersion: '1.0.0', version: '1.1.0' }), 'upload'))
      .toBe('Replaced \'notes\' v1.0.0 with v1.1.0 from the upload')
    expect(importHeadline(result({ replacedVersion: '1.0.0', version: '1.1.0' }), 'catalog'))
      .toBe('Replaced \'notes\' v1.0.0 with v1.1.0 from the catalog')
  })

  it('names one version when the replacement carries the same one', () => {
    expect(importHeadline(result({ replacedVersion: '1.0.0', version: '1.0.0' }), 'upload'))
      .toBe('Replaced \'notes\' v1.0.0 with the upload')
  })
})

describe('summary', () => {
  it('says nothing changed for a skill already in the format, and offers no details', () => {
    expect(summary(EMPTY)).toBe('it was already in the vault format, so nothing in it changed.')
    expect(rowSummary(EMPTY)).toBe('Already in the vault format, so nothing in it changed.')
    expect(hasDetails(EMPTY)).toBe(false)
  })

  it('counts one value and two values', () => {
    expect(summary({ ...EMPTY, declared: declared('A') })).toBe('1 value declared.')
    expect(summary({ ...EMPTY, declared: declared('A', 'B') })).toBe('2 values declared.')
  })

  it('counts moved files, not moved entries, and splits them by destination', () => {
    expect(summary({ ...EMPTY, moved: [moved('examples/', 'references/examples/', 4)] })).toBe('4 files moved to references/.')
    expect(summary({ ...EMPTY, moved: [moved('run.py', 'tools/run.py')] })).toBe('1 file moved to tools/.')
    expect(summary({ ...EMPTY, moved: [moved('a.md', 'references/a.md'), moved('run.py', 'tools/run.py')] }))
      .toBe('1 file moved to references/ and 1 to tools/.')
  })

  it('names credentials/ once however many of its files went, and each other removed file', () => {
    const c: SkillConversion = {
      ...EMPTY,
      valueFiles: [
        { path: 'credentials/a.json', outcome: 'removed', names: ['A'], why: null },
        { path: 'credentials/b.p12', outcome: 'removed-undeclared', names: [], why: 'a binary file, which JClaw cannot read names from' },
        { path: '.env', outcome: 'removed', names: ['B'], why: null },
      ],
    }
    expect(summary(c)).toBe('credentials/ and .env removed.')
  })

  it('says a key or two keys for one file, and counts files past one', () => {
    const replaced = (path: string, ...names: string[]) => ({ path, outcome: 'keys-replaced' as const, names, why: null })
    expect(summary({ ...EMPTY, valueFiles: [replaced('config.yaml', 'A')] })).toBe('a key replaced by its name in config.yaml.')
    expect(summary({ ...EMPTY, valueFiles: [replaced('config.yaml', 'A', 'B')] })).toBe('2 keys replaced by their names in config.yaml.')
    expect(summary({ ...EMPTY, valueFiles: [replaced('a.yaml', 'A'), replaced('b.yaml', 'B')] }))
      .toBe('keys replaced by their names in 2 files.')
  })

  it('says a value or two values cut from the secrets section', () => {
    const cut = (...names: string[]) => ({ path: 'SKILL.md', outcome: 'values-removed' as const, names, why: 'its secrets section held them, where every agent reads them' })
    expect(summary({ ...EMPTY, valueFiles: [cut('A')] })).toBe('a value cut from SKILL.md\'s secrets section.')
    expect(summary({ ...EMPTY, valueFiles: [cut('A', 'B')] })).toBe('2 values cut from SKILL.md\'s secrets section.')
  })

  it('lists up to three left-out paths, and shortens four to the first and a count', () => {
    expect(summary({ ...EMPTY, leftOut: leftOut('.github/') })).toBe('.github/ left out.')
    expect(summary({ ...EMPTY, leftOut: leftOut('.github/', '.vscode/', '.DS_Store') })).toBe('.github/, .vscode/ and .DS_Store left out.')
    expect(summary({ ...EMPTY, leftOut: leftOut('.github/', '.vscode/', '.DS_Store', 'node_modules/') })).toBe('.github/ and 3 more left out.')
  })

  it('keeps the clause order: declared, moved, removed, keys replaced, left out', () => {
    const c: SkillConversion = {
      declared: declared('A'),
      valueFiles: [
        { path: 'credentials/a.json', outcome: 'removed', names: ['A'], why: null },
        { path: 'config.yaml', outcome: 'keys-replaced', names: ['B'], why: null },
      ],
      moved: [moved('run.py', 'tools/run.py')],
      leftOut: leftOut('.github/'),
      checks: [],
      declaresValues: true,
    }
    expect(summary(c)).toBe('1 value declared, 1 file moved to tools/, credentials/ removed, a key replaced by its name in config.yaml, .github/ left out.')
    expect(hasDetails(c)).toBe(true)
  })

  it('capitalizes a catalog row\'s sentence that opens with a word, and keeps a number or path as written', () => {
    const replaced = { path: 'config.yaml', outcome: 'keys-replaced' as const, names: ['A'], why: null }
    expect(rowSummary({ ...EMPTY, valueFiles: [replaced] })).toBe('A key replaced by its name in config.yaml.')
    expect(rowSummary({ ...EMPTY, leftOut: leftOut('.github/') })).toBe('.github/ left out.')
    expect(rowSummary({ ...EMPTY, declared: declared('A') })).toBe('1 value declared.')
  })
})

describe('valuesNote', () => {
  const removed = { ...EMPTY, valueFiles: [{ path: 'credentials/a.json', outcome: 'removed' as const, names: ['A'], why: null }] }

  it('is absent when no file held a value', () => {
    expect(valuesNote({ headline: '', skill: 'notes', conversion: { ...EMPTY, declared: declared('A'), declaresValues: true }, heldByAgents: true })).toBeUndefined()
  })

  it('names updating only when an agent already holds the skill', () => {
    expect(valuesNote({ headline: '', skill: 'notes', conversion: { ...removed, declaresValues: true }, heldByAgents: false }))
      .toBe('No values were kept: an agent that adds this skill shows Needs values until you set them there.')
    expect(valuesNote({ headline: '', skill: 'notes', conversion: { ...removed, declaresValues: true }, heldByAgents: true }))
      .toBe('No values were kept: an agent that adds this skill, or updates to this version, shows Needs values until you set them there.')
  })

  it('promises no Needs values when nothing was declared', () => {
    expect(valuesNote({ headline: '', skill: 'notes', conversion: removed, heldByAgents: true })).toBe('No values were kept.')
  })

  it('says the promoting agent keeps its values', () => {
    expect(valuesNote({ headline: '', skill: 'notes', conversion: { ...removed, declaresValues: true }, heldByAgents: true, promotedFrom: 'finance' }))
      .toBe('finance keeps its copy and its values. Another agent that adds this skill, or updates to this version, shows Needs values until you set them there.')
    expect(valuesNote({ headline: '', skill: 'notes', conversion: removed, heldByAgents: true, promotedFrom: 'finance' }))
      .toBe('finance keeps its copy and its values.')
  })
})

describe('checkText', () => {
  it('tells a script that read a removed file which variables to read, on every agent or on new ones only', () => {
    const c = check({ kind: 'script', script: 'tools/sync.py', reads: 'credentials/a.json', names: ['A', 'B'] })
    expect(checkText(c, false)).toBe('Check: tools/sync.py still reads credentials/a.json, which is no longer in the skill. '
      + 'It fails on every agent until it reads $A and $B instead.')
    expect(checkText(c, true)).toBe('Check: tools/sync.py still reads credentials/a.json, which is no longer in the skill. '
      + 'It fails on any agent that adds it new, until it reads $A and $B instead.')
  })

  it('tells a script whose removed file declared nothing to stop reading it', () => {
    expect(checkText(check({ kind: 'script', script: 'tools/sign.py', reads: 'credentials/client.p12' }), false))
      .toBe('Check: tools/sign.py still reads credentials/client.p12, which is no longer in the skill. It fails on every agent until it stops reading it.')
  })

  it('points a script at a moved file\'s new path', () => {
    expect(checkText(check({ kind: 'moved', script: 'tools/run.py', reads: 'scripts/helper.py', movedTo: 'tools/helper.py' }), false))
      .toBe('Check: tools/run.py still reads scripts/helper.py, which moved to tools/helper.py. It fails until it reads it there.')
  })

  it('says a key or keys became variable names', () => {
    expect(checkText(check({ kind: 'keys-replaced', script: 'config.yaml', names: ['A'] }), false))
      .toBe('Check: config.yaml held a key, which is now the text $A. It fails until it reads that variable from its environment.')
    expect(checkText(check({ kind: 'keys-replaced', script: 'config.yaml', names: ['A', 'B'] }), false))
      .toBe('Check: config.yaml held keys, which are now the text $A and $B. It fails until it reads those variables from its environment.')
  })

  it('says why a file was dropped undeclared', () => {
    expect(checkText(check({ kind: 'dropped', file: 'credentials/client.p12', reason: 'JClaw cannot read names from a binary file' }), false))
      .toBe('Check: credentials/client.p12 was dropped without a declaration, because JClaw cannot read names from a binary file. '
        + 'No agent shows Needs values for it until skill-creator declares it.')
  })

  it('passes an import warning through as written', () => {
    expect(checkText(check({ text: 'No malware scanner is set up.' }), false)).toBe('Check: No malware scanner is set up.')
  })
})

describe('announce', () => {
  it('reads the headline, summary, values note and checks, in that order', () => {
    const conversion: SkillConversion = {
      ...EMPTY,
      declared: declared('A'),
      valueFiles: [{ path: 'credentials/a.json', outcome: 'removed', names: ['A'], why: null }],
      checks: [check({ text: 'No malware scanner is set up.' })],
      declaresValues: true,
    }
    expect(announce({ headline: 'Imported \'notes\'', skill: 'notes', conversion, heldByAgents: false })).toBe(
      'Imported \'notes\': 1 value declared, credentials/ removed. No values were kept: an agent that adds this skill shows '
      + 'Needs values until you set them there. Check: No malware scanner is set up.')
  })

  it('reads only the headline and summary when nothing changed', () => {
    expect(announce({ headline: 'Imported \'notes\'', skill: 'notes', conversion: EMPTY, heldByAgents: false }))
      .toBe('Imported \'notes\': it was already in the vault format, so nothing in it changed.')
  })
})
