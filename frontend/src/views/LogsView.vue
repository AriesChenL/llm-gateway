<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter, type LocationQuery } from 'vue-router'
import { PhX, PhMagnifyingGlass, PhArrowsLeftRight, PhArrowClockwise, PhBroom } from '@phosphor-icons/vue'
import { api, fmtInt, fmtShortTime, fmtTime } from '../api'
import { scrollBehavior } from '../utils/motion'
import { useLookups } from '../lookups'
import { fallbackReasonLabel } from '../utils/fallback'
import { useResizableColumns } from '../composables/useResizableColumns'
import TraceDrawer, { type FilterField, type Log } from '../components/TraceDrawer.vue'
import TraceRetentionDialog from '../components/TraceRetentionDialog.vue'
import StatusBadge from '../components/StatusBadge.vue'
import Money from '../components/Money.vue'
import EmptyState from '../components/EmptyState.vue'
import { useLoad } from '../composables/useLoad'
import LoadError from '../components/LoadError.vue'
import TableSkeleton from '../components/TableSkeleton.vue'
import AppPagination from '../components/AppPagination.vue'
import { statusKind } from '../components/status'

const DEFAULT_SIZE = 20
const PAGE_SIZES = [20, 50, 100, 200]
const LIVE_EVERY_MS = 10_000
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

interface LogPage {
  items: Log[]
  total: number
  page: number
  size: number
}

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
  { value: 'error', label: '失败' },
  { value: '429', label: '429 限流' },
  { value: '402', label: '402 余额不足' },
  { value: '503', label: '503 无可用渠道' },
  { value: '502', label: '502 上游失败' },
]

const route = useRoute()
const router = useRouter()
const { lookups, ensure, userName, channelName, keyLabel } = useLookups()

/** 筛选条件；和地址栏的 query 一一对应，链接可以直接分享。 */
const filter = reactive({
  traceId: '', range: '24h', custom: null as [Date, Date] | null,
  model: '', userId: '', apiKeyId: '', channelId: '', status: '', prefixHash: '', clientApp: '', sessionId: '',
})
const retentionDialog = ref(false)
const rows = ref<Log[]>([])
const total = ref(0)
const page = ref(1)
const pageSize = ref(DEFAULT_SIZE)
const live = ref(false)
const selected = ref<number | null>(null)
let liveTimer: ReturnType<typeof setInterval> | undefined
const { colWidth, headerCellClass, onHeaderMouseMove, onHeaderMouseDown, onHeaderDragend, onHeaderDblClick } = useResizableColumns('logs')

function fromQuery(q: LocationQuery) {
  const s = (k: string) => (typeof q[k] === 'string' ? (q[k] as string) : '')
  filter.traceId = s('traceId')
  filter.model = s('model')
  filter.userId = s('userId')
  filter.apiKeyId = s('apiKeyId')
  filter.channelId = s('channelId')
  filter.status = s('status')
  filter.prefixHash = s('prefixHash')
  filter.clientApp = s('clientApp')
  filter.sessionId = s('sessionId')
  const parsedPage = Number.parseInt(s('page'), 10)
  page.value = Number.isFinite(parsedPage) && parsedPage > 0 ? parsedPage : 1
  const parsedSize = Number.parseInt(s('size'), 10)
  pageSize.value = PAGE_SIZES.includes(parsedSize) ? parsedSize : DEFAULT_SIZE
  if (s('from') || s('to')) {
    filter.range = 'custom'
    filter.custom = [s('from') ? new Date(s('from')) : new Date(0), s('to') ? new Date(s('to')) : new Date()]
  } else {
    filter.range = s('range') || (filter.traceId || filter.sessionId ? 'all' : '24h')
    filter.custom = null
  }
}

function toQuery() {
  const q: Record<string, string> = {}
  for (const k of ['traceId', 'model', 'userId', 'apiKeyId', 'channelId', 'status', 'prefixHash', 'clientApp', 'sessionId'] as const) {
    const v = filter[k].trim()
    if (v) q[k] = v
  }
  if (filter.range === 'custom' && filter.custom) {
    q.from = filter.custom[0].toISOString()
    q.to = filter.custom[1].toISOString()
  } else if (filter.range !== '24h') {
    q.range = filter.range
  }
  if (page.value > 1) q.page = String(page.value)
  if (pageSize.value !== DEFAULT_SIZE) q.size = String(pageSize.value)
  return q
}

