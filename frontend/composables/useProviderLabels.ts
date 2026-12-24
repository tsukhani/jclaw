import type { ProviderInfo } from '~/types/api'
import { providerChoiceLabel, providerLabel } from '~/composables/useProviders'

const STATE = 'provider-labels'

function labelsState() {
  return useState<ProviderInfo[] | null>(STATE, () => null)
}

/** Hands every label a providers list just read, as Settings does after each read, so a rename shows everywhere. */
export function rememberProviderLabels(list: ProviderInfo[]): void {
  labelsState().value = list
}

/**
 * Labels a provider by its name anywhere in the web UI (JF-1471), from the display names `GET /api/providers` answers.
 * The first caller reads the list once for all of them: useFetch shares one key's data but fetches again for each
 * component that mounts, which on a long chat is one request per message. A provider the list does not name, one with
 * no key yet, gets its built-in label or its name.
 */
export function useProviderLabels(): (name: string | null | undefined) => string {
  const list = providersRead()
  return name => name ? providerLabel(name, list.value?.find(p => p.name === name)?.displayName) : ''
}

/** {@link useProviderLabels} for where a provider is chosen: {@link providerChoiceLabel}'s label. */
export function useProviderChoiceLabels(): (name: string | null | undefined) => string {
  const list = providersRead()
  return name => name ? providerChoiceLabel(name, list.value?.find(p => p.name === name)?.displayName) : ''
}

function providersRead() {
  const list = labelsState()
  const asked = useState<boolean>(`${STATE}:asked`, () => false)
  if (!asked.value) {
    asked.value = true
    $fetch<ProviderInfo[]>('/api/providers').then(
      (read) => {
        list.value = read
      },
      () => { /* the labels fall back to the built-in ones and the names */ },
    )
  }
  return list
}
