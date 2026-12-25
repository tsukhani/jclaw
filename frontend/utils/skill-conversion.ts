import type { SkillConversion, SkillConversionCheck, SkillImportResult, SkillValueFile } from '~/types/api'

/**
 * JF-410: what an import, upload or promotion changed, and the text every place that shows it reads. The
 * summary, the values note and whether Show details appears all come from the converter's record, so no result can
 * say "nothing changed" over a change its details list.
 */
export interface ConversionResult {
  headline: string
  skill: string
  conversion: SkillConversion
  /** An agent holds a copy of a skill of this name, so the values note names updating too. */
  heldByAgents: boolean
  /** A promotion: the agent that keeps its copy and its values. */
  promotedFrom?: string
}

export const plural = (n: number, one: string, many = `${one}s`) => `${n} ${n === 1 ? one : many}`
export const nameList = (xs: string[]) => (xs.length <= 1 ? xs.join('') : `${xs.slice(0, -1).join(', ')} and ${xs.at(-1)}`)
export const varList = (xs: string[]) => nameList(xs.map(x => `$${x}`))

/** The names converting leaves out of SKILL.md's secrets section because it is full, which the converter's warning lists. */
export const undeclaredNames = (c: SkillConversion) => c.checks.filter(k => k.kind === 'warning').flatMap(k => k.names)

/** The names `files` hold: those converting adds to SKILL.md, those it has no room for, and those declared there before. */
export function namesByFate(c: SkillConversion, files: SkillValueFile[]) {
  const names = [...new Set(files.flatMap(f => f.names))]
  const declared = new Set(c.declared.map(d => d.name))
  const undeclared = new Set(undeclaredNames(c))
  return {
    added: names.filter(n => declared.has(n)),
    noRoom: names.filter(n => undeclared.has(n)),
    already: names.filter(n => !declared.has(n) && !undeclared.has(n)),
  }
}

/** The headline of an upload's or a catalog import's result. */
export function importHeadline(res: SkillImportResult, from: 'upload' | 'catalog'): string {
  const name = res.skillName ?? ''
  if (!res.replacedVersion) return `Imported '${name}'`
  const source = from === 'upload' ? 'the upload' : 'the catalog'
  return res.version && res.version !== res.replacedVersion
    ? `Replaced '${name}' v${res.replacedVersion} with v${res.version} from ${source}`
    : `Replaced '${name}' v${res.replacedVersion} with ${source}`
}

function movedCount(c: SkillConversion, dest: string) {
  return c.moved.filter(m => m.to.startsWith(dest)).reduce((n, m) => n + m.files, 0)
}

const REMOVED = new Set(['removed', 'removed-already-declared', 'removed-undeclared'])

function movedClause(c: SkillConversion): string | null {
  const refs = movedCount(c, 'references/')
  const tools = movedCount(c, 'tools/')
  if (refs && tools) return `${plural(refs, 'file')} moved to references/ and ${tools} to tools/`
  if (refs) return `${plural(refs, 'file')} moved to references/`
  return tools ? `${plural(tools, 'file')} moved to tools/` : null
}

function replacedClause(c: SkillConversion): string | null {
  const replaced = c.valueFiles.filter(f => f.outcome === 'keys-replaced')
  if (replaced.length > 1) return `keys replaced by their names in ${replaced.length} files`
  if (!replaced.length) return null
  const keys = replaced[0]!.names.length
  const which = keys === 1 ? 'a key replaced by its name' : `${keys} keys replaced by their names`
  return `${which} in ${replaced[0]!.path}`
}

/** Clauses in a fixed order: declared, moved, removed, keys replaced, left out. Empty when nothing changed. */
export function summaryClauses(c: SkillConversion): string[] {
  const out: string[] = []
  if (c.declared.length) out.push(`${plural(c.declared.length, 'value')} declared`)
  const moved = movedClause(c)
  if (moved) out.push(moved)
  const removed = c.valueFiles.filter(f => REMOVED.has(f.outcome))
  const removedNames = [
    ...(removed.some(f => f.path.startsWith('credentials/')) ? ['credentials/'] : []),
    ...removed.filter(f => !f.path.startsWith('credentials/')).map(f => f.path),
  ]
  if (removedNames.length) out.push(`${nameList(removedNames)} removed`)
  const replaced = replacedClause(c)
  if (replaced) out.push(replaced)
  const cut = c.valueFiles.filter(f => f.outcome === 'values-removed').reduce((n, f) => n + Math.max(1, f.names.length), 0)
  const values = cut === 1 ? 'a value' : `${cut} values`
  if (cut) out.push(`${values} cut from SKILL.md's secrets section`)
  if (c.leftOut.length > 3) out.push(`${c.leftOut[0]!.path} and ${c.leftOut.length - 1} more left out`)
  else if (c.leftOut.length) out.push(`${nameList(c.leftOut.map(l => l.path))} left out`)
  return out
}

