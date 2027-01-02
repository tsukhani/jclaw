/**
 * Composable for mutating API calls ($fetch POST/PUT/DELETE) with consistent
 * error handling and loading state. Replaces the scattered, inconsistent
 * try/catch patterns across pages.
 *
 * Usage:
 *   const { mutate, loading, error, errorDetails } = useApiMutation()
 *   await mutate('/api/agents/1', { method: 'DELETE' })
 */
import type { ApiErrorBody, ApiErrorDetails, ScrapeWithAddress } from '~/types/api'

/**
 * Normalize a thrown `$fetch` error into the canonical envelope (JCLAW-1131). `$fetch`
 * surfaces the parsed body as `error.data`; a failure that never reached the server has none,
 * which is what leaves `code` and `template` null. `message` then is the transport's own text
 * (method, URL, and the status or `<no response>`), which is all such a failure has to say.
 * ofetch writes the status as `<status> <statusText>`, and the status text can be empty, so the
 * message is trimmed.
 */
export function apiErrorDetails(e: unknown): ApiErrorDetails {
  const err = e as { data?: Partial<ApiErrorBody> & { field?: unknown, paths?: unknown, scrape?: ScrapeWithAddress }, status?: number, statusCode?: number } | undefined
  const data = err?.data
  const thrown = e instanceof Error ? e.message : 'Request failed'
  const message = typeof data?.message === 'string' ? data.message : thrown
  const details: ApiErrorDetails = {
    code: data?.code ?? null,
    message: message.trim(),
    template: data?.template ?? null,
    status: err?.status ?? err?.statusCode ?? null,
    field: typeof data?.field === 'string' ? data.field : null,
  }
  if (Array.isArray(data?.paths)) details.paths = data.paths.filter((p): p is string => typeof p === 'string')
  if (data?.scrape) details.scrape = data.scrape
  return details
}

export function useApiMutation() {
  const loading = ref(false)
  const error = ref<string | null>(null)
  // A sibling of `error`, not a replacement: every consumer that destructures the string keeps
  // compiling, and only the surfaces that render the three parts read this one.
  const errorDetails = ref<ApiErrorDetails | null>(null)

  async function mutate<T = unknown>(
    url: string,
    opts: Parameters<typeof $fetch>[1] = {},
  ): Promise<T | null> {
    loading.value = true
    error.value = null
    errorDetails.value = null
    try {
      const result = await $fetch<T>(url, opts)
      return result
    }
    catch (e: unknown) {
      const details = apiErrorDetails(e)
      error.value = details.message
      errorDetails.value = details
      console.error(`API mutation failed [${opts.method ?? 'GET'} ${url}]:`, details.message)
      return null
    }
    finally {
      loading.value = false
    }
  }

  return {
    mutate,
    loading: readonly(loading),
    error: readonly(error),
    errorDetails: readonly(errorDetails),
  }
}
