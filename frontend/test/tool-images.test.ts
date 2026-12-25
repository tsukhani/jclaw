import { describe, it, expect } from 'vitest'
import type { ToolCall } from '~/types/api'
import { mcpImageFiles, withToolImages } from '~/utils/tool-images'

const line = (file: string) => `[Tool image saved in your workspace: ${file}]`
const call = (id: string, resultText: string | null): ToolCall => ({ id, name: 'mcp_shots_snap', icon: 'plug', arguments: '{}', resultText })

describe('mcpImageFiles (JF-840)', () => {
  it('names each MCP image the calls returned, in call order, once each', () => {
    const calls = [
      call('c1', `Two pictures\n${line('tool-images/shots-snap-1-1.png')}\n${line('tool-images/shots-snap-1-2.jpeg')}`),
      call('c2', null),
      call('c3', `Again\n${line('tool-images/shots-snap-1-1.png')}\n${line('tool-images/other_srv-look-2-3.png')}`),
    ]
    expect(mcpImageFiles(calls)).toEqual([
      'tool-images/shots-snap-1-1.png', 'tool-images/shots-snap-1-2.jpeg', 'tool-images/other_srv-look-2-3.png',
    ])
  })

  it('leaves out a file outside the folder, such as an older screenshot at the workspace\'s top, and an image JClaw could not read', () => {
    const calls = [
      call('c1', `![Screenshot](/api/agents/7/files/screenshot-1.png)\n${line('screenshot-1.png')}`),
      call('c2', '[Tool image could not be read: its data is not a readable image; the file is in your workspace at "tool-images/a-1-1.svg"]'),
    ]
    expect(mcpImageFiles(calls)).toEqual([])
  })

  it('takes only a whole line naming a file in the folder, so a tool\'s text cannot point the chat elsewhere', () => {
    const calls = [call('c1', [
      `quoted ${line('tool-images/inline-1-1.png')}`,
      line('tool-images/../certs/key.png'),
      line('tool-images/..'),
      line('tool-images/sub/deeper.png'),
      line('tool-images/'),
      line('tool-images/ok-1-1.png'),
    ].join('\n'))]
    expect(mcpImageFiles(calls)).toEqual(['tool-images/ok-1-1.png'])
  })

  it('names an image saved in a conversation\'s turn, whose name ends with that conversation (JF-848)', () => {
    const calls = [call('c1', `Here\n${line('tool-images/shots-snap-1700000000000-1-c42.png')}`)]
    expect(mcpImageFiles(calls)).toEqual(['tool-images/shots-snap-1700000000000-1-c42.png'])
  })

  it('leaves out an image `generate_image` drew, which the chat shows from the call\'s own attachment (JF-1001)', () => {
    const drawn = { ...call('c1', `Image generated.\n${line('tool-images/generate_image-1700000000000-1-c42.png')}`), name: 'generate_image' }
    expect(mcpImageFiles([drawn, call('c2', line('tool-images/shots-snap-1700000000000-2-c42.png'))]))
      .toEqual(['tool-images/shots-snap-1700000000000-2-c42.png'])
  })

  it('reads a call again when its result text changes', () => {
    const tc = call('c1', 'Working')
    expect(mcpImageFiles([tc])).toEqual([])
    tc.resultText = `Done\n${line('tool-images/late-1-1.png')}`
    expect(mcpImageFiles([tc])).toEqual(['tool-images/late-1-1.png'])
  })
})

describe('withToolImages (JF-840)', () => {
  const file = 'tool-images/shots-snap-1-1.png'
  const url = `/api/agents/7/files/${file}`

  it('leaves the reply as written when no tool returned an image', () => {
    expect(withToolImages('A reply.', [], 7)).toBe('A reply.')
  })

  it('puts one image above the reply and its download link under it', () => {
    expect(withToolImages('A blue square.', [file], 7)).toBe(`![Image](${url})\n\nA blue square.\n\n[download Image](${url})`)
  })

  it('puts two images in order, then their two links', () => {
    const second = 'tool-images/shots-snap-1-2.png'
    const url2 = `/api/agents/7/files/${second}`
    expect(withToolImages('Two.', [file, second], 7))
      .toBe(`![Image](${url})\n\n![Image](${url2})\n\nTwo.\n\n[download Image](${url})\n\n[download Image](${url2})`)
  })

  it('adds nothing for an image the reply already shows, as markdown or HTML', () => {
    for (const reply of [`See ![it](${url})`, `See ![it](<${file}>)`, `See <img alt="it" src="${url}">`]) {
      expect(withToolImages(reply, [file], 7)).toBe(reply)
    }
  })

  it('shows an image the reply only links, and adds no second link', () => {
    for (const reply of [`[the picture](${url})`, `<a href='${url}'>the picture</a>`]) {
      expect(withToolImages(reply, [file], 7)).toBe(`![Image](${url})\n\n${reply}`)
    }
  })

  it('shows and links an image the reply only names in its text', () => {
    const reply = `Saved as ${file}.`
    expect(withToolImages(reply, [file], 7)).toBe(`![Image](${url})\n\n${reply}\n\n[download Image](${url})`)
  })
})
