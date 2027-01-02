import type { ApiErrorDetails, ScrapeVersion, ScrapeVersionMove } from '~/types/api'
import { moved, movedTo, target, type MoveWhere } from '~/composables/useChatQueueActions'

/**
 * A scrape's versions in the operator's order, the latest first (JF-1829). A move shows at once and is taken back if the
 * server refuses it. What it did is handed to `say`, for a screen reader.
 */
export function useScrapeVersions(jobId: number, say: (text: string) => void) {
  const url = `/api/scrape-jobs/${jobId}/versions`
  const versions = ref<ScrapeVersion[]>([])
  const loadError = ref<ApiErrorDetails | null>(null)
  const { saveError: changeError, attempt } = useSaveAttempt()

  let last: Promise<unknown> = Promise.resolve()
  /** One request at a time: a listing read while a move is on its way could put back the order the move changed. */
  function inTurn<T>(request: () => Promise<T>): Promise<T> {
    const done = last.then(request)
    last = done.catch(() => {})
    return done
  }

  async function read() {
    try {
      versions.value = await $fetch<ScrapeVersion[]>(url)
      loadError.value = null
    }
    catch (e) {
      loadError.value = apiErrorDetails(e)
    }
  }

  /** Sends one change, which the server answers with the list as it then is; after a refusal the list is read again. */
  async function change(path: string, method: 'POST' | 'DELETE', body?: ScrapeVersionMove): Promise<boolean> {
    const ok = await attempt(async () => {
      versions.value = await $fetch<ScrapeVersion[]>(`${url}/${path}`, { method, body })
    })
    if (!ok) await read()
    return ok
  }

  const numbers = () => versions.value.map(version => version.number)

  function move(number: number, where: MoveWhere | number): Promise<void> {
    return inTurn(async () => {
      const before = versions.value
      const order = numbers()
      const from = order.indexOf(number)
      const to = target(order, from, where)
      if (from < 0 || to === from || to < 0 || to >= order.length) return
      const after = moved(order, number, to)
      versions.value = after.map(n => before.find(version => version.number === n)!)
      if (!await change(`${number}/move`, 'POST', { to, order })) {
        if (loadError.value) versions.value = before
        return
      }
      const latest = after[0] === order[0] ? '' : ` Version ${after[0]} is the latest version.`
      say(`Version ${number}: ${movedTo(after, number)}${latest}`)
    })
  }

  function remove(number: number): Promise<boolean> {
    return inTurn(async () => {
      const latest = numbers()[0]
      if (!await change(String(number), 'DELETE')) return false
      const now = numbers()[0]
      const successor = now === latest ? '' : ` Version ${now} is the latest version.`
      say(`Version ${number} deleted.${successor}`)
      return true
    })
  }

  return { versions, loadError, changeError, load: () => inTurn(read), move, remove }
}
