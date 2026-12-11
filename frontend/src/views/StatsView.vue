<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { PhArrowClockwise, PhPulse, PhWarning, PhDatabase, PhCoins, PhCaretRight, PhInfo, PhCheck } from '@phosphor-icons/vue'
import { api, fmtInt } from '../api'
import { useLookups } from '../lookups'
import ChartPanel, { type Series } from '../components/ChartPanel.vue'
import StatusBadge from '../components/StatusBadge.vue'
import Money from '../components/Money.vue'
import TableSkeleton from '../components/TableSkeleton.vue'
import EmptyState from '../components/EmptyState.vue'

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
/** 请求量图最多单独画几个模型，其余合并为「其他」（分类色只验证了前 6 个槽位）。 */
const TOP_MODELS = 5
/** 缓存命中率不低于这个值算「高效」，也是图上的虚线基准。 */
const GOOD_CACHE_RATE = 0.75
const ZONE = Intl.DateTimeFormat().resolvedOptions().timeZone

const router = useRouter()
const { ensure, userName, channelName, keyLabel } = useLookups()
const rangeKey = ref('24h')
const range = computed(() => RANGES.find((r) => r.key === rangeKey.value)!)
const loading = ref(true)
const updatedAt = ref<Date | null>(null)
const byModel = ref<Point[]>([])
const overall = ref<Point[]>([])
const summary = ref<{ current: Totals; previous: Totals } | null>(null)
const topKeys = ref<Breakdown[]>([])
const topModels = ref<Breakdown[]>([])
const topUsers = ref<Breakdown[]>([])
const table = ref<ChannelModelRow[]>([])

async function load() {
  loading.value = true
  const { hours, bucket } = range.value
  const q = `hours=${hours}&bucket=${bucket}&zone=${encodeURIComponent(ZONE)}`
  try {
    const [m, o, s, k, md, u, t] = await Promise.all([
      api<Point[]>('GET', `/stats/series?${q}&groupBy=model`),
      api<Point[]>('GET', `/stats/series?${q}&groupBy=none`),
      api<{ current: Totals; previous: Totals }>('GET', `/stats/summary?hours=${hours}`),
      api<Breakdown[]>('GET', `/stats/breakdown?hours=${hours}&groupBy=apiKey&limit=5`),
      api<Breakdown[]>('GET', `/stats/breakdown?hours=${hours}&groupBy=model&limit=5`),
      api<Breakdown[]>('GET', `/stats/breakdown?hours=${hours}&groupBy=user&limit=5`),
      api<ChannelModelRow[]>('GET', `/stats?hours=${hours}`),
      ensure(),
    ])
    byModel.value = m
    overall.value = o
    summary.value = s
    topKeys.value = k
    topModels.value = md
    topUsers.value = u
    table.value = t
    updatedAt.value = new Date()
  } finally {
    loading.value = false
  }
}
onMounted(load)

// ---------- 时间桶：补齐没有数据的桶，横轴连续 ----------

const pad = (n: number) => String(n).padStart(2, '0')
const bucketKey = (d: Date) =>
  `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`

/** 和后端一样按浏览器时区切桶，从最早到当前桶。 */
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
  const allInput = cur.inputTokens + cur.cacheReadTokens + cur.cacheWriteTokens
  return {
    requests: cur.requests,
    tokens: allInput + cur.outputTokens,
    requestsDelta: prev && prev.requests ? (cur.requests - prev.requests) / prev.requests : null,
    errors: cur.errors,
    errorRate: cur.requests ? cur.errors / cur.requests : 0,
    cacheHitRate: allInput ? cur.cacheReadTokens / allInput : null,
    cost: Number(cur.cost),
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
  { name: 'p50', type: 'line', data: buckets.value.map((b) => round(overallByBucket.value.get(b)?.p50DurationMs)) },
  { name: 'p95', type: 'line', hollow: true, data: buckets.value.map((b) => round(overallByBucket.value.get(b)?.p95DurationMs)) },
])

const cacheSeries = computed<Series[]>(() => [{
  name: '缓存命中率', type: 'line',
  data: buckets.value.map((b) => {
    const p = overallByBucket.value.get(b)
    const all = p ? p.inputTokens + p.cacheReadTokens + p.cacheWriteTokens : 0
    return all ? Math.round((p!.cacheReadTokens / all) * 1000) / 10 : null
  }),
}])

