import { describe, expect, it } from 'vitest'
import {
  buildSessionSnippet,
  extractLastInputCue,
  parseResponsePreview,
  parseTagFilter,
} from '../session'

describe('session helpers', () => {
  it('parses structured and fallback response previews', () => {
    const structured = parseResponsePreview(JSON.stringify({
      reasoning: 'Check weather first',
      toolCalls: [{ id: 'c1', name: 'get_weather', arguments: '{"city":"Tokyo"}' }],
      text: 'It is sunny.',
      stopReason: 'stop',
    }))
    expect(structured?.structured).toBe(true)
    expect(structured?.reasoning).toBe('Check weather first')
    expect(structured?.toolCalls).toHaveLength(1)
    expect(structured?.toolCalls[0].name).toBe('get_weather')
    expect(structured?.text).toBe('It is sunny.')

    const plain = parseResponsePreview('truncated raw text...')
    expect(plain?.structured).toBe(false)
    expect(plain?.text).toBe('truncated raw text...')
    expect(parseResponsePreview('')).toBeNull()
  })

  it('extracts latest user or tool observation cue from request preview', () => {
    const userCue = extractLastInputCue(JSON.stringify({
      messages: [
        { role: 'system', content: 'You are a ReAct agent' },
        { role: 'user', content: '查一下昨晚的错误日志' },
      ],
    }))
    expect(userCue).toEqual({ role: 'User', summary: '查一下昨晚的错误日志' })

    const toolCue = extractLastInputCue(JSON.stringify({
      messages: [
        { role: 'user', content: '查天气' },
        { role: 'tool', name: 'get_weather', content: '{"temp":22}' },
      ],
    }))
    expect(toolCue).toEqual({ role: 'Tool 结果 (get_weather)', summary: '{"temp":22}' })

    const responsesTool = extractLastInputCue(JSON.stringify({
      input: [
        { type: 'message', role: 'user', content: 'hi' },
        { type: 'function_call_output', output: '42' },
      ],
    }))
    expect(responsesTool).toEqual({ role: 'Tool 结果', summary: '42' })
  })

  it('builds SDK snippets and parses tag filters', () => {
    const settings = {
      sessionHeaders: ['X-My-Session'],
      tagPrefix: 'X-Tag-',
      extraHeaders: [],
      sessionAffinityEnabled: true,
    }
    expect(buildSessionSnippet(settings, 'python')).toContain('"X-My-Session"')
    expect(buildSessionSnippet(settings, 'python')).toContain('"X-Tag-Agent"')
    expect(buildSessionSnippet(settings, 'curl')).toContain('-H "X-My-Session:')
    expect(buildSessionSnippet(settings, 'node')).toContain('"X-Tag-Step"')

    expect(parseTagFilter('agent=researcher')).toEqual({ tagKey: 'agent', tagValue: 'researcher' })
    expect(parseTagFilter('Step')).toEqual({ tagKey: 'step' })
    expect(parseTagFilter('   ')).toEqual({})
  })
})