function apiParams() {
  const q = new URLSearchParams({ page: String(page.value), size: String(pageSize.value) })
  const query = toQuery()
  for (const k of ['traceId', 'model', 'userId', 'apiKeyId', 'channelId', 'status', 'prefixHash', 'clientApp', 'sessionId']) if (query[k]) q.set(k, query[k])
  if (query.from) q.set('from', query.from)
  if (query.to) q.set('to', query.to)
  const preset = RANGES.find((r) => r.key === filter.range)
  if (preset && preset.hours > 0) q.set('from', new Date(Date.now() - preset.hours * 3600_000).toISOString())
  return q
}

const traceIdError = ref('')
const { loading, loadError, load } = useLoad(async (scrollTop = false) => {
  const traceId = filter.traceId.trim()
  traceIdError.value = traceId && !UUID.test(traceId) ? '请粘贴完整的 Trace ID（响应头 x-trace-id 的值）' : ''
  if (traceIdError.value) return
  const res = await api<LogPage>('GET', `/logs?${apiParams()}`)
  if (res.total > 0 && res.items.length === 0 && page.value > 1) {
    page.value = Math.max(1, Math.ceil(res.total / pageSize.value))
    router.replace({ query: toQuery() })
    const fallback = await api<LogPage>('GET', `/logs?${apiParams()}`)
    rows.value = fallback.items
    total.value = fallback.total
  } else {
    rows.value = res.items
    total.value = res.total
  }
  if (traceId && rows.value.length === 1) selected.value = 0
  if (scrollTop) window.scrollTo({ top: 0, behavior: scrollBehavior() })
}, () => rows.value.length > 0)

function apply() {
  if (filter.range === 'custom' && !filter.custom) return
  page.value = 1
  selected.value = null
  router.replace({ query: toQuery() })
  load()
}

function onPageChange(next: number) {
  if (next === page.value) return
  page.value = next
  selected.value = null
  router.replace({ query: toQuery() })
  load(true)
}

function onSizeChange(next: number) {
  if (next === pageSize.value) return
  pageSize.value = next
  page.value = 1
  selected.value = null
  router.replace({ query: toQuery() })
  load(true)
}

function clearFilters() {
  Object.assign(filter, { traceId: '', range: '24h', custom: null, model: '', userId: '', apiKeyId: '', channelId: '', status: '', prefixHash: '', clientApp: '', sessionId: '' })
  apply()
}

const activeCount = computed(() =>
  ['traceId', 'model', 'userId', 'apiKeyId', 'channelId', 'status', 'prefixHash', 'clientApp', 'sessionId'].filter((k) => filter[k as FilterField | 'traceId'])
    .length + (filter.range !== '24h' ? 1 : 0))

function addFilter(field: FilterField, value: string) {
  filter[field] = value
  filter.traceId = ''
  apply()
}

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
  if (on) liveTimer = setInterval(() => { if (selected.value == null && page.value === 1) load() }, LIVE_EVERY_MS)
})

onMounted(() => {
  fromQuery(route.query)
  ensure().catch(() => {})
  load()
  window.addEventListener('keydown', onKey)
})
onBeforeUnmount(() => {
  clearInterval(liveTimer)
  window.removeEventListener('keydown', onKey)
})

const filterSummary = computed(() => {
  const parts: string[] = []
  if (filter.traceId.trim()) parts.push(`Trace ID = ${filter.traceId.trim().slice(0, 8)}…`)
  if (filter.model) parts.push(`模型 = ${filter.model}`)
  if (filter.userId) parts.push(`用户 = ${userName(+filter.userId)}`)
  if (filter.apiKeyId) parts.push(`Key = ${keyLabel(+filter.apiKeyId)}`)
  if (filter.channelId) parts.push(`渠道 = ${channelName(+filter.channelId)}`)
  if (filter.status) parts.push(`状态 = ${STATUSES.find((x) => x.value === filter.status)?.label ?? filter.status}`)
  if (filter.prefixHash.trim()) parts.push(`前缀 = ${filter.prefixHash.trim()}`)
  if (filter.clientApp.trim()) parts.push(`客户端 = ${filter.clientApp.trim()}`)
  if (filter.sessionId.trim()) parts.push(`Session = ${filter.sessionId.trim()}`)
  const range = RANGES.find((r) => r.key === filter.range)?.label
  return `${range}${parts.length ? '，' + parts.join('，') : ''}`
})
const rowClass = ({ rowIndex }: { rowIndex: number }) => (rowIndex === selected.value ? 'is-selected' : '')
const keyOptions = computed(() => lookups.keys.filter((k) => !filter.userId || String(k.userId) === filter.userId))
</script>

