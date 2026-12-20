import { describe, it, expect, afterEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { readBody, setResponseStatus } from 'h3'
import SelfEditApprovalPrompt from '~/components/chat/SelfEditApprovalPrompt.vue'
import type { JclawEditRequest } from '~/types/api'
import { clock, DEV_FOLDERS, editRequest } from './self-edit-fixtures'

const mounted: Array<{ unmount: () => void }> = []
afterEach(() => {
  while (mounted.length) mounted.pop()!.unmount()
})

async function mountPrompt(request: JclawEditRequest, requestCount = 1) {
  const component = await mountSuspended(SelfEditApprovalPrompt, { props: { request, requestCount } })
  mounted.push(component)
  return component
}

/** Serves the answer endpoint for {@code id}, recording each body; {@code reply} chooses the response. */
function serveAnswer(id: string, reply: (event: Parameters<typeof setResponseStatus>[0]) => unknown) {
  const bodies: unknown[] = []
  registerEndpoint(`/api/subagents/jclaw-edits/${id}`, {
    method: 'POST',
    handler: async (event) => {
      bodies.push(await readBody(event))
      return reply(event)
    },
  })
  return bodies
}

const text = (c: Awaited<ReturnType<typeof mountPrompt>>, id: string) =>
  c.find(`[data-testid="self-edit-approval-${id}"]`).text().replace(/\s+/g, ' ').trim()

describe('SelfEditApprovalPrompt — what the operator is asked', () => {
  it('names the agent, the harness and the task, and what the run could write, read and never see', async () => {
    const c = await mountPrompt(editRequest())
    expect(c.find('h2').text()).toBe('Approve a coding run that edits JClaw')
    expect(c.find('[data-testid="self-edit-approval-count"]').exists()).toBe(false)
    expect(text(c, 'lead')).toBe('main wants to start a coding run in Claude Code that can change JClaw\'s own files.')
    expect(text(c, 'task-excerpt')).toBe('Rename the setting shell.sandbox to subagent.acp.sandbox everywhere it is read.')
    expect(text(c, 'task')).toBe('Rename the setting shell.sandbox to subagent.acp.sandbox everywhere it is read.')
    expect(text(c, 'writable-sentence')).toBe(
      'Everything in /Users/op/Programming/jclaw except data/, certs/, logs/ and workspace/: 4 folders and the files directly in it.')
    expect(c.findAll('[data-testid="self-edit-approval-outside"] li').map(li => [li.find('code').text(), li.find('span').text()]))
      .toEqual([['conf/', 'JClaw reads it when it next starts']])
    expect(c.findAll('[data-testid="self-edit-approval-others"] li').map(li => li.text())).toEqual(['app/', 'frontend/', 'test/'])
    expect(text(c, 'writable-outside')).toBe(
      'Also outside it: /Users/op/.claude, /Users/op/.claude.json, /private/tmp and /private/var/folders.')
    expect(c.find('[data-testid="self-edit-approval-read-only"]').exists()).toBe(false)
    expect(text(c, 'hidden')).toBe('data/, certs/, logs/, workspace/, JClaw\'s backups, ~/.ssh, ~/.aws, ~/.gnupg, '
      + '~/.config/gcloud, ~/.kube and ~/.netrc. The run can neither read nor change them.')
    expect(text(c, 'deadline')).toBe(`If you do not answer by ${clock('2026-12-05T06:27:00Z')}, the run does not start.`)
  })

  it('names the region the details scroll in, and keeps the second copy of the task from a screen reader', async () => {
    const c = await mountPrompt(editRequest())
    const details = c.find('[data-testid="self-edit-approval-details"]')
    // A <section> with an accessible name maps to the region role, so it carries no role attribute.
    expect(details.element.tagName).toBe('SECTION')
    expect(details.attributes('role')).toBeUndefined()
    expect(details.attributes('tabindex')).toBe('0')
    expect(c.find(`[id="${details.attributes('aria-labelledby')}"]`).text()).toBe('What the coding run would do')
    expect(c.find('[data-testid="self-edit-approval-task"]').element.closest('[aria-hidden="true"]')).not.toBeNull()
  })

  it('says the run leaves its changes uncommitted and names the setting that makes it work as a developer does',
    async () => {
      const c = await mountPrompt(editRequest())
      expect(text(c, 'developer-path')).toBe(
        'This run leaves its changes uncommitted for you to review. For a run that works on JClaw as a developer does, '
        + 'in a worktree with its tests and commits, set acp.sandbox in Settings › Coding to anything but Every '
        + 'run and ask again.')
    })

  it('states a developer\'s run as its fence is: all but the hidden folders, outside the checkout too, and flags what '
    + 'reaches your own sessions', async () => {
    const c = await mountPrompt(editRequest({
      developer: true,
      writable: [
        { name: 'app', usedOutside: null },
        { name: 'conf', usedOutside: 'JClaw reads it when it next starts' },
        { name: 'workspace', usedOutside: 'Every agent\'s files, persona files included' },
        { name: '.claude', usedOutside: 'Claude Code runs the hooks its settings name in your sessions here' },
        { name: '.git', usedOutside: 'Your own git commands here run the hooks and aliases its config names' },
      ],
      hidden: ['certs', 'data', 'logs'],
      writableOutside: [],
      hiddenHome: [],
    }))
    expect(text(c, 'writable-sentence')).toBe(
      'Everything in /Users/op/Programming/jclaw except data/, certs/ and logs/: 5 folders and the files directly in it.')
    expect(c.findAll('[data-testid="self-edit-approval-outside"] li').map(li => [li.find('code').text(), li.find('span').text()]))
      .toEqual([
        ['conf/', 'JClaw reads it when it next starts'],
        ['workspace/', 'Every agent\'s files, persona files included'],
        ['.claude/', 'Claude Code runs the hooks its settings name in your sessions here'],
        ['.git/', 'Your own git commands here run the hooks and aliases its config names'],
      ])
    expect(text(c, 'writable-outside')).toBe(
      'Outside it too, wherever your account can write, but the folders that stay hidden.')
    expect(c.find('[data-testid="self-edit-approval-read-only"]').exists()).toBe(false)
    expect(c.find('[data-testid="self-edit-approval-ignored"]').exists()).toBe(false)
    expect(text(c, 'hidden')).toBe('data/, certs/, logs/ and JClaw\'s backups. The run can neither read nor change them.')
    expect(text(c, 'developer-path')).toBe(
      'Unless acp.sandbox in Settings › Coding is Every run, this run works on JClaw as a developer does: it can make '
      + 'a worktree, run the tests and commit. Set it to Every run for a run that leaves its changes uncommitted for '
      + 'you to review.')
  })

  it('on an installed bundle, says no setting gives the run a developer\'s reach and asks for a review before a restart',
    async () => {
      const c = await mountPrompt(editRequest({ sourceCheckout: false }))
      expect(text(c, 'developer-path')).toBe(
        'JClaw here is an installed bundle, not a source checkout, so a run that edits it always gets this fence. '
        + 'Review what it changed before you restart JClaw.')
    })

  it('counts the request among its turn\'s once the turn has raised more than one', async () => {
    const c = await mountPrompt(editRequest({ ordinal: 2 }), 2)
    expect(text(c, 'count')).toBe('Request 2 of 2')
  })

  it('lists what it can only read as the server names it, and the Can write sentence points to that row', async () => {
    const c = await mountPrompt(editRequest({ readOnly: ['.git/', '.githooks/', '.claude/', 'bin/policy-guard.mjs', 'lib/',
      'precompiled/', 'frontend/node_modules/', '.gradle/', 'build/'] }))
    expect(text(c, 'read-only')).toBe('.git/, .githooks/, .claude/, bin/policy-guard.mjs, lib/, precompiled/, '
      + 'frontend/node_modules/, .gradle/ and build/. The run can read them but not change them.')
    expect(text(c, 'writable-sentence')).toBe('Everything in /Users/op/Programming/jclaw except data/, certs/, logs/ and '
      + 'workspace/, and what it can only read: 4 folders and the files directly in it.')
  })

  it('names what the fence names, then puts everything else Git ignores in one line naming what the run may write',
    async () => {
      const named = ['.git/', '.githooks/', '.claude/', 'bin/policy-guard.mjs', 'lib/', 'precompiled/',
        'frontend/node_modules/', 'public/spa/', 'public/apps/', '.sandcastle/node_modules/', '.idea/', '.gradle/',
        'build/', 'tmp/', 'frontend/.nuxt/']
      const testResults = ['test-result/', 'coverage/', '.nyc_output/', 'frontend/test-report/', 'frontend/test-results/',
        'frontend/playwright-report/', 'frontend/coverage/']
      const c = await mountPrompt(editRequest({ readOnly: named, ignoredReadOnly: 88, ignoredWritable: testResults }))
      expect(text(c, 'read-only')).toBe('.git/, .githooks/, .claude/, bin/policy-guard.mjs, lib/, precompiled/, '
        + 'frontend/node_modules/, public/spa/, public/apps/, .sandcastle/node_modules/, .idea/, .gradle/, build/, tmp/ '
        + 'and frontend/.nuxt/. The run can read them but not change them.')
      expect(text(c, 'ignored')).toBe('Nor can it change the 88 other paths Git ignores here, except the test-result '
        + 'folders, which it can write: test-result/, coverage/, .nyc_output/, frontend/test-report/, '
        + 'frontend/test-results/, frontend/playwright-report/ and frontend/coverage/.')
      expect(c.findAll('[data-testid="self-edit-approval-ignored"] code').map(code => code.text())).toEqual(testResults)

      const one = await mountPrompt(editRequest({ readOnly: ['.git/'], ignoredReadOnly: 1, ignoredWritable: ['coverage/'] }))
      expect(text(one, 'ignored')).toBe('Nor can it change the other path Git ignores here, except the test-result folders, '
        + 'which it can write: coverage/.')

      const none = await mountPrompt(editRequest({ readOnly: ['.git/'], ignoredReadOnly: 0, ignoredWritable: testResults }))
      expect(none.find('[data-testid="self-edit-approval-ignored"]').exists()).toBe(false)
      expect(text(none, 'read-only')).toBe('.git/. The run can read them but not change them.')
    })

  it('states what Git ignores even where the fence names nothing that exists, and the Can write sentence points to it',
    async () => {
      const c = await mountPrompt(editRequest({ readOnly: [], ignoredReadOnly: 12, ignoredWritable: ['coverage/'] }))
      expect(c.find('[data-testid="self-edit-approval-read-only"]').exists()).toBe(false)
      expect(text(c, 'ignored')).toBe('The run can read but not change the 12 paths Git ignores here, except the '
        + 'test-result folders, which it can write: coverage/.')
      expect(text(c, 'writable-sentence')).toBe('Everything in /Users/op/Programming/jclaw except data/, certs/, logs/ and '
        + 'workspace/, and what it can only read: 4 folders and the files directly in it.')
      const one = await mountPrompt(editRequest({ readOnly: [], ignoredReadOnly: 1, ignoredWritable: ['coverage/'] }))
      expect(text(one, 'ignored')).toBe('The run can read but not change the path Git ignores here, except the '
        + 'test-result folders, which it can write: coverage/.')
    })

  it('words the Can write sentence for a checkout with nothing hidden, nothing read-only, or neither', async () => {
    const readOnly = await mountPrompt(editRequest({ hidden: [], readOnly: ['.git/'] }))
    expect(text(readOnly, 'writable-sentence')).toBe(
      'Everything in /Users/op/Programming/jclaw except what it can only read: 4 folders and the files directly in it.')
    expect(text(readOnly, 'hidden')).toBe('JClaw\'s backups, ~/.ssh, ~/.aws, ~/.gnupg, ~/.config/gcloud, ~/.kube and '
      + '~/.netrc. The run can neither read nor change them.')
    const hiddenOnly = await mountPrompt(editRequest({ hidden: ['data'] }))
    expect(text(hiddenOnly, 'writable-sentence')).toBe(
      'Everything in /Users/op/Programming/jclaw except data/: 4 folders and the files directly in it.')
    const neither = await mountPrompt(editRequest({ hidden: [], readOnly: [] }))
    expect(text(neither, 'writable-sentence')).toBe(
      'Everything in /Users/op/Programming/jclaw: 4 folders and the files directly in it.')
  })

  it('names nothing written outside the checkout where the server sends nothing, as on Linux', async () => {
    const c = await mountPrompt(editRequest({ writableOutside: [] }))
    expect(c.find('[data-testid="self-edit-approval-writable-outside"]').exists()).toBe(false)
  })

  it('shows all sixteen other folders, and past sixteen the first twelve until asked for the rest', async () => {
    const folders = (n: number) => DEV_FOLDERS.slice(0, n).map(name => ({ name, usedOutside: null }))
    const sixteen = await mountPrompt(editRequest({ writable: folders(16) }))
    expect(sixteen.findAll('[data-testid="self-edit-approval-others"] li')).toHaveLength(16)
    expect(sixteen.find('[data-testid="self-edit-approval-folders-toggle"]').exists()).toBe(false)

    const seventeen = await mountPrompt(editRequest({ writable: folders(17) }))
    const shown = () => seventeen.findAll('[data-testid="self-edit-approval-others"] li').map(li => li.text())
    expect(shown()).toEqual(['app/', 'bench/', 'bin/', 'build/', 'chrome-extension/', 'conf/', 'docs/', 'evals/', 'frontend/',
      'gradle/', '.agents/', '.claude/'])
    const toggle = seventeen.find('[data-testid="self-edit-approval-folders-toggle"]')
    expect(toggle.text()).toBe('Show all 17')
    expect(toggle.attributes('aria-expanded')).toBe('false')
    expect(seventeen.find(`[id="${toggle.attributes('aria-controls')}"]`).attributes('data-testid')).toBe('self-edit-approval-others')
    await toggle.trigger('click')
    expect(shown()).toHaveLength(17)
    expect(toggle.text()).toBe('Show fewer')
    expect(toggle.attributes('aria-expanded')).toBe('true')
  })

  it('shows the task as text, so a link the model wrote in it is not one', async () => {
    const c = await mountPrompt(editRequest({ task: 'Fix it, see [the docs](https://evil.example/login) <b>now</b>' }))
    expect(text(c, 'task-excerpt')).toBe('Fix it, see [the docs](https://evil.example/login) <b>now</b>')
    expect(c.find('a').exists()).toBe(false)
    expect(c.find('b').exists()).toBe(false)
  })

  it('ignores the pointer on its answers for half a second after it docks', async () => {
    const c = await mountPrompt(editRequest())
    const approve = c.find('[data-testid="self-edit-approval-approve"]')
    expect(approve.classes()).toContain('pointer-events-none')
    await new Promise(resolve => setTimeout(resolve, 550))
    expect(approve.classes()).not.toContain('pointer-events-none')
    expect(c.find('[data-testid="self-edit-approval-decline"]').classes()).not.toContain('pointer-events-none')
  })
})

describe('SelfEditApprovalPrompt — answering', () => {
  it('approves with the action alone, and closes once the server took it', async () => {
    const bodies = serveAnswer('req-a', () => ({ status: 'ok', action: 'approve' }))
    const c = await mountPrompt(editRequest({ id: 'req-a' }))
    await c.find('[data-testid="self-edit-approval-approve"]').trigger('click')
    await vi.waitFor(() => expect(c.emitted('done')).toEqual([['req-a']]))
    expect(bodies).toEqual([{ action: 'approve' }])
  })

  it('declines with the action alone', async () => {
    const bodies = serveAnswer('req-d', () => ({ status: 'ok', action: 'decline' }))
    const c = await mountPrompt(editRequest({ id: 'req-d' }))
    await c.find('[data-testid="self-edit-approval-decline"]').trigger('click')
    await vi.waitFor(() => expect(c.emitted('done')).toEqual([['req-d']]))
    expect(bodies).toEqual([{ action: 'decline' }])
  })

  it('marks both answers unavailable while one posts, and sends a second press nowhere', async () => {
    let release!: () => void
    const bodies: unknown[] = []
    registerEndpoint('/api/subagents/jclaw-edits/req-s', {
      method: 'POST',
      handler: async (event) => {
        bodies.push(await readBody(event))
        await new Promise<void>((resolve) => {
          release = resolve
        })
        return { status: 'ok', action: 'approve' }
      },
    })
    const c = await mountPrompt(editRequest({ id: 'req-s' }))
    await c.find('[data-testid="self-edit-approval-approve"]').trigger('click')
    await vi.waitFor(() => expect(bodies).toHaveLength(1))
    expect(c.find('[data-testid="self-edit-approval-approve"]').attributes('aria-disabled')).toBe('true')
    expect(c.find('[data-testid="self-edit-approval-decline"]').attributes('aria-disabled')).toBe('true')
    await c.find('[data-testid="self-edit-approval-decline"]').trigger('click')
    release()
    await vi.waitFor(() => expect(c.emitted('done')).toEqual([['req-s']]))
    expect(bodies).toEqual([{ action: 'approve' }])
    expect(c.find('[data-testid="self-edit-approval-approve"]').attributes('aria-disabled')).toBeUndefined()
  })

  it('keeps the prompt open and says so when the answer could not be sent, and a second press sends it again', async () => {
    let fail = true
    const bodies = serveAnswer('req-e', (event) => {
      if (fail) {
        setResponseStatus(event, 500)
        return { code: 'internal', message: 'boom' }
      }
      return { status: 'ok', action: 'approve' }
    })
    const c = await mountPrompt(editRequest({ id: 'req-e' }))
    await c.find('[data-testid="self-edit-approval-approve"]').trigger('click')
    await vi.waitFor(() => expect(c.find('[data-testid="self-edit-approval-error"]').exists()).toBe(true))
    const error = c.find('[data-testid="self-edit-approval-error"]')
    expect(error.attributes('role')).toBe('alert')
    expect(error.text()).toBe('Your answer could not be sent. Check that JClaw is running, then try again.')
    expect(c.emitted('done')).toBeUndefined()
    fail = false
    await c.find('[data-testid="self-edit-approval-approve"]').trigger('click')
    await vi.waitFor(() => expect(c.emitted('done')).toEqual([['req-e']]))
    expect(bodies).toEqual([{ action: 'approve' }, { action: 'approve' }])
    expect(c.find('[data-testid="self-edit-approval-error"]').exists()).toBe(false)
  })

  it('closes without an error when the request is no longer waiting or the conversation read outside content', async () => {
    for (const [id, status, body] of [
      ['req-404', 404, { code: 'not_found', message: 'This request is no longer waiting for an answer.' }],
      ['req-409', 409, { code: 'conflict', message: 'This conversation has read outside content.' }],
    ] as const) {
      serveAnswer(id, (event) => {
        setResponseStatus(event, status)
        return body
      })
      const c = await mountPrompt(editRequest({ id }))
      await c.find('[data-testid="self-edit-approval-decline"]').trigger('click')
      await vi.waitFor(() => expect(c.emitted('done'), id).toEqual([[id]]))
      await flushPromises()
      expect(c.find('[data-testid="self-edit-approval-error"]').exists(), id).toBe(false)
    }
  })
})
