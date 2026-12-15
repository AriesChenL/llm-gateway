import type {
  LengthTier,
  LengthTierMode,
  Model,
  PricingRules,
  TimeWindowRule,
} from '../api'

export interface UnitPrices {
  inputPrice: number
  outputPrice: number
  cacheReadPrice: number
  cacheWritePrice: number
}

export interface PricingSimulationInput extends UnitPrices {
  pricingRules?: PricingRules | null
  inputTokens: number
  cacheReadTokens: number
  cacheWriteTokens: number
  outputTokens: number
  timestamp: Date | string | number
  channelMultiplier?: number
}

export interface ProgressiveTierSlice {
  tierIndex: number
  tierLabel: string
  rangeLabel: string
  cacheReadTokens: number
  cacheWriteTokens: number
  inputTokens: number
  totalPromptTokens: number
  effectivePrices: UnitPrices
  subtotalUsd: number
}

export interface PricingSimulationResult {
  totalPromptTokens: number
  usedLengthTiers: boolean
  lengthTierMode: LengthTierMode | null
  matchedTierIndex: number | null
  matchedTierLabel: string | null
  matchedWindowIndex: number | null
  matchedWindowName: string | null
  matchedWindowSummary: string | null
  evaluatedTimeZone: string | null
  evaluatedLocalTime: string | null
  effectivePrices: UnitPrices
  progressiveSlices: ProgressiveTierSlice[]
  itemCosts: {
    input: number
    cacheRead: number
    cacheWrite: number
    output: number
  }
  subtotalUsd: number
  channelMultiplier: number
  totalUsd: number
}

export interface PricingBadge {
  kind: 'tier' | 'window-discount' | 'window-surcharge' | 'window-override'
  label: string
}

export type PricingPresetId = 'standard' | 'gemini_200k' | 'deepseek_offpeak' | 'tiered_offpeak'

export interface PricingPreset {
  id: PricingPresetId
  title: string
  description: string
  basePrices: UnitPrices
  pricingRules: PricingRules | null
}

export const COMMON_TIME_ZONES = [
  { value: 'UTC', label: 'UTC (协调世界时)' },
  { value: 'Asia/Shanghai', label: 'Asia/Shanghai (UTC+8 北京/上海)' },
  { value: 'America/New_York', label: 'America/New_York (美东)' },
  { value: 'America/Los_Angeles', label: 'America/Los_Angeles (美西)' },
  { value: 'Europe/London', label: 'Europe/London (伦敦)' },
  { value: 'Asia/Tokyo', label: 'Asia/Tokyo (UTC+9 东京)' },
  { value: 'Asia/Singapore', label: 'Asia/Singapore (UTC+8 新加坡)' },
] as const

export const ISO_WEEKDAYS = [
  { value: 1, short: '一', label: '周一' },
  { value: 2, short: '二', label: '周二' },
  { value: 3, short: '三', label: '周三' },
  { value: 4, short: '四', label: '周四' },
  { value: 5, short: '五', label: '周五' },
  { value: 6, short: '六', label: '周六' },
  { value: 7, short: '日', label: '周日' },
] as const

export const ALL_ISO_WEEKDAYS = [1, 2, 3, 4, 5, 6, 7]

