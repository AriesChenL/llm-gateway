<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter, type LocationQuery } from 'vue-router'
import { ElMessage } from 'element-plus'
import { PhBroadcast } from '@phosphor-icons/vue'
import { api, fmtInt, fmtTime, fmtUsd } from '../api'
import { useLookups } from '../lookups'
import TraceDrawer, { type FilterField, type Log } from '../components/TraceDrawer.vue'

const PAGE = 50
const LIVE_EVERY_MS = 10_000
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

const RANGES = [
  { key: '1h', label: '近 1 小时', hours: 1 },
  { key: '24h', label: '近 24 小时', hours: 24 },
  { key: '7d', label: '近 7 天', hours: 168 },
  { key: '30d', label: '近 30 天', hours: 720 },
  { key: 'all', label: '全部时间', hours: 0 },
  { key: 'custom', label: '自定义', hours: 0 },
]
const STATUSES = [
  { value: 'ok', label: '成功' },
  { value: 'error', label: '全部失败' },
  { value: '429', label: '429 限流' },
  { value: '402', label: '402 余额不足' },
  { value: '503', label: '503 无可用渠道' },
  { value: '502', label: '502 上游全部失败' },
]

const route = useRoute()
const router = useRouter()
const { lookups, ensure, userName, channelName, keyLabel } = useLookups()

/** 筛选条件；和地址栏的 query 一一对应，链接可以直接分享。 */
const filter = reactive({
  traceId: '', range: '24h', custom: null as [Date, Date] | null,
  model: '', userId: '', apiKeyId: '', channelId: '', status: '',
})
const rows = ref<Log[]>([])
const loading = ref(false)
const hasMore = ref(false)
const live = ref(false)
const selected = ref<number | null>(null)
let liveTimer: ReturnType<typeof setInterval> | undefined

function fromQuery(q: LocationQuery) {
  const s = (k: string) => (typeof q[k] === 'string' ? (q[k] as string) : '')
  filter.traceId = s('traceId')
  filter.model = s('model')
  filter.userId = s('userId')
  filter.apiKeyId = s('apiKeyId')
  filter.channelId = s('channelId')
  filter.status = s('status')
  if (s('from') || s('to')) {
    // 从看板下钻过来带的时间段
    filter.range = 'custom'
    filter.custom = [s('from') ? new Date(s('from')) : new Date(0), s('to') ? new Date(s('to')) : new Date()]
  } else {
    filter.range = s('range') || (filter.traceId ? 'all' : '24h')
    filter.custom = null
  }
}

function toQuery() {
  const q: Record<string, string> = {}
  for (const k of ['traceId', 'model', 'userId', 'apiKeyId', 'channelId', 'status'] as const) {
    const v = filter[k].trim()
    if (v) q[k] = v
  }
  if (filter.range === 'custom' && filter.custom) {
    q.from = filter.custom[0].toISOString()
    q.to = filter.custom[1].toISOString()
  } else if (filter.range !== '24h') {
    q.range = filter.range
  }
  return q
}

function apiParams(more: boolean) {
  const q = new URLSearchParams({ limit: String(PAGE) })
  const query = toQuery()
  for (const k of ['traceId', 'model', 'userId', 'apiKeyId', 'channelId', 'status']) if (query[k]) q.set(k, query[k])
  if (query.from) q.set('from', query.from)
  if (query.to) q.set('to', query.to)
  const preset = RANGES.find((r) => r.key === filter.range)
  if (preset && preset.hours > 0) q.set('from', new Date(Date.now() - preset.hours * 3600_000).toISOString())
  if (more && rows.value.length) q.set('before', rows.value[rows.value.length - 1].createdAt)
  return q
}

async function load(more = false) {
  const traceId = filter.traceId.trim()
  if (traceId && !UUID.test(traceId)) {
    ElMessage.error('Trace ID 格式不对，应该是响应头 x-trace-id 里的那串 UUID')
    return
  }
  loading.value = true
  try {
    const page = await api<Log[]>('GET', `/logs?${apiParams(more)}`)
    rows.value = more ? [...rows.value, ...page] : page
    hasMore.value = page.length === PAGE
    // 按 Trace ID 查到的那一条直接打开详情
    if (!more && traceId && page.length === 1) selected.value = 0
  } finally {
    loading.value = false
  }
}

