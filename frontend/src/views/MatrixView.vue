<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import {
  PhArrowClockwise,
  PhCheckCircle,
  PhMagnifyingGlass,
  PhWarning,
  PhXCircle,
} from '@phosphor-icons/vue'
import { api, type MatrixChannelColumn, type MatrixModelRow, type ResilienceMatrixView } from '../api'
import { getProtocolBadgeLabel, protocolBadgeStyle } from '../constants/protocols'
import { refreshHealth } from '../health'
import { toast } from '../notify'
import { hasActiveFallbackPolicy } from '../utils/fallback'
import EmptyState from '../components/EmptyState.vue'
import StatusBadge from '../components/StatusBadge.vue'
import TableSkeleton from '../components/TableSkeleton.vue'

type RiskFilter = 'all' | 'unavailable' | 'degraded' | 'single_point' | 'healthy'

const loading = ref(true)
const matrix = ref<ResilienceMatrixView | null>(null)
const search = ref('')
const riskFilter = ref<RiskFilter>('all')
const resettingId = ref<number | null>(null)

async function load() {
  loading.value = true
  try {
    matrix.value = await api<ResilienceMatrixView>('GET', '/ops/matrix')
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  void load()
})

const filteredRows = computed<MatrixModelRow[]>(() => {
  const rows = matrix.value?.rows ?? []
  const q = search.value.trim().toLowerCase()
  return rows.filter((row) => {
    if (riskFilter.value !== 'all' && row.riskLevel !== riskFilter.value) return false
    if (!q) return true
    if (row.model.toLowerCase().includes(q)) return true
    return row.aliases.some((a) => a.toLowerCase().includes(q))
  })
})

const channels = computed<MatrixChannelColumn[]>(() => matrix.value?.channels ?? [])

const RISK_META = {
  healthy: { kind: 'ok', label: '高可用' },
  single_point: { kind: 'warn', label: '单点风险' },
  degraded: { kind: 'warn', label: '仅偏慢' },
  unavailable: { kind: 'err', label: '不可用' },
} as const

const CELL_LABEL = {
  healthy: '正常',
  degraded: '响应偏慢',
  half_open: '试探中',
  open: '熔断中',
  disabled: '已停用',
} as const

async function resetChannel(ch: MatrixChannelColumn) {
  resettingId.value = ch.id
  try {
    await api('POST', `/channels/${ch.id}/reset-breaker`)
    toast.success(`渠道「${ch.name}」已恢复健康`)
    await Promise.all([load(), refreshHealth()])
  } finally {
    resettingId.value = null
  }
}

function cellTooltip(row: MatrixModelRow, ch: MatrixChannelColumn): string {
  const cell = row.cells[String(ch.id)]
  if (!cell) return ''
  const parts = [`渠道：${ch.name}`, `上游模型：${cell.upstreamModel}`, `状态：${CELL_LABEL[cell.status]}`]
  if (cell.p90TtftMs != null) parts.push(`P90 首字耗时：${cell.p90TtftMs} ms`)
  if (cell.reason) parts.push(`说明：${cell.reason}`)
  return parts.join(' · ')
}
</script>