/** The one rule for both toggles: the details hold a line exactly when the summary lists a change. */
export const hasDetails = (c: SkillConversion) => summaryClauses(c).length > 0

/** After the headline's colon in the banner. */
export function summary(c: SkillConversion): string {
  const clauses = summaryClauses(c)
  return clauses.length ? `${clauses.join(', ')}.` : 'it was already in the vault format, so nothing in it changed.'
}

/** A catalog row's first sentence, which stands alone. */
export function rowSummary(c: SkillConversion): string {
  const clauses = summaryClauses(c)
  if (!clauses.length) return 'Already in the vault format, so nothing in it changed.'
  const s = `${clauses.join(', ')}.`
  // A clause that opens with a number or a path keeps it as written: "credentials/ removed.", ".github/ left out."
  return /^(?:a|keys) /.test(s) ? s[0]!.toUpperCase() + s.slice(1) : s
}

/** Shown whenever a file that held a value was removed or had its keys replaced. */
export function valuesNote(r: ConversionResult): string | undefined {
  const c = r.conversion
  if (!c.valueFiles.length) return undefined
  if (r.promotedFrom) {
    return `${r.promotedFrom} keeps its copy and its values.${c.declaresValues
      ? ' Another agent that adds this skill, or updates to this version, shows Needs values until you set them there.'
      : ''}`
  }
  const who = r.heldByAgents ? 'an agent that adds this skill, or updates to this version,' : 'an agent that adds this skill'
  return c.declaresValues ? `No values were kept: ${who} shows Needs values until you set them there.` : 'No values were kept.'
}

export interface Segment { t: string, mono?: boolean }

/** One check line in parts, the paths and names set in mono. `heldByAgents` picks the text for a skill agents hold. */
export function checkSegments(c: SkillConversionCheck, heldByAgents: boolean): Segment[] {
  switch (c.kind) {
    case 'script': {
      const fails = heldByAgents ? 'It fails on any agent that adds it new, until it' : 'It fails on every agent until it'
      return [
        { t: c.script ?? '', mono: true }, { t: ' still reads ' }, { t: c.reads ?? '', mono: true },
        ...(c.names.length
          ? [{ t: `, which is no longer in the skill. ${fails} reads ` }, { t: varList(c.names), mono: true }, { t: ' instead.' }]
          : [{ t: `, which is no longer in the skill. ${fails} stops reading it.` }]),
      ]
    }
    case 'moved': return [
      { t: c.script ?? '', mono: true }, { t: ' still reads ' }, { t: c.reads ?? '', mono: true },
      { t: ', which moved to ' }, { t: c.movedTo ?? '', mono: true }, { t: '. It fails until it reads it there.' },
    ]
    case 'keys-replaced': return [
      { t: c.script ?? '', mono: true },
      { t: c.names.length === 1 ? ' held a key, which is now the text ' : ' held keys, which are now the text ' },
      { t: varList(c.names), mono: true },
      { t: `. It fails until it reads ${c.names.length === 1 ? 'that variable' : 'those variables'} from its environment.` },
    ]
    case 'dropped': return [
      { t: c.file ?? '', mono: true },
      { t: ` was dropped without a declaration, because ${c.reason ?? 'JClaw cannot read it'}. No agent shows Needs values for it until skill-creator declares it.` },
    ]
    default: return [{ t: c.text ?? '' }]
  }
}

export const checkText = (c: SkillConversionCheck, heldByAgents: boolean) =>
  `Check: ${checkSegments(c, heldByAgents).map(s => s.t).join('')}`

/** What a status region reads: headline, summary, values note and each check line, never the details. */
export function announce(r: ConversionResult): string {
  return [`${r.headline}: ${summary(r.conversion)}`, valuesNote(r), ...r.conversion.checks.map(c => checkText(c, r.heldByAgents))]
    .filter(Boolean).join(' ')
}
