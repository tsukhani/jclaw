export interface WireGuardStatus {
  enabled: boolean
  publicBaseUrl: string | null
  state: 'off' | 'unchecked' | 'answering' | 'not_answering'
  reason: string | null
  checkedAt: string | null
  since: string | null
}

/** GET /api/wireguard (JF-800): the WireGuard card's switch, its public base URL, and whether the address answers. */
export function useWireGuardStatus() {
  return useFetch<WireGuardStatus>('/api/wireguard', { lazy: true })
}
