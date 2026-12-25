<script setup lang="ts">
// The viewer's card for a library skill not yet in the vault format (JF-410): one paragraph per cause the mark's
// rule found, from the converter's dry run, so it names what converting would declare, remove and move.
import { computed, useId } from 'vue'
import { ArchiveBoxIcon } from '@heroicons/vue/24/outline'
import type { SkillConversion, SkillValueFile } from '~/types/api'
import { nameList, plural, type Segment } from '~/utils/skill-conversion'

const props = defineProps<{
  conversion: SkillConversion
  /** The library copy's SKILL.md, once read; it says whether a secrets section is there to name. */
  skillMd: string | null
  /** Agents holding their own copy of this skill, which converting the library copy leaves as they are. */
  agentsWithCopies: string[]
}>()
const titleId = useId()

/** What follows item `i` of `n` in "a, b and c". */
function separator(i: number, n: number): string {
  if (i === n - 1) return ''
  return i === n - 2 ? ' and ' : ', '
}

/** `xs` joined as "a, b and c", each item in mono. */
function monoList(xs: string[], prefix = ''): Segment[] {
  return xs.flatMap((x, i) => {
    const sep = separator(i, xs.length)
    return sep ? [{ t: `${prefix}${x}`, mono: true }, { t: sep }] : [{ t: `${prefix}${x}`, mono: true }]
  })
}

const credentialFiles = computed(() => props.conversion.valueFiles.filter(f => f.path.startsWith('credentials/')))
const keyFiles = computed(() => props.conversion.valueFiles.filter(f => !f.path.startsWith('credentials/')))
/** The names converting adds from `files`, in the order it declares them. */
function declaredFrom(files: SkillValueFile[]): string[] {
  return props.conversion.declared.filter(d => files.some(f => d.origin.startsWith(`${f.path} (`))).map(d => d.name)
}
const holdsValues = computed(() => props.conversion.valueFiles.length > 0)
const removesFiles = computed(() => credentialFiles.value.length > 0
  || keyFiles.value.some(f => f.outcome.startsWith('removed')))

