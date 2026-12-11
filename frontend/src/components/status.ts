import type { BadgeKind } from './StatusBadge.vue'

/** 状态码 → 徽章：200 成功；429 / 402 这类可恢复的是警告；其余（含 401 / 5xx / 连接失败）是错误。 */
export function statusKind(code: number | null): BadgeKind {
  if (code === 200) return 'ok'
  if (code === 429 || code === 402) return 'warn'
  return 'err'
}
