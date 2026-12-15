import { describe, expect, it } from 'vitest'
import {
  ALL_ISO_WEEKDAYS,
  PRICING_PRESETS,
  findOffPeakSampleDate,
  formatDaysSummary,
  formatTierRange,
  formatTokensShort,
  formatUsdCost,
  formatUsdPrice,
  getPricingBadges,
  hasAdvancedPricing,
  isCrossMidnight,
  parseMinuteOfDay,
  simulateModelCost,
} from '../pricing'
import type { PricingRules } from '../../api'

describe('pricing helpers', () => {
  it('parses HH:mm minutes and detects cross-midnight windows', () => {
    expect(parseMinuteOfDay('00:00')).toBe(0)
    expect(parseMinuteOfDay('16:30')).toBe(990)
    expect(parseMinuteOfDay('24:00', false)).toBeNull()
    expect(parseMinuteOfDay('24:00', true)).toBe(1440)
    expect(parseMinuteOfDay('25:00', true)).toBeNull()

    expect(isCrossMidnight('16:30', '00:30')).toBe(true)
    expect(isCrossMidnight('08:00', '20:00')).toBe(false)
    expect(isCrossMidnight('08:00', '24:00')).toBe(false)
  })

  it('formats token thresholds, ranges, days, and prices cleanly', () => {
    expect(formatTokensShort(null)).toBe('∞')
    expect(formatTokensShort(512)).toBe('512')
    expect(formatTokensShort(128_000)).toBe('128K')
    expect(formatTokensShort(1_000_000)).toBe('1M')

    const tiers = [
      { maxPromptTokens: 128_000, inputPrice: 1, outputPrice: 4, cacheReadPrice: 0.25, cacheWritePrice: 1.25 },
      { maxPromptTokens: 200_000, inputPrice: 2, outputPrice: 8, cacheReadPrice: 0.5, cacheWritePrice: 2.5 },
      { maxPromptTokens: null, inputPrice: 3, outputPrice: 12, cacheReadPrice: 0.75, cacheWritePrice: 3.75 },
    ]
    expect(formatTierRange(tiers, 0)).toBe('≤ 128K')
    expect(formatTierRange(tiers, 1)).toBe('128K ~ 200K')
    expect(formatTierRange(tiers, 2)).toBe('> 200K')

    expect(formatDaysSummary(ALL_ISO_WEEKDAYS)).toBe('每天')
    expect(formatDaysSummary([1, 2, 3, 4, 5])).toBe('工作日')
    expect(formatDaysSummary([6, 7])).toBe('周末')
    expect(formatDaysSummary([5, 1])).toBe('周一、周五')

    expect(formatUsdPrice(3)).toBe('$3.00')
    expect(formatUsdPrice(0.125)).toBe('$0.125')
    expect(formatUsdCost(0)).toBe('$0.00')
    expect(formatUsdCost(0.00025)).toBe('$0.00025')
  })

  it('generates summary badges for advanced pricing rules', () => {
    expect(hasAdvancedPricing(null)).toBe(false)
    expect(getPricingBadges({ pricingRules: null })).toEqual([])

    const tieredOffpeak = PRICING_PRESETS.find((p) => p.id === 'tiered_offpeak')!
    expect(hasAdvancedPricing(tieredOffpeak.pricingRules)).toBe(true)
    expect(getPricingBadges({ pricingRules: tieredOffpeak.pricingRules })).toEqual([
      { kind: 'tier', label: '阶梯 2 档 · 200K' },
      { kind: 'window-discount', label: '谷时 0.75×' },
    ])
  })
})

