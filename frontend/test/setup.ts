import { afterAll, afterEach, vi } from 'vitest'
import { enableAutoUnmount } from '@vue/test-utils'
import { failOnOutsideCalls } from './outside-calls'

// Every component a test mounts is unmounted after it (mountSuspended mounts through Vue Test Utils too). One left
// mounted lives on into the file's later tests: it keeps watching the shared router and event bus, keeps its fetch keys
// and its timers, and a polling loop that wakes under a later test's fake clock schedules its next sleep there (JF-1301).
enableAutoUnmount(afterEach)

// Stubs for DOM APIs that jsdom (the Vitest `domEnvironment`) lacks or that
// tests need answered their own way, and that the app calls at runtime.
// happy-dom shipped these; after the migration to jsdom we provide minimal
// stubs here so component mounts don't crash on environment gaps unrelated to
// what each test asserts.

// matchMedia — used by useTheme (prefers-color-scheme + prefers-reduced-motion)
// and the login/setup-password pages. Reports no match (light theme, motion
// enabled) and supports change subscription so useTheme's
// `mq.addEventListener('change', …)` wiring doesn't throw. Replaces jsdom's own
// (31.1+), which answers for a 1024×768 screen and, once one of its lists
// exists, arms a rendering timer on every DOM change that fake-timer tests count.
window.matchMedia = vi.fn((query: string) => ({
  matches: false,
  media: query,
  onchange: null,
  addEventListener: vi.fn(),
  removeEventListener: vi.fn(),
  addListener: vi.fn(),
  removeListener: vi.fn(),
  dispatchEvent: vi.fn(() => false),
})) as unknown as typeof window.matchMedia

// scrollIntoView — used by guide.vue and chat.vue for smooth scrolling.
if (typeof Element.prototype.scrollIntoView !== 'function') {
  Element.prototype.scrollIntoView = vi.fn() as unknown as typeof Element.prototype.scrollIntoView
}

// DataTransfer — used by the skills/settings drag-and-drop handlers and their
// tests (`new DataTransfer()`; setData/getData round-trips the dragged id).
if (typeof globalThis.DataTransfer === 'undefined') {
  class DataTransferStub {
    private store = new Map<string, string>()
    effectAllowed = 'uninitialized'
    dropEffect = 'none'
    files: File[] = []
    items: unknown[] = []

    get types(): string[] {
      return [...this.store.keys()]
    }

    setData(format: string, data: string): void {
      this.store.set(format, String(data))
    }

    getData(format: string): string {
      return this.store.get(format) ?? ''
    }

    clearData(format?: string): void {
      if (format) this.store.delete(format)
      else this.store.clear()
    }

    setDragImage(): void {}
  }
  globalThis.DataTransfer = DataTransferStub as unknown as typeof DataTransfer
}

// EventSource — the SSE event bus (useEventBus) opens `new EventSource('/api/events')`
// on first use once `auth:authenticated` is true, and the chat page opens one on the
// open conversation's turn stream (useConversationStream). jsdom ships no EventSource,
// so either would throw at mount. Minimal inert stub: constructs, exposes the handler
// slots, and no-ops close(); it never emits. Tests drive the bus by calling the
// composable's handlers directly, and a chat turn through test/conversation-stream.ts.
if (typeof globalThis.EventSource === 'undefined') {
  class EventSourceStub {
    onmessage: ((e: MessageEvent) => void) | null = null
    onerror: ((e: Event) => void) | null = null
    onopen: ((e: Event) => void) | null = null
    readyState = 0
    close(): void {}
    addEventListener(): void {}
    removeEventListener(): void {}
  }
  globalThis.EventSource = EventSourceStub as unknown as typeof EventSource
}

// GitHub: the layout's star button asks api.github.com for its count, and GitHub allows 60 such calls an hour per
// address, a limit the test runs would share with JClaw's own release check.
const routedFetch = globalThis.fetch
globalThis.fetch = (input, init) => {
  const url = input instanceof Request ? input.url : String(input)
  if (url.startsWith('https://api.github.com/')) return Promise.resolve(Response.json({ stargazers_count: 1234 }))
  return routedFetch(input, init)
}

// A connection to a host outside this machine is refused, and fails its test even when the code under test swallows it.
afterEach(failOnOutsideCalls)
afterAll(failOnOutsideCalls)
