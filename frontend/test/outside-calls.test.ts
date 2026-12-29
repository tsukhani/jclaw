import { createServer } from 'node:http'
import type { AddressInfo } from 'node:net'
import { describe, it, expect } from 'vitest'
import { failOnOutsideCalls } from './outside-calls'

const HINT = 'Stub the request with registerEndpoint or vi.stubGlobal.'
const refusal = (target: string) => `Refused 1 connection(s) to a host outside this machine: ${target}. ${HINT}`

// test/setup.ts runs failOnOutsideCalls after every test; calling it here first takes the refusal, so these pass.
describe('a connection to a host outside this machine', () => {
  it.each([
    ['fetch', () => fetch('https://jclaw-guard.com/').catch(() => {})],
    ['XMLHttpRequest', () => new Promise((resolve) => {
      const request = new XMLHttpRequest()
      request.onloadend = resolve
      request.open('GET', 'https://jclaw-guard.com/')
      request.send()
    })],
    ['WebSocket', () => new Promise((resolve) => {
      new WebSocket('wss://jclaw-guard.com/').onclose = resolve
    })],
  ])('through %s fails its test although the error was swallowed', async (_, open) => {
    await open()
    expect(failOnOutsideCalls).toThrow(refusal('jclaw-guard.com:443'))
  })

  it('by address fails its test too', async () => {
    await fetch('http://192.168.250.250/').catch(() => {})
    expect(failOnOutsideCalls).toThrow(refusal('192.168.250.250:80'))
  })

  it('is told apart from one to this machine, which is let through', async () => {
    const server = createServer((_, response) => response.end('here'))
    await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve))
    try {
      const { port } = server.address() as AddressInfo
      expect(await (await fetch(`http://127.0.0.1:${port}/`)).text()).toBe('here')
      expect(failOnOutsideCalls).not.toThrow()
    }
    finally {
      server.close()
    }
  })
})
