import { describe, it, expect, beforeEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import { clearNuxtData, clearNuxtState } from '#app'
import { rememberProviderLabels, useProviderChoiceLabels, useProviderLabels } from '~/composables/useProviderLabels'

/**
 * useProviderLabels (JF-1471): every component labelling providers reads one shared providers list, and shows the
 * display name it answers, the built-in label, or the name.
 */
describe('useProviderLabels', () => {
  let requests = 0

  beforeEach(() => {
    clearNuxtData()
    clearNuxtState()
    requests = 0
    registerEndpoint('/api/providers', () => {
      requests++
      return [
        { name: 'jf1471-claude', paymentModality: 'PER_TOKEN', subscriptionMonthlyUsd: 0, supportedModalities: [],
          local: false, displayName: 'Team Claude' },
        { name: 'openrouter', paymentModality: 'PER_TOKEN', subscriptionMonthlyUsd: 0, supportedModalities: [],
          local: false, displayName: null },
      ]
    })
  })

  const Labeller = defineComponent({
    props: { name: { type: String, required: true } },
    setup(props) {
      const label = useProviderLabels()
      return () => h('span', { class: 'label' }, label(props.name))
    },
  })

  it('labels from one shared request, whatever the number of components asking', async () => {
    const Page = defineComponent({
      setup: () => () => h('div', [
        h(Labeller, { name: 'jf1471-claude' }),
        h(Labeller, { name: 'openrouter' }),
        h(Labeller, { name: 'jf1471-unlisted' }),
      ]),
    })
    const page = await mountSuspended(Page)
    await flushPromises()

    expect(page.findAll('.label').map(l => l.text())).toEqual(['Team Claude', 'OpenRouter', 'jf1471-unlisted'])
    expect(requests).toBe(1)
  })

  it('shows a list Settings read afterwards, a rename included', async () => {
    const page = await mountSuspended(Labeller, { props: { name: 'jf1471-claude' } })
    await flushPromises()
    expect(page.text()).toBe('Team Claude')

    rememberProviderLabels([{ name: 'jf1471-claude', paymentModality: 'PER_TOKEN', subscriptionMonthlyUsd: 0,
      supportedModalities: [], local: false, displayName: 'Renamed Claude' }])
    await flushPromises()
    expect(page.text()).toBe('Renamed Claude')
  })

  it('labels a provider to choose with its own name beside a display name, from the same request', async () => {
    const Chooser = defineComponent({
      props: { name: { type: String, required: true } },
      setup(props) {
        const choice = useProviderChoiceLabels()
        return () => h('span', { class: 'choice' }, choice(props.name))
      },
    })
    const Page = defineComponent({
      setup: () => () => h('div', [h(Chooser, { name: 'jf1471-claude' }), h(Chooser, { name: 'openrouter' }), h(Labeller, { name: 'jf1471-claude' })]),
    })
    const page = await mountSuspended(Page)
    await flushPromises()

    expect(page.findAll('.choice').map(l => l.text())).toEqual(['Team Claude (jf1471-claude)', 'OpenRouter'])
    expect(page.find('.label').text()).toBe('Team Claude')
    expect(requests).toBe(1)
  })
})
