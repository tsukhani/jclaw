/**
 * Guards a read whose inputs can change while a response is in flight, so a slow older response
 * cannot overwrite a newer one. `begin()` marks a request; `isCurrent(token)` is false once a later
 * `begin()` ran, and the caller returns instead of assigning. Nuxt's `useFetch` already cancels a
 * superseded refresh, so this is for reads issued with a bare `$fetch`. It also marks a form around
 * a mutation: opening and closing the form call `begin()` with no request, so a save that compares the
 * token it began finds it stale once the form it was sent from was closed or replaced.
 */
export function useLatestRequest() {
  let latest = 0
  return {
    begin: (): number => ++latest,
    isCurrent: (token: number): boolean => token === latest,
  }
}
