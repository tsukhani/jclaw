import type { SkillConversion, SkillConversionCheck, SkillImportResult } from '~/types/api'

/**
 * JF-410 (mockup M3): what an import, upload or promotion changed, and the text every place that shows it reads. The
 * summary, the values note and whether Show details appears all come from the converter's record, so no result can
 * say "nothing changed" over a change its details list (M3's D2).
 */
export interface ConversionResult {
  headline: string
  skill: string
  conversion: SkillConversion
  /** An agent holds a copy of a skill of this name, so the values note names updating too (D8). */
  heldByAgents: boolean
  /** A promotion: the agent that keeps its copy and its values. */
  promotedFrom?: string
}

export const plural = (n: number, one: string, many = `${one}s`) => `${n} ${n === 1 ? one : many}`
export const nameList = (xs: string[]) => (xs.length <= 1 ? xs.join('') : `${xs.slice(0, -1).join(', ')} and ${xs.at(-1)}`)
export const varList = (xs: string[]) => nameList(xs.map(x => `$${x}`))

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

/** Clauses in a fixed order: declared, moved, removed, keys replaced, left out. Empty when nothing changed. */
export function summaryClauses(c: SkillConversion): string[] {
  const out: string[] = []
  if (c.declared.length) out.push(`${plural(c.declared.length, 'value')} declared`)
  const refs = movedCount(c, 'references/')
  const tools = movedCount(c, 'tools/')
  if (refs && tools) out.push(`${plural(refs, 'file')} moved to references/ and ${tools} to tools/`)
  else if (refs) out.push(`${plural(refs, 'file')} moved to references/`)
  else if (tools) out.push(`${plural(tools, 'file')} moved to tools/`)
  const removed = c.valueFiles.filter(f => REMOVED.has(f.outcome))
  const removedNames = [
    ...(removed.some(f => f.path.startsWith('credentials/')) ? ['credentials/'] : []),
    ...removed.filter(f => !f.path.startsWith('credentials/')).map(f => f.path),
  ]
  if (removedNames.length) out.push(`${nameList(removedNames)} removed`)
  const replaced = c.valueFiles.filter(f => f.outcome === 'keys-replaced')
  const keys = replaced.reduce((n, f) => n + f.names.length, 0)
  if (replaced.length === 1) {
    out.push(`${keys === 1 ? 'a key' : `${keys} keys`} replaced by ${keys === 1 ? 'its name' : 'their names'} in ${replaced[0]!.path}`)
  }
  else if (replaced.length > 1) out.push(`keys replaced by their names in ${replaced.length} files`)
  const cut = c.valueFiles.filter(f => f.outcome === 'values-removed').reduce((n, f) => n + Math.max(1, f.names.length), 0)
  if (cut) out.push(`${cut === 1 ? 'a value' : `${cut} values`} cut from SKILL.md's secrets section`)
  if (c.leftOut.length > 3) out.push(`${c.leftOut[0]!.path} and ${c.leftOut.length - 1} more left out`)
  else if (c.leftOut.length) out.push(`${nameList(c.leftOut.map(l => l.path))} left out`)
  return out
}

/** The one rule for both toggles: the details hold a line exactly when the summary lists a change (M3-14, M3-20). */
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

/** Shown whenever a file that held a value was removed or had its keys replaced (M3-12). */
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

/** One check line in parts, the paths and names set in mono (M3-13). `heldByAgents` picks D8's second text. */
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

/** What a status region reads: headline, summary, values note and each check line, never the details (D5). */
export function announce(r: ConversionResult): string {
  return [`${r.headline}: ${summary(r.conversion)}`, valuesNote(r), ...r.conversion.checks.map(c => checkText(c, r.heldByAgents))]
    .filter(Boolean).join(' ')
}
