import type { OfficialModelPrice } from '../api'
import type { ChannelProtocol } from '../constants/channelTemplates'
import { matchOfficialModel } from './officialPricing'

export interface SetupInput {
  channelName: string
  protocol: ChannelProtocol
  baseUrl: string
  apiKey: string
  models: string[]
}

type Api = <T>(method: string, path: string, body?: unknown) => Promise<T>

/** 自用时给自己充的额度；只用于统计和兜底，不是真实付款。 */
export const SETUP_BALANCE_USD = 1000

const FREE = { inputPrice: 0, outputPrice: 0, cacheReadPrice: 0, cacheWritePrice: 0, pricingRules: null }

/**
 * 首次配置：建模型（带官方标价）→ 渠道 → 用户与余额 → API Key，返回可直接使用的密钥。
 * 中途失败可以原样重试：channelName 已存在就沿用，用户余额为 0 时补充值。
 */
export async function runSetup(input: SetupInput, official: readonly OfficialModelPrice[], api: Api): Promise<string> {
  const existing = await api<{ name: string }[]>('GET', '/models')
  const known = new Set(existing.map((m) => m.name))
  for (const name of input.models) {
    if (known.has(name)) continue
    // 查不到官方标价的先按免费计，否则没定价的模型无法调用
    const price = matchOfficialModel(name, official) ?? FREE
    await api('PUT', '/models', {
      name,
      aliases: [],
      inputPrice: price.inputPrice,
      outputPrice: price.outputPrice,
      cacheReadPrice: price.cacheReadPrice,
      cacheWritePrice: price.cacheWritePrice,
      pricingRules: price.pricingRules ?? null,
    })
  }
  const channel = {
    name: input.channelName,
    protocol: input.protocol,
    baseUrl: input.baseUrl,
    apiKey: input.apiKey,
    proxyUrl: null,
    deployments: input.models.map((model) => ({ model, upstreamModel: null })),
    priority: 10,
    weight: 1,
    priceMultiplier: 1,
    enabled: true,
  }
  const old = (await api<{ id: number; name: string }[]>('GET', '/channels')).find((c) => c.name === input.channelName)
  if (old) await api('PUT', `/channels/${old.id}`, channel)
  else await api('POST', '/channels', channel)
  const users = await api<{ id: number; name: string; balance?: number }[]>('GET', '/users')
  const me = users.find((u) => u.name === '我')
  const userId = me?.id ?? (await api<{ id: number }>('POST', '/users', { name: '我' })).id
  if (!me || Number(me.balance) === 0) {
    await api('POST', `/users/${userId}/topup`, { amount: SETUP_BALANCE_USD })
  }
  const key = await api<{ key: string }>('POST', `/users/${userId}/keys`, { name: '默认' })
  return key.key
}
