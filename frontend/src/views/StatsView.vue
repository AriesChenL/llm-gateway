<script setup lang="ts">
import { computed, onMounted, ref, shallowRef, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { PhArrowClockwise, PhPulse, PhWarning, PhDatabase, PhCoins, PhCaretRight, PhInfo, PhKey, PhStack, PhUsers, PhTerminalWindow } from '@phosphor-icons/vue'
import { api, fmtInt } from '../api'
import {
  CACHE_HIT_RATE_BASELINE,
  calcCacheHitRate,
  calcTotalInputTokens,
  fmtClock,
  fmtMs,
  fmtPercent,
} from '../utils/format'
import { useLookups } from '../lookups'
import { useClientSort } from '../composables/useClientSort'
import { useClientPagination } from '../composables/useClientPagination'
import { useResizableColumns } from '../composables/useResizableColumns'
import ChartPanel, { type Series } from '../components/ChartPanel.vue'
import StatusBadge from '../components/StatusBadge.vue'
import Money from '../components/Money.vue'
import { useLoad } from '../composables/useLoad'
import LoadError from '../components/LoadError.vue'
import TableSkeleton from '../components/TableSkeleton.vue'
import EmptyState from '../components/EmptyState.vue'
import AppPagination from '../components/AppPagination.vue'
import SegmentedControl from '../components/SegmentedControl.vue'

interface Point {
  bucket: string; group: string | null; requests: number; errors: number
  inputTokens: number; outputTokens: number; cacheReadTokens: number; cacheWriteTokens: number
  cost: number; p50DurationMs: number | null; p95DurationMs: number | null; avgTtftMs: number | null
}
interface Breakdown { group: string; requests: number; errors: number; cost: number; cacheHitRate: number | null }
interface ChannelModelRow {
  channelId: number | null; model: string; requests: number; errors: number; avgTtftMs: number | null
  p95DurationMs: number; inputTokens: number; outputTokens: number; cacheReadTokens: number
  cacheWriteTokens: number; cacheHitRate: number | null; cost: number
}
interface Totals { requests: number; errors: number; inputTokens: number; outputTokens: number; cacheReadTokens: number; cacheWriteTokens: number; cost: number }

const RANGES = [
  { key: '24h', label: '近 24 小时', hours: 24, bucket: 'hour' as const },
  { key: '7d', label: '近 7 天', hours: 168, bucket: 'day' as const },
  { key: '30d', label: '近 30 天', hours: 720, bucket: 'day' as const },
]
const RANGE_OPTIONS = RANGES.map((r) => ({ value: r.key, label: r.label }))
const TOP_MODELS = 5
const ZONE = Intl.DateTimeFormat().resolvedOptions().timeZone

const router = useRouter()
const route = useRoute()
const { ensure, userName, channelName, keyLabel } = useLookups()
const rangeKey = ref(RANGES.find((r) => r.key === route.query.range)?.key ?? '24h')
const selectedRange = computed(() => RANGES.find((r) => r.key === rangeKey.value)!)
/** 当前显示的数据属于哪个范围；切换后等新数据到了才一起变，标签和数字不会对不上。 */
const range = shallowRef(selectedRange.value)
const updatedAt = ref<Date | null>(null)
const byModel = ref<Point[]>([])
const overall = ref<Point[]>([])
const summary = ref<{ current: Totals; previous: Totals } | null>(null)
const topKeys = ref<Breakdown[]>([])
const topModels = ref<Breakdown[]>([])
const topUsers = ref<Breakdown[]>([])
const topClients = ref<Breakdown[]>([])
const table = ref<ChannelModelRow[]>([])
const { sorted, onSortChange } = useClientSort(table, {
  channel: (r) => channelName(r.channelId ?? 0), model: (r) => r.model, requests: (r) => r.requests,
  ttft: (r) => r.avgTtftMs, p95: (r) => r.p95DurationMs,
  cost: (r) => Number(r.cost), cacheHit: (r) => r.cacheHitRate,
})
const { page, pageSize, total: tableTotal, pagedRows: pagedTable, resetPage, pageSizes } = useClientPagination(sorted)
const { colWidth, headerCellClass, onHeaderMouseMove, onHeaderMouseDown, onHeaderDragend, onHeaderDblClick } = useResizableColumns('stats-detail')
watch(rangeKey, (key) => {
  resetPage()
  router.replace({ query: key === '24h' ? {} : { range: key } })
  load()
})

const { loading, loadError, load } = useLoad(async () => {
  const next = selectedRange.value
  const { hours, bucket } = next
  const q = `hours=${hours}&bucket=${bucket}&zone=${encodeURIComponent(ZONE)}`
  const [m, o, s, k, md, u, c, t] = await Promise.all([
    api<Point[]>('GET', `/stats/series?${q}&groupBy=model`),
    api<Point[]>('GET', `/stats/series?${q}&groupBy=none`),
    api<{ current: Totals; previous: Totals }>('GET', `/stats/summary?hours=${hours}`),
    api<Breakdown[]>('GET', `/stats/breakdown?hours=${hours}&groupBy=apiKey&limit=5`),
    api<Breakdown[]>('GET', `/stats/breakdown?hours=${hours}&groupBy=model&limit=5`),
    api<Breakdown[]>('GET', `/stats/breakdown?hours=${hours}&groupBy=user&limit=5`),
    api<Breakdown[]>('GET', `/stats/breakdown?hours=${hours}&groupBy=client&limit=5`),
    api<ChannelModelRow[]>('GET', `/stats?hours=${hours}`),
    ensure(),
  ])
  return () => {
    range.value = next
    byModel.value = m
    overall.value = o
    summary.value = s
    topKeys.value = k
    topModels.value = md
    topUsers.value = u
    topClients.value = c
    table.value = t
    updatedAt.value = new Date()
  }
}, () => summary.value != null)
onMounted(load)

// ---------- 时间桶：补齐没有数据的桶，横轴连续 ----------

const pad = (n: number) => String(n).padStart(2, '0')
const bucketKey = (d: Date) =>
  `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`

const buckets = computed(() => {
  const { hours, bucket } = range.value
  const now = new Date()
  const end = bucket === 'hour'
    ? new Date(now.getFullYear(), now.getMonth(), now.getDate(), now.getHours())
    : new Date(now.getFullYear(), now.getMonth(), now.getDate())
  const keys: string[] = []
  const count = bucket === 'hour' ? hours : Math.ceil(hours / 24)
  for (let i = count - 1; i >= 0; i--) {
    const d = new Date(end)
    if (bucket === 'hour') d.setHours(d.getHours() - i)
    else d.setDate(d.getDate() - i)
    keys.push(bucketKey(d))
  }
  return keys
})

const labels = computed(() => buckets.value.map((k) =>
  range.value.bucket === 'hour' ? `${k.slice(11, 13)}:00` : k.slice(5, 10)))

function bucketRange(index: number) {
  const k = buckets.value[index]
  const from = new Date(+k.slice(0, 4), +k.slice(5, 7) - 1, +k.slice(8, 10), +k.slice(11, 13))
  const to = new Date(from)
  if (range.value.bucket === 'hour') to.setHours(to.getHours() + 1)
  else to.setDate(to.getDate() + 1)
  return { from: from.toISOString(), to: to.toISOString() }
}

const overallByBucket = computed(() => new Map(overall.value.map((p) => [p.bucket, p])))

// ---------- 汇总数字与环比 ----------

const kpi = computed(() => {
  const cur = summary.value?.current
  const prev = summary.value?.previous
  if (!cur) return null
  const allInput = calcTotalInputTokens(cur.inputTokens, cur.cacheReadTokens, cur.cacheWriteTokens)
  const costDelta = prev && Number(prev.cost) > 0 ? (Number(cur.cost) - Number(prev.cost)) / Number(prev.cost) : null
  return {
    requests: cur.requests,
    tokens: allInput + cur.outputTokens,
    requestsDelta: prev && prev.requests ? (cur.requests - prev.requests) / prev.requests : null,
    errors: cur.errors,
    errorRate: cur.requests ? cur.errors / cur.requests : 0,
    cacheHitRate: calcCacheHitRate(cur.cacheReadTokens, allInput),
    cost: Number(cur.cost),
    costDelta,
  }
})

// ---------- 图表 ----------

const modelOrder = computed(() => {
  const totalsByModel = new Map<string, number>()
  byModel.value.forEach((p) => totalsByModel.set(p.group ?? '-', (totalsByModel.get(p.group ?? '-') ?? 0) + p.requests))
  return [...totalsByModel.entries()].sort((a, b) => b[1] - a[1]).map(([m]) => m)
})

const requestSeries = computed<Series[]>(() => {
  const shown = modelOrder.value.slice(0, TOP_MODELS)
  const names = modelOrder.value.length > TOP_MODELS ? [...shown, '其他'] : shown
  return names.map((name) => ({
    name, type: 'bar', stack: 'requests',
    data: buckets.value.map((b) => byModel.value
      .filter((p) => p.bucket === b && (name === '其他' ? !shown.includes(p.group ?? '-') : p.group === name))
      .reduce((s, p) => s + p.requests, 0)),
  }))
})

const costSeries = computed<Series[]>(() => [{
  name: '费用', type: 'line', data: buckets.value.map((b) => Number(overallByBucket.value.get(b)?.cost ?? 0)),
}])

const latencySeries = computed<Series[]>(() => [
  { name: 'P50', type: 'line', data: buckets.value.map((b) => round(overallByBucket.value.get(b)?.p50DurationMs)) },
  { name: 'P95', type: 'line', hollow: true, data: buckets.value.map((b) => round(overallByBucket.value.get(b)?.p95DurationMs)) },
])

const cacheSeries = computed<Series[]>(() => [{
  name: '缓存命中率', type: 'line',
  data: buckets.value.map((b) => {
    const p = overallByBucket.value.get(b)
    if (!p) return null
    const rate = calcCacheHitRate(p.cacheReadTokens, calcTotalInputTokens(p.inputTokens, p.cacheReadTokens, p.cacheWriteTokens))
    return rate == null ? null : Math.round(rate * 1000) / 10
  }),
}])

const round = (v: number | null | undefined) => (v == null ? null : Math.round(v))
const usdAxis = (v: number) => (v === 0 ? '$0' : '$' + Number(v.toPrecision(3)))
const ms = (v: number) => fmtMs(v)
const percent = (v: number) => `${v}%`
const empty = computed(() => !loading.value && overall.value.length === 0)

// ---------- 下钻到 Trace ----------

function openLogs(query: Record<string, string>) {
  router.push({ path: '/logs', query })
}

const drillRequests = (model: string | null, index: number) =>
  openLogs({ ...bucketRange(index), ...(!model || model === '其他' ? {} : { model }) })
const drillBucket = (_: string | null, index: number) => openLogs(bucketRange(index))
const since = () => new Date(Date.now() - range.value.hours * 3600_000).toISOString()

const rankings = computed(() => [
  { title: 'Top Key', icon: PhKey, rows: topKeys.value, label: (g: string) => keyLabel(+g), mono: false, query: (g: string) => ({ apiKeyId: g }) },
  { title: 'Top 模型', icon: PhStack, rows: topModels.value, label: (g: string) => g, mono: true, query: (g: string) => ({ model: g }) },
  { title: 'Top 用户', icon: PhUsers, rows: topUsers.value, label: (g: string) => userName(+g), mono: false, query: (g: string) => ({ userId: g }) },
  { title: 'Top 客户端 / 工具', icon: PhTerminalWindow, rows: topClients.value, label: (g: string) => g, mono: false, query: (g: string) => ({ clientApp: g }) },
])

const sumCost = (rows: Breakdown[]) => rows.reduce((s, r) => s + Number(r.cost), 0)
const sharePct = (cost: number, rows: Breakdown[]) => {
  const total = sumCost(rows)
  if (!total) return 0
  return Math.round((Number(cost) / total) * 100)
}

function openRow(row: ChannelModelRow) {
  openLogs({ ...(row.channelId == null ? {} : { channelId: String(row.channelId) }), model: row.model, from: since() })
}
</script>

<template>
  <div class="stats" :class="{ stale: loading && summary }">
    <Teleport to="#page-actions" defer>
      <SegmentedControl v-model="rangeKey" :options="RANGE_OPTIONS" aria-label="统计时间范围" />
      <el-button :loading="loading" @click="load()"><PhArrowClockwise v-if="!loading" :size="15" />刷新</el-button>
    </Teleport>

    <div class="subbar">
      <span><PhInfo :size="14" />点击图表或排行，可以查看对应的请求 Trace</span>
      <span v-if="updatedAt" class="num">数据更新于 {{ fmtClock(updatedAt) }}</span>
    </div>

    <section v-if="loadError" class="panel">
      <LoadError what="统计数据" :message="loadError" :loading="loading" @retry="load()" />
    </section>
    <template v-else>
    <!-- KPI 4 卡行：彩色圆角图标徽章 + 32px / 400 轻盈大数字 -->
    <div class="kpis">
      <div class="kpi surface-card">
        <div class="kpi-head">
          <span class="kpi-title">请求数</span>
          <span class="kpi-icon tone-purple" aria-hidden="true"><PhPulse :size="18" /></span>
        </div>
        <div class="kpi-body">
          <span class="kpi-hero">{{ kpi ? fmtInt(kpi.requests) : '-' }}</span>
          <span
            v-if="kpi && kpi.requestsDelta != null"
            class="kpi-delta num"
            :class="kpi.requestsDelta >= 0 ? 'is-up' : 'is-down'"
            :title="`对比上一个${range.label.slice(1)}`"
          >
            {{ kpi.requestsDelta >= 0 ? '+' : '' }}{{ (kpi.requestsDelta * 100).toFixed(1) }}%
          </span>
        </div>
        <div class="kpi-foot num">{{ range.label }} · {{ kpi ? fmtInt(kpi.tokens) : '-' }} Token</div>
      </div>

      <div class="kpi surface-card">
        <div class="kpi-head">
          <span class="kpi-title">错误率</span>
          <span class="kpi-icon tone-red" aria-hidden="true"><PhWarning :size="18" /></span>
        </div>
        <div class="kpi-body">
          <span class="kpi-hero" :class="{ bad: kpi && kpi.errorRate > 0.05 }">{{ kpi ? fmtPercent(kpi.errorRate) : '-' }}</span>
          <StatusBadge v-if="kpi && kpi.errors" kind="err" :label="`${fmtInt(kpi.errors)} 次失败`" />
          <StatusBadge v-else-if="kpi" kind="ok" label="没有失败" />
        </div>
        <div class="kpi-foot">没有成功的请求占比</div>
      </div>

      <div class="kpi surface-card">
        <div class="kpi-head">
          <span class="kpi-title">缓存命中率</span>
          <span class="kpi-icon tone-green" aria-hidden="true"><PhDatabase :size="18" /></span>
        </div>
        <div class="kpi-body">
          <span class="kpi-hero">{{ kpi ? fmtPercent(kpi.cacheHitRate) : '-' }}</span>
          <StatusBadge
            v-if="kpi && kpi.cacheHitRate != null"
            :kind="kpi.cacheHitRate >= CACHE_HIT_RATE_BASELINE ? 'ok' : 'warn'"
            :label="kpi.cacheHitRate >= CACHE_HIT_RATE_BASELINE ? '高效' : '偏低'"
          />
        </div>
        <div class="kpi-foot">缓存读 / 全部输入</div>
      </div>

      <div class="kpi surface-card">
        <div class="kpi-head">
          <span class="kpi-title">费用</span>
          <span class="kpi-icon tone-amber" aria-hidden="true"><PhCoins :size="18" /></span>
        </div>
        <div class="kpi-body">
          <span class="kpi-hero kpi-money">
            <Money v-if="kpi" :value="kpi.cost" />
            <template v-else>-</template>
          </span>
          <span
            v-if="kpi && kpi.costDelta != null"
            class="kpi-delta num"
            :class="kpi.costDelta <= 0 ? 'is-up' : 'is-down'"
            :title="`对比上一个${range.label.slice(1)}`"
          >
            {{ kpi.costDelta >= 0 ? '+' : '' }}{{ (kpi.costDelta * 100).toFixed(1) }}%
          </span>
        </div>
        <div class="kpi-foot">已乘渠道倍率 · 美元计费</div>
      </div>
    </div>

    <div class="charts">
      <ChartPanel title="请求量" hint="按模型堆叠" :categories="labels" :series="requestSeries" :empty="empty" :loading="loading"
        @select="drillRequests" />
      <ChartPanel title="费用趋势" hint="美元" :categories="labels" :series="costSeries" area
        :value-format="usdAxis" :empty="empty" :loading="loading" @select="drillBucket" />
      <ChartPanel title="总耗时" hint="P50 / P95" :categories="labels" :series="latencySeries" :value-format="ms"
        :empty="empty" :loading="loading" @select="drillBucket" />
      <ChartPanel title="缓存命中率" :hint="`缓存读 / 全部输入 · ${CACHE_HIT_RATE_BASELINE * 100}% 基线`" :categories="labels"
        :series="cacheSeries" area :baseline="CACHE_HIT_RATE_BASELINE * 100" :value-format="percent" :empty="empty" :loading="loading" @select="drillBucket" />
    </div>

    <!-- Top 榜单：Business Insights 嵌套柔灰圆角行 -->
    <div class="rankings">
      <section v-for="r in rankings" :key="r.title" class="ranking surface-card">
        <header class="ranking-head">
          <h3 class="section-title">{{ r.title }}</h3>
          <span class="hint">按费用排序</span>
        </header>
        <p v-if="!r.rows.length" class="none">这段时间没有请求</p>
        <div v-else class="rank-list">
          <button
            v-for="(row, i) in r.rows"
            :key="row.group"
            type="button"
            class="rank-row"
            @click="openLogs({ ...r.query(row.group), from: since() })"
          >
            <span class="rank-badge num" :class="`rank-${i + 1}`">{{ i + 1 }}</span>
            <span class="rank-info">
              <span class="rank-name" :class="{ mono: r.mono }">{{ r.label(row.group) }}</span>
              <span class="rank-sub num">{{ fmtInt(row.requests) }} 次请求 · 占比 {{ sharePct(row.cost, r.rows) }}%</span>
            </span>
            <span class="rank-right">
              <span class="rank-cost"><Money :value="row.cost" /></span>
              <PhCaretRight class="chev" :size="14" />
            </span>
          </button>
        </div>
      </section>
    </div>

    <section class="panel">
      <div class="panel-toolbar">
        <div class="toolbar-title">
          <h3>渠道 × 模型明细</h3>
          <span v-if="table.length" class="toolbar-count num">共 {{ table.length }} 组组合</span>
        </div>
        <span class="toolbar-hint">点击一行查看对应的 Trace</span>
      </div>
      <TableSkeleton v-if="loading && !table.length" :cols="8" :rows="4" />
      <EmptyState v-else-if="!table.length" title="这段时间还没有请求" description="调用一次网关后，这里会按渠道和模型汇总请求量、耗时、缓存和费用。" />
      <el-table v-else :data="pagedTable" border :fit="true" class="clickable"
        :header-cell-class-name="headerCellClass" @mousemove="onHeaderMouseMove" @mousedown.capture="onHeaderMouseDown"
        @sort-change="onSortChange" @header-dragend="onHeaderDragend" @dblclick="onHeaderDblClick" @row-click="openRow">
        <el-table-column column-key="channel" prop="channel" sortable="custom" label="渠道" :width="colWidth('channel')" min-width="150" show-overflow-tooltip>
          <template #default="{ row }"><button type="button" class="row-link primary-cell cell-ellipsis">{{ row.channelId == null ? '没有选到渠道' : channelName(row.channelId) }}</button></template>
        </el-table-column>
        <el-table-column column-key="model" prop="model" sortable="custom" label="模型" :width="colWidth('model')" min-width="170" show-overflow-tooltip>
          <template #default="{ row }"><span class="mono mono-cell cell-ellipsis">{{ row.model }}</span></template>
        </el-table-column>
        <el-table-column column-key="requests" prop="requests" sortable="custom" label="请求 / 错误" :width="colWidth('requests')" min-width="108" align="right" header-align="right">
          <template #default="{ row }">
            <span class="num nowrap">{{ fmtInt(row.requests) }} / <span :class="row.errors ? 'bad' : 'muted'">{{ row.errors }}</span></span>
          </template>
        </el-table-column>
        <el-table-column column-key="ttft" prop="ttft" sortable="custom" label="平均首字" :width="colWidth('ttft')" min-width="98" align="right" header-align="right">
          <template #default="{ row }"><span class="num nowrap">{{ fmtMs(row.avgTtftMs) }}</span></template>
        </el-table-column>
        <el-table-column column-key="p95" prop="p95" sortable="custom" label="P95 耗时" :width="colWidth('p95')" min-width="100" align="right" header-align="right">
          <template #default="{ row }"><span class="num nowrap">{{ fmtMs(row.p95DurationMs) }}</span></template>
        </el-table-column>
        <el-table-column column-key="ioTokens" label="输入 / 输出" :width="colWidth('ioTokens')" min-width="126" align="right" header-align="right">
          <template #default="{ row }"><div class="num-col num"><span>{{ fmtInt(row.inputTokens) }}</span><small>输出 {{ fmtInt(row.outputTokens) }}</small></div></template>
        </el-table-column>
        <el-table-column column-key="cacheTokens" label="缓存读 / 写" :width="colWidth('cacheTokens')" min-width="126" align="right" header-align="right">
          <template #default="{ row }"><div class="num-col num"><span>{{ fmtInt(row.cacheReadTokens) }}</span><small>写 {{ fmtInt(row.cacheWriteTokens) }}</small></div></template>
        </el-table-column>
        <el-table-column column-key="cacheHit" prop="cacheHit" sortable="custom" label="缓存命中率" :width="colWidth('cacheHit')" min-width="134" align="right" header-align="right">
          <template #default="{ row }">
            <div class="hit">
              <span class="num">{{ fmtPercent(row.cacheHitRate) }}</span>
              <span v-if="row.cacheHitRate != null" class="mini-bar"><i :style="{ width: Number(row.cacheHitRate) * 100 + '%' }" /></span>
            </div>
          </template>
        </el-table-column>
        <el-table-column column-key="cost" prop="cost" sortable="custom" label="费用" :width="colWidth('cost')" min-width="124" align="right" header-align="right">
          <template #default="{ row }"><Money :value="row.cost" /></template>
        </el-table-column>
      </el-table>
      <AppPagination
        v-model:page="page"
        v-model:page-size="pageSize"
        :page-sizes="pageSizes"
        :total="tableTotal"
        :loading="loading"
      />
    </section>
    </template>
  </div>
</template>

<style scoped>
/* 切换时间范围时，旧数据变淡，表示正在换成新数据 */
.stats > * {
  transition: opacity 0.15s;
}

.stats.stale > *:not(.subbar) {
  opacity: 0.5;
}

.subbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  margin: -4px 0 14px;
  font-size: 12px;
  font-weight: 400;
  color: var(--text-tertiary);
}
.subbar span {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

/* KPI 4 卡行 */
.kpis {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 16px;
  margin-bottom: 16px;
}

.kpi {
  padding: 18px 20px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.kpi-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
}

.kpi-title {
  font-size: 14px;
  font-weight: 500;
  line-height: 20px;
  color: var(--text-secondary);
}

.kpi-icon {
  width: 36px;
  height: 36px;
  border-radius: 10px;
  display: grid;
  place-items: center;
  flex: none;
}

.kpi-icon.tone-purple {
  background: var(--tone-purple-bg);
  color: var(--tone-purple-fg);
}
.kpi-icon.tone-red {
  background: var(--tone-red-bg);
  color: var(--tone-red-fg);
}
.kpi-icon.tone-green {
  background: var(--tone-green-bg);
  color: var(--tone-green-fg);
}
.kpi-icon.tone-amber {
  background: var(--tone-amber-bg);
  color: var(--tone-amber-fg);
}

.kpi-body {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.kpi-hero {
  font-family: var(--font-sans), sans-serif;
  font-variant-numeric: tabular-nums;
  font-size: 32px;
  font-weight: 400;
  line-height: 38px;
  letter-spacing: -0.03em;
  color: var(--text-primary);
}

.kpi-money :deep(.money) {
  font-family: var(--font-sans), sans-serif;
  font-variant-numeric: tabular-nums;
  font-size: 32px;
  font-weight: 400;
  line-height: 38px;
  letter-spacing: -0.03em;
}

.kpi-delta {
  font-size: 12px;
  font-weight: 500;
  line-height: 16px;
  padding: 2px 8px;
  border-radius: var(--r-sm);
}

.kpi-delta.is-up {
  color: var(--ok-text);
  background: var(--ok-bg);
}

.kpi-delta.is-down {
  color: var(--err-text);
  background: var(--err-bg);
}

.kpi-foot {
  font-size: 12px;
  font-weight: 400;
  line-height: 16px;
  color: var(--text-tertiary);
}

.bad {
  color: var(--err-text);
}

/* 图表 2×2 */
.charts {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 16px;
  margin-bottom: 16px;
}

/* Business Insights 风格榜单卡（2×2 与上方 2×2 图表区视觉对齐） */
.rankings {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 16px;
  margin-bottom: 16px;
}

.ranking {
  padding: 18px 20px 20px;
  min-width: 0;
}

.ranking-head {
  display: flex;
  justify-content: space-between;
  align-items: baseline;
  margin-bottom: 14px;
}

.ranking-head .hint,
.toolbar-hint {
  font-size: 12px;
  font-weight: 400;
  color: var(--text-tertiary);
}

.toolbar-hint {
  margin-left: auto;
}

.none {
  margin: 8px 0 0;
  color: var(--text-tertiary);
  font-size: 13px;
}

.rank-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.rank-row {
  display: flex;
  align-items: center;
  gap: 10px;
  width: 100%;
  padding: 12px 14px;
  border: 1px solid transparent;
  border-radius: var(--r-lg);
  background: var(--surface-card-nested);
  cursor: pointer;
  text-align: left;
  font-family: inherit;
  color: inherit;
  box-sizing: border-box;
  overflow: hidden;
  transition: background-color 120ms var(--ease-quick), border-color 120ms var(--ease-quick);
}

.rank-row:hover {
  background: var(--surface-recessed);
  border-color: var(--border-default);
}

.rank-badge {
  width: 36px;
  height: 36px;
  flex: none;
  flex-shrink: 0;
  border-radius: 10px;
  display: grid;
  place-items: center;
  font-size: 13px;
  font-weight: 600;
  background: var(--surface-card);
  border: 1px solid var(--border-subtle);
  color: var(--text-secondary);
  box-shadow: var(--shadow-card);
}

.rank-badge.rank-1 {
  color: var(--primary-ink);
  background: var(--primary-bg);
  border-color: var(--primary-bg);
}

.rank-info {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.rank-name {
  display: block;
  font-size: 14px;
  font-weight: 500;
  line-height: 20px;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.rank-sub {
  display: block;
  font-size: 12px;
  font-weight: 400;
  line-height: 16px;
  color: var(--text-tertiary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.rank-right {
  flex: none;
  flex-shrink: 0;
  margin-left: 8px;
  text-align: right;
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.rank-cost {
  font-size: 14px;
  font-weight: 500;
  color: var(--text-primary);
}

.rank-row .chev {
  color: var(--text-tertiary);
  transition: color 120ms var(--ease-quick), transform 120ms var(--ease-quick);
}

.rank-row:hover .chev {
  color: var(--text-primary);
  transform: translateX(2px);
}

/* 明细表格 */
.primary-cell {
  font-size: 14px;
  font-weight: 500;
  color: var(--text-primary);
}

.mono-cell {
  font-size: 13px;
  color: var(--text-primary);
}

.clickable :deep(.el-table__row) {
  cursor: pointer;
}

.nowrap {
  white-space: nowrap;
}

.hit {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  white-space: nowrap;
}

.mini-bar {
  width: 36px;
  height: 4px;
  flex: none;
  border-radius: 9999px;
  background: var(--surface-recessed-strong);
}

.mini-bar i {
  display: block;
  height: 100%;
  border-radius: 9999px;
  background: var(--ok-dot);
}

@media (max-width: 1360px) {
  .kpi-hero,
  .kpi-money :deep(.money) {
    font-size: 24px;
    line-height: 32px;
  }
}

@media (max-width: 1199px) {
  .kpis {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 1023px) {
  .charts,
  .rankings {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 639px) {
  .kpis {
    grid-template-columns: 1fr;
  }
}
</style>
