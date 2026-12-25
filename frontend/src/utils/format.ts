/**
 * 全站统一的观测指标、缓存命中率与时间/耗时格式化工具（Single Source of Truth）。
 * 覆盖 StatsView / LogsView / TraceDrawer / PlaygroundView / PlaygroundInspector / PlaygroundTurnCard / BreakerView。
 */

/** 缓存命中率高效基线（75%），用于观测看板虚线、Playground 基线标记与达标徽章判定。 */
export const CACHE_HIT_RATE_BASELINE = 0.75

/** 全站统一总输入 Token 口径：未命中输入 + 缓存读 + 缓存写。 */
export function calcTotalInputTokens(
  inputTokens: number | null | undefined,
  cacheReadTokens: number | null | undefined,
  cacheWriteTokens: number | null | undefined,
): number {
  return Math.max(0, (inputTokens ?? 0) + (cacheReadTokens ?? 0) + (cacheWriteTokens ?? 0))
}

/**
 * 全站统一缓存命中率口径：cacheReadTokens / totalInputTokens。
 * 当总输入为 0 时返回 null，便于界面区分「0% 命中」与「无输入统计」。
 */
export function calcCacheHitRate(
  cacheReadTokens: number | null | undefined,
  totalInputTokens: number | null | undefined,
): number | null {
  const total = totalInputTokens ?? 0
  if (total <= 0) return null
  return Math.max(0, (cacheReadTokens ?? 0) / total)
}

export function fmtInt(v: number | string | null | undefined): string {
  return v == null ? '-' : Number(v).toLocaleString('en-US')
}

export function fmtUsd(v: number | string): string {
  return '$' + Number(v).toFixed(6).replace(/\.?0+$/, '')
}

export function fmtPercent(rate: number | null | undefined, digits = 1, empty = '-'): string {
  if (rate == null || !Number.isFinite(Number(rate))) return empty
  return (Number(rate) * 100).toFixed(digits) + '%'
}

export function fmtMs(ms: number | null | undefined, empty = '-', compact = false): string {
  if (ms == null || !Number.isFinite(ms)) return empty
  const formatted = Math.round(ms).toLocaleString('en-US')
  return compact ? `${formatted}ms` : `${formatted} ms`
}

/** 「10 分钟」「1 小时 30 分钟」这样的白话时长，用于熔断策略配置。 */
export function fmtDurationHuman(seconds: number): string {
  const h = Math.floor(seconds / 3600)
  const m = Math.floor((seconds % 3600) / 60)
  const sec = seconds % 60
  return [h && `${h} 小时`, m && `${m} 分钟`, sec && `${sec} 秒`].filter(Boolean).join(' ') || '0 秒'
}

export function fmtTime(iso: string): string {
  return new Date(iso).toLocaleString('zh-CN', { hour12: false })
}

const pad2 = (n: number) => String(n).padStart(2, '0')

/** 表格里的短时间：12/11 16:44:40。 */
export function fmtShortTime(iso: string): string {
  const d = new Date(iso)
  return `${pad2(d.getMonth() + 1)}/${pad2(d.getDate())} ${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}`
}

/** 当日时刻：16:44:40。 */
export function fmtClock(d: Date): string {
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}`
}

/** 「3 分钟前」这样的相对时间，超过一周显示日期。 */
export function fmtAgo(iso: string | null): string {
  if (!iso) return '从未使用'
  const s = (Date.now() - new Date(iso).getTime()) / 1000
  if (s < 60) return '刚刚'
  if (s < 3600) return `${Math.floor(s / 60)} 分钟前`
  if (s < 86400) return `${Math.floor(s / 3600)} 小时前`
  if (s < 7 * 86400) return `${Math.floor(s / 86400)} 天前`
  return new Date(iso).toLocaleDateString('zh-CN')
}

/** 解析手输的美元金额：容忍 $、逗号和空格；空输入不算错，只是还不能提交。 */
export function parseUsdAmount(raw: string): { value: number | null; error: string } {
  const text = raw.replace(/[$,，\s]/g, '')
  if (!text) return { value: null, error: '' }
  if (!/^[+-]?(\d+\.?\d*|\.\d+)$/.test(text)) return { value: null, error: '请输入数字，例如 50 或 -20' }
  if (/\.\d{3,}$/.test(text)) return { value: null, error: '最多两位小数' }
  const value = Number(text)
  return value === 0 ? { value: null, error: '金额不能为 0' } : { value, error: '' }
}