const round = (v: number | null | undefined) => (v == null ? null : Math.round(v))
const pct = (v: number | null, digits = 1) => (v == null ? '-' : (Number(v) * 100).toFixed(digits) + '%')
const usdAxis = (v: number) => (v === 0 ? '$0' : '$' + Number(v.toPrecision(3)))
const ms = (v: number) => `${v.toLocaleString('en-US')} ms`
const percent = (v: number) => `${v}%`
const empty = computed(() => !loading.value && overall.value.length === 0)
const fmtClock = (d: Date) => `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`

// ---------- 下钻到 Trace ----------

function openLogs(query: Record<string, string>) {
  router.push({ path: '/logs', query })
}

const drillRequests = (model: string, index: number) => openLogs({ ...bucketRange(index), ...(model === '其他' ? {} : { model }) })
const drillBucket = (_: string, index: number) => openLogs(bucketRange(index))
const since = () => new Date(Date.now() - range.value.hours * 3600_000).toISOString()

const rankings = computed(() => [
  { title: 'Top Key', rows: topKeys.value, label: (g: string) => keyLabel(+g), mono: false, query: (g: string) => ({ apiKeyId: g }) },
  { title: 'Top 模型', rows: topModels.value, label: (g: string) => g, mono: true, query: (g: string) => ({ model: g }) },
  { title: 'Top 用户', rows: topUsers.value, label: (g: string) => userName(+g), mono: false, query: (g: string) => ({ userId: g }) },
])
const maxCost = (rows: Breakdown[]) => Math.max(...rows.map((r) => Number(r.cost)), 0)

function openRow(row: ChannelModelRow) {
  openLogs({ ...(row.channelId == null ? {} : { channelId: String(row.channelId) }), model: row.model, from: since() })
}
</script>

