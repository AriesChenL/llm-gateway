import { describe, expect, it } from 'vitest'
import { ALL_PROTOCOLS, CHANNEL_TEMPLATES, detectTemplateForChannel, resolveEndpointPreview } from '../channelTemplates'

describe('channel templates', () => {
  it('recognizes its own default address and covers every protocol', () => {
    const named = CHANNEL_TEMPLATES.filter((t) => t.id !== 'custom')
    for (const t of named) expect(detectTemplateForChannel(t.baseUrl, t.protocol)).toBe(t.id)
    expect(new Set(named.flatMap((t) => t.allowedProtocols))).toEqual(new Set(ALL_PROTOCOLS))
  })

  it('previews the real upstream address', () => {
    const preview = (id: string) => {
      const t = CHANNEL_TEMPLATES.find((x) => x.id === id)!
      return resolveEndpointPreview(t.baseUrl, t.protocol)
    }
    expect(preview('kimi')).toBe('https://api.moonshot.cn/v1/chat/completions')
    expect(preview('qwen')).toBe('https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions')
    expect(preview('openrouter')).toBe('https://openrouter.ai/api/v1/chat/completions')
    expect(preview('typesafe')).toBe('https://api.typesafe.ai/v1/systemone')
  })
})
