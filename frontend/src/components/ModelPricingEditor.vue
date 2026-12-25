<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  PhCalculator,
  PhCaretDown,
  PhCaretRight,
  PhClock,
  PhInfo,
  PhMoonStars,
  PhPlus,
  PhSparkle,
  PhSteps,
  PhTrash,
  PhWarning,
} from '@phosphor-icons/vue'
import type { LengthTier, LengthTierMode, PricingRules, TimeWindowMode, TimeWindowRule } from '../api'
import SegmentedControl from './SegmentedControl.vue'
import SmoothCollapse from './SmoothCollapse.vue'
import {
  ALL_ISO_WEEKDAYS,
  COMMON_TIME_ZONES,
  ISO_WEEKDAYS,
  PRICING_PRESETS,
  findOffPeakSampleDate,
  formatDaysSummary,
  formatTokensShort,
  formatUsdCost,
  formatUsdPrice,
  isCrossMidnight,
  isValidTimeZone,
  parseMinuteOfDay,
  simulateModelCost,
  toDateTimeLocalValue,
  type PricingPresetId,
} from '../utils/pricing'

export interface PricingEditorData {
  inputPrice: number | null
  outputPrice: number | null
  cacheReadPrice: number | null
  cacheWritePrice: number | null
  pricingRules: PricingRules | null
}

export interface PricingEditorPayload {
  inputPrice: number
  outputPrice: number
  cacheReadPrice: number
  cacheWritePrice: number
  pricingRules: PricingRules | null
}

interface TierDraft {
  id: number
  maxK: string // 以 K 为单位的上限字符串；末档忽略
  inputPrice: string
  outputPrice: string
  cacheReadPrice: string
  cacheWritePrice: string
}

interface WindowDraft {
  id: number
  name: string
  startTime: string
  endTime: string
  daysOfWeek: number[]
  mode: TimeWindowMode
  multiplier: string
  inputPrice: string
  outputPrice: string
  cacheReadPrice: string
  cacheWritePrice: string
}

const PRICE_FIELDS = [
  { key: 'inputPrice', label: '输入 (Input)', short: '输入' },
  { key: 'outputPrice', label: '输出 (Output)', short: '输出' },
  { key: 'cacheReadPrice', label: '缓存读 (Cache Read)', short: '缓存读' },
  { key: 'cacheWritePrice', label: '缓存写 (Cache Write)', short: '缓存写' },
] as const

const MULTIPLIER_SHORTCUTS = [0.25, 0.5, 0.75] as const

const LENGTH_TIER_MODE_OPTIONS = [
  { value: 'whole', label: '整次按所在档计价' },
  { value: 'progressive', label: '分段计价' },
] as const

const TIME_WINDOW_MODE_OPTIONS = [
  { value: 'multiplier', label: '折扣倍率' },
  { value: 'override', label: '覆盖单价' },
] as const

const emit = defineEmits<{
  'expanded-change': [expanded: boolean]
}>()

let nextDraftId = 1

const base = ref({
  inputPrice: '0',
  outputPrice: '0',
  cacheReadPrice: '0',
  cacheWritePrice: '0',
})

const lengthTierEnabled = ref(false)
const lengthTierMode = ref<LengthTierMode>('whole')
const tiers = ref<TierDraft[]>([])

const timeWindowEnabled = ref(false)
const timeZone = ref('UTC')
const timeWindows = ref<WindowDraft[]>([])

const simulatorOpen = ref(false)
const simInputTokens = ref('50000')
const simCacheReadTokens = ref('0')
const simCacheWriteTokens = ref('0')
const simOutputTokens = ref('2000')
const simChannelMultiplier = ref('1')
const simTimestamp = ref(toDateTimeLocalValue(new Date()))

const showValidation = ref(false)

const isAdvancedExpanded = computed(() => lengthTierEnabled.value || timeWindowEnabled.value || simulatorOpen.value)

watch(isAdvancedExpanded, (val) => {
  emit('expanded-change', val)
}, { immediate: true })

function numStr(v: number | null | undefined, fallback = '0'): string {
  if (v == null || !Number.isFinite(Number(v))) return fallback
  return String(Number(v))
}

function optionalNumStr(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(Number(v))) return ''
  return String(Number(v))
}

function parseNonNeg(raw: string): number | null {
  const s = raw.trim()
  if (s === '') return null
  const n = Number(s)
  return Number.isFinite(n) && n >= 0 ? n : null
}

function parsePosNum(raw: string): number | null {
  const s = raw.trim()
  if (s === '') return null
  const n = Number(s)
  return Number.isFinite(n) && n > 0 ? n : null
}

function tokensToKStr(tokens: number | null | undefined): string {
  if (tokens == null || !Number.isFinite(tokens) || tokens <= 0) return ''
  const k = tokens / 1000
  return Number.isInteger(k) ? String(k) : String(Number(k.toFixed(3)))
}

function kStrToTokens(raw: string): number | null {
  const k = parsePosNum(raw)
  if (k === null) return null
  const tokens = Math.round(k * 1000)
  return tokens > 0 ? tokens : null
}

function makeDefaultTiersFromBase(): TierDraft[] {
  const inVal = parseNonNeg(base.value.inputPrice) ?? 0
  const outVal = parseNonNeg(base.value.outputPrice) ?? 0
  const crVal = parseNonNeg(base.value.cacheReadPrice) ?? 0
  const cwVal = parseNonNeg(base.value.cacheWritePrice) ?? 0
  const scale = (v: number, factor: number) => String(Number((v * factor).toFixed(4)))
  return [
    {
      id: nextDraftId++,
      maxK: '200',
      inputPrice: base.value.inputPrice.trim() === '' ? '0' : base.value.inputPrice,
      outputPrice: base.value.outputPrice.trim() === '' ? '0' : base.value.outputPrice,
      cacheReadPrice: base.value.cacheReadPrice.trim() === '' ? '0' : base.value.cacheReadPrice,
      cacheWritePrice: base.value.cacheWritePrice.trim() === '' ? '0' : base.value.cacheWritePrice,
    },
    {
      id: nextDraftId++,
      maxK: '',
      inputPrice: scale(inVal, 2),
      outputPrice: scale(outVal, 1.5),
      cacheReadPrice: scale(crVal, 2),
      cacheWritePrice: scale(cwVal, 2),
    },
  ]
}

function makeDefaultWindow(): WindowDraft {
  return {
    id: nextDraftId++,
    name: timeWindows.value.length === 0 ? '谷时优惠' : `时段 ${timeWindows.value.length + 1}`,
    startTime: timeWindows.value.length === 0 ? '16:30' : '00:00',
    endTime: timeWindows.value.length === 0 ? '00:30' : '08:00',
    daysOfWeek: [...ALL_ISO_WEEKDAYS],
    mode: 'multiplier',
    multiplier: '0.5',
    inputPrice: '',
    outputPrice: '',
    cacheReadPrice: '',
    cacheWritePrice: '',
  }
}

