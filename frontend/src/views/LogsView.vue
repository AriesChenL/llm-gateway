<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter, type LocationQuery } from 'vue-router'
import { PhX, PhMagnifyingGlass, PhArrowsLeftRight, PhArrowClockwise } from '@phosphor-icons/vue'
import { api, fmtInt, fmtShortTime, fmtTime } from '../api'
import { toast } from '../notify'
import { useLookups } from '../lookups'
import TraceDrawer, { type FilterField, type Log } from '../components/TraceDrawer.vue'
import StatusBadge from '../components/StatusBadge.vue'
import Money from '../components/Money.vue'
import EmptyState from '../components/EmptyState.vue'
import TableSkeleton from '../components/TableSkeleton.vue'
import { statusKind } from '../components/status'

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
    toast.error('Trace ID 格式不对，应该是响应头 x-trace-id 里的那串 UUID')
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


/** 空状态里描述当前筛选条件，让人知道为什么是空的。 */
const filterSummary = computed(() => {
  const parts: string[] = []
  if (filter.traceId.trim()) parts.push(`Trace ID = ${filter.traceId.trim().slice(0, 8)}…`)
  if (filter.model) parts.push(`模型 = ${filter.model}`)
  if (filter.userId) parts.push(`用户 = ${userName(+filter.userId)}`)
  if (filter.apiKeyId) parts.push(`Key = ${keyLabel(+filter.apiKeyId)}`)
  if (filter.channelId) parts.push(`渠道 = ${channelName(+filter.channelId)}`)
  if (filter.status) parts.push(`状态 = ${STATUSES.find((x) => x.value === filter.status)?.label ?? filter.status}`)
  const range = RANGES.find((r) => r.key === filter.range)?.label
  return `${range}${parts.length ? '，' + parts.join('，') : ''}`
})
const rowClass = ({ rowIndex }: { rowIndex: number }) => (rowIndex === selected.value ? 'is-selected' : '')
const keyOptions = computed(() => lookups.keys.filter((k) => !filter.userId || String(k.userId) === filter.userId))
</script>