/** 改了筛选条件：写进地址栏，再按新条件查。 */
function apply() {
  if (filter.range === 'custom' && !filter.custom) return
  selected.value = null
  router.replace({ query: toQuery() })
  load()
}

function clearFilters() {
  Object.assign(filter, { traceId: '', range: '24h', custom: null, model: '', userId: '', apiKeyId: '', channelId: '', status: '' })
  apply()
}

const activeCount = computed(() =>
  ['traceId', 'model', 'userId', 'apiKeyId', 'channelId', 'status'].filter((k) => filter[k as FilterField | 'traceId'])
    .length + (filter.range !== '24h' ? 1 : 0))

/** 详情面板里点「加为筛选」。 */
function addFilter(field: FilterField, value: string) {
  filter[field] = value
  filter.traceId = ''
  apply()
}

// ---------- 详情面板与键盘导航 ----------

const current = computed(() => (selected.value == null ? null : rows.value[selected.value] ?? null))

function move(delta: number) {
  if (selected.value == null) return
  const next = selected.value + delta
  if (next >= 0 && next < rows.value.length) selected.value = next
}

function onKey(e: KeyboardEvent) {
  if (selected.value == null || (e.target as HTMLElement)?.closest?.('input, textarea')) return
  if (e.key === 'ArrowDown' || e.key === 'j') { e.preventDefault(); move(1) }
  if (e.key === 'ArrowUp' || e.key === 'k') { e.preventDefault(); move(-1) }
}

watch(live, (on) => {
  clearInterval(liveTimer)
  if (on) liveTimer = setInterval(() => { if (selected.value == null) load() }, LIVE_EVERY_MS)
})

onMounted(() => {
  fromQuery(route.query)
  ensure()
  load()
  window.addEventListener('keydown', onKey)
})
onBeforeUnmount(() => {
  clearInterval(liveTimer)
  window.removeEventListener('keydown', onKey)
})

const statusType = (s: number | null) => (s === 200 ? 'success' : s != null && s < 500 ? 'warning' : 'danger')
const rowClass = ({ rowIndex }: { rowIndex: number }) => (rowIndex === selected.value ? 'is-selected' : '')
const keyOptions = computed(() => lookups.keys.filter((k) => !filter.userId || String(k.userId) === filter.userId))
</script>

