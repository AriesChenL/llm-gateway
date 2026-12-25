import { describe, expect, it } from 'vitest'
import type { OfficialModelPrice } from '../../api'
import { runSetup, SETUP_BALANCE_USD } from '../setup'

const official: OfficialModelPrice[] = [{
  provider: 'openai', providerLabel: 'OpenAI', name: 'gpt-x', aliases: [], inputPrice: 2, outputPrice: 8,
  cacheReadPrice: 0.5, cacheWritePrice: 2, popular: true, note: '',
}]

describe('runSetup', () => {
  it('leaves a gateway that can be called right away', async () => {
    const calls: { method: string; path: string; body: any }[] = []
    const api = async (method: string, path: string, body?: unknown): Promise<any> => {
      calls.push({ method, path, body })
      if (method === 'GET') return path === '/models' ? [{ name: 'already-there' }] : []
      if (path === '/users') return { id: 7 }
      if (path === '/users/7/keys') return { key: 'sk-new' }
      return null
    }
    const key = await runSetup(
      { channelName: 'openai', protocol: 'openai', baseUrl: 'https://api.openai.com', apiKey: 'up', models: ['gpt-x', 'my-model', 'already-there'] },
      official, api,
    )

    expect(key).toBe('sk-new')
    const models = calls.filter((c) => c.method === 'PUT').map((c) => c.body)
    expect(models.map((m) => [m.name, m.inputPrice])).toEqual([['gpt-x', 2], ['my-model', 0]])
    expect(calls.find((c) => c.method === 'POST' && c.path === '/channels')?.body.deployments).toHaveLength(3)
    // 新用户余额为 0 会直接 402，必须先充值
    expect(calls.find((c) => c.path === '/users/7/topup')?.body.amount).toBe(SETUP_BALANCE_USD)
  })

  it('can be retried after a half-finished run without creating a second channel', async () => {
    const calls: string[] = []
    const api = async (method: string, path: string): Promise<any> => {
      calls.push(`${method} ${path}`)
      if (method === 'GET' && path === '/channels') return [{ id: 3, name: 'openai' }]
      if (method === 'GET' && path === '/users') return [{ id: 7, name: '我', balance: 0 }]
      if (method === 'GET') return []
      return { key: 'sk-new' }
    }
    await runSetup({ channelName: 'openai', protocol: 'openai', baseUrl: 'https://x.y', apiKey: 'up', models: ['m'] }, [], api)
    expect(calls).toContain('PUT /channels/3')
    expect(calls).not.toContain('POST /channels')
    expect(calls).not.toContain('POST /users')
    expect(calls).toContain('POST /users/7/topup')
  })
})
