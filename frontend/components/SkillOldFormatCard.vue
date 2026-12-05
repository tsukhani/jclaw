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

/** `xs` joined as "a, b and c", each item in mono. */
function monoList(xs: string[], prefix = ''): Segment[] {
  return xs.flatMap((x, i) => {
    const sep = i === xs.length - 1 ? '' : i === xs.length - 2 ? ' and ' : ', '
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
    { t: ') that JClaw cannot read names from. Converting removes the folder with nothing declared.' }]
}

function keyFileParagraph(f: SkillValueFile): Segment[] {
  const path: Segment = { t: f.path, mono: true }
  if (f.outcome === 'values-removed') {
    return [{ t: 'SKILL.md\'s secrets section holds what looks like a key for ' }, ...monoList(f.names),
      { t: ', where every agent reads it. Converting cuts the key from the declaration.' }]
  }
  const head: Segment[] = [path, { t: ' holds what looks like a key. Converting ' }]
  if (f.outcome === 'keys-replaced') {
    return [...head, { t: 'declares ' }, ...monoList(f.names), { t: ' in SKILL.md and writes ' }, ...monoList(f.names, '$'),
      { t: ' in the file where the key was.' }]
  }
  if (f.names.length) {
    return [...head, { t: 'declares ' }, ...monoList(f.names), { t: ' in SKILL.md and removes ' }, path,
      { t: ', which holds nothing but values.' }]
  }
  return [...head, { t: `removes it with nothing declared: ${f.why ?? 'JClaw cannot read it'}.` }]
}

const valueParagraphs = computed(() => [
  ...(credentialsParagraph() ? [{ key: 'credentials/', cause: 'credentials', segments: credentialsParagraph()! }] : []),
  ...keyFiles.value.map(f => ({ key: f.path, cause: 'key-files', segments: keyFileParagraph(f) })),
])
// The converter's clutter reasons all mean "not part of the skill"; a document's says why its text could not be kept.
const isDocument = (why: string) => why.startsWith('a document')
const clutter = computed(() => props.conversion.leftOut.filter(l => !isDocument(l.why)))
const documentsLeftOut = computed(() => props.conversion.leftOut.filter(l => isDocument(l.why)))
const clutterText = computed<Segment[]>(() => {
  const n = clutter.value.length
  return [...monoList(clutter.value.map(l => l.path)), { t: ` ${n > 1 ? 'are' : 'is'} left out: not part of the skill.` }]
})
// tools/ files never move, so a move starts outside both folders or in references/, where only Markdown stays.
const movesFromOutside = computed(() => props.conversion.moved.some(m => !m.from.startsWith('references/')))
const movesFromReferences = computed(() => props.conversion.moved.some(m => m.from.startsWith('references/')))
const layoutLead = computed<Segment[]>(() => [
  { t: `${holdsValues.value ? 'It also keeps' : 'It keeps'} files ` },
  ...(movesFromOutside.value
    ? [{ t: 'outside ' }, { t: 'tools/', mono: true }, { t: ' and ' }, { t: 'references/', mono: true }]
    : []),
  ...(movesFromOutside.value && movesFromReferences.value ? [{ t: ', and files ' }] : []),
  ...(movesFromReferences.value ? [{ t: 'in ' }, { t: 'references/', mono: true }, { t: ' that are not Markdown' }] : []),
  { t: '. Converting moves them and updates the paths SKILL.md gives for them:' },
])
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
        v-if="conversion.moved.length || documentsLeftOut.length"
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
          v-for="(l, i) in documentsLeftOut"
          :key="l.path"
          :class="{ 'mt-1': conversion.moved.length || i > 0 }"
        >
          Converting leaves out <span class="font-mono">{{ l.path }}</span>: {{ l.why }}, and a skill keeps a document
          only as Markdown.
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
