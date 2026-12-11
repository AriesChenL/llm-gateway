import { reactive } from 'vue'
import { api } from './api'

/**
 * 侧边栏要用的全局状态：正在熔断或试探的渠道数、近 24 小时请求成功率。
 * App 定时刷新；渠道页恢复熔断、改配置后也调用 refreshHealth()。
 */
export const gateway = reactive({ brokenChannels: 0, successRate: null as number | null })

export async function refreshHealth() {
  const [health, summary] = await Promise.all([
    api<{ state: string }[]>('GET', '/channels/health'),
    api<{ current: { requests: number; errors: number } }>('GET', '/stats/summary?hours=24'),
  ])
  gateway.brokenChannels = health.filter((h) => h.state !== 'CLOSED').length
  const { requests, errors } = summary.current
  gateway.successRate = requests ? (requests - errors) / requests : null
}
