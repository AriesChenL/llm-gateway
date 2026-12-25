<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  PhArrowsClockwise,
  PhCheckCircle,
  PhInfo,
  PhMagicWand,
  PhMagnifyingGlass,
  PhSparkle,
  PhWarning,
} from '@phosphor-icons/vue'
import {
  api,
  type ApplyOfficialPricingResult,
  type Model,
  type OfficialModelPrice,
  type OfficialPricingCatalog,
} from '../api'
import { toast } from '../notify'
import { formatTokensShort, formatUsdPrice, getPricingBadges, hasAdvancedPricing } from '../utils/pricing'
import { getOfficialModelStatus, matchOfficialModel, type OfficialModelSyncStatus } from '../utils/officialPricing'
import SegmentedControl from './SegmentedControl.vue'
import StatusBadge from './StatusBadge.vue'

const MAIN_PROVIDERS = new Set(['openai', 'anthropic', 'google', 'deepseek', 'glm', 'qwen', 'moonshotai', 'typesafe', 'x-ai'])
const PAGE_STEP = 60

const props = defineProps<{
  modelValue: boolean
  existingModels: Model[]
  catalog: OfficialPricingCatalog | null
  loadingCatalog?: boolean
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  applied: [result: ApplyOfficialPricingResult]
  refresh: []
}>()

const open = computed({
  get: () => props.modelValue,
  set: (v) => emit('update:modelValue', v),
})

const providerFilter = ref<string>('all')
const search = ref('')
const visibleLimit = ref(PAGE_STEP)
const selectedNames = ref<string[]>([])
const overwriteExisting = ref(false)
const includeAliases = ref(true)
const applying = ref(false)
const syncingUnpriced = ref(false)

const existingByName = computed(() => new Map(props.existingModels.map((m) => [m.name, m])))
const officialModels = computed(() => props.catalog?.models ?? [])
const isLiveOpenRouter = computed(() => props.catalog?.source === 'openrouter')

/** 扫描当前目录中已存在、未定价且可智能匹配标价的模型数量。 */
const matchableUnpricedModels = computed(() =>
  props.existingModels.filter((m) =>
    m.inputPrice == null
    && !hasAdvancedPricing(m.pricingRules)
    && matchOfficialModel(m.name, officialModels.value) != null,
  ),
)

const providerOptions = computed(() => {
  const seen = new Map<string, string>()
  let hasOther = false
  for (const m of officialModels.value) {
    if (MAIN_PROVIDERS.has(m.provider)) {
      if (!seen.has(m.provider)) seen.set(m.provider, m.providerLabel)
    } else {
      hasOther = true
    }
  }
  const opts = [
    { value: 'all', label: '全部' },
    ...[...seen.entries()].map(([value, label]) => ({ value, label })),
  ]
  if (hasOther) opts.push({ value: '__other__', label: '其他厂商' })
  return opts
})

const filteredModels = computed(() => {
  const q = search.value.trim().toLowerCase()
  return officialModels.value.filter((m) => {
    if (providerFilter.value === '__other__') {
      if (MAIN_PROVIDERS.has(m.provider)) return false
    } else if (providerFilter.value !== 'all' && m.provider !== providerFilter.value) {
      return false
    }
    if (!q) return true
    return m.name.toLowerCase().includes(q)
      || (m.openrouterId?.toLowerCase().includes(q) ?? false)
      || m.providerLabel.toLowerCase().includes(q)
      || m.aliases.some((a) => a.toLowerCase().includes(q))
      || m.note.toLowerCase().includes(q)
  })
})

const visibleModels = computed(() => filteredModels.value.slice(0, visibleLimit.value))
const remainingCount = computed(() => Math.max(0, filteredModels.value.length - visibleModels.value.length))
const selectedSet = computed(() => new Set(selectedNames.value))

watch([providerFilter, search], () => {
  visibleLimit.value = PAGE_STEP
})

function pickDefaultSelection() {
  return officialModels.value
    .filter((m) => {
      const st = getOfficialModelStatus(m, existingByName.value)
      return m.popular && (st === 'missing' || st === 'unpriced')
    })
    .map((m) => m.name)
}

watch(open, (visible) => {
  if (!visible) return
  providerFilter.value = 'all'
  search.value = ''
  visibleLimit.value = PAGE_STEP
  overwriteExisting.value = false
  includeAliases.value = true
  selectedNames.value = pickDefaultSelection()
})

watch(() => props.catalog, () => {
  if (open.value && selectedNames.value.length === 0) {
    selectedNames.value = pickDefaultSelection()
  }
})