<template>
  <section class="panel logs">
    <Teleport to="#page-actions" defer>
      <el-button v-if="activeCount" link type="primary" @click="clearFilters"><PhX :size="14" />清空筛选（{{ activeCount }}）</el-button>
      <el-button @click="retentionDialog = true"><PhBroom :size="15" />保留设置</el-button>
      <el-button :loading="loading" @click="load()"><PhArrowClockwise v-if="!loading" :size="15" />刷新</el-button>
      <el-tooltip content="每 10 秒自动刷新第 1 页（翻页或打开详情时暂停）">
        <button type="button" class="live" :class="{ on: live }" :aria-pressed="live" @click="live = !live">
          <span class="pulse" />{{ live ? '实时追踪中' : '实时追踪' }}
        </button>
      </el-tooltip>
    </Teleport>

    <div class="panel-toolbar">
      <div class="toolbar-title">
        <span class="toolbar-count num">共 {{ fmtInt(total) }} 条</span>
      </div>
      <div class="toolbar-right filters-wrap">
        <el-input v-model="filter.traceId" placeholder="Trace ID，回车查询" clearable class="trace-input" :aria-invalid="!!traceIdError"
          :class="{ 'filter-active': filter.traceId }" @keyup.enter="apply" @clear="apply">
          <template #prefix><PhMagnifyingGlass :size="14" /></template>
        </el-input>
        <el-input v-model="filter.sessionId" placeholder="Session ID" clearable class="w-md mono-input"
          :class="{ 'filter-active': filter.sessionId }" @keyup.enter="apply" @clear="apply" />
        <el-select v-model="filter.range" aria-label="时间范围" class="w-range" :class="{ 'filter-active': filter.range !== '24h' }"
          @change="filter.range !== 'custom' && apply()">
          <el-option v-for="r in RANGES" :key="r.key" :value="r.key" :label="r.label" />
        </el-select>
        <el-date-picker v-if="filter.range === 'custom'" v-model="filter.custom" type="datetimerange" format="MM-DD HH:mm"
          start-placeholder="开始" end-placeholder="结束" class="w-custom filter-active" @change="apply" />
        <el-select v-model="filter.model" placeholder="模型" aria-label="按模型筛选" clearable filterable class="w-md" :class="{ 'filter-active': filter.model }" @change="apply">
          <el-option v-for="m in lookups.models" :key="m" :value="m" :label="m" />
        </el-select>
        <el-select v-model="filter.userId" placeholder="用户" aria-label="按用户筛选" clearable filterable class="w-sm" :class="{ 'filter-active': filter.userId }" @change="apply">
          <el-option v-for="u in lookups.users" :key="u.id" :value="String(u.id)" :label="u.name" />
        </el-select>
        <el-select v-model="filter.apiKeyId" placeholder="API Key" aria-label="按 API Key 筛选" clearable filterable class="w-sm" :class="{ 'filter-active': filter.apiKeyId }" @change="apply">
          <el-option v-for="k in keyOptions" :key="k.id" :value="String(k.id)" :label="k.name || k.keyPrefix + '…'" />
        </el-select>
        <el-select v-model="filter.channelId" placeholder="渠道" aria-label="按渠道筛选" clearable filterable class="w-sm" :class="{ 'filter-active': filter.channelId }" @change="apply">
          <el-option v-for="c in lookups.channels" :key="c.id" :value="String(c.id)" :label="c.name" />
        </el-select>
        <el-select v-model="filter.status" placeholder="全部状态" aria-label="按状态筛选" clearable class="w-sm" :class="{ 'filter-active': filter.status }" @change="apply">
          <el-option v-for="st in STATUSES" :key="st.value" :value="st.value" :label="st.label" />
        </el-select>
        <button v-if="filter.prefixHash.trim()" type="button" class="prefix-chip mono" title="点击清除前缀指纹筛选"
          @click="filter.prefixHash = ''; apply()">
          <span>前缀 {{ filter.prefixHash.trim() }}</span>
          <PhX :size="12" />
        </button>
        <button v-if="filter.clientApp.trim()" type="button" class="prefix-chip" title="点击清除客户端筛选"
          @click="filter.clientApp = ''; apply()">
          <span>客户端 {{ filter.clientApp.trim() }}</span>
          <PhX :size="12" />
        </button>
      </div>
    </div>

    <p v-if="traceIdError" class="filter-error" role="alert">{{ traceIdError }}</p>
    <TableSkeleton v-if="loading && !rows.length" :cols="8" :rows="8" />
    <LoadError v-else-if="loadError" what="Trace " :message="loadError" :loading="loading" @retry="load()" />
    <EmptyState v-else-if="!rows.length" :title="filter.traceId.trim() ? '没有找到这个 Trace ID 的记录' : '没有找到匹配的请求 Trace'"
      :description="`当前筛选条件（${filterSummary}）下暂无请求记录，请调整时间范围或清空筛选。`">
      <el-button v-if="activeCount" @click="clearFilters"><PhX :size="14" />清空筛选（{{ activeCount }}）</el-button>
      <el-button type="primary" @click="load()"><PhArrowClockwise :size="14" />刷新列表</el-button>
    </EmptyState>
    <el-table v-else :data="rows" border :fit="true" row-key="traceId" :row-class-name="rowClass" class="clickable"
      :class="{ reloading: loading && rows.length > 0 }"
      :header-cell-class-name="headerCellClass"
      @mousemove="onHeaderMouseMove"
      @mousedown.capture="onHeaderMouseDown"
      @header-dragend="onHeaderDragend"
      @dblclick="onHeaderDblClick"
      @row-click="(_row: Log, _c: unknown, e: Event) => { selected = rows.indexOf(_row); (e.target as HTMLElement).blur?.() }">
      <el-table-column column-key="createdAt" label="时间" :width="colWidth('createdAt')" min-width="150">
        <template #default="{ row }"><el-tooltip :content="fmtTime(row.createdAt)"><button type="button" class="row-link num nowrap" :aria-label="`查看 ${fmtShortTime(row.createdAt)} 的 Trace`">{{ fmtShortTime(row.createdAt) }}</button></el-tooltip></template>
      </el-table-column>
      <el-table-column column-key="userKey" label="用户 / Key" :width="colWidth('userKey')" min-width="140">
        <template #default="{ row }">
          <div class="two-line">
            <span class="primary-line" :title="userName(row.userId)">{{ userName(row.userId) }}</span>
            <small :title="keyLabel(row.apiKeyId)">{{ keyLabel(row.apiKeyId) }}<template v-if="row.clientApp"> · {{ row.clientApp }}</template></small>
          </div>
        </template>
      </el-table-column>
      <el-table-column column-key="model" label="模型" :width="colWidth('model')" min-width="170">
        <template #default="{ row }">
          <div class="two-line">
            <span class="mono mono-line" :title="row.model">{{ row.model }}</span>
            <small v-if="row.fallbackFromModel" :title="`由 ${row.fallbackFromModel} 降级`">
              降级自 <span class="mono">{{ row.fallbackFromModel }}</span>
            </small>
            <small v-else-if="row.requestedModel" :title="`请求名 ${row.requestedModel}`">请求名 <span class="mono">{{ row.requestedModel }}</span></small>
          </div>
        </template>
      </el-table-column>
      <el-table-column column-key="channel" label="渠道" :width="colWidth('channel')" min-width="136" show-overflow-tooltip>
        <template #default="{ row }"><span class="cell-ellipsis">{{ row.channelId == null ? '-' : channelName(row.channelId) }}</span></template>
      </el-table-column>
      <el-table-column column-key="status" label="状态" :width="colWidth('status')" min-width="158">
        <template #default="{ row }">
          <div class="badges">
            <StatusBadge :kind="row.statusCode == null ? 'err' : statusKind(row.statusCode)" :label="row.statusCode ?? (row.error ? '中断' : '-')" />
            <StatusBadge v-if="row.fallbackFromModel" kind="warn" :icon="PhArrowsLeftRight"
              :label="fallbackReasonLabel(row.fallbackReason)" />
            <StatusBadge v-else-if="row.attempts.length > 1" kind="warn" :icon="PhArrowsLeftRight" label="换渠道" />
          </div>
        </template>
      </el-table-column>
      <el-table-column column-key="latency" label="耗时 / 首字" :width="colWidth('latency')" min-width="112" align="right" header-align="right">
        <template #default="{ row }"><div class="num-col num"><span class="mono-cell">{{ fmtInt(row.durationMs) }} ms</span><small>首字 {{ row.ttftMs == null ? '–' : `${fmtInt(row.ttftMs)} ms` }}</small></div></template>
      </el-table-column>
      <el-table-column column-key="tokens" label="输入 / 输出" :width="colWidth('tokens')" min-width="156" align="right" header-align="right">
        <template #default="{ row }">
          <div class="num-col num">
            <span class="mono-cell">{{ fmtInt(row.inputTokens) }} / {{ fmtInt(row.outputTokens) }}</span>
            <small>缓存读 {{ fmtInt(row.cacheReadTokens) }}</small>
          </div>
        </template>
      </el-table-column>
      <el-table-column column-key="cost" label="费用" :width="colWidth('cost')" min-width="116" align="right" header-align="right">
        <template #default="{ row }"><Money :value="row.cost" :estimated="row.usageEstimated" /></template>
      </el-table-column>
    </el-table>
    <AppPagination
      :page="page"
      :page-size="pageSize"
      :page-sizes="PAGE_SIZES"
      :total="total"
      :loading="loading"
      @change="onPageChange"
      @size-change="onSizeChange"
    />

    <TraceDrawer :log="current" :has-prev="(selected ?? 0) > 0" :has-next="selected != null && selected < rows.length - 1"
      @close="selected = null" @prev="move(-1)" @next="move(1)" @filter="addFilter" />
    <TraceRetentionDialog v-model="retentionDialog" @cleaned="load()" />
  </section>
