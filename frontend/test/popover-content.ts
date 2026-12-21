import { mount } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import { Popover, PopoverContent, PopoverTrigger } from '~/components/ui/popover'
import { until } from './until'

const LOADED = 'Popover content loaded'

/**
 * Open one popover and wait for its content. reka-ui (2.12+) imports a popover's content on the first open in a page
 * and renders every later open at once, so a test that reads a card the moment it opens needs that import done first,
 * whichever of its file's tests runs first.
 */
export async function loadPopoverContent(): Promise<void> {
  const wrapper = mount(defineComponent(() => () => h(Popover, { open: true }, () => [
    h(PopoverTrigger, () => 'Open'),
    h(PopoverContent, () => LOADED),
  ])), { attachTo: document.body })
  await until(() => document.body.textContent?.includes(LOADED) ?? false)
  wrapper.unmount()
}
