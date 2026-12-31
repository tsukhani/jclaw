<script setup lang="ts">
import { InformationCircleIcon } from '@heroicons/vue/24/outline'
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
} from '~/components/ui/dialog'

const props = defineProps<{
  // All three come from /api/status and are empty until it first answers.
  productName: string
  version: string
  build: string
}>()

const EDITIONS: Record<string, string> = { free: 'Free Edition' }
const LINK_CLASS = 'text-emerald-700 dark:text-emerald-400 underline underline-offset-2 hover:decoration-2'

const open = defineModel<boolean>('open', { default: false })
const title = computed(() => `About ${props.productName}`.trim())
const edition = computed(() => EDITIONS[props.build])
// The running release's own files: the third-party notices list what that release ships.
const repoFiles = computed(() => `https://github.com/tsukhani/jclaw/blob/${props.version ? `v${props.version}` : 'main'}`)

// Picked at each opening: a tab can stay open past an occasion's last day.
const clawdia = ref(clawdiaFor(new Date()))
watch(open, (isOpen) => {
  if (isOpen) clawdia.value = clawdiaFor(new Date())
})

// By default the first link takes the focus, and on a short screen it is below the part that shows.
function focusDialog(event: Event) {
  event.preventDefault()
  ;(event.target as HTMLElement).focus({ preventScroll: true })
}
</script>

<template>
  <Dialog v-model:open="open">
    <DialogTrigger as-child>
      <button
        type="button"
        class="shrink-0 p-1.5 border border-fg-muted/40 rounded-full
               text-fg-muted hover:text-fg-strong hover:border-ring transition-colors"
        :title="title"
        :aria-label="title"
      >
        <InformationCircleIcon
          class="w-4 h-4"
          aria-hidden="true"
        />
      </button>
    </DialogTrigger>
    <DialogContent
      class="sm:max-w-md max-h-[calc(100dvh-2rem)] overflow-y-auto outline-hidden"
      @open-auto-focus="focusDialog"
    >
      <DialogHeader class="items-center text-center sm:items-center sm:text-center">
        <img
          :src="clawdia.src"
          :alt="clawdia.alt"
          :width="clawdia.width"
          :height="clawdia.height"
          class="select-none mb-2"
        >
        <DialogTitle>{{ title }}</DialogTitle>
        <DialogDescription>
          <span
            v-if="edition"
            data-testid="about-edition"
            class="block text-base font-semibold text-emerald-700 dark:text-emerald-400"
          >{{ productName }} {{ edition }}</span>
          <span
            v-if="version"
            data-testid="about-version"
            class="block"
          >Version {{ version }}</span>
        </DialogDescription>
      </DialogHeader>
      <div class="space-y-3 border-t border-border pt-4 text-center text-sm text-fg-muted">
        <p data-testid="about-copyright">
          Copyright © 2026-2027 Abundent Sdn Bhd. JClaw's code is released under the
          <a
            :href="`${repoFiles}/LICENSE`"
            target="_blank"
            rel="noopener"
            :class="LINK_CLASS"
          >MIT License</a>.
        </p>
        <p data-testid="about-trademark">
          "JClaw", "JClaw Pro" and the JClaw logo are trademarks of Abundent Sdn Bhd. The MIT License gives no right
          to use them: see the
          <a
            :href="`${repoFiles}/TRADEMARK.md`"
            target="_blank"
            rel="noopener"
            :class="LINK_CLASS"
          >trademark policy</a>.
        </p>
        <p>
          <a
            :href="`${repoFiles}/THIRD-PARTY-NOTICES.md`"
            target="_blank"
            rel="noopener"
            :class="LINK_CLASS"
          >Third-party notices</a>
        </p>
      </div>
    </DialogContent>
  </Dialog>
</template>