function credentialsParagraph(): Segment[] | null {
  const files = credentialFiles.value
  if (!files.length) return null
  const folder: Segment = { t: 'credentials/', mono: true }
  const paths = monoList(files.map(f => f.path))
  const names = declaredFrom(files)
  if (names.length) {
    // Until SKILL.md is read, only the text that is true either way: its values are not declared there.
    const lead: Segment[] = props.skillMd === null || /^```secrets\b/m.test(props.skillMd)
      ? [{ t: 'It keeps a ' }, folder, { t: ' folder of blank placeholders (' }, ...paths,
          { t: ') whose values its SKILL.md does not declare. So an agent that adds it does not show Needs values for them: ' }]
      : [{ t: 'Its SKILL.md has no secrets section, and it keeps a ' }, folder, { t: ' folder of blank placeholders (' },
          ...paths, { t: '). So an agent that adds it never shows Needs values: ' }]
    return [...lead, { t: 'its scripts read their keys from that folder in the agent\'s copy. Converting declares ' },
      ...monoList(names), { t: ' in SKILL.md and removes the folder.' }]
  }
  const already = files.flatMap(f => (f.outcome === 'removed-already-declared' ? f.names : []))
  if (already.length) {
    return [{ t: 'It keeps a ' }, folder, { t: ' folder of blank placeholders (' }, ...paths,
      { t: ') beside the secrets section that already declares ' }, ...monoList(already),
      { t: '. Converting removes the folder.' }]
  }
  return [{ t: 'It keeps a ' }, folder, { t: ' folder (' }, ...paths,
    { t: ') that holds no value JClaw can declare. Converting removes the folder with nothing declared.' }]
}

/** "declares A and B in SKILL.md and ", or nothing: a file can hold only names SKILL.md already declares. */
function declares(f: SkillValueFile): Segment[] {
  const added = f.names.filter(name => props.conversion.declared.some(d => d.name === name))
  return added.length ? [{ t: 'declares ' }, ...monoList(added), { t: ' in SKILL.md and ' }] : []
}

/**
 * Only `values-removed` and `keys-replaced` mean a key was found: a file of values can hold settings alone, or blanks.
 * A `keys-replaced` path is where the converted file lands, so the text says what converting writes there.
 */
function keyFileParagraph(f: SkillValueFile): Segment[] {
  const path: Segment = { t: f.path, mono: true }
  switch (f.outcome) {
    case 'values-removed':
      return [{ t: 'SKILL.md\'s secrets section holds what looks like a key' },
        ...(f.names.length ? [{ t: ' for ' }, ...monoList(f.names)] : []),
        { t: `, where every agent reads it. Converting cuts ${f.names.length ? 'the key from the declaration' : 'the line it is on'}.` }]
    case 'keys-replaced':
      return [{ t: 'Converting ' }, ...declares(f), { t: 'writes ' }, ...monoList(f.names, '$'), { t: ' in ' }, path,
        { t: ` in place of ${f.names.length === 1 ? 'what looks like a key' : 'what look like keys'}.` }]
    case 'removed':
      return [{ t: 'Converting ' }, ...declares(f), { t: 'removes ' }, path, { t: ', which holds nothing but values.' }]
    case 'removed-already-declared':
      return [{ t: 'SKILL.md already declares ' }, ...monoList(f.names), { t: '. Converting removes ' }, path,
        { t: ', which holds nothing but values.' }]
    case 'removed-undeclared':
      return [{ t: 'Converting removes ' }, path, { t: ` with nothing declared: ${f.why ?? 'JClaw cannot read it'}.` }]
  }
}

const valueParagraphs = computed(() => [
  ...(credentialsParagraph() ? [{ key: 'credentials/', cause: 'credentials', segments: credentialsParagraph()! }] : []),
  ...keyFiles.value.map(f => ({ key: f.path, cause: 'key-files', segments: keyFileParagraph(f) })),
])
// The converter's clutter reasons all mean "not part of the skill"; a reason starting "a " says why a file's text could
// not be kept: a document's, or one whose encoding JClaw cannot read.
const isClutter = (why: string) => !why.startsWith('a ')
const clutter = computed(() => props.conversion.leftOut.filter(l => isClutter(l.why)))
const textLeftOut = computed(() => props.conversion.leftOut.filter(l => !isClutter(l.why)))
const clutterText = computed<Segment[]>(() => {
  const n = clutter.value.length
  return [...monoList(clutter.value.map(l => l.path)), { t: ` ${n > 1 ? 'are' : 'is'} left out: not part of the skill.` }]
})
// A move starts outside both folders, in references/, where only Markdown stays, or in tools/, which keeps every
// file but a document such as a PDF, which becomes Markdown in references/.
const inTools = (path: string) => path.startsWith('tools/')
const inReferences = (path: string) => path.startsWith('references/')
const layoutLead = computed<Segment[]>(() => {
  const moved = props.conversion.moved
  const groups: Segment[][] = [
    ...(moved.some(m => !inTools(m.from) && !inReferences(m.from))
      ? [[{ t: 'files outside ' }, { t: 'tools/', mono: true }, { t: ' and ' }, { t: 'references/', mono: true }]]
      : []),
    ...(moved.some(m => inReferences(m.from))
      ? [[{ t: 'files in ' }, { t: 'references/', mono: true }, { t: ' that are not Markdown' }]]
      : []),
    ...(moved.some(m => inTools(m.from))
      ? [[{ t: 'documents in ' }, { t: 'tools/', mono: true }, { t: ' that are not Markdown' }]]
      : []),
  ]
  return [
    { t: holdsValues.value ? 'It also keeps ' : 'It keeps ' },
    ...groups.flatMap((g, i) => [...(i === 0 ? [] : [{ t: i === groups.length - 1 ? ', and ' : ', ' }]), ...g]),
    { t: '. Converting moves them and updates the paths SKILL.md gives for them:' },
  ]
})
const howToConvert = computed(() => 'To convert it, import it from the catalog again, upload its zip again, or promote an '
  + `agent's copy of it. JClaw then tells you what it changed${removesFiles.value ? ', and names any script that still reads a file it removes' : ''}.`)
const copiesText = computed(() => {
  const agents = props.agentsWithCopies
  if (agents.length === 1) {
    return `Converting changes only this library copy. ${agents[0]} keeps its own copy${holdsValues.value ? ', and its values,' : ''} until you update it.`
  }
  return `Converting changes only this library copy. ${nameList(agents)} keep their own copies${holdsValues.value ? ', and their values,' : ''} until you update them.`
})
</script>

<template>
  <section
    class="bg-surface-elevated border border-border px-4 py-3"
    :aria-labelledby="titleId"
    data-testid="skill-old-format"
  >
    <div class="flex flex-wrap items-center gap-x-2 gap-y-0.5 mb-2">
      <ArchiveBoxIcon
        class="w-4 h-4 text-fg-muted"
        aria-hidden="true"
      />
      <h2
        :id="titleId"
        class="text-xs font-medium text-fg-muted uppercase tracking-wider whitespace-nowrap"
      >
        Old format
      </h2>
      <span class="text-xs text-fg-muted normal-case tracking-normal">
        not yet converted to the vault format
      </span>
    </div>
    <div class="space-y-1.5 text-xs text-fg-primary max-w-prose">
      <p
        v-for="para in valueParagraphs"
        :key="para.key"
        :data-cause="para.cause"
      >
        <span
          v-for="(s, i) in para.segments"
          :key="i"
          :class="{ 'font-mono': s.mono }"
        >{{ s.t }}</span>
      </p>
      <div
        v-if="conversion.moved.length || textLeftOut.length"
        data-cause="layout"
      >
        <template v-if="conversion.moved.length">
          <p>
            <span
              v-for="(s, i) in layoutLead"
              :key="i"
              :class="{ 'font-mono': s.mono }"
            >{{ s.t }}</span>
          </p>
          <ul class="mt-1 space-y-0.5 pl-3">
            <li
              v-for="m in conversion.moved"
              :key="m.from"
              class="flex flex-wrap items-baseline gap-x-2"
            >
              <span class="font-mono break-all">{{ m.from }}</span>
              <span aria-hidden="true">→</span>
              <span class="sr-only">to</span>
              <span class="font-mono break-all">{{ m.to }}</span>
              <span
                v-if="m.from.endsWith('/')"
                class="text-fg-muted"
              >({{ plural(m.files, 'file') }})</span>
              <span
                v-if="m.note"
                class="text-fg-muted"
              >· {{ m.note }}</span>
            </li>
          </ul>
          <p
            v-if="clutter.length"
            class="mt-1"
          >
            <span
              v-for="(s, i) in clutterText"
              :key="i"
              :class="{ 'font-mono': s.mono }"
            >{{ s.t }}</span>
          </p>
        </template>
        <p
          v-for="(l, i) in textLeftOut"
          :key="l.path"
          :class="{ 'mt-1': conversion.moved.length || i > 0 }"
        >
          Converting leaves out <span class="font-mono">{{ l.path }}</span>: {{ l.why }}, {{ l.why.startsWith('a document')
            ? 'and a skill keeps a document only as Markdown' : 'so JClaw cannot check it for keys' }}.
        </p>
      </div>
      <p>{{ howToConvert }}</p>
      <p
        v-if="agentsWithCopies.length"
        class="text-fg-muted"
      >
        {{ copiesText }}
      </p>
    </div>
  </section>
</template>