/** 长度阶梯开关防呆联动：开启时同步基础 4 价到第 1 档，关闭时无损回填基础 4 框。 */
function onToggleLengthTiers(enabled: boolean) {
  if (enabled) {
    if (tiers.value.length < 2) {
      tiers.value = makeDefaultTiersFromBase()
    } else {
      tiers.value[0].inputPrice = base.value.inputPrice
      tiers.value[0].outputPrice = base.value.outputPrice
      tiers.value[0].cacheReadPrice = base.value.cacheReadPrice
      tiers.value[0].cacheWritePrice = base.value.cacheWritePrice
    }
  } else if (tiers.value.length > 0) {
    const first = tiers.value[0]
    base.value.inputPrice = first.inputPrice
    base.value.outputPrice = first.outputPrice
    base.value.cacheReadPrice = first.cacheReadPrice
    base.value.cacheWritePrice = first.cacheWritePrice
  }
}

/** 阶梯第 1 档实时同步至基础 4 价，保持单一事实来源。 */
function syncTier1ToBase() {
  if (!lengthTierEnabled.value || !tiers.value.length) return
  const first = tiers.value[0]
  base.value.inputPrice = first.inputPrice
  base.value.outputPrice = first.outputPrice
  base.value.cacheReadPrice = first.cacheReadPrice
  base.value.cacheWritePrice = first.cacheWritePrice
}

function onToggleTimeWindows(enabled: boolean) {
  if (enabled && timeWindows.value.length === 0) {
    if (!timeZone.value.trim()) timeZone.value = 'UTC'
    timeWindows.value.push(makeDefaultWindow())
  }
}

function addTier() {
  if (tiers.value.length >= 5) return
  const insertIdx = tiers.value.length - 1
  const prev = tiers.value[insertIdx - 1]
  const last = tiers.value[insertIdx]
  const prevK = parsePosNum(prev?.maxK ?? '') ?? 200
  const suggestedK = Math.round(prevK * 2)
  tiers.value.splice(insertIdx, 0, {
    id: nextDraftId++,
    maxK: String(suggestedK),
    inputPrice: last.inputPrice,
    outputPrice: last.outputPrice,
    cacheReadPrice: last.cacheReadPrice,
    cacheWritePrice: last.cacheWritePrice,
  })
}

function removeTier(index: number) {
  if (tiers.value.length <= 2) return
  const wasLast = index === tiers.value.length - 1
  tiers.value.splice(index, 1)
  if (wasLast) {
    tiers.value[tiers.value.length - 1].maxK = ''
  }
  syncTier1ToBase()
}

function addWindow() {
  if (timeWindows.value.length >= 24) return
  timeWindows.value.push(makeDefaultWindow())
}

function removeWindow(index: number) {
  timeWindows.value.splice(index, 1)
  if (timeWindows.value.length === 0) {
    timeWindowEnabled.value = false
  }
}

function toggleWeekday(w: WindowDraft, day: number) {
  const idx = w.daysOfWeek.indexOf(day)
  if (idx >= 0) {
    // 至少保留 1 天，避免意外清空造成困惑
    if (w.daysOfWeek.length === 1) return
    w.daysOfWeek.splice(idx, 1)
  } else {
    w.daysOfWeek = [...w.daysOfWeek, day].sort((a, b) => a - b)
  }
}

function prevTierRangeText(index: number): string {
  if (index <= 0) return '0'
  const prevK = parsePosNum(tiers.value[index - 1]?.maxK ?? '')
  return prevK != null ? `${prevK}K` : '?'
}

function applyPreset(presetId: PricingPresetId) {
  const preset = PRICING_PRESETS.find((p) => p.id === presetId)
  if (!preset) return
  showValidation.value = false

  if (presetId === 'standard') {
    const hasCurrentBase = [base.value.inputPrice, base.value.outputPrice, base.value.cacheReadPrice, base.value.cacheWritePrice]
      .some((v) => (parseNonNeg(v) ?? 0) > 0)
    if (lengthTierEnabled.value && tiers.value.length > 0) {
      syncTier1ToBase()
    } else if (!hasCurrentBase) {
      base.value = {
        inputPrice: numStr(preset.basePrices.inputPrice),
        outputPrice: numStr(preset.basePrices.outputPrice),
        cacheReadPrice: numStr(preset.basePrices.cacheReadPrice),
        cacheWritePrice: numStr(preset.basePrices.cacheWritePrice),
      }
    }
    lengthTierEnabled.value = false
    timeWindowEnabled.value = false
    return
  }

  load({
    inputPrice: preset.basePrices.inputPrice,
    outputPrice: preset.basePrices.outputPrice,
    cacheReadPrice: preset.basePrices.cacheReadPrice,
    cacheWritePrice: preset.basePrices.cacheWritePrice,
    pricingRules: preset.pricingRules,
  })
}

/** 根据模型数据重置编辑器草稿态（新建或编辑弹窗打开时调用）。 */
function load(data: PricingEditorData) {
  showValidation.value = false
  simulatorOpen.value = false

  const rules = data.pricingRules ?? null
  const incomingTiers = rules?.lengthTiers ?? []
  const incomingWindows = rules?.timeWindows ?? []

  if (incomingTiers.length >= 2) {
    const first = incomingTiers[0]
    base.value = {
      inputPrice: numStr(first.inputPrice),
      outputPrice: numStr(first.outputPrice),
      cacheReadPrice: numStr(first.cacheReadPrice),
      cacheWritePrice: numStr(first.cacheWritePrice),
    }
    lengthTierEnabled.value = true
    lengthTierMode.value = rules?.lengthTierMode === 'progressive' ? 'progressive' : 'whole'
    tiers.value = incomingTiers.map((t, idx) => ({
      id: nextDraftId++,
      maxK: idx === incomingTiers.length - 1 ? '' : tokensToKStr(t.maxPromptTokens),
      inputPrice: numStr(t.inputPrice),
      outputPrice: numStr(t.outputPrice),
      cacheReadPrice: numStr(t.cacheReadPrice),
      cacheWritePrice: numStr(t.cacheWritePrice),
    }))
  } else {
    base.value = {
      inputPrice: numStr(data.inputPrice),
      outputPrice: numStr(data.outputPrice),
      cacheReadPrice: numStr(data.cacheReadPrice),
      cacheWritePrice: numStr(data.cacheWritePrice),
    }
    lengthTierEnabled.value = false
    lengthTierMode.value = 'whole'
    tiers.value = []
  }

  if (incomingWindows.length > 0) {
    timeWindowEnabled.value = true
    timeZone.value = rules?.timeZone?.trim() || 'UTC'
    timeWindows.value = incomingWindows.map((w) => ({
      id: nextDraftId++,
      name: w.name ?? '',
      startTime: w.startTime ?? '16:30',
      endTime: w.endTime ?? '00:30',
      daysOfWeek: w.daysOfWeek?.length ? [...new Set(w.daysOfWeek)].sort((a, b) => a - b) : [...ALL_ISO_WEEKDAYS],
      mode: w.mode === 'override' ? 'override' : 'multiplier',
      multiplier: w.multiplier != null ? String(w.multiplier) : '0.5',
      inputPrice: optionalNumStr(w.inputPrice),
      outputPrice: optionalNumStr(w.outputPrice),
      cacheReadPrice: optionalNumStr(w.cacheReadPrice),
      cacheWritePrice: optionalNumStr(w.cacheWritePrice),
    }))
  } else {
    timeWindowEnabled.value = false
    timeZone.value = 'UTC'
    timeWindows.value = []
  }

  simInputTokens.value = incomingTiers.length >= 2 ? '250000' : '50000'
  simCacheReadTokens.value = '0'
  simCacheWriteTokens.value = '0'
  simOutputTokens.value = '2000'
  simChannelMultiplier.value = '1'
  simTimestamp.value = toDateTimeLocalValue(new Date())
}

