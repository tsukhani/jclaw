import { Socket } from 'node:net'

const LOCAL_HOST = /^(?:localhost|127\..*|::1|0\.0\.0\.0|::)$/
const refused: string[] = []

type Target = { host?: string, port?: number, path?: string }

// fetch, WebSocket and XMLHttpRequest all connect through this one method. net.connect hands it one array, already
// normalized; a direct caller hands it the options, or the port and the host.
const connect = Socket.prototype.connect
Socket.prototype.connect = function (this: Socket, ...args: unknown[]) {
  const [first, ...rest] = (Array.isArray(args[0]) ? args[0] : args) as [Target | number, ...unknown[]]
  const target = typeof first === 'object' ? first : { host: rest[0] as string | undefined, port: first }
  if (typeof target.host !== 'string' || target.path || LOCAL_HOST.test(target.host)) {
    return Reflect.apply(connect, this, args)
  }
  refused.push(`${target.host}:${target.port}`)
  // Nothing listens on port 1, so the caller meets an ordinary refused connection.
  const nowhere = { ...target, host: '127.0.0.1', port: 1 }
  return Reflect.apply(connect, this, [nowhere, rest.findLast(arg => typeof arg === 'function')])
}

/** Throws for the connections refused since it last ran. */
export function failOnOutsideCalls() {
  const calls = refused.splice(0)
  if (!calls.length) return
  throw new Error(`Refused ${calls.length} connection(s) to a host outside this machine: ${calls.join(', ')}. `
    + 'Stub the request with registerEndpoint or vi.stubGlobal.')
}