export const PRICING_PRESETS: PricingPreset[] = [
  {
    id: 'standard',
    title: '标准统一定价',
    description: '平铺 4 项单价，无长度阶梯与分时规则',
    basePrices: { inputPrice: 2, outputPrice: 8, cacheReadPrice: 0.5, cacheWritePrice: 2.5 },
    pricingRules: null,
  },
  {
    id: 'gemini_200k',
    title: 'Gemini 2.5 Pro · 200K 阶梯',
    description: '≤ 200K 与 > 200K 全量按档计价',
    basePrices: { inputPrice: 1.25, outputPrice: 10, cacheReadPrice: 0.31, cacheWritePrice: 1.25 },
    pricingRules: {
      lengthTierMode: 'whole',
      lengthTiers: [
        { maxPromptTokens: 200_000, inputPrice: 1.25, outputPrice: 10, cacheReadPrice: 0.31, cacheWritePrice: 1.25 },
        { maxPromptTokens: null, inputPrice: 2.5, outputPrice: 15, cacheReadPrice: 0.625, cacheWritePrice: 2.5 },
      ],
      timeZone: null,
      timeWindows: null,
    },
  },
  {
    id: 'deepseek_offpeak',
    title: 'DeepSeek · UTC 谷时半价',
    description: 'UTC 16:30–次日 00:30 每天 0.5× 折扣',
    basePrices: { inputPrice: 0.27, outputPrice: 1.1, cacheReadPrice: 0.07, cacheWritePrice: 0.27 },
    pricingRules: {
      lengthTierMode: null,
      lengthTiers: null,
      timeZone: 'UTC',
      timeWindows: [
        {
          name: '谷时优惠',
          startTime: '16:30',
          endTime: '00:30',
          daysOfWeek: [...ALL_ISO_WEEKDAYS],
          mode: 'multiplier',
          multiplier: 0.5,
          inputPrice: null,
          outputPrice: null,
          cacheReadPrice: null,
          cacheWritePrice: null,
        },
      ],
    },
  },
  {
    id: 'tiered_offpeak',
    title: '阶梯 + 峰谷组合',
    description: '200K 长度阶梯叠加北京时间夜间 0.75× 折扣',
    basePrices: { inputPrice: 1.25, outputPrice: 10, cacheReadPrice: 0.31, cacheWritePrice: 1.25 },
    pricingRules: {
      lengthTierMode: 'whole',
      lengthTiers: [
        { maxPromptTokens: 200_000, inputPrice: 1.25, outputPrice: 10, cacheReadPrice: 0.31, cacheWritePrice: 1.25 },
        { maxPromptTokens: null, inputPrice: 2.5, outputPrice: 15, cacheReadPrice: 0.625, cacheWritePrice: 2.5 },
      ],
      timeZone: 'Asia/Shanghai',
      timeWindows: [
        {
          name: '夜间谷电优惠',
          startTime: '00:00',
          endTime: '08:00',
          daysOfWeek: [...ALL_ISO_WEEKDAYS],
          mode: 'multiplier',
          multiplier: 0.75,
          inputPrice: null,
          outputPrice: null,
          cacheReadPrice: null,
          cacheWritePrice: null,
        },
      ],
    },
  },
]

const HH_MM_RE = /^(\d{2}):(\d{2})$/
const WEEKDAY_MAP: Record<string, number> = {
  Mon: 1,
  Tue: 2,
  Wed: 3,
  Thu: 4,
  Fri: 5,
  Sat: 6,
  Sun: 7,
}
const ISO_DAY_CN = ['', '周一', '周二', '周三', '周四', '周五', '周六', '周日']
const MILLION = 1_000_000

/** 解析 HH:mm 为当日分钟数（0..1439；allow24hEnd=true 时支持 24:00 = 1440），非法返回 null。 */
export function parseMinuteOfDay(raw: string | null | undefined, allow24hEnd = false): number | null {
  if (!raw) return null
  const trimmed = raw.trim()
  const m = HH_MM_RE.exec(trimmed)
  if (!m) return null
  const hour = Number(m[1])
  const minute = Number(m[2])
  if (allow24hEnd && hour === 24 && minute === 0) return 1440
  if (hour < 0 || hour > 23 || minute < 0 || minute > 59) return null
  return hour * 60 + minute
}

export function isValidTimeString(raw: string | null | undefined, allow24hEnd = false): boolean {
  return parseMinuteOfDay(raw, allow24hEnd) !== null
}

/** 当 endTime <= startTime（合法且不相等时为跨午夜区间 [start, 24:00) ∪ [00:00, end)）。 */
export function isCrossMidnight(startTime: string | null | undefined, endTime: string | null | undefined): boolean {
  const s = parseMinuteOfDay(startTime, false)
  const e = parseMinuteOfDay(endTime, true)
  return s !== null && e !== null && e < s
}

