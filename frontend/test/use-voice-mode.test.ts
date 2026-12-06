import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { useVoiceMode } from '~/composables/useVoiceMode'

// useVoiceMode against a fake socket. The microphone never opens, so no audio graph starts and an audio frame plays
// nothing: what is under test is how the overlay reads the turn ids on the server's frames.
class FakeSocket {
  static readonly OPEN = 1
  static all: FakeSocket[] = []
  readyState = FakeSocket.OPEN
  binaryType = ''
  sent: string[] = []
  onopen: (() => void) | null = null
  onmessage: ((ev: { data: string }) => void) | null = null
  onclose: (() => void) | null = null
  onerror: (() => void) | null = null
  constructor(public url: string) {
    FakeSocket.all.push(this)
  }

  send(data: string) {
    this.sent.push(data)
  }

  close() {
    this.readyState = 3
  }

  hear(...frames: Array<Record<string, unknown>>) {
    for (const frame of frames) this.onmessage?.({ data: JSON.stringify(frame) })
  }
}

const ASK = 'What time is it?'
const THINKING = { type: 'state', value: 'thinking' }

// The overlay's utterance, turn 7, waits behind a subagent's completion, which the server speaks as turn 8.
const utteranceWaitsBehindASpokenCompletion = [
  { type: 'state', value: 'capturing' },
  THINKING,
  { type: 'transcript', turn: 7, text: ASK },
  THINKING,
  { type: 'reply', turn: 8, text: 'The forecast is sunny.' },
  { type: 'audio', turn: 8, index: 0, audio: 'AQID', engine: 'sidecar', degraded: false },
  { type: 'turn_complete', turn: 8 },
]

// A stop from Chat ends the waiting utterance's turn.
const stopFromChat = [THINKING, { type: 'flush' }, { type: 'turn_complete', turn: 7 }]

function openOverlay() {
  const voice = useVoiceMode()
  void voice.start(1)
  const socket = FakeSocket.all.at(-1)!
  socket.hear({ type: 'ready', agentId: 1 })
  return { voice, socket }
}

describe('useVoiceMode — a turn of its own spoken while an utterance waits', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    FakeSocket.all = []
    vi.stubGlobal('WebSocket', FakeSocket)
    Object.defineProperty(navigator, 'mediaDevices', {
      configurable: true,
      value: { getUserMedia: () => new Promise(() => {}) },
    })
  })

  afterEach(() => {
    useVoiceMode().stop()
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })

  it('listens again at once when the utterance\'s transcript gives its turn id back before its turn ends', () => {
    const { voice, socket } = openOverlay()

    socket.hear(...utteranceWaitsBehindASpokenCompletion, { type: 'transcript', turn: 7, text: ASK }, ...stopFromChat)

    expect(voice.state.value).toBe('listening')
    expect(voice.transcript.value).toBe(ASK)
    expect(socket.sent).toEqual([])
  })

  it('stays thinking at a turn_complete for a turn it has not taken up, until its watchdog cancels the utterance', () => {
    const { voice, socket } = openOverlay()

    socket.hear(...utteranceWaitsBehindASpokenCompletion, ...stopFromChat)

    expect(voice.state.value).toBe('thinking')
    vi.advanceTimersByTime(59_999)
    expect(voice.state.value).toBe('thinking')
    vi.advanceTimersByTime(1)
    expect(voice.state.value).toBe('listening')
    expect(socket.sent).toEqual([JSON.stringify({ type: 'cancel' })])
  })
})