</template>

<style scoped>
.filter-error {
  margin: 0;
  padding: 10px 20px 0;
  font-size: 13px;
  color: var(--err-text);
}
.filters-wrap {
  gap: 8px;
}
.trace-input { width: 196px; }
.w-range { width: 112px; }
.filters-wrap :deep(.w-custom) { width: 270px; flex: none; }
.w-md { width: 132px; }
.w-sm { width: 116px; }
.prefix-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 32px;
  padding: 0 10px;
  border-radius: var(--r-md);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  color: var(--accent);
  background: var(--accent-soft);
  border: 1px solid var(--accent-border);
  transition: background-color 120ms var(--ease-quick), border-color 120ms var(--ease-quick);
}
.prefix-chip:hover {
  background: var(--surface-card-nested);
  border-color: var(--accent);
}

.two-line {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
  line-height: 1.4;
}
.two-line > * {
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.primary-line {
  font-size: 14px;
  font-weight: 500;
  color: var(--text-primary);
}
.mono-line {
  font-size: 13px;
  font-weight: 500;
  color: var(--text-primary);
}
.two-line small {
  color: var(--text-tertiary);
  font-size: 12px;
  font-weight: 400;
}

.time-cell {
  font-size: 13px;
  color: var(--text-secondary);
}
.mono-cell {
  font-size: 13px;
  color: var(--text-primary);
}
.badges {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.nowrap { white-space: nowrap; }
.clickable :deep(.el-table__row) { cursor: pointer; }
.reloading { opacity: 0.55; pointer-events: none; transition: opacity 140ms var(--ease-quick); }

.live {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  height: 36px;
  padding: 0 14px;
  border-radius: var(--r-md);
  font-family: inherit;
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
  color: var(--text-primary);
  background: var(--surface-card);
  border: 1px solid var(--border-default);
  box-shadow: var(--shadow-control);
  transition: background-color 120ms var(--ease-quick), color 120ms var(--ease-quick), border-color 120ms var(--ease-quick);
}
.live:hover {
  background: var(--surface-card-nested);
  border-color: var(--border-strong);
}
.live .pulse {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--text-tertiary);
}
.live.on {
  color: var(--ok-text);
  background: var(--ok-bg);
  border-color: var(--ok-border);
  box-shadow: none;
}
.live.on .pulse {
  background: var(--ok-dot);
  animation: breathe 2000ms ease-in-out infinite;
}
@keyframes breathe {
  0%, 100% { box-shadow: 0 0 0 0 rgba(22, 163, 74, 0.55); }
  50% { box-shadow: 0 0 0 4px rgba(22, 163, 74, 0.14); }
}
</style>
