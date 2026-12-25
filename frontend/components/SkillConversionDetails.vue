<script setup lang="ts">
// What a conversion declared, did to each file it removed or cut values from, moved and left out (JF-410). The
// caller sets the text color. Each section is named by its visible heading: h2 under the page's h1 "Skills", h3 under
// the details dialog's h2 title.
import { useId } from 'vue'
import type { SkillConversion, SkillValueFile } from '~/types/api'
import { nameList, namesByFate, plural, varList, type Segment } from '~/utils/skill-conversion'

const props = defineProps<{
  conversion: SkillConversion
  /** Classes for names and paths, so a neutral caller can set them apart from the muted text. */
  nameClass?: string
  level?: 2 | 3
}>()
const uid = useId()
const heading = `h${props.level ?? 2}`

/** What a removed file's names came to: a file can hold new names beside ones SKILL.md declared before. */
function removedText(f: SkillValueFile): Segment[] {
  const { added, noRoom, already } = namesByFate(props.conversion, [f])
  const names = (xs: string[]): Segment => ({ t: nameList(xs), mono: true })
  if (added.length === f.names.length) return [{ t: 'removed; its values are declared above' }]
  return [
    { t: 'removed' },
    ...(added.length ? [{ t: '; ' }, names(added), { t: ` ${added.length === 1 ? 'is' : 'are'} declared above` }] : []),
    ...(already.length ? [{ t: '; SKILL.md already declares ' }, names(already)] : []),
    ...(noRoom.length ? [{ t: '; SKILL.md\'s secrets section has no room for ' }, names(noRoom)] : []),
  ]
}
</script>

<template>
  <div class="space-y-2.5">
    <section
      v-if="conversion.declared.length"
      :aria-labelledby="`${uid}-declared`"
      data-testid="skill-result-declared"
    >
      <component
        :is="heading"
        :id="`${uid}-declared`"
        class="font-medium"
      >
        Declared in SKILL.md's secrets section ({{ conversion.declared.length }})
      </component>
      <ul class="mt-1 space-y-0.5">
        <li
          v-for="d in conversion.declared"
          :key="d.name"
          class="flex flex-wrap items-baseline gap-x-2"
        >
          <span
            class="font-mono"
            :class="nameClass"
          >{{ d.name }}</span>
          <span class="px-1 border border-current/40">{{ d.kind }}</span>
          <span class="min-w-0 break-words">from {{ d.origin }}</span>
        </li>
      </ul>
    </section>

    <section
      v-if="conversion.valueFiles.length"
      :aria-labelledby="`${uid}-values`"
      data-testid="skill-result-value-files"
    >
      <component
        :is="heading"
        :id="`${uid}-values`"
        class="font-medium"
      >
        Files removed or cleared of values ({{ conversion.valueFiles.length }})
      </component>
      <ul class="mt-1 space-y-0.5">
        <li
          v-for="f in conversion.valueFiles"
          :key="f.path"
          class="flex flex-wrap items-baseline gap-x-2"
        >
          <span
            class="font-mono break-all"
            :class="nameClass"
          >{{ f.path }}</span>
          <span
            v-if="f.outcome === 'removed' || f.outcome === 'removed-already-declared'"
            class="min-w-0 break-words"
          ><span
            v-for="(s, i) in removedText(f)"
            :key="i"
            :class="{ 'font-mono': s.mono }"
          >{{ s.t }}</span></span>
          <span
            v-else-if="f.outcome === 'removed-undeclared'"
            class="min-w-0 break-words"
          >removed with nothing declared: {{ f.why }}</span>
          <span
            v-else-if="f.outcome === 'keys-replaced'"
            class="min-w-0 break-words"
          >{{ f.names.length === 1 ? 'key' : `${f.names.length} keys` }} removed, now <span class="font-mono">{{ varList(f.names) }}</span></span>
          <span
            v-else
            class="min-w-0 break-words"
          >{{ f.names.length > 1 ? 'values' : 'a value' }} cut<template v-if="f.names.length"> from <span class="font-mono">{{ nameList(f.names) }}</span></template>: {{ f.why }}</span>
        </li>
      </ul>
    </section>

    <section
      v-if="conversion.moved.length"
      :aria-labelledby="`${uid}-moved`"
      data-testid="skill-result-moved"
    >
      <component
        :is="heading"
        :id="`${uid}-moved`"
        class="font-medium"
      >
        Moved ({{ conversion.moved.length }})
      </component>
      <ul class="mt-1 space-y-0.5">
        <li
          v-for="m in conversion.moved"
          :key="m.from"
          class="flex flex-wrap items-baseline gap-x-2"
        >
          <span
            class="font-mono break-all"
            :class="nameClass"
          >{{ m.from }}</span>
          <span aria-hidden="true">→</span>
          <span class="sr-only">to</span>
          <span
            class="font-mono break-all"
            :class="nameClass"
          >{{ m.to }}</span>
          <span v-if="m.from.endsWith('/')">({{ plural(m.files, 'file') }})</span>
          <span v-if="m.linkUpdated">· SKILL.md's link updated</span>
          <span v-if="m.note">· {{ m.note }}</span>
        </li>
      </ul>
    </section>

    <section
      v-if="conversion.leftOut.length"
      :aria-labelledby="`${uid}-left`"
      data-testid="skill-result-left-out"
    >
      <component
        :is="heading"
        :id="`${uid}-left`"
        class="font-medium"
      >
        Left out ({{ conversion.leftOut.length }})
      </component>
      <ul class="mt-1 space-y-0.5">
        <li
          v-for="l in conversion.leftOut"
          :key="l.path"
          class="flex flex-wrap items-baseline gap-x-2"
        >
          <span
            class="font-mono"
            :class="nameClass"
          >{{ l.path }}</span>
          <span>{{ l.why }}</span>
        </li>
      </ul>
    </section>
  </div>
</template>
