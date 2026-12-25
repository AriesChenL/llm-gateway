import type { Model, OfficialModelPrice, PricingRules } from '../api'
import { hasAdvancedPricing } from './pricing'

const DATE_SUFFIX_RE = /-(20\d{2}-?\d{2}-?\d{2}|\d{4})$/

function stripVendorPrefix(raw: string): string {
  const slash = raw.lastIndexOf('/')
  return slash >= 0 && slash < raw.length - 1 ? raw.slice(slash + 1) : raw
}

function normalizeKey(raw: string): string {
  return raw.toLowerCase().replaceAll('.', '-').replaceAll('_', '-')
}

function exactMatches(item: OfficialModelPrice, candidate: string): boolean {
  if (item.name.toLowerCase() === candidate) return true
  if (item.openrouterId && item.openrouterId.toLowerCase() === candidate) return true
  return item.aliases.some((a) => a.toLowerCase() === candidate)
}

/**
 * 按对外模型名智能匹配官方 / OpenRouter 标价条目：
 * 支持精确名、OpenRouter ID（如 openai/gpt-5.4）、别名、厂商前缀、日期快照与 .0 补丁号后缀、点/短横线差异。
 */
export function matchOfficialModel(
  rawName: string | null | undefined,
  catalog: readonly OfficialModelPrice[],
): OfficialModelPrice | null {
  if (!rawName || !rawName.trim() || catalog.length === 0) return null
  const trimmed = rawName.trim().toLowerCase()
  const stripped = stripVendorPrefix(trimmed)
  const withoutDate = stripped.replace(DATE_SUFFIX_RE, '').replace(/(\d\.\d+)\.0$/, '$1')

  for (const item of catalog) {
    if (exactMatches(item, trimmed)) return item
  }
  for (const item of catalog) {
    if (exactMatches(item, stripped)) return item
  }
  for (const item of catalog) {
    if (exactMatches(item, withoutDate)) return item
  }

  const normStripped = normalizeKey(stripped)
  const normWithoutDate = normalizeKey(withoutDate)
  for (const item of catalog) {
    const keys = [
      normalizeKey(item.name),
      ...(item.openrouterId ? [normalizeKey(item.openrouterId)] : []),
      ...item.aliases.map(normalizeKey),
    ]
    if (keys.includes(normStripped) || keys.includes(normWithoutDate)) {
      return item
    }
  }
  return null
}

function sameNum(a: number | null | undefined, b: number | null | undefined): boolean {
  return Math.abs(Number(a ?? 0) - Number(b ?? 0)) < 1e-9
}

function canonicalRulesJson(rules: PricingRules | null | undefined): string {
  if (!rules || !hasAdvancedPricing(rules)) return ''
  return JSON.stringify({
    lengthTierMode: rules.lengthTiers?.length ? (rules.lengthTierMode ?? 'whole') : null,
    lengthTiers: rules.lengthTiers?.length
      ? rules.lengthTiers.map((t) => ({
          maxPromptTokens: t.maxPromptTokens ?? null,
          inputPrice: Number(t.inputPrice),
          outputPrice: Number(t.outputPrice),
          cacheReadPrice: Number(t.cacheReadPrice),
          cacheWritePrice: Number(t.cacheWritePrice),
        }))
      : null,
    timeZone: rules.timeWindows?.length ? (rules.timeZone || 'UTC') : null,
    timeWindows: rules.timeWindows?.length
      ? rules.timeWindows.map((w) => ({
          startTime: w.startTime,
          endTime: w.endTime,
          daysOfWeek: [...(w.daysOfWeek ?? [])].sort((a, b) => a - b),
          mode: w.mode,
          multiplier: w.multiplier != null ? Number(w.multiplier) : null,
          inputPrice: w.inputPrice != null ? Number(w.inputPrice) : null,
          outputPrice: w.outputPrice != null ? Number(w.outputPrice) : null,
          cacheReadPrice: w.cacheReadPrice != null ? Number(w.cacheReadPrice) : null,
          cacheWritePrice: w.cacheWritePrice != null ? Number(w.cacheWritePrice) : null,
        }))
      : null,
  })
}

export type OfficialModelSyncStatus = 'missing' | 'unpriced' | 'synced' | 'different'

/** 判定官方模型条目相对于当前网关目录的状态。 */
export function getOfficialModelStatus(
  official: OfficialModelPrice,
  existingByName: ReadonlyMap<string, Model>,
): OfficialModelSyncStatus {
  const existing = existingByName.get(official.name)
  if (!existing) return 'missing'
  if (existing.inputPrice == null && !hasAdvancedPricing(existing.pricingRules)) return 'unpriced'

  const baseSame = sameNum(existing.inputPrice, official.inputPrice)
    && sameNum(existing.outputPrice, official.outputPrice)
    && sameNum(existing.cacheReadPrice, official.cacheReadPrice)
    && sameNum(existing.cacheWritePrice, official.cacheWritePrice)
  const rulesSame = canonicalRulesJson(existing.pricingRules) === canonicalRulesJson(official.pricingRules)
  return baseSame && rulesSame ? 'synced' : 'different'
}
