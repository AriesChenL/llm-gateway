import { ApiError } from './args.js'
import type { CliConfig } from './config.js'

export type FetchLike = typeof fetch

export class GatewayClient {
  private readonly baseUrl: string
  private readonly token: string
  private readonly timeoutMs: number
  private readonly fetchImpl: FetchLike

  constructor(config: CliConfig, timeoutMs = 30_000, fetchImpl: FetchLike = fetch) {
    this.baseUrl = config.url.replace(/\/+$/, '')
    this.token = config.token
    this.timeoutMs = timeoutMs
    this.fetchImpl = fetchImpl
  }

  async request<T = unknown>(method: string, path: string, body?: unknown): Promise<T> {
    const normalizedPath = path.startsWith('/') ? path : `/${path}`
    const url = `${this.baseUrl}/admin${normalizedPath}`
    const controller = new AbortController()
    const timer = setTimeout(() => controller.abort(), this.timeoutMs)

    try {
      const res = await this.fetchImpl(url, {
        method,
        headers: {
          Authorization: `Bearer ${this.token}`,
          Accept: 'application/json',
          ...(body !== undefined ? { 'Content-Type': 'application/json' } : {}),
        },
        body: body !== undefined ? JSON.stringify(body) : undefined,
        signal: controller.signal,
      })

      const text = await res.text()
      let parsed: unknown = undefined
      if (text.trim()) {
        try {
          parsed = JSON.parse(text)
        } catch {
          parsed = text
        }
      }

      if (!res.ok) {
        const obj = parsed && typeof parsed === 'object' ? (parsed as Record<string, unknown>) : null
        const errCode = typeof obj?.error === 'string'
          ? obj.error
          : (typeof obj?.type === 'string' ? obj.type : `http_${res.status}`)
        const message = typeof obj?.message === 'string'
          ? obj.message
          : (typeof obj?.error === 'string' ? obj.error : (text.trim() || `HTTP ${res.status}`))
        throw new ApiError(res.status, errCode, message, parsed)
      }

      return parsed as T
    } catch (err) {
      if (err instanceof ApiError) throw err
      const msg = err instanceof Error && err.name === 'AbortError'
        ? `请求超时（>${this.timeoutMs}ms）：${url}`
        : `无法连接网关 ${this.baseUrl}：${err instanceof Error ? err.message : String(err)}`
      throw new ApiError(0, 'network_error', msg)
    } finally {
      clearTimeout(timer)
    }
  }
}
