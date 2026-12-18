import { flushPromises } from '@vue/test-utils'
import { nextTick } from 'vue'

// Under vitest's 5 s test timeout, so a wait that runs out fails with its own message rather than the timeout's.
export const UNTIL_MS = 3000

/**
 * Wait until `done()` holds, flushing promises between looks, and fail if it still does not after {@link UNTIL_MS} of
 * real time. A stubbed fetch can take any number of event-loop turns under full-suite load, so a fixed count of
 * flushes races it. This waits on the real clock rather than through `vi.waitFor`, which advances faked timers as it
 * retries and would fire a faked interval the test is counting.
 */
export async function until(done: () => boolean): Promise<void> {
  const deadline = Date.now() + UNTIL_MS
  while (!done()) {
    if (Date.now() > deadline) throw new Error(`until: still false after ${UNTIL_MS} ms: ${String(done)}`)
    await flushPromises()
  }
  await nextTick()
}
