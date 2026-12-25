<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  PhArrowClockwise,
  PhArrowsLeftRight,
  PhInfo,
  PhMagnifyingGlass,
  PhSlidersHorizontal,
} from '@phosphor-icons/vue'
import {
  api,
  fmtDurationHuman,
  fmtInt,
  fmtPercent,
  fmtShortTime,
  type SessionPage,
  type SessionSummary,
  type TraceHeaderSettings,
} from '../api'
import { useLookups } from '../lookups'
import { parseTagFilter } from '../utils/session'
import AppPagination from '../components/AppPagination.vue'
import EmptyState from '../components/EmptyState.vue'
import Money from '../components/Money.vue'
import SegmentedControl from '../components/SegmentedControl.vue'
import SessionHeaderSettingsDialog from '../components/SessionHeaderSettingsDialog.vue'
import SessionReplayDrawer from '../components/SessionReplayDrawer.vue'
import StatusBadge from '../components/StatusBadge.vue'
import TableSkeleton from '../components/TableSkeleton.vue'
import TraceDrawer, { type FilterField, type Log } from '../components/TraceDrawer.vue'

type RangeKey = '24h' | '7d' | '30d' | 'all'

const route = useRoute()
const router = useRouter()
const { lookups, ensure, userName } = useLookups()

const loading = ref(true)
const items = ref<SessionSummary[]>([])
const total = ref(0)
const page = ref(1)
const pageSize = ref(20)

const search = ref('')
const modelFilter = ref('')
const userFilter = ref<number | ''>('')
const tagFilter = ref('')
const range = ref<RangeKey>('7d')

const headerSettings = ref<TraceHeaderSettings>({
  sessionHeaders: ['X-Session-Id', 'X-Conversation-Id', 'X-Claude-Code-Session-Id', 'Session-Id'],
  tagPrefix: 'X-Tag-',
  extraHeaders: [],
  sessionAffinityEnabled: true,
})
const settingsOpen = ref(false)
const activeSessionId = ref<string | null>(null)
const inspectedTrace = ref<Log | null>(null)

const RANGE_OPTIONS = [
  { value: '24h', label: '近 24 小时' },
  { value: '7d', label: '近 7 天' },
  { value: '30d', label: '近 30 天' },
  { value: 'all', label: '全部' },
] as const

const pageKpi = computed(() => {
  let turns = 0
  let cost = 0
  let totalIn = 0
  let cacheRead = 0
  let errSessions = 0
  for (const s of items.value) {
    turns += s.turns
    cost += Number(s.totalCost ?? 0)
    totalIn += s.inputTokens + s.cacheReadTokens + s.cacheWriteTokens
    cacheRead += s.cacheReadTokens
    if (s.errors > 0) errSessions++
  }
  return {
    turns,
    cost,
    cacheHitRate: totalIn > 0 ? cacheRead / totalIn : null,
    errSessions,
  }
})

function computeFromIso(key: RangeKey): string | null {
  if (key === 'all') return null
  const hours = key === '24h' ? 24 : key === '7d' ? 24 * 7 : 24 * 30
  return new Date(Date.now() - hours * 3600_000).toISOString()
}

async function loadSettings() {
  headerSettings.value = await api<TraceHeaderSettings>('GET', '/sessions/settings')
}

async function loadSessions() {
  loading.value = true
  try {
    const q = new URLSearchParams()
    q.set('page', String(page.value))
    q.set('size', String(pageSize.value))
    if (search.value.trim()) q.set('search', search.value.trim())
    if (modelFilter.value) q.set('model', modelFilter.value)
    if (userFilter.value !== '') q.set('userId', String(userFilter.value))
    const { tagKey, tagValue } = parseTagFilter(tagFilter.value)
    if (tagKey) q.set('tagKey', tagKey)
    if (tagValue) q.set('tagValue', tagValue)
    const fromIso = computeFromIso(range.value)
    if (fromIso) q.set('from', fromIso)

    const res = await api<SessionPage>('GET', `/sessions?${q.toString()}`)
    items.value = res.items
    total.value = res.total
  } finally {
    loading.value = false
  }
}

let debounceTimer: ReturnType<typeof setTimeout> | null = null
function scheduleReload() {
  if (debounceTimer) clearTimeout(debounceTimer)
  debounceTimer = setTimeout(() => {
    page.value = 1
    void loadSessions()
  }, 220)
}

watch([modelFilter, userFilter, range], () => {
  page.value = 1
  void loadSessions()
})
watch([search, tagFilter], scheduleReload)
watch([page, pageSize], () => {
  void loadSessions()
})

onMounted(async () => {
  if (typeof route.query.sessionId === 'string' && route.query.sessionId.trim()) {
    activeSessionId.value = route.query.sessionId.trim()
  }
  await Promise.all([ensure().catch(() => {}), loadSettings().catch(() => {}), loadSessions()])
})

function openSession(sid: string) {
  activeSessionId.value = sid
  void router.replace({ query: { ...route.query, sessionId: sid } })
}

function closeSession() {
  activeSessionId.value = null
  const nextQuery = { ...route.query }
  delete nextQuery.sessionId
  void router.replace({ query: nextQuery })
}

