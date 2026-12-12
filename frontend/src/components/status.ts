import type { BadgeKind } from './StatusBadge.vue'

/** 常见 HTTP 状态码简短中文含义（供 TraceDrawer 与观测面板共享）。 */
const HTTP_STATUS_TEXT: Record<number, string> = {
  200: '成功',
  401: '鉴权失败',
  402: '余额不足',
  403: '无权限',
  404: '模型不存在',
  429: '限流',
  502: '上游失败',
  503: '不可用',
}

/** 状态码 → 徽章：200 成功；429 / 402 这类可恢复的是警告；其余（含 401 / 5xx / 连接失败）是错误。 */
export function statusKind(code: number | null): BadgeKind {
  if (code === 200) return 'ok'
  if (code === 429 || code === 402) return 'warn'
  return 'err'
}

/**
 * 渠道尝试状态码 → 统一徽章与文案：
 * - `-1`：熔断跳过（未发起连接）
 * - `0`：连接失败（网络/超时）
 * - 其他 HTTP 状态码：可选附带中文状态说明。
 */
export function attemptStatusBadge(status: number, withStatusText = false): { kind: BadgeKind; label: string } {
  if (status === -1) return { kind: 'skip', label: '熔断跳过' }
  if (status === 0) return { kind: 'err', label: '连接失败' }
  const text = withStatusText ? HTTP_STATUS_TEXT[status] : undefined
  return { kind: statusKind(status), label: text ? `${status} ${text}` : String(status) }
}

