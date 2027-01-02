import type { ScrapeJob } from '~/types/api'
import { scrapeSite } from '~/utils/scrape-job'

/** What a stop leaves: a version just below the latest, or the only one. */
function kept(job: ScrapeJob): string {
  if (!job.pagesFetched) return job.latest ? `Version ${job.latest.number} stays the latest version` : 'It has read no page yet'
  return job.latest
    ? `It keeps the ${job.pagesFetched} pages it has read as version ${job.runNumber}, and version ${job.latest.number} stays the latest`
    : `It keeps the ${job.pagesFetched} pages it has read`
}

/**
 * Pause, resume, stop, run again and delete for a background scrape job (JCLAW-1273), shared by the Scrapes list
 * and a job's detail view. A refused action is kept in {@code actionError} for an ApiErrorAlert;
 * stopping and deleting are confirmed inside the page first.
 *
 * @param onChanged called with the job as the server returns it after an action, or null once it is deleted
 * @param reread called when an action does not fit the state the job is in now, which the page then shows out of date
 */
export function useScrapeJobActions(
  onChanged: (job: ScrapeJob | null, id: number) => void | Promise<void>,
  reread: () => Promise<void>,
) {
  const { saveError: actionError, attempt } = useSaveAttempt()
  const { confirm } = useConfirm()
  const busy = ref<number | null>(null)

  /** Ends an action: shows the job as it left it, or as it is where it was refused for the state the job is in. */
  async function settle(ok: boolean, updated: ScrapeJob | null, id: number): Promise<boolean> {
    busy.value = null
    if (ok) await onChanged(updated, id)
    else if (actionError.value?.status === 409) await reread()
    return ok
  }

  /** POST one of the job's actions; the server answers with the job as it now is. */
  async function post(job: ScrapeJob, action: 'pause' | 'resume' | 'cancel' | 'run'): Promise<boolean> {
    busy.value = job.id
    let updated: ScrapeJob | null = null
    const ok = await attempt(async () => {
      updated = await $fetch<ScrapeJob>(`/api/scrape-jobs/${job.id}/${action}`, { method: 'POST' })
    })
    return settle(ok, updated, job.id)
  }

  const pause = (job: ScrapeJob) => post(job, 'pause')

  const resume = (job: ScrapeJob) => post(job, 'resume')

  /** With the options of its latest version, as the server picks them for a request that names none. */
  const runAgain = (job: ScrapeJob) => post(job, 'run')

  async function stop(job: ScrapeJob): Promise<boolean> {
    const confirmed = await confirm({
      title: 'Stop scrape',
      message: `Stop the scrape of ${scrapeSite(job.url)}? ${kept(job)}, but this run cannot be resumed.`,
      confirmText: 'Stop',
      variant: 'danger',
    })
    return confirmed && post(job, 'cancel')
  }

  async function remove(job: ScrapeJob): Promise<boolean> {
    const whose = job.versionCount > 1 ? `its ${job.versionCount} versions and all their` : 'its'
    const confirmed = await confirm({
      title: 'Delete scrape',
      message: `Delete the scrape of ${scrapeSite(job.url)}, ${whose} pages and files? This cannot be undone.`,
      confirmText: 'Delete',
      variant: 'danger',
    })
    if (!confirmed) return false
    busy.value = job.id
    return settle(await attempt(() => $fetch(`/api/scrape-jobs/${job.id}`, { method: 'DELETE' })), null, job.id)
  }

  return { pause, resume, stop, runAgain, remove, actionError, busy }
}
