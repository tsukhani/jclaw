import { describe, it, expect, vi } from 'vitest'
import { ref } from 'vue'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import ChatVoiceOverlay from '~/components/chat/ChatVoiceOverlay.vue'

// The overlay opens the microphone and a socket through useVoiceMode on mount; the stub keeps both closed.
const voice = { start: vi.fn(), stop: vi.fn() }
mockNuxtImport('useVoiceMode', () => () => ({
  state: ref('connecting'),
  transcript: ref(''),
  reply: ref(''),
  errorMsg: ref<string | null>(null),
  start: voice.start,
  stop: voice.stop,
}))

describe('ChatVoiceOverlay — keyboard focus', () => {
  it('takes focus when it opens and gives it back to the voice-mode button when it closes', async () => {
    const opener = document.createElement('button')
    opener.textContent = 'Start voice mode'
    document.body.appendChild(opener)
    opener.focus()

    const overlay = await mountSuspended(ChatVoiceOverlay, { props: { agentId: 1 }, attachTo: document.body })
    await vi.waitFor(() => expect(document.activeElement?.closest('[role="dialog"]')).not.toBeNull())
    expect(document.activeElement?.getAttribute('aria-label')).toBe('Close voice mode')

    overlay.unmount()
    // FocusScope hands focus back on a timer once the overlay has unmounted.
    await vi.waitFor(() => expect(document.activeElement).toBe(opener))
    opener.remove()
  })
})