function openTraceFromReplay(log: Log) {
  inspectedTrace.value = log
}

function onTraceFilter(field: FilterField, value: string) {
  inspectedTrace.value = null
  if (field === 'sessionId') {
    openSession(value)
    return
  }
  void router.push({ path: '/logs', query: { [field]: value } })
}

function openLogsForSession(sid: string) {
  void router.push({ path: '/logs', query: { sessionId: sid } })
}

function sessionSpan(s: SessionSummary): string {
  const ms = Math.max(0, new Date(s.lastAt).getTime() - new Date(s.firstAt).getTime())
  if (ms < 1000) return `${ms} ms`
  if (ms < 60_000) return `${(ms / 1000).toFixed(1)} 秒`
  return fmtDurationHuman(Math.round(ms / 1000))
}
</script>

<template>
  <div class="sessions-page">
    <Teleport to="#page-actions" defer>
      <el-button @click="settingsOpen = true">
        <PhSlidersHorizontal :size="15" />Header 提取配置
      </el-button>
      <el-button :loading="loading" @click="loadSessions">
        <PhArrowClockwise :size="15" />刷新
      </el-button>
    </Teleport>

    <!-- 顶部四格概览 -->
    <div class="kpi-grid">
      <div class="panel kpi-card">
        <span class="kpi-label">已归类会话总数</span>
        <div class="kpi-value num">{{ fmtInt(total) }}</div>
        <span class="kpi-sub num">当前页展示 {{ items.length }} 个会话</span>
      </div>
      <div class="panel kpi-card">
        <span class="kpi-label">当前页累计轮次</span>
        <div class="kpi-value num">{{ fmtInt(pageKpi.turns) }}</div>
        <span class="kpi-sub num">含异常会话 {{ pageKpi.errSessions }} 个</span>
      </div>
      <div class="panel kpi-card">
        <span class="kpi-label">当前页缓存命中率</span>
        <div class="kpi-value num">{{ pageKpi.cacheHitRate == null ? '—' : fmtPercent(pageKpi.cacheHitRate) }}</div>
        <span class="kpi-sub">
          {{ headerSettings.sessionAffinityEnabled ? '已开启 Session 优先渠道亲和' : '未开启 Session 亲和' }}
        </span>
      </div>
      <div class="panel kpi-card">
        <span class="kpi-label">当前页会话费用</span>
        <div class="kpi-value num"><Money :value="pageKpi.cost" /></div>
        <span class="kpi-sub">按实际执行模型与渠道倍率累计</span>
      </div>
    </div>

    <section class="panel">
      <div class="panel-toolbar">
        <div class="toolbar-title">
          <h2>Agent 会话回溯</h2>
          <span class="toolbar-count num">共 {{ fmtInt(total) }} 个会话</span>
        </div>
        <div class="toolbar-right">
          <SegmentedControl
            :model-value="range"
            :options="[...RANGE_OPTIONS]"
            size="sm"
            @update:model-value="range = $event as RangeKey"
          />
        </div>
      </div>

      <div class="filter-bar">
        <el-input v-model="search" placeholder="搜索 Session ID 或标签值…" clearable class="f-search">
          <template #prefix><PhMagnifyingGlass :size="14" /></template>
        </el-input>
        <el-input v-model="tagFilter" placeholder="按标签筛选，如 agent=researcher" clearable class="f-tag mono-input" />
        <el-select v-model="modelFilter" clearable filterable placeholder="按模型筛选" class="f-sel">
          <el-option v-for="m in lookups.models" :key="m" :value="m" :label="m" />
        </el-select>
        <el-select v-model="userFilter" clearable filterable placeholder="按用户筛选" class="f-sel">
          <el-option v-for="u in lookups.users" :key="u.id" :value="u.id" :label="u.name" />
        </el-select>
      </div>

      <div class="info-strip">
        <PhInfo :size="14" />
        <span>
          当前提取规则：Session Header <code class="mono">{{ headerSettings.sessionHeaders.join(' / ') || '未配置' }}</code>
          <template v-if="headerSettings.tagPrefix"> · 标签前缀 <code class="mono">{{ headerSettings.tagPrefix }}*</code></template>
          <template v-if="headerSettings.extraHeaders.length"> · 额外头 <code class="mono">{{ headerSettings.extraHeaders.join(', ') }}</code></template>
          · 点击任意会话即可按时间正序回溯 ReAct 每一步的思考、Tool Call 与完整快照。
        </span>
      </div>

      <TableSkeleton v-if="loading && !items.length" :cols="6" :rows="5" />
      <EmptyState
        v-else-if="!items.length"
        title="暂无已归类的会话记录"
        description="Claude Code 与 Codex 会自动归类；其他客户端在请求头带上 X-Session-Id（或自定义的 Session Header）即可。"
      >
        <el-button type="primary" @click="settingsOpen = true">查看 / 配置 Header 接入示例</el-button>
      </EmptyState>

      <el-table v-else :data="items" border :fit="true" class="session-table" @row-click="(row: SessionSummary) => openSession(row.sessionId)">
        <el-table-column label="Session ID / 标签" min-width="226">
          <template #default="{ row }: { row: SessionSummary }">
            <div class="sid-cell">
              <span class="mono sid-text" :title="row.sessionId">{{ row.sessionId }}</span>
              <span class="sid-user">{{ userName(row.userId) }}<template v-if="row.clientApp"> · {{ row.clientApp }}</template></span>
              <div v-if="Object.keys(row.customHeaders || {}).length" class="tag-row">
                <span v-for="(val, key) in row.customHeaders" :key="key" class="tag-mini mono">
                  {{ key }}={{ val }}
                </span>
              </div>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="轮次 / 状态" width="112">
          <template #default="{ row }: { row: SessionSummary }">
            <div class="badges">
              <StatusBadge kind="info" :label="`${row.turns} 步`" />
              <StatusBadge v-if="row.errors > 0" kind="err" :label="`${row.errors} 失败`" />
              <StatusBadge v-if="row.fallbackCount > 0" kind="warn" :icon="PhArrowsLeftRight" :label="`${row.fallbackCount} 降级`" />
            </div>
          </template>
        </el-table-column>

        <el-table-column label="使用模型" min-width="148">
          <template #default="{ row }: { row: SessionSummary }">
            <div class="models-wrap">
              <span v-for="m in row.models" :key="m" class="model-chip mono">{{ m }}</span>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="输入 / 缓存读 / 输出" width="184" align="right" header-align="right">
          <template #default="{ row }: { row: SessionSummary }">
            <div class="num-col">
              <span class="num mono">{{ fmtInt(row.inputTokens) }} / {{ fmtInt(row.cacheReadTokens) }} / {{ fmtInt(row.outputTokens) }}</span>
              <small class="num muted">缓存命中 {{ row.cacheHitRate == null ? '—' : fmtPercent(row.cacheHitRate) }}</small>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="总费用" width="106" align="right" header-align="right">
          <template #default="{ row }: { row: SessionSummary }">
            <Money :value="row.totalCost" />
          </template>
        </el-table-column>

        <el-table-column label="最近活跃 / 跨度" width="148" align="right" header-align="right">
          <template #default="{ row }: { row: SessionSummary }">
            <div class="num-col">
              <span class="num">{{ fmtShortTime(row.lastAt) }}</span>
              <small class="num muted">跨度 {{ sessionSpan(row) }}</small>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="操作" width="116" align="right" header-align="right" fixed="right">
          <template #default="{ row }: { row: SessionSummary }">
            <div class="table-ops" @click.stop>
              <button type="button" class="op-btn" @click="openSession(row.sessionId)">回溯</button>
              <button type="button" class="op-btn" @click="openLogsForSession(row.sessionId)">Trace</button>
            </div>
          </template>
        </el-table-column>
      </el-table>

      <AppPagination
        v-model:page="page"
        v-model:page-size="pageSize"
        :page-sizes="[20, 50, 100]"
        :total="total"
        :loading="loading"
      />
    </section>

    <SessionHeaderSettingsDialog
      v-model="settingsOpen"
      :settings="headerSettings"
      @saved="headerSettings = $event"
    />

    <SessionReplayDrawer
      :session-id="activeSessionId"
      @close="closeSession"
      @open-trace="openTraceFromReplay"
    />

    <TraceDrawer
      :log="inspectedTrace"
      :has-prev="false"
      :has-next="false"
      @close="inspectedTrace = null"
      @prev="() => {}"
      @next="() => {}"
      @filter="onTraceFilter"
    />
  </div>
