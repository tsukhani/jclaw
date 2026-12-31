<script setup lang="ts">
import {
  BugAntIcon,
  CheckIcon,
  ClipboardIcon,
  EnvelopeIcon,
  HeartIcon,
  SparklesIcon,
  XMarkIcon,
} from '@heroicons/vue/24/outline'
import IconInfo from '~/components/IconInfo.vue'
import {
  Dialog,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogTitle,
  DialogTrigger,
} from '~/components/ui/dialog'

const props = defineProps<{
  // All but newVersion come from /api/status and are empty until it first answers.
  productName: string
  version: string
  build: string
  frameworkVersion?: string
  webBuild?: string
  /** A release newer than the running one, or empty. */
  newVersion?: string
}>()

const EDITIONS: Record<string, string> = { free: 'Free Edition' }
const REPO = 'https://github.com/tsukhani/jclaw'
const LINK_CLASS = 'text-emerald-700 dark:text-emerald-400 underline underline-offset-2 hover:decoration-2'

const open = defineModel<boolean>('open', { default: false })
const title = computed(() => `About ${props.productName}`.trim())
const edition = computed(() => EDITIONS[props.build])
const tag = computed(() => props.version && `v${props.version}`)
// The running release's own files: the third-party notices list what that release ships.
const repoFiles = computed(() => `${REPO}/blob/${tag.value || 'main'}`)

const links = computed(() => [
  { label: 'Release Notes', icon: SparklesIcon, href: tag.value ? `${REPO}/releases/tag/${tag.value}` : `${REPO}/releases` },
  { label: 'Credits', icon: HeartIcon, href: `${repoFiles.value}/README.md#where-jclaw-comes-from` },
  { label: 'Report an Issue', icon: BugAntIcon, href: `${REPO}/issues` },
  { label: 'Contact Support', icon: EnvelopeIcon, href: 'mailto:support@abundent.com' },
])

const legalLinks = computed(() => [
  { label: 'MIT License', href: `${repoFiles.value}/LICENSE` },
  { label: 'Trademark Policy', href: `${repoFiles.value}/TRADEMARK.md` },
  { label: 'Third-Party Notices', href: `${repoFiles.value}/THIRD-PARTY-NOTICES.md` },
])

// Picked at each opening: a tab can stay open past an occasion's last day.
const clawdia = ref(clawdiaFor(new Date()))
// Not in /api/status, which answers without a sign-in.
const java = ref<string | null>('…')
const copyState = ref<'idle' | 'copied' | 'failed'>('idle')

watch(open, async (isOpen) => {
  if (!isOpen) return
  clawdia.value = clawdiaFor(new Date())
  copyState.value = 'idle'
  try {
    const runtime = await $fetch<{ currentVersion: string, distribution: string | null, kind: string }>('/api/system/java-runtime')
    java.value = `${runtime.currentVersion} (${[runtime.distribution, runtime.kind].filter(Boolean).join(', ')})`
  }
  catch {
    java.value = null
  }
})

const details = computed(() => [
  { label: 'Java', value: java.value },
  { label: 'Framework', value: props.frameworkVersion },
  { label: 'Web Build', value: props.webBuild, short: props.webBuild?.slice(0, 8) },
].filter(d => d.value))

async function copyDetails() {
  const lines = [
    [props.productName, props.version, edition.value && `(${edition.value})`].filter(Boolean).join(' '),
    ...details.value.map(d => `${d.label}: ${d.value}`),
    `Browser: ${navigator.userAgent}`,
  ]
  try {
    await navigator.clipboard.writeText(lines.join('\n'))
    copyState.value = 'copied'
  }
  catch {
    // Browsers offer no clipboard on a plain-http address other than localhost.
    copyState.value = 'failed'
  }
}

const COPY_LABELS = { idle: 'Copy Details', copied: 'Copied', failed: 'Select the text to copy it' }

// By default the first link takes the focus. The scrolling part takes it instead, so the arrow keys scroll.
const body = useTemplateRef<HTMLElement>('body')
function focusBody(event: Event) {
  event.preventDefault()
  body.value?.focus({ preventScroll: true })
}
</script>

