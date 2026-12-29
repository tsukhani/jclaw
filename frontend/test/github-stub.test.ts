import { describe, it, expect } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import GithubStarsButton from '~/components/GithubStarsButton.vue'

describe('GitHub in the tests', () => {
  it('is answered by test/setup.ts, never by the network', async () => {
    expect(await $fetch('https://api.github.com/repos/tsukhani/jclaw')).toEqual({ stargazers_count: 1234 })
  })

  it('gives a mounted star button the stubbed count', async () => {
    localStorage.clear()
    const c = await mountSuspended(GithubStarsButton)
    await expect.poll(async () => {
      await flushPromises()
      return c.find('a').attributes('aria-label')
    }).toBe('JClaw on GitHub — 1234 stars')
  })
})