<template>
  <div class="matrix-page">
    <Teleport to="#page-actions" defer>
      <el-button :loading="loading" @click="load"><PhArrowClockwise :size="15" />刷新矩阵</el-button>
    </Teleport>

    <!-- 顶部四格容灾概览 -->
    <div v-if="matrix" class="kpi-grid">
      <div class="panel kpi-card">
        <span class="kpi-label">对外模型总计</span>
        <div class="kpi-value num">{{ matrix.summary.totalModels }}</div>
        <span class="kpi-sub num">高可用 {{ matrix.summary.healthyModels }} · 启用渠道 {{ matrix.summary.enabledChannels }}/{{ matrix.summary.totalChannels }}</span>
      </div>
      <div class="panel kpi-card" :class="{ 'is-warn': matrix.summary.singlePointModels > 0 }">
        <span class="kpi-label">单点风险模型</span>
        <div class="kpi-value num">{{ matrix.summary.singlePointModels }}</div>
        <span class="kpi-sub">仅 1 条健康渠道且未配置降级链</span>
      </div>
      <div class="panel kpi-card" :class="{ 'is-warn': matrix.summary.degradedModels > 0 || matrix.summary.slowDegradedChannels > 0 }">
        <span class="kpi-label">慢响应 / 仅偏慢</span>
        <div class="kpi-value num">{{ matrix.summary.degradedModels }}</div>
        <span class="kpi-sub num">当前软降权渠道 {{ matrix.summary.slowDegradedChannels }} 个</span>
      </div>
      <div class="panel kpi-card" :class="{ 'is-err': matrix.summary.unavailableModels > 0 || matrix.summary.openBreakerChannels > 0 }">
        <span class="kpi-label">不可用模型</span>
        <div class="kpi-value num">{{ matrix.summary.unavailableModels }}</div>
        <span class="kpi-sub num">熔断中渠道 {{ matrix.summary.openBreakerChannels }} 个</span>
      </div>
    </div>

    <section class="panel">
      <div class="panel-toolbar">
        <div class="toolbar-title">
          <h2>模型 × 渠道实时覆盖矩阵</h2>
          <span class="toolbar-count num">显示 {{ filteredRows.length }} / {{ matrix?.rows.length ?? 0 }} 个模型</span>
        </div>
        <div class="toolbar-filters">
          <div class="risk-pills" role="tablist" aria-label="按容灾风险筛选">
            <button type="button" class="pill-btn" :class="{ active: riskFilter === 'all' }" @click="riskFilter = 'all'">全部</button>
            <button type="button" class="pill-btn" :class="{ active: riskFilter === 'unavailable' }" @click="riskFilter = 'unavailable'">不可用</button>
            <button type="button" class="pill-btn" :class="{ active: riskFilter === 'degraded' }" @click="riskFilter = 'degraded'">仅偏慢</button>
            <button type="button" class="pill-btn" :class="{ active: riskFilter === 'single_point' }" @click="riskFilter = 'single_point'">单点风险</button>
            <button type="button" class="pill-btn" :class="{ active: riskFilter === 'healthy' }" @click="riskFilter = 'healthy'">高可用</button>
          </div>
          <el-input v-model="search" clearable placeholder="搜索模型名或别名…" style="width: 220px">
            <template #prefix><PhMagnifyingGlass :size="14" /></template>
          </el-input>
        </div>
      </div>

      <TableSkeleton v-if="loading && !matrix" :cols="5" :rows="5" />
      <EmptyState
        v-else-if="!filteredRows.length"
        title="没有匹配的模型记录"
        description="调整上方风险筛选或搜索条件，或先在模型与渠道页完成配置。"
      />

      <div v-else class="matrix-scroll">
        <table class="matrix-table">
          <thead>
            <tr>
              <th class="sticky-col model-col">对外模型与风险</th>
              <th v-for="ch in channels" :key="ch.id" class="ch-col">
                <div class="ch-head">
                  <div class="ch-title-row">
                    <span class="ch-name" :class="{ off: !ch.enabled }" :title="ch.name">{{ ch.name }}</span>
                    <span class="proto-tag" :style="protocolBadgeStyle(ch.protocol)">{{ getProtocolBadgeLabel(ch.protocol) }}</span>
                  </div>
                  <div class="ch-meta-row num">
                    <span>P{{ ch.priority }} · W{{ ch.weight }}</span>
                    <span v-if="!ch.enabled" class="ch-dot off">已停用</span>
                    <span v-else-if="ch.state === 'OPEN'" class="ch-dot err"><PhXCircle :size="12" />熔断</span>
                    <span v-else-if="ch.degraded" class="ch-dot warn"><PhWarning :size="12" />{{ ch.p90TtftMs }}ms</span>
                    <span v-else class="ch-dot ok"><PhCheckCircle :size="12" />正常</span>
                    <button
                      v-if="ch.enabled && (ch.state !== 'CLOSED' || ch.degraded)"
                      type="button"
                      class="mini-reset"
                      :disabled="resettingId === ch.id"
                      @click="resetChannel(ch)"
                    >{{ resettingId === ch.id ? '恢复中' : '恢复' }}</button>
                  </div>
                </div>
              </th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in filteredRows" :key="row.model">
              <td class="sticky-col model-col">
                <div class="model-cell">
                  <div class="model-top">
                    <span class="model-name mono">{{ row.model }}</span>
                    <StatusBadge :kind="RISK_META[row.riskLevel].kind" :label="RISK_META[row.riskLevel].label" />
                  </div>
                  <div class="model-sub">
                    <span class="num">健康 {{ row.healthyChannelCount }} / {{ row.totalChannelCount }}</span>
                    <span v-if="!row.priced" class="unpriced-tag">未定价</span>
                    <span
                      v-if="hasActiveFallbackPolicy(row.fallbackPolicy)"
                      class="fb-tag mono"
                      :title="`自定义降级路径：${row.fallbackPolicy!.steps.map((s) => s.model).join(' → ')}`"
                    >
                      自定义 {{ row.fallbackPolicy!.steps.length }} 步
                    </span>
                    <span v-else-if="row.fallbackModels.length" class="fb-tag mono" :title="`降级链：${row.fallbackModels.join(' → ')}`">
                      → {{ row.fallbackModels.join(' → ') }}
                    </span>
                  </div>
                </div>
              </td>
              <td v-for="ch in channels" :key="ch.id" class="cell-td">
                <el-tooltip
                  v-if="row.cells[String(ch.id)]"
                  :content="cellTooltip(row, ch)"
                  placement="top"
                >
                  <div class="cell-pill" :class="`st-${row.cells[String(ch.id)].status}`">
                    <span class="cell-up mono">{{ row.cells[String(ch.id)].upstreamModel }}</span>
                    <span class="cell-state num">
                      {{ CELL_LABEL[row.cells[String(ch.id)].status] }}
                      <template v-if="row.cells[String(ch.id)].p90TtftMs != null"> · {{ row.cells[String(ch.id)].p90TtftMs }}ms</template>
                    </span>
                  </div>
                </el-tooltip>
                <span v-else class="cell-empty">—</span>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>
  </div>
