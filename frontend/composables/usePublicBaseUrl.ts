/**
 * The public base URL the webhook binding forms pre-fill (JF-800): the address of whichever Channels card is on,
 * Tailscale Funnel or WireGuard, else the page's own origin when that is a public HTTPS host, else ''.
 */
export function usePublicBaseUrl() {
  const { data: tailscale } = useTailscaleStatus()
  const { data: wireguard } = useWireGuardStatus()

  const cardBaseUrl = computed(() => {
    const t = tailscale.value
    if (t?.enabled && t.available && t.publicUrl) return t.publicUrl
    const w = wireguard.value
    return w?.enabled && w.publicBaseUrl ? w.publicBaseUrl : ''
  })

  const isPublicHttps = computed(() => {
    const o = import.meta.client ? globalThis.location.origin : ''
    if (!/^https:\/\//i.test(o)) return false
    const host = o.replace(/^https:\/\//i, '').replace(/:\d+$/, '').toLowerCase()
    return !(host === 'localhost' || host.endsWith('.local') || host === '[::1]'
      || host.startsWith('127.') || host.startsWith('10.') || host.startsWith('192.168.')
      || /^172\.(1[6-9]|2\d|3[01])\./.test(host) || host === '0.0.0.0')
  })

  const defaultPublicBase = computed(() =>
    cardBaseUrl.value || (isPublicHttps.value ? globalThis.location.origin : ''))

  return { cardBaseUrl, defaultPublicBase }
}