</template>

<style scoped>
.sessions-page {
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.kpi-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
}
@media (max-width: 960px) {
  .kpi-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
.kpi-card {
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.kpi-label {
  font-size: 12px;
  color: var(--text-tertiary);
}
.kpi-value {
  font-size: 24px;
  font-weight: 600;
  color: var(--text-primary);
  line-height: 1.2;
}
.kpi-sub {
  font-size: 12px;
  color: var(--text-secondary);
}
.filter-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}
.f-search {
  width: 240px;
}
.f-tag {
  width: 210px;
}
.f-sel {
  width: 170px;
}
.session-table :deep(.el-table__row) {
  cursor: pointer;
}
.sid-cell {
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.sid-text {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-primary);
  word-break: break-all;
}
.sid-user {
  font-size: 11px;
  color: var(--text-tertiary);
}
.tag-row {
  display: flex;
  gap: 4px;
  flex-wrap: wrap;
  margin-top: 2px;
}
.tag-mini {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: var(--r-xs);
  border: 1px solid var(--accent-border);
  background: var(--accent-soft);
  color: var(--accent);
}
.badges {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
}
.models-wrap {
  display: flex;
  gap: 4px;
  flex-wrap: wrap;
}
.model-chip {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: var(--r-xs);
  border: 1px solid var(--border-subtle);
  background: var(--surface-card-nested);
  color: var(--text-secondary);
}
.num-col {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 2px;
}
.muted {
  font-size: 11px;
  color: var(--text-tertiary);
}
</style>