<template>
  <section class="panel">
    <div class="filters">
      <el-input v-model="filter.traceId" placeholder="Trace ID（响应头 x-trace-id）" clearable class="trace-input"
        @keyup.enter="apply" @clear="apply" />
      <el-select v-model="filter.range" class="w-range" @change="filter.range !== 'custom' && apply()">
        <el-option v-for="r in RANGES" :key="r.key" :value="r.key" :label="r.label" />
      </el-select>
      <el-date-picker v-if="filter.range === 'custom'" v-model="filter.custom" type="datetimerange"
        start-placeholder="开始" end-placeholder="结束" class="w-custom" @change="apply" />
      <el-select v-model="filter.model" placeholder="模型" clearable filterable class="w-md" @change="apply">
        <el-option v-for="m in lookups.models" :key="m" :value="m" :label="m" />
      </el-select>
      <el-select v-model="filter.userId" placeholder="用户" clearable filterable class="w-sm" @change="apply">
        <el-option v-for="u in lookups.users" :key="u.id" :value="String(u.id)" :label="u.name" />
      </el-select>
      <el-select v-model="filter.apiKeyId" placeholder="API Key" clearable filterable class="w-sm" @change="apply">
        <el-option v-for="k in keyOptions" :key="k.id" :value="String(k.id)" :label="k.name || k.keyPrefix + '…'" />
      </el-select>
      <el-select v-model="filter.channelId" placeholder="渠道" clearable filterable class="w-sm" @change="apply">
        <el-option v-for="c in lookups.channels" :key="c.id" :value="String(c.id)" :label="c.name" />
      </el-select>
      <el-select v-model="filter.status" placeholder="状态" clearable class="w-sm" @change="apply">
        <el-option v-for="s in STATUSES" :key="s.value" :value="s.value" :label="s.label" />
      </el-select>
      <div class="right">
        <el-button v-if="activeCount" link type="primary" @click="clearFilters">清空筛选（{{ activeCount }}）</el-button>
        <el-tooltip content="每 10 秒自动刷新（打开详情时暂停）">
          <el-button :type="live ? 'primary' : 'default'" @click="live = !live">
            <PhBroadcast :size="15" :weight="live ? 'fill' : 'regular'" />&nbsp;实时
          </el-button>
        </el-tooltip>
      </div>
    </div>

    <el-table :data="rows" v-loading="loading" row-key="traceId" :row-class-name="rowClass" class="clickable"
      :empty-text="filter.traceId.trim() ? '没有找到这个 Trace ID 的记录' : '没有符合条件的请求'"
      @row-click="(_row: Log, _c: unknown, e: Event) => { selected = rows.indexOf(_row); (e.target as HTMLElement).blur?.() }">
      <el-table-column label="时间" width="165">
        <template #default="{ row }">{{ fmtTime(row.createdAt) }}</template>
      </el-table-column>
      <el-table-column label="用户 / Key" min-width="140">
        <template #default="{ row }">
          <div class="two-line"><span>{{ userName(row.userId) }}</span><small>{{ keyLabel(row.apiKeyId) }}</small></div>
        </template>
      </el-table-column>
      <el-table-column label="模型" min-width="120">
        <template #default="{ row }">
          <div class="two-line"><span>{{ row.model }}</span><small v-if="row.requestedModel">请求名 {{ row.requestedModel }}</small></div>
        </template>
      </el-table-column>
      <el-table-column label="渠道" min-width="110">
        <template #default="{ row }">{{ row.channelId == null ? '-' : channelName(row.channelId) }}</template>
      </el-table-column>
      <el-table-column label="状态" width="130">
        <template #default="{ row }">
          <el-tag :type="statusType(row.statusCode)">{{ row.statusCode ?? (row.error ? '中断' : '-') }}</el-tag>
          <el-tag v-if="row.attempts.length > 1" type="info" size="small" class="ml">换渠道</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="首字 / 总耗时" width="120">
        <template #default="{ row }">{{ row.ttftMs ?? '-' }} / {{ row.durationMs }} ms</template>
      </el-table-column>
      <el-table-column label="输入 / 缓存读 / 输出" min-width="160">
        <template #default="{ row }">
          {{ fmtInt(row.inputTokens) }} / {{ fmtInt(row.cacheReadTokens) }} / {{ fmtInt(row.outputTokens) }}
        </template>
      </el-table-column>
      <el-table-column label="费用" width="100">
        <template #default="{ row }">{{ fmtUsd(row.cost) }}</template>
      </el-table-column>
    </el-table>
    <div class="more" v-if="hasMore">
      <el-button @click="load(true)" :loading="loading">加载更多</el-button>
    </div>

    <TraceDrawer :log="current" :has-prev="(selected ?? 0) > 0" :has-next="selected != null && selected < rows.length - 1"
      @close="selected = null" @prev="move(-1)" @next="move(1)" @filter="addFilter" />
  </section>
</template>

<style scoped>
.filters { display: flex; flex-wrap: wrap; gap: 8px; margin-bottom: 14px; align-items: center; }
.trace-input { width: 300px; }
.w-range { width: 120px; }
.w-custom { width: 340px; }
.w-md { width: 160px; }
.w-sm { width: 128px; }
.right { margin-left: auto; display: flex; gap: 8px; align-items: center; }
.two-line { display: flex; flex-direction: column; line-height: 1.35; }
.two-line small { color: var(--ink-3); font-size: 12px; }
.ml { margin-left: 4px; }
.more { text-align: center; margin-top: 12px; }
.clickable :deep(.el-table__row) { cursor: pointer; }
.clickable :deep(.el-table__row.is-selected > td) { background: color-mix(in srgb, var(--accent) 10%, transparent); }
</style>
