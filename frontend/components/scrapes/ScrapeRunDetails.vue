<script setup lang="ts">
import type { ScrapeRun } from '~/types/api'
import { egressDescription, formatRuntime, isBesideVersions, isEnded } from '~/utils/scrape-job'
import ScrapeRunStatus from '~/components/scrapes/ScrapeRunStatus.vue'

/** The run whose pages are listed: its state, counts, options and folder. */
const props = defineProps<{ run: ScrapeRun, url: string, agentName: string, latest: boolean }>()

/** Only a run that read no page has no version to come, and none to name. */
const heading = computed(() =>
  isEnded(props.run.state) && isBesideVersions(props.run) ? 'The last run' : `Version ${props.run.number}`)
const extractFields = computed(() => Object.entries(props.run.options.extract ?? {}))
</script>

<template>
  <section
    class="bg-surface-elevated border border-border min-w-0 p-4 text-sm"
    aria-labelledby="scrape-run-heading"
    data-testid="scrape-job-header"
  >
    <h2
      id="scrape-run-heading"
      tabindex="-1"
      class="text-sm font-medium text-fg-strong mb-3 outline-offset-4"
    >
      {{ heading }}<span
        v-if="latest"
        class="text-fg-muted font-normal"
      >, the latest version</span>
    </h2>
    <ScrapeRunStatus
      :run="run"
      :url="url"
    />
    <p
      v-if="run.filesMissing"
      class="text-warning mb-2"
      data-testid="scrape-files-missing"
    >
      The files of this version are gone from the workspace. The list of its pages is still here, but their text cannot
      be shown.
    </p>
    <dl class="grid grid-cols-[max-content_1fr] gap-x-4 gap-y-1 text-xs">
      <dt class="text-fg-muted">
        Agent
      </dt>
      <dd class="text-fg-primary">
        {{ agentName }}
      </dd>
      <dt class="text-fg-muted">
        Pages
      </dt>
      <dd class="text-fg-primary">
        {{ run.pagesFetched }} read of {{ run.pagesRead }} tried, {{ run.pagesDiscovered }} found
      </dd>
      <dt class="text-fg-muted">
        Running time
      </dt>
      <dd class="text-fg-primary">
        {{ formatRuntime(run.runtimeSeconds) }} of {{ run.options.maxMinutes }} min
      </dd>
      <dt class="text-fg-muted">
        Limits
      </dt>
      <dd class="text-fg-primary">
        {{ run.options.maxPages }} pages, {{ run.options.maxDepth }} links deep,
        {{ run.options.sameHostOnly ? 'same host only' : 'any host' }}
      </dd>
      <dt class="text-fg-muted">
        Output
      </dt>
      <dd class="text-fg-primary">
        {{ run.options.format }}{{ run.options.metadata ? ', with metadata' : '' }},
        language {{ run.options.language }},
        {{ run.options.respectRobots ? 'honouring robots.txt' : 'ignoring robots.txt' }}{{ run.options.seedFromSitemap ? ', seeded from sitemaps' : '' }}
      </dd>
      <dt class="text-fg-muted">
        Proxy
      </dt>
      <dd
        class="text-fg-primary"
        data-testid="scrape-proxy"
      >
        {{ egressDescription(run.egress) }}
      </dd>
      <template v-if="extractFields.length">
        <dt class="text-fg-muted">
          Fields
        </dt>
        <dd class="text-fg-primary font-mono break-all">
          <span
            v-for="([name, selector], i) in extractFields"
            :key="name"
          >{{ name }}: {{ selector }}{{ i < extractFields.length - 1 ? '; ' : '' }}</span>
        </dd>
      </template>
      <dt class="text-fg-muted">
        Folder
      </dt>
      <dd class="text-fg-primary font-mono">
        {{ run.folder }}
      </dd>
      <dt class="text-fg-muted">
        Queued
      </dt>
      <dd class="text-fg-primary">
        {{ new Date(run.askedAt).toLocaleString() }}{{ run.completedAt ? ` · ended ${new Date(run.completedAt).toLocaleString()}` : '' }}
      </dd>
    </dl>
    <details
      v-if="run.summary"
      class="mt-3"
    >
      <summary class="text-xs text-fg-muted cursor-pointer">
        Crawl summary
      </summary>
      <pre class="mt-2 text-xs whitespace-pre-wrap text-fg-primary">{{ run.summary }}</pre>
    </details>
  </section>
</template>
