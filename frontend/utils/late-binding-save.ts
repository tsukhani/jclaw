import type { ApiErrorDetails } from '~/types/api'

/** No answer, or a 5xx: the server may have written the binding before it failed. */
export function saveOutcomeUnknown(refused: ApiErrorDetails): boolean {
  return refused.status == null || refused.status >= 500
}

/** The page-level notice for a binding save that settled after its form was closed or replaced (JF-1213). */
export function lateBindingSaveNotice(name: string, refused: ApiErrorDetails): string {
  return saveOutcomeUnknown(refused)
    ? `The ${name} binding may not have saved, because the server did not confirm it. Check the list below.`
    : `The ${name} binding was not saved: ${refused.message}`
}