/* ---------- 实时行内校验 ---------- */

const baseErrors = computed(() => ({
  inputPrice: parseNonNeg(base.value.inputPrice) === null ? '请输入 ≥ 0 的单价' : '',
  outputPrice: parseNonNeg(base.value.outputPrice) === null ? '请输入 ≥ 0 的单价' : '',
  cacheReadPrice: parseNonNeg(base.value.cacheReadPrice) === null ? '请输入 ≥ 0 的单价' : '',
  cacheWritePrice: parseNonNeg(base.value.cacheWritePrice) === null ? '请输入 ≥ 0 的单价' : '',
}))

function getTierMaxError(index: number): string {
  if (index === tiers.value.length - 1) return ''
  const curr = kStrToTokens(tiers.value[index].maxK)
  if (curr === null) return '须大于 0'
  if (index > 0) {
    const prev = kStrToTokens(tiers.value[index - 1].maxK)
    if (prev !== null && curr <= prev) return `须大于 ${tiers.value[index - 1].maxK}K`
  }
  return ''
}

function getTierPriceError(tier: TierDraft, key: 'inputPrice' | 'outputPrice' | 'cacheReadPrice' | 'cacheWritePrice'): boolean {
  return parseNonNeg(tier[key]) === null
}

function getWindowError(w: WindowDraft): string {
  const s = parseMinuteOfDay(w.startTime, false)
  const e = parseMinuteOfDay(w.endTime, true)
  if (s === null) return '开始时间需为 HH:mm（00:00–23:59）'
  if (e === null) return '结束时间需为 HH:mm（00:00–24:00）'
  if (s === e) return '结束时间不能与开始时间相同（全天请填 00:00 → 24:00）'
  if (w.mode === 'multiplier') {
    const m = parsePosNum(w.multiplier)
    if (m === null || m > 10) return '倍率须大于 0 且不超过 10'
  } else {
    for (const f of PRICE_FIELDS) {
      const raw = w[f.key].trim()
      if (raw !== '' && parseNonNeg(raw) === null) return `${f.short}覆盖单价不能小于 0`
    }
  }
  return ''
}

const timeZoneError = computed(() => {
  if (!timeWindowEnabled.value) return ''
  return isValidTimeZone(timeZone.value) ? '' : '请输入合法 IANA 时区（如 UTC、Asia/Shanghai）'
})

function discountedBasePreview(w: WindowDraft): string {
  const m = parsePosNum(w.multiplier)
  if (m === null) return ''
  const refIn = lengthTierEnabled.value && tiers.value.length > 0
    ? (parseNonNeg(tiers.value[0].inputPrice) ?? 0)
    : (parseNonNeg(base.value.inputPrice) ?? 0)
  const refOut = lengthTierEnabled.value && tiers.value.length > 0
    ? (parseNonNeg(tiers.value[0].outputPrice) ?? 0)
    : (parseNonNeg(base.value.outputPrice) ?? 0)
  return `折后基准：输入 ${formatUsdPrice(refIn * m)} · 输出 ${formatUsdPrice(refOut * m)}`
}

/* ---------- 实时构造当前草稿 PricingRules 供试算与提交复用 ---------- */

function buildCurrentRules(): PricingRules | null {
  let builtTiers: LengthTier[] | null = null
  let builtMode: LengthTierMode | null = null
  if (lengthTierEnabled.value && tiers.value.length >= 2) {
    builtMode = lengthTierMode.value
    builtTiers = tiers.value.map((t, idx) => ({
      maxPromptTokens: idx === tiers.value.length - 1 ? null : (kStrToTokens(t.maxK) ?? 200_000),
      inputPrice: parseNonNeg(t.inputPrice) ?? 0,
      outputPrice: parseNonNeg(t.outputPrice) ?? 0,
      cacheReadPrice: parseNonNeg(t.cacheReadPrice) ?? 0,
      cacheWritePrice: parseNonNeg(t.cacheWritePrice) ?? 0,
    }))
  }

  let builtZone: string | null = null
  let builtWindows: TimeWindowRule[] | null = null
  if (timeWindowEnabled.value && timeWindows.value.length > 0) {
    builtZone = timeZone.value.trim() || 'UTC'
    builtWindows = timeWindows.value.map((w) => ({
      name: w.name.trim(),
      startTime: w.startTime.trim(),
      endTime: w.endTime.trim(),
      daysOfWeek: w.daysOfWeek.length ? [...w.daysOfWeek].sort((a, b) => a - b) : [...ALL_ISO_WEEKDAYS],
      mode: w.mode,
      multiplier: w.mode === 'multiplier' ? (parsePosNum(w.multiplier) ?? 1) : null,
      inputPrice: w.mode === 'override' && w.inputPrice.trim() !== '' ? parseNonNeg(w.inputPrice) : null,
      outputPrice: w.mode === 'override' && w.outputPrice.trim() !== '' ? parseNonNeg(w.outputPrice) : null,
      cacheReadPrice: w.mode === 'override' && w.cacheReadPrice.trim() !== '' ? parseNonNeg(w.cacheReadPrice) : null,
      cacheWritePrice: w.mode === 'override' && w.cacheWritePrice.trim() !== '' ? parseNonNeg(w.cacheWritePrice) : null,
    }))
  }

  if (!builtTiers && !builtWindows) return null
  return {
    lengthTierMode: builtMode,
    lengthTiers: builtTiers,
    timeZone: builtZone,
    timeWindows: builtWindows,
  }
}

const simResult = computed(() => {
  const rules = buildCurrentRules()
  const baseIn = lengthTierEnabled.value && tiers.value.length > 0
    ? (parseNonNeg(tiers.value[0].inputPrice) ?? 0)
    : (parseNonNeg(base.value.inputPrice) ?? 0)
  const baseOut = lengthTierEnabled.value && tiers.value.length > 0
    ? (parseNonNeg(tiers.value[0].outputPrice) ?? 0)
    : (parseNonNeg(base.value.outputPrice) ?? 0)
  const baseCr = lengthTierEnabled.value && tiers.value.length > 0
    ? (parseNonNeg(tiers.value[0].cacheReadPrice) ?? 0)
    : (parseNonNeg(base.value.cacheReadPrice) ?? 0)
  const baseCw = lengthTierEnabled.value && tiers.value.length > 0
    ? (parseNonNeg(tiers.value[0].cacheWritePrice) ?? 0)
    : (parseNonNeg(base.value.cacheWritePrice) ?? 0)

  const parsedTs = simTimestamp.value ? new Date(simTimestamp.value) : new Date()
  return simulateModelCost({
    inputPrice: baseIn,
    outputPrice: baseOut,
    cacheReadPrice: baseCr,
    cacheWritePrice: baseCw,
    pricingRules: rules,
    inputTokens: parseNonNeg(simInputTokens.value) ?? 0,
    cacheReadTokens: parseNonNeg(simCacheReadTokens.value) ?? 0,
    cacheWriteTokens: parseNonNeg(simCacheWriteTokens.value) ?? 0,
    outputTokens: parseNonNeg(simOutputTokens.value) ?? 0,
    timestamp: parsedTs,
    channelMultiplier: parsePosNum(simChannelMultiplier.value) ?? 1,
  })
})