describe('simulateModelCost', () => {
  it('computes standard flat pricing with user multiplier', () => {
    const res = simulateModelCost({
      inputPrice: 2,
      outputPrice: 8,
      cacheReadPrice: 0.5,
      cacheWritePrice: 2.5,
      inputTokens: 100_000,
      cacheReadTokens: 200_000,
      cacheWriteTokens: 40_000,
      outputTokens: 50_000,
      timestamp: '2026-06-01T12:00:00Z',
      channelMultiplier: 1.5,
    })

    // input=0.2, cacheRead=0.1, cacheWrite=0.1, output=0.4 => subtotal=0.8 => *1.5 = 1.2
    expect(res.usedLengthTiers).toBe(false)
    expect(res.totalPromptTokens).toBe(340_000)
    expect(res.itemCosts).toEqual({ input: 0.2, cacheRead: 0.1, cacheWrite: 0.1, output: 0.4 })
    expect(res.subtotalUsd).toBe(0.8)
    expect(res.totalUsd).toBe(1.2)
  })

  it('applies whole-tier length pricing when prompt exceeds threshold', () => {
    const gemini = PRICING_PRESETS.find((p) => p.id === 'gemini_200k')!
    const shortRes = simulateModelCost({
      ...gemini.basePrices,
      pricingRules: gemini.pricingRules,
      inputTokens: 150_000,
      cacheReadTokens: 50_000,
      cacheWriteTokens: 0,
      outputTokens: 10_000,
      timestamp: '2026-06-01T12:00:00Z',
    })
    expect(shortRes.matchedTierIndex).toBe(0)
    expect(shortRes.effectivePrices.inputPrice).toBe(1.25)

    const longRes = simulateModelCost({
      ...gemini.basePrices,
      pricingRules: gemini.pricingRules,
      inputTokens: 200_001,
      cacheReadTokens: 0,
      cacheWriteTokens: 0,
      outputTokens: 100_000,
      timestamp: '2026-06-01T12:00:00Z',
    })
    expect(longRes.matchedTierIndex).toBe(1)
    expect(longRes.effectivePrices.inputPrice).toBe(2.5)
    expect(longRes.effectivePrices.outputPrice).toBe(15)
    // 200001 * 2.5 / 1e6 + 100000 * 15 / 1e6 = 0.5000025 + 1.5 = 2.0000025
    expect(longRes.totalUsd).toBe(2.0000025)
  })

  it('allocates prompt tokens progressively in cacheRead -> cacheWrite -> input order', () => {
    const rules: PricingRules = {
      lengthTierMode: 'progressive',
      lengthTiers: [
        { maxPromptTokens: 100_000, inputPrice: 1, outputPrice: 4, cacheReadPrice: 0.2, cacheWritePrice: 1.5 },
        { maxPromptTokens: null, inputPrice: 2, outputPrice: 8, cacheReadPrice: 0.4, cacheWritePrice: 3 },
      ],
    }

    const res = simulateModelCost({
      inputPrice: 1,
      outputPrice: 4,
      cacheReadPrice: 0.2,
      cacheWritePrice: 1.5,
      pricingRules: rules,
      // 总 prompt = 150K: tier1 (100K) 容纳 60K cacheRead + 30K cacheWrite + 10K input;
      // tier2 (50K) 容纳剩余 50K input; output 按最高命中档 (tier2 = $8)
      cacheReadTokens: 60_000,
      cacheWriteTokens: 30_000,
      inputTokens: 60_000,
      outputTokens: 50_000,
      timestamp: '2026-06-01T12:00:00Z',
    })

    expect(res.progressiveSlices).toHaveLength(2)
    expect(res.progressiveSlices[0]).toMatchObject({
      tierIndex: 0,
      cacheReadTokens: 60_000,
      cacheWriteTokens: 30_000,
      inputTokens: 10_000,
      totalPromptTokens: 100_000,
    })
    expect(res.progressiveSlices[1]).toMatchObject({
      tierIndex: 1,
      cacheReadTokens: 0,
      cacheWriteTokens: 0,
      inputTokens: 50_000,
      totalPromptTokens: 50_000,
    })
    // cacheRead: 60K*0.2 = 0.012; cacheWrite: 30K*1.5 = 0.045;
    // input: 10K*1 + 50K*2 = 0.11; output: 50K*8 = 0.4
    expect(res.itemCosts).toEqual({
      cacheRead: 0.012,
      cacheWrite: 0.045,
      input: 0.11,
      output: 0.4,
    })
    expect(res.totalUsd).toBe(0.567)
  })

  it('matches cross-midnight time windows using yesterday ISO weekday after 00:00', () => {
    const rules: PricingRules = {
      timeZone: 'UTC',
      timeWindows: [
        {
          name: '周五夜谷',
          startTime: '22:00',
          endTime: '02:00',
          daysOfWeek: [5], // 仅周五开始
          mode: 'multiplier',
          multiplier: 0.5,
        },
      ],
    }

    // 2026-06-05 是周五，23:00 UTC 命中
    const friNight = simulateModelCost({
      inputPrice: 2,
      outputPrice: 4,
      cacheReadPrice: 0,
      cacheWritePrice: 0,
      pricingRules: rules,
      inputTokens: 1_000_000,
      cacheReadTokens: 0,
      cacheWriteTokens: 0,
      outputTokens: 0,
      timestamp: '2026-06-05T23:00:00Z',
    })
    expect(friNight.matchedWindowIndex).toBe(0)
    expect(friNight.totalUsd).toBe(1)

    // 2026-06-06 周六 01:00 UTC 属于周五跨午夜窗口的延续，仍应命中
    const satEarly = simulateModelCost({
      inputPrice: 2,
      outputPrice: 4,
      cacheReadPrice: 0,
      cacheWritePrice: 0,
      pricingRules: rules,
      inputTokens: 1_000_000,
      cacheReadTokens: 0,
      cacheWriteTokens: 0,
      outputTokens: 0,
      timestamp: '2026-06-06T01:00:00Z',
    })
    expect(satEarly.matchedWindowIndex).toBe(0)
    expect(satEarly.totalUsd).toBe(1)

    // 2026-06-06 周六 23:00 UTC 不在 daysOfWeek=[5]，不应命中
    const satNight = simulateModelCost({
      inputPrice: 2,
      outputPrice: 4,
      cacheReadPrice: 0,
      cacheWritePrice: 0,
      pricingRules: rules,
      inputTokens: 1_000_000,
      cacheReadTokens: 0,
      cacheWriteTokens: 0,
      outputTokens: 0,
      timestamp: '2026-06-06T23:00:00Z',
    })
    expect(satNight.matchedWindowIndex).toBeNull()
    expect(satNight.totalUsd).toBe(2)

    // findOffPeakSampleDate 能自动定位到命中窗口的日期
    const sample = findOffPeakSampleDate(rules)
    const sampleCheck = simulateModelCost({
      inputPrice: 2,
      outputPrice: 4,
      cacheReadPrice: 0,
      cacheWritePrice: 0,
      pricingRules: rules,
      inputTokens: 1_000_000,
      cacheReadTokens: 0,
      cacheWriteTokens: 0,
      outputTokens: 0,
      timestamp: sample,
    })
    expect(sampleCheck.matchedWindowIndex).toBe(0)
  })
})
