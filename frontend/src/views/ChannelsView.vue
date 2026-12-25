<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  PhFlask, PhPlus, PhInfo, PhArrowRight, PhArrowClockwise, PhShieldWarning, PhCheckCircle, PhXCircle, PhWarning, PhGlobe,
  PhMagnifyingGlass, } from '@phosphor-icons/vue'
import { api, fmtInt, type Channel } from '../api'
import { formatProxyHostPort } from '../constants/channelTemplates'
import { getProtocolBadgeLabel, protocolBadgeStyle } from '../constants/protocols'
import { toast, confirmDanger } from '../notify'
import { useLookups } from '../lookups'
import { refreshHealth } from '../health'
import { useClientPagination } from '../composables/useClientPagination'
import { useResizableColumns } from '../composables/useResizableColumns'
import StatusBadge from '../components/StatusBadge.vue'
import { useLoad } from '../composables/useLoad'
import LoadError from '../components/LoadError.vue'
import TableSkeleton from '../components/TableSkeleton.vue'
import EmptyState from '../components/EmptyState.vue'
import SegmentedControl from '../components/SegmentedControl.vue'
import AppPagination from '../components/AppPagination.vue'
import ChannelFormDialog from '../components/ChannelFormDialog.vue'

/** 渠道的熔断与软降级状态，见后端 ChannelHealthStatus。 */
interface Health {
  channelId: number; state: 'CLOSED' | 'OPEN' | 'HALF_OPEN'; failureRate: number; recentCalls: number
  openUntil: string | null; reason: string | null
  degraded?: boolean; p90TtftMs?: number | null; degradedUntil?: string | null
}

const route = useRoute()
const router = useRouter()
const { ensure, refresh: refreshLookups } = useLookups()
const rows = ref<Channel[]>([])
const health = ref<Record<number, Health>>({})
const search = ref('')

/** 状态筛选写在地址栏里，顶栏和搜索面板可以直接跳到异常渠道 */
const stateFilter = computed(() => (route.query.state === 'broken' ? 'broken' : 'all'))
const brokenCount = computed(() => rows.value.filter(isBroken).length)
const STATE_OPTIONS = computed(() => [
  { value: 'all', label: `全部（${rows.value.length}）` },
  { value: 'broken', label: `异常（${brokenCount.value}）` },
])
const setStateFilter = (v: string) => router.replace({ query: v === 'broken' ? { state: 'broken' } : {} })

const filtered = computed(() => {
  const q = search.value.trim().toLowerCase()
  const inState = stateFilter.value === 'broken' ? rows.value.filter(isBroken) : rows.value
  if (!q) return inState
  return inState.filter((c) =>
    c.name.toLowerCase().includes(q)
    || c.protocol.toLowerCase().includes(q)
    || c.baseUrl.toLowerCase().includes(q)
    || Object.entries(c.deployments).some(([m, up]) => m.toLowerCase().includes(q) || up.toLowerCase().includes(q)),
  )
})

const { page, pageSize, total, pagedRows, resetPage, pageSizes } = useClientPagination(filtered)
const { colWidth, headerCellClass, onHeaderMouseMove, onHeaderMouseDown, onHeaderDragend, onHeaderDblClick } = useResizableColumns('channels')
watch([search, stateFilter], resetPage)

const { loading, loadError, loaded, load } = useLoad(async () => {
  const [channels, statuses] = await Promise.all([
    api<Channel[]>('GET', '/channels'),
    api<Health[]>('GET', '/channels/health'),
  ])
  rows.value = channels
  health.value = Object.fromEntries(statuses.map((h) => [h.channelId, h]))
}, () => rows.value.length > 0)

onMounted(async () => {
  await Promise.all([load(), ensure()])
  if (route.query.action === 'new') {
    router.replace({ query: {} })
    openCreate()
  }
})

// ---------- 熔断状态 ----------

const STATE = {
  CLOSED: { kind: 'ok', label: '正常', icon: undefined },
  OPEN: { kind: 'err', label: '熔断中', icon: PhXCircle },
  HALF_OPEN: { kind: 'warn', label: '试探中', icon: PhArrowClockwise },
} as const

function eta(until: string | null | undefined) {
  if (!until) return null
  const s = Math.round((new Date(until).getTime() - Date.now()) / 1000)
  if (s <= 0) return '下一个请求时'
  return s < 120 ? `${s} 秒后` : `${Math.round(s / 60)} 分钟后`
}