function statusOf(m: OfficialModelPrice): OfficialModelSyncStatus {
  return getOfficialModelStatus(m, existingByName.value)
}

function statusMeta(st: OfficialModelSyncStatus): { kind: 'neutral' | 'warn' | 'ok' | 'info'; label: string } {
  switch (st) {
    case 'missing': return { kind: 'neutral', label: '未添加' }
    case 'unpriced': return { kind: 'warn', label: '未定价' }
    case 'synced': return { kind: 'ok', label: '已同步' }
    case 'different': return { kind: 'info', label: '价格不同' }
  }
}

function toggleSelect(name: string) {
  if (selectedSet.value.has(name)) {
    selectedNames.value = selectedNames.value.filter((n) => n !== name)
  } else {
    selectedNames.value = [...selectedNames.value, name]
  }
}

function selectPopular() {
  selectedNames.value = officialModels.value.filter((m) => m.popular).map((m) => m.name)
}

function selectMissingOrUnpriced() {
  selectedNames.value = filteredModels.value
    .filter((m) => {
      const st = statusOf(m)
      return st === 'missing' || st === 'unpriced'
    })
    .map((m) => m.name)
}

function selectAllFiltered() {
  const merged = new Set(selectedNames.value)
  for (const m of filteredModels.value) merged.add(m.name)
  selectedNames.value = [...merged]
}

function clearSelection() {
  selectedNames.value = []
}

function summarizeResult(res: ApplyOfficialPricingResult): string {
  const parts: string[] = []
  if (res.created > 0) parts.push(`新增 ${res.created} 个`)
  if (res.updated > 0) parts.push(`更新 ${res.updated} 个`)
  if (res.skipped > 0) parts.push(`跳过 ${res.skipped} 个`)
  return parts.length ? `标价已应用：${parts.join('，')}` : '没有需要变更的模型'
}

async function applySelected() {
  if (!selectedNames.value.length) return
  applying.value = true
  try {
    const res = await api<ApplyOfficialPricingResult>('POST', '/models/apply-official-pricing', {
      models: selectedNames.value,
      overwriteExisting: overwriteExisting.value,
      includeAliases: includeAliases.value,
      syncExistingCatalog: false,
    })
    toast.success(summarizeResult(res))
    emit('applied', res)
    open.value = false
  } finally {
    applying.value = false
  }
}

async function syncUnpricedCatalog() {
  syncingUnpriced.value = true
  try {
    const res = await api<ApplyOfficialPricingResult>('POST', '/models/apply-official-pricing', {
      models: [],
      overwriteExisting: false,
      includeAliases: false,
      syncExistingCatalog: true,
    })
    toast.success(summarizeResult(res))
    emit('applied', res)
  } finally {
    syncingUnpriced.value = false
  }
}
</script>

