import { describe, expect, it } from 'vitest'
import {
  DEFAULT_API_KEY_PLACEHOLDER,
  buildClientSnippet,
  buildQuickKeySnippet,
  buildSdkSnippet,
  maskPreviewKey,
  pickDefaultModel,
  resolveGatewayBase,
} from '../guideSnippets'

describe('guideSnippets', () => {
  it('normalizes gateway base URLs and masks preview API keys', () => {
    expect(resolveGatewayBase('https://gw.example.com/v1/')).toBe('https://gw.example.com')
    expect(resolveGatewayBase('https://gw.example.com///')).toBe('https://gw.example.com')

    expect(maskPreviewKey('')).toBe(DEFAULT_API_KEY_PLACEHOLDER)
    expect(maskPreviewKey('sk-short')).toBe('••••••••')
    expect(maskPreviewKey('sk-1234567890abcdef')).toBe('sk-12345••••••••cdef')

    expect(pickDefaultModel(['gpt-4o', 'claude-sonnet-4'], 'anthropic')).toBe('claude-sonnet-4')
    expect(pickDefaultModel(['gpt-4o', 'claude-sonnet-4'], 'openai')).toBe('gpt-4o')
    expect(pickDefaultModel([], 'anthropic')).toBe('claude-sonnet-4')
  })

  it('generates accurate SDK snippets for all 4 ingress protocols', () => {
    const params = { baseUrl: 'https://gw.example.com/v1', model: 'gpt-4o', apiKey: 'sk-live-key' }

    const chat = buildSdkSnippet('curl', 'openai', params)
    expect(chat.code).toContain('https://gw.example.com/v1/chat/completions')
    expect(chat.code).toContain('Authorization: Bearer sk-live-key')

    const resp = buildSdkSnippet('python', 'openai_responses', params)
    expect(resp.code).toContain('base_url="https://gw.example.com/v1"')
    expect(resp.code).toContain('client.responses.create(')

    const anth = buildSdkSnippet('node', 'anthropic', params)
    expect(anth.code).toContain("baseURL: 'https://gw.example.com'")
    expect(anth.code).not.toContain("baseURL: 'https://gw.example.com/v1'")

    const embParams = { baseUrl: 'https://gw.example.com', model: 'text-embedding-3-small', apiKey: 'sk-live-key' }
    const embCurl = buildSdkSnippet('curl', 'openai_embeddings', embParams)
    expect(embCurl.code).toContain('https://gw.example.com/v1/embeddings')
    const embPy = buildSdkSnippet('python', 'openai_embeddings', embParams)
    expect(embPy.code).toContain('client.embeddings.create(')
    const embNode = buildSdkSnippet('node', 'openai_embeddings', embParams)
    expect(embNode.code).toContain('client.embeddings.create({')

    const decision = (lang: 'curl' | 'python' | 'node') =>
      buildSdkSnippet(lang, 'decisions', { ...embParams, model: 'jev-1.16.0' }).code
    expect(decision('curl')).toContain('https://gw.example.com/v1/decisions')
    // TypeSafe SDK 自己会拼 /v1/systemone
    expect(decision('python')).toContain('base_url="https://gw.example.com"')
    expect(decision('node')).toContain("baseURL: 'https://gw.example.com'")
  })

  it('generates client app and quick key snippets', () => {
    const params = { baseUrl: 'https://gw.example.com', model: 'claude-sonnet-4', apiKey: 'sk-test-key' }
    const claude = buildClientSnippet('claude_code', params)
    expect(claude.code).toContain('export ANTHROPIC_BASE_URL="https://gw.example.com"')
    expect(claude.tips?.length).toBeGreaterThan(0)

    const codex = buildClientSnippet('codex_cli', params)
    expect(codex.code).toContain('wire_api = "responses"')
    expect(codex.code).toContain('base_url = "https://gw.example.com/v1"')

    const quick = buildQuickKeySnippet('curl', params)
    expect(quick.code).toContain('/v1/chat/completions')
  })
})