function switchToOffPeakSample() {
  const sample = findOffPeakSampleDate(buildCurrentRules())
  simTimestamp.value = toDateTimeLocalValue(sample)
}

function switchToNow() {
  simTimestamp.value = toDateTimeLocalValue(new Date())
}

function validate(): { valid: boolean; firstError?: string } {
  showValidation.value = true

  if (!lengthTierEnabled.value) {
    for (const f of PRICE_FIELDS) {
      if (parseNonNeg(base.value[f.key]) === null) {
        return { valid: false, firstError: `请填写不小于 0 的${f.short}单价` }
      }
    }
  } else {
    if (tiers.value.length < 2 || tiers.value.length > 5) {
      return { valid: false, firstError: '上下文长度阶梯需配置 2 至 5 个档位' }
    }
    for (let i = 0; i < tiers.value.length; i++) {
      const maxErr = getTierMaxError(i)
      if (maxErr) return { valid: false, firstError: `第 ${i + 1} 档上限无效：${maxErr}` }
      for (const f of PRICE_FIELDS) {
        if (getTierPriceError(tiers.value[i], f.key)) {
          return { valid: false, firstError: `第 ${i + 1} 档的${f.short}单价必须 ≥ 0` }
        }
      }
    }
  }

  if (timeWindowEnabled.value) {
    if (timeZoneError.value) return { valid: false, firstError: timeZoneError.value }
    if (timeWindows.value.length === 0) return { valid: false, firstError: '请至少添加一条分时规则或关闭分时峰谷' }
    for (let i = 0; i < timeWindows.value.length; i++) {
      const err = getWindowError(timeWindows.value[i])
      if (err) return { valid: false, firstError: `第 ${i + 1} 条分时规则无效：${err}` }
    }
  }

  return { valid: true }
}

function getPayload(): PricingEditorPayload {
  const rules = buildCurrentRules()
  if (rules?.lengthTiers && rules.lengthTiers.length > 0) {
    const first = rules.lengthTiers[0]
    return {
      inputPrice: first.inputPrice,
      outputPrice: first.outputPrice,
      cacheReadPrice: first.cacheReadPrice,
      cacheWritePrice: first.cacheWritePrice,
      pricingRules: rules,
    }
  }
  return {
    inputPrice: parseNonNeg(base.value.inputPrice) ?? 0,
    outputPrice: parseNonNeg(base.value.outputPrice) ?? 0,
    cacheReadPrice: parseNonNeg(base.value.cacheReadPrice) ?? 0,
    cacheWritePrice: parseNonNeg(base.value.cacheWritePrice) ?? 0,
    pricingRules: rules,
  }
}

defineExpose({ load, validate, getPayload })
</script>