<template>
  <Dialog v-model:open="open">
    <DialogTrigger as-child>
      <button
        type="button"
        class="group shrink-0 inline-flex items-center justify-center size-8.5 max-[22.5rem]:size-7.5
               border border-fg-muted/40 hover:border-ring rounded-full transition-colors"
        :title="title"
        :aria-label="title"
      >
        <!-- A solid mark in a ring, as the GitHub button beside it is drawn. -->
        <span
          class="inline-flex items-center justify-center size-5.5 rounded-full
                 bg-fg-muted group-hover:bg-fg-strong text-surface-elevated transition-colors"
        >
          <IconInfo class="size-4" />
        </span>
      </button>
    </DialogTrigger>
    <DialogContent
      class="flex flex-col gap-0 p-0 overflow-hidden rounded-xl sm:max-w-md max-h-[calc(100dvh-2rem)]"
      :show-close-button="false"
      @open-auto-focus="focusBody"
    >
      <!-- Outside the scrolling part, so it stays in reach on a short screen. -->
      <DialogClose
        class="absolute top-3 right-3 z-10 p-1.5 rounded-full bg-muted text-fg-muted hover:text-fg-strong transition-colors"
        title="Close"
      >
        <XMarkIcon
          class="w-4 h-4"
          aria-hidden="true"
        />
      </DialogClose>
      <div
        ref="body"
        tabindex="-1"
        class="min-h-0 overflow-y-auto outline-hidden"
      >
        <div class="flex flex-col items-center px-6 pt-7 pb-5 text-center bg-radial-[at_50%_30%] from-emerald-500/25 to-transparent to-70%">
          <img
            :src="clawdia.src"
            :alt="clawdia.alt"
            :width="clawdia.width"
            :height="clawdia.height"
            class="select-none drop-shadow-lg"
          >
          <DialogTitle class="mt-3 text-2xl font-bold text-fg-strong">
            <template v-if="productName">
              <span class="sr-only">About </span>{{ productName }}
            </template>
            <template v-else>
              About
            </template>
          </DialogTitle>
          <DialogDescription class="mt-2 flex flex-wrap items-center justify-center gap-2 text-xs font-medium">
            <span
              v-if="edition"
              data-testid="about-edition"
              class="px-2.5 py-1 rounded-full bg-emerald-700 text-white"
            >{{ edition }}</span>
            <span
              v-if="version"
              data-testid="about-version"
              class="px-2.5 py-1 rounded-full bg-muted text-fg-primary"
            >Version {{ version }}</span>
          </DialogDescription>
          <p class="mt-3 text-sm text-fg-muted">
            by <a
              href="https://abundent.com"
              target="_blank"
              rel="noopener"
              :class="LINK_CLASS"
            >Abundent Sdn Bhd</a>
          </p>
          <NuxtLink
            v-if="newVersion"
            to="/settings?section=maintenance"
            data-testid="about-update"
            class="mt-2 text-sm font-medium text-warning underline underline-offset-2 hover:decoration-2"
            @click="open = false"
          >
            Version {{ newVersion }} is available
          </NuxtLink>
        </div>

        <div class="px-4 sm:px-6 pb-6 space-y-4">
          <ul class="grid grid-cols-2 gap-2">
            <li
              v-for="link in links"
              :key="link.label"
            >
              <a
                :href="link.href"
                :target="link.href.startsWith('mailto:') ? undefined : '_blank'"
                rel="noopener"
                class="flex items-center gap-2 h-full px-2.5 sm:px-3 py-2 rounded-lg border border-fg-muted/40 text-sm
                       text-fg-primary hover:text-fg-strong hover:border-ring hover:bg-muted transition-colors"
              >
                <component
                  :is="link.icon"
                  class="w-4 h-4 shrink-0 text-emerald-700 dark:text-emerald-400"
                  aria-hidden="true"
                />
                {{ link.label }}
              </a>
            </li>
          </ul>

          <section
            aria-labelledby="about-system"
            class="rounded-lg bg-muted px-3 py-2.5 text-xs"
          >
            <div class="flex items-center justify-between gap-3">
              <h3
                id="about-system"
                class="font-semibold text-fg-primary"
              >
                System Details
              </h3>
              <button
                type="button"
                class="inline-flex items-center gap-1 -my-1 py-1 font-medium text-emerald-700 dark:text-emerald-400 hover:underline"
                @click="copyDetails"
              >
                <component
                  :is="copyState === 'copied' ? CheckIcon : ClipboardIcon"
                  class="w-3.5 h-3.5"
                  aria-hidden="true"
                />
                {{ COPY_LABELS[copyState] }}
              </button>
              <span
                role="status"
                class="sr-only"
              >{{ copyState === 'idle' ? '' : COPY_LABELS[copyState] }}</span>
            </div>
            <dl
              data-testid="about-details"
              class="mt-1.5 space-y-1"
            >
              <div
                v-for="d in details"
                :key="d.label"
                class="flex justify-between gap-4"
              >
                <dt class="shrink-0 text-fg-muted">
                  {{ d.label }}
                </dt>
                <dd class="min-w-0 truncate font-mono text-fg-primary">
                  {{ d.short ?? d.value }}
                </dd>
              </div>
            </dl>
          </section>

          <div class="space-y-2 text-center text-xs text-fg-muted">
            <p data-testid="about-copyright">
              Copyright © 2026-2027 Abundent Sdn Bhd. JClaw's code is released under the MIT License.
            </p>
            <p data-testid="about-trademark">
              "JClaw", "JClaw Pro" and the JClaw logo are trademarks of Abundent Sdn Bhd. The MIT License gives no
              right to use them.
            </p>
            <ul class="flex flex-wrap justify-center gap-x-4">
              <li
                v-for="link in legalLinks"
                :key="link.label"
              >
                <a
                  :href="link.href"
                  target="_blank"
                  rel="noopener"
                  class="inline-block py-1"
                  :class="LINK_CLASS"
                >{{ link.label }}</a>
              </li>
            </ul>
          </div>
        </div>
      </div>
    </DialogContent>
  </Dialog>
</template>
