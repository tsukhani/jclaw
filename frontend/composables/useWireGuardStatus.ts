export interface WireGuardStatus {
  enabled: boolean
  publicBaseUrl: string | null
  /** False when JClaw looked and found no WireGuard on this computer; the tunnel may still end elsewhere. */
  installed: boolean
  state: 'off' | 'unchecked' | 'answering' | 'not_answering'
  reason: string | null
  checkedAt: string | null
  since: string | null
}

/** GET /api/wireguard (JF-800): the WireGuard card's switch, its public base URL, and whether the address answers. */
export function useWireGuardStatus() {
  return useFetch<WireGuardStatus>('/api/wireguard', { lazy: true })
}