<template>
  <el-dialog
    append-to-body
    v-model="open"
    title="一键配置 OpenRouter 统一标价"
    width="min(940px, calc(100vw - 32px))"
    class="official-pricing-dialog"
  >
    <div class="op-head-note" :class="{ 'is-warn': Boolean(catalog?.notice) }">
      <div class="op-head-left">
        <PhWarning v-if="catalog?.notice" :size="15" />
        <PhInfo v-else :size="15" />
        <span>
          <template v-if="isLiveOpenRouter">
            数据源：<strong>OpenRouter 实时标价</strong>（共 {{ officialModels.length }} 个模型，同步于 {{ catalog?.updatedAt }}），单位 USD / 1M Token，自动转换长上下文阶梯与 UTC 分时规则。
          </template>
          <template v-else>
            {{ catalog?.notice || '尚未获取到 OpenRouter 实时标价，请点击右侧「重试同步」或手动填写模型价格。' }}
          </template>
        </span>
      </div>
      <el-button size="small" :loading="loadingCatalog" @click="emit('refresh')">
        <PhArrowsClockwise :size="13" />
        {{ isLiveOpenRouter ? '刷新标价' : '重试同步' }}
      </el-button>
    </div>

    <div v-if="matchableUnpricedModels.length > 0" class="op-unpriced-banner">
      <div class="op-unpriced-left">
        <PhMagicWand :size="15" />
        <span>
          检测到当前目录有 <strong>{{ matchableUnpricedModels.length }}</strong> 个未定价模型可自动匹配标价（如
          <span class="mono">{{ matchableUnpricedModels[0].name }}</span>）
        </span>
      </div>
      <el-button size="small" type="primary" plain :loading="syncingUnpriced" @click="syncUnpricedCatalog">
        一键补全已有未定价模型
      </el-button>
    </div>

    <div class="op-toolbar">
      <SegmentedControl
        v-model="providerFilter"
        :options="providerOptions"
        size="sm"
        aria-label="按厂商筛选"
      />
    </div>

    <div class="op-quickbar">
      <el-input v-model="search" placeholder="搜索模型名 / OpenRouter ID…" clearable class="op-search">
        <template #prefix><PhMagnifyingGlass :size="14" /></template>
      </el-input>
      <div class="op-quick-actions">
        <button type="button" class="op-chip-btn" @click="selectPopular">
          <PhSparkle :size="12" weight="fill" />选中热门
        </button>
        <button type="button" class="op-chip-btn" @click="selectMissingOrUnpriced">仅选未添加 / 未定价</button>
        <button type="button" class="op-chip-btn" @click="selectAllFiltered">全选当前（{{ filteredModels.length }}）</button>
        <button v-if="selectedNames.length" type="button" class="op-chip-btn muted" @click="clearSelection">清空</button>
      </div>
      <span class="op-selected-count num">已选 {{ selectedNames.length }} / {{ officialModels.length }}</span>
    </div>

    <div v-loading="loadingCatalog" class="op-list">
      <div
        v-for="m in visibleModels"
        :key="m.openrouterId || m.name"
        class="op-row"
        :class="{ 'is-selected': selectedSet.has(m.name) }"
        @click="toggleSelect(m.name)"
      >
        <div class="op-check" @click.stop>
          <el-checkbox :model-value="selectedSet.has(m.name)" @change="toggleSelect(m.name)" />
        </div>

        <div class="op-main">
          <div class="op-title-line">
            <span class="mono op-name">{{ m.name }}</span>
            <span class="op-provider">{{ m.providerLabel }}</span>
            <span v-if="m.popular" class="op-hot">热门</span>
            <span v-if="m.contextLength" class="op-ctx mono">{{ formatTokensShort(m.contextLength) }}</span>
            <span v-for="a in m.aliases" :key="a" class="op-alias mono">{{ a }}</span>
          </div>
          <div class="op-note" :title="m.openrouterId ? `${m.openrouterId} · ${m.note}` : m.note">
            <span v-if="m.openrouterId && m.openrouterId !== m.name" class="mono op-or-id">{{ m.openrouterId }}</span>
            <span>{{ m.note }}</span>
          </div>
        </div>

        <div class="op-prices">
          <div class="op-price-grid mono">
            <span><em class="pk">入</em>{{ formatUsdPrice(m.inputPrice) }}</span>
            <span><em class="pk">出</em>{{ formatUsdPrice(m.outputPrice) }}</span>
            <span><em class="pk">缓读</em>{{ formatUsdPrice(m.cacheReadPrice) }}</span>
            <span><em class="pk">缓写</em>{{ formatUsdPrice(m.cacheWritePrice) }}</span>
          </div>
          <div v-if="hasAdvancedPricing(m.pricingRules)" class="op-badges">
            <span v-for="b in getPricingBadges(m)" :key="b.label" class="op-rule-pill mono">
              {{ b.label }}
            </span>
          </div>
        </div>

        <div class="op-status">
          <StatusBadge :kind="statusMeta(statusOf(m)).kind" :label="statusMeta(statusOf(m)).label" />
        </div>
      </div>

      <div v-if="remainingCount > 0" class="op-load-more">
        <el-button size="small" text @click="visibleLimit += PAGE_STEP">
          展开更多模型（剩余 {{ remainingCount }} 个）
        </el-button>
      </div>

      <div v-if="!filteredModels.length" class="op-empty">没有匹配的模型，请调整筛选条件。</div>
    </div>

    <template #footer>
      <div class="op-footer">
        <div class="op-options">
          <label class="op-opt">
            <el-switch v-model="overwriteExisting" size="small" />
            <span>覆盖已有价格</span>
          </label>
          <label class="op-opt">
            <el-switch v-model="includeAliases" size="small" />
            <span>写入推荐别名</span>
          </label>
        </div>
        <div class="op-footer-btns">
          <el-button @click="open = false">取消</el-button>
          <el-button type="primary" :loading="applying" :disabled="!selectedNames.length" @click="applySelected">
            <PhCheckCircle :size="15" weight="bold" />
            一键应用（{{ selectedNames.length }}）
          </el-button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.op-head-note {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 9px 12px;
  border-radius: var(--r-md);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
  color: var(--text-secondary);
  font-size: 13px;
  line-height: 1.45;
  margin-bottom: 12px;
}
.op-head-note.is-warn {
  background: var(--warn-bg);
  color: var(--warn-text);
}
.op-head-left svg {
  flex: none;
}
.op-head-left {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.op-unpriced-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 12px;
  border-radius: var(--r-md);
  background: var(--accent-soft);
  border: 1px solid var(--accent-border);
  margin-bottom: 12px;
}
.op-unpriced-left {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  color: var(--text-primary);
}