<template>
  <div class="stats">
    <Teleport to="#page-actions" defer>
      <el-radio-group v-model="rangeKey" class="segmented" @change="load">
        <el-radio-button v-for="r in RANGES" :key="r.key" :value="r.key">{{ r.label }}</el-radio-button>
      </el-radio-group>
      <el-button :loading="loading" @click="load"><PhArrowClockwise v-if="!loading" :size="14" />刷新</el-button>
    </Teleport>

    <div class="subbar">
      <span><PhInfo :size="13" />点击图表柱状、趋势节点或下方排行行，可直接下钻对应时间段 / 维度的请求 Trace</span>
      <span v-if="updatedAt" class="num">数据更新于 {{ fmtClock(updatedAt) }}</span>
    </div>

    <div class="kpis">
      <div class="kpi glass-l1">
        <div class="kpi-head"><span>请求数</span><PhPulse :size="15" /></div>
        <div class="kpi-value">
          <span class="num">{{ kpi ? fmtInt(kpi.requests) : '-' }}</span>
          <StatusBadge v-if="kpi && kpi.requestsDelta != null" :kind="kpi.requestsDelta >= 0 ? 'info' : 'neutral'"
            :label="`${kpi.requestsDelta >= 0 ? '+' : ''}${(kpi.requestsDelta * 100).toFixed(1)}%`"
            :title="`对比上一个${range.label.slice(1)}`" />
        </div>
        <div class="kpi-foot num">{{ range.label }} · {{ kpi ? fmtInt(kpi.tokens) : '-' }} tokens</div>
      </div>
      <div class="kpi glass-l1">
        <div class="kpi-head"><span>错误率</span><PhWarning :size="15" /></div>
        <div class="kpi-value">
          <span class="num" :class="{ bad: kpi && kpi.errorRate > 0.05 }">{{ kpi ? pct(kpi.errorRate) : '-' }}</span>
          <StatusBadge v-if="kpi && kpi.errors" kind="err" :label="`${fmtInt(kpi.errors)} 次异常`" />
        </div>
        <div class="kpi-foot">非 200 状态请求占比</div>
      </div>
      <div class="kpi glass-l1">
        <div class="kpi-head"><span>缓存命中率</span><PhDatabase :size="15" /></div>
        <div class="kpi-value">
          <span class="num">{{ kpi ? pct(kpi.cacheHitRate) : '-' }}</span>
          <StatusBadge v-if="kpi && kpi.cacheHitRate != null" :kind="kpi.cacheHitRate >= GOOD_CACHE_RATE ? 'ok' : 'warn'"
            :label="kpi.cacheHitRate >= GOOD_CACHE_RATE ? '高效' : '偏低'" />
        </div>
        <div class="kpi-foot">缓存读 / 全部输入 token</div>
      </div>
      <div class="kpi glass-l1">
        <div class="kpi-head"><span>费用</span><PhCoins :size="15" /></div>
        <div class="kpi-value"><Money v-if="kpi" :value="kpi.cost" strong /><span v-else class="num">-</span></div>
        <div class="kpi-foot">已乘用户倍率 · 美元计费</div>
      </div>
    </div>

    <div class="charts">
      <ChartPanel title="请求量" hint="按模型堆叠 · 点击柱子下钻" :categories="labels" :series="requestSeries" :empty="empty"
        @select="drillRequests" />
      <ChartPanel title="费用趋势" hint="美元（USD）· 悬停查看明细" :categories="labels" :series="costSeries" area
        :value-format="usdAxis" :empty="empty" @select="drillBucket" />
      <ChartPanel title="总耗时" hint="p50 / p95（ms）" :categories="labels" :series="latencySeries" :value-format="ms"
        :empty="empty" @select="drillBucket" />
      <ChartPanel title="缓存命中率" :hint="`缓存读 / 全部输入 · ${GOOD_CACHE_RATE * 100}% 基线`" :categories="labels"
        :series="cacheSeries" area :baseline="GOOD_CACHE_RATE * 100" :value-format="percent" :empty="empty" @select="drillBucket" />
    </div>

    <div class="rankings">
      <section v-for="r in rankings" :key="r.title" class="ranking glass-l1">
        <header><h3 class="section-title">{{ r.title }}</h3><span class="hint">按费用 · 点击下钻</span></header>
        <p v-if="!r.rows.length" class="none">这段时间没有请求</p>
        <button v-for="(row, i) in r.rows" :key="row.group" type="button" class="rank-row"
          @click="openLogs({ ...r.query(row.group), from: since() })">
          <span class="idx num">{{ i + 1 }}</span>
          <span class="name" :class="{ mono: r.mono }">{{ r.label(row.group) }}</span>
          <span class="meta num">{{ fmtInt(row.requests) }} 次 · <Money :value="row.cost" /></span>
          <PhCaretRight class="chev" :size="12" />
          <span class="bar"><i :style="{ width: maxCost(r.rows) ? (Number(row.cost) / maxCost(r.rows)) * 100 + '%' : '0' }" /></span>
        </button>
      </section>
    </div>

    <section class="panel">
      <div class="table-head">
        <h3 class="section-title">渠道 × 模型明细</h3>
        <StatusBadge v-if="table.length" kind="neutral" :icon="PhCheck" :label="`共 ${table.length} 组组合`" />
        <span class="hint">点击任意行筛选该渠道与模型的请求 Trace</span>
      </div>
      <TableSkeleton v-if="loading && !table.length" :cols="8" :rows="4" />
      <EmptyState v-else-if="!table.length" title="这段时间还没有请求" description="调用一次网关后，这里会按渠道和模型汇总请求量、耗时、缓存和费用。" />
      <el-table v-else :data="table" class="clickable" @row-click="openRow">
        <el-table-column label="渠道" min-width="130">
          <template #default="{ row }">{{ row.channelId == null ? '（未路由）' : channelName(row.channelId) }}</template>
        </el-table-column>
        <el-table-column label="模型" min-width="140">
          <template #default="{ row }"><span class="mono">{{ row.model }}</span></template>
        </el-table-column>
        <el-table-column label="请求 / 错误" width="110" align="right">
          <template #default="{ row }">
            <span class="num">{{ fmtInt(row.requests) }} / <span :class="row.errors ? 'bad' : 'muted'">{{ row.errors }}</span></span>
          </template>
        </el-table-column>
        <el-table-column label="平均首字" width="96" align="right">
          <template #default="{ row }"><span class="num">{{ row.avgTtftMs == null ? '-' : row.avgTtftMs + ' ms' }}</span></template>
        </el-table-column>
        <el-table-column label="P95 耗时" width="100" align="right">
          <template #default="{ row }"><span class="num">{{ fmtInt(Math.round(row.p95DurationMs)) }} ms</span></template>
        </el-table-column>
        <el-table-column label="输入 / 输出" min-width="150" align="right">
          <template #default="{ row }"><span class="num">{{ fmtInt(row.inputTokens) }} / {{ fmtInt(row.outputTokens) }}</span></template>
        </el-table-column>
        <el-table-column label="缓存读 / 写" min-width="150" align="right">
          <template #default="{ row }"><span class="num">{{ fmtInt(row.cacheReadTokens) }} / {{ fmtInt(row.cacheWriteTokens) }}</span></template>
        </el-table-column>
        <el-table-column label="缓存命中率" width="130" align="right">
          <template #default="{ row }">
            <div class="hit">
              <span class="num">{{ pct(row.cacheHitRate) }}</span>
              <span v-if="row.cacheHitRate != null" class="mini-bar"><i :style="{ width: Number(row.cacheHitRate) * 100 + '%' }" /></span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="费用" width="120" align="right">
          <template #default="{ row }"><Money :value="row.cost" strong /></template>
        </el-table-column>
      </el-table>
    </section>
  </div>