export function isValidTimeZone(tz: string | null | undefined): boolean {
  if (!tz || !tz.trim()) return false
  try {
    new Intl.DateTimeFormat('en-US', { timeZone: tz.trim() }).format(new Date())
    return true
  } catch {
    return false
  }
}

interface LocalClock {
  hour: number
  minute: number
  localMin: number
  todayIso: number
  yesterdayIso: number
  formatted: string
}

function getLocalClock(date: Date, timeZone: string): LocalClock | null {
  try {
    const parts = new Intl.DateTimeFormat('en-US', {
      timeZone,
      weekday: 'short',
      hour: '2-digit',
      minute: '2-digit',
      hourCycle: 'h23',
    }).formatToParts(date)
    let weekdayStr = 'Mon'
    let hour = 0
    let minute = 0
    for (const p of parts) {
      if (p.type === 'weekday') weekdayStr = p.value
      else if (p.type === 'hour') hour = Number(p.value)
      else if (p.type === 'minute') minute = Number(p.value)
    }
    if (hour === 24) hour = 0
    const todayIso = WEEKDAY_MAP[weekdayStr] ?? 1
    const yesterdayIso = todayIso === 1 ? 7 : todayIso - 1
    const hh = String(hour).padStart(2, '0')
    const mm = String(minute).padStart(2, '0')
    return {
      hour,
      minute,
      localMin: hour * 60 + minute,
      todayIso,
      yesterdayIso,
      formatted: `${timeZone} ${hh}:${mm} (${ISO_DAY_CN[todayIso]})`,
    }
  } catch {
    return null
  }
}

function dayMatches(daysOfWeek: number[] | null | undefined, isoDay: number): boolean {
  return !daysOfWeek || daysOfWeek.length === 0 || daysOfWeek.includes(isoDay)
}

function windowMatches(w: TimeWindowRule, clock: LocalClock): boolean {
  const startMin = parseMinuteOfDay(w.startTime, false)
  const endMin = parseMinuteOfDay(w.endTime, true)
  if (startMin === null || endMin === null || startMin === endMin) return false
  if (startMin < endMin) {
    return clock.localMin >= startMin && clock.localMin < endMin && dayMatches(w.daysOfWeek, clock.todayIso)
  }
  // 跨午夜时段 [startTime, 24:00) ∪ [00:00, endTime)
  if (clock.localMin >= startMin) {
    return dayMatches(w.daysOfWeek, clock.todayIso)
  }
  if (clock.localMin < endMin) {
    return dayMatches(w.daysOfWeek, clock.yesterdayIso)
  }
  return false
}

function applyTimeWindow(base: UnitPrices, w: TimeWindowRule | null): UnitPrices {
  if (!w) return base
  if (w.mode === 'multiplier') {
    const m = typeof w.multiplier === 'number' && Number.isFinite(w.multiplier) && w.multiplier > 0 ? w.multiplier : 1
    return {
      inputPrice: base.inputPrice * m,
      outputPrice: base.outputPrice * m,
      cacheReadPrice: base.cacheReadPrice * m,
      cacheWritePrice: base.cacheWritePrice * m,
    }
  }
  if (w.mode === 'override') {
    return {
      inputPrice: w.inputPrice != null && Number.isFinite(w.inputPrice) ? w.inputPrice : base.inputPrice,
      outputPrice: w.outputPrice != null && Number.isFinite(w.outputPrice) ? w.outputPrice : base.outputPrice,
      cacheReadPrice: w.cacheReadPrice != null && Number.isFinite(w.cacheReadPrice) ? w.cacheReadPrice : base.cacheReadPrice,
      cacheWritePrice: w.cacheWritePrice != null && Number.isFinite(w.cacheWritePrice) ? w.cacheWritePrice : base.cacheWritePrice,
    }
  }
  return base
}

