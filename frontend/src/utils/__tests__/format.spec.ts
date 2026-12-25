import { describe, expect, it, vi } from 'vitest'
import {
  calcCacheHitRate,
  calcTotalInputTokens,
  fmtAgo,
  fmtDurationHuman,
  fmtInt,
  fmtMs,
  fmtPercent,
  fmtUsd,
  parseUsdAmount,
} from '../format'

describe('format utilities', () => {
  it('parses hand-typed dollar amounts', () => {
    expect(parseUsdAmount(' $10,000 ')).toEqual({ value: 10000, error: '' })
    expect(parseUsdAmount('-20.5').value).toBe(-20.5)
    expect(parseUsdAmount('')).toEqual({ value: null, error: '' })
    // 0.004 会被显示成 $0.00，必须拦下
    expect(parseUsdAmount('0.004').error).toContain('两位小数')
    expect(parseUsdAmount('0').error).toContain('不能为 0')
    expect(parseUsdAmount('abc').error).toContain('请输入数字')
  })

  it('calculates total input tokens and cache hit rate consistently', () => {
    expect(calcTotalInputTokens(100, 300, 100)).toBe(500)
    expect(calcTotalInputTokens(null, undefined, 0)).toBe(0)

    expect(calcCacheHitRate(300, 400)).toBe(0.75)
    expect(calcCacheHitRate(0, 0)).toBeNull()
    expect(calcCacheHitRate(100, null)).toBeNull()
  })

  it('formats numbers, currencies, percentages, latencies, and durations', () => {
    expect(fmtInt(null)).toBe('-')
    expect(fmtInt(1234567)).toBe('1,234,567')

    expect(fmtUsd(0)).toBe('$0')
    expect(fmtUsd('0.001230')).toBe('$0.00123')
    expect(fmtUsd(12.5)).toBe('$12.5')

    expect(fmtPercent(0.754, 1)).toBe('75.4%')
    expect(fmtPercent(null, 1, 'N/A')).toBe('N/A')

    expect(fmtMs(1250.4)).toBe('1,250 ms')
    expect(fmtMs(1250.4, '-', true)).toBe('1,250ms')
    expect(fmtMs(undefined)).toBe('-')

    expect(fmtDurationHuman(0)).toBe('0 秒')
    expect(fmtDurationHuman(600)).toBe('10 分钟')
    expect(fmtDurationHuman(5430)).toBe('1 小时 30 分钟 30 秒')
  })

  it('formats relative timestamps via fmtAgo', () => {
    const now = new Date('2026-06-15T12:00:00Z').getTime()
    vi.spyOn(Date, 'now').mockReturnValue(now)

    expect(fmtAgo(null)).toBe('从未使用')
    expect(fmtAgo(new Date(now - 20_000).toISOString())).toBe('刚刚')
    expect(fmtAgo(new Date(now - 5 * 60_000).toISOString())).toBe('5 分钟前')
    expect(fmtAgo(new Date(now - 3 * 3600_000).toISOString())).toBe('3 小时前')
    expect(fmtAgo(new Date(now - 2 * 86400_000).toISOString())).toBe('2 天前')
  })
})
