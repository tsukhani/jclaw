import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import Chat from '~/pages/chat.vue'
import { fakeConversationStreams, serveTurnStart } from './conversation-stream'

type Vm = { selectedAgentId: number, selectedConvoId: number | null, input: string, loadConversation: (id: number) => Promise<void> }

function twoAgents() {
  registerEndpoint('/api/agents', () => [
    { id: 1, name: 'main', modelProvider: 'p', modelId: 'm', enabled: true, isMain: true, thinkingMode: null, providerConfigured: true },
    { id: 2, name: 'helper', modelProvider: 'p', modelId: 'm', enabled: true, isMain: false, thinkingMode: null, providerConfigured: true },
  ])
  registerEndpoint('/api/conversations', () => [])
  registerEndpoint('/api/subagent-runs', () => [])
}

/** The composer's quote preview as the operator reads it, line by line: its label, then the quoted text. */
function quotePreview(component: VueWrapper) {
  return component.find('[data-testid="reply-quote"]').findAll('div')
    .filter(line => !line.find('div').exists())
    .map(line => line.text())
}

// Its own file, each test unmounting its page: a Chat page left mounted by another spec would take the hand-off first.
describe('Chat page — a reply handed over from a reminder toast (JCLAW-1299)', () => {
  beforeEach(() => {
    clearNuxtData()
  })

  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('opens the reminder\'s agent with the reminder quoted above the composer', async () => {
    twoAgents()
    useChatReplyHandoff().value = { agentId: 2, quote: { kind: 'reminder', text: 'Call the dentist' } }

    const component = await mountSuspended(Chat)
    await flushPromises()

    expect(quotePreview(component)).toEqual(['Replying to a reminder', 'Call the dentist'])
    expect((component.vm as unknown as Vm).selectedAgentId).toBe(2)
    expect(useChatReplyHandoff().value).toBeNull()
    component.unmount()
  })

  it('opens a new chat of the reminder\'s agent, quote kept, when a conversation of that agent is open (JF-784)', async () => {
    twoAgents()
    registerEndpoint('/api/conversations/42/messages', () => [
      { id: 9000, role: 'user', content: 'earlier talk', createdAt: '2026-05-15T10:00:00Z' },
    ])
    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as Vm
    vm.selectedAgentId = 2
    await flushPromises()
    await vm.loadConversation(42)
    await flushPromises()
    expect(component.text()).toContain('earlier talk')

    useChatReplyHandoff().value = { agentId: 2, quote: { kind: 'reminder', text: 'Call the dentist' } }
    await flushPromises()

    expect(vm.selectedConvoId).toBeNull()
    expect(component.text()).not.toContain('earlier talk')
    expect(quotePreview(component)).toEqual(['Replying to a reminder', 'Call the dentist'])
    component.unmount()
  })

  it('switches from another agent\'s conversation to the reminder\'s agent with the quote and the words typed kept (JF-784)', async () => {
    twoAgents()
    registerEndpoint('/api/conversations/42/messages', () => [
      { id: 9000, role: 'user', content: 'earlier talk', createdAt: '2026-05-15T10:00:00Z' },
    ])
    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as Vm
    await vm.loadConversation(42)
    await flushPromises()
    vm.input = 'half a thought'

    useChatReplyHandoff().value = { agentId: 2, quote: { kind: 'reminder', text: 'Call the dentist' } }
    await flushPromises()

    expect([vm.selectedAgentId, vm.selectedConvoId, vm.input]).toEqual([2, null, 'half a thought'])
    expect(quotePreview(component)).toEqual(['Replying to a reminder', 'Call the dentist'])
    component.unmount()
  })

  it('keeps a hand-off placed while a new chat\'s first send is unanswered once the answer names its conversation (JF-784)', async () => {
    twoAgents()
    fakeConversationStreams()
    registerEndpoint('/api/conversations/42/messages', () => [])
    let answer!: () => void
    const answered = new Promise<void>((resolve) => {
      answer = resolve
    })
    const bodies = serveTurnStart(async () => {
      await answered
      return { status: 'started', conversationId: 42 }
    })
    const component = await mountSuspended(Chat)
    await flushPromises()
    const vm = component.vm as unknown as Vm
    await component.find<HTMLTextAreaElement>('textarea').setValue('first message')
    await component.find('form').trigger('submit.prevent')
    await flushPromises()

    useChatReplyHandoff().value = { agentId: 1, quote: { kind: 'reminder', text: 'Call the dentist' } }
    await flushPromises()
    expect(quotePreview(component)).toEqual(['Replying to a reminder', 'Call the dentist'])
    answer()
    await vi.waitFor(() => expect(vm.selectedConvoId).toBe(42))
    await flushPromises()

    expect([bodies.length, component.text().includes('first message')]).toEqual([1, true])
    expect(quotePreview(component)).toEqual(['Replying to a reminder', 'Call the dentist'])
    component.unmount()
  })
})