</template>

<style scoped>
.matrix-page {
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.kpi-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 14px;
}
.kpi-card {
  padding: 16px 18px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.kpi-card.is-warn {
  border-color: var(--warn-border);
  background: color-mix(in srgb, var(--warn-bg) 35%, var(--surface-card));
}
.kpi-card.is-err {
  border-color: var(--err-border);
  background: color-mix(in srgb, var(--err-bg) 35%, var(--surface-card));
}
.kpi-label {
  font-size: 12px;
  color: var(--text-tertiary);
}
.kpi-value {
  font-size: 28px;
  font-weight: 500;
  line-height: 1.2;
  color: var(--text-primary);
}
.kpi-sub {
  font-size: 12px;
  color: var(--text-secondary);
}
.toolbar-filters {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.risk-pills {
  display: inline-flex;
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
  border-radius: var(--r-md);
  padding: 2px;
  gap: 2px;
}
.pill-btn {
  border: none;
  background: transparent;
  color: var(--text-secondary);
  font-size: 12px;
  padding: 5px 10px;
  border-radius: var(--r-sm);
  cursor: pointer;
  transition: background 120ms ease, color 120ms ease;
}
.pill-btn.active {
  background: var(--surface-card);
  color: var(--text-primary);
  font-weight: 500;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.06);
}
.matrix-scroll {
  overflow-x: auto;
  border-top: 1px solid var(--border-subtle);
}
.matrix-table {
  width: 100%;
  border-collapse: separate;
  border-spacing: 0;
  font-size: 13px;
}
.matrix-table th,
.matrix-table td {
  border-bottom: 1px solid var(--border-subtle);
  border-right: 1px solid var(--border-subtle);
  padding: 10px 12px;
  vertical-align: middle;
}
.matrix-table th:last-child,
.matrix-table td:last-child {
  border-right: none;
}
.matrix-table thead th {
  background: var(--surface-card-nested);
  font-weight: 500;
  text-align: left;
  white-space: nowrap;
}
.sticky-col {
  position: sticky;
  left: 0;
  z-index: 2;
  background: var(--surface-card);
  min-width: 260px;
  max-width: 320px;
}
.matrix-table thead .sticky-col {
  background: var(--surface-card-nested);
  z-index: 3;
}
.ch-col {
  min-width: 176px;
}
.ch-head {
  display: flex;
  flex-direction: column;
  gap: 5px;
}
.ch-title-row {
  display: flex;
  align-items: center;
  gap: 6px;
}
.ch-name {
  font-weight: 600;
  color: var(--text-primary);
  max-width: 120px;
  overflow: hidden;
  text-overflow: ellipsis;
}
.ch-name.off {
  opacity: 0.5;
  text-decoration: line-through;
}
.proto-tag {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 999px;
  border: 1px solid var(--border-default);
  color: var(--text-secondary);
}
.ch-meta-row {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11px;
  color: var(--text-tertiary);
}
.ch-dot {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  font-weight: 500;
}
.ch-dot.ok { color: var(--ok-text); }
.ch-dot.warn { color: var(--warn-text); }
.ch-dot.err { color: var(--err-text); }
.ch-dot.off { color: var(--text-tertiary); }
.mini-reset {
  margin-left: auto;
  border: 1px solid var(--border-default);
  background: var(--surface-card);
  color: var(--text-primary);
  border-radius: var(--r-xs);
  font-size: 11px;
  padding: 1px 6px;
  cursor: pointer;
}
.mini-reset:hover {
  border-color: var(--accent);
  color: var(--accent);
}
.model-cell {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.model-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.model-name {
  font-weight: 600;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
}
.model-sub {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  font-size: 11px;
  color: var(--text-tertiary);
}
.unpriced-tag {
  color: var(--warn-text);
  background: var(--warn-bg);
  border: 1px solid var(--warn-border);
  padding: 0 5px;
  border-radius: var(--r-xs);
}
.fb-tag {
  color: var(--accent);
  max-width: 180px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.cell-td {
  text-align: center;
}
.cell-empty {
  color: var(--text-tertiary);
  opacity: 0.45;
}
.cell-pill {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 2px;
  padding: 6px 8px;
  border-radius: var(--r-md);
  border: 1px solid;
  text-align: left;
}
.cell-pill.st-healthy {
  background: var(--ok-bg);
  border-color: var(--ok-border);
  color: var(--ok-text);
}
.cell-pill.st-degraded,
.cell-pill.st-half_open {
  background: var(--warn-bg);
  border-color: var(--warn-border);
  color: var(--warn-text);
}
.cell-pill.st-open {
  background: var(--err-bg);
  border-color: var(--err-border);
  color: var(--err-text);
}
.cell-pill.st-disabled {
  background: var(--surface-card-nested);
  border-color: var(--border-subtle);
  color: var(--text-tertiary);
  opacity: 0.7;
}
.cell-up {
  font-size: 12px;
  font-weight: 500;
  max-width: 160px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.cell-state {
  font-size: 11px;
  opacity: 0.85;
}
@media (max-width: 960px) {
  .kpi-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
</style>
