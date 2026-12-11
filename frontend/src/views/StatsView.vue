<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { api, fmtInt, fmtUsd } from '../api'
import { useLookups } from '../lookups'
import ChartPanel from '../components/ChartPanel.vue'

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

const RANGES = [
  { key: '24h', label: '近 24 小时', hours: 24, bucket: 'hour' as const },
  { key: '7d', label: '近 7 天', hours: 168, bucket: 'day' as const },
  { key: '30d', label: '近 30 天', hours: 720, bucket: 'day' as const },
]
/** 请求量图最多单独画几个模型，其余合并为「其他」（分类色只验证了前 6 个槽位）。 */
const TOP_MODELS = 5
const ZONE = Intl.DateTimeFormat().resolvedOptions().timeZone

const router = useRouter()
const { ensure, userName, channelName, keyLabel } = useLookups()
const rangeKey = ref('24h')
const range = computed(() => RANGES.find((r) => r.key === rangeKey.value)!)
const loading = ref(false)
const byModel = ref<Point[]>([])
const overall = ref<Point[]>([])
const topKeys = ref<Breakdown[]>([])
const topModels = ref<Breakdown[]>([])
const topUsers = ref<Breakdown[]>([])
const table = ref<ChannelModelRow[]>([])

async function load() {
  loading.value = true
  const { hours, bucket } = range.value
  const q = `hours=${hours}&bucket=${bucket}&zone=${encodeURIComponent(ZONE)}`
  try {
    const [m, o, k, md, u, t] = await Promise.all([
      api<Point[]>('GET', `/stats/series?${q}&groupBy=model`),
      api<Point[]>('GET', `/stats/series?${q}&groupBy=none`),
      api<Breakdown[]>('GET', `/stats/breakdown?hours=${hours}&groupBy=apiKey&limit=5`),
      api<Breakdown[]>('GET', `/stats/breakdown?hours=${hours}&groupBy=model&limit=5`),
      api<Breakdown[]>('GET', `/stats/breakdown?hours=${hours}&groupBy=user&limit=5`),
      api<ChannelModelRow[]>('GET', `/stats?hours=${hours}`),
      ensure(),
    ])
    byModel.value = m
    overall.value = o
    topKeys.value = k
    topModels.value = md
    topUsers.value = u
    table.value = t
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

// ---------- 汇总数字 ----------

const totals = computed(() => {
  const sum = (f: (p: Point) => number) => overall.value.reduce((s, p) => s + f(p), 0)
  const requests = sum((p) => p.requests)
  const cacheRead = sum((p) => p.cacheReadTokens)
  const allInput = sum((p) => p.inputTokens) + cacheRead + sum((p) => p.cacheWriteTokens)
  return {
    requests,
    errorRate: requests ? sum((p) => p.errors) / requests : 0,
    cacheHitRate: allInput ? cacheRead / allInput : null,
    cost: sum((p) => Number(p.cost)),
    tokens: allInput + sum((p) => p.outputTokens),
  }
})

// ---------- 图表 ----------

const modelOrder = computed(() => {
  const totalsByModel = new Map<string, number>()
  byModel.value.forEach((p) => totalsByModel.set(p.group ?? '-', (totalsByModel.get(p.group ?? '-') ?? 0) + p.requests))
  return [...totalsByModel.entries()].sort((a, b) => b[1] - a[1]).map(([m]) => m)
})

const requestSeries = computed(() => {
  const shown = modelOrder.value.slice(0, TOP_MODELS)
  const names = modelOrder.value.length > TOP_MODELS ? [...shown, '其他'] : shown
  return names.map((name) => ({
    name,
    type: 'bar' as const,
    stack: 'requests',
    data: buckets.value.map((b) => byModel.value
      .filter((p) => p.bucket === b && (name === '其他' ? !shown.includes(p.group ?? '-') : p.group === name))
      .reduce((s, p) => s + p.requests, 0)),
  }))
})

const costSeries = computed(() => [{
  name: '费用', type: 'line' as const,
  data: buckets.value.map((b) => Number(overallByBucket.value.get(b)?.cost ?? 0)),
}])

const latencySeries = computed(() => [
  { name: 'p50', type: 'line' as const, data: buckets.value.map((b) => round(overallByBucket.value.get(b)?.p50DurationMs)) },
  { name: 'p95', type: 'line' as const, data: buckets.value.map((b) => round(overallByBucket.value.get(b)?.p95DurationMs)) },
])

const cacheSeries = computed(() => [{
  name: '缓存命中率', type: 'line' as const,
  data: buckets.value.map((b) => {
    const p = overallByBucket.value.get(b)
    const all = p ? p.inputTokens + p.cacheReadTokens + p.cacheWriteTokens : 0
    return all ? Math.round((p!.cacheReadTokens / all) * 1000) / 10 : null
  }),
}])

const round = (v: number | null | undefined) => (v == null ? null : Math.round(v))
const pct = (v: number | null) => (v == null ? '-' : (Number(v) * 100).toFixed(1) + '%')
const usdAxis = (v: number) => (v === 0 ? '$0' : '$' + Number(v.toPrecision(3)))
const ms = (v: number) => `${v.toLocaleString('en-US')} ms`
const percent = (v: number) => `${v}%`
const empty = computed(() => overall.value.length === 0)

// ---------- 下钻到 Trace ----------

function openLogs(query: Record<string, string>) {
  router.push({ path: '/logs', query })
}

function drillRequests(model: string, index: number) {
  openLogs({ ...bucketRange(index), ...(model === '其他' ? {} : { model }) })
}

function drillBucket(_: string, index: number) {
  openLogs(bucketRange(index))
}

const since = () => new Date(Date.now() - range.value.hours * 3600_000).toISOString()

const rankings = computed(() => [
  { title: 'Top Key', rows: topKeys.value, label: (g: string) => keyLabel(+g), query: (g: string) => ({ apiKeyId: g }) },
  { title: 'Top 模型', rows: topModels.value, label: (g: string) => g, query: (g: string) => ({ model: g }) },
  { title: 'Top 用户', rows: topUsers.value, label: (g: string) => userName(+g), query: (g: string) => ({ userId: g }) },
])

const maxCost = (rows: Breakdown[]) => Math.max(...rows.map((r) => Number(r.cost)), 0)
</script>

<template>
  <div>
    <div class="toolbar">
      <el-radio-group v-model="rangeKey" @change="load">
        <el-radio-button v-for="r in RANGES" :key="r.key" :value="r.key">{{ r.label }}</el-radio-button>
      </el-radio-group>
      <el-button @click="load" :loading="loading">刷新</el-button>
      <span class="hint">点图表上的柱子或点，或者排行里的一行，可以直接看对应的请求 Trace</span>
    </div>

    <div class="kpis">
      <div class="kpi glass hero">
        <span class="label">请求数</span>
        <span class="value num">{{ fmtInt(totals.requests) }}</span>
        <span class="foot">{{ range.label }} · {{ fmtInt(totals.tokens) }} tokens</span>
      </div>
      <div class="kpi glass">
        <span class="label">错误率</span>
        <span class="value num" :class="{ bad: totals.errorRate > 0.05 }">{{ pct(totals.errorRate) }}</span>
        <span class="foot">非 200 的请求占比</span>
      </div>
      <div class="kpi glass">
        <span class="label">缓存命中率</span>
        <span class="value num">{{ pct(totals.cacheHitRate) }}</span>
        <span class="foot">缓存读 / 全部输入 token</span>
      </div>
      <div class="kpi glass">
        <span class="label">费用</span>
        <span class="value num">{{ fmtUsd(totals.cost) }}</span>
        <span class="foot">已乘用户倍率</span>
      </div>
    </div>

    <div class="charts" v-loading="loading">
      <ChartPanel title="请求量" hint="按模型" :categories="labels" :series="requestSeries" :empty="empty"
        @select="drillRequests" />
      <ChartPanel title="费用" hint="美元" :categories="labels" :series="costSeries" :value-format="usdAxis"
        :empty="empty" @select="drillBucket" />
      <ChartPanel title="总耗时" hint="p50 / p95" :categories="labels" :series="latencySeries" :value-format="ms"
        :empty="empty" @select="drillBucket" />
      <ChartPanel title="缓存命中率" hint="缓存读 / 全部输入" :categories="labels" :series="cacheSeries"
        :value-format="percent" :empty="empty" @select="drillBucket" />
    </div>

    <div class="rankings">
      <section v-for="r in rankings" :key="r.title" class="ranking glass">
        <h3>{{ r.title }}<span class="hint">按费用</span></h3>
        <p v-if="!r.rows.length" class="none">这段时间没有请求</p>
        <button v-for="row in r.rows" :key="row.group" type="button" class="rank-row"
          @click="openLogs({ ...r.query(row.group), from: since() })">
          <span class="name">{{ r.label(row.group) }}</span>
          <span class="meta num">{{ fmtInt(row.requests) }} 次 · {{ fmtUsd(row.cost) }}</span>
          <span class="bar"><i :style="{ width: maxCost(r.rows) ? (Number(row.cost) / maxCost(r.rows)) * 100 + '%' : '0' }" /></span>
        </button>
      </section>
    </div>

    <section class="panel">
      <h3 class="table-title">渠道 × 模型明细</h3>
      <el-table :data="table" empty-text="这段时间还没有请求，调用一次网关后这里就会出现数据">
        <el-table-column label="渠道" min-width="140">
          <template #default="{ row }">{{ row.channelId == null ? '（未路由）' : channelName(row.channelId) }}</template>
        </el-table-column>
        <el-table-column prop="model" label="模型" min-width="120" />
        <el-table-column label="请求 / 错误" width="110">
          <template #default="{ row }">
            {{ row.requests }} / <span :class="{ bad: row.errors }">{{ row.errors }}</span>
          </template>
        </el-table-column>
        <el-table-column label="平均首字" width="100">
          <template #default="{ row }">{{ row.avgTtftMs == null ? '-' : row.avgTtftMs + ' ms' }}</template>
        </el-table-column>
        <el-table-column label="P95 耗时" width="100">
          <template #default="{ row }">{{ Math.round(row.p95DurationMs) }} ms</template>
        </el-table-column>
        <el-table-column label="输入 / 输出" min-width="120">
          <template #default="{ row }">{{ fmtInt(row.inputTokens) }} / {{ fmtInt(row.outputTokens) }}</template>
        </el-table-column>
        <el-table-column label="缓存读 / 写" min-width="120">
          <template #default="{ row }">{{ fmtInt(row.cacheReadTokens) }} / {{ fmtInt(row.cacheWriteTokens) }}</template>
        </el-table-column>
        <el-table-column label="缓存命中率" width="110">
          <template #default="{ row }">{{ pct(row.cacheHitRate) }}</template>
        </el-table-column>
        <el-table-column label="费用" min-width="110">
          <template #default="{ row }">{{ fmtUsd(row.cost) }}</template>
        </el-table-column>
      </el-table>
    </section>
  </div>
</template>

<style scoped>
.kpis { display: grid; grid-template-columns: 1.4fr 1fr 1fr 1fr; gap: 14px; margin-bottom: 14px; }
.kpi { border-radius: var(--radius-lg); padding: 16px 18px 18px; display: flex; flex-direction: column; gap: 6px; }
.kpi .label { font-size: 12.5px; color: var(--ink-3); font-weight: 500; }
.kpi .value { font-size: 28px; font-weight: 600; letter-spacing: -0.03em; line-height: 1.1; }
.kpi.hero .value { font-size: 38px; }
.kpi .foot { font-size: 12px; color: var(--ink-3); }
.bad { color: var(--el-color-danger); }

.charts { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; margin-bottom: 14px; }

.rankings { display: grid; grid-template-columns: repeat(3, 1fr); gap: 14px; margin-bottom: 18px; }
.ranking { border-radius: var(--radius-lg); padding: 14px 10px 10px; }
.ranking h3 { margin: 0 6px 8px; font-size: 14px; font-weight: 600; display: flex; justify-content: space-between; }
.none { margin: 8px 6px; color: var(--ink-3); font-size: 13px; }
.rank-row {
  display: grid; grid-template-columns: 1fr auto; gap: 4px 8px; width: 100%;
  padding: 8px 8px; border: 0; border-radius: 10px; background: none; cursor: pointer;
  text-align: left; font: inherit; color: inherit; transition: background-color 0.2s ease;
}
.rank-row:hover { background: color-mix(in srgb, var(--ink) 5%, transparent); }
.rank-row .name { font-size: 13.5px; font-weight: 500; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.rank-row .meta { font-size: 12px; color: var(--ink-3); }
.rank-row .bar { grid-column: 1 / -1; height: 4px; border-radius: 2px; background: color-mix(in srgb, var(--ink) 7%, transparent); }
.rank-row .bar i { display: block; height: 100%; border-radius: 2px; background: var(--accent); }

.table-title { margin: 2px 4px 10px; font-size: 14px; font-weight: 600; }

@media (max-width: 1100px) {
  .kpis, .charts { grid-template-columns: 1fr 1fr; }
  .rankings { grid-template-columns: 1fr; }
}
</style>