async function resetBreaker(c: Channel) {
  await api('POST', `/channels/${c.id}/reset-breaker`)
  toast.success(`已恢复「${c.name}」，下一个请求会重新尝试它`)
  await Promise.all([load(), refreshHealth()])
}

async function toggle(c: Channel, enabled: boolean) {
  await api('PUT', `/channels/${c.id}`, {
    name: c.name, protocol: c.protocol, baseUrl: c.baseUrl, proxyUrl: c.proxyUrl ?? null,
    priority: c.priority, weight: c.weight, priceMultiplier: c.priceMultiplier ?? 1, enabled,
    deployments: Object.entries(c.deployments).map(([model, upstreamModel]) => ({ model, upstreamModel })),
  })
  c.enabled = enabled
  toast.success(`渠道「${c.name}」已${enabled ? '启用' : '停用'}`)
  refreshHealth().catch(() => {})
}

async function remove(c: Channel) {
  await confirmDanger(`删除渠道「${c.name}」？`,
    '删除后立即停止使用，历史 Trace 和统计仍会保留。', '删除')
  await api('DELETE', `/channels/${c.id}`)
  toast.success(`渠道「${c.name}」已删除`)
  await Promise.all([load(), refreshLookups(), refreshHealth()])
}

// ---------- 新增 / 编辑 ----------

const dialog = ref(false)
const editingChannel = ref<Channel | null>(null)
const existingChannelNames = computed(() => rows.value.map((r) => r.name))

function openCreate() {
  editingChannel.value = null
  dialog.value = true
}

function openEdit(c: Channel) {
  editingChannel.value = c
  dialog.value = true
}

async function onChannelSaved() {
  await Promise.all([load(), refreshLookups(), refreshHealth()])
}

// ---------- 测试渠道 ----------

interface TestResult { ok: boolean; status: number; latencyMs: number; model: string; upstreamModel: string; message: string }
const testing = ref<Channel | null>(null)
const testingHealth = computed(() => (testing.value ? health.value[testing.value.id] ?? null : null))
const testModel = ref('')
const testRunning = ref(false)
const testResult = ref<TestResult | null>(null)

function openTest(c: Channel) {
  testing.value = c
  testModel.value = Object.keys(c.deployments)[0]
  testResult.value = null
}

async function runTest() {
  testRunning.value = true
  try {
    testResult.value = await api<TestResult>('POST', `/channels/${testing.value!.id}/test`, { model: testModel.value })
  } finally {
    testRunning.value = false
  }
}

const testHeadline = (r: TestResult) =>
  r.ok ? '连接正常' : r.status === 0 ? '连不上上游' : r.status === 401 || r.status === 403 ? 'Key 无效或没有权限' : '上游返回错误'

async function resetAfterTest() {
  await resetBreaker(testing.value!)
  testing.value = null
}

function isBroken(c: Channel) {
  return Boolean(health.value[c.id] && (health.value[c.id].state !== 'CLOSED' || health.value[c.id].degraded))
}
const rowClass = ({ row }: { row: Channel }) => (row.enabled ? '' : 'is-off')
const ratioTone = (ratio: number) => (ratio < 1 ? 'discount' : ratio > 1 ? 'markup' : 'standard')
const formatRatio = (ratio: number) => (Number.isFinite(ratio) ? Number(ratio.toFixed(4)).toString() : '1')
</script>