.op-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}
.op-search {
  width: 280px;
}

.op-quickbar {
  flex-wrap: wrap;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 8px;
}
.op-quick-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
.op-chip-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 26px;
  padding: 0 10px;
  border-radius: var(--r-sm);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card);
  color: var(--text-secondary);
  font-size: 12px;
  font-family: inherit;
  cursor: pointer;
  transition: border-color 120ms ease, color 120ms ease, background-color 120ms ease;
}
.op-chip-btn:hover {
  border-color: var(--accent-border);
  color: var(--accent);
  background: var(--accent-soft);
}
.op-chip-btn.muted {
  color: var(--text-tertiary);
}
.op-selected-count {
  font-size: 12px;
  color: var(--text-tertiary);
}

.op-list {
  flex: 1 1 auto;
  min-height: 180px;
  overflow-y: auto;
  border: 1px solid var(--border-subtle);
  border-radius: var(--r-md);
  background: var(--surface-card);
}
.op-row {
  display: grid;
  grid-template-columns: 28px minmax(240px, 1fr) 270px 88px;
  align-items: center;
  gap: 12px;
  padding: 10px 12px;
  border-bottom: 1px solid var(--border-subtle);
  cursor: pointer;
  transition: background-color 120ms ease;
}
.op-row:last-child {
  border-bottom: none;
}
.op-row:hover {
  background: var(--surface-card-nested);
}
.op-row.is-selected {
  background: color-mix(in srgb, var(--accent-soft) 55%, transparent);
}
.op-check {
  display: flex;
  align-items: center;
  justify-content: center;
}

.op-main {
  min-width: 0;
}
.op-title-line {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
.op-name {
  font-size: 14px;
  font-weight: 600;
  color: var(--text-primary);
}
.op-provider {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 9999px;
  background: var(--surface-recessed);
  color: var(--text-secondary);
}
.op-hot {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 9999px;
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 500;
}
.op-ctx {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: var(--r-xs);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
  color: var(--text-tertiary);
}
.op-alias {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: var(--r-xs);
  border: 1px solid var(--border-subtle);
  color: var(--text-tertiary);
}
.op-note {
  margin-top: 3px;
  font-size: 12px;
  color: var(--text-tertiary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.op-note > span + span {
  margin-left: 8px;
}
.op-or-id {
  font-size: 11px;
  color: var(--text-secondary);
  flex: none;
}

.op-prices {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.op-price-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 2px 10px;
  font-size: 12px;
  color: var(--text-primary);
}
.pk {
  font-style: normal;
  color: var(--text-tertiary);
  margin-right: 4px;
  font-family: inherit;
}
.op-badges {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}
.op-rule-pill {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 9999px;
  background: var(--accent-soft);
  border: 1px solid var(--accent-border);
  color: var(--accent);
}

.op-status {
  display: flex;
  justify-content: flex-end;
}
.op-load-more {
  padding: 10px;
  text-align: center;
  border-top: 1px solid var(--border-subtle);
}
.op-empty {
  padding: 28px;
  text-align: center;
  color: var(--text-tertiary);
  font-size: 13px;
}

.op-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  width: 100%;
}
.op-options {
  display: flex;
  align-items: center;
  gap: 16px;
}
.op-opt {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  color: var(--text-secondary);
  cursor: pointer;
}
.op-footer-btns {
  display: flex;
  align-items: center;
  gap: 8px;
}

@media (max-width: 760px) {
  .op-row {
    grid-template-columns: 28px 1fr;
  }
  .op-prices,
  .op-status {
    grid-column: 2;
    justify-content: flex-start;
  }
}
</style>

<style>
/* 只让模型列表滚动，筛选和已选数量一直看得见 */
.official-pricing-dialog .el-dialog__body {
  display: flex;
  flex-direction: column;
}
.official-pricing-dialog .el-dialog__body > * {
  flex-shrink: 0;
}
.official-pricing-dialog .op-list {
  flex-shrink: 1;
}
</style>