</template>

<style scoped>
.subbar { display: flex; justify-content: space-between; align-items: center; margin: -4px 0 12px; font-size: 11.5px; color: var(--text-tertiary); }
.subbar span { display: inline-flex; align-items: center; gap: 6px; }

.kpis { display: grid; grid-template-columns: repeat(4, 1fr); gap: 12px; margin-bottom: 12px; }
.kpi { padding: 14px 16px; display: flex; flex-direction: column; gap: 8px; }
.kpi-head { display: flex; justify-content: space-between; font-size: 12px; color: var(--text-secondary); font-weight: 500; }
.kpi-head svg { color: var(--text-tertiary); }
.kpi-value { display: flex; align-items: center; gap: 8px; font-size: 26px; font-weight: 650; letter-spacing: -0.03em; line-height: 1.15; }
.kpi-value :deep(.money) { font-size: 26px; }
.kpi-foot { font-size: 11.5px; color: var(--text-tertiary); }
.bad { color: var(--err-text); }

.charts { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; margin-bottom: 12px; }

.rankings { display: grid; grid-template-columns: repeat(3, 1fr); gap: 12px; margin-bottom: 12px; }
.ranking { padding: 14px 10px 8px; }
.ranking header { display: flex; justify-content: space-between; align-items: baseline; padding: 0 6px 6px; }
.ranking .hint, .table-head .hint { font-size: 11.5px; color: var(--text-tertiary); }
.none { margin: 8px 6px; color: var(--text-tertiary); font-size: 12.5px; }
.rank-row {
  position: relative; display: grid; grid-template-columns: 16px 1fr auto 12px; gap: 4px 8px; align-items: center; width: 100%;
  padding: 8px 6px; border: 0; border-radius: var(--r-md); background: none; cursor: pointer; text-align: left;
  font: inherit; color: inherit; transition: background-color 120ms var(--ease-quick);
}
.rank-row:hover { background: var(--surface-row-hover); }
.rank-row .idx { font-size: 11px; color: var(--text-tertiary); }
.rank-row .name { font-size: 13px; font-weight: 600; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.rank-row .meta { font-size: 11.5px; color: var(--text-secondary); }
.rank-row .chev { color: var(--accent); opacity: 0; transition: opacity 120ms var(--ease-quick); }
.rank-row:hover .chev { opacity: 1; }
.rank-row .bar { grid-column: 2 / -1; height: 3px; border-radius: 9999px; background: var(--surface-recessed-strong); }
.rank-row .bar i { display: block; height: 100%; border-radius: 9999px; background: var(--accent); }

.table-head { display: flex; align-items: center; gap: 10px; padding: 14px 16px 12px; }
.table-head .hint { margin-left: auto; }
.clickable :deep(.el-table__row) { cursor: pointer; }
.hit { display: inline-flex; align-items: center; gap: 8px; }
.mini-bar { width: 40px; height: 4px; border-radius: 9999px; background: var(--surface-recessed-strong); }
.mini-bar i { display: block; height: 100%; border-radius: 9999px; background: var(--ok-solid); }

@media (max-width: 1320px) {
  .kpi-value { font-size: 22px; }
  .kpi-value :deep(.money) { font-size: 22px; }
}
</style>