<template>
  <section class="panel">
    <Teleport to="#page-actions" defer>
      <el-button v-if="rows.length || !loaded" type="primary" @click="openCreate"><PhPlus :size="15" weight="bold" />新建渠道</el-button>
    </Teleport>

    <div class="panel-toolbar">
      <div class="toolbar-title">
        <span class="toolbar-count num">共 {{ rows.length }} 个渠道</span>
      </div>
      <div class="toolbar-right">
        <SegmentedControl :model-value="stateFilter" :options="STATE_OPTIONS" aria-label="按状态筛选" @update:model-value="setStateFilter" />
        <el-input v-model="search" placeholder="搜索渠道名、协议或模型…" clearable class="w-search">
          <template #prefix><PhMagnifyingGlass :size="14" /></template>
        </el-input>
      </div>
    </div>

    <div class="info-strip">
      <PhInfo :size="14" />先用优先级高的渠道，优先级相同时按权重分配。同一会话固定走一个渠道，出错时自动切换。
    </div>

    <TableSkeleton v-if="loading && !rows.length" :cols="8" :rows="4" />
    <LoadError v-else-if="loadError" what="渠道" :message="loadError" :loading="loading" @retry="load" />
    <EmptyState v-else-if="!rows.length" title="还没有渠道" description="渠道是一个上游账号。添加后，在「模型」里登记的对外模型就能路由到它。">
      <el-button type="primary" @click="openCreate"><PhPlus :size="14" />新建渠道</el-button>
    </EmptyState>
    <EmptyState v-else-if="!filtered.length" :title="stateFilter === 'broken' && !search.trim() ? '没有异常的渠道' : '没有匹配的渠道'" description="可以查看全部渠道，或换个关键词。">
      <el-button @click="search = ''; setStateFilter('all')">查看全部渠道</el-button>
    </EmptyState>
    <el-table v-else :data="pagedRows" border :fit="true" :row-class-name="rowClass"
      :header-cell-class-name="headerCellClass" @mousemove="onHeaderMouseMove" @mousedown.capture="onHeaderMouseDown"
      @header-dragend="onHeaderDragend" @dblclick="onHeaderDblClick">
      <el-table-column column-key="enabled" label="启用" :width="colWidth('enabled')" min-width="78">
        <template #default="{ row }">
          <el-switch :model-value="row.enabled" :aria-label="`启用 ${row.name}`" @change="(v: string | number | boolean) => toggle(row, Boolean(v))" />
        </template>
      </el-table-column>
      <el-table-column column-key="name" label="名称 / 地址" :width="colWidth('name')" min-width="198">
        <template #default="{ row }">
          <div class="url-cell">
            <span class="primary-cell cell-ellipsis" :title="row.name">{{ row.name }}</span>
            <span class="mono url cell-ellipsis" :title="row.baseUrl">{{ row.baseUrl.replace(/^https?:\/\//, '') }}</span>
            <span v-if="row.proxyUrl" class="proxy-tag mono" :title="`转发代理：${row.proxyUrl}`">
              <PhGlobe :size="12" class="proxy-tag-icon" />
              <span class="proxy-tag-text">代理 {{ formatProxyHostPort(row.proxyUrl) }}</span>
            </span>
          </div>
        </template>
      </el-table-column>
      <el-table-column column-key="health" label="健康状态" :width="colWidth('health')" min-width="132">
        <template #default="{ row }">
          <template v-if="health[row.id]">
            <el-popover v-if="health[row.id].state !== 'CLOSED'" placement="bottom-end" :width="280" trigger="click">
              <template #reference>
                <button type="button" class="badge-btn"><StatusBadge :kind="STATE[health[row.id].state].kind" :label="STATE[health[row.id].state].label"
                  :icon="STATE[health[row.id].state].icon" /></button>
              </template>
              <div class="breaker-pop">
                <p class="t"><PhShieldWarning :size="14" />已暂停使用</p>
                <p>原因：{{ health[row.id].reason ?? '错误率过高' }}</p>
                <p v-if="eta(health[row.id].openUntil)"><b class="num">{{ eta(health[row.id].openUntil) }}</b>自动重试</p>
              </div>
            </el-popover>
            <el-popover v-else-if="health[row.id].degraded" placement="bottom-end" :width="280" trigger="click">
              <template #reference>
                <button type="button" class="badge-btn"><StatusBadge kind="warn" label="响应偏慢" :icon="PhWarning" /></button>
              </template>
              <div class="breaker-pop">
                <p class="t"><PhWarning :size="14" />响应偏慢，优先用其他渠道</p>
                <p v-if="health[row.id].p90TtftMs != null">近期 P90 首字耗时：<b class="num">{{ fmtInt(health[row.id].p90TtftMs!) }} ms</b></p>
                <p v-if="eta(health[row.id].degradedUntil)">预计恢复：<b class="num">{{ eta(health[row.id].degradedUntil!) }}</b></p>
              </div>
            </el-popover>
            <StatusBadge v-else kind="ok" label="正常" />
            <div v-if="health[row.id].p90TtftMs != null" class="sub num">P90 {{ fmtInt(health[row.id].p90TtftMs!) }} ms</div>
            <div v-if="health[row.id].failureRate >= 0" class="sub num">错误率 {{ health[row.id].failureRate.toFixed(1) }}%</div>
          </template>
        </template>
      </el-table-column>
      <el-table-column column-key="protocol" label="协议" :width="colWidth('protocol')" min-width="124">
        <template #default="{ row }"><span class="channel-proto mono" :style="protocolBadgeStyle(row.protocol)">{{ getProtocolBadgeLabel(row.protocol) }}</span></template>
      </el-table-column>
      <el-table-column column-key="deployments" label="提供的模型（对外 → 上游）" :width="colWidth('deployments')" min-width="220">
        <template #default="{ row }">
          <div class="chips">
            <span v-for="(up, m) in row.deployments" :key="m" class="chip mono" :title="up !== m ? `${m} → ${up}` : String(m)">
              <span class="chip-text">{{ m }}</span>
              <template v-if="up !== m"><PhArrowRight :size="10" class="chip-arrow" /><span class="chip-text">{{ up }}</span></template>
            </span>
          </div>
        </template>
      </el-table-column>
      <el-table-column column-key="priority" label="优先级 / 权重" :width="colWidth('priority')" min-width="112" align="right" header-align="right">
        <template #default="{ row }"><span class="num">{{ row.priority }} / {{ row.weight }}</span></template>
      </el-table-column>
      <el-table-column column-key="priceMultiplier" label="计费倍率" :width="colWidth('priceMultiplier')" min-width="92" align="right" header-align="right">
        <template #default="{ row }">
          <span class="ratio mono" :class="ratioTone(Number(row.priceMultiplier ?? 1))">{{ formatRatio(Number(row.priceMultiplier ?? 1)) }}×</span>
        </template>
      </el-table-column>
      <el-table-column column-key="actions" label="操作" width="184" align="right" header-align="right" fixed="right" :resizable="false">
        <template #default="{ row }">
          <div class="table-ops">
            <button v-if="isBroken(row)" type="button" class="op-btn warn" @click="resetBreaker(row)">恢复</button>
            <button v-else type="button" class="op-btn" @click="openTest(row)">测试</button>
            <button type="button" class="op-btn" @click="openEdit(row)">编辑</button>
            <button type="button" class="op-btn danger" @click="remove(row)">删除</button>
          </div>
        </template>
      </el-table-column>
    </el-table>
    <AppPagination
      v-model:page="page"
      v-model:page-size="pageSize"
      :page-sizes="pageSizes"
      :total="total"
      :loading="loading"
    />

    <ChannelFormDialog
      v-model="dialog"
      :channel="editingChannel"
      :existing-names="existingChannelNames"
      @saved="onChannelSaved"
    />

    <el-dialog append-to-body :model-value="testing != null" width="540px" @close="testing = null">
      <template #header="{ titleId }">
        <div class="test-title">
          <span :id="titleId" class="el-dialog__title">测试渠道「{{ testing?.name }}」</span>
          <StatusBadge v-if="testingHealth && testingHealth.state !== 'CLOSED'"
            :kind="STATE[testingHealth.state].kind" :label="STATE[testingHealth.state].label" :icon="STATE[testingHealth.state].icon" />
        </div>
      </template>
      <p class="desc">向上游发一条很短的消息，检查地址和 Key 是否可用。不计费，也不记入 Trace。</p>
      <div class="test-bar">
        <el-select v-model="testModel" aria-label="测试用的模型" class="mono-input" style="flex: 1">
          <el-option v-for="m in Object.keys(testing?.deployments ?? {})" :key="m" :value="m" :label="m" />
        </el-select>
        <el-button type="primary" :loading="testRunning" @click="runTest">
          <PhFlask v-if="!testRunning" :size="14" />{{ testRunning ? '正在测试连接…' : '开始测试' }}
        </el-button>
      </div>
      <div v-if="testResult" class="result" :class="testResult.ok ? 'ok' : 'bad'">
        <div class="result-head">
          <b><component :is="testResult.ok ? PhCheckCircle : PhXCircle" :size="16" />{{ testHeadline(testResult) }}</b>
          <span class="num">HTTP {{ testResult.status || '-' }} · {{ testResult.latencyMs }} ms</span>
        </div>
        <div class="meta">发送的上游模型名：<b class="mono">{{ testResult.upstreamModel }}</b></div>
        <pre class="mono">{{ testResult.message || '（空响应）' }}</pre>
      </div>
      <div v-if="testResult?.ok && testingHealth && testingHealth.state !== 'CLOSED'" class="restore-bar">
        <span><PhWarning :size="15" />渠道还在暂停使用，测试已通过，可以现在恢复</span>
        <button type="button" class="op-btn warn" @click="resetAfterTest">现在恢复</button>
      </div>
      <template #footer><el-button @click="testing = null">关闭</el-button></template>
    </el-dialog>
  </section>
</template>

<style scoped>
.badge-btn { border: 0; padding: 0; background: none; cursor: pointer; border-radius: var(--r-sm); }
.w-search { width: 240px; }
.primary-cell {
  font-size: 14px;
  font-weight: 500;
  color: var(--text-primary);
}
.channel-proto {
  display: inline-block;
  white-space: nowrap;
  font-size: 12px;
  font-weight: 500;
  padding: 2px 8px;
  border-radius: var(--r-sm);
  border: 1px solid var(--proto-border, var(--border-default));
  color: var(--proto-color, var(--text-secondary));
  background: var(--proto-bg, var(--surface-recessed));
}
.url-cell {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 4px;
  min-width: 0;
  max-width: 100%;
}
.url {
  color: var(--text-secondary);
  font-size: 13px;
  max-width: 100%;
}
.proxy-tag {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  max-width: 100%;
  box-sizing: border-box;
  font-size: 11px;
  line-height: 16px;
  padding: 1px 6px;
  border-radius: var(--r-sm);
  color: var(--accent);
  background: var(--accent-soft);
  border: 1px solid var(--accent-border);
}
.proxy-tag-icon { flex: none; opacity: 0.85; }
.proxy-tag-text { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.chips { display: flex; flex-wrap: wrap; gap: 5px; min-width: 0; }
.chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  max-width: 100%;
  box-sizing: border-box;
  overflow: hidden;
  font-size: 12px;
  line-height: 16px;
  padding: 2px 7px;
  border-radius: var(--r-sm);
  background: var(--surface-card-nested);
  border: 1px solid var(--border-subtle);
  color: var(--text-primary);
}
.chip-text { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.chip-arrow { flex: none; color: var(--text-tertiary); }
.sub { font-size: 12px; color: var(--text-tertiary); margin-top: 4px; white-space: nowrap; }
.ratio {
  display: inline-block;
  font-size: 12px;
  font-weight: 500;
  padding: 2px 8px;
  border-radius: var(--r-sm);
  background: var(--surface-recessed);
  color: var(--text-secondary);
}
.ratio.discount { color: var(--ok-text); background: var(--ok-bg); }
.ratio.markup { color: var(--accent); background: var(--accent-soft); }
.breaker-pop p { margin: 0 0 4px; font-size: 12px; color: var(--text-secondary); line-height: 1.5; }
.breaker-pop .t { display: flex; align-items: center; gap: 6px; font-weight: 600; color: var(--err-text); margin-bottom: 6px; }


.test-title { display: flex; align-items: center; gap: 8px; }
.desc { margin: 0 0 14px; font-size: 13px; color: var(--text-secondary); line-height: 1.6; }
.test-bar { display: flex; gap: 10px; }
.test-bar + * { margin-top: 14px; }
.result { border-radius: var(--r-lg); padding: 14px 16px; border: 1px solid; }
.result.ok { background: var(--ok-bg); border-color: var(--ok-border); }
.result.bad { background: var(--err-bg); border-color: var(--err-border); }
.result-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px; }
.result-head b { display: inline-flex; align-items: center; gap: 6px; font-size: 14px; font-weight: 600; }
.result.ok .result-head b, .result.ok .result-head .num { color: var(--ok-text); }
.result.bad .result-head b, .result.bad .result-head .num { color: var(--err-text); }
.result-head .num { font-size: 12px; font-weight: 500; }
.meta { font-size: 12px; color: var(--text-secondary); margin-bottom: 8px; }
.result pre {
  margin: 0;
  padding: 10px 12px;
  border-radius: var(--r-md);
  background: var(--surface-input);
  font-size: 13px;
  line-height: 1.54;
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 150px;
  overflow: auto;
  color: var(--text-primary);
}
.restore-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-top: 12px;
  padding: 10px 14px;
  border-radius: var(--r-lg);
  background: var(--warn-bg);
  border: 1px solid var(--warn-border);
  font-size: 13px;
  color: var(--warn-text);
}
.restore-bar span { display: inline-flex; align-items: center; gap: 6px; }
</style>

<style>
html.dark .channel-proto {
  color: var(--proto-dark-color, var(--text-secondary));
  background: var(--proto-dark-bg, var(--surface-recessed));
  border-color: var(--proto-dark-border, var(--border-default));
}
</style>