function round10(v: number): number {
  if (!Number.isFinite(v)) return 0
  return Math.round(v * 1e10) / 1e10
}

function safeNum(v: number | null | undefined, fallback = 0): number {
  return typeof v === 'number' && Number.isFinite(v) && v >= 0 ? v : fallback
}

function findMatchedTierIndex(tiers: LengthTier[], totalPromptTokens: number): number {
  for (let i = 0; i < tiers.length; i++) {
    const max = tiers[i].maxPromptTokens
    if (max == null || totalPromptTokens <= max) return i
  }
  return tiers.length - 1
}

/**
 * 前端实时试算函数，与后端 {@code PricingCalculator.java} 算法 100% 逐行一致。
 *
 * 超额累进（progressive）按 Prompt 上下文物理顺序（cacheRead -> cacheWrite -> input）
 * 依次落入各档位区间 (prevMax, maxPromptTokens] 精确整数分档计价，output 按最高命中档计价。
 */
export function simulateModelCost(req: PricingSimulationInput): PricingSimulationResult {
  const input = Math.max(0, Math.floor(safeNum(req.inputTokens)))
  const cacheRead = Math.max(0, Math.floor(safeNum(req.cacheReadTokens)))
  const cacheWrite = Math.max(0, Math.floor(safeNum(req.cacheWriteTokens)))
  const output = Math.max(0, Math.floor(safeNum(req.outputTokens)))
  const totalPromptTokens = input + cacheRead + cacheWrite
  const channelMultiplier = req.channelMultiplier != null && Number.isFinite(req.channelMultiplier) && req.channelMultiplier >= 0
    ? req.channelMultiplier
    : 1

  const date = req.timestamp instanceof Date ? req.timestamp : new Date(req.timestamp)
  const safeDate = Number.isNaN(date.getTime()) ? new Date() : date
  const rules = req.pricingRules ?? null

  const windows = rules?.timeWindows?.length ? rules.timeWindows : null
  const tz = windows ? (rules?.timeZone?.trim() || 'UTC') : null
  const clock = tz ? getLocalClock(safeDate, tz) : null

  let matchedWindowIndex: number | null = null
  let matchedWindow: TimeWindowRule | null = null
  if (windows && clock) {
    for (let i = 0; i < windows.length; i++) {
      if (windowMatches(windows[i], clock)) {
        matchedWindowIndex = i
        matchedWindow = windows[i]
        break
      }
    }
  }

  const matchedWindowName = matchedWindow ? (matchedWindow.name?.trim() || `时段 ${matchedWindowIndex! + 1}`) : null
  const matchedWindowSummary = matchedWindow
    ? (matchedWindow.mode === 'multiplier'
        ? `${matchedWindowName} · ${fmtMultiplier(matchedWindow.multiplier ?? 1)}×`
        : `${matchedWindowName} · 覆盖单价`)
    : null

  const tiers = rules?.lengthTiers?.length ? rules.lengthTiers : null
  if (!tiers) {
    const base: UnitPrices = {
      inputPrice: safeNum(req.inputPrice),
      outputPrice: safeNum(req.outputPrice),
      cacheReadPrice: safeNum(req.cacheReadPrice),
      cacheWritePrice: safeNum(req.cacheWritePrice),
    }
    const eff = applyTimeWindow(base, matchedWindow)
    const inputPm = eff.inputPrice * input
    const crPm = eff.cacheReadPrice * cacheRead
    const cwPm = eff.cacheWritePrice * cacheWrite
    const outPm = eff.outputPrice * output
    const totalPm = inputPm + crPm + cwPm + outPm
    return {
      totalPromptTokens,
      usedLengthTiers: false,
      lengthTierMode: null,
      matchedTierIndex: null,
      matchedTierLabel: null,
      matchedWindowIndex,
      matchedWindowName,
      matchedWindowSummary,
      evaluatedTimeZone: tz,
      evaluatedLocalTime: clock?.formatted ?? null,
      effectivePrices: eff,
      progressiveSlices: [],
      itemCosts: {
        input: round10(inputPm / MILLION),
        cacheRead: round10(crPm / MILLION),
        cacheWrite: round10(cwPm / MILLION),
        output: round10(outPm / MILLION),
      },
      subtotalUsd: round10(totalPm / MILLION),
      channelMultiplier,
      totalUsd: round10((totalPm * channelMultiplier) / MILLION),
    }
  }

  const tierMode: LengthTierMode = rules?.lengthTierMode === 'progressive' ? 'progressive' : 'whole'
  const matchedTierIndex = findMatchedTierIndex(tiers, totalPromptTokens)
  const matchedTier = tiers[matchedTierIndex]
  const matchedTierLabel = `第 ${matchedTierIndex + 1} 档 (${formatTierRange(tiers, matchedTierIndex)})`
  const effMatched = applyTimeWindow(
    {
      inputPrice: safeNum(matchedTier.inputPrice),
      outputPrice: safeNum(matchedTier.outputPrice),
      cacheReadPrice: safeNum(matchedTier.cacheReadPrice),
      cacheWritePrice: safeNum(matchedTier.cacheWritePrice),
    },
    matchedWindow,
  )

  if (tierMode === 'whole') {
    const inputPm = effMatched.inputPrice * input
    const crPm = effMatched.cacheReadPrice * cacheRead
    const cwPm = effMatched.cacheWritePrice * cacheWrite
    const outPm = effMatched.outputPrice * output
    const totalPm = inputPm + crPm + cwPm + outPm
    return {
      totalPromptTokens,
      usedLengthTiers: true,
      lengthTierMode: tierMode,
      matchedTierIndex,
      matchedTierLabel,
      matchedWindowIndex,
      matchedWindowName,
      matchedWindowSummary,
      evaluatedTimeZone: tz,
      evaluatedLocalTime: clock?.formatted ?? null,
      effectivePrices: effMatched,
      progressiveSlices: [],
      itemCosts: {
        input: round10(inputPm / MILLION),
        cacheRead: round10(crPm / MILLION),
        cacheWrite: round10(cwPm / MILLION),
        output: round10(outPm / MILLION),
      },
      subtotalUsd: round10(totalPm / MILLION),
      channelMultiplier,
      totalUsd: round10((totalPm * channelMultiplier) / MILLION),
    }
  }

  // progressive（超额累进）
  let prevMax = 0
  let remCr = cacheRead
  let remCw = cacheWrite
  let remIn = input
  let inputPm = 0
  let crPm = 0
  let cwPm = 0
  const slices: ProgressiveTierSlice[] = []

  for (let i = 0; i < tiers.length; i++) {
    const t = tiers[i]
    const maxTokens = t.maxPromptTokens
    const capacity = maxTokens == null ? Number.POSITIVE_INFINITY : Math.max(0, maxTokens - prevMax)
    if (maxTokens != null) prevMax = maxTokens

    let remCap = capacity
    const sliceCr = Math.min(remCr, remCap)
    remCr -= sliceCr
    remCap = Number.isFinite(remCap) ? remCap - sliceCr : remCap

    const sliceCw = Math.min(remCw, remCap)
    remCw -= sliceCw
    remCap = Number.isFinite(remCap) ? remCap - sliceCw : remCap

    const sliceIn = Math.min(remIn, remCap)
    remIn -= sliceIn

    const sliceTotal = sliceCr + sliceCw + sliceIn
    if (sliceTotal > 0) {
      const effTier = applyTimeWindow(
        {
          inputPrice: safeNum(t.inputPrice),
          outputPrice: safeNum(t.outputPrice),
          cacheReadPrice: safeNum(t.cacheReadPrice),
          cacheWritePrice: safeNum(t.cacheWritePrice),
        },
        matchedWindow,
      )
      const sInPm = effTier.inputPrice * sliceIn
      const sCrPm = effTier.cacheReadPrice * sliceCr
      const sCwPm = effTier.cacheWritePrice * sliceCw
      inputPm += sInPm
      crPm += sCrPm
      cwPm += sCwPm
      slices.push({
        tierIndex: i,
        tierLabel: `第 ${i + 1} 档`,
        rangeLabel: formatTierRange(tiers, i),
        cacheReadTokens: sliceCr,
        cacheWriteTokens: sliceCw,
        inputTokens: sliceIn,
        totalPromptTokens: sliceTotal,
        effectivePrices: effTier,
        subtotalUsd: round10((sInPm + sCrPm + sCwPm) / MILLION),
      })
    }
    if (remCr === 0 && remCw === 0 && remIn === 0) break
  }

  const outPm = effMatched.outputPrice * output
  const totalPm = inputPm + crPm + cwPm + outPm
  const effectivePrices: UnitPrices = {
    inputPrice: input > 0 ? inputPm / input : effMatched.inputPrice,
    cacheReadPrice: cacheRead > 0 ? crPm / cacheRead : effMatched.cacheReadPrice,
    cacheWritePrice: cacheWrite > 0 ? cwPm / cacheWrite : effMatched.cacheWritePrice,
    outputPrice: effMatched.outputPrice,
  }

  return {
    totalPromptTokens,
    usedLengthTiers: true,
    lengthTierMode: tierMode,
    matchedTierIndex,
    matchedTierLabel,
    matchedWindowIndex,
    matchedWindowName,
    matchedWindowSummary,
    evaluatedTimeZone: tz,
    evaluatedLocalTime: clock?.formatted ?? null,
    effectivePrices,
    progressiveSlices: slices,
    itemCosts: {
      input: round10(inputPm / MILLION),
      cacheRead: round10(crPm / MILLION),
      cacheWrite: round10(cwPm / MILLION),
      output: round10(outPm / MILLION),
    },
    subtotalUsd: round10(totalPm / MILLION),
    channelMultiplier,
    totalUsd: round10((totalPm * channelMultiplier) / MILLION),
  }
}