<template>
  <div class="pricing-editor">
    <!-- 顶栏：标题 + 单位标签 + 常见模式速选 -->
    <div class="editor-topbar">
      <div class="topbar-left">
        <span class="topbar-title">定价规则</span>
        <span class="unit-pill mono">美元 / 百万 Token</span>
      </div>
      <el-dropdown trigger="click" @command="applyPreset">
        <el-button size="small" class="preset-btn">
          <PhSparkle :size="13" weight="fill" class="preset-icon" />
          <span>套用常见模式</span>
          <PhCaretDown :size="11" />
        </el-button>
        <template #dropdown>
          <el-dropdown-menu class="preset-menu">
            <el-dropdown-item v-for="p in PRICING_PRESETS" :key="p.id" :command="p.id">
              <div class="preset-item">
                <div class="preset-item-title">{{ p.title }}</div>
                <div class="preset-item-desc">{{ p.description }}</div>
              </div>
            </el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
    </div>

    <!-- 基础 4 价（未开启长度阶梯时显示；开启阶梯后由第 1 档接管避免重复输入） -->
    <div v-if="!lengthTierEnabled" class="price-box">
      <div v-for="f in PRICE_FIELDS" :key="f.key" class="base-field" :class="{ 'has-error': showValidation && baseErrors[f.key] }">
        <label class="field-label">{{ f.label }}</label>
        <el-input v-model="base[f.key]" :aria-label="f.label" class="mono-input" inputmode="decimal" placeholder="0">
          <template #prefix>$</template>
          <template #suffix>/百万</template>
        </el-input>
        <div v-if="showValidation && baseErrors[f.key]" class="inline-err">{{ baseErrors[f.key] }}</div>
      </div>
    </div>

    <!-- 增强卡 A · 上下文长度阶梯 -->
    <div class="enh-card" :class="{ 'is-open': lengthTierEnabled }">
      <div class="enh-header">
        <div class="enh-title-wrap">
          <span class="enh-icon tier-icon"><PhSteps :size="14" weight="bold" /></span>
          <div class="enh-titles">
            <span class="enh-name">上下文长度阶梯</span>
            <span class="enh-desc">按总 Prompt Token 长度自动分档（第 1 档同步为基础单价）</span>
          </div>
        </div>
        <el-switch v-model="lengthTierEnabled" aria-label="按输入长度分档定价" @change="onToggleLengthTiers(lengthTierEnabled)" />
      </div>

      <SmoothCollapse :open="lengthTierEnabled">
        <div class="enh-body">
          <div class="sub-toolbar">
            <div class="mode-wrap">
              <SegmentedControl
                v-model="lengthTierMode"
                :options="LENGTH_TIER_MODE_OPTIONS"
                size="sm"
                aria-label="阶梯计费方式"
              />
              <el-tooltip placement="top" :show-after="120" max-width="320">
              <template #content>
                <div class="tip-lines">
                  <div><b>整次按所在档计价（默认）</b>：输入总量落在哪一档，整次请求都按那一档计费。Gemini 和 Claude 常用。</div>
                  <div><b>分段计价</b>：输入按档分段计费，超出部分才用下一档的价格；输出按到达的最高档计费。</div>
                </div>
              </template>
              <span class="info-trigger"><PhInfo :size="14" /></span>
            </el-tooltip>
          </div>
          <el-button size="small" :disabled="tiers.length >= 5" @click="addTier">
            <PhPlus :size="12" weight="bold" />添加档位
            <span class="muted count-hint">{{ tiers.length }}/5</span>
          </el-button>
        </div>

        <div class="tier-table">
          <div class="tier-head">
            <span>上下文上限 (K Token)</span>
            <span>输入 ($)</span>
            <span>输出 ($)</span>
            <span>缓存读 ($)</span>
            <span>缓存写 ($)</span>
            <span />
          </div>
          <div v-for="(tier, idx) in tiers" :key="tier.id" class="tier-row">
            <div class="tier-range-cell">
              <template v-if="idx < tiers.length - 1">
                <div class="range-input-wrap" :class="{ 'is-invalid': getTierMaxError(idx) && (showValidation || tier.maxK !== '') }">
                  <span class="range-prefix mono">{{ idx === 0 ? '0 ~' : `> ${prevTierRangeText(idx)} ~` }}</span>
                  <el-input
                    v-model="tier.maxK"
                    size="small"
                    class="mono-input k-input"
                    inputmode="decimal"
                    placeholder="200"
                  />
                  <span class="range-unit mono">K</span>
                </div>
                <div v-if="getTierMaxError(idx) && (showValidation || tier.maxK !== '')" class="cell-err">
                  {{ getTierMaxError(idx) }}
                </div>
              </template>
              <template v-else>
                <div class="range-readonly mono">
                  &gt; {{ prevTierRangeText(idx) }}<span class="range-readonly-sub">（及以上）</span>
                </div>
              </template>
            </div>

            <div v-for="f in PRICE_FIELDS" :key="f.key" class="tier-price-cell">
              <el-input
                v-model="tier[f.key]"
                size="small"
                class="mono-input"
                :class="{ 'input-invalid': showValidation && getTierPriceError(tier, f.key) }"
                inputmode="decimal"
                placeholder="0"
                @input="idx === 0 && syncTier1ToBase()"
              />
            </div>

            <div class="tier-op-cell">
              <button
                type="button"
                class="icon-del"
                :disabled="tiers.length <= 2"
                :title="tiers.length <= 2 ? '至少保留 2 个档位' : '删除此档位'"
                @click="removeTier(idx)"
              >
                <PhTrash :size="13" />
              </button>
            </div>
          </div>
        </div>
        </div>
      </SmoothCollapse>
    </div>

    <!-- 增强卡 B · 分时峰谷定价 -->
    <div class="enh-card" :class="{ 'is-open': timeWindowEnabled }">
      <div class="enh-header">
        <div class="enh-title-wrap">
          <span class="enh-icon window-icon"><PhMoonStars :size="14" weight="bold" /></span>
          <div class="enh-titles">
            <span class="enh-name">分时峰谷定价</span>
            <span class="enh-desc">按时区、时段（支持跨午夜）与星期设置折扣或覆写单价</span>
          </div>
        </div>
        <el-switch v-model="timeWindowEnabled" aria-label="分时段定价" @change="onToggleTimeWindows(timeWindowEnabled)" />
      </div>

      <SmoothCollapse :open="timeWindowEnabled">
        <div class="enh-body">
        <div class="sub-toolbar">
          <div class="tz-wrap">
            <span class="tz-label"><PhClock :size="13" />基准时区</span>
            <el-select
              v-model="timeZone"
              aria-label="时区"
              size="small"
              filterable
              allow-create
              default-first-option
              class="tz-select mono-input"
              placeholder="选择或输入 IANA 时区"
            >
              <el-option v-for="tz in COMMON_TIME_ZONES" :key="tz.value" :label="tz.label" :value="tz.value" />
            </el-select>
          </div>
          <el-button size="small" :disabled="timeWindows.length >= 24" @click="addWindow">
            <PhPlus :size="12" weight="bold" />添加时段
          </el-button>
        </div>
        <div v-if="(showValidation || timeZone) && timeZoneError" class="inline-err block-err">{{ timeZoneError }}</div>

        <div class="window-list">
          <div v-for="(w, idx) in timeWindows" :key="w.id" class="window-card">
            <!-- 第一行：规则名 + 时间段 + 跨午夜标记 + 星期 + 删除 -->
            <div class="win-row-top">
              <el-input
                v-model="w.name"
                size="small"
                class="win-name"
                maxlength="64"
                placeholder="规则名（如 谷时优惠）"
              />
              <div class="win-time-range">
                <el-input v-model="w.startTime" aria-label="开始时间" size="small" class="mono-input time-input" maxlength="5" placeholder="16:30" />
                <span class="time-arrow">→</span>
                <el-input v-model="w.endTime" aria-label="结束时间" size="small" class="mono-input time-input" maxlength="5" placeholder="00:30" />
                <span v-if="isCrossMidnight(w.startTime, w.endTime)" class="midnight-pill mono">
                  次日 {{ w.endTime }} · 跨午夜
                </span>
              </div>
              <button type="button" class="icon-del" title="删除此时段" @click="removeWindow(idx)">
                <PhTrash :size="13" />
              </button>
            </div>

            <!-- 星期选择行 -->
            <div class="win-days-row">
              <span class="days-label">生效日</span>
              <div class="day-pills">
                <button
                  v-for="d in ISO_WEEKDAYS"
                  :key="d.value"
                  type="button"
                  class="day-pill"
                  :class="{ active: w.daysOfWeek.includes(d.value) }"
                  :title="d.label"
                  @click="toggleWeekday(w, d.value)"
                >
                  {{ d.short }}
                </button>
              </div>
              <span class="days-summary">{{ formatDaysSummary(w.daysOfWeek) }}</span>
            </div>

            <!-- 第二行：折扣倍率 vs 覆盖单价 -->
            <div class="win-row-mode">
              <SegmentedControl
                v-model="w.mode"
                :options="TIME_WINDOW_MODE_OPTIONS"
                size="sm"
                aria-label="峰谷定价方式"
              />

              <template v-if="w.mode === 'multiplier'">
                <div class="mult-controls">
                  <el-input v-model="w.multiplier" aria-label="价格倍数" size="small" class="mono-input mult-input" inputmode="decimal" placeholder="0.5">
                    <template #suffix>×</template>
                  </el-input>
                  <div class="quick-pills">
                    <button
                      v-for="s in MULTIPLIER_SHORTCUTS"
                      :key="s"
                      type="button"
                      class="quick-pill mono"
                      :class="{ active: Number(w.multiplier) === s }"
                      @click="w.multiplier = String(s)"
                    >
                      {{ s }}×
                    </button>
                  </div>
                  <span v-if="discountedBasePreview(w)" class="mult-preview mono">{{ discountedBasePreview(w) }}</span>
                </div>
              </template>
            </div>

            <div v-if="w.mode === 'override'" class="override-grid">
              <div v-for="f in PRICE_FIELDS" :key="f.key" class="override-field">
                <span class="override-lbl">{{ f.short }}</span>
                <el-input
                  v-model="w[f.key]"
                  size="small"
                  class="mono-input"
                  inputmode="decimal"
                  placeholder="沿用基础/阶梯价"
                >
                  <template #prefix>$</template>
                </el-input>
              </div>
            </div>

            <div v-if="(showValidation || (w.startTime && w.endTime)) && getWindowError(w)" class="inline-err win-err">
              <PhWarning :size="12" />{{ getWindowError(w) }}
            </div>
          </div>
        </div>

        <div v-if="lengthTierEnabled && timeWindowEnabled" class="stack-note">
          <PhInfo :size="13" />
          <span>叠加顺序：先按总 Prompt Token 长度计算阶梯单价，再叠加列表中首个命中的分时峰谷规则。</span>
        </div>
        </div>
      </SmoothCollapse>
    </div>

    <!-- 底部折叠「计费试算」卡 -->
    <div class="sim-card" :class="{ 'is-open': simulatorOpen }">
      <button type="button" class="sim-toggle" :aria-expanded="simulatorOpen" @click="simulatorOpen = !simulatorOpen">
        <span class="sim-toggle-left">
          <PhCaretRight :size="13" weight="bold" class="sim-caret collapse-caret" :class="{ 'is-open': simulatorOpen }" />
          <PhCalculator :size="14" class="sim-icon" />
          <span class="sim-title">计费试算</span>
          <span class="sim-sub">填入用量，看一次请求花多少钱</span>
        </span>
        <span class="sim-mini-total mono">{{ formatUsdCost(simResult.totalUsd) }}</span>
      </button>

      <SmoothCollapse :open="simulatorOpen">
        <div class="sim-body">
        <div class="sim-inputs">
          <div class="sim-col">
            <div class="sim-lbl-row">
              <label>普通输入</label>
              <div class="mini-chips">
                <button type="button" class="mini-chip mono" :class="{ active: simInputTokens === '50000' }" @click="simInputTokens = '50000'">50K</button>
                <button type="button" class="mini-chip mono" :class="{ active: simInputTokens === '250000' }" @click="simInputTokens = '250000'">250K</button>
              </div>
            </div>
            <el-input v-model="simInputTokens" aria-label="输入 Token" size="small" class="mono-input" inputmode="numeric" placeholder="50000" />
          </div>

          <div class="sim-col">
            <div class="sim-lbl-row">
              <label>缓存读</label>
              <div class="mini-chips">
                <button type="button" class="mini-chip mono" :class="{ active: simCacheReadTokens === '0' }" @click="simCacheReadTokens = '0'">0</button>
                <button type="button" class="mini-chip mono" :class="{ active: simCacheReadTokens === '100000' }" @click="simCacheReadTokens = '100000'">100K</button>
              </div>
            </div>
            <el-input v-model="simCacheReadTokens" aria-label="缓存读 Token" size="small" class="mono-input" inputmode="numeric" placeholder="0" />
          </div>

          <div class="sim-col">
            <div class="sim-lbl-row">
              <label>输出</label>
              <div class="mini-chips">
                <button type="button" class="mini-chip mono" :class="{ active: simOutputTokens === '2000' }" @click="simOutputTokens = '2000'">2K</button>
                <button type="button" class="mini-chip mono" :class="{ active: simOutputTokens === '10000' }" @click="simOutputTokens = '10000'">10K</button>
              </div>
            </div>
            <el-input v-model="simOutputTokens" aria-label="输出 Token" size="small" class="mono-input" inputmode="numeric" placeholder="2000" />
          </div>

          <div class="sim-col">
            <div class="sim-lbl-row">
              <label>测试时间</label>
              <div class="mini-chips">
                <button type="button" class="mini-chip accent-chip" @click="switchToOffPeakSample">切至谷时样本</button>
                <button type="button" class="mini-chip" @click="switchToNow">此刻</button>
              </div>
            </div>
            <input v-model="simTimestamp" type="datetime-local" class="native-dt mono" />
          </div>
        </div>

        <div class="sim-extra-row">
          <div class="extra-inline">
            <span class="extra-lbl">缓存写</span>
            <el-input v-model="simCacheWriteTokens" aria-label="缓存写 Token" size="small" class="mono-input extra-input" inputmode="numeric" placeholder="0" />
          </div>
          <div class="extra-inline">
            <span class="extra-lbl">渠道倍率</span>
            <el-input v-model="simChannelMultiplier" aria-label="渠道倍率" size="small" class="mono-input extra-input" inputmode="decimal" placeholder="1">
              <template #suffix>×</template>
            </el-input>
          </div>
          <span class="extra-prompt-total mono">
            总 Prompt: {{ formatTokensShort(simResult.totalPromptTokens) }} ({{ simResult.totalPromptTokens.toLocaleString('en-US') }})
          </span>
        </div>

        <!-- 实时结果高亮卡 -->
        <div class="sim-result-card">
          <div class="sim-result-top">
            <div class="sim-tags">
              <span v-if="simResult.matchedTierLabel" class="res-pill tier-pill">
                {{ simResult.lengthTierMode === 'progressive' ? '累进最高' : '命中' }}：{{ simResult.matchedTierLabel }}
              </span>
              <span v-else class="res-pill neutral-pill">统一定价</span>

              <span v-if="simResult.matchedWindowSummary" class="res-pill ok-pill">
                命中时段：{{ simResult.matchedWindowSummary }}
              </span>
              <span v-else-if="timeWindowEnabled" class="res-pill neutral-pill">
                未命中峰谷（常规价）
              </span>

              <span v-if="simResult.evaluatedLocalTime" class="eval-clock mono">
                {{ simResult.evaluatedLocalTime }}
              </span>
            </div>

            <div class="sim-total-block">
              <span class="sim-total-lbl">预估总费用</span>
              <strong class="sim-total-val mono">{{ formatUsdCost(simResult.totalUsd) }}</strong>
            </div>
          </div>

          <div class="sim-breakdown-grid mono">
            <div class="bk-item">
              <span class="bk-k">输入</span>
              <span class="bk-rate">{{ formatUsdPrice(simResult.effectivePrices.inputPrice) }} / 百万</span>
              <span class="bk-v">{{ formatUsdCost(simResult.itemCosts.input) }}</span>
            </div>
            <div class="bk-item">
              <span class="bk-k">缓存读</span>
              <span class="bk-rate">{{ formatUsdPrice(simResult.effectivePrices.cacheReadPrice) }} / 百万</span>
              <span class="bk-v">{{ formatUsdCost(simResult.itemCosts.cacheRead) }}</span>
            </div>
            <div class="bk-item">
              <span class="bk-k">缓存写</span>
              <span class="bk-rate">{{ formatUsdPrice(simResult.effectivePrices.cacheWritePrice) }} / 百万</span>
              <span class="bk-v">{{ formatUsdCost(simResult.itemCosts.cacheWrite) }}</span>
            </div>
            <div class="bk-item">
              <span class="bk-k">输出</span>
              <span class="bk-rate">{{ formatUsdPrice(simResult.effectivePrices.outputPrice) }} / 百万</span>
              <span class="bk-v">{{ formatUsdCost(simResult.itemCosts.output) }}</span>
            </div>
          </div>

          <!-- 超额累进拆算明细 -->
          <div v-if="simResult.lengthTierMode === 'progressive' && simResult.progressiveSlices.length > 0" class="prog-detail">
            <div class="prog-detail-title">输入分段明细（顺序：缓存读 → 缓存写 → 普通输入）</div>
            <div v-for="s in simResult.progressiveSlices" :key="s.tierIndex" class="prog-slice-row mono">
              <span class="slice-tag">{{ s.tierLabel }} ({{ s.rangeLabel }})</span>
              <span class="slice-tokens">
                <template v-if="s.cacheReadTokens > 0">缓存读 {{ s.cacheReadTokens.toLocaleString('en-US') }} @ {{ formatUsdPrice(s.effectivePrices.cacheReadPrice) }}</template>
                <template v-if="s.cacheReadTokens > 0 && (s.cacheWriteTokens > 0 || s.inputTokens > 0)"> · </template>
                <template v-if="s.cacheWriteTokens > 0">缓存写 {{ s.cacheWriteTokens.toLocaleString('en-US') }} @ {{ formatUsdPrice(s.effectivePrices.cacheWritePrice) }}</template>
                <template v-if="s.cacheWriteTokens > 0 && s.inputTokens > 0"> · </template>
                <template v-if="s.inputTokens > 0">输入 {{ s.inputTokens.toLocaleString('en-US') }} @ {{ formatUsdPrice(s.effectivePrices.inputPrice) }}</template>
              </span>
              <span class="slice-cost">{{ formatUsdCost(s.subtotalUsd) }}</span>
            </div>
          </div>
        </div>
        </div>
      </SmoothCollapse>
    </div>
  </div>