<template>
  <section class="panel logs">
    <Teleport to="#page-actions" defer>
      <el-button v-if="activeCount" link type="primary" @click="clearFilters"><PhX :size="13" />清空筛选（{{ activeCount }}）</el-button>
      <el-tooltip content="每 10 秒自动刷新（打开详情时暂停）">
        <button type="button" class="live" :class="{ on: live }" @click="live = !live">
          <span class="pulse" />{{ live ? '实时追踪中' : '实时追踪' }}
        </button>
      </el-tooltip>
    </Teleport>

    <div class="panel-toolbar">
      <el-input v-model="filter.traceId" placeholder="Trace ID（x-trace-id）" clearable class="trace-input"
        :class="{ 'filter-active': filter.traceId }" @keyup.enter="apply" @clear="apply">
        <template #prefix><PhMagnifyingGlass :size="13" /></template>
      </el-input>
      <el-select v-model="filter.range" class="w-range" :class="{ 'filter-active': filter.range !== '24h' }"
        @change="filter.range !== 'custom' && apply()">
        <el-option v-for="r in RANGES" :key="r.key" :value="r.key" :label="r.label" />
      </el-select>
      <el-date-picker v-if="filter.range === 'custom'" v-model="filter.custom" type="datetimerange" format="MM-DD HH:mm"
        start-placeholder="开始" end-placeholder="结束" class="w-custom filter-active" @change="apply" />
      <el-select v-model="filter.model" placeholder="模型" clearable filterable class="w-md" :class="{ 'filter-active': filter.model }" @change="apply">
        <el-option v-for="m in lookups.models" :key="m" :value="m" :label="m" />
      </el-select>
      <el-select v-model="filter.userId" placeholder="用户" clearable filterable class="w-sm" :class="{ 'filter-active': filter.userId }" @change="apply">
        <el-option v-for="u in lookups.users" :key="u.id" :value="String(u.id)" :label="u.name" />
      </el-select>
      <el-select v-model="filter.apiKeyId" placeholder="API Key" clearable filterable class="w-sm" :class="{ 'filter-active': filter.apiKeyId }" @change="apply">
        <el-option v-for="k in keyOptions" :key="k.id" :value="String(k.id)" :label="k.name || k.keyPrefix + '…'" />
      </el-select>
      <el-select v-model="filter.channelId" placeholder="渠道" clearable filterable class="w-sm" :class="{ 'filter-active': filter.channelId }" @change="apply">
        <el-option v-for="c in lookups.channels" :key="c.id" :value="String(c.id)" :label="c.name" />
      </el-select>
      <el-select v-model="filter.status" placeholder="全部状态" clearable class="w-sm" :class="{ 'filter-active': filter.status }" @change="apply">
        <el-option v-for="st in STATUSES" :key="st.value" :value="st.value" :label="st.label" />
      </el-select>
    </div>

    <TableSkeleton v-if="loading && !rows.length" :cols="8" :rows="8" />
    <EmptyState v-else-if="!rows.length" :title="filter.traceId.trim() ? '没有找到这个 Trace ID 的记录' : '没有找到匹配的请求 Trace'"
      :description="`当前筛选条件（${filterSummary}）下暂无请求记录，请调整时间范围或清空筛选。`">
      <el-button v-if="activeCount" @click="clearFilters"><PhX :size="13" />清空筛选（{{ activeCount }}）</el-button>
      <el-button type="primary" @click="load()"><PhArrowClockwise :size="13" />刷新列表</el-button>
    </EmptyState>
    <el-table v-else :data="rows" row-key="traceId" :row-class-name="rowClass" class="clickable"
      @row-click="(_row: Log, _c: unknown, e: Event) => { selected = rows.indexOf(_row); (e.target as HTMLElement).blur?.() }">
      <el-table-column label="时间" width="138">
        <template #default="{ row }"><el-tooltip :content="fmtTime(row.createdAt)"><span class="num muted-strong">{{ fmtShortTime(row.createdAt) }}</span></el-tooltip></template>
      </el-table-column>
      <el-table-column label="用户 / Key" min-width="110">
        <template #default="{ row }">
          <div class="two-line"><b>{{ userName(row.userId) }}</b><small>{{ keyLabel(row.apiKeyId) }}</small></div>
        </template>
      </el-table-column>
      <el-table-column label="模型" min-width="160">
        <template #default="{ row }">
          <div class="two-line"><span class="mono">{{ row.model }}</span><small v-if="row.requestedModel">请求名 <span class="mono">{{ row.requestedModel }}</span></small></div>
        </template>
      </el-table-column>
      <el-table-column label="渠道" min-width="110">
        <template #default="{ row }">{{ row.channelId == null ? '-' : channelName(row.channelId) }}</template>
      </el-table-column>
      <el-table-column label="状态" width="150">
        <template #default="{ row }">
          <div class="badges">
            <StatusBadge :kind="row.statusCode == null ? 'err' : statusKind(row.statusCode)" :label="row.statusCode ?? (row.error ? '中断' : '-')" />
            <StatusBadge v-if="row.attempts.length > 1" kind="warn" :icon="PhArrowsLeftRight" label="换渠道" />
          </div>
        </template>
      </el-table-column>
      <el-table-column label="首字 / 总耗时" width="130" align="right">
        <template #default="{ row }"><span class="num">{{ row.ttftMs == null ? '–' : fmtInt(row.ttftMs) }} / {{ fmtInt(row.durationMs) }} ms</span></template>
      </el-table-column>
      <el-table-column label="输入 / 缓存读 / 输出" min-width="170" align="right">
        <template #default="{ row }">
          <span class="num">{{ fmtInt(row.inputTokens) }} / {{ fmtInt(row.cacheReadTokens) }} / {{ fmtInt(row.outputTokens) }}</span>
        </template>
      </el-table-column>
      <el-table-column label="费用" width="110" align="right">
        <template #default="{ row }"><Money :value="row.cost" strong /></template>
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
.trace-input { width: 196px; }
.w-range { width: 104px; }
.w-custom { width: 270px; }
.w-md { width: 140px; }
.w-sm { width: 112px; }
.two-line { display: flex; flex-direction: column; line-height: 1.4; }
.two-line b { font-weight: 600; }
.two-line small { color: var(--text-tertiary); font-size: 11.5px; }
.badges { display: flex; gap: 4px; flex-wrap: wrap; }
.muted-strong { color: var(--text-secondary); }
.more { text-align: center; padding: 12px; border-top: 1px solid var(--border-subtle); }
.clickable :deep(.el-table__row) { cursor: pointer; }

.live {
  display: inline-flex; align-items: center; gap: 7px; height: 32px; padding: 0 12px; border-radius: var(--r-md);
  font: inherit; font-size: 12.5px; font-weight: 600; cursor: pointer;
  color: var(--text-secondary); background: var(--glass-l2-bg); border: 1px solid var(--border-default);
  box-shadow: var(--glass-l2-rim); transition: background-color 120ms var(--ease-quick), color 120ms var(--ease-quick);
}
.live .pulse { width: 7px; height: 7px; border-radius: 50%; background: var(--text-tertiary); }
.live.on { color: var(--ok-text); background: var(--ok-bg); border-color: var(--ok-border); }
.live.on .pulse { background: var(--ok-solid); animation: breathe 2000ms ease-in-out infinite; }
@keyframes breathe { 0%, 100% { box-shadow: 0 0 0 0 rgba(16, 185, 129, 0.65); } 50% { box-shadow: 0 0 0 4px rgba(16, 185, 129, 0.15); } }
</style>