/** 找到一个在指定定价规则下能命中首个分时窗口的本地样本时间（用于试算器快捷按钮）。 */
export function findOffPeakSampleDate(rules: PricingRules | null | undefined): Date {
  const windows = rules?.timeWindows
  const tz = rules?.timeZone?.trim() || 'UTC'
  if (windows && windows.length > 0 && isValidTimeZone(tz)) {
    const first = windows[0]
    const anchor = new Date()
    anchor.setSeconds(0, 0)
    // 从当前整 15 分钟起向后扫描最多 7 天，找到第一个命中首条规则的时刻（天然免疫夏令时与跨午夜星期边界）
    const baseMs = Math.floor(anchor.getTime() / (15 * 60_000)) * (15 * 60_000)
    for (let step = 0; step <= 7 * 96; step++) {
      const candidate = new Date(baseMs + step * 15 * 60_000)
      const clock = getLocalClock(candidate, tz)
      if (clock && windowMatches(first, clock)) {
        return candidate
      }
    }
  }
  // 无有效分时规则时默认切到当日 UTC 18:00（常见谷时样本）
  const d = new Date()
  d.setUTCHours(18, 0, 0, 0)
  return d
}

/** 将 Date 转为 <input type="datetime-local"> 所需的本地 YYYY-MM-DDTHH:mm 字符串。 */
export function toDateTimeLocalValue(d: Date): string {
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`
}

export function formatTokensShort(tokens: number | null | undefined): string {
  if (tokens == null || !Number.isFinite(tokens)) return '∞'
  if (tokens >= 1_000_000 && tokens % 1_000_000 === 0) return `${tokens / 1_000_000}M`
  if (tokens >= 1000) {
    const k = tokens / 1000
    return Number.isInteger(k) ? `${k}K` : `${Number(k.toFixed(1))}K`
  }
  return String(tokens)
}

export function formatTierRange(tiers: LengthTier[], index: number): string {
  const curr = tiers[index]
  const prev = index > 0 ? tiers[index - 1] : null
  if (index === 0) {
    return curr.maxPromptTokens != null ? `≤ ${formatTokensShort(curr.maxPromptTokens)}` : '全部'
  }
  const prevStr = formatTokensShort(prev?.maxPromptTokens)
  if (curr.maxPromptTokens == null) {
    return `> ${prevStr}`
  }
  return `${prevStr} ~ ${formatTokensShort(curr.maxPromptTokens)}`
}

export function formatDaysSummary(days: number[] | null | undefined): string {
  if (!days || days.length === 0 || days.length >= 7) return '每天'
  const sorted = [...new Set(days)].sort((a, b) => a - b)
  const key = sorted.join(',')
  if (key === '1,2,3,4,5') return '工作日'
  if (key === '6,7') return '周末'
  return sorted.map((d) => ISO_DAY_CN[d] ?? String(d)).join('、')
}

export function fmtMultiplier(m: number | null | undefined): string {
  if (m == null || !Number.isFinite(m)) return '1'
  return String(Number(m.toFixed(4)))
}

/** 单价格式化：$3.00、$0.125、$0.0025。 */
export function formatUsdPrice(v: number | null | undefined): string {
  const n = Number(v ?? 0)
  if (!Number.isFinite(n)) return '$0.00'
  const raw = Number(n.toFixed(6))
  const decimals = (String(raw).split('.')[1] ?? '').length
  return '$' + raw.toFixed(Math.min(Math.max(2, decimals), 4))
}

/** 试算总费用格式化（保留有意义精度，避免小额显示成 $0.00）。 */
export function formatUsdCost(v: number): string {
  if (!Number.isFinite(v) || v <= 0) return '$0.00'
  if (v >= 0.01) return '$' + v.toFixed(4).replace(/(\.\d{2})0+$/, '$1')
  if (v >= 0.0001) return '$' + v.toFixed(6).replace(/0+$/, '').replace(/\.$/, '')
  return '$' + v.toFixed(8).replace(/0+$/, '').replace(/\.$/, '')
}

export function hasAdvancedPricing(rules: PricingRules | null | undefined): boolean {
  return Boolean((rules?.lengthTiers && rules.lengthTiers.length > 0) || (rules?.timeWindows && rules.timeWindows.length > 0))
}

/** 模型表格价格列下方的微徽章列表（纯统一定价返回空数组，零视觉变化）。 */
export function getPricingBadges(model: Pick<Model, 'pricingRules'>): PricingBadge[] {
  const rules = model.pricingRules
  if (!rules) return []
  const badges: PricingBadge[] = []

  const tiers = rules.lengthTiers
  if (tiers && tiers.length >= 2) {
    const firstCut = formatTokensShort(tiers[0].maxPromptTokens)
    const prefix = rules.lengthTierMode === 'progressive' ? '累进' : '阶梯'
    const suffix = tiers.length === 2 ? ` · ${firstCut}` : ` · ${firstCut}+`
    badges.push({ kind: 'tier', label: `${prefix} ${tiers.length} 档${suffix}` })
  }

  const windows = rules.timeWindows
  if (windows && windows.length > 0) {
    if (windows.length === 1) {
      const w = windows[0]
      if (w.mode === 'multiplier') {
        const m = w.multiplier ?? 1
        if (m < 1) {
          badges.push({ kind: 'window-discount', label: `谷时 ${fmtMultiplier(m)}×` })
        } else if (m > 1) {
          badges.push({ kind: 'window-surcharge', label: `峰时 ${fmtMultiplier(m)}×` })
        } else {
          badges.push({ kind: 'window-discount', label: `分时 ${fmtMultiplier(m)}×` })
        }
      } else {
        badges.push({ kind: 'window-override', label: '分时覆盖' })
      }
    } else {
      badges.push({ kind: 'window-discount', label: `峰谷 ${windows.length} 段` })
    }
  }

  return badges
}