</template>

<style scoped>
.pricing-editor {
  display: flex;
  flex-direction: column;
  gap: 12px;
  width: 100%;
  margin-top: 2px;
}

.editor-topbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.topbar-left {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}
.topbar-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--text-primary);
}
.unit-pill {
  font-size: 11px;
  font-weight: 500;
  padding: 2px 8px;
  border-radius: 9999px;
  background: var(--surface-recessed);
  border: 1px solid var(--border-subtle);
  color: var(--text-tertiary);
}
.preset-btn {
  height: 30px;
  padding: 0 11px;
  font-size: 12px;
}
.preset-icon { color: var(--text-primary); }
.preset-item {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 2px 0;
  line-height: 1.4;
}
.preset-item-title {
  font-size: 13px;
  font-weight: 500;
  color: var(--text-primary);
}
.preset-item-desc {
  font-size: 12px;
  color: var(--text-tertiary);
}

/* 基础 4 价 2x2 */
.price-box {
  width: 100%;
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px 14px;
  padding: 14px;
  border-radius: var(--r-lg);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
  box-sizing: border-box;
}
.base-field {
  display: flex;
  flex-direction: column;
  gap: 5px;
}
.field-label {
  font-size: 12px;
  font-weight: 500;
  color: var(--text-secondary);
  line-height: 1.3;
}
.base-field.has-error :deep(.el-input__wrapper) {
  box-shadow: 0 0 0 1px var(--err-dot) inset, var(--err-ring);
}
.inline-err {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 12px;
  color: var(--err-text);
  line-height: 1.4;
}
.block-err { margin-top: 2px; }

