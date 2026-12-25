import { mkdtempSync, readFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { parseArgs } from './args.js'
import { resolveAuth, saveStoredConfig } from './config.js'
import { runCli } from './index.js'

function mockResponse(status: number, body: unknown): Response {
  const text = body === undefined ? '' : typeof body === 'string' ? body : JSON.stringify(body)
  return new Response(text, {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

describe('llmgw CLI', () => {
  const tempDirs: string[] = []

  afterEach(() => {
    for (const dir of tempDirs.splice(0)) {
      rmSync(dir, { recursive: true, force: true })
    }
  })

  function tempConfigEnv(): NodeJS.ProcessEnv {
    const dir = mkdtempSync(join(tmpdir(), 'llmgw-test-'))
    tempDirs.push(dir)
    return { LLMGW_CONFIG: join(dir, 'config.json') }
  }

  it('parses flags, boolean switches, and positionals cleanly', () => {
    const parsed = parseArgs([
      'models',
      'set-fallback',
      'claude-sonnet-4-6',
      '--steps',
      '1:claude-sonnet-4-6,gpt-5.2!',
      '--on-empty',
      '--no-sanitize',
      '--json',
    ])
    expect(parsed.positionals).toEqual(['models', 'set-fallback', 'claude-sonnet-4-6'])
    expect(parsed.flags).toMatchObject({
      steps: '1:claude-sonnet-4-6,gpt-5.2!',
      'on-empty': true,
      'no-sanitize': true,
      json: true,
    })
  })

  it('logs in via auth login, persists config, and runs auth whoami as JSON in non-TTY', async () => {
    const env = tempConfigEnv()
    const calls: Array<{ url: string; method: string; auth: string | null }> = []
    const fetchImpl: typeof fetch = async (input, init) => {
      const headers = new Headers(init?.headers)
      calls.push({ url: String(input), method: init?.method ?? 'GET', auth: headers.get('Authorization') })
      return mockResponse(200, {
        master: false,
        tokenId: 7,
        name: 'codex-ops',
        scopes: ['keys', 'read'],
        expiresAt: null,
      })
    }

    let out = ''
    let err = ''
    const code = await runCli(
      ['auth', 'login', '--url', 'https://gw.example.com/admin/', '--token', 'agw_adm_demo123'],
      { stdout: (s) => (out += s), stderr: (s) => (err += s), isTTY: false, env, fetchImpl },
    )
    expect(code).toBe(0)
    expect(err).toBe('')
    expect(calls[0]).toEqual({
      url: 'https://gw.example.com/admin/auth/whoami',
      method: 'GET',
      auth: 'Bearer agw_adm_demo123',
    })
    const loginResult = JSON.parse(out)
    expect(loginResult.ok).toBe(true)
    expect(loginResult.url).toBe('https://gw.example.com')

    const saved = JSON.parse(readFileSync(env.LLMGW_CONFIG!, 'utf8'))
    expect(saved).toEqual({ url: 'https://gw.example.com', token: 'agw_adm_demo123' })

    // 后续命令直接读取已保存配置
    out = ''
    const whoamiCode = await runCli(['auth', 'whoami'], {
      stdout: (s) => (out += s),
      stderr: (s) => (err += s),
      isTTY: false,
      env,
      fetchImpl,
    })
    expect(whoamiCode).toBe(0)
    expect(JSON.parse(out).name).toBe('codex-ops')
  })

  it('never sends a saved or env token to a different address', () => {
    const env = tempConfigEnv()
    saveStoredConfig({ url: 'https://gw.example.com', token: 'saved' }, env)
    expect(resolveAuth(undefined, undefined, env)?.token).toBe('saved')
    expect(resolveAuth('https://gw.example.com/', undefined, env)?.token).toBe('saved')
    expect(resolveAuth('https://evil.example', undefined, env)).toBeNull()
    expect(resolveAuth('https://other.example', 'explicit', env)?.token).toBe('explicit')

    const withEnv = { ...env, LLMGW_URL: 'https://env.example', LLMGW_TOKEN: 'from-env' }
    expect(resolveAuth(undefined, undefined, withEnv)?.token).toBe('from-env')
    expect(resolveAuth('https://evil.example', undefined, withEnv)).toBeNull()
  })

  it('sets up a channel and a priced model without exposing the upstream key in arguments', async () => {
    const env = { ...tempConfigEnv(), LLMGW_URL: 'https://gw', LLMGW_TOKEN: 't', UPSTREAM_API_KEY: 'up-key' }
    const sent: { method: string; url: string; body: any }[] = []
    const fetchImpl = (async (url: string, init: RequestInit) => {
      sent.push({ method: init.method!, url, body: init.body ? JSON.parse(String(init.body)) : null })
      return mockResponse(200, init.method === 'GET' ? [{ name: 'gpt-x', aliases: ['x'] }] : { id: 1 })
    }) as unknown as typeof fetch
    const io = { stdout: () => {}, stderr: () => {}, isTTY: false, env, fetchImpl }
    expect(await runCli(['models', 'set', 'gpt-x', '--input', '2', '--output', '8'], io)).toBe(0)
    expect(sent.at(-1)?.body).toMatchObject({ name: 'gpt-x', cacheReadPrice: 2, aliases: ['x'] })
    expect(await runCli(['channels', 'create', '--name', 'c', '--protocol', 'openai', '--base-url', 'https://u', '--models', 'gpt-x,mini=gpt-mini'], io)).toBe(0)
    expect(sent.at(-1)?.body).toMatchObject({
      apiKey: 'up-key',
      deployments: [{ model: 'gpt-x', upstreamModel: null }, { model: 'mini', upstreamModel: 'gpt-mini' }],
    })
  })

  it('provisions an API key via keys create with exact backend DTO fields', async () => {
    let capturedBody: Record<string, unknown> | null = null
    let capturedUrl = ''
    const fetchImpl: typeof fetch = async (input, init) => {
      capturedUrl = String(input)
      capturedBody = init?.body ? JSON.parse(String(init.body)) : null
      return mockResponse(200, { id: 42, key: 'sk-gw-secret', keyPrefix: 'sk-gw-se' })
    }

    let out = ''
    const code = await runCli(
      [
        'keys',
        'create',
        '--user',
        '3',
        '--name',
        'agent-worker',
        '--rpm',
        '60',
        '--budget',
        '15.5',
        '--period',
        'monthly',
        '--models',
        'claude-sonnet-4-6,gpt-5.2',
      ],
      {
        stdout: (s) => (out += s),
        stderr: () => {},
        isTTY: false,
        env: { LLMGW_URL: 'http://localhost:8080', LLMGW_TOKEN: 'agw_adm_keys' },
        fetchImpl,
      },
    )

    expect(code).toBe(0)
    expect(capturedUrl).toBe('http://localhost:8080/admin/users/3/keys')
    expect(capturedBody).toEqual({
      name: 'agent-worker',
      rpmLimit: 60,
      budgetUsd: 15.5,
      budgetPeriod: 'monthly',
      allowedModels: ['claude-sonnet-4-6', 'gpt-5.2'],
    })
    expect(JSON.parse(out).key).toBe('sk-gw-secret')
  })

  it('builds FallbackPolicy payload on models set-fallback and replays sessions', async () => {
    const requests: Array<{ url: string; method: string; body?: unknown }> = []
    const fetchImpl: typeof fetch = async (input, init) => {
      const body = init?.body ? JSON.parse(String(init.body)) : undefined
      requests.push({ url: String(input), method: init?.method ?? 'GET', body })
      if (String(input).includes('/sessions/detail')) {
        return mockResponse(200, {
          summary: { sessionId: 'sess/react-1', turns: 2, errors: 0, fallbackCount: 1, totalCost: 0.012 },
          turns: [
            { traceId: 't-1', requestedModel: 'gpt-5.2', actualModel: 'gpt-5.2', status: 200, durationMs: 420, cost: 0.006 },
            { traceId: 't-2', requestedModel: 'gpt-5.2', actualModel: 'claude-sonnet-4-6', status: 200, durationMs: 680, cost: 0.006 },
          ],
        })
      }
      return mockResponse(200, '')
    }
    const env = { LLMGW_URL: 'http://localhost:8080', LLMGW_TOKEN: 'agw_adm_rt' }

    let out = ''
    const fbCode = await runCli(
      [
        'models',
        'set-fallback',
        'claude-sonnet-4-6',
        '--steps',
        '1:claude-sonnet-4-6,gpt-5.2,3:deepseek-chat!',
        '--on-empty',
        '--on-refusal',
        '--refusal-keywords',
        'cannot assist,policy violation',
      ],
      { stdout: (s) => (out += s), stderr: () => {}, isTTY: false, env, fetchImpl },
    )
    expect(fbCode).toBe(0)
    expect(requests[0].url).toBe('http://localhost:8080/admin/models/fallback-policy')
    expect(requests[0].method).toBe('PUT')
    expect(requests[0].body).toEqual({
      model: 'claude-sonnet-4-6',
      fallbackPolicy: {
        enabled: true,
        sanitizeOnFallback: true,
        defaultTriggers: {
          errorMode: 'default',
          errorTypes: [],
          onEmptyResponse: true,
          onRefusal: true,
          refusalKeywords: ['cannot assist', 'policy violation'],
        },
        steps: [
          { model: 'claude-sonnet-4-6', channelId: 1, ignoreBreaker: false, triggers: null },
          { model: 'gpt-5.2', channelId: null, ignoreBreaker: false, triggers: null },
          { model: 'deepseek-chat', channelId: 3, ignoreBreaker: true, triggers: null },
        ],
      },
    })

    out = ''
    const replayCode = await runCli(['sessions', 'replay', 'sess/react-1', '--pretty'], {
      stdout: (s) => (out += s),
      stderr: () => {},
      isTTY: false,
      env,
      fetchImpl,
    })
    expect(replayCode).toBe(0)
    expect(requests[1].url).toBe('http://localhost:8080/admin/sessions/detail?sessionId=sess%2Freact-1')
    expect(out).toContain('sess/react-1')
    expect(out).toContain('claude-sonnet-4-6')
  })

  it('returns exit code 3 with structured JSON stderr on 403 insufficient_scope and missing auth', async () => {
    let err = ''
    const unauthCode = await runCli(['users', 'list'], {
      stdout: () => {},
      stderr: (s) => (err += s),
      isTTY: false,
      env: tempConfigEnv(),
    })
    expect(unauthCode).toBe(3)
    expect(JSON.parse(err).error).toBe('not_authenticated')

    err = ''
    const forbiddenCode = await runCli(['tokens', 'create', '--name', 'x', '--scopes', 'admin'], {
      stdout: () => {},
      stderr: (s) => (err += s),
      isTTY: false,
      env: { LLMGW_URL: 'http://localhost:8080', LLMGW_TOKEN: 'agw_adm_readonly' },
      fetchImpl: async () =>
        mockResponse(403, { error: 'insufficient_scope', requiredScope: 'admin', message: '令牌缺少权限：admin' }),
    })
    expect(forbiddenCode).toBe(3)
    const errJson = JSON.parse(err)
    expect(errJson.error).toBe('insufficient_scope')
    expect(errJson.status).toBe(403)
  })
})