/* 增强卡 */
.enh-card {
  border-radius: var(--r-lg);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
  transition: border-color 140ms var(--ease-quick), background-color 140ms var(--ease-quick);
  overflow: hidden;
}
.enh-card.is-open {
  border-color: var(--border-default);
}
.enh-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  min-height: 46px;
  padding: 8px 14px;
  box-sizing: border-box;
}
.enh-title-wrap {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}
.enh-icon {
  width: 26px;
  height: 26px;
  flex: none;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: var(--r-sm);
}
.tier-icon {
  background: var(--accent-soft);
  color: var(--accent);
}
.window-icon {
  background: var(--ok-bg);
  color: var(--ok-text);
}
.enh-titles {
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex-wrap: wrap;
  min-width: 0;
}
.enh-name {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-primary);
  white-space: nowrap;
}
.enh-desc {
  font-size: 12px;
  color: var(--text-tertiary);
}
.enh-body {
  padding: 12px 14px 14px;
  border-top: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.sub-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.mode-wrap {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}
.info-trigger {
  display: inline-flex;
  align-items: center;
  color: var(--text-tertiary);
  cursor: help;
}
.info-trigger:hover { color: var(--text-primary); }
.tip-lines {
  max-width: 320px;
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  line-height: 1.5;
}
.count-hint {
  font-family: var(--font-mono);
  font-size: 11px;
  margin-left: 2px;
}

/* 6 列阶梯表 */
.tier-table {
  overflow-x: auto;
  padding: 2px; /* 给输入框的焦点描边留位置 */
  margin: -2px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.tier-head,
.tier-row {
  display: grid;
  grid-template-columns: minmax(156px, 1.55fr) repeat(4, minmax(76px, 1fr)) 26px;
  gap: 6px;
  align-items: start;
  min-width: 520px;
}
.tier-head {
  font-size: 12px;
  font-weight: 500;
  color: var(--text-tertiary);
  padding: 0 2px;
}
.tier-range-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.range-input-wrap {
  display: flex;
  align-items: center;
  gap: 4px;
  min-height: 26px;
}
.range-input-wrap.is-invalid :deep(.el-input__wrapper) {
  box-shadow: 0 0 0 1px var(--err-dot) inset, var(--err-ring);
}
.range-prefix {
  font-size: 12px;
  color: var(--text-secondary);
  white-space: nowrap;
  flex: none;
}
.k-input {
  width: 66px;
  flex: 1 1 56px;
  min-width: 52px;
}
.range-unit {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-tertiary);
  flex: none;
}
.range-readonly {
  height: 26px;
  display: inline-flex;
  align-items: center;
  padding: 0 8px;
  border-radius: var(--r-sm);
  background: var(--surface-recessed);
  border: 1px dashed var(--border-default);
  font-size: 12px;
  color: var(--text-secondary);
  white-space: nowrap;
}
.range-readonly-sub {
  font-family: var(--font-sans);
  font-size: 11px;
  color: var(--text-tertiary);
  margin-left: 2px;
}
.cell-err {
  font-size: 11px;
  color: var(--err-text);
  line-height: 1.3;
}
.tier-price-cell :deep(.input-invalid .el-input__wrapper) {
  box-shadow: 0 0 0 1px var(--err-dot) inset, var(--err-ring);
}
.tier-op-cell {
  display: flex;
  justify-content: center;
  padding-top: 2px;
}

.icon-del {
  width: 26px;
  height: 26px;
  border-radius: var(--r-sm);
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-tertiary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  transition: background-color 120ms var(--ease-quick), color 120ms var(--ease-quick), border-color 120ms var(--ease-quick);
}
.icon-del:hover:not(:disabled) {
  background: var(--err-bg);
  border-color: var(--err-border);
  color: var(--err-text);
}
.icon-del:disabled {
  opacity: 0.32;
  cursor: not-allowed;
}

/* 分时峰谷 */
.tz-wrap {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.tz-label {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  font-weight: 500;
  color: var(--text-secondary);
  white-space: nowrap;
}
.tz-select {
  width: 240px;
}
.window-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.window-card {
  padding: 12px;
  border-radius: var(--r-md);
  background: var(--surface-card);
  border: 1px solid var(--border-default);
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.win-row-top {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.win-name {
  width: 140px;
  flex: 1 1 120px;
}
.win-time-range {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.time-input {
  width: 68px;
}
.time-arrow {
  font-size: 12px;
  color: var(--text-tertiary);
}
.midnight-pill {
  font-size: 11px;
  font-weight: 500;
  padding: 2px 7px;
  border-radius: 9999px;
  background: var(--accent-soft);
  border: 1px solid var(--accent-border);
  color: var(--accent);
  white-space: nowrap;
}

.win-days-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.days-label {
  font-size: 12px;
  color: var(--text-tertiary);
}
.day-pills {
  display: inline-flex;
  gap: 4px;
}
.day-pill {
  width: 26px;
  height: 24px;
  border-radius: var(--r-sm);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  color: var(--text-tertiary);
  font-family: inherit;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  padding: 0;
  transition: background-color 140ms var(--ease-standard),
              border-color 140ms var(--ease-standard),
              color 140ms var(--ease-standard);
}
.day-pill:hover {
  border-color: var(--border-strong);
  color: var(--text-primary);
}
.day-pill.active {
  background: var(--primary-bg);
  border-color: var(--primary-bg);
  color: var(--primary-ink);
  font-weight: 500;
}
.days-summary {
  font-size: 12px;
  color: var(--text-tertiary);
}

.win-row-mode {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.mult-controls {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  flex: 1;
}
.mult-input {
  width: 82px;
}
.quick-pills {
  display: inline-flex;
  gap: 4px;
}
.quick-pill {
  height: 24px;
  padding: 0 8px;
  border-radius: 9999px;
  border: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  color: var(--text-secondary);
  font-size: 11px;
  font-weight: 500;
  cursor: pointer;
  transition: background-color 140ms var(--ease-standard),
              border-color 140ms var(--ease-standard),
              color 140ms var(--ease-standard);
}
.quick-pill:hover {
  border-color: var(--border-strong);
  color: var(--text-primary);
}
.quick-pill.active {
  background: var(--ok-bg);
  border-color: var(--ok-border);
  color: var(--ok-text);
  font-weight: 600;
}
.mult-preview {
  font-size: 12px;
  color: var(--text-tertiary);
  white-space: nowrap;
}

.override-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 8px;
}
.override-field {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.override-lbl {
  font-size: 11px;
  color: var(--text-tertiary);
}
.win-err {
  margin-top: -2px;
}

.stack-note {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px 12px;
  border-radius: var(--r-sm);
  background: var(--accent-soft);
  border: 1px solid var(--accent-border);
  color: var(--text-secondary);
  font-size: 12px;
}
.stack-note svg { color: var(--accent); flex: none; }

/* 底部试算器 */
.sim-card {
  border-radius: var(--r-lg);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
  overflow: hidden;
}
.sim-card.is-open {
  border-color: var(--border-default);
}
.sim-toggle {
  width: 100%;
  min-height: 44px;
  padding: 8px 14px;
  border: 0;
  background: transparent;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  cursor: pointer;
  text-align: left;
  font-family: inherit;
  color: var(--text-primary);
  transition: background-color 120ms var(--ease-quick);
}
.sim-toggle:hover {
  background: var(--surface-recessed);
}
.sim-toggle-left {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  flex-wrap: wrap;
}
.sim-caret { color: var(--text-tertiary); flex: none; }
.sim-icon { color: var(--text-secondary); flex: none; }
.sim-title { font-size: 13px; font-weight: 600; }
.sim-sub { font-size: 12px; color: var(--text-tertiary); }
.sim-mini-total {
  font-size: 13px;
  font-weight: 600;
  padding: 2px 10px;
  border-radius: 9999px;
  background: var(--surface-card);
  border: 1px solid var(--border-default);
  color: var(--text-primary);
  flex: none;
}

.sim-body {
  padding: 12px 14px 14px;
  border-top: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.sim-inputs {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr)) minmax(185px, 1.35fr);
  gap: 8px;
}
.sim-col {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.sim-lbl-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 4px;
  font-size: 12px;
  color: var(--text-secondary);
}
.mini-chips {
  display: inline-flex;
  gap: 3px;
}
.mini-chip {
  height: 20px;
  padding: 0 6px;
  border-radius: var(--r-xs);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card);
  color: var(--text-tertiary);
  font-family: inherit;
  font-size: 11px;
  font-weight: 500;
  cursor: pointer;
  line-height: 1;
  transition: background-color 140ms var(--ease-standard),
              border-color 140ms var(--ease-standard),
              color 140ms var(--ease-standard);
}
.mini-chip:hover {
  border-color: var(--border-strong);
  color: var(--text-primary);
}
.mini-chip.active,
.mini-chip.accent-chip {
  background: var(--primary-bg);
  border-color: var(--primary-bg);
  color: var(--primary-ink);
  font-weight: 500;
}
.native-dt {
  width: 100%;
  height: 26px;
  padding: 0 8px;
  border-radius: var(--r-sm);
  border: 1px solid var(--border-default);
  background: var(--surface-input);
  color: var(--text-primary);
  font-size: 12px;
  box-sizing: border-box;
  outline: none;
  transition: border-color 120ms var(--ease-quick), box-shadow 120ms var(--ease-quick);
}
.native-dt:focus {
  border-color: var(--border-strong);
  box-shadow: var(--accent-ring);
}

.sim-extra-row {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}
.extra-inline {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.extra-lbl {
  font-size: 12px;
  color: var(--text-tertiary);
  white-space: nowrap;
}
.extra-input {
  width: 84px;
}
.extra-prompt-total {
  margin-left: auto;
  font-size: 12px;
  color: var(--text-tertiary);
}

.sim-result-card {
  padding: 12px 14px;
  border-radius: var(--r-md);
  background: var(--surface-card);
  border: 1px solid var(--border-default);
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.sim-result-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.sim-tags {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.res-pill {
  font-size: 11px;
  font-weight: 500;
  padding: 2px 8px;
  border-radius: 9999px;
  white-space: nowrap;
}
.tier-pill {
  background: var(--accent-soft);
  color: var(--accent);
}
.ok-pill {
  background: var(--ok-bg);
  color: var(--ok-text);
}
.neutral-pill {
  background: var(--neutral-bg);
  color: var(--neutral-text);
}
.eval-clock {
  font-size: 11px;
  color: var(--text-tertiary);
}
.sim-total-block {
  display: inline-flex;
  align-items: baseline;
  gap: 8px;
}
.sim-total-lbl {
  font-size: 12px;
  color: var(--text-tertiary);
}
.sim-total-val {
  font-size: 24px;
  font-weight: 400;
  color: var(--text-primary);
  letter-spacing: -0.02em;
}

.sim-breakdown-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 8px;
  padding-top: 10px;
  border-top: 1px solid var(--border-subtle);
}
.bk-item {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 6px 8px;
  border-radius: var(--r-sm);
  background: var(--surface-card-nested);
}
.bk-k {
  font-family: var(--font-sans);
  font-size: 11px;
  color: var(--text-tertiary);
}
.bk-rate {
  font-size: 11px;
  color: var(--text-secondary);
}
.bk-v {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-primary);
}

.prog-detail {
  padding-top: 8px;
  border-top: 1px dashed var(--border-default);
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.prog-detail-title {
  font-size: 12px;
  color: var(--text-tertiary);
}
.prog-slice-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 12px;
  color: var(--text-secondary);
  flex-wrap: wrap;
}
.slice-tag {
  font-weight: 600;
  color: var(--text-primary);
}
.slice-tokens {
  flex: 1;
  color: var(--text-secondary);
}
.slice-cost {
  font-weight: 600;
  color: var(--text-primary);
}


@media (max-width: 640px) {
  .sim-inputs { grid-template-columns: 1fr 1fr; }
  .override-grid { grid-template-columns: 1fr 1fr; }
  .sim-breakdown-grid { grid-template-columns: 1fr 1fr; }
}
</style>
